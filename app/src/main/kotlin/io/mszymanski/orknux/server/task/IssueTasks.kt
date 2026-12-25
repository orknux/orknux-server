package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueComment
import io.mszymanski.orknux.server.issue.IssueHistoryRecorder
import io.mszymanski.orknux.server.issue.IssueNewsDesk
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.issue.IssueStatuses
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * What an agent is handed when a task is started from an issue.
 *
 * The hard question in #230 is not how to start the task - [TaskService.start]
 * is the door and it takes a prompt - it is *what the prompt says*. An issue is
 * not one field: it has a title, a kind, labels, a description and a thread, and
 * the agent gets no second chance to ask a person what was meant.
 *
 * The decision, and the reasoning for each part of it:
 *
 * - **The title, the number and the kind go in.** The number is how everybody
 *   in this product refers to an issue, so an agent that never sees it cannot
 *   write a sentence anybody can match up to anything. The kind is a one-word
 *   statement of what is wanted - a Bug is to be made to stop happening, a
 *   Feature is to be built - and it is the cheapest useful line in the whole
 *   prompt.
 *
 * - **The labels go in, unread.** They are this workspace's own vocabulary and
 *   nothing here can interpret them, but `p1` and `slack` together tell an agent
 *   more about where to look than a paragraph of description often does.
 *
 * - **The description goes in whole.** It is what the reporter wrote in order to
 *   be read, and summarising it would mean asking a model to decide what matters
 *   before the model that has to do the work has seen any of it.
 *
 * - **The comments go in, and this is the part that had to be argued.** A title
 *   alone is thin: half the trackers in the world have issues whose title is
 *   "doesn't work" and whose meaning is entirely in the thread. But a thread can
 *   also be forty messages of people talking past each other. Leaving them out
 *   makes the agent act on a question that was already answered; putting them in
 *   makes it read some noise. Reading noise is the cheaper mistake, so they go
 *   in - in full, oldest first, with who said what.
 *
 * - **When the thread is too long, the earliest are dropped and the prompt says
 *   so.** A decision about what to do is reached at the end of an argument, not
 *   at the start of it, so an agent handed only the first ten comments of forty
 *   would be acting on a position that was overturned. Dropping from the front is
 *   the only cut that cannot do that, and saying how many were dropped stops the
 *   agent believing it has read everything.
 *
 * The one instruction here about finishing is how to report what was delivered, because the issue's status is written from it (#50); the rest of finishing is `TaskLoop`'s.
 * `TaskLoop` already tells every task, every turn, to call `task_done` with a
 * summary and what its two other tools are for; a second set of instructions in
 * the prompt is a second set to drift from the first. The prompt is the problem.
 * The briefing is the job.
 */
object IssueTaskPrompt {

    /**
     * How much of the thread is handed over, in characters.
     *
     * A number rather than a count of comments, because what costs the agent its
     * attention is words and not rows - twenty one-line replies are cheaper to
     * read than one pasted stack trace. Generous on purpose: this is a budget
     * for cutting an argument that got out of hand, not a budget for the
     * ordinary issue, which fits several times over.
     */
    const val THREAD_BUDGET = 8_000

    /**
     * How to report delivery, so the issue's status can follow it (#50). The server writes the
     * status from `task_done`, so an agent that does not say what it delivered leaves the issue
     * back at open.
     */
    const val DELIVERY = "When you finish, call task_done and say what was delivered, so the issue can say what happened. " +
        "For a pull request, pass delivered as {\"kind\": \"pr\", \"urls\": [\"<the link of each pull request>\"]}. " +
        "For anything else you handed over, pass {\"kind\": \"handover\", \"where\": \"<where it is>\"}. " +
        "Leave delivered out only when nothing was delivered: the issue then goes back to open."

    /** The whole issue, in the order somebody reading it would meet it. */
    fun of(issue: Issue): String = buildString {
        appendLine("Issue #${issue.number}: ${issue.title}")
        issue.type?.let { appendLine("Kind: ${it.name}") }
        if (issue.labels.isNotEmpty()) appendLine("Labels: ${issue.labels.sorted().joinToString(", ")}")
        appendLine()

        appendLine("What it says:")
        val said = issue.description?.trim().orEmpty()
        appendLine(said.ifEmpty { "(nothing was written under the title)" })

        thread(issue)?.let { appendLine().append(it) }
        appendLine().appendLine(DELIVERY)
    }

    /** The name the task carries, so a list of tasks says which issue each is. */
    fun titleOf(issue: Issue): String = "#${issue.number} ${issue.title}".take(Task.TITLE_LENGTH)

    /**
     * The conversation, newest kept, oldest dropped, or null where there is none.
     *
     * Assembled backwards and reversed at the end, which is what makes the
     * dropping fall on the front: the budget is spent on the latest comments
     * first because those are the ones that decided anything.
     */
    private fun thread(issue: Issue): String? {
        if (issue.comments.isEmpty()) return null

        val kept = mutableListOf<String>()
        var spent = 0
        var left = issue.comments.size
        for (comment in issue.comments.reversed()) {
            val line = "${comment.author}: ${comment.content.trim()}"
            if (spent + line.length > THREAD_BUDGET && kept.isNotEmpty()) break
            kept += line
            spent += line.length
            left -= 1
        }

        return buildString {
            append("What has been said about it, oldest first")
            if (left > 0) append(" (the earliest $left of ${issue.comments.size} are left out)")
            appendLine(":")
            kept.reversed().forEach { appendLine().appendLine(it) }
        }
    }
}

/**
 * "Start by AI": the issue's own agent set to work on the issue.
 *
 * Everything about *starting* is [TaskService.start]'s, which is the door #229
 * left open - this composes the prompt, hands it over with the issue's id, and
 * then does the half that belongs to the tracker: the issue is picked up, its
 * history says so, its room hears, and the workspace's audit log holds one line
 * for the task and one for the issue.
 *
 * All of that is here rather than at the door because this is the one place that
 * knows what actually changed. The controller checks access and calls this; a
 * controller that also wrote the audit would either have to be told whether the
 * status moved or would write a line saying an issue was picked up that was
 * already in progress.
 *
 * The actor is a parameter and is never read from the security context, exactly
 * as [IssueHistoryRecorder] takes one: a caller that already knows who is asking
 * cannot then write a different name here than it wrote on the change itself.
 */
@Service
class IssueTaskStarter(
    private val issues: IssueRepository,
    /** Only to put the agent's name on the issue's history; the task holds its id. */
    private val agents: AgentRepository,
    private val tasks: TaskRepository,
    private val service: TaskService,
    private val history: IssueHistoryRecorder,
    private val newsDesk: IssueNewsDesk,
    private val automations: io.mszymanski.orknux.server.automation.AutomationEvents,
    private val audit: WorkspaceAuditRecorder,
    /** Whether the issue counts as done here, and what picking it up is called. */
    private val statuses: IssueStatusCatalogue,
    /** Where the installation is reached from, so the link to the task is one that works anywhere it is read. */
    private val web: WebProperties,
    private val users: io.mszymanski.orknux.server.user.AppUserRepository,
    transactions: org.springframework.transaction.PlatformTransactionManager,
) {
    private val writing = org.springframework.transaction.support.TransactionTemplate(transactions)

    /**
     * The task this issue already has going, or null.
     *
     * What makes pressing the button twice safe, and what the page draws instead
     * of the button. One question asked in one place, so the control and the
     * refusal cannot disagree about whether there is a task running - which is
     * the whole of the two-windows problem: both people see the button, both
     * press it, and only one of them may win.
     */
    fun runningOn(issue: Issue): Task? {
        val issueId = issue.id ?: return null
        return tasks.findByIssueIdOrderByCreatedAtDescIdDesc(issueId).firstOrNull { !it.status.over }
    }

    /** Every task this issue started, newest first. The link the other way. */
    fun startedBy(issue: Issue): List<Task> =
        issue.id?.let(tasks::findByIssueIdOrderByCreatedAtDescIdDesc).orEmpty()

    /**
     * Sets the issue's agent to work on it, and records that somebody did.
     *
     * Three refusals, and each of them is something the page has already made
     * unpressable - they are here because a button is a courtesy and a check is
     * a rule, and the second window is the case where the two differ.
     */
    fun start(issue: Issue, by: String, reasoningEffort: String? = null): Task = service.withIssueLock(issue.id) {
        requireNotNull(
            writing.execute {
                val agentId = agentOn(issue)
                    ?: throw TaskNotRunnableException("Issue #${issue.number} is not assigned to an agent")
                // Any status the workspace counts as done, not only the one called
                // Closed: an issue marked Won't fix is not to be started either.
                if (statuses.isClosed(issue.workspaceId, issue.status)) {
                    throw TaskNotRunnableException("Issue #${issue.number} is closed")
                }
                if (runningOn(issue) != null) {
                    throw TaskNotRunnableException("Issue #${issue.number} already has a task working on it")
                }

                val task = service.start(
                    NewTask(
                        workspaceId = issue.workspaceId,
                        prompt = IssueTaskPrompt.of(issue),
                        title = IssueTaskPrompt.titleOf(issue),
                        agentId = agentId,
                        reasoningEffort = reasoningEffort,
                        issueId = issue.id,
                        createdBy = by,
                    ),
                )
                audit.record(issue.workspaceId, WorkspaceAuditCategory.TASK, "Task ${task.title} started")
                announce(issue, agents.findByIdOrNull(agentId)?.name, by, task)
                pickUp(issue, by)
                task
            },
        )
    }

    /**
     * The agent the issue is assigned to, or null where it is assigned to
     * anything else.
     *
     * A person, a model and nobody are all "no" here, and the kind is what says
     * so - [AssigneeKind] already tells the three apart, so nothing needs to
     * guess from the id.
     *
     * Whether that agent can actually be set to work - it exists, it is this
     * workspace's, it is switched on - is not asked here on purpose.
     * [TaskService.start] asks all three and its refusals name the agent and say
     * which of them failed; a second copy of the question here would answer the
     * same press with a vaguer sentence.
     */
    private fun agentOn(issue: Issue): Long? {
        val assignee = issue.assignee ?: return null
        if (assignee.kind != AssigneeKind.AGENT) return null
        return assignee.id?.toLongOrNull()
    }

    /**
     * The agent says in the thread that it has been set to work on this.
     *
     * A comment and not a line in the history, which is what this was first and
     * what it should not have been. The history is where a *change* to the issue
     * is written down - a status, a label, who holds it - and a person reading
     * the thread sees those as one-line asides between what people said. What
     * happens here is somebody handing the work to an agent, and the agent then
     * writing in the thread when it is done; an announcement that is not in the
     * thread leaves those two halves in different registers, so the first thing
     * the agent says arrives with nothing before it (issue #230).
     *
     * Signed by the agent, because it is the agent speaking - the same name its
     * later comments carry, which is what makes the two read as one voice. Who
     * pressed the button is named inside the sentence rather than being the
     * author: they did not write this - and named as a mention, `@username`,
     * because that is what the page draws as somebody, the way a person's own
     * `@name` is drawn. They are not told about it as a mention: they pressed
     * the button, and "you were mentioned" about their own press is noise.
     *
     * **The task is linked**, because the comment is the only place an issue
     * mentions the task at all and a reader following it has nowhere else to
     * go: the work is happening on that page, live, and the thread's next
     * entry is whatever the agent says when it has finished. An absolute
     * address, from [WebProperties.baseUrl], because the thread is not only
     * read in a browser: an agent is handed it as its prompt and through
     * `orknux_issue`, and a path with no host behind it is not a link once a
     * model has copied it somewhere else. Relative only where no base address
     * is configured at all.
     *
     * Written before the status moves, so the thread reads in the order it
     * happened. Never allowed to be the reason a start fails: the task is
     * already running by the time this is written, and an issue that could not
     * be commented on is not a reason to lose it.
     */
    /**
     * How [username] is named in a mention: by the name people know them by - their display
     * name, where it is one word a mention can hold ("micha") - and by the username otherwise
     * (the open-access account's "Everyone (authentication is off)" is not one). Both notify them.
     */
    private fun mentionOf(username: String): String {
        val shown = users.findByUsername(username)?.displayName?.trim().orEmpty()
        return if (shown.isNotEmpty() && Regex("[\\p{L}\\p{N}._-]+").matches(shown)) shown else username
    }

    private fun announce(issue: Issue, agent: String?, by: String, task: Task) {
        if (agent == null) return
        runCatching {
            val where = web.baseUrl.trimEnd('/') + "/workspace/${issue.workspaceId}/tasks/${requireNotNull(task.id)}"
            issue.comments.add(
                IssueComment(
                    author = agent,
                    content = "Started by AI. @${mentionOf(by)} set me to work on this — [follow it]($where).",
                ),
            )
            issue.lastCommentAt = OffsetDateTime.now()
            issue.lastModifiedAt = OffsetDateTime.now()
            issue.lastModifiedBy = by
            // Flushed rather than saved: the news has to name which comment it
            // is about, and one not yet written has no id to give.
            val saved = issues.saveAndFlush(issue)
            val posted = saved.comments.maxByOrNull { requireNotNull(it.id) }
            newsDesk.commented(saved, agent, requireNotNull(posted).content, commentId = posted.id, unmentioned = by)
            automations.commented(saved, posted.content, agent)
        }.onFailure { log.warn("Could not say on issue #{} that a task had started", issue.number, it) }
    }

    /**
     * The issue moves to in progress, once, and only from open.
     *
     * From open and from nowhere else. An issue already in progress is already
     * where this would put it, and a closed one is not started at all - the
     * refusal above is what stops a button press quietly reopening work somebody
     * had finished.
     *
     * **Moving it on is not done here.** When the task ends, [IssueTaskOutcome]
     * moves the issue to Review or back to Open, from how the task ended (#50),
     * and only while it is still in progress - a status a person has changed in
     * the meantime is left alone.
     */
    private fun pickUp(issue: Issue, by: String) {
        val was = issue.status
        val held = statuses.of(issue.workspaceId)
        // From the status new issues start in, whatever the workspace calls it,
        // and only to IN_PROGRESS - a workspace that has taken that status away
        // has said that "picked up" is not a state its board has, and the issue
        // stays where the person who pressed the button left it.
        if (held.firstOrNull { it.key == was }?.initial != true) return
        val next = held.firstOrNull { it.key == IssueStatuses.IN_PROGRESS } ?: return

        issue.status = next.key
        issue.lastModifiedAt = OffsetDateTime.now()
        issue.lastModifiedBy = by
        val saved = issues.save(issue)

        audit.record(
            saved.workspaceId,
            WorkspaceAuditCategory.WORKSPACE,
            "Issue #${saved.number} ${statuses.auditedAs(saved.workspaceId, saved.status, was)}",
        )
        history.statusChanged(saved, was, saved.status, by)
        newsDesk.statusChanged(saved, by)
        automations.statusChanged(saved, was, saved.status, by)
    }

    private companion object {
        val log = LoggerFactory.getLogger(IssueTaskStarter::class.java)
    }
}
