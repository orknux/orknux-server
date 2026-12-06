package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.MailFile
import io.mszymanski.orknux.connector.connection.MailDelivery
import io.mszymanski.orknux.connector.connection.MailMessage
import io.mszymanski.orknux.connector.connection.OutgoingMail
import jakarta.mail.internet.AddressException
import jakarta.mail.internet.InternetAddress
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.Base64

/**
 * `orknux.mail.send`, on the server's side of the door.
 *
 * `[connection, { to, cc, bcc, subject, text?, html?, replyTo?, inReplyTo?,
 * references, fromName?, attachments }]` in, `{ messageId, to, cc, bcc,
 * subject }` - or `{ error, permanent }` - out.
 *
 * Everything past reading the arguments is [OutgoingMail]'s, the same path a
 * workflow's mail action takes: the connection has to be an SMTP one of the
 * run's workspace (or lent to it) - [on] is that workspace, and one of another
 * reads as deleted - its password is read where every credential is, its host
 * is vetted and routed by the proxy rules. So a plugin decides what a mail
 * says and who it is for, and nothing about where it leaves from or as whom.
 */
@Component
class MailPluginHost(
    private val mail: OutgoingMail,
    private val mapper: ObjectMapper,
    /** For the upload ceiling, which a mail's files share with every other door a plugin sends bytes through. */
    private val network: NetworkPluginHost,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun send(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) return refusal("mail.send takes a connection and the message to send")
        val connectionId = given.get(0)?.let { held ->
            when {
                held.isNumber -> held.asLong()
                held.isTextual -> held.asString().trim().toLongOrNull()
                else -> null
            }
        } ?: return refusal("no mail connection was given: pass the id of one of the workspace's SMTP connections")
        val asked = given.get(1)?.takeIf { it.isObject } ?: return refusal("the message has to be an object")

        val to = addresses(asked, "to").getOrElse { return refusal(it.message.orEmpty()) }
        val cc = addresses(asked, "cc").getOrElse { return refusal(it.message.orEmpty()) }
        val bcc = addresses(asked, "bcc").getOrElse { return refusal(it.message.orEmpty()) }
        if (to.isEmpty() && cc.isEmpty() && bcc.isEmpty()) {
            return refusal("the mail is addressed to nobody: give at least one address in to, cc or bcc")
        }
        val replyTo = text(asked, "replyTo")?.trim()?.takeIf { it.isNotEmpty() }?.let { said ->
            single(said, "replyTo").getOrElse { return refusal(it.message.orEmpty()) }
        }

        val subject = text(asked, "subject").orEmpty().replace(LINE_BREAKS, " ").trim()
        val body = text(asked, "text").orEmpty()
        val html = text(asked, "html")?.takeIf { it.isNotBlank() }
        if (body.isBlank() && html == null) return refusal("the mail has no body: give text, html or both")

        val attachments = files(asked).getOrElse { return refusal(it.message.orEmpty()) }

        val message = MailMessage(
            to = to,
            subject = subject,
            body = body,
            cc = cc,
            replyTo = replyTo,
            bcc = bcc,
            html = html,
            fromName = text(asked, "fromName")?.replace(LINE_BREAKS, " ")?.trim()?.takeIf { it.isNotEmpty() },
            inReplyTo = text(asked, "inReplyTo")?.trim()?.takeIf { it.isNotEmpty() },
            references = asked.get("references")?.takeIf { it.isArray }?.values()
                ?.filter { it.isTextual }?.flatMap { it.asString().trim().split(WHITESPACE) }
                ?.filter { it.isNotEmpty() }.orEmpty(),
            attachments = attachments,
        )

        return when (val sent = mail.send(connectionId, message, on)) {
            is MailDelivery.Sent -> {
                log.debug("A plugin sent a mail through connection {}", connectionId)
                val answer = mapper.createObjectNode()
                sent.messageId?.let { answer.put("messageId", it) } ?: answer.putNull("messageId")
                answer.putArray("to").also { list -> to.forEach(list::add) }
                answer.putArray("cc").also { list -> cc.forEach(list::add) }
                answer.putArray("bcc").also { list -> bcc.forEach(list::add) }
                answer.put("subject", subject)
                answer.put("attachments", attachments.size)
                mapper.writeValueAsString(answer)
            }
            // Nothing was tried: the connection is gone, of another kind, or not filled in.
            is MailDelivery.NotPossible -> refusal(sent.reason, permanent = true)
            is MailDelivery.Refused -> refusal(sent.reason, permanent = sent.permanent)
        }
    }

    /**
     * Each entry of a list read as the addresses it names - one entry may name
     * several, comma-separated, which Jakarta Mail's parser splits where a
     * comma is not inside a quoted name. Strict, so a typo is refused here by
     * name rather than by a mail server, after the others were sent to.
     */
    private fun addresses(asked: JsonNode, field: String): Result<List<String>> {
        val listed = asked.get(field) ?: return Result.success(emptyList())
        val entries = when {
            listed.isNull -> emptyList()
            listed.isArray -> listed.values().filter { it.isTextual }.map { it.asString() }
            listed.isTextual -> listOf(listed.asString())
            else -> return Result.failure(IllegalArgumentException("$field has to be a list of addresses"))
        }
        val found = mutableListOf<String>()
        for (entry in entries.map { it.trim() }.filter { it.isNotEmpty() }) {
            val parsed = try {
                // Strict still lets a bare name through as a local address, which no mail server will take.
                InternetAddress.parse(entry, true).onEach { if ('@' !in it.address.orEmpty()) throw AddressException(entry) }
            } catch (failure: AddressException) {
                return Result.failure(IllegalArgumentException("${entry.take(80)} in $field is not an email address"))
            }
            parsed.mapTo(found) { it.toUnicodeString() }
        }
        return Result.success(found)
    }

    private fun single(said: String, field: String): Result<String> =
        addresses(mapper.createObjectNode().put(field, said), field).mapCatching { found ->
            found.singleOrNull() ?: throw IllegalArgumentException("$field takes one address")
        }

    /**
     * The files, as bytes. Base64 or text, with a name - the name is what a
     * reader sees, and a file without one arrives as "noname" in most mail
     * programs. All of them together within the plugin upload ceiling.
     */
    private fun files(asked: JsonNode): Result<List<MailFile>> {
        val listed = asked.get("attachments")?.takeIf { it.isArray }?.values().orEmpty()
        val most = network.mostUploadedBytes()
        var total = 0L
        val files = listed.mapIndexed { at, one ->
            val filename = text(one, "filename")?.replace(LINE_BREAKS, " ")?.trim()?.takeIf { it.isNotEmpty() }
                ?: return Result.failure(IllegalArgumentException("attachment ${at + 1} has no filename"))
            val packed = text(one, "base64")
            val bytes = if (packed != null) {
                // Line breaks forgiven, anything else not, as the upload door does.
                runCatching { Base64.getDecoder().decode(packed.filterNot { it.isWhitespace() }) }.getOrNull()
                    ?: return Result.failure(IllegalArgumentException("$filename is not valid base64"))
            } else {
                text(one, "text")?.toByteArray(Charsets.UTF_8)
                    ?: return Result.failure(IllegalArgumentException("$filename has nothing in it: pass base64 or text"))
            }
            total += bytes.size
            if (total > most) {
                return Result.failure(IllegalArgumentException("the files come to more than ${most / (1024L * 1024L)} MB, the most a plugin may send"))
            }
            val type = text(one, "contentType")?.trim()?.takeIf { it.isNotEmpty() && !LINE_BREAKS.containsMatchIn(it) }
                ?: if (packed == null) "text/plain; charset=UTF-8" else "application/octet-stream"
            MailFile(filename, type, bytes)
        }
        return Result.success(files)
    }

    private fun text(node: JsonNode, field: String): String? =
        node.get(field)?.takeIf { it.isTextual }?.asString()

    private fun refusal(why: String, permanent: Boolean? = null): String {
        val answer = mapper.createObjectNode().put("error", why)
        // Whether asking again could go differently: a busy server, not a refused password.
        permanent?.let { answer.put("permanent", it) }
        return mapper.writeValueAsString(answer)
    }

    private companion object {
        val LINE_BREAKS = Regex("[\\r\\n]+")
        val WHITESPACE = Regex("\\s+")
    }
}
