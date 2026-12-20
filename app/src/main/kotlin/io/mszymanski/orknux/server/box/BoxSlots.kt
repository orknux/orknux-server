package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The line in front of a full box. Issue #43.
 *
 * A box takes so many sessions at once and refuses the next with
 * `too_many_sessions`. Handed that, an agent had nothing better to do than ask
 * a person to "free a session or raise the limit" - two tasks did, a minute
 * apart - and nobody can usefully answer: raising the limit restarts the box,
 * and freeing a session means guessing whose work may be thrown away. What
 * does answer it is time, so the call waits here instead, and says so in the
 * conversation's log where the person reading the task sees why it is quiet.
 *
 * **In order.** One line per box: whoever met the full box first is asked of
 * it first, and a caller arriving while others wait joins the end rather than
 * trying its luck past them. Only the head of the line asks the box.
 *
 * **In this process.** The line is memory, like the rest of what a turn holds
 * while it runs; a restart ends the turns that were waiting, and they ask
 * again when they are taken up. Two servers sharing one box would each keep a
 * line of their own - fair inside each, and the box's own refusal still holds
 * between them.
 *
 * **It ends.** When a slot comes free; when [Tunable.BOX_OPEN_WAIT_SECONDS]
 * have gone by, with an error that tells the agent to try later and not to ask
 * a person; when the task it works on has been stopped; or when the person
 * watching pressed Stop.
 */
@Service
class BoxSlots(
    private val tuning: Tuning,
    private val boxes: Boxes,
    private val log: LlmSessionRecorder,
    private val tasks: TaskRepository,
) {

    private class Line {
        val lock = ReentrantLock()

        /** Signalled when somebody leaves the line, so the next need not sleep out its interval. */
        val moved: java.util.concurrent.locks.Condition = lock.newCondition()
        val waiting = ArrayDeque<Any>()
    }

    private val lines = ConcurrentHashMap<String, Line>()

    /** Nanoseconds each task has spent in a line since [takeWaited] last asked. */
    private val waited = ConcurrentHashMap<Long, AtomicLong>()

    /**
     * Runs [open] - one request to [box] for a session - and, where the box
     * answers that it is full, again when its turn in the line comes, until it
     * succeeds or the wait ends. Any other failure is the caller's at once.
     *
     * @throws BoxCallException `too_many_sessions`, in words an agent can act
     *   on, when no slot came free in time; `wait_stopped` when the wait was
     *   called off.
     */
    fun <T> opening(box: KnownBox, agent: Agent, conversation: Long, open: () -> T): T {
        val line = lines.computeIfAbsent(box.id) { Line() }
        val ticket = Any()
        // Nobody in front: ask straight away, which is every call on a box with room.
        val first = line.lock.withLock {
            if (line.waiting.isEmpty()) true else false.also { line.waiting.addLast(ticket) }
        }
        if (first) {
            try {
                return open().also { boxes.openedOn(box) }
            } catch (full: BoxCallException) {
                if (full.code != FULL) throw full
                boxes.refusedAsFull(box)
            }
            line.lock.withLock { line.waiting.addLast(ticket) }
        }
        val began = System.nanoTime()
        try {
            return queued(box, agent, conversation, line, ticket, began, open)
        } finally {
            line.lock.withLock {
                line.waiting.remove(ticket)
                line.moved.signalAll()
            }
            agent.workingOnTask?.let { waited.computeIfAbsent(it) { AtomicLong() }.addAndGet(System.nanoTime() - began) }
        }
    }

    private fun <T> queued(box: KnownBox, agent: Agent, conversation: Long, line: Line, ticket: Any, began: Long, open: () -> T): T {
        val longest = Duration.ofSeconds(tuning[Tunable.BOX_OPEN_WAIT_SECONDS].toLong())
        if (longest.isZero) throw gaveUp(box, longest)
        val again = Duration.ofSeconds(tuning[Tunable.BOX_OPEN_RETRY_SECONDS].toLong().coerceAtLeast(1))
        val hangup = Hangup.current()
        val place = line.lock.withLock { line.waiting.indexOf(ticket) + 1 }
        note(conversation, "Waiting for a box session on ${box.name}: ${inUse(box)}, ${ordinal(place)} in line. " +
            "Asking again every ${again.toSeconds()} s, for up to ${spoken(longest)}.")
        LOG.info("Conversation {} waits for a session on box {}, {} in line", conversation, box.name, place)
        // Ends: every pass either returns, throws, or sleeps towards a deadline that is checked on the next.
        while (true) {
            if (hangup?.hungUp == true) throw BoxCallException(null, STOPPED, "The wait for a session on box ${box.name} was stopped by the person. Nothing was opened.")
            if (taskOver(agent)) throw BoxCallException(null, STOPPED, "The task was stopped while it waited for a session on box ${box.name}. Nothing was opened.")
            if (line.lock.withLock { line.waiting.firstOrNull() === ticket }) {
                try {
                    val opened = open()
                    boxes.openedOn(box)
                    note(conversation, "A box session on ${box.name} came free after ${spoken(Duration.ofNanos(System.nanoTime() - began))} of waiting.")
                    return opened
                } catch (full: BoxCallException) {
                    if (full.code != FULL) throw full
                }
            }
            val left = longest.minus(Duration.ofNanos(System.nanoTime() - began))
            if (left.isZero || left.isNegative) {
                note(conversation, "No box session on ${box.name} came free in ${spoken(longest)}; the wait was given up.")
                throw gaveUp(box, longest)
            }
            try {
                line.lock.withLock { line.moved.await(minOf(again, left).toMillis().coerceAtLeast(1), TimeUnit.MILLISECONDS) }
            } catch (interrupted: InterruptedException) {
                // A workflow's stop interrupts the thread: the wait is over, and the flag is kept for whoever is above.
                Thread.currentThread().interrupt()
                throw BoxCallException(null, STOPPED, "The wait for a session on box ${box.name} was stopped. Nothing was opened.")
            }
        }
    }

    /**
     * How long task [taskId] has stood in a line since this was last asked,
     * and nought from then on. A task's working time is what it worked, and a
     * wait for somebody else's session to end is not that; see TaskLoop.record.
     */
    fun takeWaited(taskId: Long): Duration = Duration.ofNanos(waited.remove(taskId)?.get() ?: 0)

    /** How many callers are waiting on [boxId] now; for the tests and for anything that wants to say so. */
    fun waitingOn(boxId: String): Int = lines[boxId]?.let { it.lock.withLock { it.waiting.size } } ?: 0

    /** Whether [agent] is a task's worker and that task has ended - stopped under a turn still in flight. */
    fun taskOver(agent: Agent): Boolean =
        agent.workingOnTask?.let { tasks.findByIdOrNull(it)?.status?.over } == true

    /** A failed note must not end a wait: the line in the log is a courtesy, the session is the point. */
    private fun note(conversation: Long, said: String) {
        runCatching { log.note(conversation, said) }
            .onFailure { LOG.debug("A line about waiting for a box could not be written to conversation {}", conversation, it) }
    }

    /** "12 of 12 in use", as the box counts when it refuses; see [Boxes.capacity]. */
    private fun inUse(box: KnownBox): String {
        val room = boxes.capacity(box) ?: return "it is full"
        return "${room.busy} of ${room.max} in use"
    }

    private fun gaveUp(box: KnownBox, waitedFor: Duration) = BoxCallException(
        429,
        FULL,
        "Box ${box.name} is full (${inUse(box)})" +
            (if (waitedFor.isZero) "" else " and no session came free in ${spoken(waitedFor)} of waiting") +
            ". Do not ask a person about this: nobody can free a session for you, since each belongs to other work that is " +
            "still going, and the limit cannot be raised without restarting the box. Sessions free themselves as that " +
            "work ends. Carry on with whatever needs no box, then call orkbox_open again - it waits in line again.",
    )

    private fun ordinal(place: Int): String = when {
        place % 100 in 11..13 -> "${place}th"
        place % 10 == 1 -> "${place}st"
        place % 10 == 2 -> "${place}nd"
        place % 10 == 3 -> "${place}rd"
        else -> "${place}th"
    }

    private fun spoken(time: Duration): String = when {
        time.toSeconds() < 120 -> "${time.toSeconds()} s"
        else -> "${time.toMinutes()} min"
    }

    companion object {
        private val LOG = LoggerFactory.getLogger(BoxSlots::class.java)

        /** orkbox's code for a box holding as many sessions as it takes. */
        const val FULL = "too_many_sessions"

        /** The wait was called off - the task stopped, or a person pressed Stop. */
        const val STOPPED = "wait_stopped"
    }
}
