package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.connection.SlackChoice
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentTool
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.device.SlackRequesters
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.personal.PersonalAccess
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.slack.SlackLinkRepository
import io.mszymanski.orknux.server.slack.SlackLinks
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.repository.findByIdOrNull
import tools.jackson.databind.ObjectMapper

/**
 * A grant request in a Slack direct message, answered there with a button -
 * and only by somebody who administers the workspace, known here by the Slack
 * account they linked. Anybody else's press changes nothing.
 */
@SpringBootTest
class SlackGrantRequestTest(
    @Autowired val tools: AgentTools,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaceTools: AgentToolRepository,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val requesters: SlackRequesters,
    @Autowired val slackLinks: SlackLinks,
    @Autowired val linkRows: SlackLinkRepository,
    @Autowired val access: PersonalAccess,
    @Autowired val events: ApplicationEventPublisher,
    @Autowired val mapper: ObjectMapper,
    @Autowired val news: io.mszymanski.orknux.server.issue.IssueNewsRepository,
    @Autowired val inbox: io.mszymanski.orknux.server.llm.SessionEventRepository,
) {
    private var workspaceId = 0L
    private lateinit var agent: Agent
    private val boss = "grant-boss-" + System.nanoTime()
    private val member = "grant-member-" + System.nanoTime()

    @BeforeEach
    fun arrange() {
        val crew = roles.save(Role(name = "grant-crew-" + System.nanoTime()))
        val leads = roles.save(Role(name = "grant-leads-" + System.nanoTime()))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "grants-dm-" + System.nanoTime(), roles = mutableSetOf(crew, leads), adminRoles = mutableSetOf(leads))).id)
        users.save(AppUser(username = boss, displayName = "Boss", type = UserType.INTERNAL, roles = mutableSetOf(leads)))
        users.save(AppUser(username = member, displayName = "Member", type = UserType.INTERNAL, roles = mutableSetOf(crew)))
        slackLinks.link(boss, "T0G", "U0BOSS", "Boss", 42)
        slackLinks.link(member, "T0G", "U0MEMBER", "Member", 42)
        workspaceTools.save(AgentTool(workspaceId = workspaceId, name = "lookupOrder", description = "Finds an order.", source = "", typescript = ""))
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
    }

    @AfterEach
    fun leave() {
        requests.deleteAll()
        linkRows.deleteAll()
    }

    @Test
    fun `who administers a workspace is read off their roles and its administering ones`() {
        assertThat(access.administers(boss, workspaceId)).isTrue()
        assertThat(access.administers(member, workspaceId)).isFalse()
        assertThat(access.memberOf(member, workspaceId)).isTrue()
        assertThat(access.administers("nobody-" + System.nanoTime(), workspaceId)).isFalse()
    }

    @Test
    fun `a press from a Slack account that cannot grant changes nothing, and the administrator's grants it as them`() {
        val dm = recorder.open(workspaceId, "slack_", "${System.nanoTime()}")
        requesters.heard(dm, mapper.createObjectNode().put("connection", "42").put("channel", "D0BOSS").put("channelType", "im").put("user", "U0BOSS").put("slackWorkspaceId", "T0G").put("threadTs", "1.1"))
        tools.run(agent, ToolCall("call", GrantRequestTools.ASK, """{"tools":["lookupOrder"],"why":"to find orders"}"""), dm)
        val request = requests.findAll().single { it.kind == GrantRequestTools.KIND && it.chosen == null }

        fun press(slackUser: String) = events.publishEvent(
            SlackChoice(42, workspaceId, SlackQuestion.actionId(requireNotNull(request.id), GrantRequestTools.ACCEPT), listOf(GrantRequestTools.ACCEPT), slackUser, null, "D0BOSS", "1.2"),
        )

        press("U0MEMBER")
        press("U0UNLINKED")
        assertThat(requests.findByIdOrNull(request.id!!)?.chosen).describedAs("not somebody who administers it").isNull()
        assertThat(agents.findByIdOrNull(agent.id!!)?.tools.orEmpty()).doesNotContain("lookupOrder")

        press("U0BOSS")
        val answered = requests.findByIdOrNull(request.id!!)
        assertThat(answered?.chosen).isEqualTo(GrantRequestTools.ACCEPT)
        assertThat(answered?.chosenBy).isEqualTo(boss)
        assertThat(agents.findByIdOrNull(agent.id!!)?.tools.orEmpty()).contains("lookupOrder")
    }

    @Test
    fun `the buttons carry the request's own answers`() {
        val blocks = mapper.readTree(SlackQuestion.namedBlocks(7, "Helper asks for tools", listOf("lookupOrder (workspace tool)"), listOf(Triple("accept", "Accept", "primary"), Triple("refuse", "Refuse", "danger"))))
        val buttons = blocks.toList().last().path("elements").toList()
        assertThat(buttons.map { it.path("value").asString("") }).containsExactly("accept", "refuse")
        assertThat(buttons.map { SlackQuestion.parse(it.path("action_id").asString(""))?.second }).containsExactly("accept", "refuse")
    }

    /** A thread in a channel, started by [slackUser]: nobody there can grant. */
    private fun channelThread(slackUser: String = "U0MEMBER"): Long {
        val session = recorder.open(workspaceId, "slack_", "${System.nanoTime()}")
        requesters.heard(session, mapper.createObjectNode().put("connection", "42").put("channel", "C0TEAM").put("channelType", "channel").put("user", slackUser).put("slackWorkspaceId", "T0G").put("threadTs", "5.5"))
        return session
    }

    private fun call(session: Long, name: String, arguments: String) = mapper.readTree(tools.run(agent, ToolCall("call", name, arguments), session))

    private fun press(request: Long, option: String, slackUser: String) = events.publishEvent(
        SlackChoice(42, workspaceId, SlackQuestion.actionId(request, option), listOf(option), slackUser, null, "C0TEAM", "5.6"),
    )

    @Test
    fun `where nobody in the Slack conversation can grant, the agent is pointed at asking an administrator`() {
        val said = call(channelThread(), GrantRequestTools.ASK, """{"tools":["lookupOrder"],"why":"orders"}""")
        assertThat(said.path("error").asString("")).contains(GrantRequestTools.ESCALATE)
        assertThat(requests.findAll().filter { it.kind == GrantRequestTools.KIND }).isEmpty()
    }

    @Test
    fun `the person says yes, and the administrators are asked - and the first to accept grants it`() {
        val thread = channelThread()
        val offered = call(thread, GrantRequestTools.ESCALATE, """{"tools":["lookupOrder"],"why":"to find order 42"}""")
        assertThat(offered.path("status").asString("")).isNotEmpty()
        val question = requests.findAll().single { it.kind == GrantRequestTools.ESCALATE_KIND }

        // Somebody else in the channel cannot answer for the person who asked.
        press(requireNotNull(question.id), GrantRequestTools.YES, "U0BOSS")
        assertThat(requests.findByIdOrNull(question.id!!)?.chosen).isNull()

        press(question.id!!, GrantRequestTools.YES, "U0MEMBER")
        assertThat(requests.findByIdOrNull(question.id!!)?.chosen).isEqualTo(GrantRequestTools.YES)
        val grant = requests.findAll().single { it.kind == GrantRequestTools.KIND && it.chosen == null }
        assertThat(grant.question).contains("lookupOrder".let { "" }).contains("to find order 42")
        // The administrator's bell rang, linking to the conversation; the member's did not.
        val rung = news.findAll().filter { it.workspaceId == workspaceId }
        assertThat(rung.map { it.audienceName }).contains(boss).doesNotContain(member)
        assertThat(rung.first { it.audienceName == boss }.link).isEqualTo("/workspace/$workspaceId/sessions/$thread")
        assertThat(inbox.findAll().filter { it.sessionId == thread }.map { it.body }).anyMatch { it.contains("agreed to ask an administrator") }

        // The member cannot accept it; the administrator can.
        press(requireNotNull(grant.id), GrantRequestTools.ACCEPT, "U0MEMBER")
        assertThat(agents.findByIdOrNull(agent.id!!)?.tools.orEmpty()).doesNotContain("lookupOrder")
        press(grant.id!!, GrantRequestTools.ACCEPT, "U0BOSS")
        assertThat(agents.findByIdOrNull(agent.id!!)?.tools.orEmpty()).contains("lookupOrder")
    }

    @Test
    fun `the person says no, and nobody is asked`() {
        val thread = channelThread()
        call(thread, GrantRequestTools.ESCALATE, """{"tools":["lookupOrder"],"why":"orders"}""")
        val question = requests.findAll().single { it.kind == GrantRequestTools.ESCALATE_KIND }
        press(requireNotNull(question.id), GrantRequestTools.NO, "U0MEMBER")
        assertThat(requests.findAll().filter { it.kind == GrantRequestTools.KIND }).isEmpty()
        assertThat(inbox.findAll().filter { it.sessionId == thread }.map { it.body }).anyMatch { it.contains("did not want an administrator asked") }
    }
}
