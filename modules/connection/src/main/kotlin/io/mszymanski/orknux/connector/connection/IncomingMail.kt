package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.Store
import jakarta.mail.UIDFolder
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimeUtility
import jakarta.mail.search.AndTerm
import jakarta.mail.search.BodyTerm
import jakarta.mail.search.ComparisonTerm
import jakarta.mail.search.FlagTerm
import jakarta.mail.search.FromStringTerm
import jakarta.mail.search.ReceivedDateTerm
import jakarta.mail.search.SearchTerm
import jakarta.mail.search.SubjectTerm
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Date
import java.util.Properties

/** The folder every mail server has, and the one an IMAP connection reads unless it names another. */
const val INBOX = "INBOX"

/**
 * The port a mail server listening this way is nearly always on, for the kind
 * of connection asking: [defaultPort] for sending, and 993 or 143 for reading.
 */
fun MailSecurity.defaultPortFor(type: ConnectionType): Int =
    if (type == ConnectionType.IMAP) {
        when (this) {
            MailSecurity.TLS -> 993
            MailSecurity.STARTTLS, MailSecurity.NONE -> 143
        }
    } else {
        defaultPort
    }

/**
 * Where a proxy rule looks for an IMAP server: `imap://host:port`, whatever the
 * security, for the reason [io.mszymanski.orknux.connector.proxy.mailAddress]
 * spells sending `smtp://` - a rule written `^imap://` matches all reading and
 * nothing else, and one naming the host matches it either way.
 */
fun imapAddress(host: String, port: Int): String = "imap://$host:$port"

/** Everything needed to read one mailbox, resolved from a connection. */
data class ImapServer(
    val host: String,
    val port: Int,
    val username: String,
    val password: String?,
    val security: MailSecurity,
    /** The folder to read unless a call names another. */
    val folder: String,
)

/** What to list: the newest [limit], narrowed by whichever of the rest are given. */
data class MailSearch(
    val limit: Int,
    val since: OffsetDateTime? = null,
    val unreadOnly: Boolean = false,
    /** Words in the sender's name or address. */
    val from: String? = null,
    val subject: String? = null,
    /** Words anywhere in the body. */
    val text: String? = null,
    /** Another folder than the connection's own. */
    val folder: String? = null,
)

/** A message's envelope, as a list or a read shows it. */
data class MailHeader(
    /** The server's id for it in its folder, stable while it stays there. */
    val uid: Long,
    val from: String?,
    val to: List<String>,
    val cc: List<String>,
    val subject: String?,
    val date: OffsetDateTime?,
    /** Not `\Seen` - read nowhere yet, by anybody. */
    val unread: Boolean,
)

/**
 * A message's text as it arrived: its plain part and its HTML part, either
 * or both. Turning HTML into something a model reads is the caller's, which
 * has the library for it; this module only opens the mailbox.
 */
data class MailBody(val text: String?, val html: String?)

/** One row of a listing: the envelope and the start of what it says. */
data class MailSummary(val header: MailHeader, val preview: MailBody)

data class MailListing(
    val folder: String,
    /** How many the folder holds, and how many of those are unread. */
    val total: Int,
    val unread: Int,
    /** How many matched what was asked, of which [messages] are the newest. */
    val matched: Int,
    val messages: List<MailSummary>,
)

/** A file a message carries, by its place among the message's attachments. */
data class MailAttachmentInfo(val index: Int, val name: String?, val contentType: String, val size: Int?)

data class MailContent(
    val folder: String,
    val header: MailHeader,
    val body: MailBody,
    val attachments: List<MailAttachmentInfo>,
    /** What an answer names in In-Reply-To, and adds to [references], to be threaded under this one. */
    val messageId: String? = null,
    /** The thread before this message, oldest first. */
    val references: List<String> = emptyList(),
    /** Where the sender asked answers to go, when that is not the address it came from. */
    val replyTo: String? = null,
)

data class MailAttachment(val name: String?, val contentType: String, val bytes: ByteArray)

/**
 * Something the mailbox could not answer, in words a person or a model can act
 * on: a wrong password, a folder that is not there, a message that has gone.
 */
class MailboxRefusedException(message: String) : RuntimeException(message)

/**
 * Reading a mailbox over IMAP, for a connection of [ConnectionType.IMAP].
 *
 * Here rather than in the app for the reason [OutgoingMail] is: this is where
 * the password is, so the app asks for messages through a connection id and is
 * handed messages, never the credential.
 *
 * **Read only, and it says so twice.** Every folder is opened
 * [Folder.READ_ONLY] - IMAP's `EXAMINE`, in which a server may not set
 * `\Seen` - and the session sets `mail.imap.peek`, so every body is fetched
 * with `BODY.PEEK[]`. Either alone would do; both, because a message read here
 * turning up read in somebody's own mail client is the one side effect a
 * person would never forgive a reading tool for, and the two guards fail in
 * different ways. Nothing here moves, flags, deletes or appends.
 *
 * Jakarta Mail (Eclipse Angus) speaks the protocol - the same library that
 * sends - so nothing about IMAP's literals, MIME or charsets is written here.
 * A web proxy carries it as it carries SMTP: a rule matching
 * [imapAddress] gives Angus the proxy to `CONNECT` through, and the host is
 * vetted by [ConnectionProbe.vetHost] like every other address a connection
 * holds.
 */
@Component
class IncomingMail(
    private val reach: ConnectionReach,
    private val connections: WorkspaceConnectionRepository,
    private val probe: ConnectionProbe,
    private val credentials: ConnectionCredentials,
    private val proxies: ProxyRouter,
    private val properties: ConnectionProperties,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Logs in, opens the folder and counts it, for the Test button and the sweep. */
    fun check(connection: WorkspaceConnection): CheckResult {
        val server = credentials.imapServer(connection)
            ?: return CheckResult(CheckOutcome.FAILED, "No mail server, user name and password are configured")
        return try {
            opened(server, null) { folder ->
                val count = folder.messageCount
                val unread = folder.unreadMessageCount
                CheckResult(
                    CheckOutcome.CONNECTED,
                    "Signed in to ${server.host}: ${folder.fullName} holds $count " +
                        (if (count == 1) "message" else "messages") + ", $unread unread",
                )
            }
        } catch (refused: MailboxRefusedException) {
            CheckResult(CheckOutcome.FAILED, refused.message.orEmpty())
        }
    }

    /** The newest messages matching [search], newest first. */
    fun list(connectionId: Long, search: MailSearch, on: Long?): MailListing {
        val server = serverOf(connectionId, on)
        return opened(server, search.folder) { folder ->
            val total = folder.messageCount
            val unread = folder.unreadMessageCount
            val term = termOf(search)
            val found: Array<Message> = when {
                term != null -> folder.search(term)
                total == 0 -> emptyArray()
                else -> folder.getMessages(maxOf(1, total - search.limit + 1), total)
            }
            // IMAP's SINCE is a day, not a moment; the rest of the moment is kept here.
            val since = search.since?.let { Date.from(it.toInstant()) }
            val matching = if (since == null) found.toList() else found.filter { (dateOf(it) ?: Date(0)) >= since }
            val newest = matching.takeLast(search.limit).reversed()
            folder.fetch(newest.toTypedArray(), FetchProfile().apply {
                add(FetchProfile.Item.ENVELOPE)
                add(FetchProfile.Item.FLAGS)
                add(UIDFolder.FetchProfileItem.UID)
            })
            MailListing(
                folder = folder.fullName,
                total = total,
                unread = unread,
                matched = matching.size,
                messages = newest.map { MailSummary(headerOf(folder, it), previewOf(it)) },
            )
        }
    }

    /** One message, its text and the list of what it carries. */
    fun read(connectionId: Long, uid: Long, folderName: String?, on: Long?): MailContent {
        val server = serverOf(connectionId, on)
        return opened(server, folderName) { folder ->
            val message = messageOf(folder, uid)
            val walked = Walked()
            walk(message, walked)
            MailContent(
                folder = folder.fullName,
                header = headerOf(folder, message),
                body = MailBody(walked.text?.toString(), walked.html?.toString()),
                attachments = walked.attachments.mapIndexed { index, part ->
                    MailAttachmentInfo(index + 1, nameOf(part), typeOf(part), part.size.takeIf { it >= 0 })
                },
                messageId = runCatching { (message as? MimeMessage)?.messageID }.getOrNull()?.trim()?.ifEmpty { null },
                references = runCatching { message.getHeader("References") }.getOrNull().orEmpty()
                    .flatMap { it.trim().split(Regex("\\s+")) }.filter { it.isNotEmpty() },
                replyTo = runCatching { message.replyTo?.firstOrNull() }.getOrNull()
                    ?.let(::said)?.takeIf { it != message.from?.firstOrNull()?.let(::said) },
            )
        }
    }

    /**
     * The bytes of one attachment, by the index [read] gave it. Refused past
     * [most] bytes rather than read whole, so a mailbox cannot fill memory
     * with somebody's video.
     */
    fun attachment(connectionId: Long, uid: Long, index: Int, folderName: String?, most: Long, on: Long?): MailAttachment {
        val server = serverOf(connectionId, on)
        return opened(server, folderName) { folder ->
            val message = messageOf(folder, uid)
            val walked = Walked()
            walk(message, walked)
            val part = walked.attachments.getOrNull(index - 1)
                ?: throw MailboxRefusedException(
                    if (walked.attachments.isEmpty()) {
                        "Message $uid carries no attachments."
                    } else {
                        "Message $uid has attachments 1 to ${walked.attachments.size}, not $index."
                    },
                )
            val out = ByteArrayOutputStream()
            part.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > most) {
                        throw MailboxRefusedException("Attachment $index is larger than the ${most / 1024} KB a session may keep.")
                    }
                }
            }
            MailAttachment(nameOf(part), typeOf(part), out.toByteArray())
        }
    }

    private fun serverOf(connectionId: Long, on: Long?): ImapServer {
        val connection = connections.findByIdOrNull(connectionId)?.takeIf { reach.allows(on, it) }
            ?: throw MailboxRefusedException("There is no connection $connectionId.")
        if (connection.type != ConnectionType.IMAP) {
            throw MailboxRefusedException("${connection.name} is a ${connection.type} connection, not a mailbox to read.")
        }
        return credentials.imapServer(connection)
            ?: throw MailboxRefusedException("${connection.name} has no mail server, user name and password configured.")
    }

    /**
     * The folder opened read-only, handed to [use], and everything closed
     * after - a session per call, because a call is a model's single question
     * and a socket held between them would be one held for nobody.
     */
    private fun <T> opened(server: ImapServer, folderName: String?, use: (Folder) -> T): T {
        val viaProxy = proxies.resolve(imapAddress(server.host, server.port))
        probe.vetHost(server.host, viaProxy = viaProxy != null)?.let { throw MailboxRefusedException(it) }
        val password = server.password
            ?: throw MailboxRefusedException("The password cannot be read: enter it again, or check the workspace secret it reads.")

        val protocol = if (server.security == MailSecurity.TLS) "imaps" else "imap"
        val session = Session.getInstance(sessionProperties(server, protocol, viaProxy))
        val store: Store = session.getStore(protocol)
        try {
            store.connect(server.host, server.port, server.username, password)
        } catch (refused: AuthenticationFailedException) {
            throw MailboxRefusedException(
                "The mail server refused the user name or password" +
                    (refused.message?.trim()?.takeIf { it.isNotEmpty() }?.let { ": $it" } ?: "") +
                    ". For Gmail, Outlook.com and most providers this is an app password, not the account's own.",
            )
        } catch (failure: Exception) {
            throw MailboxRefusedException(reasonFor(failure, server))
        }
        try {
            val name = folderName?.trim()?.ifEmpty { null } ?: server.folder
            val folder = store.getFolder(name)
            if (!folder.exists()) throw MailboxRefusedException("There is no folder called $name in this mailbox.")
            folder.open(Folder.READ_ONLY)
            try {
                return use(folder)
            } finally {
                runCatching { folder.close(false) }
            }
        } catch (refused: MailboxRefusedException) {
            throw refused
        } catch (failure: Exception) {
            log.warn("Could not read mailbox {} on {}", server.username, server.host, failure)
            throw MailboxRefusedException(reasonFor(failure, server))
        } finally {
            runCatching { store.close() }
        }
    }

    private fun sessionProperties(server: ImapServer, protocol: String, proxy: io.mszymanski.orknux.connector.proxy.ProxyChoice?): Properties =
        Properties().apply {
            val p = "mail.$protocol"
            // BODY.PEEK[], so reading a body never sets \Seen - the second guard; see the class.
            this["$p.peek"] = "true"
            val timeout = (properties.mailTimeoutSeconds * 1000).toString()
            this["$p.connectiontimeout"] = timeout
            this["$p.timeout"] = timeout
            this["$p.writetimeout"] = timeout
            when (server.security) {
                // Required, as for sending: a server that stopped offering TLS must not be handed the password in the clear.
                MailSecurity.STARTTLS -> {
                    this["$p.starttls.enable"] = "true"
                    this["$p.starttls.required"] = "true"
                }

                MailSecurity.TLS -> this["$p.ssl.checkserveridentity"] = "true"
                MailSecurity.NONE -> this["$p.starttls.enable"] = "false"
            }
            proxy?.let {
                this["$p.proxy.host"] = it.host
                this["$p.proxy.port"] = it.port.toString()
                it.username?.let { user -> this["$p.proxy.user"] = user }
                it.password?.let { secret -> this["$p.proxy.password"] = secret }
            }
        }

    private fun termOf(search: MailSearch): SearchTerm? {
        val terms = buildList<SearchTerm> {
            search.since?.let { add(ReceivedDateTerm(ComparisonTerm.GE, Date.from(it.toInstant()))) }
            if (search.unreadOnly) add(FlagTerm(Flags(Flags.Flag.SEEN), false))
            search.from?.trim()?.ifEmpty { null }?.let { add(FromStringTerm(it)) }
            search.subject?.trim()?.ifEmpty { null }?.let { add(SubjectTerm(it)) }
            search.text?.trim()?.ifEmpty { null }?.let { add(BodyTerm(it)) }
        }
        return when (terms.size) {
            0 -> null
            1 -> terms.single()
            else -> AndTerm(terms.toTypedArray())
        }
    }

    private fun messageOf(folder: Folder, uid: Long): Message =
        (folder as UIDFolder).getMessageByUID(uid)
            ?: throw MailboxRefusedException("There is no message $uid in ${folder.fullName}; list the folder again for the ids it holds now.")

    private fun headerOf(folder: Folder, message: Message): MailHeader = MailHeader(
        uid = (folder as UIDFolder).getUID(message),
        from = message.from?.firstOrNull()?.let(::said),
        to = message.getRecipients(Message.RecipientType.TO).orEmpty().map(::said),
        cc = message.getRecipients(Message.RecipientType.CC).orEmpty().map(::said),
        subject = runCatching { message.subject }.getOrNull(),
        date = dateOf(message)?.toInstant()?.atOffset(ZoneOffset.UTC),
        unread = !message.isSet(Flags.Flag.SEEN),
    )

    private fun said(address: jakarta.mail.Address): String =
        (address as? InternetAddress)?.toUnicodeString() ?: address.toString()

    private fun dateOf(message: Message): Date? = runCatching { message.receivedDate }.getOrNull() ?: runCatching { message.sentDate }.getOrNull()

    /** The start of a message's text, without walking past what a preview needs. */
    private fun previewOf(message: Message): MailBody = runCatching {
        val walked = Walked()
        walk(message, walked)
        MailBody(walked.text?.toString()?.take(PREVIEW_CHARS), walked.html?.toString()?.take(PREVIEW_CHARS * 8))
    }.getOrElse { MailBody(null, null) }

    /** What a walk through a message's parts found. */
    private class Walked {
        var text: StringBuilder? = null
        var html: StringBuilder? = null
        val attachments = mutableListOf<Part>()
    }

    /**
     * Every part, in order: the text parts that are the message, and the rest
     * as attachments. A part with a file name or an attachment disposition is
     * an attachment whatever its type, because a `.txt` somebody attached is
     * not the message; a forwarded message is one too.
     */
    private fun walk(part: Part, into: Walked) {
        val attached = Part.ATTACHMENT.equals(runCatching { part.disposition }.getOrNull(), ignoreCase = true) ||
            runCatching { part.fileName }.getOrNull() != null
        when {
            part.isMimeType("multipart/*") && !attached -> {
                val multipart = part.content as Multipart
                for (i in 0 until multipart.count) walk(multipart.getBodyPart(i), into)
            }

            attached || part.isMimeType("message/rfc822") -> into.attachments += part
            part.isMimeType("text/plain") -> (into.text ?: StringBuilder().also { into.text = it }).appendPart(textOf(part))
            part.isMimeType("text/html") -> (into.html ?: StringBuilder().also { into.html = it }).appendPart(textOf(part))
            // An inline picture, a calendar invitation: not the text, so something to fetch.
            else -> into.attachments += part
        }
    }

    private fun StringBuilder.appendPart(more: String) {
        if (isNotEmpty()) append("\n\n")
        append(more)
    }

    /** A text part as a string, in its own charset, or as UTF-8 where it names one this JVM does not know. */
    private fun textOf(part: Part): String = runCatching { part.content as String }.getOrElse {
        part.inputStream.use { String(it.readAllBytes(), Charsets.UTF_8) }
    }

    private fun nameOf(part: Part): String? =
        runCatching { part.fileName?.let { MimeUtility.decodeText(it) } }.getOrNull()

    private fun typeOf(part: Part): String =
        runCatching { part.contentType.substringBefore(';').trim().lowercase() }.getOrNull()?.ifEmpty { null } ?: "application/octet-stream"

    /** What went wrong opening the mailbox, in words; a certificate gets the sentence a probe gives it. */
    private fun reasonFor(failure: Exception, server: ImapServer): String {
        val chain = generateSequence(failure as Throwable?) { it.cause }.toList()
        if (chain.any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException }) {
            return "${server.host} presented a certificate this installation does not trust, or does not speak TLS on " +
                "port ${server.port} - check the port and the security setting."
        }
        val said = chain.firstNotNullOfOrNull { it.message?.trim()?.ifEmpty { null } }
        return "${server.host}:${server.port} could not be read" + (said?.let { ": $it" } ?: "")
    }

    private companion object {
        /** How much of a message's text a listing carries before the caller trims it to a line. */
        const val PREVIEW_CHARS = 2000
    }
}
