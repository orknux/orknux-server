package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.automation.ActionInput
import io.mszymanski.orknux.server.automation.AutomationConditions
import io.mszymanski.orknux.server.automation.AutomationContext
import io.mszymanski.orknux.server.automation.AutomationDispatcher
import io.mszymanski.orknux.server.automation.AutomationInvalidException
import io.mszymanski.orknux.server.automation.AutomationTrigger
import io.mszymanski.orknux.server.automation.AutomationUnknownException
import io.mszymanski.orknux.server.automation.AutomationViews
import io.mszymanski.orknux.server.automation.IssueAutomation
import io.mszymanski.orknux.server.automation.IssueAutomations
import io.mszymanski.orknux.server.automation.TriggerInput
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueQueryInvalidException
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * The orknux_* tools for a project's automation: everything its Automation tab
 * does, for an agent or an MCP client, so one can be set up end to end - a rule
 * made, tested against an issue without sending anything, switched on, and its
 * firings read back.
 *
 * Every one goes through [IssueAutomations], the service the page's GraphQL calls,
 * so the rules, the refusals and the audit lines are the page's. All but the two
 * readers write, so they are offered only where the scope may write.
 */
@Service
class AutomationTools(
    private val service: IssueAutomations,
    @param:org.springframework.context.annotation.Lazy private val dispatcher: AutomationDispatcher,
    private val views: AutomationViews,
    private val projects: IssueProjects,
    private val workspaces: WorkspaceRepository,
    private val audit: WorkspaceAuditRecorder,
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    private val mapper: ObjectMapper,
) {

    fun handles(name: String): Boolean = name in ALL

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = LIST,
                description = "A project's automation rules - when something happens to an issue in it, run a workflow or send an HTTP " +
                    "request: each with its trigger, its conditions (as the query text and as the builder's all/any groups), its actions in " +
                    "order and its last firing.",
                parameters = listOf(ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true)),
            ),
        )
        add(
            ToolSpec(
                name = HISTORY,
                description = "What an automation rule did: each firing with the issue, the event, the result, and the workflow run or HTTP status it led to. Failures and skips are there too.",
                parameters = listOf(
                    ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true),
                    ToolParameterSpec(RULE, "The rule, by name or id.", required = true),
                    ToolParameterSpec("most", "How many firings, newest first. 50 by default.", required = false),
                ),
            ),
        )
        if (!scope.mayWrite) return@buildList
        add(
            ToolSpec(
                name = CREATE,
                description = "Makes an automation rule in a project: one trigger, optional conditions, one or more actions. $TRIGGERS " +
                    "$CONDITIONS $ACTIONS",
                parameters = listOf(ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true)) + body(nameRequired = true),
            ),
        )
        add(
            ToolSpec(
                name = UPDATE,
                description = "Changes an automation rule. What is left out is left alone; `actions`, where given, replaces all of them. $TRIGGERS $CONDITIONS $ACTIONS",
                parameters = listOf(
                    ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true),
                    ToolParameterSpec(RULE, "The rule, by name or id.", required = true),
                    ToolParameterSpec("new_name", "A new name.", required = false),
                ) + body(nameRequired = false).filter { it.name != "name" },
            ),
        )
        add(
            ToolSpec(
                name = SET_ENABLED,
                description = "Switches an automation rule on or off. A rule that is off fires on nothing.",
                parameters = listOf(
                    ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true),
                    ToolParameterSpec(RULE, "The rule, by name or id.", required = true),
                    ToolParameterSpec("enabled", "true or false.", required = true, schema = mapOf("type" to "boolean")),
                ),
            ),
        )
        add(
            ToolSpec(
                name = DELETE,
                description = "Removes an automation rule and its history.",
                parameters = listOf(
                    ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true),
                    ToolParameterSpec(RULE, "The rule, by name or id.", required = true),
                ),
            ),
        )
        add(
            ToolSpec(
                name = TEST,
                description = "A dry run of an automation rule against an issue: whether the trigger would match an event of its kind, which " +
                    "conditions held, and exactly what each action would send or start. Nothing is sent, started or recorded.",
                parameters = listOf(
                    ToolParameterSpec(PROJECT, "The project, by key, name or id.", required = true),
                    ToolParameterSpec(RULE, "The rule, by name or id.", required = true),
                    ToolParameterSpec("issue", "The issue's number.", required = true),
                ),
            ),
        )
    }

    private fun body(nameRequired: Boolean) = listOf(
        ToolParameterSpec("name", "What the rule is called; unique in the project.", required = nameRequired),
        ToolParameterSpec("trigger", "issue_created, status_changed or comment_added.", required = nameRequired),
        ToolParameterSpec("from", "status_changed: the status it moved from; any when left out.", required = false),
        ToolParameterSpec("to", "status_changed: the status it moved to; any when left out.", required = false),
        ToolParameterSpec("by", "comment_added: person, agent or any (the default).", required = false),
        ToolParameterSpec("conditions", "A query in the board's language, such as `type in (feature, bug) AND labels = release AND (assignee = currentUser() OR actor = agent)`. Empty is always.", required = false),
        ToolParameterSpec(
            "actions",
            "A JSON array, in order. Each is {\"kind\":\"run_workflow\",\"workflow\":\"name or id\",\"input_mapping\":{\"extra\":\"{{issue.title}}\"}} or " +
                "{\"kind\":\"run_action\",\"action\":\"name or id\",\"input_mapping\":{\"message\":\"{{issue.title}}\"}}, whose input_mapping gives the action's own parameters, or " +
                "{\"kind\":\"plugin_action\",\"plugin_key\":\"slack\",\"plugin_action\":\"post\",\"input_mapping\":{\"text\":\"{{issue.title}}\"},\"plugin_settings\":{\"connection\":{\"connectionId\":1}}}, or " +
                "{\"kind\":\"send_http\",\"connection\":\"name or id\",\"method\":\"POST\",\"path\":\"/hooks/release\",\"headers\":{\"x-event\":\"{{event.kind}}\"},\"body\":\"{\\\"text\\\":\\\"{{issue.title}}\\\"}\"}. " +
                "A credential is never typed into a rule: send_http goes through a workspace connection, or takes a `url` for a call with none, and plugin_settings only references workspace connections or variables by id.",
            required = nameRequired,
        ),
    )

    fun run(scope: OrknuxScope, name: String, arguments: String): String = try {
        when (name) {
            LIST -> list(scope, arguments)
            HISTORY -> history(scope, arguments)
            else -> if (!scope.mayWrite) refuse("This conversation may read what is here, but not change it") else when (name) {
                CREATE -> create(scope, arguments)
                UPDATE -> update(scope, arguments)
                SET_ENABLED -> setEnabled(scope, arguments)
                DELETE -> delete(scope, arguments)
                TEST -> test(scope, arguments)
                else -> refuse("There is no tool called $name")
            }
        }
    } catch (refused: RuntimeException) {
        // The page's own refusals, in the page's words; anything else is a fault and goes on up.
        if (refused is Refusal || refused is IssueQueryInvalidException || refused is AutomationInvalidException || refused is AutomationUnknownException) {
            refuse(refused.message.orEmpty())
        } else {
            throw refused
        }
    }

    private fun list(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        return mapper.writeValueAsString(
            mapOf(
                "project" to project.key,
                "automations" to service.of(project).map { rule ->
                    val view = views.of(rule)
                    mapOf(
                        "id" to view.id,
                        "name" to view.name,
                        "enabled" to view.enabled,
                        "trigger" to view.trigger,
                        "conditions" to view.conditions,
                        "conditionGroups" to view.conditionGroups,
                        "conditionsNote" to if (view.conditionGroups == null && view.conditions.isNotBlank()) "Too complex for the builder; it opens as text." else null,
                        "actions" to view.actions,
                        "lastFiring" to view.lastFiring,
                    )
                },
            ),
        )
    }

    private fun history(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val rule = ruleOf(project, arguments)
        val most = number(arguments, "most")?.toInt() ?: 50
        return mapper.writeValueAsString(mapOf("automation" to rule.name, "firings" to service.history(rule, most).map(views::of)))
    }

    private fun create(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val made = service.create(
            project,
            text(arguments, "name") ?: return refuse("What is the rule called?"),
            flag(arguments, "enabled"),
            TriggerInput(text(arguments, "trigger"), text(arguments, "from"), text(arguments, "to"), text(arguments, "by")),
            text(arguments, "conditions"),
            actionsOf(arguments) ?: return refuse("Give at least one action: a JSON array in `actions`."),
            actor(scope),
        ) { audited(scope, it) }
        return mapper.writeValueAsString(mapOf("created" to made.name, "id" to made.id, "project" to project.key, "link" to link(scope, project)))
    }

    private fun update(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val rule = ruleOf(project, arguments)
        val node = mapper.readTree(arguments)
        val saysTrigger = listOf("trigger", "from", "to", "by").any { node.has(it) }
        val trigger = if (saysTrigger) {
            TriggerInput(
                kind = text(arguments, "trigger") ?: rule.trigger.name,
                from = if (node.has("from")) text(arguments, "from") ?: "any" else null,
                to = if (node.has("to")) text(arguments, "to") ?: "any" else null,
                by = text(arguments, "by"),
            ).let {
                // What the rule already says stays, where the caller named only the trigger's kind.
                if (!node.has("from") && !node.has("to") && it.kind?.let { k -> AutomationTrigger.parse(k) } == rule.trigger) {
                    it.copy(from = rule.triggerFrom, to = rule.triggerTo, by = it.by ?: rule.triggerBy.name)
                } else {
                    it
                }
            }
        } else {
            null
        }
        val conditions = if (node.has("conditions")) node.get("conditions").stringValue().orEmpty() else null
        val saved = service.change(project, rule, text(arguments, "new_name"), trigger, conditions, actionsOf(arguments)) { audited(scope, it) }
        return mapper.writeValueAsString(mapOf("updated" to saved.name, "id" to saved.id, "project" to project.key))
    }

    private fun setEnabled(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val rule = ruleOf(project, arguments)
        val on = flag(arguments, "enabled") ?: return refuse("Switch it on or off? Give enabled: true or false.")
        service.setEnabled(project, rule, on) { audited(scope, it) }
        return mapper.writeValueAsString(mapOf("automation" to rule.name, "enabled" to on))
    }

    private fun delete(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val rule = ruleOf(project, arguments)
        service.remove(project, rule) { audited(scope, it) }
        return mapper.writeValueAsString(mapOf("deleted" to rule.name))
    }

    private fun test(scope: OrknuxScope, arguments: String): String {
        val project = projectOf(scope, arguments)
        val rule = ruleOf(project, arguments)
        val number = number(arguments, "issue")?.toInt() ?: return refuse("Which issue? Give its number.")
        val tested = dispatcher.test(rule, number, null)
        val shown = views.of(tested)
        return mapper.writeValueAsString(
            mapOf(
                "automation" to rule.name,
                "issue" to number,
                "triggerMatched" to shown.triggerMatched,
                "conditionsHeld" to shown.conditionsHeld,
                "wouldFire" to (shown.triggerMatched && shown.conditionsHeld == true && shown.actions.none { it.problem != null }),
                "skippedBecause" to shown.skippedBecause,
                "actions" to shown.actions,
                "note" to "A dry run: nothing was sent or started, and a connection's credential is named, never shown.",
            ),
        )
    }

    /* ---------------------------------------------------------------- reading */

    private fun projectOf(scope: OrknuxScope, arguments: String): IssueProject {
        val word = text(arguments, PROJECT) ?: number(arguments, PROJECT)?.toString() ?: throw AutomationInvalidException("Which project? Give its key, name or id.")
        // A workspace always has its own project; one written straight into the table gets it now.
        projects.ensure(scope.workspaceId, workspaces.findById(scope.workspaceId).map { it.name }.orElse("Workspace"))
        return projects.match(scope.workspaceId, word)
    }

    private fun ruleOf(project: IssueProject, arguments: String): IssueAutomation =
        service.match(project, text(arguments, RULE) ?: number(arguments, RULE)?.toString() ?: throw AutomationInvalidException("Which rule? Give its name or id."))

    /** `actions` as a JSON array, or as the string holding one; null where it is not given. */
    private fun actionsOf(arguments: String): List<ActionInput>? {
        val node = mapper.readTree(arguments).path("actions")
        if (node.isMissingNode || node.isNull) return null
        val array = if (node.isString) runCatching { mapper.readTree(node.stringValue()) }.getOrNull() else node
        if (array == null || !array.isArray) throw AutomationInvalidException("actions is a JSON array of {kind, ...} objects")
        return array.values().map { item ->
            ActionInput(
                kind = item.path("kind").asString(""),
                workflow = scalar(item, "workflow"),
                action = scalar(item, "action"),
                pluginKey = scalar(item, "plugin_key") ?: scalar(item, "pluginKey"),
                pluginAction = scalar(item, "plugin_action") ?: scalar(item, "pluginAction"),
                pluginSettings = pluginSettings(item),
                inputMapping = strings(item, "input_mapping") ?: strings(item, "inputMapping"),
                connection = scalar(item, "connection"),
                method = scalar(item, "method"),
                path = scalar(item, "path"),
                url = scalar(item, "url"),
                headers = strings(item, "headers"),
                body = item.path("body").let { b -> if (b.isMissingNode || b.isNull) null else if (b.isString) b.stringValue() else b.toString() },
            )
        }
    }

    private fun scalar(node: JsonNode, name: String): String? = node.path(name).let { if (it.isMissingNode || it.isNull) null else it.asString() }

    private fun strings(node: JsonNode, name: String): Map<String, String>? {
        val held = node.path(name).let { if (it.isString) runCatching { mapper.readTree(it.stringValue()) }.getOrNull() ?: it else it }
        if (held.isMissingNode || held.isNull) return null
        if (!held.isObject) throw AutomationInvalidException("$name is a JSON object of names to text")
        return held.properties().associate { (key, value) -> key to value.asString() }
    }

    private fun pluginSettings(node: JsonNode): Map<String, io.mszymanski.orknux.server.plugin.PluginSettingOverride>? {
        val raw = listOf("plugin_settings", "pluginSettings")
            .map { node.path(it) }
            .firstOrNull { !it.isMissingNode && !it.isNull } ?: return null
        val json = if (raw.isString) raw.stringValue() else mapper.writeValueAsString(raw)
        return json.takeIf { it.isNotBlank() }?.let { views.pluginSettingsMap(it) }
    }

    private fun link(scope: OrknuxScope, project: IssueProject): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(address.base(), "/workspace/${scope.workspaceId}/issues/projects/${project.key}/automation")

    private fun audited(scope: OrknuxScope, message: String) {
        audit.recordAutomated(scope.workspaceId, WorkspaceAuditCategory.WORKSPACE, message, actor(scope))
    }

    private fun actor(scope: OrknuxScope): String =
        scope.actor?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.name
            ?: "orknux"

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    private fun text(arguments: String, name: String): String? = runCatching {
        mapper.readTree(arguments).path(name).stringValue()?.takeIf { it.isNotBlank() }?.trim()
    }.getOrNull()

    private fun number(arguments: String, name: String): Long? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        if (node.isNumber) node.asLong() else node.stringValue()?.trim()?.removePrefix("#")?.toLongOrNull()
    }.getOrNull()

    private fun flag(arguments: String, name: String): Boolean? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        if (node.isBoolean) node.asBoolean() else node.stringValue()?.trim()?.lowercase()?.let { it == "true" }
    }.getOrNull()

    companion object {
        const val LIST = "orknux_project_automations"
        const val CREATE = "orknux_create_automation"
        const val UPDATE = "orknux_update_automation"
        const val SET_ENABLED = "orknux_set_automation_enabled"
        const val DELETE = "orknux_delete_automation"
        const val HISTORY = "orknux_automation_history"
        const val TEST = "orknux_test_automation"

        private const val PROJECT = "project"
        private const val RULE = "rule"

        val ALL = setOf(LIST, CREATE, UPDATE, SET_ENABLED, DELETE, HISTORY, TEST)

        /** Off until an owner turns it on for an agent: a deleted rule is its trigger, conditions, actions and history, gone. */
        val STARTS_HIDDEN = setOf(DELETE)

        private const val TRIGGERS = "Triggers: issue_created; status_changed (from and to are a status, or any); comment_added (by person, agent or any)."
        private val CONDITIONS = "Conditions use the board's query language, plus `actor` - who did it: a name, or person, agent or system. " +
            "Fields: ${AutomationConditions.FIELDS.joinToString(", ")}."
        private val ACTIONS = "Actions: run_workflow starts a workflow with {issue, event} as its input; run_action runs one of the workspace's actions by itself; plugin_action runs a plugin's declared action with optional workspace-object setting overrides; send_http calls a URL through a connection. " +
            "Templates may use {{${AutomationContext.FIELDS.take(3).joinToString("}}, {{")}}} and the other issue.* and event.* fields."
    }
}
