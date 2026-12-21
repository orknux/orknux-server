package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.issue.Assignee
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueEventKind
import io.mszymanski.orknux.server.issue.IssueEventRepository
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatuses
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime

/**
 * How an issue's status follows the task started from it (#50).
 *
 * The task is written straight into the database in the state the test needs and
 * [IssueTaskOutcome.settle] is called on it, which is what [TaskLoop] and
 * [TaskService.stop] call when a task ends. Driving a real model through a task is
 * what TaskLoopTest does; here the question is only what becomes of the issue.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueTaskOutcomeTest(
    @Autowired val outcomes: IssueTaskOutcome,
    @Autowired val issues: IssueRepository,
    @Autowired val tasks: TaskRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val history: IssueEventRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val transactions: PlatformTransactionManager,
) {

    private var workspaceId: Long = 0
    private var agentId: Long = 0

    @BeforeEach
    fun reset() {
        tasks.deleteAll()
        history.deleteAll()
        news.deleteAll()
        issues.deleteAll()
        events.deleteAll()
        sessions.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "outcomes")).id)
        agentId = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Responder", type = AgentType.LLM)).id,
        )
    }

    /** A task delivering a pull request moves its issue to Review, with the links in the thread. */
    @Test
    fun `a task that delivers a pull request moves its issue to review with the links`() {
        val issue = filed(status = IssueStatuses.IN_PROGRESS)
        val task = finished(issue, TaskStatus.DONE)

        outcomes.settle(task, TaskDelivery.PullRequests(listOf("https://github.com/orknux/orknux-server/pull/77")))

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        val comment = after.comments.single()
        assertThat(comment.author).isEqualTo("Responder")
        assertThat(comment.content).isEqualTo(
            "Its task delivered a pull request: https://github.com/orknux/orknux-server/pull/77.",
        )
        assertThat(history.findAll().filter { it.kind == IssueEventKind.STATUS }.map { it.became })
            .containsExactly(IssueStatuses.REVIEW)
    }

    /**
     * A task ends on a thread of its own, with nobody signed in - and the audit line asked for a signed-in user,
     * threw, and undid the move: on a snapshot server every issue whose task delivered stayed In progress. The
     * rest of this class runs signed in as alice, which is how it never saw it.
     */
    @Test
    fun `an issue moves when its task ends with nobody signed in`() {
        val issue = filed(status = IssueStatuses.IN_PROGRESS)
        val task = finished(issue, TaskStatus.DONE)

        val signedIn = org.springframework.security.core.context.SecurityContextHolder.getContext()
        org.springframework.security.core.context.SecurityContextHolder.clearContext()
        try {
            outcomes.settle(task, TaskDelivery.PullRequests(listOf("https://github.com/orknux/orknux-server/pull/78")))
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.setContext(signedIn)
        }

        assertThat(reloaded(issue).status).isEqualTo(IssueStatuses.REVIEW)
    }

    /** A hand-over also goes to review, saying where it was handed. */
    @Test
    fun `a hand-over moves the issue to review and says where`() {
        val issue = filed(status = IssueStatuses.IN_PROGRESS)
        val task = finished(issue, TaskStatus.DONE)

        outcomes.settle(task, TaskDelivery.Handover("the report at /tmp/report.md"))

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.REVIEW)
        assertThat(after.comments.single().content).isEqualTo("Its task delivered a hand-over: the report at /tmp/report.md.")
    }

    /** A task that stopped, failed, or finished with nothing delivered goes back to open. */
    @Test
    fun `a stopped or failed task moves its issue back to open with a comment`() {
        for (status in listOf(TaskStatus.STOPPED, TaskStatus.FAILED)) {
            val issue = filed(status = IssueStatuses.IN_PROGRESS)
            val task = finished(issue, status, endedBecause = "out of turns after 40")

            outcomes.settle(task, null)

            val after = reloaded(issue)
            assertThat(after.status).isEqualTo(IssueStatuses.OPEN)
            assertThat(after.comments.single().content)
                .isEqualTo("Its task ended without delivering - start it again. (out of turns after 40)")
        }
    }

    /** A task that says it finished but delivered nothing is the same case: back to open. */
    @Test
    fun `a finished task with nothing delivered moves its issue back to open`() {
        val issue = filed(status = IssueStatuses.IN_PROGRESS)
        val task = finished(issue, TaskStatus.DONE)

        outcomes.settle(task, null)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.OPEN)
        assertThat(after.comments.single().content).isEqualTo("Its task ended without delivering - start it again.")
    }

    /**
     * A person who moved the issue while the task ran is not overwritten.
     *
     * Both endings: a delivery and a stop. The issue is in Closed, as a person left it.
     */
    @Test
    fun `a status a person has changed meanwhile is left alone`() {
        val issue = filed(status = IssueStatuses.CLOSED)
        val delivered = finished(issue, TaskStatus.DONE)
        outcomes.settle(delivered, TaskDelivery.Handover("somewhere"))
        val stopped = finished(issue, TaskStatus.STOPPED, endedBecause = "stopped by alice")
        outcomes.settle(stopped, null)

        val after = reloaded(issue)
        assertThat(after.status).isEqualTo(IssueStatuses.CLOSED)
        assertThat(after.comments).isEmpty()
        assertThat(history.findAll().filter { it.kind == IssueEventKind.STATUS }).isEmpty()
        assertThat(audit.findAll().map { it.message }).noneMatch { it.startsWith("Issue #") }
    }

    /** A task that was not started from an issue has nothing to move. */
    @Test
    fun `a task with no issue touches no issue`() {
        val task = tasks.save(task(issueId = null, status = TaskStatus.DONE))

        outcomes.settle(task, TaskDelivery.Handover("somewhere"))

        assertThat(issues.findAll()).isEmpty()
        assertThat(news.findAll()).isEmpty()
    }

    /** The issue as the database holds it now, with its thread loaded inside a session. */
    private fun reloaded(issue: Issue): Issue = TransactionTemplate(transactions).execute {
        requireNotNull(issues.findByIdOrNull(requireNotNull(issue.id))).also { it.comments.size }
    }!!

    /** An issue in the database, in whatever state the test needs it. */
    private fun filed(status: String): Issue = issues.save(
        Issue(
            workspaceId = workspaceId,
            number = issues.lastNumber(workspaceId) + 1,
            title = "Something to look at",
            description = "It does the wrong thing.",
            status = status,
            reporter = "alice",
            assignee = Assignee(AssigneeKind.AGENT, agentId.toString()),
        ),
    )

    /** A task started from [issue] that has reached [status] and was ended as the test says. */
    private fun finished(issue: Issue, status: TaskStatus, endedBecause: String = "finished"): Task =
        tasks.save(task(issueId = requireNotNull(issue.id), status = status, endedBecause = endedBecause))

    private fun task(issueId: Long?, status: TaskStatus, endedBecause: String = "finished"): Task = Task(
        workspaceId = workspaceId,
        title = "#1 Something to look at",
        prompt = "Do the thing",
        agentId = agentId,
        status = status,
        issueId = issueId,
        createdBy = "alice",
        turnsAllowed = 10,
        secondsAllowed = 600,
        endedBecause = endedBecause,
        finishedAt = OffsetDateTime.now(),
    )
}
