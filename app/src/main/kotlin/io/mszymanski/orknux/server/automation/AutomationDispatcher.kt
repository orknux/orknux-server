package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/** What a dry run says: which rules the event would wake, which conditions held, what the actions would send. */
data class AutomationTest(
    val rule: IssueAutomation,
    val triggerMatched: Boolean,
    val conditionsHeld: Boolean?,
    val skippedBecause: String?,
    val actions: List<PlannedAction>,
)

/**
 * Hears what happened to an issue and does what the project's rules say.
 *
 * Heard after the change has committed ([TransactionPhase.AFTER_COMMIT], with a
 * fallback where nobody is in a transaction), so a rule never sees what is about
 * to roll back and a slow webhook never holds the writer's transaction open - and
 * a rule that fails is a firing in its history, never a failure of what the
 * person did.
 *
 * **No loops.** The event carries its origin ([AutomationEvent.chain]): the rules
 * whose runs caused it. A rule already in it does not fire again, and a chain
 * longer than `automation.chain.most` stops. A run that changes the issue from
 * another thread cannot be marked, so one rule may fire for one issue only
 * `automation.same.issue.per.minute` times a minute; the rest are SKIPPED, said
 * in the history.
 */
@Service
class AutomationDispatcher(
    private val rules: IssueAutomationRepository,
    private val firings: IssueAutomationFiringRepository,
    private val issues: IssueRepository,
    private val projects: IssueProjects,
    private val matcher: AutomationMatcher,
    private val actions: AutomationActions,
    private val context: AutomationContext,
    private val audit: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
    private val tuning: Tuning,
) {

    /*
     * No transaction of its own: the writer's has committed, a webhook must not hold
     * a connection while it is called, and each save below is then its own commit.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    fun onEvent(event: AutomationEvent) {
        runCatching { fire(event) }.onFailure { log.error("Automations could not be run for issue {}", event.issueId, it) }
    }

    /** Fires every enabled rule of the issue's project that wants [event]; returns how many ran. */
    fun fire(event: AutomationEvent): Int {
        val issue = issues.findById(event.issueId).orElse(null) ?: return 0
        val projectId = issue.projectId ?: return 0
        val project = projects.inWorkspace(issue.workspaceId, projectId) ?: return 0
        val woken = rules.findByProjectIdAndTriggerAndEnabledTrueOrderByPositionAscIdAsc(projectId, event.kind)
            .filter { event.kind.matches(it, event) }
        var ran = 0
        for (rule in woken) {
            val id = requireNotNull(rule.id)
            val skip = when {
                id in event.chain -> "Its own run caused this change, so it does not fire again"
                event.chain.size >= tuning[Tunable.AUTOMATION_CHAIN_MOST] ->
                    "Automations have fired ${event.chain.size} times one after another, which is as many as is allowed"
                tooOften(rule, event) -> "It has fired for this issue ${tuning[Tunable.AUTOMATION_SAME_ISSUE_PER_MINUTE]} times in the last minute"
                else -> null
            }
            if (skip != null) {
                record(rule, event, issue.number, FiringOutcome.SKIPPED, skip, emptyList())
                continue
            }
            val held = try {
                matcher.holds(project, issue, rule.conditions, event.by, event.byKind)
            } catch (refused: RuntimeException) {
                record(rule, event, issue.number, FiringOutcome.FAILED, "The conditions could not be read: ${refused.message}", emptyList())
                continue
            }
            // A rule whose conditions did not hold is not a firing: it is the common case and the history is for what happened.
            if (!held) continue
            fireOne(rule, project, issue, event)
            ran++
        }
        return ran
    }

    private fun fireOne(rule: IssueAutomation, project: io.mszymanski.orknux.server.issue.IssueProject, issue: io.mszymanski.orknux.server.issue.Issue, event: AutomationEvent) {
        val chain = event.chain + requireNotNull(rule.id)
        val input = context.input(rule, project, issue, event)
        val actor = "automation:${rule.name}"
        val results = AutomationOrigin.within(chain) {
            actions.plan(rule, input, withCredentials = true).map { planned ->
                runCatching { actions.execute(planned, rule.workspaceId, actor) }
                    .getOrElse { ActionResult(planned.kind, false, "Failed: ${it.message ?: it::class.simpleName}") }
            }
        }
        val failed = results.filterNot { it.ok }
        val outcome = if (failed.isEmpty()) FiringOutcome.OK else FiringOutcome.FAILED
        val said = results.joinToString("; ") { it.detail }
        record(rule, event, issue.number, outcome, said, results)
        audit.recordAutomated(
            workspaceId = rule.workspaceId,
            category = WorkspaceAuditCategory.WORKSPACE,
            message = "Automation ${rule.name} fired for issue #${issue.number}: ${if (failed.isEmpty()) "done" else "failed"} - $said",
            actor = actor,
        )
    }

    private fun tooOften(rule: IssueAutomation, event: AutomationEvent): Boolean =
        firings.countByAutomationIdAndIssueIdAndOutcomeNotAndAtAfter(
            requireNotNull(rule.id), event.issueId, FiringOutcome.SKIPPED, OffsetDateTime.now().minusMinutes(1),
        ) >= tuning[Tunable.AUTOMATION_SAME_ISSUE_PER_MINUTE]

    private fun record(rule: IssueAutomation, event: AutomationEvent, number: Int, outcome: FiringOutcome, detail: String, results: List<ActionResult>) {
        runCatching {
            firings.save(
                IssueAutomationFiring(
                    automationId = requireNotNull(rule.id),
                    workspaceId = rule.workspaceId,
                    issueId = event.issueId,
                    issueNumber = number,
                    eventKind = event.kind,
                    eventFrom = event.from,
                    eventTo = event.to,
                    eventBy = event.by,
                    outcome = outcome,
                    detail = detail.take(DETAIL_MOST),
                    results = results.takeIf { it.isNotEmpty() }?.let { list ->
                        mapper.writeValueAsString(list.map { mapOf("kind" to it.kind.name, "ok" to it.ok, "detail" to it.detail, "executionId" to it.executionId, "httpStatus" to it.httpStatus) })
                    },
                    executionId = results.firstNotNullOfOrNull { it.executionId },
                    httpStatus = results.firstNotNullOfOrNull { it.httpStatus },
                ),
            )
        }.onFailure { log.warn("Could not record what automation {} did", rule.name, it) }
    }

    /**
     * A dry run: the rule against an issue and a made-up event of the rule's own
     * kind, or the one given. Which conditions held and what each action would
     * send; nothing is sent, started or recorded, and a connection's credential
     * is named and never valued.
     */
    fun test(rule: IssueAutomation, issueNumber: Int, event: AutomationEvent?): AutomationTest {
        val issue = issues.findByWorkspaceIdAndNumber(rule.workspaceId, issueNumber)
            ?: throw AutomationInvalidException("There is no issue #$issueNumber in this workspace")
        val project = projects.inWorkspace(rule.workspaceId, rule.projectId)
            ?: throw AutomationInvalidException("The project of this automation is gone")
        val made = event ?: sample(rule, issue)
        val matched = made.kind == rule.trigger && rule.trigger.matches(rule, made)
        val inProject = issue.projectId == rule.projectId
        val held = if (!matched || !inProject) null else matcher.holds(project, issue, rule.conditions, made.by, made.byKind)
        val why = when {
            !inProject -> "Issue #$issueNumber is not in project ${project.key}, so this automation never sees it"
            !matched -> "The event does not match the trigger"
            held == false -> "The conditions did not hold"
            else -> null
        }
        val planned = actions.plan(rule, context.input(rule, project, issue, made), withCredentials = false)
        return AutomationTest(rule, matched, held, why, planned)
    }

    /** An event of the rule's own kind that it would match: what the page shows as "Test on #28". */
    private fun sample(rule: IssueAutomation, issue: io.mszymanski.orknux.server.issue.Issue) = AutomationEvent(
        kind = rule.trigger,
        workspaceId = rule.workspaceId,
        issueId = requireNotNull(issue.id),
        from = if (rule.trigger == AutomationTrigger.STATUS_CHANGED) rule.triggerFrom ?: "OPEN" else null,
        to = if (rule.trigger == AutomationTrigger.STATUS_CHANGED) rule.triggerTo ?: issue.status else null,
        comment = if (rule.trigger == AutomationTrigger.COMMENT_ADDED) "A comment, as the test imagines it" else null,
        by = if (rule.trigger == AutomationTrigger.COMMENT_ADDED && rule.triggerBy == AutomationActor.AGENT) "an-agent" else "a-person",
        byKind = if (rule.trigger == AutomationTrigger.COMMENT_ADDED && rule.triggerBy == AutomationActor.AGENT) ActorKind.AGENT else ActorKind.PERSON,
    )

    private companion object {
        val log = LoggerFactory.getLogger(AutomationDispatcher::class.java)
        const val DETAIL_MOST = 4000
    }
}
