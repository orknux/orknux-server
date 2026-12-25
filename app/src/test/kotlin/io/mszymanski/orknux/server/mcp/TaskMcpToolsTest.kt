package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskCapability
import io.mszymanski.orknux.server.task.TaskDecision
import io.mszymanski.orknux.server.task.TaskGrantRepository
import io.mszymanski.orknux.server.task.TaskMessageRepository
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskRequest
import io.mszymanski.orknux.server.task.TaskRequestKind
import io.mszymanski.orknux.server.task.TaskRequestRepository
import io.mszymanski.orknux.server.task.TaskStatus
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * The loop from an issue to a finished task, over the `orknux_*` tools alone:
 * Start by AI, see what the task waits on, answer it, say something to it, stop
 * it. Issue #16.
 *
 * Everything here is asserted on what the Tasks page's own mutations leave
 * behind - the rows, the grants, the audit lines - because the tools are meant
 * to be nothing but a way in to them. A task is parked straight in the database
 * wherever the test is about what happens *to* one, the way [TaskAPITest] does
 * it: one started through the API runs on a thread of its own, against a provider
 * that cannot answer, and would race the assertions. Only Start by AI starts one
 * for real, and that test waits for it to settle before it ends.
 *
 * Runs on both databases, and uses nothing of either.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskMcpToolsTest(
    @Autowired val surface: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
    @Autowired val tasks: TaskRepository,
    @Autowired val requests: TaskRequestRepository,
    @Autowired val grants: TaskGrantRepository,
    @Autowired val messages: TaskMessageRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0
    private var modelId: Long = 0
    private var agentId: Long = 0
    private lateinit var scope: OrknuxScope

    @BeforeEach
    fun reset() {
        grants.deleteAll()
        messages.deleteAll()
        requests.deleteAll()
        tasks.deleteAll()
        news.deleteAll()
        events.deleteAll()
        sessions.deleteAll()
        issues.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        modelId = model()
        agentId = agent()
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
    }

    private fun call(name: String, arguments: String, as_: OrknuxScope = scope): JsonNode =
        mapper.readTree(surface.run(as_, name, arguments))

    private fun auditLines(): List<String> = audit.findAll().map { it.message }

    /**
     * Reading is offered to everybody, and the four that change a task only
     * where the caller may write - which is what the one place that knows the
     * surface, [OrknuxTools], decides.
     */
    @Test
    fun `a task is read by anybody and changed only by a caller who may write`() {
        val reading = scope.copy(mayWrite = false)
        val writes = listOf(
            TaskMcpTools.START_ISSUE_TASK,
            TaskMcpTools.ANSWER,
            TaskMcpTools.SAY,
            TaskMcpTools.STOP,
        )

        assertThat(surface.specs(reading).map { it.name }).contains(TaskMcpTools.TASK).doesNotContainAnyElementsOf(writes)
        assertThat(surface.specs(scope).map { it.name }).contains(TaskMcpTools.TASK).containsAll(writes)

        // Called anyway - a frozen tool list, a client that guessed - it is refused in words and nothing changes.
        val taskId = parked("Needs a box")
        val requestId = openRequest(taskId)
        for ((name, arguments) in listOf(
            TaskMcpTools.ANSWER to """{"task": $taskId, "decision": "approve"}""",
            TaskMcpTools.SAY to """{"task": $taskId, "said": "hello"}""",
            TaskMcpTools.STOP to """{"task": $taskId}""",
            TaskMcpTools.START_ISSUE_TASK to """{"issue": 1}""",
        )) {
            assertThat(call(name, arguments, reading).path("error").stringValue()).contains("may read")
        }
        assertThat(tasks.findById(taskId).orElseThrow().status).isEqualTo(TaskStatus.WAITING)
        assertThat(requests.findById(requestId).orElseThrow().decision).isNull()
        assertThat(messages.findAll()).isEmpty()
    }

    /** What a caller needs to see to know a task is waiting, and on what. */
    @Test
    fun `a task says it is waiting, and on which box`() {
        val taskId = parked("Needs a box", TaskCapability.BOX, subject = "local", asks = "I need to build it")
        val requestId = openRequest(taskId)

        val read = call(TaskMcpTools.TASK, """{"task": $taskId}""")

        assertThat(read.path("status").stringValue()).isEqualTo("WAITING")
        assertThat(read.path("title").stringValue()).isEqualTo("Needs a box")
        assertThat(read.path("waitingOn").path("request").asLong()).isEqualTo(requestId)
        assertThat(read.path("waitingOn").path("kind").stringValue()).isEqualTo("PERMISSION")
        assertThat(read.path("waitingOn").path("capability").stringValue()).isEqualTo("BOX")
        assertThat(read.path("waitingOn").path("subject").stringValue()).isEqualTo("local")
        assertThat(read.path("waitingOn").path("asks").stringValue()).isEqualTo("I need to build it")
        assertThat(read.path("waitingOn").path("next").stringValue()).contains(TaskMcpTools.ANSWER)
        assertThat(read.path("requests")).hasSize(1)
        assertThat(read.path("url").stringValue()).endsWith("/workspace/$workspaceId/tasks/$taskId")

        // A task that is not waiting has nothing open to name.
        tasks.findById(taskId).orElseThrow().let { it.status = TaskStatus.DONE; tasks.save(it) }
        requests.findById(requestId).orElseThrow().let { it.decision = TaskDecision.REFUSED; requests.save(it) }
        assertThat(call(TaskMcpTools.TASK, """{"task": $taskId}""").path("waitingOn").isNull).isTrue()
    }

    /** Not found in another workspace, and not found at all, in the same words. */
    @Test
    fun `a task is found in its own workspace and nowhere else`() {
        val taskId = parked("Mine")
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "elsewhere")).id)

        assertThat(call(TaskMcpTools.TASK, """{"task": $taskId}""", OrknuxScope(workspaceId = elsewhere, mayWrite = true)).path("error").stringValue())
            .isEqualTo("There is no task $taskId here")
        assertThat(call(TaskMcpTools.STOP, """{"task": $taskId}""", OrknuxScope(workspaceId = elsewhere, mayWrite = true)).path("error").stringValue())
            .isEqualTo("There is no task $taskId here")
        assertThat(tasks.findById(taskId).orElseThrow().status).isEqualTo(TaskStatus.WAITING)
        assertThat(call(TaskMcpTools.TASK, """{"task": 999999}""").path("error").stringValue()).contains("There is no task 999999")
        assertThat(call(TaskMcpTools.TASK, """{}""").path("error").stringValue()).contains("Which task")
    }

    /*
     * Somebody who cannot see the workspace never gets this far: the MCP door refuses them before a scope is
     * made, and the tools trust the scope they are handed, as every `actingIn` tool does. That is tested at the
     * door, task tools included, in [WorkspaceExclusionMcpTest].
     */

    /**
     * Approving grants exactly what was asked, records who granted it and puts
     * the task back to work - the page's approval, through the tool.
     */
    @Test
    fun `an approval grants what was asked and sets the task going`() {
        val taskId = parked("Needs access")
        val requestId = openRequest(taskId)

        val answer = call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "Approve"}""")

        assertThat(answer.path("status").stringValue()).isEqualTo("RUNNING")
        assertThat(answer.path("requests").single().path("decision").stringValue()).isEqualTo("GRANTED")
        assertThat(answer.path("requests").single().path("decidedBy").stringValue()).isEqualTo("alice")
        assertThat(answer.path("waitingOn").isNull).isTrue()
        val granted = grants.findAll().single()
        assertThat(granted.capability).isEqualTo(TaskCapability.ORKNUX)
        assertThat(granted.grantedBy).isEqualTo("alice")
        assertThat(requests.findById(requestId).orElseThrow().decision).isEqualTo(TaskDecision.GRANTED)
        assertThat(auditLines()).anyMatch { it.contains("Needs access") && it.contains("granted orknux") }
    }

    @Test
    fun `a refusal grants nothing and says so in the audit log`() {
        val taskId = parked("Needs access")
        val requestId = openRequest(taskId)

        val answer = call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "refuse", "request": $requestId}""")

        assertThat(answer.path("requests").single().path("decision").stringValue()).isEqualTo("REFUSED")
        assertThat(grants.findAll()).isEmpty()
        assertThat(auditLines()).anyMatch { it.contains("Needs access") && it.contains("refused orknux") }
    }

    /** Two people deciding the same request, or a caller answering the wrong kind: told, not obeyed. */
    @Test
    fun `an answer that does not fit the request is refused in words`() {
        val taskId = parked("Needs access")
        val requestId = openRequest(taskId)

        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId}""").path("error").stringValue()).contains("decision")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "maybe"}""").path("error").stringValue()).contains("approve, refuse, answer")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "answer", "said": "yes"}""").path("error").stringValue())
            .contains("is a permission, not a question")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "approve", "request": 999999}""").path("error").stringValue())
            .contains("has no request 999999")
        assertThat(requests.findById(requestId).orElseThrow().decision).isNull()

        call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "refuse"}""")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "approve", "request": $requestId}""").path("error").stringValue())
            .contains("already decided")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "approve"}""").path("error").stringValue())
            .contains("not waiting on anything")
        assertThat(grants.findAll()).isEmpty()
    }

    /** A question it parked on is answered in words, and the words go to the agent. */
    @Test
    fun `a question is answered in words`() {
        val taskId = parked("Needs an answer", kind = TaskRequestKind.QUESTION, asks = "Which environment?")
        val requestId = openRequest(taskId)

        val read = call(TaskMcpTools.TASK, """{"task": $taskId}""")
        assertThat(read.path("waitingOn").path("kind").stringValue()).isEqualTo("QUESTION")
        assertThat(read.path("waitingOn").path("asks").stringValue()).isEqualTo("Which environment?")

        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "approve"}""").path("error").stringValue())
            .contains("is a question")
        assertThat(call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "answer"}""").path("error").stringValue())
            .contains("Give it in `said`")
        assertThat(requests.findById(requestId).orElseThrow().decision).isNull()

        val answer = call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "answer", "said": "  Staging.  "}""")

        assertThat(answer.path("status").stringValue()).isEqualTo("RUNNING")
        val decided = requests.findById(requestId).orElseThrow()
        assertThat(decided.decision).isEqualTo(TaskDecision.ANSWERED)
        assertThat(decided.answer).isEqualTo("Staging.")
        assertThat(decided.decidedBy).isEqualTo("alice")
    }

    /**
     * Saying something is the page's box: written under the caller's name, not
     * yet read by the agent, and its words are not copied into the audit log.
     */
    @Test
    fun `a task can be told something, and the answer says it has not been read`() {
        val taskId = parked("Needs access")

        val answer = call(TaskMcpTools.SAY, """{"task": $taskId, "said": "  Make it a table.  "}""")

        assertThat(answer.path("messages").single().path("saidBy").stringValue()).isEqualTo("alice")
        assertThat(answer.path("messages").single().path("body").stringValue()).isEqualTo("Make it a table.")
        assertThat(answer.path("messages").single().path("readAt").isNull).isTrue()
        assertThat(messages.findAll().single().body).isEqualTo("Make it a table.")
        assertThat(auditLines()).anyMatch { it.contains("Needs access") && it.contains("given a message") }
        assertThat(auditLines()).noneMatch { it.contains("Make it a table") }

        assertThat(call(TaskMcpTools.SAY, """{"task": $taskId, "said": "   "}""").path("error").stringValue()).contains("said")
        assertThat(call(TaskMcpTools.SAY, """{"task": $taskId}""").path("error").stringValue()).contains("said")
        assertThat(messages.findAll()).hasSize(1)
    }

    @Test
    fun `a task is stopped, its open request refused, and it stays there to be read`() {
        val taskId = parked("Needs access")
        val requestId = openRequest(taskId)

        val answer = call(TaskMcpTools.STOP, """{"task": $taskId}""")

        assertThat(answer.path("status").stringValue()).isEqualTo("STOPPED")
        assertThat(answer.path("endedBecause").stringValue()).isEqualTo("stopped by alice")
        assertThat(tasks.findById(taskId).orElseThrow().status).isEqualTo(TaskStatus.STOPPED)
        assertThat(requests.findById(requestId).orElseThrow().decision).isEqualTo(TaskDecision.REFUSED)
        assertThat(auditLines()).contains("Task Needs access stopped")

        // Stopping is not deleting: the task is still there to be read, and stopping it again changes nothing.
        assertThat(call(TaskMcpTools.TASK, """{"task": $taskId}""").path("status").stringValue()).isEqualTo("STOPPED")
        assertThat(call(TaskMcpTools.STOP, """{"task": $taskId}""").path("status").stringValue()).isEqualTo("STOPPED")
    }

    @Test
    fun `mcp can set progress on any active task and refuses invalid values or terminal tasks`() {
        val taskId = parked("Long build")

        val updated = call(
            TaskMcpTools.SET_PROGRESS,
            """{"task": $taskId, "percent": 45, "remaining": 12, "note": "  Compiling module 2  "}""",
        )

        assertThat(updated.path("progressPercent").asInt()).isEqualTo(45)
        assertThat(updated.path("progressNote").stringValue()).isEqualTo("Compiling module 2")
        assertThat(updated.path("progressAt").stringValue()).isNotBlank()
        assertThat(updated.path("expectedFinishAt").stringValue()).isNotBlank()
        val stored = tasks.findById(taskId).orElseThrow()
        assertThat(stored.progressPercent).isEqualTo(45)
        assertThat(stored.progressNote).isEqualTo("Compiling module 2")
        assertThat(stored.expectedFinishAt).isNotNull()
        assertThat(auditLines()).contains("Task Long build progress set to 45%")

        // Reading the task back via orknux_task reflects the updated progress.
        val readBack = call(TaskMcpTools.TASK, """{"task": $taskId}""")
        assertThat(readBack.path("progressPercent").asInt()).isEqualTo(45)
        assertThat(readBack.path("progressNote").stringValue()).isEqualTo("Compiling module 2")

        // Omitting optional remaining and note clears them.
        val minimal = call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 80}""")
        assertThat(minimal.path("progressPercent").asInt()).isEqualTo(80)
        assertThat(minimal.path("progressNote").isNull).isTrue()
        assertThat(minimal.path("expectedFinishAt").isNull).isTrue()

        // Validation refusals.
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 101}""").path("error").stringValue()).contains("0 and 100")
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": -1}""").path("error").stringValue()).contains("0 and 100")
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 50, "remaining": -5}""").path("error").stringValue()).contains("non-negative")
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 50, "note": "line1\nline2"}""").path("error").stringValue()).contains("200")
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 50}""", as_ = OrknuxScope(workspaceId = workspaceId, mayWrite = false)).path("error").stringValue()).contains("not change")

        // Terminal task refusal.
        call(TaskMcpTools.STOP, """{"task": $taskId}""")
        assertThat(call(TaskMcpTools.SET_PROGRESS, """{"task": $taskId, "percent": 90}""").path("error").stringValue()).contains("STOPPED")
    }

    /**
     * Start by AI is the button's own path: the task is the issue's, linked
     * back to it, started by the agent the issue is assigned to, with the
     * announcement on the issue and the issue picked up - none of which
     * `orknux_start_task` does.
     */
    @Test
    fun `start by AI starts the issue's own task as the button does`() {
        issues.save(Issue(workspaceId = workspaceId, number = 1, title = "The reply is late", reporter = "alice"))
        val issue = issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!

        // Not assigned to anybody: refused in words, and no task is made.
        assertThat(call(TaskMcpTools.START_ISSUE_TASK, """{"issue": 1}""").path("error").stringValue())
            .contains("Issue #1 is not assigned to an agent")
        assertThat(call(TaskMcpTools.START_ISSUE_TASK, """{"issue": 99}""").path("error").stringValue()).contains("There is no issue #99")
        assertThat(call(TaskMcpTools.START_ISSUE_TASK, """{}""").path("error").stringValue()).contains("issue")
        assertThat(tasks.findAll()).isEmpty()

        call("orknux_update_issue", """{"issue": 1, "assignee": "Worker"}""")
        val started = call(TaskMcpTools.START_ISSUE_TASK, """{"issue": "#1", "thinking": "default"}""")

        val task = tasks.findAll().single()
        assertThat(started.path("id").asLong()).isEqualTo(task.id)
        assertThat(started.path("issue").asInt()).isEqualTo(1)
        assertThat(started.path("agent").stringValue()).isEqualTo("Worker")
        assertThat(started.path("url").stringValue()).endsWith("/workspace/$workspaceId/tasks/${task.id}")
        assertThat(started.path("issueUrl").stringValue()).endsWith("/workspace/$workspaceId/issues/1")
        assertThat(task.issueId).isEqualTo(issue.id)
        assertThat(task.agentId).isEqualTo(agentId)
        assertThat(task.createdBy).isEqualTo("alice")
        assertThat(auditLines()).anyMatch { it.startsWith("Task ") && it.endsWith(" started") }

        settle()
    }

    @Test
    fun `start by AI is refused for a closed issue and for one that already has a task working on it`() {
        issues.save(Issue(workspaceId = workspaceId, number = 1, title = "The reply is late", reporter = "alice"))
        val issue = issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!
        call("orknux_update_issue", """{"issue": 1, "assignee": "Worker"}""")

        // A task of the issue's own is already waiting.
        parked("Already going", issueId = issue.id)
        assertThat(call(TaskMcpTools.START_ISSUE_TASK, """{"issue": 1, "thinking": "default"}""").path("error").stringValue())
            .contains("Issue #1 already has a task working on it")

        call("orknux_set_issue_status", """{"issue": 1, "status": "CLOSED"}""")
        assertThat(call(TaskMcpTools.START_ISSUE_TASK, """{"issue": 1, "thinking": "default"}""").path("error").stringValue())
            .contains("Issue #1 is closed")
        assertThat(tasks.findAll()).hasSize(1)
    }

    /** The whole walk of the issue, from the tools and nothing else. */
    @Test
    fun `the loop from a waiting task to a stopped one needs nothing but these tools`() {
        val taskId = parked("Needs access")

        assertThat(call(TaskMcpTools.TASK, """{"task": $taskId}""").path("waitingOn").path("capability").stringValue()).isEqualTo("ORKNUX")
        call(TaskMcpTools.ANSWER, """{"task": $taskId, "decision": "approve"}""")
        call(TaskMcpTools.SAY, """{"task": $taskId, "said": "Keep it short."}""")
        val stopped = call(TaskMcpTools.STOP, """{"task": $taskId}""")

        assertThat(stopped.path("status").stringValue()).isEqualTo("STOPPED")
        assertThat(stopped.path("grants")).hasSize(1)
        assertThat(stopped.path("messages")).hasSize(1)
    }

    /** A task started for real runs on its own thread; let it fail against the provider that cannot answer before the next test clears the tables. */
    private fun settle() {
        val until = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < until && tasks.findAll().any { !it.status.over }) Thread.sleep(100)
    }

    private fun openRequest(taskId: Long): Long =
        requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).id!!

    /** A task at WAITING with one open request, written straight into the database. */
    private fun parked(
        title: String,
        capability: TaskCapability = TaskCapability.ORKNUX,
        kind: TaskRequestKind = TaskRequestKind.PERMISSION,
        subject: String? = null,
        asks: String = "I need to start the build",
        issueId: Long? = null,
    ): Long {
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = title,
                prompt = "Do the thing",
                agentId = agentId,
                modelId = modelId,
                issueId = issueId,
                status = TaskStatus.WAITING,
                createdBy = "alice",
                turnsAllowed = 10,
                secondsAllowed = 600,
                waitingUntil = OffsetDateTime.now().plusDays(1),
            ),
        )
        val id = requireNotNull(task.id)
        task.sessionId = recorder.open(workspaceId, "task", id.toString())
        tasks.save(task)
        requests.save(
            TaskRequest(
                taskId = id,
                kind = kind,
                capability = if (kind == TaskRequestKind.PERMISSION) capability else null,
                subject = subject,
                asks = asks,
            ),
        )
        return id
    }

    private fun agent(): Long = requireNotNull(
        agents.save(Agent(workspaceId = workspaceId, name = "Worker", type = AgentType.LLM, modelId = modelId)).id,
    )

    /** A provider that can never answer: `.invalid` cannot resolve, so nothing here reaches the network. */
    private fun model(): Long {
        val provider = providers.save(
            ModelProvider(workspaceId = workspaceId, name = "Nowhere", endpoint = "http://nowhere.invalid"),
        )
        return requireNotNull(
            models.save(LlmModel(providerId = requireNotNull(provider.id), name = "Stub", modelId = "stub")).id,
        )
    }
}
