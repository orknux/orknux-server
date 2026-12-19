package io.mszymanski.orknux.server.device

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.browser.BrowserTools
import io.mszymanski.orknux.server.desktop.DesktopTools
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.slack.SlackLinkRepository
import io.mszymanski.orknux.server.slack.SlackLinks
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.InternalAuthentication
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The browser and desktop tools from Slack: the Chrome or the computer of
 * whoever wrote to the bot in a direct message, once their Slack account is
 * linked - and from nowhere else in Slack. Over the real port, with a fake extension polling as the person, as
 * [DeviceToolsTest] does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SlackDmBrowserTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val tools: BrowserTools,
    @Autowired val desktop: DesktopTools,
    @Autowired val links: DeviceLinks,
    @Autowired val requesters: SlackRequesters,
    @Autowired val slackLinks: SlackLinks,
    @Autowired val linkRows: SlackLinkRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val pairings: io.mszymanski.orknux.server.client.ClientPairings,
    @Autowired val briefing: io.mszymanski.orknux.server.chat.AgentBriefing,
) {

    private val client = RestClient.builder().baseUrl("http://localhost:$port").defaultStatusHandler({ true }, { _, _ -> }).build()
    private var workspaceId = 0L
    private lateinit var user: String
    private lateinit var token: String
    private val running = AtomicBoolean(false)
    private val extensions = mutableListOf<Thread>()
    private val seen = CopyOnWriteArrayList<Map<String, Any?>>()

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "slack-dm-" + System.nanoTime())).id)
        user = "slacker-" + System.nanoTime()
        // An administrator sees every workspace, so membership is not what these tests are about - bar the one that is.
        val person = users.save(AppUser(username = user, displayName = "Slacker", type = UserType.INTERNAL).apply { resolvedAdmin = true })
        token = internal.mint(person, "browser-" + System.nanoTime()).second
    }

    @AfterEach
    fun tearDown() {
        running.set(false)
        extensions.forEach { it.join(10_000) }
        linkRows.deleteAll()
    }

    private fun connect(kind: DeviceKind = DeviceKind.BROWSER) {
        running.set(true)
        extensions += Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/${kind.path}/next?wait=1&client=Test&version=1.0.0")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toEntity(String::class.java)
                if (asked.statusCode != HttpStatus.OK) continue
                @Suppress("UNCHECKED_CAST")
                val command = mapper.readValue(asked.body, Map::class.java) as Map<String, Any?>
                seen += command
                client.post().uri("/api/${kind.path}/answers/${command["id"]}")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(mapOf("result" to mapOf("text" to "[e1] heading \"Inbox\""))))
                    .retrieve().toBodilessEntity()
            }
        }.apply { isDaemon = true; start() }
        val until = System.currentTimeMillis() + 5_000
        while (links.presence(user, kind) == null) {
            check(System.currentTimeMillis() < until) { "The extension never connected" }
            Thread.sleep(20)
        }
    }

    /** A conversation a Slack message from [slackUser] in [channel] started, as a step records it. */
    private fun slackSession(channel: String = "D0DIRECT1", channelType: String? = "im", slackUser: String = "U0SLACKER"): Long {
        val session = recorder.open(workspaceId, "slack_", UUID.randomUUID().toString())
        val payload = mapper.createObjectNode().put("connection", "42").put("channel", channel).put("user", slackUser)
            .put("slackWorkspaceId", "T0TEAM001").put("action", "MENTION")
        channelType?.let { payload.put("channelType", it) }
        requesters.heard(session, payload)
        return session
    }

    private fun run(session: Long, name: String = BrowserTools.SNAPSHOT): String {
        val family: DeviceTools = if (name.startsWith("desktop_")) desktop else tools
        val agent = Agent(workspaceId = workspaceId, name = "Slack bot", type = AgentType.LLM, tools = family.names.toMutableList())
        return requireNotNull(family.shed(agent, session)).run(ToolCall("call-1", name, "{}"))
    }

    private fun error(answer: String): String = mapper.readTree(answer).path("error").asString("")

    private fun briefed(session: Long): String =
        briefing.of(Agent(workspaceId = workspaceId, name = "Slack bot", type = AgentType.LLM), session = session).orEmpty()

    @Test
    fun `an agent in a direct message nobody linked is told linking exists, and handed the link`() {
        // Asked "let's link my account" without this, an agent searched the manual for six minutes and said there was no such thing.
        val said = briefed(slackSession(slackUser = "U0STRANGER"))
        assertThat(said).contains("not linked to an Orknux account").containsPattern("https?://[^ ]+/link/slack").contains("do not search the manual")

        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        assertThat(briefed(slackSession())).contains("from $user, whose Slack account is linked").doesNotContain("not linked to an Orknux account")
        assertThat(briefed(slackSession("C0PUBLIC1", "channel"))).contains("only from a direct message with this bot")
        // A conversation Slack did not start says nothing of Slack at all.
        assertThat(briefed(recorder.open(workspaceId, "chat", UUID.randomUUID().toString()))).doesNotContain("/link/slack")
    }

    @Test
    fun `from a direct message, the linked sender's Chrome answers`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        connect()
        val answered = mapper.readTree(run(slackSession()))
        assertThat(answered.path("text").asString("")).isEqualTo("[e1] heading \"Inbox\"")
        assertThat(seen.single()["action"]).isEqualTo("snapshot")
    }

    @Test
    fun `asked by an agent the direct message asked, it is still that person's Chrome`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        connect()
        val asked = recorder.openUnder(slackSession(), "Helper")
        assertThat(mapper.readTree(run(asked)).path("text").asString("")).isEqualTo("[e1] heading \"Inbox\"")
    }

    @Test
    fun `from a channel - a private one too - nothing runs, and the agent is told to ask for a direct message`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        connect()
        listOf(slackSession("C0PUBLIC1", "channel"), slackSession("G0PRIVATE", "group"), slackSession("C0PRIVATE", null)).forEach { session ->
            val said = error(run(session))
            assertThat(said).contains("Slack direct message").contains("Slack channel").contains("Nothing was run")
        }
        assertThat(seen).isEmpty()
    }

    @Test
    fun `from a direct message nobody linked, the agent is handed the link that starts the pairing`() {
        val said = error(run(slackSession(slackUser = "U0STRANGER")))
        assertThat(said).contains("has not linked their Slack account").containsPattern("https?://[^ ]+/link/slack")
    }

    @Test
    fun `a linked person with no extension connected, where Slack cannot be posted to, is given the install link and the page that pairs - never a pairing link`() {
        // A pairing link opens the client doors as its person: written into the agent's session, anybody reading it could use it.
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        val said = error(run(slackSession(), BrowserTools.TABS))
        assertThat(said).contains("No browser is connected").contains(InstallLinks.FALLBACK_CHROME).contains("/preferences#clients")
        assertThat(said).doesNotContainPattern("/pair/[A-Z0-9-]+")
    }

    @Test
    fun `linked to somebody who cannot open the workspace, it is not used`() {
        val outsider = "outsider-" + System.nanoTime()
        users.save(AppUser(username = outsider, displayName = "Outsider", type = UserType.INTERNAL))
        slackLinks.link(outsider, "T0TEAM001", "U0OUTSIDE", "Outsider", 42)
        assertThat(error(run(slackSession(slackUser = "U0OUTSIDE")))).contains("cannot open this agent's workspace")
    }

    @Test
    fun `from a direct message, the linked sender's computer answers through Orknux for Windows`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        connect(DeviceKind.DESKTOP)
        val answered = mapper.readTree(run(slackSession(), DesktopTools.WINDOWS))
        assertThat(answered.has("error")).`as`(answered.toString()).isFalse()
        assertThat(seen.single()["action"]).isEqualTo("windows")
    }

    @Test
    fun `the computer is refused from a channel, a private one too, and nothing reaches it`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        connect(DeviceKind.DESKTOP)
        listOf(slackSession("C0PUBLIC1", "channel"), slackSession("G0PRIVATE", "group")).forEach { session ->
            val said = error(run(session, DesktopTools.WINDOWS))
            assertThat(said).contains("The computer is only used from Orknux's own chat or from a Slack direct message").contains("Nothing was run")
        }
        assertThat(seen).isEmpty()
    }

    @Test
    fun `the computer from a direct message nobody linked hands the agent the link that starts the pairing`() {
        val said = error(run(slackSession(slackUser = "U0STRANGER"), DesktopTools.WINDOWS))
        assertThat(said).contains("has not linked their Slack account").contains("whose computer to use").containsPattern("https?://[^ ]+/link/slack")
    }

    @Test
    fun `a linked person with no computer connected, where Slack cannot be posted to, is given Orknux for Windows' install link - never a pairing link`() {
        slackLinks.link(user, "T0TEAM001", "U0SLACKER", "Slacker", 42)
        val said = error(run(slackSession(), DesktopTools.WINDOWS))
        assertThat(said).contains("Orknux for Windows").contains("https://orknux.ai/install/windows").contains("/preferences#clients")
        assertThat(said).doesNotContainPattern("/pair/[A-Z0-9-]+")
    }

    @Test
    fun `the pairing buttons name the device they pair`() {
        val desktop = io.mszymanski.orknux.server.slack.SlackLinkButtons.pairingBlocks(
            "https://orknux.ai/install/windows", "https://o.example/pair/K7P-4QX", 10,
            io.mszymanski.orknux.server.slack.PairingWords.of(DeviceKind.DESKTOP),
        )
        assertThat(desktop).contains("Install Orknux for Windows", "Pair my computer", "open Orknux for Windows").doesNotContain("Chrome")
        val browser = io.mszymanski.orknux.server.slack.SlackLinkButtons.pairingBlocks("https://x", "https://o.example/pair/K7P-4QX", 10)
        assertThat(browser).contains("Install the extension", "Pair my Chrome", "send `pair` for a new one")
    }
}
