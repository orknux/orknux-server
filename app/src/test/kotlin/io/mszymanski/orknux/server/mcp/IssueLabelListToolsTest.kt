package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser

/**
 * Issue #95: `orknux_open_issue`, `orknux_update_issue`, and `orknux_issues`
 * must accept `labels`, `add_labels`, and `remove_labels` as JSON arrays as
 * well as comma-separated text, and refuse invalid value shapes instead of
 * silently ignoring them.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueLabelListToolsTest(
    @Autowired val tools: IssueTools,
    @Autowired val issues: IssueRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0
    private lateinit var scope: OrknuxScope

    @BeforeEach
    fun reset() {
        issues.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "support")).id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
    }

    @Test
    fun `open_issue stores labels passed as a JSON list and list filters by a JSON list`() {
        val opened = tools.open(scope, """{"title":"List labels on open","labels":["harness-fix","next"]}""")
        assertThat(opened).doesNotContain("\"error\"")

        val stored = requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1))
        assertThat(stored.labels).containsExactlyInAnyOrder("harness-fix", "next")

        val listed = tools.list(scope, """{"labels":["harness-fix","next"]}""")
        assertThat(listed).contains("List labels on open").contains("\"matching\":1")
    }

    @Test
    fun `update_issue accepts labels, add_labels, and remove_labels as JSON lists or encoded JSON arrays`() {
        tools.open(scope, """{"title":"Update list labels"}""")

        val replaced = tools.update(scope, """{"issue":1,"labels":["next","ui"]}""")
        assertThat(replaced).doesNotContain("\"error\"")
        assertThat(requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1)).labels)
            .containsExactlyInAnyOrder("next", "ui")

        val added = tools.update(scope, """{"issue":1,"add_labels":["harness-fix","next"]}""")
        assertThat(added).doesNotContain("\"error\"")
        assertThat(requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1)).labels)
            .containsExactlyInAnyOrder("next", "ui", "harness-fix")

        val removed = tools.update(scope, """{"issue":1,"remove_labels":"[\"ui\"]"}""")
        assertThat(removed).doesNotContain("\"error\"")
        assertThat(requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1)).labels)
            .containsExactlyInAnyOrder("next", "harness-fix")

        val cleared = tools.update(scope, """{"issue":1,"labels":[]}""")
        assertThat(cleared).doesNotContain("\"error\"")
        assertThat(requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1)).labels).isEmpty()
    }

    @Test
    fun `non-string label shapes are refused clearly without modifying the issue`() {
        tools.open(scope, """{"title":"Reject bad labels","labels":"keep"}""")

        val badOpen = tools.open(scope, """{"title":"Bad open","labels":[123]}""")
        assertThat(badOpen).contains("\"error\"").contains("labels")

        val badUpdate = tools.update(scope, """{"issue":1,"title":"Should not save","labels":123}""")
        assertThat(badUpdate).contains("\"error\"").contains("labels")

        val kept = requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, 1))
        assertThat(kept.title).isEqualTo("Reject bad labels")
        assertThat(kept.labels).containsExactly("keep")
    }
}
