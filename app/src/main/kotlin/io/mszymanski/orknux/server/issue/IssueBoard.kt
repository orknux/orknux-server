package io.mszymanski.orknux.server.issue

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/**
 * A board: a workspace's issues as columns of cards, one per status, holding
 * what [query] finds - written the way Jira's JQL is ([IssueQuery]). Nothing
 * else is kept: the cards are whatever the query finds when the board is
 * opened, so it cannot fall out of date, and moving a card is changing the
 * issue's status, which every other view of it then shows too.
 */
@Entity
@Table(name = "issue_board")
class IssueBoard(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(nullable = false, length = 120)
    var name: String,

    @Column(nullable = false, columnDefinition = "text")
    var query: String = "",

    /**
     * The project it lives in. A board shows that project's issues: its query is
     * scoped to the project without saying so, so `project = ORK` is implied and
     * not typed. Nullable only so that an older jar still runs on the schema.
     */
    @Column(name = "project_id")
    var projectId: Long? = null,

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
)

interface IssueBoardRepository : JpaRepository<IssueBoard, Long> {
    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<IssueBoard>

    fun findByWorkspaceIdAndNameIgnoreCase(workspaceId: Long, name: String): IssueBoard?

    fun findByProjectIdOrderByNameAsc(projectId: Long): List<IssueBoard>

    fun countByProjectId(projectId: Long): Long
}
