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
    fun `a stop reaches both turns of a task taken again beside each other`() {
        val (_, first) = openElsewhere(TASK)
        val (_, second) = openElsewhere(TASK)

        assertThat(hangups.hangUp(TASK)).isTrue()

        assertThat(first.hungUp).describedAs("the turn replaced among the hang-ups").isTrue()
        assertThat(second.hungUp).isTrue()
    }

    @Test
    fun `a turn ending does not take the place of the other`() {
        val (_, first) = openElsewhere(TASK)
        val (_, second) = openElsewhere(TASK)
        hangups.close(TASK, second)

        assertThat(hangups.hangUp(TASK)).describedAs("the first is still there to stop").isTrue()
        assertThat(first.hungUp).isTrue()
    }

    @Test
    fun `a turn whose time ran out hangs up itself and never another`() {
        val (firstThread, first) = openElsewhere(TASK)
        val (_, second) = openElsewhere(TASK)

        assertThat(hangups.hangUpOn(TASK, firstThread)).isTrue()
        assertThat(first.hungUp).isTrue()
        assertThat(second.hungUp).isFalse()
    }

    @Test
    fun `a turn taken again waits for the one still running to end`() {
        val (_, first) = openElsewhere(TASK)
        val ended = java.util.concurrent.atomic.AtomicBoolean()
        val closer = Thread {
            while (!first.hungUp) Thread.sleep(5)
            Thread.sleep(100)
            ended.set(true)
            hangups.close(TASK, first)
        }
        closer.start()

        hangups.handOver(TASK)

        assertThat(ended.get()).describedAs("the old turn had ended before the hand-over returned").isTrue()
    }

    @Test
    fun `other tasks are not touched`() {
        val (_, one) = openElsewhere(TASK)
        openElsewhere(TASK + 1)
        hangups.hangUp(TASK + 1)

        assertThat(one.hungUp).isFalse()
    }

    private companion object {
        const val TASK = 88L
    }
}
