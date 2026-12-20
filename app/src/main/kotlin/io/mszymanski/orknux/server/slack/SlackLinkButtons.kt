package io.mszymanski.orknux.server.slack

import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.SlackListener
import io.mszymanski.orknux.connector.connection.SlackUser
import io.mszymanski.orknux.connector.connection.SlackUsers
import io.mszymanski.orknux.server.security.WebProperties
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import tools.jackson.databind.node.JsonNodeFactory

/**
 * The Link button: a message the bot posts into a Slack direct message, whose
 * button opens Orknux at a one-time link made for the Slack user it was
 * posted to. They sign in if they have to, confirm whom it links, and that is
 * all - nothing to copy, nothing to paste.
 *
 * Posted by the server and never written by an agent: the token is in the
 * button's address and nowhere else. Handed to an agent it would be in the
 * session, and whoever reads the session could link that Slack user to their
 * own account and read their direct messages from then on.
 *
 * Posted on three occasions: asked for (`link` sent to the bot), unasked once
 * on a person's first direct message to a bot while nobody has linked them,
 * and when a tool that needs to know who they are - the browser - could not.
 */
@Service
class SlackLinkButtons(
    private val links: SlackLinks,
    private val users: SlackUsers,
    private val outgoing: OutgoingMessages,
    private val web: WebProperties,
    private val greetings: SlackLinkGreetingRepository,
    private val pairings: io.mszymanski.orknux.server.client.ClientPairings,
    private val installs: io.mszymanski.orknux.server.device.ClientInstalls,
    private val tuning: io.mszymanski.orknux.server.tuning.Tuning,
) {
    /** When pairing buttons last went to a Slack user, so a tool refused three times in a turn posts them once. */
    private val pairedLately = java.util.concurrent.ConcurrentHashMap<String, java.time.Instant>()
    private val log = LoggerFactory.getLogger(javaClass)

    /** Answers `link` in a direct message, or offers the button unasked: [lead] is the message's first line. */
    fun offerTo(event: IncomingEvent, lead: String, unlessRecent: Boolean = false): Boolean {
        val slackUser = event.context["user"] ?: return false
        val channel = event.context["channel"] ?: return false
        // Having asked counts as having been offered it: no greeting after.
        greetings.save(SlackLinkGreeting(event.context["slackWorkspaceId"].orEmpty(), slackUser, event.connectionId))
        return post(
            event.connectionId, event.workspaceId, channel, event.context["slackWorkspaceId"], slackUser, lead, unlessRecent,
            threadTs = SlackLinkMessages.threadOf(event.context),
        )
    }

    /** Whether whoever sent [event] is linked to nobody here. */
    fun unlinked(event: IncomingEvent): Boolean =
        event.context["user"]?.let { links.userFor(event.context["slackWorkspaceId"], it) == null } ?: false

    /**
     * Offers the button unasked, once per Slack user, to somebody who
     * writes to the bot directly and is linked to nobody here. Not again after
     * that: anybody who wants it then says `link`, and the agent is told so.
     */
    fun greet(event: IncomingEvent) {
        val slackUser = event.context["user"] ?: return
        val team = event.context["slackWorkspaceId"].orEmpty()
        if (links.userFor(team, slackUser) != null) return
        // Once per person, not per connection: a Slack app's events are shared out between every
        // connection holding its token, so keyed by connection the greeting came again on each one.
        if (greetings.existsBySlackTeamIdAndSlackUserId(team, slackUser)) return
        offerTo(event, GREETING)
    }

    /**
     * Posts the button to [slackUser] in [channel]. Not twice within
     * [RECENT_SECONDS] when [unlessRecent]: a tool refused three times in a
     * turn would otherwise post three buttons. Whether one was posted.
     */
    fun post(
        connectionId: Long,
        workspaceId: Long?,
        channel: String,
        teamId: String?,
        slackUser: String,
        lead: String,
        unlessRecent: Boolean = false,
        threadTs: String? = null,
    ): Boolean {
        if (unlessRecent && links.offeredLately(slackUser, RECENT_SECONDS)) return false
        val named = runCatching { users.info(connectionId, slackUser, workspaceId) as? SlackUser.Found }.getOrNull()
            ?.let { it.displayName?.takeIf(String::isNotBlank) ?: it.realName ?: it.name }
        val token = links.offer(teamId, slackUser, named, connectionId, workspaceId, channel)
        val address = web.baseUrl.trimEnd('/').ifEmpty { "http://localhost:5173" } + "/link/slack/accept#" + token
        val sent = runCatching { outgoing.sendBlocks(connectionId, channel, "$lead Link your account: $address", blocks(lead, address), threadTs, workspaceId) }
            .onFailure { log.warn("Could not post a Link button on connection {}", connectionId, it) }
            .getOrNull()
        if (sent !is Delivery.Sent) {
            log.info("A Link button on connection {} was not posted: {}", connectionId, sent)
            links.withdraw(token)
        }
        return sent is Delivery.Sent
    }

    /**
     * Pair pressed on the Home tab: the pairing buttons for that client, made now for
     * whoever the Slack account is linked to, posted into their direct message with
     * the bot - a user id as the channel is that conversation. Linked to nobody, the
     * Link button goes there instead; the Home tab shows only linked people Pair.
     */
    @org.springframework.context.event.EventListener
    fun homePair(choice: io.mszymanski.orknux.connector.connection.SlackChoice) {
        val kind = when (choice.actionId) {
            SlackHome.PAIR_CHROME -> io.mszymanski.orknux.server.device.DeviceKind.BROWSER
            SlackHome.PAIR_DESKTOP -> io.mszymanski.orknux.server.device.DeviceKind.DESKTOP
            else -> return
        }
        val slackUser = choice.userId ?: return
        val userId = links.userFor(null, slackUser)
        if (userId == null) {
            post(choice.connectionId, choice.workspaceId, slackUser, null, slackUser, NEEDED)
            return
        }
        postPairing(choice.connectionId, choice.workspaceId, slackUser, slackUser, userId, kind = kind)
    }

    /**
     * Answers `pair` in a direct message: the Chrome pairing buttons for whoever
     * the Slack account is linked to, or - linked to nobody - the Link button
     * first, since a pairing link is made for an Orknux account.
     */
    fun pairingTo(event: IncomingEvent) {
        val slackUser = event.context["user"] ?: return
        val channel = event.context["channel"] ?: return
        val userId = links.userFor(event.context["slackWorkspaceId"], slackUser)
        if (userId == null) {
            offerTo(event, "To pair your Chrome I need to know who you are in Orknux: link your Slack account first, then send `pair` again.")
            return
        }
        postPairing(event.connectionId, event.workspaceId, channel, slackUser, userId, threadTs = SlackLinkMessages.threadOf(event.context))
    }

    /**
     * Posts [userId]'s Chrome pairing buttons to [slackUser] in [channel]:
     * Install the extension, and Pair my Chrome - a pairing link made for them
     * now, which opens the page that hands it over to copy into the extension.
     * Posted by the server, as the Link button is: a pairing link opens
     * Orknux's client doors as its person, so it is never written into a
     * session. Not twice within [RECENT_SECONDS] when [unlessRecent]; whether
     * buttons are standing in the conversation now.
     */
    fun postPairing(
        connectionId: Long,
        workspaceId: Long?,
        channel: String,
        slackUser: String,
        userId: String,
        threadTs: String? = null,
        unlessRecent: Boolean = false,
        kind: io.mszymanski.orknux.server.device.DeviceKind = io.mszymanski.orknux.server.device.DeviceKind.BROWSER,
    ): Boolean {
        val words = PairingWords.of(kind)
        val last = pairedLately["$slackUser ${kind.path}"]
        if (unlessRecent && last != null && last.isAfter(java.time.Instant.now().minusSeconds(RECENT_SECONDS))) return true
        val pairing = runCatching { pairings.startUnsigned(userId) }
            .onFailure { log.warn("Could not make a pairing link for a Slack user on connection {}", connectionId, it) }
            .getOrNull() ?: return false
        val base = web.baseUrl.trimEnd('/').ifEmpty { "http://localhost:5173" }
        val minutes = tuning[io.mszymanski.orknux.server.tuning.Tunable.CLIENT_PAIRING_CODE_MINUTES].toLong()
        val sent = runCatching {
            outgoing.sendBlocks(
                connectionId, channel, "Connect ${words.yours} to Orknux: install ${words.client}, then pair it.",
                pairingBlocks(
                    if (kind == io.mszymanski.orknux.server.device.DeviceKind.BROWSER) installs.chrome() else kind.installUrl,
                    "$base/pair/${pairing.code}", minutes, words,
                ),
                threadTs, workspaceId,
            )
        }.onFailure { log.warn("Could not post pairing buttons on connection {}", connectionId, it) }.getOrNull()
        if (sent !is Delivery.Sent) {
            log.info("Pairing buttons on connection {} were not posted: {}", connectionId, sent)
            return false
        }
        pairedLately["$slackUser ${kind.path}"] = java.time.Instant.now()
        return true
    }

    companion object {
        const val PAIR_ACTION = SlackListener.CHOICE_PREFIX + "pair-open"
        const val INSTALL_ACTION = SlackListener.CHOICE_PREFIX + "install-open"

        /** Install, then pair: two buttons, and the steps between them said once. */
        fun pairingBlocks(
            install: String,
            pairing: String,
            minutes: Long,
            words: PairingWords = PairingWords.of(io.mszymanski.orknux.server.device.DeviceKind.BROWSER),
        ): String {
            val factory = JsonNodeFactory.instance
            val blocks = factory.arrayNode()
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn")
                .put("text", "Connect ${words.yours} to Orknux, and I can use it when you ask me here.")
            val elements = blocks.addObject().put("type", "actions").putArray("elements")
            elements.addObject().put("type", "button").put("action_id", INSTALL_ACTION).put("url", install)
                .putObject("text").put("type", "plain_text").put("text", words.installLabel)
            elements.addObject().put("type", "button").put("action_id", PAIR_ACTION).put("url", pairing).put("style", "primary")
                .putObject("text").put("type", "plain_text").put("text", words.pairLabel)
            blocks.addObject().put("type", "context").putArray("elements").addObject().put("type", "mrkdwn").put(
                "text",
                "Installed already? Skip the first. *${words.pairLabel}* opens a page with your pairing link: copy it, " +
                    "${words.where}. It is yours alone, works once and runs out in $minutes minutes - ${words.again}. Never forward it.",
            )
            return blocks.toString()
        }

        const val ASKED = "Link your Slack account to your Orknux account here."
        const val GREETING = "Link your Slack account to your Orknux account, and I can use your private memories, " +
            "your own MCP servers, your browser and your computer when you write to me here."
        const val NEEDED = "To do that I need to know who you are in Orknux: link your Slack account to your Orknux account."

        /** How long a posted button stands for the next one a tool would post. */
        const val RECENT_SECONDS = 120L

        /** What every press on a Link button is answered with by Slack's socket: an action id that is ours, so it is acknowledged. */
        const val ACTION = SlackListener.CHOICE_PREFIX + "link-open"

        /** The message: [lead], the button, and what the link does and does not do. */
        fun blocks(lead: String, address: String): String {
            val factory = JsonNodeFactory.instance
            val blocks = factory.arrayNode()
            blocks.addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", lead)
            val button = blocks.addObject().put("type", "actions").putArray("elements").addObject()
                .put("type", "button").put("action_id", ACTION).put("url", address).put("style", "primary")
            button.putObject("text").put("type", "plain_text").put("text", "Link my account")
            blocks.addObject().put("type", "context").putArray("elements").addObject().put("type", "mrkdwn").put(
                "text",
                "Opens Orknux, where you sign in and confirm. The link is for you alone, works once, and runs out in " +
                    "${SlackLinks.OFFER_MINUTES} minutes - send `link` for a new one. Never forward it.",
            )
            return blocks.toString()
        }
    }
}

/**
 * What the pairing buttons say for one kind of device: the Chrome
 * extension, or Orknux for Windows. One message shape, so the two
 * cannot drift apart.
 */
data class PairingWords(
    val yours: String,
    val client: String,
    val installLabel: String,
    val pairLabel: String,
    val where: String,
    val again: String,
) {
    companion object {
        fun of(kind: io.mszymanski.orknux.server.device.DeviceKind): PairingWords = when (kind) {
            io.mszymanski.orknux.server.device.DeviceKind.DESKTOP -> PairingWords(
                "your computer", "Orknux for Windows", "Install Orknux for Windows", "Pair my computer",
                "open Orknux for Windows, paste it into Server and press Connect",
                "ask me again for a new one",
            )
            else -> PairingWords(
                "your Chrome", "the extension", "Install the extension", "Pair my Chrome",
                "open the Orknux extension's side panel in Chrome, paste it into Server and press Connect",
                "send `pair` for a new one",
            )
        }
    }
}

