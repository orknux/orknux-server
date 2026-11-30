package io.mszymanski.orknux.server.workflow

import org.springframework.data.domain.Pageable
import org.springframework.data.domain.PageImpl
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.server.workspace.pageRequest
import io.mszymanski.orknux.server.trigger.TriggerType
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import io.mszymanski.orknux.server.trigger.sixField
import io.mszymanski.orknux.workflow.execution.ExecutionService
import io.mszymanski.orknux.workflow.execution.ExecutionStatus
import org.springframework.scheduling.support.CronExpression
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import org.springframework.data.domain.Page
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional

/**
 * What a list of workflows is ordered by.
 *
 * Three, and they are the three questions somebody asks of this screen: what is
 * this one called, when did it last do anything, and is it switched on. Next
 * run is deliberately not among them - it is not a stored anything, it is the
 * soonest of however many cron expressions the workflow's trigger nodes point
 * at, worked out in this process a row at a time. Ordering by it would mean
 * parsing every schedule in the workspace on every page load and then paging in
 * memory, which is a different kind of list from the one this is.
 */
enum class WorkflowOrder {
    NAME,
    DESCRIPTION,
    LAST_RUN,
    NEXT_RUN,
    UPDATED,
    ENABLED,
}

@Controller
class WorkflowAPI(
    private val workflows: WorkflowRepository,
    private val assignments: WorkspaceWorkflowRepository,
    private val runs: ExecutionService,
    private val nodes: WorkflowNodeRepository,
    private val edges: WorkflowEdgeRepository,
    private val triggers: WorkflowTriggerRepository,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val recycleBin: io.mszymanski.orknux.server.recyclebin.RecycleBin? = null,
) {

    @QueryMapping
    fun workspaceWorkflows(
        @Argument workspaceId: Long,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument order: WorkflowOrder?,
        @Argument ascending: Boolean?,
        /** What to look for in the name and the description, or null for all of them. */
        @Argument search: String?,
        /** Whether the hidden workflows are listed too; they are not unless asked for. Issue #659. */
        @Argument showHidden: Boolean?,
    ): WorkspaceWorkflowPage {
        requireWorkspaceAccess(workspaceId)
        val paged = pageRequest(page, size, sortBy(order, ascending))
        val looking = search?.trim().orEmpty()
        val all = showHidden == true
        val find = { asked: Pageable ->
            when {
                looking.isEmpty() && all -> assignments.findByWorkspaceId(workspaceId, asked)
                looking.isEmpty() -> assignments.findByWorkspaceIdAndWorkflowHiddenFalse(workspaceId, asked)
                all -> assignments.searching(workspaceId, looking, asked)
                else -> assignments.searchingShown(workspaceId, looking, asked)
            }
        }
        // A workflow that is switched off is not started by the clock, so
        // promising a next run would be the list stating the very thing the
        // switch has just stopped from happening.
        val nextOf = { assignment: WorkspaceWorkflow ->
            nextRunOf(requireNotNull(assignment.workflow.id)).takeIf { assignment.enabled }
        }

        if (order == WorkflowOrder.NEXT_RUN) return byNextRun(workspaceId, paged, ascending != false, find, nextOf)

        return WorkspaceWorkflowPage(find(paged)) { assignment ->
            lastRunOf(workspaceId, requireNotNull(assignment.workflow.id)) to nextOf(assignment)
        }
    }

    /**
     * Ordered by the next run, which no column holds: it is the soonest of the
     * cron expressions a workflow's trigger nodes instance, worked out at the
     * moment of asking. So the whole list is read, each one's next run worked
     * out, and the page cut from it here rather than by the database. A
     * workspace holds tens of workflows, not thousands.
     *
     * Nothing scheduled is "never", the latest there is: last going up, and
     * first going down, so that pressing the heading again turns the list
     * round. Kept last both ways - as a workflow never run is for the last
     * run - it did not: with two scheduled for the same hour, the press
     * changed nothing anyone could see.
     */
    private fun byNextRun(
        workspaceId: Long,
        paged: Pageable,
        ascending: Boolean,
        find: (Pageable) -> Page<WorkspaceWorkflow>,
        nextOf: (WorkspaceWorkflow) -> String?,
    ): WorkspaceWorkflowPage {
        val everything = find(Pageable.unpaged(Sort.by(Sort.Order.asc("workflow.name").ignoreCase()))).content
            .map { it to nextOf(it) }
        val (scheduled, unscheduled) = everything.partition { it.second != null }
        val soonest = compareBy<Pair<WorkspaceWorkflow, String?>> { OffsetDateTime.parse(it.second).toInstant() }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.first.workflow.name }
        val upwards = scheduled.sortedWith(soonest) + unscheduled
        val ordered = if (ascending) upwards else upwards.asReversed()
        val from = (paged.pageNumber.toLong() * paged.pageSize).coerceAtMost(ordered.size.toLong()).toInt()
        val slice = ordered.subList(from, (from + paged.pageSize).coerceAtMost(ordered.size))
        val next = slice.associate { (assignment, nextRun) -> assignment.id to nextRun }
        return WorkspaceWorkflowPage(PageImpl(slice.map { it.first }, paged, ordered.size.toLong())) { assignment ->
            lastRunOf(workspaceId, requireNotNull(assignment.workflow.id)) to next[assignment.id]
        }
    }

    /** Creates the definition and assigns it to the workspace in one step. */
    @MutationMapping
    @Transactional
    fun createWorkflow(@Argument input: CreateWorkflowInput): WorkspaceWorkflowView {
        val name = input.name.trim()
        if (name.isEmpty()) throw WorkflowNameInvalidException()
        requireWorkspaceAccess(input.workspaceId)
        if (assignments.existsByWorkspaceIdAndWorkflowName(input.workspaceId, name)) throw WorkflowNameTakenException(name)

        val workflow = workflows.save(Workflow(name = name, description = input.description?.trim()?.ifEmpty { null }))
        val assignment = assignments.save(WorkspaceWorkflow(workspaceId = input.workspaceId, workflow = workflow, enabled = true))
        auditRecorder.record(input.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Workflow $name created")
        return WorkspaceWorkflowView(assignment)
    }

    /**
     * The same workflow again, under another name, to change without risking the
     * one that works.
     *
     * A workflow is the one thing here somebody edits *while it is in use*, and
     * the way to try a change safely was to redraw it node by node. So this
     * copies the graph whole: every node with its settings, its mappings and
     * where it sits, and every edge with the branch it leaves by.
     *
     * **The copy is a draft, whatever the original was.** That is what makes it
     * safe to copy a workflow with triggers on it: an event runs the published
     * copy, and this has never been published, so nothing starts it until
     * somebody says so. The triggers themselves are pointed at, not copied -
     * two workflows may name one trigger, and duplicating the trigger would be
     * a second webhook path nobody asked for.
     *
     * The name is the caller's, or *(copy)* with a number after it when that is
     * taken too. Workflow names are unique within a workspace, so a duplicate
     * that refused on the name would refuse on exactly the press somebody makes
     * twice.
     *
     * Nothing else is carried: not the publications, which belong to the
     * workflow that was published, and not the runs, which are history and
     * happened to the original.
     */
    @MutationMapping
    @Transactional
    fun duplicateWorkflow(@Argument id: Long, @Argument name: String?): WorkspaceWorkflowView {
        val assignment = assignments.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw WorkflowNotFoundException(id)

        val source = assignment.workflow
        val sourceId = requireNotNull(source.id)
        val wanted = name?.trim()?.ifEmpty { null }
        if (name != null && wanted == null) throw WorkflowNameInvalidException()
        if (wanted != null && assignments.existsByWorkspaceIdAndWorkflowName(assignment.workspaceId, wanted)) {
            throw WorkflowNameTakenException(wanted)
        }

        val copy = workflows.save(
            Workflow(name = wanted ?: freeName(assignment.workspaceId, source.name), description = source.description),
        )
        val copyId = requireNotNull(copy.id)

        nodes.saveAll(nodes.findByWorkflowId(sourceId).map { it.copyInto(copyId) })
        edges.saveAll(edges.findByWorkflowId(sourceId).map { it.copyInto(copyId) })

        val made = assignments.save(
            WorkspaceWorkflow(workspaceId = assignment.workspaceId, workflow = copy, enabled = assignment.enabled),
        )
        auditRecorder.record(
            assignment.workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Workflow ${source.name} duplicated as ${copy.name}",
        )
        return WorkspaceWorkflowView(made)
    }

    /**
     * "Triage (copy)", or the first number after it that is free.
     *
     * Counted rather than made unique with a timestamp or an id, because the
     * name is what somebody reads in a list. A second copy of one workflow is
     * *(copy 2)*, which says what it is; a name with a number of the machine's
     * choosing in it says only that the machine was here.
     */
    private fun freeName(workspaceId: Long, from: String): String {
        val first = "$from (copy)"
        if (!assignments.existsByWorkspaceIdAndWorkflowName(workspaceId, first)) return first
        var at = 2
        while (assignments.existsByWorkspaceIdAndWorkflowName(workspaceId, "$from (copy $at)")) at += 1
        return "$from (copy $at)"
    }

    /** Backs the workflow settings form. A name is checked free within its own workspace. */
    @MutationMapping
    @Transactional
    fun updateWorkflow(@Argument id: Long, @Argument input: UpdateWorkflowInput): WorkspaceWorkflowView {
        val name = input.name.trim()
        if (name.isEmpty()) throw WorkflowNameInvalidException()

        val assignment = assignments.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw WorkflowNotFoundException(id)

        val workflow = assignment.workflow
        val previousName = workflow.name
        if (name != previousName && assignments.existsByWorkspaceIdAndWorkflowName(assignment.workspaceId, name)) {
            throw WorkflowNameTakenException(name)
        }

        workflow.name = name
        workflow.description = input.description?.trim()?.ifEmpty { null }

        if (name != previousName) {
            auditRecorder.record(
                assignment.workspaceId,
                WorkspaceAuditCategory.WORKFLOW,
                "Workflow $previousName renamed to $name",
            )
        } else {
            auditRecorder.record(assignment.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Workflow $name updated")
        }
        return WorkspaceWorkflowView(assignment)
    }

    /**
     * Keeps a workflow off the list, or puts it back. What the research
     * workflows are seeded as; anybody who may edit one may show it. Issue #659.
     */
    @MutationMapping
    @Transactional
    fun setWorkflowHidden(@Argument id: Long, @Argument hidden: Boolean): WorkspaceWorkflowView {
        val assignment = assignments.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw WorkflowNotFoundException(id)
        assignment.workflow.hidden = hidden
        auditRecorder.record(
            assignment.workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Workflow ${assignment.workflow.name} ${if (hidden) "hidden" else "shown"}",
        )
        return WorkspaceWorkflowView(assignment)
    }

    @MutationMapping
    @Transactional
    fun setWorkflowEnabled(@Argument id: Long, @Argument enabled: Boolean): WorkspaceWorkflowView {
        val assignment = assignments.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw WorkflowNotFoundException(id)
        assignment.enabled = enabled
        auditRecorder.record(
            assignment.workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Workflow ${assignment.workflow.name} ${if (enabled) "enabled" else "disabled"}",
        )
        return WorkspaceWorkflowView(assignment)
    }

    /**
     * Takes a workflow off its workspace and into the recycle bin.
     *
     * Only the assignment goes here. The definition - the graph, what was
     * published, its triggers, its runs - stays as it is while the bin holds
     * it, so putting it back is assigning it again and nothing has to be
     * rebuilt; it is deleted for good when its bin entry is, by hand or by age.
     */
    @MutationMapping
    @Transactional
    fun removeWorkflow(@Argument id: Long): Boolean {
        val assignment = assignments.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        recycleBin?.bin(assignment)
        assignments.delete(assignment)
        auditRecorder.record(
            assignment.workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Workflow ${assignment.workflow.name} removed from this workspace",
        )
        return true
    }

    /** Admins pass for every workspace; everyone else needs the workspace's LDAP role. */
    /** The workflows list shows where each one last got to, so a run is visible here. */
    /**
     * The order the page asked for, worked out here rather than in the page.
     *
     * By name, ascending, when nothing is said - which is what this list has
     * always done, and what somebody reading a column of names expects.
     *
     * Every order ends with the name, because the other two do not tell rows
     * apart: `enabled` has two values, and a workspace where nothing has run
     * has one value for the last run as well. Without the tiebreak the rows
     * within a group come back in whatever order the database felt like, and
     * that order is free to differ between one page and the next - so a row can
     * appear on both pages, or on neither.
     */
    private fun sortBy(order: WorkflowOrder?, ascending: Boolean?): Sort {
        // Ascending unless told otherwise: absent has to keep meaning A to Z.
        val direction = if (ascending == false) Sort.Direction.DESC else Sort.Direction.ASC
        val byName = Sort.Order(direction, "workflow.name").ignoreCase()
        return when (order ?: WorkflowOrder.NAME) {
            WorkflowOrder.NAME -> Sort.by(byName)
            /*
             * A workflow nobody has ever run is the oldest there is, not the
             * newest - which is where a database left to itself puts a null
             * when the order is descending. So newest first ends with the
             * never-run, and the other way round starts with them: pressing the
             * heading again turns the whole list round, names included. Kept
             * last both ways, a second press over a list of mostly never-run
             * workflows changed nothing anyone could see.
             */
            WorkflowOrder.LAST_RUN -> Sort.by(
                Sort.Order(direction, "lastRunAt").let { if (direction == Sort.Direction.DESC) it.nullsLast() else it.nullsFirst() },
                Sort.Order(direction, "workflow.name").ignoreCase(),
            )
            // One with none goes last either way round, as a workflow never run does.
            WorkflowOrder.DESCRIPTION -> Sort.by(
                Sort.Order(direction, "workflow.description").ignoreCase().nullsLast(),
                Sort.Order(Sort.Direction.ASC, "workflow.name").ignoreCase(),
            )
            // Not changed since this was kept is the oldest, as never run is: last going down, first going up.
            WorkflowOrder.UPDATED -> Sort.by(
                Sort.Order(direction, "workflow.updatedAt").let { if (direction == Sort.Direction.DESC) it.nullsLast() else it.nullsFirst() },
                Sort.Order(direction, "workflow.name").ignoreCase(),
            )
            // Cut from the whole list in byNextRun; this is only what the page request carries.
            WorkflowOrder.NEXT_RUN -> Sort.by(byName)
            WorkflowOrder.ENABLED -> Sort.by(
                Sort.Order(direction, "enabled"),
                Sort.Order(Sort.Direction.ASC, "workflow.name").ignoreCase(),
            )
        }
    }

    private fun lastRunOf(workspaceId: Long, workflowId: Long): LastRunView? =
        runs.lastExecution(workspaceId, workflowId)?.let {
            LastRunView(
                executionId = it.id,
                status = it.status,
                startedAt = it.startedAt,
                durationSeconds = it.durationSeconds,
            )
        }

    /**
     * The soonest a scheduled trigger will start this workflow.
     *
     * A workflow is planned because one of its trigger nodes instances a
     * scheduled definition, so this asks the graph rather than the schedule: a
     * definition nobody instances starts nothing, and should promise nothing.
     */
    private fun nextRunOf(workflowId: Long): String? {
        val triggerIds = nodes.findByWorkflowId(workflowId).mapNotNull { it.triggerId }.distinct()
        if (triggerIds.isEmpty()) return null

        val now = OffsetDateTime.now()
        return triggers.findAllById(triggerIds)
            .filter { it.enabled && it.type == TriggerType.SCHEDULED }
            .mapNotNull { trigger ->
                val cron = trigger.cron ?: return@mapNotNull null
                val zone = runCatching { ZoneId.of(trigger.timezone ?: "UTC") }.getOrDefault(ZoneId.of("UTC"))
                runCatching { CronExpression.parse(sixField(cron)) }.getOrNull()
                    ?.next(now.atZoneSameInstant(zone).toOffsetDateTime())
            }
            .minOrNull()
            ?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }
}

data class CreateWorkflowInput(
    val workspaceId: Long,
    val name: String,
    val description: String? = null,
)

data class UpdateWorkflowInput(
    val name: String,
    val description: String? = null,
)

data class WorkspaceWorkflowView(
    val id: Long,
    val workflowId: Long,
    val name: String,
    val description: String?,
    val enabled: Boolean,
    /** Kept off the list unless "Show hidden" is ticked. Issue #659. */
    val hidden: Boolean = false,
    /** Where the workflow last got to; null until it has run. */
    val lastRun: LastRunView? = null,
    /**
     * When the clock will start it next, from the scheduled triggers its nodes
     * instance. Null when nothing schedules it — most workflows.
     */
    val nextRun: String? = null,
    /** When the workflow was last changed, ISO-8601; null where that predates its being kept. */
    val updatedAt: String? = null,
) {
    constructor(assignment: WorkspaceWorkflow, lastRun: LastRunView? = null, nextRun: String? = null) : this(
        id = requireNotNull(assignment.id),
        workflowId = requireNotNull(assignment.workflow.id),
        name = assignment.workflow.name,
        description = assignment.workflow.description,
        enabled = assignment.enabled,
        hidden = assignment.workflow.hidden,
        lastRun = lastRun,
        nextRun = nextRun,
        updatedAt = assignment.workflow.updatedAt?.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )
}

/** The most recent run of a workflow, as the workflows list shows it. */
data class LastRunView(
    val executionId: Long,
    val status: ExecutionStatus,
    /** ISO-8601 offset date-time. */
    val startedAt: String,
    val durationSeconds: Int?,
)

data class WorkspaceWorkflowPage(
    val content: List<WorkspaceWorkflowView>,
    val page: Int,
    val size: Int,
    val totalElements: Int,
    val totalPages: Int,
) {
    constructor(
        page: Page<WorkspaceWorkflow>,
        runs: (WorkspaceWorkflow) -> Pair<LastRunView?, String?>,
    ) : this(
        content = page.content.map { assignment ->
            val (lastRun, nextRun) = runs(assignment)
            WorkspaceWorkflowView(assignment, lastRun, nextRun)
        },
        page = page.number,
        size = page.size,
        totalElements = page.totalElements.toInt(),
        totalPages = page.totalPages,
    )
}

class WorkflowNotFoundException(val id: Long) : RuntimeException("No workflow assignment with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

class WorkflowNameTakenException(val name: String) :
    RuntimeException("A workflow named \"$name\" already exists"), Refusal {

    override val arguments get() = mapOf("name" to name)
}

class WorkflowNameInvalidException : RuntimeException("A workflow name is required")

class WorkflowNotAssignedException(val workspaceId: Long, val workflowId: Long) :
    RuntimeException("Workflow $workflowId is not assigned to workspace $workspaceId"), Refusal {

    override val arguments get() = mapOf("workspaceId" to workspaceId, "workflowId" to workflowId)
}

