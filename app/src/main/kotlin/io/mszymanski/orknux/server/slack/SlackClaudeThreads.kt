package io.mszymanski.orknux.server.slack

import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.SlackChoice
import io.mszymanski.orknux.connector.connection.SlackListener
import io.mszymanski.orknux.server.claude.ClaudeCodeChats
import io.mszymanski.orknux.server.claude.ClaudeCodeDestination
import io.mszymanski.orknux.server.claude.ClaudeCodeLeft
import io.mszymanski.orknux.server.claude.ClaudeCodePermission
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.node.JsonNodeFactory
import java.time.OffsetDateTime

/*
 * `!claude` in a Slack direct message with the bot: the thread goes to the
 * sender's own Claude Code - My Claude Code - instead of to a workflow, until
 * `!claude off`.
 *
 * It stays inside what My Claude Code is. A direct message from a Slack
 * account linked to an Orknux account is that person's own conversation, so
 * what they write in the thread is left for *their* Claude Code and nobody
 * else's, exactly as a message in their own Orknux chat is; Orknux carries the
 * text and holds no Claude credential. Never in a channel, where others read
 * along and would be talking to somebody's plan, and never for a message from
 * anybody but the person who switched the thread.
 *
 * The thread is the message's own: `!claude` at the top of the conversation
 * starts a thread under itself, and `!claude` written inside a thread switches
 * that thread. Everything is answered in it, and only replies in it go to
 * Claude Code - the rest of the direct message is the agent's as before.
 */

@Entity
@Table(name = "slack_claude_thread")
class SlackClaudeThread(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "connection_id", nullable = false)
    val connectionId: Long = 0,

    /** Which Slack; empty where the message did not say. */
    @Column(name = "slack_team_id", nullable = false, length = 40)
    val slackTeamId: String = "",

    @Column(nullable = false, length = 40)
    val channel: String = "",

    /** The thread's root: where every answer goes. */
    @Column(name = "thread_ts", nullable = false, length = 40)
    val threadTs: String = "",

    /** Who switched it, and the only Slack user whose messages are sent. */
    @Column(name = "slack_user_id", nullable = false, length = 40)
    val slackUserId: String = "",

    /** The Orknux account they are linked to: whose Claude Code it reaches. */
    @Column(name = "user_id", nullable = false, length = 255)
    val userId: String = "",

    @Column(nullable = false)
    val since: OffsetDateTime = OffsetDateTime.now(),
)

interface SlackClaudeThreadRepository : JpaRepository<SlackClaudeThread, Long> {
    fun findByConnectionIdAndChannelAndThreadTs(connectionId: Long, channel: String, threadTs: String): SlackClaudeThread?
}

/** What `!claude` asked for. */
sealed interface SlackClaudeCommand {
    /** Switch the thread on, and send [text] first where something followed the word. */
    data class On(val text: String?) : SlackClaudeCommand

    data object Off : SlackClaudeCommand
}

/**
 * Reading `!claude`: one predicate, for the listener that acts on it and for
 * the trigger listener that must leave the message alone, as
 * [SlackLinkMessages] is for `link`.
 */
object SlackClaudeMessages {
    private val OFF = Regex("""^\s*!claude\s*(=\s*|\s+)off\s*[.!]?\s*$""", RegexOption.IGNORE_CASE)
    private val ON = Regex("""^\s*!claude(?:\s*=\s*on\b)?(?:\s+([\s\S]*?))?\s*$""", RegexOption.IGNORE_CASE)
    private val MENTION = Regex("""^\s*<@[A-Z0-9]+(\|[^>]*)?>\s*""")

    /** [text] as a command, or null; a leading `@bot` is read past, as a channel's mention carries one. */
    fun command(text: String?): SlackClaudeCommand? {
        val said = text.orEmpty().replaceFirst(MENTION, "")
        if (OFF.matches(said)) return SlackClaudeCommand.Off
        val on = ON.matchEntire(said) ?: return null
        return SlackClaudeCommand.On(on.groupValues[1].trim().takeIf { it.isNotEmpty() && !it.equals("on", ignoreCase = true) })
    }

    /** Whether [event] is a Slack message at all - a Teams message says its source. */
    fun fromSlack(event: IncomingEvent): Boolean = event.context["source"] == null

    /** Whether [event]'s text opens with a mention: in a channel it is the mention event that is answered, not the message. */
    fun mentions(event: IncomingEvent): Boolean = MENTION.find(event.text.orEmpty())?.range?.first == 0
}

/**
 * The Slack threads switched to Claude Code: which messages they claim, and
 * how Claude's replies and approvals reach them - a [ClaudeCodeDestination],
 * whose places are `slack-<id>`.
 */
@Service
class SlackClaudeThreads(
    private val threads: SlackClaudeThreadRepository,
    private val outgoing: OutgoingMessages,
) : ClaudeCodeDestination {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Whether [event] is this feature's and no workflow's: `!claude` anywhere
     * in Slack - answered, or refused in a channel - or a message from the
     * person who switched the thread it is in.
     */
    fun claims(event: IncomingEvent): Boolean {
        if (!SlackClaudeMessages.fromSlack(event)) return false
        if (SlackClaudeMessages.command(event.text) != null) return true
        return switchedFor(event) != null
    }

    /** The switched thread [event] was written in by the person who switched it; null otherwise. */
    fun switchedFor(event: IncomingEvent): SlackClaudeThread? {
        if (!SlackLinkMessages.isDirect(event.context)) return null
        val thread = SlackLinkMessages.threadOf(event.context) ?: return null
        val channel = event.context["channel"] ?: return null
        val row = threads.findByConnectionIdAndChannelAndThreadTs(event.connectionId, channel, thread) ?: return null
        return row.takeIf { it.slackUserId == event.context["user"] }
    }

    /** The switched thread [event] was written in, whoever wrote it; null where none is. */
    fun threadOf(event: IncomingEvent): SlackClaudeThread? {
        val thread = event.context["threadTs"] ?: return null
        val channel = event.context["channel"] ?: return null
        return threads.findByConnectionIdAndChannelAndThreadTs(event.connectionId, channel, thread)
    }

    @Transactional
    fun switchOn(connectionId: Long, teamId: String?, channel: String, threadTs: String, slackUserId: String, userId: String): SlackClaudeThread =
        threads.findByConnectionIdAndChannelAndThreadTs(connectionId, channel, threadTs)
            ?: threads.save(SlackClaudeThread(null, connectionId, teamId.orEmpty(), channel, threadTs, slackUserId, userId, OffsetDateTime.now()))

    @Transactional
    fun switchOff(row: SlackClaudeThread) = threads.delete(row)

    fun placeOf(row: SlackClaudeThread): String = PLACE + requireNotNull(row.id)

    fun rowAt(place: String): SlackClaudeThread? =
        place.removePrefix(PLACE).takeIf { place.startsWith(PLACE) }?.toLongOrNull()?.let { threads.findByIdOrNull(it) }

    /** Posts [text] into [row]'s thread, in pieces where it is longer than Slack takes. */
    fun say(row: SlackClaudeThread, text: String): Boolean =
        text.chunked(MESSAGE_LENGTH).all { piece ->
            val sent = runCatching { outgoing.send(row.connectionId, row.channel, piece, row.threadTs) }
                .onFailure { log.warn("Could not post into a Claude Code thread on connection {}", row.connectionId, it) }
                .getOrNull()
            sent is Delivery.Sent
        }

    override fun owns(place: String): Boolean = place.startsWith(PLACE)

    override fun reply(user: String, place: String, text: String): Boolean {
        val row = rowAt(place)?.takeIf { it.userId == user } ?: return false
        if (text.isBlank()) return true
        return say(row, slackText(text))
    }

    override fun permission(user: String, place: String, request: ClaudeCodePermission): Boolean {
        val row = rowAt(place)?.takeIf { it.userId == user } ?: return false
        val summary = "Claude Code wants to use ${request.toolName}: ${request.description}"
        val sent = runCatching {
            outgoing.sendBlocks(row.connectionId, row.channel, summary, permissionBlocks(row, request), row.threadTs)
        }.onFailure { log.warn("Could not post a Claude Code approval on connection {}", row.connectionId, it) }.getOrNull()
        return sent is Delivery.Sent
    }

    companion object {
        const val PLACE = "slack-"
        const val ALLOW_ACTION = SlackListener.CHOICE_PREFIX + "claude-allow"
        const val DENY_ACTION = SlackListener.CHOICE_PREFIX + "claude-deny"

        /** Below Slack's 40,000 characters for a message's text. */
        private const val MESSAGE_LENGTH = 39_000
        private const val PREVIEW_LENGTH = 1_500

        /** The approval, with Allow and Deny for the person whose thread it is; the typed words still answer it. */
        fun permissionBlocks(row: SlackClaudeThread, request: ClaudeCodePermission): String {
            val factory = JsonNodeFactory.instance
            val blocks = factory.arrayNode()
            val said = buildString {
                append("Claude Code wants to use *").append(escape(request.toolName)).append("*: ").append(escape(request.description))
                if (request.inputPreview.isNotBlank()) append("\n```").append(escape(request.inputPreview.take(PREVIEW_LENGTH))).append("```")
            }
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", said)
            val elements = blocks.addObject().put("type", "actions").putArray("elements")
            elements.addObject().put("type", "button").put("action_id", ALLOW_ACTION).put("value", request.requestId).put("style", "primary")
                .putObject("text").put("type", "plain_text").put("text", "Allow")
            elements.addObject().put("type", "button").put("action_id", DENY_ACTION).put("value", request.requestId).put("style", "danger")
                .putObject("text").put("type", "plain_text").put("text", "Deny")
            blocks.addObject().put("type", "context").putArray("elements").addObject().put("type", "mrkdwn").put(
                "text",
                "Only <@${row.slackUserId}> can answer. Or write `yes ${request.requestId}` or `no ${request.requestId}` here.",
            )
            return blocks.toString()
        }

        /** The words a pressed approval is replaced by. */
        fun answeredBlocks(said: String): String {
            val blocks = JsonNodeFactory.instance.arrayNode()
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", escape(said))
            return blocks.toString()
        }

        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        /**
         * Claude's Markdown, as near as Slack's mrkdwn comes: bold, links and
         * headings, which read as noise otherwise. Code blocks pass as they are.
         */
        fun slackText(markdown: String): String {
            val out = StringBuilder()
            var inCode = false
            for (line in markdown.lines()) {
                if (line.trimStart().startsWith("```")) {
                    inCode = !inCode
                    out.append(line.trim().take(3)).append('\n')
                    continue
                }
                if (inCode) {
                    out.append(line).append('\n')
                    continue
                }
                var said = line
                HEADING.matchEntire(said)?.let { said = "*" + it.groupValues[1].trim() + "*" }
                said = said.replace(BOLD) { "*" + it.groupValues[1] + "*" }
                said = said.replace(LINK) { "<" + it.groupValues[2] + "|" + it.groupValues[1] + ">" }
                out.append(said).append('\n')
            }
            return out.toString().trimEnd()
        }

        private val HEADING = Regex("""^\s{0,3}#{1,6}\s+(.+?)\s*#*\s*$""")
        private val BOLD = Regex("""\*\*(.+?)\*\*""")
        private val LINK = Regex("""\[([^\]]+)]\((https?://[^)\s]+)\)""")
    }
}

/**
 * Hears `!claude` and what follows it in a switched thread, and the Allow
 * and Deny buttons of an approval posted there. Only the MESSAGE event: a
 * direct message is raised as a mention and a reply too, and answering each
 * would answer three times - except in a channel, where the `@bot !claude`
 * a person writes arrives as the mention.
 */
@Service
class SlackClaudeListener(
    private val threads: SlackClaudeThreads,
    private val claude: ClaudeCodeChats,
    private val links: SlackLinks,
    private val buttons: SlackLinkButtons,
    private val outgoing: OutgoingMessages,
    private val audit: WorkspaceAuditRecorder,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener
    fun onIncomingEvent(event: IncomingEvent) {
        if (!SlackClaudeMessages.fromSlack(event)) return
        // `link`, `pair` and a code are the link listener's, in a switched thread too.
        if (SlackLinkMessages.claims(event)) return
        val command = SlackClaudeMessages.command(event.text)
        if (!SlackLinkMessages.isDirect(event.context)) {
            if (command == null) return
            val answered = when (event.action) {
                IncomingAction.MESSAGE -> !SlackClaudeMessages.mentions(event)
                IncomingAction.MENTION -> SlackClaudeMessages.mentions(event)
                else -> false
            }
            if (answered) answer(event, IN_CHANNEL)
            return
        }
        if (event.action != IncomingAction.MESSAGE) return
        when (command) {
            is SlackClaudeCommand.On -> on(event, command.text)
            SlackClaudeCommand.Off -> off(event)
            null -> threads.switchedFor(event)?.let { forward(event, it, event.text.orEmpty()) }
        }
    }

    private fun on(event: IncomingEvent, first: String?) {
        val slackUser = event.context["user"] ?: return
        val channel = event.context["channel"] ?: return
        val team = event.context["slackWorkspaceId"]
        val userId = links.userFor(team, slackUser)
        if (userId == null) {
            buttons.offerTo(event, NOT_LINKED)
            return
        }
        if (!claude.availability().available) {
            answer(event, ClaudeCodeChats.UNAVAILABLE)
            return
        }
        // The thread it was written in, or - at the top of the conversation - the thread it starts under itself.
        val threadTs = event.context["threadTs"] ?: event.context["ts"] ?: return
        val existing = threads.threadOf(event)
        if (existing != null && existing.slackUserId != slackUser) {
            answer(event, "This thread goes to somebody else's Claude Code. Start your own with `!claude` in a new message.")
            return
        }
        val row = existing ?: threads.switchOn(event.connectionId, team, channel, threadTs, slackUser, userId).also {
            audit.recordAutomated(null, WorkspaceAuditCategory.INTEGRATION, "Slack thread switched to Claude Code", userId)
        }
        threads.say(row, if (existing != null) ALREADY_ON else SWITCHED_ON)
        if (first != null) forward(event, row, first)
    }

    private fun off(event: IncomingEvent) {
        val row = threads.threadOf(event)
        if (row == null) {
            answer(event, NOT_ON)
            return
        }
        if (row.slackUserId != event.context["user"]) return
        threads.switchOff(row)
        audit.recordAutomated(null, WorkspaceAuditCategory.INTEGRATION, "Slack thread switched back from Claude Code", row.userId)
        threads.say(row, SWITCHED_OFF)
    }

    /** [text] left for the thread's person's Claude Code; anything it comes back with at once is said in the thread. */
    private fun forward(event: IncomingEvent, row: SlackClaudeThread, text: String) {
        if (text.isBlank()) return
        // A link taken away or moved since: the thread is nobody's to send from any more.
        if (links.userFor(row.slackTeamId.ifEmpty { null }, row.slackUserId) != row.userId) {
            threads.switchOff(row)
            audit.recordAutomated(null, WorkspaceAuditCategory.INTEGRATION, "Slack thread switched back from Claude Code: the account is no longer linked", row.userId)
            threads.say(row, "Your Slack account is no longer linked to ${row.userId}, so this thread no longer goes to Claude Code.")
            return
        }
        val meta = mapOf("chat_title" to "Slack direct message", "from" to "slack")
        when (val left = claude.leave(row.userId, threads.placeOf(row), text.trim(), meta)) {
            ClaudeCodeLeft.Sent -> log.debug("A Slack message on connection {} went to {}'s Claude Code", event.connectionId, row.userId)
            is ClaudeCodeLeft.Said -> threads.say(row, SlackClaudeThreads.slackText(left.text))
        }
    }

    /** A press on an approval's Allow or Deny: answered for the thread's person, and only by them. */
    @EventListener
    fun pressed(choice: SlackChoice) {
        val allow = when (choice.actionId) {
            SlackClaudeThreads.ALLOW_ACTION -> true
            SlackClaudeThreads.DENY_ACTION -> false
            else -> return
        }
        val requestId = choice.chosen.firstOrNull() ?: return
        val channel = choice.channel ?: return
        val ts = choice.messageTs
        val (_, place) = claude.approvalAt(requestId) ?: run {
            ts?.let { outgoing.update(choice.connectionId, channel, it, ANSWERED_ALREADY, SlackClaudeThreads.answeredBlocks(ANSWERED_ALREADY)) }
            return
        }
        val row = threads.rowAt(place) ?: return
        if (row.connectionId != choice.connectionId || row.channel != channel) return
        if (row.slackUserId != choice.userId) {
            runCatching { outgoing.send(choice.connectionId, channel, "Only <@${row.slackUserId}> can answer this.", row.threadTs) }
            return
        }
        val said = claude.verdict(row.userId, requestId, allow) ?: ANSWERED_ALREADY
        if (ts != null) outgoing.update(choice.connectionId, channel, ts, said, SlackClaudeThreads.answeredBlocks(said))
        else threads.say(row, said)
    }

    /** Said in the thread of [event]'s message. */
    private fun answer(event: IncomingEvent, text: String) {
        val channel = event.context["channel"] ?: return
        runCatching { outgoing.send(event.connectionId, channel, text, event.context["threadTs"] ?: event.context["ts"], event.workspaceId) }
            .onFailure { log.warn("Could not answer !claude on connection {}", event.connectionId, it) }
    }

    companion object {
        const val SWITCHED_ON = "This thread now goes to your Claude Code. Write !claude off to switch back."
        const val ALREADY_ON = "This thread already goes to your Claude Code. Write !claude off to switch back."
        const val SWITCHED_OFF = "Back to the agent. This thread no longer goes to your Claude Code."
        const val NOT_ON = "This thread does not go to your Claude Code. Write !claude to switch it."
        const val IN_CHANNEL = "Only in a direct message with the bot - your Claude Code is yours alone."
        const val NOT_LINKED = "To send this thread to your Claude Code I need to know who you are in Orknux: " +
            "link your Slack account first, then write !claude again."
        const val ANSWERED_ALREADY = "This approval was already answered, or Claude Code stopped waiting for it."
    }
}
