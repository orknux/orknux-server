package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.action.ActionNodeRunner
import io.mszymanski.orknux.server.action.ActionSubtype
import io.mszymanski.orknux.server.action.ActionType
import io.mszymanski.orknux.server.action.FunctionCaller
import io.mszymanski.orknux.server.action.WorkflowAction
import io.mszymanski.orknux.server.action.WorkflowActionRepository
import io.mszymanski.orknux.server.chat.ConnectionRequests
import io.mszymanski.orknux.server.embedded.HttpCapability
import io.mszymanski.orknux.server.memory.MemoryImportAction
import io.mszymanski.orknux.server.plugin.PluginActions
import io.mszymanski.orknux.server.plugin.PluginParameters
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.plugin.PluginSettingOverride
import io.mszymanski.orknux.server.trigger.TriggerRunner
import io.mszymanski.orknux.server.workflow.Placeholders
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import io.mszymanski.orknux.workflow.execution.ExecutionStep
import io.mszymanski.orknux.workflow.execution.NodeKind
import io.mszymanski.orknux.workflow.execution.StepStatus
import io.mszymanski.orknux.workflow.script.ScriptResult
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.time.OffsetDateTime

/**
 * One action, worked out against one event but not yet done: what a dry run
 * shows and what a firing then does. [headers] holds the rule's own headers and,
 * once [withCredentials], the connection's; shown, the connection's are named and
 * never valued.
 */
data class PlannedAction(
    val kind: AutomationActionKind,
    val summary: String,
    val workflowId: Long? = null,
    val workflowName: String? = null,
    val actionId: Long? = null,
    val actionName: String? = null,
    val pluginKey: String? = null,
    val pluginAction: String? = null,
    val pluginActionLabel: String? = null,
    /** Resolved workspace-object overrides passed into the plugin sandbox; never exposed in dry-run views. */
    val pluginOverrides: Map<String, String> = emptyMap(),
    /** The workflow's input, or what the action's parameters are given. */
    val input: String? = null,
    val method: String? = null,
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Headers a connection adds, by name only: their values are the connection's and are not shown. */
    val connectionHeaders: List<String> = emptyList(),
    val body: String? = null,
    /** Why this action cannot be done, where it cannot. */
    val problem: String? = null,
)

/** What one action came to when it was done. */
data class ActionResult(
    val kind: AutomationActionKind,
    val ok: Boolean,
    val detail: String,
    val executionId: Long? = null,
    val httpStatus: Int? = null,
)

/**
 * Doing a rule's actions: running a workflow, running a workspace action, and sending an HTTP request.
 *
 * None is a second way of doing what exists. An action is run by [ActionNodeRunner], as a workflow's node runs it,
 * on a step made for the occasion. A workflow is started by
 * [TriggerRunner.startFor] - the road every trigger starts runs by, with its
 * switch, its published-only rule and its audit line. A request goes out through
 * [HttpCapability], so the installation's proxy rules, its host list and the
 * address guard apply as they do to every other outbound call, and a connection's
 * credential is read where it is read for everything else - [ConnectionCredentials]
 * - and added here, on the server, never held by the rule.
 */
@Service
class AutomationActions(
    private val triggers: TriggerRunner,
    private val http: HttpCapability,
    private val connections: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    private val requests: ConnectionRequests,
    private val assignments: WorkspaceWorkflowRepository,
    private val context: AutomationContext,
    private val mapper: ObjectMapper,
    private val catalogue: WorkflowActionRepository,
    private val plugins: PluginRepository,
    private val pluginActions: PluginActions,
    private val pluginParameters: PluginParameters,
    private val memoryImport: MemoryImportAction,
    /** Lazily: what an action may call reaches the tools, and the tools reach the automations. */
    @param:Lazy private val runner: ActionNodeRunner,
    @param:Lazy private val caller: FunctionCaller,
) {

    /** Every action of [rule] worked out for [input]; nothing is sent or started. */
    fun plan(rule: IssueAutomation, input: ObjectNode, withCredentials: Boolean): List<PlannedAction> {
        val values = context.values(input)
        return rule.actions.sortedBy { it.position }.map { plan(rule, it, input, values, withCredentials) }
    }

    private fun plan(rule: IssueAutomation, action: IssueAutomationAction, input: ObjectNode, values: Map<String, String>, withCredentials: Boolean): PlannedAction =
        when (action.kind) {
            AutomationActionKind.RUN_WORKFLOW -> planWorkflow(rule, action, input, values)
            AutomationActionKind.RUN_ACTION -> planAction(rule, action, values)
            AutomationActionKind.PLUGIN_ACTION -> planPluginAction(rule, action, values, withCredentials)
            AutomationActionKind.SEND_HTTP -> planHttp(rule, action, values, withCredentials)
        }

    private fun planWorkflow(rule: IssueAutomation, action: IssueAutomationAction, input: ObjectNode, values: Map<String, String>): PlannedAction {
        val id = action.workflowId
        val held = id?.let { assignments.findByWorkspaceIdAndWorkflowId(rule.workspaceId, it) }
        val handed = input.deepCopy()
        action.inputMapping?.let { raw ->
            runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { it.isObject }?.properties()?.forEach { (name, value) ->
                handed.put(name, fill(value.asString(), values, json = false))
            }
        }
        val name = held?.workflow?.name
        return PlannedAction(
            kind = action.kind,
            summary = "Run workflow ${name ?: "#$id"}",
            workflowId = id,
            workflowName = name,
            input = mapper.writeValueAsString(handed),
            problem = if (held == null) "Workflow #$id is not in this workspace any more" else null,
        )
    }

    /**
     * The action by its id, only where it is still this workspace's: the runner reads one by id alone, and a rule
     * must never reach another workspace's.
     */
    private fun planAction(rule: IssueAutomation, action: IssueAutomationAction, values: Map<String, String>): PlannedAction {
        val held = action.actionId?.let { catalogue.findByIdOrNull(it) }?.takeIf { it.workspaceId == rule.workspaceId }
        val given = linkedMapOf<String, String>()
        action.inputMapping?.let { raw ->
            runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { it.isObject }?.properties()?.forEach { (name, value) ->
                given[name] = fill(value.asString(), values, json = false)
            }
        }
        return PlannedAction(
            kind = action.kind,
            summary = "Run action ${held?.name ?: "#${action.actionId}"}",
            actionId = held?.id,
            actionName = held?.name,
            input = mapper.writeValueAsString(given),
            problem = if (held == null) "Action #${action.actionId} is not in this workspace any more" else whyNot(held),
        )
    }

    /**
     * Runs the action as a workflow's node would, on a step that belongs to no run. What the rule gives its
     * parameters is already filled in and is the step's input, and each parameter refers to its value there: written
     * into the step instead, an issue's title holding `{{` would be read as a placeholder a second time.
     */
    private fun runAction(planned: PlannedAction): ActionResult {
        val name = requireNotNull(planned.actionName)
        val given = mapper.readTree(requireNotNull(planned.input)).properties()
            .associate { (key, _) -> key to mapOf("expression" to key, "reference" to true) }
        val step = ExecutionStep(
            executionId = ActionNodeRunner.NO_RUN,
            nodeKey = "automation",
            kind = NodeKind.ACTION,
            name = name,
            x = 0.0,
            y = 0.0,
            order = 0,
            actionId = planned.actionId,
            mappings = mapper.writeValueAsString(given),
        )
        val result = runner.run(step, planned.input, planned.input)
        return when (result.status) {
            StepStatus.COMPLETED -> ActionResult(planned.kind, true, "Ran $name")
            else -> ActionResult(planned.kind, false, "$name did not run: ${result.output ?: result.status.name.lowercase()}")
        }
    }

    private fun planPluginAction(
        rule: IssueAutomation,
        action: IssueAutomationAction,
        values: Map<String, String>,
        withCredentials: Boolean,
    ): PlannedAction {
        val key = action.pluginKey?.takeIf { it.isNotBlank() }
        val name = action.pluginAction?.takeIf { it.isNotBlank() }
        if (key == null || name == null) {
            return PlannedAction(action.kind, "Run plugin action", problem = "Plugin action is not configured")
        }
        val plugin = if (key == PluginActions.BUILT_IN_KEY) {
            null
        } else {
            plugins.findByKey(key)
                ?: return PlannedAction(
                    action.kind,
                    "Run $key/$name",
                    pluginKey = key,
                    pluginAction = name,
                    problem = "Plugin \"$key\" is not installed",
                )
        }
        if (plugin != null && !plugin.enabled) {
            return PlannedAction(
                action.kind,
                "Run ${plugin.name}: $name",
                pluginKey = key,
                pluginAction = name,
                problem = "Plugin ${plugin.name} is switched off",
            )
        }
        val declared = if (plugin == null) pluginActions.declared(PluginActions.BUILT_IN_KEY, name) else pluginActions.declared(plugin, name)
        if (declared == null) {
            return PlannedAction(
                action.kind,
                "Run ${plugin?.name ?: key}: $name",
                pluginKey = key,
                pluginAction = name,
                problem = "Plugin \"${plugin?.name ?: key}\" no longer declares action \"$name\"",
            )
        }

        val rawMap = linkedMapOf<String, String>()
        action.inputMapping?.let { raw ->
            runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { it.isObject }?.properties()?.forEach { (param, value) ->
                rawMap[param] = value.asString()
            }
        }
        val handed = mapper.createObjectNode()
        var problem: String? = null
        for (parameter in declared.parameters) {
            val rawValue = rawMap[parameter.name]
            if (rawValue.isNullOrBlank()) {
                if (parameter.required && problem == null) {
                    problem = "${declared.label} requires \"${parameter.name}\""
                }
                continue
            }
            val type = parameter.type.uppercase()
            val isJson = type == "ARRAY" || type == "MAP" || type == "OBJECT"
            val filled = fill(rawValue, values, json = isJson && looksJson(rawValue))
            when (type) {
                "NUMBER" -> {
                    val number = filled.trim().toBigDecimalOrNull()
                    if (number == null) {
                        if (problem == null) problem = "${declared.label}: \"${parameter.name}\" must be a number"
                    } else {
                        handed.put(parameter.name, number)
                    }
                }
                "BOOLEAN" -> when (filled.trim().lowercase()) {
                    "true" -> handed.put(parameter.name, true)
                    "false" -> handed.put(parameter.name, false)
                    else -> if (problem == null) problem = "${declared.label}: \"${parameter.name}\" must be true or false"
                }
                "ARRAY" -> {
                    val parsed = runCatching { mapper.readTree(filled) }.getOrNull()?.takeIf { it.isArray }
                    if (parsed == null) {
                        if (problem == null) problem = "${declared.label}: \"${parameter.name}\" must be a JSON array"
                    } else {
                        handed.set(parameter.name, parsed)
                    }
                }
                "MAP", "OBJECT" -> {
                    val parsed = runCatching { mapper.readTree(filled) }.getOrNull()?.takeIf { it.isObject }
                    if (parsed == null) {
                        if (problem == null) problem = "${declared.label}: \"${parameter.name}\" must be a JSON object"
                    } else {
                        handed.set(parameter.name, parsed)
                    }
                }
                else -> handed.put(parameter.name, filled)
            }
        }

        val overrides = parsePluginSettings(action.pluginSettings)
        var resolvedOverrides: Map<String, String> = emptyMap()
        if (plugin != null) {
            if (overrides.isNotEmpty()) {
                val resolved = pluginParameters.resolveOverrides(plugin, rule.workspaceId, overrides, withCredentials)
                if (resolved.problem != null && problem == null) {
                    problem = resolved.problem
                } else {
                    resolvedOverrides = resolved.values
                }
            }
            if (problem == null) {
                val missing = pluginParameters.missingFor(plugin, rule.workspaceId, resolvedOverrides.keys)
                if (missing.isNotEmpty()) {
                    problem = "${plugin.name} is missing required workspace settings: ${missing.joinToString(", ")}"
                }
            }
        }

        return PlannedAction(
            kind = action.kind,
            summary = "Run ${declared.pluginName}: ${declared.label}",
            pluginKey = key,
            pluginAction = name,
            pluginActionLabel = declared.label,
            pluginOverrides = if (withCredentials) resolvedOverrides else emptyMap(),
            input = mapper.writeValueAsString(handed),
            problem = problem,
        )
    }

    private fun runPluginAction(planned: PlannedAction, workspaceId: Long): ActionResult {
        val key = requireNotNull(planned.pluginKey)
        val name = requireNotNull(planned.pluginAction)
        val label = planned.pluginActionLabel ?: name
        val inputJson = requireNotNull(planned.input)
        if (key == PluginActions.BUILT_IN_KEY) {
            val handed = mapper.readTree(inputJson) as ObjectNode
            return when (name) {
                MemoryImportAction.NAME -> try {
                    memoryImport.run(workspaceId, handed)
                    ActionResult(planned.kind, true, "Ran $label")
                } catch (refused: MemoryImportAction.Refused) {
                    ActionResult(planned.kind, false, "$label: ${refused.why}")
                }
                else -> ActionResult(planned.kind, false, "Built-in action \"$name\" is not available")
            }
        }
        val plugin = plugins.findByKey(key)
            ?: return ActionResult(planned.kind, false, "Plugin \"$key\" is not installed")
        val contextJson = mapper.writeValueAsString(
            mapOf(
                "now" to OffsetDateTime.now().toString(),
                "timestamp" to System.currentTimeMillis(),
                "workspaceId" to workspaceId,
                "action" to label,
            ),
        )
        return when (
            caller.callPluginAction(
                plugin,
                name,
                inputJson,
                contextJson,
                workspaceId,
                insteadOfSettings = planned.pluginOverrides,
            )
        ) {
            is ScriptResult.Returned -> ActionResult(planned.kind, true, "Ran ${plugin.name}: $label")
            // Never persist raw guest exception text into firing history or audit: a plugin could echo resolved secrets.
            is ScriptResult.Failed -> ActionResult(planned.kind, false, "${plugin.name}: $label failed")
        }
    }

    private fun parsePluginSettings(raw: String?): Map<String, PluginSettingOverride> {
        if (raw.isNullOrBlank()) return emptyMap()
        val node = runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { it.isObject } ?: return emptyMap()
        val out = linkedMapOf<String, PluginSettingOverride>()
        node.properties().forEach { (param, value) ->
            if (value.isObject) {
                val connectionId = value.path("connectionId").takeIf { !it.isMissingNode && !it.isNull }?.asString()?.toLongOrNull()
                    ?: value.path("connectionId").takeIf { it.isNumber }?.asLong()
                val variableId = value.path("variableId").takeIf { !it.isMissingNode && !it.isNull }?.asString()?.toLongOrNull()
                    ?: value.path("variableId").takeIf { it.isNumber }?.asLong()
                out[param] = PluginSettingOverride(connectionId = connectionId, variableId = variableId)
            }
        }
        return out
    }

    private fun planHttp(rule: IssueAutomation, action: IssueAutomationAction, values: Map<String, String>, withCredentials: Boolean): PlannedAction {
        val method = action.method ?: "POST"
        val body = action.body?.let { fill(it, values, json = looksJson(it)) }
        val own = linkedMapOf<String, String>()
        action.headers?.let { raw ->
            runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { it.isObject }?.properties()?.forEach { (name, value) ->
                own[name] = fill(value.asString(), values, json = false)
            }
        }
        if (body != null && looksJson(body) && own.keys.none { it.equals("content-type", true) }) own["content-type"] = "application/json"
        val connection = action.connectionId?.let { connections.findByIdOrNull(it) }
        if (action.connectionId != null && (connection == null || connection.workspaceId != rule.workspaceId)) {
            return PlannedAction(action.kind, "$method (connection #${action.connectionId})", method = method, problem = "Connection #${action.connectionId} is not in this workspace any more")
        }
        if (connection == null) {
            val url = fill(action.url.orEmpty(), values, json = false)
            return PlannedAction(action.kind, "$method $url", method = method, url = url, headers = own, body = body)
        }
        val target = credentials.target(connection)
        val base = runCatching { URI.create(target.url.trim()) }.getOrNull()?.takeIf { it.scheme?.lowercase() in setOf("http", "https") && it.host != null }
            ?: return PlannedAction(action.kind, "$method via ${connection.name}", method = method, problem = "Connection ${connection.name} is not reached over HTTP")
        val path = fill(action.path.orEmpty(), values, json = false)
        val url = requests.joined(base, path)
            ?: return PlannedAction(action.kind, "$method via ${connection.name}", method = method, problem = "\"$path\" is not a path under ${connection.name}'s address")
        val fromConnection = target.requestHeaders()
        val headers = linkedMapOf<String, String>()
        headers.putAll(own)
        if (withCredentials) {
            // The connection's headers last, so the credential is the connection's and never the rule's.
            fromConnection.forEach { (name, value) ->
                headers.keys.filter { it.equals(name, true) }.forEach { headers.remove(it) }
                headers[name] = value
            }
        }
        return PlannedAction(
            kind = action.kind,
            summary = "$method $url (via ${connection.name})",
            method = method,
            url = url,
            headers = headers,
            connectionHeaders = if (withCredentials) emptyList() else fromConnection.map { it.first },
            body = body,
        )
    }

    /** Does one planned action; a problem or a refusal is a result, not an exception. */
    fun execute(planned: PlannedAction, workspaceId: Long, actor: String): ActionResult {
        planned.problem?.let { return ActionResult(planned.kind, false, it) }
        return when (planned.kind) {
            AutomationActionKind.RUN_WORKFLOW -> try {
                val started = triggers.startFor(workspaceId, requireNotNull(planned.workflowId), requireNotNull(planned.input), actor)
                ActionResult(planned.kind, true, "Started ${started.workflowName} (run #${started.executionId}, ${started.status.lowercase()})", executionId = started.executionId)
            } catch (refused: TriggerRunner.NotStartedException) {
                ActionResult(planned.kind, false, refused.message.orEmpty())
            } catch (failure: Exception) {
                ActionResult(planned.kind, false, "Could not start the workflow: ${failure.message ?: failure::class.simpleName}")
            }
            AutomationActionKind.RUN_ACTION -> try {
                runAction(planned)
            } catch (failure: Exception) {
                ActionResult(planned.kind, false, "${planned.actionName}: ${failure.message ?: failure::class.simpleName}")
            }
            AutomationActionKind.PLUGIN_ACTION -> try {
                runPluginAction(planned, workspaceId)
            } catch (_: Exception) {
                ActionResult(planned.kind, false, "${planned.pluginActionLabel ?: planned.pluginAction} failed")
            }
            AutomationActionKind.SEND_HTTP -> try {
                val answer = mapper.readTree(http.request(requireNotNull(planned.url), requireNotNull(planned.method), planned.body, planned.headers))
                val error = answer.path("error").takeIf { it.isTextual }?.stringValue()
                val status = answer.path("status").takeIf { it.isNumber }?.asInt()
                when {
                    error != null -> ActionResult(planned.kind, false, "${planned.method} ${planned.url}: $error")
                    status == null -> ActionResult(planned.kind, false, "${planned.method} ${planned.url}: no answer")
                    status >= 400 -> ActionResult(planned.kind, false, "${planned.method} ${planned.url}: HTTP $status", httpStatus = status)
                    else -> ActionResult(planned.kind, true, "${planned.method} ${planned.url}: HTTP $status", httpStatus = status)
                }
            } catch (failure: Exception) {
                ActionResult(planned.kind, false, "${planned.method} ${planned.url}: ${failure.message ?: failure::class.simpleName}")
            }
        }
    }

    /**
     * The placeholders of [text] filled from [values], the way a workflow's are.
     * Into a JSON body they go escaped, so a title with a quote in it cannot break
     * the body or add a field to it.
     */
    private fun fill(text: String, values: Map<String, String>, json: Boolean): String =
        Placeholders.filled(text) { field ->
            val value = values[field].orEmpty()
            if (json) escaped(value) else value
        }

    private fun looksJson(body: String): Boolean = body.trimStart().let { it.startsWith("{") || it.startsWith("[") }

    private fun escaped(value: String): String = mapper.writeValueAsString(value).let { it.substring(1, it.length - 1) }

    companion object {
        /** Why [action] cannot be run by a rule, or null where it can: one that waits holds a run, and one that speaks leaves its sound with one. */
        fun whyNot(action: WorkflowAction): String? = when {
            action.type == ActionType.WAIT -> "${action.name} waits, and there is no run for it to hold. Put it in a workflow and run that"
            action.subtype == ActionSubtype.SPEAK -> "${action.name} leaves its sound with a run, and a rule has none. Put it in a workflow and run that"
            else -> null
        }
    }
}
