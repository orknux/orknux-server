package io.mszymanski.orknux.server.task

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * A task whose agent, or model, is switched off: held and saying so, not failed
 * and not "working". Issue #40.
 *
 * The loop is asked directly, as [TaskLoopTest] asks it and for the same
 * reason: an engine runs a task on threads of its own. What is pinned here is
 * what a turn answers while something is switched off, what the API and the
 * log say, and that the turn after switching on is taken and finishes the
 * task. That switching on *nudges* the engine is [TaskPausesTest]'s, and that
 * a nudged engine asks a held task at once is [InlineTaskEngineWakeTest]'s -
 * each against a stand-in, so neither waits on a thread.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskPauseTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val loop: TaskLoop,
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
    @Autowired val orknuxTools: OrknuxTools,
) {

    private var workspaceId: Long = 0
    private var agentId: Long = 0
    private var modelId: Long = 0
    private lateinit var server: HttpServer

    /** How many times the stub model was asked: a held task asks it nothing. */
    private val asked = AtomicInteger()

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
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        asked.set(0)
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `switching an agent off pauses its running task with a reason, and does not fail it`() {
        val taskId = taskFor(serve { saying("Looking at last week's runs.") })
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)

        switchAgent(false)

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)

        // Held where it stood: still RUNNING, nothing spent, the model not asked again.
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.RUNNING)
        assertThat(task.endedBecause).isNull()
        assertThat(task.turnsSpent).isEqualTo(1)
        assertThat(asked.get()).isEqualTo(1)

        // The reason is in the task's API: the task itself, the list, and the issue's and the agent's tasks.
        val one = graphQlTester.document(
            "{ task(id: $taskId) { status paused { kind reason agentId agentName modelId modelName } } }",
        ).execute()
        one.path("task.status").entity(String::class.java).isEqualTo("RUNNING")
        one.path("task.paused.kind").entity(String::class.java).isEqualTo("AGENT_OFF")
        one.path("task.paused.reason").entity(String::class.java).isEqualTo("Worker is switched off")
        one.path("task.paused.agentId").entity(Long::class.java).isEqualTo(agentId)
        one.path("task.paused.agentName").entity(String::class.java).isEqualTo("Worker")
        one.path("task.paused.modelId").entity(Long::class.java).isEqualTo(modelId)

        graphQlTester.document("{ workspaceTasks(workspaceId: $workspaceId) { content { paused { reason } } } }")
            .execute().path("workspaceTasks.content[*].paused.reason").entityList(String::class.java)
            .containsExactly("Worker is switched off")

        graphQlTester.document("{ agentTasksInFlight(agentId: $agentId) { id } }")
            .execute().path("agentTasksInFlight[*].id").entityList(Long::class.java).containsExactly(taskId)

        // And in its log, and the audit, in words.
        assertThat(logOf(task)).anyMatch {
            it == "The task is paused: Worker was switched off by alice. It carries on when Worker is switched on again."
        }
        assertThat(audit.findAll().map { it.message })
            .contains("Task Build the report paused: Worker switched off")
    }

    @Test
    fun `switching the agent on again resumes the task, which takes its next turn and finishes`() {
        val taskId = taskFor(serve { finishing("Built it.") })
        switchAgent(false)
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)
        assertThat(asked.get()).isZero()

        switchAgent(true)

        val done = resumed(taskId)
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.outcome).isEqualTo("Built it.")
        assertThat(logOf(done)).anyMatch { it == "Worker was switched on again by alice, so the task carries on." }
        graphQlTester.document("{ task(id: $taskId) { paused { kind } } }")
            .execute().path("task.paused").valueIsNull()
        assertThat(audit.findAll().map { it.message })
            .contains("Task Build the report resumed: Worker switched on")
    }

    @Test
    fun `a model switched off pauses the task and says which, and switching it on resumes it`() {
        val taskId = taskFor(serve { finishing("Built it.") })

        switchModel(false)

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)
        // Held before it ever took a place, so it is still what it was made as: a place is what makes it RUNNING (#41).
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.QUEUED)
        assertThat(asked.get()).isZero()
        val paused = graphQlTester.document("{ task(id: $taskId) { paused { kind reason modelName } } }").execute()
        paused.path("task.paused.kind").entity(String::class.java).isEqualTo("MODEL_OFF")
        paused.path("task.paused.reason").entity(String::class.java).isEqualTo("The model Stub is switched off")
        paused.path("task.paused.modelName").entity(String::class.java).isEqualTo("Stub")

        switchModel(true)

        assertThat(resumed(taskId).status).isEqualTo(TaskStatus.DONE)
    }

    /** Both off, one switched on: still held, and the log says by what. */
    @Test
    fun `a task held twice stays held until both are on`() {
        val taskId = taskFor(serve { finishing("Built it.") })
        switchAgent(false)
        switchModel(false)

        switchAgent(true)

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)
        assertThat(asked.get()).isZero()
        assertThat(logOf(requireNotNull(tasks.findByIdOrNull(taskId)))).anyMatch {
            it == "Worker was switched on again by alice, but the task is still paused: The model Stub is switched off."
        }
    }

    @Test
    fun `a task between two tries of a model it could not reach says so`() {
        val taskId = taskFor(serve { finishing("Built it.") })
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        task.status = TaskStatus.RUNNING
        task.modelRetries = 2
        tasks.save(task)

        val paused = graphQlTester.document("{ task(id: $taskId) { paused { kind reason } } }").execute()
        paused.path("task.paused.kind").entity(String::class.java).isEqualTo("MODEL_UNREACHABLE")
        paused.path("task.paused.reason").entity(String::class.java)
            .isEqualTo("The model Stub could not be reached, trying again (2)")
    }

    @Test
    fun `a task that is over is not paused, and not among what the agent is doing`() {
        val taskId = taskFor(serve { finishing("Built it.") })
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        switchAgent(false)

        graphQlTester.document("{ task(id: $taskId) { status paused { kind } } }")
            .execute().path("task.paused").valueIsNull()
        graphQlTester.document("{ agentTasksInFlight(agentId: $agentId) { id } }")
            .execute().path("agentTasksInFlight[*].id").entityList(Long::class.java).hasSize(0)
        assertThat(logOf(requireNotNull(tasks.findByIdOrNull(taskId)))).noneMatch { it.contains("paused") }
    }

    /** The other door onto the same switch: an agent switched off from a conversation. */
    @Test
    fun `an agent switched off through the MCP tools pauses its tasks too, and the answer names them`() {
        val taskId = taskFor(serve { finishing("Built it.") })

        val off = orknuxTools.run(
            OrknuxScope(workspaceId = workspaceId, mayWrite = true),
            "orknux_set_agent_enabled",
            """{"agent": "Worker", "enabled": false}""",
        )

        assertThat(off).contains("\"tasks_paused\":[$taskId]")
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Paused::class.java)
        // Held before it ever took a place, so it is still what it was made as: a place is what makes it RUNNING (#41).
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.QUEUED)

        val on = orknuxTools.run(
            OrknuxScope(workspaceId = workspaceId, mayWrite = true),
            "orknux_set_agent_enabled",
            """{"agent": "Worker", "enabled": true}""",
        )

        assertThat(on).contains("\"tasks_resumed\":[$taskId]")
        assertThat(resumed(taskId).status).isEqualTo(TaskStatus.DONE)
    }

    private fun switchAgent(enabled: Boolean) {
        graphQlTester.document("mutation { setAgentEnabled(id: $agentId, enabled: $enabled) { id } }")
            .execute().path("setAgentEnabled.id").entity(Long::class.java).isEqualTo(agentId)
    }

    private fun switchModel(enabled: Boolean) {
        graphQlTester.document("mutation { setModelEnabled(id: $modelId, enabled: $enabled) { id } }")
            .execute().path("setModelEnabled.id").entity(Long::class.java).isEqualTo(modelId)
    }

    /** What the task's log says, a line each. */
    private fun logOf(task: Task): List<String> =
        events.findAll().filter { it.sessionId == task.sessionId }.map { it.content.orEmpty() }

    /**
     * The task after the turn that follows switching on.
     *
     * Switching on nudges the engine, and in a context whose engine is alive
     * that is what takes the turn - so it is given a few seconds to. It is not
     * relied on: a cached test context that was paused for another has had its
     * lifecycle beans stopped, and this engine's pool does not come back from
     * that, so a nudge there reaches nothing. Then the loop is asked here, as
     * every other test in this package asks it. Either way the same turn is
     * taken by the same loop, and what is asserted is what it left.
     */
    private fun resumed(taskId: Long): Task {
        val until = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < until) {
            val task = requireNotNull(tasks.findByIdOrNull(taskId))
            if (task.status.over) return task
            Thread.sleep(50)
        }
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        return requireNotNull(tasks.findByIdOrNull(taskId))
    }

    private fun taskFor(endpoint: String): Long {
        modelId = model(endpoint)
        agentId = agent("Worker", modelId)
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = "Build the report",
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

    private fun finishing(summary: String) = streamed(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"task_done","arguments":"{\"summary\":\"$summary\"}"}}]}}]}""",
        """{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
    )

    private fun saying(said: String) = streamed("""{"choices":[{"delta":{"content":"$said"}}]}""")

    private fun streamed(vararg frames: String) =
        frames.joinToString("\n\n", postfix = "\n\ndata: [DONE]\n\n") { "data: $it" }

    private fun serve(answer: (String) -> String): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            asked.incrementAndGet()
            val bytes = answer(body).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun agent(name: String, modelId: Long): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM, orknuxAccess: false }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "$name", modelId: $modelId }) { id } }""",
        ).execute()
        return id
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()

        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val PROMPT = "Write a report of last week's failed runs."
    }
}
