package io.mszymanski.orknux.server.slack

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.SlackClients
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.browser.BrowserTools
import io.mszymanski.orknux.server.device.SlackRequesters
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Link button: posted into a Slack direct message by the server, its link
 * made for the Slack user it was posted to, spent by the Orknux account that
 * opens it and confirms. Nothing to copy; and the link never passes through an
 * agent, whose session anybody reading it could link with.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SlackLinkButtonTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val slackClients: SlackClients,
    @Autowired val listener: SlackLinkListener,
    @Autowired val links: SlackLinkRepository,
    @Autowired val offers: SlackLinkOfferRepository,
    @Autowired val greetings: SlackLinkGreetingRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val requesters: SlackRequesters,
    @Autowired val browser: BrowserTools,
    @Autowired val mapper: ObjectMapper,
    @Autowired val pairings: io.mszymanski.orknux.server.client.ClientPairings,
    @Autowired val users: io.mszymanski.orknux.server.user.AppUserRepository,
    @Autowired val buttons: SlackLinkButtons,
) {
    private lateinit var api: HttpServer
    private lateinit var realEndpoint: String

    /** Every chat.postMessage Slack was sent, its form decoded. */
    private val posted = CopyOnWriteArrayList<Map<String, String>>()
    private var workspaceId = 0L
    private var connectionId = 0L

    @BeforeEach
    fun arrange() {
        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val answer = when (method) {
                "chat.postMessage" -> {
                    posted += form(body)
                    """{"ok":true,"channel":"D0DIRECT1","ts":"1700000000.000${posted.size}"}"""
                }
                "users.info" -> """{"ok":true,"user":{"id":"U0ADA0001","name":"ada","real_name":"Ada Lovelace","profile":{"display_name":"ada"}}}"""
                else -> """{"ok":true}"""
            }
            val bytes = answer.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        api.start()
        realEndpoint = slackClients.webApi.config.methodsEndpointUrlPrefix
        slackClients.webApi.config.methodsEndpointUrlPrefix = "http://${api.address.hostString}:${api.address.port}/api/"

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "link-button-" + System.nanoTime())).id)
        connectionId = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Bot", type: SLACK, secret: "xoxb-not-a-real-token" }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
    }

    @AfterEach
    fun leave() {
        slackClients.webApi.config.methodsEndpointUrlPrefix = realEndpoint
        api.stop(0)
        links.deleteAll()
        offers.deleteAll()
        greetings.deleteAll()
    }

    private fun form(body: String): Map<String, String> =
        body.split('&').filter { it.contains('=') }.associate { pair ->
            val (key, value) = pair.split('=', limit = 2)
            URLDecoder.decode(key, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
        }

    private fun said(text: String, channel: String = "D0DIRECT1", channelType: String = "im", user: String = "U0ADA0001") = IncomingEvent(
        connectionId = connectionId,
        workspaceId = workspaceId,
        action = IncomingAction.MESSAGE,
        text = text,
        context = mapOf("channel" to channel, "channelType" to channelType, "user" to user, "slackWorkspaceId" to "T0TEAM001"),
    )

    /** The token a posted button carries, read off its address. */
    private fun tokenIn(message: Map<String, String>): String {
        val blocks = mapper.readTree(requireNotNull(message["blocks"]))
        val address = blocks.flatMap { it.path("elements") }.first { it.path("type").asString("") == "button" }.path("url").asString("")
        assertThat(address).contains("/link/slack/accept#")
        return address.substringAfter('#')
    }

    @Test
    fun `link sent to the bot is answered with a button whose link is made for that Slack user, and starts nothing`() {
        val event = said("link")
        assertThat(SlackLinkMessages.claims(event)).describedAs("no workflow starts on it").isTrue()
        listener.onIncomingEvent(event)

        val message = posted.single()
        assertThat(message["channel"]).isEqualTo("D0DIRECT1")
        val token = tokenIn(message)
        val offer = offers.findAll().single()
        assertThat(offer.slackUserId).isEqualTo("U0ADA0001")
        assertThat(offer.slackName).isEqualTo("ada")
        assertThat(offer.tokenHash).describedAs("only the hash is kept").isNotEqualTo(token).hasSize(64)
        // In a channel, even a private one, it is not heard.
        listener.onIncomingEvent(said("link", channel = "G0PRIVATE", channelType = "group"))
        assertThat(posted).hasSize(1)
    }

    /**
     * In a direct message a line at the top is answered at the top - that is
     * how a DM reads - and one written in a thread is answered in that thread,
     * where the person is looking. Both for a code and for the button.
     */
    @Test
    fun `a link written in a thread is answered in that thread, one at the top at the top`() {
        fun inThread(text: String, ts: String, thread: String?) = said(text).let { event ->
            event.copy(context = event.context + buildMap {
                put("ts", ts)
                put("threadTs", thread ?: ts)
                if (thread != null) put("parentUserId", "U0BOT0001")
            })
        }
        val code = graphQlTester.document("mutation { startSlackLink { message } }").execute()
            .path("startSlackLink.message").entity(String::class.java).get()
        listener.onIncomingEvent(inThread(code, ts = "1700000100.000100", thread = "1700000000.000001"))
        assertThat(posted.single()["text"]).startsWith("Linked to the Orknux account alice")
        assertThat(posted.single()["thread_ts"]).isEqualTo("1700000000.000001")

        listener.onIncomingEvent(inThread("link", ts = "1700000200.000200", thread = null))
        assertThat(posted).hasSize(2)
        assertThat(posted.last()).doesNotContainKey("thread_ts")
        listener.onIncomingEvent(inThread("link", ts = "1700000300.000300", thread = "1700000000.000001"))
        assertThat(posted.last()["thread_ts"]).isEqualTo("1700000000.000001")
    }

    @Test
    fun `asking in their own words gets the button too, and the agent still answers - once, not on every repeat`() {
        val event = said("lets link my account in orknux")
        assertThat(SlackLinkMessages.claims(event)).describedAs("the agent answers it as well").isFalse()
        listener.onIncomingEvent(event)
        listener.onIncomingEvent(said("lets link my account in orknux"))
        assertThat(posted).hasSize(1)
    }

    @Test
    fun `somebody nobody linked is offered it unasked on their first message, and not again`() {
        listener.onIncomingEvent(said("hello, what can you do?"))
        assertThat(posted).hasSize(1)
        assertThat(posted.single()["text"]).contains("private memories")
        listener.onIncomingEvent(said("and another thing"))
        assertThat(posted).hasSize(1)

        // Nor to somebody linked already, nor in a channel.
        links.save(SlackLink(userId = "bob", slackTeamId = "T0TEAM001", slackUserId = "U0BOB0001"))
        listener.onIncomingEvent(said("hi", user = "U0BOB0001"))
        listener.onIncomingEvent(said("hi", channel = "C0PUBLIC1", channelType = "channel", user = "U0CAROL01"))
        assertThat(posted).hasSize(1)
    }

    @Test
    fun `the unasked offer comes once per person, not once per connection to the same Slack app`() {
        // A second connection holding the same app's token: Slack shares the events out between them.
        val other = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Bot again", type: SLACK, secret: "xoxb-not-a-real-token" }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()

        listener.onIncomingEvent(said("hi"))
        assertThat(posted).hasSize(1)
        listener.onIncomingEvent(said("yo").copy(connectionId = other))
        assertThat(posted).describedAs("offered again through the other connection").hasSize(1)
    }

    @Test
    fun `opened and confirmed, it links that Slack account to whoever is signed in, once, and says so in the direct message`() {
        listener.onIncomingEvent(said("link"))
        val token = tokenIn(posted.single())

        // What the page shows before anything is done.
        graphQlTester.document("query(\$t: String!) { slackLinkOffer(token: \$t) { slackUserId slackName linkedTo } }").variable("t", token).execute()
            .path("slackLinkOffer.slackUserId").entity(String::class.java).isEqualTo("U0ADA0001")
            .path("slackLinkOffer.slackName").entity(String::class.java).isEqualTo("ada")
            .path("slackLinkOffer.linkedTo").valueIsNull()

        graphQlTester.document("mutation(\$t: String!) { acceptSlackLinkOffer(token: \$t) { slackUserId } }").variable("t", token).execute()
            .path("acceptSlackLinkOffer.slackUserId").entity(String::class.java).isEqualTo("U0ADA0001")
        val linked = links.findAll().single()
        assertThat(linked.userId).isEqualTo("alice")
        assertThat(linked.slackTeamId).isEqualTo("T0TEAM001")
        assertThat(posted.last()["text"]).contains("Linked to the Orknux account alice")
        assertThat(audit.findAll().map { it.message }).contains("Slack account ada linked to alice from a Link button")

        // Spent: a second press links nothing, and the page says the link is gone.
        graphQlTester.document("mutation(\$t: String!) { acceptSlackLinkOffer(token: \$t) { slackUserId } }").variable("t", token).execute()
            .path("acceptSlackLinkOffer").valueIsNull()
        graphQlTester.document("query(\$t: String!) { slackLinkOffer(token: \$t) { slackUserId } }").variable("t", token).execute()
            .path("slackLinkOffer").valueIsNull()
    }

    @Test
    fun `a link that has run out, or was never made, links nothing`() {
        listener.onIncomingEvent(said("link"))
        val token = tokenIn(posted.single())
        val held = offers.findAll().single()
        offers.delete(held)
        offers.save(
            SlackLinkOffer(held.tokenHash, held.slackTeamId, held.slackUserId, held.slackName, held.connectionId, held.workspaceId, held.channel, held.createdAt, OffsetDateTime.now().minusMinutes(1)),
        )
        listOf(token, "not-a-token").forEach { tried ->
            graphQlTester.document("mutation(\$t: String!) { acceptSlackLinkOffer(token: \$t) { slackUserId } }").variable("t", tried).execute()
                .path("acceptSlackLinkOffer").valueIsNull()
        }
        assertThat(links.findAll()).isEmpty()
    }

    @Test
    fun `a browser tool asked by somebody nobody linked posts them the button, and tells the agent it is there without the link`() {
        val session = recorder.open(workspaceId, "slack_", UUID.randomUUID().toString())
        requesters.heard(
            session,
            mapper.createObjectNode().put("connection", connectionId.toString()).put("channel", "D0DIRECT1").put("channelType", "im")
                .put("user", "U0ADA0001").put("slackWorkspaceId", "T0TEAM001").put("threadTs", "1700000000.000001").put("action", "MENTION"),
        )
        val agent = Agent(workspaceId = workspaceId, name = "Slack bot", type = AgentType.LLM, tools = browser.names.toMutableList())
        val run = { requireNotNull(browser.shed(agent, session)).run(ToolCall("call-1", BrowserTools.SNAPSHOT, "{}")) }

        val first = mapper.readTree(run()).path("error").asString("")
        assertThat(first).contains("Link my account button").contains("Nothing was run").doesNotContain("/link/slack/accept")
        val message = posted.single()
        assertThat(message["thread_ts"]).describedAs("in the thread the conversation is in").isEqualTo("1700000000.000001")
        assertThat(first).describedAs("the link is the person's, never the agent's").doesNotContain(tokenIn(message))

        // Tried again in the same turn: no second button, the same answer.
        assertThat(mapper.readTree(run()).path("error").asString("")).contains("Link my account button")
        assertThat(posted).hasSize(1)
    }

    /** The address of the button [actionId] names, in a posted message. */
    private fun buttonIn(message: Map<String, String>, actionId: String): String =
        mapper.readTree(requireNotNull(message["blocks"])).flatMap { it.path("elements") }
            .first { it.path("action_id").asString("") == actionId }.path("url").asString("")

    @Test
    fun `pair sent by somebody linked posts install and pair buttons, and the pairing link pairs their Chrome as them`() {
        users.save(io.mszymanski.orknux.server.user.AppUser(username = "ada-" + workspaceId, displayName = "Ada", type = io.mszymanski.orknux.server.user.UserType.INTERNAL))
        links.save(SlackLink(userId = "ada-$workspaceId", slackTeamId = "T0TEAM001", slackUserId = "U0ADA0001"))
        val event = said("pair")
        assertThat(SlackLinkMessages.claims(event)).describedAs("no workflow starts on it").isTrue()
        listener.onIncomingEvent(event)

        val message = posted.single()
        assertThat(buttonIn(message, SlackLinkButtons.INSTALL_ACTION)).startsWith("http")
        val pairing = buttonIn(message, SlackLinkButtons.PAIR_ACTION)
        val code = Regex("/pair/([A-Z0-9-]+)$").find(pairing)?.groupValues?.get(1)
        assertThat(code).describedAs(pairing).isNotNull()
        assertThat(pairings.pair(requireNotNull(code), "Chrome", "Chrome on test").user).isEqualTo("ada-$workspaceId")
    }

    @Test
    fun `Pair on the Home tab posts the pairing buttons into the person's direct message, for that client`() {
        users.save(io.mszymanski.orknux.server.user.AppUser(username = "ada-" + workspaceId, displayName = "Ada", type = io.mszymanski.orknux.server.user.UserType.INTERNAL))
        links.save(SlackLink(userId = "ada-$workspaceId", slackTeamId = "T0TEAM001", slackUserId = "U0ADA0001"))
        // From the Home tab: no channel, no message - only who pressed what.
        buttons.homePair(io.mszymanski.orknux.connector.connection.SlackChoice(connectionId, workspaceId, SlackHome.PAIR_DESKTOP, listOf("pair"), "U0ADA0001", "ada", null, null))

        val message = posted.single()
        assertThat(message["channel"]).describedAs("their direct message with the bot").isEqualTo("U0ADA0001")
        val pairing = buttonIn(message, SlackLinkButtons.PAIR_ACTION)
        val code = Regex("/pair/([A-Z0-9-]+)$").find(pairing)?.groupValues?.get(1)
        assertThat(code).describedAs(pairing).isNotNull()
        assertThat(pairings.pair(requireNotNull(code), "Windows", "Orknux for Windows on test").user).isEqualTo("ada-$workspaceId")
    }

    @Test
    fun `the Home tab offers Pair beside Install for a client that is not connected`() {
        val view = SlackHome.linkedView("ada", "http://orknux.test", "today", SlackHome.Clients(false, "http://install/chrome", null, "http://install/desktop", false))
        assertThat(view).contains(SlackHome.PAIR_CHROME, SlackHome.PAIR_DESKTOP)
    }

    @Test
    fun `pair sent by somebody nobody linked gets the Link button first`() {
        listener.onIncomingEvent(said("pair my chrome"))
        val message = posted.single()
        assertThat(message["text"]).contains("link your Slack account first")
        tokenIn(message)
    }

    @Test
    fun `a browser tool asked by somebody linked whose Chrome is not connected posts the pairing buttons, and the agent never sees the link`() {
        users.save(io.mszymanski.orknux.server.user.AppUser(username = "ada-" + workspaceId, displayName = "Ada", type = io.mszymanski.orknux.server.user.UserType.INTERNAL).apply { resolvedAdmin = true })
        links.save(SlackLink(userId = "ada-$workspaceId", slackTeamId = "T0TEAM001", slackUserId = "U0ADA0001"))
        val session = recorder.open(workspaceId, "slack_", UUID.randomUUID().toString())
        requesters.heard(
            session,
            mapper.createObjectNode().put("connection", connectionId.toString()).put("channel", "D0DIRECT1").put("channelType", "im")
                .put("user", "U0ADA0001").put("slackWorkspaceId", "T0TEAM001").put("threadTs", "1700000000.000001").put("action", "MENTION"),
        )
        val agent = Agent(workspaceId = workspaceId, name = "Slack bot", type = AgentType.LLM, tools = browser.names.toMutableList())
        val run = { requireNotNull(browser.shed(agent, session)).run(ToolCall("call-1", BrowserTools.TABS, "{}")) }

        val said = mapper.readTree(run()).path("error").asString("")
        assertThat(said).contains("Pair my Chrome").doesNotContainPattern("/pair/[A-Z0-9-]+")
        assertThat(buttonIn(posted.single(), SlackLinkButtons.PAIR_ACTION)).contains("/pair/")
        assertThat(posted.single()["thread_ts"]).isEqualTo("1700000000.000001")
        run()
        assertThat(posted).describedAs("not posted twice in a turn").hasSize(1)
    }
}
