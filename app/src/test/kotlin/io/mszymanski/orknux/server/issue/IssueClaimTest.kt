package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.groupchat.GroupChatRepository
import io.mszymanski.orknux.server.mcp.IssueTools
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Claims that cannot collide, and filings that notice a duplicate (#47): two claims at once - exactly one wins and
 * the other is told who holds it and since when; `orknux_open_issue` answers a near-duplicate instead of filing,
 * unless it is filed anyway; and a channel linked to the tracker is told, in one line, of a claim, a filing and a
 * status change.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueClaimTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val issueTools: IssueTools,
    @Autowired val issues: IssueRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private lateinit var scope: OrknuxScope

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        issues.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "support")).id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder").forEach { (name, shown) ->
            val held = users.findByUsername(name)
            if (held == null) users.save(AppUser(username = name, displayName = shown, type = UserType.INTERNAL).also { it.resolvedAdmin = true })
            else if (held.displayName != shown || !held.resolvedAdmin) users.save(held.also { it.displayName = shown; it.resolvedAdmin = true })
        }
        issues.save(Issue(workspaceId = workspaceId, number = 1, title = "Agents cannot hear their channels", reporter = "alice"))
    }

    private fun json(text: String): JsonNode = mapper.readTree(text)

    private fun <T> asPerson(name: String, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(name, "n/a", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    @Test
    fun `claiming an unassigned issue assigns it to the caller, and claiming it again changes nothing`() {
        val first = json(tools.run(scope, "orknux_claim_issue", """{"issue": 1}"""))
        assertThat(first["claimed"].asBoolean()).isTrue()
        assertThat(first["assignee"].asString()).isEqualTo("Alice Admin")
        assertThat(first["alreadyYours"].asBoolean()).isFalse()
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.assignee!!.id).isEqualTo(users.findByUsername("alice")!!.id.toString())

        val again = json(tools.run(scope, "orknux_claim_issue", """{"issue": 1}"""))
        assertThat(again["claimed"].asBoolean()).isTrue()
        assertThat(again["alreadyYours"].asBoolean()).isTrue()
        assertThat(audit.findAll().map { it.message }.filter { it.contains("assigned to") }).hasSize(1)
    }

    @Test
    fun `an issue somebody holds is not taken, and the caller is told who holds it and since when`() {
        asPerson("bob") { tools.run(scope, "orknux_claim_issue", """{"issue": 1}""") }

        val refused = json(tools.run(scope, "orknux_claim_issue", """{"issue": 1}"""))

        assertThat(refused["claimed"].asBoolean()).isFalse()
        assertThat(refused["heldBy"].asString()).isEqualTo("Bob Builder")
        assertThat(refused["since"].asString()).isNotBlank()
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.assignee!!.id).isEqualTo(users.findByUsername("bob")!!.id.toString())
    }

    @Test
    fun `two claims at the same moment - exactly one wins, and the other is told who`() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(5) { round ->
                val number = round + 10
                issues.save(Issue(workspaceId = workspaceId, number = number, title = "Contended $round", reporter = "alice"))
                val gate = CountDownLatch(1)
                val answers = listOf("alice", "bob").map { who ->
                    pool.submit<JsonNode> {
                        gate.await()
                        asPerson(who) { json(tools.run(scope, "orknux_claim_issue", """{"issue": $number}""")) }
                    }
                }
                gate.countDown()
                val got = answers.map { it.get(30, TimeUnit.SECONDS) }

                assertThat(got.count { it["claimed"].asBoolean() }).describedAs("round $round: %s", got).isEqualTo(1)
                val winner = got.single { it["claimed"].asBoolean() }["assignee"].asString()
                val loser = got.single { !it["claimed"].asBoolean() }
                assertThat(loser["heldBy"].asString()).isEqualTo(winner)
                assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, number)!!.assignee!!.id)
                    .isEqualTo(users.findByUsername(if (winner == "Alice Admin") "alice" else "bob")!!.id.toString())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `an agent working a task claims as itself`() {
        agents.save(Agent(workspaceId = workspaceId, name = "Claude", type = AgentType.LLM))
        val working = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Claude")

        // No signed-in person behind it: the security context is empty, as it is for a task.
        val before = SecurityContextHolder.getContext()
        SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext())
        try {
            val taken = json(tools.run(working, "orknux_claim_issue", """{"issue": 1}"""))
            assertThat(taken["claimed"].asBoolean()).isTrue()
            assertThat(taken["assignee"].asString()).isEqualTo("Claude")
            val stranger = json(tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Nobody In Particular"), "orknux_claim_issue", """{"issue": 1}"""))
            assertThat(stranger["error"].asString()).contains("neither a person nor an agent")
        } finally {
            SecurityContextHolder.setContext(before)
        }
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.assignee!!.kind).isEqualTo(AssigneeKind.AGENT)
    }

    @Test
    fun `the Claim button is the same claim through GraphQL`() {
        val won = graphQlTester.document("""mutation { claimIssue(id: ${issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.id}) { claimed alreadyYours heldBy issue { assignee { name } } } }""")
            .execute().path("claimIssue.claimed").entity(Boolean::class.java).isEqualTo(true)
            .path("claimIssue.issue.assignee.name").entity(String::class.java).isEqualTo("Alice Admin")
        won.path("claimIssue.heldBy").valueIsNull()

        asPerson("bob") {
            graphQlTester.document("""mutation { claimIssue(id: ${issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.id}) { claimed heldBy since } }""")
                .execute().path("claimIssue.claimed").entity(Boolean::class.java).isEqualTo(false)
                .path("claimIssue.heldBy").entity(String::class.java).isEqualTo("Alice Admin")
                .path("claimIssue.since").hasValue()
        }
    }

    @Test
    fun `filing something that looks like an open issue answers that issue instead, unless it is filed anyway`() {
        val answer = json(issueTools.open(scope, """{"title": "Agents can't hear their channel as it happens"}"""))

        assertThat(answer["filed"].asBoolean()).isFalse()
        assertThat(answer["similar"].toList().map { n -> n["number"].asInt() }).containsExactly(1)
        assertThat(answer["note"].asString()).contains("file_anyway")
        assertThat(issues.findAll()).hasSize(1)

        val anyway = json(issueTools.open(scope, """{"title": "Agents can't hear their channel as it happens", "file_anyway": true}"""))
        assertThat(anyway["issue"].asInt()).isEqualTo(2)
        assertThat(issues.findAll()).hasSize(2)

        // A different thing is filed without a word.
        val other = json(issueTools.open(scope, """{"title": "Board cards cannot be moved with a menu"}"""))
        assertThat(other["issue"].asInt()).isEqualTo(3)
    }

    @Test
    fun `a closed issue, or an old one, is not offered as a duplicate`() {
        issues.findByWorkspaceIdAndNumber(workspaceId, 1)!!.let { it.status = IssueStatuses.CLOSED; issues.save(it) }

        val answer = json(issueTools.open(scope, """{"title": "Agents cannot hear their channels"}"""))

        assertThat(answer["issue"].asInt()).isEqualTo(2)
    }

    @Test
    fun `the form asks for the same list`() {
        graphQlTester.document("""{ similarIssues(workspaceId: $workspaceId, title: "Agents cannot hear their channel") { number title } }""")
            .execute().path("similarIssues[*].number").entityList(Int::class.java).containsExactly(1)
        graphQlTester.document("""{ similarIssues(workspaceId: $workspaceId, title: "Something else entirely") { number } }""")
            .execute().path("similarIssues").entityList(Any::class.java).hasSize(0)
        graphQlTester.document("""{ similarIssues(workspaceId: $workspaceId, title: "Agents") { number } }""")
            .execute().path("similarIssues").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `a channel linked to the tracker is told of a claim, a filing and a status change - and one that is not, is not`() {
        val linked = graphQlTester.document("""mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "Agents", people: ["bob"] }) { id } }""")
            .execute().path("createGroupChat.id").entity(Long::class.java).get()
        val unlinked = graphQlTester.document("""mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "Elsewhere", people: [] }) { id } }""")
            .execute().path("createGroupChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { linkGroupChatToTracker(id: $linked, linked: true) { trackerLinked } }""")
            .execute().path("linkGroupChatToTracker.trackerLinked").entity(Boolean::class.java).isEqualTo(true)

        tools.run(scope, "orknux_claim_issue", """{"issue": 1}""")
        issueTools.open(scope, """{"title": "Board cards cannot be moved with a menu"}""")
        tools.run(scope, "orknux_set_issue_status", """{"issue": 1, "status": "IN_PROGRESS"}""")

        fun lines(id: Long) = graphQlTester.document("""{ groupChatMessages(id: $id) { content authorName username agentId } }""").execute()
            .path("groupChatMessages").entityList(Map::class.java).get()
        val said = lines(linked)
        assertThat(said.map { it["content"] }).containsExactly(
            "Alice Admin claimed #1",
            "Alice Admin filed #2 Board cards cannot be moved with a menu",
            "Alice Admin moved #1 to In progress",
        )
        assertThat(said.map { it["authorName"] }.toSet()).containsExactly("Tracker")
        assertThat(said.map { it["username"] }.toSet()).containsExactly(null)
        assertThat(lines(unlinked)).isEmpty()

        graphQlTester.document("""mutation { linkGroupChatToTracker(id: $linked, linked: false) { trackerLinked } }""").execute()
        tools.run(scope, "orknux_set_issue_status", """{"issue": 1, "status": "CLOSED"}""")
        assertThat(lines(linked)).hasSize(3)
    }
}
