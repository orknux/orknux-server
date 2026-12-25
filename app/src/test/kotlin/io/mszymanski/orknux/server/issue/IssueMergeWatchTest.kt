package io.mszymanski.orknux.server.issue

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An issue in Review says when its pull requests merge (#54), and is never moved by it.
 *
 * GitHub is stood in for by a server on loopback that answers
 * `/repos/{owner}/{repo}/pulls/{n}` from a table the test fills, and the workspace's
 * GitHub connection - the plugin's own kind - points at it, so what runs is the real
 * reading: the connection's address and credential, the request, the parsing.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueMergeWatchTest(
    @Autowired val watch: IssueMergeWatch,
    @Autowired val issues: IssueRepository,
    @Autowired val links: IssueLinkRepository,
    @Autowired val history: IssueEventRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val transactions: PlatformTransactionManager,
) {

    private lateinit var server: HttpServer
    private var workspaceId = 0L

    /** What the stub says per `owner/repo/number`: a JSON body, or a status with none. */
    private val pulls = ConcurrentHashMap<String, Pair<Int, String>>()
    private val asked = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun start() {
        pulls.clear()
        asked.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            asked += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestHeaders.getFirst("Authorization")}"
            val key = exchange.requestURI.path.removePrefix("/repos/").replace("/pulls/", "/")
            val (status, body) = pulls[key] ?: (404 to """{"message":"Not Found"}""")
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "merge-watch-${System.nanoTime()}")).id)
        connections.save(
            WorkspaceConnection(
                workspaceId = workspaceId,
                name = "GitHub",
                type = ConnectionType.HTTP,
                url = "http://127.0.0.1:${server.address.port}",
                pluginType = "github/github",
                authType = AuthType.BEARER_TOKEN,
                secret = "ghp-test",
            ),
        )
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        issues.findAll().filter { it.workspaceId == workspaceId }.forEach { issue ->
            links.deleteAll(links.findByIssueIdOrderByAddedAtAscIdAsc(requireNotNull(issue.id)))
            history.deleteAll(history.findByIssueIdOrderByAtAscIdAsc(requireNotNull(issue.id)))
        }
        news.deleteAll(news.findAll().filter { it.workspaceId == workspaceId })
        issues.deleteAll(issues.findAll().filter { it.workspaceId == workspaceId })
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId })
    }

    /**
     * Every pull request merged: a comment naming them, and the issue stays in Review.
     * Closed is the tester's to give, after they have seen the change work.
     */
    @Test
    fun `all merged names them and leaves the issue where it is`() {
        val issue = inReview("Its task delivered pull requests: https://github.com/orknux/orknux-server/pull/24, https://github.com/orknux/orknux-ui/pull/16.")
        merged("orknux/orknux-server/24")
        merged("orknux/orknux-ui/16")

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.SAID_MERGED)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments.last().content).isEqualTo("Merged: orknux-server #24, orknux-ui #16")
        assertThat(history.findByIssueIdOrderByAtAscIdAsc(requireNotNull(issue.id)).filter { it.kind == IssueEventKind.STATUS }).isEmpty()
        assertThat(news.findAll().filter { it.issueId == issue.id }.map { it.kind })
            .contains(IssueNewsKind.COMMENT).doesNotContain(IssueNewsKind.STATUS)
        // Read through the connection's credential.
        assertThat(asked).allMatch { it.endsWith("Bearer ghp-test") }
    }

    /** Said once: the next checks find the words already there, and an issue moved back to Review stays there. */
    @Test
    fun `merged is said once however often it is checked`() {
        val issue = inReview("PR: https://github.com/orknux/orknux-server/pull/24")
        merged("orknux/orknux-server/24")

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.SAID_MERGED)
        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)
        assertThat(watch.sweep()).isEqualTo(0)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments.map { it.content }.filter { it.startsWith("Merged") }).hasSize(1)
    }

    /** The links on the issue count as well as the thread, and the sweep finds the issue by its status. */
    @Test
    fun `a pull request on the issue's links is read too, and the sweep says they merged`() {
        val issue = inReview("Its task delivered pull requests: https://github.com/orknux/orknux-server/pull/24.")
        links.save(IssueLink(issueId = requireNotNull(issue.id), url = "https://github.com/orknux/orknux-ui/pull/16", addedBy = "alice"))
        merged("orknux/orknux-server/24")
        open("orknux/orknux-ui/16")

        assertThat(watch.sweep()).isEqualTo(0)
        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)

        merged("orknux/orknux-ui/16")
        assertThat(watch.sweep()).isEqualTo(1)
        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(reloaded(issue).comments.last().content).isEqualTo("Merged: orknux-server #24, orknux-ui #16")
    }

    /** One still open: nothing moves, nothing is said. */
    @Test
    fun `one still open leaves the issue in review`() {
        val issue = inReview("PRs: https://github.com/orknux/orknux-server/pull/24 and https://github.com/orknux/orknux-ui/pull/16")
        merged("orknux/orknux-server/24")
        open("orknux/orknux-ui/16")

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments).hasSize(1)
    }

    /** Closed without merging: it stays in Review and says so - once, however often it is checked. */
    @Test
    fun `one closed without merging stays in review and says so once`() {
        val issue = inReview("PRs: https://github.com/orknux/orknux-server/pull/24 and https://github.com/orknux/orknux-ui/pull/16")
        merged("orknux/orknux-server/24")
        pulls["orknux/orknux-ui/16"] = 200 to """{"state":"closed","merged":false,"merged_at":null}"""

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.SAID_NOT_MERGED)
        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments.map { it.content }.filter { it.startsWith("Not closed") })
            .containsExactly("Not closed: orknux-ui #16 was closed without merging, so the issue stays in Review.")
        assertThat(history.findByIssueIdOrderByAtAscIdAsc(requireNotNull(issue.id)).filter { it.kind == IssueEventKind.STATUS }).isEmpty()
    }

    /** A link GitHub does not answer for - missing, refused, or not JSON - is left alone, however many others merged. */
    @Test
    fun `an unreadable pull request leaves the issue in review without a word`() {
        val issue = inReview("PRs: https://github.com/orknux/orknux-server/pull/24 and https://github.com/orknux/orknux-ui/pull/16")
        merged("orknux/orknux-server/24")
        // 16 is not in the table: the stub answers 404, as GitHub does for a repository a token cannot see.

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)
        pulls["orknux/orknux-ui/16"] = 403 to """{"message":"rate limited"}"""
        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)
        pulls["orknux/orknux-ui/16"] = 200 to "not json"
        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments).hasSize(1)
    }

    /** No connection of the GitHub plugin's kind to read through is the same as unreadable. */
    @Test
    fun `without a GitHub connection nothing is read and nothing moves`() {
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId })
        val issue = inReview("PR: https://github.com/orknux/orknux-server/pull/24")
        merged("orknux/orknux-server/24")

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)

        assertThat(asked).isEmpty()
        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)
    }

    /** A person's own status change wins: an issue not in Review is never read, let alone moved. */
    @Test
    fun `an issue a person moved is left alone`() {
        val issue = inReview("PR: https://github.com/orknux/orknux-server/pull/24")
        merged("orknux/orknux-server/24")
        for (status in listOf(IssueStatuses.IN_PROGRESS, IssueStatuses.OPEN, IssueStatuses.CLOSED)) {
            val held = issues.findByIdOrNull(requireNotNull(issue.id))!!
            held.status = status
            issues.save(held)

            assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)
            assertThat(watch.sweep()).isEqualTo(0)

            assertThat(reloaded(issue).status).isEqualTo(status)
        }
        assertThat(reloaded(issue).comments).hasSize(1)
        assertThat(asked).isEmpty()
    }

    /** An issue with no pull request - a hand-over, or an address of another host - has nothing to wait for. */
    @Test
    fun `an issue naming no pull request stays in review`() {
        val issue = inReview("Its task delivered a hand-over: https://gitlab.com/orknux/x/-/merge_requests/3 and https://github.com/orknux/orknux-server/issues/9.")

        assertThat(watch.check(requireNotNull(issue.id))).isEqualTo(IssueMergeWatch.Outcome.LEFT)

        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(asked).isEmpty()
    }

    /** A webhook says which pull request; the issues naming it are checked, GitHub is asked for the truth. */
    @Test
    fun `a pull request named by a webhook checks the issues that name it`() {
        val named = inReview("PR: https://github.com/orknux/orknux-server/pull/24")
        val other = inReview("PR: https://github.com/orknux/orknux-ui/pull/16")
        merged("orknux/orknux-server/24")
        merged("orknux/orknux-ui/16")

        assertThat(watch.onPullRequest(PullRequestRef("orknux", "orknux-server", 24))).isEqualTo(1)

        assertThat(reloaded(named).status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(reloaded(named).comments.last().content).startsWith("Merged:")
        assertThat(reloaded(other).comments.map { it.content }).noneMatch { it.startsWith("Merged") }
        assertThat(asked).containsExactly("GET /repos/orknux/orknux-server/pulls/24 Bearer ghp-test")
    }

    /** GitHub's own event, as a webhook trigger hands it over: only `pull_request` with action `closed` is heard. */
    @Test
    fun `a pull_request closed delivery is heard and others are not`() {
        val issue = inReview("PR: https://github.com/orknux/orknux-server/pull/24")
        merged("orknux/orknux-server/24")
        val body = mapper.readTree("""{"action":"closed","pull_request":{"html_url":"https://github.com/orknux/orknux-server/pull/24"}}""")

        watch.heardOf(mapOf("X-GitHub-Event" to "push"), body)
        watch.heardOf(mapOf("X-GitHub-Event" to "pull_request"), mapper.readTree("""{"action":"opened","pull_request":{"html_url":"https://github.com/orknux/orknux-server/pull/24"}}"""))
        Thread.sleep(500)
        assertThat(asked).isEmpty()
        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)

        watch.heardOf(mapOf("X-GitHub-Event" to "pull_request"), body)
        val until = System.currentTimeMillis() + 10_000
        while (reloaded(issue).comments.none { it.content.startsWith("Merged:") } && System.currentTimeMillis() < until) Thread.sleep(100)
        assertThat(reloaded(issue).comments.map { it.content }).anyMatch { it.startsWith("Merged:") }
        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)
    }

    @Test
    fun `addresses are read as pull requests of github only`() {
        val text = "see https://github.com/A/b/pull/1/files, https://www.github.com/a/B/pull/1, https://github.com/a/b/issues/2, https://example.com/a/b/pull/3 and https://github.com/a/b/pull/4"
        assertThat(PullRequestRef.of(text).map { it.named }).containsExactly("b #1", "b #4")
    }

    private fun merged(key: String) {
        pulls[key] = 200 to """{"state":"closed","merged":true,"merged_at":"2026-12-20T10:00:00Z"}"""
    }

    private fun open(key: String) {
        pulls[key] = 200 to """{"state":"open","merged":false,"merged_at":null}"""
    }

    /** An issue in Review whose thread holds [said], as #50 writes it when a task delivers. */
    private fun inReview(said: String): Issue = issues.save(
        Issue(
            workspaceId = workspaceId,
            number = issues.lastNumber(workspaceId) + 1,
            title = "Something delivered",
            status = IssueStatuses.REVIEW,
            reporter = "alice",
            comments = mutableListOf(IssueComment(author = "Responder", content = said)),
        ),
    )

    private fun reloaded(issue: Issue): Issue = TransactionTemplate(transactions).execute {
        requireNotNull(issues.findByIdOrNull(requireNotNull(issue.id))).also { it.comments.size }
    }!!
}
