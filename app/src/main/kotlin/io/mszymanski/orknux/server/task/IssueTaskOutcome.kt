package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.IssueComment
import io.mszymanski.orknux.server.issue.IssueHistoryRecorder
import io.mszymanski.orknux.server.issue.IssueNewsDesk
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.issue.IssueStatuses
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * Where the issue a task started from goes when the task ends (#50).
 *
 * The status is written by the server from how the task ended, so nothing depends on
 * the agent remembering to move it:
 *
 * - finished with a delivery (a pull request or a hand-over) moves the issue to Review,
 *   with a comment linking what was delivered;
 * - stopped, failed, or finished with nothing delivered moves it back to the workspace's
 *   initial status, with a comment saying the task ended without delivering.
 *
 * Only an issue still in progress is moved. [IssueTaskStarter] set it there when the task
 * began, so anything else means a person has changed it since, and their change stands.
 */
@Service
class IssueTaskOutcome(
    private val issues: IssueRepository,
    private val agents: AgentRepository,
    private val history: IssueHistoryRecorder,
    private val newsDesk: IssueNewsDesk,
    private val audit: WorkspaceAuditRecorder,
    private val statuses: IssueStatusCatalogue,
) {

    /** Moves the task's issue as the task's ending says. Does nothing for a task with no issue. */
    @Transactional
    fun settle(task: Task, delivered: TaskDelivery?) {
        val issueId = task.issueId ?: return
        val issue = issues.findByIdOrNull(issueId) ?: return
        if (issue.status != IssueStatuses.IN_PROGRESS) return

        val delivering = task.status == TaskStatus.DONE && delivered != null
        val held = statuses.of(issue.workspaceId)
        val target = (if (delivering) held.firstOrNull { it.key == IssueStatuses.REVIEW } else held.firstOrNull { it.initial })
            ?: return

        val author = task.agentId?.let { agents.findByIdOrNull(it) }?.name ?: "Orknux"
        val said = delivered?.takeIf { delivering }?.let(::deliveredSaid) ?: undeliveredSaid(task)

        val now = OffsetDateTime.now()
        issue.status = target.key
        issue.comments.add(IssueComment(author = author, content = said))
        issue.lastCommentAt = now
        issue.lastModifiedAt = now
        issue.lastModifiedBy = author
        val saved = issues.saveAndFlush(issue)

        // A task ends on its own thread, with nobody signed in: the agent is who moved it. `record` wants a
        // signed-in user and threw here, which undid the whole move - the issue stayed In progress (#50).
        audit.recordAutomated(
            saved.workspaceId,
            WorkspaceAuditCategory.WORKSPACE,
            "Issue #${saved.number} ${statuses.auditedAs(saved.workspaceId, saved.status, IssueStatuses.IN_PROGRESS)}",
            author,
        )
        history.statusChanged(saved, IssueStatuses.IN_PROGRESS, saved.status, author)
        newsDesk.statusChanged(saved, author)
        val posted = saved.comments.maxByOrNull { requireNotNull(it.id) }
        newsDesk.commented(saved, author, requireNotNull(posted).content, commentId = posted.id)
    }

    /** What was delivered, with the links, so the thread holds them. */
    private fun deliveredSaid(delivered: TaskDelivery): String = when (delivered) {
        is TaskDelivery.PullRequests ->
            "Its task delivered ${if (delivered.urls.size == 1) "a pull request" else "pull requests"}: " +
                delivered.urls.joinToString(", ") + "."
        is TaskDelivery.Handover -> "Its task delivered a hand-over: ${delivered.where}."
    }

    /** Why nothing was delivered, and that the work can be started again. */
    private fun undeliveredSaid(task: Task): String {
        val why = task.endedBecause?.takeIf { task.status != TaskStatus.DONE }?.let { " ($it)" }.orEmpty()
        return "Its task ended without delivering - start it again.$why"
    }
}
