package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.reset
import org.mockito.stubbing.Answer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.test.context.support.WithMockUser
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A task mid-turn when the application stops carries on when it starts again.
 * Issue #28.
 *
 * On 2026-12-20 production was restarted for an upgrade, and three tasks whose
 * last line was a minute old read Working for an hour and never took another
 * turn. What carries a task is a thread and a pool, and both die with the
 * context - so the context is stopped here, with a turn in flight, and started
 * again, which is what an upgrade does to everything but the database.
 *
 * [TaskLoop] is stood in for, as in [TaskSweepTest]: it is where a worker reads
 * the task, so it is where what the worker did is written down. The context,
 * its lifecycle, the engine and its pool are what is deployed. Run on both
 * databases by the suite's own switch.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskRestartTest(
    @Autowired val context: ConfigurableApplicationContext,
    @Autowired val loop: TaskLoop,
    @Autowired val engine: InlineTaskEngine,
    @Autowired val shutdown: TaskShutdown,
    @Autowired val tasks: TaskRepository,
    @Autowired val requests: TaskRequestRepository,
    @Autowired val grants: TaskGrantRepository,
    @Autowired val messages: TaskMessageRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0
    private var modelId: Long = 0

    /** Every task a worker was handed, in order. */
    private val worked = CopyOnWriteArrayList<Long>()

    /** Counted down when the first turn is in flight. */
    private val inTurn = CountDownLatch(1)

    /** What that turn waits on, so it is still going when the context stops. */
    private val never = CountDownLatch(1)

    @BeforeEach
    fun start() {
        grants.deleteAll()
        messages.deleteAll()
        requests.deleteAll()
        tasks.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "restart")).id)
        modelId = model()
        worked.clear()
        reset(loop)
    }

    @AfterEach
    fun release() {
        never.countDown()
        if (!context.isRunning) context.start()
    }

    /**
     * The first turn is cut off by the stop and leaves its row RUNNING; the
     * second, after the start, is taken from that row and finishes the task.
     */
    @Test
    fun `a task mid-turn when the context stops is taken up again when it starts`() {
        val id = running()
        doAnswer(
            Answer<TaskTurn> { call ->
                val task = call.getArgument<Long>(0)
                worked += task
                if (worked.size == 1) {
                    inTurn.countDown()
                    // Held until the stop interrupts it, as a model call in flight is.
                    runCatching { never.await(HELD, TimeUnit.SECONDS) }
                    TaskTurn.Working
                } else {
                    tasks.findByIdOrNull(task)?.let {
                        it.status = TaskStatus.DONE
                        tasks.save(it)
                    }
                    TaskTurn.Over
                }
            },
        ).`when`(loop).advance(anyLong())

        engine.nudge(id)
        assertThat(inTurn.await(HANDED_OVER, TimeUnit.SECONDS)).describedAs("a turn is in flight").isTrue()

        context.stop()
        assertThat(tasks.findByIdOrNull(id)?.status).describedAs("the stop left the row as it was").isEqualTo(TaskStatus.RUNNING)
        context.start()

        assertThat(awaitDone(id)).describedAs("the task took another turn after the restart").isTrue()
        assertThat(worked).describedAs("one turn lost to the stop, one taken after").containsExactly(id, id)
    }

    /** What is said once the stop begins is not the model's doing. */
    @Test
    fun `the engine says it is stopping before it interrupts anything`() {
        context.stop()
        assertThat(shutdown.stopping).isTrue()
        context.start()
        assertThat(shutdown.stopping).isFalse()
    }

    private fun awaitDone(id: Long): Boolean {
        val until = System.currentTimeMillis() + HANDED_OVER * 1000
        while (System.currentTimeMillis() < until) {
            if (tasks.findByIdOrNull(id)?.status == TaskStatus.DONE) return true
            Thread.sleep(POLL)
        }
        return false
    }

    /** A task as a turn cut off by a restart leaves it: RUNNING, started a minute ago. */
    private fun running(): Long = requireNotNull(
        tasks.save(
            Task(
                workspaceId = workspaceId,
                title = "Cut off",
                prompt = "Carry on",
                modelId = modelId,
                status = TaskStatus.RUNNING,
                createdBy = "alice",
                startedAt = OffsetDateTime.now().minusMinutes(1),
                turnsAllowed = 10,
                secondsAllowed = 600,
            ),
        ).id,
    )

    private fun model(): Long {
        val provider = providers.save(
            ModelProvider(workspaceId = workspaceId, name = "Nowhere", endpoint = "http://nowhere.invalid"),
        )
        return requireNotNull(
            models.save(LlmModel(providerId = requireNotNull(provider.id), name = "Stub", modelId = "stub")).id,
        )
    }

    @TestConfiguration
    class RecordingLoop {

        @Bean
        @Primary
        fun restartingTaskLoop(): TaskLoop = mock(TaskLoop::class.java)
    }

    private companion object {
        const val HANDED_OVER = 15L
        const val HELD = 60L
        const val POLL = 50L
    }
}
