package io.mszymanski.orknux.server.automation

import jakarta.persistence.CascadeType
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OneToMany
import jakarta.persistence.OrderBy
import jakarta.persistence.Table
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/**
 * What a rule waits for. One registry for every trigger: a later one - a label
 * added, the assignee changed, a field changed - is another entry here and a
 * line in [matches], and nothing else in the rule's shape moves.
 */
enum class AutomationTrigger {
    /** An issue was filed in the project. */
    ISSUE_CREATED,

    /** An issue's status changed, from any or a given status to any or a given one. */
    STATUS_CHANGED,

    /** Somebody commented: a person, an agent, or anybody. */
    COMMENT_ADDED,
    ;

    /** Whether a rule with this trigger wants [event], on the trigger's own terms; conditions are asked after. */
    fun matches(rule: IssueAutomation, event: AutomationEvent): Boolean {
        if (event.kind != this) return false
        return when (this) {
            ISSUE_CREATED -> true
            STATUS_CHANGED ->
                (rule.triggerFrom == null || rule.triggerFrom == event.from) &&
                    (rule.triggerTo == null || rule.triggerTo == event.to)
            COMMENT_ADDED -> rule.triggerBy.admits(event.byKind)
        }
    }

    /** The words the rule list says: "when someone comments". */
    companion object {
        fun parse(word: String): AutomationTrigger? {
            val wanted = word.trim().uppercase().replace(' ', '_').replace('-', '_')
            return entries.firstOrNull { it.name == wanted }
                ?: when (wanted) {
                    "CREATED", "ISSUE_CREATED", "CREATE" -> ISSUE_CREATED
                    "STATUS", "STATUS_CHANGE", "STATUS_CHANGED" -> STATUS_CHANGED
                    "COMMENT", "COMMENTED", "COMMENT_ADDED" -> COMMENT_ADDED
                    else -> null
                }
        }
    }
}

/** Whose comment a COMMENT_ADDED rule wants. */
enum class AutomationActor {
    ANY,
    PERSON,
    AGENT,
    ;

    fun admits(kind: ActorKind): Boolean = when (this) {
        ANY -> true
        PERSON -> kind == ActorKind.PERSON
        AGENT -> kind == ActorKind.AGENT
    }
}

/** Who did it: a person, an agent, or the system itself (an automation, the product's own name). */
enum class ActorKind { PERSON, AGENT, SYSTEM }

enum class AutomationActionKind {
    RUN_WORKFLOW,

    /** Runs one of the workspace's own actions, by itself, with the rule filling in what it takes. */
    RUN_ACTION,

    /** Runs a plugin's declared action directly, with optional workspace-object setting overrides (#93). */
    PLUGIN_ACTION,
    SEND_HTTP,
    ;

    companion object {
        fun parse(word: String): AutomationActionKind? {
            val wanted = word.trim().uppercase().replace(' ', '_').replace('-', '_')
            return entries.firstOrNull { it.name == wanted }
                ?: when (wanted) {
                    "WORKFLOW", "RUN", "RUNWORKFLOW" -> RUN_WORKFLOW
                    "PLUGIN", "RUN_PLUGIN_ACTION", "PLUGINACTION" -> PLUGIN_ACTION
                    "HTTP", "REQUEST", "SEND_REQUEST", "SENDHTTP" -> SEND_HTTP
                    else -> null
                }
        }
    }
}

/**
 * One rule of a project's Automation: when this happens to one of its issues
 * (and it matches), do that.
 *
 * One trigger, optional conditions and one or more actions in order. The
 * conditions are stored once, as a query in the board's own language
 * ([AutomationConditions]); the builder on the page reads and writes it through
 * the same parser.
 */
@Entity
@Table(name = "issue_automation")
class IssueAutomation(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(name = "project_id", nullable = false)
    val projectId: Long,

    @Column(nullable = false, length = 120)
    var name: String,

    @Column(nullable = false)
    var enabled: Boolean = true,

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_kind", nullable = false, length = 24)
    var trigger: AutomationTrigger,

    /** STATUS_CHANGED: the status key it moved from; null is any. */
    @Column(name = "trigger_from", length = 32)
    var triggerFrom: String? = null,

    /** STATUS_CHANGED: the status key it moved to; null is any. */
    @Column(name = "trigger_to", length = 32)
    var triggerTo: String? = null,

    /** COMMENT_ADDED: whose comment. */
    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_by", nullable = false, length = 16)
    var triggerBy: AutomationActor = AutomationActor.ANY,

    /** The conditions, as a query in the board's language. Empty is always. */
    @Column(nullable = false, columnDefinition = "text")
    var conditions: String = "",

    @Column(nullable = false)
    var position: Int = 0,

    @OneToMany(cascade = [CascadeType.ALL], orphanRemoval = true, fetch = FetchType.EAGER)
    @JoinColumn(name = "automation_id", nullable = false)
    @OrderBy("position asc, id asc")
    var actions: MutableList<IssueAutomationAction> = mutableListOf(),

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
)

/**
 * One thing a rule does. A workflow and a connection are bare ids, as everywhere
 * across a module boundary: a rule whose workflow has gone says so when it fires.
 */
@Entity
@Table(name = "issue_automation_action")
class IssueAutomationAction(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    var position: Int = 0,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var kind: AutomationActionKind,

    /** RUN_WORKFLOW: the workflow to run. */
    @Column(name = "workflow_id")
    var workflowId: Long? = null,

    /** RUN_ACTION: the workspace action to run. No key, as [workflowId] has none: gone, the firing says so. */
    @Column(name = "action_id")
    var actionId: Long? = null,

    /** PLUGIN_ACTION: the plugin key (e.g. "slack", "orknux") declaring the action. */
    @Column(name = "plugin_key", length = 120)
    var pluginKey: String? = null,

    /** PLUGIN_ACTION: the declared action name on [pluginKey]. */
    @Column(name = "plugin_action", length = 120)
    var pluginAction: String? = null,

    /**
     * PLUGIN_ACTION: optional JSON object overriding plugin parameters with workspace object references
     * (`{"paramName": {"connectionId": 1}}` or `{"paramName": {"variableId": 2}}`), never raw credentials.
     */
    @Column(name = "plugin_settings", columnDefinition = "text")
    var pluginSettings: String? = null,

    /**
     * RUN_WORKFLOW: extra input, a JSON object whose string values are templates
     * (`{"summary": "{{issue.title}}"}`), put beside `issue` and `event`.
     * RUN_ACTION: what each of the action's parameters is given, in the same shape.
     */
    @Column(name = "input_mapping", columnDefinition = "text")
    var inputMapping: String? = null,

    /** SEND_HTTP: the workspace connection whose address and credential are used - never typed into the rule. */
    @Column(name = "connection_id")
    var connectionId: Long? = null,

    @Column(length = 8)
    var method: String? = null,

    /** SEND_HTTP without a connection: the whole address, a template. */
    @Column(columnDefinition = "text")
    var url: String? = null,

    /** SEND_HTTP with a connection: the path under its address, a template. */
    @Column(columnDefinition = "text")
    var path: String? = null,

    /** SEND_HTTP: headers, a JSON object of name to template. Never a credential. */
    @Column(columnDefinition = "text")
    var headers: String? = null,

    /** SEND_HTTP: the body, a template with `{{issue.title}}`-style placeholders. */
    @Column(columnDefinition = "text")
    var body: String? = null,
)

enum class FiringOutcome {
    /** Every action did what it was asked. */
    OK,

    /** At least one action failed; the others were still done. */
    FAILED,

    /** It matched and was not run: its own run's echo, a chain too long, or firing too often for one issue. */
    SKIPPED,
}

/** Each time a rule fired: for which issue, on what event, and what came of it. */
@Entity
@Table(name = "issue_automation_firing")
class IssueAutomationFiring(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "automation_id", nullable = false)
    val automationId: Long,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(name = "issue_id")
    val issueId: Long?,

    @Column(name = "issue_number")
    val issueNumber: Int?,

    @Enumerated(EnumType.STRING)
    @Column(name = "event_kind", nullable = false, length = 24)
    val eventKind: AutomationTrigger,

    @Column(name = "event_from", length = 32)
    val eventFrom: String? = null,

    @Column(name = "event_to", length = 32)
    val eventTo: String? = null,

    @Column(name = "event_by", length = 120)
    val eventBy: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val outcome: FiringOutcome,

    @Column(columnDefinition = "text")
    val detail: String? = null,

    /** One JSON object per action: what it did, the run it started, the HTTP status it got. */
    @Column(columnDefinition = "text")
    val results: String? = null,

    @Column(name = "execution_id")
    val executionId: Long? = null,

    @Column(name = "http_status")
    val httpStatus: Int? = null,

    @Column(nullable = false)
    val at: OffsetDateTime = OffsetDateTime.now(),
)

interface IssueAutomationRepository : JpaRepository<IssueAutomation, Long> {

    fun findByProjectIdOrderByPositionAscIdAsc(projectId: Long): List<IssueAutomation>

    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<IssueAutomation>

    fun findByProjectIdAndName(projectId: Long, name: String): IssueAutomation?

    /** What an event of this kind wakes: the project's enabled rules, in the order they were drawn. */
    fun findByProjectIdAndTriggerAndEnabledTrueOrderByPositionAscIdAsc(
        projectId: Long,
        trigger: AutomationTrigger,
    ): List<IssueAutomation>

    fun countByProjectId(projectId: Long): Long
}

interface IssueAutomationFiringRepository : JpaRepository<IssueAutomationFiring, Long> {

    fun findByAutomationIdOrderByAtDescIdDesc(automationId: Long, pageable: Pageable): List<IssueAutomationFiring>

    fun findFirstByAutomationIdOrderByAtDescIdDesc(automationId: Long): IssueAutomationFiring?

    fun countByAutomationId(automationId: Long): Long

    /** What the per-minute cap asks: how often this rule really fired for this issue lately. */
    fun countByAutomationIdAndIssueIdAndOutcomeNotAndAtAfter(
        automationId: Long,
        issueId: Long,
        outcome: FiringOutcome,
        after: OffsetDateTime,
    ): Long
}
