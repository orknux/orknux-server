package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.chat.ChatClaudeCodeNotConnectedException
import io.mszymanski.orknux.server.chat.ChatGeneration
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.interaction.InteractionAlreadyAnsweredException
import io.mszymanski.orknux.server.interaction.InteractionAnswerInvalidException
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestNotFoundException
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.InternalAuthentication
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.graphql.ExecutionGraphQlService
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.client.RestClient
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A question My Claude Code puts to the person through the plugin's `ask`
 * tool: written into the chat as the card an agent's question is, and the
 * person's answer said to their Claude Code once, as a message naming the
 * question. Driven by a fake plugin polling the real door with a real token,
 * as [ClaudeCodeChatsTest] is; the plugin's half is its own channel check.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClaudeCodeQuestionsTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val links: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
    @Autowired val generations: ChatGenerations,
    @Autowired val interactions: Interactions,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val graphQl: ExecutionGraphQlService,
) {

    private val client = RestClient.builder()
        .baseUrl("http://localhost:$port")
        .defaultStatusHandler({ true }, { _, _ -> })
        .build()

    private var workspaceId = 0L
    private lateinit var user: String
    private lateinit var token: String
    private val running = AtomicBoolean(false)
    private var plugin: Thread? = null
    private val received = CopyOnWriteArrayList<Map<String, Any?>>()

    @BeforeEach
    fun setUp() {
        bridge.forceAvailable = true
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-q-" + System.nanoTime())).id)
        user = "claude-q-user-" + System.nanoTime()
        token = mint(user)
    }

    /** Chats a test opened a turn on by answering; Stop ends each, so no wait outlives its test. */
    private val answeredIn = CopyOnWriteArrayList<Long>()

    @AfterEach
    fun tearDown() {
        bridge.forceAvailable = null
        answeredIn.forEach { generations.interrupt(it) }
        answeredIn.forEach { generations.awaitIdle(it, 5_000) }
        SecurityContextHolder.clearContext()
        disconnect()
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "$what never happened." }
            Thread.sleep(10)
        }
    }

    private fun mint(name: String): String {
        val person = users.save(AppUser(username = name, displayName = name, type = UserType.INTERNAL))
        return internal.mint(person, "claude-" + System.nanoTime()).second
    }

    private fun chat(owner: String = user): ChatSession {
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Plans", userId = owner))
        answeredIn += requireNotNull(made.id)
        return service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE)
    }

    /**
     * A page open on [chatId], waiting for a turn the server starts there by
     * itself as the page's follow does; returns once it is waiting. The wait
     * is noted when it begins, so a turn woken after this returns is one it sees.
     */
    private fun pageWaiting(chatId: Long): CompletableFuture<ChatGeneration?> {
        val gone = AtomicBoolean(false)
        val waiting = CompletableFuture.supplyAsync { generations.awaitWoken(chatId) { gone.get() } }
        waiting.whenComplete { _, _ -> gone.set(true) }
        // Long enough for the wait to have begun; it gives up by itself at the end of the test.
        Thread.sleep(200)
        Thread.ofVirtual().start { Thread.sleep(10_000); gone.set(true) }
        return waiting
    }

    private fun texts(chat: ChatSession) = history.findByConversationId(chat.conversationId).map { it.text }

    private fun post(path: String, body: Any, bearer: String = token) =
        client.post().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer $bearer")
            .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)).retrieve().toEntity(String::class.java)

    /** Polls as the plugin does, handing each command to [onCommand]; returns once the session counts as connected. */
    private fun connect(onCommand: (Map<String, Any?>) -> Unit = {}) {
        running.set(true)
        plugin = Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/claude/next?wait=1&client=ClaudeCode&version=1.3.0")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toEntity(String::class.java)
                if (asked.statusCode != HttpStatus.OK) continue
                @Suppress("UNCHECKED_CAST")
                val command = mapper.readValue(asked.body, Map::class.java) as Map<String, Any?>
                received += command
                onCommand(command)
            }
        }.apply { isDaemon = true; start() }
        eventually("The plugin connecting") { links.presence(user, DeviceKind.CLAUDE) != null }
    }

    /** The plugin stops asking and says goodbye, as a Claude Code that went away does. */
    private fun disconnect() {
        running.set(false)
        plugin?.join(10_000)
        plugin = null
        links.bye(user, DeviceKind.CLAUDE, "ClaudeCode", null)
    }

    @Suppress("UNCHECKED_CAST")
    private fun argumentsOf(command: Map<String, Any?>) = command["arguments"] as Map<String, Any?>

    private fun messages() = received.filter { it["action"] == "message" }.map { argumentsOf(it) }

    private val which = mapOf(
        "question" to "Which database should the service use?",
        "options" to listOf(
            mapOf("label" to "Postgres", "description" to "What production runs"),
            mapOf("label" to "SQLite", "description" to "One file, nothing to run"),
            mapOf("label" to "Both"),
        ),
    )

    /** Asks [body] in [chat] through the door, as the plugin's tool does, and answers the request it made. */
    private fun ask(chat: ChatSession, body: Map<String, Any> = which): InteractionRequest {
        val answer = post("/api/claude/questions", body + ("chat_id" to chat.id.toString()))
        assertThat(answer.statusCode).isEqualTo(HttpStatus.CREATED)
        val id = mapper.readTree(answer.body).path("question_id").asString("").toLong()
        return requests.findById(id).orElseThrow()
    }

    @Test
    fun `a question is written into the chat as a card the person's session holds`() {
        val chat = chat()
        assertThat(chat.llmSessionId).isNull()

        val asked = ask(chat, which + ("multi_select" to true))

        val session = chats.findById(requireNotNull(chat.id)).orElseThrow().llmSessionId
        assertThat(session).isNotNull()
        assertThat(asked.llmSessionId).isEqualTo(session)
        assertThat(asked.kind).isEqualTo(ClaudeCodeQuestions.KIND)
        assertThat(asked.askedBy).isEqualTo("Claude Code")
        assertThat(asked.question).isEqualTo("Which database should the service use?")
        assertThat(asked.multiple).isTrue()
        assertThat(asked.allowsText).isTrue()
        assertThat(asked.chosen).isNull()
        val drawn = interactions.of(requireNotNull(session)).single()
        assertThat(drawn.id).isEqualTo(asked.id)
        assertThat(interactions.dismissible(drawn)).isTrue()
        assertThat(io.mszymanski.orknux.server.interaction.InteractionOptions.decode(asked.options).map { it.label to it.description })
            .containsExactly("Postgres" to "What production runs", "SQLite" to "One file, nothing to run", "Both" to null)
        // A card, not a message: the thread holds nothing of it.
        assertThat(history.findByConversationId(chat.conversationId)).isEmpty()

        // A second question goes into the same session.
        ask(chat)
        assertThat(interactions.of(session)).hasSize(2)
    }

    @Test
    fun `the answer goes to the person's Claude Code once, naming the question, and a second is refused`() {
        val chat = chat()
        connect()
        val asked = ask(chat)

        val answered = interactions.answer(asked, listOf("2"), null, user)

        assertThat(answered.chosen).isEqualTo("2")
        assertThat(answered.outcome).isEqualTo("SQLite")
        eventually("Claude Code taking the answer") { messages().isNotEmpty() }
        val sent = messages().single()
        assertThat(sent["chat_id"]).isEqualTo(chat.id.toString())
        assertThat(sent["question_id"]).isEqualTo(asked.id.toString())
        assertThat(sent["from"]).isEqualTo("chat")
        assertThat(sent["text"]).isEqualTo("Answer to your question \"Which database should the service use?\" (question_id ${asked.id}): \"SQLite\"")

        val again = requests.findById(requireNotNull(asked.id)).orElseThrow()
        assertThatThrownBy { interactions.answer(again, listOf("1"), null, user) }.isInstanceOf(InteractionAlreadyAnsweredException::class.java)
        // And a page still holding the question open, answering it again, sends nothing either.
        assertThatThrownBy { interactions.answer(asked.also { it.chosen = null }, listOf("1"), null, user) }
            .isInstanceOf(InteractionAlreadyAnsweredException::class.java)
        Thread.sleep(300)
        assertThat(messages()).hasSize(1)
        assertThat(requests.findById(requireNotNull(asked.id)).orElseThrow().chosen).isEqualTo("2")
    }

    @Test
    fun `the person's own words go too, and only where the question takes them`() {
        val chat = chat()
        connect()
        val open = ask(chat)
        interactions.answer(open, emptyList(), "MariaDB, actually", user)
        eventually("Claude Code taking the answer") { messages().isNotEmpty() }
        assertThat(messages().single()["text"] as String).endsWith("in their own words: \"MariaDB, actually\"")

        val closed = ask(chat, which + ("allow_other" to false))
        assertThat(closed.allowsText).isFalse()
        assertThatThrownBy { interactions.answer(closed, emptyList(), "MariaDB", user) }.isInstanceOf(InteractionAnswerInvalidException::class.java)
    }

    @Test
    fun `a question asked while a turn waits ends the turn on the card, with nothing said`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect { command ->
            if (command["action"] == "message" && argumentsOf(command)["question_id"] == null) {
                post("/api/claude/questions", which + ("chat_id" to argumentsOf(command)["chat_id"]!!))
            }
        }
        val generation = ChatGeneration(durable = false)
        check(generations.registerIfIdle(chatId, generation))
        try {
            val answer = CompletableFuture.supplyAsync { bridge.ask(chat, "set up the service", Hangup()) }.get(5, TimeUnit.SECONDS)
            assertThat(answer).isEmpty()
            val frames = generation.framesSoFar().map { it.event }
            assertThat(frames).contains(OwnAssistantChats.REQUESTED_EVENT, "session")
        } finally {
            generations.release(chatId, generation)
        }
        // An answer of nothing writes nothing.
        service.finishSend(chatId, "")
        assertThat(history.findByConversationId(chat.conversationId)).isEmpty()
    }

    @Test
    fun `a question on a chat whose Claude Code went away still shows, and its answer waits for one`() {
        val chat = chat()
        connect()
        val asked = ask(chat)
        disconnect()
        assertThat(links.presence(user, DeviceKind.CLAUDE)).isNull()

        assertThatThrownBy { interactions.answer(asked, listOf("1"), null, user) }.isInstanceOf(ChatClaudeCodeNotConnectedException::class.java)
        val still = requests.findById(requireNotNull(asked.id)).orElseThrow()
        assertThat(still.chosen).isNull()

        connect()
        interactions.answer(still, listOf("1"), null, user)
        eventually("Claude Code taking the answer") { messages().isNotEmpty() }
        assertThat(messages().single()["text"] as String).endsWith(": \"Postgres\"")
    }

    @Test
    fun `nobody but the chat's person answers it, and a dismissal is said to Claude Code`() {
        val chat = chat()
        connect()
        val asked = ask(chat)
        val stranger = "claude-q-stranger-" + System.nanoTime()
        assertThatThrownBy { interactions.answer(asked, listOf("1"), null, stranger) }.isInstanceOf(InteractionRequestNotFoundException::class.java)
        assertThat(messages()).isEmpty()

        val dismissed = interactions.dismiss(requests.findById(requireNotNull(asked.id)).orElseThrow(), user)
        assertThat(dismissed.chosen).isEqualTo(Interactions.DISMISSED)
        eventually("Claude Code told of the dismissal") { messages().isNotEmpty() }
        assertThat(messages().single()["text"] as String).startsWith("The person dismissed your question").contains("question_id ${asked.id}")
    }

    @Test
    fun `only the person's own My Claude Code chat takes a question, and only a real choice`() {
        val chat = chat()
        val stranger = mint("claude-q-other-" + System.nanoTime())
        assertThat(post("/api/claude/questions", which + ("chat_id" to chat.id.toString()), stranger).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        val plain = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "x", userId = user))
        assertThat(post("/api/claude/questions", which + ("chat_id" to plain.id.toString())).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(post("/api/claude/questions", which + ("chat_id" to "page-${UUID.randomUUID()}")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)

        val one = mapOf("question" to "Go?", "options" to listOf(mapOf("label" to "Yes")), "chat_id" to chat.id.toString())
        assertThat(post("/api/claude/questions", one).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        val twice = mapOf("question" to "Go?", "options" to listOf("Yes", "yes"), "chat_id" to chat.id.toString())
        assertThat(post("/api/claude/questions", twice).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        val wordless = mapOf("question" to " ", "options" to listOf("Yes", "No"), "chat_id" to chat.id.toString())
        assertThat(post("/api/claude/questions", wordless).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(chats.findById(requireNotNull(chat.id)).orElseThrow().llmSessionId).isNull()
    }

    @Test
    fun `a person's message still reaches Claude Code exactly as it did`() {
        val chat = chat()
        connect { command ->
            val args = argumentsOf(command)
            post("/api/claude/replies", mapOf("chat_id" to args["chat_id"], "text" to "Done."))
        }
        assertThat(bridge.ask(chat, "list the files", Hangup())).isEqualTo("Done.")
        assertThat(messages().single().keys).containsExactlyInAnyOrder("chat_title", "workspace_id", "from", "chat_id", "text")
        assertThat(chats.findById(requireNotNull(chat.id)).orElseThrow().llmSessionId).isNull()
    }

    @Test
    fun `answering opens a turn the page follows, and Claude Code's reply lands as its answer`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect()
        val asked = ask(chat)
        val page = pageWaiting(chatId)

        interactions.answer(asked, listOf("2"), null, user)

        // Waiting for Claude Code, as after a message sent: a turn the page open on the chat follows.
        val followed = requireNotNull(page.get(5, TimeUnit.SECONDS))
        assertThat(followed.woken).isTrue()
        assertThat(generations.answering(chatId)).isTrue()
        eventually("The turn waiting for the reply") { bridge.waitingFor(chatId.toString()) }
        eventually("Claude Code taking the answer") { messages().isNotEmpty() }
        assertThat(messages().single()["question_id"]).isEqualTo(asked.id.toString())

        assertThat(post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "Right, SQLite.")).statusCode.is2xxSuccessful).isTrue()

        eventually("The turn ending on the reply") { !generations.answering(chatId) }
        assertThat(followed.framesSoFar().filter { it.event == "chunk" }.map { (it.payload as Map<*, *>)["text"] }).containsExactly("Right, SQLite.")
        assertThat(followed.framesSoFar().map { it.event }).contains("answered", "done")
        // Once, as the turn's answer, and there after a reload: the choice itself is the card's, not a line of its own.
        assertThat(texts(chat)).containsExactly("Right, SQLite.")
    }

    @Test
    fun `a reply and a question arriving with no turn waiting reach a page already waiting, though over at once`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect()

        val first = pageWaiting(chatId)
        assertThat(post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "One out of one.")).statusCode.is2xxSuccessful).isTrue()
        val reply = requireNotNull(first.get(5, TimeUnit.SECONDS))
        eventually("The reply's turn over") { reply.isOver() }
        assertThat(reply.framesSoFar().filter { it.event == "chunk" }.map { (it.payload as Map<*, *>)["text"] }).containsExactly("One out of one.")
        assertThat(texts(chat)).containsExactly("One out of one.")

        val second = pageWaiting(chatId)
        val asked = ask(chat)
        val question = requireNotNull(second.get(5, TimeUnit.SECONDS))
        assertThat(question).isNotSameAs(reply)
        assertThat(question.framesSoFar().map { it.event }).contains("session", OwnAssistantChats.REQUESTED_EVENT)
        assertThat((question.framesSoFar().first { it.event == "session" }.payload as Map<*, *>)["id"]).isEqualTo(asked.llmSessionId.toString())
    }

    @Test
    fun `a page that followed a woken turn misses none woken between its two waits`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect()
        val first = pageWaiting(chatId)
        post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "Score: one."))
        val followed = requireNotNull(first.get(5, TimeUnit.SECONDS))
        eventually("The reply's turn over") { followed.isOver() }

        // A reply and the next question, both before the page asks again - Claude Code calls one tool after the other.
        post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "Question two:"))
        ask(chat)

        val reply = requireNotNull(generations.awaitWoken(chatId, followed.wokenSeq) { false })
        assertThat(reply.framesSoFar().filter { it.event == "chunk" }.map { (it.payload as Map<*, *>)["text"] }).containsExactly("Question two:")
        val question = requireNotNull(generations.awaitWoken(chatId, reply.wokenSeq) { false })
        assertThat(question.framesSoFar().map { it.event }).contains(OwnAssistantChats.REQUESTED_EVENT)
    }

    @Test
    fun `the page's query returns an answered question, answered`() {
        val chat = chat()
        connect()
        val asked = ask(chat)
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken(user, null, listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        val tester = ExecutionGraphQlServiceTester.create(graphQl)

        tester.document("mutation { answerRequest(id: ${asked.id}, options: [\"3\"]) { chosen outcome } }").execute()
            .path("answerRequest.chosen").entity(String::class.java).isEqualTo("3")

        val session = requireNotNull(chats.findById(requireNotNull(chat.id)).orElseThrow().llmSessionId)
        tester.document("{ sessionRequests(sessionId: $session) { id kind chosen outcome askedBy createdAt } }").execute()
            .path("sessionRequests[*].id").entityList(String::class.java).containsExactly(asked.id.toString())
            .path("sessionRequests[0].chosen").entity(String::class.java).isEqualTo("3")
            .path("sessionRequests[0].outcome").entity(String::class.java).isEqualTo("Both")
            .path("sessionRequests[0].kind").entity(String::class.java).isEqualTo(ClaudeCodeQuestions.KIND)
    }
}
