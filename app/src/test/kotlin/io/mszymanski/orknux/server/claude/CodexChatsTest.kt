package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.chat.ANSWERED_BY_CODEX
import io.mszymanski.orknux.server.chat.ChatCodexNotConnectedException
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.client.ClientPairings
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.interaction.InteractionAlreadyAnsweredException
import io.mszymanski.orknux.server.interaction.InteractionAnswerInvalidException
import io.mszymanski.orknux.server.interaction.InteractionOptions
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestNotFoundException
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.mcp.ChatMcpTools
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
 * My GPT's half on the server (#99): a chat answered by the person's own Codex
 * through the bridge on their computer. A fake bridge polls the real door with
 * a real client credential; the real one is tested in orknux-codex.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CodexChatsTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val pairings: ClientPairings,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val codex: CodexChats,
    @Autowired val claude: ClaudeCodeChats,
    @Autowired val links: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
    @Autowired val interactions: Interactions,
    @Autowired val requests: InteractionRequestRepository,
) {

    private val client = RestClient.builder().baseUrl("http://localhost:$port").defaultStatusHandler({ true }, { _, _ -> }).build()

    private var workspaceId = 0L
    private lateinit var user: String
    private lateinit var credential: String
    private val running = AtomicBoolean(false)
    private var bridge: Thread? = null
    private val received = CopyOnWriteArrayList<Map<String, Any?>>()

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "codex-" + System.nanoTime())).id)
        user = person("codex-user-")
        credential = pairings.pair(pairings.startUnsigned(user).code, "Codex", "Codex on a test").credential
    }

    @AfterEach
    fun tearDown() = disconnect()

    private fun person(prefix: String): String =
        (prefix + System.nanoTime()).also { users.save(AppUser(username = it, displayName = it, type = UserType.INTERNAL)) }

    private fun chat(assistant: OwnAssistant = OwnAssistant.CODEX, owner: String = user): ChatSession {
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Plans", userId = owner))
        return service.chooseOwn(requireNotNull(made.id), assistant)
    }

    private fun eventually(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "$what never happened." }
            Thread.sleep(10)
        }
    }

    private fun post(path: String, body: Any, bearer: String = credential) =
        client.post().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer $bearer")
            .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)).retrieve().toEntity(String::class.java)

    private fun connect(onCommand: (Map<String, Any?>) -> Unit = {}) {
        running.set(true)
        bridge = Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/codex/next?wait=1&client=Codex&version=1.0.0&capabilities=files")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $credential").retrieve().toEntity(String::class.java)
                if (asked.statusCode != HttpStatus.OK) continue
                @Suppress("UNCHECKED_CAST")
                val command = mapper.readValue(asked.body, Map::class.java) as Map<String, Any?>
                received += command
                onCommand(command)
            }
        }.apply { isDaemon = true; start() }
        eventually("The bridge connecting") { codex.connected(user) }
    }

    private fun disconnect() {
        running.set(false)
        bridge?.join(10_000)
        bridge = null
        links.bye(user, DeviceKind.CODEX, "Codex", null)
    }

    @Suppress("UNCHECKED_CAST")
    private fun sent(action: String) = received.filter { it["action"] == action }.map { it["arguments"] as Map<String, Any?> }

    private fun asking(chat: ChatSession, text: String = "hi", hangup: Hangup = Hangup()): CompletableFuture<String> {
        val turn = CompletableFuture.supplyAsync { codex.ask(chat, text, hangup) }
        eventually("The turn waiting") { codex.waitingFor(chat.id.toString()) || turn.isDone }
        return turn
    }

    private val push = mapOf("question" to "Codex wants to run a command", "subject" to "git push origin main", "detail" to "in /work", "rule" to "git push.*")

    private fun approval(chat: ChatSession, body: Map<String, String> = push): InteractionRequest {
        val answer = post("/api/codex/approvals", body + ("chat_id" to chat.id.toString()))
        assertThat(answer.statusCode).isEqualTo(HttpStatus.CREATED)
        return requests.findById(mapper.readTree(answer.body).path("approval_id").asString("").toLong()).orElseThrow()
    }

    @Test
    fun `a message goes to the person's Codex and its reply answers the turn`() {
        val chat = chat()
        connect { if (it["action"] == "message") post("/api/codex/replies", mapOf("chat_id" to chat.id.toString(), "text" to "hello from Codex")) }

        assertThat(chat.answeredBy).isEqualTo(ANSWERED_BY_CODEX)
        assertThat(codex.ask(chat, "hi", Hangup())).isEqualTo("hello from Codex")
        assertThat(sent("message").single()).containsEntry("text", "hi").containsEntry("chat_id", chat.id.toString())
    }

    @Test
    fun `with none connected the message is not sent, and the answer says how to connect one`() {
        assertThat(codex.ask(chat(), "hi", Hangup())).startsWith(CodexChats.NOT_CONNECTED).contains(CodexChats.START_COMMAND)
        assertThatThrownBy { service.postDuringTurn(requireNotNull(chat().id), user, "more") }.isInstanceOf(ChatCodexNotConnectedException::class.java)
    }

    @Test
    fun `each assistant answers its own chats only`() {
        connect()
        val theirs = chat(OwnAssistant.CLAUDE)

        assertThat(claude.connected(user)).isFalse()
        assertThat(post("/api/codex/replies", mapOf("chat_id" to theirs.id.toString(), "text" to "x")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(post("/api/codex/approvals", push + ("chat_id" to theirs.id.toString())).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        val anothers = chat(owner = person("codex-other-"))
        assertThat(post("/api/codex/replies", mapOf("chat_id" to anothers.id.toString(), "text" to "x")).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(post("/api/codex/approvals", push + ("chat_id" to anothers.id.toString())).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(history.findByConversationId(anothers.conversationId)).isEmpty()
    }

    @Test
    fun `the thread before is read back through the bridge's own door`() {
        val chat = chat()
        service.beginOwn(requireNotNull(chat.id), "first")
        service.finishSend(requireNotNull(chat.id), "answer")

        val read = client.get().uri("/api/codex/chats/${chat.id}/messages").header(HttpHeaders.AUTHORIZATION, "Bearer $credential").retrieve().toEntity(String::class.java)
        assertThat(mapper.readTree(read.body).path("messages").values().map { it.path("text").asString("") }).containsExactly("first", "answer")
        val wrongDoor = client.get().uri("/api/claude/chats/${chat.id}/messages").header(HttpHeaders.AUTHORIZATION, "Bearer $credential").retrieve().toEntity(String::class.java)
        assertThat(wrongDoor.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `an approval is a card, the turn waits behind it, and the decision reaches Codex`() {
        val chat = chat()
        connect()
        val turn = asking(chat)
        val card = approval(chat)

        assertThat(card.kind).isEqualTo(CodexApprovals.KIND)
        assertThat(InteractionOptions.decode(card.options).map { it.id })
            .containsExactly(CodexApprovals.ALLOW, CodexApprovals.ALLOW_IN_CHAT, CodexApprovals.ALLOW_ALWAYS, CodexApprovals.REFUSE)
        assertThat(turn.isDone).isFalse()
        assertThat(codex.waitsOnPerson(chat.id.toString())).isTrue()

        val answered = interactions.answer(card, CodexApprovals.ALLOW, user)
        assertThat(answered.outcome).isEqualTo("Allowed")
        eventually("The decision reaching the bridge") { sent("approval").isNotEmpty() }
        assertThat(sent("approval").single()).containsEntry("approval_id", card.id.toString()).containsEntry("decision", "allow")
        assertThat(codex.waitsOnPerson(chat.id.toString())).isFalse()

        post("/api/codex/replies", mapOf("chat_id" to chat.id.toString(), "text" to "pushed"))
        assertThat(turn.get(5, TimeUnit.SECONDS)).isEqualTo("pushed")
        assertThatThrownBy { interactions.answer(requests.findById(requireNotNull(card.id)).orElseThrow(), CodexApprovals.REFUSE, user) }
            .isInstanceOf(InteractionAlreadyAnsweredException::class.java)
    }

    @Test
    fun `always allow keeps the rule the person confirmed, and needs one`() {
        connect()
        val card = approval(chat())

        assertThatThrownBy { interactions.answer(card, CodexApprovals.ALLOW_ALWAYS, user) }.isInstanceOf(InteractionAnswerInvalidException::class.java)
        assertThatThrownBy { interactions.answer(card, listOf(CodexApprovals.ALLOW), "git .*", user) }.isInstanceOf(InteractionAnswerInvalidException::class.java)
        val answered = interactions.answer(card, listOf(CodexApprovals.ALLOW_ALWAYS), "git push origin .*", user)
        assertThat(answered.outcome).isEqualTo("Always allowed: git push origin .*")
        eventually("The rule reaching the bridge") { sent("approval").isNotEmpty() }
        assertThat(sent("approval").single()).containsEntry("rule", "git push origin .*")

        val without = approval(chat(), push - "rule")
        assertThat(InteractionOptions.ids(without.options)).doesNotContain(CodexApprovals.ALLOW_ALWAYS)
        assertThat(without.allowsText).isFalse()
    }

    @Test
    fun `only the person themselves decides, never somebody else and never a tool call`() {
        connect()
        val card = approval(chat())

        assertThatThrownBy { interactions.answer(card, CodexApprovals.ALLOW, person("codex-other-")) }.isInstanceOf(InteractionRequestNotFoundException::class.java)
        assertThat(ChatMcpTools.CARD_KINDS).doesNotContain(CodexApprovals.KIND)
        assertThat(sent("approval")).isEmpty()
    }

    @Test
    fun `a decision nobody is there to take is refused, and the card stays open`() {
        connect()
        val card = approval(chat())
        disconnect()

        assertThatThrownBy { interactions.answer(card, CodexApprovals.ALLOW, user) }.isInstanceOf(ChatCodexNotConnectedException::class.java)
        assertThat(requests.findById(requireNotNull(card.id)).orElseThrow().chosen).isNull()
    }

    @Test
    fun `an approval Codex no longer waits for is closed, and an answered one stays as it was`() {
        connect()
        val card = approval(chat())
        val id = requireNotNull(card.id)

        val other = pairings.pair(pairings.startUnsigned(person("codex-other-")).code, "Codex", null).credential
        assertThat(post("/api/codex/approvals/$id/settled", mapOf("outcome" to "x"), other).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(post("/api/codex/approvals/$id/settled", mapOf("outcome" to "Stopped")).statusCode).isEqualTo(HttpStatus.NO_CONTENT)
        assertThat(requests.findById(id).orElseThrow().outcome).isEqualTo("Stopped")

        val answered = approval(chat())
        interactions.answer(answered, CodexApprovals.REFUSE, user)
        post("/api/codex/approvals/${answered.id}/settled", mapOf("outcome" to "Stopped"))
        assertThat(requests.findById(requireNotNull(answered.id)).orElseThrow().outcome).isEqualTo("Refused")
    }

    @Test
    fun `Stop ends the wait and reaches Codex`() {
        val chat = chat()
        connect()
        val hangup = Hangup()
        val turn = asking(chat, hangup = hangup)
        eventually("The message taken") { sent("message").isNotEmpty() }
        hangup.hangUp()

        assertThat(turn.get(5, TimeUnit.SECONDS)).isEqualTo(CodexChats.STOPPED)
        eventually("The stop reaching the bridge") { sent("stop").isNotEmpty() }
        assertThat(sent("stop").single()).containsEntry("chat_id", chat.id.toString())
    }

    @Test
    fun `the next chat carries on with the assistant the last one was with`() {
        chat().also { it.lastMessageAt = java.time.OffsetDateTime.now(); chats.save(it) }
        assertThat(service.start(workspaceId, user, "Next", null).answeredBy).isEqualTo(ANSWERED_BY_CODEX)
    }
}
