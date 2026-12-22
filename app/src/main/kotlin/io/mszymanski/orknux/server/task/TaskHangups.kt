package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.Hangup
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/**
 * The turn each task is taking right now, so stopping a task stops it.
 *
 * Stopping used to only write STOPPED on the row: the turn in flight never
 * looked, and a task's turn is as many rounds as its agent wants - tasks 54 to
 * 57 on 2026-12-20 went on calling their model for an hour after they read
 * Stopped. [TaskLoop] opens a [Hangup] for each turn and hands it to every
 * round, as a group chat's agents already do; [TaskService.stop] pulls it.
 */
@Component
class TaskHangups(private val handoverSeconds: () -> Long) {

    @org.springframework.beans.factory.annotation.Autowired
    constructor(tuning: io.mszymanski.orknux.server.tuning.Tuning) :
        this({ tuning[io.mszymanski.orknux.server.tuning.Tunable.TASK_TURN_HANDOVER_SECONDS].toLong() })

    /** With the installation's default hand-over, for whatever is built without a context. */
    constructor() : this({ DEFAULT_HANDOVER_SECONDS })

    private val running = ConcurrentHashMap<Long, Turn>()

    /** One turn: its hang-up, the thread taking it - which is what names a turn from outside - and whether it has ended. */
    private class Turn(val taskId: Long, val hangup: Hangup, val thread: Thread, val claimed: Boolean = false) {
        val ended = java.util.concurrent.CountDownLatch(1)
    }

    /**
     * A turn of [taskId] begins on this thread: the hang-up its rounds listen to.
     *
     * One still running is not forgotten when this one takes its place: it is
     * kept, so a Stop reaches it too and a hand-over can wait for it. Task 88 on
     * 2026-12-22 had a turn Temporal wrote off still in a model call when the
     * workflow took the turn again; the second replaced the first here, and two
     * Stops hung up only the second while the first worked on for half an hour.
     * Issue #129.
     */
    fun open(taskId: Long): Hangup {
        // Inside an activity that claimed the task: the claim's hang-up, so its deadline reaches the rounds too.
        running[taskId]?.takeIf { it.claimed && it.thread === Thread.currentThread() }?.let { return it.hangup }
        val turn = Turn(taskId, Hangup(), Thread.currentThread())
        running.put(taskId, turn)?.let { older ->
            log.warn("Task {} began a turn while an earlier one was still running", taskId)
            superseded[older.hangup] = older
        }
        return turn.hangup
    }

    /**
     * An activity takes [taskId] for the whole of its turn, preparing the
     * prompt and counting the turn included: whatever turn of it is still
     * running is hung up and waited for first (see [handOver]), and until
     * [release] no other attempt finds the task free. Issue #129 - a turn
     * registered only once its prompt was ready left a window in which a retry
     * found nothing to wait for.
     */
    fun claim(taskId: Long): Hangup {
        while (true) {
            // Free and taken in one step, so two attempts that both waited cannot both begin.
            synchronized(claiming) {
                if (turnsOf(taskId).none { it.thread !== Thread.currentThread() }) {
                    val turn = Turn(taskId, Hangup(), Thread.currentThread(), claimed = true)
                    running.put(taskId, turn)?.let { older -> superseded[older.hangup] = older }
                    return turn.hangup
                }
            }
            handOver(taskId)
        }
    }

    private val claiming = Any()

    private fun turnsOf(taskId: Long): List<Turn> =
        listOfNotNull(running[taskId]) + superseded.values.filter { it.taskId == taskId }

    /** The activity's turn is over, however it ended: the task is free for the next. */
    fun release(taskId: Long, hangup: Hangup) = end(taskId, hangup)

    /** The turn is over, however it ended. Only its own entry is removed. */
    fun close(taskId: Long, hangup: Hangup) {
        // The rounds of a claimed turn are done; the claim lasts until its activity lets go.
        if (running[taskId]?.let { it.claimed && it.hangup === hangup } == true) return
        end(taskId, hangup)
    }

    private fun end(taskId: Long, hangup: Hangup) {
        var closed: Turn? = null
        running.computeIfPresent(taskId) { _, turn -> if (turn.hangup === hangup) null.also { closed = turn } else turn }
        closed?.ended?.countDown()
        // One an older turn's entry had already been replaced by ends here too.
        superseded.remove(hangup)?.ended?.countDown()
    }

    /** Turns hung up by a newer one, kept until they end so a hand-over can wait for them. */
    private val superseded = ConcurrentHashMap<Hangup, Turn>()

    /**
     * Before a turn of [taskId] is taken: hangs up one still running and waits
     * for it to end, so the two never work at once. Temporal writes a turn off
     * at its timeout without stopping it, and the workflow takes the turn again
     * a few seconds later. Throws where the old one has not stopped in time,
     * which fails this attempt and leaves the workflow to take it again later.
     * Issue #129.
     */
    fun handOver(taskId: Long) {
        val older = (listOfNotNull(running[taskId]) + superseded.values.filter { it.taskId == taskId })
            .filter { it.thread !== Thread.currentThread() }
        if (older.isEmpty()) return
        log.warn("Task {} is taken again while a turn of it is still running; that turn is hung up and waited for", taskId)
        older.forEach { it.hangup.hangUp() }
        val seconds = handoverSeconds()
        val until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds)
        older.forEach { turn ->
            val left = until - System.nanoTime()
            if (!turn.ended.await(left.coerceAtLeast(0), java.util.concurrent.TimeUnit.NANOSECONDS)) {
                throw TaskTurnStillRunningException(taskId, seconds)
            }
        }
    }

    /** Stops every turn [taskId] is taking - one taken again beside another included; false where it was taking none. */
    fun hangUp(taskId: Long): Boolean {
        val turns = listOfNotNull(running[taskId]) + superseded.values.filter { it.taskId == taskId }
        turns.forEach { it.hangup.hangUp() }
        return turns.isNotEmpty()
    }

    /**
     * Stops the turn of [taskId] that [thread] is taking, and no other: the
     * activity whose time ran out ends its own turn, never one begun since.
     */
    fun hangUpOn(taskId: Long, thread: Thread): Boolean {
        val turn = (listOfNotNull(running[taskId]) + superseded.values.filter { it.taskId == taskId })
            .firstOrNull { it.thread === thread } ?: return false
        turn.hangup.hangUp()
        return true
    }

    private companion object {
        /** What [io.mszymanski.orknux.server.tuning.Tunable.TASK_TURN_HANDOVER_SECONDS] starts at. */
        const val DEFAULT_HANDOVER_SECONDS = 60L
        val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(TaskHangups::class.java)
    }
}

/** A turn written off is still running past the hand-over: this attempt does not begin beside it. Issue #129. */
class TaskTurnStillRunningException(taskId: Long, seconds: Long) : RuntimeException(
    "Task $taskId still has a turn running ${seconds}s after it was hung up; this one does not start beside it.",
)

/** An attempt Temporal wrote off while it waited for the task: it does not begin a turn nobody will read. #129. */
class TaskTurnWrittenOffException(taskId: Long) : RuntimeException(
    "Task $taskId: this attempt's time ran out while it waited for the turn before it; the attempt after it takes the turn.")
