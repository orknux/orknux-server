package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.attachment.AttachmentStore
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.attachment.ChatAttachmentRepository
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.client.ClientPairings
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.security.RoleScope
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
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Files sent to My Claude Code: a message's attachments go to the person's own
 * Claude Code plugin as one download link each, which only that person's
 * plugin can fetch, once and for a while - and only to a plugin that says it
 * takes them. An older one keeps the refusal it always had. Driven through the
 * real doors - the chat stream, the plugin's poll and the download - by a fake
 * plugin with a real paired credential; the plugin's half is orknux-claude's
 * own test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClaudeCodeFilesTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val pairings: ClientPairings,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val attachments: ChatAttachmentRepository,
    @Autowired val store: AttachmentStore,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val files: ClaudeCodeFiles,
    @Autowired val links: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
) {

    private val client = RestClient.builder()
        .baseUrl("http://localhost:$port")
        .defaultStatusHandler({ true }, { _, _ -> })
        .build()

    private var workspaceId = 0L
    private lateinit var user: String
    /** The person's own access token, which the page's requests stand in for. */
    private lateinit var token: String
    /** What the plugin signs in with: a credential traded for a pairing code, as Claude Code's is. */
    private lateinit var plugin: String
    private val running = AtomicBoolean(false)
    private var poller: Thread? = null
    private val received = CopyOnWriteArrayList<Map<String, Any?>>()

    @BeforeEach
    fun setUp() {
        bridge.forceAvailable = true
        // A workspace the person can see, through a role only they hold: a chat is read only by its owner, and only there.
        val role = roles.save(Role(name = "claude-files-" + System.nanoTime(), scopes = mutableSetOf(RoleScope.USER)))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-files-" + System.nanoTime(), roles = mutableSetOf(role))).id)
        user = "claude-files-" + System.nanoTime()
        token = mint(user, role)
        plugin = paired(user)
    }

    @AfterEach
    fun tearDown() {
        bridge.forceAvailable = null
        files.clock = Clock.systemUTC()
        running.set(false)
        poller?.join(10_000)
    }

    private fun mint(name: String, role: Role? = null): String {
        val person = users.save(AppUser(username = name, displayName = name, type = UserType.INTERNAL, roles = listOfNotNull(role).toMutableSet()))
        return internal.mint(person, "claude-" + System.nanoTime()).second
    }

    private fun paired(name: String): String =
        pairings.pair(pairings.startUnsigned(name).code, "ClaudeCode", "Claude Code on test").credential

    private fun chat(): ChatSession {
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "New chat", userId = user))
        return service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE)
    }

    private fun attachment(name: String, type: String, bytes: ByteArray): ChatAttachment =
        attachments.save(
            ChatAttachment(
                workspaceId = workspaceId,
                filename = name,
                contentType = type,
                sizeBytes = bytes.size.toLong(),
                location = store.put(workspaceId, name, bytes),
                uploadedBy = user,
            ),
        )

    private fun download(url: String, bearer: String = plugin) =
        client.get().uri(url).header(HttpHeaders.AUTHORIZATION, "Bearer $bearer").retrieve().toEntity(ByteArray::class.java)

    /** Polls as the plugin does - saying it takes files, or not, as [capabilities] says - and hands each command to [onCommand]. */
    private fun connect(capabilities: String?, onCommand: (Map<String, Any?>) -> Unit = {}) {
        running.set(true)
        val said = capabilities?.let { "&capabilities=$it" }.orEmpty()
        poller = Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/claude/next?wait=1&client=ClaudeCode&version=1.1.0$said")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $plugin").retrieve().toEntity(String::class.java)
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

    @Suppress("UNCHECKED_CAST")
    private fun filesOf(command: Map<String, Any?>) = argumentsOf(command)["files"] as List<Map<String, Any?>>?

    private fun reply(chatId: Any?, text: String) =
        client.post().uri("/api/claude/replies").header(HttpHeaders.AUTHORIZATION, "Bearer $plugin")
            .contentType(MediaType.APPLICATION_JSON).body(mapper.writeValueAsString(mapOf("chat_id" to chatId, "text" to text)))
            .retrieve().toBodilessEntity()

    /** Says [text] with [ids] attached in [chat], as the page does, and answers the status and the whole stream. */
    private fun send(chat: ChatSession, text: String, ids: List<Long>) =
        client.post().uri("/api/chats/${chat.id}/stream").header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapper.writeValueAsString(mapOf("text" to text, "attachmentIds" to ids, "voice" to false)))
            .retrieve().toEntity(String::class.java)

    private fun status(bearer: String = token): Map<*, *> {
        val answered = client.post().uri("/graphql").header(HttpHeaders.AUTHORIZATION, "Bearer $bearer")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapper.writeValueAsString(mapOf("query" to "{ claudeCodeChat { connected files } }")))
            .retrieve().toEntity(String::class.java)
        return (mapper.readValue(answered.body, Map::class.java)["data"] as Map<*, *>)["claudeCodeChat"] as Map<*, *>
    }

    @Test
    fun `a plugin that takes files is handed a link per file, and downloads each with its own credential`() {
        val chat = chat()
        val report = attachment("report.pdf", "application/pdf", "%PDF-1.4 the report".toByteArray())
        val notes = attachment("notes.txt", "text/plain", "the notes".toByteArray())
        val fetched = CopyOnWriteArrayList<Pair<String, String>>()
        connect("files") { command ->
            filesOf(command).orEmpty().forEach { file ->
                val got = download(file["url"] as String)
                fetched += file["name"] as String to (got.body?.decodeToString() ?: "status ${got.statusCode}")
            }
            reply(argumentsOf(command)["chat_id"], "Read them.")
        }

        val sent = send(chat, "summarise these", listOf(requireNotNull(report.id), requireNotNull(notes.id)))

        assertThat(sent.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(sent.body).contains("Read them.")
        val carried = filesOf(received.single())!!
        assertThat(carried.map { it["name"] }).containsExactly("report.pdf", "notes.txt")
        assertThat(carried.map { it["contentType"] }).containsExactly("application/pdf", "text/plain")
        assertThat(carried.map { (it["size"] as Number).toLong() }).containsExactly(report.sizeBytes, notes.sizeBytes)
        assertThat(carried.map { it["url"] as String }).allMatch { it.startsWith("/api/claude/files/") }
        assertThat(fetched).containsExactly("report.pdf" to "%PDF-1.4 the report", "notes.txt" to "the notes")
        // Placed under the message they came with, as a model chat's are.
        assertThat(attachments.findByChatSessionIdOrderByUploadedAtAsc(requireNotNull(chat.id)).map { it.messageIndex }).containsExactly(0, 0)
    }

    @Test
    fun `a link is used once, refused to anybody else's credential, and runs out`() {
        val chat = chat()
        val report = attachment("report.pdf", "application/pdf", "the report".toByteArray())
        connect("files") { command -> reply(argumentsOf(command)["chat_id"], "ok") }
        send(chat, "look", listOf(requireNotNull(report.id)))
        val url = filesOf(received.single())!!.single()["url"] as String

        // Somebody else's plugin, or their token, is told there is no such file - and does not spend the link.
        val stranger = "claude-stranger-" + System.nanoTime()
        val strangersToken = mint(stranger)
        assertThat(download(url, paired(stranger)).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(download(url, strangersToken).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(client.get().uri(url).retrieve().toEntity(ByteArray::class.java).statusCode.is2xxSuccessful).isFalse()

        val first = download(url)
        assertThat(first.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(first.body?.decodeToString()).isEqualTo("the report")
        assertThat(first.headers.contentType.toString()).isEqualTo("application/pdf")
        assertThat(first.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("report.pdf")
        assertThat(download(url).statusCode).isEqualTo(HttpStatus.GONE)

        // A link nobody used, once its time is up.
        val second = files.offer(user, listOf(report)).single().url
        files.clock = Clock.offset(Clock.systemUTC(), Duration.ofMinutes(31))
        assertThat(download(second).statusCode).isEqualTo(HttpStatus.GONE)
        assertThat(download("/api/claude/files/not-a-link").statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `an older plugin is refused files in words, and nothing is written`() {
        val chat = chat()
        val report = attachment("report.pdf", "application/pdf", "the report".toByteArray())
        connect(capabilities = null) { command -> reply(argumentsOf(command)["chat_id"], "ok") }

        val sent = send(chat, "look", listOf(requireNotNull(report.id)))

        assertThat(sent.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(sent.body).contains("Files cannot be sent to your Claude Code from here")
        assertThat(received).isEmpty()
        // Still in the composer: not tied to the chat, so it can be sent somewhere that takes it.
        assertThat(attachments.findById(requireNotNull(report.id)).get().chatSessionId).isNull()
        // And text alone still goes, with no files field an older plugin would not know.
        val plain = send(chat, "just words", listOf())
        assertThat(plain.body).contains("ok")
        assertThat(argumentsOf(received.single())).doesNotContainKey("files")
    }

    @Test
    fun `a message sent while Claude Code is not connected keeps its files, and Send it again sends them`() {
        val chat = chat()
        val report = attachment("report.pdf", "application/pdf", "the report".toByteArray())

        val unsent = send(chat, "look at this", listOf(requireNotNull(report.id)))
        assertThat(unsent.body).contains(ClaudeCodeChats.NOT_CONNECTED)
        assertThat(attachments.findById(requireNotNull(report.id)).get().messageIndex).isEqualTo(0)

        val fetched = CopyOnWriteArrayList<String>()
        connect("files") { command ->
            filesOf(command).orEmpty().forEach { fetched += download(it["url"] as String).body?.decodeToString().orEmpty() }
            reply(argumentsOf(command)["chat_id"], "Got it.")
        }
        val again = client.post().uri("/api/chats/${chat.id}/regenerate?voice=false").header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            .retrieve().toEntity(String::class.java)

        assertThat(again.body).contains("Got it.")
        assertThat(argumentsOf(received.single())["text"]).isEqualTo("look at this")
        assertThat(fetched).containsExactly("the report")
    }

    @Test
    fun `the page is told whether the connected plugin takes files`() {
        assertThat(status()).isEqualTo(mapOf("connected" to false, "files" to false))
        connect(capabilities = "files")
        assertThat(status()).isEqualTo(mapOf("connected" to true, "files" to true))
        assertThat(bridge.takesFiles(user)).isTrue()
    }

    @Test
    fun `a plugin that says nothing is connected and takes no files`() {
        connect(capabilities = null)
        assertThat(status()).isEqualTo(mapOf("connected" to true, "files" to false))
    }
}
