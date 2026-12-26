package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.dependency.ComponentDependants
import io.mszymanski.orknux.server.dependency.DependencyKind
import io.mszymanski.orknux.server.dependency.phrases
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.llm.CHARS_PER_TOKEN
import io.mszymanski.orknux.server.llm.ResolvedMemoryBudget
import io.mszymanski.orknux.server.llm.SessionMemoryBudgets
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.attachment.ChatRoundsOutOfRangeException
import io.mszymanski.orknux.server.attachment.MAX_AT_ONCE
import io.mszymanski.orknux.server.attachment.MAX_CHAT_ROUNDS
import io.mszymanski.orknux.server.attachment.MIN_AT_ONCE
import io.mszymanski.orknux.server.attachment.MIN_CHAT_ROUNDS
import io.mszymanski.orknux.server.attachment.SubagentsAtOnceOutOfRangeException
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workflow.StepPictureTools
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.server.workspace.pageRequest
import io.mszymanski.orknux.server.workspace.sortBy
import kotlin.reflect.KMutableProperty1
import org.springframework.data.domain.Page
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import org.springframework.security.core.context.SecurityContextHolder
import java.time.OffsetDateTime

@Controller
class AgentAPI(
    private val agents: AgentRepository,
    private val workspaces: WorkspaceRepository,
    private val dependants: ComponentDependants,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val models: ModelService,
    private val revisions: ComponentRevisionRecorder,
    private val budgets: SessionMemoryBudgets,
    private val connections: WorkspaceConnectionService,
    private val builtIns: io.mszymanski.orknux.server.chat.BuiltInTools,
    /** What a new agent is granted to read: every catalog its plugins bring. Issue #4. */
    private val pluginSkills: PluginSkills,
    private val defaultGrants: DefaultGrants,
    /** What other workspaces lend this one: a model's provider, a catalog. */
    @param:org.springframework.context.annotation.Lazy
    private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    /** Whether the flag tools' marks are the agent's to change; see SessionFlagToolMarks. */
    private val flagMarks: io.mszymanski.orknux.server.flag.SessionFlagToolMarks,
    /** Where a deleted agent is kept so it can be put back; see the recycle bin. */
    private val recycleBin: io.mszymanski.orknux.server.recyclebin.RecycleBin,
    /** What a recipe's `{{var:name}}` reads; see [io.mszymanski.orknux.server.box.RecipeVariables]. */
    @param:org.springframework.context.annotation.Lazy
    private val recipeVariables: io.mszymanski.orknux.server.box.RecipeVariables,
    /** Box names for what the audit says about a binding held on one box. */
    private val boxRegistry: io.mszymanski.orknux.server.box.Boxes,
    /** What the boxes show of the recipes, which an agent's own marks are set over. */
    @param:org.springframework.context.annotation.Lazy
    private val boxRecipes: io.mszymanski.orknux.server.box.BoxRecipes,
    @param:org.springframework.context.annotation.Lazy
    private val boxes: io.mszymanski.orknux.server.box.Boxes,
    /** Where a recipe mark set mid-conversation is taken in rather than framed again. */
    private val frames: io.mszymanski.orknux.server.llm.SessionFrames,
    @param:org.springframework.context.annotation.Lazy
    private val boxRecipeRows: io.mszymanski.orknux.server.box.BoxRecipeRepository,
    /** What switching an agent does to the tasks running on it. Issue #40. */
    private val taskPauses: io.mszymanski.orknux.server.task.TaskPauses,
) {

    /**
     * The skill catalogs a new agent starts with: every catalog an enabled
     * plugin brings. Issue #4. Not the server's own, which every agent holds
     * without its name on the list - see `SkillTool.granted`.
     *
     * A plugin's catalog had to be granted by hand on every agent, so an agent
     * made in a workspace with the Slack plugin did not know how that plugin's
     * work is meant to be done until somebody went and ticked it. A skill is
     * markdown an agent reads - it runs nothing and reaches nothing - so it is
     * granted the way the built-in tools are: on, and switched off per agent
     * on its page.
     *
     * Only at creation. An agent that already exists is not given a catalog
     * by a migration, nor by a plugin installed later: before this, nothing
     * was automatic, so an existing agent without a plugin's catalog is one
     * somebody may have chosen to leave without it, and nothing stored can
     * tell that apart from one nobody looked at. Adding instructions to the
     * briefing of an agent already tuned and running changes what it does
     * without anybody in its workspace having asked - and installing a plugin
     * is an administrator's act across every workspace, so it would be done to
     * agents whose owners never saw it happen. Built-in tools are different
     * because V302's agents held them by not hiding them; a catalog is held by
     * being named.
     */
    /**
     * The skills a fresh agent has in front of it every turn rather than on
     * offer. None: Watchers was here (V338) so an agent would read it before
     * reaching for a wake-up, and it cost every conversation - a "hi"
     * included - a skill_load before the first answer. The briefing's
     * [io.mszymanski.orknux.server.chat.AgentBriefing.HOW_YOU_RUN] says what a
     * watcher is and points at the skill instead, and V757 takes it off the
     * agents V338 gave it to.
     */
    private val STARTING_ALWAYS_SKILLS = emptyList<String>()

    private fun startingCatalogs(workspaceId: Long): MutableList<String> = defaultGrants.skillCatalogsFor(workspaceId)

    /** The agent, with what its model is called: the screen shows the name. */
    private fun describe(agent: Agent) =
        AgentView(agent, agent.modelId?.let { models.model(it)?.name }, builtIns.orknuxNames(), flagMarks.withheld())

    /**
     * What this agent's memory share works out to against the model it uses.
     *
     * A field of its own rather than part of [describe], so the list of a
     * workspace's agents does not resolve a model and a budget per row to fill
     * in something only the settings screen asks for.
     *
     * Its own share where it has one and its workspace's default where it does
     * not, which is why the answer can carry a share while `memoryShare` beside
     * it is null: `inherited` on the budget says which of the two it is.
     */
    @SchemaMapping(typeName = "Agent", field = "memoryBudget")
    fun memoryBudget(agent: AgentView): SessionMemoryBudgetView =
        SessionMemoryBudgetView(budgets.resolve(agent.memoryShare, agent.workspaceId, agent.modelId))

    /**
     * What a share would work out to, before anybody saves it.
     *
     * Asked of a workspace and a model rather than of an agent, because the
     * screen setting this has an unsaved form in front of it: the model may
     * have been changed in the same edit, and a preview that read the stored
     * agent would answer for the model it used to have.
     *
     * It never fails on a share that cannot work - it reports the refusal that
     * saving would raise, in the same words, so the slider can say why while it
     * is being dragged instead of only once Save has been pressed. The mutation
     * is what actually refuses, from the same calculation.
     *
     * The workspace settings form asks the same question about the same
     * setting, so it asks it here rather than through a query of its own - with
     * [workspaceDefault] set, because the two questions differ in what may be
     * refused. A share being set as the workspace's default is not tied to one
     * model and is judged on the bounds alone; the reasoning is on
     * `SessionMemoryBudgets.resolveDefault`. A form wanting to show what that
     * default would mean against one particular model asks this same query
     * again without the flag and with that model, which is exactly the
     * per-agent question and comes back with the per-agent answer.
     */
    @QueryMapping
    fun memoryBudget(
        @Argument workspaceId: Long,
        @Argument modelId: Long?,
        @Argument share: Int?,
        @Argument workspaceDefault: Boolean?,
    ): SessionMemoryBudgetView {
        requireWorkspaceAccess(workspaceId)
        if (workspaceDefault == true) return SessionMemoryBudgetView(budgets.resolveDefault(share))
        val model = modelId?.takeIf { models.model(it)?.workspaceId == workspaceId }
        return SessionMemoryBudgetView(budgets.resolve(share, workspaceId, model))
    }

    /**
     * The columns this list can be put in the order of. Issue #358.
     *
     * Status is whether the agent is switched on, which is what the column
     * draws; nothing else on the row is stored anywhere else.
     */
    private val AGENT_ORDERS = mapOf(
        "NAME" to listOf("name"),
        "DESCRIPTION" to listOf("description", "name"),
        "STATUS" to listOf("enabled", "name"),
    )

    @QueryMapping
    /** @param search what to look for in the name and the description, or null for all of them. */
    fun workspaceAgents(
        @Argument workspaceId: Long,
        @Argument page: Int?,
        @Argument size: Int?,
        @Argument search: String?,
        @Argument order: String?,
        @Argument ascending: Boolean?,
    ): AgentPage {
        requireWorkspaceAccess(workspaceId)
        val pageable = pageRequest(page, size, sortBy(order, ascending, AGENT_ORDERS, "NAME"))
        val looking = search?.trim().orEmpty()

        val found = if (looking.isEmpty()) {
            agents.findByWorkspaceId(workspaceId, pageable)
        } else {
            agents.searching(workspaceId, looking, pageable)
        }
        /*
         * What every row would otherwise ask for itself, asked once for the page:
         * the orknux_* names are the same list for every agent and building it
         * reads the tracker's statuses, and the model names are one workspace's
         * models. A model found elsewhere is still named, by the lookup a single
         * agent uses. Issue #616.
         */
        val orknuxNames = builtIns.orknuxNames()
        val withheld = flagMarks.withheld()
        val modelNames = if (found.content.any { it.modelId != null }) {
            models.models(workspaceId).associate { it.id to it.name }
        } else {
            emptyMap()
        }
        return AgentPage(found) { agent ->
            val modelName = agent.modelId?.let { modelNames[it] ?: models.model(it)?.name }
            AgentView(agent, modelName, orknuxNames, withheld)
        }
    }

    @QueryMapping
    fun agent(@Argument id: Long): AgentView? {
        val agent = agents.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return null
        return describe(agent)
    }

    @MutationMapping
    @Transactional
    fun createAgent(@Argument input: CreateAgentInput): AgentView {
        val name = input.name.trim()
        if (name.isEmpty()) throw AgentNameInvalidException()
        requireWorkspaceAccess(input.workspaceId)
        if (agents.findByWorkspaceIdAndName(input.workspaceId, name) != null) throw AgentNameTakenException(name)

        val agent = agents.save(
            Agent(
                workspaceId = input.workspaceId,
                name = name,
                type = input.type,
                description = input.description?.trim()?.ifEmpty { null },
                systemPrompt = input.systemPrompt?.trim()?.ifEmpty { null },
                // The bot icon, unless the caller named one. A fresh agent draws
                // as a bot rather than as the node kind's plain default. Issue #415.
                icon = input.icon?.trim()?.ifEmpty { null } ?: DEFAULT_AGENT_ICON,
                // Nothing of the workspace's, and every built-in: a fresh agent
                // hides none, and hiding is the only thing stored. Issue #455.
                requiredTools = startingAlways(input.orknuxAccess ?: STARTS_WITH_ORKNUX_ACCESS),
                // Less the orknux_* tools that take away what people made, which start hidden.
                hiddenTools = builtIns.orknuxStartsHidden().toMutableList(),
                // And the person's Chrome, the one reaching built-in a new agent is given. See STARTS_GRANTED.
                tools = BuiltInTools.STARTS_GRANTED.toMutableList(),
                // Carrying only what is marked Always, and finding the rest, unless asked otherwise. See STARTS_CARRYING.
                maxTools = if (input.carryAllTools == true) null else STARTS_CARRYING,
                // And the skills the server brings, for the same reason: they
                // are what a command means, and an agent that holds none has no
                // commands to tell anybody about. Issue #471. With every
                // plugin's catalog beside them; see startingCatalogs. Issue #4.
                skillCatalogs = startingCatalogs(input.workspaceId),
                // Every memory catalog the workspace has, which it may untick. See DefaultGrants.
                memoryCatalogs = defaultGrants.memoryCatalogsFor(input.workspaceId),
                // The connections marked to be given to every new agent; the caller's list, below, replaces them.
                connections = defaultGrants.connectionsFor(input.workspaceId),
                requiredSkills = STARTING_ALWAYS_SKILLS.toMutableList(),
                // May ask orknux about orknux unless the caller says not: an agent
                // that can read the workspace it lives in is the one people expect.
                // New agents only - the column's default leaves existing ones as they were.
                orknuxAccess = input.orknuxAccess ?: STARTS_WITH_ORKNUX_ACCESS,
                // May ask the person for more tools unless the caller says not.
                mayAskForTools = input.mayAskForTools ?: true,
                lastModifiedBy = currentUser(),
            ).also { made ->
                input.boxLabels?.let { made.boxLabels = it }
                input.delegatedTools?.let { delegate(made, it) }
                input.blockedTools?.let { block(made, it) }
            },
        )
        auditRecorder.record(input.workspaceId, WorkspaceAuditCategory.AGENT, "Agent $name created")
        if (agent.boxLabels.isNotEmpty()) {
            auditRecorder.record(
                input.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent $name boxes set to ${agent.boxLabels.joinToString(", ")}",
            )
        }
        return describe(agent)
    }

    /**
     * Makes an agent out of a model, in one press, from the Models screen.
     *
     * The other half of issue #295. Taking the bare model away closed the short
     * path somebody had for finding out whether a model they had just added
     * actually works, and what was left in its place was: build an agent by
     * hand, name it, choose its model, save it, chat to it, delete it. This is
     * that path, one press long, and it leaves behind a real agent rather than
     * something to throw away.
     *
     * **What it is granted: nothing of the workspace's.** No tools of its own,
     * no skills, no MCP servers, no catalogues, no orknux access.
     * Granting is a deliberate act - it is what an agent's whole settings page
     * is for - and an action that quietly handed out capabilities because it
     * was convenient would be the worst possible place in this product to be
     * generous. What comes back is a bare agent, which is a thing you then
     * dress. It is not a bare *model*: it has a name, a page, a system prompt
     * it can be given, memory, and somewhere for every grant to go, and those
     * are the whole of the difference. The server's own built-ins - the note,
     * the clock, saving a file, finishing a turn - are on, as they are for an
     * agent made by hand: they reach nothing of the workspace's, and an agent
     * without them is one nobody asked for. Issue #444.
     *
     * **What it is called: the model's own name**, and where that is taken, the
     * same with a number after it. Derived rather than asked for, because asking
     * would be a dialog and a dialog is the thing this replaces; the name is on
     * the agent's page to be changed the moment it is wrong. The retry is not
     * decoration - `uk_agent_workspace_name` is a unique constraint and pressing
     * this twice on the same model is the obvious thing to do.
     *
     * **Where it lands** is the agent's page, and that is the caller's to do
     * with what comes back. Not a chat: this would then open a conversation on
     * every press, and a sidebar filling with untitled chats because somebody
     * was checking their models is a worse answer than one more click. The page
     * is also where the derived name and the empty grants are visible, which is
     * what somebody who has just pressed an unfamiliar button wants to see.
     */
    @MutationMapping
    @Transactional
    fun createAgentForModel(@Argument modelId: Long): AgentView {
        val model = models.model(modelId) ?: throw AgentModelUnusableException("That model no longer exists")
        requireWorkspaceAccess(model.workspaceId)
        // The same sentence a task refuses a transcription model with. An agent
        // whose model cannot hold a conversation is an agent that cannot answer,
        // and finding that out on the first message is finding it out too late.
        if (model.kind != ModelKind.CHAT) {
            throw AgentModelUnusableException("${model.name} does not answer questions")
        }

        val agent = agents.save(
            Agent(
                workspaceId = model.workspaceId,
                name = available(model.workspaceId, model.name),
                type = AgentType.LLM,
                modelId = model.id,
                // The bot icon, the same default a hand-made agent takes. Issue #415.
                icon = DEFAULT_AGENT_ICON,
                // As a hand-made agent: nothing hidden, so every built-in. #455.
                requiredTools = startingAlways(STARTS_WITH_ORKNUX_ACCESS),
                hiddenTools = builtIns.orknuxStartsHidden().toMutableList(),
                // As a hand-made agent: the person's Chrome. See STARTS_GRANTED.
                tools = BuiltInTools.STARTS_GRANTED.toMutableList(),
                // And as a hand-made agent, carrying only what is marked Always. See STARTS_CARRYING.
                maxTools = STARTS_CARRYING,
                // And the server's own skills and its plugins', as a hand-made
                // agent has. Still nothing of the workspace's, which is what the
                // paragraph above is about: these catalogs are the
                // installation's, and a skill runs nothing. Issues #471 and #4.
                skillCatalogs = startingCatalogs(model.workspaceId),
                memoryCatalogs = defaultGrants.memoryCatalogsFor(model.workspaceId),
                connections = defaultGrants.connectionsFor(model.workspaceId),
                requiredSkills = STARTING_ALWAYS_SKILLS.toMutableList(),
                // As a hand-made agent: it may ask orknux about orknux.
                orknuxAccess = STARTS_WITH_ORKNUX_ACCESS,
                lastModifiedBy = currentUser(),
            ),
        )
        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} created")
        return describe(agent)
    }

    /**
     * [wanted], or the first "[wanted] n" nobody has taken.
     *
     * Read rather than caught. A `DataIntegrityViolationException` from the
     * unique constraint arrives with the transaction already marked for
     * rollback, so catching it to try again inside one is catching something
     * that cannot be recovered from here - the retry has to happen before the
     * insert, not after it. Two people pressing at the same instant still race,
     * and the loser gets the constraint's refusal, which is the right answer for
     * a collision this cannot see.
     *
     * Bounded, because an unbounded loop against a database is a way to hang a
     * request. A hundred agents named after one model is somebody's script, not
     * somebody's afternoon, and it is told so.
     */
    private fun available(workspaceId: Long, wanted: String): String {
        val taken = agents.findByWorkspaceId(workspaceId, Sort.by("name")).map { it.name }.toSet()
        if (wanted !in taken) return wanted
        for (n in 2..MOST_OF_ONE_NAME) {
            val tried = "$wanted $n"
            if (tried !in taken) return tried
        }
        throw AgentNameTakenException(wanted)
    }

    /** Backs the agent settings form. */
    @MutationMapping
    @Transactional
    fun updateAgent(@Argument id: Long, @Argument input: UpdateAgentInput): AgentView {
        val name = input.name.trim()
        if (name.isEmpty()) throw AgentNameInvalidException()

        // A temporary agent is its conversation's, made and dismissed there; it has no settings page.
        val agent = agents.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) && !it.temporary }
            ?: throw AgentNotFoundException(id)
        if (name != agent.name && agents.findByWorkspaceIdAndName(agent.workspaceId, name) != null) {
            throw AgentNameTakenException(name)
        }

        // What it is about to stop being. An agent has no draft, so a save is a
        // version; the recorder holds that rule, this door only reports.
        revisions.saved(agent)
        val loaded = AgentLists.of(agent)

        val previousName = agent.name
        val previousDescription = agent.description
        val previousPrompt = agent.systemPrompt
        val previousServers = agent.mcpServers.toList()
        val previousOrknux = agent.orknuxAccess
        val previousMayAsk = agent.mayAskForTools
        val previousCatalogs = agent.memoryCatalogs.toList()
        val previousSecretCatalogs = agent.secretCatalogs.toList()
        val previousVariableCatalogs = agent.variableCatalogs.toList()
        val previousRecipeVariables = agent.recipeVariables.toList()
        val previousSkillCatalogs = agent.skillCatalogs.toList()
        // Everything it could call before this save: its grants and the
        // built-ins it had not hidden, so the audit reads the same either side
        // of #455 changing where a built-in's answer is kept.
        val previousTools = (agent.tools + BuiltInTools.grantedTo(agent)).distinct()
        val previousConnections = agent.connections.toList()
        val previousAgents = agent.agents.toList()
        val previousAdvisors = agent.advisors.map { it.copy() }
        val previousShare = agent.memoryShare
        val previousBoxLabels = agent.boxLabels
        val previousDelegated = agent.delegatedTools.toList()
        val previousBlocked = agent.blockedTools.toList()
        val previousCreatable = agent.creatableModelIds.toList()

        agent.name = name
        agent.description = input.description?.trim()?.ifEmpty { null }
        agent.systemPrompt = input.systemPrompt?.trim()?.ifEmpty { null }
        // Sent whenever the form saves, so null is "no icon" rather than "not
        // mentioned" — which is what lets Clear clear it.
        agent.icon = input.icon?.trim()?.ifEmpty { null }
        if (input.type != null) agent.type = input.type
        // A model from another workspace is not this agent's to use.
        val previousModel = agent.modelId
        agent.modelId = input.modelId?.let {
            val model = models.model(it) ?: throw AgentModelUnusableException("That model no longer exists")
            if (model.workspaceId != agent.workspaceId && !sharing.providerLentTo(agent.workspaceId, model.providerId)) {
                throw AgentModelUnusableException("That model belongs to another workspace")
            }
            // The sentence createAgentForModel refuses with, and only when the
            // model changes: an agent already holding one is left to be fixed,
            // not made unsaveable. Every door reaches this, the orknux_* tools too.
            if (model.id != previousModel && model.kind != ModelKind.CHAT) {
                throw AgentModelUnusableException("${model.name} does not answer questions")
            }
            model.id
        }

        /*
         * Refused here rather than found out at the provider.
         *
         * Raising this is not free and not obviously bounded: a share too large
         * for the window is a request the provider rejects, on somebody's turn,
         * after the money for the tokens that did fit has been spent. The
         * refusal needs the model, so it is judged after the model is set and
         * against the one being saved rather than the one that was there.
         *
         * Sent whenever the form saves, so null is "the default" rather than
         * "not mentioned" - the same rule the icon follows, and what lets the
         * screen put it back to the default it started on.
         */
        agent.memoryShare = input.memoryShare
        if (input.memoryShare != null) {
            budgets.resolve(input.memoryShare, agent.workspaceId, agent.modelId).refusal
                ?.let { throw AgentMemoryShareUnusableException(it) }
        }

        /*
         * The same rule for the rounds: sent on every save, so null is "follow
         * the installation" and a number is this agent's own. Refused outside
         * the bounds the installation setting uses, because an agent talking to
         * itself for ever is the thing the ceiling exists to stop and a number
         * below two is an agent that cannot use the tools it was given.
         */
        val roundsWere = agent.maxRounds
        val chattinessWas = agent.chattiness
        val initiativeWas = agent.initiative
        // Left out, left alone: an older client or a tool updating something else.
        input.chattiness?.let { agent.chattiness = it }
        input.initiative?.let { agent.initiative = it }
        input.maxRounds?.let {
            if (it !in MIN_CHAT_ROUNDS..MAX_CHAT_ROUNDS) throw ChatRoundsOutOfRangeException(it)
        }
        agent.maxRounds = input.maxRounds
        // The same rule again: sent on every save, null following Admin -> Settings.
        val atOnceWas = agent.maxSubagentsAtOnce
        input.maxSubagentsAtOnce?.let {
            if (it !in MIN_AT_ONCE..MAX_AT_ONCE) throw SubagentsAtOnceOutOfRangeException(it)
        }
        agent.maxSubagentsAtOnce = input.maxSubagentsAtOnce
        /*
         * And how hard its model thinks: sent on every save, null the
         * provider's default. Checked against the model it answers with, as a
         * chat's own effort is, so a word its provider does not take is refused
         * here rather than by the provider on the first turn.
         */
        val effortWas = agent.reasoningEffort
        val effort = input.reasoningEffort?.trim()?.ifEmpty { null }
        // The word the agent already held, sent back beside another model, is the old model's setting and not a
        // choice for the new one: it goes with the model it was for. Refused, no agent with one could be moved to a
        // provider that takes none - whose form draws no field to clear it in.
        val carriedOver = effort != null && effort == effortWas && agent.modelId != previousModel
        agent.reasoningEffort = when {
            effort == null -> null
            // Untouched, it is kept: the model's list may have changed since, and that is no reason to refuse a new name (#149).
            effort == effortWas && !carriedOver -> effort
            carriedOver -> agent.modelId?.let { runCatching { models.heldReasoningEffort(it, effort) }.getOrNull() }
            else -> agent.modelId?.let { models.heldReasoningEffort(it, effort) } ?: effort
        }

        if (input.mcpServers != null) {
            // Keep the given order, dropping blanks and repeats.
            agent.mcpServers = input.mcpServers.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        if (input.orknuxAccess != null) agent.orknuxAccess = input.orknuxAccess
        if (input.mayAskForTools != null) agent.mayAskForTools = input.mayAskForTools
        // Which boxes it may open a session on, by label. Null leaves it alone.
        if (input.boxLabels != null) agent.boxLabels = input.boxLabels
        if (input.memoryCatalogs != null) {
            agent.memoryCatalogs =
                input.memoryCatalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        if (input.skillCatalogs != null) {
            agent.skillCatalogs =
                input.skillCatalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        // A lent catalog is granted as share:<id>, and only while it is lent here.
        val lent = sharing.catalogsLentTo(agent.workspaceId).map { sharing.grantOf(it.first) }.toSet()
        listOfNotNull(input.secretCatalogs, input.variableCatalogs).flatten().map { it.trim() }
            .firstOrNull { it.startsWith(io.mszymanski.orknux.server.sharing.WorkspaceSharing.GRANT_PREFIX) && it !in lent }
            ?.let { throw AgentCatalogNotLentException(it) }
        if (input.secretCatalogs != null) {
            agent.secretCatalogs =
                input.secretCatalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        if (input.variableCatalogs != null) {
            agent.variableCatalogs =
                input.variableCatalogs.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        if (input.recipeVariables != null) agent.recipeVariables = recipeVariablesOf(agent.workspaceId, input.recipeVariables, agent.recipeVariables)
        /*
         * What each skill inside those catalogs does. Issue #480.
         *
         * Two lists and not a state per skill, for the reason the built-in
         * tools store the exception: a skill added to a granted catalog next
         * month should arrive offered rather than switched off because nobody
         * went back and ticked it. Hidden is the id taken out of reach, Always
         * is the page put in front of the model every turn, and a skill in
         * neither list is offered - which is every skill on every agent until
         * somebody says otherwise.
         *
         * Held apart from the catalog grant above and applied after it, so a
         * request that changes both is answered in the order the screen means:
         * scope first, then what happens inside it.
         */
        if (input.hiddenSkills != null) {
            agent.hiddenSkills =
                input.hiddenSkills.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
        }
        if (input.requiredSkills != null) {
            agent.requiredSkills =
                input.requiredSkills.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
            val always = agent.requiredSkills.map { it.lowercase() }.toSet()
            agent.embeddedSkills = agent.embeddedSkills.filterNot { it.lowercase() in always }.toMutableList()
        }
        /*
         * Always and Embedded are two answers to one question - how a skill is
         * put in force - so a skill holds one of them. The list a request names
         * takes the skill from the other, and where a request names both,
         * Embedded is the one kept.
         */
        if (input.embeddedSkills != null) {
            agent.embeddedSkills =
                input.embeddedSkills.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()
            val embedded = agent.embeddedSkills.map { it.lowercase() }.toSet()
            agent.requiredSkills = agent.requiredSkills.filterNot { it.lowercase() in embedded }.toMutableList()
        }
        /*
         * A mark on a skill that is hidden says two things at once, and the
         * hiding is the one that was meant: a person who pressed a row round to
         * Hide is not asking for its page every turn. Dropped rather than kept,
         * so the stored state is the one the screen drew.
         */
        val hiddenIds = agent.hiddenSkills.map { it.lowercase() }.toSet()
        agent.requiredSkills = agent.requiredSkills.filterNot { it.lowercase() in hiddenIds }.toMutableList()
        agent.embeddedSkills = agent.embeddedSkills.filterNot { it.lowercase() in hiddenIds }.toMutableList()
        if (input.tools != null) {
            /*
             * One list in, two out. Issue #455.
             *
             * The form sends every tool row it drew as one list of names, the
             * built-ins among them, which is what it has always sent. What is
             * stored is a grant for the workspace's and the plugins' tools, and
             * for the built-ins the opposite: the ones *not* in what arrived,
             * so a built-in written after today is in nobody's hidden list and
             * is therefore on. A caller that sends only workspace tools - the
             * MCP, a script - hides every built-in, which is the same thing the
             * old list-of-grants did and is what "these are its tools" means.
             */
            val given = input.tools.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            /*
             * The ones that reach outside stay in `tools`, named to be had
             * rather than named to be refused. Issues #509 and #510: an http
             * call and a web search are off until somebody asks for them, so
             * the grant has to be a positive list - the inverted one below
             * would switch a new one on everywhere the day it shipped.
             */
            val orknuxNames = builtIns.orknuxNames()
            agent.tools = given
                .filter { (!BuiltInTools.switchable(it) || BuiltInTools.reaches(it)) && it !in orknuxNames }
                .toMutableList()
            /*
             * And the built-ins, which are only this agent's to hide where the
             * workspace has said so. Issue #482.
             *
             * The tools the server brings are what the product is built on,
             * and an agent missing one behaves in ways nothing here can stand
             * behind - so while a workspace has not said it will take that
             * risk, every built-in stays offered whatever arrives here. The
             * screen draws those rows fixed with the reason on hover, so
             * nothing is asking for it; this is what makes the rule true for
             * the doors that are not the screen - the MCP, a script, an import
             * - without turning each of them into a refusal somebody has to
             * handle.
             */
            val allowed = workspaces.findByIdOrNull(agent.workspaceId)?.unsafeBuiltInTools == true
            val orknuxHidden = agent.hiddenTools.filter { it in orknuxNames }
            // The optional ones are the agent's to hide either way.
            agent.hiddenTools = BuiltInTools.hiddenBy(given).filter { allowed || it in BuiltInTools.OPTIONAL }.toMutableList()
            /*
             * And the orknux_* tools, one by one: a name absent from what arrived
             * is hidden, as a built-in is. Not behind the unsafe switch - hiding
             * one narrows what an agent may do to the workspace, which is the
             * careful direction. Only while the grant is on, when the form draws
             * those rows; with it off nothing arrives for them, and what the
             * agent had hidden is kept rather than read as "hide them all".
             */
            agent.hiddenTools.addAll(
                if (agent.orknuxAccess) orknuxNames.filter { it !in given } else orknuxHidden,
            )
            /*
             * The reaching ones are not gated by that switch, deliberately. It
             * exists to stop somebody quietly crippling an agent by hiding what
             * it needs, and switching *off* something that makes requests to
             * somewhere else is the cautious direction - making an
             * administrator accept a scary workspace setting before they may do
             * the careful thing teaches the wrong lesson about the setting.
             */
        }
        /*
         * The three switches that were columns, kept as a way of saying the same
         * thing about the grant list. Issue #444.
         *
         * `save_artifact`, `finish_answer` and `picture_link` are names in
         * `tools` now, and the form sends them there. A caller still sending
         * the boolean - the API, a script written against 0.9.9 - gets what it
         * asked for: on puts the name in the list and marks it Always, which is
         * what the switch always meant, and off takes it out. Read after
         * `tools` so that a request naming both is answered by the switch, which
         * is the more specific statement.
         */
        input.artifactAccess?.let { on -> AgentTools.ARTIFACT_TOOL_NAMES.forEach { switched(agent, it, on) } }
        input.finishAccess?.let { switched(agent, FinishAnswerTools.FINISH, it) }
        input.pictureLinkAccess?.let { switched(agent, StepPictureTools.LINK, it) }
        if (input.delegatedTools != null || input.tools != null) {
            delegate(agent, input.delegatedTools ?: agent.delegatedTools)
        }
        input.blockedTools?.let { block(agent, it) }
        if (input.creatableModelIds != null) {
            // The models it may create agents with: this workspace's, or a lent provider's, and ones that answer.
            agent.creatableModelIds = input.creatableModelIds.distinct().onEach { id ->
                val model = models.model(id) ?: throw AgentModelUnusableException("That model no longer exists")
                if (model.workspaceId != agent.workspaceId && !sharing.providerLentTo(agent.workspaceId, model.providerId)) {
                    throw AgentModelUnusableException("That model belongs to another workspace")
                }
                if (model.kind != ModelKind.CHAT) throw AgentModelUnusableException("${model.name} does not answer questions")
            }.toMutableList()
        }
        if (input.carryAllTools == true) {
            // The field emptied: no ceiling of its own, so the provider's. A null maxTools
            // cannot say this, because null is what leaves it alone.
            agent.maxTools = null
        } else if (input.maxTools != null) {
            if (input.maxTools !in MIN_AGENT_TOOLS..MAX_AGENT_TOOLS) throw AgentToolLimitUnusableException(input.maxTools)
            agent.maxTools = input.maxTools
        }
        if (input.requiredTools != null) {
            /*
             * Only what is granted. A tool marked required and not granted is a
             * row the screen cannot draw and a name nothing resolves, so it is
             * dropped rather than stored - and the grant is what decides, which
             * is why this is applied after `tools` above.
             */
            val granted = held(agent)
            agent.requiredTools = input.requiredTools
                .map { it.trim() }
                .filter { it.isNotEmpty() && it in granted }
                .distinct()
                .toMutableList()
        }
        /*
         * Orknux access given on a save that sent no marks - the MCP, a script -
         * brings its tools in as a new agent's start has them: at Offer, unless
         * [BuiltInTools.startsOffered] says one starts at Always. The form sends
         * the marks it drew, which is the same unless somebody changed one.
         */
        if (agent.orknuxAccess && !previousOrknux && input.requiredTools == null) {
            builtIns.orknuxNames()
                .filter { it !in agent.hiddenTools && it !in agent.requiredTools && !BuiltInTools.startsOffered(it) }
                .forEach { agent.requiredTools.add(it) }
        }
        // And the same rule where the marks were not sent: a grant taken away
        // takes its Always mark with it, or the mark names a tool nothing resolves.
        agent.requiredTools.retainAll(held(agent))
        /*
         * And finish_answer and the skill tools carried, while the workspace
         * keeps its built-ins fixed. finish_answer is the only way an agent that
         * must come back later does, and the skill tools are what the briefing
         * makes the first step of every piece of work; an agent under a ceiling
         * holding either at Offer found them behind the tool search. The form
         * draws those rows fixed at Always; this is what makes that true, from
         * every door. See BuiltInTools.FIXED_ALWAYS; V330 and V600 marked the
         * agents that predate it.
         */
        val unsafe = workspaces.findByIdOrNull(agent.workspaceId)?.unsafeBuiltInTools == true
        if (!unsafe) {
            val holding = held(agent)
            BuiltInTools.FIXED_ALWAYS
                .filter { it in holding && it !in agent.requiredTools }
                .forEach { agent.requiredTools.add(it) }
        }
        // And the flag tools at Always while Admin Settings keeps their marks; put back rather than refused.
        flagMarks.hold(agent)
        if (input.connectionIds != null) {
            // Another workspace's connection is not this agent's to be granted -
            // unless that workspace lends it this one - so the id is checked here
            // rather than trusted into the briefing. One it already held and can
            // use no longer is not being granted: it was deleted, or came back
            // with an older version. It is dropped, because refused it stopped
            // every other change to the agent from being saved.
            agent.connections = input.connectionIds.distinct().filter { id ->
                val usable = connections.workspaceConnection(id)?.let { sharing.connectionUsable(agent.workspaceId, id, it.workspaceId) } == true
                if (!usable && id !in previousConnections) throw AgentConnectionUnusableException(id)
                usable
            }.toMutableList()
        }
        if (input.agentIds != null) {
            /*
             * Another workspace's agent is not this one's to be granted, and
             * neither is itself: an agent that may ask itself is a round spent
             * asking the question again, and the only thing stopping it going
             * on is the round limit. Both are refused here rather than left for
             * the tool to work out.
             */
            agent.agents = input.agentIds.distinct().filter { id ->
                if (id == agent.id) throw AgentCannotAskItselfException(agent.name)
                val reachable = agents.findByIdOrNull(id)?.workspaceId == agent.workspaceId
                // As a connection above: one it already held and that is gone is dropped, not a grant being asked for.
                if (!reachable && id !in previousAgents) throw AgentUnreachableException(id)
                reachable
            }.toMutableList()
        }
        if (input.advisors != null) {
            // The rules of the agents it may ask, above: not itself, and only this workspace's.
            agent.advisors = input.advisors.distinctBy { it.agentId }.filter { one ->
                if (one.agentId == agent.id) throw AgentCannotAskItselfException(agent.name)
                val reachable = agents.findByIdOrNull(one.agentId)?.let { it.workspaceId == agent.workspaceId && !it.temporary } == true
                if (!reachable && previousAdvisors.none { it.advisorId == one.agentId }) throw AgentUnreachableException(one.agentId)
                reachable
            }.map { one ->
                val sentence = one.whenToAsk?.trim()?.ifEmpty { null }
                if (sentence != null && sentence.length > ADVISOR_SENTENCE_LENGTH) throw AgentAdvisorSentenceTooLongException(ADVISOR_SENTENCE_LENGTH)
                AgentAdvisor(one.agentId, sentence, one.seesConversation ?: true, one.mustAsk ?: AdvisorMoment.WHEN_IT_DECIDES)
            }.toMutableList()
        }
        if (input.maxAdvisorQuestions != null) {
            val most = io.mszymanski.orknux.server.chat.AdvisorTools.MOST_QUESTIONS
            if (input.maxAdvisorQuestions !in 1..most) throw AgentAdvisorQuestionsInvalidException(most)
            agent.maxAdvisorQuestions = input.maxAdvisorQuestions
        }
        loaded.keepUnchanged(agent)
        agent.lastModifiedAt = OffsetDateTime.now()
        agent.lastModifiedBy = currentUser()

        recordChanges(
            agent,
            previousName,
            previousDescription,
            previousPrompt,
            previousServers,
            previousOrknux,
            previousMayAsk,
        )
        /*
         * Its own entry: this is the grant that lets an agent run commands in a
         * sandbox, and somebody reading the log later needs to know when an
         * agent first could.
         */
        if (agent.boxLabels != previousBoxLabels) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                if (agent.boxLabels.isEmpty()) {
                    "Agent ${agent.name} boxes cleared"
                } else {
                    "Agent ${agent.name} boxes set to ${agent.boxLabels.joinToString(", ")}"
                },
            )
        }
        (agent.delegatedTools - previousDelegated.toSet()).forEach { tool ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} may hand on tool $tool to agents it creates")
        }
        (previousDelegated - agent.delegatedTools.toSet()).forEach { tool ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} no longer hands on tool $tool")
        }
        (agent.blockedTools - previousBlocked.toSet()).forEach { tool ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name}: $tool blocked")
        }
        (previousBlocked - agent.blockedTools.toSet()).forEach { tool ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name}: $tool unblocked")
        }
        // What an advisor is shown is where the conversation goes, so a change to its terms is recorded as well.
        if (agent.advisors.toList() != previousAdvisors) {
            val named = agent.advisors.joinToString(", ") { one ->
                (agents.findByIdOrNull(one.advisorId)?.name ?: "#${one.advisorId}") + if (one.seesConversation) " (sees the conversation)" else ""
            }
            auditRecorder.record(
                agent.workspaceId, WorkspaceAuditCategory.AGENT,
                if (named.isEmpty()) "Agent ${agent.name} advisors cleared" else "Agent ${agent.name} advisors set to $named",
            )
        }
        (agent.creatableModelIds - previousCreatable.toSet()).forEach { id ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} may create agents with model ${models.model(id)?.name ?: id}",
            )
        }
        (previousCreatable - agent.creatableModelIds.toSet()).forEach { id ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} may no longer create agents with model ${models.model(id)?.name ?: id}",
            )
        }
        if (agent.modelId != previousModel) {
            val named = agent.modelId?.let { models.model(it)?.name }
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                if (named == null) "Agent ${agent.name} model cleared" else "Agent ${agent.name} model set to $named",
            )
        }
        /*
         * Its own entry, because it changes what every turn costs.
         *
         * A share raised is more of the window bought on every request this
         * agent makes from then on, and a bill that grew is a question somebody
         * asks the audit log rather than the agent.
         */
        if (agent.chattiness != chattinessWas) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} progress messages set to ${agent.chattiness.name.lowercase()}",
            )
        }
        if (agent.initiative != initiativeWas) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} initiative set to ${agent.initiative.name.lowercase()}",
            )
        }
        if (agent.maxRounds != roundsWere) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                agent.maxRounds?.let { "Agent ${agent.name} given $it rounds of tool calls" }
                    ?: "Agent ${agent.name} rounds reset to the installation's",
            )
        }
        if (agent.reasoningEffort != effortWas) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                agent.reasoningEffort?.let { "Agent ${agent.name} reasoning effort set to $it" }
                    ?: "Agent ${agent.name} reasoning effort reset to the model's default",
            )
        }
        if (agent.maxSubagentsAtOnce != atOnceWas) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                agent.maxSubagentsAtOnce?.let { "Agent ${agent.name} may have $it asked agents working at once" }
                    ?: "Agent ${agent.name} asked agents at once reset to the installation's",
            )
        }
        if (agent.memoryShare != previousShare) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                agent.memoryShare?.let { "Agent ${agent.name} memory set to $it% of its model's context window" }
                    ?: "Agent ${agent.name} memory reset to the default",
            )
        }
        // A grant is worth an entry of its own: it changes what an agent can read.
        (agent.memoryCatalogs - previousCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} given memory catalog $catalog",
            )
        }
        (previousCatalogs - agent.memoryCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} no longer reads memory catalog $catalog",
            )
        }
        // The secrets grant most of all: it is what an agent may hand a command.
        (agent.secretCatalogs - previousSecretCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} given the secrets of catalog $catalog")
        }
        (previousSecretCatalogs - agent.secretCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} no longer uses the secrets of catalog $catalog")
        }
        (agent.variableCatalogs - previousVariableCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} given the variables of catalog $catalog")
        }
        // A recipe slot filled is a variable handed to every box command, so it is said as the secrets grant is.
        val onBox = { ref: String? -> ref?.let { " on box " + (boxRegistry.byId(it)?.name ?: it) }.orEmpty() }
        (agent.recipeVariables - previousRecipeVariables.toSet()).forEach { bound ->
            auditRecorder.record(
                agent.workspaceId, WorkspaceAuditCategory.AGENT,
                when {
                    bound.literal != null -> "Agent ${agent.name}: recipe parameter ${bound.parameter} set to a typed value${onBox(bound.boxRef)}"
                    else -> "Agent ${agent.name}: recipe variable ${bound.parameter} reads ${bound.catalog} / ${bound.variable}${onBox(bound.boxRef)}"
                },
            )
        }
        (previousRecipeVariables.map { it.parameter to it.boxRef } - agent.recipeVariables.map { it.parameter to it.boxRef }.toSet()).forEach { (parameter, box) ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name}: recipe variable $parameter no longer set${onBox(box)}")
        }
        (previousVariableCatalogs - agent.variableCatalogs.toSet()).forEach { catalog ->
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} no longer reads the variables of catalog $catalog")
        }
        /*
         * Not the built-in catalog: every agent holds it whatever its list says
         * (SkillTool.granted), so the form no longer sends it, and an agent that
         * had it stored losing it on its next save changes nothing it can do.
         */
        (agent.skillCatalogs - previousSkillCatalogs.toSet() - BuiltInSkills.CATALOG).forEach { catalog ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} given skill catalog $catalog",
            )
        }
        (previousSkillCatalogs - agent.skillCatalogs.toSet() - BuiltInSkills.CATALOG).forEach { catalog ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} no longer draws on skill catalog $catalog",
            )
        }
        // Worth its own entry above all the others: this one changes what an
        // agent can do, not just what it can read.
        val nowTools = (agent.tools + BuiltInTools.grantedTo(agent)).distinct()
        (nowTools - previousTools.toSet()).forEach { tool ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} given tool $tool",
            )
        }
        (previousTools - nowTools.toSet()).forEach { tool ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} can no longer call tool $tool",
            )
        }
        // By name where the connection still answers to its id, because a log
        // line saying "connection 9" answers nobody's question.
        (agent.connections - previousConnections.toSet()).forEach { granted ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} given connection ${connections.workspaceConnection(granted)?.name ?: granted}",
            )
        }
        (previousConnections - agent.connections.toSet()).forEach { taken ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} no longer holds connection ${connections.workspaceConnection(taken)?.name ?: taken}",
            )
        }
        return describe(agent)
    }

    @MutationMapping
    @Transactional
    fun setAgentEnabled(@Argument id: Long, @Argument enabled: Boolean): AgentView {
        val agent = agents.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) && !it.temporary }
            ?: throw AgentNotFoundException(id)
        // The toggle is a save: it changes what the workspace has.
        revisions.saved(agent)
        agent.enabled = enabled
        agent.lastModifiedAt = OffsetDateTime.now()
        agent.lastModifiedBy = currentUser()
        auditRecorder.record(
            agent.workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Agent ${agent.name} ${if (enabled) "enabled" else "disabled"}",
        )
        // Its tasks pause rather than fail, and carry on when it is back. #40.
        taskPauses.agentSwitched(agent, enabled, currentUser()).forEach { task ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.TASK,
                "Task ${task.title} ${if (enabled) "resumed: ${agent.name} switched on" else "paused: ${agent.name} switched off"}",
            )
        }
        return describe(agent)
    }

    @MutationMapping
    @Transactional
    /**
     * Refused while a workflow node instances it.
     *
     * The same rule a condition follows, and for the same reason: the node
     * would be left pointing at nothing, and a run reaching it could only report
     * that the agent it was supposed to ask is gone. Better to say which
     * workflows are using it while there is still something to change.
     *
     * This paragraph described a guard that was not here. [AgentInUseException]
     * existed, unthrown; `findByAgentId` existed, with a comment saying it was
     * what kept an agent from being deleted from under a node, and nothing
     * called it. So the sentence is now true, and it covers the published copy
     * as well as the drawn one - that is the half a node taken off the canvas
     * cannot reach.
     */
    fun deleteAgent(@Argument id: Long): Boolean {
        val agent = agents.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false

        val users = dependants.of(DependencyKind.AGENT, id)
        if (users.isNotEmpty()) throw AgentInUseException(agent.name, users.phrases())

        // Kept whole so it can be put back, then removed as before.
        recycleBin.bin(agent)
        agents.delete(agent)
        auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} deleted")
        return true
    }

    /** One entry per thing that actually changed, worded as the audit view shows it. */
    private fun recordChanges(
        agent: Agent,
        previousName: String,
        previousDescription: String?,
        previousPrompt: String?,
        previousServers: List<String>,
        previousOrknux: Boolean,
        previousMayAsk: Boolean,
    ) {
        if (agent.name != previousName) {
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent $previousName renamed to ${agent.name}")
        }
        if (agent.description != previousDescription) {
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} description updated")
        }
        if (agent.systemPrompt != previousPrompt) {
            auditRecorder.record(agent.workspaceId, WorkspaceAuditCategory.AGENT, "Agent ${agent.name} system prompt updated")
        }
        (agent.mcpServers - previousServers.toSet()).forEach { server ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "MCP Server $server added to ${agent.name}",
            )
        }
        (previousServers - agent.mcpServers.toSet()).forEach { server ->
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "MCP Server $server removed from ${agent.name}",
            )
        }
        // Worth a line of its own: this is the grant that lets an agent start
        // workflows, which is the widest thing an agent can be given inside.
        if (agent.orknuxAccess != previousOrknux) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                if (agent.orknuxAccess) {
                    "Orknux access granted to ${agent.name}"
                } else {
                    "Orknux access withdrawn from ${agent.name}"
                },
            )
        }
        if (agent.mayAskForTools != previousMayAsk) {
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                if (agent.mayAskForTools) {
                    "Agent ${agent.name} may ask for more tools"
                } else {
                    "Agent ${agent.name} may no longer ask for more tools"
                },
            )
        }
    }

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }

    /**
     * Delegate, the fourth visibility: held only to hand on to an agent it
     * creates. Applied after `tools`, so a name sent in both is delegated - the
     * narrower statement - and taken out of the grant; a name is in at most one
     * of the two. A built-in at Delegate is hidden as well, so every reader of
     * the inverted built-in rule already says no to it, and only where this
     * agent may hide it at all: the unsafe switch guards a built-in from being
     * taken away from the agent, and delegating it does exactly that.
     */
    /** The names Blocked for an agent: trimmed, each once, in the order given. Not checked against what exists, so one blocked stays blocked through a plugin's reload. */
    private fun blocked(names: List<String>): MutableList<String> =
        names.map { it.trim() }.filter { it.isNotEmpty() }.distinct().toMutableList()

    /** Blocks [names] for [agent], and takes them out of its grant and marks: a blocked tool is never one it holds. */
    private fun block(agent: Agent, names: List<String>) {
        agent.blockedTools = blocked(names)
        val held = agent.blockedTools.toSet()
        agent.tools.removeAll(held)
        agent.requiredTools.removeAll(held)
        agent.delegatedTools.removeAll(held)
    }

    private fun delegate(agent: Agent, given: List<String>) {
        val orknuxNames = builtIns.orknuxNames()
        val allowed = workspaces.findByIdOrNull(agent.workspaceId)?.unsafeBuiltInTools == true
        val wanted = given.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        agent.delegatedTools = wanted.filter { name ->
            when {
                name in orknuxNames -> agent.orknuxAccess
                BuiltInTools.reaches(name) -> true
                BuiltInTools.switchable(name) -> allowed || name in BuiltInTools.OPTIONAL
                // Built-ins that come with a wider grant are switched where that grant is.
                else -> builtIns.all().none { it.name == name }
            }
        }.toMutableList()
        agent.tools.removeAll(agent.delegatedTools.toSet())
        agent.delegatedTools
            .filter { (BuiltInTools.switchable(it) && !BuiltInTools.reaches(it)) || it in orknuxNames }
            .filter { it !in agent.hiddenTools }
            .forEach { agent.hiddenTools.add(it) }
    }

    /**
     * One built-in switched on or off by name, the way the boolean used to be.
     *
     * On is granted and Always, because a switch that was on meant "carried
     * every turn" and nothing less; off is out of both lists. Idempotent, so a
     * caller repeating what is already true changes nothing and the audit log
     * says nothing.
     */
    private fun switched(agent: Agent, name: String, on: Boolean) {
        if (on) {
            agent.hiddenTools.remove(name)
            if (name !in agent.requiredTools) agent.requiredTools.add(name)
        } else {
            if (name !in agent.hiddenTools) agent.hiddenTools.add(name)
            agent.requiredTools.remove(name)
        }
    }

    /**
     * Everything this agent may call by name: its grants and the built-ins it
     * has not hidden. What the screen is shown, and what an Always mark is
     * held to. Issue #455.
     */
    private fun held(agent: Agent): Set<String> = agent.tools.toSet() + BuiltInTools.grantedTo(agent) +
        // And the orknux_* tools it has not hidden, while the grant is on: each may be marked Always.
        (if (agent.orknuxAccess) builtIns.orknuxNames().filter { it !in agent.hiddenTools } else emptyList()) +
        // And the box tools, while it holds a label: each may be marked Always, none hidden on its own.
        (if (agent.boxLabels.isNotEmpty()) builtIns.boxNames() else emptyList())

    /**
     * What a new agent carries on every turn: the built-ins that do not start
     * at Offer, and the orknux_* tools among them where it starts with the
     * grant. [BuiltInTools.startsOffered] is what says which start at Offer -
     * every orknux_* tool, today - so this is read off it rather than listed.
     */
    /**
     * The recipe slots a save sends, checked: each a name an environment
     * variable could have, each once, each naming a variable this workspace
     * has. A slot sent with no variable is dropped - that is how the form
     * says "not set".
     */
    private fun recipeVariablesOf(
        workspaceId: Long,
        given: List<AgentRecipeVariableInput>,
        /** What it held: one sent back unchanged is kept though its variable is gone - an import names one this workspace has not made yet. */
        held: List<AgentRecipeVariable>,
    ): MutableList<AgentRecipeVariable> {
        val kept = given
            .map { one ->
                val boxRef = one.boxRef?.trim()?.ifEmpty { null }
                if (boxRef != null && !BOX_REF.matches(boxRef)) throw AgentRecipeVariableNameException(one.parameter)
                val parameter = one.parameter.trim()
                // A typed value, or a variable by catalog and name: never both.
                val literal = one.literal?.takeIf { it.isNotEmpty() }?.take(2000)
                when {
                    literal != null -> AgentRecipeVariable(parameter, "", "", literal, boxRef)
                    else -> AgentRecipeVariable(parameter, one.catalog.trim(), one.variable.trim(), null, boxRef)
                }
            }
            .filter { it.variable.isNotEmpty() || it.literal != null }
        val secret by lazy { recipeVariables.secretNames() }
        kept.forEach { bound ->
            if (!io.mszymanski.orknux.server.box.RecipeVariables.NAME.matches(bound.parameter)) {
                throw AgentRecipeVariableNameException(bound.parameter)
            }
            if (bound.literal != null) {
                // A typed value is read by anybody reading the agent's settings or its export: a secret is a workspace secret or nothing.
                if (bound.parameter in secret) throw AgentRecipeVariableSecretTypedException(bound.parameter)
                return@forEach
            }
            if (bound !in held && recipeVariables.variableOf(workspaceId, bound) == null) {
                throw AgentRecipeVariableUnknownException(bound.parameter, bound.catalog, bound.variable)
            }
        }
        // One for every box and one per box at most: the box's own is what it reads there.
        kept.groupBy { it.parameter to it.scope }.entries.firstOrNull { it.value.size > 1 }
            ?.let { throw AgentRecipeVariableTwiceException(it.key.first) }
        return kept.toMutableList()
    }

    /** SECRET or VALUE: what the slot's variable is, or null where it is gone. */
    @org.springframework.graphql.data.method.annotation.SchemaMapping(typeName = "AgentRecipeVariable", field = "kind")
    fun recipeVariableKind(view: AgentRecipeVariableView): String? =
        recipeVariables.variableOf(view.workspaceId, AgentRecipeVariable(view.parameter, view.catalog, view.variable))?.kind?.name

    @org.springframework.graphql.data.method.annotation.SchemaMapping(typeName = "AgentRecipeVariable", field = "variableId")
    fun recipeVariableId(view: AgentRecipeVariableView): Long? =
        recipeVariables.variableOf(view.workspaceId, AgentRecipeVariable(view.parameter, view.catalog, view.variable))?.id

    /**
     * The `{{var:name}}` slots of the recipes on boxes carrying any of [labels]:
     * what the agent's settings offer to fill. By label rather than by agent,
     * so the form can ask about a label ticked and not yet saved. Recipes are
     * the installation's and their text is an administrator's, so only the
     * names are said, and which recipes use each.
     */
    @QueryMapping
    fun recipeVariableSlots(@Argument workspaceId: Long, @Argument boxLabels: List<String>): List<io.mszymanski.orknux.server.box.RecipeVariables.Slot> {
        requireWorkspaceAccess(workspaceId)
        return recipeVariables.slotsOn(boxLabels, workspaceId)
    }

    /**
     * The recipes of the boxes carrying any of [boxLabels] - the agent's own
     * when left out - each with the box's mark, the agent's own where it set
     * one, and the one that holds. By label, as [recipeVariableSlots] is, so
     * the form can show a box ticked and not yet saved.
     */
    @QueryMapping
    fun agentBoxRecipes(@Argument agentId: Long, @Argument boxLabels: List<String>?): List<AgentBoxRecipesView> {
        val agent = editable(agentId)
        val wanted = (boxLabels ?: agent.boxLabels).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        return boxes.all().filter { it.label != null && it.label in wanted }.mapNotNull { box ->
            val own = agent.recipeMarks.filter { it.boxRef == box.id }.associate { it.recipeId to it.mark }
            // As the agent's workspace has the box: the administrator's, or its own where it chose, and its own recipes.
            val shown = boxRecipes.inWorkspace(box.id, agent.workspaceId)
            if (shown.isEmpty()) return@mapNotNull null
            AgentBoxRecipesView(
                box.id,
                box.name,
                shown.map { one ->
                    val override = own[one.recipe.id]
                    AgentBoxRecipeView(
                        recipeId = requireNotNull(one.recipe.id),
                        key = one.recipe.key,
                        name = one.recipe.name,
                        description = one.recipe.description,
                        catalogName = one.catalog,
                        boxVisibility = one.visibility,
                        override = override,
                        visibility = override ?: one.visibility,
                    )
                },
            )
        }
    }

    /**
     * Sets this agent's own mark on one recipe of one box, or with [mark] null
     * takes it away so the box's holds again.
     *
     * A press on its own rather than a field of the form's save, and taken into
     * every conversation's frame of the agent ([SessionFrames.absorbEverywhere]):
     * a recipe shown Always or hidden mid-conversation reaches the model as a
     * message saying what changed, not as a frame made again - a whole prompt
     * read again for one line of the briefing. It is still a version of the
     * agent, and an audit entry.
     */
    @MutationMapping
    @Transactional
    fun setAgentRecipeMark(
        @Argument agentId: Long,
        @Argument boxId: String,
        @Argument recipeId: Long,
        @Argument mark: io.mszymanski.orknux.server.box.RecipeVisibility?,
    ): AgentBoxRecipeView {
        val agent = editable(agentId)
        val box = boxes.byId(boxId) ?: throw io.mszymanski.orknux.server.box.BoxNotFoundException(boxId)
        val shown = boxRecipes.inWorkspace(box.id, agent.workspaceId).firstOrNull { it.recipe.id == recipeId }
            ?: throw AgentRecipeNotOnBoxException(recipeId.toString(), box.name)
        val held = agent.recipeMarks.firstOrNull { it.boxRef == box.id && it.recipeId == recipeId }
        val view = AgentBoxRecipeView(
            recipeId = recipeId,
            key = shown.recipe.key,
            name = shown.recipe.name,
            description = shown.recipe.description,
            catalogName = shown.catalog,
            boxVisibility = shown.visibility,
            override = mark,
            visibility = mark ?: shown.visibility,
        )
        if (held?.mark == mark) return view

        val wasRevisionId = frames.currentRevisionId(agent.id)
        revisions.saved(agent)
        if (mark == null) {
            agent.recipeMarks.removeIf { it.boxRef == box.id && it.recipeId == recipeId }
        } else if (held != null) {
            held.mark = mark
        } else {
            agent.recipeMarks.add(AgentRecipeMark(box.id, recipeId, mark))
        }
        val was = agent.lastModifiedAt
        agent.lastModifiedAt = OffsetDateTime.now()
        agent.lastModifiedBy = currentUser()
        agents.save(agent)
        frames.absorbEverywhere(agent.id, was, agent.lastModifiedAt, wasRevisionId)
        auditRecorder.record(
            agent.workspaceId,
            WorkspaceAuditCategory.AGENT,
            if (mark == null) {
                "Agent ${agent.name}: recipe ${shown.recipe.name} on box ${box.name} follows the box again (${markWord(shown.visibility)})"
            } else {
                "Agent ${agent.name}: recipe ${shown.recipe.name} shown ${markWord(mark)} on box ${box.name}"
            },
        )
        return view
    }

    private fun markWord(mark: io.mszymanski.orknux.server.box.RecipeVisibility) = when (mark) {
        io.mszymanski.orknux.server.box.RecipeVisibility.ALWAYS -> "Always"
        io.mszymanski.orknux.server.box.RecipeVisibility.OFFER -> "Offer"
        io.mszymanski.orknux.server.box.RecipeVisibility.HIDE -> "Hide"
    }

    /** [recipeId]'s whole text as the agent reads it, parameters filled; what orkbox_recipe would hand it, for its settings to show. */
    @QueryMapping
    fun agentRecipePreview(@Argument agentId: Long, @Argument recipeId: Long): String {
        val agent = editable(agentId)
        val recipe = boxRecipeRows.findByIdOrNull(recipeId) ?: throw io.mszymanski.orknux.server.box.BoxRecipeNotFoundException(recipeId)
        return recipeVariables.render(agent, recipe)
    }

    /** An agent somebody may change, as [updateAgent] decides it: in a workspace they can see, and not a temporary one. */
    private fun editable(agentId: Long): Agent =
        agents.findByIdOrNull(agentId)?.takeIf { access.canSee(it.workspaceId) && !it.temporary }
            ?: throw AgentNotFoundException(agentId)

    private fun startingAlways(orknuxAccess: Boolean): MutableList<String> =
        (BuiltInTools.startingAlways() +
            (if (orknuxAccess) builtIns.orknuxNames() - builtIns.orknuxStartsHidden() else emptyList())
                .filterNot(BuiltInTools::startsOffered)).toMutableList()

    /** Whoever is asking, for the stamp a revision of this state will carry. */
    private fun currentUser(): String =
        SecurityContextHolder.getContext().authentication?.name
            // An agent changing an agent through the orknux_* tools has no session;
            // the name it acts under is the true answer to who saved this.
            ?: io.mszymanski.orknux.server.security.ActingIn.actor()
            ?: "system"

    private companion object {

        /** How many agents may be named after one model before it is somebody's script. */
        const val MOST_OF_ONE_NAME = 100

        /** What a fresh agent's icon is, unless one is named: the bot in the interface's own set. Issue #415. */
        const val DEFAULT_AGENT_ICON = "bot"

        /** Whether a new agent may ask orknux about orknux before anybody says otherwise. */
        const val STARTS_WITH_ORKNUX_ACCESS = true

        /**
         * How many tools a new agent carries beyond the ones marked Always: none.
         *
         * Left empty, an agent carried every tool it was granted up to the
         * provider's cap - a number at which a request fails, not one at which a
         * model chooses well - and paid for all of them on every round. Starting
         * at 0 it carries its Always tools and the search, and finds the rest
         * when a job needs them. New agents only: an existing one keeps its
         * number, and emptying the field (`carryAllTools`) goes back to all.
         */
        const val STARTS_CARRYING = 0
    }
}

data class CreateAgentInput(
    val workspaceId: Long,
    val name: String,
    val type: AgentType,
    val description: String? = null,
    val systemPrompt: String? = null,
    /** Which icon a node drawn from this starts with; null draws the kind's own. */
    val icon: String? = null,
    /** Which boxes it may use, by label; null or empty is none. */
    val boxLabels: List<String>? = null,
    /** Whether it may ask orknux about orknux; null starts it on, as the form does. */
    val orknuxAccess: Boolean? = null,
    /** Whether it may ask the person for tools it was not granted; null starts it on. */
    val mayAskForTools: Boolean? = null,
    /** Which tools it holds only to hand on to agents it creates; null or empty is none. */
    val delegatedTools: List<String>? = null,
    /** Which tools are Blocked - never granted, never shown to ask for - by `tools_ungranted`'s names; null or empty is none. */
    val blockedTools: List<String>? = null,
    /** True: no ceiling of its own, every granted tool up to the provider's cap. Left out, a new agent carries none beyond its Always tools. */
    val carryAllTools: Boolean? = null,
)

data class UpdateAgentInput(
    val name: String,
    val description: String? = null,
    val systemPrompt: String? = null,
    val type: AgentType? = null,
    /** Null clears the model, the way the form sends an unchosen select. */
    val modelId: Long? = null,
    /** Null leaves the current list alone; an empty list clears it. */
    val mcpServers: List<String>? = null,
    /** Whether it may ask orknux about orknux; null leaves the grant alone. */
    val orknuxAccess: Boolean? = null,
    /** Whether it may ask the person for tools it was not granted; null leaves it alone. */
    val mayAskForTools: Boolean? = null,
    /** Which boxes it may use, by label; null leaves the grant alone, an empty list clears it. */
    val boxLabels: List<String>? = null,
    /**
     * Whether it may keep a file it made: `save_artifact` and the two base64
     * tools in and out of `tools`, as a switch. Null leaves the list alone.
     * The form sends the names in `tools` instead; see `switched`. Issue #444.
     */
    val artifactAccess: Boolean? = null,
    /** Whether it may end its turn by saying so: `finish_answer` in and out of `tools`, as a switch. */
    val finishAccess: Boolean? = null,
    /** Whether it may ask for a picture's address: `picture_link` in and out of `tools`, as a switch. */
    val pictureLinkAccess: Boolean? = null,
    /** Same rule: null leaves it alone, an empty list clears it. */
    val memoryCatalogs: List<String>? = null,
    /** Variable catalogs whose secrets it may hand a box command; null leaves the grant alone. */
    val secretCatalogs: List<String>? = null,
    /** Variable catalogs whose plain values it may read; null leaves the grant alone. */
    val variableCatalogs: List<String>? = null,
    /** What each recipe `{{var:name}}` reads for it, the whole list; null leaves it alone, an empty list clears it. */
    val recipeVariables: List<AgentRecipeVariableInput>? = null,
    /** Which skill catalogs it may draw on; null leaves the grant alone. */
    val skillCatalogs: List<String>? = null,
    /** Skills inside those catalogs it may not see, by id; null leaves them alone. Issue #480. */
    val hiddenSkills: List<String>? = null,
    /** Skills whose page is in front of it every turn, by id; null leaves them alone. Issue #480. */
    val requiredSkills: List<String>? = null,
    /** Skills whose page is written out in its system turn, by id; null leaves them alone. A skill named here leaves [requiredSkills]. */
    val embeddedSkills: List<String>? = null,
    /** Which of the workspace's tools it may call; null leaves the grant alone. */
    val tools: List<String>? = null,
    /** Which of the workspace's connections it may name; null leaves the grant alone. */
    val connectionIds: List<Long>? = null,
    /** Which other agents it may put a question to; null leaves the grant alone. */
    val agentIds: List<Long>? = null,
    /** The agents it may ask for advice, the whole list; null leaves it alone, an empty list clears it. */
    val advisors: List<AgentAdvisorInput>? = null,
    /** How many questions it may put to them in one turn; null leaves it alone. */
    val maxAdvisorQuestions: Int? = null,
    /** How many tools it carries at once; null leaves it alone. See #372. */
    val maxTools: Int? = null,
    /** True clears [maxTools]: every granted tool, up to the provider's cap. Wins over [maxTools]. */
    val carryAllTools: Boolean? = null,
    /** Which granted tools always travel rather than being found; null leaves them alone. */
    val requiredTools: List<String>? = null,
    /** Which tools it holds only to hand on to agents it creates - Delegate; null leaves them alone. */
    val delegatedTools: List<String>? = null,
    /** What it is never shown as something to ask for; null leaves them alone, empty is none. */
    val blockedTools: List<String>? = null,
    /** Which models it may create temporary agents with, by id; null leaves them alone, empty is none. */
    val creatableModelIds: List<Long>? = null,
    /** Which icon a node drawn from this starts with; null draws the kind's own. */
    val icon: String? = null,
    /**
     * How much of its model's context window a session may take back, as a
     * percentage.
     *
     * Sent whenever the form saves, so null is "whatever the workspace says"
     * rather than "leave it alone" - the icon's rule, and what lets the screen
     * put it back.
     */
    val memoryShare: Int? = null,

    /**
     * How many rounds of tool calls this agent gets before it must answer.
     *
     * Sent whenever the form saves, like the share above, so null is "whatever
     * the installation says" rather than "leave it alone".
     */
    val maxRounds: Int? = null,
    /**
     * How many of the agents it asked may be working at once in one of its
     * conversations. Sent whenever the form saves, like the rounds, so null is
     * "whatever the installation says".
     */
    val maxSubagentsAtOnce: Int? = null,
    /**
     * How hard its model thinks unless a chat or a node asks otherwise. Sent
     * whenever the form saves, like the rounds, so null is the provider's default.
     */
    val reasoningEffort: String? = null,
    /** How much it says while it works; null leaves it alone. */
    val chattiness: Chattiness? = null,
    /** How far it goes on its own before handing back; null leaves it alone. */
    val initiative: Initiative? = null,
)

data class AgentView(
    val id: Long,
    val workspaceId: Long,
    val name: String,
    val type: AgentType,
    val description: String?,
    val systemPrompt: String?,
    val enabled: Boolean,
    val modelId: Long?,
    /** Null when the model it named has been removed. */
    val modelName: String?,
    val mcpServers: List<String>,
    /** Whether it may ask orknux about orknux. */
    val orknuxAccess: Boolean,
    /** Whether it may ask the person for tools it was not granted. */
    val mayAskForTools: Boolean,
    /** Which boxes it may open a sandbox session on, by label; empty is none. */
    val boxLabels: List<String>,
    /** Whether it may keep a file it made - `save_artifact` in `tools`; see [Agent.artifactAccess]. */
    val artifactAccess: Boolean,
    /** Whether it may end its turn by saying so - `finish_answer` in `tools`. */
    val finishAccess: Boolean,
    /** Whether it may ask for an address for a picture it drew - `picture_link` in `tools`. */
    val pictureLinkAccess: Boolean,
    val memoryCatalogs: List<String>,
    val secretCatalogs: List<String>,
    val variableCatalogs: List<String>,
    val recipeVariables: List<AgentRecipeVariableView>,
    val skillCatalogs: List<String>,
    /** The skills in those catalogs this agent may not see, by id. Issue #480. */
    val hiddenSkills: List<String>,
    /** And the ones in front of it every turn. Issue #480. */
    val requiredSkills: List<String>,
    /** And the ones written out in its system turn, with nothing to load. */
    val embeddedSkills: List<String>,
    val tools: List<String>,
    /** Which of the workspace's connections it may name when a tool takes one. */
    val connectionIds: List<Long>,
    /** Which other agents it may put a question to; see `ask_agent`. */
    val agentIds: List<Long>,
    /** The agents it may ask for advice, and on what terms; see `ask_advisor`. */
    val advisors: List<AgentAdvisorView>,
    val maxAdvisorQuestions: Int,
    /** How many tools it carries at once; null is the provider's own ceiling. */
    val maxTools: Int?,
    /** Which granted tools always travel rather than being found. */
    val requiredTools: List<String>,
    /** Which tools it holds only to hand on to agents it creates - the Delegate visibility. */
    val delegatedTools: List<String>,
    /** What it is never shown as something to ask for, by `tools_ungranted`'s names. */
    val blockedTools: List<String>,
    /** Which models it may create temporary agents with; empty is none. */
    val creatableModelIds: List<Long>,
    /** Which icon a node drawn from this starts with; null draws the kind's own. */
    val icon: String?,
    /** Its own share of the model's window; null follows the workspace default. */
    val memoryShare: Int?,
    /** Its own ceiling on tool rounds; null follows the installation's. */
    val maxRounds: Int?,
    /** Its own ceiling on asked agents working at once; null follows the installation's. */
    val maxSubagentsAtOnce: Int?,
    /** How hard its model thinks unless a chat or a node asks otherwise; null is the provider's default. */
    val reasoningEffort: String?,
    /** How much it says while it works. */
    val chattiness: Chattiness,
    /** How far it goes on its own before handing back. */
    val initiative: Initiative = Initiative.DEFAULT,
) {
    /**
     * @param withheld names left out of [tools] and [requiredTools]: the flag
     *   tools, while Admin Settings keeps them off the Tools list - see
     *   [io.mszymanski.orknux.server.flag.SessionFlagToolMarks]. The form draws
     *   a granted name it has no row for as a row of its own, so leaving the
     *   row out of `builtInTools` alone would still draw them.
     */
    constructor(agent: Agent, modelName: String? = null, orknuxNames: List<String> = emptyList(), withheld: Set<String> = emptySet()) : this(
        id = requireNotNull(agent.id),
        workspaceId = agent.workspaceId,
        name = agent.name,
        type = agent.type,
        description = agent.description,
        systemPrompt = agent.systemPrompt,
        enabled = agent.enabled,
        modelId = agent.modelId,
        modelName = modelName,
        mcpServers = agent.mcpServers.toList(),
        orknuxAccess = agent.orknuxAccess,
        mayAskForTools = agent.mayAskForTools,
        boxLabels = agent.boxLabels,
        artifactAccess = agent.artifactAccess,
        finishAccess = agent.finishAccess,
        pictureLinkAccess = agent.pictureLinkAccess,
        memoryCatalogs = agent.memoryCatalogs.toList(),
        secretCatalogs = agent.secretCatalogs.toList(),
        variableCatalogs = agent.variableCatalogs.toList(),
        recipeVariables = agent.recipeVariables.map {
            AgentRecipeVariableView(it.parameter, it.catalog, it.variable, agent.workspaceId, it.literal, it.boxRef)
        },
        skillCatalogs = agent.skillCatalogs.toList(),
        hiddenSkills = agent.hiddenSkills.toList(),
        requiredSkills = agent.requiredSkills.toList(),
        embeddedSkills = agent.embeddedSkills.toList(),
        // Its grants and the built-ins it has not hidden, as one list: what the
        // form draws its rows from, and what it sends back. Issue #455.
        // And the orknux_* tools it has not hidden, while the grant is on.
        tools = (
            agent.tools + BuiltInTools.grantedTo(agent) +
                (if (agent.orknuxAccess) orknuxNames.filter { it !in agent.hiddenTools } else emptyList())
            ).distinct().filterNot { it in withheld },
        connectionIds = agent.connections.toList(),
        agentIds = agent.agents.toList(),
        advisors = agent.advisors.map { AgentAdvisorView(it.advisorId, it.whenToAsk, it.seesConversation, it.mustAsk) },
        maxAdvisorQuestions = agent.maxAdvisorQuestions,
        maxTools = agent.maxTools,
        requiredTools = agent.requiredTools.filterNot { it in withheld },
        delegatedTools = agent.delegatedTools.toList(),
        blockedTools = agent.blockedTools.toList(),
        creatableModelIds = agent.creatableModelIds.toList(),
        icon = agent.icon,
        memoryShare = agent.memoryShare,
        maxRounds = agent.maxRounds,
        maxSubagentsAtOnce = agent.maxSubagentsAtOnce,
        reasoningEffort = agent.reasoningEffort,
        chattiness = agent.chattiness,
        initiative = agent.initiative,
    )
}

/**
 * A memory budget as the API reports it: in tokens, never in characters.
 *
 * The counts are characters everywhere inside, because that is what the
 * recorder can count and what every model agrees on. They are converted here
 * and nowhere else. Whoever sets this is looking at a context window measured
 * in tokens and will read any number beside it as tokens whatever the label
 * says, so a surface that reported characters would be read wrong by a factor
 * of four every time - and being wrong in that direction means asking for four
 * times the memory and paying for it.
 *
 * It is an approximation and says so in the schema. There is no tokeniser here:
 * it would have to be the provider's, it would differ per model, and it would
 * be run over a whole session on every turn to answer a question that only
 * decides where to cut.
 */
data class SessionMemoryBudgetView(
    val share: Int?,
    val contextWindow: Int?,
    val derived: Boolean,
    /** True when [share] is the workspace's default rather than the agent's own. */
    val inherited: Boolean,
    val totalTokens: Int,
    val conversationTokens: Int,
    val toolResultTokens: Int,
    val longestResultTokens: Int,
    val turns: Int,
    val toolResults: Int,
    val refusal: String?,
) {
    constructor(resolved: ResolvedMemoryBudget) : this(
        share = resolved.share,
        contextWindow = resolved.contextWindow,
        derived = resolved.derived,
        inherited = resolved.inherited,
        totalTokens = resolved.budget.totalChars / CHARS_PER_TOKEN,
        conversationTokens = resolved.budget.memoryChars / CHARS_PER_TOKEN,
        toolResultTokens = resolved.budget.recallChars / CHARS_PER_TOKEN,
        longestResultTokens = resolved.budget.longestResult / CHARS_PER_TOKEN,
        turns = resolved.budget.turns,
        toolResults = resolved.budget.results,
        refusal = resolved.refusal,
    )
}

/**
 * The ten lists an agent was loaded with, so a save can hand back the ones it
 * did not change. Issue #616.
 *
 * The form sends every list on every save, and each was assigned as a new list -
 * which Hibernate can only read as "replaced", deleting every row of it and
 * inserting them again. A save that changed a prompt rewrote ten tables. Putting
 * the loaded list back wherever the new one holds the same names leaves those
 * tables alone, and is right even where the loaded one was changed in place on
 * the way: what Hibernate writes is the difference from what it read.
 */
private class AgentLists(private val loaded: List<Pair<KMutableProperty1<Agent, MutableList<*>>, MutableList<*>>>) {

    fun keepUnchanged(agent: Agent) = loaded.forEach { (property, list) ->
        val now = property.get(agent)
        if (now !== list && now == list) property.set(agent, list)
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        private val LISTS = listOf(
            Agent::mcpServers, Agent::memoryCatalogs, Agent::secretCatalogs, Agent::variableCatalogs, Agent::recipeVariables,
            Agent::skillCatalogs, Agent::hiddenSkills,
            Agent::requiredSkills, Agent::embeddedSkills, Agent::tools, Agent::requiredTools, Agent::hiddenTools,
            Agent::connections, Agent::agents, Agent::advisors, Agent::delegatedTools, Agent::blockedTools, Agent::creatableModelIds,
        ) as List<KMutableProperty1<Agent, MutableList<*>>>

        fun of(agent: Agent) = AgentLists(LISTS.map { it to it.get(agent) })
    }
}

/** One thing an agent could be shown as something to ask for: its name as `tools_ungranted` says it, its kind, and what it does. */

data class AgentAdvisorView(val agentId: Long, val whenToAsk: String?, val seesConversation: Boolean, val mustAsk: AdvisorMoment)

data class AgentAdvisorInput(
    val agentId: Long,
    val whenToAsk: String? = null,
    val seesConversation: Boolean? = null,
    val mustAsk: AdvisorMoment? = null,
)

/** As the column is wide. */
private const val ADVISOR_SENTENCE_LENGTH = 1000

data class AgentPage(
    val content: List<AgentView>,
    val page: Int,
    val size: Int,
    val totalElements: Int,
    val totalPages: Int,
) {
    constructor(page: Page<Agent>, describe: (Agent) -> AgentView = ::AgentView) : this(
        content = page.content.map(describe),
        page = page.number,
        size = page.size,
        totalElements = page.totalElements.toInt(),
        totalPages = page.totalPages,
    )
}

class AgentInUseException(val name: String, val nodes: List<String>) : RuntimeException(
    "$name is used by ${nodes.joinToString(", ")}, so it cannot be deleted",
), Refusal {

    override val arguments get() = mapOf("name" to name, "nodes" to nodes)
}

class AgentNotFoundException(val id: Long) : RuntimeException("No agent with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

class AgentNameTakenException(val name: String) :
    RuntimeException("An agent named \"$name\" already exists in this workspace"), Refusal {

    override val arguments get() = mapOf("name" to name)
}

class AgentNameInvalidException : RuntimeException("An agent name is required")

/** A model chosen for an agent has to be one this workspace can reach. */
class AgentModelUnusableException(message: String) : RuntimeException(message)

/** A grant naming a catalog by share:<id> that no other workspace lends this one. */
/** One recipe slot as the form sends it: the slot's name and the variable it reads, by catalog and name. */
data class AgentRecipeVariableInput(
    val parameter: String,
    val catalog: String,
    val variable: String,
    val literal: String? = null,
    /** The box it holds on - `local` or a box's id - or null for every box. */
    val boxRef: String? = null,
)

/** One recipe slot as an agent holds it; its variable's kind and id are looked up when asked for, by [AgentAPI]. */
data class AgentRecipeVariableView(
    val parameter: String,
    val catalog: String,
    val variable: String,
    val workspaceId: Long,
    val literal: String? = null,
    val boxRef: String? = null,
)

/** A recipe slot that is not a name an environment variable could have. */
class AgentRecipeVariableNameException(val parameter: String) :
    RuntimeException("Recipe variable $parameter: a name is letters, digits and underscores, not starting with a digit"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("parameter" to parameter)
}

/** A recipe slot naming a variable this workspace does not have. */
class AgentRecipeVariableUnknownException(val parameter: String, val catalog: String, val variable: String) :
    RuntimeException("Recipe variable $parameter: this workspace has no variable $variable in catalog $catalog"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("parameter" to parameter, "catalog" to catalog, "variable" to variable)
}

/** A recipe slot given twice in one save. */
/** One box's recipes as an agent's settings draw them. */
class AgentBoxRecipesView(val boxId: String, val boxName: String, val recipes: List<AgentBoxRecipeView>)

/** One recipe of one box for one agent: the box's mark, the agent's own, and the one that holds. */
class AgentBoxRecipeView(
    val recipeId: Long,
    val key: String,
    val name: String,
    val description: String?,
    val catalogName: String,
    val boxVisibility: io.mszymanski.orknux.server.box.RecipeVisibility,
    val override: io.mszymanski.orknux.server.box.RecipeVisibility?,
    val visibility: io.mszymanski.orknux.server.box.RecipeVisibility,
)

class AgentRecipeNotOnBoxException(val recipe: String, val box: String) :
    RuntimeException("Recipe $recipe is not one box $box shows: an agent marks only what its box's catalogs hold"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("recipe" to recipe, "box" to box)
}

class AgentRecipeVariableSecretTypedException(val parameter: String) :
    RuntimeException("Recipe parameter $parameter is a secret: choose a workspace secret for it rather than typing a value"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("parameter" to parameter)
}

class AgentRecipeVariableTwiceException(val parameter: String) :
    RuntimeException("Recipe variable $parameter is set twice"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("parameter" to parameter)
}

class AgentCatalogNotLentException(val grant: String) :
    RuntimeException("$grant is not a catalog another workspace shares with this one"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("grant" to grant)
}

/** A connection grant naming something that is not this workspace's connection. */
/**
 * Five and a hundred tools.
 *
 * The floor is nought: an agent that carries nothing up front holds only the
 * tools that search and run the rest, and finds each one it needs. It was
 * five, on the view that fewer means a round spent searching for what it just
 * gave up - a cost the person setting it may well choose, to keep a long tool
 * list out of every request. The ceiling is a
 * hundred because past it the number is the provider's problem rather than a
 * judgement anybody is making: 128 is where a request fails, and a ceiling
 * above that is a number that cannot be honoured.
 */
const val MIN_AGENT_TOOLS = 0
// As high as a provider's own number may be set; the provider's number still caps what one request carries.
const val MAX_AGENT_TOOLS = 1024

class AgentToolLimitUnusableException(tools: Int) : RuntimeException(
    "$tools is not a number of tools an agent can carry. " +
        "Choose between $MIN_AGENT_TOOLS and $MAX_AGENT_TOOLS, or leave it empty to carry as many as " +
        "the model's provider allows.",
)

class AgentConnectionUnusableException(id: Long) : RuntimeException(
    "Connection $id is not one of this workspace's connections, so this agent cannot be granted it.",
)

/**
 * An agent granted an agent that is not this workspace's, or is not there.
 *
 * Refused rather than dropped, which is the rule the connection grant beside it
 * keeps: a grant silently thrown away is a form that says it saved and a tool
 * that then cannot see what somebody ticked.
 */
class AgentUnreachableException(id: Long) : RuntimeException(
    "Agent $id is not one of this workspace's agents, so this agent cannot be granted it.",
)

/**
 * An agent granted itself.
 *
 * A round spent asking the question again, with nothing but the round limit
 * standing between that and a turn spent entirely on itself.
 */
class AgentCannotAskItselfException(name: String) : RuntimeException(
    "$name cannot be given itself to ask.",
)

class AgentAdvisorSentenceTooLongException(val most: Int) : RuntimeException(
    "When to ask an advisor can be at most $most characters.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("most" to most)
}

class AgentAdvisorQuestionsInvalidException(val most: Int) : RuntimeException(
    "Questions to advisors in one turn must be between 1 and $most.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("most" to most)
}

/**
 * A share of a context window that could not work, refused where it was set.
 *
 * Carries the sentence `SessionMemoryBudgets` wrote, which names the model, its
 * window and what it reserves for its answer - because "too large" tells nobody
 * what would fit.
 */
class AgentMemoryShareUnusableException(message: String) : RuntimeException(message)

/** What a recipe binding's box may be: `local`, or a box's row id. */
private val BOX_REF = Regex("[A-Za-z0-9_-]{1,40}")
