package io.mszymanski.orknux.server.workflow

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.trigger.TriggerAction
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.server.monitoring.TemporalLinks
import io.mszymanski.orknux.workflow.execution.ExecutionDetailView
import io.mszymanski.orknux.workflow.execution.ExecutionLogLineView
import io.mszymanski.orknux.workflow.execution.ExecutionPage
import io.mszymanski.orknux.workflow.execution.ExecutionService
import io.mszymanski.orknux.workflow.execution.ExecutionStatus
import io.mszymanski.orknux.workflow.execution.ExecutionStepView
import io.mszymanski.orknux.workflow.execution.ExecutionTrigger
import io.mszymanski.orknux.workflow.execution.ExecutionView
import io.mszymanski.orknux.workflow.execution.GraphVersion
import io.mszymanski.orknux.workflow.execution.ResumePoint
import io.mszymanski.orknux.workflow.execution.StartExecutionInput
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller

/**
 * Runs of a workspace's workflows. The execution module carries them out and keeps
 * what each one did; this decides who may look, and joins a run to the workflow
 * definition it came from, which is this module's own.
 */
@Controller
class WorkflowExecutionAPI(
    private val runs: ExecutionService,
    private val edges: WorkflowEdgeRepository,
    private val mapper: tools.jackson.databind.ObjectMapper,
    private val assignments: WorkspaceWorkflowRepository,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val temporal: TemporalLinks,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val pictures: ExecutionPictureRepository,
    /** What a run said out loud, filed against the steps that said it. */
    private val speeches: ExecutionSpeechRepository,
    /** Which trigger fired a connection run, and so which event on which kind of connection. */
    private val triggers: WorkflowTriggerRepository,
    private val connections: WorkspaceConnectionRepository,
    /** Which version a run ran, said against the workflow as it is now. */
    private val publications: WorkflowPublicationRepository,
    private val workflows: WorkflowRepository,
    /** What each step was told to pass, read back for the run page. */
    private val stepRows: io.mszymanski.orknux.workflow.execution.ExecutionStepRepository,
    private val expressions: NodeExpressions,
    /** Where each step's model calls were added up as they were made. */
    private val sessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
) {

    /**
     * What started each of these connection runs, by the trigger that fired it.
     *
     * Read off the trigger rather than written onto the run: the run already
     * keeps which trigger fired it, and the trigger is what knows its connection
     * and its event. A trigger that has since been removed answers nothing, and
     * the run reads as a plain connection run.
     */
    private fun sourcesOf(fired: Collection<Long>): Map<Long, ExecutionSourceView> {
        if (fired.isEmpty()) return emptyMap()
        val found = triggers.findAllById(fired.toSet())
        val types = connections.findAllById(found.mapNotNull { it.connectionId }.toSet())
            .associate { requireNotNull(it.id) to it.type }
        return found.mapNotNull { trigger ->
            val type = trigger.connectionId?.let(types::get) ?: return@mapNotNull null
            val action = trigger.action ?: return@mapNotNull null
            requireNotNull(trigger.id) to ExecutionSourceView(type, action)
        }.toMap()
    }

    /**
     * The fired trigger worth asking about. Only a run recorded as WEBHOOK, which
     * is how a connection event is stored - a value of its own would be one an
     * older jar cannot read after a rollback. Not a re-run, which is MANUAL and
     * keeps the trigger it repeats without having been started by it.
     */
    private fun connectionFired(trigger: ExecutionTrigger, firedTriggerId: Long?): Long? =
        firedTriggerId.takeIf { trigger == ExecutionTrigger.WEBHOOK }

    /** The pictures one run's image nodes drew, oldest first, as the graph shows them. */
    private fun picturesOf(executionId: Long): List<ExecutionPictureView> =
        pictures.findByExecutionIdOrderByDrawnAtAscIdAsc(executionId).map(::ExecutionPictureView)

    /** What one run said out loud, oldest first, as the graph shows them. */
    private fun speechesOf(executionId: Long): List<ExecutionSpeechView> =
        speeches.findByExecutionIdOrderBySpokenAtAscIdAsc(executionId).map(::ExecutionSpeechView)

    @QueryMapping
    fun workspaceExecutions(
        @Argument workspaceId: Long,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument status: ExecutionStatus?,
        @Argument workflowId: Long?,
        @Argument days: Int?,
        @Argument search: String?,
        @Argument order: String?,
        @Argument ascending: Boolean?,
    ): RunPage {
        requireWorkspaceAccess(workspaceId)
        val found = runs.executions(
            workspaceId = workspaceId,
            workflowId = workflowId,
            status = status,
            days = days,
            search = search?.trim()?.ifEmpty { null },
            page = page,
            size = size,
            order = order,
            ascending = ascending,
        )
        val sources = sourcesOf(found.content.mapNotNull { connectionFired(it.trigger, it.firedTriggerId) })
        return RunPage(found, assignedIn(workspaceId), sources)
    }

    /**
     * Every workflow this workspace has runs of, and whether it still lists it.
     *
     * The executions screen filters by workflow, and it used to offer only the
     * workflows the workspace assigns - so a run of a workflow that has since
     * been removed could be scrolled past but never singled out, because the
     * only control that would have singled it out did not know it existed.
     * This is read off the runs, so what the filter offers is what the list
     * actually holds.
     *
     * [ExecutionWorkflowView.assigned] is the part the screen has to say out
     * loud. Without it a removed workflow would sit in the list looking exactly
     * like a live one, which trades a filter that cannot see for a filter that
     * misleads.
     */
    @QueryMapping
    fun executionWorkflows(@Argument workspaceId: Long): List<ExecutionWorkflowView> {
        requireWorkspaceAccess(workspaceId)
        val assigned = assignedIn(workspaceId)
        return runs.workflowsRun(workspaceId).map {
            ExecutionWorkflowView(
                workflowId = it.workflowId,
                name = it.workflowName,
                assigned = it.workflowId in assigned,
            )
        }
    }

    /** What one run did: the graph as it ran, per-node outcome, and its log. */
    @QueryMapping
    fun execution(@Argument id: Long): RunDetailView? {
        val run = runs.execution(id)?.takeIf { access.canSee(it.workspaceId) } ?: return null
        return RunDetailView(
            run,
            edgesOf(run),
            temporal.forExecution(run.id),
            assignments.existsByWorkspaceIdAndWorkflowId(run.workspaceId, run.workflowId),
            picturesOf(run.id),
            speechesOf(run.id),
        ).copy(
            source = connectionFired(run.trigger, run.firedTriggerId)?.let { sourcesOf(listOf(it))[it] },
            version = versionOf(run),
            parameters = parametersOf(run),
        )
    }

    /**
     * What the run's model calls cost: the spend every step's session kept,
     * the sessions those agents asked in turn, and the same for every run a
     * WORKFLOW node called. Read off the sessions rather than the usage
     * report, which is written only while an administrator has tracking on.
     * A session two steps shared is counted once. A step that keeps no session
     * has its spend on itself, and adds that.
     */
    @org.springframework.graphql.data.method.annotation.SchemaMapping(typeName = "ExecutionDetail", field = "cost")
    fun cost(run: RunDetailView): RunCostView {
        val sessionIds = mutableSetOf<Long>()
        val seenRuns = mutableSetOf(run.id)
        var steps = run.steps
        var unkept = java.math.BigDecimal.ZERO
        var unkeptUnpriced = false
        while (steps.isNotEmpty()) {
            steps.mapNotNullTo(sessionIds) { it.sessionId }
            steps.forEach {
                unkept += it.spentCost
                unkeptUnpriced = unkeptUnpriced || it.spentPartlyUnpriced
            }
            val children = steps.mapNotNull { it.childExecutionId }.filter { seenRuns.add(it) }
            steps = children.flatMap { runs.execution(it)?.steps.orEmpty() }
        }
        var level: Collection<Long> = sessionIds.toList()
        while (level.isNotEmpty()) {
            level = sessions.findByParentSessionIdInOrderByIdAsc(level).mapNotNull { it.id }.filter { sessionIds.add(it) }
        }
        val spent = sessions.findAllById(sessionIds)
        val total = spent.fold(unkept) { sum, one -> sum + one.spentCost }
        return RunCostView(
            amount = total.takeIf { it.signum() > 0 }?.stripTrailingZeros()?.toPlainString(),
            partlyUnpriced = unkeptUnpriced || spent.any { it.spentPartlyUnpriced },
            sessions = spent.size,
        )
    }

    /**
     * What each step was handed for its parameters - an agent's prompt and
     * system prompt, an action's arguments - worked out from what the step
     * recorded receiving and what started the run, the way the step worked
     * them out. A step keeps its input and its output and not these, so a run
     * page showed an agent's input as the trigger's payload and its prompt
     * nowhere.
     *
     * Workspace variables are left as written: one may be a secret, and a run
     * page is no place to print it.
     */
    private fun parametersOf(run: ExecutionDetailView): List<StepParameterView> {
        val trigger = expressions.parse(run.input)
        return stepRows.findByExecutionIdOrderByOrderAsc(run.id).flatMap { step ->
            val input = expressions.parse(step.input)
            expressions.mappingsOf(step, withVariables = false).map { (name, binding) ->
                val value = runCatching { expressions.textOf(binding, input, trigger) }.getOrDefault("")
                StepParameterView(
                    nodeKey = step.nodeKey,
                    name = name,
                    value = value.ifBlank { binding.expression },
                    reference = binding.reference,
                    expression = binding.expression,
                )
            }
        }
    }

    /**
     * Which version the run ran, said against the workflow as it is now. A run
     * page draws the graph the run kept, which reads as the workflow on screen
     * in the editor; a run of a version since replaced has to say so loudly, or
     * the difference is found by somebody wondering why a node behaved as it
     * no longer does.
     */
    private fun versionOf(run: ExecutionDetailView): RanVersionView? {
        val draft = run.ranDraft ?: return null
        if (draft) return RanVersionView(draft = true)
        val ran = run.publicationId?.let { publications.findByIdOrNull(it) }
        // Older at the time it ran, and only then: a run of what was newest is not
        // made old by the workflow being edited or published again afterwards.
        val behind = run.ranBehindDraft == true
        return RanVersionView(
            draft = false,
            publicationId = run.publicationId,
            publishedAt = ran?.publishedAt?.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            publishedBy = ran?.publishedBy,
            current = !behind,
            editedSince = behind,
        )
    }

    /**
     * Runs a workflow the workspace has assigned, from the workflows screen.
     *
     * [input] is what the first node is handed, as JSON. A trigger supplies it
     * from whatever fired; a person running a workflow by hand can type it, and
     * leaving it out hands the run nothing.
     */
    @MutationMapping
    fun startExecution(
        @Argument workspaceId: Long,
        @Argument workflowId: Long,
        @Argument input: String?,
    ): RunDetailView {
        requireWorkspaceAccess(workspaceId)
        val started = runs.startExecution(
            StartExecutionInput(
                workspaceId = workspaceId,
                workflowId = workflowId,
                trigger = ExecutionTrigger.MANUAL,
                payload = input?.takeIf { it.isNotBlank() },
            ),
        )
        auditRecorder.record(
            workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Workflow ${started.workflowName} run started",
        )
        return startedView(started)
    }

    /**
     * Runs the workflow again on the same event, with the graph as it stands now.
     *
     * The payload is carried over deliberately. Without it a re-run started from
     * nothing: every reference to the event read blank, so a workflow that answers
     * whoever asked had nobody to answer, and the run looked broken in a way the
     * original was not. Re-running is for trying a changed graph against the
     * thing that happened, which needs the thing that happened.
     *
     * Recorded as [ExecutionTrigger.MANUAL] all the same: a person pressed this,
     * and the run list should not claim Slack sent the message twice.
     */
    @MutationMapping
    fun rerunExecution(@Argument id: Long): RunDetailView {
        val previous = runs.execution(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ExecutionNotFoundException(id)

        val started = runs.startExecution(
            StartExecutionInput(
                workspaceId = previous.workspaceId,
                workflowId = previous.workflowId,
                trigger = ExecutionTrigger.MANUAL,
                payload = previous.input,
                /*
                 * The graph the original ran, not whatever is being edited now.
                 *
                 * The rerun is recorded as manual because a person pressed it,
                 * and manual means the draft - so without this, re-running what
                 * a webhook did would run a graph that webhook never touched.
                 */
                version = if (previous.trigger == ExecutionTrigger.MANUAL) {
                    GraphVersion.DRAFT
                } else {
                    GraphVersion.PUBLISHED
                },
                // So the new run's page can point back at the one somebody
                // pressed re-run on. Nothing else on the row would say: a
                // re-run is manual and carries the earlier input, which
                // describes every hand-started run alike.
                startedFrom = id,
            ),
        )
        return startedView(started)
    }

    /**
     * Asks a running execution to stop. Issue #395.
     *
     * The engine ends it before its next step, or during a wait; a stopped run
     * is terminal and does not resume. Answers with the run as it stands - still
     * running until the engine notices - so a page that polls sees it become
     * stopped. A run that has already ended is left as it is.
     */
    @MutationMapping
    fun stopExecution(@Argument id: Long): RunDetailView {
        val running = runs.execution(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ExecutionNotFoundException(id)
        val stopped = runs.requestStop(id) ?: throw ExecutionNotFoundException(id)
        auditRecorder.record(running.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Run #$id was asked to stop")
        return startedView(stopped)
    }

    /**
     * Runs the workflow again from one of its steps, carrying what the earlier
     * run had produced by the time it got there.
     *
     * Re-running everything is often not an option. A run that failed at the
     * last node of six had to redo the five that worked, and for a node that
     * sends a message, files a ticket or takes a payment, redoing it is not a
     * repeat but a second occurrence - so the safe thing to do with a fixed
     * node was nothing. This starts at the node and goes on to the end; the
     * steps ahead of it appear as what they were, marked as carried over.
     *
     * The refusals are the execution module's, and they are refusals rather
     * than best guesses on purpose: a step that never ran, a graph redrawn
     * since so the node is gone, an answer the earlier run did not record.
     * Starting a run that quietly reads blank where the earlier one read a
     * channel is worse than being told it cannot be done.
     */
    @MutationMapping
    fun rerunExecutionStep(@Argument id: Long, @Argument nodeKey: String): RunDetailView {
        val previous = runs.execution(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ExecutionNotFoundException(id)

        val started = runs.startExecution(
            StartExecutionInput(
                workspaceId = previous.workspaceId,
                workflowId = previous.workflowId,
                trigger = ExecutionTrigger.MANUAL,
                payload = previous.input,
                // The graph the original ran, for the reason rerunExecution
                // gives: a person pressed this, so it is recorded as manual,
                // and manual would otherwise mean the draft.
                version = if (previous.trigger == ExecutionTrigger.MANUAL) {
                    GraphVersion.DRAFT
                } else {
                    GraphVersion.PUBLISHED
                },
                resumeFrom = ResumePoint(executionId = id, nodeKey = nodeKey),
                startedFrom = id,
            ),
        )
        return startedView(started)
    }

    /**
     * A run that has just been started, as the detail screen wants it.
     *
     * Whether the workspace lists the workflow is asked rather than assumed:
     * re-running is offered on any run this workspace can see, and one of those
     * is a run of a workflow the workspace has since removed.
     */
    private fun startedView(started: ExecutionDetailView): RunDetailView =
        RunDetailView(
            started,
            edgesOf(started),
            temporal.forExecution(started.id),
            assignments.existsByWorkspaceIdAndWorkflowId(started.workspaceId, started.workflowId),
            picturesOf(started.id),
            speechesOf(started.id),
        )

    /**
     * The edges the run was planned with - the graph it ran, beside the copy of
     * its nodes it keeps. Read off the workflow as it is now, an old run was
     * drawn with today's wiring: a version published since, or a draft being
     * edited, showed on a run that never had it. A run from before the edges
     * were kept has only the definition to be drawn from.
     */
    private fun edgesOf(run: ExecutionDetailView): List<WorkflowEdgeView> {
        val kept = run.plannedEdges?.let { runCatching { mapper.readTree(it) }.getOrNull() }
            ?: return edges.findByWorkflowId(run.workflowId).map(::WorkflowEdgeView)
        // Read field by field: the app's mapper does not bind a Kotlin constructor.
        return kept.toList().mapNotNull { edge: tools.jackson.databind.JsonNode ->
            val source = edge.path("source").takeIf { it.isString }?.stringValue() ?: return@mapNotNull null
            val target = edge.path("target").takeIf { it.isString }?.stringValue() ?: return@mapNotNull null
            WorkflowEdgeView(
                source = source,
                target = target,
                branch = edge.path("branch").takeIf { it.isString }?.stringValue()
                    ?.let { name -> EdgeBranch.entries.firstOrNull { it.name == name } },
                option = edge.path("option").takeIf { it.isString }?.stringValue(),
            )
        }
    }

    /** The workflow definitions this workspace lists, as one set for a page of rows. */
    private fun assignedIn(workspaceId: Long): Set<Long> =
        assignments.findByWorkspaceId(workspaceId).mapNotNull { it.workflow.id }.toSet()

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }
}

/**
 * One picture an image node drew, as the run graph shows it.
 *
 * The bytes are served by [ExecutionPictureAPI]; this carries the link and what
 * is needed to draw and name it. [nodeKey] is which step drew it, so the graph
 * shows each picture under the node that made it. Issue #333.
 */
/** What a run's model calls cost, in dollars as the models' prices are kept. */
data class RunCostView(
    /** Null when nothing priced was spent. */
    val amount: String?,
    /** Some call's model had no price, so [amount] is part of the whole. */
    val partlyUnpriced: Boolean,
    /** How many sessions it was added up over. */
    val sessions: Int,
)

data class ExecutionPictureView(
    val id: Long,
    val nodeKey: String,
    val url: String,
    /** What it was drawn from, its alt text. */
    val prompt: String,
    val filename: String,
    val contentType: String,
) {
    constructor(picture: ExecutionPicture) : this(
        id = requireNotNull(picture.id),
        nodeKey = picture.nodeKey,
        url = "/api/execution-pictures/${requireNotNull(picture.id)}",
        prompt = picture.prompt,
        filename = picture.filename,
        contentType = picture.contentType,
    )
}

/**
 * One row of the executions list: what the module recorded, plus whether this
 * workspace still lists the workflow the run names.
 *
 * The flag is here rather than left to the screen because the screen cannot
 * work it out. A row carries the workflow's id and the name it had when the run
 * started, and nothing about the id says whether the workspace assigns it.
 */
data class RunView(
    val id: Long,
    val workflowId: Long,
    val workflowName: String,
    val status: ExecutionStatus,
    val trigger: ExecutionTrigger,
    /** For a run an event on a connection started, which connection and event; null otherwise. */
    val source: ExecutionSourceView?,
    val startedAt: String,
    val finishedAt: String?,
    val durationSeconds: Int?,
    val stoppedReason: String?,
    /**
     * False for a run of a workflow this workspace has removed. Such a run is
     * kept and still opens; what it cannot do is lead anywhere, which is why
     * the row has to say so rather than offer a link into nothing.
     */
    val workflowAssigned: Boolean,
) {
    constructor(run: ExecutionView, assigned: Set<Long>, sources: Map<Long, ExecutionSourceView> = emptyMap()) : this(
        id = run.id,
        workflowId = run.workflowId,
        workflowName = run.workflowName,
        status = run.status,
        trigger = run.trigger,
        source = run.firedTriggerId?.takeIf { run.trigger == ExecutionTrigger.WEBHOOK }?.let(sources::get),
        startedAt = run.startedAt,
        finishedAt = run.finishedAt,
        durationSeconds = run.durationSeconds,
        stoppedReason = run.stoppedReason,
        workflowAssigned = run.workflowId in assigned,
    )
}

/** A page of [RunView], with the module's paging carried straight through. */
data class RunPage(
    val content: List<RunView>,
    val page: Int,
    val size: Int,
    val totalElements: Int,
    val totalPages: Int,
) {
    constructor(page: ExecutionPage, assigned: Set<Long>, sources: Map<Long, ExecutionSourceView> = emptyMap()) : this(
        content = page.content.map { RunView(it, assigned, sources) },
        page = page.page,
        size = page.size,
        totalElements = page.totalElements,
        totalPages = page.totalPages,
    )
}

/**
 * A workflow the executions list can be filtered by: one this workspace has
 * runs of, whether or not it still lists it.
 */
data class ExecutionWorkflowView(
    val workflowId: Long,
    /** The name its most recent run recorded, which for a removed one is all there is. */
    val name: String,
    /** False for one the workspace has removed; the filter says so rather than pretending. */
    val assigned: Boolean,
)

/** A run as the detail screen wants it: what the module recorded, plus the edges. */
data class RunDetailView(
    val id: Long,
    val workspaceId: Long,
    val workflowId: Long,
    val workflowName: String,
    val status: ExecutionStatus,
    val trigger: ExecutionTrigger,
    val startedAt: String,
    val finishedAt: String?,
    val durationSeconds: Int?,
    /** Why the run stopped, when it stopped badly. */
    val error: String?,
    /**
     * The node that ended the run early and what it said, when a condition
     * decided there was nothing further to do. Null for a run that went all the
     * way through — which is the difference this makes visible.
     */
    val stoppedAtNodeKey: String?,
    val stoppedReason: String?,
    /**
     * The run this one was started from, when somebody re-ran an earlier one -
     * the whole of it, or from one of its steps. Null for a run nobody re-ran,
     * which is what keeps the field worth showing when it is there.
     */
    val startedFrom: Long?,
    /** The run whose Workflow node started this one; null for every run nothing called. */
    val parentExecutionId: Long? = null,
    val steps: List<ExecutionStepView>,
    val edges: List<WorkflowEdgeView>,
    val logs: List<ExecutionLogLineView>,
    /**
     * Where Temporal's own screen for this run is, when there is one.
     *
     * What is here is what each node did; what is there is every attempt behind
     * it. Null when Temporal is off, or running without an interface to send
     * anybody to.
     */
    val temporalUrl: String? = null,
    /**
     * Whether this workspace still lists the workflow this run named. False for
     * a run whose workflow has been removed - the run is untouched, but there
     * is no editor to send anybody to, and the page says that instead.
     */
    val workflowAssigned: Boolean = true,
    /**
     * The pictures the run's image nodes drew, keyed to their steps by
     * [ExecutionPictureView.nodeKey] so the graph shows each under the node that
     * drew it. Empty for a run with no image node, and for one still under way.
     * Issue #333.
     */
    val pictures: List<ExecutionPictureView> = emptyList(),
    /**
     * What the run said out loud, keyed to their steps by
     * [ExecutionSpeechView.nodeKey] so the graph plays each under the node that
     * said it. Empty for a run that spoke nothing. Issue #264.
     */
    val speeches: List<ExecutionSpeechView> = emptyList(),
    /** For a run an event on a connection started, which connection and event; null otherwise. */
    val source: ExecutionSourceView? = null,
    /** Which version of the workflow it ran, as it started; null on runs from before that was kept. */
    val version: RanVersionView? = null,
    /** What each step was handed for its parameters; see [WorkflowExecutionAPI.parametersOf]. */
    val parameters: List<StepParameterView> = emptyList(),
    /** What the run returned; see [io.mszymanski.orknux.workflow.execution.WorkflowExecution.output]. */
    val output: String? = null,
) {
    constructor(
        run: ExecutionDetailView,
        edges: List<WorkflowEdgeView>,
        temporalUrl: String?,
        workflowAssigned: Boolean,
        pictures: List<ExecutionPictureView>,
        speeches: List<ExecutionSpeechView>,
    ) : this(
        id = run.id,
        workspaceId = run.workspaceId,
        workflowId = run.workflowId,
        workflowName = run.workflowName,
        status = run.status,
        trigger = run.trigger,
        startedAt = run.startedAt,
        finishedAt = run.finishedAt,
        durationSeconds = run.durationSeconds,
        error = run.error,
        stoppedAtNodeKey = run.stoppedAtNodeKey,
        stoppedReason = run.stoppedReason,
        startedFrom = run.startedFrom,
        parentExecutionId = run.parentExecutionId,
        steps = run.steps,
        edges = edges,
        logs = run.logs,
        temporalUrl = temporalUrl,
        workflowAssigned = workflowAssigned,
        pictures = pictures,
        speeches = speeches,
        output = run.output,
    )
}

/** One parameter of one step, as the step was handed it. */
data class StepParameterView(
    val nodeKey: String,
    val name: String,
    val value: String,
    val reference: Boolean,
    /** As written on the node: the text, or the field a reference reads. */
    val expression: String,
)

/**
 * Which copy of its workflow a run ran, as it stood when the run started.
 * [editedSince] (and [current] false) is a publication run while the draft had
 * unpublished changes: an older version than the one being edited then.
 */
data class RanVersionView(
    val draft: Boolean,
    val publicationId: Long? = null,
    val publishedAt: String? = null,
    val publishedBy: String? = null,
    val current: Boolean = true,
    val editedSince: Boolean = false,
    /** When the publication that replaced it was made, where one has. */
    val newestPublishedAt: String? = null,
)

/**
 * What started a run an event on a connection started: the kind of connection
 * and the event, so the run says "Slack mention" rather than only "Connection".
 */
data class ExecutionSourceView(
    val connectionType: ConnectionType,
    val action: TriggerAction,
)

/** One thing a run said out loud, as the run graph plays it. */
data class ExecutionSpeechView(
    val id: Long,
    /** Which step said it, so the graph plays it under that node. */
    val nodeKey: String,
    /** Where the bytes are served: an `<audio src>` and the download. */
    val url: String,
    /** The words it read, because audio cannot be read at a glance. */
    val said: String,
    val filename: String,
    val contentType: String,
) {
    constructor(speech: ExecutionSpeech) : this(
        id = requireNotNull(speech.id),
        nodeKey = speech.nodeKey,
        url = "/api/executions/speech/${requireNotNull(speech.id)}",
        said = speech.said,
        filename = speech.filename,
        contentType = speech.contentType,
    )
}

class ExecutionNotFoundException(val id: Long) : RuntimeException("No execution with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

