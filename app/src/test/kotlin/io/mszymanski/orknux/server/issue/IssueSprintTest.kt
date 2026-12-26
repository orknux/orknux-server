package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.mcp.IssueTools
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.ProjectBoardTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Pageable
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.graphql.test.tester.GraphQlTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/** Sprints (#100): what a project's issues are listed under, from the page's door and from an agent's. */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueSprintTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val sprints: IssueSprintRepository,
    @Autowired val projects: IssueProjectRepository,
    @Autowired val events: IssueEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val issueTools: IssueTools,
    @Autowired val projectTools: ProjectBoardTools,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private var projectId = 0L

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "Sprints ${System.nanoTime()}")).id)
        projectId = made("createIssueProject", """workspaceId: $workspaceId, input: { name: "Server", key: "SRV" }""")
    }

    private fun run(document: String): GraphQlTester.Response = graphQlTester.document(document).execute()

    private fun made(mutation: String, arguments: String): Long =
        run("mutation { $mutation($arguments) { id } }").errors().verify().path("$mutation.id").entity(Long::class.java).get()

    private fun sprint(name: String, project: Long = projectId) = made("createIssueSprint", """projectId: $project, input: { name: "$name" }""")

    private fun file(title: String, more: String = "") = made("createIssue", """input: { workspaceId: $workspaceId, projectId: $projectId, title: "$title"$more }""")

    private fun refusal(document: String): String {
        var said = ""
        run(document).errors().satisfy { said = it.single().message.orEmpty() }
        return said
    }

    private fun titles(arguments: String): List<String> =
        run("""{ workspaceIssues(workspaceId: $workspaceId, $arguments) { content { title } } }""")
            .errors().verify().path("workspaceIssues.content[*].title").entityList(String::class.java).get()

    private fun sprintOf(issue: Long): Long? = issues.findById(issue).orElseThrow().sprintId

    private val scope get() = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Helper")

    private fun tool(answer: String): JsonNode = mapper.readTree(answer)

    @Test
    fun `an issue lands in the backlog, goes into a sprint and comes out again, and the history says so`() {
        val sprint = sprint("1.8.4")
        val issue = file("One")
        assertThat(sprintOf(issue)).describedAs("the backlog is where a new issue lands").isNull()

        run("""mutation { updateIssue(id: $issue, input: { sprintId: "$sprint" }) { sprint { name state } } }""")
            .errors().verify().path("updateIssue.sprint.name").entity(String::class.java).isEqualTo("1.8.4")
        // A save that does not mention it leaves it alone.
        run("""mutation { updateIssue(id: $issue, input: { title: "One again" }) { id } }""").errors().verify()
        assertThat(sprintOf(issue)).isEqualTo(sprint)
        run("""mutation { updateIssue(id: $issue, input: { sprintId: "" }) { id } }""").errors().verify()
        assertThat(sprintOf(issue)).isNull()

        assertThat(events.findByIssueIdOrderByAtAscIdAsc(issue).filter { it.kind == IssueEventKind.SPRINT }.map { it.was to it.became })
            .containsExactly(null to "1.8.4", "1.8.4" to null)
    }

    @Test
    fun `the list is asked for one sprint, for the backlog, and for what is unfinished`() {
        val sprint = sprint("Now")
        file("Planned in", """, sprintId: "$sprint"""")
        file("Done in", """, sprintId: "$sprint", status: "CLOSED"""")
        file("Loose")
        assertThat(titles("""sprintId: "$sprint"""")).containsExactlyInAnyOrder("Planned in", "Done in")
        assertThat(titles("""sprintId: "$sprint", unfinished: true""")).containsExactly("Planned in")
        assertThat(titles("""sprintId: """"")).containsExactly("Loose")
        assertThat(titles("unfinished: true")).containsExactlyInAnyOrder("Planned in", "Loose")
        run("""{ issueSprints(projectId: $projectId) { name issues closedIssues } }""").errors().verify()
            .path("issueSprints[0].issues").entity(Int::class.java).isEqualTo(2)
            .path("issueSprints[0].closedIssues").entity(Int::class.java).isEqualTo(1)
    }

    @Test
    fun `a project sends its new issues where its settings say, from both doors`() {
        val sprint = sprint("Current")
        run("""mutation { updateIssueProject(id: $projectId, input: { newIssuesSprintId: "$sprint" }) { newIssuesSprintId } }""")
            .errors().verify().path("updateIssueProject.newIssuesSprintId").entity(Long::class.java).isEqualTo(sprint)
        assertThat(sprintOf(file("By a person"))).isEqualTo(sprint)
        assertThat(sprintOf(file("Named the backlog", """, sprintId: """""))).isNull()
        val byAgent = tool(issueTools.open(scope, """{"title":"By an agent","project":"SRV"}""")).path("number").asInt()
        val filed = issues.findAll().single { it.workspaceId == workspaceId && it.title == "By an agent" }
        assertThat(filed.sprintId).describedAs("agent filed #$byAgent").isEqualTo(sprint)

        // Saved without mentioning it, it stays; emptied, it is the backlog again.
        run("""mutation { updateIssueProject(id: $projectId, input: { name: "Server side" }) { id } }""").errors().verify()
        assertThat(projects.findById(projectId).get().newIssuesSprintId).isEqualTo(sprint)
        run("""mutation { updateIssueProject(id: $projectId, input: { newIssuesSprintId: "" }) { id } }""").errors().verify()
        assertThat(sprintOf(file("After"))).isNull()
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message })
            .contains("New issues of project SRV go to sprint Current", "New issues of project SRV go to the backlog")
    }

    @Test
    fun `closing moves the unfinished issues, and new ones follow them`() {
        val now = sprint("Now")
        val next = sprint("Next")
        val open = file("Open", """, sprintId: "$now"""")
        val done = file("Done", """, sprintId: "$now", status: "CLOSED"""")
        run("""mutation { updateIssueProject(id: $projectId, input: { newIssuesSprintId: "$now" }) { id } }""").errors().verify()

        assertThat(refusal("""mutation { closeIssueSprint(id: $now, unfinished: MOVE) { id } }""")).contains("Pick another open sprint")
        assertThat(refusal("""mutation { closeIssueSprint(id: $now, unfinished: MOVE, moveTo: $now) { id } }""")).contains("Pick another open sprint")
        run("""mutation { closeIssueSprint(id: $now, unfinished: MOVE, moveTo: $next) { state issues } }""").errors().verify()
            .path("closeIssueSprint.state").entity(String::class.java).isEqualTo("CLOSED")
            .path("closeIssueSprint.issues").entity(Int::class.java).isEqualTo(1)
        assertThat(sprintOf(open)).isEqualTo(next)
        assertThat(sprintOf(done)).isEqualTo(now)
        assertThat(sprintOf(file("New"))).isEqualTo(next)

        // Nothing is put in a closed one, and it can be opened again.
        assertThat(refusal("""mutation { updateIssue(id: $open, input: { sprintId: "$now" }) { id } }""")).contains("Sprint Now is closed")
        run("""mutation { updateIssue(id: $done, input: { sprintId: "$now", title: "Done, renamed" }) { id } }""").errors().verify()
        run("""mutation { startIssueSprint(id: $now) { state closedAt } }""").errors().verify()
            .path("startIssueSprint.state").entity(String::class.java).isEqualTo("ACTIVE")
    }

    @Test
    fun `closing can send them to the backlog or keep them, and deleting empties a sprint`() {
        val first = sprint("First")
        val kept = sprint("Kept")
        val gone = sprint("Gone")
        val a = file("A", """, sprintId: "$first"""")
        val b = file("B", """, sprintId: "$kept"""")
        val c = file("C", """, sprintId: "$gone"""")
        run("""mutation { updateIssueProject(id: $projectId, input: { newIssuesSprintId: "$gone" }) { id } }""").errors().verify()
        run("""mutation { closeIssueSprint(id: $first, unfinished: BACKLOG) { id } }""").errors().verify()
        run("""mutation { closeIssueSprint(id: $kept, unfinished: KEEP) { id } }""").errors().verify()
        run("""mutation { deleteIssueSprint(id: $gone) }""").errors().verify()
        assertThat(sprintOf(a)).isNull()
        assertThat(sprintOf(b)).isEqualTo(kept)
        assertThat(sprintOf(c)).isNull()
        assertThat(sprints.findById(gone)).isEmpty
        assertThat(projects.findById(projectId).get().newIssuesSprintId).isNull()
    }

    @Test
    fun `a sprint is its project's, its name is its own while open, and its dates run forwards`() {
        val here = sprint("Alpha")
        val other = made("createIssueProject", """workspaceId: $workspaceId, input: { name: "Website", key: "WEB" }""")
        val there = sprint("Alpha", other)
        val issue = file("One", """, sprintId: "$here"""")
        assertThat(refusal("""mutation { updateIssue(id: $issue, input: { sprintId: "$there" }) { id } }""")).contains("no sprint with id $there")
        assertThat(refusal("""mutation { createIssueSprint(projectId: $projectId, input: { name: "alpha" }) { id } }""")).contains("already has an open sprint")
        assertThat(refusal("""mutation { createIssueSprint(projectId: $projectId, input: { name: "Backlog" }) { id } }""")).contains("already has an open sprint")
        assertThat(refusal("""mutation { createIssueSprint(projectId: $projectId, input: { name: "B", startsOn: "2027-01-05", endsOn: "2027-01-01" }) { id } }"""))
            .contains("cannot end before it starts")
        assertThat(refusal("""mutation { createIssueSprint(projectId: $projectId, input: { name: "B", startsOn: "soon" }) { id } }""")).contains("is not a date")
        run("""mutation { updateIssueSprint(id: $here, input: { startsOn: "2027-01-01", endsOn: "2027-01-14", goal: "Ship" }) { startsOn endsOn goal name } }""")
            .errors().verify().path("updateIssueSprint.endsOn").entity(String::class.java).isEqualTo("2027-01-14")
        run("""mutation { updateIssueSprint(id: $here, input: { startsOn: "" }) { startsOn endsOn } }""").errors().verify()
            .path("updateIssueSprint.startsOn").valueIsNull()
            .path("updateIssueSprint.endsOn").entity(String::class.java).isEqualTo("2027-01-14")

        // Moved to another project, it arrives in the backlog.
        run("""mutation { updateIssue(id: $issue, input: { projectId: $other }) { id } }""").errors().verify()
        assertThat(sprintOf(issue)).isNull()

        run("""mutation { closeIssueSprint(id: $here, unfinished: KEEP) { id } }""").errors().verify()
        sprint("Alpha")
        assertThat(refusal("""mutation { startIssueSprint(id: $here) { id } }""")).contains("already has an open sprint")
    }

    @Test
    fun `a board's query can ask for a sprint`() {
        val alpha = sprint("Alpha two")
        file("In", """, sprintId: "$alpha"""")
        file("Out")
        fun found(query: String): List<String> {
            val board = made("createIssueBoard", """workspaceId: $workspaceId, projectId: $projectId, name: "B${System.nanoTime()}", query: "${query.replace("\"", "\\\"")}"""")
            return run("""{ issueBoard(id: $board) { columns { issues { title } } } }""").errors().verify()
                .path("issueBoard.columns[*].issues[*].title").entityList(String::class.java).get()
        }
        assertThat(found("""sprint = "Alpha two"""")).containsExactly("In")
        assertThat(found("sprint is EMPTY")).containsExactly("Out")
        assertThat(found("""sprint != "Alpha two"""")).containsExactly("Out")
        assertThat(found("sprint = activeSprints()")).isEmpty()
        run("""mutation { startIssueSprint(id: $alpha) { id } }""").errors().verify()
        assertThat(found("sprint in (activeSprints())")).containsExactly("In")
        run("""{ checkIssueQuery(workspaceId: $workspaceId, projectId: $projectId, query: "sprint = Nope") { message } }""").errors().verify()
            .path("checkIssueQuery.message").entity(String::class.java).satisfies { assertThat(it).contains("There is no sprint \"Nope\"") }
    }

    @Test
    fun `an agent reads the sprints, files into one and moves an issue between them, and cannot use a closed one`() {
        val sprint = sprint("Agents")
        val old = sprint("Old")
        run("""mutation { closeIssueSprint(id: $old, unfinished: KEEP) { id } }""").errors().verify()
        val listed = tool(projectTools.run(scope, "orknux_projects", "{}")).path("projects").toList().single { it.path("key").asString() == "SRV" }
        assertThat(listed.path("sprints").toList().map { it.path("name").asString() }).containsExactly("Agents")
        assertThat(listed.path("new_issues_go_to").asString()).isEqualTo("backlog")

        issueTools.open(scope, """{"title":"Filed in","project":"SRV","sprint":"agents"}""")
        val filed = issues.findAll().single { it.workspaceId == workspaceId && it.title == "Filed in" }
        assertThat(filed.sprintId).isEqualTo(sprint)
        assertThat(tool(issueTools.one(scope, """{"issue":${filed.number}}""")).path("sprint").asString()).isEqualTo("Agents")
        assertThat(tool(issueTools.list(scope, """{"sprint":"Agents"}""")).path("matching").asInt()).isEqualTo(1)
        assertThat(tool(issueTools.list(scope, """{"sprint":"backlog"}""")).path("matching").asInt()).isZero()
        assertThat(tool(issueTools.list(scope, """{"sprint":"nope"}""")).path("error").asString()).contains("no sprint called nope")

        assertThat(tool(issueTools.update(scope, """{"issue":${filed.number},"sprint":"Old"}""")).path("error").asString()).contains("Sprint Old is closed")
        assertThat(sprintOf(filed.id!!)).isEqualTo(sprint)
        issueTools.update(scope, """{"issue":${filed.number},"sprint":"backlog"}""")
        assertThat(sprintOf(filed.id!!)).isNull()
        assertThat(tool(issueTools.open(scope, """{"title":"Nowhere","project":"SRV","sprint":"Nope"}""")).path("error").asString()).contains("it has: Agents")
    }

    @Test
    fun `a workspace with sprints in it can be deleted`() {
        val sprint = sprint("Doomed")
        val issue = file("Doomed issue", """, sprintId: "$sprint"""")
        run("""mutation { updateIssueProject(id: $projectId, input: { newIssuesSprintId: "$sprint" }) { id } }""").errors().verify()
        assertThat(issues.findAll(issueFilter(workspaceId, null, null, sprint = InSprint(sprint)), Pageable.unpaged()).content.single().id).isEqualTo(issue)
        workspaces.deleteById(workspaceId)
        workspaces.flush()
        assertThat(sprints.findById(sprint)).isEmpty
        assertThat(issues.findById(issue)).isEmpty
    }
}
