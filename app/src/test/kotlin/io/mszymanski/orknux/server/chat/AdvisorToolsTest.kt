package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.AdvisorMoment
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentAdvisor
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.box.BoxSettings
import io.mszymanski.orknux.server.box.BoxTools
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskFinished
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An agent asking its advisors (#87): what an advisor is given, that it is
 * given nothing to work with, how often it may be asked, and the two moments
 * an agent can be held at until it has asked.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class AdvisorToolsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val advisors: AdvisorTools,
    @Autowired val sheds: SessionSheds,
    @Autowired val tools: AgentTools,
    @Autowired val taskTools: TaskTools,
    @Autowired val tasks: TaskRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val boxSettings: BoxSettings,
    @Autowired val mapper: ObjectMapper,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var modelId = 0L
    private lateinit var server: HttpServer
    private val received = CopyOnWriteArrayList<String>()

    /** What the provider answers with: a status, and the words where it is 200. */
    @Volatile
    private var answers: Pair<Int, String> = 200 to "Not in a patch release."

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "advisors")).id)
        conversation = recorder.open(workspaceId, "chat", "advisors-${System.nanoTime()}")
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.readAllBytes().decodeToString()
            val (status, said) = answers
            val body = if (status == 200) {
                """{"choices":[{"message":{"role":"assistant","content":"$said"}}],"usage":{"prompt_tokens":40,"completion_tokens":8}}"""
            } else {
                """{"error":{"message":"$said"}}"""
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        val endpoint = "http://${server.address.hostString}:${server.address.port}"
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        clean()
    }

    private fun clean() {
        received.clear()
        tasks.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun advisor(name: String, enabled: Boolean = true): Long = requireNotNull(
        agents.save(
            Agent(
                workspaceId = workspaceId, name = name, type = AgentType.LLM, modelId = modelId, enabled = enabled,
                systemPrompt = "You know databases.", tools = mutableListOf("web_search"),
            ),
        ).id,
    )

    private fun worker(vararg terms: AgentAdvisor, most: Int = 3, name: String = "Builder"): Agent = agents.save(
        Agent(
            workspaceId = workspaceId, name = name, type = AgentType.LLM, modelId = modelId,
            advisors = terms.toMutableList(), maxAdvisorQuestions = most,
        ),
    )

    /** One call as the round makes it: written down before it runs, and its answer after. */
    private fun ask(shed: ToolShed, question: String, of: String? = null): JsonNode {
        val arguments = mapper.writeValueAsString(listOfNotNull(of?.let { "advisor" to it }, "question" to question).toMap())
        val line = recorder.toolCalled(conversation, AdvisorTools.ASK, arguments)
        val result = shed.run(ToolCall(id = "c-${System.nanoTime()}", name = AdvisorTools.ASK, arguments = arguments))
        recorder.toolReturned(line, result)
        return mapper.readTree(result)
    }

    @Test
    fun `an advisor answers inside the call, from the conversation and its own instructions, with no tools`() {
        recorder.userSaid(conversation, "alice", "Can we drop the old column in this release?")
        recorder.toolReturned(recorder.toolCalled(conversation, "read_file", """{"path":"V791.sql"}"""), "DROP COLUMN old_name;")
        val agent = worker(AgentAdvisor(advisor("Senior Engineer"), "Before changing the database"))
        val shed = requireNotNull(advisors.shed(agent, conversation))

        val said = ask(shed, "Is dropping it safe?")

        assertThat(said.path("advice").stringValue()).isEqualTo("Not in a patch release.")
        assertThat(said.path("advisor").stringValue()).isEqualTo("Senior Engineer")
        assertThat(said.path("tokens").asInt()).isEqualTo(48)
        val sent = mapper.readTree(received.single())
        assertThat(sent.has("tools")).isFalse()
        val turns = sent.path("messages").values().map { it.path("role").stringValue() to it.path("content").asString() }
        assertThat(turns.map { it.first }).containsExactly("system", "user")
        assertThat(turns[0].second).startsWith("You know databases.").contains("You are Senior Engineer").contains("Builder")
        assertThat(turns[1].second).contains("alice: Can we drop the old column").contains("DROP COLUMN old_name;").endsWith("Is dropping it safe?")
        // Its tokens are the asking conversation's, and no session of its own is opened.
        assertThat(sessions.findById(conversation).get().spentInputTokens).isEqualTo(40)
        assertThat(sessions.findByParentSessionIdOrderByCreatedAtAscIdAsc(conversation)).isEmpty()
        assertThat(shed.briefing()).contains("Senior Engineer: ask when this applies: Before changing the database")
    }

    @Test
    fun `one that does not see the conversation is given the question alone`() {
        recorder.userSaid(conversation, "alice", "The password is in the vault.")
        val shed = requireNotNull(advisors.shed(worker(AgentAdvisor(advisor("Security"), seesConversation = false)), conversation))

        ask(shed, "Is a cookie enough here?")

        assertThat(received.single()).contains("Is a cookie enough here?").doesNotContain("vault")
        assertThat(shed.briefing()).contains("It sees only your question")
    }

    @Test
    fun `a turn puts at most as many questions as it may, and the next turn starts again`() {
        val agent = worker(AgentAdvisor(advisor("Senior Engineer")), AgentAdvisor(advisor("Security")), most = 2)
        val shed = requireNotNull(advisors.shed(agent, conversation))

        assertThat(ask(shed, "One?").path("error").stringValue()).contains("Senior Engineer, Security")
        assertThat(ask(shed, "One?", of = "security").has("advice")).isTrue()
        assertThat(ask(shed, "Two?", of = "Security").has("advice")).isTrue()
        assertThat(ask(shed, "Three?", of = "Security").path("error").stringValue()).contains("asked 2 questions")
        assertThat(received).hasSize(2)
        assertThat(ask(requireNotNull(advisors.shed(agent, conversation)), "Three?", of = "Security").has("advice")).isTrue()
    }

    @Test
    fun `the tool is lent only where there is an advisor who can answer`() {
        fun lent(agent: Agent) = sheds.of(agent, conversation)?.specs().orEmpty().any { it.name == AdvisorTools.ASK }
        val nobody = worker(name = "B0")
        assertThat(lent(nobody)).isFalse()
        assertThat(lent(worker(AgentAdvisor(advisor("Switched off", enabled = false)), name = "B1"))).isFalse()
        assertThat(lent(worker(AgentAdvisor(987_654), name = "B2"))).isFalse()
        assertThat(lent(worker(AgentAdvisor(advisor("There")), name = "B3"))).isTrue()
        assertThat(advisors.shed(worker(AgentAdvisor(advisor("There too")), name = "B4"), null)).isNull()
    }

    @Test
    fun `a task is not finished before the advisor it has to ask was asked`() {
        val agent = worker(
            AgentAdvisor(advisor("Other")),
            AgentAdvisor(advisor("Reviewer"), mustAsk = AdvisorMoment.BEFORE_FINISHING),
            most = 1,
        )
        val task = tasks.save(Task(workspaceId = workspaceId, title = "Ship it", prompt = "Ship it", agentId = agent.id, createdBy = "alice", turnsAllowed = 5, secondsAllowed = 600).also { it.sessionId = conversation })
        val done = ToolCall(id = "d", name = TaskTools.DONE, arguments = """{"summary":"Shipped."}""")
        val finishing = taskTools.shed(task, agent = agent)

        assertThat(finishing.run(done)).contains("Ask Reviewer with ask_advisor first").contains("finishing a task")
        val shed = requireNotNull(advisors.shed(agent, conversation))
        ask(shed, "Anything?", of = "Other")
        assertThat(finishing.run(done)).contains("Ask Reviewer")
        // The turn's one question went to somebody else; the one it has to ask is not refused for that.
        // And asked is enough: a model that is down is not the agent's to wait for.
        answers = 401 to "no such key"
        assertThat(ask(shed, "Is it done?", of = "Reviewer").path("error").stringValue()).contains("Reviewer could not answer")
        assertThatThrownBy { finishing.run(done) }.isInstanceOf(TaskFinished::class.java)
    }

    @Test
    fun `an advisor who is gone or switched off holds nothing up`() {
        val agent = worker(
            AgentAdvisor(987_654, mustAsk = AdvisorMoment.BEFORE_FINISHING),
            AgentAdvisor(advisor("Off", enabled = false), mustAsk = AdvisorMoment.BEFORE_FINISHING),
        )
        assertThat(advisors.owed(agent, conversation, AdvisorMoment.BEFORE_FINISHING)).isNull()
    }

    @Test
    fun `a push from a box waits for the advisor, and nothing else does`() {
        boxSettings.setLocalLocation(root.toString(), "alice")
        boxSettings.setLocalRuntime("local", "alice")
        val agent = agents.save(worker(AgentAdvisor(advisor("Reviewer"), mustAsk = AdvisorMoment.BEFORE_PULL_REQUEST)).apply { boxLabels = listOf("local") })
        fun call(name: String, args: Map<String, Any?>) =
            mapper.readTree(tools.run(agent, ToolCall("b-${System.nanoTime()}", name, mapper.writeValueAsString(args)), conversation))
        val session = call(BoxTools.OPEN, mapOf("box" to "local")).path("session").asLong()
        fun run(command: String) = call(BoxTools.EXEC, mapOf("session" to session, "command" to command))

        assertThat(run("echo hello").path("exitCode").asInt()).isZero()
        listOf("cd x && git push origin fix", "gh pr create --fill").forEach {
            assertThat(run(it).path("error").stringValue()).describedAs(it).contains("Ask Reviewer with ask_advisor first")
        }
        ask(requireNotNull(advisors.shed(agent, conversation)), "Ready to push?")
        assertThat(run("git push origin fix").has("exitCode")).isTrue()
    }

    @Test
    fun `an agent's advisors are saved with their terms, checked, and written down`() {
        val senior = advisor("Senior Engineer")
        val agent = worker()
        fun save(advisors: String, extra: String = "") = graphQlTester.document(
            """mutation { updateAgent(id: ${agent.id}, input: { name: "Builder", advisors: [$advisors] $extra }) {
                 advisors { agentId whenToAsk seesConversation mustAsk } maxAdvisorQuestions } }""",
        ).execute()
        fun refused(advisors: String, extra: String = "") =
            requireNotNull(save(advisors, extra).returnResponse().errors.single().extensions)["code"]

        val saved = save("""{ agentId: $senior, whenToAsk: "  Before a migration ", mustAsk: BEFORE_PULL_REQUEST }""", "maxAdvisorQuestions: 5")
        assertThat(saved.path("updateAgent.advisors").entityList(Map::class.java).get()).containsExactly(
            mapOf("agentId" to "$senior", "whenToAsk" to "Before a migration", "seesConversation" to true, "mustAsk" to "BEFORE_PULL_REQUEST"),
        )
        saved.path("updateAgent.maxAdvisorQuestions").entity(Int::class.java).isEqualTo(5)
        assertThat(audit.findAll().map { it.message }).contains("Agent Builder advisors set to Senior Engineer (sees the conversation)")

        assertThat(refused("{ agentId: ${agent.id} }")).isEqualTo("AgentCannotAskItself")
        assertThat(refused("{ agentId: 987654 }")).isEqualTo("AgentUnreachable")
        assertThat(refused("""{ agentId: $senior, whenToAsk: "${"x".repeat(1001)}" }""")).isEqualTo("AgentAdvisorSentenceTooLong")
        assertThat(refused("", "maxAdvisorQuestions: 21")).isEqualTo("AgentAdvisorQuestionsInvalid")

        // A save that says nothing of them leaves them, and an empty list clears them.
        graphQlTester.document("""mutation { updateAgent(id: ${agent.id}, input: { name: "Builder" }) { advisors { agentId } } }""")
            .execute().path("updateAgent.advisors").entityList(Map::class.java).hasSize(1)
        save("").path("updateAgent.advisors").entityList(Map::class.java).hasSize(0)
    }
}
