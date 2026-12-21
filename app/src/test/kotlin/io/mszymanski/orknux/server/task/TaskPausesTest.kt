package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyCollection
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.ObjectProvider
import java.util.Optional

/**
 * Switching an agent or a model on is what sets its tasks going again: the
 * engine is nudged, once per task that nothing else is still holding. Issue #40.
 *
 * Against stand-ins, because what is pinned is who is told, and an engine that
 * is told is [InlineTaskEngineWakeTest]'s. [TaskPauseTest] has the rest, on a
 * real database: what the loop answers, and what the API and the log say.
 */
class TaskPausesTest {

    private val tasks = mock(TaskRepository::class.java)
    private val agents = mock(AgentRepository::class.java)
    private val models = mock(LlmModelRepository::class.java)
    private val sessions = mock(LlmSessionRecorder::class.java)
    private val engine = mock(TaskEngine::class.java)

    @Suppress("UNCHECKED_CAST")
    private val engines = mock(ObjectProvider::class.java) as ObjectProvider<TaskEngine>

    private val hangups = TaskHangups()

    private val pauses = TaskPauses(tasks, agents, models, sessions, engines, hangups)

    private val agent = Agent(id = AGENT, workspaceId = 1, name = "Worker", type = AgentType.LLM, modelId = MODEL)
    private val model = LlmModel(id = MODEL, providerId = 1, name = "Stub", modelId = "stub")

    init {
        `when`(engines.getObject()).thenReturn(engine)
        `when`(agents.findById(AGENT)).thenReturn(Optional.of(agent))
        `when`(models.findById(MODEL)).thenReturn(Optional.of(model))
        `when`(tasks.findByAgentIdAndStatusInOrderByIdAsc(anyLong(), anyCollection())).thenReturn(listOf(task(7), task(8)))
        `when`(tasks.findByModelIdAndStatusInOrderByIdAsc(anyLong(), anyCollection())).thenReturn(listOf(task(7), task(8)))
    }

    @Test
    fun `switching an agent off nudges nothing, and names the tasks it holds`() {
        agent.enabled = false

        val held = pauses.agentSwitched(agent, enabled = false, by = "alice")

        assertThat(held.map { it.id }).containsExactly(7L, 8L)
        verify(engine, never()).nudge(anyLong())
        verify(sessions).note(
            70L,
            "The task is paused: Worker was switched off by alice. It carries on when Worker is switched on again.",
        )
    }

    /**
     * Off cuts the turn in flight, as Stop does: a busy task's turn is dozens of rounds, and a pause read only
     * at the top of the next one let it work on for minutes under "Paused". Issue #40.
     */
    @Test
    fun `switching an agent off cuts the turn its tasks are taking`() {
        val inFlight = hangups.open(7L)
        agent.enabled = false

        pauses.agentSwitched(agent, enabled = false, by = "alice")

        assertThat(inFlight.hungUp).isTrue()
    }

    @Test
    fun `switching an agent on nudges every task it was holding`() {
        val resumed = pauses.agentSwitched(agent, enabled = true, by = "alice")

        assertThat(resumed.map { it.id }).containsExactly(7L, 8L)
        verify(engine).nudge(7L)
        verify(engine).nudge(8L)
        verify(sessions).note(80L, "Worker was switched on again by alice, so the task carries on.")
    }

    @Test
    fun `switching an agent on nudges nothing while the model is still off`() {
        model.enabled = false

        pauses.agentSwitched(agent, enabled = true, by = "alice")

        verify(engine, never()).nudge(anyLong())
        verify(sessions).note(
            70L,
            "Worker was switched on again by alice, but the task is still paused: The model Stub is switched off.",
        )
    }

    @Test
    fun `switching a model on nudges the tasks thinking with it, and off nudges nothing`() {
        model.enabled = false
        pauses.modelSwitched(MODEL, "Stub", enabled = false, by = "")
        verify(engine, never()).nudge(anyLong())
        // Nobody's name where there is nobody: a sweep, a tool with no person behind it.
        verify(sessions).note(
            70L,
            "The task is paused: the model Stub was switched off. It carries on when the model is switched on again.",
        )

        model.enabled = true
        pauses.modelSwitched(MODEL, "Stub", enabled = true, by = "alice")
        verify(engine).nudge(7L)
        verify(engine).nudge(8L)
    }

    private fun task(id: Long) = Task(
        id = id,
        workspaceId = 1,
        title = "Task $id",
        prompt = "Task $id",
        agentId = AGENT,
        modelId = MODEL,
        status = TaskStatus.RUNNING,
        sessionId = id * 10,
        createdBy = "alice",
        turnsAllowed = 10,
        secondsAllowed = 600,
    )

    private companion object {
        const val AGENT = 3L
        const val MODEL = 5L
    }
}
