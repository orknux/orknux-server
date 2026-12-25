package io.mszymanski.orknux.server.slack

import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.OutgoingMessages
import io.mszymanski.orknux.connector.connection.SlackHomeOpened
import io.mszymanski.orknux.connector.connection.SlackUser
import io.mszymanski.orknux.connector.connection.SlackUsers
import io.mszymanski.orknux.server.device.ClientInstalls
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.security.WebProperties
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

/**
 * The app's Home tab in Slack: whether the person looking at it is linked to
 * an Orknux account, and - where not - the same Link my account button a
 * direct message offers. Published each time they open it, so it is never
 * older than the last look.
 *
 * The button carries the one thing in the view that is not public: a
 * one-time link token made for this Slack user, as the direct message's
 * button does. Nothing else of Orknux is shown - not whom else they could
 * be, not what is in their account.
 */
@Service
class SlackHome(
    private val links: SlackLinks,
    private val users: SlackUsers,
    private val outgoing: OutgoingMessages,
    private val web: WebProperties,
    private val devices: DeviceLinks,
    private val installs: ClientInstalls,
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository,
    private val personalMcp: io.mszymanski.orknux.server.personal.PersonalMcpServers,
    private val personalMcpRows: io.mszymanski.orknux.server.personal.PersonalMcpServerRepository,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Linked or unlinked - from the page a Home button opened, by `link CODE`,
     * or from Preferences - and the person's Home tab is drawn again at once,
     * after the change is committed, so the tab they left open says so
     * without being reopened. Slack lets an app publish a Home view at any
     * time; on its own thread, so the page that linked is not kept waiting.
     */
    /**
     * One of the person's clients connected - their Chrome, their computer,
     * their Claude Code - and every Slack account linked to them has its Home
     * tab drawn again, so "Your clients" says so without the tab being
     * reopened.
     */
    @EventListener
    fun onDeviceConnected(connected: io.mszymanski.orknux.server.device.DeviceConnected) {
        links.linksOf(connected.user).forEach { link ->
            onLinkChanged(SlackLinkChanged(link.slackTeamId, link.slackUserId, link.connectionId))
        }
    }

    /** One of them went - said goodbye, or stopped asking: drawn again the same way. */
    @EventListener
    fun onDeviceDisconnected(gone: io.mszymanski.orknux.server.device.DeviceDisconnected) {
        links.linksOf(gone.user).forEach { link ->
            onLinkChanged(SlackLinkChanged(link.slackTeamId, link.slackUserId, link.connectionId))
        }
    }

    @org.springframework.transaction.event.TransactionalEventListener(fallbackExecution = true)
    fun onLinkChanged(changed: SlackLinkChanged) {
        val connectionId = changed.connectionId ?: return
        val workspaceId = connections.findByIdOrNull(connectionId)?.workspaceId ?: return
        Thread.ofVirtual().name("slack-home-redraw").start {
            runCatching {
                onHomeOpened(SlackHomeOpened(connectionId, workspaceId, changed.slackUserId, changed.slackTeamId.ifEmpty { null }, HOME))
            }.onFailure { log.warn("Could not redraw the Slack Home tab of {} after its link changed", changed.slackUserId, it) }
        }
    }

    /**
     * The newest drawing asked for, per person and connection, while one is on
     * its way. A publish that is being tried again looks here first, so the "not
     * linked" view of a moment ago is not put over the one that says linked.
     */
    private val drawing = java.util.concurrent.ConcurrentHashMap<Pair<Long, String>, Any>()

    /**
     * Draws the Home tab. Slack shows its own loading state until something is
     * published, however long that takes, so nothing slow stands in front of the
     * publish and there is always one: where the view cannot be drawn, or Slack
     * will not take it, a plain one that says so.
     */
    @EventListener
    fun onHomeOpened(opened: SlackHomeOpened) {
        log.info("Slack {} tab opened by {} on connection {}", opened.tab, opened.userId, opened.connectionId)
        // The Messages tab is the direct message itself; only Home is ours to draw.
        if (opened.tab != HOME) return
        val started = System.nanoTime()
        val key = opened.connectionId to opened.userId
        val mine = Any()
        drawing[key] = mine
        try {
            val drawn = runCatching { draw(opened) }
                .onFailure { log.warn("Could not draw the Slack Home tab on connection {}", opened.connectionId, it) }
                .getOrNull()
            val wanted = { drawing[key] === mine }
            var sent: Delivery? = drawn?.let { publish(opened, it.view, wanted) }
            if (sent is Delivery.Sent) {
                // Said each time, so "Home keeps loading" can be told apart: an event that never came here, or one Slack refused.
                log.info(
                    "Published the Slack Home tab for {} on connection {} ({}) in {} ms",
                    opened.userId, opened.connectionId, if (drawn?.token == null) "linked" else "not linked",
                    (System.nanoTime() - started) / 1_000_000,
                )
                drawn?.token?.let { nameOffer(it, opened) }
                return
            }
            log.warn("The Slack Home tab on connection {} was not published: {}", opened.connectionId, sent)
            // A link nobody was shown is not left standing.
            drawn?.token?.let { links.withdraw(it) }
            // Not drawn at all, or Slack would not have this view: something it will take, rather than its loading state for ever.
            if (drawn == null || (sent as? Delivery.Refused)?.reason?.startsWith("invalid_") == true) {
                sent = publish(opened, unavailableView(server()), wanted)
                log.info("The Slack Home tab on connection {} says it could not be loaded: {}", opened.connectionId, sent)
            }
        } finally {
            drawing.remove(key, mine)
        }
    }

    /** A Home view, and the one-time link's token where it carries one. */
    private data class Drawn(val view: String, val token: String?)

    private fun server(): String = web.baseUrl.trimEnd('/').ifEmpty { "http://localhost:5173" }

    private fun draw(opened: SlackHomeOpened): Drawn {
        val server = server()
        val linked = links.linkFor(opened.slackWorkspaceId, opened.userId)
        if (linked == null) {
            val token = links.offer(opened.slackWorkspaceId, opened.userId, null, opened.connectionId, opened.workspaceId, null)
            return Drawn(unlinkedView("$server/link/slack/accept#$token"), token)
        }
        return Drawn(
            linkedView(
                linked.userId, server,
                linked.linkedAt.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.ENGLISH)),
                clientsOf(linked.userId),
                // The workspace's whole list rather than one agent guessed from a past conversation: nothing to get wrong.
                agents = AgentLink("$server/workspace/${opened.workspaceId}/agents", null),
                privateMcp = privateMcpOf(linked.userId),
                privateMcpPage = "$server/workspace/${opened.workspaceId}/integrations#private-mcp-servers",
            ),
            null,
        )
    }

    private fun publish(opened: SlackHomeOpened, view: String, wanted: () -> Boolean): Delivery? =
        runCatching { outgoing.publishHome(opened.connectionId, opened.userId, view, opened.workspaceId, wanted) }
            .onFailure { log.warn("Could not publish the Slack Home tab on connection {}", opened.connectionId, it) }
            .getOrNull()

    /**
     * Whom the offer is for, asked of Slack once the tab is drawn: the page the
     * button opens says it, the tab does not, and the lookup used to be what an
     * unlinked person's tab waited on.
     */
    private fun nameOffer(token: String, opened: SlackHomeOpened) {
        runCatching {
            val found = users.info(opened.connectionId, opened.userId, opened.workspaceId) as? SlackUser.Found ?: return
            links.nameOffer(token, found.displayName?.takeIf(String::isNotBlank) ?: found.realName ?: found.name)
        }.onFailure { log.warn("Could not name a Slack link offer on connection {}: {}", opened.connectionId, it.message) }
    }

    /** What [user] has connected now, read when the tab is opened: the tab is drawn then and not again until the next look. */
    /** Where an agent's settings open, and its name where it is known. */
    data class AgentLink(val url: String, val name: String?)

    /** The person's own MCP servers, each with whether their agents use it now; not checked for reach, which takes a call each. */
    private fun privateMcpOf(user: String): List<PrivateMcp> = personalMcpRows.findByUserIdOrderByNameAsc(user).map { server ->
        PrivateMcp(
            server.name,
            when {
                personalMcp.usable(server) -> null
                !server.enabled -> "switched off"
                else -> "not used: only approved servers are allowed now"
            },
        )
    }

    /** One of the person's own MCP servers: its name, and why it is not used, or null when it is. */
    data class PrivateMcp(val name: String, val notUsed: String?)

    private fun clientsOf(user: String): Clients = Clients(
        browser = devices.presence(user, DeviceKind.BROWSER) != null,
        browserInstall = installs.chrome(),
        desktop = devices.computers(user, DeviceKind.DESKTOP).firstOrNull()?.let { it.system ?: it.name },
        desktopInstall = DeviceKind.DESKTOP.installUrl,
        claudeCode = devices.presence(user, DeviceKind.CLAUDE) != null,
    )

    /** One person's clients as the Home tab says them; [desktop] is the connected computer's system, or null. */
    data class Clients(
        val browser: Boolean,
        val browserInstall: String,
        val desktop: String?,
        val desktopInstall: String,
        val claudeCode: Boolean,
    )

    companion object {
        const val HOME = "home"

        /** How many private MCP servers are listed: Slack takes a hundred blocks and refuses the whole view past that. */
        const val MOST_MCP = 30
        /** Pair on the Home tab: the Chrome extension's, and the desktop app's. */
        const val PAIR_CHROME = io.mszymanski.orknux.connector.connection.SlackListener.CHOICE_PREFIX + "home-pair-chrome"
        const val PAIR_DESKTOP = io.mszymanski.orknux.connector.connection.SlackListener.CHOICE_PREFIX + "home-pair-desktop"

        private fun view(fill: (ArrayNode) -> Unit): String {
            val factory = JsonNodeFactory.instance
            val root = factory.objectNode().put("type", "home")
            fill(root.putArray("blocks"))
            return root.toString()
        }

        private fun ArrayNode.header(text: String) {
            addObject().put("type", "header").putObject("text").put("type", "plain_text").put("text", text)
        }

        private fun ArrayNode.section(markdown: String) {
            addObject().put("type", "section").putObject("text").put("type", "mrkdwn").put("text", markdown)
        }

        /** A line, and under it a button - beside the words it belongs to, not at the far edge of a wide window. */
        private fun ArrayNode.sectionThenButton(markdown: String, label: String, url: String, actionId: String) {
            section(markdown)
            val button = addObject().put("type", "actions").putArray("elements").addObject()
                .put("type", "button").put("action_id", actionId).put("url", url)
            button.putObject("text").put("type", "plain_text").put("text", label)
        }

        /**
         * A line, and under it Install and Pair - both links. Pair opens Orknux's own
         * Connected clients page, where the person, signed in, makes the pairing code:
         * pressed on this tab, an action that posted the code into the direct message
         * left them looking at a Home tab where nothing seemed to happen. No pairing
         * link is put in this view, which stays up for as long as Slack keeps it.
         */
        private fun ArrayNode.sectionThenInstallAndPair(markdown: String, installUrl: String, installAction: String, pairAction: String, pairUrl: String) {
            section(markdown)
            val elements = addObject().put("type", "actions").putArray("elements")
            elements.addObject().put("type", "button").put("action_id", installAction).put("url", installUrl)
                .putObject("text").put("type", "plain_text").put("text", "Install")
            elements.addObject().put("type", "button").put("action_id", pairAction).put("url", pairUrl).put("style", "primary")
                .putObject("text").put("type", "plain_text").put("text", "Pair")
        }

        /** A line with a button at its end - a link drawn as Slack draws a button, never an action Orknux answers. */
        private fun ArrayNode.sectionWithButton(markdown: String, label: String, url: String, actionId: String) {
            val section = addObject().put("type", "section")
            section.putObject("text").put("type", "mrkdwn").put("text", markdown)
            val button = section.putObject("accessory").put("type", "button").put("action_id", actionId).put("url", url)
            button.putObject("text").put("type", "plain_text").put("text", label)
        }

        private fun ArrayNode.context(markdown: String) {
            addObject().put("type", "context").putArray("elements").addObject().put("type", "mrkdwn").put("text", markdown)
        }

        /** Linked: to whom, where and since when, what it does, and where it is undone. No button. */
        fun linkedView(
            orknuxUser: String,
            server: String,
            since: String,
            clients: Clients,
            agents: AgentLink? = null,
            privateMcp: List<PrivateMcp> = emptyList(),
            privateMcpPage: String? = null,
        ): String = view { blocks ->
            blocks.header("Orknux")
            blocks.section(":white_check_mark: *Linked to Orknux* as *$orknuxUser* on <$server|$server>, since $since.")
            blocks.section(
                "In a direct message with me, I can use your own Chrome and your computer for you, and keep what you " +
                    "ask me to remember in your private memories - nobody else sees them.",
            )
            // What each of the person's clients is doing now. No pairing link here: Pair opens Orknux, which makes one.
            blocks.addObject().put("type", "divider")
            blocks.section("*Your clients*")
            if (clients.browser) blocks.section(":white_check_mark: *Chrome extension* - connected")
            else blocks.sectionThenInstallAndPair(
                ":white_circle: *Chrome extension* - not connected. Install it, then press Pair: Orknux opens, Connect a client makes the code, and the extension's side panel takes it.",
                clients.browserInstall, io.mszymanski.orknux.connector.connection.SlackListener.CHOICE_PREFIX + "home-install-chrome", PAIR_CHROME, "$server/preferences#clients",
            )
            if (clients.desktop != null) blocks.section(":white_check_mark: *Orknux for Windows / Linux* - connected (${clients.desktop})")
            else blocks.sectionThenInstallAndPair(
                ":white_circle: *Orknux for Windows / Linux* - not connected. Install it, then press Pair: Orknux opens, Connect a client makes the code, and the app takes it.",
                clients.desktopInstall, io.mszymanski.orknux.connector.connection.SlackListener.CHOICE_PREFIX + "home-install-desktop", PAIR_DESKTOP, "$server/preferences#clients",
            )
            blocks.section(
                if (clients.claudeCode) ":white_check_mark: *My Claude Code* - connected"
                else ":white_circle: *My Claude Code* - not connected. Start it with `orknux-claude`; to set it up, open the " +
                    "Claude Code guide from a My Claude Code chat in <$server/chat|Orknux>.",
            )
            // The person's own MCP servers: yours alone, used only in your own chats and direct messages.
            if (privateMcpPage != null) {
                blocks.addObject().put("type", "divider")
                blocks.section("*Your private MCP servers*")
                if (privateMcp.isEmpty()) {
                    blocks.sectionThenButton(
                        ":white_circle: None yet. Add one with your own token; it is used only in your own chats and direct messages.",
                        "Add one in Orknux", privateMcpPage, io.mszymanski.orknux.connector.connection.SlackListener.CHOICE_PREFIX + "home-add-mcp",
                    )
                } else {
                    privateMcp.take(MOST_MCP).forEach { one ->
                        blocks.section(
                            if (one.notUsed == null) ":white_check_mark: *${one.name}* - in use"
                            else ":white_circle: *${one.name}* - ${one.notUsed}",
                        )
                    }
                    if (privateMcp.size > MOST_MCP) blocks.section("and ${privateMcp.size - MOST_MCP} more, in <$privateMcpPage|Orknux>")
                    blocks.context("Yours alone, used only in your own chats and direct messages.")
                }
            }
            // Where things are set up in Orknux, gathered at the foot rather than scattered through the lines above.
            blocks.addObject().put("type", "divider")
            blocks.section("*Useful links*")
            val links = buildList {
                agents?.let { add(":gear: <${it.url}|Agent settings${it.name?.let { name -> " - $name" } ?: ""}> - the agents of the workspace this bot belongs to") }
                privateMcpPage?.let { add(":electric_plug: <$it|Your private MCP servers>") }
                add(":link: <$server/preferences#slack|Preferences › Slack> - your linked Slack accounts, and unlinking")
            }
            links.forEach { blocks.context(it) }
        }

        /** What stands in where the real view could not be drawn: no button, and nothing Slack could refuse. */
        fun unavailableView(server: String): String = view { blocks ->
            blocks.header("Orknux")
            blocks.section(
                ":warning: This page could not be loaded just now. Switch to the Messages tab and back to try again, " +
                    "or open Orknux at $server.",
            )
        }

        /** Not linked: said plainly, with the one-time button to link. */
        fun unlinkedView(address: String): String = view { blocks ->
            blocks.header("Orknux")
            blocks.section(":white_circle: *Not linked to Orknux.*")
            blocks.section(
                "Link your Slack account to your Orknux account, and in a direct message with me I can use your own " +
                    "Chrome and your computer for you, and keep private memories that are yours alone.",
            )
            val button = blocks.addObject().put("type", "actions").putArray("elements").addObject()
                .put("type", "button").put("action_id", SlackLinkButtons.ACTION).put("url", address).put("style", "primary")
            button.putObject("text").put("type", "plain_text").put("text", "Link my account")
            blocks.context(
                "Opens Orknux, where you sign in and confirm. The link is for you alone, works once, and runs out in " +
                    "${SlackLinks.OFFER_MINUTES} minutes - open this Home tab again for a new one. Never forward it.",
            )
        }
    }
}
