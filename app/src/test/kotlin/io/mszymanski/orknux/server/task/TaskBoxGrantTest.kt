package io.mszymanski.orknux.server.task

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.box.Box
import io.mszymanski.orknux.server.box.BoxRepository
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A box asked for from a task, approved, and then usable in it.
 *
 * Task 3 on issue 3: an agent with no box, which may not ask for tools in a
 * chat, was told by its briefing to ask with task_request_permission - which
 * had no box among what it could ask for. It asked for "tool box:local", a
 * person approved it, and the approval was a tool grant naming nothing: no
 * orkbox_* tool arrived, the agent's boxes stayed empty, and the agent asked
 * the person to add the box on its settings page instead.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskBoxGrantTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val loop: TaskLoop,
    @Autowired val service: TaskService,
    @Autowired val tasks: TaskRepository,
    @Autowired val requests: TaskRequestRepository,
    @Autowired val grants: TaskGrantRepository,
    @Autowired val messages: TaskMessageRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val boxRows: BoxRepository,
    @Autowired val taskWorker: TaskWorker,
    @Autowired val grantRequests: io.mszymanski.orknux.server.chat.GrantRequestTools,
    @Autowired val tools: io.mszymanski.orknux.server.chat.AgentTools,
    @Autowired val briefing: io.mszymanski.orknux.server.chat.AgentBriefing,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    /** Every request body the stub was sent. */
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        grants.deleteAll()
        messages.deleteAll()
        requests.deleteAll()
        tasks.deleteAll()
        news.deleteAll()
        events.deleteAll()
        sessions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        boxRows.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        received.clear()
        boxRows.save(Box(name = "gpu-1", label = "gpu", address = "http://gpu-1.invalid"))
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        boxRows.deleteAll()
    }

    /** Asked for as the briefing now says - capability box, by its label - and approved for the task. */
    @Test
    fun `a box approved for a task is usable in its next turn, and told`() {
        val taskId = taskFor(serveBox())

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)
        // Its briefing gives the call itself, although this agent may not ask in a chat: a task asks through its own request.
        assertThat(received.first()).contains("capability box and the label as name")
        assertThat(received.first()).doesNotContain("You may not ask for one yourself")

        approveAndRun(taskId)
    }

    /**
     * The shape the reported agent used: a tool named box:local. Refused, with
     * the call that asks for the box, rather than parked for a person to
     * approve into nothing - and asked again as the box, it is the box.
     */
    @Test
    fun `a box asked for as a tool is refused with how to ask for the box`() {
        val taskId = taskFor(serveBox(first = """{\"capability\":\"tool\",\"name\":\"box:gpu\",\"why\":\"to build\"}"""))

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)
        assertThat(received.any { it.contains("There is no tool called box:gpu") && it.contains("use capability box") }).isTrue()
        approveAndRun(taskId)
    }

    /** A tool nobody could be given is refused too: approving it would grant nothing that runs. */
    @Test
    fun `a tool that does not exist is refused rather than asked for`() {
        val taskId = taskFor(
            serve { body ->
                when {
                    body.contains("There is no tool called nothing_here") -> finishing("Did without it.")
                    else -> calling("task_request_permission", """{\"capability\":\"tool\",\"name\":\"nothing_here\",\"why\":\"to build\"}""")
                }
            },
        )

        assertThat(loop.advance(taskId)).isNotInstanceOf(TaskTurn.Parked::class.java)
        assertThat(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).isNull()
    }

    /** A label no box carries is refused in words, naming the ones there are. */
    @Test
    fun `a box nobody has is refused rather than asked for`() {
        val taskId = taskFor(
            serve { body ->
                when {
                    body.contains("There is no box labelled cuda") -> finishing("Did without it.")
                    else -> calling("task_request_permission", """{\"capability\":\"box\",\"name\":\"cuda\",\"why\":\"to build\"}""")
                }
            },
        )

        assertThat(loop.advance(taskId)).isNotInstanceOf(TaskTurn.Parked::class.java)
        assertThat(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).isNull()
        assertThat(received.last()).contains("There is no box labelled cuda").contains("gpu")
    }

    /**
     * Session 127 again: the person carried the task's session on in a chat.
     * The chat was briefed that tools_request was there to load and tool_load
     * said there was no such tool, because whether asking was offered was
     * decided by the session being a task's. It is the task's own turn that
     * asks through task_request_permission; a chat on its session asks as a chat.
     */
    @Test
    fun `a chat carrying a task's session may ask as any chat, and its briefing says what runs`() {
        val taskId = taskFor(serveBox())
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        val session = requireNotNull(task.sessionId)
        val row = agents.findAll().single()
        row.mayAskForTools = true
        agents.save(row)
        val fresh = requireNotNull(agents.findByIdOrNull(requireNotNull(row.id)))
        val worker = taskWorker.of(task).agent

        // The chat's turn, on the agent as it is: offered, and briefed the same way, session or none.
        assertThat(grantRequests.offered(fresh, session)).isTrue()
        assertThat(tools.offeringFor(fresh, null, session).let { it.core + it.searchable }.map { it.name }).contains("tools_request")
        assertThat(briefing.of(fresh, session = session)).contains("tools_request").doesNotContain("task_request_permission")
        assertThat(briefing.of(fresh)).contains("tools_request")
        // The task's own turn: not offered, and told the call that is.
        assertThat(grantRequests.offered(worker, session)).isFalse()
        assertThat(briefing.of(worker, session = session)).contains("capability box and the label as name")
        assertThat(grantRequests.run(worker, "tools_ungranted", "{}", session)).contains("task_request_permission")
    }

    private fun approveAndRun(taskId: Long) {
        val asked = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId))
        assertThat(asked.capability).isEqualTo(TaskCapability.BOX)
        assertThat(asked.subject).isEqualTo("gpu")

        service.approve(requireNotNull(asked.id), "alice")

        // For good: on the agent's own Boxes, written as a chat's approval writes it, with its audit line.
        val row = agents.findAll().single()
        assertThat(row.boxLabels).containsExactly("gpu")
        assertThat(audit.findAll().map { it.message }).contains("Agent Worker granted tools box:gpu (approved in a task)")
        // So a chat carrying the task's session on has the box tools without asking.
        val session = requireNotNull(requireNotNull(tasks.findByIdOrNull(taskId)).sessionId)
        assertThat(tools.offeringFor(row, null, session).let { it.core + it.searchable }.map { it.name }).contains("orkbox_list")

        received.clear()
        loop.advance(taskId)

        // Told what it was given and what comes with it, and the box tools are there.
        assertThat(received.first()).contains("has given you the box gpu, for good").contains("orkbox_list")
        // One called runs against the box rather than being refused.
        assertThat(received.last()).doesNotContain("has not been given any boxes").contains("gpu-1\\\"")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.DONE)
    }

    /**
     * Asks for a box with [first], then as the box where that was refused,
     * lists the boxes through tool_run once given one, and finishes.
     */
    private fun serveBox(first: String = BOX_ASKED): String = serve { body ->
        when {
            // orkbox_list's answer, a JSON string inside the request: the box by name, quoted.
            body.contains("gpu-1\\\"") -> finishing("Built it.")
            body.contains("has given you the box gpu") ->
                calling("tool_run", """{\"name\":\"orkbox_list\",\"arguments\":{}}""")
            body.contains("There is no tool called box:gpu") -> calling("task_request_permission", BOX_ASKED)
            else -> calling("task_request_permission", first)
        }
    }

    private fun taskFor(endpoint: String): Long {
        val modelId = model(endpoint)
        val agentId = graphQlTester.document(
            // As the reported agent: no Orknux access, and may not ask for tools in a chat.
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Worker", type: LLM, orknuxAccess: false, mayAskForTools: false }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Worker", modelId: $modelId }) { id } }""").execute()
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = "Build it",
                prompt = PROMPT,
                agentId = agentId,
                modelId = modelId,
                createdBy = "alice",
                turnsAllowed = 10,
                secondsAllowed = 600,
            ),
        )
        val id = requireNotNull(task.id)
        task.sessionId = recorder.open(workspaceId, "task", id.toString())
        recorder.userSaid(requireNotNull(task.sessionId), "alice", PROMPT)
        tasks.save(task)
        return id
    }

    private fun finishing(summary: String) = calling("task_done", """{\"summary\":\"$summary\"}""")

    private fun streamed(vararg frames: String) =
        frames.joinToString("\n\n", postfix = "\n\ndata: [DONE]\n\n") { "data: $it" }

    private fun calling(tool: String, arguments: String) = streamed(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"$tool","arguments":"$arguments"}}]}}]}""",
        """{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
    )

    private fun serve(answer: (String) -> String): String {
        val started = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        started.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val said = answer(body)
            val bytes = said.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", if (said.startsWith("data:")) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        started.start()
        server = started
        return "http://${started.address.hostString}:${started.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val PROMPT = "Build the project and run its tests."

        const val BOX_ASKED = """{\"capability\":\"box\",\"name\":\"box:gpu\",\"why\":\"I need to build the project\"}"""
    }
}
