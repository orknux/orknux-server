package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.agent.AgentNodeRunner
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.trigger.TriggerType
import io.mszymanski.orknux.server.trigger.WorkflowTrigger
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import io.mszymanski.orknux.server.workflow.MappingMode
import io.mszymanski.orknux.server.workflow.NodeKind
import io.mszymanski.orknux.server.workflow.NodeMapping
import io.mszymanski.orknux.server.workflow.Workflow
import io.mszymanski.orknux.server.workflow.WorkflowEdge
import io.mszymanski.orknux.server.workflow.WorkflowEdgeRepository
import io.mszymanski.orknux.server.workflow.WorkflowNode
import io.mszymanski.orknux.server.workflow.WorkflowNodeRepository
import io.mszymanski.orknux.server.workflow.WorkflowRepository
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflow
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import org.springframework.stereotype.Component

/** A workflow the feeds' picker offers, and whether it returns anything a feed could read. */
data class FeedWorkflowView(val workflowId: Long, val name: String, val returnsOutput: Boolean)

/**
 * The workflow half of a feed: which workflows could feed one, and the
 * template a new one starts from.
 *
 * The template is three nodes, because that is the smallest thing that is a
 * feed: a schedule that starts it, an agent that finds or writes the items, and
 * the agent's answer marked as the workflow's output. It is drawn as rows, the
 * way the research modes are, rather than through an import envelope: a
 * template is something somebody publishes on the Templates page, and this is
 * the shape the feeds page needs whether or not anybody published anything.
 */
@Component
class FeedWorkflows(
    private val workflows: WorkflowRepository,
    private val assignments: WorkspaceWorkflowRepository,
    private val nodes: WorkflowNodeRepository,
    private val edges: WorkflowEdgeRepository,
    private val triggers: WorkflowTriggerRepository,
    private val agents: AgentRepository,
) {

    /** The workspace's workflows, those that return something first. */
    fun choices(workspaceId: Long): List<FeedWorkflowView> {
        val assigned = assignments.findByWorkspaceId(workspaceId).filterNot { it.workflow.hidden }
        val returning = nodes.findByWorkflowIdInAndWorkflowOutputTrue(assigned.mapNotNull { it.workflow.id }).map { it.workflowId }.toSet()
        return assigned
            .map { FeedWorkflowView(requireNotNull(it.workflow.id), it.workflow.name, it.workflow.id in returning) }
            .sortedWith(compareByDescending<FeedWorkflowView> { it.returnsOutput }.thenBy { it.name.lowercase() })
    }

    /** The workspace's workflows' names by id, for a source to say which it reads. */
    fun names(workspaceId: Long): Map<Long, String> =
        assignments.findByWorkspaceId(workspaceId).associate { requireNotNull(it.workflow.id) to it.workflow.name }

    fun nameTaken(workspaceId: Long, name: String): Boolean = assignments.existsByWorkspaceIdAndWorkflowName(workspaceId, name)

    /** Whether [workflowId] is one of [workspaceId]'s. */
    fun assigned(workspaceId: Long, workflowId: Long): WorkspaceWorkflow? = assignments.findByWorkspaceIdAndWorkflowId(workspaceId, workflowId)

    /**
     * Draws the template under [name]: a schedule every morning, an agent
     * asked for the items as JSON, its answer the workflow's output. The agent
     * is the workspace's first that can answer, or none - the editor then says
     * the node needs one, which is where somebody will be looking.
     */
    fun create(workspaceId: Long, name: String, topic: String?): WorkspaceWorkflow {
        val workflow = workflows.save(Workflow(name = name, description = "Finds news for the feeds page, on a schedule."))
        val workflowId = requireNotNull(workflow.id)
        val assignment = assignments.save(WorkspaceWorkflow(workspaceId = workspaceId, workflow = workflow, enabled = true))
        val schedule = triggers.save(
            WorkflowTrigger(
                workspaceId = workspaceId,
                workflowId = workflowId,
                name = "Every morning",
                type = TriggerType.SCHEDULED,
                cron = SCHEDULE,
            ),
        )
        val agent = agents.findByWorkspaceId(workspaceId, org.springframework.data.domain.Sort.by("name")).firstOrNull { it.enabled && it.modelId != null }
        nodes.save(
            WorkflowNode(
                workflowId = workflowId,
                nodeKey = SCHEDULE_KEY,
                kind = NodeKind.TRIGGER,
                name = "Every morning",
                triggerId = schedule.id,
                positionX = 0.0,
                positionY = 0.0,
            ),
        )
        nodes.save(
            WorkflowNode(
                workflowId = workflowId,
                nodeKey = AGENT_KEY,
                kind = NodeKind.AGENT,
                name = "Find the news",
                agentId = agent?.id,
                outputName = OUTPUT_NAME,
                positionX = SPACING,
                positionY = 0.0,
                workflowOutput = true,
                mappings = mutableListOf(
                    NodeMapping(name = AgentNodeRunner.PROMPT, expression = promptFor(topic), mode = MappingMode.VALUE),
                ),
            ).also {
                // Its answer is the list, whole; a list handed on in pieces is a list read in pieces.
                it.streamOutput = false
            },
        )
        edges.save(WorkflowEdge(workflowId = workflowId, sourceKey = SCHEDULE_KEY, targetKey = AGENT_KEY))
        return assignment
    }

    private fun promptFor(topic: String?): String {
        val about = topic?.trim()?.ifEmpty { null } ?: "the subject this feed is about (write it here)"
        return """
            Find today's most important news about $about.

            Answer with JSON only - no sentence before or after it - as an array of items, newest first:
            [{"title": "...", "link": "https://...", "summary": "one or two sentences", "published": "2026-01-31T08:00:00Z", "author": "..."}]
            Every item needs a title; give the link to the original wherever there is one.
        """.trimIndent()
    }

    companion object {
        /** Seven every morning, in the server's zone until somebody sets the trigger's own. */
        const val SCHEDULE = "0 7 * * *"
        const val SCHEDULE_KEY = "schedule"
        const val AGENT_KEY = "find"
        const val OUTPUT_NAME = "items"
        private const val SPACING = 260.0
    }
}
