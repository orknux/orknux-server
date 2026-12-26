package io.mszymanski.orknux.server.agent

import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.FetchType
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.OrderColumn
import jakarta.persistence.Table
import java.time.OffsetDateTime
import org.hibernate.annotations.Fetch
import org.hibernate.annotations.FetchMode

/**
 * There is one kind of agent.
 *
 * REACT was the other one, and the distinction never earned its place: every
 * agent reaches the model the same way and every agent may call tools. What an
 * agent is allowed to call is configured per agent, which is the setting that
 * was actually doing the work all along.
 *
 * The enum is kept rather than the column dropped so that the shape of an agent
 * does not change for one withdrawn value.
 */
enum class AgentType {
    LLM,
}

/** One `{{var:name}}` of a recipe, and the workspace variable it reads for an agent; see [Agent.recipeVariables]. */
@jakarta.persistence.Embeddable
data class AgentRecipeVariable(
    @Column(name = "parameter", nullable = false, length = 80)
    var parameter: String = "",

    @Column(name = "catalog_name", nullable = false, length = 120)
    var catalog: String = "",

    @Column(name = "variable_name", nullable = false, length = 120)
    var variable: String = "",

    /**
     * A value typed on the agent's settings instead of a variable, for a
     * parameter that is text: written into the recipe as it is. Null for a
     * binding that names a variable, as every binding did before; a secret is
     * never typed here, because a typed value is one anybody reading the
     * agent's settings or its export reads too.
     */
    @Column(name = "literal_value", length = 2000)
    var literal: String? = null,

    /**
     * The box this is given on - `local`, or a box's row id - or null for
     * every box the agent uses. One with a box is that box's own over the one
     * for every box, so the same recipe on two boxes can read two tokens; with
     * none, every box reads the one given.
     */
    @Column(name = "box_ref", length = 40)
    var boxRef: String? = null,
) {
    /** Where this binding is held: its box, or every box. */
    val scope: String get() = boxRef ?: EVERY_BOX

    companion object {
        /** How a binding for every box is named where a box would be. */
        const val EVERY_BOX = "*"
    }
}

/** When an agent has to ask an advisor, whatever it thinks: a moment this server sees itself. [said] is how the agent is told. */
enum class AdvisorMoment(val said: String) {
    /** Never made to: the person's sentence guides it. */
    WHEN_IT_DECIDES(""),
    BEFORE_FINISHING("finishing a task"),
    BEFORE_PULL_REQUEST("pushing or opening a pull request from a box"),
}

/** One agent this agent may ask for advice, and on what terms; see [Agent.advisors]. */
@jakarta.persistence.Embeddable
data class AgentAdvisor(
    @Column(name = "advisor_id", nullable = false)
    var advisorId: Long = 0,

    /** When to ask it, in a person's words; null for whenever the agent thinks a second opinion helps. */
    @Column(name = "when_to_ask", length = 1000)
    var whenToAsk: String? = null,

    /** Whether it is given the conversation with the question, or the question alone. */
    @Column(name = "sees_conversation", nullable = false)
    var seesConversation: Boolean = true,

    @Enumerated(EnumType.STRING)
    @Column(name = "must_ask", nullable = false, length = 24)
    var mustAsk: AdvisorMoment = AdvisorMoment.WHEN_IT_DECIDES,
)

/**
 * This agent's own mark on one recipe of one box, over the box's; see [Agent.recipeMarks].
 * By the box's ref (`local`, or its row id) and the recipe's id, as the box's own
 * marks are held: both are installation-wide and never reused, and an export
 * carries them by box name and recipe id instead.
 */
@jakarta.persistence.Embeddable
data class AgentRecipeMark(
    @Column(name = "box_ref", nullable = false, length = 40)
    var boxRef: String = "",

    @Column(name = "recipe_id", nullable = false)
    var recipeId: Long = 0,

    @Enumerated(EnumType.STRING)
    @Column(name = "mark", nullable = false, length = 10)
    var mark: io.mszymanski.orknux.server.box.RecipeVisibility = io.mszymanski.orknux.server.box.RecipeVisibility.OFFER,
)

/** An AI agent configured by a workspace. */
@Entity
@Table(name = "agent")
class Agent(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    val workspaceId: Long,

    @Column(nullable = false)
    var name: String,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var type: AgentType,

    @Column(length = 500)
    var description: String? = null,

    @Column(name = "system_prompt", columnDefinition = "text")
    var systemPrompt: String? = null,

    @Column(nullable = false)
    var enabled: Boolean = true,

    /**
     * The model this agent thinks with.
     *
     * Null is none chosen. Nothing is substituted for it: which model an agent
     * uses changes what it costs and what it answers, and that is the
     * workspace's decision rather than one to make on its behalf.
     */
    @Column(name = "model_id")
    var modelId: Long? = null,

    /**
     * How much of that model's context window a session may take back, as a
     * percentage of it.
     *
     * Null falls through to `workspace.default_memory_share`, and where that is
     * null too, to the built-in default - which is the five numbers this used
     * to be five constants for, so an agent nobody has touched in a workspace
     * nobody has touched carries exactly what it carried before there was a
     * setting.
     *
     * A share rather than a count of tokens, and on the agent rather than
     * anywhere else, because a budget is two things owned by two rows: the
     * window is the model's and is already recorded on it, and how much of that
     * window is worth spending on remembering depends on what this agent's
     * tools give back. One agent reading whole files and another reading issue
     * lists can point at the same model and want different answers, and neither
     * of them wants the answer an installation-wide setting would give both.
     * `SessionMemoryBudget` holds the whole of the reasoning and the
     * arithmetic; this column holds the one number a person sets.
     */
    @Column(name = "memory_share")
    var memoryShare: Int? = null,

    /**
     * How many rounds of tool calls this agent gets before it has to answer.
     *
     * Null is the installation's own number, which is where every agent starts
     * and where most of them stay. On the agent rather than only on the
     * installation for the reason the memory share is: an agent with two tools
     * and one holding a catalogue of twenty want different answers, and the
     * number that suits both is the number that suits neither. A list, a load
     * and a lookup is three rounds before the work begins.
     */
    @Column(name = "max_rounds")
    var maxRounds: Int? = null,

    /**
     * How many of the agents this one asked may be working at once, in one of
     * its conversations; null is Admin -> Settings' number.
     *
     * On the agent because the limit that matters is usually its model's
     * deployment, not the installation: a Slack bot on an Azure deployment with
     * a capacity of 200 started five audits at once, every one of them failed
     * on the token rate limit, and the people in the thread had to tell it to
     * work one at a time - which it then broke by mistake an hour later. An
     * ask past the number waits for one to finish, and the agent is told so.
     */
    @Column(name = "max_subagents_at_once")
    var maxSubagentsAtOnce: Int? = null,

    /**
     * How hard its model thinks - `low`, `medium`, `high` or what its provider
     * takes - unless a chat or a workflow node asks for its own; null is the
     * provider's default. On the agent since V653, which carried each model's
     * over: on the model, every agent sharing a deployment shared it.
     */
    @Column(name = "reasoning_effort", length = 16)
    var reasoningEffort: String? = null,

    /** How much it says while it works; see [Chattiness]. A workflow node may override it. */
    @Enumerated(EnumType.STRING)
    @Column(name = "chattiness", nullable = false, length = 16)
    var chattiness: Chattiness = Chattiness.MEDIUM,

    /** How far it goes on its own before handing back; see [Initiative]. A workflow node may override it. */
    @Enumerated(EnumType.STRING)
    @Column(name = "initiative", nullable = false, length = 16)
    var initiative: Initiative = Initiative.DEFAULT,

    /**
     * How many tools this agent carries at once; null is the provider's ceiling.
     *
     * Issue #372. Tool search starts where the provider's own limit is reached -
     * 128 for OpenAI and Azure - and that is the number at which a request
     * *fails* rather than the number at which an agent starts choosing badly. A
     * model handed eighty tools is already picking from a list it cannot hold in
     * mind, and the context they occupy is paid for on every round of every
     * turn.
     *
     * So an agent can be given a smaller one, and below it the search that was
     * only a way to survive a hard limit becomes a way to keep an agent's
     * attention on a handful of things. [requiredTools] is what always travels;
     * the rest is found and dropped as the room is wanted.
     */
    @Column(name = "max_tools")
    var maxTools: Int? = null,

    /**
     * Whether this agent may ask orknux about orknux.
     *
     * The built-in server, which is not one of [mcpServers] and never appears
     * among them: those are addresses somebody registered, and this one is the
     * application the agent is already running inside. A boolean rather than a
     * name in that list, because there is no server to name.
     *
     * Granted, it can also start workflows — which is the point, and worth
     * knowing before granting it: an agent that starts a workflow which asks an
     * agent is a loop nothing here breaks.
     */
    @Column(name = "orknux_access", nullable = false)
    var orknuxAccess: Boolean = false,

    /**
     * Whether it may ask the person for tools it was not granted.
     *
     * On, it is offered [io.mszymanski.orknux.server.chat.GrantRequestTools]:
     * one tool that lists what it could be given, one that asks, and a person
     * answers in the conversation - accepted, the grant is the agent's for good.
     * Off, it is offered neither and cannot even ask. On by default, existing
     * agents included (V377): asking grants nothing by itself.
     */
    @Column(name = "may_ask_for_tools", nullable = false)
    var mayAskForTools: Boolean = true,


    /**
     * Which boxes this agent may open a sandbox session on, by label, one per
     * line; null or empty is none. Read and written through [boxLabels].
     *
     * By label rather than by box: several boxes may share a label, so one
     * grant is a group of boxes, and a box added later under a label an agent
     * holds is one it can use without anybody editing it. None by default,
     * the local box included - the local runtime runs commands as this
     * server's own user.
     *
     * A column of text rather than a table of rows, so a patch release could
     * add it: a nullable column is the one change an older jar does not notice.
     */
    @Column(name = "tin_labels")
    var boxLabelsText: String? = null,

    /** MCP servers this agent may connect to, in the order they were added. */
    // Each list in a select of its own, batched across rows, rather than joined:
    // joining several eager lists into one select returns every combination of
    // their rows, and an agent with a handful in each took a minute. Issue #616.
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_mcp_server", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var mcpServers: MutableList<String> = mutableListOf(),

    /**
     * Memory catalogs this agent may read, by name.
     *
     * By name rather than by id, the same way the MCP servers are: an agent is
     * configured against what the workspace calls things, and the list is a
     * grant — what an agent may look in, not everything the workspace knows.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_memory_catalog", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var memoryCatalogs: MutableList<String> = mutableListOf(),

    /**
     * Which skill catalogs this agent may draw on.
     *
     * The same kind of grant as [memoryCatalogs], and by name for the same
     * reason. Granted per catalog rather than per skill: what an agent is
     * expected to know is a decision worth making once, not once per skill.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_skill_catalog", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var skillCatalogs: MutableList<String> = mutableListOf(),

    /**
     * Variable catalogs whose secrets this agent may use, by name.
     *
     * Used, never read: a secret reaches a box command as an environment
     * variable through `orkbox_exec`, the model names it and never sees it, and
     * every place that shows what the box printed masks it. By name for the
     * reason [memoryCatalogs] is.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_secret_catalog", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var secretCatalogs: MutableList<String> = mutableListOf(),

    /**
     * Variable catalogs whose plain values this agent may read, by name. Not
     * masked anywhere: a value that is not a secret is one somebody chose to
     * let be read.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_variable_catalog", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var variableCatalogs: MutableList<String> = mutableListOf(),

    /**
     * What each `{{var:name}}` in its boxes' recipes reads, for this agent.
     *
     * A recipe is the installation's, written once for every workspace that
     * uses the box, so "push with the release bot's token" can only name a
     * slot; which of this workspace's secrets fills it is the agent's to say.
     * By catalog and name rather than id, as the catalog grants above are, so
     * an exported agent and a copied workspace carry it and point it at their
     * own variable of that name. Given here, it is a grant of that one variable
     * on its own: the agent is handed it in every box command without holding
     * its catalog. See [io.mszymanski.orknux.server.box.RecipeVariables].
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_recipe_variable", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    var recipeVariables: MutableList<AgentRecipeVariable> = mutableListOf(),

    /**
     * Where this agent sees a box's recipe differently from the box: Offer,
     * Always or Hide over the mark the box gives it. Only the exceptions, as
     * the skill marks are - a recipe with no row here follows the box, so a
     * mark the box changes later reaches this agent too, unless it said
     * otherwise. A mark changes how a recipe the box shows is shown; it never
     * shows a recipe from a catalog the box does not grant.
     *
     * Set one at a time from the agent's settings rather than with the form's
     * save, so that changing one is said to a conversation already running
     * rather than making its frame again; see
     * [io.mszymanski.orknux.server.box.BoxRecipes.ofBox] for where it is read.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_recipe_mark", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    var recipeMarks: MutableList<AgentRecipeMark> = mutableListOf(),

    /**
     * The skills inside those catalogs this agent may not see, by id. Issue #480.
     *
     * The catalogs say what is in scope and these two lists say what happens to
     * each skill inside them, the way the tools list works: a skill is Offered
     * by default, Hidden where its id is here, and Always where it is in
     * [requiredSkills].
     *
     * The exception is stored rather than the rule, for the reason
     * [hiddenTools] stores it: a skill added to a granted catalog next month
     * should arrive offered, not switched off because nobody went back and
     * ticked it. So an empty list is what every agent has and means "all of
     * them", which is also what every agent had before this existed.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_hidden_skill", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var hiddenSkills: MutableList<String> = mutableListOf(),

    /**
     * The skills in front of the model every turn, by id. Issue #480.
     *
     * The Always state. An offered skill is a name and a line the agent may
     * load; one marked here is loaded already - its whole page is in the system
     * turn before anybody says anything - because some instructions are not
     * "read this when it applies" but "this is how you work here", and an agent
     * that has to decide whether to read them has already half missed them.
     *
     * Costly on purpose: a page of markdown per turn per marked skill. That is
     * why it is a mark and not the default, and why the screen says what it
     * costs.
     *
     * A mark on a skill the agent cannot see does nothing, the way a mark on a
     * tool it is not granted does nothing: the grant decides whether, and the
     * mark only decides how.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_required_skill", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var requiredSkills: MutableList<String> = mutableListOf(),

    /**
     * The skills written out in full in the system turn, by id: the Embedded
     * state, beside Offer and Always.
     *
     * Always puts a skill in force and has the agent load it before its first
     * answer, which costs a round per skill on every new conversation. Embedded
     * puts its page under its name in the briefing itself, so there is nothing
     * to load - for the short rule that is cheaper to carry than to fetch. The
     * total is capped by `EMBEDDED_SKILLS_CHARACTERS`, past which the rest is
     * cut and the agent told to load it. A skill is in at most one of this and
     * [requiredSkills]; a save that puts it in one takes it out of the other.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_embedded_skill", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var embeddedSkills: MutableList<String> = mutableListOf(),

    /**
     * Which tools this agent may call, by name: the workspace's, the plugins',
     * and the server's own.
     *
     * The same grant as the rest, and the strictest of them in effect: a skill
     * is a page an agent reads, and a tool is code that does something. An agent
     * granted none calls none.
     *
     * The server's own built-ins are names here too, since issue #444 - the
     * note, the to-do list, the clock, the scratchpad, saving a file, finishing
     * a turn, drawing. Three of those were booleans on this row (`artifact_access`,
     * `finish_access`, `picture_link_access`) and the rest were handed out
     * without asking, so the Tools list that people read to see what an agent
     * may do showed three of them. One list now, and one rule: a name here is
     * offered, a name not here is not. See
     * [io.mszymanski.orknux.server.chat.BuiltInTools] for which names, and V302
     * for how every agent that predates the list kept what it had.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_granted_tool", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var tools: MutableList<String> = mutableListOf(),

    /**
     * Which of the granted tools always travel, where [maxTools] is set.
     *
     * Issue #372. A tool an agent uses constantly should not have to be found:
     * an agent spending a round rediscovering the one thing it does every time
     * pays the cost of the search without the benefit. Everything granted and
     * not named here is loaded when it is looked for and dropped again when the
     * room is wanted for something else.
     *
     * Read only where the agent carries a ceiling of its own. Without one every
     * granted tool travels, which is how every agent worked before this existed
     * and what an agent with a handful of tools should go on doing.
     *
     * By name, like the grant it qualifies: a workspace tool is granted by name,
     * so marking one has to be too or the two come apart at the first rename.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_required_tool", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var requiredTools: MutableList<String> = mutableListOf(),

    /**
     * Which of the server's own tools this agent may *not* use. Issue #455.
     *
     * The one list here that says no rather than yes, and it is the built-ins
     * alone. #444 put them in [tools] with everything else, which reads well on
     * the screen and has a fault that only shows at the next release: a
     * built-in added later is in no agent's list, so it would arrive switched
     * off for everybody, silently, until somebody wrote a migration to
     * remember it - and an agent made by a door that did not know to add the
     * names had none at all.
     *
     * So what is stored is the exception. A built-in not named here is
     * offered, which makes "built-in" mean what it says: it is there unless
     * somebody turned it off, on every agent that exists and every one made
     * afterwards. The screen is unchanged - the form still sends one list of
     * tool names, and the door turns the built-ins among them into this. What
     * [requiredTools] says about a built-in is untouched by any of it: a mark
     * qualifies a tool that is on and says nothing about whether it is.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_hidden_tool", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var hiddenTools: MutableList<String> = mutableListOf(),

    /**
     * Which tools this agent holds only to hand on, by name: the Delegate
     * visibility, the fourth beside Hide, Offer and Always.
     *
     * A name here is never offered to the agent itself - not carried, not
     * findable, and refused in words if it is called - and is one it may give
     * to an agent it creates with `agent_create`. Held apart from [tools]
     * rather than as a mark on it, because every reader of [tools] offers what
     * it names, and a mark that had to be remembered by each of them would be
     * forgotten by one. A name is in at most one of the two.
     *
     * For a built-in, Delegate is also hidden ([hiddenTools]), so the inverted
     * built-in rule says no to it without having to know about this list.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_delegated_tool", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var delegatedTools: MutableList<String> = mutableListOf(),

    /**
     * The tools Blocked for this agent, by the name `tools_ungranted` gives
     * each: never granted - the API takes a blocked name out of [tools] and
     * its marks - left out of what `tools_ungranted` shows it, and refused as
     * something that does not exist here when it asks for one by name, in a
     * chat or with a task's `task_request_permission`. A person unblocks one
     * on the agent's page to grant it.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_blocked_tool", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "name", nullable = false)
    var blockedTools: MutableList<String> = mutableListOf(),

    /**
     * Which of the workspace's models this agent may create temporary agents
     * with, by id. Empty - every agent before this, and every temporary agent -
     * is an agent that cannot create agents at all, and is not offered
     * `agent_create`. That is also what makes nesting impossible: a temporary
     * agent is given none, so whatever it was handed, it cannot make another.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_creatable_model", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "model_id", nullable = false)
    var creatableModelIds: MutableList<Long> = mutableListOf(),

    /**
     * Made by another agent inside one conversation, for that conversation.
     *
     * A real row, so it is asked through `ask_agent` like any other agent and
     * its sessions read like any other; hidden from every list, picker and
     * listing, never versioned and never copied with its workspace, and
     * removed by `agent_dismiss` or when [createdBySessionId] has been idle long
     * enough (see [TemporaryAgents.sweep]).
     */
    @Column(name = "temporary", nullable = false)
    val temporary: Boolean = false,

    /** The conversation that created it, where [temporary]. */
    @Column(name = "created_by_session_id")
    val createdBySessionId: Long? = null,

    /** The agent that created it, where [temporary]. */
    @Column(name = "created_by_agent_id")
    val createdByAgentId: Long? = null,

    /**
     * Which of the workspace's connections this agent may name when a tool
     * takes one, by id.
     *
     * By id and not by name, unlike every other grant here: a connection
     * parameter is stored by id everywhere else - a plugin's setting, a node's
     * choice - and a grant that renamed itself out of meaning when somebody
     * renamed the connection would be the trap the others avoid by naming
     * things a workspace renames rarely.
     *
     * The briefing lists these with a standing instruction: use one only when
     * explicitly told to, and otherwise leave a tool to its configured
     * default. A grant is permission, not encouragement.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_connection", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "connection_id", nullable = false)
    var connections: MutableList<Long> = mutableListOf(),

    /**
     * Which other agents this one may put a question to, by id.
     *
     * Issue #350. An agent that needs work doing in a system it holds no tools
     * for had two ways out, and both are bad: be granted those tools as well -
     * forty descriptions in its context and a chain of lookups in its rounds -
     * or hand the job back to whoever asked. A specialist asked one question
     * does the looking up in a conversation of its own, and what comes back is
     * the answer rather than the working.
     *
     * By id, like the connections above and for the same reason: an agent is
     * pointed at by id everywhere else, and a grant by name would come apart the
     * first time somebody renamed one.
     *
     * One level. An agent reached this way is asked with its own briefing and
     * its own tools but is granted no agents of its own, however many its row
     * names - see [io.mszymanski.orknux.server.chat.AgentRunTools]. A depth
     * counter would be a number to tune; no depth at all is a rule that cannot
     * be got round, and two specialists in a ring is the failure it prevents.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_agent", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    @Column(name = "granted_id", nullable = false)
    var agents: MutableList<Long> = mutableListOf(),

    /**
     * The agents this one may ask for advice while it works. Issue #87.
     *
     * Beside [agents] and not a kind of it: one of those is given work and
     * does it with its own tools, an advisor answers one question and does
     * nothing. By id, as they are. See [io.mszymanski.orknux.server.chat.AdvisorTools].
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @Fetch(FetchMode.SELECT)
    @CollectionTable(name = "agent_advisor", joinColumns = [JoinColumn(name = "agent_id")])
    @OrderColumn(name = "position")
    var advisors: MutableList<AgentAdvisor> = mutableListOf(),

    /** How many questions it may put to its advisors in one turn. */
    @Column(name = "max_advisor_questions", nullable = false)
    var maxAdvisorQuestions: Int = 3,

    /**
     * Which icon a node drawn from this starts with.
     *
     * A seed, not a rule: the node owns its icon once it has one, the same way
     * it owns the parameters this seeded. Null draws whatever the kind draws.
     */
    @Column(length = 40)
    var icon: String? = null,

    /**
     * When this agent was last saved, and by whom.
     *
     * The two stamps every other versioned component already carried. A
     * revision holds the state that was displaced and says when *that* state
     * was saved, so without these an agent's history could only report when
     * each version stopped being current — which is not the question anybody
     * asks of one.
     *
     * Every door that changes an agent writes them, the MCP tools included:
     * an agent switched off by another agent was still switched off by
     * somebody, and a stamp that only the browser updated would be a stamp
     * that quietly lied about the changes nobody watched.
     */
    @Column(name = "last_modified_at", nullable = false)
    var lastModifiedAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "last_modified_by", nullable = false, length = 120)
    var lastModifiedBy: String = "",

    /**
     * Whether this is a chat model standing in for an agent: what a chat with
     * a model and no agent answers as, made in memory for each turn by
     * [io.mszymanski.orknux.server.chat.ModelChats] and never saved. Not a
     * column - V765 dropped the one the saved plain agents carried, and turned
     * their chats into chats on the model - so it is false on every row read
     * from the database.
     *
     * **It is what makes the conversation bare.** While it is set the agent
     * is offered no tool at all - not its own, not what a session or a chat
     * lends - and is briefed with nothing: see
     * [io.mszymanski.orknux.server.chat.AgentTools.offeringFor],
     * [io.mszymanski.orknux.server.chat.BuiltInTools.lentTo] and
     * [io.mszymanski.orknux.server.chat.AgentBriefing.grants]. Somebody who
     * picked a model asked what the model says; a scratchpad, a widget or
     * twenty-five thousand characters of how-you-run in front of a "hi" is the
     * server answering instead.
     */
    @jakarta.persistence.Transient
    val plainModel: Boolean = false,

    /**
     * The task whose own turn this copy takes, or null: set only on the copy
     * [io.mszymanski.orknux.server.task.TaskWorker] makes for a task's loop,
     * widened by what was approved for that task, and never on a row read
     * from the database. It is what says the turn is the task's - where
     * asking goes through `task_request_permission` - rather than the
     * session: a chat continuing a task's session has a person in it, and is
     * asked in like any chat. And what [io.mszymanski.orknux.server.box.Boxes.labelsNow]
     * reads the task's approved boxes by, which the agent's row does not hold.
     */
    @jakarta.persistence.Transient
    val workingOnTask: Long? = null,
) {

    /*
     * The three switches that used to be columns, read off the grant list.
     *
     * Issue #444 made saving a file, finishing a turn and asking for a picture's
     * address names in [tools] like every other built-in, and dropped the
     * booleans that had said the same thing a second way. These stay as views of
     * the list so that the loop that lends `finish_answer` and the shed that
     * offers `picture_link` go on asking the question in the words they always
     * did, and so the API's `finishAccess` and its two siblings keep answering.
     * Not columns: Hibernate maps the fields, and a property with no field
     * behind it is exactly what this is.
     */

    /** Whether it may keep a file it made; `save_artifact` not hidden. */
    val artifactAccess: Boolean
        get() = io.mszymanski.orknux.server.chat.BuiltInTools
            .granted(this, io.mszymanski.orknux.server.chat.AgentTools.SAVE_ARTIFACT)

    /** Whether it may end its turn by saying so; `finish_answer` not hidden. */
    val finishAccess: Boolean
        get() = io.mszymanski.orknux.server.chat.BuiltInTools.granted(this, FinishAnswerTools.FINISH)

    /** Whether it may ask for a picture's address; `picture_link` not hidden. */
    val pictureLinkAccess: Boolean
        get() = io.mszymanski.orknux.server.chat.BuiltInTools
            .granted(this, io.mszymanski.orknux.server.workflow.StepPictureTools.LINK)

    /**
     * The box labels this agent may use, trimmed, each once, in the order given.
     * A view of [boxLabelsText], with no field of its own for Hibernate to map.
     */
    var boxLabels: List<String>
        get() = parseBoxLabels(boxLabelsText)
        set(value) {
            boxLabelsText = value.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                .joinToString("\n").ifEmpty { null }
        }


    companion object {
        /** One label per line, as the column holds them. */
        fun parseBoxLabels(text: String?): List<String> =
            text.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}
