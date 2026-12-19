package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Boards: a JQL-style query over a workspace's issues, drawn as a column per
 * status. Driven through the API the page uses, on issues filed through it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueBoardTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val agents: AgentRepository,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "boards-${System.nanoTime()}")).id)
        file("Login fails on Safari", status = "OPEN", labels = listOf("p1", "web"))
        file("Export is slow", status = "IN_PROGRESS", labels = listOf("p2"))
        file("Typo on the pricing page", status = "CLOSED", labels = listOf("web"))
        file("Crash when saving a draft", status = "OPEN", labels = listOf("p1"))
    }

    private fun file(title: String, status: String, labels: List<String>) {
        val id = graphQlTester.document(
            """mutation(${'$'}labels: [String!]) { createIssue(input: { workspaceId: $workspaceId, title: "$title", labels: ${'$'}labels }) { id } }""",
        ).variable("labels", labels).execute().errors().verify().path("createIssue.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateIssue(id: $id, input: { status: "$status" }) { id } }""").execute().errors().verify()
    }

    private fun check(query: String) = graphQlTester.document(
        """query(${'$'}q: String!) { checkIssueQuery(workspaceId: $workspaceId, query: ${'$'}q) { valid message position count } }""",
    ).variable("q", query).execute().errors().verify()

    private fun count(query: String): Int = check(query).path("checkIssueQuery.count").entity(Int::class.java).get()

    @Test
    fun `a query reads like JQL, and finds what it says`() {
        assertThat(count("")).isEqualTo(4)
        assertThat(count("labels = p1")).isEqualTo(2)
        assertThat(count("status = Open AND labels = p1")).isEqualTo(2)
        assertThat(count("status in (Open, \"In progress\")")).isEqualTo(3)
        assertThat(count("status != Closed AND NOT labels = p1")).isEqualTo(1)
        assertThat(count("labels = web OR labels = p2")).isEqualTo(3)
        assertThat(count("text ~ safari")).isEqualTo(1)
        assertThat(count("title ~ \"pricing\"")).isEqualTo(1)
        assertThat(count("assignee is EMPTY")).isEqualTo(4)
        assertThat(count("reporter = currentUser()")).isEqualTo(4)
        assertThat(count("created >= -1d AND updated <= now()")).isEqualTo(4)
        assertThat(count("number in (1, 2) ORDER BY number ASC")).isEqualTo(2)
        assertThat(count("labels is EMPTY")).isEqualTo(0)
    }

    @Test
    fun `a query that does not read, or names what is not here, says where`() {
        check("status = Nowhere").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
            .path("checkIssueQuery.message").entity(String::class.java).isEqualTo("There is no status \"Nowhere\" here")
            .path("checkIssueQuery.position").entity(Int::class.java).isEqualTo(10)
        check("status in (Open").path("checkIssueQuery.message").entity(String::class.java).isEqualTo("A list is closed with )")
        check("colour = red").path("checkIssueQuery.message").entity(String::class.java).satisfies({ assertThat(it).startsWith("There is no field \"colour\"") })
            .path("checkIssueQuery.position").entity(Int::class.java).isEqualTo(1)
        check("labels = p1 AND").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
    }

    @Test
    fun `a board card carries its resolved assignee name and kind`() {
        val bobId = requireNotNull(
            users.save(
                (users.findByUsername("bob") ?: AppUser(username = "bob", displayName = "Bob Builder", type = UserType.INTERNAL))
                    .apply { displayName = "Bob Builder" },
            ).id,
        )
        val agentId = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Board helper", type = AgentType.LLM)).id,
        )
        graphQlTester.document(
            """mutation { createIssue(input: { workspaceId: $workspaceId, title: "User card", assigneeKind: USER, assigneeId: "$bobId" }) { id } }""",
        ).execute().errors().verify()
        graphQlTester.document(
            """mutation { createIssue(input: { workspaceId: $workspaceId, title: "Agent card", assigneeKind: AGENT, assigneeId: "$agentId" }) { id } }""",
        ).execute().errors().verify()

        val boardId = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Assigned", query: "") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        val drawn = graphQlTester.document(
            """{ issueBoard(id: $boardId) { columns { status issues { title assignee assigneeKind } } } }""",
        ).execute().errors().verify()
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[?(@.title == 'User card')].assignee")
            .entityList(String::class.java).containsExactly("Bob Builder")
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[?(@.title == 'User card')].assigneeKind")
            .entityList(String::class.java).containsExactly("USER")
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[?(@.title == 'Agent card')].assignee")
            .entityList(String::class.java).containsExactly("Board helper")
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[?(@.title == 'Agent card')].assigneeKind")
            .entityList(String::class.java).containsExactly("AGENT")
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[?(@.title == 'Login fails on Safari')].assignee")
            .matchesJson("[null]")
    }

    @Test
    fun `a board draws a column per status with the cards its query finds, in its order`() {
        val id = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Urgent", query: "labels = p1 OR status = In_progress ORDER BY number DESC") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        val drawn = graphQlTester.document(
            """{ issueBoard(id: $id) { total cut columns { status total issues { number title labels } } } }""",
        ).execute().errors().verify()
        drawn.path("issueBoard.total").entity(Int::class.java).isEqualTo(3)
        drawn.path("issueBoard.columns[*].status").entityList(String::class.java).contains("OPEN", "IN_PROGRESS", "CLOSED")
        drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[*].title").entityList(String::class.java)
            .containsExactly("Crash when saving a draft", "Login fails on Safari")
        drawn.path("issueBoard.columns[?(@.status == 'CLOSED')].total").entityList(Int::class.java).containsExactly(0)

        // A second board of the same name is refused; one that does not read is refused before it is saved.
        graphQlTester.document("""mutation { createIssueBoard(workspaceId: $workspaceId, name: "urgent", query: "") { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("already a board called") }
        graphQlTester.document("""mutation { createIssueBoard(workspaceId: $workspaceId, name: "Broken", query: "status = Nowhere") { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("There is no status") }
    }
}
