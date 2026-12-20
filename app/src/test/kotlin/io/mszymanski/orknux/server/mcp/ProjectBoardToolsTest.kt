package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.issue.IssueBoardRepository
import io.mszymanski.orknux.server.issue.IssueProjectRepository
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatusRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Projects and boards through the orknux_* tools: the same services, rules and
 * audit lines as the page's, on both engines.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ProjectBoardToolsTest(
    @Autowired val surface: OrknuxTools,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val boards: IssueBoardRepository,
    @Autowired val projects: IssueProjectRepository,
    @Autowired val statuses: IssueStatusRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private lateinit var scope: OrknuxScope

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "Orknux tools-${System.nanoTime()}")).id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
    }

    private fun call(name: String, arguments: String = "{}", with: OrknuxScope = scope): JsonNode =
        mapper.readTree(surface.run(with, name, arguments))

    private fun open(title: String, project: String? = null): JsonNode {
        val where = project?.let { ""","project":"$it"""" }.orEmpty()
        return call("orknux_open_issue", """{"title":"$title"$where}""")
    }

    @Test
    fun `the tools are offered, and the writing ones only where the scope may write`() {
        val reading = surface.specs(OrknuxScope(workspaceId = workspaceId)).map { it.name }
        assertThat(reading).contains("orknux_projects", "orknux_boards", "orknux_board")
        assertThat(reading).doesNotContain("orknux_create_project", "orknux_create_board", "orknux_update_board", "orknux_delete_board", "orknux_board_columns", "orknux_move_issue_on_board")
        assertThat(surface.specs(scope).map { it.name }).contains(
            "orknux_create_project", "orknux_create_board", "orknux_update_board", "orknux_delete_board", "orknux_board_columns", "orknux_move_issue_on_board",
        )
        val issueTools = surface.specs(scope).filter { it.name in setOf("orknux_open_issue", "orknux_update_issue", "orknux_issues") }
        assertThat(issueTools).hasSize(3).allSatisfy { assertThat(it.parameters.map { p -> p.name }).contains("project") }
        assertThat(call("orknux_create_project", """{"name":"Nope"}""", OrknuxScope(workspaceId = workspaceId)).path("error").asString()).contains("may read")
    }

    @Test
    fun `a project is made, listed, filed into, filtered by, and an issue is moved between them keeping its number`() {
        val made = call("orknux_create_project", """{"name":"Website","key":"web","description":"The public site"}""")
        assertThat(made.path("created").asString()).isEqualTo("WEB")
        assertThat(call("orknux_create_project", """{"name":"Again","key":"WEB"}""").path("error").asString()).contains("already has a project with the key WEB")

        val first = open("First, in the default project")
        assertThat(first.path("project").asString()).isEqualTo("ORK")
        val second = open("In the website", "WEB")
        assertThat(second.path("project").asString()).isEqualTo("WEB")
        val number = second.path("issue").asInt()
        assertThat(open("Nowhere", "NOPE").path("error").asString()).contains("There is no project called NOPE")

        val listed = call("orknux_projects")
        assertThat(listed.path("projects").values().map { it.path("key").asString() }).containsExactlyInAnyOrder("ORK", "WEB")
        assertThat(listed.path("projects").values().single { it.path("key").asString() == "WEB" }.path("issues").asInt()).isEqualTo(1)

        val inWeb = call("orknux_issues", """{"project":"web"}""")
        assertThat(inWeb.path("issues").values().map { it.path("number").asInt() }).containsExactly(number)
        assertThat(inWeb.path("issues")[0].path("project").asString()).isEqualTo("WEB")
        assertThat(call("orknux_issues").path("issues")).hasSize(2)
        assertThat(call("orknux_issues", """{"project":"nope"}""").path("error").asString()).contains("There is no project")

        val moved = call("orknux_update_issue", """{"issue":$number,"project":"ORK"}""")
        assertThat(moved.path("project").asString()).isEqualTo("ORK")
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, number)!!.projectId)
            .isEqualTo(projects.withKey(workspaceId, "ORK")!!.id)
        assertThat(call("orknux_issue", """{"issue":$number}""").path("project").asString()).isEqualTo("ORK")

        assertThat(audit.findAll().map { it.message }).contains("Project WEB created", "Issue #$number moved to project ORK")
    }

    @Test
    fun `boards are made in a project, listed with their columns, read with their cards, changed and deleted`() {
        call("orknux_create_project", """{"name":"Website","key":"WEB"}""")
        open("Default one")
        val web = open("Web one", "WEB").path("issue").asInt()
        open("Web two", "WEB")

        val made = call("orknux_create_board", """{"name":"Web board","project":"WEB"}""")
        assertThat(made.path("project").asString()).isEqualTo("WEB")
        assertThat(call("orknux_create_board", """{"name":"Plain"}""").path("project").asString()).isEqualTo("ORK")
        assertThat(call("orknux_create_board", """{"name":"Broken","query":"status = Nowhere"}""").path("error").asString()).contains("There is no status")

        val listed = call("orknux_boards", """{"project":"WEB"}""")
        assertThat(listed.path("boards").values().map { it.path("name").asString() }).containsExactly("Web board")
        assertThat(listed.path("boards")[0].path("total").asInt()).isEqualTo(2)
        assertThat(listed.path("boards")[0].path("columns").values().map { it.path("column").asString() }).contains("OPEN", "CLOSED")
        assertThat(call("orknux_boards").path("boards")).hasSize(2)

        val one = call("orknux_board", """{"board":"web board"}""")
        val cards = one.path("columns").values().single { it.path("column").asString() == "OPEN" }.path("cards")
        assertThat(cards.values().map { it.path("title").asString() }).containsExactlyInAnyOrder("Web one", "Web two")

        val updated = call("orknux_update_board", """{"board":"Web board","name":"Site board","query":"title ~ one"}""")
        assertThat(updated.path("updated").asString()).isEqualTo("Site board")
        assertThat(call("orknux_board", """{"board":"Site board"}""").path("total").asInt()).isEqualTo(1)
        assertThat(call("orknux_update_board", """{"board":"Site board","project":"ORK"}""").path("project").asString()).isEqualTo("ORK")

        assertThat(call("orknux_delete_board", """{"board":"Plain"}""").path("deleted").asString()).isEqualTo("Plain")
        assertThat(boards.findAll().map { it.name }).containsExactly("Site board")
        assertThat(call("orknux_board", """{"board":"Plain"}""").path("error").asString()).contains("There is no board")
        assertThat(web).isPositive()
    }

    @Test
    fun `a card is moved to a column on a board, and only a card on that board`() {
        call("orknux_create_project", """{"name":"Website","key":"WEB"}""")
        val inOrk = open("Default one").path("issue").asInt()
        val inWeb = open("Web one", "WEB").path("issue").asInt()
        call("orknux_create_board", """{"name":"Web board","project":"WEB"}""")

        val moved = call("orknux_move_issue_on_board", """{"board":"Web board","issue":$inWeb,"column":"In progress"}""")
        assertThat(moved.path("column").asString()).isEqualTo("IN_PROGRESS")
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, inWeb)!!.status).isEqualTo("IN_PROGRESS")
        assertThat(audit.findAll().map { it.message }).contains("Issue #$inWeb picked up")

        assertThat(call("orknux_move_issue_on_board", """{"board":"Web board","issue":$inOrk,"column":"CLOSED"}""").path("error").asString())
            .contains("not a card on it")
        assertThat(call("orknux_move_issue_on_board", """{"board":"Web board","issue":$inWeb,"column":"Nowhere"}""").path("error").asString())
            .contains("There is no column")
    }

    @Test
    fun `columns are the statuses - added, renamed, reordered and removed, with the page's refusals`() {
        val added = call("orknux_board_columns", """{"action":"add","key":"wontfix","label":"Won't fix"}""")
        assertThat(added.path("columns").values().map { it.path("column").asString() }).contains("WONTFIX")
        assertThat(call("orknux_board_columns", """{"action":"add","key":"WONTFIX"}""").path("error").asString()).contains("already has an issue status")

        call("orknux_board_columns", """{"action":"rename","column":"WONTFIX","label":"Declined"}""")
        assertThat(statuses.findByWorkspaceIdOrderByPositionAscIdAsc(workspaceId).single { it.key == "WONTFIX" }.label).isEqualTo("Declined")

        val order = "WONTFIX,OPEN,IN_PROGRESS,REVIEW,CLOSED"
        val reordered = call("orknux_board_columns", """{"action":"reorder","order":"$order"}""")
        assertThat(reordered.path("columns").values().map { it.path("column").asString() }).containsExactly("WONTFIX", "OPEN", "IN_PROGRESS", "REVIEW", "CLOSED")

        open("Holds a status")
        assertThat(call("orknux_board_columns", """{"action":"remove","column":"OPEN"}""").path("error").asString()).contains("cannot be removed")
        assertThat(call("orknux_board_columns", """{"action":"remove","column":"Declined"}""").path("columns").values().map { it.path("column").asString() })
            .doesNotContain("WONTFIX")
        assertThat(call("orknux_board_columns", """{"action":"remove","column":"NOPE"}""").path("error").asString()).contains("There is no column")
    }
}
