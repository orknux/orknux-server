package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.llm.SessionFrames
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Pageable
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Chatting with a model directly: a chat with a model and no agent.
 *
 * It used to be a hidden plain agent per model, saved and listed on the
 * Agents page; now nothing is saved, and the chat answers as the same bare
 * agent made for the turn ([ModelChats]). What is held here: the model answers
 * with nothing in front of it - no tools, no system turn - and the chat keeps
 * a session as an agent's does; no agent is made; a model this workspace may
 * not chat with is refused in words; a chat moves between a model and an
 * agent and back, with the session's frame made again each time; a message
 * written into its turn is answered; a chat naming nobody is still opened on
 * an agent; and a review of such a chat is booked to the model in the ratings
 * report.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ModelChatTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val frames: SessionFrames,
    @Autowired val service: ChatService,
) {
    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val received = CopyOnWriteArrayList<String>()
    private val mapper = ObjectMapper()

    @BeforeEach
    fun make() {
        workspaceId = workspace()
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `a chat on a model is answered by the model alone, and no agent is made for it`() {
        val endpoint = serve()
        val modelId = model(workspaceId, "Gemma", endpoint = endpoint)

        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, modelId: $modelId }) { id agentId agentName modelId modelName providerType } }""",
        ).execute().errors().verify()
            .path("startChat.agentId").valueIsNull()
            .path("startChat.agentName").valueIsNull()
            .path("startChat.modelId").entity(Long::class.java).isEqualTo(modelId)
            .path("startChat.modelName").entity(String::class.java).isEqualTo("Gemma")
            .path("startChat.providerType").hasValue()
            .path("startChat.id").entity(Long::class.java).get()

        val sent = send(chatId, "Hello")
        assertThat(sent.path("model").asString()).isEqualTo("gemma")
        assertThat(sent.has("tools")).describedAs("tools sent to a model on its own: %s", sent).isFalse()
        assertThat(systemOf(sent)).describedAs("system turn of a model on its own").isNull()

        graphQlTester.document("""{ chatMessages(id: $chatId) { role content } }""")
            .execute().errors().verify()
            .path("chatMessages[*].role").entityList(String::class.java).containsExactly("user", "assistant")
            .path("chatMessages[1].content").entity(String::class.java).isEqualTo("Hello back.")

        // Kept in a session, as an agent's turn is: that is what a message written mid-turn is read from.
        val chat = requireNotNull(chats.findById(chatId).orElse(null))
        assertThat(chat.agentId).isNull()
        assertThat(chat.llmSessionId).isNotNull()
        // And the session's frame is the model's, keyed apart from any saved agent.
        val frame = requireNotNull(frames.read(requireNotNull(chat.llmSessionId)))
        assertThat(frame.agentId).isEqualTo(-1L)
        assertThat(frame.modelId).isEqualTo(modelId)
        assertThat(frame.tools).isEmpty()

        // Nothing on the Agents page.
        assertThat(agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content).isEmpty()
        graphQlTester.document("""{ workspaceAgents(workspaceId: $workspaceId) { totalElements } }""")
            .execute().errors().verify()
            .path("workspaceAgents.totalElements").entity(Int::class.java).isEqualTo(0)
    }

    @Test
    fun `a model that does not answer questions, or is not this workspace's, is refused in words`() {
        val ears = model(workspaceId, "Whisper", kind = "TRANSCRIPTION", endpoint = "http://models.invalid")
        val elsewhere = workspace()
        val theirs = model(elsewhere, "Theirs", endpoint = "http://models.invalid")
        val chatId = chatOn(model(workspaceId, "Mine", endpoint = "http://models.invalid"))

        graphQlTester.document("""mutation { chooseChatModel(id: $chatId, modelId: $ears) { id } }""")
            .execute().errors().satisfy { errors ->
                assertThat(errors.single().message).contains("Whisper").contains("does not answer questions")
                assertThat(errors.single().extensions["code"]).isEqualTo("ChatModelNotChat")
            }
        graphQlTester.document("""mutation { startChat(input: { workspaceId: $workspaceId, modelId: $ears }) { id } }""")
            .execute().errors().satisfy { errors ->
                assertThat(errors.single().extensions["code"]).isEqualTo("ChatModelNotChat")
            }
        listOf(theirs, 987654321L).forEach { modelId ->
            graphQlTester.document("""mutation { chooseChatModel(id: $chatId, modelId: $modelId) { id } }""")
                .execute().errors().satisfy { errors ->
                    assertThat(errors.single().extensions["code"]).isEqualTo("ChatModelUnreachable")
                }
        }
        assertThat(agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content).isEmpty()
    }

    @Test
    fun `a chat moves between an agent and a model, and its frame is made again each time`() {
        val endpoint = serve()
        val first = model(workspaceId, "First", endpoint = endpoint)
        val second = model(workspaceId, "Second", endpoint = endpoint)
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Writer", type: LLM }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Writer", modelId: $first }) { id } }""")
            .execute().errors().verify()

        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, agentId: $agentId }) { id } }""",
        ).execute().errors().verify().path("startChat.id").entity(Long::class.java).get()
        val asAgent = send(chatId, "one")
        assertThat(systemOf(asAgent)).describedAs("an agent is briefed").contains("How you run")
        assertThat(frameOf(chatId).agentId).isEqualTo(agentId)

        // To a model: the agent comes off, and the next turn is the model's, bare.
        graphQlTester.document("""mutation { chooseChatModel(id: $chatId, modelId: $second) { agentId modelId modelName } }""")
            .execute().errors().verify()
            .path("chooseChatModel.agentId").valueIsNull()
            .path("chooseChatModel.modelId").entity(Long::class.java).isEqualTo(second)
            .path("chooseChatModel.modelName").entity(String::class.java).isEqualTo("Second")
        val asModel = send(chatId, "two")
        assertThat(asModel.path("model").asString()).isEqualTo("second")
        assertThat(asModel.has("tools")).isFalse()
        assertThat(systemOf(asModel)).isNull()
        assertThat(frameOf(chatId).let { it.agentId to it.modelId }).isEqualTo(-1L to second)

        // To another model: the frame follows it.
        graphQlTester.document("""mutation { chooseChatModel(id: $chatId, modelId: $first) { modelId } }""").execute().errors().verify()
        assertThat(send(chatId, "three").path("model").asString()).isEqualTo("first")
        assertThat(frameOf(chatId).let { it.agentId to it.modelId }).isEqualTo(-1L to first)

        // And back to the agent, briefed and holding its tools again.
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { agentId } }""")
            .execute().errors().verify().path("chooseChatAgent.agentId").entity(Long::class.java).isEqualTo(agentId)
        assertThat(systemOf(send(chatId, "four"))).contains("How you run")
        assertThat(frameOf(chatId).agentId).isEqualTo(agentId)

        // The whole conversation is one thread, whoever answered each turn.
        graphQlTester.document("""{ chatMessages(id: $chatId) { role } }""").execute().errors().verify()
            .path("chatMessages[*].role").entityList(String::class.java)
            .containsExactly("user", "assistant", "user", "assistant", "user", "assistant", "user", "assistant")
    }

    /*
     * Written into its turn, a message reaches a chat on a model as it reaches
     * an agent's: left in the session's inbox, which wakes the chat, and read
     * in front of the model. It used to be refused - a bare model answered in
     * one call and had no round to read anything in - and a turn with nothing
     * granted read nothing from the inbox, so the woken turn was sent no
     * message at all.
     */
    @Test
    fun `a message written into a chat on a model is answered`() {
        val modelId = model(workspaceId, "Told", endpoint = serve())
        val chatId = chatOn(modelId)
        send(chatId, "hi")
        received.clear()

        service.postDuringTurn(chatId, "alice", "and in French?")

        org.awaitility.Awaitility.await().pollInSameThread().atMost(java.time.Duration.ofSeconds(20)).until { contents(chatId).size == 4 }
        assertThat(contents(chatId)).containsExactly("hi", "Hello back.", "and in French?", "Hello back.")
        val asked = received.map { mapper.readTree(it) }.single()
        val sent = asked.path("messages").values().map { it.path("content").asString() }
        assertThat(sent.take(2)).describedAs("what the woken turn sent the model").containsExactly("hi", "Hello back.")
        assertThat(sent.drop(2).single()).contains("and in French?")
        assertThat(asked.has("tools")).isFalse()
    }

    private fun contents(chatId: Long): List<String> =
        graphQlTester.document("""{ chatMessages(id: $chatId) { content } }""").execute()
            .path("chatMessages[*].content").entityList(String::class.java).get()

    /*
     * A chat naming nobody opens on the last agent, never on a model: the row
     * of a chat on a model cannot say whether the model was picked or its agent
     * deleted. The page names the model where one was picked.
     */
    @Test
    fun `a new chat naming nobody after one on a model opens on the last agent, and one naming the model on it`() {
        val modelId = model(workspaceId, "Again", endpoint = serve())
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Helper", type: LLM }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Helper", modelId: $modelId }) { id } }""")
            .execute().errors().verify()
        graphQlTester.document("""mutation { startChat(input: { workspaceId: $workspaceId, agentId: $agentId }) { id } }""")
            .execute().errors().verify()
        send(chatOn(modelId), "hi")

        graphQlTester.document("""mutation { startChat(input: { workspaceId: $workspaceId }) { agentId } }""")
            .execute().errors().verify()
            .path("startChat.agentId").entity(Long::class.java).isEqualTo(agentId)
        graphQlTester.document("""mutation { startChat(input: { workspaceId: $workspaceId, modelId: $modelId }) { agentId modelId } }""")
            .execute().errors().verify()
            .path("startChat.agentId").valueIsNull()
            .path("startChat.modelId").entity(Long::class.java).isEqualTo(modelId)
    }

    @Test
    fun `a review of a chat on a model is booked to the model in the ratings report`() {
        graphQlTester.document("mutation { setChatReviews(enabled: true) { enabled } }").execute().errors().verify()
        val modelId = model(workspaceId, "Reviewed", endpoint = serve())
        val chatId = chatOn(modelId)
        send(chatId, "hi")

        graphQlTester.document("""mutation { sendChatReview(chatId: $chatId, score: 4, review: "Fine") }""")
            .execute().errors().verify().path("sendChatReview").entity(Boolean::class.java).isEqualTo(true)

        graphQlTester.document(
            """query { sessionRatings(filter: { workspaceId: $workspaceId }) { total rows { score agentName } } }""",
        ).execute().errors().verify()
            .path("sessionRatings.total").entity(Int::class.java).isEqualTo(1)
            .path("sessionRatings.rows[0].score").entity(Int::class.java).isEqualTo(4)
            .path("sessionRatings.rows[0].agentName").entity(String::class.java).isEqualTo("Reviewed")
    }

    private fun chatOn(modelId: Long): Long = graphQlTester.document(
        """mutation { startChat(input: { workspaceId: $workspaceId, modelId: $modelId }) { id } }""",
    ).execute().errors().verify().path("startChat.id").entity(Long::class.java).get()

    private fun frameOf(chatId: Long): SessionFrames.Frame =
        requireNotNull(frames.read(requireNotNull(requireNotNull(chats.findById(chatId).orElse(null)).llmSessionId)))

    /** One message into [chatId], and the request its turn sent: the last one ending with [text]. */
    private fun send(chatId: Long, text: String): JsonNode {
        received.clear()
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "$text") { millis } }""")
            .execute().errors().verify().path("sendChatMessage.millis").hasValue()
        return received.map { mapper.readTree(it) }.last { body ->
            body.path("messages").values().lastOrNull()?.let { it.path("role").asString() == "user" && it.path("content").asString() == text } == true
        }
    }

    /** The system turn a request carries, or null where it has none. */
    private fun systemOf(body: JsonNode): String? =
        body.path("messages").values().firstOrNull { it.path("role").asString() == "system" }?.path("content")?.asString()

    private fun workspace(): Long = requireNotNull(workspaces.save(Workspace(name = "model-chat-${UUID.randomUUID()}")).id)

    /** Answers every request with one plain sentence, and keeps what it was sent. */
    private fun serve(): String {
        server?.let { return "http://${it.address.hostString}:${it.address.port}" }
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server = made
        made.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val reply = """{"choices":[{"message":{"role":"assistant","content":"Hello back."}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
            exchange.close()
        }
        made.start()
        return "http://${made.address.hostString}:${made.address.port}"
    }

    private fun model(workspaceId: Long, name: String, kind: String = "CHAT", endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub for $name ${UUID.randomUUID()}", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: {
                 providerId: $providerId, name: "$name", modelId: "${name.lowercase().replace(' ', '-')}", kind: $kind
               }) { id } }""",
        ).execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
    }
}
