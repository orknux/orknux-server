package io.mszymanski.orknux.server.trigger

import io.mszymanski.orknux.connector.connection.SlackWorking
import io.mszymanski.orknux.connector.connection.Working
import io.mszymanski.orknux.workflow.execution.RunEnded
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * The "working on it" mark a Slack trigger shows on the message it fired on,
 * from the moment a run starts until the last run it started has ended.
 *
 * One message may start several workflows - two watching one channel - so the
 * mark is counted per message: shown once, taken off when the last of them
 * ends. Kept in memory: a server restarted mid-run leaves a reaction on the
 * message until somebody takes it off, which is a smaller harm than a table
 * for a mark that lasts seconds. A thread status clears itself when the answer
 * is posted, whatever happens here.
 */
@Component
class TriggerWorking(
    private val slack: SlackWorking,
    private val mapper: ObjectMapper,
) {

    private class Mark(val shown: Working, var runs: Int)

    /** The message a mark is on: connection, channel and ts. */
    private val marks = ConcurrentHashMap<String, Mark>()

    /** Which message each running run is counted against. */
    private val byRun = ConcurrentHashMap<Long, String>()

    /**
     * Runs that ended before they were counted - a run on another worker can
     * end between its start returning and the line that counts it. A few
     * recent ids; nothing waits on this but that line.
     */
    private val endedEarly = java.util.Collections.newSetFromMap(object : LinkedHashMap<Long, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 256
    })

    /** The message [payload] describes, where it is a Slack message: connection, channel, ts and thread. */
    private data class Message(val connectionId: Long, val channel: String, val ts: String, val threadTs: String?) {
        val key get() = "$connectionId/$channel/$ts"
    }

    private fun messageOf(payload: String): Message? = runCatching {
        val node = mapper.readTree(payload)
        val text = { field: String -> node.path(field).asString("").trim().ifEmpty { null } }
        Message(
            connectionId = text("connection")?.toLongOrNull() ?: return null,
            channel = text("channel") ?: return null,
            ts = text("ts") ?: return null,
            threadTs = text("threadTs"),
        )
    }.getOrNull()

    /**
     * Shown before a run starts, so somebody reads "typing" as soon as the bot
     * has heard them; [start] is that start, and its answer is the run's id and
     * whether it is already over - which an inline engine's always is.
     */
    fun <T> around(trigger: WorkflowTrigger, payload: String, start: () -> T, runOf: (T) -> Pair<Long, Boolean>): T {
        val message = messageOf(payload)?.takeIf { trigger.showWorking && trigger.type == TriggerType.INCOMING_CONNECTION }
            ?: return start()
        marks.compute(message.key) { _, held ->
            held?.also { it.runs += 1 }
                ?: Mark(slack.show(message.connectionId, message.channel, message.ts, message.threadTs, trigger.workspaceId), 1)
        }
        val started = try {
            start()
        } catch (failure: Exception) {
            release(message.key)
            throw failure
        }
        val (runId, over) = runOf(started)
        byRun[runId] = message.key
        // Ended already, or while it was being counted: either way it is done.
        val gone = over || synchronized(endedEarly) { endedEarly.remove(runId) }
        if (gone) byRun.remove(runId)?.let(::release)
        return started
    }

    /** A run reports that it ended: one fewer on its message, and the mark off with the last. */
    @EventListener
    fun ended(event: RunEnded) {
        val key = byRun.remove(event.executionId)
        if (key != null) release(key) else synchronized(endedEarly) { endedEarly += event.executionId }
    }

    private fun release(key: String) {
        var done: Working? = null
        marks.computeIfPresent(key) { _, held ->
            held.runs -= 1
            if (held.runs > 0) held else null.also { done = held.shown }
        }
        done?.let(slack::clear)
    }
}
