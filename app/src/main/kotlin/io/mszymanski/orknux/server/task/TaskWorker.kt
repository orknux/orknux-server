package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.agent.Chattiness
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/**
 * Who a task's turn is put to, and what that worker may reach.
 *
 * A task reaches exactly what its agent was granted, plus whatever a person has
 * approved for this task and nothing else. That is the whole of the security
 * answer and it is deliberately the narrow one: the issue's wording ("with all
 * necessary tools available") invites a task that can do more than a chat can,
 * and a loop that runs for an hour unattended is the last place to widen what an
 * agent may do. What a task *can* do that a chat cannot is keep going without
 * anybody there - not reach further.
 *
 * The widening is done by building a detached copy of the agent rather than by
 * threading an overlay through every class that reads a grant. That keeps the
 * rule in one function that can be read in one sitting, and it means
 * [io.mszymanski.orknux.server.chat.AgentTools] and everything under it goes on
 * asking the question it already asks - "what is this agent allowed" - with no
 * second answer to keep in step.
 *
 * **The copy is never saved.** It carries the real agent's id because what it
 * does is recorded against that agent, and it must not reach a repository: it holds
 * grants nobody gave the agent. Nothing here hands it to one, and nothing
 * should.
 */
@Component
class TaskWorker(
    private val agents: AgentRepository,
    private val models: LlmModelRepository,
    private val grants: TaskGrantRepository,
) {

    /**
     * The agent that will take this task's next turn, widened by what has been
     * approved for it.
     *
     * @throws TaskNotRunnableException when the agent or the model it needs is
     *   no longer there. Said rather than substituted: which model a task runs
     *   on changes what it costs and what it answers.
     */
    fun of(task: Task): Working {
        val taskId = requireNotNull(task.id)
        val approved = grants.findByTaskIdOrderByGrantedAtAscIdAsc(taskId)

        val agent = task.agentId?.let {
            agents.findByIdOrNull(it) ?: throw TaskNotRunnableException("The agent that had this task is gone")
        }
        if (agent != null && !agent.enabled) {
            throw TaskNotRunnableException("${agent.name} is switched off")
        }

        val modelId = task.modelId
            ?: agent?.modelId
            ?: throw TaskNotRunnableException("This task has no model to think with")
        val model = models.findByIdOrNull(modelId)
            ?: throw TaskNotRunnableException("The model this task ran on is gone")

        return Working(widened(task, agent, model.name, modelId, approved), modelId)
    }

    /**
     * The worker as the model sees it: an agent's grants plus the approvals.
     *
     * A task given a bare model gets an agent that exists only for this call,
     * named after the model and granted nothing. It is a coherent starting
     * point rather than a special case downstream: it has the three tools every
     * task has, it can ask for anything else, and whoever approves is approving
     * for a worker that began with nothing.
     */
    private fun widened(
        task: Task,
        agent: Agent?,
        modelName: String,
        modelId: Long,
        approved: List<TaskGrant>,
    ): Agent {
        val held = approved.map { it.capability }.toSet()
        fun named(capability: TaskCapability) =
            approved.filter { it.capability == capability }.mapNotNull { it.subject }

        /*
         * Every field of the agent, then the approvals on top. The copy used to
         * name the fields it carried, and so left the rest behind without a
         * word: a task's agent had no connections, secrets, variables or
         * subagents, ignored its own round limit, tool cap and reasoning
         * effort, and was handed skills the agent had switched off. An agent
         * granted a Prometheus connection found none in a task and asked a
         * person for what it already held. [TaskWorkerTest] lists every field.
         */
        return Agent(
            id = agent?.id,
            workspaceId = task.workspaceId,
            name = agent?.name ?: modelName,
            type = AgentType.LLM,
            description = agent?.description,
            systemPrompt = agent?.systemPrompt,
            enabled = true,
            modelId = modelId,
            memoryShare = agent?.memoryShare,
            maxRounds = agent?.maxRounds,
            maxSubagentsAtOnce = agent?.maxSubagentsAtOnce,
            // The task's own, settled when it was started; a task from before that was kept takes the agent's.
            reasoningEffort = when (val chosen = task.reasoningEffort) {
                null -> agent?.reasoningEffort
                Task.DEFAULT_EFFORT -> null
                else -> chosen
            },
            chattiness = agent?.chattiness ?: Chattiness.MEDIUM,
            maxTools = agent?.maxTools,
            orknuxAccess = agent?.orknuxAccess == true || TaskCapability.ORKNUX in held,
            // Whether it may ask is the agent's; a task asks through its own request either way.
            mayAskForTools = agent?.mayAskForTools ?: true,
            // The boxes it may use come with it, and the labels approved for this task with them.
            boxLabelsText = merged(agent?.boxLabels, named(TaskCapability.BOX)).joinToString("\n").ifEmpty { null },
            mcpServers = merged(agent?.mcpServers, named(TaskCapability.MCP_SERVER)),
            memoryCatalogs = merged(agent?.memoryCatalogs, named(TaskCapability.MEMORY_CATALOG)),
            skillCatalogs = merged(agent?.skillCatalogs, named(TaskCapability.SKILL_CATALOG)),
            secretCatalogs = agent?.secretCatalogs?.toMutableList() ?: mutableListOf(),
            variableCatalogs = agent?.variableCatalogs?.toMutableList() ?: mutableListOf(),
            recipeVariables = agent?.recipeVariables?.toMutableList() ?: mutableListOf(),
            // Its boxes come with it, and so does how it sees their recipes.
            recipeMarks = agent?.recipeMarks?.toMutableList() ?: mutableListOf(),
            hiddenSkills = agent?.hiddenSkills?.toMutableList() ?: mutableListOf(),
            requiredSkills = agent?.requiredSkills?.toMutableList() ?: mutableListOf(),
            embeddedSkills = agent?.embeddedSkills?.toMutableList() ?: mutableListOf(),
            tools = merged(agent?.tools, named(TaskCapability.TOOL)),
            requiredTools = agent?.requiredTools?.toMutableList() ?: mutableListOf(),
            // What the agent switched off stays off in a task - built-ins and orknux_* tools alike.
            hiddenTools = agent?.hiddenTools?.toMutableList() ?: mutableListOf(),
            blockedTools = agent?.blockedTools?.toMutableList() ?: mutableListOf(),
            connections = agent?.connections?.toMutableList() ?: mutableListOf(),
            agents = agent?.agents?.toMutableList() ?: mutableListOf(),
            advisors = agent?.advisors?.toMutableList() ?: mutableListOf(),
            maxAdvisorQuestions = agent?.maxAdvisorQuestions ?: 3,
            icon = agent?.icon,
            // The task's own turn, which asks through task_request_permission; see Agent.workingOnTask.
            workingOnTask = task.id,
        )
    }

    /**
     * The agent's own list with the approvals added, each name once.
     *
     * A grant is a name, so approving something the agent already had is not an
     * error and not a second entry - it is somebody approving what was already
     * true, which happens when a tool was granted between the ask and the
     * answer.
     */
    private fun merged(held: List<String>?, approved: List<String>): MutableList<String> =
        (held.orEmpty() + approved).distinct().toMutableList()

    /** The worker and the model it thinks with, which the loop needs both of. */
    data class Working(val agent: Agent, val modelId: Long)
}
