package io.mszymanski.orknux.server.mail

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.IncomingMail
import io.mszymanski.orknux.connector.connection.MailHeader
import io.mszymanski.orknux.connector.connection.MailSearch
import io.mszymanski.orknux.connector.connection.MailboxRefusedException
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.ConnectionTools
import io.mszymanski.orknux.server.embedded.wholeNumber
import io.mszymanski.orknux.server.llm.LlmSessionStore
import io.mszymanski.orknux.workflow.script.StoredKind
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * `mail_list`, `mail_read` and `mail_attachment`: an agent reading a mailbox
 * it was granted, through an [ConnectionType.IMAP] connection.
 *
 * ### Why the server's own tools and not a plugin's
 *
 * Slack's agent tools are the Slack plugin's, because Slack is a vendor's API
 * and a plugin is released when its author releases it. IMAP is not a
 * vendor: it is the protocol every mailbox answers, the reading half of the
 * SMTP the server already speaks itself, and Jakarta Mail - already here for
 * sending - is the whole of the client. A plugin could not hold it anyway:
 * `orknux` is a door that hands JSON across, and a guest that may open no
 * socket cannot speak IMAP; the core half would have been all of it. So it is
 * a built-in, like web search, because reading one's own mail is a thing the
 * product does rather than an integration somebody installs.
 *
 * ### How they are granted
 *
 * By the connection, the way the box tools come with a box label: an agent
 * granted an IMAP connection on its Connections list is offered these three,
 * and one granted none is offered none of them - a tool for a mailbox nobody
 * gave it is a model told it can read mail it cannot. They are rows on its
 * Tools list all the same, read-only, saying where they are switched
 * ([io.mszymanski.orknux.server.chat.BuiltInGovernance.MAIL_CONNECTIONS]).
 * Which mailbox a call reads is held to the same grant: a `connection`
 * argument naming one the agent was not granted is refused in words.
 *
 * ### Read only
 *
 * Nothing here marks, moves, flags, deletes or sends: [IncomingMail] opens every
 * folder read-only and fetches with `BODY.PEEK`, so a message read here is
 * still unread in the person's own mail client. Opening a link is left to the
 * tools that already reach the web, and the answer names those the agent holds.
 */
@Service
class MailboxTools(
    private val grants: ConnectionTools,
    private val inbox: IncomingMail,
    private val store: LlmSessionStore,
    private val mapper: ObjectMapper,
) {

    /** The IMAP connections this agent was granted, still there and still its own or lent to it. */
    fun held(agent: Agent): List<WorkspaceConnectionView> = grants.granted(agent).filter { it.type == ConnectionType.IMAP }

    /** Whether it is offered the mail tools at all: only while it holds a mailbox. */
    fun offered(agent: Agent): Boolean = agent.connections.isNotEmpty() && held(agent).isNotEmpty()

    fun handles(name: String): Boolean = name in NAMES

    fun specs(): List<ToolSpec> = SPECS

    /**
     * One call. [holds] says which tools the agent can call by name, so the
     * answer about opening a link names only tools it has (#665).
     */
    fun run(agent: Agent, name: String, arguments: String, sessionId: Long?, holds: (String) -> Boolean = { false }): String {
        val asked = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
            ?: return refusal("That is not valid JSON.")
        val mailbox = when (val chosen = chosen(agent, asked)) {
            is Chosen.Refused -> return refusal(chosen.why)
            is Chosen.One -> chosen.connection
        }
        val folder = text(asked, FOLDER)
        return try {
            when (name) {
                LIST -> listed(agent, mailbox, asked, folder)
                READ -> read(agent, mailbox, asked, folder, holds)
                ATTACHMENT -> attachment(agent, mailbox, asked, folder, sessionId)
                else -> refusal("There is no tool called $name")
            }
        } catch (refused: MailboxRefusedException) {
            refusal(refused.message.orEmpty())
        }
    }

    private fun listed(agent: Agent, mailbox: WorkspaceConnectionView, asked: JsonNode, folder: String?): String {
        val limit = asked.path(LIMIT).let(::wholeNumber)?.coerceIn(1, MOST) ?: SOME
        val since = text(asked, SINCE)?.let { said ->
            dateOf(said) ?: return refusal("$SINCE is not a date: give it as 2026-12-01 or 2026-12-01T09:00:00Z.")
        }
        val listing = inbox.list(
            requireNotNull(mailbox.id),
            MailSearch(
                limit = limit,
                since = since,
                unreadOnly = flag(asked, UNREAD),
                from = text(asked, FROM),
                subject = text(asked, SUBJECT),
                text = text(asked, TEXT),
                folder = folder,
            ),
            agent.workspaceId,
        )
        return mapper.writeValueAsString(
            linkedMapOf(
                "connection" to mailbox.name,
                "folder" to listing.folder,
                "total" to listing.total,
                "unread" to listing.unread,
                "matched" to listing.matched,
                "messages" to listing.messages.map { row ->
                    linkedMapOf(
                        "uid" to row.header.uid,
                        "from" to row.header.from,
                        "subject" to row.header.subject,
                        "date" to row.header.date?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        "unread" to row.header.unread,
                        "snippet" to MailText.snippet(row.preview.text, row.preview.html, SNIPPET),
                    )
                },
            ).apply {
                if (listing.matched > listing.messages.size) {
                    put("note", "These are the newest ${listing.messages.size} of ${listing.matched}; narrow the search or give since to see others.")
                }
            },
        )
    }

    private fun read(agent: Agent, mailbox: WorkspaceConnectionView, asked: JsonNode, folder: String?, holds: (String) -> Boolean): String {
        val uid = uidOf(asked) ?: return refusal("Give the $UID of the message, as mail_list answers it.")
        val content = inbox.read(requireNotNull(mailbox.id), uid, folder, agent.workspaceId)
        val readable = MailText.readable(content.body.text, content.body.html)
        val cut = readable.text.length > MOST_TEXT
        return mapper.writeValueAsString(
            linkedMapOf<String, Any?>("connection" to mailbox.name, "folder" to content.folder).apply {
                putAll(header(content.header))
                // What an answer names to be threaded under this one - In-Reply-To and References - where the message has them.
                content.replyTo?.let { put("replyTo", it) }
                content.messageId?.let { put("messageId", it) }
                if (content.references.isNotEmpty()) put("references", content.references)
                put("text", if (cut) readable.text.take(MOST_TEXT) else readable.text)
                if (cut) put("truncated", "The text stops at $MOST_TEXT of ${readable.text.length} characters.")
                put("links", readable.links.map { linkedMapOf("n" to it.n, "text" to it.text, "url" to it.url) })
                put(
                    "attachments",
                    content.attachments.map { linkedMapOf("index" to it.index, "name" to it.name, "contentType" to it.contentType, "size" to it.size) },
                )
                put("note", note(readable.links.isNotEmpty(), content.attachments.isNotEmpty(), holds))
            },
        )
    }

    private fun attachment(agent: Agent, mailbox: WorkspaceConnectionView, asked: JsonNode, folder: String?, sessionId: Long?): String {
        val session = sessionId ?: return refusal("There is no conversation here to keep a file in.")
        val uid = uidOf(asked) ?: return refusal("Give the $UID of the message, as mail_list answers it.")
        val index = asked.path(INDEX).let(::wholeNumber) ?: return refusal("Give the $INDEX of the attachment, as mail_read lists it.")
        val found = inbox.attachment(requireNotNull(mailbox.id), uid, index, folder, store.mostBinaryBytes(), agent.workspaceId)
        val key = "mail.$uid.$index"
        val refused = store.put(
            session,
            key,
            mapper.writeValueAsString(Base64.getEncoder().encodeToString(found.bytes)),
            StoredKind(found.contentType, true),
        )
        if (refused != null) return refusal("The attachment could not be kept: $refused")
        return mapper.writeValueAsString(
            linkedMapOf(
                "contentKey" to key,
                "name" to found.name,
                "contentType" to found.contentType,
                "bytes" to found.bytes.size,
                "note" to "Kept under contentKey $key. Any tool that reads or uploads a file takes the key; the bytes stay out of the conversation.",
            ),
        )
    }

    /** What to do next, naming only the tools it can call. */
    private fun note(links: Boolean, attachments: Boolean, holds: (String) -> Boolean): String = buildList {
        if (links) {
            val openers = OPENERS.filter { holds(it) }
            add(
                "Links are as written in the mail, unresolved - many are trackers that redirect. " +
                    if (openers.isEmpty()) {
                        "You hold no tool that opens a page; say which link to open and let the person open it."
                    } else {
                        "To open one, use ${openers.joinToString(" or ")}."
                    },
            )
        }
        if (attachments) add("mail_attachment keeps an attachment in this conversation by its index and answers a key.")
        add("Reading here leaves the message unread in the mailbox.")
    }.joinToString(" ")

    private fun header(header: MailHeader): Map<String, Any?> = linkedMapOf(
        "uid" to header.uid,
        "from" to header.from,
        "to" to header.to,
        "cc" to header.cc.takeIf { it.isNotEmpty() },
        "subject" to header.subject,
        "date" to header.date?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        "unread" to header.unread,
    )

    private sealed interface Chosen {
        data class One(val connection: WorkspaceConnectionView) : Chosen
        data class Refused(val why: String) : Chosen
    }

    /**
     * The mailbox a call reads: the one named - by id or by name, of those
     * granted - or the only one held. Never one the agent was not granted,
     * whatever it names: the grant is the permission, and an id is a number
     * anybody can type.
     */
    private fun chosen(agent: Agent, asked: JsonNode): Chosen {
        val held = held(agent)
        if (held.isEmpty()) {
            return Chosen.Refused("You hold no mailbox. An IMAP connection is granted to an agent under its Connections setting.")
        }
        val named = asked.path(CONNECTION).let { if (it.isNumber) it.asLong().toString() else it.takeIf { n -> n.isTextual }?.stringValue()?.trim() }
            ?.ifEmpty { null }
        if (named == null) {
            return held.singleOrNull()?.let { Chosen.One(it) }
                ?: Chosen.Refused("You hold ${held.size} mailboxes - ${held.joinToString { "${it.name} (${it.id})" }}; say which as $CONNECTION.")
        }
        val match = held.firstOrNull { it.id.toString() == named }
            ?: held.firstOrNull { it.name.equals(named, ignoreCase = true) }
        return match?.let { Chosen.One(it) }
            ?: Chosen.Refused("$named is not a mailbox you were granted; you hold ${held.joinToString { "${it.name} (${it.id})" }}.")
    }

    private fun uidOf(asked: JsonNode): Long? {
        val node = asked.path(UID)
        return when {
            node.isIntegralNumber -> node.asLong()
            node.isTextual -> node.stringValue().trim().toLongOrNull()
            else -> null
        }?.takeIf { it > 0 }
    }

    private fun text(asked: JsonNode, name: String): String? =
        asked.path(name).takeIf { it.isTextual }?.stringValue()?.trim()?.ifEmpty { null }

    private fun flag(asked: JsonNode, name: String): Boolean = asked.path(name).let {
        it.isBoolean && it.booleanValue() || it.isTextual && it.stringValue().trim().equals("true", ignoreCase = true)
    }

    private fun dateOf(said: String): OffsetDateTime? =
        runCatching { OffsetDateTime.parse(said) }.getOrNull()
            ?: runCatching { LocalDate.parse(said).atStartOfDay().atOffset(ZoneOffset.UTC) }.getOrNull()

    private fun refusal(said: String): String = mapper.writeValueAsString(mapOf("error" to said))

    companion object {
        const val LIST = "mail_list"
        const val READ = "mail_read"
        const val ATTACHMENT = "mail_attachment"

        const val CONNECTION = "connection"
        const val FOLDER = "folder"
        const val LIMIT = "limit"
        const val SINCE = "since"
        const val UNREAD = "unreadOnly"
        const val FROM = "from"
        const val SUBJECT = "subject"
        const val TEXT = "text"
        const val UID = "uid"
        const val INDEX = "index"

        const val SOME = 20
        const val MOST = 50

        /** A listing's line of each message: enough to judge it by. */
        const val SNIPPET = 200

        /** How much of one message's text a read answers - a long newsletter is not read whole into a turn. */
        const val MOST_TEXT = 20_000

        /** The tools that open a page, in the order a note offers them. */
        val OPENERS = listOf("http_get", "browser_open", "orkbox_exec")

        private val CONNECTION_PARAM = ToolParameterSpec(
            CONNECTION,
            "Which mailbox: the id or name of an IMAP connection you were granted. Leave it out when you hold one.",
        )
        private val FOLDER_PARAM = ToolParameterSpec(
            FOLDER,
            "Another folder than the connection's own, as the server spells it: \"Archive\", \"[Gmail]/All Mail\".",
        )
        private val UID_PARAM = ToolParameterSpec(UID, "The message's uid, as mail_list answers it.", required = true, schema = mapOf("type" to "integer"))

        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                name = LIST,
                readOnly = true,
                summary = "Lists the newest messages in a mailbox you were granted.",
                description = "Lists the newest messages in a mailbox you were granted, newest first: uid, from, " +
                    "subject, date, whether it is unread, and a line of its text. Narrow it with since, unreadOnly, and " +
                    "words in from, subject or text, which the mail server searches. Read one with mail_read and its uid. " +
                    "Reading never marks anything read.",
                parameters = listOf(
                    CONNECTION_PARAM,
                    ToolParameterSpec(LIMIT, "How many, newest first; $SOME by default, $MOST at most.", schema = mapOf("type" to "integer")),
                    ToolParameterSpec(SINCE, "Only messages received after this, ISO-8601: 2026-12-01 or 2026-12-01T09:00:00Z."),
                    ToolParameterSpec(UNREAD, "true for unread messages only.", schema = mapOf("type" to "boolean")),
                    ToolParameterSpec(FROM, "Words in the sender's name or address."),
                    ToolParameterSpec(SUBJECT, "Words in the subject."),
                    ToolParameterSpec(TEXT, "Words anywhere in the message's text."),
                    FOLDER_PARAM,
                ),
            ),
            ToolSpec(
                name = READ,
                readOnly = true,
                summary = "Reads one message as text, with its links and attachments listed.",
                description = "Reads one message from a mailbox you were granted, as text - an HTML mail made readable - " +
                    "with its links numbered [n] in the text and listed with their addresses exactly as written in the " +
                    "mail, unresolved, and its attachments listed by index. This tool opens no link: open one with a " +
                    "tool you hold that fetches a page. Reading leaves the message unread. Its messageId and references " +
                    "are what a reply names to be threaded under it, where you hold a tool that sends mail.",
                parameters = listOf(UID_PARAM, CONNECTION_PARAM, FOLDER_PARAM),
            ),
            ToolSpec(
                name = ATTACHMENT,
                readOnly = true,
                summary = "Keeps one of a message's attachments in this conversation, by key.",
                description = "Keeps one attachment of a message in this conversation's store and answers its contentKey, " +
                    "which any tool that reads or uploads a file takes - the bytes never pass through you. Give the " +
                    "message's uid and the attachment's index from mail_read.",
                parameters = listOf(
                    UID_PARAM,
                    ToolParameterSpec(INDEX, "The attachment's index, as mail_read lists it.", required = true, schema = mapOf("type" to "integer")),
                    CONNECTION_PARAM,
                    FOLDER_PARAM,
                ),
            ),
        )

        val NAMES: Set<String> = SPECS.map { it.name }.toSet()
    }
}
