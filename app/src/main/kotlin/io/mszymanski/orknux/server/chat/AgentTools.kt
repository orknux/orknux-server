package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.action.FunctionParam
import io.mszymanski.orknux.server.action.ValueType
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.McpToolCaller
import io.mszymanski.orknux.server.agent.SkillTool
import io.mszymanski.orknux.server.agent.PluginToolCaller
import io.mszymanski.orknux.server.agent.WorkspaceToolCaller
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.memory.MemoryTool
import io.mszymanski.orknux.server.workflow.SavedArtifacts
import io.mszymanski.orknux.workflow.script.PluginCrypto
import io.mszymanski.orknux.server.memory.ToolDescriptor
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * What an agent may call, and what happens when it does.
 *
 * One place that knows every built-in, so the model is offered exactly what will
 * run: a tool declared but not implemented is a model told it can do something
 * it cannot, and it will believe you.
 *
 * What is offered depends on the agent. Memory appears only for an agent granted
 * catalogs, and skills only for an agent granted those — an agent given nothing
 * is handed no tools at all rather than tools that answer "nothing here", which
 * is a round trip spent to learn what the grant already said.
 */
@Service
class AgentTools(
    /** Whose own conversation a session is, for their private memories (Orknux Personal). */
    private val privates: io.mszymanski.orknux.server.personal.PrivateConversations,
    /** A person's own MCP servers, for their own conversations (Orknux Personal). */
    private val personalMcp: io.mszymanski.orknux.server.personal.PersonalMcpServers,
    /** Where this installation is, for the one answer that carries a link. */
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    private val skills: SkillTool,
    /** Whether a document is the thing it claims to be. Issue #416. */
    private val validator: FormatValidator,
    /** What Orknux can do itself: making a document, drawing a chart. Issue #501. */
    private val embedded: io.mszymanski.orknux.server.embedded.EmbeddedCapabilities,
    private val memories: MemoryTool,
    private val workspaceTools: WorkspaceToolCaller,
    private val pluginTools: PluginToolCaller,
    private val mcpTools: McpToolCaller,
    private val orknux: OrknuxTools,
    /** The sandboxes, for an agent granted a box label; see [io.mszymanski.orknux.server.box.BoxTools]. */
    private val boxes: io.mszymanski.orknux.server.box.BoxTools,
    private val variables: io.mszymanski.orknux.server.variable.VariableTools,
    /** What lets an agent find a connection id it was granted; see [ConnectionTools]. */
    private val connectionTools: ConnectionTools,
    /** How the workspace's MCP servers are doing, whatever this agent holds; see [McpStatusTools]. */
    private val mcpStatus: McpStatusTools,
    /** What lets an agent put a question to another; see [AgentRunTools]. */
    private val agentTools: AgentRunTools,
    private val savedArtifacts: SavedArtifacts,
    /** Where a saved artifact's content is kept as well, so it can be handed on by key. Issue #393. */
    private val scratch: io.mszymanski.orknux.server.llm.LlmSessionStore,
    /** Whether a saved HTML page names pictures by key, which is said in the answer. Issue #545. */
    private val pictures: io.mszymanski.orknux.server.embedded.SessionPictures,
    private val blocks: io.mszymanski.orknux.server.embedded.PageBlocks,
    /** An SVG drawn as a PNG for picture_view, since no model reads SVG. Issue #561. */
    private val svgs: io.mszymanski.orknux.server.plugin.SvgRenderer,
    private val mapper: ObjectMapper,
    /** Whether the HTTP tools are switched on in Admin Settings. Issue #602. */
    private val httpPolicy: io.mszymanski.orknux.server.embedded.HttpToolPolicy,
    /** Listing what it could be granted, and asking a person for it; see [GrantRequestTools]. */
    private val grantRequests: GrantRequestTools,
    /** Asking the person a question with options to choose from; see [QuestionTools]. */
    private val questions: QuestionTools,
    /** A picture at an address, brought into the store for picture_view. */
    private val pictureAddresses: io.mszymanski.orknux.server.embedded.PictureAddresses,
    /** Where a replaced artifact is said, as it is when a person replaces one on the page. */
    private val auditRecorder: io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder,
    /** Reading other workspaces and the admin pages, for an admin workspace's agents alone. */
    private val adminTools: io.mszymanski.orknux.server.workspace.AdminWorkspaceTools,
    /** An HTTP tool's call through a granted connection, at a path the agent chose; see [ConnectionRequests]. */
    private val connectionRequests: ConnectionRequests,
    /** Reading a mailbox, for an agent granted an IMAP connection; see [io.mszymanski.orknux.server.mail.MailboxTools]. */
    private val mailbox: io.mszymanski.orknux.server.mail.MailboxTools,
    /** Texting a phone, for an agent granted an SMPP connection; see [io.mszymanski.orknux.server.sms.SmsTools]. */
    private val texts: io.mszymanski.orknux.server.sms.SmsTools,
    /** Offering the person a connection to fill in; see [ConnectionOffers]. */
    private val connectionOffers: ConnectionOffers,
    /** What a skill_load that missed is told of a skill its workspace has and it cannot see; see [UngrantedSkills]. */
    private val ungrantedSkills: UngrantedSkills,
    /** Reacting to a group chat's message with an emoji, in a group agent's own session; see [io.mszymanski.orknux.server.groupchat.GroupChatReactTools]. */
    private val groupReactions: io.mszymanski.orknux.server.groupchat.GroupChatReactTools,
    /** Saying something in a group chat before the turn ends; see [io.mszymanski.orknux.server.groupchat.GroupChatSayTools]. */
    private val groupSays: io.mszymanski.orknux.server.groupchat.GroupChatSayTools,
) {

    /**
     * What an agent may reach of orknux: its own workspace, and no wider.
     *
     * Writing is allowed because starting a workflow is most of what an agent
     * granted this is for. The grant is the decision; there is no session here
     * to ask for a second one.
     */
    private fun scopeFor(agent: Agent, session: Long? = null) = OrknuxScope(
        workspaceId = agent.workspaceId,
        mayWrite = true,
        /*
         * And it signs its own name to what it does. There is no session behind
         * an agent's tool call, so everything it wrote on an issue was filed
         * under the product's name and a tracker could not say which agent had
         * done the work (issue #230). The agent has a name somebody chose; it
         * is the true answer to who commented.
         */
        actor = agent.name,
        // And it is itself in the channels it is a member of. #140.
        agentId = agent.id,
        // So "read this conversation" means its own without it knowing the id. Issue #524.
        session = session,
    )

    /**
     * Everything the agent holds, which is what a round declares while it fits.
     *
     * Kept as it was: every caller that does not care about the count reads
     * this, and below the provider's ceiling nothing about a round changes.
     */
    fun specsFor(agent: Agent): List<ToolSpec> = offeringFor(agent).let { it.core + it.searchable }

    /**
     * The same tools, split by whether they travel on every call.
     *
     * An agent granted more tools than the provider will accept could not
     * answer at all: OpenAI and Azure refuse the whole request over 128 of
     * them, and what reached the person who asked was the provider's own
     * sentence about an array being too long. Raising the cap is not available;
     * not sending all of them is.
     *
     * [core] is what an agent uses constantly and what there are few of: the
     * skills and memories it was granted, orknux itself, somewhere to put what
     * it made. [searchable] is everything that scales - the workspace's
     * own tools, what the granted MCP servers offer, the plugins' - which is
     * where three hundred tools come from and which an agent looks through
     * rather than carries.
     *
     * The split is stated rather than taken from the order they were built in,
     * so a tool added to the wrong half is a decision somebody made rather than
     * a line that landed in the wrong place.
     */
    /**
     * @param ceiling the agent's own cap on what it carries: null where it has
     *   none, which leaves nothing behind a search unless the provider's own
     *   cap forces it. See [ToolCeilings].
     */
    fun offeringFor(agent: Agent, ceiling: Int? = agent.maxTools, session: Long? = null): Offering {
        /*
         * A model's plain agent holds nothing, whatever a grant list would
         * otherwise leave on - the person's memory, a variable search: it is
         * the model and nothing else. Here because every array, briefing,
         * search and record reads this; what a turn lends is stopped by the
         * same mark in BuiltInTools.lentTo. See [Agent.plainModel].
         */
        if (agent.plainModel) return Offering(core = emptyList(), searchable = emptyList())
        /*
         * Less what it holds only to hand on - the Delegate visibility. Taken
         * out here, the one place every array, briefing, search and record
         * reads, so a delegated tool is not carried, not findable and not
         * listed wherever it came from: a built-in, the workspace's, an MCP
         * server's or a plugin's.
         */
        val delegated = agent.delegatedTools.toSet()
        val core = coreFor(agent, session).filterNot { it.name in delegated }
        val searchable = searchableFor(agent, session).filterNot { it.name in delegated }

        /*
         * The ones somebody said always travel, moved across. Issue #372.
         *
         * A tool an agent uses constantly should not have to be found: an agent
         * spending a round rediscovering the one thing it does every time pays
         * the cost of the search without the benefit. Marking one puts it beside
         * the built-ins, which is exactly what "required" means here.
         *
         * Only where the agent carries a ceiling of its own. Without one nothing
         * is ever dropped, so marking a tool would be marking it against a thing
         * that never happens - and the screen does not offer the column either.
         */
        if (ceiling == null) {
            return Offering(core = core, searchable = searchable)
        }

        /*
         * And the other way, for the built-ins the grant list switches. Issue
         * #444: `save_artifact`, `find_connections` and `ask_agent` are rows on
         * the Tools list with the same Hide, Offer, Always control as everything
         * else, so under a ceiling one left at Offer is found rather than
         * carried - the rule every other tool already lived by. The orknux_*
         * tools too, since 1.2.0: inside the Orknux access grant each has the
         * same three states, so one left at Offer is found. What comes with
         * another wider grant - the skills, the memories - stays where it was:
         * it has no Always mark to read, and it is few.
         */
        val always = agent.requiredTools.toSet()
        val (carried, findable) = core.partition { BuiltInTools.carried(agent, it.name, ceiling) }
        return Offering(
            core = carried + searchable.filter { it.name in always },
            searchable = findable + searchable.filterNot { it.name in always },
        )
    }

    private fun coreFor(agent: Agent, session: Long?): List<ToolSpec> = buildList {
        // Built-ins by name, on unless hidden: the server's own skills reach every agent.
        addAll(skills.descriptors().filter { BuiltInTools.granted(agent, it.name) }.map(::spec))
        val person = privates.personOf(session)
        if (agent.memoryCatalogs.isNotEmpty() || person != null) {
            // Searching, and the writing half of the same grant - saving, correcting
            // and removing (issue #571) - with this agent's catalogs named in each,
            // and in a person's own conversation their private catalog too (Orknux Personal).
            addAll(memories.descriptorsFor(agent, person).map(::spec))
        }

        // orknux itself, for an agent granted it. Scoped to the agent's own
        // workspace: the grant is the authorisation, and the workspace is the
        // boundary — there is no session here to ask about anything wider.
        // Less the ones this agent has hidden: the grant is the set, the agent picks from it.
        if (agent.orknuxAccess) addAll(orknux.specs(scopeFor(agent)).filter { it.name !in agent.hiddenTools })

        // The boxes, for an agent granted a label. By label rather than by box:
        // which one a session lands on is said when it opens.
        if (boxes.offered(agent)) addAll(boxes.specs())

        // The mailboxes, for an agent granted an IMAP connection: the grant is the switch.
        if (mailbox.offered(agent)) addAll(mailbox.specs())
        // And texting a phone, for one granted an SMS gateway: the grant is the switch.
        if (texts.offered(agent)) addAll(texts.specs())

        // The workspace's variables, for an agent granted a secret or variable catalog.
        if (variables.offered(agent)) addAll(variables.specs())
        // And finding one by what it is for, carried by every agent: it answers only from the catalogs
        // the agent holds, and holding none it says where they are granted.
        add(variables.searchSpec())

        /*
         * What it could be given and is not, and asking a person for it, for an
         * agent that may ask. Core rather than searchable: an agent that had to
         * find the way to ask for a missing tool would look for the missing
         * tool instead, find nothing, and say it cannot.
         */
        if (grantRequests.offered(agent, session)) addAll(GrantRequestTools.SPECS)
        if (questions.offered(agent, session)) add(QuestionTools.SPEC)
        // Wherever it is granted: outside a chat it answers with a link to the Integrations page instead of a card.
        if (connectionOffers.offered(agent)) add(ConnectionOffers.SPEC)
        // Only in a group agent's own session: nowhere else has anybody to show an emoji to.
        if (groupReactions.offered(agent, session)) add(io.mszymanski.orknux.server.groupchat.GroupChatReactTools.SPEC)
        if (groupSays.offered(agent, session)) add(io.mszymanski.orknux.server.groupchat.GroupChatSayTools.SPEC)

        /*
         * And the ids of the connections it was granted, however many: one
         * held is still worth looking up once the briefing has scrolled away,
         * and none held is told so rather than left to guess.
         *
         * Core rather than searchable: it is one tool, it is how an agent gets
         * an id at all, and an agent that had to find the finder would be a
         * round worse off than one that was simply told. A handful of grants is
         * still recited in the briefing, which is cheaper than a round trip -
         * see [ConnectionTools].
         *
         * And, like every built-in from here down, only where its name is in
         * the agent's Tools list. Issue #444: the list is what somebody reads
         * to see what an agent may do, and a tool that appears there and can be
         * hidden there has to be one the round actually withholds.
         */
        if (BuiltInTools.granted(agent, ConnectionTools.FIND)) {
            add(connectionTools.specFor(agent))
        }

        /*
         * And how the workspace's MCP servers are doing - all of them, not the
         * ones it holds, so a failing MCP tool can be told apart from a server
         * it was never given. Switched by its row like the rest; the MCP grants
         * say nothing about it. See [McpStatusTools].
         */
        if (BuiltInTools.granted(agent, McpStatusTools.STATUS)) add(mcpStatus.spec)

        /*
         * And the other agents it may ask, where it was granted any.
         *
         * Core rather than searchable: it is one tool, what it can reach is
         * named in its own description, and an agent that had to find the way to
         * delegate is a round worse off than one that was told.
         */
        // Reading a document to find out whether it is one. Reaches nothing, so
        // it is offered wherever it is not hidden. Issue #416.
        if (BuiltInTools.granted(agent, VALIDATE)) add(VALIDATE_SPEC)

        /*
         * And what the release brings itself - making a document, drawing a
         * chart. Offered like any other built-in and hidden the same way, since
         * these are the product's own tools rather than an integration
         * somebody installed. Issue #501.
         */
        embedded.toolSpecs().forEach { spec ->
            /*
             * Less the HTTP tools while Admin Settings has them off. Issue #602:
             * withheld here and refused by the tool itself, and the agent's
             * grant left exactly as it was, so switching them on again gives
             * every agent back what it held.
             */
            if (BuiltInTools.granted(agent, spec.name) && httpPolicy.offers(spec.name)) add(spec)
        }

        if (agentTools.offered(agent) && BuiltInTools.granted(agent, AgentRunTools.ASK)) {
            val canWait = agentTools.waits(session)
            add(agentTools.specFor(agent, canWait))
            // And the one that says how those asks are going. Offered with the
            // asking rather than on its own: a list of what you cannot do is
            // not worth a tool. Issue #477.
            if (BuiltInTools.granted(agent, AgentRunTools.ASKS)) add(agentTools.asksSpec())
            // And who it may ask, with what each holds. Issue #552.
            if (BuiltInTools.granted(agent, AgentRunTools.LIST)) add(agentTools.listSpec())
            // Only where it has somebody to ask: a wait with nothing to wait
            // for is a sleep the model would eventually find a use for.
            // Nor in a conversation where it cannot wait; see [AgentRunTools.waits].
            if (canWait && BuiltInTools.granted(agent, AgentRunTools.WAIT)) add(agentTools.waitSpec())
            // And ending what it no longer wants answered.
            if (BuiltInTools.granted(agent, AgentRunTools.STOP)) add(agentTools.stopSpec())
        }

        /*
         * Somewhere to put what it made, and the one conversion getting it
         * there needs.
         *
         * On for a new agent rather than behind a grant somebody has to think
         * to give: the other grants open a door onto something that already
         * exists - the workspace, a machine, a catalog - and these only let an
         * agent keep its own output where somebody can find it. The bounds that
         * matter are on the saving (a size, a count per workspace) rather than
         * on who may ask. Each of the three is a name on the Tools list all the
         * same, and hidden there it is not offered here. Issue #444.
         *
         * Left out where attachments are off, because then there is nowhere to
         * file bytes and offering them spends a turn teaching the model that.
         */
        if (savedArtifacts.offered()) addAll(ARTIFACT_TOOLS.filter { BuiltInTools.granted(agent, it.name) })

        // Looking at a picture a key names. Issue #561.
        if (BuiltInTools.granted(agent, VIEW)) add(VIEW_TOOL)

        /*
         * Reading other workspaces and the installation's admin pages, where
         * this agent's workspace is an admin workspace and only then: empty for
         * every other agent, so an ordinary workspace is never told these
         * exist. Core: they are few, and what they reach is the reason the
         * workspace was made one.
         */
        addAll(adminTools.specsFor(agent))
    }

    /**
     * The half an agent searches rather than carries.
     *
     * Named against what [coreFor] already claimed, because the shadow rule is
     * the same either way round: two tools answering to one name is a call
     * nobody can predict the destination of, and a tool named like a built-in
     * is skipped rather than allowed to shadow it.
     */
    /** A person's own MCP servers, where [session] is their own conversation; none anywhere else. */
    private fun personalServers(agent: Agent, session: Long?): List<io.mszymanski.orknux.connector.connection.McpServer> =
        privates.personOf(session)?.let { personalMcp.serversFor(it, agent.workspaceId) }.orEmpty()

    private fun searchableFor(agent: Agent, session: Long? = null): List<ToolSpec> = buildList {
        val builtIn = coreFor(agent, null).map { it.name }.toMutableSet()

        // The workspace's own code, under its own names. A tool named like a
        // built-in is skipped rather than shadowing it.
        // What the granted MCP servers say they offer, asked of them now.
        addAll(mcpTools.specsFor(agent).filterNot { it.name in builtIn })
        // And in a person's own conversation, their own servers, named my-<server>__<tool>.
        addAll(mcpTools.specsOf(personalServers(agent, session)).filterNot { it.name in builtIn })
        builtIn += map { it.name }

        workspaceTools.granted(agent)
            .filterNot { tool ->
                (tool.name in builtIn).also { clash ->
                    if (clash) log.warn("Tool {} is named like a built-in and was not offered", tool.name)
                }
            }
            .forEach { tool ->
                add(
                    ToolSpec(
                        name = tool.name,
                        description = tool.description ?: "One of this workspace's tools.",
                        // The phrase the briefing lists it by, where its author
                        // wrote one. Issue #481.
                        summary = tool.summary,
                        /*
                         * What the tool says it takes. Every tool used to be shown
                         * as taking one optional `input`, whatever it actually
                         * wanted, so the only account of its arguments the model
                         * ever got was the sentence above. A declared parameter is
                         * required: a tool that asked for it is a tool that needs it.
                         */
                        parameters = tool.params.map { param ->
                            ToolParameterSpec(
                                name = param.name,
                                description = meaning(param.type),
                                required = true,
                                schema = declaredAs(param.type),
                            )
                        },
                    ),
                )
            }

        /*
         * And the plugin tools the grant list names, after everything else has
         * claimed its name: the resolution order is the shadow rule, and a
         * plugin's names carry its key precisely so this stays theoretical.
         * The declaration is the schema - a plugin wrote a tool's description
         * for exactly this reader, which is what tools() exists for.
         */
        // The core's names as well as this half's: a plugin tool named like a
        // built-in must not shadow it just because the two are now built apart.
        val taken = map { it.name }.toSet() + builtIn
        pluginTools.granted(agent, except = taken).forEach { tool ->
            add(
                ToolSpec(
                    name = tool.name,
                    description = tool.description ?: "One of this installation's plugin tools.",
                    parameters = tool.params.map { param ->
                        ToolParameterSpec(
                            name = param.name,
                            /*
                             * A connection is said in this agent's terms -
                             * which kind, and which of its grants those are - because
                             * "the id of a connection" leaves a model to find
                             * a number it has no way to look up.
                             */
                            description = describe(
                                param,
                                if (param.type == ValueType.CONNECTION) {
                                    pluginTools.connectionMeaning(tool, agent, optional = !param.required)
                                } else {
                                    null
                                },
                            ),
                            /*
                             * What the plugin said, rather than true for
                             * everything. A tool whose parameter may be left
                             * out now says so in the schema - which is where a
                             * model actually reads it - instead of in a
                             * sentence explaining which value means "unset".
                             */
                            required = param.required,
                            schema = declaredAs(param.type),
                        )
                    },
                ),
            )
        }
    }

    /**
     * What one parameter is, and what happens if it is not given.
     *
     * The default is named because a model choosing whether to pass something
     * is better off knowing what it would get - "how many come back, 20 if not
     * given" answers the question the sentinel convention used to answer
     * badly.
     */
    private fun describe(param: FunctionParam, meant: String? = null): String {
        val said = meant ?: meaning(param.type)
        if (param.required) return said
        val held = param.defaultJson
        return if (held == null) "$said. Optional." else "$said. Optional; $held if not given."
    }

    /**
     * The JSON Schema type a parameter is declared with, from the type its
     * function declared.
     *
     * Every parameter used to go out as a string, whatever it wanted, so a
     * model handed Slack's `post` saw `attachments` as text and sent it as
     * text - a JSON array inside a string. The caller unwraps that, but the
     * schema is what a model reads and what a provider's grammar holds it to,
     * so a list is declared a list. Items are left open: a function declares
     * that it takes an array, not of what.
     */
    private fun declaredAs(type: ValueType): Map<String, Any?> = when (type) {
        ValueType.NUMBER -> mapOf("type" to "number")
        ValueType.BOOLEAN -> mapOf("type" to "boolean")
        ValueType.OBJECT, ValueType.MAP -> mapOf("type" to "object")
        ValueType.ARRAY -> mapOf("type" to "array", "items" to emptyMap<String, Any?>())
        ValueType.STRING, ValueType.CONNECTION, ValueType.NONE -> mapOf("type" to "string")
    }

    /**
     * What to put in one argument, in a sentence, beside the type it is
     * declared with. An object parameter is
     * described as a JSON object rather than by the name of the object it
     * points at: that name means something in the editor, where the shape is a
     * click away, and nothing at all to a model that has never seen it.
     */
    private fun meaning(type: ValueType): String = when (type) {
        ValueType.STRING -> "Text."
        ValueType.NUMBER -> "A number."
        ValueType.BOOLEAN -> "true or false."
        ValueType.OBJECT, ValueType.MAP -> "A JSON object."
        ValueType.ARRAY -> "A JSON array."
        // Said as what a model can actually supply: it has no picker, so what it
        // has to produce is the number on the connection's page.
        ValueType.CONNECTION -> "The id of one of this workspace's connections."
        // Never stored on a parameter; only a function's return type is nothing.
        ValueType.NONE -> "Nothing."
    }

    /**
     * Runs one call and returns what to hand back, as JSON text.
     *
     * Never throws. A tool that failed is a fact the model should be told, not a
     * failed conversation — it can apologise, try another way, or answer without
     * it, and any of those beats the whole exchange dying because a lookup did.
     */
    fun run(agent: Agent, call: ToolCall, sessionId: Long? = null): String = try {
        /*
         * A built-in the agent's Tools list hides, refused before anything
         * would run it. Issue #444.
         *
         * The rule orknux keeps, applied once for every name the
         * list governs: a model that guessed the name of a tool it was never
         * offered is refused by the thing that would otherwise run it, and not
         * only by the menu it was never shown. Said as the same sentence the
         * fall-through says of a name nothing answers to, because for this
         * agent that is what it is.
         */
        if (call.name in agent.delegatedTools) {
            mapper.writeValueAsString(mapOf("error" to BuiltInTools.delegatedRefusal(call.name)))
        } else if (!BuiltInTools.granted(agent, call.name)) {
            mapper.writeValueAsString(mapOf("error" to "There is no tool called ${call.name}"))
        } else if (adminTools.handles(call.name)) {
            /*
             * Decided by the tool itself, from the agent's workspace row as it
             * is now: an agent outside an admin workspace that names one is
             * told it does not exist, and one whose switch went off since the
             * conversation's tools were fixed is told so.
             */
            adminTools.run(agent, call.name, call.arguments)
        } else if (orknux.handles(call.name)) {
            /*
             * orknux's own, and only for an agent granted them.
             *
             * Checked before the rest by the prefix the surface owns, so a model
             * that guessed the name of a tool it was never offered is refused here
             * rather than reaching the workspace through a name it made up.
             */
            if (agent.orknuxAccess && call.name in agent.hiddenTools) {
                mapper.writeValueAsString(mapOf("error" to "${call.name} is switched off for this agent"))
            } else if (agent.orknuxAccess) {
                orknux.run(scopeFor(agent, sessionId), call.name, call.arguments)
            } else {
                mapper.writeValueAsString(mapOf("error" to "This agent has not been given access to orknux"))
            }
        } else if (boxes.handles(call.name)) {
            // Checked by the thing that would run it as well as left off the menu.
            boxes.run(agent, call.name, call.arguments, sessionId)
        } else if (texts.handles(call.name)) {
            texts.run(agent, call.arguments)
        } else if (mailbox.handles(call.name)) {
            // The grant is read fresh by the tool itself, which refuses one held to no mailbox.
            mailbox.run(agent, call.name, call.arguments, sessionId) { opener -> opens(agent, opener) }
        } else if (questions.handles(call.name)) {
            questions.run(agent, call.arguments, sessionId)
        } else if (connectionOffers.handles(call.name)) {
            connectionOffers.run(agent, call.arguments, sessionId)
        } else if (groupReactions.handles(call.name)) {
            // Which group chat is the session's, read by the tool itself; anywhere else it says it cannot.
            groupReactions.run(agent, call.arguments, sessionId)
        } else if (groupSays.handles(call.name)) {
            groupSays.run(agent, call.arguments, sessionId)
        } else if (grantRequests.handles(call.name)) {
            // The switch is read fresh by the tool itself, as the box tools read their grant.
            grantRequests.run(agent, call.name, call.arguments, sessionId)
        } else if (variables.handles(call.name)) {
            // The grant is read fresh by the tool itself, as the box tools read theirs.
            variables.run(agent, call.name, call.arguments)
        } else if (call.name == VALIDATE) {
            validator.check(call.arguments)
        } else if (embedded.handles(call.name) && connectionRequests.names(call.name, call.arguments)) {
            // Through a connection: its address and credential put in here, from the agent's own grant.
            when (val prepared = connectionRequests.prepare(agent, call.name, call.arguments)) {
                is ConnectionRequests.Prepared.Refused -> mapper.writeValueAsString(mapOf("error" to prepared.why))
                is ConnectionRequests.Prepared.Ready ->
                    embedded.run(call.name, prepared.arguments, agent.workspaceId, sessionId) { BuiltInTools.granted(agent, it) }
            }
        } else if (embedded.handles(call.name)) {
            // Told what the agent holds, so an answer names another tool only where it can be called. Issue #665.
            embedded.run(call.name, call.arguments, agent.workspaceId, sessionId) { BuiltInTools.granted(agent, it) }
        } else if (call.name == AgentRunTools.LIST) {
            agentTools.listed(agent, sessionId)
        } else if (call.name == AgentRunTools.ASKS) {
            agentTools.asked(agent, sessionId)
        } else if (call.name == AgentRunTools.WAIT) {
            agentTools.waited(agent, sessionId, call.arguments)
        } else if (call.name == AgentRunTools.STOP) {
            agentTools.stop(agent, sessionId, call.arguments)
        } else if (agentTools.handles(call.name)) {
            /*
             * Asking another agent, checked here as well as left off the menu -
             * the rule orknux keeps - and by the thing that knows
             * which agents this one was granted.
             */
            agentTools.run(agent, call.arguments, sessionId)
        } else if (connectionTools.handles(call.name)) {
            /*
             * The connection finder, checked here as well as left off the menu:
             * the rule orknux keeps, and it is the thing that
             * knows what this agent was granted.
             */
            connectionTools.run(agent, call.arguments)
        } else if (mcpStatus.handles(call.name)) {
            mcpStatus.run(agent, call.arguments)
        } else when (call.name) {
            SAVE_ARTIFACT -> saveArtifact(agent, call, sessionId)

            BASE64_ENCODE -> mapper.writeValueAsString(
                mapOf("base64" to PluginCrypto.encoded(argument(call, "text").orEmpty().toByteArray(Charsets.UTF_8))),
            )

            VIEW -> viewed(agent, argument(call, KEY), argument(call, VIEW_URL), sessionId)

            BASE64_DECODE -> {
                val bytes = PluginCrypto.decoded(argument(call, "base64").orEmpty().trim())
                /*
                 * Read back only if it is text. Handing a model the replacement
                 * characters that decoding arbitrary bytes as UTF-8 produces is
                 * handing it something it will reason about as though it were
                 * the file.
                 */
                val said = bytes?.let {
                    runCatching {
                        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(it)).toString()
                    }.getOrNull()
                }
                when {
                    bytes == null -> mapper.writeValueAsString(mapOf("error" to "That is not valid base64."))
                    said == null -> mapper.writeValueAsString(
                        mapOf("error" to "Those bytes are not UTF-8 text, so there is nothing to read back."),
                    )
                    else -> mapper.writeValueAsString(mapOf("text" to said))
                }
            }

            "skill_list" -> mapper.writeValueAsString(mapOf("skills" to skills.list(agent)))

            // Inside the pages, not only their titles. Issue #558.
            "skill_search" -> {
                val query = argument(call, "query").orEmpty()
                if (query.isBlank()) {
                    mapper.writeValueAsString(mapOf("error" to "Say what to look for."))
                } else {
                    val found = skills.search(agent, query)
                    mapper.writeValueAsString(
                        if (found.isEmpty()) {
                            mapOf("skills" to found, "note" to "No skill mentions all of that. Try fewer words.")
                        } else {
                            mapOf("skills" to found)
                        },
                    )
                }
            }

            "skill_load" -> {
                val name = argument(call, "name").orEmpty()
                val found = skills.load(agent, name)
                if (found == null) {
                    /*
                     * The name it missed on, and where the list lives - not the
                     * list itself. Issue #435 put every id in here so a model
                     * that mistyped one would not need a second call, and the
                     * cost of that turned up in session 477: a call whose
                     * arguments came apart in the decoder was answered with all
                     * twenty-five ids, which reads to a model like a lookup that
                     * succeeded, and it set about loading them.
                     *
                     * An error is a poor place to put a catalogue. `skill_list`
                     * is the catalogue, asking for it is one deliberate call,
                     * and a refusal that points at it costs that call in the one
                     * case somebody genuinely mistyped rather than pushing the
                     * whole menu in every case nobody did.
                     */
                    /*
                     * Unless the workspace has it and this agent cannot see it:
                     * then which skill, which catalog, and how to come by it -
                     * "you have no skill called boxes" was true of the agent
                     * and read as false of the workspace, and the agent told
                     * the person there was no such command.
                     */
                    val unseen = ungrantedSkills.told(agent, name, sessionId)
                    val any = skills.list(agent).isNotEmpty()
                    mapper.writeValueAsString(
                        mapOf(
                            "error" to if (unseen != null) {
                                unseen
                            } else if (!any) {
                                "You have no skills."
                            } else {
                                "You have no skill called $name. Call skill_list for the ids you do have, " +
                                    "and pass one of those exactly."
                            },
                        ),
                    )
                } else {
                    /*
                     * Which catalog this page came from, and what else answers
                     * to its id. Issue #473: two plugins may each declare one
                     * id, the order decides which a bare id loads, and an agent
                     * that asked had no way of knowing the other existed.
                     */
                    val also = skills.alsoAnswering(agent, found)
                    val answer = linkedMapOf<String, Any>(
                        "name" to found.name,
                        "catalog" to found.catalog,
                        // Read now: an MCP server's prompt is produced when
                        // asked, from the arguments passed. Issue #617.
                        "content" to skills.read(found, promptArguments(call)),
                    )
                    if (also.isNotEmpty()) {
                        answer["shared"] =
                            "More than one skill answers to ${found.key}. This is the one in ${found.catalog}; " +
                                "${also.joinToString(" and ")} hold another. " +
                                "Ask for ${also.first()}:${found.key} to read that one."
                    }
                    mapper.writeValueAsString(answer)
                }
            }

            "memory_search" -> mapper.writeValueAsString(
                mapOf(
                    "results" to memories.search(
                        agent = agent,
                        query = argument(call, "query"),
                        catalog = argument(call, "catalog"),
                        person = privates.personOf(sessionId),
                    ),
                ),
            )

            "memory_save" -> mapper.writeValueAsString(
                memories.save(
                    agent = agent,
                    catalog = argument(call, "catalog"),
                    title = argument(call, "title"),
                    content = argument(call, "content"),
                    person = privates.personOf(sessionId),
                ),
            )

            "memory_update" -> mapper.writeValueAsString(
                memories.update(
                    agent = agent,
                    catalog = argument(call, "catalog"),
                    title = argument(call, "title"),
                    content = argument(call, "content"),
                    newTitle = argument(call, "newTitle"),
                    person = privates.personOf(sessionId),
                ),
            )

            "memory_delete" -> mapper.writeValueAsString(
                memories.delete(agent = agent, catalog = argument(call, "catalog"), title = argument(call, "title"), person = privates.personOf(sessionId)),
            )

            // Anything else is the workspace's own, and only if granted: a name
            // the model invented resolves to nothing rather than to code.
            else -> {
                val tool = workspaceTools.granted(agent).firstOrNull { it.name == call.name }
                val remote = mcpTools.resolve(agent, call.name)
                    ?: call.name.takeIf { it.startsWith(io.mszymanski.orknux.server.personal.PersonalMcpServers.PREFIX) }
                        ?.let { mcpTools.resolveIn(personalServers(agent, sessionId), it) }
                val declared = pluginTools.resolve(agent, call.name)
                when {
                    tool != null -> workspaceTools.call(agent, tool, call.arguments, sessionId)
                    // An MCP tool takes its own named arguments, so the whole
                    // object goes through rather than being unwrapped.
                    remote != null -> mcpTools.call(remote.first, remote.second, call.arguments, sessionId)
                    declared != null -> pluginTools.call(agent, declared, call.arguments, sessionId)
                    else -> mapper.writeValueAsString(mapOf("error" to "There is no tool called ${call.name}"))
                }
            }
        }
    } catch (failure: Exception) {
        log.warn("Tool {} failed for agent {}", call.name, agent.name, failure)
        mapper.writeValueAsString(mapOf("error" to (failure.message ?: "That tool could not be run")))
    }

    /**
     * Whether this agent can call a tool that opens a page by that name, for a
     * mail_read answer that names only what it holds: the box tools by their
     * label grant, the rest by the Tools list and the HTTP tools' switch.
     */
    private fun opens(agent: Agent, name: String): Boolean =
        if (io.mszymanski.orknux.server.chat.BuiltInTools.box(name)) {
            boxes.offered(agent) && name !in agent.hiddenTools
        } else {
            BuiltInTools.granted(agent, name) && httpPolicy.offers(name)
        }

    /** Arguments arrive as a JSON object in a string, whichever shape asked. */
    /**
     * Where this installation is, for a link a model may copy anywhere.
     *
     * The same base the mails write from, falling back to the development
     * address rather than writing a path: a path has no host behind it
     * wherever the answer is read, and what comes of pasting one into a chat
     * is punctuation.
     */
    private fun base(): String =
        address.base().ifEmpty { "http://localhost:5173" }

    private fun argument(call: ToolCall, name: String): String? = runCatching {
        mapper.readTree(call.arguments).path(name).stringValue()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /**
     * `skill_load`'s `arguments`, as an object or as the text of one - every
     * parameter reaches the model typed as a string, so either may arrive.
     * Values that are not text are passed as their JSON. Issue #617.
     */
    private fun promptArguments(call: ToolCall): Map<String, String> = runCatching {
        val given = mapper.readTree(call.arguments).path("arguments")
        val held = if (given.isTextual) mapper.readTree(given.stringValue()) else given
        if (!held.isObject) return@runCatching emptyMap()
        held.propertyNames().associateWith { name ->
            val value = held.path(name)
            if (value.isTextual) value.stringValue() else value.toString()
        }
    }.getOrDefault(emptyMap())

    private fun spec(descriptor: ToolDescriptor) = ToolSpec(
        name = descriptor.name,
        description = descriptor.description,
        parameters = descriptor.parameters.map { parameter ->
            ToolParameterSpec(
                parameter.name,
                parameter.description,
                parameter.required,
                parameter.allowed?.let { mapOf("type" to "string", "enum" to it, "description" to parameter.description) },
            )
        },
        readOnly = descriptor.readOnly,
    )

    /**
     * The picture a key names, answered so the model is shown it. Issue #561.
     *
     * A person attached a screenshot of a broken page in Slack; the attachment
     * reached the model as a key, and nothing turned a key back into a picture
     * - so it said it could not see the screenshot, and guessed. The answer
     * carries the bytes under `picture`, which the round takes out and shows the
     * model the way it shows a PDF page. An SVG is drawn first, because no
     * model reads one.
     */
    private fun viewed(agent: Agent, key: String?, url: String?, sessionId: Long?): String {
        fun refused(said: String) = mapper.writeValueAsString(mapOf("error" to said))
        val givenKey = key?.trim()?.ifEmpty { null }
        /*
         * An address is taken where it is asked for and where it was put in the
         * key: a model handed a url by a picture search passed it as the key,
         * which is the call it will go on making whatever the parameter is called.
         */
        val address = url?.trim()?.ifEmpty { null }
            ?: givenKey?.takeIf { io.mszymanski.orknux.server.embedded.PictureAddresses.isAddress(it) }
        if (givenKey == null && address == null) return refused("Give the $KEY of the picture to look at, or its $VIEW_URL.")
        if (sessionId == null) return refused("There is no session here to keep a picture in.")
        val named = if (address != null) {
            val mayFetch = httpPolicy.enabled() && BuiltInTools.HTTP.any { BuiltInTools.granted(agent, it) }
            when (val fetched = pictureAddresses.fetch(address, sessionId, mayFetch)) {
                is io.mszymanski.orknux.server.embedded.PictureAddresses.Fetched.Refused -> return refused(fetched.why)
                is io.mszymanski.orknux.server.embedded.PictureAddresses.Fetched.Kept -> fetched.key
            }
        } else {
            requireNotNull(givenKey)
        }
        val held = scratch.get(sessionId, named)
            ?: return refused(scratch.nothingUnder(sessionId, named))
        val kind = scratch.kindOf(sessionId, named)
        val value = runCatching { mapper.readTree(held) }.getOrNull()?.takeIf { it.isTextual }?.stringValue() ?: held
        // An SVG is text, and is kept as its text where it came as a file: it is still a picture to look at.
        val svgText = kind != null && !kind.binary && kind.contentType?.substringBefore(';')?.trim()?.lowercase() == "image/svg+xml"
        if (kind != null && !kind.binary && !svgText) {
            return refused("\"$named\" holds text (${kind.contentType ?: "untyped"}), not a picture: read it instead.")
        }
        val bytes = if (svgText) {
            value.toByteArray(Charsets.UTF_8)
        } else {
            runCatching { java.util.Base64.getDecoder().decode(value.trim()) }.getOrNull()
                ?: return refused("\"$named\" does not hold a picture.")
        }
        // What the writer said where it said a picture, else what the bytes are: a JPEG kept as octet-stream is a JPEG.
        val said = kind?.contentType?.substringBefore(';')?.trim()?.lowercase()
        val type = said?.takeIf { it.startsWith("image/") } ?: sniffed(bytes) ?: said
        val (shown, shownType) = when (type) {
            "image/png", "image/jpeg", "image/gif", "image/webp" -> bytes to type
            "image/svg+xml" -> when (val drawn = svgs.png(String(bytes, Charsets.UTF_8), null)) {
                is io.mszymanski.orknux.server.plugin.SvgRenderer.Drawing.Drawn -> drawn.png to "image/png"
                else -> return refused("\"$named\" is an SVG that could not be drawn.")
            }
            else -> return refused("\"$named\" holds ${type ?: "something"} rather than a picture.")
        }
        val base64 = java.util.Base64.getEncoder().encodeToString(shown)
        if (base64.length > MOST_PICTURE_CHARS) return refused("\"$named\" is too large a picture to look at.")
        return mapper.writeValueAsString(
            // Looked at, not made: the picture is the person's already, or somebody's - never posted back to them.
            buildMap {
                put(PICTURE, base64)
                put(PICTURE_TYPE, shownType)
                put(PICTURE_FOR_MODEL, true)
                if (address != null) {
                    // The key and never the address: the key is what attaching or uploading it takes.
                    put(KEY, named)
                    put("note", "The picture is shown to you with this answer, and kept under $KEY for any tool that attaches or uploads a file.")
                } else {
                    put("note", "The picture is shown to you with this answer.")
                }
            },
        )
    }

    /** What picture the bytes say they are, where nothing recorded it. */
    private fun sniffed(bytes: ByteArray): String? = io.mszymanski.orknux.server.llm.StoredTypes.magic(bytes)

    /**
     * What `save_artifact` does, callable by a caller that offers it whatever the
     * agent's list says - task mode, where a finished file has to have somewhere
     * to go. The grant check is [run]'s; this is the work.
     *
     * The content comes typed into the call, or from a key in the session's store
     * where another tool left it - `pdf_fromHtml`, `zip_files`. Without the key a
     * PDF could only be saved by retyping it as base64, which a model cannot do
     * for a file of any size, so a task that made one had nowhere to put it.
     */
    fun saveArtifact(agent: Agent, call: ToolCall, sessionId: Long?): String {
            val named = argument(call, "name").orEmpty()
            // Anything but "true" is text: a model that sent the flag
            // at all meant it, and a missing flag is the common case.
            // Or from a key another tool left it under, bytes or text as that tool said.
            /*
             * A content that is exactly a key this session holds is that key.
             * Task 85 passed a PDF's key as the content and saved a 32-byte
             * text file named .pdf: a model handed a key and a field called
             * content puts one in the other, and no reader wants the key's name.
             */
            val fromKey = argument(call, CONTENT_KEY)?.trim()?.takeIf { it.isNotEmpty() }
                ?: argument(call, "content")?.trim()
                    ?.takeIf { it.isNotEmpty() && it.length <= KEY_SIZED && sessionId != null && scratch.has(sessionId, it) }
            val held = fromKey?.let { key -> sessionId?.let { scratch.get(it, key) } }
            if (fromKey != null && held == null) {
                return mapper.writeValueAsString(
                    mapOf(
                        "error" to scratch.nothingUnder(
                            sessionId,
                            fromKey, "Nothing is kept under $fromKey in this session.",
                        ),
                    ),
                )
            }
            val base64 = if (fromKey != null) {
                sessionId?.let { scratch.kindOf(it, fromKey) }?.binary ?: false
            } else {
                argument(call, "base64")?.trim()?.lowercase() == "true"
            }
            val content = held?.let { json ->
                runCatching { mapper.readTree(json) }.getOrNull()?.takeIf { it.isTextual }?.stringValue() ?: json
            } ?: argument(call, "content").orEmpty()
            // A page naming pictures by key opens with them broken, and the model is told. Issue #545.
            val keyed = if (!base64 && io.mszymanski.orknux.server.embedded.SessionPictures.isHtml(named, content)) {
                blocks.keyedPictures(content) { pictures.find(it, sessionId) != null }
            } else {
                emptyList()
            }
            /*
             * In place of one already saved, where the call names it: the same
             * address, so a link somebody was sent opens the new file. Without
             * this every revision was a new artifact and the old link went on
             * showing the old one.
             */
            val replacing = argument(call, REPLACES)?.trim()?.takeIf { it.isNotEmpty() }
            val saving = if (replacing == null) {
                savedArtifacts.save(
                    workspaceId = agent.workspaceId,
                    savedBy = agent.name,
                    name = named,
                    description = argument(call, "description").orEmpty(),
                    content = content,
                    base64 = base64,
                )
            } else {
                val number = savedArtifacts.numberOf(replacing)
                    ?: return mapper.writeValueAsString(
                        mapOf("error" to "$replacing is not a saved artifact's key, number or link; $REPLACES takes one of those."),
                    )
                when (
                    val replaced = savedArtifacts.replace(
                        workspaceId = agent.workspaceId,
                        id = number,
                        name = named,
                        description = argument(call, "description"),
                        content = content,
                        base64 = base64,
                    )
                ) {
                    is SavedArtifacts.Replacing.Missing -> return mapper.writeValueAsString(mapOf("error" to replaced.reason))
                    is SavedArtifacts.Replacing.Refused -> return mapper.writeValueAsString(mapOf("error" to replaced.reason))
                    is SavedArtifacts.Replacing.Replaced -> {
                        auditRecorder.recordAutomated(
                            agent.workspaceId,
                            io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory.WORKFLOW,
                            "${io.mszymanski.orknux.server.workflow.replacedLine(replaced)} by ${agent.name}",
                            agent.name,
                        )
                        SavedArtifacts.Saving.Saved(replaced.artifact)
                    }
                }
            }
            return when (saving) {
                is SavedArtifacts.Saving.Refused -> mapper.writeValueAsString(mapOf("error" to saving.reason))
                is SavedArtifacts.Saving.Saved -> mapper.writeValueAsString(
                    savedAnswer(
                        saving.artifact.name,
                        saving.artifact.sizeBytes,
                        requireNotNull(saving.artifact.id),
                        base(),
                        /*
                         * And the same content under a key in this session's
                         * store, so a tool that uploads or sends a file can
                         * take it by key - here, or in the conversation that
                         * asked this agent, which gets the key copied up.
                         * A file saved and then retyped into an upload was
                         * how a page got cut off at the output cap. Issue
                         * #393.
                         */
                        contentKey = sessionId?.let { session ->
                            val key = "artifact." + requireNotNull(saving.artifact.id)
                            val refused = scratch.put(
                                session, key, mapper.writeValueAsString(content),
                                // Bytes where it was sent as base64, text otherwise. Issue #559.
                                io.mszymanski.orknux.workflow.script.StoredKind(saving.artifact.contentType, base64),
                            )
                            if (refused == null) key else null
                        },
                    ).let { answer ->
                        // Said, so the model does not tell anybody a new link exists.
                        if (replacing == null) answer else answer + ("replaced" to "the same address now holds this file")
                    }.let { answer ->
                        if (keyed.isEmpty()) {
                            answer
                        } else {
                            answer + ("warning" to io.mszymanski.orknux.server.embedded.SessionPictures.keyedWarning(keyed))
                        }
                    },
                )
            }
    
    }

    companion object {
        private val log = LoggerFactory.getLogger(AgentTools::class.java)

        /** Looking at the picture a key names. Issue #561. */
        const val VIEW = "picture_view"
        const val KEY = "contentKey"

        /** What `picture_view` takes an image's address by. */
        const val VIEW_URL = "url"

        val VIEW_TOOL = ToolSpec(
            name = VIEW,
            readOnly = true,
            description = "Shows you a picture so you can look at it: one a key names - an image somebody attached " +
                "(an attachment reader answers its key), a chart or diagram you drew, a page drawn as a picture, " +
                "a file taken out of a box - or one at an address a picture search answered, by its $VIEW_URL. " +
                "A picture fetched from an address is kept under a key the answer gives, for any tool that " +
                "attaches or uploads a file. Use it before answering about a screenshot or checking a drawing - " +
                "you cannot see a picture from its key or its address alone.",
            parameters = listOf(
                ToolParameterSpec(KEY, "The key the picture is kept under."),
                ToolParameterSpec(VIEW_URL, "Or the picture's http or https address, such as a picture search's url."),
            ),
            summary = "Shows you a picture, by its key or its address.",
        )

        const val SAVE_ARTIFACT = "save_artifact"

        /** What save_artifact takes a stored file by. */
        const val CONTENT_KEY = "contentKey"

        /** What save_artifact names an artifact to replace by, keeping its address. */
        const val REPLACES = "replaces"

        /** Longer than any key a tool hands out; a content past it is content, and is not looked up. */
        private const val KEY_SIZED = 200
        const val BASE64_ENCODE = "base64_encode"
        const val BASE64_DECODE = "base64_decode"

        /** Whether a document parses as the format it claims. Issue #416. */
        const val VALIDATE = "validate_format"

        /**
         * What `validate_format` is, to a model.
         *
         * Written to be reached for before handing a document on rather than
         * after something else refuses it: a config file a person opens, an
         * answer another system parses, a page somebody views. The answer is
         * where the fault is, which is what makes it worth a call.
         */
        val VALIDATE_SPEC = ToolSpec(
            name = VALIDATE,
            readOnly = true,
            description = "Reads a document to say whether it is valid JSON, YAML, HTML or markdown, and " +
                "where it is not - the line, the column and what a parser made of it. Use it on anything " +
                "you built and are about to hand on: a config file, a page, an answer something else will " +
                "parse. It says whether the document parses, not whether it is well written, so a valid " +
                "document you find ugly is still valid. Markdown is checked for the mistakes that break a " +
                "page rather than for style: a code fence left open, a link left unfinished, a table row " +
                "that does not match its header.",
            parameters = listOf(
                ToolParameterSpec(
                    name = FormatValidator.FORMAT,
                    description = "Which format to read it as: " + FormatValidator.FORMATS.joinToString(", ") + ".",
                    required = true,
                ),
                ToolParameterSpec(
                    name = FormatValidator.TEXT,
                    description = "The document itself.",
                    required = true,
                ),
            ),
        )

        /**
         * Keeping a file, and the conversion getting a binary one there.
         *
         * The two base64 tools are the same operation the sandbox offers
         * plugins as `orknux.encoding`, over the same [PluginCrypto] - so a
         * model and a plugin encoding the same bytes cannot disagree, and
         * there is one implementation to be right rather than two.
         *
         * They exist because `save_artifact` takes base64 for anything that is
         * not text, and a model asked for base64 with no way to produce it
         * will produce something that looks like base64. A tool that actually
         * encodes is the difference between a saved PNG and a saved apology.
         */
        /**
         * The three names, for a reader that wants to set them aside. Each is a
         * row of its own on the agent's Tools list and is refused by
         * [BuiltInTools.granted] like every other built-in there. Issue #444.
         */
        val ARTIFACT_TOOL_NAMES = setOf(SAVE_ARTIFACT, BASE64_ENCODE, BASE64_DECODE)

        /**
         * The field a tool puts a picture in when the model should see it, and
         * the one naming what kind it is.
         *
         * A tool answers with text, and a model that can see does not read
         * base64 - it reads an image part, which is a different thing in the
         * request. So a tool that has made a picture says so in its answer and
         * the loop lifts it out: the answer the model reads keeps a sentence
         * where the bytes were, and the bytes are hung on a turn of their own.
         * See [pictureIn].
         */
        const val PICTURE = "picture"
        const val PICTURE_TYPE = "pictureType"

        /**
         * What a picture is of, for a tool whose later pictures in one turn
         * replace its earlier ones. Chat 979: an agent created a wireframe and
         * changed it in one turn, and the chat showed the mockup twice.
         */
        const val PICTURE_KEY = "pictureKey"

        /**
         * Whether a picture is for the model alone, said by the tool that made
         * it: `true` where the picture is how the model *looks* at something -
         * a PDF page, an attachment - rather than something made for the
         * person to see.
         *
         * Every picture used to be put in the chat as well, which is right for
         * a chart or a diagram somebody asked for and wrong for a model
         * checking a page: an agent reading sheet music called pdf_preview and
         * the person was shown a full-size render of their own PDF. A field on
         * the answer and not a list of tool names, so a tool that is added
         * says which kind it is where it makes the picture.
         */
        const val PICTURE_FOR_MODEL = "pictureForModel"

        /** What the model is told in place of where the picture went, when it went nowhere but to the model. */
        const val SEEN_ONLY_BY_YOU = "Only you see this picture: it was not put in the conversation, and the person " +
            "has not seen it. Do not speak of it as something they can see; say in words what matters in it."

        /**
         * The argument a tool that draws into the conversation takes to keep
         * one picture from the person: `false`, and it goes to the model alone,
         * as a [PICTURE_FOR_MODEL] picture does, its key still answered.
         *
         * Session 907: an agent drew a PCB layer as a PNG only to check its own
         * work, and the person was handed the render in their chat. Left out it
         * is `true`, which is how every such tool behaved before. One name, one
         * description and one reading ([keptFromPerson], applied by the loop in
         * [pictureIn]) for every tool that declares it, so no two of them can
         * come to mean different things by it.
         */
        const val SHOW = "show"

        /** What [SHOW] is told to be for, in the one line a parameter gets. */
        const val SHOW_SAID = "Decide on every call whether the person should see this picture now. false for a draft " +
            "you will look at first and may draw again: they are not shown it, and its key is still answered. " +
            "true for the one you mean them to see."

        /** [SHOW] as a tool declares it. */
        /*
         * Declared required so a model has to decide, and a grammar-bound one cannot skip it. Nothing refuses
         * a call without it: an older client, or a session's frozen tool array, still gets the picture shown.
         */
        val SHOW_PARAM = ToolParameterSpec(SHOW, SHOW_SAID, required = true)

        /**
         * Whether a call asked for its picture to be kept from the person:
         * [SHOW] false, as a boolean or as its text, since every parameter
         * reaches a model typed as a string (#537). Anything else - left out,
         * true, unreadable - is the default, which is to show it.
         */
        fun keptFromPerson(arguments: String?): Boolean = runCatching {
            keptFromPerson(jackson.readTree(arguments?.ifBlank { null } ?: return false))
        }.getOrDefault(false)

        /** [keptFromPerson] for arguments already read. */
        fun keptFromPerson(asked: tools.jackson.databind.JsonNode): Boolean = asked.path(SHOW).let { said ->
            (said.isBoolean && !said.booleanValue()) || (said.isTextual && said.stringValue().trim().equals("false", ignoreCase = true))
        }

        /** What a picture is hung on where the tool named no type. */
        const val PICTURE_DEFAULT_TYPE = "image/png"

        /**
         * As large a picture as is worth showing a model.
         *
         * Base64 characters rather than bytes, because that is what arrives.
         * Past this the tool's own answer is left exactly as it is: a model
         * being handed four megabytes of image is a context window spent on
         * one screenshot, and the tool's text still says what it made.
         */
        const val MOST_PICTURE_CHARS = 5 * 1024 * 1024

        /**
         * The picture in a tool's answer, where it put one there for the model
         * to look at.
         *
         * Null for every ordinary answer, which is almost all of them: this
         * reads two named fields and refuses anything else, so a tool that
         * happens to return a large string does not become an image by
         * accident.
         *
         * [arguments] are the call's: one that passed [SHOW] false has its
         * picture kept for the model, whatever the tool's answer said.
         */
        fun pictureIn(result: String, arguments: String? = null): Picture? = runCatching {
            val node = jackson.readTree(result)
            if (!node.isObject) return null
            val base64 = node.path(PICTURE).asString("")
            if (base64.isEmpty() || base64.length > MOST_PICTURE_CHARS) return null
            val type = node.path(PICTURE_TYPE).asString("").ifEmpty { PICTURE_DEFAULT_TYPE }
            if (!type.startsWith("image/")) return null
            val key = node.path(PICTURE_KEY).asString("").trim().ifEmpty { null }
            val forModel = node.path(PICTURE_FOR_MODEL).let { it.isBoolean && it.booleanValue() } || keptFromPerson(arguments)
            Picture(dataUrl = "data:$type;base64,$base64", type = type, chars = base64.length, key = key, forModel = forModel)
        }.getOrNull()

        /**
         * The same answer with the bytes taken out, which is what the model is
         * told the tool said.
         *
         * The picture arrives separately and a copy of it in base64 helps
         * nobody: it is the single largest thing that can land in a context
         * window, it is unreadable, and the transcript keeps whatever is
         * written here for as long as the session lives.
         */
        fun withoutPicture(result: String, picture: Picture, placed: String? = null): String = runCatching {
            val node = jackson.readTree(result)
            if (!node.isObject) return result
            val edited = (node as tools.jackson.databind.node.ObjectNode).deepCopy()
            edited.put(PICTURE, "")
            edited.put("shown", true)
            edited.put("pictureBytes", picture.chars / 4 * 3)
            // Where the picture went beside the model, said where the model reads what the tool did.
            if (picture.forModel) edited.put("onlyYouSeeIt", SEEN_ONLY_BY_YOU)
            else if (placed != null) edited.put("inConversation", placed)
            jackson.writeValueAsString(edited)
        }.getOrElse { result }

        /**
         * What `save_artifact` answers, and the only answer here with a link
         * in it.
         *
         * A saved artifact *is* a thing at an address - having one is what
         * saving it was for - so a model that wants to point at it has nothing
         * else to point with, and the markdown saves it composing the line by
         * hand around an id.
         *
         * Every other tool that makes bytes answers with a key instead. A
         * picture drawn for somebody in a chat is wanted *delivered*: handed a
         * link, a model pastes it, and a client with no document to resolve
         * the address against prints the construction. The difference is not
         * the format, it is whether the thing has an address worth having.
         *
         * Absolute, so the line still works where the answer is read: a path
         * has no host behind it once it has been copied into a mail or a
         * message.
         */
        fun savedAnswer(name: String, bytes: Long, id: Long, base: String, contentKey: String? = null): Map<String, Any> {
            val url = base.trimEnd('/') + "/api/artifacts/" + id
            return buildMap {
                put("saved", name)
                put("bytes", bytes)
                put("url", url)
                put("markdown", "[$name]($url)")
                if (contentKey != null) {
                    put("contentKey", contentKey)
                    put(
                        "note",
                        "The content is also kept under contentKey. To send or upload this file - here, or " +
                            "from the agent that asked you - pass that key to the tool that takes one, and " +
                            "name the key in your answer; never type the content back.",
                    )
                }
            }
        }

        /** One picture a tool made, on its way to a turn of its own. */
        data class Picture(
            val dataUrl: String,
            val type: String,
            val chars: Int,
            /**
             * What the picture is a picture of, where a later one in the same
             * turn shows the same thing and should take its place - a
             * wireframe's, `wireframe:<id>`. Null for every other picture,
             * each of which is its own. See [PICTURE_KEY].
             */
            val key: String? = null,
            /** Made for the model to look at, and kept from the person. See [PICTURE_FOR_MODEL]. */
            val forModel: Boolean = false,
        ) {

            /**
             * What is said above it.
             *
             * Something rather than nothing, because a turn of pure image
             * reads as a message with no words in it - and the model has just
             * called a tool, so saying which one it is looking at is the
             * difference between an answer and a guess.
             */
            fun noteFor(tool: String) =
                if (forModel) "The picture $tool just made, for you to look at. The person has not seen it."
                else "The picture $tool just made, to look at."
        }

        private val jackson = ObjectMapper()

        val ARTIFACT_TOOLS = listOf(
            ToolSpec(
                name = SAVE_ARTIFACT,
                description = "Saves a file to this workspace's Artifacts, where people can find, view and " +
                    "download it later. " +
                    "Use it only when there is no better way to put the file in front of the person who " +
                    "wants it, or when they asked for an artifact. If you are answering somebody in a chat, " +
                    "attach the file to your reply instead, with whatever tool you have been given that " +
                    "sends or uploads one - because an artifact is reached by leaving the conversation and " +
                    "finding the run it belongs to, and a file saved here and mentioned in a message has been " +
                    "filed rather than delivered. This is the right place for something a later step or a " +
                    "later day needs, and for what nobody is waiting on now. " +
                    "Send text as it stands: an SVG, a " +
                    "CSV, JSON, markdown or any source you could read is text, and encoding it to base64 " +
                    "only makes it longer and easier to get wrong. base64 is for bytes that are not text, " +
                    "like a PDF or a PNG. To change a file already saved, pass $REPLACES: the link anybody " +
                    "was sent then opens the new file, where saving it again makes a new link. " +
                    "Answers with the url it was saved at, and a contentKey the " +
                    "content is kept under in this session, for a tool that uploads or sends a file.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = "name",
                        description = "What to call the file, extension and all, like diagram.svg. Not a path.",
                        required = true,
                    ),
                    ToolParameterSpec(
                        name = "description",
                        description = "What the file is, in a sentence. This is how anybody finds it again.",
                        required = true,
                    ),
                    ToolParameterSpec(
                        name = "content",
                        description = "The file itself: the text, or base64 when base64 is true. Leave it out " +
                            "when you pass contentKey.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        name = CONTENT_KEY,
                        description = "A key another tool gave you for a file it made - a PDF, a zip, a " +
                            "picture - to save that file as it is, instead of typing it into content.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        name = "base64",
                        description = "true when content is base64 rather than text. Left out for text files.",
                    ),
                    ToolParameterSpec(
                        name = REPLACES,
                        description = "A saved artifact's key, number or link, to put this file in its place at the same address instead of saving a new one.",
                    ),
                ),
            ),
            ToolSpec(
                name = BASE64_ENCODE,
                readOnly = true,
                description = "Turns a short piece of text into base64 - a token, a header, a small value " +
                    "some API wants encoded. Not for whole files: everything it answers has to be copied " +
                    "out of here character for character, and a long one gets truncated on the way. A " +
                    "file that is text is saved and sent as text, never encoded first.",
                parameters = listOf(
                    ToolParameterSpec(name = "text", description = "The text to encode.", required = true),
                ),
            ),
            ToolSpec(
                name = BASE64_DECODE,
                readOnly = true,
                description = "Reads a short piece of base64 back as text. Refuses base64 that does not " +
                    "decode to text, and is not the way to read a whole file.",
                parameters = listOf(
                    ToolParameterSpec(name = "base64", description = "The base64 to decode.", required = true),
                ),
            ),
        )

        /** Its own, because this is asked of text rather than of a running tool. */
        private val reader = ObjectMapper()

        /**
         * Whether what came back is this class saying the tool could not be
         * run, rather than the tool's own answer.
         *
         * Every refusal above is written as `{"error": …}` and nothing else
         * here writes that shape, so the question is answerable from the text —
         * which is what a caller has. Asked here rather than spelled out again
         * by whoever wants to know, so there is one description of a failed
         * call and it sits beside the four places that produce one.
         *
         * A tool of the workspace's own that chooses to answer `{"error": …}`
         * reads as a failure too. That is the right answer rather than a
         * limitation: a tool saying that is a tool reporting it could not do
         * what was asked, and the reader wants to know either way.
         */
        fun failed(result: String): Boolean = runCatching {
            val tree = reader.readTree(result)
            tree.isObject && tree.size() == 1 && tree.has("error")
        }.getOrDefault(false)

        /** What a failed answer said, for quoting back at the model. Issue #494. */
        fun reasonIn(result: String): String? = runCatching {
            reader.readTree(result).path("error").takeIf { it.isTextual }?.stringValue()?.trim()?.ifEmpty { null }
        }.getOrNull()
    }
}

/**
 * What an agent holds, split by whether it travels on every call.
 *
 * Issue #368. Everything an agent was granted used to be declared on every
 * request, and an agent granted more than the provider accepts could not answer
 * at all - OpenAI and Azure refuse the whole request over 128 tools, and the
 * person who asked got the provider's sentence about an array being too long.
 *
 * [core] is the handful an agent uses constantly and which there are few of.
 * [searchable] is what scales - a workspace's tools, the granted MCP servers',
 * the plugins' - and what a large grant list is actually made of. Below the
 * provider's ceiling the two are put back together and nothing about a round
 * changes; above it, the searchable half is found rather than carried.
 */
data class Offering(val core: List<ToolSpec>, val searchable: List<ToolSpec>)
