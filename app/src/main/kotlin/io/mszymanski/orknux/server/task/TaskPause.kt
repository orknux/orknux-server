package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.OffsetDateTime

/** Why a task that is not over is not moving, where the reason is not a person. */
enum class TaskPauseKind {
    /** Its agent is switched off. Held until it is switched on again. */
    AGENT_OFF,

    /** The model it thinks with is switched off. Held until that is switched on again. */
    MODEL_OFF,

    /**
     * The model could not be reached on the last turn - a rate limit, an
     * outage - and the task is waiting to try it again. Nobody has to do
     * anything; it is said so that a wait does not read as work.
     */
    MODEL_UNREACHABLE,
}

/**
 * What is holding a task, in the words a page shows and with what it needs to
 * link to the thing to switch on.
 */
data class TaskPauseView(
    val kind: TaskPauseKind,
    /** A whole sentence fragment: "Worker is switched off". */
    val reason: String,
    val agentId: Long?,
    val agentName: String?,
    val modelId: Long?,
    val modelName: String?,
)

/**
 * Whether a task is paused, and what switching an agent or a model does to the
 * tasks running on it. Issue #40.
 *
 * **Paused is read, not stored.** A task whose agent is switched off has no
 * state of its own saying so: the fact is the agent's `enabled`, and a second
 * copy on the task row is one that says "paused" after somebody switched the
 * agent back on by a door that forgot to clear it. So the status stays what it
 * was - RUNNING, mostly - the loop declines to take a turn while [holding]
 * answers something, and every reader of a task is told the reason through
 * [of]. Nothing here is a migration, and the status machine is as it was.
 *
 * It used to fail instead: [TaskWorker] threw on a switched-off agent and the
 * loop ended the task FAILED, so switching an agent off for ten minutes threw
 * away whatever its tasks had done.
 */
@Component
class TaskPauses(
    private val tasks: TaskRepository,
    private val agents: AgentRepository,
    private val models: LlmModelRepository,
    private val sessions: LlmSessionRecorder,
    /** A provider: the engine reaches the whole agent conversation, and the doors that call this are on the far side of it. */
    private val engine: ObjectProvider<TaskEngine>,
    private val hangups: TaskHangups,
) {

    /**
     * What stops this task taking a turn: its agent or its model switched off.
     *
     * Null for an agent or a model that is gone - that is not a pause, nothing
     * will switch it back on, and [TaskWorker] says so and the task fails as it
     * always did.
     */
    fun holding(task: Task): TaskPauseView? {
        val agent = task.agentId?.let { agents.findByIdOrNull(it) }
        val model = (task.modelId ?: agent?.modelId)?.let { models.findByIdOrNull(it) }
        return when {
            agent != null && !agent.enabled ->
                TaskPauseView(TaskPauseKind.AGENT_OFF, "${agent.name} is switched off", agent.id, agent.name, model?.id, model?.name)

            model != null && !model.enabled ->
                TaskPauseView(TaskPauseKind.MODEL_OFF, "The model ${model.name} is switched off", agent?.id, agent?.name, model.id, model.name)

            else -> null
        }
    }

    /**
     * Why a task that is not over is not moving, for whoever shows one.
     *
     * [holding], and beside it the wait for a model that could not be reached:
     * the loop counts those tries on the row, so a count above nought is a task
     * between two of them.
     */
    fun of(task: Task): TaskPauseView? {
        if (task.status.over) return null
        holding(task)?.let { return it }
        if (task.status != TaskStatus.RUNNING || task.modelRetries == 0) return null

        val agent = task.agentId?.let { agents.findByIdOrNull(it) }
        val model = (task.modelId ?: agent?.modelId)?.let { models.findByIdOrNull(it) }
        return TaskPauseView(
            TaskPauseKind.MODEL_UNREACHABLE,
            "The model ${model?.name ?: "it runs on"} could not be reached, trying again (${task.modelRetries})",
            agent?.id,
            agent?.name,
            model?.id,
            model?.name,
        )
    }

    /**
     * How long to leave a held task before looking again.
     *
     * Closely while the agent was switched off a moment ago - somebody who
     * switches it back on is watching - and slowly afterwards, for the reason
     * a parked task's poll lengthens: on Temporal every look is history, and a
     * task held for a week must not write a week of thirty-second looks. The
     * inline engine does not wait for this: switching on nudges it.
     */
    fun pollFor(task: Task): Duration {
        val since = task.agentId?.let { agents.findByIdOrNull(it) }?.takeIf { !it.enabled }?.lastModifiedAt
        return if (since != null && Duration.between(since, OffsetDateTime.now()) < CLOSE) {
            TaskProperties.POLL_WHILE_WAITING
        } else {
            CLOSE
        }
    }

    /** The tasks not yet over that this agent is doing, oldest first: what switching it off would pause. */
    fun onAgent(agentId: Long): List<Task> =
        tasks.findByAgentIdAndStatusInOrderByIdAsc(agentId, IN_FLIGHT)

    /**
     * An agent was switched on or off: tell its tasks, and set them going again.
     *
     * Called by every door that switches one - the page's toggle and
     * `orknux_set_agent_enabled` - after the row is changed. Off writes a line
     * into each task's log, which is the only thing that has to be done: the
     * loop reads the agent at the top of every turn. On writes the other line
     * and nudges, so the inline engine picks the task up at once rather than
     * at its next look.
     *
     * Answers the tasks it touched, for the audit line and for what a tool
     * tells its caller.
     */
    fun agentSwitched(agent: Agent, enabled: Boolean, by: String): List<Task> {
        val held = onAgent(requireNotNull(agent.id))
        held.forEach { task ->
            // A task whose model is off as well stays held, and is not told otherwise.
            val still = if (enabled) holding(task) else null
            task.sessionId?.let {
                sessions.note(
                    it,
                    when {
                        !enabled -> "The task is paused: ${agent.name} was switched off${signed(by)}. It carries on when ${agent.name} is switched on again."
                        still != null -> "${agent.name} was switched on again${signed(by)}, but the task is still paused: ${still.reason}."
                        else -> "${agent.name} was switched on again${signed(by)}, so the task carries on."
                    },
                )
            }
            if (enabled && still == null) engine.getObject().nudge(requireNotNull(task.id))
            // Off: the turn in flight is cut where it stands, as Stop cuts it, and the loop holds the task (#40).
            if (!enabled) hangups.hangUp(requireNotNull(task.id))
        }
        return held
    }

    /** The same for a model: every task not yet over that thinks with it. */
    fun modelSwitched(modelId: Long, modelName: String, enabled: Boolean, by: String): List<Task> {
        val held = tasks.findByModelIdAndStatusInOrderByIdAsc(modelId, IN_FLIGHT)
        held.forEach { task ->
            val still = if (enabled) holding(task) else null
            task.sessionId?.let {
                sessions.note(
                    it,
                    when {
                        !enabled -> "The task is paused: the model $modelName was switched off${signed(by)}. It carries on when the model is switched on again."
                        still != null -> "The model $modelName was switched on again${signed(by)}, but the task is still paused: ${still.reason}."
                        else -> "The model $modelName was switched on again${signed(by)}, so the task carries on."
                    },
                )
            }
            if (enabled && still == null) engine.getObject().nudge(requireNotNull(task.id))
            if (!enabled) hangups.hangUp(requireNotNull(task.id))
        }
        return held
    }

    private fun signed(by: String) = if (by.isBlank()) "" else " by $by"

    private companion object {
        /** A task that may still take a turn. WAITING counts: answered, it would run on this agent. */
        val IN_FLIGHT = listOf(TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.WAITING)

        /** How long a held task is looked at closely, and how often after that. */
        val CLOSE: Duration = TaskProperties.POLL_WHILE_WAITING.multipliedBy(10)
    }
}
