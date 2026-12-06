package io.mszymanski.orknux.server.plugin

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetupTest
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.MailSecurity
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.PluginCapability
import jakarta.mail.Message
import jakarta.mail.Part
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeMultipart
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * `MAIL_SEND`, end to end: the door, the workspace's SMTP connection, Jakarta
 * Mail, and a real SMTP server in the process (GreenMail) that requires the
 * login - because only a server that received the mail can say what was in it,
 * which headers a blind copy left behind, and which part a file ended up in.
 *
 * Pinned: text and HTML as alternatives with a file beside them, copies and a
 * blind copy that names nobody, the shown name, reply-to and the threading
 * headers; a line break in a threading header not becoming a header; the
 * password refused in words and as permanent; a connection of another
 * workspace read as deleted, and one that is not SMTP refused; addresses,
 * bodies and files refused before anything is sent.
 */
@SpringBootTest
class MailSendDoorTest(
    @Autowired val host: SlackPluginHost,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private val mail = GreenMail(ServerSetupTest.SMTP.dynamicPort())
    private var workspaceId = 0L
    private var smtpId = 0L

    @BeforeEach
    fun start() {
        mail.start()
        mail.setUser("me@gmail.example", "me@gmail.example", "app-password")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mail-send-${System.nanoTime()}")).id)
        smtpId = smtp(workspaceId, "app-password")
    }

    @AfterEach
    fun stop() {
        mail.stop()
    }

    private fun smtp(workspace: Long, password: String, name: String = "Gmail"): Long = requireNotNull(
        connections.save(
            WorkspaceConnection(
                workspaceId = workspace,
                name = name,
                type = ConnectionType.SMTP,
                url = "127.0.0.1",
                smtpPort = mail.smtp.port,
                smtpUsername = "me@gmail.example",
                smtpFrom = "me@gmail.example",
                smtpSecurity = MailSecurity.NONE,
                secret = password,
            ),
        ).id,
    )

    private fun send(message: Map<String, Any?>, connection: Any = smtpId, on: Long = workspaceId): JsonNode =
        mapper.readTree(host.ask(PluginCapability.MAIL_SEND, mapper.writeValueAsString(listOf(connection, message)), on))

    private fun received(): List<MimeMessage> = mail.receivedMessages.toList()

    @Test
    fun `a mail with text, HTML, copies, a blind copy and a file arrives as it was described`() {
        val pdf = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2d, 0x31, 0x2e, 0x34)
        val answer = send(
            mapOf(
                "to" to listOf("\"Doe, Jane\" <jane@example.com>, bob@example.com"),
                "cc" to "carol@example.com",
                "bcc" to listOf("audit@example.com"),
                "subject" to "Quarterly numbers",
                "text" to "The numbers are attached.",
                "html" to "<p>The numbers are <b>attached</b>.</p>",
                "fromName" to "Orknux Agent",
                "replyTo" to "team@example.com",
                "inReplyTo" to "<first@example.com>",
                "references" to listOf("<root@example.com>", "<first@example.com>"),
                "attachments" to listOf(
                    mapOf("filename" to "q3.pdf", "contentType" to "application/pdf", "base64" to Base64.getEncoder().encodeToString(pdf)),
                    mapOf("filename" to "notes.md", "contentType" to "text/markdown", "text" to "# Notes\nAll good."),
                ),
            ),
        )

        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        assertThat(answer.path("messageId").asString()).isNotBlank()
        assertThat(answer.path("to").values().map { it.asString() }).containsExactly("\"Doe, Jane\" <jane@example.com>", "bob@example.com")
        assertThat(answer.path("bcc").values().map { it.asString() }).containsExactly("audit@example.com")
        assertThat(answer.path("attachments").asInt()).isEqualTo(2)

        // One copy for each of the four people it went to, the blind copy among them.
        val copies = received()
        assertThat(copies).hasSize(4)
        val one = copies.first()
        assertThat(one.subject).isEqualTo("Quarterly numbers")
        assertThat(one.from.single().toString()).isEqualTo("Orknux Agent <me@gmail.example>")
        assertThat(one.getRecipients(Message.RecipientType.TO).map { it.toString() })
            .containsExactly("\"Doe, Jane\" <jane@example.com>", "bob@example.com")
        assertThat(one.getRecipients(Message.RecipientType.CC).map { it.toString() }).containsExactly("carol@example.com")
        assertThat(one.getHeader("Bcc")).describedAs("a blind copy is named in no header").isNull()
        assertThat(one.replyTo.single().toString()).isEqualTo("team@example.com")
        assertThat(one.getHeader("In-Reply-To").single()).isEqualTo("<first@example.com>")
        assertThat(one.getHeader("References").single()).isEqualTo("<root@example.com> <first@example.com>")
        assertThat(one.messageID).isEqualTo(answer.path("messageId").asString())

        val parts = leaves(one)
        assertThat(parts.map { it.contentType.substringBefore(';').lowercase() })
            .containsExactly("text/plain", "text/html", "application/pdf", "text/markdown")
        assertThat(parts[0].content.toString().trim()).isEqualTo("The numbers are attached.")
        assertThat(parts[1].content.toString()).contains("<b>attached</b>")
        assertThat(parts[2].fileName).isEqualTo("q3.pdf")
        assertThat(parts[2].disposition).isEqualToIgnoringCase(Part.ATTACHMENT)
        assertThat(parts[2].inputStream.readAllBytes()).isEqualTo(pdf)
        assertThat(parts[3].fileName).isEqualTo("notes.md")
        // A text part travels with CRLF line ends, as every text part in a mail does.
        assertThat(parts[3].inputStream.readAllBytes().toString(Charsets.UTF_8).replace("\r\n", "\n")).isEqualTo("# Notes\nAll good.")
    }

    @Test
    fun `HTML alone is the body, and a plain mail stays one text part`() {
        send(mapOf("to" to "jane@example.com", "subject" to "Only HTML", "html" to "<h1>Hello</h1>"))
        send(mapOf("to" to "jane@example.com", "subject" to "Only text", "text" to "Hello"))

        val (html, text) = received()
        assertThat(leaves(html).map { it.contentType.substringBefore(';').lowercase() }).containsExactly("text/html")
        assertThat(text.contentType.lowercase()).startsWith("text/plain")
        assertThat(text.content.toString()).isEqualTo("Hello")
    }

    @Test
    fun `a line break in a threading header is folded, not made into a header of its own`() {
        val answer = send(
            mapOf(
                "to" to "jane@example.com",
                "subject" to "Re: hello\r\nBcc: spy@example.com",
                "text" to "Hi",
                "inReplyTo" to "<a@example.com>\r\nBcc: spy@example.com",
            ),
        )

        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        assertThat(received()).hasSize(1)
        val one = received().single()
        assertThat(one.getHeader("Bcc")).isNull()
        assertThat(one.getHeader("In-Reply-To").single()).isEqualTo("<a@example.com> Bcc: spy@example.com")
        assertThat(one.subject).isEqualTo("Re: hello Bcc: spy@example.com")
    }

    @Test
    fun `a password the server refuses is said in words, and as not worth retrying`() {
        val wrong = smtp(workspaceId, "a-normal-password", name = "Wrong")

        val answer = send(mapOf("to" to "jane@example.com", "subject" to "Hi", "text" to "Hi"), connection = wrong)

        assertThat(answer.path("error").asString()).isNotBlank()
        assertThat(answer.path("permanent").asBoolean()).isTrue()
        assertThat(received()).isEmpty()
    }

    @Test
    fun `a connection of another workspace reads as deleted, and one that is not a mail server is refused`() {
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "elsewhere-${System.nanoTime()}")).id)
        val theirs = smtp(elsewhere, "app-password", name = "Theirs")
        val web = requireNotNull(
            connections.save(WorkspaceConnection(workspaceId = workspaceId, name = "Web", type = ConnectionType.HTTP, url = "https://example.com")).id,
        )
        val hello = mapOf("to" to "jane@example.com", "subject" to "Hi", "text" to "Hi")

        assertThat(send(hello, connection = theirs).path("error").asString()).isEqualTo("the connection it sends through has been deleted")
        assertThat(send(hello, connection = web).path("error").asString()).isEqualTo("Web is a HTTP connection, not a mail server")
        assertThat(send(hello, connection = "nothing").path("error").asString()).startsWith("no mail connection was given")
        // The handle a connection setting crosses as is taken by its id, as a string.
        assertThat(send(hello, connection = smtpId.toString()).path("error").isMissingNode).isTrue()
        assertThat(received()).hasSize(1)
    }

    @Test
    fun `what cannot be sent is refused before anything is`() {
        fun refused(message: Map<String, Any?>) = send(message).path("error").asString()

        assertThat(refused(mapOf("to" to listOf("jane@example.com", "not an address"), "subject" to "Hi", "text" to "Hi")))
            .isEqualTo("not an address in to is not an email address")
        assertThat(refused(mapOf("to" to "jane", "subject" to "Hi", "text" to "Hi")))
            .isEqualTo("jane in to is not an email address")
        assertThat(refused(mapOf("subject" to "Hi", "text" to "Hi")))
            .startsWith("the mail is addressed to nobody")
        assertThat(refused(mapOf("to" to "jane@example.com", "subject" to "Hi")))
            .startsWith("the mail has no body")
        assertThat(refused(mapOf("to" to "jane@example.com", "subject" to "Hi", "text" to "Hi", "replyTo" to "a@example.com, b@example.com")))
            .isEqualTo("replyTo takes one address")
        assertThat(refused(mapOf("to" to "jane@example.com", "subject" to "Hi", "text" to "Hi", "attachments" to listOf(mapOf("base64" to "AAAA")))))
            .isEqualTo("attachment 1 has no filename")
        assertThat(refused(mapOf("to" to "jane@example.com", "subject" to "Hi", "text" to "Hi", "attachments" to listOf(mapOf("filename" to "a.bin", "base64" to "not base64!")))))
            .isEqualTo("a.bin is not valid base64")
        assertThat(received()).isEmpty()
    }

    /** The parts a reader is shown, in order, with the multipart wrappers taken off. */
    private fun leaves(part: Part): List<Part> {
        val content = part.content
        return if (content is MimeMultipart) (0 until content.count).flatMap { leaves(content.getBodyPart(it)) } else listOf(part)
    }
}
