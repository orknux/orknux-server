package io.mszymanski.orknux.server.slack

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.SlackClients
import io.mszymanski.orknux.connector.connection.SlackHomeOpened
import io.mszymanski.orknux.server.workspace.Workspace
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
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The app's Home tab in Slack: published each time somebody opens it, saying
 * whether they are linked - and, where not, carrying the one-time Link my
 * account button made for them. The Messages tab is left to Slack.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SlackHomeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val slackClients: SlackClients,
    @Autowired val home: SlackHome,
    @Autowired val slackLinks: SlackLinks,
    @Autowired val links: SlackLinkRepository,
    @Autowired val offers: SlackLinkOfferRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val devices: io.mszymanski.orknux.server.device.DeviceLinks,
) {
    private lateinit var api: HttpServer
    private lateinit var realEndpoint: String

    /** Every views.publish Slack was sent, its form decoded. */
    private val published = CopyOnWriteArrayList<Map<String, String>>()
    private var workspaceId = 0L
    private var connectionId = 0L

    /**
     * This test's own bot token. Connecting a client redraws Home on another thread, and a redraw the test before
     * left behind reached this test's Slack and was counted as its own.
     */
    private val botToken = "xoxb-not-a-real-token-" + System.nanoTime()

    @BeforeEach
    fun arrange() {
        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val answer = when (method) {
                "views.publish" -> {
                    if (exchange.requestHeaders.getFirst("Authorization") == "Bearer $botToken") published += form(body)
                    """{"ok":true,"view":{"id":"V0HOME"}}"""
                }
                "users.info" -> """{"ok":true,"user":{"id":"U0ADA0001","name":"ada","real_name":"Ada Lovelace","profile":{"display_name":"ada"}}}"""
                else -> """{"ok":true}"""
            }
            val bytes = answer.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        api.executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        api.start()
        realEndpoint = slackClients.webApi.config.methodsEndpointUrlPrefix
        slackClients.webApi.config.methodsEndpointUrlPrefix = "http://${api.address.hostString}:${api.address.port}/api/"

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "slack-home-" + System.nanoTime())).id)
        connectionId = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Bot", type: SLACK, secret: "$botToken" }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
    }

    @AfterEach
    fun leave() {
        slackClients.webApi.config.methodsEndpointUrlPrefix = realEndpoint
        api.stop(0)
        links.deleteAll()
        offers.deleteAll()
    }

    private fun form(body: String): Map<String, String> =
        body.split('&').filter { it.contains('=') }.associate { pair ->
            val (key, value) = pair.split('=', limit = 2)
            URLDecoder.decode(key, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
        }

    /** Links Ada to alice and waits out the Home redraw a link makes by itself, so a test counts only what it asks for. */
    private fun linkAda() {
        slackLinks.link("alice", "T0TEAM001", "U0ADA0001", "ada", connectionId)
        val until = System.currentTimeMillis() + 30_000
        while (published.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50)
        published.clear()
    }

    /**
     * What Home shows once it was opened. Waited for: a redraw still on its way on another thread is newer than the
     * one the test asked for, which is then dropped for it - the same view, a moment later. On a slow machine that
     * left nothing published yet and failed the test.
     */
    private fun shownNow(): Map<String, String> {
        val until = System.currentTimeMillis() + 30_000
        while (published.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50)
        return published.last()
    }

    private fun opened(tab: String = "home") = SlackHomeOpened(connectionId, workspaceId, "U0ADA0001", "T0TEAM001", tab)

    private fun buttons(view: JsonNode) = view.path("blocks").flatMap { it.path("elements") }.filter { it.path("type").asString("") == "button" }

    @Test
    fun `an unlinked person's Home says so, with a Link my account button made for them`() {
        home.onHomeOpened(opened())

        val sent = published.single()
        assertThat(sent["user_id"]).isEqualTo("U0ADA0001")
        val view = mapper.readTree(requireNotNull(sent["view"]))
        assertThat(view.path("type").asString("")).isEqualTo("home")
        assertThat(view.toString()).contains("Not linked to Orknux", "runs out in ${SlackLinks.OFFER_MINUTES} minutes")
        val button = buttons(view).single()
        assertThat(button.path("text").path("text").asString("")).isEqualTo("Link my account")
        val address = button.path("url").asString("")
        assertThat(address).contains("/link/slack/accept#")
        // The token is one the DM's button would be: made for this Slack user, kept only as its hash.
        val offer = slackLinks.offerOf(address.substringAfter('#'))
        assertThat(offer?.slackUserId).isEqualTo("U0ADA0001")
        assertThat(offer?.slackName).isEqualTo("ada")
    }

    @Test
    fun `a linked person's Home names the account and offers no button`() {
        linkAda()

        home.onHomeOpened(opened())

        val view = mapper.readTree(requireNotNull(shownNow()["view"]))
        assertThat(view.toString()).contains("Linked to Orknux", "*alice*", "/preferences#slack")
        // No Link my account for somebody linked. Every button is a plain link: installs, adding a server, and
        // Pair for each client not connected - which opens Orknux's Connected clients, and carries no pairing code.
        assertThat(buttons(view).map { it.path("action_id").asString("") }).doesNotContain(SlackLinkButtons.ACTION)
        val pairs = listOf(SlackHome.PAIR_CHROME, SlackHome.PAIR_DESKTOP)
        assertThat(buttons(view).map { it.path("action_id").asString("") }).containsAll(pairs)
        assertThat(buttons(view).filter { it.path("action_id").asString("") in pairs })
            .allMatch { it.path("url").asString("").endsWith("/preferences#clients") }
        assertThat(buttons(view)).allMatch { it.path("url").asString("").startsWith("http") }
        assertThat(offers.findAll()).describedAs("no link made for somebody already linked").isEmpty()
    }

    @Test
    fun `a linked person's Home says which of their clients are connected`() {
        linkAda()
        // Alice's Chrome asks for work, which is what counts as connected; nothing else of hers is.
        devices.next("alice", io.mszymanski.orknux.server.device.DeviceKind.BROWSER, "chrome", "1.0.10", 0)
        // Connecting redraws Home by itself, on another thread; wait that out so only the opened tab is counted.
        // (Chrome may still be connected from an earlier test, in which case nothing is redrawn and this waits briefly.)
        val until = System.currentTimeMillis() + 2_000
        while (published.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(50)
        Thread.sleep(200)
        published.clear()

        home.onHomeOpened(opened())

        val blocks = mapper.readTree(requireNotNull(shownNow()["view"])).path("blocks")
        val text: List<String> = (0 until blocks.size()).map { blocks.get(it).path("text").path("text").asString("") }
        fun said(start: String, also: String = "") = text.any { it.startsWith(start) && it.contains(also) }
        assertThat(said(":white_check_mark: *Chrome extension* - connected")).describedAs(text.joinToString("\n")).isTrue()
        assertThat(said(":white_circle: *Orknux for Windows / Linux* - not connected")).describedAs(text.joinToString("\n")).isTrue()
        // Installing is a button under the line, to orknux.ai's address for the computer.
        val installs = (0 until blocks.size()).flatMap { blocks.get(it).path("elements").toList() }.filter { it.path("type").asString("") == "button" }.map { it.path("url").asString("") }
        assertThat(installs).anyMatch { it.contains("orknux.ai/install/windows") }
        assertThat(said(":white_circle: *My Claude Code* - not connected", "orknux-claude")).describedAs(text.joinToString("\n")).isTrue()
        assertThat(text.joinToString()).doesNotContain("/pair/")
    }

    @Test
    fun `Home is drawn again by itself when the account is linked, and when one of the person's clients connects`() {
        fun waitFor(count: Int) {
            val until = System.currentTimeMillis() + 5_000
            while (published.size < count && System.currentTimeMillis() < until) Thread.sleep(50)
        }
        slackLinks.link("alice", "T0TEAM001", "U0ADA0001", "ada", connectionId)
        waitFor(1)
        val linked = mapper.readTree(requireNotNull(published.last()["view"])).toString()
        assertThat(linked).contains("Linked to Orknux").contains("Agent settings").contains("/workspace/$workspaceId/agents")

        devices.next("alice", io.mszymanski.orknux.server.device.DeviceKind.DESKTOP, "Windows", "1.0.0", 0)
        waitFor(2)
        assertThat(published).hasSize(2)
        assertThat(mapper.readTree(requireNotNull(published.last()["view"])).toString()).contains("Orknux for Windows / Linux* - connected")

        // And when it says goodbye, drawn again with it gone.
        devices.bye("alice", io.mszymanski.orknux.server.device.DeviceKind.DESKTOP, "Windows", null)
        waitFor(3)
        assertThat(mapper.readTree(requireNotNull(published.last()["view"])).toString()).contains("Orknux for Windows / Linux* - not connected")
    }

    @Test
    fun `the Messages tab is left alone`() {
        home.onHomeOpened(opened(tab = "messages"))

        assertThat(published).isEmpty()
        assertThat(offers.findAll()).isEmpty()
    }

    @Test
    fun `a Home Slack would not take leaves no link standing`() {
        api.removeContext("/")
        api.createContext("/") { exchange ->
            val bytes = """{"ok":false,"error":"not_enabled"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }

        home.onHomeOpened(opened())

        assertThat(offers.findAll()).isEmpty()
    }

    /** Slack answering views.publish with [answers] in turn - a status and a body - and everything else as [arrange] does. */
    private fun publishAnswers(vararg answers: Pair<Int, String>, lookupMillis: Long = 0) {
        val left = java.util.concurrent.ConcurrentLinkedQueue(answers.toList())
        api.removeContext("/")
        api.createContext("/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val (status, answer) = when (method) {
                "views.publish" -> {
                    if (exchange.requestHeaders.getFirst("Authorization") == "Bearer $botToken") published += form(body)
                    left.poll() ?: (200 to """{"ok":true}""")
                }
                "users.info" -> {
                    Thread.sleep(lookupMillis)
                    200 to """{"ok":true,"user":{"id":"U0ADA0001","name":"ada","profile":{"display_name":"ada"}}}"""
                }
                else -> 200 to """{"ok":true}"""
            }
            val bytes = answer.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }

    @Test
    fun `a Home Slack could not take just then is published again`() {
        publishAnswers(503 to "busy", 200 to """{"ok":false,"error":"internal_error"}""")

        home.onHomeOpened(opened())

        // The same view each time: the link made for the first try is the one that is shown.
        assertThat(published).hasSize(3)
        assertThat(published.map { it["view"] }.distinct()).hasSize(1)
        assertThat(offers.findAll()).hasSize(1)
    }

    @Test
    fun `a view Slack will not have is replaced by one that says so, never left loading`() {
        publishAnswers(200 to """{"ok":false,"error":"invalid_arguments"}""")

        home.onHomeOpened(opened())

        assertThat(published).hasSize(2)
        assertThat(published.last()["view"]).contains("could not be loaded just now").doesNotContain("/link/slack/accept")
        assertThat(offers.findAll()).describedAs("the link nobody was shown").isEmpty()
    }

    @Test
    fun `an unlinked person's Home does not wait for Slack to say who they are`() {
        publishAnswers(lookupMillis = 3_000)

        val opening = Thread.ofVirtual().start { home.onHomeOpened(opened()) }
        val until = System.currentTimeMillis() + 2_000
        while (published.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20)

        assertThat(published).describedAs("published while the lookup is still out").hasSize(1)
        opening.join()
        // And the page the button opens still names them.
        assertThat(offers.findAll().single().slackName).isEqualTo("ada")
    }

    @Test
    fun `run-out offers do not stop a tab opened twice at once from being drawn`() {
        val past = java.time.OffsetDateTime.now().minusHours(1)
        repeat(20) { offers.save(SlackLinkOffer("%064d".format(it), "T0TEAM001", "U0ADA0001", null, connectionId, workspaceId, null, past, past)) }

        val both = (1..2).map { Thread.ofVirtual().start { home.onHomeOpened(opened()) } }
        both.forEach { it.join() }

        assertThat(published).isNotEmpty()
        assertThat(published.map { it["view"] }).allMatch { it!!.contains("Link my account") }
        assertThat(offers.findAll()).noneMatch { it.expiresAt.isBefore(java.time.OffsetDateTime.now()) }
    }
}
