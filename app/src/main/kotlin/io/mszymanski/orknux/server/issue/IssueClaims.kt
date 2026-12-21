package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.groupchat.TrackerLines
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/** What asking to claim an issue came to. */
sealed interface IssueClaim {
    /** It is the caller's now - or was already, which is [already]. */
    data class Yours(val issue: Issue, val already: Boolean) : IssueClaim

    /** Somebody else has it: [by], since [since]. */
    data class Held(val issue: Issue, val by: String, val since: OffsetDateTime) : IssueClaim
}

/**
 * Taking an issue so that two cannot (#47). Two sessions of agents filed the same issue in the same
 * minute, and the same race exists one step later: both read "unassigned" and both write their own name.
 *
 * The claim is one conditional `UPDATE` - it assigns only where nobody holds the issue, or the caller does -
 * which the database decides, atomically, on Postgres and on SQLite alike; whoever's statement matches no
 * row is told who holds it and since when. Nothing is read and then written.
 */
@Service
class IssueClaims(
    private val issues: IssueRepository,
    private val users: AppUserRepository,
    private val agents: AgentRepository,
    private val events: IssueEventRepository,
    private val history: IssueHistoryRecorder,
    private val newsDesk: IssueNewsDesk,
    private val audit: WorkspaceAuditRecorder,
    private val tracker: TrackerLines,
    transactions: org.springframework.transaction.PlatformTransactionManager,
) {

    private val writing = org.springframework.transaction.support.TransactionTemplate(transactions)

    /**
     * [issueId] claimed for [claimer] - the person or agent as an assignee - who is called [name] in the audit
     * and in the channel.
     *
     * Not one transaction around all of it, on purpose: a transaction that read the issue and then wrote it
     * is, on SQLite, one that fails when another writer committed in between - which is exactly the race this
     * exists to settle. The read is its own, the claim is one statement in a transaction of its own, and what
     * follows from a win is written in another.
     */
    fun claim(issueId: Long, claimer: Assignee, name: String, actor: String): IssueClaim {
        val before = issues.findByIdOrNull(issueId) ?: throw IssueNotFoundException(issueId)
        val kind = requireNotNull(claimer.kind)
        val id = requireNotNull(claimer.id)
        val took = issues.claimFor(issueId, kind, id, actor, OffsetDateTime.now())
        val after = issues.findByIdOrNull(issueId) ?: throw IssueNotFoundException(issueId)
        if (took == 0) return IssueClaim.Held(after, holderOf(after), heldSince(after))
        val already = before.assignee?.let { it.kind to it.id } == (kind to id)
        if (!already) {
            writing.executeWithoutResult {
                val held = requireNotNull(issues.findByIdOrNull(issueId))
                newsDesk.assigned(held, actor)
                history.assigneeChanged(held, null, name, actor)
                audit.recordAutomated(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Issue #${held.number} assigned to $name", actor)
                tracker.say(held.workspaceId, "$name claimed #${held.number}")
            }
        }
        return IssueClaim.Yours(after, already)
    }

    /** Who holds [issue], as the name they go by. */
    fun holderOf(issue: Issue): String {
        val held = issue.assignee
        val id = held?.id ?: return "nobody"
        return when (held.kind) {
            AssigneeKind.USER -> users.findByIdOrNull(id.toLongOrNull() ?: -1)?.displayName
            AssigneeKind.AGENT -> agents.findByIdOrNull(id.toLongOrNull() ?: -1)?.name
            else -> null
        } ?: "somebody who is no longer here"
    }

    /** When [issue] last changed hands: the newest assignee line of its history, or - for one that has none - when it was last touched. */
    fun heldSince(issue: Issue): OffsetDateTime =
        events.findByIssueIdOrderByAtAscIdAsc(requireNotNull(issue.id)).lastOrNull { it.kind == IssueEventKind.ASSIGNEE }?.at ?: issue.lastModifiedAt
}

/**
 * Open issues that look like one about to be filed (#47): the same words in the title - or most of the
 * title's words in somebody's title or text - among the issues of the last few days that are not closed.
 * Not a search engine: it errs towards saying "these look similar" and letting a person or an agent say
 * `file_anyway`, since a duplicate costs more than one question.
 */
@Service
class IssueSimilarity(
    private val issues: IssueRepository,
    private val statuses: IssueStatusCatalogue,
    private val tuning: Tuning,
) {

    /** The likeliest duplicates of an issue about to be filed in [workspaceId], newest first, at most [MOST]. */
    @Transactional(readOnly = true)
    fun like(workspaceId: Long, title: String, description: String?): List<Issue> {
        val wanted = words(title)
        if (wanted.size < 2) return emptyList()
        val whole = wanted + words(description.orEmpty())
        val since = OffsetDateTime.now().minusDays(tuning[Tunable.ISSUE_DUPLICATE_DAYS].toLong())
        return issues.createdSince(workspaceId, since, org.springframework.data.domain.PageRequest.of(0, LOOKED_AT))
            .filterNot { statuses.isClosed(workspaceId, it.status) }
            .filter { looksLike(wanted, whole, it) }
            .take(MOST)
    }

    private fun looksLike(title: Set<String>, whole: Set<String>, other: Issue): Boolean {
        val theirs = words(other.title)
        if (theirs.size < 2) return false
        val shared = title.intersect(theirs).size
        if (shared >= 2 && shared.toDouble() / minOf(title.size, theirs.size) >= TITLE_OVERLAP) return true
        val theirWhole = theirs + words(other.description.orEmpty())
        val common = whole.intersect(theirWhole).size
        return common >= 4 && common.toDouble() / whole.union(theirWhole).size >= TEXT_JACCARD
    }

    companion object {
        const val MOST = 5
        private const val LOOKED_AT = 300
        private const val TITLE_OVERLAP = 0.7
        private const val TEXT_JACCARD = 0.5

        private val STOP = setOf(
            "the", "and", "for", "with", "that", "this", "from", "can", "are", "not", "but", "its", "has", "have", "was",
            "into", "when", "then", "than", "per", "via", "all", "any", "one", "too", "out", "our", "your", "their",
        )

        /** The words of [text] that carry meaning: lower-case, three letters or more, plural dropped, no filler. */
        fun words(text: String): Set<String> = Regex("[\\p{L}\\p{N}]+").findAll(text.lowercase())
            .map { it.value }
            .filter { it.length >= 3 && it !in STOP }
            .map { if (it.length > 3 && it.endsWith("s") && !it.endsWith("ss")) it.dropLast(1) else it }
            .toSet()
    }
}
