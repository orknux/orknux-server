package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.SessionDueSweeper
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.ai.chat.messages.MessageType
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * A chat whose agent set a reminder answers again when it comes due, with
 * nobody typing.
 *
 * The timer does not end the turn - the agent answers straight away - and when
 * the time is up the sweep announces it, and the chat, idle by then, starts a
 * turn of its own that reads the reminder first. What it answers lands in the
 * chat like any other answer.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChatWakeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val sweeper: SessionDueSweeper,
    @Autowired val generations: ChatGenerations,
    @Autowired val personInbox: io.mszymanski.orknux.server.llm.SessionInbox,
) {

    /** Said as a woken turn is let go of, on the wake's own thread, once; see the test that uses it. */
    @Volatile
    private var noteAsWakeEnds: (() -> Unit)? = null

    init {
        // Listeners stay for the context's life, so this one does nothing until a test arms it.
        generations.whenIdle { _ ->
            if (Thread.currentThread().name == "chat-wake") noteAsWakeEnds?.also { noteAsWakeEnds = null }?.invoke()
        }
    }

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer

    @BeforeEach
    fun reset() {
        chats.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        chats.deleteAll()
        inbox.deleteAll()
        lines.deleteAll()
        sessions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        sweeper.sweep()
    }

    @AfterEach
    fun stop() {
        // A test of the waiting alone serves no model.
        if (::server.isInitialized) server.stop(0)
    }

    @Test
    fun `a reminder that comes due after the turn wakes the chat, and it answers`() {
        val chatId = chatWithAgent(serve())

        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "Check the build in a second") { millis } }""")
            .execute().path("sendChatMessage.millis").hasValue()
        val chat = chats.findById(chatId).orElseThrow()
        assertThat(assistantSaid(chat.conversationId)).containsExactly("Okay, I will look again in a moment.")

        Thread.sleep(1200)
        assertThat(sweeper.sweep()).isEqualTo(1)

        await().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(assistantSaid(chat.conversationId))
                .containsExactly("Okay, I will look again in a moment.", "Build checked: green.")
        }
    }

    /**
     * One turn at a time. A wake that came due while a turn was being answered
     * - a person's own, here held open by hand - waits for it rather than
     * answering beside it; two turns on one chat wrote into one conversation
     * together, and a page open on it drew every line twice. Once the turn is
     * let go of, the wake answers, once.
     */
    @Test
    fun `a wake that comes due while a turn runs waits for it, then answers once`() {
        val chatId = chatWithAgent(serve())
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "Check the build in a second") { millis } }""")
            .execute().path("sendChatMessage.millis").hasValue()
        val chat = chats.findById(chatId).orElseThrow()

        val running = ChatGeneration()
        assertThat(generations.registerIfIdle(chatId, running)).isTrue()
        assertThat(generations.registerIfIdle(chatId, ChatGeneration(woken = true))).isFalse()

        Thread.sleep(1200)
        sweeper.sweep()
        Thread.sleep(1500)
        assertThat(assistantSaid(chat.conversationId)).containsExactly("Okay, I will look again in a moment.")
        assertThat(generations.current(chatId)).isSameAs(running)

        generations.release(chatId, running)
        await().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(assistantSaid(chat.conversationId))
                .containsExactly("Okay, I will look again in a moment.", "Build checked: green.")
        }
        Thread.sleep(500)
        assertThat(assistantSaid(chat.conversationId)).hasSize(2)
    }

    /**
     * A message written into a woken turn after its last round is answered.
     * The turn ends without reading it, and its release - on the wake's own
     * thread - tells the idle listeners while the chat is still marked as
     * waking, so the wake they asked for stood back and the message waited for
     * nobody. Written here from an idle listener on that thread: the moment
     * after the last round, as late as it can be.
     */
    @Test
    fun `a message written into a woken turn after its last round is answered once the turn ends`() {
        val chatId = chatWithAgent(serve())
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "Check the build in a second") { millis } }""")
            .execute().path("sendChatMessage.millis").hasValue()
        val chat = chats.findById(chatId).orElseThrow()
        val session = requireNotNull(chat.llmSessionId)
        noteAsWakeEnds = { personInbox.postFromPerson(session, "alice", "Also check the docs") }

        Thread.sleep(1200)
        assertThat(sweeper.sweep()).isEqualTo(1)

        await().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(assistantSaid(chat.conversationId))
                .containsExactly("Okay, I will look again in a moment.", "Build checked: green.", "Docs checked too.")
        }
    }

    /**
     * The blocking door claims the chat as the stream does. It used to register
     * beside whatever was running, so a send while a woken turn worked was a
     * second turn writing into the same conversation; now it is refused in
     * words, before anything is written.
     */
    @Test
    fun `a send through the blocking door while a turn runs is refused, and nothing is written`() {
        val chatId = chatWithAgent(serve())
        val chat = chats.findById(chatId).orElseThrow()
        val running = ChatGeneration(woken = true)
        assertThat(generations.registerIfIdle(chatId, running)).isTrue()
        try {
            graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "Check the build in a second") { millis } }""")
                .execute().errors().satisfy { assertThat(it.single().extensions["code"]).isEqualTo("ChatAnswering") }
            assertThat(history.findByConversationId(chat.conversationId)).isEmpty()
            assertThat(generations.current(chatId)).isSameAs(running)
        } finally {
            generations.release(chatId, running)
        }
    }

    private fun assistantSaid(conversation: String): List<String> =
        history.findByConversationId(conversation).filter { it.messageType == MessageType.ASSISTANT }.map { it.text.orEmpty() }

    /** Sets a one-second reminder, answers, and - handed the reminder - says what it found. */
    private fun serve(): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val reply = when {
                body.contains("Also check the docs") -> said("Docs checked too.")
                body.contains("The reminder you set") -> said("Build checked: green.")
                body.contains("\"tool_call_id\"") -> said("Okay, I will look again in a moment.")
                else -> """
                    {"choices":[{"message":{"role":"assistant","content":null,
                      "tool_calls":[{"id":"call_1","type":"function","function":{"name":"timer_set",
                        "arguments":"{\"seconds\":1,\"note\":\"check the build\"}"}}]}}],
                     "usage":{"prompt_tokens":9,"completion_tokens":4}}
                """.trimIndent()
            }.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun said(content: String) =
        """{"choices":[{"message":{"role":"assistant","content":"$content"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""

    private fun chatWithAgent(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Worker", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Worker", modelId: $modelId }) { id } }""")
            .execute()
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "Build" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { id } }""")
            .execute().path("chooseChatAgent.id").hasValue()
        return chatId
    }

    /**
     * A woken claim that found nothing to answer is taken back, and a page
     * waiting is never handed it: it would draw a turn that says nothing, with
     * Stop on it, between the real ones. The turn woken after it is handed over.
     */
    @Test
    fun `a woken claim taken back is not handed to a page waiting, and the turn after it is`() {
        val chatId = 9_000_000_000L + System.nanoTime() % 1_000_000
        val claim = ChatGeneration(woken = true, durable = false)
        check(generations.registerIfIdle(chatId, claim))
        generations.withdraw(chatId, claim)

        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        val page = java.util.concurrent.CompletableFuture.supplyAsync { generations.awaitWoken(chatId, 0) { gone.get() } }
        val turn = ChatGeneration(woken = true, durable = false)
        try {
            Thread.sleep(200)
            check(generations.registerIfIdle(chatId, turn))
            assertThat(page.get(5, java.util.concurrent.TimeUnit.SECONDS)).isSameAs(turn)
        } finally {
            gone.set(true)
            generations.release(chatId, turn)
        }
    }
}
