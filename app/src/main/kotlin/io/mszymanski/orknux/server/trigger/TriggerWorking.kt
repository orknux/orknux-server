package io.mszymanski.orknux.server.trigger

import io.mszymanski.orknux.connector.connection.SlackPosted
import io.mszymanski.orknux.connector.connection.SlackThreadSpoken
import io.mszymanski.orknux.connector.connection.SlackWorking
import io.mszymanski.orknux.connector.connection.Working
import io.mszymanski.orknux.server.chat.AgentRunTools
import io.mszymanski.orknux.workflow.execution.RunEnded
import io.mszymanski.orknux.workflow.execution.RunStarted
import io.mszymanski.orknux.workflow.execution.StepFinished
import io.mszymanski.orknux.workflow.execution.StepParked
import io.mszymanski.orknux.workflow.execution.StepResumed
import org.springframework.beans.factory.ObjectProvider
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
 *
 * **An agent waiting on agents it asked is working.** A turn that ends with
 * asks still out parks its step until their answers wake it, and the asked
 * agents are doing the work the person is waiting on - so a step parked or
 * finished with an ask of its session still running does not rest, and the
 * answer arriving wakes the asker, whose own end is what takes the mark off.
 *
 * **And a turn after the run.** A goal set in the thread, a watcher firing, a
 * reminder or an answer arriving wakes the agent once its step has finished -
 * [following] - and the person is waiting on that turn just the same. It used
 * to run with no mark at all, so a goal's second iteration looked like a bot
 * that had stopped. The messages a trigger marked are remembered, so a turn
 * after the run marks the same message the run did, and only where the
 * trigger asked for one.
 */
@Component
class TriggerWorking(
    private val slack: SlackWorking,
    private val mapper: ObjectMapper,
    /** Lazily: the asks are deep in the chat machinery, and only their count is wanted here. */
    private val asks: ObjectProvider<AgentRunTools>,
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

    /**
     * The messages a trigger that shows working has marked, so a turn after
     * the run marks them again. A few recent ones, in memory, as the marks are.
     */
    private val marking = java.util.Collections.synchronizedSet(java.util.Collections.newSetFromMap(object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 1024
    }))

    /**
     * Runs [body] - a turn of an agent woken after its step finished, in the
     * run started by [payload] - with the message that started it marked as
     * working, where the trigger marked it; counted with the message's runs, so
     * a run still going keeps the mark and the last to finish takes it off.
     */
    fun <T> following(payload: String?, workspaceId: Long, body: () -> T): T {
        val message = payload?.let { messageOf(it, workspaceId) }?.takeIf { it.key in marking } ?: return body()
        marks.compute(message.key) { _, held ->
            held?.also {
                it.runs += 1
                if (it.shown == null) it.shown = show(message)
            } ?: Mark(message, show(message), 1)
        }
        try {
            return body()
        } finally {
            release(message.key, null)
        }
    }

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
        marking += message.key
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
    fun parked(event: StepParked) = rest(event.executionId, event.sessionId)

    /** An agent's turn ended - answered, or `finish_answer` - so whatever runs after it is not the agent working. */
    @EventListener
    fun finished(event: StepFinished) = rest(event.executionId, event.sessionId)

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

    private fun rest(runId: Long, sessionId: Long?) {
        val key = byRun[runId] ?: return
        // Its subagents are still at it: the person is still waiting on this run.
        if (sessionId != null && asking(sessionId)) return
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
    fun posted(event: SlackPosted) = putBack(event.connectionId, event.channel, event.threadTs)

    /**
     * Somebody wrote in a thread a run is still working in - without naming
     * the bot, so nothing new starts. Slack takes the status off for anybody's
     * post, not only the app's, and the agent is still at it: back on.
     */
    @EventListener
    fun spoken(event: SlackThreadSpoken) = putBack(event.connectionId, event.channel, event.threadTs)

    private fun putBack(connectionId: Long, channel: String, threadTs: String) {
        marks.values.mapNotNull { it.shown as? Working.Status }
            .filter { it.connectionId == connectionId && it.channel == channel && it.threadTs == threadTs }
            .forEach(slack::again)
    }

    /** Whether an agent this session asked is still answering. */
    private fun asking(sessionId: Long): Boolean =
        runCatching { (asks.ifAvailable?.stillWorking(sessionId) ?: 0) > 0 }.getOrDefault(false)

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
