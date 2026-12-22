package io.mszymanski.orknux.server.task

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CompletableFuture

/**
 * One task is one turn at a time. Task 88 on 2026-12-22 ran two copies of one
 * turn into one session for half an hour: Temporal wrote the first off when its
 * timeout ran out and the workflow took the turn again, while the first was still
 * inside a model call. Issue #129.
 */
class TaskHangupsTest {

    private val hangups = TaskHangups()

    /** Opens a turn of [taskId] on a thread of its own, as a second activity attempt does. */
    private fun openElsewhere(taskId: Long): Pair<Thread, io.mszymanski.orknux.connector.model.Hangup> {
        val opened = CompletableFuture<io.mszymanski.orknux.connector.model.Hangup>()
        val thread = Thread { opened.complete(hangups.open(taskId)) }
        thread.start()
        return thread to opened.join()
    }

    @Test
    fun `a second turn of the same task hangs up the first`() {
        val (_, first) = openElsewhere(TASK)
        val (_, second) = openElsewhere(TASK)

        assertThat(first.hungUp).describedAs("the turn written off").isTrue()
        assertThat(second.hungUp).describedAs("the turn taken again").isFalse()
    }

    @Test
    fun `the first turn ending does not take the second one's place`() {
        val (_, first) = openElsewhere(TASK)
        val (_, second) = openElsewhere(TASK)
        hangups.close(TASK, first)

        assertThat(hangups.hangUp(TASK)).describedAs("the second is still there to stop").isTrue()
        assertThat(second.hungUp).isTrue()
    }

    @Test
    fun `a turn whose time ran out hangs up itself and never a turn begun since`() {
        val (firstThread, _) = openElsewhere(TASK)
        val (secondThread, second) = openElsewhere(TASK)

        assertThat(hangups.hangUpOn(TASK, firstThread)).describedAs("the first is no longer the running turn").isFalse()
        assertThat(second.hungUp).isFalse()
        assertThat(hangups.hangUpOn(TASK, secondThread)).isTrue()
        assertThat(second.hungUp).isTrue()
    }

    @Test
    fun `other tasks are not touched`() {
        val (_, one) = openElsewhere(TASK)
        openElsewhere(TASK + 1)

        assertThat(one.hungUp).isFalse()
    }

    private companion object {
        const val TASK = 88L
    }
}
