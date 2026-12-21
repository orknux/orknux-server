package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser

/**
 * Projects: what a workspace's issues and boards belong to. Driven through the
 * API the page uses, on both engines - the suite runs on Postgres and on SQLite,
 * and so does this.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueProjectTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val boards: IssueBoardRepository,
    @Autowired val projects: IssueProjectRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val jdbc: JdbcTemplate,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "Orknux next-${System.nanoTime()}")).id)
    }

    private fun file(title: String, projectId: Long? = null): Long {
        val project = projectId?.let { ", projectId: $it" }.orEmpty()
        return graphQlTester.document(
            """mutation { createIssue(input: { workspaceId: $workspaceId, title: "$title"$project }) { id } }""",
        ).execute().errors().verify().path("createIssue.id").entity(Long::class.java).get()
    }

    private fun newProject(name: String, key: String? = null): Long {
        val keyed = key?.let { ", key: \"$it\"" }.orEmpty()
        return graphQlTester.document(
            """mutation { createIssueProject(workspaceId: $workspaceId, input: { name: "$name"$keyed }) { id } }""",
        ).execute().errors().verify().path("createIssueProject.id").entity(Long::class.java).get()
    }

    private fun projectOf(number: Int) = graphQlTester.document(
        """{ workspaceIssue(workspaceId: $workspaceId, number: $number) { number project { key } } }""",
    ).execute().errors().verify().path("workspaceIssue.project.key").entity(String::class.java).get()

    @Test
    fun `the migration's data step puts every old issue and board in a project named after its workspace`() {
        val first = workspaces.save(Workspace(name = "Support desk ${System.nanoTime()}")).id!!
        val second = workspaces.save(Workspace(name = "42 ${System.nanoTime()}")).id!!
        listOf(first to 1, first to 2, second to 1).forEach { (workspace, number) ->
            issues.save(Issue(workspaceId = workspace, number = number, title = "Old $number", reporter = "alice"))
        }
        boards.save(IssueBoard(workspaceId = first, name = "Old board", createdBy = "alice"))

        // What the migration does to what was there before it: the same statements, from the file of the engine under test.
        jdbc.execute("UPDATE workspace_issue SET project_id = NULL")
        jdbc.execute("UPDATE issue_board SET project_id = NULL")
        jdbc.execute("DELETE FROM issue_project")
        val engine = if (jdbc.dataSource!!.connection.use { it.metaData.databaseProductName }.contains("SQLite", true)) "sqlite" else "postgresql"
        val migration = if (engine == "sqlite") "V456__issue_projects.sql" else "V777__issue_projects.sql"
        val sql = requireNotNull(javaClass.getResource("/db/migration/$engine/$migration")).readText()
            .lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
        sql.split(';').map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("CREATE", true) && !it.startsWith("ALTER", true) }
            .forEach { jdbc.execute(it) }

        val named = projects.findByWorkspaceIdOrderByNameAsc(first).single()
        assertThat(named.name).startsWith("Support desk")
        assertThat(named.key).isEqualTo("SUP")
        assertThat(projects.findByWorkspaceIdOrderByNameAsc(second).single().key).describedAs("a name with too few letters").isEqualTo("WS")
        assertThat(issues.findAll().filter { it.workspaceId == first }).allSatisfy { assertThat(it.projectId).isEqualTo(named.id) }
        assertThat(issues.findAll().filter { it.projectId == null }).describedAs("no issue is left without a project").isEmpty()
        assertThat(boards.findAll().single { it.workspaceId == first }.projectId).isEqualTo(named.id)
    }

    @Test
    fun `a workspace's first issue lands in the project named after it, and numbers run per workspace`() {
        file("First")
        file("Second")
        val held = projects.findByWorkspaceIdOrderByNameAsc(workspaceId).single()
        assertThat(held.name).startsWith("Orknux next")
        assertThat(held.key).isEqualTo("ORK")
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, 2)!!.projectId).isEqualTo(held.id)
    }

    @Test
    fun `a project is made, renamed, archived and deleted under the rules`() {
        file("Seed")
        val web = newProject("Website", "WEB")
        val made = graphQlTester.document(
            """{ issueProjects(workspaceId: $workspaceId) { key name archived issues boards } }""",
        ).execute().errors().verify()
        made.path("issueProjects[*].key").entityList(String::class.java).contains("ORK", "WEB").hasSize(2)

        // A key is capital letters and unique; a name is not used twice.
        graphQlTester.document("""mutation { createIssueProject(workspaceId: $workspaceId, input: { name: "Other", key: "WEB" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("already has a project with the key WEB") }
        graphQlTester.document("""mutation { createIssueProject(workspaceId: $workspaceId, input: { name: "Other", key: "w3b" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("capital letters") }
        graphQlTester.document("""mutation { createIssueProject(workspaceId: $workspaceId, input: { name: "website" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("already has a project called") }
        // Without a key one is made from the name.
        newProject("Desktop client")
        assertThat(projects.withKey(workspaceId, "DES")).isNotNull()

        graphQlTester.document("""mutation { updateIssueProject(id: $web, input: { name: "Public website" }) { name key } }""")
            .execute().errors().verify().path("updateIssueProject.name").entity(String::class.java).isEqualTo("Public website")

        graphQlTester.document("""mutation { archiveIssueProject(id: $web, archived: true) { archived } }""")
            .execute().errors().verify().path("archiveIssueProject.archived").entity(Boolean::class.java).isEqualTo(true)
        // Nothing new is filed in an archived project.
        graphQlTester.document("""mutation { createIssue(input: { workspaceId: $workspaceId, title: "No", projectId: $web }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("archived") }

        // One that holds issues is not deleted; an empty one is.
        val orkId = projects.withKey(workspaceId, "ORK")!!.id!!
        graphQlTester.document("""mutation { deleteIssueProject(id: $orkId) }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("holds 1 issue") }
        graphQlTester.document("""mutation { deleteIssueProject(id: $web) }""")
            .execute().errors().verify().path("deleteIssueProject").entity(Boolean::class.java).isEqualTo(true)
        assertThat(projects.withKey(workspaceId, "WEB")).isNull()

        assertThat(audit.findAll().map { it.message }).contains(
            "Project WEB created", "Project WEB renamed to Public website", "Project WEB archived", "Project WEB deleted",
        )
    }

    @Test
    fun `the last project open to filing cannot be archived`() {
        file("Seed")
        val only = projects.findByWorkspaceIdOrderByNameAsc(workspaceId).single().id!!
        graphQlTester.document("""mutation { archiveIssueProject(id: $only, archived: true) { archived } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("needs one") }
    }

    @Test
    fun `an issue filed in a project and moved between projects keeps its number`() {
        file("In the default one")
        val web = newProject("Website", "WEB")
        val id = file("Filed in web", web)
        val number = issues.findById(id).get().number
        assertThat(projectOf(number)).isEqualTo("WEB")

        val ork = projects.withKey(workspaceId, "ORK")!!.id!!
        graphQlTester.document("""mutation { updateIssue(id: $id, input: { projectId: $ork }) { number project { key } } }""")
            .execute().errors().verify().path("updateIssue.number").entity(Int::class.java).isEqualTo(number)
        assertThat(projectOf(number)).isEqualTo("ORK")
        assertThat(issues.findById(id).get().number).isEqualTo(number)
        assertThat(audit.findAll().map { it.message }).contains("Issue #$number moved to project ORK")

        // Saving the page's whole form again, with the same project, moves nothing and says nothing more.
        val before = audit.findAll().size
        graphQlTester.document("""mutation { updateIssue(id: $id, input: { projectId: $ork }) { number } }""").execute().errors().verify()
        assertThat(audit.findAll().size).isEqualTo(before)
    }

    @Test
    fun `the list is filtered by project, and a query names one`() {
        file("In ork")
        val web = newProject("Website", "WEB")
        file("In web one", web)
        file("In web two", web)

        fun titles(projectIds: String) = graphQlTester.document(
            """{ workspaceIssues(workspaceId: $workspaceId, projectIds: $projectIds) { totalElements content { title } } }""",
        ).execute().errors().verify().path("workspaceIssues.content[*].title").entityList(String::class.java).get()

        assertThat(titles("[$web]")).containsExactlyInAnyOrder("In web one", "In web two")
        assertThat(titles("[${projects.withKey(workspaceId, "ORK")!!.id}, $web]")).hasSize(3)
        graphQlTester.document("""{ workspaceIssues(workspaceId: $workspaceId, projectIds: [999999]) { totalElements } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("No project with id") }

        fun count(query: String) = graphQlTester.document(
            """query(${'$'}q: String!) { checkIssueQuery(workspaceId: $workspaceId, query: ${'$'}q) { valid message count } }""",
        ).variable("q", query).execute().errors().verify().path("checkIssueQuery.count").entity(Int::class.java).get()

        assertThat(count("project = WEB")).isEqualTo(2)
        assertThat(count("project = ork")).isEqualTo(1)
        assertThat(count("project in (ORK, Website)")).isEqualTo(3)
        assertThat(count("project != WEB")).isEqualTo(1)
        graphQlTester.document(
            """query { checkIssueQuery(workspaceId: $workspaceId, query: "project = NOPE") { valid message } }""",
        ).execute().errors().verify().path("checkIssueQuery.message").entity(String::class.java).isEqualTo("There is no project \"NOPE\" here")
    }

    @Test
    fun `a board lives in one project and shows only its issues, without the query saying so`() {
        file("In ork")
        val web = newProject("Website", "WEB")
        file("In web", web)
        file("Also in web", web)

        val board = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Web board", query: "", projectId: $web) { id project { key } } }""",
        ).execute().errors().verify()
        board.path("createIssueBoard.project.key").entity(String::class.java).isEqualTo("WEB")
        val boardId = board.path("createIssueBoard.id").entity(Long::class.java).get()

        val drawn = graphQlTester.document("""{ issueBoard(id: $boardId) { total board { project { key } } columns { issues { title } } } }""")
            .execute().errors().verify()
        drawn.path("issueBoard.total").entity(Int::class.java).isEqualTo(2)
        drawn.path("issueBoard.columns[*].issues[*].title").entityList(String::class.java).contains("In web", "Also in web").hasSize(2)

        // Typing the project is not needed, and a board of another project cannot reach past its own.
        graphQlTester.document("""mutation { updateIssueBoard(id: $boardId, name: "Web board", query: "project = ORK") { id } }""").execute().errors().verify()
        graphQlTester.document("""{ issueBoard(id: $boardId) { total } }""").execute().errors().verify()
            .path("issueBoard.total").entity(Int::class.java).isEqualTo(0)

        // Made with no project, it goes in the default one; the list can be narrowed to a project's boards.
        graphQlTester.document("""mutation { createIssueBoard(workspaceId: $workspaceId, name: "Plain", query: "") { project { key } } }""")
            .execute().errors().verify().path("createIssueBoard.project.key").entity(String::class.java).isEqualTo("ORK")
        graphQlTester.document("""{ issueBoards(workspaceId: $workspaceId, projectId: $web) { name projectId project { key } } }""").execute().errors().verify()
            .path("issueBoards[*].name").entityList(String::class.java).containsExactly("Web board")
        graphQlTester.document("""{ issueBoards(workspaceId: $workspaceId, projectId: $web) { projectId } }""").execute().errors().verify()
            .path("issueBoards[0].projectId").entity(String::class.java).isEqualTo(web.toString())

        // A project holding a board is not deleted either.
        graphQlTester.document("""mutation { deleteIssueProject(id: $web) }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("1 board") }

        // Moved to another project, the board shows that project's issues.
        val ork = projects.withKey(workspaceId, "ORK")!!.id!!
        graphQlTester.document("""mutation { updateIssueBoard(id: $boardId, name: "Web board", query: "", projectId: $ork) { project { key } } }""")
            .execute().errors().verify().path("updateIssueBoard.project.key").entity(String::class.java).isEqualTo("ORK")
        assertThat(audit.findAll().map { it.message }).contains("Board Web board moved to project ORK")
    }

    @Test
    fun `moving an issue to another workspace puts it in the project with its key there, or the default`() {
        val keyed = newProject("Website", "WEB")
        val id = file("Travels", keyed)
        val other = workspaces.save(Workspace(name = "Elsewhere-${System.nanoTime()}")).id!!
        graphQlTester.document("""mutation { createIssueProject(workspaceId: $other, input: { name: "Web too", key: "WEB" }) { id } }""")
            .execute().errors().verify()
        graphQlTester.document("""mutation { moveIssue(id: $id, workspaceId: $other) { number project { key } } }""")
            .execute().errors().verify().path("moveIssue.project.key").entity(String::class.java).isEqualTo("WEB")
        assertThat(issues.findById(id).get().projectId).isEqualTo(projects.withKey(other, "WEB")!!.id)
    }
}
