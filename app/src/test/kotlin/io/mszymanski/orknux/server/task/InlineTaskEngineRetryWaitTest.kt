package io.mszymanski.orknux.server.task

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.time.Duration
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger

/**
 * A turn parked over a model that could not be reached is tried again after the wait it gave, not at once.
 *
 * Its row stays RUNNING, and the worker hands a RUNNING task straight back when it lets go - so the task's
 * log said "trying again in 30 s, 60 s, 120 s, 240 s, 300 s" while all seven calls reached the model within
 * a second (cross-testing 1.7.1-rc.8, issue #58).
 */
class InlineTaskEngineRetryWaitTest {
    private val loop = mock(TaskLoop::class.java)
    private val tasks = mock(TaskRepository::class.java)
    private val engine = InlineTaskEngine(loop, tasks, TaskProperties(), TaskShutdown())
    private val turns = AtomicInteger()

    init {
        `when`(tasks.inState(anyList())).thenReturn(emptyList())
        `when`(tasks.findById(anyLong())).thenReturn(
            Optional.of(Task(workspaceId = 1, title = "t", prompt = "p", createdBy = "alice", turnsAllowed = 10, secondsAllowed = 600, status = TaskStatus.RUNNING)),
        )
        `when`(loop.advance(anyLong())).thenAnswer {
            turns.incrementAndGet()
            TaskTurn.Parked(Duration.ofSeconds(1), retry = true)
        }
        engine.start()
    }

    @AfterEach
    fun stop() = engine.stop()

    @Test
    fun `a retry parked for a second is taken again after it, not at once`() {
        engine.begin(TASK)
        Thread.sleep(600)
        assertThat(turns.get()).describedAs("turns taken within 0.6 s of a park for 1 s").isEqualTo(1)
        Thread.sleep(1_000)
        assertThat(turns.get()).describedAs("turns taken by 1.6 s").isEqualTo(2)
    }

    /**
     * The sweep that recovers tasks nobody holds looks while a worker holds this one, and finding it held is no
     * news: the retry still waits its second. It was remembered as a nudge and retried at once (server Codex).
     */
    @Test
    fun `a sweep that finds the task held does not cut the retry's wait short`() {
        val swept = java.util.concurrent.CountDownLatch(1)
        // doAnswer, not when(): re-stubbing with when() calls the stub above, which counts a turn of its own.
        org.mockito.Mockito.doAnswer {
            if (turns.incrementAndGet() == 1) {
                engine.recover(TASK)
                swept.countDown()
            }
            TaskTurn.Parked(Duration.ofSeconds(1), retry = true)
        }.`when`(loop).advance(anyLong())
        turns.set(0)
        engine.begin(TASK)
        swept.await(2, java.util.concurrent.TimeUnit.SECONDS)
        Thread.sleep(600)
        assertThat(turns.get()).describedAs("turns taken within 0.6 s, a sweep having looked during the first").isEqualTo(1)
    }

    private companion object {
        const val TASK = 7L
    }
}
