package io.mszymanski.orknux.server.personal

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.SlackRequesters
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.memory.MemoryCatalogRepository
import io.mszymanski.orknux.server.memory.MemoryRepository
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.slack.SlackLinkRepository
import io.mszymanski.orknux.server.slack.SlackLinks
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * Orknux Personal's memories: in a person's own conversation - their chat, their
 * Slack direct message - an agent has their private catalog beside the
 * workspace's and writes there by default; nobody else sees it, by any door;
 * and a conversation of the workspace's never meets it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class PersonalMemoryTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val briefing: AgentBriefing,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val catalogs: MemoryCatalogRepository,
    @Autowired val memories: MemoryRepository,
    @Autowired val requesters: SlackRequesters,
    @Autowired val slackLinks: SlackLinks,
    @Autowired val linkRows: SlackLinkRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val users: io.mszymanski.orknux.server.user.AppUserRepository,
) {
    private var workspaceId = 0L
    private lateinit var agent: Agent
    private val alice = "personal-alice-" + System.nanoTime()
    private val bob = "personal-bob-" + System.nanoTime()

    @BeforeEach
    fun arrange() {
        val crew = roles.save(Role(name = "personal-crew-" + System.nanoTime()))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "personal-" + System.nanoTime(), roles = mutableSetOf(crew))).id)
        listOf(alice, bob).forEach { users.save(io.mszymanski.orknux.server.user.AppUser(username = it, displayName = it, type = io.mszymanski.orknux.server.user.UserType.INTERNAL, roles = mutableSetOf(crew))) }
        // Granted nothing of the workspace's: a person's own catalog does not wait on a grant.
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
    }

    @AfterEach
    fun leave() {
        SecurityContextHolder.clearContext()
        linkRows.deleteAll()
    }

    private fun chatOf(owner: String): Long {
        val conversation = UUID.randomUUID().toString()
        val row = chats.save(ChatSession(workspaceId = workspaceId, conversationId = conversation, title = "chat", userId = owner))
        val session = recorder.open(workspaceId, "chat", conversation)
        row.llmSessionId = session
        chats.save(row)
        return session
    }

    private fun call(session: Long, name: String, arguments: Map<String, Any?>) =
        mapper.readTree(tools.run(agent, ToolCall("call", name, mapper.writeValueAsString(arguments)), session))

    private fun signIn(name: String, admin: Boolean = false) {
        val authorities = if (admin) listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMINS")) else emptyList()
        SecurityContextHolder.setContext(SecurityContextImpl(UsernamePasswordAuthenticationToken(name, "n/a", authorities)))
    }

    private fun catalogNames(): List<String> =
        graphQlTester.document("query(\$w: ID!) { memoryCatalogs(workspaceId: \$w) { name personal } }").variable("w", workspaceId).execute()
            .path("memoryCatalogs[*].name").entityList(String::class.java).get()

    @Test
    fun `in a person's own chat, an agent saves to their private catalog and finds it again, and nobody else sees it`() {
        val chat = chatOf(alice)
        val saved = call(chat, "memory_save", mapOf("title" to "Coffee", "content" to "Alice drinks it black."))
        assertThat(saved.path("catalog").asString("")).isEqualTo("Private ($alice)")
        val found = call(chat, "memory_search", mapOf("query" to "coffee"))
        assertThat(found.path("results").toString()).contains("Alice drinks it black.")
        assertThat(briefing.grants(agent, session = chat)).contains("Private ($alice)").contains("only they see")

        val own = requireNotNull(catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, alice))
        signIn(alice)
        assertThat(catalogNames()).contains("Private ($alice)")
        signIn(bob, admin = true)
        assertThat(catalogNames()).describedAs("an administrator does not see it either").doesNotContain("Private ($alice)")
        graphQlTester.document("query(\$c: ID!) { memories(catalogId: \$c) { totalElements } }").variable("c", own.id).execute()
            .errors().expect { it.message?.contains("catalog") == true }
        graphQlTester.document("mutation(\$id: ID!) { deleteMemoryCatalog(id: \$id) }").variable("id", own.id).execute()
            .path("deleteMemoryCatalog").entity(Boolean::class.java).isEqualTo(false)
    }

    @Test
    fun `a conversation of the workspace's - a workflow, a channel thread - never meets anybody's private catalog`() {
        chatOf(alice).let { call(it, "memory_save", mapOf("title" to "Coffee", "content" to "Alice drinks it black.")) }
        val workflow = recorder.open(workspaceId, "ticket", "t-" + System.nanoTime())
        val searched = call(workflow, "memory_search", mapOf("query" to "coffee"))
        assertThat(searched.toString()).doesNotContain("Alice drinks it black.")
        assertThat(briefing.grants(agent, session = workflow).orEmpty()).doesNotContain("Private (")
    }

    @Test
    fun `a Slack direct message from a linked account is that person's own, and a channel thread is not`() {
        slackLinks.link(alice, "T0MEM", "U0ALICE", "Alice", 42)
        fun thread(channel: String, type: String) = recorder.open(workspaceId, "slack_", "${System.nanoTime()}").also {
            requesters.heard(it, mapper.createObjectNode().put("connection", "42").put("channel", channel).put("channelType", type).put("user", "U0ALICE").put("slackWorkspaceId", "T0MEM"))
        }
        val direct = thread("D0ALICE", "im")
        assertThat(call(direct, "memory_save", mapOf("title" to "Team", "content" to "Alice works with Bob.")).path("catalog").asString(""))
            .isEqualTo("Private ($alice)")
        val channel = thread("C0GENERAL", "channel")
        assertThat(call(channel, "memory_search", mapOf("query" to "team")).toString()).doesNotContain("Alice works with Bob.")
    }

    @Test
    fun `a private memory deleted by an agent stays out of the workspace's recycle bin`() {
        val chat = chatOf(alice)
        call(chat, "memory_save", mapOf("title" to "Coffee", "content" to "Black."))
        call(chat, "memory_delete", mapOf("title" to "Coffee"))
        val own = requireNotNull(catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, alice))
        assertThat(memories.countByCatalogId(requireNotNull(own.id))).isZero()
        signIn(bob, admin = true)
        graphQlTester.document("query(\$w: ID!) { recycleBin(workspaceId: \$w) { totalElements content { name } } }").variable("w", workspaceId).execute()
            .path("recycleBin.content[*].name").entityList(String::class.java).doesNotContain("Coffee")
    }
}
