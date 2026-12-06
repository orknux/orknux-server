package io.mszymanski.orknux.server.mail

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.MailSecurity
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.BuiltInGovernance
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionStore
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.util.Base64
import java.util.Properties

/**
 * An IMAP connection, and the mail_* tools an agent granted one reads it with,
 * against a real IMAP server in the process (GreenMail) - the only way to know
 * that reading left a message unread is to ask a server afterwards.
 *
 * Pinned: Test logging in and counting; a wrong password refused in words, on
 * Test and on a tool; listing newest first, narrowed by since, unread and the
 * words the server searches; reading an HTML mail as text with its links
 * numbered and as written, and the message still unseen afterwards; an
 * attachment kept as a key with its type; the tools offered only with a
 * mailbox granted, and a mailbox not granted refused; the audit trail; and
 * somebody outside the workspace refused.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class MailboxToolsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val builtIns: BuiltInTools,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val sessions: LlmSessionRecorder,
    @Autowired val store: LlmSessionStore,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val jdbc: JdbcTemplate,
    @Autowired val mapper: ObjectMapper,
) {

    private val mail = GreenMail(ServerSetupTest.IMAP.dynamicPort())
    private var workspaceId = 0L
    private var mailboxId = 0L
    private var imapPort = 0

    @BeforeEach
    fun start() {
        mail.start()
        imapPort = mail.imap.port
        val user = mail.setUser("alice@example.com", "alice", "app-password")
        user.deliver(message("bank@example.com", "Your statement is ready", text = "Statement for November. https://bank.example.com/statements/11"))
        user.deliver(
            message(
                "news@shop.example.com",
                "Winter sale",
                html = """<html><head><style>p{color:red}</style></head><body><h1>Winter sale</h1><p>Everything&nbsp;half price.</p>
                    <p><a href="https://click.shop.example.com/r/abc?u=1">Shop now</a> or <a href="https://shop.example.com/unsubscribe">unsubscribe</a>.</p>
                    <ul><li>Boots</li><li>Coats</li></ul></body></html>""",
            ),
        )
        user.deliver(
            message("carol@example.com", "Invoice attached", text = "Here is the invoice.", attachment = "invoice.pdf" to PDF),
        )
        seen("Your statement is ready")

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mailbox-${System.nanoTime()}")).id)
        mailboxId = requireNotNull(connections.save(imap("Personal mail", "app-password")).id)
    }

    @AfterEach
    fun stop() {
        mail.stop()
    }

    private fun imap(name: String, password: String) = WorkspaceConnection(
        workspaceId = workspaceId,
        name = name,
        type = ConnectionType.IMAP,
        url = "127.0.0.1",
        smtpPort = imapPort,
        smtpUsername = "alice",
        smtpSecurity = MailSecurity.NONE,
        secret = password,
    )

    private fun agent(vararg granted: Long) = Agent(workspaceId = workspaceId, name = "reader", type = AgentType.LLM).apply {
        connections = granted.toMutableList()
    }

    private fun call(agent: Agent, name: String, arguments: Map<String, Any?>, session: Long? = null): JsonNode =
        mapper.readTree(tools.run(agent, ToolCall("1", name, mapper.writeValueAsString(arguments)), session))

    @Test
    @WithMockUser(username = "alice", roles = ["ADMINS"])
    fun `a connection is added, checked by logging in and counting, and both are in the audit trail`() {
        val id = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Inbox", type: IMAP,
               url: "127.0.0.1", smtpPort: $imapPort, smtpUsername: "alice", secret: "app-password", smtpSecurity: NONE,
               mailFolder: "INBOX" }) { id type mailFolder status } }""",
        ).execute()
            .path("createWorkspaceConnection.type").entity(String::class.java).isEqualTo("IMAP")
            .path("createWorkspaceConnection.mailFolder").entity(String::class.java).isEqualTo("INBOX")
            .path("createWorkspaceConnection.id").entity(String::class.java).get()

        graphQlTester.document("mutation { testWorkspaceConnection(id: $id) { status lastCheckMessage } }").execute()
            .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")
            .path("testWorkspaceConnection.lastCheckMessage").entity(String::class.java)
            .satisfies { assertThat(it).contains("holds 3 messages, 2 unread") }

        // The password is kept in its envelope, never as typed.
        val stored = jdbc.queryForObject("SELECT secret FROM workspace_connection WHERE id = ?", String::class.java, id.toLong())
        assertThat(stored).startsWith("orkx1:").doesNotContain("app-password")

        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message })
            .contains("Connection Inbox added", "Connection Inbox checked: connected")
    }

    @Test
    @WithMockUser(username = "alice", roles = ["ADMINS"])
    fun `a wrong password is refused in words, on Test and on a tool`() {
        val wrong = requireNotNull(connections.save(imap("Wrong", "not-it")).id)
        graphQlTester.document("mutation { testWorkspaceConnection(id: $wrong) { status lastCheckMessage } }").execute()
            .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("FAILED")
            .path("testWorkspaceConnection.lastCheckMessage").entity(String::class.java)
            .satisfies { assertThat(it).contains("refused the user name or password").contains("app password") }

        val answer = call(agent(wrong), MailboxTools.LIST, emptyMap())
        assertThat(answer.path("error").asString()).contains("refused the user name or password")
    }

    @Test
    fun `the newest come first, and since, unread only and the server's search narrow them`() {
        val reader = agent(mailboxId)
        val all = call(reader, MailboxTools.LIST, emptyMap())
        assertThat(all.path("total").asInt()).isEqualTo(3)
        assertThat(all.path("unread").asInt()).isEqualTo(2)
        assertThat(subjects(all)).containsExactly("Invoice attached", "Winter sale", "Your statement is ready")
        val sale = all.path("messages")[1]
        assertThat(sale.path("from").asString()).isEqualTo("news@shop.example.com")
        assertThat(sale.path("unread").asBoolean()).isTrue()
        assertThat(sale.path("snippet").asString()).startsWith("Winter sale Everything half price.").doesNotContain("color")
        assertThat(sale.path("uid").asLong()).isPositive()

        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("limit" to 1)))).containsExactly("Invoice attached")
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("unreadOnly" to true)))).containsExactly("Invoice attached", "Winter sale")
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("since" to LocalDate.now().minusDays(1).toString())))).hasSize(3)
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("since" to LocalDate.now().plusDays(2).toString())))).isEmpty()
        // The whole address: GreenMail matches FROM on an address, where Gmail and Dovecot take any part of it.
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("from" to "carol@example.com")))).containsExactly("Invoice attached")
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("subject" to "sale")))).containsExactly("Winter sale")
        assertThat(subjects(call(reader, MailboxTools.LIST, mapOf("text" to "November")))).containsExactly("Your statement is ready")
        assertThat(call(reader, MailboxTools.LIST, mapOf("since" to "last week")).path("error").asString()).contains("is not a date")
        assertThat(call(reader, MailboxTools.LIST, mapOf("folder" to "Nowhere")).path("error").asString()).contains("no folder called Nowhere")
    }

    @Test
    fun `an HTML mail is read as text with its links numbered as written, and is still unread afterwards`() {
        val reader = agent(mailboxId)
        val uid = uidOf(reader, "Winter sale")
        val read = call(reader, MailboxTools.READ, mapOf("uid" to uid))

        assertThat(read.path("subject").asString()).isEqualTo("Winter sale")
        val text = read.path("text").asString()
        assertThat(text).contains("Winter sale\nEverything half price.").contains("Shop now [1]").contains("unsubscribe [2]")
            .contains("- Boots\n- Coats").doesNotContain("<").doesNotContain("color:red")
        // As written - a tracker's address is not followed to where it lands.
        assertThat(read.path("links")[0].path("url").asString()).isEqualTo("https://click.shop.example.com/r/abc?u=1")
        assertThat(read.path("links")[0].path("text").asString()).isEqualTo("Shop now")
        assertThat(read.path("links")[1].path("n").asInt()).isEqualTo(2)
        assertThat(read.path("note").asString()).contains("unresolved").contains("no tool that opens a page")

        assertThat(read.path("unread").asBoolean()).isTrue()
        assertThat(seenOnServer("Winter sale")).isFalse()
        assertThat(call(reader, MailboxTools.LIST, mapOf("unreadOnly" to true)).path("messages").size()).isEqualTo(2)

        // A plain mail's addresses are listed too; and a reader holding http_get is pointed at it.
        reader.tools = mutableListOf("http_get")
        val plain = call(reader, MailboxTools.READ, mapOf("uid" to uidOf(reader, "Your statement is ready")))
        assertThat(plain.path("links")[0].path("url").asString()).isEqualTo("https://bank.example.com/statements/11")
        assertThat(plain.path("note").asString()).contains("use http_get")
        assertThat(call(reader, MailboxTools.READ, mapOf("uid" to 99999)).path("error").asString()).contains("no message 99999")
    }

    /** What a reply needs to land in the same thread, and where it should go when that is not the sender. */
    @Test
    fun `a read message says what an answer would be threaded under`() {
        val threaded = message("dave@example.com", "Re: Plans", text = "Sounds good.").apply {
            replyTo = arrayOf(InternetAddress("team@example.com"))
            setHeader("References", "<root@example.com>\r\n <second@example.com>")
            setHeader("Message-ID", "<third@example.com>")
        }
        mail.userManager.getUserByEmail("alice@example.com").deliver(threaded)
        val reader = agent(mailboxId)

        val read = call(reader, MailboxTools.READ, mapOf("uid" to uidOf(reader, "Re: Plans")))
        assertThat(read.path("messageId").asString()).isEqualTo("<third@example.com>")
        assertThat(read.path("references").values().map { it.asString() }).containsExactly("<root@example.com>", "<second@example.com>")
        assertThat(read.path("replyTo").asString()).isEqualTo("team@example.com")

        // Answered to its sender, and the start of no thread: neither is said.
        val plain = call(reader, MailboxTools.READ, mapOf("uid" to uidOf(reader, "Your statement is ready")))
        assertThat(plain.path("messageId").asString()).isNotBlank()
        assertThat(plain.has("replyTo")).isFalse()
        assertThat(plain.has("references")).isFalse()
    }

    @Test
    fun `an attachment is listed by index and kept in the conversation under a key`() {
        val reader = agent(mailboxId)
        val uid = uidOf(reader, "Invoice attached")
        val read = call(reader, MailboxTools.READ, mapOf("uid" to uid))
        assertThat(read.path("text").asString()).isEqualTo("Here is the invoice.")
        assertThat(read.path("attachments")[0].path("index").asInt()).isEqualTo(1)
        assertThat(read.path("attachments")[0].path("name").asString()).isEqualTo("invoice.pdf")
        assertThat(read.path("attachments")[0].path("contentType").asString()).isEqualTo("application/pdf")

        val session = sessions.open(workspaceId, "test", "mail-${System.nanoTime()}")
        val kept = call(reader, MailboxTools.ATTACHMENT, mapOf("uid" to uid, "index" to 1), session)
        val key = kept.path("contentKey").asString()
        assertThat(key).isEqualTo("mail.$uid.1")
        assertThat(store.kindOf(session, key)?.contentType).isEqualTo("application/pdf")
        assertThat(store.kindOf(session, key)?.binary).isTrue()
        assertThat(Base64.getDecoder().decode(mapper.readTree(store.get(session, key)).asString())).isEqualTo(PDF)

        assertThat(call(reader, MailboxTools.ATTACHMENT, mapOf("uid" to uid, "index" to 2), session).path("error").asString())
            .contains("attachments 1 to 1, not 2")
        assertThat(seenOnServer("Invoice attached")).isFalse()
    }

    @Test
    fun `the tools come with a mailbox granted, and one not granted is refused`() {
        val stranger = agent()
        assertThat(tools.specsFor(stranger).map { it.name }).doesNotContain(MailboxTools.LIST, MailboxTools.READ, MailboxTools.ATTACHMENT)
        assertThat(call(stranger, MailboxTools.LIST, emptyMap()).path("error").asString()).contains("You hold no mailbox")

        val reader = agent(mailboxId)
        assertThat(tools.specsFor(reader).map { it.name }).contains(MailboxTools.LIST, MailboxTools.READ, MailboxTools.ATTACHMENT)
        assertThat(builtIns.all().filter { it.governance == BuiltInGovernance.MAIL_CONNECTIONS }.map { it.name })
            .containsExactly(MailboxTools.LIST, MailboxTools.READ, MailboxTools.ATTACHMENT)
        assertThat(MailboxTools.SPECS).allMatch { it.readOnly }

        // Another workspace's mailbox, named by id, is not this agent's to read.
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "elsewhere-${System.nanoTime()}")).id)
        val theirs = requireNotNull(connections.save(imap("Theirs", "app-password").let {
            WorkspaceConnection(workspaceId = elsewhere, name = it.name, type = it.type, url = it.url, smtpPort = it.smtpPort,
                smtpUsername = it.smtpUsername, smtpSecurity = it.smtpSecurity, secret = "app-password")
        }).id)
        assertThat(call(reader, MailboxTools.LIST, mapOf("connection" to theirs)).path("error").asString())
            .contains("is not a mailbox you were granted")
        // And granting it does not reach across workspaces either: the grant is read against the agent's own.
        assertThat(call(agent(theirs), MailboxTools.LIST, emptyMap()).path("error").asString()).contains("You hold no mailbox")
    }

    @Test
    @WithMockUser(username = "bob", roles = ["NOBODY"])
    fun `somebody outside the workspace can neither add nor check one`() {
        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Mine", type: IMAP,
               url: "127.0.0.1", smtpUsername: "alice", secret: "x" }) { id } }""",
        ).execute().errors().satisfy { errors -> assertThat(errors).isNotEmpty() }
        graphQlTester.document("mutation { testWorkspaceConnection(id: $mailboxId) { status } }")
            .execute().errors().satisfy { errors -> assertThat(errors.map { it.errorType.toString() }).containsExactly("NOT_FOUND") }
        assertThat(connections.findAll().count { it.workspaceId == workspaceId }).isEqualTo(1)
    }

    private fun subjects(answer: JsonNode): List<String> = answer.path("messages").values().map { it.path("subject").asString() }.toList()

    private fun uidOf(agent: Agent, subject: String): Long =
        call(agent, MailboxTools.LIST, emptyMap()).path("messages").values().first { it.path("subject").asString() == subject }.path("uid").asLong()

    private fun message(from: String, subject: String, text: String? = null, html: String? = null, attachment: Pair<String, ByteArray>? = null): MimeMessage {
        val message = MimeMessage(Session.getInstance(Properties()))
        message.setFrom(InternetAddress(from))
        message.setRecipients(Message.RecipientType.TO, "alice@example.com")
        message.subject = subject
        if (attachment == null) {
            if (html != null) message.setText(html, "UTF-8", "html") else message.setText(text, "UTF-8")
        } else {
            val parts = MimeMultipart()
            parts.addBodyPart(MimeBodyPart().apply { setText(text, "UTF-8") })
            parts.addBodyPart(MimeBodyPart().apply {
                setContent(attachment.second, "application/pdf")
                fileName = attachment.first
                disposition = jakarta.mail.Part.ATTACHMENT
            })
            message.setContent(parts)
        }
        message.saveChanges()
        return message
    }

    /** Opens the inbox as a person's own client would, read-write, and marks one message read. */
    private fun seen(subject: String) = inbox(Folder.READ_WRITE) { folder ->
        folder.messages.first { it.subject == subject }.setFlag(Flags.Flag.SEEN, true)
    }

    private fun seenOnServer(subject: String): Boolean = inbox(Folder.READ_ONLY) { folder ->
        folder.messages.first { it.subject == subject }.isSet(Flags.Flag.SEEN)
    }

    private fun <T> inbox(mode: Int, use: (Folder) -> T): T {
        val store = Session.getInstance(Properties()).getStore("imap")
        store.connect("127.0.0.1", imapPort, "alice", "app-password")
        try {
            val folder = store.getFolder("INBOX")
            folder.open(mode)
            try {
                return use(folder)
            } finally {
                folder.close(false)
            }
        } finally {
            store.close()
        }
    }

    private companion object {
        /** Bytes that are not text, so the part travels as base64 and nothing about it is a line ending. */
        val PDF = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2d, 0x31, 0x2e, 0x34, 0x0a, 0x25, 0xe2.toByte(), 0xe3.toByte(), 0xcf.toByte(), 0xd3.toByte(), 0x00, 0x01, 0x0a)
    }
}
