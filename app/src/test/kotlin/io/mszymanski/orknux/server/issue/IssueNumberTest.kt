package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.mcp.IssueTools
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Issues filed at the same moment each get a number of their own, and none of them fails. */
@SpringBootTest
class IssueNumberTest(
    @Autowired val tools: IssueTools,
    @Autowired val issues: IssueRepository,
    @Autowired val workspaces: WorkspaceRepository,
) {

    @BeforeEach
    fun reset() {
        issues.deleteAll()
        workspaces.deleteAll()
    }

    @Test
    fun `issues filed at the same moment are numbered one after another`() {
        val scope = OrknuxScope(workspaceId = requireNotNull(workspaces.save(Workspace(name = "numbers")).id), mayWrite = true)
        // The workspace's first issue makes its project, which is not what this asks about.
        file(scope, 0)
        val pool = Executors.newFixedThreadPool(AT_ONCE)
        try {
            repeat(ROUNDS) { round ->
                val together = CountDownLatch(1)
                val answers = (1..AT_ONCE).map { n -> pool.submit(Callable { together.await(); file(scope, round * AT_ONCE + n) }) }
                together.countDown()
                answers.forEach { it.get(60, TimeUnit.SECONDS) }
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(issues.findAll().map { it.number }.sorted()).isEqualTo((1..AT_ONCE * ROUNDS + 1).toList())
    }

    private fun file(scope: OrknuxScope, n: Int): String {
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken("alice", "", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        return try {
            tools.open(scope, """{"title":"Filed together $n","file_anyway":true}""")
        } finally {
            SecurityContextHolder.clearContext()
        }
    }

    private companion object {
        /** One fewer than the suite's four connections: what follows a filing needs a second one while the first is still held. */
        const val AT_ONCE = 3
        const val ROUNDS = 6
    }
}
