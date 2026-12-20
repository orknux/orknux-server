package io.mszymanski.orknux.server.task

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger

/**
 * A turn that throws is tried again after a pause, not at once.
 *
 * The worker looks at the row once more after letting a task go, and a task
 * still RUNNING is handed straight back - which closes the window a nudge
 * could fall into. After a turn that threw, the row is still RUNNING too, so a
 * turn that throws every time was resubmitted in a tight loop: a thread
 * spinning for good (found reviewing the 1.7.1 integration, 2026-12-20).
 */
class InlineTaskEngineFailureTest {

    private val loop = mock(TaskLoop::class.java)
    private val tasks = mock(TaskRepository::class.java)
    private val engine = InlineTaskEngine(loop, tasks, TaskProperties(), TaskShutdown())
    private val turns = AtomicInteger()

    init {
        `when`(tasks.inState(anyList())).thenReturn(emptyList())
        `when`(tasks.findById(anyLong())).thenReturn(Optional.of(Task(workspaceId = 1, title = "t", prompt = "p", createdBy = "alice", turnsAllowed = 10, secondsAllowed = 600, status = TaskStatus.RUNNING)))
        `when`(loop.advance(anyLong())).thenAnswer {
            turns.incrementAndGet()
            throw IllegalStateException("a turn that always fails")
        }
        engine.start()
    }

    @AfterEach
    fun stop() = engine.stop()

    @Test
    fun `a turn that throws is not taken again at once`() {
        engine.begin(TASK)
        Thread.sleep(1_500)
        assertThat(turns.get()).describedAs("turns taken in 1.5 s by a task whose turn always throws").isEqualTo(1)
    }

    private companion object {
        const val TASK = 7L
    }
}
