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
class TaskHangups {

    private val running = ConcurrentHashMap<Long, Turn>()

    /** One turn: its hang-up, and the thread taking it, which is what names a turn from outside. */
    private class Turn(val hangup: Hangup, val thread: Thread)

    /**
     * A turn of [taskId] begins on this thread: the hang-up its rounds listen to.
     *
     * An older turn of the same task still running is hung up here. There is
     * only ever meant to be one, and the second is the workflow taking a turn
     * again that Temporal wrote off - its timeout ran out - while the first was
     * still inside a model call: task 88 on 2026-12-22 ran two copies of one
     * turn into one session for half an hour. Issue #129.
     */
    fun open(taskId: Long): Hangup {
        val turn = Turn(Hangup(), Thread.currentThread())
        running.put(taskId, turn)?.let { older ->
            log.warn("Task {} began a turn while an earlier one was still running; the earlier one is hung up", taskId)
            older.hangup.hangUp()
        }
        return turn.hangup
    }

    /** The turn is over, however it ended. Only its own entry is removed. */
    fun close(taskId: Long, hangup: Hangup) {
        running.computeIfPresent(taskId) { _, turn -> turn.takeUnless { it.hangup === hangup } }
    }

    /** Stops whatever turn [taskId] is taking; false where it was not taking one. */
    fun hangUp(taskId: Long): Boolean {
        val turn = running[taskId] ?: return false
        turn.hangup.hangUp()
        return true
    }

    /**
     * Stops the turn of [taskId] that [thread] is taking, and no other: the
     * activity whose time ran out ends its own turn, never one begun since.
     */
    fun hangUpOn(taskId: Long, thread: Thread): Boolean {
        val turn = running[taskId]?.takeIf { it.thread === thread } ?: return false
        turn.hangup.hangUp()
        return true
    }

    private companion object {
        val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(TaskHangups::class.java)
    }
}
