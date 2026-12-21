package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ChatGeneration
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.GrantRequestTools
import io.mszymanski.orknux.server.chat.QuestionTools
import io.mszymanski.orknux.server.interaction.InteractionItem
import io.mszymanski.orknux.server.interaction.InteractionOption
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The real MCP tool surface, page turn and card handlers, with a stub provider. */
@SpringBootTest(properties = ["orknux.web.base-url=https://orknux.example.com"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChatMcpToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val mcp: McpAPI,
    @Autowired val graph: ExecutionGraphQlServiceTester,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val generations: ChatGenerations,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val interactions: Interactions,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private var workspaceId = 0L
    private var modelId = 0L
    private var agentId = 0L
    private var server: HttpServer? = null
    private val replies = ConcurrentLinkedQueue<() -> String>()
    private var release = CountDownLatch(1)

    @BeforeEach
    fun setup() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mcp-chat-${System.nanoTime()}")).id)
        val endpoint = serve()
        val provider = graph.document("""mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""")
            .execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        modelId = graph.document("""mutation { createModel(input: { providerId: $provider, name: "Stub model", modelId: "stub", kind: CHAT }) { id } }""")
            .execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
        agentId = graph.document("""mutation { createAgent(input: { workspaceId: $workspaceId, name: "Helper", type: LLM }) { id } }""")
            .execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graph.document("""mutation { updateAgent(id: $agentId, input: { name: "Helper", modelId: $modelId }) { id } }""").execute().errors().verify()
    }

    @AfterEach
    fun stop() {
        release.countDown()
        server?.stop(0)
    }

    private fun scope(write: Boolean = true) = OrknuxScope(workspaceId, mayWrite = write)
    private fun call(name: String, args: Map<String, Any?> = emptyMap(), write: Boolean = true): JsonNode =
        mapper.readTree(tools.run(scope(write), name, mapper.writeValueAsString(args)))

    /** Exercises the actual MCP endpoint's dispatch and result envelope, not just the service. */
    private fun rpc(name: String, args: Map<String, Any?>): JsonNode {
        val body = mapper.valueToTree<JsonNode>(mapOf(
            "jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mapOf("name" to name, "arguments" to args),
        ))
        val result = mcp.rpc(workspaceId, body, MockHttpServletRequest()).get(30, TimeUnit.SECONDS)
        val envelope = mapper.valueToTree<JsonNode>(result.body)
        val text = envelope.path("result").path("content").first().path("text").stringValue()
        return mapper.readTree(text)
    }

    private fun start(): Long {
        val made = rpc(ChatMcpTools.START, mapOf("agent" to "Helper"))
        assertThat(made.has("error")).isFalse()
        assertThat(made.path("url").stringValue()).startsWith("https://orknux.example.com/chat/")
        return made.path("id").asLong()
    }

    @Test
    fun `from MCP start an agent chat say and read the answer back in pages`() {
        replies.add { answered("Hello from the stub.") }
        val id = start()
        val said = rpc(ChatMcpTools.SAY, mapOf("chat" to id, "message" to "Hello", "wait_seconds" to 10))
        assertThat(said.has("error")).isFalse()
        assertThat(said.path("running").asBoolean()).isFalse()
        assertThat(said.path("messages").values().map { it.path("text").stringValue() }).contains("Hello", "Hello from the stub.")

        val first = rpc(ChatMcpTools.MESSAGES, mapOf("chat" to id, "limit" to 1))
        val next = rpc(ChatMcpTools.MESSAGES, mapOf("chat" to id, "after" to first.path("next").asLong(), "limit" to 1))
        assertThat(first.path("messages").first().path("text").stringValue()).isEqualTo("Hello")
        assertThat(next.path("messages").first().path("text").stringValue()).isEqualTo("Hello from the stub.")
        val end = rpc(ChatMcpTools.MESSAGES, mapOf("chat" to id, "after" to next.path("next").asLong()))
        assertThat(end.path("messages").size()).isZero()
        assertThat(end.path("next").asLong()).isEqualTo(next.path("next").asLong())
        assertThat(rpc(ChatMcpTools.CHATS, emptyMap()).path("chats").values().map { it.path("id").asLong() }).contains(id)
    }

    @Test
    fun `a slow answer survives a bounded wait and is readable later`() {
        val entered = CountDownLatch(1)
        replies.add { entered.countDown(); release.await(20, TimeUnit.SECONDS); answered("Eventually.") }
        val id = start()
        val said = rpc(ChatMcpTools.SAY, mapOf("chat" to id, "message" to "Think", "wait_seconds" to 1))
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue()
        assertThat(said.path("running").asBoolean()).isTrue()
        release.countDown()
        assertThat(generations.awaitIdle(id, 10_000)).isTrue()
        assertThat(call(ChatMcpTools.MESSAGES, mapOf("chat" to id)).toString()).contains("Eventually.")
    }

    @Test
    fun `a model chat and an optional first message use the same send`() {
        replies.add { answered("Model reply.") }
        val started = rpc(ChatMcpTools.START, mapOf("model" to modelId, "message" to "Hi", "wait_seconds" to 10))
        assertThat(started.has("error")).isFalse()
        assertThat(started.toString()).contains("Model reply.")
        val id = started.path("id").asLong()
        assertThat(call(ChatMcpTools.CHATS).path("chats").values().first { it.path("id").asLong() == id }.path("modelName").stringValue()).isEqualTo("Stub model")
    }

    @Test
    fun `a grant request is listed and the same card grants or refuses it with an audit`() {
        val id = start()
        replies.add { answered("Ready.") }
        rpc(ChatMcpTools.SAY, mapOf("chat" to id, "message" to "Hello", "wait_seconds" to 10))
        val chat = requireNotNull(service.session(id))
        val agent = requireNotNull(agents.findByIdOrNull(agentId))
        agent.hiddenTools = (agent.hiddenTools + "date_now").toMutableList()
        agents.save(agent)
        val asked = interactions.ask(workspaceId, requireNotNull(chat.llmSessionId), GrantRequestTools.KIND, agentId, "Helper", "May I have date_now?",
            listOf(InteractionOption(GrantRequestTools.ACCEPT, "Accept"), InteractionOption(GrantRequestTools.REFUSE, "Refuse")),
            items = listOf(InteractionItem("date_now", "built-in tool")))
        val requestId = requireNotNull(asked.id)
        val listed = rpc(ChatMcpTools.REQUESTS, mapOf("chat" to id))
        assertThat(listed.path("requests").values().map { it.path("id").asLong() }).contains(requestId)
        replies.add { answered("Thank you.") }
        val approved = rpc(ChatMcpTools.ANSWER, mapOf("chat" to id, "request" to requestId, "decision" to "approve"))
        assertThat(approved.has("error")).isFalse()
        assertThat(requests.findByIdOrNull(requestId)!!.chosen).isEqualTo(GrantRequestTools.ACCEPT)
        assertThat(agents.findByIdOrNull(agentId)!!.hiddenTools).doesNotContain("date_now")
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("Request $requestId") && it.contains("answered") }
        assertThat(call(ChatMcpTools.ANSWER, mapOf("chat" to id, "request" to requestId, "decision" to "approve")).path("error").stringValue()).contains("already")
        generations.awaitIdle(id, 10_000)

        val refused = interactions.ask(workspaceId, requireNotNull(chat.llmSessionId), GrantRequestTools.KIND, agentId, "Helper", "May I?",
            listOf(InteractionOption(GrantRequestTools.ACCEPT, "Accept"), InteractionOption(GrantRequestTools.REFUSE, "Refuse")))
        replies.add { answered("Understood.") }
        val declined = call(ChatMcpTools.ANSWER, mapOf("chat" to id, "request" to refused.id, "decision" to "refuse"))
        assertThat(declined.has("error")).isFalse()
        assertThat(requests.findByIdOrNull(refused.id!!)!!.chosen).isEqualTo(GrantRequestTools.REFUSE)
        generations.awaitIdle(id, 10_000)
    }

    @Test
    fun `a question takes multiple options and words and reports the card's answer`() {
        val id = start()
        replies.add { answered("Ready.") }
        rpc(ChatMcpTools.SAY, mapOf("chat" to id, "message" to "Hello", "wait_seconds" to 10))
        val session = requireNotNull(service.session(id)?.llmSessionId)
        val question = interactions.ask(workspaceId, session, QuestionTools.KIND, agentId, "Helper", "Which?",
            listOf(InteractionOption("1", "First"), InteractionOption("2", "Second")), multiple = true, allowsText = true)
        val requestId = requireNotNull(question.id)
        assertThat(call(ChatMcpTools.REQUESTS, mapOf("chat" to id)).toString()).contains("First", "Second")
        replies.add { answered("Got it.") }
        val answer = rpc(ChatMcpTools.ANSWER, mapOf("chat" to id, "request" to requestId, "options" to listOf("1", "2"), "text" to "also third"))
        assertThat(answer.has("error")).isFalse()
        assertThat(requests.findByIdOrNull(requestId)!!.chosen).isEqualTo("1,2")
        assertThat(requests.findByIdOrNull(requestId)!!.answerText).isEqualTo("also third")
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("Request $requestId") }
        generations.awaitIdle(id, 10_000)
    }

    @Test
    fun `the stop tool interrupts a running generation`() {
        val id = start()
        val generation = ChatGeneration()
        assertThat(generations.registerIfIdle(id, generation)).isTrue()
        // Release when interrupted, just as the stream's worker does.
        Thread.ofVirtual().start {
            while (!generation.hangup.hungUp) Thread.sleep(5)
            generations.release(id, generation)
        }
        val stopped = rpc(ChatMcpTools.STOP, mapOf("chat" to id))
        assertThat(generation.hangup.hungUp).isTrue()
        assertThat(stopped.path("running").asBoolean()).isFalse()
    }

    @Test
    fun `write scope and chat ownership are enforced including for a Claude Code chat`() {
        val id = start()
        val own = requireNotNull(service.session(id))
        val theirs = requireNotNull(chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Private", userId = "bob", answeredBy = io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE)).id)
        assertThat(call(ChatMcpTools.CHATS).toString()).contains(own.title).doesNotContain("Private")
        for (name in listOf(ChatMcpTools.MESSAGES, ChatMcpTools.REQUESTS, ChatMcpTools.SAY, ChatMcpTools.STOP)) {
            assertThat(call(name, mapOf("chat" to theirs, "message" to "hi")).path("error").stringValue()).contains("no chat")
        }
        assertThat(call(ChatMcpTools.SAY, mapOf("chat" to id, "message" to "hi"), write = false).path("error").stringValue()).contains("not change")
        assertThat(tools.specs(scope(false)).map { it.name }).doesNotContain(ChatMcpTools.START, ChatMcpTools.SAY, ChatMcpTools.ANSWER, ChatMcpTools.STOP)
        assertThat(tools.specs(scope(false)).map { it.name }).contains(ChatMcpTools.CHATS, ChatMcpTools.MESSAGES, ChatMcpTools.REQUESTS)
        assertThat(mapper.readTree(tools.run(OrknuxScope(workspaceId, mayWrite = true, actor = "Helper"), ChatMcpTools.CHATS, "{}")).path("error").asString())
            .describedAs("an agent's actor must not borrow a person's chats").contains("signed-in person")
    }

    @Test
    fun `a chat in another workspace and a request on another chat are not reachable`() {
        val id = start()
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        val other = requireNotNull(chats.save(ChatSession(workspaceId = elsewhere, conversationId = UUID.randomUUID().toString(), title = "Elsewhere", userId = "alice")).id)
        assertThat(call(ChatMcpTools.MESSAGES, mapOf("chat" to other)).path("error").stringValue()).contains("no chat")
        assertThat(call(ChatMcpTools.ANSWER, mapOf("chat" to id, "request" to 999999L, "decision" to "approve")).path("error").stringValue()).contains("no request")
    }

    private fun answered(text: String) = """{"choices":[{"message":{"role":"assistant","content":"$text"}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}"""

    private fun serve(): String {
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        made.createContext("/chat/completions") { exchange ->
            exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = (replies.poll()?.invoke() ?: answered("Out of script.")).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        made.start()
        server = made
        return "http://${made.address.hostString}:${made.address.port}"
    }
}
