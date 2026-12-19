package io.mszymanski.orknux.server.slack

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.SlackChoice
import io.mszymanski.orknux.connector.connection.SlackClients
import io.mszymanski.orknux.server.claude.ClaudeCodeChats
import io.mszymanski.orknux.server.claude.ClaudeCodePermission
import io.mszymanski.orknux.server.device.DeviceCommand
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `!claude` in a Slack direct message: the thread goes to the sender's own
 * Claude Code, Claude's replies and approvals come back into it, and nothing
 * of it reaches a workflow, anybody else's Claude Code, or a channel. Slack is
 * a stub on the loopback; the Claude Code channel plugin is this test asking
 * [DeviceLinks] for its commands as the plugin's poll does.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SlackClaudeThreadTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val slackClients: SlackClients,
    @Autowired val listener: SlackClaudeListener,
    @Autowired val linkListener: SlackLinkListener,
    @Autowired val threads: SlackClaudeThreads,
    @Autowired val rows: SlackClaudeThreadRepository,
    @Autowired val slackLinks: SlackLinks,
    @Autowired val linkRows: SlackLinkRepository,
    @Autowired val offers: SlackLinkOfferRepository,
    @Autowired val greetings: SlackLinkGreetingRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val devices: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
) {
    private lateinit var api: HttpServer
    private lateinit var realEndpoint: String

    /** Every chat.postMessage and chat.update Slack was sent, its form decoded, with the method under `method`. */
    private val posted = CopyOnWriteArrayList<Map<String, String>>()
    private var workspaceId = 0L
    private var connectionId = 0L
    private lateinit var person: String

    @BeforeEach
    fun arrange() {
        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
            val answer = when (method) {
                "chat.postMessage", "chat.update" -> {
                    posted += form(body) + ("method" to method)
                    """{"ok":true,"channel":"D0DIRECT1","ts":"1800000000.000${posted.size}"}"""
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

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "slack-claude-" + System.nanoTime())).id)
        connectionId = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Bot", type: SLACK, secret: "xoxb-not-a-real-token" }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        person = "slack-claude-" + System.nanoTime()
        bridge.forceAvailable = true
    }

    @AfterEach
    fun leave() {
        bridge.forceAvailable = null
        slackClients.webApi.config.methodsEndpointUrlPrefix = realEndpoint
        api.stop(0)
        rows.deleteAll()
        linkRows.deleteAll()
        offers.deleteAll()
        greetings.deleteAll()
    }

    private fun form(body: String): Map<String, String> =
        body.split('&').filter { it.contains('=') }.associate { pair ->
            val (key, value) = pair.split('=', limit = 2)
            URLDecoder.decode(key, StandardCharsets.UTF_8) to URLDecoder.decode(value, StandardCharsets.UTF_8)
        }

    /** A message as SlackListener raises it: `threadTs` is the thread, or the message's own `ts` at the top. */
    private fun said(
        text: String,
        ts: String = "1700000000.0001",
        threadTs: String = ts,
        user: String = ADA,
        channel: String = "D0DIRECT1",
        channelType: String = "im",
        action: IncomingAction = IncomingAction.MESSAGE,
    ) = IncomingEvent(
        connectionId = connectionId,
        workspaceId = workspaceId,
        action = action,
        text = text,
        context = mapOf(
            "channel" to channel, "channelType" to channelType, "user" to user, "ts" to ts, "threadTs" to threadTs,
            "slackWorkspaceId" to "T0TEAM001", "connection" to connectionId.toString(),
        ),
    )

    /** Every event a message raises: the link listener and this one both hear each, as they do in the application. */
    private fun hear(event: IncomingEvent) {
        linkListener.onIncomingEvent(event)
        listener.onIncomingEvent(event)
    }

    private fun linkAda() = slackLinks.link(person, "T0TEAM001", ADA, "ada", connectionId)

    /** Asked as the plugin asks, which is what makes it connected. */
    private fun connect() = assertThat(devices.next(person, DeviceKind.CLAUDE, "ClaudeCode", "0.1.0", 0)).isNull()

    /** What the plugin would take next, if anything is waiting. */
    private fun taken(): DeviceCommand? = devices.next(person, DeviceKind.CLAUDE, "ClaudeCode", "0.1.0", 0)

    private fun switchedThread(): SlackClaudeThread {
        hear(said("!claude"))
        return requireNotNull(rows.findByConnectionIdAndChannelAndThreadTs(connectionId, "D0DIRECT1", ROOT))
    }

    @Test
    fun `!claude switches the thread it starts, says so there, is audited, and starts no workflow`() {
        linkAda()
        val event = said("  !CLAUDE  ")
        assertThat(threads.claims(event)).describedAs("no workflow starts on it").isTrue()

        hear(event)

        val row = requireNotNull(rows.findByConnectionIdAndChannelAndThreadTs(connectionId, "D0DIRECT1", ROOT))
        assertThat(row.userId).isEqualTo(person)
        assertThat(row.slackUserId).isEqualTo(ADA)
        val message = posted.single()
        assertThat(message["text"]).isEqualTo(SlackClaudeListener.SWITCHED_ON)
        assertThat(message["thread_ts"]).describedAs("answered in the thread it starts").isEqualTo(ROOT)
        assertThat(audit.findAll().map { it.message to it.userId }).contains("Slack thread switched to Claude Code" to person)
    }

    @Test
    fun `text after !claude goes to the person's Claude Code as the first message, from Slack`() {
        linkAda()
        connect()

        hear(said("!claude list the files"))

        val row = requireNotNull(rows.findByConnectionIdAndChannelAndThreadTs(connectionId, "D0DIRECT1", ROOT))
        val command = requireNotNull(taken())
        assertThat(command.action).isEqualTo("message")
        assertThat(command.arguments.path("text").asString("")).isEqualTo("list the files")
        assertThat(command.arguments.path("chat_id").asString("")).isEqualTo("slack-${row.id}")
        assertThat(command.arguments.path("from").asString("")).isEqualTo("slack")
    }

    @Test
    fun `a message in the switched thread goes to Claude Code, and its reply is posted into the thread`() {
        linkAda()
        connect()
        val row = switchedThread()
        posted.clear()

        val reply = said("what changed?", ts = "1700000000.0002", threadTs = ROOT)
        for (action in listOf(IncomingAction.MESSAGE, IncomingAction.REPLY, IncomingAction.MENTION)) {
            assertThat(threads.claims(reply.copy(action = action))).describedAs("no workflow or agent answers it ($action)").isTrue()
        }
        hear(reply)
        hear(reply.copy(action = IncomingAction.REPLY))
        hear(reply.copy(action = IncomingAction.MENTION))

        val command = requireNotNull(taken())
        assertThat(command.arguments.path("text").asString("")).isEqualTo("what changed?")
        assertThat(taken()).describedAs("sent once, not once per event the message raised").isNull()

        assertThat(bridge.reply(person, command.arguments.path("chat_id").asString(""), "**Two files** - see [the diff](https://example.invalid/d)")).isTrue()
        val answer = posted.single()
        assertThat(answer["thread_ts"]).isEqualTo(ROOT)
        assertThat(answer["channel"]).isEqualTo("D0DIRECT1")
        assertThat(answer["text"]).isEqualTo("*Two files* - see <https://example.invalid/d|the diff>")

        assertThat(bridge.reply("somebody-else", "slack-${row.id}", "mine now")).describedAs("nobody else's reply is taken").isFalse()
    }

    @Test
    fun `!claude off and !claude=off switch the thread back, and what follows is the agent's again`() {
        linkAda()
        connect()
        switchedThread()
        posted.clear()

        hear(said("!claude off", ts = "1700000000.0003", threadTs = ROOT))

        assertThat(rows.findAll()).isEmpty()
        assertThat(posted.single()["text"]).isEqualTo(SlackClaudeListener.SWITCHED_OFF)
        assertThat(posted.single()["thread_ts"]).isEqualTo(ROOT)
        assertThat(audit.findAll().map { it.message }).contains("Slack thread switched back from Claude Code")

        val after = said("and now?", ts = "1700000000.0004", threadTs = ROOT)
        assertThat(threads.claims(after)).describedAs("the agent answers it").isFalse()
        hear(after)
        assertThat(taken()).isNull()

        assertThat(SlackClaudeMessages.command("!claude=off")).isEqualTo(SlackClaudeCommand.Off)
        assertThat(SlackClaudeMessages.command("!Claude = OFF")).isEqualTo(SlackClaudeCommand.Off)
        assertThat(SlackClaudeMessages.command("!claude")).isEqualTo(SlackClaudeCommand.On(null))
        assertThat(SlackClaudeMessages.command("!claude fix the build")).isEqualTo(SlackClaudeCommand.On("fix the build"))
        assertThat(SlackClaudeMessages.command("!claudeish")).isNull()
        assertThat(SlackClaudeMessages.command("tell !claude")).isNull()
    }

    @Test
    fun `somebody not linked is offered the Link button and nothing is switched`() {
        hear(said("!claude"))

        assertThat(rows.findAll()).isEmpty()
        val message = posted.single()
        assertThat(message["text"]).startsWith(SlackClaudeListener.NOT_LINKED)
        assertThat(message["blocks"]).contains("/link/slack/accept#")
    }

    @Test
    fun `in a channel !claude is refused in words and nothing is forwarded`() {
        linkAda()
        connect()
        val inChannel = said("!claude list the files", channel = "C0PUBLIC1", channelType = "channel")
        assertThat(threads.claims(inChannel)).describedAs("no workflow starts on it").isTrue()

        hear(inChannel)
        // The `@bot !claude` form arrives as a message and as a mention: answered once, as the mention.
        val mentioned = said("<@U0BOT0001> !claude", ts = "1700000000.0005", channel = "C0PUBLIC1", channelType = "channel")
        hear(mentioned)
        hear(mentioned.copy(action = IncomingAction.MENTION))

        assertThat(rows.findAll()).isEmpty()
        assertThat(taken()).isNull()
        assertThat(posted.map { it["text"] }).containsExactly(SlackClaudeListener.IN_CHANNEL, SlackClaudeListener.IN_CHANNEL)
    }

    @Test
    fun `somebody else writing in the thread is not forwarded`() {
        linkAda()
        connect()
        switchedThread()
        posted.clear()

        val stranger = said("me too", ts = "1700000000.0006", threadTs = ROOT, user = "U0EVE0001")
        assertThat(threads.claims(stranger)).isFalse()
        listener.onIncomingEvent(stranger)

        assertThat(taken()).isNull()
        assertThat(posted).isEmpty()
    }

    @Test
    fun `with Claude Code not connected the thread says how to start it, and stays switched for the next message`() {
        linkAda()
        val row = switchedThread()
        posted.clear()

        hear(said("hello", ts = "1700000000.0007", threadTs = ROOT))

        assertThat(posted.single()["text"]).startsWith(ClaudeCodeChats.NOT_CONNECTED).contains(ClaudeCodeChats.START_COMMAND)
        assertThat(rows.findById(requireNotNull(row.id))).isPresent

        connect()
        hear(said("hello again", ts = "1700000000.0008", threadTs = ROOT))
        assertThat(requireNotNull(taken()).arguments.path("text").asString("")).isEqualTo("hello again")
    }

    @Test
    fun `an approval is posted with Allow and Deny, only the owner's press counts, and it reaches their Claude Code`() {
        linkAda()
        connect()
        switchedThread()
        hear(said("run the tests", ts = "1700000000.0009", threadTs = ROOT))
        assertThat(taken()).isNotNull
        posted.clear()

        assertThat(bridge.permission(person, ClaudeCodePermission("abcde", "Bash", "Run the tests", "{\"command\":\"mvn test\"}"))).isTrue()
        val asked = posted.single()
        assertThat(asked["thread_ts"]).isEqualTo(ROOT)
        val actions = mapper.readTree(requireNotNull(asked["blocks"])).flatMap { it.path("elements") }
            .filter { it.path("type").asString("") == "button" }
        assertThat(actions.map { it.path("action_id").asString("") }).containsExactly(SlackClaudeThreads.ALLOW_ACTION, SlackClaudeThreads.DENY_ACTION)
        assertThat(actions.map { it.path("value").asString("") }).containsExactly("abcde", "abcde")
        posted.clear()

        fun press(by: String, action: String) = listener.pressed(
            SlackChoice(connectionId, workspaceId, action, listOf("abcde"), by, null, "D0DIRECT1", "1800000000.0001"),
        )

        press("U0EVE0001", SlackClaudeThreads.ALLOW_ACTION)
        assertThat(taken()).describedAs("somebody else's press sends nothing").isNull()
        assertThat(posted.single()["text"]).isEqualTo("Only <@$ADA> can answer this.")
        posted.clear()

        press(ADA, SlackClaudeThreads.ALLOW_ACTION)
        val verdict = requireNotNull(taken())
        assertThat(verdict.action).isEqualTo("permission")
        assertThat(verdict.arguments.path("request_id").asString("")).isEqualTo("abcde")
        assertThat(verdict.arguments.path("behavior").asString("")).isEqualTo("allow")
        val updated = posted.single()
        assertThat(updated["method"]).isEqualTo("chat.update")
        assertThat(updated["ts"]).isEqualTo("1800000000.0001")
        assertThat(updated["text"]).startsWith("Allowed")
        posted.clear()

        press(ADA, SlackClaudeThreads.DENY_ACTION)
        assertThat(taken()).describedAs("answered once").isNull()
        assertThat(posted.single()["text"]).isEqualTo(SlackClaudeListener.ANSWERED_ALREADY)
    }

    private companion object {
        const val ADA = "U0ADA0001"
        const val ROOT = "1700000000.0001"
    }
}
