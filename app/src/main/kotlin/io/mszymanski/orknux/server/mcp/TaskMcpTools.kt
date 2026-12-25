package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.task.TaskAPI
import io.mszymanski.orknux.server.task.TaskRequestKind
import io.mszymanski.orknux.server.task.TaskRequestView
import io.mszymanski.orknux.server.task.TaskStatus
import io.mszymanski.orknux.server.task.TaskView
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * The rest of the loop from an issue to a finished task, for a caller that has
 * only the `orknux_*` tools: start an issue's agent on it, see what the task is
 * waiting on, answer it, say something to it, stop it. Issue #16.
 *
 * Nothing here decides anything. Each write is the Tasks page's own mutation -
 * [TaskAPI.startIssueTask], [TaskAPI.approveTaskRequest] and its two siblings,
 * [TaskAPI.sendTaskMessage], [TaskAPI.stopTask] - so the access check, the audit
 * entry and what a grant means are the page's and not a second copy of them.
 * That also settles the "Start by AI" question: it is the button's path
 * (`startIssueTask`), so the task is the issue's own, announced on the issue and
 * linked back, and run by the agent the issue is assigned to. `orknux_start_task`
 * stays what it was, a free-standing task.
 *
 * Reading is offered to every scope; writing only to one that may write, which
 * is the rule [OrknuxTools] keeps for the whole surface and the reason these are
 * listed through it rather than offered on their own. Every refusal is in words.
 * A task is found in the scope's own workspace and nowhere else: another
 * workspace's reads as one that is not there, as a run does.
 *
 * Called inside [io.mszymanski.orknux.server.security.WorkspaceAccess.actingIn],
 * so the mutations see whoever is asking, and an agent working a task is the
 * workspace's guest under its own name for the length of the call.
 */
@Service
class TaskMcpTools(
    /** The Tasks page's mutations. Lazy: it is a controller, and tasks run agents, which reach these tools. */
    @param:Lazy private val taskApi: TaskAPI,
    private val issues: IssueRepository,
    private val agents: AgentRepository,
    /** The thinking levels an agent's model has, to name them to whoever did not choose one. */
    private val models: ModelService,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
) {

    fun handles(name: String): Boolean = name in NAMES

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = TASKS,
                description =
                    "Lists and searches tasks in this workspace, newest first, with compact summaries so you " +
                        "do not have to probe task IDs manually. worked is how long a task really worked; startedAt to finishedAt " +
                        "also spans the time it lay finished before it was carried on (carriedOn times). Filter by status, issue number, agent name, or " +
                        "a text query matching title, outcome, endedBecause, or open request.",
                parameters = listOf(
                    ToolParameterSpec("status", "Optional status filter: QUEUED, RUNNING, WAITING, DONE, FAILED, or STOPPED.", required = false),
                    ToolParameterSpec("issue", "Optional issue number in this workspace to list tasks for that issue.", required = false),
                    ToolParameterSpec("agent", "Optional agent name substring (case-insensitive).", required = false),
                    ToolParameterSpec("query", "Optional text substring matching title, outcome, endedBecause, or open request.", required = false),
                    ToolParameterSpec("limit", "Maximum tasks to return (default 25, max 100).", required = false),
                ),
                summary = "Lists or searches tasks in this workspace",
            ),
        )
        add(
            ToolSpec(
                name = TASK,
                description =
                    "One task in full: its status, what it has said it did (outcome), why it ended, and what it is " +
                        "waiting on - the open request, a permission for a box or a tool, or a question - with every " +
                        "request so far, what was granted, and what people said to it and whether it has read it. " +
                        "A status of WAITING means it is parked on that request until $ANSWER is called.",
                parameters = listOf(ToolParameterSpec("task", "The task's id, as $START_ISSUE_TASK or the task page gave it.", required = true)),
                summary = "Reads a task: its status, outcome and open requests",
            ),
        )
        if (!scope.mayWrite) return@buildList
        add(
            ToolSpec(
                name = START_ISSUE_TASK,
                description =
                    "Start by AI on an issue: the button on the issue page. The agent the issue is assigned to is set to " +
                        "work on it, as the issue's own task - announced in the issue's thread, linked back to it, and the " +
                        "issue picked up. It really works: whatever its tools do, they do. Refused, in words, where the " +
                        "issue is not assigned to an agent, is closed, or already has a task working on it. Assign one " +
                        "first with orknux_update_issue. Returns the task; read it with $TASK.",
                parameters = listOf(
                    ToolParameterSpec("issue", "The issue's number in this workspace, such as 12.", required = true),
                    ToolParameterSpec("thinking", THINKING, required = true),
                ),
                summary = "Starts the issue's agent on it, as the Start by AI button does",
            ),
        )
        add(
            ToolSpec(
                name = ANSWER,
                description =
                    "Answers what a task is waiting on, and lets it carry on. A permission request - a box, a tool, " +
                        "another capability - is approved or refused; approving a box gives it to the task's agent for " +
                        "good, as on the task page. A question it stopped to ask is answered in words. Leave out " +
                        "`request` to answer the open one; $TASK says which it is.",
                parameters = listOf(
                    ToolParameterSpec("task", "The task's id.", required = true),
                    ToolParameterSpec(
                        "decision",
                        "approve or refuse for a permission request, answer for a question.",
                        required = true,
                        mapOf("type" to "string", "enum" to DECISIONS),
                    ),
                    ToolParameterSpec("said", "The answer, for a question. Not used for approve or refuse.", required = false),
                    ToolParameterSpec("request", "The request's id, as $TASK lists it. Left out, the one that is open.", required = false),
                ),
                summary = "Approves or refuses a task's request, or answers its question",
            ),
        )
        add(
            ToolSpec(
                name = SAY,
                description =
                    "Says something to a task, as the task page's Say something box does: the agent reads it at the start " +
                        "of its next turn, so it steers work in progress. Said to a task that has ended, it sets it going " +
                        "again on the same session. The message is shown under your name.",
                parameters = listOf(
                    ToolParameterSpec("task", "The task's id.", required = true),
                    ToolParameterSpec("said", "What to say to it.", required = true),
                ),
                summary = "Says something to a running task",
            ),
        )
        add(
            ToolSpec(
                name = STOP,
                description =
                    "Stops a task where it stands: the turn in flight finishes and no other is taken, and an open " +
                        "request is refused. Nothing it already did is undone. A task that is over is left as it is. " +
                        "The task is not deleted.",
                parameters = listOf(ToolParameterSpec("task", "The task's id.", required = true)),
                summary = "Stops a task",
            ),
        )
        add(
            ToolSpec(
                name = SET_PROGRESS,
                description =
                    "Sets progress on any active (QUEUED, RUNNING, or WAITING) task in this workspace (#94). " +
                        "Updates the task's progress percentage, optional estimated remaining minutes, and optional " +
                        "short one-line note.",
                parameters = listOf(
                    ToolParameterSpec("task", "The task's id.", required = true),
                    ToolParameterSpec("percent", "Progress percentage as a whole number from 0 to 100.", required = true, mapOf("type" to "integer")),
                    ToolParameterSpec("remaining", "Optional estimated remaining minutes as a non-negative whole number.", required = false, mapOf("type" to "integer")),
                    ToolParameterSpec("note", "Optional short one-line progress note (at most 200 characters).", required = false),
                ),
                summary = "Sets progress on any active task",
            ),
        )
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        val asked = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        if (name != TASK && name != TASKS && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        return when (name) {
            TASKS -> listTasks(scope, asked)
            TASK -> withTask(scope, asked) { described(it) }
            START_ISSUE_TASK -> startIssueTask(scope, asked)
            ANSWER -> withTask(scope, asked) { answer(it, asked) }
            SAY -> withTask(scope, asked) { say(it, asked) }
            STOP -> withTask(scope, asked) { described(taskApi.stopTask(it.id)) }
            SET_PROGRESS -> withTask(scope, asked) { setProgress(it, asked) }
            else -> refuse("There is no tool called $name")
        }
    }

    /** Lists and searches tasks in [scope]'s workspace with compact summaries. Issue #108. */
    private fun listTasks(scope: OrknuxScope, asked: JsonNode): String {
        val statusText = text(asked, "status")
        val status = if (statusText != null) {
            TaskStatus.entries.firstOrNull { it.name.equals(statusText, ignoreCase = true) }
                ?: return refuse("Unknown task status '$statusText'. Expected one of: ${TaskStatus.entries.joinToString(", ") { it.name }}.")
        } else {
            null
        }
        val issueNum = whole(asked, "issue")?.toInt()
        val agentFilter = text(asked, "agent")?.lowercase()
        val queryFilter = text(asked, "query")?.lowercase()
        val limit = (whole(asked, "limit")?.toInt() ?: 25).coerceIn(1, 100)

        val candidates: List<TaskView> = if (issueNum != null) {
            val issue = issues.findByWorkspaceIdAndNumber(scope.workspaceId, issueNum)
                ?: return refuse("There is no issue #$issueNum here")
            taskApi.issueTasks(requireNotNull(issue.id))
                .let { list -> if (status != null) list.filter { it.status == status } else list }
        } else {
            val all = mutableListOf<TaskView>()
            var page = 0
            while (true) {
                val batch = taskApi.workspaceTasks(
                    workspaceId = scope.workspaceId,
                    status = status,
                    page = page,
                    size = 100,
                    search = null,
                    order = "STARTED",
                    ascending = false,
                )
                if (batch.content.isEmpty()) break
                all.addAll(batch.content)
                if (all.size >= batch.totalElements) break
                page += 1
            }
            all
        }

        val filtered = candidates.filter { task ->
            (agentFilter == null || task.agentName?.lowercase()?.contains(agentFilter) == true) &&
                (
                    queryFilter == null ||
                        task.title.lowercase().contains(queryFilter) ||
                        task.outcome?.lowercase()?.contains(queryFilter) == true ||
                        task.endedBecause?.lowercase()?.contains(queryFilter) == true ||
                        task.requests.any { req -> req.asks.lowercase().contains(queryFilter) || req.subject?.lowercase()?.contains(queryFilter) == true }
                    )
        }
        val shown = filtered.take(limit)
        val issueNumbers = shown.mapNotNull { it.issueId }.distinct()
            .let { ids -> if (ids.isEmpty()) emptyMap() else issues.findAllById(ids).associate { requireNotNull(it.id) to it.number } }

        return mapper.writeValueAsString(
            linkedMapOf(
                "total" to filtered.size,
                "tasks" to shown.map { task ->
                    val open = task.requests.lastOrNull { it.decision == null }
                    linkedMapOf(
                        "id" to task.id,
                        "title" to task.title,
                        "status" to task.status.name,
                        "agent" to task.agentName,
                        "thinking" to task.reasoningEffort,
                        "issue" to task.issueId?.let { issueNumbers[it] },
                        "turns" to "${task.turnsSpent} of ${task.turnsAllowed}",
                        "startedAt" to task.startedAt,
                        "finishedAt" to task.finishedAt,
                        "worked" to worked(task),
                        "carriedOn" to task.timesCarriedOn,
                        "endedBecause" to task.endedBecause,
                        "waitingOn" to open?.asks?.take(200),
                        "url" to link("/workspace/${task.workspaceId}/tasks/${task.id}"),
                    )
                },
            ),
        )
    }

    /** Through the button's own mutation, so the announcement, the link back and the pick-up are its. */
    private fun startIssueTask(scope: OrknuxScope, asked: JsonNode): String {
        val number = whole(asked, "issue")?.toInt()
            ?: return refuse("Which issue? Give its number, such as 12.")
        val issue = issues.findByWorkspaceIdAndNumber(scope.workspaceId, number)
            ?: return refuse("There is no issue #$number here")
        val thinking = text(asked, "thinking")?.trim()?.ifEmpty { null }
        if (thinking == null) {
            val agent = issue.assignee?.takeIf { it.kind == AssigneeKind.AGENT }?.id?.toLongOrNull()?.let { agents.findByIdOrNull(it) }
            // With nobody to work on it, that is what is said instead; see the start.
            if (agent != null) return refuse(chooseThinking(agent.name, agent.modelId?.let(models::reasoningEfforts).orEmpty()))
        }
        return described(taskApi.startIssueTask(requireNotNull(issue.id), thinking))
    }

    private fun answer(task: TaskView, asked: JsonNode): String {
        val decision = text(asked, "decision")?.lowercase()
            ?: return refuse("What is your answer? decision is one of ${DECISIONS.joinToString(", ")}.")
        if (decision !in DECISIONS) return refuse("decision is one of ${DECISIONS.joinToString(", ")}, not $decision.")

        val wanted = whole(asked, "request")
        val request = if (wanted != null) {
            task.requests.firstOrNull { it.id == wanted } ?: return refuse("Task ${task.id} has no request $wanted")
        } else {
            task.requests.lastOrNull { it.decision == null }
                ?: return refuse("Task ${task.id} is not waiting on anything, so there is nothing to answer")
        }
        if (request.decision != null) {
            return refuse("Request ${request.id} was already decided (${request.decision.name.lowercase()}), and the task has moved on")
        }

        val decided = when {
            decision == ANSWERING && request.kind != TaskRequestKind.QUESTION ->
                return refuse("Request ${request.id} is a permission, not a question: approve or refuse it")

            decision != ANSWERING && request.kind != TaskRequestKind.PERMISSION ->
                return refuse("Request ${request.id} is a question: answer it with decision $ANSWERING and what to say in `said`")

            decision == APPROVING -> taskApi.approveTaskRequest(request.id)
            decision == REFUSING -> taskApi.refuseTaskRequest(request.id)
            else -> taskApi.answerTaskRequest(
                request.id,
                text(asked, "said") ?: return refuse("What is the answer? Give it in `said`."),
            )
        }
        return described(decided)
    }

    private fun say(task: TaskView, asked: JsonNode): String {
        val said = text(asked, "said") ?: return refuse("A message needs something in it. Give it in `said`.")
        return described(taskApi.sendTaskMessage(task.id, said))
    }

    private fun setProgress(task: TaskView, asked: JsonNode): String {
        val percent = exactInt(asked, "percent")
            ?: return refuse("Pass percent as a whole number from 0 to 100.")
        if (percent !in 0..100) return refuse("Percent must be between 0 and 100.")
        val remainingNode = asked.path("remaining")
        val remaining = if (remainingNode.isMissingNode || remainingNode.isNull) {
            null
        } else {
            exactInt(asked, "remaining")?.takeIf { it >= 0 }
                ?: return refuse("Pass remaining as a non-negative whole number of minutes.")
        }
        val noteNode = asked.path("note")
        if (!noteNode.isMissingNode && !noteNode.isNull && !noteNode.isTextual) {
            return refuse("The note must be one short line of text.")
        }
        val note = if (noteNode.isTextual) noteNode.stringValue().trim().takeIf { it.isNotEmpty() } else null
        if (note != null && (note.length > 200 || note.contains('\n') || note.contains('\r'))) {
            return refuse("The note must be one short line of at most 200 characters.")
        }
        val updated = try {
            taskApi.setTaskProgress(task.id, percent, remaining, note)
        } catch (cause: IllegalStateException) {
            return refuse(cause.message ?: "Task #${task.id} progress was not updated.")
        } catch (cause: IllegalArgumentException) {
            return refuse(cause.message ?: "Invalid task progress arguments.")
        }
        return described(updated)
    }

    private fun exactInt(asked: JsonNode, field: String): Int? {
        val node = asked.path(field)
        return when {
            node.isIntegralNumber -> node.asText().toIntOrNull()
            node.isTextual -> node.stringValue()?.trim()?.toIntOrNull()
            else -> null
        }
    }

    /** The task, once it is one this scope may see: its own workspace's and one the caller can read. */
    private fun withTask(scope: OrknuxScope, asked: JsonNode, then: (TaskView) -> String): String {
        val id = whole(asked, "task") ?: return refuse("Which task? Give its id.")
        val found = taskApi.task(id)?.takeIf { it.workspaceId == scope.workspaceId }
            ?: return refuse("There is no task $id here")
        return then(found)
    }

    /**
     * How long it worked, in words: the one answer to "how long did it take".
     * From startedAt to finishedAt is not - it holds the days a task lay
     * finished before it was asked to carry on, and was read as work. #147.
     */
    private fun worked(task: TaskView): String {
        val seconds = task.workedSecondsInAll ?: task.workedSeconds
        val said = when {
            seconds < 60 -> "${seconds}s"
            seconds < 3600 -> "${seconds / 60}m"
            else -> "${seconds / 3600}h ${seconds % 3600 / 60}m"
        }
        return if (task.workedSecondsInAll == null) "$said since it was last asked to carry on; the time before that was not kept" else said
    }

    private fun described(task: TaskView): String {
        val open = task.requests.lastOrNull { it.decision == null }
        val issue = task.issueId?.let { issues.findByIdOrNull(it) }
        return mapper.writeValueAsString(
            linkedMapOf(
                "id" to task.id,
                "title" to task.title,
                "status" to task.status.name,
                "agent" to task.agentName,
                "thinking" to task.reasoningEffort,
                "issue" to issue?.number,
                "createdBy" to task.createdBy,
                "startedAt" to task.startedAt,
                "finishedAt" to task.finishedAt,
                "worked" to worked(task),
                "carriedOn" to task.timesCarriedOn,
                "turns" to "${task.turnsSpent} of ${task.turnsAllowed}",
                "endedBecause" to task.endedBecause,
                "outcome" to task.outcome?.take(OUTCOME),
                "progressPercent" to task.progressPercent,
                "progressNote" to task.progressNote,
                "progressAt" to task.progressAt,
                "expectedFinishAt" to task.expectedFinishAt,
                "waitingOn" to open?.let { waiting(task, it) },
                "requests" to task.requests.map(::request),
                "grants" to task.grants.map { mapOf("capability" to it.capability.name, "subject" to it.subject, "grantedBy" to it.grantedBy) },
                "messages" to task.messages.map { mapOf("saidBy" to it.saidBy, "body" to it.body, "sentAt" to it.sentAt, "readAt" to it.readAt) },
                "url" to link("/workspace/${task.workspaceId}/tasks/${task.id}"),
                "issueUrl" to issue?.let { link("/workspace/${task.workspaceId}/issues/${it.number}") },
                "session" to task.sessionId,
            ),
        )
    }

    private fun waiting(task: TaskView, open: TaskRequestView): Map<String, Any?> = linkedMapOf(
        "request" to open.id,
        "kind" to open.kind.name,
        "capability" to open.capability?.name,
        "subject" to open.subject,
        "asks" to open.asks,
        "next" to if (open.kind == TaskRequestKind.QUESTION) {
            "$ANSWER with task ${task.id}, decision $ANSWERING and the answer in said"
        } else {
            "$ANSWER with task ${task.id} and decision $APPROVING or $REFUSING"
        },
    )

    private fun request(request: TaskRequestView): Map<String, Any?> = linkedMapOf(
        "id" to request.id,
        "kind" to request.kind.name,
        "capability" to request.capability?.name,
        "subject" to request.subject,
        "asks" to request.asks,
        "decision" to request.decision?.name,
        "answer" to request.answer,
        "decidedBy" to request.decidedBy,
    )

    /** A number a model may well have sent as a string, `"#12"` included. */
    private fun whole(asked: JsonNode, field: String): Long? {
        val node = asked.path(field)
        return if (node.isNumber) node.asLong() else node.stringValue(null)?.trim()?.removePrefix("#")?.toLongOrNull()
    }

    private fun text(asked: JsonNode, field: String): String? = asked.path(field).stringValue(null)?.trim()?.ifEmpty { null }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    companion object {
        const val TASKS = "orknux_tasks"
        const val TASK = "orknux_task"
        const val START_ISSUE_TASK = "orknux_start_issue_task"
        const val ANSWER = "orknux_answer_task_request"
        const val SAY = "orknux_say_to_task"
        const val STOP = "orknux_stop_task"
        const val SET_PROGRESS = "orknux_set_task_progress"

        private val NAMES = setOf(TASKS, TASK, START_ISSUE_TASK, ANSWER, SAY, STOP, SET_PROGRESS)

        /** What `thinking` is to whoever starts a task. It is required: how long a model thinks is a decision about this task (#149). */
        const val THINKING =
            "How hard its model thinks, for the whole task: one of the thinkingLevels orknux_agents gives for the agent's model, or " +
                "\"default\" for the agent's own. Judge the task: a low level for the routine, the highest for the hardest only - " +
                "more thinking takes longer. It cannot be changed once the task runs."

        /** The refusal of a start that did not say, naming what there is to choose. */
        fun chooseThinking(agent: String, levels: List<String>): String =
            "How hard should $agent think? Give thinking: " +
                (if (levels.isEmpty()) "" else levels.joinToString(", ") + ", or ") + "default for the agent's own level."

        private const val APPROVING = "approve"
        private const val REFUSING = "refuse"
        private const val ANSWERING = "answer"
        private val DECISIONS = listOf(APPROVING, REFUSING, ANSWERING)

        /** An outcome is the agent's own summary and can be long; the task page has the rest. */
        private const val OUTCOME = 20_000
    }
}
