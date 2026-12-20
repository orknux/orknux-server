package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueLinkRepository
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
 * An issue's Links, added from `orknux_update_issue`.
 *
 * The page could hang a pull request on an issue and no tool could, so an agent
 * that opened one for the issue it was working on could only mention it in a
 * summary somebody had to copy across. The same rule as the page's "Add a link":
 * http or https only, the same audit line - and an address already there is not
 * added twice, because an agent repeats itself.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueLinkToolsTest(
    @Autowired val tools: IssueTools,
    @Autowired val issues: IssueRepository,
    @Autowired val links: IssueLinkRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0
    private var issueId: Long = 0
    private lateinit var scope: OrknuxScope

    @BeforeEach
    fun reset() {
        links.deleteAll()
        issues.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "support")).id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        issueId = requireNotNull(
            issues.save(Issue(workspaceId = workspaceId, number = 7, title = "The reply is late", reporter = "alice")).id,
        )
    }

    private fun linked() = links.findByIssueIdOrderByAddedAtAscIdAsc(issueId)

    @Test
    fun `a link is added to the issue's Links and audited as the page audits it`() {
        val answer = tools.update(
            scope,
            """{"issue": 7, "add_links": [{"url": "https://github.com/acme/api/pull/12"}, """ +
                """{"url": "https://grafana.example.com/d/abc", "title": "Latency"}]}""",
        )

        assertThat(answer).contains("links_added").contains("https://github.com/acme/api/pull/12")
        assertThat(linked().map { it.url })
            .containsExactly("https://github.com/acme/api/pull/12", "https://grafana.example.com/d/abc")
        assertThat(linked().map { it.title }).containsExactly(null, "Latency")
        assertThat(linked().map { it.addedBy }).containsOnly("alice")
        assertThat(audit.findAll().map { it.message })
            .contains("Issue #7: linked acme/api#12", "Issue #7: linked Latency")

        // And reading the issue shows them.
        assertThat(tools.one(scope, """{"issue": 7}""")).contains("web_links").contains("grafana.example.com")
    }

    @Test
    fun `an address that is not http or https is refused in words and nothing is changed`() {
        val answer = tools.update(
            scope,
            """{"issue": 7, "title": "Renamed", "add_links": [{"url": "https://example.com/ok"}, {"url": "ftp://example.com/file"}]}""",
        )

        assertThat(answer).contains("error").contains("http or https")
        assertThat(linked()).isEmpty()
        assertThat(issues.findByWorkspaceIdAndNumber(workspaceId, 7)?.title).isEqualTo("The reply is late")
    }

    @Test
    fun `an address already on the issue is not added again`() {
        tools.update(scope, """{"issue": 7, "add_links": [{"url": "https://github.com/acme/api/pull/12"}]}""")
        tools.update(
            scope,
            """{"issue": 7, "add_links": [{"url": "https://github.com/acme/api/pull/12"}, {"url": "https://github.com/acme/api/pull/12"}]}""",
        )

        assertThat(linked().map { it.url }).containsExactly("https://github.com/acme/api/pull/12")
        assertThat(audit.findAll().map { it.message }.filter { it.startsWith("Issue #7: linked") }).hasSize(1)
    }

    /** What the MCP endpoint sends, where every parameter is declared a string. */
    @Test
    fun `the links may arrive as the text of the array`() {
        tools.update(scope, """{"issue": 7, "add_links": "[{\"url\": \"https://example.com/pr/3\"}]"}""")

        assertThat(linked().map { it.url }).containsExactly("https://example.com/pr/3")
    }
}
