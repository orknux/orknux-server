package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.connection.McpServerService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentNotFoundException
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.server.interaction.InteractionHandler
import io.mszymanski.orknux.server.interaction.InteractionItem
import io.mszymanski.orknux.server.interaction.InteractionItems
import io.mszymanski.orknux.server.interaction.InteractionOption
import io.mszymanski.orknux.server.interaction.InteractionOptions
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.llm.SessionEventKind
import io.mszymanski.orknux.server.llm.SessionInbox
import io.mszymanski.orknux.server.plugin.PluginDeclarations
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.domain.Pageable
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * What an agent could be granted and is not, and a way to ask a person for it.
 *
 * An agent that lacked a tool could only say it could not do the thing - and
 * the person, who would have granted it in a click, had to go and find the
 * agent's page, find the tool among hundreds, tick it and ask again. Two
 * built-ins close that loop: [LIST] says what is grantable and not granted,
 * [ASK] puts the ones it wants to the person as a question in the
 * conversation, with each tool named, its kind and what it does. Accepted, the
 * grant is written to the agent itself - the same lists the agent page edits,
 * with a revision and an audit line - so it is permanent; the agent hears the
 * outcome through its inbox and is offered the tools from its next round.
 *
 * Switched by [Agent.mayAskForTools], on by default: asking grants nothing by
 * itself, a person still decides.
 *
 * What counts as a tool here is what the agent's Tools list grants by name -
 * built-ins it has hidden or that are off until asked for, the workspace's own
 * tools, the loaded plugins' - plus the two grants that bring a family of tools
 * at once: an MCP server, and Orknux access - and the workspace's connections,
 * which a tool names to reach a service: an agent holding a Jira tool and no
 * Jira connection could only say it was not let through. And boxes, by label as
 * the page grants them: an agent with no box was never offered the box tools,
 * so it could not even say what it lacked. Catalogs are grants of what to reach
 * rather than of what to call, and stay the page's - all but skill catalogs:
 * a person who writes `!boxes` to an agent that lacks the catalog holding it
 * should not be sent off to find the agent's page, so a skill catalog is asked
 * for here too, in [SKILL_CATALOGS], and the card lists the skills it holds.
 * So are the two settings that decide whom it may hand work to - the models it
 * may create subagents with, in [MODELS], and the agents it may ask, in
 * [AGENTS]: an agent that needed a second pair of hands could only say it had
 * none.
 */
@Service
class GrantRequestTools(
    private val agents: AgentRepository,
    private val workspaceTools: AgentToolRepository,
    private val plugins: PluginRepository,
    private val declarations: PluginDeclarations,
    private val mcpServers: McpServerService,
    /** The workspace's connections, which an agent may ask to be let use. */
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionService,
    /** The boxes there are, whose labels an agent may ask to be granted. */
    private val boxes: io.mszymanski.orknux.server.box.Boxes,
    private val summaries: BuiltInToolSummaries,
    private val httpPolicy: io.mszymanski.orknux.server.embedded.HttpToolPolicy,
    private val requests: InteractionRequestRepository,
    private val revisions: ComponentRevisionRecorder,
    private val inbox: SessionInbox,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
    /** Where a conversation keeps the tools it has loaded; see [ToolSearchTools]. */
    private val recorder: io.mszymanski.orknux.server.llm.LlmSessionRecorder,
    /** The orknux_* names, which granting Orknux access brings and loading it loads. */
    private val builtIns: BuiltInTools,
    /** A provider: the handler that answers these questions is built on this. */
    private val interactions: ObjectProvider<Interactions>,
    /** Unused since [offered] asks the turn's worker rather than the session; kept so the wiring does not move. */
    @Suppress("unused")
    private val tasks: io.mszymanski.orknux.server.task.TaskRepository,
    /** The conversation's frame, which takes in a grant made there rather than being made again; see [io.mszymanski.orknux.server.llm.SessionFrames]. */
    private val frames: io.mszymanski.orknux.server.llm.SessionFrames,
    /**
     * What the agent holds, carried or behind the search, for a refusal that
     * says which: a provider, because the agent's tools are built on this.
     */
    private val offerings: ObjectProvider<AgentTools>,
    /** Whose own conversation a session is: a Slack direct message's sender, for asking them there. */
    private val privates: io.mszymanski.orknux.server.personal.PrivateConversations,
    private val personalAccess: io.mszymanski.orknux.server.personal.PersonalAccess,
    /** Providers: Slack's half is built late, and only a direct message needs it. */
    private val outgoing: ObjectProvider<io.mszymanski.orknux.connector.connection.OutgoingMessages>,
    private val llmSessions: ObjectProvider<io.mszymanski.orknux.server.llm.LlmSessionRepository>,
    /** Who wrote the Slack message a conversation answers, and in which thread. */
    private val slackRequesters: io.mszymanski.orknux.server.device.SessionSlackRequesterRepository,
    /** The workspace's administrators' bells, which a request for one rings. */
    private val desk: ObjectProvider<io.mszymanski.orknux.server.issue.IssueNewsDesk>,
    private val users: io.mszymanski.orknux.server.user.AppUserRepository,
    /** How often, and how long, an agent that asked for a grant is told to watch for it. */
    private val tuning: io.mszymanski.orknux.server.tuning.Tuning,
    private val slackLinks: io.mszymanski.orknux.server.slack.SlackLinkRepository,
    /** The workspace's skill catalogs and their pages, which an agent may ask to be given a catalog of. */
    private val skillCatalogs: io.mszymanski.orknux.server.agent.SkillCatalogRepository,
    private val skillPages: io.mszymanski.orknux.server.agent.AgentSkillRepository,
    /** The plugins' catalogs, granted by name like the workspace's own. */
    private val pluginSkills: io.mszymanski.orknux.server.agent.PluginSkills,
    /** Whether the person accepting may change the agent, which a catalog grant is. */
    private val access: io.mszymanski.orknux.server.security.WorkspaceAccess,
    /** The marker a skill's command is written with, for the card's list of a catalog's skills. */
    private val briefing: ObjectProvider<AgentBriefing>,
    /** The workspace's models, which an agent may ask to create subagents with. */
    private val models: io.mszymanski.orknux.connector.model.ModelService,
    /** The providers other workspaces lend, whose models are as usable as its own; a provider, as the sharing reaches far. */
    private val sharing: ObjectProvider<io.mszymanski.orknux.server.sharing.WorkspaceSharing>,
) {

    /** What sort of grant a [Grantable] is, which is also how it is granted. */
    enum class Kind(val label: String) {
        BUILT_IN("built-in tool"),
        WORKSPACE_TOOL("workspace tool"),
        PLUGIN_TOOL("plugin tool"),
        MCP_SERVER("MCP server"),
        ORKNUX("Orknux access"),
        CONNECTION("connection"),
        BOX("box"),
        SKILL_CATALOG("skill catalog"),
        MODEL("model for subagents"),
        AGENT("agent to ask"),
    }

    /** One thing an agent could be granted and is not. */
    data class Grantable(
        val name: String,
        val kind: Kind,
        val description: String?,
        val connectionId: Long? = null,
        /** For a [Kind.BOX], the label granted, which [name] is said with a prefix of. */
        val boxLabel: String? = null,
        /** For a [Kind.SKILL_CATALOG], the catalog's name, which [name] is said with a prefix of. */
        val catalog: String? = null,
        /** For a [Kind.MODEL], the model's id, which [Agent.creatableModelIds] holds. */
        val modelId: Long? = null,
        /** For a [Kind.AGENT], the agent's id, which [Agent.agents] holds. */
        val agentId: Long? = null,
    )

    /** A skill in a catalog an agent could be given: what a person and the agent are told it holds. */
    data class CatalogSkill(val name: String, val key: String)

    /**
     * The skills in the catalog of that name, switched on: this workspace's
     * folder of that name, or a plugin's catalog - never another workspace's.
     */
    fun skillsIn(workspaceId: Long, catalog: String): List<CatalogSkill> {
        val own = skillCatalogs.findByWorkspaceIdAndName(workspaceId, catalog)?.id
            ?.let { id -> skillPages.findByCatalogId(id).filter { it.enabled }.map { CatalogSkill(it.name, it.key) } }
            .orEmpty()
        val brought = pluginSkills.catalogs().filter { it.name == catalog && it.name != io.mszymanski.orknux.server.agent.BuiltInSkills.CATALOG }
            .flatMap { it.skills }.map { CatalogSkill(it.name, it.key) }
        return (own + brought).sortedBy { it.name.lowercase() }
    }

    /** Read once: the built-ins and what the model is told about them are fixed for a release. */
    private val summaryByName: Map<String, String> by lazy { summaries.summaries() }

    /**
     * Whether these are offered in [session]. Not in a task's: a task asks with
     * its own `task_request_permission`, which parks the task, tells whoever
     * asked for it and grants to the task alone. Offered there too, a model
     * asked the person in a conversation nobody is in, the task never stopped,
     * and it waited for an answer that could not come.
     *
     * A task's turn is the one its loop takes, on the worker it widened - not
     * any turn in the task's session. A person can carry a task's session on
     * in a chat, and there they are in it, the task's tools are not lent, and
     * this was the only way left to ask: session 127 was briefed by the chat
     * that tools_request was there to load, and tool_load answered that it had
     * no tool called that. [session] is kept for the callers; it decides nothing.
     */
    @Suppress("UNUSED_PARAMETER")
    fun offered(agent: Agent, session: Long? = null): Boolean =
        agent.mayAskForTools && agent.workingOnTask == null

    fun handles(name: String): Boolean = name == LIST || name == ASK || name == ESCALATE

    /**
     * Everything this agent could be granted and is not, read fresh: the row it
     * was handed at the start of a turn may be older than a grant made since.
     */
    fun grantables(given: Agent): List<Grantable> {
        val agent = given.id?.let { agents.findByIdOrNull(it) } ?: given
        // What a person Blocked is not there at all: not listed, and not to be asked for by name.
        val blocked = agent.blockedTools.toSet()
        return everything(agent).filter { it.name !in blocked }
    }

    /**
     * Every grant this workspace could give [agent] and has not, Blocked or
     * not, in the names [grantables] uses.
     */
    fun everything(agent: Agent): List<Grantable> {
        return buildList {
            // Built-ins: the ones on by default that it has hidden, and the ones off until asked for.
            BuiltInTools.GRANTED.filter { it in agent.hiddenTools }.forEach {
                add(Grantable(it, Kind.BUILT_IN, summaryByName[it]))
            }
            BuiltInTools.REACHING
                .filter { it !in agent.tools && httpPolicy.offers(it) }
                .forEach { add(Grantable(it, Kind.BUILT_IN, summaryByName[it])) }
            workspaceTools.findByWorkspaceId(agent.workspaceId, Pageable.unpaged()).content
                .filter { it.enabled && it.name !in agent.tools }
                .sortedBy { it.name }
                .forEach { add(Grantable(it.name, Kind.WORKSPACE_TOOL, line(it.summary ?: it.description))) }
            plugins.declared().filter { it.enabled }.flatMap { plugin ->
                declarations.readTools(plugin.declaredTools).map { tool ->
                    Grantable("${plugin.key}_${tool.name}", Kind.PLUGIN_TOOL, line(tool.description))
                }
            }.filter { it.name !in agent.tools }.sortedBy { it.name }.forEach(::add)
            mcpServers.mcpServers(agent.workspaceId)
                .filter { it.name !in agent.mcpServers }
                .sortedBy { it.name }
                .forEach { add(Grantable(it.name, Kind.MCP_SERVER, "The tools the MCP server at ${it.address} offers.")) }
            if (!agent.orknuxAccess) {
                add(Grantable(ORKNUX, Kind.ORKNUX, "The orknux_* tools: reading and building this workspace's workflows, runs and issues."))
            }
            // Asked for by name, which is what a tool's error and a person both say; granted by id, as the page holds it.
            connections.workspaceConnections(agent.workspaceId)
                .filter { it.id !in agent.connections }
                .sortedBy { it.name }
                .forEach {
                    add(Grantable(it.name, Kind.CONNECTION, "The ${it.type.name.lowercase().replace('_', ' ')} connection" +
                        (it.description?.let { said -> ": ${line(said)}" } ?: "."), it.id))
                }
            // A label is the grant, as on the page: one name for every box that carries it, and for one added later.
            val held = boxes.labelsNow(agent)
            boxes.all().filter { it.label != null && it.label !in held }.groupBy { it.label!! }.toSortedMap()
                .forEach { (label, carrying) ->
                    val said = if (label == io.mszymanski.orknux.server.box.LOCAL_BOX_LABEL) {
                        "The local box: a sandbox on this server, whose commands run as the server's own user."
                    } else {
                        "Sandboxes to run commands in, labelled $label: ${carrying.joinToString(", ") { it.name }}."
                    }
                    add(Grantable("$BOX_PREFIX$label", Kind.BOX, said, boxLabel = label))
                }
            /*
             * And skill catalogs, by name as the page grants them: this
             * workspace's folders and the plugins' catalogs - never the
             * server's own, which every agent holds, and never another
             * workspace's. Each said with the skills in it, which is what the
             * person accepting is giving away. One with nothing switched on in
             * it would grant nothing, so it is not offered.
             */
            val heldCatalogs = agent.skillCatalogs.toSet()
            val catalogNames = skillCatalogs.findByWorkspaceIdOrderByNameAsc(agent.workspaceId).map { it.name } +
                pluginSkills.catalogs().map { it.name }.filter { it != io.mszymanski.orknux.server.agent.BuiltInSkills.CATALOG }
            val marker = runCatching { briefing.getObject().markerOf(agent.workspaceId) }.getOrDefault("!")
            catalogNames.distinct().filter { it !in heldCatalogs }.sorted().forEach { catalog ->
                val inside = skillsIn(agent.workspaceId, catalog)
                if (inside.isEmpty()) return@forEach
                val listed = inside.take(MOST_SKILLS_SAID).joinToString(", ") { "${it.name} ($marker${it.key})" } +
                    (if (inside.size > MOST_SKILLS_SAID) ", and ${inside.size - MOST_SKILLS_SAID} more" else "")
                add(
                    Grantable(
                        "$SKILLS_PREFIX$catalog", Kind.SKILL_CATALOG,
                        "The skill catalog $catalog, with ${inside.size} ${if (inside.size == 1) "skill" else "skills"}: $listed.",
                        catalog = catalog,
                    ),
                )
            }
            addAll(subagentGrantables(agent))
        }
    }

    /**
     * The models this agent could be let create subagents with, and the agents
     * it could be let ask - its "Dynamic subagents models" and "Agents it may
     * ask" settings, which a person otherwise has to go to its page to widen.
     * Held to what that page accepts: a chat model of this workspace or of a
     * provider lent to it, switched on; an agent of this workspace, switched on
     * and not itself. A temporary agent is given no models, because that is
     * what keeps a subagent from making subagents of its own.
     */
    fun subagentGrantables(agent: Agent): List<Grantable> = buildList {
        if (!agent.temporary) {
            val lent = runCatching { sharing.getObject().modelsLentTo(agent.workspaceId) }.getOrDefault(emptyList())
            val usable = (models.models(agent.workspaceId) + lent).distinctBy { it.id }
                .filter { it.enabled && it.kind == io.mszymanski.orknux.connector.model.ModelKind.CHAT && it.id !in agent.creatableModelIds }
            // Two providers may serve a model of one name: those two are told apart by provider.
            val clash = usable.groupingBy { it.name.lowercase() }.eachCount()
            usable.sortedWith(compareBy({ it.name.lowercase() }, { it.providerName.lowercase() })).forEach { model ->
                val named = if ((clash[model.name.lowercase()] ?: 0) > 1) "${model.name} (${model.providerName})" else model.name
                add(Grantable("$MODEL_PREFIX$named", Kind.MODEL, "${model.name} on ${model.providerName}", modelId = model.id))
            }
        }
        agents.findByWorkspaceId(agent.workspaceId, org.springframework.data.domain.Sort.by("name"))
            .filter { it.enabled && it.id != agent.id && it.id !in agent.agents }
            .forEach { other ->
                add(
                    Grantable(
                        "$AGENT_PREFIX${other.name}", Kind.AGENT,
                        line(other.description) ?: "The agent ${other.name}.",
                        agentId = other.id,
                    ),
                )
            }
    }

    fun run(agent: Agent, name: String, arguments: String, sessionId: Long?): String = try {
        // Asked of the switch now, as the box tools ask of their grant.
        val fresh = agent.id?.let { agents.findByIdOrNull(it) } ?: agent
        if (!fresh.mayAskForTools) {
            refuse("This agent may not ask for more tools; a person switched that off on its page")
        } else if (agent.workingOnTask != null) {
            refuse("In a task, ask with ${io.mszymanski.orknux.server.task.TaskTools.PERMISSION}, which stops the task until whoever asked for it answers")
        } else when (name) {
            LIST -> listed(fresh)
            ASK -> asked(fresh, arguments, sessionId)
            ESCALATE -> escalated(fresh, arguments, sessionId)
            else -> refuse("There is no tool called $name")
        }
    } catch (refused: Refused) {
        refuse(refused.message)
    }

    private fun listed(agent: Agent): String {
        val found = grantables(agent)
        return mapper.writeValueAsString(
            mapOf(
                "tools" to found.map { mapOf("name" to it.name, "kind" to it.kind.label, "description" to it.description) },
                "note" to if (found.isEmpty()) {
                    "You hold everything this workspace could grant you."
                } else {
                    "None of these is yours yet. To have some, call $ASK with their names and why you need them; " +
                        "a person decides."
                },
            ),
        )
    }

    /**
     * What a request names: the tools in [TOOLS], and the catalogs in
     * [SKILL_CATALOGS], models in [MODELS] and agents in [AGENTS] said as
     * [tools_ungranted][LIST] names them - so each may be asked for either
     * way. Those names are matched without regard to case, since a model types
     * them from a sentence it read.
     */
    private fun wantedIn(agent: Agent, args: JsonNode): List<String> {
        fun names(of: String) = args.path(of).let { node ->
            if (node.isArray) node.values().mapNotNull { if (it.isString) it.stringValue().trim() else null } else emptyList()
        }.filter { it.isNotEmpty() }
        fun prefixed(of: String, prefix: String) = names(of).map { prefix + it.removePrefix(prefix).trim() }
        val asked = names(TOOLS) + prefixed(SKILL_CATALOGS, SKILLS_PREFIX) + prefixed(MODELS, MODEL_PREFIX) + prefixed(AGENTS, AGENT_PREFIX)
        // Catalogs, models and agents are all named from a sentence the model read, so their case is forgiven alike.
        if (asked.none { one -> LOOSE_PREFIXES.any { one.startsWith(it) } }) return asked.distinct()
        val loose = grantables(agent).filter { it.kind in LOOSE_KINDS }.map { it.name }
        return asked.map { one ->
            if (LOOSE_PREFIXES.any { one.startsWith(it) } && one !in loose) loose.firstOrNull { it.equals(one, ignoreCase = true) } ?: one else one
        }.distinct()
    }

    /** "this tool", "these 3 skill catalogs": what a question says it asks for. */
    private fun what(asking: List<Grantable>): String {
        val kinds = asking.map { it.kind }.toSet()
        val one = asking.size == 1
        return when {
            kinds.none { it in LOOSE_KINDS } -> if (one) "this tool" else "these ${asking.size} tools"
            kinds == setOf(Kind.SKILL_CATALOG) -> if (one) "this skill catalog" else "these ${asking.size} skill catalogs"
            kinds == setOf(Kind.MODEL) -> if (one) "this model to create subagents with" else "these ${asking.size} models to create subagents with"
            kinds == setOf(Kind.AGENT) -> if (one) "this agent to ask" else "these ${asking.size} agents to ask"
            else -> "these ${asking.size} grants"
        }
    }

    private fun asked(agent: Agent, arguments: String, sessionId: Long?): String {
        val conversation = sessionId ?: throw Refused("There is no conversation to ask in, so there is nobody to ask")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
            ?: throw Refused("The arguments were not a JSON object")
        val wanted = wantedIn(agent, args)
        if (wanted.isEmpty()) {
            throw Refused(NAME_THEM)
        }
        if (wanted.size > MOST_AT_ONCE) throw Refused("Ask for at most $MOST_AT_ONCE tools at once")
        val why = args.path(WHY).takeIf { it.isString }?.stringValue()?.trim()?.ifEmpty { null }
            ?: throw Refused("Say in $WHY what you need them for - the person decides on that")
        val load = args.path(LOAD).let { it.isBoolean && it.asBoolean() }
        /*
         * In a Slack conversation the question is only seen where it can be
         * answered: a direct message from somebody who administers the
         * workspace gets buttons. Anywhere else in Slack nobody present can
         * grant it, and a question asked into Orknux would wait unseen - so
         * the agent is sent to ask an administrator instead.
         */
        if (slackRequesters.findById(conversation).isPresent && !canGrantInSlack(agent, conversation)) {
            throw Refused(
                "Nobody in this Slack conversation can give you tools: only a workspace administrator can, and the " +
                    "person who wrote is not one here (or has not linked their Slack account). Offer to ask an " +
                    "administrator with $ESCALATE - the person says yes or no, and the administrators are asked.",
            )
        }

        val grantable = grantables(agent).associateBy { it.name }
        val unknown = wanted.filter { it !in grantable }
        if (unknown.isNotEmpty()) throw Refused(notGrantable(agent, unknown, conversation))
        val asking = wanted.map { grantable.getValue(it) }

        // The same tools asked for again while the first question is open answer the first question.
        val open = requests.findByLlmSessionIdOrderByCreatedAtAscIdAsc(conversation).firstOrNull { request ->
            request.kind == KIND && request.chosen == null && request.subjectId == agent.id &&
                InteractionOptions.ids(request.options).contains(acceptOption(load)) &&
                InteractionItems.decode(request.items).map { it.name }.toSet() == wanted.toSet()
        }
        var postedToSlack = false
        if (open == null) {
            val made = interactions.getObject().ask(
                workspaceId = agent.workspaceId,
                llmSessionId = conversation,
                kind = KIND,
                subjectId = agent.id,
                askedBy = agent.name,
                question = "${agent.name} asks to be given " + what(asking) + " for good" +
                    (if (load) " and loaded now" else "") + ": $why",
                // Whether accepting also loads them rides on the option, so the answer carries it with no column of its own.
                options = listOf(
                    InteractionOption(acceptOption(load), "Accept", "primary"),
                    InteractionOption(REFUSE, "Refuse", "danger"),
                ),
                items = asking.map { InteractionItem(it.name, it.kind.label, it.description) },
            )
            auditRecorder.recordAutomated(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "${agent.name} asked for tools ${wanted.joinToString(", ")}",
                agent.name,
            )
            postedToSlack = askInSlack(agent, conversation, requireNotNull(made.id), made.question, asking, load)
        }
        if (postedToSlack) {
            return mapper.writeValueAsString(
                mapOf(
                    "asked" to wanted,
                    AwaitingPerson.STATUS to AwaitingPerson.PENDING,
                    "note" to "The request is posted in this Slack direct message with Accept and Refuse buttons, for the " +
                        "person - who administers this workspace - to press. You will be told the answer; until then you " +
                        "do not hold these tools. " + watchFor(wanted) + " Then end your turn without writing anything: " +
                        "what you write would be posted under the request.",
                ),
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "asked" to wanted,
                AwaitingPerson.STATUS to AwaitingPerson.PENDING,
                "note" to "The person has been asked in the conversation to accept or refuse. You will be told " +
                    "the answer; until then you do not hold these tools" +
                    (if (load) ", and once accepted they are loaded for you" else "") + ". Tell the person what you " +
                    "asked for and why. " + watchFor(wanted) + " Then carry on without them or end your turn.",
            ),
        )
    }

    /** Whether the Slack direct message this conversation answers is from somebody who administers the workspace. */
    private fun canGrantInSlack(agent: Agent, conversation: Long): Boolean = runCatching {
        val session = llmSessions.getObject().findById(conversation).orElse(null) ?: return false
        privates.directMessageOf(session) ?: return false
        val person = privates.personOf(conversation) ?: return false
        personalAccess.administers(person, agent.workspaceId)
    }.getOrDefault(false)

    /**
     * [ESCALATE]: the agent proposes to ask the workspace's administrators for
     * tools, and the person it is talking to says yes or no - in Slack with a
     * button in their thread, in Orknux on the conversation's card. Yes is what
     * asks the administrators ([escalate]); nothing is granted by either.
     */
    private fun escalated(agent: Agent, arguments: String, sessionId: Long?): String {
        val conversation = sessionId ?: throw Refused("There is no conversation to ask in, so there is nobody to ask")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
            ?: throw Refused("The arguments were not a JSON object")
        val wanted = wantedIn(agent, args)
        if (wanted.isEmpty()) {
            throw Refused(NAME_THEM)
        }
        if (wanted.size > MOST_AT_ONCE) throw Refused("Ask for at most $MOST_AT_ONCE tools at once")
        val why = args.path(WHY).takeIf { it.isString }?.stringValue()?.trim()?.ifEmpty { null }
            ?: throw Refused("Say in $WHY what you need them for - the administrator decides on that")
        val grantable = grantables(agent).associateBy { it.name }
        val unknown = wanted.filter { it !in grantable }
        if (unknown.isNotEmpty()) throw Refused(notGrantable(agent, unknown, conversation))
        val asking = wanted.map { grantable.getValue(it) }
        if (admins(agent.workspaceId).isEmpty()) {
            throw Refused("This workspace has nobody named to administer it but the installation's administrators, and none of them can be told here")
        }

        val question = "Ask an administrator to give ${agent.name} " + what(asking) + "? $why"
        val made = interactions.getObject().ask(
            workspaceId = agent.workspaceId,
            llmSessionId = conversation,
            kind = ESCALATE_KIND,
            subjectId = agent.id,
            askedBy = agent.name,
            question = question,
            options = listOf(InteractionOption(YES, "Yes, ask", "primary"), InteractionOption(NO, "No")),
            items = asking.map { InteractionItem(it.name, it.kind.label, it.description) },
        )
        // A Slack conversation: the question goes into its thread, as buttons for the person who wrote.
        val thread = slackRequesters.findById(conversation).orElse(null)
        val inSlack = thread?.connectionId?.let { connection ->
            runCatching {
                outgoing.getObject().sendBlocks(
                    connection, thread.channel, question,
                    SlackQuestion.namedBlocks(
                        requireNotNull(made.id), question,
                        asking.map { "${it.name} (${it.kind.label})" + (it.description?.let { said -> ": $said" } ?: "") },
                        listOf(Triple(YES, "Yes, ask an administrator", "primary"), Triple(NO, "No", null)),
                    ),
                    thread.threadTs, agent.workspaceId,
                ) is io.mszymanski.orknux.connector.connection.Delivery.Sent
            }.getOrDefault(false)
        } == true
        return mapper.writeValueAsString(
            mapOf(
                "asked" to wanted,
                AwaitingPerson.STATUS to AwaitingPerson.PENDING,
                "note" to (
                    if (inSlack) {
                        "The person is asked in the Slack thread, with a Yes and a No button, whether to ask an administrator. "
                    } else {
                        "The person is asked in the conversation whether to ask an administrator. "
                    }
                    ) + "On yes the workspace's administrators are asked; you will be told what they decide. " +
                    watchFor(wanted) + " Then end your turn without writing anything - what you write would be posted " +
                    "under the question.",
            ),
        )
    }

    /**
     * The person said yes: the grant request itself, put to the workspace's
     * administrators - on their bell (with mail and push where they chose
     * those), linking to the conversation, where its card answers it; and as
     * Accept and Refuse buttons in a direct message from the bot, to each who
     * linked a Slack account. The first to answer decides, as with any request.
     */
    @Transactional
    fun escalate(request: InteractionRequest, by: String): String {
        val agent = request.subjectId?.let { agents.findByIdOrNull(it) } ?: return "the agent is gone"
        val items = InteractionItems.decode(request.items)
        val reason = request.question.substringAfter("? ", "").ifEmpty { request.question }
        val grant = interactions.getObject().ask(
            workspaceId = agent.workspaceId,
            llmSessionId = request.llmSessionId,
            kind = KIND,
            subjectId = agent.id,
            askedBy = agent.name,
            question = "${agent.name} asks to be given " + (if (items.size == 1) "this tool" else "these ${items.size} tools") +
                " for good, for $by: $reason",
            options = listOf(InteractionOption(ACCEPT, "Accept", "primary"), InteractionOption(REFUSE, "Refuse", "danger")),
            items = items,
        )
        val tools = items.joinToString(", ") { it.name }
        val link = "/workspace/${agent.workspaceId}/sessions/${request.llmSessionId}"
        val told = admins(agent.workspaceId)
        told.forEach { admin ->
            runCatching {
                desk.getObject().note(
                    agent.workspaceId, agent.name,
                    "${agent.name} asks you, for $by, to give it $tools: $reason",
                    link,
                    io.mszymanski.orknux.server.issue.NewsReader(io.mszymanski.orknux.server.issue.AssigneeKind.USER, admin),
                )
            }
            slackLinks.findAll().filter { it.userId == admin && it.connectionId != null }.forEach { slack ->
                runCatching {
                    outgoing.getObject().sendBlocks(
                        requireNotNull(slack.connectionId), slack.slackUserId, grant.question,
                        SlackQuestion.namedBlocks(
                            requireNotNull(grant.id), grant.question,
                            items.map { "${it.name} (${it.kind})" + (it.description?.let { said -> ": $said" } ?: "") },
                            listOf(Triple(ACCEPT, "Accept", "primary"), Triple(REFUSE, "Refuse", "danger")),
                        ),
                        null, agent.workspaceId,
                    )
                }
            }
        }
        auditRecorder.recordAutomated(agent.workspaceId, WorkspaceAuditCategory.AGENT, "${agent.name} asked the administrators for tools $tools, for $by", agent.name)
        inbox.post(
            request.llmSessionId,
            io.mszymanski.orknux.server.llm.SessionEventKind.ANSWER,
            "$by agreed to ask an administrator. ${told.size} " + (if (told.size == 1) "administrator was" else "administrators were") +
                " asked to give you $tools; you will be told what they decide. Tell $by it is with the administrators.",
        )
        return "asked ${told.size} " + (if (told.size == 1) "administrator" else "administrators")
    }

    /** The person said no: the agent is told, and nobody is asked. */
    fun notEscalated(request: InteractionRequest, by: String): String {
        inbox.post(
            request.llmSessionId,
            io.mszymanski.orknux.server.llm.SessionEventKind.ANSWER,
            "$by did not want an administrator asked for those tools. Do not ask again; carry on without them.",
        )
        return "not asked"
    }

    /** Who administers [workspaceId] by name or role - not the installation's administrators, who administer every one. */
    private fun admins(workspaceId: Long): List<String> =
        users.findAll().map { it.username }.filter { personalAccess.administers(it, workspaceId) }

    /**
     * Puts the request into the Slack direct message this conversation
     * answers, as Accept and Refuse buttons - only where the person who wrote
     * administers the workspace, since a grant is an administrator's to give
     * and a direct message is that person and the bot. False where it was not
     * posted, and the request waits in Orknux as it always did.
     */
    private fun askInSlack(agent: Agent, conversation: Long, requestId: Long, question: String, asking: List<Grantable>, load: Boolean): Boolean {
        return runCatching {
            val session = llmSessions.getObject().findById(conversation).orElse(null) ?: return false
            val direct = privates.directMessageOf(session) ?: return false
            val person = privates.personOf(conversation) ?: return false
            if (!personalAccess.administers(person, agent.workspaceId)) return false
            val connection = direct.connectionId ?: return false
            val blocks = SlackQuestion.namedBlocks(
                requestId,
                question,
                asking.map { "${it.name} (${it.kind.label})" + (it.description?.let { said -> ": $said" } ?: "") },
                listOf(Triple(acceptOption(load), "Accept", "primary"), Triple(REFUSE, "Refuse", "danger")),
            )
            outgoing.getObject().sendBlocks(connection, direct.channel, question, blocks, direct.threadTs, agent.workspaceId) is
                io.mszymanski.orknux.connector.connection.Delivery.Sent
        }.getOrDefault(false)
    }

    /**
     * Writes [granting] to [agent], for good: a revision of what it was, the
     * lists its page edits, its stamp, the conversation's frame told, and an
     * audit line per kind saying [where] it was asked. The one place a grant
     * is written - a chat's tools_request and a task's box approval both come
     * here, so the two cannot write a box differently.
     */
    private fun write(agent: Agent, granting: List<Grantable>, by: String, session: Long?, where: String) {
        // What it is about to stop being: a grant is a change to the agent like any save on its page.
        val wasRevisionId = frames.currentRevisionId(agent.id)
        revisions.saved(agent)
        granting.forEach { one ->
            when (one.kind) {
                Kind.BUILT_IN ->
                    if (BuiltInTools.reaches(one.name)) agent.tools.add(one.name) else agent.hiddenTools.remove(one.name)
                Kind.WORKSPACE_TOOL, Kind.PLUGIN_TOOL -> agent.tools.add(one.name)
                Kind.MCP_SERVER -> agent.mcpServers.add(one.name)
                Kind.ORKNUX -> {
                    agent.orknuxAccess = true
                    // Marked as a new agent starts with them - at Offer, see BuiltInTools.startsOffered - each switched on its page.
                    builtIns.orknuxNames()
                        .filter { it !in agent.hiddenTools && it !in agent.requiredTools && !BuiltInTools.startsOffered(it) }
                        .forEach { agent.requiredTools.add(it) }
                }
                Kind.CONNECTION -> one.connectionId?.let { agent.connections.add(it) }
                Kind.BOX -> one.boxLabel?.let { agent.boxLabels = agent.boxLabels + it }
                Kind.SKILL_CATALOG -> one.catalog?.let { if (it !in agent.skillCatalogs) agent.skillCatalogs.add(it) }
                Kind.MODEL -> one.modelId?.let { if (it !in agent.creatableModelIds) agent.creatableModelIds.add(it) }
                Kind.AGENT -> one.agentId?.let { if (it !in agent.agents) agent.agents.add(it) }
            }
        }
        val was = agent.lastModifiedAt
        agent.lastModifiedAt = OffsetDateTime.now()
        agent.lastModifiedBy = by
        agents.save(agent)
        /*
         * Granted from inside the conversation, so the conversation keeps
         * its system turn and tool array: the next turn says what is new
         * and the agent calls it through tool_run, where a new frame would
         * have the provider read the whole conversation again - 167,792
         * tokens, and minutes, in the session that showed it.
         */
        frames.absorb(session, agent.id, was, agent.lastModifiedAt, wasRevisionId)
        val toolsGranted = granting.filter { it.kind !in LOOSE_KINDS }
        if (toolsGranted.isNotEmpty()) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} granted tools ${toolsGranted.joinToString(", ") { it.name }} ($where)",
            )
        }
        // Worded as the agent's page words the same change.
        granting.mapNotNull { it.catalog }.forEach { catalog ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} given skill catalog $catalog ($where)",
            )
        }
        granting.filter { it.kind == Kind.MODEL }.forEach { model ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} may create agents with model ${model.name.removePrefix(MODEL_PREFIX)} ($where)",
            )
        }
        granting.filter { it.kind == Kind.AGENT }.forEach { other ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} may ask agent ${other.name.removePrefix(AGENT_PREFIX)} ($where)",
            )
        }
    }

    /**
     * Gives [agentId] the boxes labelled [label] for good, as accepting a
     * chat's tools_request for `box:<label>` does - the box a task asked for
     * with task_request_permission. A task was approved a box and its agent
     * was not, so the next chat on its session, and every later task, asked
     * again. False where there is nothing to write: the agent holds the label
     * already, no box carries it, or it is Blocked.
     */
    @Transactional
    fun grantBox(agentId: Long, label: String, by: String, session: Long?): Boolean {
        val agent = agents.findByIdOrNull(agentId) ?: return false
        val box = grantables(agent).firstOrNull { it.kind == Kind.BOX && it.boxLabel.equals(label, ignoreCase = true) } ?: return false
        write(agent, listOf(box), by, session, "approved in a task")
        return true
    }

    /**
     * Writes the tools of [request] to the agent it is about, for good, and
     * tells the agent. Whatever is no longer grantable - removed since, or
     * granted some other way - is left out and said.
     */
    @Transactional
    fun accept(request: InteractionRequest, by: String, load: Boolean = false): String {
        val agent = request.subjectId?.let { agents.findByIdOrNull(it) }
            ?: throw AgentNotFoundException(request.subjectId ?: 0)
        val wanted = InteractionItems.decode(request.items).map { it.name }
        val grantable = grantables(agent).associateBy { it.name }
        val granting = wanted.mapNotNull { grantable[it] }
        val gone = wanted.filter { it !in grantable }
        /*
         * A skill catalog is a change to the agent's settings, so only somebody
         * who may make that change on its page may make it here - said in
         * words, and the question left open for somebody who may. In Slack the
         * answer arrives as the linked administrator, who may.
         */
        if (granting.any { it.kind == Kind.SKILL_CATALOG } && !mayChange(agent)) {
            throw SkillCatalogGrantForbiddenException(agent.name)
        }
        // And so are its subagents' models and the agents it may ask, by the same rule.
        if (granting.any { it.kind == Kind.MODEL || it.kind == Kind.AGENT } && !mayChange(agent)) {
            throw SubagentGrantForbiddenException(agent.name)
        }

        if (granting.isNotEmpty()) write(agent, granting, by, request.llmSessionId, "asked in chat")
        val names = granting.joinToString(", ") { it.name }
        /*
         * And loaded into this conversation, where the agent asked for that:
         * the names written where tool_load writes what it finds, so the next
         * round declares them without a load of its own. An MCP server's tools
         * are named by the server and not known here, so those are left to load.
         */
        val loaded = if (load && granting.isNotEmpty()) {
            val loading = granting.flatMap { one ->
                when (one.kind) {
                    // Nothing to load: a connection or a box is what a tool reaches, not a tool.
                    Kind.MCP_SERVER, Kind.CONNECTION, Kind.BOX, Kind.SKILL_CATALOG, Kind.MODEL, Kind.AGENT -> emptyList()
                    Kind.ORKNUX -> builtIns.orknuxNames()
                    else -> listOf(one.name)
                }
            }
            recorder.toolsFound(request.llmSessionId, recorder.toolsFound(request.llmSessionId) + loading)
            granting.filter { it.kind !in NOTHING_TO_LOAD }.map { it.name }
        } else {
            emptyList()
        }
        inbox.post(
            request.llmSessionId,
            SessionEventKind.ANSWER,
            buildString {
                if (granting.isNotEmpty()) append(granted(by, granting, loaded, agent.workspaceId))
                if (gone.isNotEmpty()) {
                    if (isNotEmpty()) append(" ")
                    append("${gone.joinToString(", ")} could not be granted: you hold it already, or it is gone.")
                }
            },
        )
        return when {
            granting.isEmpty() -> "Nothing left to grant"
            gone.isEmpty() -> "Granted - $names"
            else -> "Granted - $names (not ${gone.joinToString(", ")})"
        }
    }

    /**
     * What the agent is told of a grant. Session 910 was told its tools were
     * "yours from your next turn", called tool_load in the same turn, was
     * answered that it had no such tool, and told the person they had not
     * arrived. They are callable at once now - through [ToolRun], since the
     * array does not move inside a turn - and this says so, with the call's
     * shape; how each is called follows in the conversation, and the next turn
     * says it again. Every tool named here is read off its declaration.
     */
    private fun granted(by: String, granting: List<Grantable>, loaded: List<String>, workspaceId: Long): String = buildString {
        append("$by granted you ${granting.joinToString(", ") { it.name }} for good.")
        val callable = granting.filter { it.kind in NAMED }.map { it.name }
        val families = granting.filter { it.kind == Kind.MCP_SERVER || it.kind == Kind.ORKNUX }.map { it.name }
        if (callable.isNotEmpty() || families.isNotEmpty()) {
            append(" ")
            append(
                when {
                    callable.isEmpty() -> "The tools that come with ${families.joinToString(", ")} are"
                    callable.size == 1 -> "${callable.single()} is"
                    else -> "They are"
                },
            )
            append(" yours to call now, in this turn, through ").append(ToolRun.NAME).append(" - as ")
            append(ToolRun.NAME).append(" with {\"").append(ToolRun.TOOL).append("\": \"")
            append(callable.firstOrNull() ?: "the tool's name").append("\", \"").append(ToolRun.ARGUMENTS)
            append("\": {...its arguments...}} - and how each is called follows. From your next turn you are ")
            append("told again how each is called.")
            if (callable.isNotEmpty() && families.isNotEmpty()) {
                append(" So are the tools that come with ${families.joinToString(", ")}.")
            }
        }
        if (loaded.isNotEmpty()) {
            append(" ${loaded.joinToString(", ")} ${if (loaded.size == 1) "is" else "are"} loaded already.")
        }
        // A catalog is pages rather than tools: read with skill_load, now, and listed by skill_list.
        granting.filter { it.kind == Kind.SKILL_CATALOG }.forEach { one ->
            val catalog = one.catalog ?: return@forEach
            val inside = skillsIn(workspaceId, catalog)
            append(" The skills in catalog $catalog are yours now")
            if (inside.isNotEmpty()) {
                append(" - ").append(inside.joinToString(", ") { it.key })
                append(": load one with skill_load, as skill_load with {\"name\": \"").append(inside.first().key).append("\"}")
            }
            append(". skill_list lists them with the rest of yours.")
        }
        /*
         * A model or an agent is not a tool either, but what one takes: said
         * with the call, and through tool_run where the tool was not in the
         * array the conversation started with - an agent that could create
         * nobody before was never handed agent_create.
         */
        granting.filter { it.kind == Kind.MODEL }.takeIf { it.isNotEmpty() }?.let { given ->
            append(" You may create agents with ")
            append(given.joinToString(", ") { "${it.name.removePrefix(MODEL_PREFIX)} (${TemporaryAgentTools.CREATE} with {\"modelId\": ${it.modelId}})" })
            append(" now - through ${ToolRun.NAME} if ${TemporaryAgentTools.CREATE} is not among the tools you were given.")
        }
        granting.filter { it.kind == Kind.AGENT }.takeIf { it.isNotEmpty() }?.let { given ->
            val first = given.first().name.removePrefix(AGENT_PREFIX)
            append(" You may ask ${given.joinToString(", ") { it.name.removePrefix(AGENT_PREFIX) }} now, with ${AgentRunTools.ASK}")
            append(" - as ${AgentRunTools.ASK} with {\"${AgentRunTools.AGENT}\": \"$first\", \"${AgentRunTools.QUESTION}\": \"...\"},")
            append(" through ${ToolRun.NAME} if ${AgentRunTools.ASK} is not among the tools you were given.")
        }
        // Read last, it was answered as if it were the message: what the person had asked meanwhile went unanswered. #161.
        append(" This is a note, not what the person said: anything they asked that you have not answered yet still wants its answer.")
    }

    /** Says no, and tells the agent, which then knows to carry on without them. */
    @Transactional
    fun refuse(request: InteractionRequest, by: String): String {
        val names = InteractionItems.decode(request.items).joinToString(", ") { it.name }
        inbox.post(
            request.llmSessionId,
            SessionEventKind.ANSWER,
            "$by refused to give you $names. Carry on without them, or tell the person what you cannot do instead.",
        )
        auditRecorder.record(
            request.workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Tools $names refused to ${request.askedBy ?: "an agent"}",
        )
        return "Refused"
    }

    /**
     * Why each of [names] cannot be asked for, by what the agent has of it.
     *
     * Session 896: a Qwen agent under a tool limit asked to be granted
     * slack_post, which it carried, and skill_list, which it held behind the
     * tool search, and was told both were "not something you could be granted -
     * either you already hold it, or it does not exist here". Which of the two
     * was left for it to work out, and it could not. So a name it carries this
     * turn is said to be one, to call; a name it holds behind the search is
     * said to be one, to load; and only a name it has nowhere is pointed at
     * [LIST]. Carried is what the conversation's frame sends - the array the
     * model reads - and held is the offering the round is built from, with the
     * built-ins the round lends.
     */
    private fun notGrantable(agent: Agent, asked: List<String>, conversation: Long): String {
        /*
         * A catalog first, said as a catalog: held already, its skills are in
         * skill_list; otherwise there is none of that name it could be given.
         */
        val catalogs = asked.filter { it.startsWith(SKILLS_PREFIX) }.map { it.removePrefix(SKILLS_PREFIX) }
        val catalogSaid = catalogs.takeIf { it.isNotEmpty() }?.let { named ->
            val (held, none) = named.partition { one -> agent.skillCatalogs.any { it.equals(one, ignoreCase = true) } }
            listOfNotNull(
                held.takeIf { it.isNotEmpty() }?.let {
                    "You already hold the skill catalog ${it.joinToString(", ")}: skill_list lists its skills, and skill_load reads one."
                },
                none.takeIf { it.isNotEmpty() }?.let {
                    "There is no skill catalog called ${it.joinToString(", ")} that you could be given here. $LIST names the ones you could."
                },
            ).joinToString(" ")
        }
        val subagentSaid = subagentsNotGrantable(agent, asked)
        val names = asked.filterNot { one -> LOOSE_PREFIXES.any { one.startsWith(it) } }
        if (names.isEmpty()) return listOfNotNull(catalogSaid, subagentSaid).joinToString(" ")
        return listOfNotNull(catalogSaid, subagentSaid, toolsNotGrantable(agent, names, conversation)).joinToString(" ")
    }

    /** A model or an agent that cannot be asked for, said as which: held already, itself, or none of that name here. */
    private fun subagentsNotGrantable(agent: Agent, asked: List<String>): String? {
        val wantedModels = asked.filter { it.startsWith(MODEL_PREFIX) }.map { it.removePrefix(MODEL_PREFIX) }
        val wantedAgents = asked.filter { it.startsWith(AGENT_PREFIX) }.map { it.removePrefix(AGENT_PREFIX) }
        if (wantedModels.isEmpty() && wantedAgents.isEmpty()) return null
        val heldModels = agent.creatableModelIds.mapNotNull { models.model(it)?.name }
        val heldAgents = agent.agents.mapNotNull { agents.findByIdOrNull(it)?.name }
        val (modelsHeld, modelsNone) = wantedModels.partition { one -> heldModels.any { it.equals(one, ignoreCase = true) } }
        val (itself, others) = wantedAgents.partition { it.equals(agent.name, ignoreCase = true) }
        val (agentsHeld, agentsNone) = others.partition { one -> heldAgents.any { it.equals(one, ignoreCase = true) } }
        return listOfNotNull(
            modelsHeld.takeIf { it.isNotEmpty() }?.let {
                "You may already create agents with ${it.joinToString(", ")}: ${TemporaryAgentTools.CREATE} takes ${if (it.size == 1) "it" else "them"}."
            },
            modelsNone.takeIf { it.isNotEmpty() }?.let {
                "There is no chat model called ${it.joinToString(", ")} that you could be given here. $LIST names the ones you could."
            },
            itself.takeIf { it.isNotEmpty() }?.let { "You cannot be given yourself to ask." },
            agentsHeld.takeIf { it.isNotEmpty() }?.let {
                "You may already ask ${it.joinToString(", ")}: call ${AgentRunTools.ASK}."
            },
            agentsNone.takeIf { it.isNotEmpty() }?.let {
                "There is no agent called ${it.joinToString(", ")} that you could be given to ask here. $LIST names the ones you could."
            },
        ).joinToString(" ")
    }

    private fun toolsNotGrantable(agent: Agent, names: List<String>, conversation: Long): String {
        val offering = offerings.getObject().offeringFor(agent, session = conversation)
        val lendable = BuiltInTools.GRANTED.filter { BuiltInTools.granted(agent, it) }
        val frame = frames.read(conversation)?.takeIf { it.agentId == agent.id }
        val carried = frame?.tools?.map { it.name }?.toSet()
            ?: (offering.core.map { it.name } + lendable.filter { BuiltInTools.carried(agent, it) }).toSet()
        // Loaded with the finder where the frame has one; where every tool went up front, a grant since is called through tool_run.
        val finding = frame?.hunting ?: true
        val held = carried + offering.core.map { it.name } + offering.searchable.map { it.name } + lendable
        val have = names.filter { it in carried }
        val behind = names.filter { it !in carried && it in held }
        val nowhere = names.filter { it !in held }
        fun them(of: List<String>, one: String, many: String) = if (of.size == 1) one else many
        return listOfNotNull(
            have.takeIf { it.isNotEmpty() }?.let {
                "You already have ${it.joinToString(", ")}: call ${them(it, "it", "them")}."
            },
            behind.takeIf { it.isNotEmpty() }?.let {
                if (finding) {
                    "You already hold ${it.joinToString(", ")}: load ${them(it, "it", "them")} with ${ToolSearchTools.FIND}."
                } else {
                    "You already hold ${it.joinToString(", ")}: call ${them(it, "it", "them")} with ${ToolRun.NAME}, " +
                        "giving the name and the arguments."
                }
            },
            nowhere.takeIf { it.isNotEmpty() }?.let {
                "${it.joinToString(", ")} ${them(it, "is", "are")} not something you could be granted - " +
                    "${them(it, "it does", "they do")} not exist here. $LIST says what you could be given."
            },
        ).joinToString(" ")
    }

    /**
     * Whether whoever is answering may change [agent]'s settings: what its page
     * asks of somebody saving it, or - answering from Slack, as the linked
     * person - that they administer its workspace.
     */
    private fun mayChange(agent: Agent): Boolean {
        val person = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.name
        return access.canSee(agent.workspaceId) || (person != null && personalAccess.administers(person, agent.workspaceId))
    }

    /**
     * The watch an agent is told to keep after asking: a watcher on [LIST], so the
     * work goes on as soon as somebody grants what it asked for, rather than only
     * if the answer finds its way back to a conversation that has gone quiet.
     */
    private fun watchFor(wanted: List<String>): String {
        val every = tuning[io.mszymanski.orknux.server.tuning.Tunable.GRANT_WATCH_EVERY_MINUTES]
        val hours = tuning[io.mszymanski.orknux.server.tuning.Tunable.GRANT_WATCH_HOURS]
        return "Before you end your turn, set a watcher with ${io.mszymanski.orknux.server.watcher.WatcherTools.SET} (load the " +
            "Watchers skill first) that calls $LIST every $every minutes, for up to $hours hours, and matches once " +
            "${wanted.joinToString(", ")} ${if (wanted.size == 1) "is" else "are"} no longer listed there - granted. When it " +
            "matches, carry on with what was asked and say so in this conversation; if it gives up, say there that nobody " +
            "granted it and who can. Where you have no ${io.mszymanski.orknux.server.watcher.WatcherTools.SET}, say that you " +
            "will need to be asked again once it is granted."
    }

    private fun refuse(message: String): String = mapper.writeValueAsString(mapOf("error" to message))

    private class Refused(override val message: String) : RuntimeException(message)

    /** A description's first sentence, which is what a line in a list has room for. */
    private fun line(text: String?): String? =
        text?.trim()?.ifEmpty { null }?.let { whole ->
            val end = whole.indexOf(". ")
            (if (end in 1 until FIRST_SENTENCE) whole.substring(0, end + 1) else whole).take(FIRST_SENTENCE)
        }

    companion object {
        const val LIST = "tools_ungranted"
        const val ASK = "tools_request"
        /** Asking the person whether to ask the workspace's administrators for tools; see [escalated]. */
        const val ESCALATE = "tools_request_admin"

        /** The person's yes or no to [ESCALATE], answered by [AdminToolEscalations]. */
        const val ESCALATE_KIND = "agent.tools.admin"
        const val YES = "yes"
        const val NO = "no"

        /** The kind of [InteractionRequest] these ask, answered by [ToolGrantRequests]. */
        const val KIND = "agent.tools"
        const val ACCEPT = "accept"
        /** Accept, where the agent asked for the tools to be loaded as well. */
        const val ACCEPT_AND_LOAD = "accept-load"
        const val REFUSE = "refuse"

        /** The request's parameters, named once so no description spells them twice. */
        const val TOOLS = "tools"
        const val WHY = "why"
        const val LOAD = "load"

        fun acceptOption(load: Boolean) = if (load) ACCEPT_AND_LOAD else ACCEPT

        /** What [Kind.ORKNUX] is asked for by. */
        const val ORKNUX = "orknux"

        /** What a [Kind.BOX] is asked for by, before its label: a label may be any word, a tool's name included. */
        const val BOX_PREFIX = "box:"

        /** What a [Kind.SKILL_CATALOG] is asked for by in [TOOLS], before its name: a catalog may be named like a tool. */
        const val SKILLS_PREFIX = "skills:"

        /** The request's parameter naming skill catalogs, without [SKILLS_PREFIX]. */
        const val SKILL_CATALOGS = "skillCatalogs"

        /** What a [Kind.MODEL] is asked for by in [TOOLS], before the model's name. */
        const val MODEL_PREFIX = "model:"

        /** The request's parameter naming models to create subagents with, without [MODEL_PREFIX]. */
        const val MODELS = "models"

        /** What a [Kind.AGENT] is asked for by in [TOOLS], before the agent's name. */
        const val AGENT_PREFIX = "agent:"

        /** The request's parameter naming agents to ask, without [AGENT_PREFIX]. */
        const val AGENTS = "agents"

        /** The kinds named by a prefix and a name a model read in a sentence, so matched without regard to case. */
        private val LOOSE_KINDS = setOf(Kind.SKILL_CATALOG, Kind.MODEL, Kind.AGENT)
        private val LOOSE_PREFIXES = listOf(SKILLS_PREFIX, MODEL_PREFIX, AGENT_PREFIX)

        private const val NAME_THEM = "Name the tools you want in $TOOLS, the skill catalogs in $SKILL_CATALOGS, the models to " +
            "create subagents with in $MODELS or the agents to ask in $AGENTS - $LIST says which you could be given"

        /** How many of a catalog's skills its line names before saying how many more. */
        private const val MOST_SKILLS_SAID = 12

        private val NOTHING_TO_LOAD = setOf(Kind.MCP_SERVER, Kind.CONNECTION, Kind.BOX, Kind.SKILL_CATALOG, Kind.MODEL, Kind.AGENT)

        /** The kinds whose name is the name of the one tool granted, and so what a call names. */
        private val NAMED = setOf(Kind.BUILT_IN, Kind.WORKSPACE_TOOL, Kind.PLUGIN_TOOL)

        /** How many tools one question may carry: a person reads every one before saying yes. */
        private const val MOST_AT_ONCE = 20
        private const val FIRST_SENTENCE = 200

        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                name = LIST,
                readOnly = true,
                description = "Lists the tools you could be given and have not been: built-in tools switched off " +
                    "for you, this workspace's tools, plugins' tools, MCP servers, Orknux access, the " +
                    "workspace's connections a tool reaches a service through, boxes - sandboxes to run " +
                    "commands in - skill catalogs (named $SKILLS_PREFIX and the catalog, with the skills in " +
                    "each), models you could create subagents with (named $MODEL_PREFIX and the model) and agents " +
                    "you could ask (named $AGENT_PREFIX and the agent), each with its kind and what it does. Use it " +
                    "when a task needs something you do not hold, a tool says it may not use a connection, you need " +
                    "a box to run code in, somebody names a skill you do not have, or you want a subagent on a model " +
                    "or another agent's help, before telling the person you cannot do it; then ask for what you need " +
                    "with $ASK.",
                summary = "list the tools you could be given and do not hold",
            ),
            ToolSpec(
                name = ASK,
                description = "Asks the person, in this conversation, to give you tools for good - names from " +
                    "$LIST, and why you need them. They are shown each tool and choose Accept or Refuse; nothing " +
                    "is granted until they accept. The answer reaches you later, so after asking tell the person " +
                    "what you asked for and why, and carry on without the tools or end your turn. Ask only for " +
                    "what the task in front of you needs. With $LOAD true, accepted tools are also loaded for you, " +
                    "as ${ToolSearchTools.FIND} would, so you can call them without loading them yourself. A skill " +
                    "catalog is asked for the same way, by its name in $SKILL_CATALOGS: accepted, its skills are " +
                    "yours to read with skill_load. So is a model to create subagents with, by its name in $MODELS " +
                    "(accepted, ${TemporaryAgentTools.CREATE} takes it), and an agent to ask, by its name in " +
                    "$AGENTS (accepted, ${AgentRunTools.ASK} reaches it).",
                parameters = listOf(
                    ToolParameterSpec(
                        name = TOOLS,
                        description = "The names to ask for, exactly as $LIST gives them. Leave it out when you ask only " +
                            "for skill catalogs, models or agents.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = SKILL_CATALOGS,
                        description = "Skill catalogs to ask for, by name - the catalog a skill you were told you " +
                            "lack is in, or one $LIST names after $SKILLS_PREFIX.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = MODELS,
                        description = "Models to be let create subagents with, by name - one $LIST names after $MODEL_PREFIX.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = AGENTS,
                        description = "Agents of this workspace to be let ask, by name - one $LIST names after $AGENT_PREFIX.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = WHY,
                        description = "One sentence on what you need them for, which the person reads before deciding.",
                        required = true,
                    ),
                    ToolParameterSpec(
                        name = LOAD,
                        description = "Whether accepted tools are also loaded into this conversation at once. False if left out.",
                        schema = mapOf("type" to "boolean"),
                    ),
                ),
                summary = "ask the person to give you tools you do not hold",
            ),
            ToolSpec(
                name = ESCALATE,
                description = "Offers the person to ask this workspace's administrators to give you tools - for when " +
                    "the person cannot give them, as $ASK says in a Slack conversation. The person is shown a Yes and a No " +
                    "(in Slack, as buttons in the thread); on Yes the administrators are asked - on their bell, and in a " +
                    "Slack direct message where they linked one - and the first of them to answer decides. You are told " +
                    "the person's answer and later the administrators'. Use it when a task needs something you do not " +
                    "hold, instead of saying you cannot do it.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = TOOLS,
                        description = "The names to ask for, exactly as $LIST gives them. Leave it out when you ask only " +
                            "for skill catalogs, models or agents.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = SKILL_CATALOGS,
                        description = "Skill catalogs to ask for, by name.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = MODELS,
                        description = "Models to be let create subagents with, by name.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = AGENTS,
                        description = "Agents of this workspace to be let ask, by name.",
                        required = false,
                        schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                    ),
                    ToolParameterSpec(
                        name = WHY,
                        description = "One sentence on what you need them for, which the person and then the administrator read.",
                        required = true,
                    ),
                ),
                summary = "offer to ask an administrator for tools you do not hold",
            ),
        )
    }
}

/** The person's yes or no to asking an administrator, [GrantRequestTools.ESCALATE]. */
@Component
class AdminToolEscalations(private val grants: GrantRequestTools) : InteractionHandler {
    override val kind = GrantRequestTools.ESCALATE_KIND

    override fun answered(request: InteractionRequest, option: String, by: String): String = when (option) {
        GrantRequestTools.YES -> grants.escalate(request, by)
        else -> grants.notEscalated(request, by)
    }
}

/** The questions [GrantRequestTools] asks: may this agent have these tools. */
@Component
class ToolGrantRequests(private val grants: GrantRequestTools) : InteractionHandler {
    override val kind = GrantRequestTools.KIND

    override fun answered(request: InteractionRequest, option: String, by: String): String = when (option) {
        GrantRequestTools.ACCEPT -> grants.accept(request, by)
        GrantRequestTools.ACCEPT_AND_LOAD -> grants.accept(request, by, load = true)
        else -> grants.refuse(request, by)
    }
}

/** A skill catalog asked for in a chat, accepted by somebody who may not change the agent. */
class SkillCatalogGrantForbiddenException(val agent: String) :
    RuntimeException(
        "You may not change $agent's settings, so you cannot give it a skill catalog. Somebody who may change it can " +
            "accept this, or add the catalog under Skills on its settings page.",
    ),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("agent" to agent)
}

/** A model for subagents or an agent to ask, asked for in a chat, accepted by somebody who may not change the agent. */
class SubagentGrantForbiddenException(val agent: String) :
    RuntimeException(
        "You may not change $agent's settings, so you cannot give it models to create subagents with or agents to ask. " +
            "Somebody who may change it can accept this, or add them on its settings page.",
    ),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("agent" to agent)
}

@Component
class SkillCatalogGrantExceptionResolver : org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(
        exception: Throwable,
        environment: graphql.schema.DataFetchingEnvironment,
    ): graphql.GraphQLError? = when (exception) {
        is SkillCatalogGrantForbiddenException, is SubagentGrantForbiddenException ->
            io.mszymanski.orknux.server.graphql.refused(exception, org.springframework.graphql.execution.ErrorType.FORBIDDEN, environment)
        else -> null
    }
}
