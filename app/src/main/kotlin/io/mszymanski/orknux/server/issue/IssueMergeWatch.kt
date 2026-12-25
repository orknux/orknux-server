package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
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
 * An issue in Review says so when its pull requests have merged (#54), and stays
 * where it is.
 *
 * It used to move itself to Closed, and that was wrong: Closed is the column the
 * person who tests a change moves it to once they have seen it work, and a merge is
 * not that. On 2026-12-23 nine merged issues went to Closed before anybody had
 * tried them, and went back there six minutes after they were reopened. Moving an
 * issue on a merge is for an automation somebody sets up, not for the server.
 *
 * Follow-up to #50, which puts an issue in Review when its task delivers pull
 * requests. The links are the ones that delivery wrote into the thread, any GitHub pull
 * request address in a later comment, and the pull request rows on the issue's Links.
 * Only github.com, and only pull requests: an address of another host, or one that
 * does not name a pull request, is not looked at, and a hand-over has none.
 *
 * What it does with what [PullRequestReader] answers:
 *
 * - every pull request merged: one comment naming them (`Merged: orknux-server #24,
 *   orknux-ui #16`), with the notification a comment sends - once, and the status
 *   is not touched;
 * - one still open: nothing;
 * - one closed without merging: nothing moves, and one comment says so - once, so a
 *   check every ten minutes does not fill the thread;
 * - one that could not be read: nothing, and no comment. A link it cannot read is left
 *   alone and the issue stays in Review.
 *
 * Only an issue in Review is looked at, both when the pull requests are read and when
 * the comment is written: GitHub is asked outside any transaction, and the status is
 * read again inside the one that writes.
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
    private val newsDesk: IssueNewsDesk,
    private val agents: AgentRepository,
    private val tuning: Tuning,
    transactions: PlatformTransactionManager,
) {

    private val reading = TransactionTemplate(transactions).apply { isReadOnly = true }
    private val writing = TransactionTemplate(transactions)

    /** When the clock last swept; in memory, so a restart sweeps at the first tick. */
    private val last = AtomicReference<OffsetDateTime?>(null)

    /** What the pass over one issue decided, for the sweep's count and for the suite. */
    enum class Outcome { SAID_MERGED, SAID_NOT_MERGED, LEFT }

    /** Sweeps when the setting's interval has passed since the last. */
    fun sweepDue() {
        val every = Duration.ofMinutes(tuning[Tunable.ISSUE_MERGE_WATCH_MINUTES].toLong())
        val before = last.get()
        if (before != null && before.plus(every).isAfter(OffsetDateTime.now())) return
        sweep()
    }

    /** Looks at every issue in Review; answers how many it said were merged. One that fails is logged and the rest go on. */
    fun sweep(): Int {
        last.set(OffsetDateTime.now())
        return issues.idsWithStatus(IssueStatuses.REVIEW).count { id ->
            runCatching { check(id) }
                .onFailure { log.warn("Issue {} could not be checked for merged pull requests", id, it) }
                .getOrNull() == Outcome.SAID_MERGED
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
            names.any { it.sameAs(ref) } && check(id) == Outcome.SAID_MERGED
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
            merged.size == states.size -> write(issueId, merged.toList(), merged = true)
            unmerged.isNotEmpty() -> write(issueId, unmerged.toList(), merged = false)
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

    /** Says what was found, if the issue is still in Review; never moves it. */
    private fun write(issueId: Long, named: List<PullRequestRef>, merged: Boolean): Outcome = writing.execute {
        val issue = issues.findByIdOrNull(issueId)?.takeIf { it.status == IssueStatuses.REVIEW } ?: return@execute Outcome.LEFT
        val said = if (merged) {
            "Merged: " + named.joinToString(", ") { it.named }
        } else {
            "Not closed: " + named.joinToString(", ") { it.named } +
                (if (named.size == 1) " was" else " were") + " closed without merging, so the issue stays in Review."
        }
        // The same words again would be the same news every check.
        if (issue.comments.any { it.author == AUTHOR && it.content == said }) return@execute Outcome.LEFT

        val now = OffsetDateTime.now()
        issue.comments.add(IssueComment(author = AUTHOR, content = said))
        issue.lastCommentAt = now
        issue.lastModifiedAt = now
        issue.lastModifiedBy = AUTHOR
        val saved = issues.saveAndFlush(issue)

        val posted = saved.comments.maxByOrNull { requireNotNull(it.id) }
        newsDesk.commented(saved, AUTHOR, requireNotNull(posted).content, commentId = posted.id)
        if (merged) Outcome.SAID_MERGED else Outcome.SAID_NOT_MERGED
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
