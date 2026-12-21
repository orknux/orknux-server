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
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

/**
 * In-process agent calls carry [OrknuxScope.actor] while running under the
 * asker's security context (#77). Issues and comments written by the agent must
 * record the agent's name, while external MCP calls (actor == null) still
 * resolve strictly to the authenticated user.
 */
@SpringBootTest
@WithMockUser(username = "ChatGPT", roles = ["ADMINS"])
class IssueActorAttributionTest(
    @Autowired val tools: IssueTools,
    @Autowired val issues: IssueRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val tx: TransactionTemplate,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "attr-${System.nanoTime()}")).id)
    }

    @Test
    fun `agent scope actor wins over asker security context for reporter and comment author`() {
        val agentScope = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Qwen 3.8 Flash Next")
        val opened = mapper.readTree(
            tools.open(agentScope, """{"title": "Attribution bug repro", "description": "Testing #77", "file_anyway": true}"""),
        )
        val number = opened.path("issue").asInt()
        tools.comment(agentScope, """{"issue": $number, "content": "Agent comment"}""")

        val (reporter, lastModifiedBy, authors) = tx.execute {
            val issue = requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, number))
            Triple(issue.reporter, issue.lastModifiedBy, issue.comments.map { it.author })
        }!!
        assertThat(reporter).isEqualTo("Qwen 3.8 Flash Next")
        assertThat(lastModifiedBy).isEqualTo("Qwen 3.8 Flash Next")
        assertThat(authors).containsExactly("Qwen 3.8 Flash Next")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.userId }).contains("Qwen 3.8 Flash Next")
    }

    @Test
    fun `scope without actor still attributes issue and comment to the signed-in user`() {
        val personScope = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = null)
        val opened = mapper.readTree(
            tools.open(personScope, """{"title": "Person MCP issue", "description": "No actor set", "file_anyway": true}"""),
        )
        val number = opened.path("issue").asInt()
        tools.comment(personScope, """{"issue": $number, "content": "Person comment"}""")

        val (reporter, authors) = tx.execute {
            val issue = requireNotNull(issues.findByWorkspaceIdAndNumber(workspaceId, number))
            issue.reporter to issue.comments.map { it.author }
        }!!
        assertThat(reporter).isEqualTo("ChatGPT")
        assertThat(authors).containsExactly("ChatGPT")
    }
}
