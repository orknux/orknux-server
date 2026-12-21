package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.time.Duration
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class InlineTaskEngineRetryRaceTest {
    @Test
    fun `a failed worker cannot replace the next turns park with a shorter retry`() {
        val loop = mock(TaskLoop::class.java)
        val tasks = mock(TaskRepository::class.java)
        val tuning = mock(Tuning::class.java)
        `when`(tuning[Tunable.TASK_FAILURE_RETRY_SECONDS]).thenReturn(1)
        `when`(tasks.inState(anyList())).thenReturn(emptyList())
        val engine = InlineTaskEngine(loop, tasks, TaskProperties(), TaskShutdown(), tuning = tuning)
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parked = CountDownLatch(1)
        val early = CountDownLatch(1)
        val reads = AtomicInteger()
        val turns = AtomicInteger()
        fun snapshot(status: TaskStatus) = Task(workspaceId = 1, title = "test", prompt = "test", createdBy = "alice",
            turnsAllowed = 10, secondsAllowed = 600, status = status)
        `when`(tasks.findById(7L)).thenAnswer {
            if (reads.incrementAndGet() == 1) {
                firstRead.countDown()
                check(release.await(10, SECONDS))
                Optional.of(snapshot(TaskStatus.RUNNING))
            } else {
                parked.countDown()
                Optional.of(snapshot(TaskStatus.WAITING))
            }
        }
        `when`(loop.advance(7L)).thenAnswer {
            when (turns.incrementAndGet()) {
                1 -> error("first turn failed")
                // Counted here: a parked task's row is no longer read when its worker lets go (#58), which is
                // where this test used to hear that the newer turn had parked.
                2 -> { parked.countDown(); TaskTurn.Parked(Duration.ofDays(1)) }
                else -> { early.countDown(); TaskTurn.Over }
            }
        }
        engine.start()
        try {
            engine.begin(7L)
            assertThat(firstRead.await(5, SECONDS)).isTrue()
            engine.nudge(7L)
            // The newer turn has parked and its wake is on the clock before the failed worker is let go: the
            // count is told inside advance, before the wake is set, so wait for the wake itself (server Codex).
            assertThat(parked.await(5, SECONDS)).isTrue()
            val by = System.currentTimeMillis() + 5_000
            while (engine.queued() < 1 && System.currentTimeMillis() < by) Thread.sleep(10)
            assertThat(engine.queued()).describedAs("the newer turn's wake, before the failed worker lets go").isEqualTo(1)
            release.countDown()
            assertThat(parked.await(5, SECONDS)).isTrue()
            assertThat(early.await(3, SECONDS)).isFalse()
            assertThat(turns.get()).isEqualTo(2)
        } finally {
            release.countDown()
            engine.stop()
        }
    }
}
