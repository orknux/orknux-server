package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE
import io.mszymanski.orknux.server.chat.ChatClaudeCodeNotConnectedException
import io.mszymanski.orknux.server.chat.ChatGeneration
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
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
import org.springframework.web.client.RestClient
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "My Claude Code": a chat answered by the person's own Claude Code session
 * through the Orknux channel plugin, driven here by a fake plugin polling the
 * real door with a real token. What the plugin does inside Claude Code is the
 * plugin's to test; this is the server's half - the message delivered, the
 * reply back into the turn or into the chat, an approval asked and answered,
 * and nobody else's reply accepted.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClaudeCodeChatsTest(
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
    @Autowired val tunables: Tunables,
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
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-" + System.nanoTime())).id)
        user = "claude-user-" + System.nanoTime()
        token = mint(user)
    }

    @AfterEach
    fun tearDown() {
        bridge.forceAvailable = null
        running.set(false)
        plugin?.join(10_000)
        tunables.set(Tunable.CLAUDE_CODE_UNREAD_SECONDS, null, "test")
        tunables.set(Tunable.CLAUDE_CODE_TURN_SECONDS, null, "test")
    }

    /** Waits until [condition] holds, rather than guessing how long it takes; fails saying [what] never happened. */
    private fun eventually(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "$what never happened." }
            Thread.sleep(10)
        }
    }

    /** Waits until a turn of [chat] is waiting for its reply. */
    private fun awaitTurn(chat: ChatSession) = eventually("The turn waiting") { bridge.waitingFor(requireNotNull(chat.id).toString()) }

    /** A turn of [chat] being answered, as the chat stream registers one: what a page open on it would read. */
    private fun answering(chat: ChatSession): ChatGeneration {
        val generation = ChatGeneration(durable = false)
        check(generations.registerIfIdle(requireNotNull(chat.id), generation))
        return generation
    }

    private fun texts(chat: ChatSession) = history.findByConversationId(chat.conversationId).map { it.text }

    private fun messagesReceived() = received.filter { it["action"] == "message" }.map { argumentsOf(it)["text"] }

    private fun mint(name: String): String {
        val person = users.save(AppUser(username = name, displayName = name, type = UserType.INTERNAL))
        return internal.mint(person, "claude-" + System.nanoTime()).second
    }

    private fun chat(owner: String = user): ChatSession {
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "New chat", userId = owner))
        return service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE)
    }

    private fun post(path: String, body: Any, bearer: String = token) =
        client.post().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer $bearer")
            .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)).retrieve().toBodilessEntity()

    /** Polls as the plugin does, handing each command to [onCommand]; returns once the session counts as connected. */
    private fun connect(onCommand: (Map<String, Any?>) -> Unit = {}) {
        running.set(true)
        plugin = Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/claude/next?wait=1&client=ClaudeCode&version=0.1.0")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toEntity(String::class.java)
                if (asked.statusCode != HttpStatus.OK) continue
                @Suppress("UNCHECKED_CAST")
                val command = mapper.readValue(asked.body, Map::class.java) as Map<String, Any?>
                received += command
                onCommand(command)
            }
        }.apply { isDaemon = true; start() }
        val until = System.currentTimeMillis() + 5_000
        while (links.presence(user, DeviceKind.CLAUDE) == null) {
            check(System.currentTimeMillis() < until) { "The plugin never connected." }
            Thread.sleep(20)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun argumentsOf(command: Map<String, Any?>) = command["arguments"] as Map<String, Any?>

    @Test
    fun `a message reaches the person's Claude Code and its reply is the answer`() {
        val chat = chat()
        connect { command ->
            val args = argumentsOf(command)
            post("/api/claude/replies", mapOf("chat_id" to args["chat_id"], "text" to "Done: ${args["text"]}"))
        }

        val answer = bridge.ask(chat, "list the files", Hangup())

        assertThat(answer).isEqualTo("Done: list the files")
        val delivered = received.single()
        assertThat(delivered["action"]).isEqualTo("message")
        assertThat(argumentsOf(delivered)["chat_id"]).isEqualTo(chat.id.toString())
    }

    @Test
    fun `a reply with no turn waiting is written into the chat`() {
        val chat = chat()
        connect()
        val before = history.findByConversationId(chat.conversationId).size

        val taken = post("/api/claude/replies", mapOf("chat_id" to chat.id.toString(), "text" to "Finished the long job."))

        assertThat(taken.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
        val thread = history.findByConversationId(chat.conversationId)
        assertThat(thread).hasSize(before + 1)
        assertThat(thread.last().text).isEqualTo("Finished the long job.")
    }

    @Test
    fun `an approval Claude Code wants is asked in the chat, and the answer goes back to Claude Code only`() {
        val chat = chat()
        connect { command ->
            if (command["action"] == "message") {
                post(
                    "/api/claude/permissions",
                    mapOf("request_id" to "abcde", "tool_name" to "Bash", "description" to "List files", "input_preview" to "{\"command\":\"ls\"}"),
                )
            }
        }

        val asked = bridge.ask(chat, "list the files", Hangup())
        assertThat(asked).contains("Bash").contains("yes abcde").contains("no abcde")

        val verdict = bridge.ask(chat, "Yes ABCDE", Hangup())
        assertThat(verdict).startsWith("Allowed")
        val until = System.currentTimeMillis() + 5_000
        while (received.none { it["action"] == "permission" } && System.currentTimeMillis() < until) Thread.sleep(20)
        val sent = received.single { it["action"] == "permission" }
        assertThat(argumentsOf(sent)).containsEntry("request_id", "abcde").containsEntry("behavior", "allow")
        // The verdict is never a message to Claude.
        assertThat(received.count { it["action"] == "message" }).isEqualTo(1)
    }

    @Test
    fun `with no session connected the turn says it was not sent, and how to start one`() {
        val answer = bridge.ask(chat(), "hello", Hangup())
        assertThat(answer).startsWith(ClaudeCodeChats.NOT_CONNECTED)
            .contains("send this again")
            .contains("```\n${ClaudeCodeChats.START_COMMAND}\n```")
    }

    @Test
    fun `asking again after it was not connected sends the question once more, in place of that answer`() {
        val session = chat()
        service.beginOwn(requireNotNull(session.id), "hi")
        service.finishSend(requireNotNull(session.id), bridge.ask(session, "hi", Hangup()))
        assertThat(history.findByConversationId(session.conversationId)).hasSize(2)

        val (again, question) = service.beginOwnAgain(requireNotNull(session.id))
        assertThat(question).isEqualTo("hi")
        assertThat(again.id).isEqualTo(session.id)
        // The chat ends on the question again; the not-connected answer comes off, to be replaced by the new one.
        assertThat(history.findByConversationId(session.conversationId).map { it.text }).containsExactly("hi")

        // And a chat that ends on the question is asked as it stands.
        assertThat(service.beginOwnAgain(requireNotNull(session.id)).second).isEqualTo("hi")
        assertThat(history.findByConversationId(session.conversationId)).hasSize(1)
    }

    @Test
    fun `stop ends the wait, and the reply still comes later`() {
        val chat = chat()
        connect()
        val hangup = Hangup()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "think hard", hangup) }
        awaitTurn(chat)
        hangup.hangUp()

        assertThat(waiting.get(5, TimeUnit.SECONDS)).startsWith("Stopped waiting")
    }

    @Test
    fun `nobody else's reply is taken, and a chat that is not Claude Code's takes none`() {
        val chat = chat()
        val stranger = mint("stranger-" + System.nanoTime())

        assertThat(post("/api/claude/replies", mapOf("chat_id" to chat.id.toString(), "text" to "hi"), stranger).statusCode)
            .isEqualTo(HttpStatus.NOT_FOUND)
        val plain = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "x", userId = user))
        assertThat(post("/api/claude/replies", mapOf("chat_id" to plain.id.toString(), "text" to "hi")).statusCode)
            .isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `it is offered on any server, and a refusal where it is switched off is in words`() {
        bridge.forceAvailable = null
        assertThat(bridge.availability().available).isTrue()

        bridge.forceAvailable = false
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "x", userId = user))
        assertThatThrownBy { service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE) }.isInstanceOf(ClaudeCodeUnavailableException::class.java)
        assertThat(chats.findById(requireNotNull(made.id)).get().answeredBy).isNotEqualTo(ANSWERED_BY_CLAUDE_CODE)
    }

    @Test
    fun `a workspace with no agent starts its chats on My Claude Code, where it is connected`() {
        connect()
        val started = service.start(workspaceId, user, "New chat", null)

        assertThat(started.answeredBy).isEqualTo(ANSWERED_BY_CLAUDE_CODE)
        assertThat(started.agentId).isNull()
    }

    @Test
    fun `an editor's assistant asks Claude Code about the page, and the reply is the answer`() {
        connect { command ->
            val args = argumentsOf(command)
            post("/api/claude/replies", mapOf("chat_id" to args["chat_id"], "text" to "Renamed the box."))
        }

        val answer = bridge.askAbout(user, workspaceId, "the diagram Plans", "/workspace/$workspaceId/diagrams/3", "rename the box")

        assertThat(answer).isEqualTo("Renamed the box.")
        val args = argumentsOf(received.single())
        assertThat(args["chat_id"] as String).startsWith("page-")
        assertThat(args["workspace_id"]).isEqualTo(workspaceId.toString())
        assertThat(args["text"] as String).contains("rename the box").contains("/workspace/$workspaceId/diagrams/3").contains("orknux_call")
    }

    @Test
    fun `a reply to somebody else's page turn is not taken`() {
        val stranger = mint("page-stranger-" + System.nanoTime())
        connect { command ->
            val place = argumentsOf(command)["chat_id"]
            assertThat(post("/api/claude/replies", mapOf("chat_id" to place, "text" to "mine now"), stranger).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
            post("/api/claude/replies", mapOf("chat_id" to place, "text" to "the real answer"))
        }

        assertThat(bridge.askAbout(user, workspaceId, null, null, "hello")).isEqualTo("the real answer")
    }

    @Test
    fun `a message Claude Code never picks up is taken back, and the chat says so rather than still working`() {
        val chat = chat()
        // Connected - it asked a moment ago - but asking no more: busy, or its connection gone.
        client.get().uri("/api/claude/next?wait=0&client=ClaudeCode&version=0.1.0")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toBodilessEntity()
        assertThat(links.presence(user, DeviceKind.CLAUDE)).isNotNull

        val hangup = Hangup()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "pull the extension", hangup) }
        awaitTurn(chat)
        hangup.hangUp()

        assertThat(waiting.get(5, TimeUnit.SECONDS)).contains(ClaudeCodeChats.NOT_TAKEN_STOPPED)
        val later = client.get().uri("/api/claude/next?wait=0&client=ClaudeCode&version=0.1.0")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toEntity(String::class.java)
        assertThat(later.body.orEmpty()).describedAs("nothing it never took arrives later, unasked").doesNotContain("pull the extension")
    }

    @Test
    fun `a message Claude Code did take is not taken back, and Stop says only that it stopped`() {
        val chat = chat()
        connect()
        val hangup = Hangup()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "think hard", hangup) }
        val until = System.currentTimeMillis() + 5_000
        while (received.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)
        hangup.hangUp()

        assertThat(waiting.get(5, TimeUnit.SECONDS)).startsWith("Stopped waiting").doesNotContain(ClaudeCodeChats.NOT_TAKEN_STOPPED)
    }

    @Test
    fun `the queue gives back what was never taken, and only that`() {
        client.get().uri("/api/claude/next?wait=0&client=ClaudeCode&version=0.1.0")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toBodilessEntity()
        val left = requireNotNull(links.leave(user, DeviceKind.CLAUDE, "message", mapper.valueToTree(mapOf("text" to "x"))))
        assertThat(links.withdraw(user, DeviceKind.CLAUDE, left)).isTrue()
        assertThat(links.withdraw(user, DeviceKind.CLAUDE, left)).describedAs("gone once taken back").isFalse()
    }

    @Test
    fun `a message written while Claude Code answers goes to it at once, with no second turn, and the first reply still ends the turn`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect()
        service.beginOwn(chatId, "first")
        val generation = answering(chat)
        try {
            val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "first", Hangup()) }
            awaitTurn(chat)

            service.postDuringTurn(chatId, user, "and this too")

            eventually("Both messages reaching Claude Code") { messagesReceived().size == 2 }
            assertThat(messagesReceived()).containsExactly("first", "and this too")
            assertThat(argumentsOf(received.last { it["action"] == "message" })["chat_id"]).isEqualTo(chatId.toString())
            // Written into the thread, below what the turn asked; and still the one turn.
            assertThat(texts(chat)).containsExactly("first", "and this too")
            assertThat(generations.current(chatId)).isSameAs(generation)
            // The page is told it reached Claude Code, which is where it reads "delivered".
            eventually("The page being told it was taken") {
                generation.framesSoFar().any { it.event == "personRead" && (it.payload as Map<*, *>)["text"] == "and this too" }
            }

            post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "first answer"))
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("first answer")
            // The stream writes the turn's answer, as ChatStreamAPI does.
            bridge.inOrder(chatId) { service.finishSend(chatId, "first answer") }

            // The second reply has no turn waiting: written into the thread while the page's turn is still registered.
            assertThat(post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "second answer")).statusCode)
                .isEqualTo(HttpStatus.NO_CONTENT)
            assertThat(texts(chat)).containsExactly("first", "and this too", "first answer", "second answer")
        } finally {
            generations.release(chatId, generation)
        }
    }

    @Test
    fun `a message written mid-turn with no Claude Code connected is refused, writes nothing, and moves no approvals`() {
        val earlier = chat()
        // Where the person last wrote from: an approval with no chat named goes there.
        bridge.ask(earlier, "hello", Hangup())
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        val generation = answering(chat)
        try {
            assertThatThrownBy { service.postDuringTurn(chatId, user, "are you there?") }
                .isInstanceOf(ChatClaudeCodeNotConnectedException::class.java)
                .hasMessage(ClaudeCodeChats.NOT_CONNECTED)
            assertThat(texts(chat)).isEmpty()
            assertThat(received).isEmpty()

            // An approval still goes where the person last wrote from successfully, not to the refused chat.
            val shown = post("/api/claude/permissions", mapOf("request_id" to "fghij", "tool_name" to "Bash", "description" to "List", "input_preview" to ""))
            assertThat(shown.statusCode).isEqualTo(HttpStatus.NO_CONTENT)
            assertThat(texts(earlier).last()).contains("yes fghij")
            assertThat(texts(chat)).isEmpty()
        } finally {
            generations.release(chatId, generation)
        }
    }

    @Test
    fun `replies landing at the same moment are all kept`() {
        val chat = chat()
        val replies = (1..6).map { "reply $it" }

        replies.map { text ->
            CompletableFuture.supplyAsync { post("/api/claude/replies", mapOf("chat_id" to chat.id.toString(), "text" to text)).statusCode }
        }.forEach { assertThat(it.get(10, TimeUnit.SECONDS)).isEqualTo(HttpStatus.NO_CONTENT) }

        assertThat(texts(chat)).containsExactlyInAnyOrderElementsOf(replies)
    }

    @Test
    fun `what Claude Code is doing is shown in the chat whose turn is waiting, and nowhere else`() {
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        connect()
        val start = mapOf("phase" to "start", "id" to "toolu_1", "tool" to "Bash", "summary" to "ls -la")
        // No turn waiting: nowhere to show it.
        assertThat(post("/api/claude/activity", start).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(post("/api/claude/activity", mapOf("phase" to "dancing")).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        val generation = answering(chat)
        try {
            val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "look around", Hangup()) }
            awaitTurn(chat)

            assertThat(post("/api/claude/activity", start + ("chat_id" to chatId.toString())).statusCode).isEqualTo(HttpStatus.NO_CONTENT)
            assertThat(post("/api/claude/activity", mapOf("phase" to "end", "id" to "toolu_1", "tool" to "Bash", "summary" to "")).statusCode)
                .isEqualTo(HttpStatus.NO_CONTENT)
            // Somebody else's Claude Code says nothing in this chat.
            val stranger = mint("activity-stranger-" + System.nanoTime())
            assertThat(post("/api/claude/activity", start, stranger).statusCode).isEqualTo(HttpStatus.NOT_FOUND)

            val frames = generation.framesSoFar()
            val call = frames.single { it.event == "call" }.payload as Map<*, *>
            assertThat(call["at"]).isEqualTo(0)
            assertThat(call["tool"]).isEqualTo("Bash")
            assertThat(call["arguments"]).isEqualTo("ls -la")
            val called = frames.single { it.event == "called" }.payload as Map<*, *>
            assertThat(called["at"]).isEqualTo(0)
            assertThat(called["failed"]).isEqualTo(false)
            // Shown, not written: the thread holds only what was said.
            assertThat(texts(chat)).isEmpty()

            post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "Looked."))
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("Looked.")
        } finally {
            generations.release(chatId, generation)
        }
    }

    @Test
    fun `a turn is waited for as long as Claude Code keeps reporting tools, not ended by the clock`() {
        // The shortest wait there is, and work that goes on past it while it keeps reporting.
        tunables.set(Tunable.CLAUDE_CODE_TURN_SECONDS, 10, "test")
        val chat = chat()
        val chatId = requireNotNull(chat.id).toString()
        connect()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "a long job", Hangup()) }
        awaitTurn(chat)
        eventually("Claude Code taking the message") { messagesReceived().isNotEmpty() }

        val began = System.currentTimeMillis()
        var call = 0
        while (System.currentTimeMillis() - began < 14_000) {
            call += 1
            val id = "toolu_long_$call"
            post("/api/claude/activity", mapOf("phase" to "start", "id" to id, "tool" to "Bash", "summary" to "step $call", "chat_id" to chatId))
            Thread.sleep(3_000)
            post("/api/claude/activity", mapOf("phase" to "end", "id" to id, "tool" to "Bash", "summary" to "", "chat_id" to chatId))
        }
        // Past the ten seconds from the start, and still waiting: it was heard from all along.
        assertThat(waiting.isDone).describedAs("the turn is still waiting").isFalse()

        post("/api/claude/replies", mapOf("chat_id" to chatId, "text" to "Done at last."))
        assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("Done at last.")
    }

    @Test
    fun `a turn Claude Code finishes without replying says so, instead of waiting for the timeout`() {
        val chat = chat()
        connect()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "do it", Hangup()) }
        awaitTurn(chat)
        eventually("Claude Code taking the message") { messagesReceived().isNotEmpty() }

        assertThat(post("/api/claude/activity", mapOf("phase" to "stop")).statusCode).isEqualTo(HttpStatus.NO_CONTENT)

        assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo(ClaudeCodeChats.FINISHED_WITHOUT_REPLY)
        // Nothing waits any more, so a second stop has nothing to end.
        assertThat(post("/api/claude/activity", mapOf("phase" to "stop")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `a stop after the reply changes nothing, and one for a message never taken ends nothing`() {
        val chat = chat()
        connect { command ->
            val args = argumentsOf(command)
            post("/api/claude/replies", mapOf("chat_id" to args["chat_id"], "text" to "Done."))
        }
        assertThat(bridge.ask(chat, "do it", Hangup())).isEqualTo("Done.")
        assertThat(post("/api/claude/activity", mapOf("phase" to "stop")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        running.set(false)
        plugin?.join(10_000)

        // Connected a moment ago, asking no more: the message sits here, and Claude Code cannot have finished with it.
        val other = chat()
        val hangup = Hangup()
        val waiting = CompletableFuture.supplyAsync { bridge.ask(other, "and this", hangup) }
        awaitTurn(other)
        assertThat(post("/api/claude/activity", mapOf("phase" to "stop")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(waiting.isDone).isFalse()
        hangup.hangUp()
        assertThat(waiting.get(5, TimeUnit.SECONDS)).startsWith("Stopped waiting")
    }

    @Test
    fun `a message Claude Code has not picked up is said to be waiting, and the notice goes once it is taken`() {
        tunables.set(Tunable.CLAUDE_CODE_UNREAD_SECONDS, 1, "test")
        val chat = chat()
        val chatId = requireNotNull(chat.id)
        // Connected - it asked a moment ago - but not asking now.
        client.get().uri("/api/claude/next?wait=0&client=ClaudeCode&version=0.1.0")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toBodilessEntity()
        val generation = answering(chat)
        try {
            val waiting = CompletableFuture.supplyAsync { bridge.ask(chat, "are you there?", Hangup()) }
            awaitTurn(chat)
            fun unread() = generation.framesSoFar().filter { it.event == OwnAssistantChats.UNREAD_EVENT }.map { (it.payload as Map<*, *>)["unread"] }

            eventually("The page being told the message waits") { unread() == listOf(true) }

            // The plugin asks again, and takes it; the notice goes before any reply.
            connect()
            eventually("The page being told it was taken") { unread() == listOf(true, false) }

            post("/api/claude/replies", mapOf("chat_id" to chatId.toString(), "text" to "Here."))
            assertThat(waiting.get(5, TimeUnit.SECONDS)).isEqualTo("Here.")
        } finally {
            generations.release(chatId, generation)
        }
    }
}
