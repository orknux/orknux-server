package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.action.ActionParameters
import io.mszymanski.orknux.server.action.WorkflowAction
import io.mszymanski.orknux.server.action.WorkflowActionRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueQueryInvalidException
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.plugin.PluginActions
import io.mszymanski.orknux.server.plugin.PluginParameters
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.plugin.PluginSettingOverride
import io.mszymanski.orknux.server.workflow.Placeholders
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/** What a caller says a rule's trigger is: absent parts are any. */
data class TriggerInput(
    val kind: String? = null,
    val from: String? = null,
    val to: String? = null,
    val by: String? = null,
)

/**
 * What a caller says one action is. A workflow and a connection are named by id
 * or by name; a credential is never part of it - an HTTP action that needs one
 * goes through a workspace connection.
 */
data class ActionInput(
    val kind: String,
    val workflow: String? = null,
    /** run_action: a workspace action, by name or id; [inputMapping] is then what its parameters are given. */
    val action: String? = null,
    /** plugin_action: the plugin key (e.g. "slack", "orknux") and its declared action name. */
    val pluginKey: String? = null,
    val pluginAction: String? = null,
    /** plugin_action: optional per-rule overrides of plugin parameters referencing workspace objects. */
    val pluginSettings: Map<String, PluginSettingOverride>? = null,
    val inputMapping: Map<String, String>? = null,
    val connection: String? = null,
    val method: String? = null,
    val path: String? = null,
    val url: String? = null,
    val headers: Map<String, String>? = null,
    val body: String? = null,
)

/**
 * A project's automation rules: the one place they are made, changed, switched
 * and removed, called by the page's GraphQL and by the `orknux_*` tools alike,
 * so the rules, the refusals and the audit lines are said once.
 *
 * Every write is audited, in the words the page shows ("Automation Notify
 * Slack on comment added to project ORK"). Each firing is audited by
 * [AutomationDispatcher].
 */
@Service
class IssueAutomations(
    /** The workspace's own actions, and what each takes: what run_action names. */
    private val actions: WorkflowActionRepository,
    private val parameters: ActionParameters,
    private val plugins: PluginRepository,
    private val pluginActions: PluginActions,
    private val pluginParameters: PluginParameters,
    private val rules: IssueAutomationRepository,
    private val firings: IssueAutomationFiringRepository,
    private val projects: IssueProjects,
    private val statuses: IssueStatusCatalogue,
    private val assignments: WorkspaceWorkflowRepository,
    private val connections: WorkspaceConnectionRepository,
    private val mapper: ObjectMapper,
    private val matcher: AutomationMatcher,
) {

    fun of(project: IssueProject): List<IssueAutomation> = rules.findByProjectIdOrderByPositionAscIdAsc(requireNotNull(project.id))

    fun find(id: Long): IssueAutomation? = rules.findById(id).orElse(null)

    /** A rule of this project named by id or by name. */
    fun match(project: IssueProject, word: String): IssueAutomation {
        val held = of(project)
        val asked = word.trim()
        return held.firstOrNull { it.name.equals(asked, true) }
            ?: asked.removePrefix("#").toLongOrNull()?.let { id -> held.firstOrNull { it.id == id } }
            ?: throw AutomationUnknownException(asked, held.map { it.name })
    }

    fun lastFiring(rule: IssueAutomation): IssueAutomationFiring? = firings.findFirstByAutomationIdOrderByAtDescIdDesc(requireNotNull(rule.id))

    fun history(rule: IssueAutomation, most: Int): List<IssueAutomationFiring> =
        firings.findByAutomationIdOrderByAtDescIdDesc(requireNotNull(rule.id), PageRequest.of(0, most.coerceIn(1, 500)))

    @Transactional
    fun create(
        project: IssueProject,
        name: String,
        enabled: Boolean?,
        trigger: TriggerInput,
        conditions: String?,
        actions: List<ActionInput>,
        actor: String,
        audited: (String) -> Unit,
    ): IssueAutomation {
        val named = cleanName(name)
        refuseTaken(project, named, null)
        val made = IssueAutomation(
            workspaceId = project.workspaceId,
            projectId = requireNotNull(project.id),
            name = named,
            enabled = enabled ?: true,
            trigger = AutomationTrigger.ISSUE_CREATED,
            position = of(project).size,
            createdBy = actor,
        )
        applyTrigger(made, trigger, mustSay = true)
        made.conditions = cleanConditions(project, conditions)
        made.actions = built(project, actions)
        refuseUnsafe(made)
        val saved = rules.save(made)
        audited("Automation ${saved.name} added to project ${project.key}")
        return saved
    }

    /** What is absent is left alone; actions, where given, replace the whole list. */
    @Transactional
    fun change(
        project: IssueProject,
        rule: IssueAutomation,
        name: String?,
        trigger: TriggerInput?,
        conditions: String?,
        actions: List<ActionInput>?,
        audited: (String) -> Unit,
    ): IssueAutomation {
        val was = rule.name
        name?.let {
            val named = cleanName(it)
            refuseTaken(project, named, rule.id)
            rule.name = named
        }
        trigger?.let { applyTrigger(rule, it, mustSay = it.kind != null) }
        conditions?.let { rule.conditions = cleanConditions(project, it) }
        actions?.let {
            val replaced = built(project, it)
            rule.actions.clear()
            rule.actions.addAll(replaced)
        }
        refuseUnsafe(rule)
        rule.updatedAt = OffsetDateTime.now()
        val saved = rules.save(rule)
        audited(
            if (was != saved.name) "Automation $was renamed to ${saved.name} in project ${project.key}"
            else "Automation ${saved.name} changed in project ${project.key}",
        )
        return saved
    }

    @Transactional
    fun setEnabled(project: IssueProject, rule: IssueAutomation, enabled: Boolean, audited: (String) -> Unit): IssueAutomation {
        if (rule.enabled == enabled) return rule
        rule.enabled = enabled
        rule.updatedAt = OffsetDateTime.now()
        val saved = rules.save(rule)
        audited("Automation ${saved.name} ${if (enabled) "enabled" else "disabled"} in project ${project.key}")
        return saved
    }

    @Transactional
    fun remove(project: IssueProject, rule: IssueAutomation, audited: (String) -> Unit) {
        rules.delete(rule)
        audited("Automation ${rule.name} removed from project ${project.key}")
    }

    /* ------------------------------------------------------------------ rules */

    private fun cleanName(name: String): String =
        name.trim().takeIf { it.isNotEmpty() && it.length <= NAME_MOST } ?: throw AutomationInvalidException("An automation needs a name, $NAME_MOST characters at most")

    private fun refuseTaken(project: IssueProject, name: String, except: Long?) {
        rules.findByProjectIdAndName(requireNotNull(project.id), name)?.takeIf { it.id != except }
            ?.let { throw AutomationInvalidException("Project ${project.key} already has an automation called $name") }
    }

    /** The trigger as said: the kind, and what the kind takes. What another kind does not take is refused rather than dropped. */
    private fun applyTrigger(rule: IssueAutomation, said: TriggerInput, mustSay: Boolean) {
        val kind = said.kind?.let {
            AutomationTrigger.parse(it)
                ?: throw AutomationInvalidException("There is no trigger \"$it\"; the triggers are ${AutomationTrigger.entries.joinToString(", ") { t -> t.name.lowercase() }}")
        } ?: if (mustSay) throw AutomationInvalidException("Which trigger? One of ${AutomationTrigger.entries.joinToString(", ") { it.name.lowercase() }}") else rule.trigger
        rule.trigger = kind
        if (kind != AutomationTrigger.STATUS_CHANGED && (said.from != null || said.to != null)) {
            throw AutomationInvalidException("from and to belong to the status_changed trigger; ${kind.name.lowercase()} has none")
        }
        if (kind != AutomationTrigger.COMMENT_ADDED && said.by != null && !said.by.equals("any", true)) {
            throw AutomationInvalidException("by belongs to the comment_added trigger; ${kind.name.lowercase()} has none")
        }
        rule.triggerFrom = if (kind == AutomationTrigger.STATUS_CHANGED) status(rule.workspaceId, said.from) else null
        rule.triggerTo = if (kind == AutomationTrigger.STATUS_CHANGED) status(rule.workspaceId, said.to) else null
        rule.triggerBy = if (kind == AutomationTrigger.COMMENT_ADDED) {
            said.by?.takeIf { it.isNotBlank() }?.let { word ->
                AutomationActor.entries.firstOrNull { it.name.equals(word.trim(), true) }
                    ?: throw AutomationInvalidException("by is any, person or agent, not $word")
            } ?: AutomationActor.ANY
        } else {
            AutomationActor.ANY
        }
    }

    /** A status key, or null for any: "any", "*" and blank all say any. */
    private fun status(workspaceId: Long, word: String?): String? {
        val asked = word?.trim()?.takeIf { it.isNotEmpty() && !it.equals("any", true) && it != "*" } ?: return null
        return statuses.resolve(workspaceId, asked).key
    }

    /** The conditions as a query, once the parser has read them and the workspace's words have been checked. */
    fun cleanConditions(project: IssueProject, text: String?): String {
        val query = text?.trim().orEmpty()
        if (query.isEmpty()) return ""
        // The same parser as a board's; a query with ORDER BY is a board's, not a condition.
        val parsed = AutomationConditions.parse(query)
        if (parsed.order.isNotEmpty()) throw IssueQueryInvalidException("Conditions are not sorted; leave ORDER BY out", 0)
        // Run against no issue at all: what names nothing here - a status, a type, a person - is refused now, not on the first firing.
        matcher.validate(project, query)
        return query
    }

    /* ---------------------------------------------------------------- actions */

    private fun built(project: IssueProject, said: List<ActionInput>): MutableList<IssueAutomationAction> {
        if (said.isEmpty()) throw AutomationInvalidException("An automation needs at least one action")
        if (said.size > ACTIONS_MOST) throw AutomationInvalidException("An automation has $ACTIONS_MOST actions at most")
        return said.mapIndexed { at, input -> action(project, at, input) }.toMutableList()
    }

    private fun action(project: IssueProject, at: Int, input: ActionInput): IssueAutomationAction {
        val kind = AutomationActionKind.parse(input.kind)
            ?: throw AutomationInvalidException("Action ${at + 1}: there is no action \"${input.kind}\"; use run_workflow, run_action, plugin_action or send_http")
        return when (kind) {
            AutomationActionKind.RUN_WORKFLOW -> {
                val asked = input.workflow?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw AutomationInvalidException("Action ${at + 1}: which workflow? Give its name or id")
                val workflow = workflowNamed(project.workspaceId, asked)
                input.inputMapping?.values?.forEach { checkTemplate(at, it) }
                IssueAutomationAction(
                    position = at,
                    kind = kind,
                    workflowId = workflow,
                    inputMapping = input.inputMapping?.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) },
                )
            }
            AutomationActionKind.RUN_ACTION -> {
                val asked = input.action?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw AutomationInvalidException("Action ${at + 1}: which action? Give its name or id")
                val action = actionNamed(project.workspaceId, at, asked)
                AutomationActions.whyNot(action)?.let { throw AutomationInvalidException("Action ${at + 1}: $it") }
                val given = input.inputMapping.orEmpty().filterValues { it.isNotBlank() }
                val takes = parameters.inputsOf(action).map { it.name }
                given.keys.firstOrNull { it !in takes }?.let {
                    throw AutomationInvalidException(
                        "Action ${at + 1}: ${action.name} takes no \"$it\"; it takes ${takes.ifEmpty { listOf("nothing") }.joinToString(", ")}",
                    )
                }
                given.values.forEach { checkTemplate(at, it) }
                IssueAutomationAction(
                    position = at,
                    kind = kind,
                    actionId = action.id,
                    inputMapping = given.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) },
                )
            }
            AutomationActionKind.PLUGIN_ACTION -> {
                val key = input.pluginKey?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw AutomationInvalidException("Action ${at + 1}: which plugin? Give its key")
                val name = input.pluginAction?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw AutomationInvalidException("Action ${at + 1}: which plugin action? Give its name")
                val plugin = if (key == PluginActions.BUILT_IN_KEY) {
                    null
                } else {
                    val found = plugins.findByKey(key)
                        ?: throw AutomationInvalidException("Action ${at + 1}: there is no plugin \"$key\" installed")
                    if (!found.enabled) {
                        throw AutomationInvalidException("Action ${at + 1}: the ${found.name} plugin is switched off")
                    }
                    found
                }
                val declared = if (plugin == null) {
                    pluginActions.declared(PluginActions.BUILT_IN_KEY, name)
                } else {
                    pluginActions.declared(plugin, name)
                } ?: throw AutomationInvalidException("Action ${at + 1}: plugin \"$key\" has no action \"$name\"")

                val given = input.inputMapping.orEmpty().filterValues { it.isNotBlank() }
                val takes = declared.parameters.map { it.name }
                given.keys.firstOrNull { it !in takes }?.let {
                    throw AutomationInvalidException(
                        "Action ${at + 1}: ${declared.label} takes no \"$it\"; it takes ${takes.ifEmpty { listOf("nothing") }.joinToString(", ")}",
                    )
                }
                declared.parameters.firstOrNull { it.required && it.name !in given }?.let {
                    throw AutomationInvalidException("Action ${at + 1}: ${declared.label} requires \"${it.name}\"")
                }
                given.values.forEach { checkTemplate(at, it) }

                val overrides = input.pluginSettings.orEmpty()
                if (overrides.isNotEmpty()) {
                    if (plugin == null) {
                        throw AutomationInvalidException("Action ${at + 1}: built-in action \"${declared.label}\" has no plugin settings to override")
                    }
                    pluginParameters.resolveOverrides(plugin, project.workspaceId, overrides, withCredentials = false).problem?.let {
                        throw AutomationInvalidException("Action ${at + 1}: $it")
                    }
                }
                val encodedSettings = overrides.takeIf { it.isNotEmpty() }?.let { map ->
                    val node = mapper.createObjectNode()
                    map.forEach { (param, ref) ->
                        val entry = node.putObject(param)
                        ref.connectionId?.let { entry.put("connectionId", it) }
                        ref.variableId?.let { entry.put("variableId", it) }
                    }
                    mapper.writeValueAsString(node)
                }
                IssueAutomationAction(
                    position = at,
                    kind = kind,
                    pluginKey = key,
                    pluginAction = name,
                    inputMapping = given.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) },
                    pluginSettings = encodedSettings,
                )
            }
            AutomationActionKind.SEND_HTTP -> {
                val method = (input.method?.trim()?.uppercase()?.ifEmpty { null } ?: "POST")
                if (method !in METHODS) throw AutomationInvalidException("Action ${at + 1}: the method is ${METHODS.joinToString(", ")}, not $method")
                val connection = input.connection?.trim()?.takeIf { it.isNotEmpty() }?.let { connectionNamed(project.workspaceId, at, it) }
                val url = input.url?.trim()?.takeIf { it.isNotEmpty() }
                if (connection == null && url == null) {
                    throw AutomationInvalidException("Action ${at + 1}: give a connection and a path, or a url. A credential goes in a connection, never in the rule")
                }
                if (connection != null && url != null) throw AutomationInvalidException("Action ${at + 1}: a connection takes a path; a url is for a call with no connection")
                if (url != null && !(url.startsWith("http://") || url.startsWith("https://") || url.startsWith("{{"))) {
                    throw AutomationInvalidException("Action ${at + 1}: a url starts with http:// or https://")
                }
                input.headers.orEmpty().forEach { (name, value) ->
                    if (name.trim().lowercase() in SECRET_HEADERS || name.trim().lowercase().let { "token" in it || "secret" in it }) {
                        throw AutomationInvalidException("Action ${at + 1}: $name is a credential, and a credential is never typed into a rule. Put it in a workspace connection and call through that")
                    }
                    checkTemplate(at, value)
                }
                listOfNotNull(url, input.path, input.body).forEach { checkTemplate(at, it) }
                IssueAutomationAction(
                    position = at,
                    kind = kind,
                    connectionId = connection,
                    method = method,
                    url = url,
                    path = input.path?.trim()?.takeIf { it.isNotEmpty() },
                    headers = input.headers?.takeIf { it.isNotEmpty() }?.let { mapper.writeValueAsString(it) },
                    body = input.body?.takeIf { it.isNotBlank() },
                )
            }
        }
    }

    private fun workflowNamed(workspaceId: Long, asked: String): Long {
        val held = assignments.findByWorkspaceId(workspaceId, PageRequest.of(0, 1000)).content
        val matches = held.filter { it.workflow.name.equals(asked, true) || it.workflow.id?.toString() == asked }
        return when {
            matches.isEmpty() -> throw AutomationInvalidException("There is no workflow called $asked in this workspace")
            matches.size > 1 -> throw AutomationInvalidException("More than one workflow is called $asked; use its id")
            else -> requireNotNull(matches.single().workflow.id)
        }
    }

    private fun actionNamed(workspaceId: Long, at: Int, asked: String): WorkflowAction {
        val held = actions.findByWorkspaceIdAndWorkflowIdIsNull(workspaceId, PageRequest.of(0, 1000)).content
        val matches = held.filter { it.name.equals(asked, true) }.ifEmpty { held.filter { it.id?.toString() == asked } }
        return when {
            matches.isEmpty() -> throw AutomationInvalidException("Action ${at + 1}: there is no action called $asked in this workspace")
            matches.size > 1 -> throw AutomationInvalidException("Action ${at + 1}: more than one action is called $asked; use its id")
            else -> matches.single()
        }
    }

    private fun connectionNamed(workspaceId: Long, at: Int, asked: String): Long {
        val held = connections.findByWorkspaceId(workspaceId, org.springframework.data.domain.Sort.by("name"))
        return (held.firstOrNull { it.name.equals(asked, true) } ?: held.firstOrNull { it.id?.toString() == asked })?.id
            ?: throw AutomationInvalidException("Action ${at + 1}: there is no connection called $asked in this workspace; it has: ${held.joinToString(", ") { it.name }}")
    }

    /** A placeholder has to name something an event carries: a value that cannot be filled is refused where it is typed. */
    private fun checkTemplate(at: Int, text: String) {
        if (!Placeholders.mentions(text)) return
        Placeholders.malformedIn(text).firstOrNull()?.let { throw AutomationInvalidException("Action ${at + 1}: $it is not a placeholder; write {{issue.title}}") }
        Placeholders.fieldsIn(text).firstOrNull { it !in AutomationContext.FIELDS }?.let {
            throw AutomationInvalidException("Action ${at + 1}: {{$it}} names nothing an event carries; the fields are ${AutomationContext.FIELDS.joinToString(", ")}")
        }
    }

    /** A rule that would fire itself in a loop on its face: nothing to refuse today beyond a rule with no way to run. */
    private fun refuseUnsafe(rule: IssueAutomation) {
        if (rule.actions.isEmpty()) throw AutomationInvalidException("An automation needs at least one action")
    }

    companion object {
        const val NAME_MOST = 120
        const val ACTIONS_MOST = 10
        val METHODS = listOf("GET", "POST", "PUT", "PATCH", "DELETE")
        private val SECRET_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "api-key", "apikey")
    }
}

class AutomationInvalidException(val said: String) : RuntimeException(said), Refusal {
    override val arguments get() = mapOf("said" to said)
}

class AutomationUnknownException(val name: String, val known: List<String>) :
    RuntimeException("There is no automation called $name in this project" + if (known.isEmpty()) "; it has none" else "; it has: ${known.joinToString(", ")}"), Refusal {
    override val arguments get() = mapOf("name" to name, "known" to known)
}

class AutomationNotFoundException(val id: Long) : RuntimeException("No automation with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}
