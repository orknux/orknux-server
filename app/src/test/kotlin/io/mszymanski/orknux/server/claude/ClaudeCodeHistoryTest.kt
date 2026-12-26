package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.connector.model.Hangup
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A Claude Code session started again - a restart, a new terminal - is handed
 * only the newest message of a chat. The server's half of letting it read the
 * rest: the thread through the plugin's own door, the person's chats only, a
 * page at a time; and the count a message carries so the plugin knows there is
 * anything to read.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClaudeCodeHistoryTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val links: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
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
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-history-" + System.nanoTime())).id)
        user = "claude-history-" + System.nanoTime()
        token = mint(user)
    }

    @AfterEach
    fun tearDown() {
        bridge.forceAvailable = null
        running.set(false)
        plugin?.join(10_000)
        tunables.set(Tunable.CLAUDE_CODE_HISTORY_MESSAGES, null, "test")
    }

    private fun mint(name: String): String {
        val person = users.save(AppUser(username = name, displayName = name, type = UserType.INTERNAL))
        return internal.mint(person, "claude-" + System.nanoTime()).second
    }

    private fun chat(owner: String = user): ChatSession {
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "New chat", userId = owner))
        return service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE)
    }

    /** [lines] said in [chat], the person and Claude Code by turns, as a chat with My Claude Code writes them. */
    private fun said(chat: ChatSession, vararg lines: String) {
        val id = requireNotNull(chat.id)
        lines.forEachIndexed { at, line -> if (at % 2 == 0) service.beginOwn(id, line) else service.finishSend(id, line) }
    }

    private fun read(chatId: Any?, query: String = "", bearer: String = token) =
        client.get().uri("/api/claude/chats/$chatId/messages$query")
            .header(HttpHeaders.AUTHORIZATION, "Bearer $bearer").retrieve().toEntity(String::class.java)

    private fun page(chatId: Any?, query: String = ""): JsonNode {
        val answer = read(chatId, query)
        assertThat(answer.statusCode).isEqualTo(HttpStatus.OK)
        return mapper.readTree(answer.body)
    }

    private fun texts(page: JsonNode) = page.path("messages").values().map { it.path("text").asString("") }

    @Test
    fun `the owner reads their chat oldest first, a page at a time, told whether there is more`() {
        val chat = chat()
        said(chat, "plan the foundry", "Here is the plan: three steps.", "what about step two?", "Step two is the casting.", "proceed with the foundry")

        val whole = page(chat.id)
        assertThat(texts(whole)).containsExactly(
            "plan the foundry", "Here is the plan: three steps.", "what about step two?", "Step two is the casting.", "proceed with the foundry",
        )
        assertThat(whole.path("messages").values().map { it.path("role").asString("") })
            .containsExactly("user", "assistant", "user", "assistant", "user")
        assertThat(whole.path("more").asBoolean()).isFalse()
        assertThat(whole.path("total").asInt()).isEqualTo(5)
        assertThat(whole.path("messages").get(0).path("at").asString("")).isNotEmpty()

        val newest = page(chat.id, "?limit=2")
        assertThat(texts(newest)).containsExactly("Step two is the casting.", "proceed with the foundry")
        assertThat(newest.path("more").asBoolean()).isTrue()
        val first = newest.path("messages").get(0).path("index").asInt()

        val back = page(chat.id, "?limit=2&before=$first")
        assertThat(texts(back)).containsExactly("Here is the plan: three steps.", "what about step two?")
        assertThat(back.path("more").asBoolean()).isTrue()

        val start = page(chat.id, "?limit=2&before=${back.path("messages").get(0).path("index").asInt()}")
        assertThat(texts(start)).containsExactly("plan the foundry")
        assertThat(start.path("more").asBoolean()).isFalse()
    }

    @Test
    fun `a page is at most the tunable, which is also what comes back unasked`() {
        val chat = chat()
        said(chat, "one", "two", "three", "four")
        tunables.set(Tunable.CLAUDE_CODE_HISTORY_MESSAGES, 3, "test")

        assertThat(texts(page(chat.id))).containsExactly("two", "three", "four")
        assertThat(texts(page(chat.id, "?limit=100"))).containsExactly("two", "three", "four")
        assertThat(page(chat.id, "?limit=100").path("more").asBoolean()).isTrue()
    }

    @Test
    fun `a credential written into the chat does not leave in the history`() {
        val chat = chat()
        said(chat, "use ghp_abcdefghijklmnopqrstuvwxyz0123456789 for the repo", "Noted.")

        val text = texts(page(chat.id)).first()
        assertThat(text).doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz0123456789").contains("for the repo")
    }

    @Test
    fun `nobody else's chat, a chat a model answers, and a chat that is not there are all not found`() {
        val mine = chat()
        said(mine, "secret plans", "Understood.")
        val stranger = mint("stranger-" + System.nanoTime())
        val theirs = chat(owner = "someone-else-" + System.nanoTime())
        said(theirs, "their plans")
        val plain = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "x", userId = user))

        assertThat(read(mine.id, bearer = stranger).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(read(mine.id, bearer = stranger).body.orEmpty()).doesNotContain("secret plans")
        assertThat(read(theirs.id).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(read(plain.id).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(read(Long.MAX_VALUE).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(read("page-abc").statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `a message carries how much of the chat came before it, and a chat's first message carries nothing`() {
        val chat = chat()
        val id = requireNotNull(chat.id)
        connect { command ->
            @Suppress("UNCHECKED_CAST")
            val args = command["arguments"] as Map<String, Any?>
            post("/api/claude/replies", mapOf("chat_id" to args["chat_id"], "text" to "Done: ${args["text"]}"))
        }

        // As the chat stream sends one: written into the thread, then asked.
        val firstly = service.beginOwn(id, "plan the foundry")
        service.finishSend(id, bridge.ask(firstly, "plan the foundry", Hangup()))
        val secondly = service.beginOwn(id, "proceed with the foundry")
        service.finishSend(id, bridge.ask(secondly, "proceed with the foundry", Hangup()))

        val messages = received.filter { it["action"] == "message" }.map {
            @Suppress("UNCHECKED_CAST")
            it["arguments"] as Map<String, Any?>
        }
        assertThat(messages).hasSize(2)
        assertThat(messages[0]).doesNotContainKey(OwnAssistantChats.EARLIER)
        assertThat(messages[1]).containsEntry(OwnAssistantChats.EARLIER, "2")
    }

    private fun post(path: String, body: Any) =
        client.post().uri(path).header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(body)).retrieve().toBodilessEntity()

    /** Polls as the plugin does, handing each command to [onCommand]; returns once the session counts as connected. */
    private fun connect(onCommand: (Map<String, Any?>) -> Unit) {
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
}
