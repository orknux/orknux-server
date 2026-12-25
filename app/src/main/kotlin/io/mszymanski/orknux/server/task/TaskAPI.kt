package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.IssueNotFoundException
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.SessionSpendView
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.sortBy
import org.springframework.data.domain.PageRequest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.format.DateTimeFormatter

/**
 * Reading tasks, starting one, and deciding what a parked one asked for.
 *
 * The event log is not here. A task's log is an LLM session, so the page reads
 * it through `llmSessionEvents` — the query the Sessions screen already uses —
 * and this hands over the session's id. A second transcript query would be a
 * second thing to keep in step with a screen that already draws one.
 *
 * Visible to whoever can see the workspace, like the agents whose work these
 * are. A task is asked for by its own id, so the check happens on the task's
 * workspace and not on one the caller names.
 */
@Controller
class TaskAPI(
    private val tasks: TaskRepository,
    private val requests: TaskRequestRepository,
    private val sessions: LlmSessionRepository,
    private val events: LlmSessionEventRepository,
    private val service: TaskService,
    private val issues: IssueRepository,
    private val fromIssues: IssueTaskStarter,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val views: TaskViews,
    private val pauses: TaskPauses,
    transactions: PlatformTransactionManager,
) {
    private val writing = TransactionTemplate(transactions)

    /**
     * The columns this list can be put in the order of. Issue #358.
     *
     * Started is the fallback and reads newest first, which is what a list of
     * tasks has always been. "Doing it" is the agent or the model a task was
     * handed to, and which of the two it is decides where the name comes from -
     * so ordering by it orders by the id of whichever one it holds, which groups
     * a workspace's tasks by who is doing them without pretending to be
     * alphabetical.
     */
    private val TASK_ORDERS = mapOf(
        "TASK" to listOf("title"),
        "DOING" to listOf("agentId", "modelId", "createdAt"),
        "STATE" to listOf("status", "createdAt"),
        "TURNS" to listOf("turnsSpent", "createdAt"),
        "STARTED" to listOf("createdAt", "id"),
    )

    @QueryMapping
    @Transactional(readOnly = true)
    fun workspaceTasks(
        @Argument workspaceId: Long,
        @Argument status: TaskStatus?,
        @Argument page: Int?,
        @Argument size: Int?,
        /** What to look for in the title, or null for every task. */
        @Argument search: String?,
        @Argument order: String?,
        @Argument ascending: Boolean?,
        /** Only tasks this agent is doing, or null for every agent's. */
        @Argument agentId: Long? = null,
    ): TaskPageView {
        access.requireVisible(workspaceId)
        val asked = PageRequest.of(
            (page ?: 0).coerceAtLeast(0),
            (size ?: PAGE).coerceIn(1, BIGGEST_PAGE),
            sortBy(order, ascending, TASK_ORDERS, "STARTED", fallbackAscending = false),
        )
        // Two calls rather than a nullable status in one query, the way the
        // tracker's filter is: "no filter" is a decision here and not a value.
        val looking = search?.trim().orEmpty()
        // Who is doing it: an optional filter, so a Specification, as AGENTS.md has optional filters.
        if (agentId != null) {
            val found = tasks.findAll(
                org.springframework.data.jpa.domain.Specification<Task> { root, _, cb ->
                    val parts = mutableListOf(
                        cb.equal(root.get<Long>("workspaceId"), workspaceId),
                        cb.equal(root.get<Long>("agentId"), agentId),
                    )
                    status?.let { parts += cb.equal(root.get<TaskStatus>("status"), it) }
                    if (looking.isNotEmpty()) parts += cb.like(cb.lower(root.get("title")), "%" + looking.lowercase() + "%")
                    cb.and(*parts.toTypedArray())
                },
                asked,
            )
            return TaskPageView(found.totalElements.toInt(), views.all(found.content))
        }
        val found = when {
            looking.isEmpty() && status == null ->
                tasks.findByWorkspaceId(workspaceId, asked)

            looking.isEmpty() ->
                tasks.findByWorkspaceIdAndStatus(workspaceId, requireNotNull(status), asked)

            status == null -> tasks.searching(workspaceId, looking, asked)
            else -> tasks.searchingWithStatus(workspaceId, status, looking, asked)
        }
        return TaskPageView(found.totalElements.toInt(), views.all(found.content))
    }

    /** One task. Null when it is not one you can see, the way a workspace is. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun task(@Argument id: Long): TaskView? {
        val task = tasks.findByIdOrNull(id) ?: return null
        if (!access.canSee(task.workspaceId)) return null
        return describe(task)
    }

    /**
     * Starts one.
     *
     * The mutation is a thin thing on purpose: everything it does is
     * [TaskService.start], which is the call #230's button and a Designer module
     * make as well. What is here and not there is the access check and the audit
     * entry, in that order, because a module has no notion of who is asking.
     */
    @MutationMapping
    fun startTask(@Argument input: StartTaskInput): TaskView {
        access.requireVisible(input.workspaceId)
        val who = whoever()
        return service.withIssueLock(input.issueId) {
            requireNotNull(
                writing.execute {
                    val task = service.start(
                        NewTask(
                            workspaceId = input.workspaceId,
                            prompt = input.prompt,
                            title = input.title,
                            agentId = input.agentId,
                            modelId = input.modelId,
                            reasoningEffort = input.reasoningEffort,
                            issueId = input.issueId,
                            createdBy = who,
                        ),
                    )
                    auditRecorder.record(
                        input.workspaceId,
                        WorkspaceAuditCategory.TASK,
                        "Task ${task.title} started",
                    )
                    describe(task)
                },
            )
        }
    }

    /**
     * "Start by AI" on an issue: its agent, set to work on it.
     *
     * The same door [startTask] uses, reached with a prompt composed from the
     * issue rather than typed - see [IssueTaskPrompt] for exactly what the agent
     * is handed and why. Nothing about the issue is decided here: the check is
     * the issue's workspace, and everything the press changes, including both
     * audit lines, is [IssueTaskStarter]'s, because that is the one place that
     * knows whether the status actually moved.
     *
     * Whoever may start a task in the workspace and may see the issue, which in
     * this application is the same check asked once.
     */
    @MutationMapping
    fun startIssueTask(@Argument issueId: Long, @Argument reasoningEffort: String? = null): TaskView {
        val who = whoever()
        return service.withIssueLock(issueId) {
            requireNotNull(
                writing.execute {
                    val issue = issues.findByIdOrNull(issueId) ?: throw IssueNotFoundException(issueId)
                    access.requireVisible(issue.workspaceId)
                    describe(fromIssues.start(issue, who, reasoningEffort))
                },
            )
        }
    }

    /**
     * Everything one issue has started, newest first.
     *
     * The link back, and the reason the button on an issue can be a link once
     * there is something to link to. A field on `Issue` instead would be read on
     * every row of a list of twenty to draw one control on a page showing one.
     */
    @QueryMapping
    @Transactional(readOnly = true)
    fun issueTasks(@Argument issueId: Long): List<TaskView> {
        val issue = issues.findByIdOrNull(issueId) ?: return emptyList()
        if (!access.canSee(issue.workspaceId)) return emptyList()
        return fromIssues.startedBy(issue).map(::describe)
    }

    /**
     * What an agent is doing that is not over yet, oldest first. Issue #40.
     *
     * What the page asks before it switches an agent off, so it can name the
     * tasks that will pause. Empty for an agent that cannot be seen.
     */
    @QueryMapping
    @Transactional(readOnly = true)
    fun agentTasksInFlight(@Argument agentId: Long): List<TaskView> {
        val found = pauses.onAgent(agentId).filter { access.canSee(it.workspaceId) }
        return views.all(found)
    }

    /**
     * Gives a parked task the one thing it asked for.
     *
     * Whoever can see the workspace may decide. That is the same bar as starting
     * the task, and deliberately so: what is being approved is bounded by what
     * the agent could have been configured with anyway, it applies to one task,
     * and it is recorded against the name of whoever pressed it.
     */
    @MutationMapping
    @Transactional
    fun approveTaskRequest(@Argument id: Long): TaskView {
        val (request, task) = visible(id)
        val by = whoever()
        val decided = service.approve(requireNotNull(request.id), by)
        auditRecorder.record(
            task.workspaceId,
            WorkspaceAuditCategory.TASK,
            "Task ${task.title} granted ${what(request)}",
        )
        return describe(decided)
    }

    @MutationMapping
    @Transactional
    fun refuseTaskRequest(@Argument id: Long): TaskView {
        val (request, task) = visible(id)
        val decided = service.refuse(requireNotNull(request.id), whoever())
        auditRecorder.record(
            task.workspaceId,
            WorkspaceAuditCategory.TASK,
            "Task ${task.title} refused ${what(request)}",
        )
        return describe(decided)
    }

    /** Answers the question a parked task stopped to ask. */
    @MutationMapping
    @Transactional
    fun answerTaskRequest(@Argument id: Long, @Argument said: String): TaskView {
        val (request, _) = visible(id)
        return describe(service.answer(requireNotNull(request.id), said, whoever()))
    }

    /**
     * Says something to a task that is still working.
     *
     * The same bar as starting one and as approving what it asks for: whoever
     * can see the workspace. What is being changed is what one agent is working
     * on for one task, by somebody who can already start that task with any
     * prompt at all, and it is recorded against their name.
     *
     * The audit line does not carry the words. What was said is in the task's
     * transcript under the name of whoever said it, which is where somebody
     * reading the account of the work will look for it; a copy in the audit log
     * would be the same thing in a second place, cut to fit a column.
     */
    @MutationMapping
    @Transactional
    fun sendTaskMessage(@Argument id: Long, @Argument said: String): TaskView {
        val task = tasks.findByIdOrNull(id) ?: throw TaskNotFoundException(id)
        access.requireVisible(task.workspaceId)
        val told = service.say(id, said, whoever())
        auditRecorder.record(
            task.workspaceId,
            WorkspaceAuditCategory.TASK,
            "Task ${task.title} given a message",
        )
        return describe(told)
    }

    @MutationMapping
    @Transactional
    fun stopTask(@Argument id: Long): TaskView {
        val task = tasks.findByIdOrNull(id) ?: throw TaskNotFoundException(id)
        access.requireVisible(task.workspaceId)
        val stopped = service.stop(id, whoever())
        auditRecorder.record(task.workspaceId, WorkspaceAuditCategory.TASK, "Task ${task.title} stopped")
        return describe(stopped)
    }

    /** Sets progress on any active (queued, running, or waiting) task in a visible workspace (#94). */
    @Transactional
    fun setTaskProgress(id: Long, percent: Int, remainingMinutes: Int?, note: String?): TaskView {
        val task = tasks.findByIdOrNull(id) ?: throw TaskNotFoundException(id)
        access.requireVisible(task.workspaceId)
        require(percent in 0..100) { "Percent must be between 0 and 100." }
        require(remainingMinutes == null || remainingMinutes >= 0) { "Remaining must be a non-negative number of minutes." }
        val cleanNote = note?.trim()?.takeIf { it.isNotEmpty() }
        require(cleanNote == null || (cleanNote.length <= 200 && !cleanNote.contains('\n') && !cleanNote.contains('\r'))) {
            "The note must be one short line of at most 200 characters."
        }
        val activeStatuses = listOf(TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.WAITING)
        if (task.status !in activeStatuses) {
            throw IllegalStateException("Task #$id is already ${task.status}, so progress was not updated.")
        }
        val now = java.time.OffsetDateTime.now()
        val finish = remainingMinutes?.let { now.plusMinutes(it.toLong()) }
        val saved = tasks.publishProgressForStatuses(id, activeStatuses, percent, cleanNote, now, finish)
        if (saved == 0) {
            throw IllegalStateException("Task #$id is no longer active, so progress was not updated.")
        }
        task.progressPercent = percent
        task.progressNote = cleanNote
        task.progressAt = now
        task.expectedFinishAt = finish
        auditRecorder.record(task.workspaceId, WorkspaceAuditCategory.TASK, "Task ${task.title} progress set to $percent%")
        return describe(task)
    }

    /**
     * Deletes one task that is over: its row, its requests, grants, messages and
     * pictures, and its transcript (the LLM session it ran in).
     *
     * Only a task that has ended is deleted. A task still working or waiting is
     * refused in words that say which it is, so the person stops it first -
     * removing it under a running agent would leave the agent writing to nothing.
     *
     * What stays: the issue it was started from keeps its comments and history.
     * The comment that announced the task still carries its link, which now
     * reads as removed on the task page rather than failing. Who may stop a task
     * may delete it, the same check [stopTask] makes.
     */
    @MutationMapping
    @Transactional
    fun deleteTask(@Argument id: Long): Boolean {
        val task = tasks.findByIdOrNull(id) ?: return false
        if (!access.canSee(task.workspaceId)) return false
        access.requireVisible(task.workspaceId)
        if (!task.status.over) {
            val state = if (task.status == TaskStatus.WAITING) "waiting for you" else "still working"
            throw TaskNotRunnableException("Task #$id is $state - stop it before deleting it")
        }

        task.sessionId?.let { sessionId ->
            events.deleteBySessionId(sessionId)
            sessions.findByIdOrNull(sessionId)?.let(sessions::delete)
        }
        tasks.delete(task)
        auditRecorder.record(task.workspaceId, WorkspaceAuditCategory.TASK, "Task #$id deleted")
        return true
    }

    /** The request, and the task it belongs to, once the caller may see it. */
    private fun visible(requestId: Long): Pair<TaskRequest, Task> {
        val request = requests.findByIdOrNull(requestId) ?: throw TaskRequestNotFoundException(requestId)
        val task = tasks.findByIdOrNull(request.taskId) ?: throw TaskNotFoundException(request.taskId)
        access.requireVisible(task.workspaceId)
        return request to task
    }

    /** What was asked for, in the words the audit log shows. */
    private fun what(request: TaskRequest): String = buildString {
        append(request.capability?.name?.lowercase() ?: "an answer")
        request.subject?.let { append(' ').append(it) }
    }

    private fun describe(task: Task): TaskView = views.of(task)

    private fun whoever(): String = SecurityContextHolder.getContext().authentication?.name.orEmpty()

    private companion object {
        const val PAGE = 20
        const val BIGGEST_PAGE = 100
    }
}

/**
 * A task as anything that shows one describes it.
 *
 * Its own component because there are now two doors onto the same fact. The
 * GraphQL query above is one; the live stream beside it is the other, and it
 * sends a whole task rather than a status string precisely so that a page
 * watching a task and a page that has just loaded one are looking at the same
 * shape. Two copies of this assembly would be two answers to "what is this task
 * doing", and the one that drifted would be the one nobody reloads - the live
 * one.
 */
@Component
class TaskViews(
    private val events: LlmSessionEventRepository,
    private val requests: TaskRequestRepository,
    private val grants: TaskGrantRepository,
    private val messages: TaskMessageRepository,
    private val agents: AgentRepository,
    private val pictures: TaskPictures,
    private val sessions: LlmSessionRepository,
    private val pauses: TaskPauses,
    /** What a queued task is waiting for; see [io.mszymanski.orknux.server.agent.Bulkheads.placeReason]. Issue #41. */
    private val bulkheads: io.mszymanski.orknux.server.agent.Bulkheads,
    private val tasks: TaskRepository,
) {

    fun of(task: Task): TaskView = of(task, task.sessionId?.let { sessions.findByIdOrNull(it) })

    /**
     * Several tasks, their sessions read in one query rather than one a row -
     * what a list of twenty needs to say what each has spent.
     */
    fun all(tasks: List<Task>): List<TaskView> {
        val held = sessions.findAllById(tasks.mapNotNull { it.sessionId }.distinct()).associateBy { it.id }
        return tasks.map { of(it, it.sessionId?.let(held::get)) }
    }

    private fun of(task: Task, session: LlmSession?): TaskView {
        val id = requireNotNull(task.id)
        return TaskView(
            id = id,
            workspaceId = task.workspaceId,
            title = task.title,
            prompt = task.prompt,
            agentId = task.agentId,
            agentName = task.agentId?.let { agents.findByIdOrNull(it)?.name },
            modelId = task.modelId,
            reasoningEffort = task.reasoningEffort,
            status = task.status,
            sessionId = task.sessionId,
            issueId = task.issueId,
            createdBy = task.createdBy,
            createdAt = task.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            startedAt = task.startedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            finishedAt = task.finishedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            progressPercent = task.progressPercent,
            progressNote = task.progressNote,
            progressAt = task.progressAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            expectedFinishAt = task.expectedFinishAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            turnsSpent = task.turnsSpent,
            turnsAllowed = task.turnsAllowed,
            /*
             * What it is doing now, which the two numbers above do not say: the
             * rounds of a turn that has not ended, and when its log was last
             * written to. The second is the session's own fact and costs
             * nothing here - the session is already in hand for the spend.
             * Issue #42.
             */
            roundsThisTurn = task.turnRounds,
            lastStepAt = session?.lastEventAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            workedSeconds = task.workedSeconds.toInt(),
            workedSecondsInAll = task.workedBeforeSeconds?.plus(task.workedSeconds)?.toInt(),
            timesCarriedOn = task.timesCarriedOn,
            secondsAllowed = task.secondsAllowed.toInt(),
            waitingUntil = task.waitingUntil?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            queuedAt = task.queuedAt.takeIf { task.status == TaskStatus.QUEUED }?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            queuedBecause = queuedBecause(task),
            queuePosition = queuePosition(task),
            /*
             * What the agent said, and what it drew.
             *
             * Put together here rather than written into the column, so the row
             * keeps saying exactly one thing - the agent's own last words - and
             * both doors onto a task show the pictures without either of them
             * having to remember to. It is also what covers a task that never
             * reached a summary: one stopped by somebody, or out of turns, has
             * a null outcome and may still have drawn three pictures that were
             * paid for.
             */
            outcome = pictures.outcomeOf(id, task.outcome),
            endedBecause = task.endedBecause,
            requests = requests.findByTaskIdOrderByAskedAtAscIdAsc(id).map(::of),
            grants = grants.findByTaskIdOrderByGrantedAtAscIdAsc(id).map(::of),
            messages = messages.findByTaskIdOrderBySentAtAscIdAsc(id).map(::of),
            spent = session?.let(SessionSpendView::of),
            paused = pauses.of(task),
            lastActivity = session?.let { activityOf(requireNotNull(it.id)) },
        )
    }

    /**
     * The newest line of the task's session: what it said last, or the tool it
     * is running. Null while it has written nothing. The one fact an issue's task
     * list needs to say what a working task is doing now, without opening it.
     */
    private fun activityOf(sessionId: Long): TaskActivityView? {
        val line = events.findFirstBySessionIdOrderByIdDesc(sessionId) ?: return null
        return TaskActivityView(
            at = line.at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            kind = line.kind,
            actor = line.actor,
            text = line.content ?: line.result,
        )
    }

    /** Why a task waiting for a place has none, in words; null for any other task. Issue #41. */
    private fun queuedBecause(task: Task): String? =
        if (task.status == TaskStatus.QUEUED && task.queuedAt != null) bulkheads.placeReason(requireNotNull(task.id)) else null

    /** Where a task waiting for a place is in the queue, from 1; null for any other task. Issue #41. */
    private fun queuePosition(task: Task): Int? {
        val since = task.queuedAt ?: return null
        if (task.status != TaskStatus.QUEUED) return null
        return tasks.waitingAhead(requireNotNull(task.id), since).toInt() + 1
    }

    fun of(request: TaskRequest) = TaskRequestView(
        id = requireNotNull(request.id),
        kind = request.kind,
        capability = request.capability,
        subject = request.subject,
        asks = request.asks,
        askedAt = request.askedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        decision = request.decision,
        answer = request.answer,
        decidedBy = request.decidedBy,
        decidedAt = request.decidedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )

    fun of(message: TaskMessage) = TaskMessageView(
        id = requireNotNull(message.id),
        saidBy = message.saidBy,
        body = message.body,
        sentAt = message.sentAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        readAt = message.deliveredAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )

    fun of(grant: TaskGrant) = TaskGrantView(
        id = requireNotNull(grant.id),
        capability = grant.capability,
        subject = grant.subject,
        grantedBy = grant.grantedBy,
        grantedAt = grant.grantedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )
}

/** What starting a task needs. See [NewTask] for what each of these means. */
data class StartTaskInput(
    val workspaceId: Long,
    val prompt: String,
    val title: String? = null,
    val agentId: Long,
    val modelId: Long? = null,
    val issueId: Long? = null,
    val reasoningEffort: String? = null,
)

data class TaskView(
    val id: Long,
    val workspaceId: Long,
    val title: String,
    val prompt: String,
    val agentId: Long?,
    /** Its name now, so a list does not have to look one up per row. */
    val agentName: String?,
    val modelId: Long?,
    /** The level it thinks at throughout, `default` where nobody chose one; null for a task from before this. Issue #149. */
    val reasoningEffort: String? = null,
    val status: TaskStatus,
    /** Where the event log is. The page reads it with `llmSessionEvents`. */
    val sessionId: Long?,
    val issueId: Long?,
    val createdBy: String,
    val createdAt: String,
    val startedAt: String?,
    val finishedAt: String?,
    val progressPercent: Int?,
    val progressNote: String?,
    val progressAt: String?,
    val expectedFinishAt: String?,
    val turnsSpent: Int,
    val turnsAllowed: Int,
    val workedSeconds: Int,
    /** Over every run of the task, or null where the earlier ones were not kept. Issue #147. */
    val workedSecondsInAll: Int? = null,
    /** How often it was asked to carry on after it had ended. */
    val timesCarriedOn: Int = 0,
    val secondsAllowed: Int,
    val waitingUntil: String?,
    /** When it began waiting for a free place, while it is Queued for one. Issue #41. */
    val queuedAt: String? = null,
    /** Why it has no place yet - "waiting for a free place - 8 agent turns are running". */
    val queuedBecause: String? = null,
    /** Its place in the queue for one, from 1. */
    val queuePosition: Int? = null,
    val outcome: String?,
    val endedBecause: String?,
    /** Everything it has stopped to ask, oldest first. The last is the open one. */
    val requests: List<TaskRequestView>,
    val grants: List<TaskGrantView>,
    /** What people have said to it while it worked, oldest first. */
    val messages: List<TaskMessageView>,
    /**
     * What its session has spent so far - tokens, the cached share, and the
     * price where its models carry one. On the view rather than resolved per
     * field, so the live stream's frames carry it as the query does.
     */
    val spent: SessionSpendView? = null,
    /**
     * Why it is not moving, where it is not over and the reason is not a
     * person: its agent or its model switched off, or the model out of reach.
     * Null for a task at work. Read off the agent and the model when asked, so
     * it is never out of step with them. Issue #40.
     */
    val paused: TaskPauseView? = null,
    /** The newest line of its session, or null while it has written none. */
    val lastActivity: TaskActivityView? = null,
    /**
     * Rounds begun in the turn in progress, and null when no turn is: the turn
     * being worked on is `turnsSpent + 1`, and this is how far into it the task
     * is. Issue #42.
     */
    val roundsThisTurn: Int? = null,
    /**
     * When the newest line of its log was written - the last thing it did, not
     * when it or its turn started. Null before its session has a line. #42.
     */
    val lastStepAt: String? = null,
)

/** One line of a task's session, as the task list shows what it is doing now. */
data class TaskActivityView(
    val at: String,
    val kind: LlmSessionEventKind,
    /** Who wrote the line: the agent that spoke, or the tool it called. */
    val actor: String,
    /** What it said, or the call it made and what came back; null when there is nothing to show. */
    val text: String?,
)

data class TaskMessageView(
    val id: Long,
    val saidBy: String,
    val body: String,
    val sentAt: String,
    /**
     * When the agent was shown it, and null while it has not been.
     *
     * The one field on this type worth having. A message is read at the top of
     * the next turn, so one typed while the model is mid-turn sits here unread
     * for as long as that turn takes - and a page that drew it as delivered
     * would be telling somebody their correction had landed when it had not.
     */
    val readAt: String?,
)

data class TaskRequestView(
    val id: Long,
    val kind: TaskRequestKind,
    val capability: TaskCapability?,
    val subject: String?,
    val asks: String,
    val askedAt: String,
    val decision: TaskDecision?,
    val answer: String?,
    val decidedBy: String?,
    val decidedAt: String?,
)

data class TaskGrantView(
    val id: Long,
    val capability: TaskCapability,
    val subject: String?,
    val grantedBy: String,
    val grantedAt: String,
)

data class TaskPageView(val totalElements: Int, val content: List<TaskView>)
