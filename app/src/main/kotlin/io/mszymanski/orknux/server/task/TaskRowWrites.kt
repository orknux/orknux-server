package io.mszymanski.orknux.server.task

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Writes a turn's own copy of a task row, unless the task ended while the turn
 * ran.
 *
 * A turn loads its task when it begins and saves that copy as it goes. A Stop
 * committed in between used to be written over: task 88 on 2026-12-22 read
 * Stopped, then Running, then Done. Checking the row first and saving after is
 * not enough either - a Stop can land between the two - so the check holds the
 * row until the save commits. Issue #129.
 */
@Component
class TaskRowWrites(private val tasks: TaskRepository) {

    /** Saves [task] and answers true, or leaves the row alone and answers false where it is over. */
    @Transactional
    fun saveIfGoing(task: Task): Boolean {
        val id = task.id ?: return false
        if (tasks.holdGoing(id, OVER) == 0) return false
        tasks.save(task)
        return true
    }

    private companion object {
        val OVER = TaskStatus.entries.filter { it.over }
    }
}
