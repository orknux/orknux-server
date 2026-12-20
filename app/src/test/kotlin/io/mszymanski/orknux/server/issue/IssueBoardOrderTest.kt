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
import org.springframework.security.test.context.support.WithMockUser

/**
 * A board's own order within a column: written by `moveIssueOnBoard`, read back
 * by `issueBoard`, per board, and the status change a drop into another column
 * makes. Driven through the API the page uses.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueBoardOrderTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val ranks: IssueBoardRankRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId = 0L
    private var boardId = 0L
    private val ids = mutableMapOf<String, Long>()

    @BeforeEach
    fun seed() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "order-${System.nanoTime()}")).id)
        // Query order is by number ascending, so the unranked order is A, B, C, D in OPEN and X, Y in IN_PROGRESS.
        listOf("A", "B", "C", "D").forEach { file(it, "OPEN") }
        listOf("X", "Y").forEach { file(it, "IN_PROGRESS") }
        boardId = board("Order", "ORDER BY number ASC")
    }

    private fun file(title: String, status: String) {
        val id = graphQlTester.document(
            """mutation { createIssue(input: { workspaceId: $workspaceId, title: "$title", status: "$status" }) { id } }""",
        ).execute().errors().verify().path("createIssue.id").entity(Long::class.java).get()
        ids[title] = id
    }

    private fun board(name: String, query: String) = graphQlTester.document(
        """mutation { createIssueBoard(workspaceId: $workspaceId, name: "$name", query: "$query") { id } }""",
    ).execute().errors().verify().path("createIssueBoard.id").entity(Long::class.java).get()

    private fun column(board: Long, status: String): List<String> = graphQlTester.document(
        """{ issueBoard(id: $board) { columns { status total issues { title } } } }""",
    ).execute().errors().verify()
        .path("issueBoard.columns[?(@.status == '$status')].issues[*].title").entityList(String::class.java).get()

    private fun move(board: Long, card: String, status: String? = null, before: String? = null, after: String? = null) =
        graphQlTester.document(
            """mutation(${'$'}status: String) { moveIssueOnBoard(boardId: $board, issueId: ${ids.getValue(card)}, status: ${'$'}status,
                beforeIssueId: ${before?.let { ids.getValue(it) } ?: "null"}, afterIssueId: ${after?.let { ids.getValue(it) } ?: "null"}) {
                columns { status issues { title status } } } }""",
        ).variable("status", status).execute()

    private fun statusOf(card: String): String = graphQlTester.document(
        """query { workspaceIssues(workspaceId: $workspaceId, search: "${card}", size: 5) { content { title status } } }""",
    ).execute().errors().verify().path("workspaceIssues.content[?(@.title == '$card')].status").entityList(String::class.java).get().single()

    @Test
    fun `a board nobody has reordered is drawn in its query's order, and writes nothing`() {
        assertThat(column(boardId, "OPEN")).containsExactly("A", "B", "C", "D")
        assertThat(column(boardId, "IN_PROGRESS")).containsExactly("X", "Y")
        assertThat(ranks.findByBoardId(boardId)).isEmpty()
    }

    @Test
    fun `a card moved between two cards lands between them, and the order is read back`() {
        move(boardId, "D", before = "B").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("A", "D", "B", "C")
        move(boardId, "A", after = "C").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("D", "B", "C", "A")
        move(boardId, "A", before = "D").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("A", "D", "B", "C")
        // No card named is the column's end.
        move(boardId, "A").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("D", "B", "C", "A")
        // Within a column only its place changed.
        assertThat(statusOf("A")).isEqualTo("OPEN")
    }

    @Test
    fun `a move writes the one row, once the column has ranks`() {
        move(boardId, "D", before = "B").errors().verify()
        val first = ranks.findByBoardId(boardId).associate { it.issueId to it.rankKey }
        assertThat(first.keys).containsExactlyInAnyOrder(*listOf("A", "B", "C", "D").map { ids.getValue(it) }.toTypedArray())
        move(boardId, "C", before = "A").errors().verify()
        val second = ranks.findByBoardId(boardId).associate { it.issueId to it.rankKey }
        val changed = second.filter { (id, rank) -> first[id] != rank }.keys
        assertThat(changed).containsExactly(ids.getValue("C"))
        assertThat(column(boardId, "OPEN")).containsExactly("C", "A", "D", "B")
    }

    @Test
    fun `issues with no rank yet follow the ranked ones, in the query's order`() {
        move(boardId, "B", after = "D").errors().verify()
        file("E", "OPEN")
        file("F", "OPEN")
        // Every card of the column was ranked by the move; the two filed after it are not, and come last.
        assertThat(column(boardId, "OPEN")).containsExactly("A", "C", "D", "B", "E", "F")
    }

    @Test
    fun `a drop into another column changes the status and puts the card at that place`() {
        move(boardId, "X", status = "OPEN", after = "B").errors().verify()
            .path("moveIssueOnBoard.columns[?(@.status == 'OPEN')].issues[*].title").entityList(String::class.java)
            .containsExactly("A", "B", "X", "C", "D")
        assertThat(column(boardId, "OPEN")).containsExactly("A", "B", "X", "C", "D")
        assertThat(column(boardId, "IN_PROGRESS")).containsExactly("Y")
        assertThat(statusOf("X")).isEqualTo("OPEN")
        // Into an empty column, then back to the top of the one it came from.
        move(boardId, "A", status = "CLOSED").errors().verify()
        assertThat(column(boardId, "CLOSED")).containsExactly("A")
        move(boardId, "A", status = "OPEN", before = "B").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("A", "B", "X", "C", "D")
    }

    @Test
    fun `each board keeps its own order`() {
        val other = board("Other", "ORDER BY number ASC")
        move(boardId, "D", before = "A").errors().verify()
        assertThat(column(boardId, "OPEN")).containsExactly("D", "A", "B", "C")
        assertThat(column(other, "OPEN")).containsExactly("A", "B", "C", "D")
        move(other, "B", after = "D").errors().verify()
        assertThat(column(other, "OPEN")).containsExactly("A", "C", "D", "B")
        assertThat(column(boardId, "OPEN")).containsExactly("D", "A", "B", "C")
    }

    @Test
    fun `a move is audited, and one that names a card not in the column is refused`() {
        move(boardId, "C", before = "A").errors().verify()
        assertThat(audit.findByWorkspaceId(workspaceId, org.springframework.data.domain.Pageable.unpaged()).content.map { it.message }).contains("Issue #3 moved on board Order")
        move(boardId, "C", before = "X").errors().satisfy { assertThat(it.single().message).contains("is not a card in the OPEN column") }
        move(boardId, "C", before = "A", after = "B").errors().satisfy { assertThat(it.single().message).contains("not both") }
        move(boardId, "C", before = "C").errors().satisfy { assertThat(it.single().message).contains("next to itself") }
        move(boardId, "C", status = "Nowhere").errors().satisfy { assertThat(it.single().message).contains("Nowhere") }
    }
}
