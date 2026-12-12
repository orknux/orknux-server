package io.mszymanski.orknux.server.notify

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.issue.IssueNewsKind
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * notify_person: an agent telling the person whose chat it is something, now
 * or later, through the bell - and from there to their devices.
 */
@SpringBootTest
class NotifyPersonTest(
    @Autowired val notifications: PersonNotifications,
    @Autowired val pending: PersonNotificationRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val devices: PushSubscriptionRepository,
    @Autowired val push: PushNews,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private var session = 0L
    private var chatId = 0L
    private lateinit var agent: Agent
    private var server: HttpServer? = null

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "notify-${System.nanoTime()}")).id)
        session = recorder.open(workspaceId, "chat", "reminders-${System.nanoTime()}")
        chatId = requireNotNull(
            chats.save(
                ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Reminders", userId = "ana")
                    .also { it.llmSessionId = session },
            ).id,
        )
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        devices.deleteAll()
    }

    private fun call(arguments: Map<String, Any?>, on: Long = session): tools.jackson.databind.JsonNode =
        mapper.readTree(
            requireNotNull(notifications.shed(agent, on)) { "not offered" }
                .run(ToolCall("call", PersonNotifications.NOTIFY, mapper.writeValueAsString(arguments))),
        )

    private fun notesFor(user: String) =
        news.findAll().filter { it.workspaceId == workspaceId && it.kind == IssueNewsKind.NOTE && it.audienceName == user }

    @Test
    fun `sent at once, it rings the chat owner's bell with the message and a link to the chat`() {
        val answer = call(mapOf("message" to "The report is ready."))

        assertThat(answer.path("sent").asBoolean()).describedAs(answer.toString()).isTrue()
        val note = notesFor("ana").single()
        assertThat(note.says).isEqualTo("The report is ready.")
        assertThat(note.actor).isEqualTo("Helper")
        assertThat(note.link).isEqualTo("/chat/$chatId")
    }

    @Test
    fun `asked for later, it is held until it is due and then rings the bell`() {
        val answer = call(mapOf("message" to "Stand up and stretch.", "in_minutes" to 120))

        assertThat(answer.path("scheduled").asBoolean()).describedAs(answer.toString()).isTrue()
        assertThat(notesFor("ana")).isEmpty()
        val held = pending.findByWorkspaceIdAndSentAtIsNullOrderByDueAtAsc(workspaceId).single()
        assertThat(held.dueAt).isAfter(OffsetDateTime.now().plusMinutes(119))

        assertThat(notifications.deliverDue(OffsetDateTime.now().plusMinutes(60))).isZero()
        notifications.deliverDue(OffsetDateTime.now().plusMinutes(121))
        assertThat(notesFor("ana").single().says).isEqualTo("Stand up and stretch.")
        assertThat(pending.findByWorkspaceIdAndSentAtIsNullOrderByDueAtAsc(workspaceId)).isEmpty()
    }

    @Test
    fun `a session nobody in Orknux owns - a Slack thread's run - is not offered it`() {
        val thread = recorder.open(workspaceId, "slack_", "1792930724.079399")
        assertThat(notifications.shed(agent, thread)).isNull()
        assertThat(notifications.shed(agent, null)).isNull()
    }

    @Test
    fun `a message too long, or a time that cannot be read, is refused in words`() {
        assertThat(call(mapOf("message" to "x".repeat(2000))).path("error").stringValue()).contains("lock screen")
        assertThat(call(mapOf("message" to "Hi", "at" to "tomorrow")).path("error").stringValue()).contains("offset")
        assertThat(call(mapOf()).path("error").stringValue()).contains("message")
    }

    /**
     * The news reaches the person's device: a push service (here a stub) is
     * handed a message encrypted for that browser (aes128gcm) and signed with
     * the installation's VAPID key. A device whose service answers Gone is
     * forgotten.
     */
    @Test
    fun `a note is pushed to the person's device, encrypted and signed, and a gone device is forgotten`() {
        val heard = CopyOnWriteArrayList<Map<String, String?>>()
        var status = 201
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.createContext("/push") { exchange ->
            val body = exchange.requestBody.readAllBytes()
            heard += mapOf(
                "encoding" to exchange.requestHeaders.getFirst("Content-Encoding"),
                "authorization" to exchange.requestHeaders.getFirst("Authorization"),
                "ttl" to exchange.requestHeaders.getFirst("TTL"),
                "size" to body.size.toString(),
            )
            exchange.sendResponseHeaders(status, -1)
            exchange.close()
        }
        stub.start()
        server = stub
        val device = devices.save(browser("http://${stub.address.hostString}:${stub.address.port}/push/one"))

        call(mapOf("message" to "Your build is green."))
        await().atMost(Duration.ofSeconds(10)).until { heard.isNotEmpty() }

        val sent = heard.single()
        assertThat(sent["encoding"]).isEqualTo("aes128gcm")
        assertThat(sent["authorization"]).startsWith("vapid t=").contains(", k=" + push.publicKey())
        assertThat(sent["ttl"]).isEqualTo("86400")
        assertThat(sent["size"]!!.toInt()).isGreaterThan(100)
        await().atMost(Duration.ofSeconds(5)).until { devices.findById(requireNotNull(device.id)).get().lastSentAt != null }

        status = 410
        call(mapOf("message" to "Again."))
        await().atMost(Duration.ofSeconds(10)).until { devices.findById(requireNotNull(device.id)).isEmpty }
    }

    /** A browser's subscription as pushManager.subscribe answers it: its own P-256 key, and a random auth secret. */
    private fun browser(endpoint: String): PushSubscription {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val point = (pair.public as ECPublicKey).w
        fun bytes32(n: java.math.BigInteger) = n.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else ByteArray(32 - it.size) + it }
        val uncompressed = byteArrayOf(4) + bytes32(point.affineX) + bytes32(point.affineY)
        val url = Base64.getUrlEncoder().withoutPadding()
        return PushSubscription(
            userName = "ana", endpoint = endpoint,
            p256dh = url.encodeToString(uncompressed), auth = url.encodeToString(ByteArray(16) { it.toByte() }),
        )
    }
}
