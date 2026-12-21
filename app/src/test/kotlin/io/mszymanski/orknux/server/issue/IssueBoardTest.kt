package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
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
        assertThat(count("WHERE labels = p1")).isEqualTo(2)
        assertThat(count("where status = Open AND labels = p1")).isEqualTo(2)
        assertThat(count("WHERE status in (Open, \"In progress\") ORDER BY number ASC")).isEqualTo(3)
        assertThat(count("WHERE NOT labels = p1")).isEqualTo(2)
        assertThat(count("text ~ where")).isEqualTo(0)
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
        check("WHERE").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
        check("WHERE ORDER BY number ASC").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
        check("status = Open WHERE labels = p1").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
        check("WHERE status = Nowhere").path("checkIssueQuery.valid").entity(Boolean::class.java).isEqualTo(false)
            .path("checkIssueQuery.message").entity(String::class.java).isEqualTo("There is no status \"Nowhere\" here")
            .path("checkIssueQuery.position").entity(Int::class.java).isEqualTo(16)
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

    @Test
    fun `creating an issue with a column status or moving an existing issue puts it in that column`() {
        val boardId = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Sprint", query: "labels = sprint") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        val created = graphQlTester.document(
            """mutation { createIssue(input: { workspaceId: $workspaceId, title: "Filed in progress", status: "IN_PROGRESS", labels: ["sprint"] }) { id number status } }""",
        ).execute().errors().verify()
        val createdId = created.path("createIssue.id").entity(Long::class.java).get()
        created.path("createIssue.status").entity(String::class.java).isEqualTo("IN_PROGRESS")

        val drawnAfterCreate = graphQlTester.document(
            """{ issueBoard(id: $boardId) { total columns { status total issues { number title } } } }""",
        ).execute().errors().verify()
        drawnAfterCreate.path("issueBoard.total").entity(Int::class.java).isEqualTo(1)
        drawnAfterCreate.path("issueBoard.columns[?(@.status == 'IN_PROGRESS')].issues[*].title").entityList(String::class.java)
            .containsExactly("Filed in progress")

        // Moving an existing issue into another column updates its status on the board.
        graphQlTester.document("""mutation { updateIssue(id: $createdId, input: { status: "CLOSED" }) { status } }""")
            .execute().errors().verify()
            .path("updateIssue.status").entity(String::class.java).isEqualTo("CLOSED")

        val drawnAfterMove = graphQlTester.document(
            """{ issueBoard(id: $boardId) { columns { status issues { title } } } }""",
        ).execute().errors().verify()
        drawnAfterMove.path("issueBoard.columns[?(@.status == 'IN_PROGRESS')].issues[*].title").entityList(String::class.java).hasSize(0)
        drawnAfterMove.path("issueBoard.columns[?(@.status == 'CLOSED')].issues[*].title").entityList(String::class.java)
            .containsExactly("Filed in progress")
    }
    /**
     * Export: a row per issue the board's query finds, column by column and
     * then in the query's order, as rows for a CSV and as a workbook from the
     * reports' writer - the number a number, the headings the caller's.
     */
    @Test
    fun `a board exports the issues it shows, by column and then in its order, as rows and as a workbook`() {
        val id = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Urgent: p1/p2", query: "labels = p1 OR status = In_progress ORDER BY number DESC") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        val exported = graphQlTester.document("""{ issueBoardExport(id: $id) { name columns rows workbook } }""").execute().errors().verify()
        exported.path("issueBoardExport.columns").entityList(String::class.java)
            .containsExactly("Number", "Title", "Type", "Status", "Assignee", "Reporter", "Labels", "Created", "Updated", "URL")
        @Suppress("UNCHECKED_CAST")
        val rows = exported.path("issueBoardExport.rows").entity(List::class.java).get() as List<List<String?>>
        // Open before In progress, as the columns stand; within Open, the query's order - number, descending.
        assertThat(rows.map { it[1] }).containsExactly("Crash when saving a draft", "Login fails on Safari", "Export is slow")
        assertThat(rows.map { it[3] }).containsExactly("Open", "Open", "In progress")
        val safari = rows[1]
        assertThat(safari[0]).isEqualTo("1")
        assertThat(safari[2]).isNull()
        assertThat(safari[4]).isNull()
        assertThat(safari[5]).isEqualTo("alice")
        assertThat(safari[6]).isEqualTo("p1, web")
        assertThat(safari[7]).matches("""\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?(Z|[+-]\d\d:\d\d)""")
        assertThat(safari[8]).matches("""\d{4}-\d\d-\d\dT\d\d:\d\d(:\d\d)?(Z|[+-]\d\d:\d\d)""")
        assertThat(safari[9]).endsWith("/workspace/$workspaceId/issues/1")

        val encoded = exported.path("issueBoardExport.workbook").entity(String::class.java).get()
        org.apache.poi.xssf.usermodel.XSSFWorkbook(java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(encoded))).use { book ->
            val sheet = book.getSheetAt(0)
            assertThat(sheet.sheetName).isEqualTo("Urgent  p1 p2")
            assertThat(sheet.lastRowNum).isEqualTo(3)
            assertThat(sheet.getRow(0).getCell(1).stringCellValue).isEqualTo("Title")
            assertThat(sheet.getRow(2).getCell(0).numericCellValue).isEqualTo(1.0)
            assertThat(sheet.getRow(2).getCell(1).stringCellValue).isEqualTo("Login fails on Safari")
            assertThat(sheet.getRow(3).getCell(3).stringCellValue).isEqualTo("In progress")
        }

        // The page's own headings are written over the same rows; a list of another length is refused.
        val polish = listOf("Numer", "Tytuł", "Typ", "Status", "Przypisane do", "Zgłaszający", "Etykiety", "Utworzono", "Zmieniono", "URL")
        graphQlTester.document("""query(${'$'}c: [String!]) { issueBoardExport(id: $id, columns: ${'$'}c) { columns rows } }""").variable("c", polish)
            .execute().errors().verify().path("issueBoardExport.columns").entityList(String::class.java).containsExactly(*polish.toTypedArray())
        graphQlTester.document("""{ issueBoardExport(id: $id, columns: ["Number"]) { rows } }""").execute().errors().satisfy { assertThat(it).isNotEmpty() }
    }

    /** Whoever cannot open the board cannot export it either: the same refusal, and no rows. */
    @Test
    fun `a board is not exported to somebody who cannot see its workspace`() {
        val id = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Everything", query: "") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        // The workspace names no role, so it is the administrators' alone.
        val admin = SecurityContextHolder.getContext().authentication
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken("bob", "n/a", listOf(SimpleGrantedAuthority("ROLE_USERS")))
        try {
            graphQlTester.document("""{ issueBoard(id: $id) { total } }""").execute()
                .errors().satisfy { assertThat(it.single().message).isEqualTo("No board with id $id") }
            graphQlTester.document("""{ issueBoardExport(id: $id) { rows workbook } }""").execute()
                .errors().satisfy { assertThat(it.single().message).isEqualTo("No board with id $id") }
            graphQlTester.document("""{ issueBoardDefinition(id: $id) }""").execute()
                .errors().satisfy { assertThat(it.single().message).isEqualTo("No board with id $id") }
        } finally {
            SecurityContextHolder.getContext().authentication = admin
        }
    }

    @Test
    fun `a board definition exports as JSON and restores name, query, custom status and card order`() {
        val statusId = graphQlTester.document(
            """mutation { addIssueStatus(workspaceId: $workspaceId, key: "NEEDS_INFO", label: "Needs info", color: "#8b5cf6") { id } }""",
        ).execute().errors().verify().path("addIssueStatus.id").entity(Long::class.java).get()

        val boardId = graphQlTester.document(
            """mutation { createIssueBoard(workspaceId: $workspaceId, name: "Triage", query: "status in (Open, NEEDS_INFO) ORDER BY number ASC") { id } }""",
        ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

        // Put issue #4 before issue #1 on the board so the board keeps explicit ranks.
        val openIssues = graphQlTester.document(
            """{ issueBoard(id: $boardId) { columns { status issues { id number } } } }""",
        ).execute().errors().verify()
        val firstId = openIssues.path("issueBoard.columns[?(@.status == 'OPEN')].issues[0].id").entityList(Long::class.java).get().single()
        val secondId = openIssues.path("issueBoard.columns[?(@.status == 'OPEN')].issues[1].id").entityList(Long::class.java).get().single()
        val secondNumber = openIssues.path("issueBoard.columns[?(@.status == 'OPEN')].issues[1].number").entityList(Int::class.java).get().single()
        graphQlTester.document(
            """mutation { moveIssueOnBoard(boardId: $boardId, issueId: $secondId, beforeIssueId: $firstId) { board { id } } }""",
        ).execute().errors().verify()

        val json = graphQlTester.document("""{ issueBoardDefinition(id: $boardId) }""")
            .execute().errors().verify().path("issueBoardDefinition").entity(String::class.java).get()
        assertThat(json).contains(""""format" : "orknux.board"""")
            .contains(""""version" : 1""")
            .contains(""""name" : "Triage"""")
            .contains(""""NEEDS_INFO"""")
            .contains(""""issueNumber" : $secondNumber""")

        // Importing while "Triage" still exists creates a second board with " (imported)" appended.
        val copy = graphQlTester.document(
            """mutation(${'$'}json: String!) { importIssueBoard(workspaceId: $workspaceId, json: ${'$'}json) { id name query } }""",
        ).variable("json", json).execute().errors().verify()
        assertThat(copy.path("importIssueBoard.name").entity(String::class.java).get()).isEqualTo("Triage (imported)")

        // Delete both boards and the custom status, then restore from the exported JSON.
        val copyId = copy.path("importIssueBoard.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { deleteIssueBoard(id: $boardId) }""").execute().errors().verify()
        graphQlTester.document("""mutation { deleteIssueBoard(id: $copyId) }""").execute().errors().verify()
        graphQlTester.document("""mutation { removeIssueStatus(id: $statusId) }""").execute().errors().verify()

        val restored = graphQlTester.document(
            """mutation(${'$'}json: String!) { importIssueBoard(workspaceId: $workspaceId, json: ${'$'}json) { id name query project { key } } }""",
        ).variable("json", json).execute().errors().verify()
        val restoredId = restored.path("importIssueBoard.id").entity(Long::class.java).get()
        assertThat(restored.path("importIssueBoard.name").entity(String::class.java).get()).isEqualTo("Triage")
        assertThat(restored.path("importIssueBoard.query").entity(String::class.java).get())
            .isEqualTo("status in (Open, NEEDS_INFO) ORDER BY number ASC")

        val drawn = graphQlTester.document(
            """{ issueBoard(id: $restoredId) { columns { status label issues { number } } } }""",
        ).execute().errors().verify()
        assertThat(drawn.path("issueBoard.columns[*].status").entityList(String::class.java).get()).contains("NEEDS_INFO")
        assertThat(drawn.path("issueBoard.columns[?(@.status == 'OPEN')].issues[0].number").entityList(Int::class.java).get())
            .containsExactly(secondNumber)

        // Invalid JSON, wrong format and wrong version are refused.
        for (bad in listOf("{not json", """{"format":"other","version":1,"name":"X"}""", """{"format":"orknux.board","version":9,"name":"X"}""")) {
            graphQlTester.document(
                """mutation(${'$'}json: String!) { importIssueBoard(workspaceId: $workspaceId, json: ${'$'}json) { id } }""",
            ).variable("json", bad).execute().errors().satisfy { assertThat(it).isNotEmpty() }
        }
    }
}
