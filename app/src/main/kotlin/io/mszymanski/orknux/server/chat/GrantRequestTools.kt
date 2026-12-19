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
 * rather than of what to call, and stay the page's.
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
    /** Which conversations are a task's, where asking goes through the task instead; see [offered]. */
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
    private val slackLinks: io.mszymanski.orknux.server.slack.SlackLinkRepository,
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
    }

    /** One thing an agent could be granted and is not. */
    data class Grantable(
        val name: String,
        val kind: Kind,
        val description: String?,
        val connectionId: Long? = null,
        /** For a [Kind.BOX], the label granted, which [name] is said with a prefix of. */
        val boxLabel: String? = null,
    )

    /** Read once: the built-ins and what the model is told about them are fixed for a release. */
    private val summaryByName: Map<String, String> by lazy { summaries.summaries() }

    /**
     * Whether these are offered in [session]. Not in a task's: a task asks with
     * its own `task_request_permission`, which parks the task, tells whoever
     * asked for it and grants to the task alone. Offered there too, a model
     * asked the person in a conversation nobody is in, the task never stopped,
     * and it waited for an answer that could not come.
     */
    fun offered(agent: Agent, session: Long? = null): Boolean =
        agent.mayAskForTools && (session == null || tasks.findFirstBySessionId(session) == null)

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
        }
    }

    fun run(agent: Agent, name: String, arguments: String, sessionId: Long?): String = try {
        // Asked of the switch now, as the box tools ask of their grant.
        val fresh = agent.id?.let { agents.findByIdOrNull(it) } ?: agent
        if (!fresh.mayAskForTools) {
            refuse("This agent may not ask for more tools; a person switched that off on its page")
        } else if (!offered(fresh, sessionId)) {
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

    private fun asked(agent: Agent, arguments: String, sessionId: Long?): String {
        val conversation = sessionId ?: throw Refused("There is no conversation to ask in, so there is nobody to ask")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
            ?: throw Refused("The arguments were not a JSON object")
        val wanted = args.path(TOOLS).let { node ->
            if (node.isArray) node.values().mapNotNull { if (it.isString) it.stringValue().trim() else null } else emptyList()
        }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) throw Refused("Name the tools you want in $TOOLS - $LIST says which you could be given")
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
                question = "${agent.name} asks to be given " +
                    (if (asking.size == 1) "this tool" else "these ${asking.size} tools") + " for good" +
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
                        "do not hold these tools. End your turn now without writing anything: what you write would be " +
                        "posted under the request.",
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
                    "asked for and why, then carry on without them or end your turn.",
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
        val wanted = args.path(TOOLS).let { node ->
            if (node.isArray) node.values().mapNotNull { if (it.isString) it.stringValue().trim() else null } else emptyList()
        }.filter { it.isNotEmpty() }.distinct()
        if (wanted.isEmpty()) throw Refused("Name the tools you want in $TOOLS - $LIST says which you could be given")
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

        val question = "Ask an administrator to give ${agent.name} " +
            (if (asking.size == 1) "this tool" else "these ${asking.size} tools") + "? $why"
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
                    ) + "On yes the workspace's administrators are asked; you will be told what they decide. End your " +
                    "turn now without writing anything - what you write would be posted under the question.",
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

        if (granting.isNotEmpty()) {
            // What it is about to stop being: a grant is a change to the agent like any save on its page.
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
            frames.absorb(request.llmSessionId, agent.id, was, agent.lastModifiedAt)
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} granted tools ${granting.joinToString(", ") { it.name }} (asked in chat)",
            )
        }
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
                    Kind.MCP_SERVER, Kind.CONNECTION, Kind.BOX -> emptyList()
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
                if (granting.isNotEmpty()) append(granted(by, granting, loaded))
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
    private fun granted(by: String, granting: List<Grantable>, loaded: List<String>): String = buildString {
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
    private fun notGrantable(agent: Agent, names: List<String>, conversation: Long): String {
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

        private val NOTHING_TO_LOAD = setOf(Kind.MCP_SERVER, Kind.CONNECTION, Kind.BOX)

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
                    "workspace's connections a tool reaches a service through, and boxes - sandboxes to run " +
                    "commands in - each with its kind and what it does. Use it when a task needs something you do " +
                    "not hold, a tool says it may not use a connection, or you need a box to run code in, before " +
                    "telling the person you cannot do it; then ask for what you need with $ASK.",
                summary = "list the tools you could be given and do not hold",
            ),
            ToolSpec(
                name = ASK,
                description = "Asks the person, in this conversation, to give you tools for good - names from " +
                    "$LIST, and why you need them. They are shown each tool and choose Accept or Refuse; nothing " +
                    "is granted until they accept. The answer reaches you later, so after asking tell the person " +
                    "what you asked for and why, and carry on without the tools or end your turn. Ask only for " +
                    "what the task in front of you needs. With $LOAD true, accepted tools are also loaded for you, " +
                    "as ${ToolSearchTools.FIND} would, so you can call them without loading them yourself.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = TOOLS,
                        description = "The names to ask for, exactly as $LIST gives them.",
                        required = true,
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
                        description = "The names to ask for, exactly as $LIST gives them.",
                        required = true,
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
