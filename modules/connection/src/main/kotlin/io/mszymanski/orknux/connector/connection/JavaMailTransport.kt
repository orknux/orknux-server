package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.mailAddress
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import jakarta.mail.internet.MimeMessage
import org.springframework.core.io.ByteArrayResource
import org.springframework.mail.MailAuthenticationException
import org.springframework.mail.MailParseException
import org.springframework.mail.MailSendException
import org.springframework.mail.javamail.JavaMailSenderImpl
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Component
import java.util.Properties

/**
 * Sending mail with Spring's JavaMailSender, one server at a time.
 *
 * A sender is built per send rather than injected, because the SMTP details
 * belong to a workspace's connection: there is no one mail server this
 * deployment sends through, and Boot's auto-configured sender would be exactly
 * that. No `spring.mail.*` property is set for the same reason, so the starter
 * is here for jakarta.mail and [MimeMessageHelper] and configures nothing of its
 * own. Building a session costs nothing measurable next to opening the socket.
 *
 * The alternative was talking SMTP over a plain socket, which is a protocol
 * nobody should implement twice - MIME encoding, folded headers, dot-stuffing,
 * STARTTLS - to save one dependency the framework already manages the version of.
 */
@Component
class JavaMailTransport(
    private val properties: ConnectionProperties,
    /**
     * Mail is routed by the same rules everything else is.
     *
     * It could not be, once: the networking page said in its own footer that
     * the rules "do not apply to mail", which was true and was the wrong thing
     * to be true. A workspace that can only reach the outside through a proxy
     * could configure a mail server it was never able to send through, and the
     * failure was a connection timeout with nothing pointing at the cause.
     *
     * Jakarta Mail cannot be handed a [java.net.http.HttpClient], so this is
     * the second of the two places that take the decision rather than the
     * client - the Slack SDK being the first. The rules are still compiled once
     * and in one place; what differs is only how the answer is delivered.
     */
    private val proxies: ProxyRouter,
) : MailTransport {

    override fun deliver(server: SmtpServer, message: MailMessage): MailDelivery {
        val sender = senderFor(server)
        val mime: MimeMessage = sender.createMimeMessage()

        return try {
            // Multipart only when there is a second part to carry: a wrapper
            // around a single text part is a structure with nothing in the
            // other half, and the action's mail has always been that one part.
            val parts = message.html != null || message.attachments.isNotEmpty()
            val helper = if (parts) {
                MimeMessageHelper(mime, MimeMessageHelper.MULTIPART_MODE_MIXED, Charsets.UTF_8.name())
            } else {
                MimeMessageHelper(mime, false, Charsets.UTF_8.name())
            }
            val shown = message.fromName?.trim()?.takeIf { it.isNotEmpty() }
            if (shown != null) helper.setFrom(server.from, shown) else helper.setFrom(server.from)
            if (message.to.isNotEmpty()) helper.setTo(message.to.toTypedArray())
            if (message.cc.isNotEmpty()) helper.setCc(message.cc.toTypedArray())
            if (message.bcc.isNotEmpty()) helper.setBcc(message.bcc.toTypedArray())
            message.replyTo?.let(helper::setReplyTo)
            helper.setSubject(message.subject)
            when {
                message.html == null -> helper.setText(message.body, false)
                // Both: the text is the alternative a program that reads no HTML shows.
                message.body.isNotBlank() -> helper.setText(message.body, message.html)
                else -> helper.setText(message.html, true)
            }
            message.attachments.forEach { file ->
                helper.addAttachment(file.filename, ByteArrayResource(file.bytes), file.contentType)
            }
            // Set as written, so a line break in one would start a header of the
            // caller's choosing - a Bcc nobody was shown. Folded to a space.
            fun oneLine(value: String) = value.replace(Regex("[\\r\\n]+"), " ").trim()
            message.inReplyTo?.let(::oneLine)?.takeIf { it.isNotEmpty() }?.let { mime.setHeader("In-Reply-To", it) }
            message.references.map(::oneLine).filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
                ?.let { mime.setHeader("References", it.joinToString(" ")) }

            sender.send(mime)
            // Set by the session as the message is sent, and the only handle a
            // mail server's own log can be searched by afterwards.
            MailDelivery.Sent(message.to, runCatching { mime.messageID }.getOrNull())
        } catch (failure: Exception) {
            MailDelivery.Refused(reasonFor(failure), permanent = permanent(failure))
        }
    }

    override fun check(server: SmtpServer): CheckResult = try {
        // Connects, negotiates and authenticates, then closes without sending -
        // which is the whole question the check button asks, and the only way to
        // ask it that does not put a mail in somebody's inbox.
        senderFor(server).testConnection()
        CheckResult(CheckOutcome.CONNECTED, "Connected to ${server.host}:${server.port}")
    } catch (failure: Exception) {
        CheckResult(CheckOutcome.FAILED, reasonFor(failure).replaceFirstChar(Char::uppercase))
    }

    private fun senderFor(server: SmtpServer): JavaMailSenderImpl = JavaMailSenderImpl().apply {
        host = server.host
        port = server.port
        server.username?.let { username = it }
        server.password?.let { password = it }
        defaultEncoding = Charsets.UTF_8.name()
        javaMailProperties = sessionProperties(server)
    }

    private fun sessionProperties(server: SmtpServer): Properties = Properties().apply {
        this["mail.transport.protocol"] = "smtp"
        // Only offer credentials when there are credentials: a relay that
        // authenticates nobody rejects the AUTH command rather than ignoring it.
        this["mail.smtp.auth"] = (server.username != null).toString()

        when (server.security) {
            /*
             * Required, not merely enabled. Enabled alone means "upgrade if the
             * server offers it", so a server that has stopped offering TLS - or
             * something answering in its place - would quietly receive the
             * password in the clear on a connection somebody configured as
             * encrypted.
             */
            MailSecurity.STARTTLS -> {
                this["mail.smtp.starttls.enable"] = "true"
                this["mail.smtp.starttls.required"] = "true"
            }

            MailSecurity.TLS -> this["mail.smtp.ssl.enable"] = "true"
            MailSecurity.NONE -> this["mail.smtp.starttls.enable"] = "false"
        }

        // All three, because they fail differently: a server that never answers
        // the connect, one that stops answering mid-conversation, and one that
        // stops reading while the body is being written. Without them a run holds
        // its step until whatever is carrying it gives up instead.
        val timeout = (properties.mailTimeoutSeconds * 1000).toString()
        this["mail.smtp.connectiontimeout"] = timeout
        this["mail.smtp.timeout"] = timeout
        this["mail.smtp.writetimeout"] = timeout

        /*
         * A web proxy rather than a SOCKS one, when a rule names it.
         *
         * These are Jakarta Mail's own property names and it opens the tunnel
         * itself: a CONNECT to the mail server's host and port, then the SMTP
         * conversation inside it, which is the same shape a websocket through a
         * proxy takes. Note that not every proxy will CONNECT to port 587, and
         * one that refuses says so on the connect rather than in a greeting -
         * whoever writes a rule for mail should expect to have it allowed at
         * the proxy as well.
         *
         * Nothing is set when no rule matches, which leaves the session exactly
         * as it was before there were rules at all.
         */
        proxies.resolve(mailAddress(server.host, server.port))?.let { proxy ->
            this["mail.smtp.proxy.host"] = proxy.host
            this["mail.smtp.proxy.port"] = proxy.port.toString()
            proxy.username?.let { this["mail.smtp.proxy.user"] = it }
            proxy.password?.let { this["mail.smtp.proxy.password"] = it }
        }
    }

    /**
     * Whether asking again could give a different answer.
     *
     * Decided on what was thrown rather than on the SMTP reply code: the code is
     * only reachable through the mail implementation's own exception classes,
     * which the starter is free to change underneath this, and the two answers
     * worth separating both have an exception of their own. A password the server
     * refused and an address it will not accept are settled; everything else -
     * connection refused, a timeout, a relay having a bad afternoon - is the kind
     * of thing a retry exists for.
     */
    private fun permanent(failure: Throwable): Boolean = when (failure) {
        is MailAuthenticationException, is AuthenticationFailedException -> true
        // The message could not be built from what the action said, so no server
        // will take it until the action is edited. An address that is not an
        // address is the common one, and it is worth being final about: a node
        // wired to the wrong field would otherwise be retried for it.
        is MailParseException, is AddressException, is IllegalArgumentException -> true
        is SendFailedException -> failure.invalidAddresses?.isNotEmpty() == true
        is MailSendException -> failure.failedMessages.values.any { permanent(it) } ||
            failure.cause?.let(::permanent) == true

        else -> false
    }

    /** What went wrong, in the words the mail server or the library used. */
    private fun reasonFor(failure: Throwable): String {
        val cause = when (failure) {
            // Spring's own message is a count of failed messages; the exception
            // underneath is the one carrying the server's reply.
            is MailSendException -> failure.failedMessages.values.firstOrNull() ?: failure.cause ?: failure
            else -> failure
        }
        return cause.message?.trim()?.ifEmpty { null } ?: "the mail server refused the message"
    }
}
