package io.mszymanski.orknux.server.automation

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjectNotFoundException
import io.mszymanski.orknux.server.issue.IssueProjectRepository
import io.mszymanski.orknux.server.issue.IssueQueryInvalidException
import io.mszymanski.orknux.server.plugin.PluginActions
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.plugin.PluginSettingOverride
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper

/**
 * Project -> Automation, over GraphQL.
 *
 * Whoever may see the workspace may read the rules and their history, and
 * whoever may change its projects - which is seeing the workspace, as for the
 * project's own page - may change them; a read-only token is refused every
 * mutation before it gets here. Every rule is [IssueAutomations]', which the
 * `orknux_*` tools go through as well, so the two doors cannot disagree.
 */
@Controller
class IssueAutomationAPI(
    private val service: IssueAutomations,
    private val dispatcher: AutomationDispatcher,
    private val projects: IssueProjectRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val views: AutomationViews,
) {

    @QueryMapping
    @Transactional(readOnly = true)
    fun issueAutomations(@Argument projectId: Long): List<AutomationView> {
        val project = visibleProject(projectId)
        return service.of(project).map(views::of)
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun issueAutomation(@Argument id: Long): AutomationView? {
        val rule = service.find(id)?.takeIf { access.canSee(it.workspaceId) } ?: return null
        return views.of(rule)
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun issueAutomationHistory(@Argument id: Long, @Argument most: Int?): List<FiringView> {
        val rule = visibleRule(id)
        return service.history(rule, most ?: 50).map(views::of)
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun testIssueAutomation(@Argument id: Long, @Argument issueNumber: Int): AutomationTestView {
        val rule = visibleRule(id)
        return views.of(dispatcher.test(rule, issueNumber, null))
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun readIssueAutomationConditions(@Argument projectId: Long, @Argument query: String): ConditionsView {
        val project = visibleProject(projectId)
        return views.conditions(project, query)
    }

    @QueryMapping
    fun writeIssueAutomationConditions(@Argument group: Map<String, Any?>): String {
        access.requireSignedIn()
        return AutomationConditions.query(views.groupFrom(group))
    }

    @QueryMapping
    fun issueAutomationVocabulary(): VocabularyView {
        access.requireSignedIn()
        return VocabularyView(
            triggers = AutomationTrigger.entries.map { it.name.lowercase() },
            fields = AutomationConditions.FIELDS,
            operators = AutomationConditions.OPERATORS,
            placeholders = AutomationContext.FIELDS,
        )
    }

    @MutationMapping
    @Transactional
    fun createIssueAutomation(@Argument projectId: Long, @Argument input: Map<String, Any?>): AutomationView {
        val project = visibleProject(projectId)
        val said = views.input(input)
        val made = service.create(
            project,
            said.name ?: "",
            said.enabled,
            said.trigger ?: TriggerInput(),
            said.conditions,
            said.actions ?: emptyList(),
            me(),
        ) { audit.record(project.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }
        return views.of(made)
    }

    @MutationMapping
    @Transactional
    fun updateIssueAutomation(@Argument id: Long, @Argument input: Map<String, Any?>): AutomationView {
        val rule = visibleRule(id)
        val project = projects.findByIdOrNull(rule.projectId) ?: throw IssueProjectNotFoundException(rule.projectId)
        val said = views.input(input)
        val saved = service.change(project, rule, said.name, said.trigger, said.conditions, said.actions) {
            audit.record(project.workspaceId, WorkspaceAuditCategory.WORKSPACE, it)
        }
        said.enabled?.let { service.setEnabled(project, saved, it) { line -> audit.record(project.workspaceId, WorkspaceAuditCategory.WORKSPACE, line) } }
        return views.of(saved)
    }

    @MutationMapping
    @Transactional
    fun setIssueAutomationEnabled(@Argument id: Long, @Argument enabled: Boolean): AutomationView {
        val rule = visibleRule(id)
        val project = projects.findByIdOrNull(rule.projectId) ?: throw IssueProjectNotFoundException(rule.projectId)
        return views.of(service.setEnabled(project, rule, enabled) { audit.record(project.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) })
    }

    @MutationMapping
    @Transactional
    fun deleteIssueAutomation(@Argument id: Long): Boolean {
        val rule = service.find(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        val project = projects.findByIdOrNull(rule.projectId) ?: return false
        service.remove(project, rule) { audit.record(project.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }
        return true
    }

    private fun visibleProject(id: Long): IssueProject =
        projects.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueProjectNotFoundException(id)

    private fun visibleRule(id: Long): IssueAutomation =
        service.find(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw AutomationNotFoundException(id)

    private fun me(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

/** The automation's refusals, in words the page can put in front of somebody. */
@Component
class AutomationExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val errorType = when (exception) {
            is AutomationInvalidException, is AutomationUnknownException -> ErrorType.BAD_REQUEST
            is AutomationNotFoundException -> ErrorType.NOT_FOUND
            else -> return null
        }
        return refused(exception, errorType, environment)
    }
}

data class AutomationView(
    val id: Long,
    val projectId: Long,
    val name: String,
    val enabled: Boolean,
    val trigger: TriggerView,
    val conditions: String,
    val conditionGroups: GroupView?,
    val actions: List<ActionView>,
    val lastFiring: FiringView?,
    val createdBy: String,
    val createdAt: String,
    val updatedAt: String,
)

data class TriggerView(val kind: String, val from: String?, val to: String?, val by: String)

data class ActionView(
    val kind: String,
    val workflowId: Long?,
    val workflowName: String?,
    val actionId: Long?,
    val actionName: String?,
    val pluginKey: String?,
    val pluginName: String?,
    val pluginAction: String?,
    val pluginActionLabel: String?,
    val pluginSettings: String?,
    val inputMapping: String?,
    val connectionId: Long?,
    val connectionName: String?,
    val method: String?,
    val url: String?,
    val path: String?,
    val headers: String?,
    val body: String?,
)

data class FiringView(
    val id: Long,
    val automationId: Long,
    val issueNumber: Int?,
    val event: String,
    val from: String?,
    val to: String?,
    val by: String?,
    val outcome: String,
    val detail: String?,
    val executionId: Long?,
    val httpStatus: Int?,
    val at: String,
)

data class GroupView(val mode: String, val rows: List<RowView>, val groups: List<GroupView>)

data class RowView(val field: String, val op: String, val values: List<String>)

data class ConditionsView(val groups: GroupView?, val note: String?)

data class PlannedView(
    val kind: String,
    val summary: String,
    val workflowName: String?,
    val actionName: String?,
    val pluginKey: String?,
    val pluginAction: String?,
    val pluginActionLabel: String?,
    val input: String?,
    val method: String?,
    val url: String?,
    val headers: String?,
    val connectionHeaders: List<String>,
    val body: String?,
    val problem: String?,
)

data class AutomationTestView(val triggerMatched: Boolean, val conditionsHeld: Boolean?, val skippedBecause: String?, val actions: List<PlannedView>)

data class VocabularyView(val triggers: List<String>, val fields: List<String>, val operators: List<String>, val placeholders: List<String>)

/** Rules as the page and the tools show them, and what they say as input. */
@Component
class AutomationViews(
    private val service: IssueAutomations,
    private val projects: IssueProjectRepository,
    private val assignments: WorkspaceWorkflowRepository,
    private val catalogue: io.mszymanski.orknux.server.action.WorkflowActionRepository,
    private val plugins: PluginRepository,
    private val pluginActions: PluginActions,
    private val connections: WorkspaceConnectionRepository,
    private val mapper: ObjectMapper,
) {

    fun of(rule: IssueAutomation) = AutomationView(
        id = requireNotNull(rule.id),
        projectId = rule.projectId,
        name = rule.name,
        enabled = rule.enabled,
        trigger = TriggerView(rule.trigger.name.lowercase(), rule.triggerFrom, rule.triggerTo, rule.triggerBy.name.lowercase()),
        conditions = rule.conditions,
        conditionGroups = runCatching { AutomationConditions.groups(rule.conditions) }.getOrNull()?.let(::of),
        actions = rule.actions.sortedBy { it.position }.map(::of),
        lastFiring = service.lastFiring(rule)?.let(::of),
        createdBy = rule.createdBy,
        createdAt = rule.createdAt.toString(),
        updatedAt = rule.updatedAt.toString(),
    )

    fun of(action: IssueAutomationAction): ActionView {
        val declared = if (action.pluginKey != null && action.pluginAction != null) {
            pluginActions.declared(action.pluginKey!!, action.pluginAction!!)
        } else {
            null
        }
        val pluginName = declared?.pluginName ?: action.pluginKey?.let { key ->
            if (key == PluginActions.BUILT_IN_KEY) "Orknux" else plugins.findByKey(key)?.name
        }
        return ActionView(
            kind = action.kind.name.lowercase(),
            workflowId = action.workflowId,
            workflowName = action.workflowId?.let { id -> assignments.findAll().firstOrNull { it.workflow.id == id }?.workflow?.name },
            actionId = action.actionId,
            actionName = action.actionId?.let { catalogue.findByIdOrNull(it)?.name },
            pluginKey = action.pluginKey,
            pluginName = pluginName,
            pluginAction = action.pluginAction,
            pluginActionLabel = declared?.label,
            pluginSettings = action.pluginSettings,
            inputMapping = action.inputMapping,
            connectionId = action.connectionId,
            connectionName = action.connectionId?.let { connections.findByIdOrNull(it)?.name },
            method = action.method,
            url = action.url,
            path = action.path,
            headers = action.headers,
            body = action.body,
        )
    }

    fun of(firing: IssueAutomationFiring) = FiringView(
        id = requireNotNull(firing.id),
        automationId = firing.automationId,
        issueNumber = firing.issueNumber,
        event = firing.eventKind.name.lowercase(),
        from = firing.eventFrom,
        to = firing.eventTo,
        by = firing.eventBy,
        outcome = firing.outcome.name.lowercase(),
        detail = firing.detail,
        executionId = firing.executionId,
        httpStatus = firing.httpStatus,
        at = firing.at.toString(),
    )

    fun of(group: ConditionGroup): GroupView =
        GroupView(group.mode.name.lowercase(), group.rows.map { RowView(it.field, it.op, it.values) }, group.groups.map(::of))

    fun of(test: AutomationTest) = AutomationTestView(
        triggerMatched = test.triggerMatched,
        conditionsHeld = test.conditionsHeld,
        skippedBecause = test.skippedBecause,
        actions = test.actions.map {
            PlannedView(
                kind = it.kind.name.lowercase(),
                summary = it.summary,
                workflowName = it.workflowName,
                actionName = it.actionName,
                pluginKey = it.pluginKey,
                pluginAction = it.pluginAction,
                pluginActionLabel = it.pluginActionLabel,
                input = it.input,
                method = it.method,
                url = it.url,
                headers = it.headers.takeIf { h -> h.isNotEmpty() }?.let { h -> mapper.writeValueAsString(h) },
                connectionHeaders = it.connectionHeaders,
                body = it.body,
                problem = it.problem,
            )
        },
    )

    /** The query read for the builder: its groups, or a note on why there are none. */
    fun conditions(project: IssueProject, query: String): ConditionsView {
        return try {
            val groups = AutomationConditions.groups(query)
            if (groups == null) {
                ConditionsView(null, "These conditions use more than the builder shows (NOT, a sort, or a clause it has no row for), so they stay as text.")
            } else {
                ConditionsView(of(groups), null)
            }
        } catch (invalid: IssueQueryInvalidException) {
            ConditionsView(null, invalid.message)
        }
    }

    fun groupFrom(raw: Map<String, Any?>): ConditionGroup {
        val mode = when ((raw["mode"] as? String)?.trim()?.lowercase()) {
            "all", "and" -> ConditionGroup.Mode.ALL
            "any", "or" -> ConditionGroup.Mode.ANY
            else -> throw AutomationInvalidException("A group matches all or any of its rows, not ${raw["mode"]}")
        }
        @Suppress("UNCHECKED_CAST")
        val rows = (raw["rows"] as? List<Map<String, Any?>>).orEmpty().map {
            ConditionRow(
                field = (it["field"] as? String).orEmpty(),
                op = (it["op"] as? String).orEmpty(),
                values = (it["values"] as? List<*>).orEmpty().map { v -> v.toString() },
            )
        }
        @Suppress("UNCHECKED_CAST")
        val groups = (raw["groups"] as? List<Map<String, Any?>>).orEmpty().map(::groupFrom)
        return ConditionGroup(mode, rows, groups)
    }

    /** What the page's input says; a JSON string argument is read as the object it holds. */
    fun input(raw: Map<String, Any?>): AutomationInput {
        @Suppress("UNCHECKED_CAST")
        val trigger = (raw["trigger"] as? Map<String, Any?>)?.let {
            TriggerInput(it["kind"] as? String, it["from"] as? String, it["to"] as? String, it["by"] as? String)
        }
        @Suppress("UNCHECKED_CAST")
        val actions = (raw["actions"] as? List<Map<String, Any?>>)?.map {
            ActionInput(
                kind = (it["kind"] as? String).orEmpty(),
                workflow = it["workflow"] as? String,
                action = it["action"] as? String,
                pluginKey = it["pluginKey"] as? String,
                pluginAction = it["pluginAction"] as? String,
                pluginSettings = (it["pluginSettings"] as? String)?.takeIf { s -> s.isNotBlank() }?.let { s -> pluginSettingsMap(s) },
                inputMapping = (it["inputMapping"] as? String)?.takeIf { s -> s.isNotBlank() }?.let { s -> stringMap(s, "inputMapping") },
                connection = it["connection"] as? String,
                method = it["method"] as? String,
                path = it["path"] as? String,
                url = it["url"] as? String,
                headers = (it["headers"] as? String)?.takeIf { s -> s.isNotBlank() }?.let { s -> stringMap(s, "headers") },
                body = it["body"] as? String,
            )
        }
        return AutomationInput(raw["name"] as? String, raw["enabled"] as? Boolean, trigger, raw["conditions"] as? String, actions)
    }

    private fun stringMap(json: String, what: String): Map<String, String> {
        val node = runCatching { mapper.readTree(json) }.getOrNull()?.takeIf { it.isObject }
            ?: throw AutomationInvalidException("$what is a JSON object of names to text")
        return node.properties().associate { (name, value) -> name to value.asString() }
    }

    fun pluginSettingsMap(json: String): Map<String, PluginSettingOverride> {
        val node = runCatching { mapper.readTree(json) }.getOrNull()?.takeIf { it.isObject }
            ?: throw AutomationInvalidException("pluginSettings is a JSON object of setting names to workspace object references ({connectionId} or {variableId})")
        val out = linkedMapOf<String, PluginSettingOverride>()
        node.properties().forEach { (name, value) ->
            if (!value.isObject) {
                throw AutomationInvalidException("pluginSettings.$name must be an object with connectionId or variableId")
            }
            val connectionId = parseId(value.get("connectionId"), "pluginSettings.$name.connectionId")
            val variableId = parseId(value.get("variableId"), "pluginSettings.$name.variableId")
            out[name] = PluginSettingOverride(connectionId = connectionId, variableId = variableId)
        }
        return out
    }

    private fun parseId(node: tools.jackson.databind.JsonNode?, field: String): Long? {
        if (node == null || node.isNull || node.isMissingNode) return null
        val text = node.asString().trim()
        if (text.isEmpty()) return null
        return text.toLongOrNull() ?: throw AutomationInvalidException("$field must be a numeric id")
    }
}

data class AutomationInput(
    val name: String?,
    val enabled: Boolean?,
    val trigger: TriggerInput?,
    val conditions: String?,
    val actions: List<ActionInput>?,
)
