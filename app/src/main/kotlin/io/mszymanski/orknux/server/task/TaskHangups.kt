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

    private val running = ConcurrentHashMap<Long, Hangup>()

    /** A turn of [taskId] begins: the hang-up its rounds listen to. */
    fun open(taskId: Long): Hangup = Hangup().also { running[taskId] = it }

    /** The turn is over, however it ended. Only its own entry is removed. */
    fun close(taskId: Long, hangup: Hangup) {
        running.remove(taskId, hangup)
    }

    /** Stops whatever turn [taskId] is taking; false where it was not taking one. */
    fun hangUp(taskId: Long): Boolean {
        val hangup = running[taskId] ?: return false
        hangup.hangUp()
        return true
    }
}
