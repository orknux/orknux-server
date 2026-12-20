package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * A box session pushes to GitHub with a connection its agent holds: git asks
 * the credential helper for `https://github.com` and is given the connection's
 * token. An agent without the connection is given nothing; and the token shows
 * nowhere the session is read from - not in a tool's answer, the box's log, or
 * the kept output.
 *
 * Driven through `git credential fill`, the step `git push` takes to get its
 * password, on the local runtime. A push to a live host cannot run in a test;
 * this proves the helper and the host rule that a push depends on.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxGitCredentialTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val events: BoxSessionEventRepository,
    @Autowired val outputs: BoxSessionOutputRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var connectionId = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "git-${System.nanoTime()}")).id)
        conversation = recorder.open(workspaceId, "chat", "push")
        connectionId = graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { createWorkspaceConnection(input: ${'$'}input) { id } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "Orknux GitHub", "type" to "HTTP",
                "url" to "https://api.github.com", "authType" to "BEARER_TOKEN", "secret" to SECRET,
            ),
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        agent = agents.save(
            Agent(workspaceId = workspaceId, name = "Pusher", type = AgentType.LLM).apply {
                boxLabels = listOf("local")
                connections = mutableListOf(connectionId)
            },
        )
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        events.deleteAll()
        outputs.deleteAll()
        sessions.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        connections.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap(), who: Agent = agent): JsonNode =
        mapper.readTree(tools.run(who, ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun opened(who: Agent = agent): Long {
        val answer = call("orkbox_open", who = who)
        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        return answer.path("session").asLong()
    }

    /** What git asks its helper for `https://github.com`, as the session's shell answers it. */
    private fun fillForGitHub(session: Long, who: Agent = agent): JsonNode = call(
        "orkbox_exec",
        mapOf(
            "session" to session,
            "command" to "printf 'protocol=https\\nhost=github.com\\n\\n' | git credential fill",
        ),
        who = who,
    )

    @Test
    fun `a granted agent's push gets the connection's token from the helper`() {
        val session = opened()
        val ran = fillForGitHub(session)
        assertThat(ran.path("exitCode").asInt()).describedAs(ran.toString()).isZero()
        // git was given the token - the answer shows it masked, as every secret is.
        assertThat(ran.path("stdout").stringValue()).contains("username=x-access-token").contains("password=***")
        assertThat(ran.toString()).doesNotContain(SECRET)
    }

    @Test
    fun `the helper gives the token to github dot com only, never to another host`() {
        val session = opened()
        val other = call(
            "orkbox_exec",
            mapOf(
                "session" to session,
                "command" to "printf 'protocol=https\\nhost=example.com\\n\\n' | git credential fill",
            ),
        )
        assertThat(other.path("stdout").stringValue()).doesNotContain("password=")
        assertThat(other.toString()).doesNotContain(SECRET)
    }

    @Test
    fun `an agent without the connection is given no helper and no token`() {
        val plain = agents.save(Agent(workspaceId = workspaceId, name = "Plain", type = AgentType.LLM).apply { boxLabels = listOf("local") })
        val session = opened(plain)
        val ran = fillForGitHub(session, who = plain)
        assertThat(ran.path("stdout").stringValue()).doesNotContain("password=")
        assertThat(ran.toString()).doesNotContain(SECRET)
    }

    @Test
    fun `the token appears in no line, log or kept output of the session`() {
        val session = opened()
        val ran = fillForGitHub(session)
        val execution = ran.path("execution").stringValue()
        assertThat(events.findAll().map { it.data }).noneMatch { it.contains(SECRET) }
        assertThat(outputs.findAll().map { it.text }).noneMatch { it.contains(SECRET) }
        assertThat(call("orkbox_output", mapOf("session" to session, "execution" to execution)).toString()).doesNotContain(SECRET)
        assertThat(lines.findAll().map { it.content.orEmpty() + it.result.orEmpty() }).noneMatch { it.contains(SECRET) }
        assertThat(sessions.findById(session).get().secretVariableIds).doesNotContain(SECRET)
    }

    @Test
    fun `only an https github api address names a git host`() {
        assertThat(BoxGitCredentials.gitHostOf("https://api.github.com")).isEqualTo("github.com")
        assertThat(BoxGitCredentials.gitHostOf("https://api.github.com/v3")).isEqualTo("github.com")
        assertThat(BoxGitCredentials.gitHostOf("http://api.github.com")).isNull()
        assertThat(BoxGitCredentials.gitHostOf("https://api.example.com")).isNull()
        assertThat(BoxGitCredentials.gitHostOf("https://github.com")).isNull()
    }

    companion object {
        const val SECRET = "gh-T0ken-value-27"
    }
}
