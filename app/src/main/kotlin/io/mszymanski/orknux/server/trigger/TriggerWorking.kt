package io.mszymanski.orknux.server.trigger

import io.mszymanski.orknux.connector.connection.SlackPosted
import io.mszymanski.orknux.connector.connection.SlackWorking
import io.mszymanski.orknux.connector.connection.Working
import io.mszymanski.orknux.workflow.execution.RunEnded
import io.mszymanski.orknux.workflow.execution.RunStarted
import io.mszymanski.orknux.workflow.execution.StepFinished
import io.mszymanski.orknux.workflow.execution.StepParked
import io.mszymanski.orknux.workflow.execution.StepResumed
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * The "working on it" mark a Slack trigger shows on the message it fired on,
 * while a run it started is working.
 *
 * One message may start several workflows - two watching one channel - so the
 * mark is counted per message: shown once, taken off when the last of them
 * ends. Kept in memory: a server restarted mid-run leaves a reaction on the
 * message until somebody takes it off, which is a smaller harm than a table
 * for a mark that lasts seconds.
 *
 * **Working, not merely running.** A run whose agent has gone to sleep - parked
 * until a wake-up - or has finished its turn, `finish_answer` among the ways,
 * is not doing anything a person should wait on, though the run has not
 * ended. So the mark comes off once every run on the message is resting, and
 * goes back on when a sleeping agent wakes. And Slack takes an app's status off
 * a thread whenever the app posts there; while the work goes on it is put back.
 */
@Component
class TriggerWorking(
    private val slack: SlackWorking,
    private val mapper: ObjectMapper,
) {

    /** The message a mark is on: connection, channel and ts. */
    private data class Message(val connectionId: Long, val channel: String, val ts: String, val threadTs: String?, val workspaceId: Long) {
        val key get() = "$connectionId/$channel/$ts"
    }

    private class Mark(val message: Message, var shown: Working?, var runs: Int) {
        /** The runs on this message whose agent is asleep or finished; with all of them here, the mark is off. */
        val resting = mutableSetOf<Long>()
    }

    private val marks = ConcurrentHashMap<String, Mark>()

    /** Which message each running run is counted against. */
    private val byRun = ConcurrentHashMap<Long, String>()

    /**
     * The message a run being started on this thread is for, until the run
     * says its id. The inline engine walks the whole run inside the start, so
     * a step that parks or finishes there has to be known as this message's
     * before the start returns. Taken by the first run that starts: a run it
     * starts in turn - a Workflow node's - is not one of the message's.
     */
    private val starting = ThreadLocal<String?>()

    /**
     * Runs that ended before they were counted - a run on another worker can
     * end between its start returning and the line that counts it. A few
     * recent ids; nothing waits on this but that line.
     */
    private val endedEarly = java.util.Collections.newSetFromMap(object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 256
    })

    private fun messageOf(payload: String, workspaceId: Long): Message? = runCatching {
        val node = mapper.readTree(payload)
        val text = { field: String -> node.path(field).asString("").trim().ifEmpty { null } }
        Message(
            connectionId = text("connection")?.toLongOrNull() ?: return null,
            channel = text("channel") ?: return null,
            ts = text("ts") ?: return null,
            threadTs = text("threadTs"),
            workspaceId = workspaceId,
        )
    }.getOrNull()

    private fun show(message: Message): Working =
        slack.show(message.connectionId, message.channel, message.ts, message.threadTs, message.workspaceId)

    /**
     * Shown before a run starts, so somebody reads "typing" as soon as the bot
     * has heard them; [start] is that start, and its answer is the run's id and
     * whether it is already over - which an inline engine's always is.
     */
    fun <T> around(trigger: WorkflowTrigger, payload: String, start: () -> T, runOf: (T) -> Pair<Long, Boolean>): T {
        val message = messageOf(payload, trigger.workspaceId)?.takeIf { trigger.showWorking && trigger.type == TriggerType.INCOMING_CONNECTION }
            ?: return start()
        marks.compute(message.key) { _, held ->
            held?.also {
                it.runs += 1
                // A new run on a message whose others are resting is working, so the mark is back.
                if (it.shown == null) it.shown = show(message)
            } ?: Mark(message, show(message), 1)
        }
        val before = starting.get()
        starting.set(message.key)
        val started = try {
            start()
        } catch (failure: Exception) {
            release(message.key, null)
            throw failure
        } finally {
            if (before == null) starting.remove() else starting.set(before)
        }
        val (runId, over) = runOf(started)
        // Counted already where the run said its id while it started; an inline run has also ended by now.
        val counted = byRun.containsKey(runId)
        if (!counted && !over) byRun[runId] = message.key
        val gone = !counted && (over || synchronized(endedEarly) { endedEarly.remove(runId) })
        if (gone) {
            byRun.remove(runId)
            release(message.key, runId)
        }
        return started
    }

    /** The run started on this thread for a message: counted against it from now, before any step of it runs. */
    @EventListener
    fun started(event: RunStarted) {
        val key = starting.get() ?: return
        starting.set(null)
        byRun[event.executionId] = key
    }

    /** A run reports that it ended: one fewer on its message, and the mark off with the last. */
    @EventListener
    fun ended(event: RunEnded) {
        val key = byRun.remove(event.executionId)
        if (key != null) release(key, event.executionId) else synchronized(endedEarly) { endedEarly += event.executionId }
    }

    /** A step parked: an agent gone to sleep, or a step waiting on something. Nothing for a person to wait on meanwhile. */
    @EventListener
    fun parked(event: StepParked) = rest(event.executionId)

    /** An agent's turn ended - answered, or `finish_answer` - so whatever runs after it is not the agent working. */
    @EventListener
    fun finished(event: StepFinished) = rest(event.executionId)

    /**
     * A parked agent was woken: working again. Only a step with a session -
     * an agent - counts: a wait looking whether what it waits for has happened
     * would otherwise flicker the mark on every look.
     */
    @EventListener
    fun resumed(event: StepResumed) {
        if (event.sessionId == null) return
        val key = byRun[event.executionId] ?: return
        marks.computeIfPresent(key) { _, held ->
            held.resting -= event.executionId
            if (held.shown == null) held.shown = show(held.message)
            held
        }
    }

    private fun rest(runId: Long) {
        val key = byRun[runId] ?: return
        var off: Working? = null
        marks.computeIfPresent(key) { _, held ->
            held.resting += runId
            if (held.resting.size >= held.runs) {
                off = held.shown
                held.shown = null
            }
            held
        }
        off?.let(slack::clear)
    }

    /**
     * The bot posted in a thread a run is still working in: Slack took the
     * "is typing…" off with that post, so it goes back on until the work
     * there stops. Only a status - a reaction is not touched by a post - and
     * only while the mark is on: a post after the agent finished is its answer.
     */
    @EventListener
    fun posted(event: SlackPosted) {
        marks.values.mapNotNull { it.shown as? Working.Status }
            .filter { it.connectionId == event.connectionId && it.channel == event.channel && it.threadTs == event.threadTs }
            .forEach(slack::again)
    }

    private fun release(key: String, runId: Long?) {
        var done: Working? = null
        marks.computeIfPresent(key) { _, held ->
            held.runs -= 1
            runId?.let { held.resting -= it }
            when {
                held.runs <= 0 -> null.also { done = held.shown }
                // The ones left are all resting: off, though they have not ended.
                held.resting.size >= held.runs -> held.also { done = it.shown; it.shown = null }
                else -> held
            }
        }
        done?.let(slack::clear)
    }
}
