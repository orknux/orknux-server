package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * An issue in Review closes itself when its pull requests have merged (#54).
 *
 * Follow-up to #50, which puts an issue in Review when its task delivers pull
 * requests. The links are the ones that delivery wrote into the thread, any GitHub pull
 * request address in a later comment, and the pull request rows on the issue's Links.
 * Only github.com, and only pull requests: an address of another host, or one that
 * does not name a pull request, is not looked at, and a hand-over has none.
 *
 * What it does with what [PullRequestReader] answers:
 *
 * - every pull request merged: the issue moves to Closed with a comment naming them
 *   (`Merged: orknux-server #24, orknux-ui #16`), written the way a person's change
 *   is - status, audit line, history and the notification the page's change sends;
 * - one still open: nothing;
 * - one closed without merging: nothing moves, and one comment says so - once, so a
 *   check every ten minutes does not fill the thread;
 * - one that could not be read: nothing, and no comment. A link it cannot read is left
 *   alone and the issue stays in Review.
 *
 * **A person's own status change always wins.** Only an issue that is in Review when
 * the pull requests have been read *and* when the change is written is moved: GitHub
 * is asked outside any transaction, and the status is read again inside the one that
 * writes, so somebody who moved the issue meanwhile is not overwritten.
 *
 * It is asked from two places: [sweepDue], on the clock ([IssueMergeWatchConfig], every
 * [Tunable.ISSUE_MERGE_WATCH_MINUTES]), and [heardOf], from a webhook trigger that
 * receives GitHub's `pull_request` events. What a webhook says is never believed:
 * it only names a pull request, and GitHub is asked what became of it.
 */
@Service
class IssueMergeWatch(
    private val issues: IssueRepository,
    private val links: IssueLinkRepository,
    private val reader: PullRequestReader,
    private val statuses: IssueStatusCatalogue,
    private val history: IssueHistoryRecorder,
    private val newsDesk: IssueNewsDesk,
    private val audit: WorkspaceAuditRecorder,
    private val agents: AgentRepository,
    private val tuning: Tuning,
    transactions: PlatformTransactionManager,
) {

    private val reading = TransactionTemplate(transactions).apply { isReadOnly = true }
    private val writing = TransactionTemplate(transactions)

    /** When the clock last swept; in memory, so a restart sweeps at the first tick. */
    private val last = AtomicReference<OffsetDateTime?>(null)

    /** What the pass over one issue decided, for the sweep's count and for the suite. */
    enum class Outcome { CLOSED, SAID_NOT_MERGED, LEFT }

    /** Sweeps when the setting's interval has passed since the last. */
    fun sweepDue() {
        val every = Duration.ofMinutes(tuning[Tunable.ISSUE_MERGE_WATCH_MINUTES].toLong())
        val before = last.get()
        if (before != null && before.plus(every).isAfter(OffsetDateTime.now())) return
        sweep()
    }

    /** Looks at every issue in Review; answers how many it closed. One that fails is logged and the rest go on. */
    fun sweep(): Int {
        last.set(OffsetDateTime.now())
        return issues.idsWithStatus(IssueStatuses.REVIEW).count { id ->
            runCatching { check(id) }
                .onFailure { log.warn("Issue {} could not be checked for merged pull requests", id, it) }
                .getOrNull() == Outcome.CLOSED
        }
    }

    /** A webhook delivery: GitHub's pull_request event, closed. Anything else is not for this. */
    fun heardOf(headers: Map<String, String>, body: JsonNode) {
        val event = headers.entries.firstOrNull { it.key.equals("x-github-event", ignoreCase = true) }?.value
        if (event != "pull_request" || body.path("action").asString("") != "closed") return
        val address = body.path("pull_request").path("html_url").asString("").ifBlank { return }
        val ref = PullRequestRef.of(address).firstOrNull() ?: return
        // After the answer: GitHub waits for ours, and what is asked of it in turn is slow.
        listener.execute {
            runCatching { onPullRequest(ref) }.onFailure { log.warn("A webhook for {} could not be handled", ref, it) }
        }
    }

    /** Checks every issue in Review that names [ref]. */
    fun onPullRequest(ref: PullRequestRef): Int =
        issues.idsWithStatus(IssueStatuses.REVIEW).count { id ->
            val names = reading.execute { issues.findByIdOrNull(id)?.let { refsOf(it) } }.orEmpty()
            names.any { it.sameAs(ref) } && check(id) == Outcome.CLOSED
        }

    /** One issue: read its pull requests, then act on what they say. */
    fun check(issueId: Long): Outcome {
        val seen = reading.execute {
            val issue = issues.findByIdOrNull(issueId)?.takeIf { it.status == IssueStatuses.REVIEW } ?: return@execute null
            Seen(issue.workspaceId, (issue.assignee?.takeIf { it.kind == AssigneeKind.AGENT })?.id?.toLongOrNull(), refsOf(issue))
        } ?: return Outcome.LEFT
        if (seen.refs.isEmpty()) return Outcome.LEFT

        val states = seen.refs.associateWith { ref ->
            runCatching { reader.read(seen.workspaceId, seen.agentId, ref) }
                .getOrElse { PullRequestState.Unreadable(it.message ?: "It could not be read") }
        }
        states.forEach { (ref, state) ->
            if (state is PullRequestState.Unreadable) log.info("{} could not be read: {}", ref, state.why)
        }
        val merged = states.filterValues { it is PullRequestState.Merged }.keys
        val unmerged = states.filterValues { it is PullRequestState.ClosedUnmerged }.keys

        return when {
            merged.size == states.size -> write(issueId, merged.toList(), closing = true)
            unmerged.isNotEmpty() -> write(issueId, unmerged.toList(), closing = false)
            else -> Outcome.LEFT
        }
    }

    private data class Seen(val workspaceId: Long, val agentId: Long?, val refs: List<PullRequestRef>)

    /** The pull requests an issue names: its task's delivery and comments, and its Links. */
    private fun refsOf(issue: Issue): List<PullRequestRef> {
        val text = issue.comments.joinToString("\n") { it.content } + "\n" +
            links.findByIssueIdOrderByAddedAtAscIdAsc(requireNotNull(issue.id)).joinToString("\n") { it.url }
        return PullRequestRef.of(text)
    }

    /** Writes what was found, if the issue is still in Review - a person's change since is theirs. */
    private fun write(issueId: Long, named: List<PullRequestRef>, closing: Boolean): Outcome = writing.execute {
        val issue = issues.findByIdOrNull(issueId)?.takeIf { it.status == IssueStatuses.REVIEW } ?: return@execute Outcome.LEFT
        val said = if (closing) {
            "Merged: " + named.joinToString(", ") { it.named }
        } else {
            "Not closed: " + named.joinToString(", ") { it.named } +
                (if (named.size == 1) " was" else " were") + " closed without merging, so the issue stays in Review."
        }
        // The same words again would be the same news every check.
        if (!closing && issue.comments.any { it.author == AUTHOR && it.content == said }) return@execute Outcome.LEFT

        val now = OffsetDateTime.now()
        val was = issue.status
        var target: String? = null
        if (closing) {
            val held = statuses.of(issue.workspaceId)
            target = (held.firstOrNull { it.key == IssueStatuses.CLOSED } ?: held.firstOrNull { it.closed })?.key
                ?: return@execute Outcome.LEFT
            issue.status = target
        }
        issue.comments.add(IssueComment(author = AUTHOR, content = said))
        issue.lastCommentAt = now
        issue.lastModifiedAt = now
        issue.lastModifiedBy = AUTHOR
        val saved = issues.saveAndFlush(issue)

        if (target != null) {
            audit.recordAutomated(
                saved.workspaceId,
                WorkspaceAuditCategory.WORKSPACE,
                "Issue #${saved.number} ${statuses.auditedAs(saved.workspaceId, saved.status, was)}",
                AUTHOR,
            )
            history.statusChanged(saved, was, saved.status, AUTHOR)
            newsDesk.statusChanged(saved, AUTHOR)
        }
        val posted = saved.comments.maxByOrNull { requireNotNull(it.id) }
        newsDesk.commented(saved, AUTHOR, requireNotNull(posted).content, commentId = posted.id)
        if (closing) Outcome.CLOSED else Outcome.SAID_NOT_MERGED
    } ?: Outcome.LEFT

    private fun PullRequestRef.sameAs(other: PullRequestRef) =
        owner.equals(other.owner, ignoreCase = true) && repo.equals(other.repo, ignoreCase = true) && number == other.number

    private companion object {
        /** Who the comment and the history say did it: the server, as when a task ends. */
        const val AUTHOR = "Orknux"

        val log = LoggerFactory.getLogger(IssueMergeWatch::class.java)

        /** One thread: webhook deliveries are rare and each asks GitHub. */
        val listener = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "issue-merge-watch").apply { isDaemon = true }
        }
    }
}
