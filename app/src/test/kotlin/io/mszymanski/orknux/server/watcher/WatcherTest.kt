package io.mszymanski.orknux.server.watcher

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentTool
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.chat.ToolShed
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionEventDue
import io.mszymanski.orknux.server.llm.SessionEventKind
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.llm.SessionInbox
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Watchers as an agent meets them, and as the clock checks them. Issue #606.
 *
 * Setting one and every refusal `watcher_set` can give; listing and finishing;
 * the limits read from Admin Settings at the moment of asking; and the tick -
 * called here by hand, as the suite runs without db-scheduler - firing on a
 * match and waking the session through its inbox, timing out, and ending a
 * watcher whose tool was taken away. The watched tool is a workspace tool whose
 * source the test rewrites between ticks, which is how a result changes.
 */
@SpringBootTest
@Import(WatcherTest.Heard::class)
class WatcherTest(
    @Autowired val tools: WatcherTools,
    @Autowired val service: WatcherService,
    @Autowired val watchers: WatcherRepository,
    @Autowired val settings: WatcherSettings,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val agentTools: AgentToolRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val events: SessionEventRepository,
    @Autowired val inbox: SessionInbox,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val heard: CopyOnWriteArrayList<Long>,
) {

    @TestConfiguration
    class Heard {
        @Bean
        fun watcherHeard() = CopyOnWriteArrayList<Long>()

        @Bean
        fun watcherListener(watcherHeard: CopyOnWriteArrayList<Long>) = Listener(watcherHeard)
    }

    class Listener(private val heard: CopyOnWriteArrayList<Long>) {
        @org.springframework.context.event.EventListener
        fun due(event: SessionEventDue) {
            heard += event.sessionId
        }
    }

    private var workspaceId: Long = 0
    private var session: Long = 0
    private lateinit var agent: Agent
    private lateinit var tool: AgentTool

    @BeforeEach
    fun reset() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        session = recorder.open(workspaceId, "node", "watch")
        tool = agentTools.save(
            AgentTool(
                workspaceId = workspaceId,
                name = "buildStatus",
                description = "Says how the build is going.",
                source = returning("running"),
                typescript = returning("running"),
            ),
        )
        agent = agents.save(
            Agent(workspaceId = workspaceId, name = "Builder", type = AgentType.LLM, tools = mutableListOf("buildStatus")),
        )
        heard.clear()
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("watcher.") })
        watchers.deleteAll()
        events.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        agentTools.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun returning(status: String) =
        "export default async function buildStatus() { return { status: '$status', build: 41 }; }"

    private fun shed(of: Agent = agent): ToolShed = requireNotNull(tools.shed(of, session))

    private fun call(name: String, arguments: String, of: Agent = agent) =
        shed(of).run(ToolCall("1", name, arguments))

    private fun set(
        condition: String = """$[?(@.status == 'done')]""",
        type: String = "jsonpath",
        interval: Any = 15,
        timeout: Any = 600,
        toolName: String = "buildStatus",
        extra: String = "",
        agentCheck: Any? = null,
    ): String = call(
        WatcherTools.SET,
        """{"tool":"$toolName","arguments":{},"tool_result_path":"$","condition_type":"$type","condition":${json(condition)},""" +
            """"interval_seconds":$interval,"timeout_seconds":$timeout,""" +
            (agentCheck?.let { """"agent_check_interval_seconds":$it,""" } ?: "") + """"note":"tell the team"$extra}""",
    )

    private fun json(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun idIn(answer: String): Long = Regex("\"watcher\":(\\d+)").find(answer)!!.groupValues[1].toLong()

    /** Moves a watcher's next check into the past, so the next tick looks at it. */
    private fun due(id: Long) {
        val watcher = watchers.findById(id).orElseThrow()
        watcher.nextCheckAt = OffsetDateTime.now().minusSeconds(1)
        watchers.save(watcher)
    }

    private fun notes(): List<String> =
        // In the order they were written: findAll promises none, and last() once was the first.
        lines.findAll().filter { it.sessionId == session && it.kind == LlmSessionEventKind.SYSTEM }.sortedBy { it.id }.mapNotNull { it.content }

    @Test
    fun `the four tools are built-ins every agent holds, an existing one included`() {
        // An agent saved with no lists at all, as one written before watchers existed is.
        listOf(WatcherTools.SET, WatcherTools.LIST, WatcherTools.FINISH, WatcherTools.UPDATE).forEach {
            assertThat(BuiltInTools.GRANTED).contains(it)
            assertThat(BuiltInTools.granted(agent, it)).isTrue()
        }
        val lent = requireNotNull(BuiltInTools.lentTo(agent, shed()))
        assertThat(lent.specs().map { it.name })
            .containsExactly(WatcherTools.SET, WatcherTools.UPDATE, WatcherTools.LIST, WatcherTools.FINISH)

        // Hidden on the agent's page, neither offered nor answered.
        agent.hiddenTools = mutableListOf(WatcherTools.SET)
        val hidden = requireNotNull(BuiltInTools.lentTo(agent, shed()))
        assertThat(hidden.specs().map { it.name }).doesNotContain(WatcherTools.SET)
        assertThat(hidden.handles(WatcherTools.SET)).isFalse()

        // No session, nothing to wake: not offered at all.
        assertThat(tools.shed(agent, null)).isNull()
    }

    /**
     * The person's computer can be watched for. Its tools are lent per
     * conversation, not on the agent's list, so a watcher on desktop_windows -
     * "tell me when my computer is connected" - was refused as a tool the
     * agent does not have. Here nobody's computer is connected, so each look
     * answers that, which a pattern for a window does not match.
     */
    @Test
    fun `a watcher can call the person's desktop tools, which the agent's own list does not carry`() {
        agent.tools = mutableListOf("buildStatus", "desktop_windows")
        agent = agents.save(agent)
        assertThat(service.watchable(agent)).doesNotContain("desktop_windows")
        assertThat(service.watchable(agent, session)).contains("desktop_windows")

        val answer = set(condition = "\"windows\"\\s*:\\s*\\[\\s*\\{", type = "regex", toolName = "desktop_windows")
        assertThat(answer).contains("\"watcher\":")
        val id = idIn(answer)
        assertThat(watchers.findById(id).orElseThrow().tool).isEqualTo("desktop_windows")

        due(id)
        service.tick()
        val after = watchers.findById(id).orElseThrow()
        assertThat(after.status).isEqualTo(WatcherStatus.ACTIVE)
        assertThat(after.checks).isEqualTo(1)

        // Not lent to this agent, not watchable either.
        agent.tools = mutableListOf("buildStatus")
        agent = agents.save(agent)
        assertThat(service.watchable(agent, session)).doesNotContain("desktop_windows")
    }

    @Test
    fun `a watcher is set, written into the session log, audited, and listed`() {
        val answer = set()
        assertThat(answer).contains("\"watcher\":").contains("\"firstCheckInSeconds\":15")
        val id = idIn(answer)

        val watcher = watchers.findById(id).orElseThrow()
        assertThat(watcher.status).isEqualTo(WatcherStatus.ACTIVE)
        assertThat(watcher.agentId).isEqualTo(agent.id)
        assertThat(watcher.sessionId).isEqualTo(session)
        assertThat(watcher.arguments).isEqualTo("{}")
        assertThat(watcher.conditionKind).isEqualTo(WatcherConditionKind.JSONPATH)
        assertThat(watcher.expiresAt).isAfter(watcher.createdAt.plusSeconds(599))
        assertThat(watcher.nextCheckAt).isAfter(watcher.createdAt.plusSeconds(14))

        assertThat(notes().single()).startsWith("Watcher #$id set by Builder: buildStatus every 15s")
        assertThat(audit.findAll().map { it.message }).contains("Watcher #$id on buildStatus set by agent Builder")

        val listed = call(WatcherTools.LIST, "{}")
        assertThat(listed).contains("\"watcher\":$id").contains("buildStatus").contains("\"thisConversation\":true")
    }

    /** A label for whoever is debugging, with its limit told up front. #621. */
    /**
     * Every watcher long enough to have one looks for itself. A condition that
     * never matched used to run silently to its timeout, a week by default,
     * with nobody judging what came back; and an agent asked to choose the
     * spacing chose its timeout, which is no look at all.
     */
    @Test
    fun `a watcher's looks back off unless the agent gives them, and never past its end`() {
        val offered = shed().specs().single { it.name == WatcherTools.SET }
            .parameters.single { it.name == WatcherTools.AGENT_CHECK }
        assertThat(offered.required).isFalse()

        // The first look after the backoff's initial five minutes, and growing from there.
        val derived = idIn(set(interval = 180, timeout = 7200))
        watchers.findById(derived).orElseThrow().also {
            assertThat(it.agentCheckIntervalSeconds).isEqualTo(300)
            assertThat(it.agentCheckBackoff).isTrue()
        }

        // No sooner than the tool is called.
        val slow = idIn(set(interval = 400, timeout = 7200))
        assertThat(watchers.findById(slow).orElseThrow().agentCheckIntervalSeconds).isEqualTo(400)

        // Five minutes or less: the first look would never come.
        val none = idIn(set(timeout = 300))
        assertThat(watchers.findById(none).orElseThrow().agentCheckIntervalSeconds).isNull()

        // An agent check as long as the watcher would never come.
        assertThat(set(interval = 180, timeout = 7200, agentCheck = 7200)).contains("shorter than the 7200s")

        val given = idIn(set(timeout = 3600, agentCheck = 900))
        assertThat(watchers.findById(given).orElseThrow().agentCheckIntervalSeconds).isEqualTo(900)
        assertThat(watchers.findById(given).orElseThrow().agentCheckBackoff).isFalse()
        assertThat(call(WatcherTools.UPDATE, """{"watcher":$given,"agent_check_interval_seconds":0}"""))
            .contains("cannot be switched off")
        assertThat(call(WatcherTools.UPDATE, """{"watcher":$given,"agent_check_interval_seconds":3600}"""))
            .contains("ends before you look once")
        assertThat(watchers.findById(given).orElseThrow().agentCheckIntervalSeconds).isEqualTo(900)
    }

    /** One set before every watcher had looks is given the backoff at its next check, counted from when it was set. */
    @Test
    fun `a watcher set without looks is given them at its next check`() {
        val id = idIn(set(interval = 180, timeout = 7200))
        watchers.findById(id).orElseThrow().also {
            it.agentCheckIntervalSeconds = null
            it.nextAgentCheckAt = null
            watchers.save(it)
        }
        due(id)
        assertThat(service.tick()).isEqualTo(1)
        val given = watchers.findById(id).orElseThrow()
        assertThat(given.agentCheckIntervalSeconds).isEqualTo(300)
        assertThat(given.nextAgentCheckAt).isEqualTo(given.createdAt.plusSeconds(300))
        assertThat(given.agentCheckBackoff).isTrue()
    }

    /** 5 min, then each wait doubled, up to a day: the looks fall at 5, 15, 35, 75 ... minutes. */
    @Test
    fun `the default backoff doubles each wait up to a day`() {
        val minute = 60L
        assertThat(DEFAULT_LOOK_BACKOFF.looksWithin(2 * 3600)).containsExactly(5 * minute, 15 * minute, 35 * minute, 75 * minute)
        assertThat(DEFAULT_LOOK_BACKOFF.looksWithin(300)).isEmpty()
        assertThat(DEFAULT_LOOK_BACKOFF.after(16 * 3600)).isEqualTo(24 * 3600)
        assertThat(DEFAULT_LOOK_BACKOFF.after(24 * 3600)).isEqualTo(24 * 3600)
        // A week: the waits reach a day by the ninth look and stay there.
        assertThat(DEFAULT_LOOK_BACKOFF.looksWithin(7 * 24 * 3600)).hasSize(14)
    }

    /** All three parameters move the looks, a look grows the next wait, and a backoff that does not hold together is refused. */
    @Test
    fun `the backoff follows its parameters, and each look grows the next wait`() {
        val backoff = LookBackoff(initialSeconds = 600, multiplier = 3.0, maxSeconds = 3600)
        assertThat(backoff.looksWithin(10_000)).containsExactly(600L, 2400L, 6000L, 9600L)

        settings.setLookBackoff(backoff, "alice")
        assertThat(settings.lookBackoff()).isEqualTo(backoff)
        val id = idIn(set(interval = 180, timeout = 20_000))
        assertThat(watchers.findById(id).orElseThrow().agentCheckIntervalSeconds).isEqualTo(600)
        watchers.findById(id).orElseThrow().also {
            it.nextAgentCheckAt = OffsetDateTime.now().minusSeconds(1)
            watchers.save(it)
        }
        due(id)
        service.tick()
        assertThat(watchers.findById(id).orElseThrow().agentCheckIntervalSeconds).isEqualTo(1800)

        assertThat(LookBackoff(600, 2.0, 300).problem()).contains("at least the initial delay")
        assertThat(LookBackoff(600, 0.5, 3600).problem()).contains("multiplier")
        assertThatThrownBy { settings.setLookBackoff(LookBackoff(30, 2.0, 3600), "alice") }
            .isInstanceOf(WatcherLookBackoffInvalidException::class.java)
        assertThat(settings.lookBackoff()).isEqualTo(backoff)
    }

    @Test
    fun `a watcher carries a short description, bounded in what the agent is told`() {
        val offered = shed().specs().single { it.name == WatcherTools.SET }
            .parameters.single { it.name == WatcherTools.DESCRIPTION }
        assertThat(offered.description).startsWith("At most 100 characters")

        val id = idIn(set(extra = ""","description":"  nightly build of main  """"))
        assertThat(watchers.findById(id).orElseThrow().description).isEqualTo("nightly build of main")
        assertThat(WatcherView.of(watchers.findById(id).orElseThrow(), null).description).isEqualTo("nightly build of main")
        assertThat(call(WatcherTools.LIST, "{}")).contains("\"description\":\"nightly build of main\"")

        assertThat(set(extra = ""","description":"${"x".repeat(101)}""""))
            .contains("description is 101 characters")
        assertThat(watchers.findAll()).hasSize(1)

        call(WatcherTools.UPDATE, """{"watcher":$id,"description":"release branch"}""")
        assertThat(watchers.findById(id).orElseThrow().description).isEqualTo("release branch")
        call(WatcherTools.UPDATE, """{"watcher":$id,"description":""}""")
        assertThat(watchers.findById(id).orElseThrow().description).isNull()
    }

    @Test
    fun `watcher_set refuses what it cannot keep, saying why`() {
        assertThat(set(toolName = "deployProd")).contains("You have no tool called deployProd")
        // A tool the workspace has, not granted to this agent, is no tool of its.
        agentTools.save(AgentTool(workspaceId = workspaceId, name = "secret", source = "x", typescript = "x"))
        assertThat(set(toolName = "secret")).contains("You have no tool called secret")
        // Asking another agent is not something to poll.
        assertThat(set(toolName = "ask_agent")).contains("You have no tool called ask_agent")

        assertThat(set(condition = "$[?(@.status == ")).contains("not a JSONPath")
        assertThat(set(condition = "status")).contains("starts with \$")
        assertThat(set(condition = "(unclosed", type = "regex")).contains("not a regular expression")
        assertThat(set(type = "xpath")).contains("condition_type must be jsonpath or regex")
        assertThat(
            call(
                WatcherTools.SET,
                """{"tool":"buildStatus","arguments":{},"condition_type":"regex","condition":"done","interval_seconds":15,"timeout_seconds":600,"agent_check_interval_seconds":300}""",
            ),
        ).describedAs("tool_result_path is required").contains("tool_result_path")

        assertThat(set(interval = 14)).contains("at least 15")
        assertThat(set(timeout = settings.maxSeconds() + 1)).contains("at most ${settings.maxSeconds()} seconds")
        assertThat(set(timeout = 0)).contains("greater than zero")
        assertThat(set(interval = 60, timeout = 30)).contains("longer than timeout_seconds")
        assertThat(set(interval = "\"soon\"")).contains("whole number of seconds")
        assertThat(call(WatcherTools.SET, """{"tool":"buildStatus","tool_result_path":"$","arguments":"[1]","condition_type":"regex",
            "condition":"done","interval_seconds":15,"timeout_seconds":60,"agent_check_interval_seconds":300}""")).contains("must be a JSON object")

        assertThat(watchers.count()).isZero()
    }

    @Test
    fun `the limits are Admin Settings, read at the moment of asking`() {
        settings.setMinIntervalSeconds(30, "alice")
        settings.setMaxSeconds(120, "alice")
        settings.setMaxPerAgent(2, "alice")

        assertThat(shed().specs().first().description)
            .contains("at least 30").contains("at most 120").contains("at most 2 running")
        assertThat(set(interval = 15, timeout = 60)).contains("at least 30")
        assertThat(set(interval = 30, timeout = 121)).contains("at most 120 seconds")

        set(interval = 30, timeout = 120)
        set(interval = 30, timeout = 120)
        assertThat(set(interval = 30, timeout = 120))
            .contains("You already have 2 watchers running").contains(WatcherTools.FINISH)

        // Per agent: another agent has its own count.
        val other = agents.save(
            Agent(workspaceId = workspaceId, name = "Other", type = AgentType.LLM, tools = mutableListOf("buildStatus")),
        )
        assertThat(call(WatcherTools.SET, """{"tool":"buildStatus","tool_result_path":"$","condition_type":"regex","condition":"done",
            "interval_seconds":30,"timeout_seconds":60}""", of = other)).contains("\"watcher\":")

        // Zero switches them off, and a model is not offered what will not run.
        settings.setMaxPerAgent(0, "alice")
        assertThat(shed().specs()).isEmpty()
        assertThat(shed().handles(WatcherTools.SET)).isFalse()
    }

    @Test
    fun `watcher_list lists only the caller's own, running by default and ended ones when asked`() {
        val running = idIn(set())
        val ended = idIn(set(condition = "done", type = "regex"))
        call(WatcherTools.FINISH, """{"watcher":$ended}""")
        val other = agents.save(
            Agent(workspaceId = workspaceId, name = "Other", type = AgentType.LLM, tools = mutableListOf("buildStatus")),
        )
        val theirs = idIn(call(WatcherTools.SET, """{"tool":"buildStatus","tool_result_path":"$","condition_type":"regex","condition":"x",
            "interval_seconds":15,"timeout_seconds":60}""", of = other))

        val mine = call(WatcherTools.LIST, "{}")
        assertThat(mine).contains("\"watcher\":$running").doesNotContain("\"watcher\":$ended")
            .doesNotContain("\"watcher\":$theirs")
            .contains("\"state\":\"active\"").contains("\"timeoutSeconds\":600").contains("\"createdAt\":")
            .contains("\"arguments\":\"{}\"")

        val all = call(WatcherTools.LIST, """{"include_finished":true}""")
        assertThat(all).contains("\"watcher\":$running").contains("\"watcher\":$ended")
            .doesNotContain("\"watcher\":$theirs")
            .contains("\"state\":\"finished\"").contains("\"why\":\"Finished by Builder.\"")
        assertThat(call(WatcherTools.LIST, """{"include_finished":"true"}""")).contains("\"watcher\":$ended")
        assertThat(call(WatcherTools.LIST, """{"include_finished":false}""")).doesNotContain("\"watcher\":$ended")

        // And the other agent sees its own and nothing of this one's.
        val theirList = call(WatcherTools.LIST, """{"include_finished":true}""", of = other)
        assertThat(theirList).contains("\"watcher\":$theirs").doesNotContain("\"watcher\":$running")
    }

    @Test
    fun `a watcher is finished by the agent that set it, and by nobody else`() {
        val id = idIn(set())
        val other = agents.save(Agent(workspaceId = workspaceId, name = "Other", type = AgentType.LLM))
        assertThat(call(WatcherTools.FINISH, """{"watcher":$id}""", of = other)).contains("You have no watcher #$id")

        assertThat(call(WatcherTools.FINISH, """{"watcher":"$id"}""")).contains("\"finished\":$id")
        val ended = watchers.findById(id).orElseThrow()
        assertThat(ended.status).isEqualTo(WatcherStatus.FINISHED)
        assertThat(ended.finishedAt).isNotNull()
        assertThat(notes().last()).isEqualTo("Watcher #$id finished by Builder.")
        assertThat(call(WatcherTools.FINISH, """{"watcher":$id}""")).contains("already ended")
        assertThat(call(WatcherTools.LIST, "{}")).contains("\"watchers\":[]")

        // Finishing told the agent nothing: it did it itself.
        assertThat(events.findAll()).isEmpty()
        due(id)
        assertThat(service.tick()).isZero()
    }

    @Test
    fun `the tick calls the tool, waits while it does not match, and fires and wakes the session when it does`() {
        val id = idIn(set())

        // Not due yet: nothing is called.
        assertThat(service.tick()).isZero()

        due(id)
        assertThat(service.tick()).isEqualTo(1)
        val looked = watchers.findById(id).orElseThrow()
        assertThat(looked.status).isEqualTo(WatcherStatus.ACTIVE)
        assertThat(looked.checks).isEqualTo(1)
        assertThat(looked.lastResult).contains("running")
        assertThat(looked.nextCheckAt).isAfter(OffsetDateTime.now().plusSeconds(10))
        assertThat(heard).isEmpty()

        tool.source = returning("done")
        tool.typescript = returning("done")
        agentTools.save(tool)
        due(id)
        assertThat(service.tick()).isEqualTo(1)

        val fired = watchers.findById(id).orElseThrow()
        assertThat(fired.status).isEqualTo(WatcherStatus.FIRED)
        assertThat(fired.checks).isEqualTo(2)
        assertThat(fired.matched).contains("done")
        assertThat(fired.finishedAt).isNotNull()

        // Woken through the inbox, with what matched and the whole result in the message.
        assertThat(heard).containsExactly(session)
        val posted = events.findAll().single()
        assertThat(posted.kind).isEqualTo(SessionEventKind.WATCHER)
        assertThat(posted.body).startsWith("Watcher #$id fired.")
            .contains("on check 2").contains("Your note: tell the team.")
            .contains("What matched:").contains("\"build\":41").contains(WatcherTools.SET)
        assertThat(inbox.take(session).single()).isEqualTo(posted.body)

        assertThat(notes().last()).startsWith("Watcher #$id fired on check 2")

        // Once: it has ended.
        due(id)
        assertThat(service.tick()).isZero()
    }

    @Test
    fun `a regular expression is found anywhere in the result`() {
        // Set while it is still on its way: a condition already true sets nothing.
        tool.source = returning("Deploying to production")
        tool.typescript = tool.source
        agentTools.save(tool)
        val id = idIn(set(condition = """(?i)\bdeployed\b""", type = "regex"))
        tool.source = returning("Deployed to production")
        tool.typescript = tool.source
        agentTools.save(tool)
        due(id)
        service.tick()
        val fired = watchers.findById(id).orElseThrow()
        assertThat(fired.status).isEqualTo(WatcherStatus.FIRED)
        assertThat(fired.matched).isEqualTo("Deployed")
    }

    @Test
    fun `a watcher that never matches times out, and the agent is told`() {
        val id = idIn(set(interval = 15, timeout = 60))
        val watcher = watchers.findById(id).orElseThrow()
        // Its time is up: the last check is made, and it does not match.
        watchers.save(
            Watcher(
                id = watcher.id, workspaceId = watcher.workspaceId, sessionId = watcher.sessionId,
                agentId = watcher.agentId, agentName = watcher.agentName, tool = watcher.tool,
                arguments = watcher.arguments, conditionKind = watcher.conditionKind, condition = watcher.condition,
                intervalSeconds = watcher.intervalSeconds, timeoutSeconds = watcher.timeoutSeconds, note = watcher.note,
                createdAt = watcher.createdAt.minusSeconds(120), expiresAt = OffsetDateTime.now().minusSeconds(1),
                nextCheckAt = OffsetDateTime.now().minusSeconds(1),
            ),
        )

        assertThat(service.tick()).isEqualTo(1)
        val ended = watchers.findById(id).orElseThrow()
        assertThat(ended.status).isEqualTo(WatcherStatus.TIMED_OUT)
        assertThat(ended.checks).isEqualTo(1)
        assertThat(heard).containsExactly(session)
        assertThat(events.findAll().single().body).startsWith("Watcher #$id timed out")
            .contains("never matched").contains("running")
            // Told the wait is not settled, and what to do: an agent told only that it ended gave up on a review.
            .contains("has not happened").contains(WatcherTools.SET).contains("longer timeout_seconds").contains("say so")
        assertThat(notes().last()).startsWith("Watcher #$id timed out after 60s and 1 checks")
    }

    @Test
    fun `a watcher whose tool was taken from its agent ends rather than calling it`() {
        val id = idIn(set())
        agent.tools = mutableListOf()
        agents.save(agent)
        due(id)

        service.tick()
        val ended = watchers.findById(id).orElseThrow()
        assertThat(ended.status).isEqualTo(WatcherStatus.FAILED)
        assertThat(ended.checks).isZero()
        assertThat(ended.outcome).isEqualTo("buildStatus is no longer one of Builder's tools.")
        assertThat(events.findAll().single().body).contains("has ended without matching")
    }

    @Test
    fun `a stop from the page tells the agent, in its session`() {
        val id = idIn(set())
        service.stop(id, "alice")
        val stopped = watchers.findById(id).orElseThrow()
        assertThat(stopped.status).isEqualTo(WatcherStatus.STOPPED)
        assertThat(stopped.finishedBy).isEqualTo("alice")
        assertThat(heard).containsExactly(session)
        assertThat(events.findAll().single().body).contains("was stopped by alice")
        assertThat(notes().last()).isEqualTo("Watcher #$id stopped by alice from the Watchers page.")
    }

    /** The tool, answering with forty a's in it: what `(a|a?){60}b` never finishes failing to match. */
    private fun answeringWithAs() {
        tool.source = "export default async function buildStatus() { return { status: 'running', pad: 'a'.repeat(40) }; }"
        tool.typescript = tool.source
        agentTools.save(tool)
    }

    /** A watcher row as one set before any bound existed would have been saved. */
    private fun storedWatcher(condition: String, kind: WatcherConditionKind, dueSecondsAgo: Long): Long {
        val now = OffsetDateTime.now()
        return requireNotNull(
            watchers.save(
                Watcher(
                    workspaceId = workspaceId, sessionId = session, agentId = agent.id, agentName = agent.name,
                    tool = "buildStatus", arguments = "{}", conditionKind = kind, condition = condition,
                    intervalSeconds = 15, timeoutSeconds = 600, createdAt = now.minusSeconds(60),
                    expiresAt = now.plusSeconds(600), nextCheckAt = now.minusSeconds(dueSecondsAgo),
                ),
            ).id,
        )
    }

    @Test
    fun `a regular expression that will not finish matching is refused when it is set`() {
        answeringWithAs()
        val answer = assertTimeoutPreemptively<String>(Duration.ofSeconds(30)) { set(condition = "(a|a?){60}b", type = "regex") }
        assertThat(answer).contains("error").contains("seconds")
        assertThat(watchers.findAll()).isEmpty()
    }

    /**
     * The tick checks watchers one after another, so one whose match never
     * returned held every watcher after it, and the tick itself, for ever. It
     * ends that watcher with the reason, and goes on to the next.
     */
    @Test
    fun `a regular expression that will not finish matching ends its watcher and not the tick`() {
        answeringWithAs()
        val stuck = storedWatcher("(a|a?){60}b", WatcherConditionKind.REGEX, dueSecondsAgo = 10)
        val after = storedWatcher("""$[?(@.status == 'done')]""", WatcherConditionKind.JSONPATH, dueSecondsAgo = 1)

        assertThat(assertTimeoutPreemptively<Int>(Duration.ofSeconds(30)) { service.tick() }).isEqualTo(2)

        val ended = watchers.findById(stuck).orElseThrow()
        assertThat(ended.status).isEqualTo(WatcherStatus.FAILED)
        assertThat(ended.outcome).contains("regular expression")
        assertThat(events.findAll().single().body).contains("Watcher #$stuck").contains("has ended without matching")
        assertThat(watchers.findById(after).orElseThrow().checks).isEqualTo(1)
    }

    /**
     * A watcher on a verbose tool rewrote the whole of its answer into the row
     * on every check, and handed the whole of it to the agent on a wake-up.
     * Both get the beginning of it now, saying how much was left out.
     */
    @Test
    fun `a long result is kept, and told, as its beginning and how much was cut`() {
        fun answering(status: String) {
            tool.source = "export default async function buildStatus() { return { status: '$status', log: 'x'.repeat(50000) }; }"
            tool.typescript = tool.source
            agentTools.save(tool)
        }
        answering("running")
        val id = idIn(set())
        due(id)
        service.tick()
        val looked = watchers.findById(id).orElseThrow()
        assertThat(looked.lastResult!!.length).isLessThan(20_000)
        assertThat(looked.lastResult).startsWith("{").contains("more characters")

        answering("done")
        due(id)
        service.tick()
        val fired = watchers.findById(id).orElseThrow()
        assertThat(fired.status).isEqualTo(WatcherStatus.FIRED)
        assertThat(fired.matched!!.length).isLessThan(20_000)
        val told = events.findAll().single().body
        // What matched and what was returned, each cut to the setting: two excerpts, where it was two whole answers.
        assertThat(told.length).isLessThan(25_000)
        assertThat(told).contains("more characters").contains(WatcherTools.SET)
    }
}
