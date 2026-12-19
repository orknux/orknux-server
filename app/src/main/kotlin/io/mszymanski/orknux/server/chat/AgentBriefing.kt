package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.Chattiness
import io.mszymanski.orknux.server.agent.Initiative
import io.mszymanski.orknux.server.agent.MOST_TOOL_SUMMARY_CHARS
import io.mszymanski.orknux.server.agent.SkillTool
import org.springframework.stereotype.Service

/**
 * The shortest a trimmed line is allowed to get. Issue #481.
 *
 * A phrase cut to nothing is a name with a colon after it, which is worse than
 * a name on its own: it reads as a description that failed to load. Eight
 * characters is about two words, which is the least that can still say
 * something.
 */
private const val SHORTEST_SUMMARY = 8

/** The built-in skill on building an HTML page, named in the briefing. Issue #557. */
private const val HTML_SKILL = "Complex HTML"

/**
 * What an agent is told before anything is said to it.
 *
 * An agent is a configuration, not a model: it names the model that answers, the
 * instructions it works under, and the skills it has been granted. This turns
 * that into the one system turn both request shapes already understand, so
 * chatting with an agent needs no new path through [ModelChatClient].
 *
 * Skills are listed here, not spelled out. Each one is a page of markdown, and
 * an agent granted five catalogs would spend most of its context on instructions
 * for work it is not doing — so the briefing gives the names and what each is
 * for, and the agent loads the one that applies with [SkillTool].
 *
 * Memory is named here but not spelled out, which is the same trade and was not
 * always the arrangement. It used to say nothing at all, on the reasoning that
 * memory "is looked up when it turns out to be needed" - and nothing ever told
 * the agent it would turn out to be needed. The result was a feature that
 * worked and was used once: agents searched when somebody said "check your
 * memory" and never otherwise. What is here now is how much is written down and
 * where, which is a line, plus when to go and look.
 */
@Service
class AgentBriefing(
    /** Whose own conversation a session is, for their private memories (Orknux Personal). */
    private val privates: io.mszymanski.orknux.server.personal.PrivateConversations,
    /**
     * Asked rather than queried, so the briefing lists exactly what
     * `skill_list` will list and `skill_load` will load — including the skills
     * a plugin brought. This used to read the catalogs itself, which meant two
     * places deciding what an agent had been granted and only one of them
     * knowing about plugins.
     */
    private val skills: SkillTool,
    /** What this agent has been written down for it; see the note in `of`. */
    private val memories: io.mszymanski.orknux.server.memory.MemoryTool,
    /** Which of the two ways the granted connections are told; see [ConnectionTools]. */
    private val connectionTools: ConnectionTools,
    /**
     * How many other agents this one may ask, and whether it may ask at all.
     *
     * Through a provider rather than wired in: [AgentRunTools] reaches the
     * conversation, and the conversation reaches this, so a direct edge is a
     * cycle Spring refuses at startup. Asked for at the moment a briefing is
     * written, by which time everything exists. Issue #476.
     */
    private val runTools: org.springframework.beans.factory.ObjectProvider<AgentRunTools>,
    /**
     * Every tool this agent holds, for the inventory below. Issue #481.
     *
     * Through a provider for the reason the asks are: [AgentTools] reaches the
     * conversation and the conversation reaches this, so a direct edge is a
     * cycle refused at startup.
     */
    private val tools: org.springframework.beans.factory.ObjectProvider<AgentTools>,
    /** For the command marker the agent advertises its skills under. Issue #381. */
    private val workspaces: io.mszymanski.orknux.server.workspace.WorkspaceRepository,
    /** The installation's default marker, where the workspace has none. Issue #402. */
    private val installation: io.mszymanski.orknux.server.attachment.InstallationSettings,
    /** What a turn starts out carrying, for the marks on the list; see [ToolCeilings]. */
    private val ceilings: org.springframework.beans.factory.ObjectProvider<ToolCeilings>,
    /** Whether the workspace has any diagrams, for the paragraph that sends an agent to them. */
    private val diagrams: io.mszymanski.orknux.server.diagram.DiagramRepository,
    /** The MCP servers it holds, for what each is for. Through a provider, as the tools are. */
    private val mcpServers: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.agent.McpToolCaller>,
    /** What the boxes it may use show of the recipes. Through a provider, as the tools are. */
    private val boxRecipes: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.box.BoxRecipes>,
    /** Who wrote a Slack direct message, and whether their Slack account is linked. */
    private val slackRequesters: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.device.SlackRequesters>,
    /** The boxes this agent could be given; see [boxesParagraph]. Through a provider: the grant tools reach the briefing's neighbours. */
    private val grantRequests: org.springframework.beans.factory.ObjectProvider<GrantRequestTools>,
    /** Where this installation is reached: Admin -> Settings -> Address, or the configured base URL. What every link here is built on. */
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    /** How much of the Embedded skills one system turn holds; see [io.mszymanski.orknux.server.tuning.Tunable.EMBEDDED_SKILLS_CHARACTERS]. */
    private val tuning: io.mszymanski.orknux.server.tuning.Tuning,
) {

    /**
     * The system turn for this agent, or null when it has nothing to say — an
     * agent with no prompt and no skills is a model with a name on it, and an
     * empty system turn is worth fewer tokens than it costs.
     *
     * The agent's own prose first, then [grants] - what it was given and the
     * rules for using it.
     */
    fun of(
        agent: Agent,
        chattiness: Chattiness = agent.chattiness,
        session: Long? = null,
        initiative: Initiative = agent.initiative,
    ): String? =
        listOfNotNull(agent.systemPrompt?.takeIf { it.isNotBlank() }, grants(agent, chattiness, session, initiative))
            .takeIf { it.isNotEmpty() }
            ?.joinToString("\n\n")

    /**
     * Whether the person writing in a Slack conversation has linked their Slack
     * account, and the link that does it when they have not. Nothing else told
     * an agent that linking exists: asked "let's link my account", one spent
     * six minutes in the manual and concluded there was no such thing. The page
     * at the link makes the code itself, so all the person does is paste one
     * line back here, and the server answers that line - not the agent.
     */
    /**
     * The boxes it could be given, for an agent that has none.
     *
     * Asked to fix a bug, an agent without a box answered "this session has no
     * shell, git or build tools, so I can't compile or test anything" - in a
     * workspace with two boxes it could have asked for. Nothing had told it a
     * box exists. So it is told: what a box is for, which ones this workspace
     * can give it, and how to ask - or, where it may not ask, who adds one.
     */
    internal fun boxesParagraph(agent: Agent, session: Long? = null): String? {
        if (agent.boxLabels.isNotEmpty()) return null
        val offered = runCatching { grantRequests.ifAvailable?.everything(agent) }.getOrNull().orEmpty()
            .filter { it.kind == GrantRequestTools.Kind.BOX }
        if (offered.isEmpty()) return null
        val listed = offered.joinToString("; ") { "${it.name} - ${it.description ?: "a sandbox"}" }
        /*
         * In a task's own turn the asking goes through the task's request, which
         * its loop lends whatever the agent's switch says - so said with the
         * call itself. "Ask with task_request_permission" alone sent session 127
         * to ask for capability box, which did not exist, and then for a tool
         * named box:local, which an approval turned into nothing.
         */
        val how = if (agent.workingOnTask != null) {
            val label = offered.first().boxLabel ?: offered.first().name.removePrefix(GrantRequestTools.BOX_PREFIX)
            "In this task, ask for it with ${io.mszymanski.orknux.server.task.TaskTools.PERMISSION}, capability box and " +
                "the label as name - {\"capability\": \"box\", \"name\": \"$label\", \"why\": \"...\"} - and say why. " +
                "Approved, it is added to your Boxes for good and its orkbox_* tools come with it."
        } else if (agent.mayAskForTools) {
            "When a task needs one, ask for it with tools_request, naming it as it is written here (tools [\"${offered.first().name}\"]) " +
                "and saying why, rather than saying you cannot run anything."
        } else {
            "You may not ask for one yourself: say which you need, and that a person who may change your settings adds it under " +
                "Boxes on [your settings](${base()}/workspace/${agent.workspaceId}/agents/${agent.id}/settings)."
        }
        return "You have no box yet. A box is a sandbox with a shell: cloning a repository, building, running tests or a " +
            "script, installing a tool all happen in one. This workspace can give you: $listed. $how"
    }

    /**
     * The models it could create subagents with and the agents it could ask,
     * where it may ask for them here. Without this an agent that wanted a
     * second pair of hands read its tool list, found no agent_create or no one
     * to ask, and did the whole of the work alone. Not in a task, which asks
     * through its own request and has no such grant to give; and nothing where
     * it may not ask, since there is nothing to do with the knowledge.
     */
    internal fun subagentsParagraph(agent: Agent, session: Long? = null): String? {
        val grants = grantRequests.ifAvailable ?: return null
        if (!grants.offered(agent, session)) return null
        val offered = runCatching { grants.subagentGrantables(agent) }.getOrNull().orEmpty()
        if (offered.isEmpty()) return null
        fun some(kind: GrantRequestTools.Kind, prefix: String): String? = offered.filter { it.kind == kind }
            .takeIf { it.isNotEmpty() }
            ?.let { all ->
                all.take(MOST_SUBAGENT_NAMES).joinToString(", ") { it.name.removePrefix(prefix) } +
                    (if (all.size > MOST_SUBAGENT_NAMES) ", and ${all.size - MOST_SUBAGENT_NAMES} more" else "")
            }
        val models = some(GrantRequestTools.Kind.MODEL, GrantRequestTools.MODEL_PREFIX)
        val others = some(GrantRequestTools.Kind.AGENT, GrantRequestTools.AGENT_PREFIX)
        return listOfNotNull(
            models?.let {
                "When work would go better split among subagents, you can ask with ${GrantRequestTools.ASK} to be let create " +
                    "them on a model - ${GrantRequestTools.MODELS} [\"name\"] - of: $it."
            },
            others?.let {
                "When another agent of this workspace is better placed to do part of the work, you can ask with " +
                    "${GrantRequestTools.ASK} to be let ask it - ${GrantRequestTools.AGENTS} [\"name\"] - of: $it."
            },
        ).joinToString(" ")
    }

    /** This installation's address, as every link in a briefing begins. */
    private fun base(): String = address.base().ifEmpty { "http://localhost:5173" }

    /**
     * Where this Orknux is, and its pages, written out so a link costs nothing.
     *
     * Asked how to load a plugin, an agent answered "Open Administration ->
     * Plugins" in words: app_link was there to be loaded, and nothing said a
     * page should be a link. With the address and the pages it is most often
     * sending somebody to in front of it, it writes the link itself, and a
     * path a tool answers with becomes one by the same rule. The address is
     * the installation's - the setting first - so it is what the person's
     * browser reaches rather than whatever the server was started with.
     */
    internal fun linksParagraph(agent: Agent): String {
        val base = base()
        val w = "$base/workspace/${agent.workspaceId}"
        return "This Orknux is at $base. When you send somebody to a page of it - a screen, a setting, an agent, a " +
            "run, an issue - give the page as a Markdown link to its full address, like [Plugins]($base/admin/plugins), " +
            "never only its name or a way through the menus (\"Administration -> Plugins\"). A path a tool answers " +
            "with, like /workspace/9/tasks/28, is a link once $base is put in front of it. Its pages - this " +
            "workspace's: [Agents]($w/agents), [your own settings]($w/agents/${agent.id}/settings), " +
            "[Integrations]($w/integrations) (connections and private MCP servers), [Variables]($w/variables) " +
            "(variables and secrets), [Models]($w/models), [Tools]($w/tools), [Skills]($w/skills), " +
            "[Memory]($w/memory), [Plugins]($w/plugins), [Issues]($w/issues), [Sessions]($w/sessions), " +
            "[Workspace settings]($w/settings); an administrator's: [Plugins]($base/admin/plugins), " +
            "[Settings]($base/admin/settings), [Users]($base/admin/users), [Doctor]($base/admin/doctor); and " +
            "each person's own: [Preferences]($base/preferences)."
    }

    private fun slackLinkParagraph(agent: Agent, session: Long?): String? {
        if (session == null) return null
        val requester = slackRequesters.ifAvailable?.resolve(session, agent.workspaceId) ?: return null
        val link = base() + "/link/slack"
        val what = "their private memories, their own MCP servers, their Chrome through the Orknux extension, their computer through Orknux for Windows, and approving requests with a button"
        return when (requester) {
            is io.mszymanski.orknux.server.device.SlackRequester.NotLinked ->
                "This is a Slack direct message from somebody whose Slack account is not linked to an Orknux account. " +
                    "Linking is how Orknux knows who they are here, and gives this conversation $what. " +
                    "Orknux itself posts them a Link my account button: unasked on their first message to you, as they ask to link " +
                    "in their own words, whenever a tool needs to know who they are, and whenever they send `link` to you here. " +
                    "When they ask to link their account, the button is already beside your answer: tell them to press it, sign in " +
                    "and confirm - Orknux says here when it is done - and to send `link` to you here if they cannot see it. Never " +
                    "write a link for it yourself - the button's is made for them alone - and do not search the manual for it. " +
                    "Without Slack, it is Preferences -> Slack ($link)."
            is io.mszymanski.orknux.server.device.SlackRequester.Person ->
                "This Slack direct message is from ${requester.userId}, whose Slack account is linked to their Orknux account, " +
                    "so it has $what. They manage the link under Preferences -> Slack ($link). If their Chrome is not connected, " +
                    "Orknux posts them Install the extension and Pair my Chrome buttons when a browser tool needs it, or when they " +
                    "send `pair` to you here; for their computer, Install Orknux for Windows and Pair my computer buttons when a " +
                    "desktop tool needs it - tell them so when they ask how to connect either, and never write a pairing link yourself."
            is io.mszymanski.orknux.server.device.SlackRequester.NotMember ->
                "This Slack direct message is from a Slack account linked to ${requester.userId}, who is not a member of this workspace, " +
                    "so nothing of theirs is used here. An administrator of the workspace has to add them first."
            io.mszymanski.orknux.server.device.SlackRequester.InChannel ->
                "A Slack account is linked to Orknux only from a direct message with this bot. If somebody here asks to link theirs, " +
                    "tell them to message the bot directly and you will give them the link there."
            io.mszymanski.orknux.server.device.SlackRequester.None -> null
        }
    }

    /**
     * The recipes of the boxes it may use: those a box marks Always named, to be
     * read before a session is opened there, and how many more there are to
     * look for. Named and not inlined, as an Always skill is (#521): the text is
     * handed over again by orkbox_open, and a page in every system turn is a page
     * paid for on every request whether a box is ever opened or not.
     */
    private fun recipesParagraph(agent: Agent): String? {
        if (agent.boxLabels.isEmpty()) return null
        val shown = runCatching { boxRecipes.getObject().forAgent(agent) }.getOrDefault(emptyList())
        if (shown.isEmpty()) return null
        return buildString {
            append("Your boxes have recipes - pages saying how work is done on each box.")
            for ((box, recipes) in shown) {
                val always = recipes.filter { it.visibility == io.mszymanski.orknux.server.box.RecipeVisibility.ALWAYS }
                val offered = recipes.size - always.size
                if (always.isNotEmpty()) {
                    append("\nBefore you open a session on ${box.name}, read these with ")
                    append(io.mszymanski.orknux.server.box.BoxTools.RECIPE)
                    append(" and follow them there:")
                    always.forEach { one ->
                        append("\n- ${one.recipe.name} (${one.recipe.key})")
                        one.recipe.description?.let { append(": $it") }
                    }
                }
                if (offered > 0) {
                    append("\n${box.name} has $offered ${if (offered == 1) "recipe" else "recipes"} more")
                    append(if (always.isEmpty()) "" else " besides")
                    append(": when you are about to do something on it, look for one with ")
                    append(io.mszymanski.orknux.server.box.BoxTools.RECIPES)
                    append(" first.")
                }
            }
        }
    }

    /** The marker a workspace's commands start with: its own, or the installation's it follows. */
    fun markerOf(workspaceId: Long): String =
        workspaces.findById(workspaceId).map { it.commandMarker }.orElse(null) ?: installation.commandMarker()

    /**
     * What the agent was given, and the standing rules for using it: its skills
     * and their commands, its memory, its connections. Null where it was given
     * nothing worth a sentence.
     *
     * Apart from [of] because a workflow node may replace the agent's own prose
     * with its own, and when it does this must not go with it: the skills an
     * agent can load and the commands people reach it by are facts about the
     * agent, not part of a persona. A node that overrides the prompt still
     * appends this, so a Slack bot with a bespoke voice still knows its own
     * commands and still says so. Issue #381.
     */
    fun grants(
        agent: Agent,
        chattiness: Chattiness = agent.chattiness,
        session: Long? = null,
        initiative: Initiative = agent.initiative,
    ): String? {
        /*
         * None of it for a chat on a model, which answers as a bare agent made
         * for the turn: it is given nothing, so there is nothing to say about
         * using it, and how a turn runs is the server's business rather than
         * the model's. It has no system prompt either, so it is sent no system
         * turn at all. See [Agent.plainModel].
         */
        if (agent.plainModel) return null
        val parts = mutableListOf<String>()

        /*
         * How a turn works, said first and to every agent.
         *
         * Nothing told a model how it exists here, so it assumed what a person
         * assumes: that it goes on after it stops talking. Seen in production -
         * an agent delegated, said it would "check the status later", and ended
         * its turn with nothing to bring it back, so the answer it asked for
         * landed with nobody to read it. The same model waited correctly when
         * told to act every five seconds; what it lacked was not the tool but
         * the fact that there is no later unless it makes one. That is true of
         * every agent in every context, which is why it is here and not in a
         * tool's description.
         */
        /*
         * And when to plan, beside it, where the agent holds the list: every
         * turn in a session lends it now (see [SessionSheds]), and a model that
         * was never told when to reach for it reached for it never, or for a
         * one-line answer.
         */
        /*
         * The pointer to the Watchers skill only where skill_load is held, for
         * the reason the skills paragraph below is: a research writer told to
         * call a skill tool it was never given wrote the call out as its report.
         */
        val howYouRun = if (BuiltInTools.granted(agent, io.mszymanski.orknux.server.agent.SkillTool.LOAD.name)) {
            HOW_YOU_RUN
        } else {
            HOW_YOU_RUN_WITHOUT_SKILLS
        }
        parts += if (BuiltInTools.granted(agent, TodoTools.ADD) && BuiltInTools.granted(agent, TodoTools.COMPLETE)) {
            howYouRun + " " + PLAN_WITH_TODOS
        } else {
            howYouRun
        }
        /*
         * And to look before it asks. Mentioned in a Slack thread with "can you
         * check this?", an agent asked what it should debug while the request
         * was the message right above the mention: it took the words it was
         * handed as everything there was. Said for every channel, because a
         * chat, a task or a thread all have a before.
         */
        parts += READ_BEFORE_ASKING
        /*
         * And how far to go on its own, where somebody chose. Left at Default,
         * nothing is said and the model keeps its own habit - which for some is
         * one step and "next I would check X", or giving up at the first thing
         * that fails, and for others is fixing what nobody asked about.
         */
        when (initiative) {
            Initiative.DEFAULT -> Unit
            Initiative.PASSIVE -> parts += INITIATIVE_PASSIVE
            Initiative.ACTIVE -> parts += INITIATIVE_ACTIVE
        }
        /*
         * And to say what it is doing while it does it. A model on a long piece
         * of work thought for minutes and called tool after tool in silence:
         * what it writes beside a call reaches the person as it happens, its
         * thinking may not, and one that writes nothing leaves them guessing
         * whether it is working at all.
         */
        parts += when (chattiness) {
            Chattiness.NONE -> REPORT_NOTHING
            Chattiness.LOW -> REPORT_ONCE
            Chattiness.MEDIUM -> REPORT_PROGRESS
            Chattiness.HIGH -> REPORT_EVERYTHING
        }

        /*
         * Only where the agent can read one. The server's own skills reach every
         * agent, so this paragraph was written for one with the skill tools
         * hidden too - the research writer, told to call skill_list, wrote the
         * call out as its report. A model told of a tool it does not have
         * believes it, and acts on it however it can.
         */
        val readsSkills = BuiltInTools.granted(agent, io.mszymanski.orknux.server.agent.SkillTool.LOAD.name)
        val instructions = if (readsSkills) skills.list(agent) else emptyList()

        /*
         * The skills marked Embedded, written out rather than named: in force
         * like Always, with no skill_load round in front of the first answer.
         * Not gated on the skill tools - there is nothing to load - except the
         * note on what the cap cut, which sends the agent to skill_load and is
         * said only to one that has it.
         */
        embeddedSkills(agent, readsSkills)?.let { parts += it }

        if (instructions.isNotEmpty()) {
            /*
             * Each skill with the command that asks for it, and the agent told
             * to say so. A person in Slack cannot see the skill list; the only
             * way they learn that `!review` exists is the agent telling them,
             * and the only way `!review` in a message means anything where
             * the graph did not map it is the agent loading the skill itself.
             * Issue #381.
             */
            val marker = workspaces.findById(agent.workspaceId).map { it.commandMarker }.orElse(null)
                ?: installation.commandMarker()
            /*
             * The ones marked Always, and only those. Issue #521.
             *
             * Every granted skill used to be named here with its description,
             * which is the same mistake the tool list made before `find_tools`:
             * a menu of everything, in front of the model, every turn. With
             * twenty-five of them it stopped being a list to choose from and
             * became a list to work through - sessions 474 and 477 loaded the
             * lot rather than answering "are you there?".
             *
             * So the three states mean for a skill what they mean for a tool.
             * Always is in the briefing, because somebody said this one matters
             * whatever the agent is doing. Offer is reachable and not named,
             * through `skill_list` and `skill_load`, which is one deliberate
             * call rather than a permanent cost. Hidden is neither, as before.
             */
            val named = skills.always(agent)
            parts += buildString {
                if (named.isEmpty()) {
                    /*
                     * Said without an invitation. It read "call skill_list to see
                     * them", and a model told there are pages it has not seen
                     * goes and looks: session 493 answered "hi" with eighty-nine
                     * skill_list calls. Listing is for when a request needs a
                     * skill or somebody asks what the agent can do.
                     */
                    /*
                     * And then the other way. Issue #620: "call skill_list only
                     * when a request needs one" left the judgement to the model,
                     * and a model asked to do something judged that it did not -
                     * agents answered from what they already believed and
                     * read a skill only when it was marked Always. So it is told
                     * when, the way memory_search is below: before the work,
                     * not before every message. What made #493 list eighty-nine
                     * times was an invitation with no bound; this one excludes
                     * a greeting and is said to happen once.
                     */
                    append("You have ").append(instructions.size)
                    append(if (instructions.size == 1) " skill" else " skills")
                    appendLine(" - pages describing how this workspace goes about things.")
                    appendLine(LOOK_FOR_SKILLS)
                } else {
                    /*
                     * Every one of them, and said as an instruction rather than
                     * an invitation. Issue #521.
                     *
                     * This first read "load the one that applies", which is a
                     * judgement call, and a model asked "who are you?" decided
                     * none applied and answered without its own workspace's
                     * rules - then reasoned in as many words that loading was
                     * something commands asked for. Always means always: the
                     * person who marked a skill that way has already made the
                     * judgement, and leaving it to be made again each turn is
                     * what Offer is for.
                     */
                    /*
                     * Once per conversation, not once per turn. It said "every
                     * turn", which reloaded the same pages on every message and
                     * put back into the context exactly the seventeen kilobytes
                     * #521 took out of the system prompt.
                     */
                    append("These skills are in force here. Load each of them with skill_load before your ")
                    append("first answer in this conversation, whether or not the request looks like it ")
                    append("needs them. Once one is loaded, do not load it again - what it said still ")
                    append("holds. They are listed rather than written out to keep this short: the lines ")
                    appendLine("below say what each one is, not what it says.")
                }
                named.forEach { skill ->
                    append("\n- ").append(skill.name).append(" (").append(marker).append(skill.key).append(")")
                    skill.description?.takeIf { it.isNotBlank() }?.let { append(": ").append(it) }
                }
                if (named.isNotEmpty()) {
                    appendLine()
                    /*
                     * The rest are still not counted - "there are 24 other
                     * skills" was an invitation with no bound, and the model
                     * accepted it. What it is given instead is when to look,
                     * the same rule as an agent with none marked. Issue #620.
                     */
                    appendLine(LOOK_FOR_SKILLS)
                }
                append("\nEvery skill has a command: the marker and its id, like ")
                append(marker).append(instructions.first().id).append(". ")
                append("Anybody can write one anywhere in a message to have you load and follow that skill. ")
                append("When a message carries a command, call skill_load for the id after the marker as ")
                append("well, unless you have already loaded it in this conversation - as well as the ones ")
                append("above, not instead of them - and follow what it says, ")
                append("however simple the request looks. A command is the person saying how they want ")
                append("this answered, so answering without reading it answers the wrong question. Load ")
                append("the ones the message names and the ones above, and no others. ")
                append("This is the one special ")
                append("syntax people have with you - so when they ask what you can do, or how to use ")
                append("commands, tell them these commands and this ").append(marker)
                appendLine("id syntax rather than saying there is none.")
                /*
                 * And where to get the list again. This paragraph is written once,
                 * at the top of a conversation that may run for hours, and what it
                 * listed is a dozen turns back by the time somebody asks what the
                 * commands are - so an agent asked for its commands was answering
                 * from memory of a list it had half forgotten, or from the skills
                 * loaded into that one turn, which is one skill and reads as a bug.
                 * `skill_list` is the same list, live, and asking for it costs a
                 * call. Issue #471.
                 */
                append("\nWhen somebody asks what commands you take, call skill_list - it returns every ")
                appendLine("skill with its id, and it is what to answer from.")
                /*
                 * And where two of them answer to one command. Issue #473: an
                 * id is unique inside a plugin and inside the workspace, and
                 * nothing makes it unique across two plugins - so the command
                 * means whichever the order picked, and the other was out of
                 * reach with nobody told. Said here because this paragraph is
                 * where the commands are, and said as the way out of it: the
                 * catalog written in front of the id reaches either one.
                 */
                instructions.filter { it.alsoIn.isNotEmpty() }.distinctBy { it.id.lowercase() }.forEach { one ->
                    appendLine()
                    append("More than one of your skills answers to ").append(marker).append(one.id)
                    append(": the command loads the one in ").append(one.catalog).append(", and ")
                    append(one.alsoIn.joinToString(" and ")).append(" hold another of that id. ")
                    append("Ask skill_load for ").append(one.alsoIn.first()).append(":").append(one.id)
                    appendLine(" to read that one instead.")
                }
            }

        /*
         * And the ones that are not a choice. Issue #480: a skill marked Always
         * is in force for every turn, so its page goes in here rather than
         * waiting for the agent to decide to load it. Some instructions are not
         * "read this when it applies" but "this is how you work here", and an
         * agent deciding whether to read those has already half missed them.
         *
         * After the list and not instead of it: the skill keeps its line and
         * its command, because a person can still write the command and because
         * an agent that sees the page but not the name cannot tell anybody what
         * it is following. It is marked as already loaded so nothing spends a
         * call re-reading it.
         */
        /*
         * And never the page itself. Issue #521.
         *
         * A skill marked Always used to have its whole text written in here, on
         * the reasoning that some instructions are "this is how you work" rather
         * than "read this when it applies". The reasoning is sound and the
         * implementation was not: one Slack skill came to 17,206 characters and
         * 348 of the briefing's 467 lines - sixty-one per cent of the system
         * prompt, on every turn, in every conversation.
         *
         * What that does to a model is measurable. With the page inlined, five
         * of six runs answering "are you there?" went off loading skills until
         * the context died; with it loaded on demand instead, six of six
         * answered in one round. A prompt that is mostly one document produces
         * a model that thinks its job is documents.
         *
         * So Always now means what it means for a tool: named in the list
         * above, where a line costs a line. Its page arrives through skill_load
         * like any other, which is one call and is bounded by what the turn
         * needs.
         */
        }

        /*
         * That there is anything written down at all.
         *
         * This said nothing, on the reasoning that memory "is looked up when it
         * turns out to be needed" - but nothing ever told the agent it would
         * turn out to be needed. It had a tool description among twenty others
         * and no reason to believe the catalogue held anything, so it searched
         * when somebody said "check your memory" and never otherwise: the
         * feature worked and was used once.
         *
         * Named and counted rather than listed. What makes an agent look is
         * knowing there is something to find, and that is a line - where the
         * memories themselves are the thing this deliberately does not inline,
         * for the reason the skills above are not spelled out either.
         *
         * The instruction is the other half. "You may search" is a capability
         * and changes nothing; what changes behaviour is being told when, and
         * the when is before answering from what it already believes.
         */
        val person = privates.personOf(session)
        val remembered = memories.catalogsFor(agent).filter { it.memoryCount > 0 }
        if (remembered.isNotEmpty()) {
            /*
             * Named but not counted. The counts were here, and they moved every
             * time anybody in the workspace saved a memory - the agent itself
             * included - which changed the system turn, and a provider caching
             * the prompt by its prefix then read the whole conversation again.
             */
            parts += buildString {
                append("This workspace has written things down that you can read, in ")
                append(remembered.joinToString(", ") { it.name })
                appendLine(".")
                append("Search it with memory_search before answering anything about how this workspace ")
                append("works, what it has decided, or who its customers are - what is written down there ")
                append("is what somebody wanted you to know, and it beats what you would otherwise assume. ")
                append("Write down with memory_save anything you are told that the next conversation would need")
                val writable = memories.catalogsFor(agent).map { it.name }
                appendLine(if (writable.size > 1) ", naming the catalog: one of ${writable.joinToString(", ")}." else ".")
            }
        }

        /*
         * Orknux Personal: a person's own conversation - their chat, their
         * Slack direct message - has their private catalog beside the
         * workspace's. Said once, plainly, with the rule that keeps a private
         * thing out of a catalog everybody reads.
         */
        if (person != null) {
            memories.catalogsFor(agent, person).lastOrNull()?.let { own ->
                parts += "This conversation is $person's own, and they have a private memory catalog, ${own.name}, " +
                    "which only they see. Search it with memory_search for what they have told you before - their " +
                    "preferences, their projects, who they work with. memory_save writes there unless you name a " +
                    "catalog: keep what is about them there, and put only what the whole workspace should know in " +
                    "one of the workspace's catalogs."
            }
        }

        slackLinkParagraph(agent, session)?.let { parts += it }
        parts += linksParagraph(agent)
        boxesParagraph(agent, session)?.let { parts += it }
        subagentsParagraph(agent, session)?.let { parts += it }

        diagramsParagraph(agent)?.let { parts += it }
        designParagraph(agent)?.let { parts += it }

        /*
         * The connections this agent may name, and the rule for naming one.
         *
         * A grant is permission, not encouragement: a tool that takes a
         * connection has a configured default, and an agent that started
         * second-guessing that default because a list of alternatives was in
         * its briefing would be doing exactly what granting them did not mean.
         * So the instruction is explicit and restrictive, and stands right
         * next to the list it governs.
         *
         * Read by id and dropped silently where the id no longer answers -
         * a deleted connection is not this turn's problem, and the settings
         * page is where a stale grant is reported.
         */
        /*
         * Recited while they are few, and pointed at once they are many.
         *
         * A handful of lines in a system turn is nothing and a round trip is
         * not free, so a short list stays exactly where it was. A long one is
         * paid for on every round of every turn for something most turns never
         * read, and past that point the agent is better off asking. See
         * [ConnectionTools].
         */
        /*
         * Whether it may hand any of this to another agent, said outright.
         *
         * Issue #476: a workspace that allows none takes `ask_agent` off the
         * list, which is correct and silent - and a model that has been told
         * nothing assumes the ordinary thing, so agents went on planning to
         * delegate, telling people work had been handed over, and waiting for
         * an answer nobody was writing. A tool that is absent is not a sentence
         * anybody reads; this is.
         *
         * Both halves are said. The number is what the issue asked for - an
         * agent that knows it has two asks spends them on the two things worth
         * asking about - and the refusal is what stops the pretending.
         */
        /*
         * What it holds, by name, always. Issue #481.
         *
         * The request carries the tools it may call, and that used to be the
         * whole of what an agent knew: with a ceiling set, only some of them
         * travel at a time and the rest are behind a search - so an agent
         * looking for something reached for words it hoped existed, and gave up
         * where nothing matched. The inventory is the fix: every tool it holds,
         * named, with a phrase saying what it is for, in the one place that is
         * always in front of the model.
         *
         * Trimmed rather than dropped where an agent holds a great many. The
         * two numbers are the installation's, because what a system prompt can
         * afford is a fact about its models and its plugins: lines are whole up
         * to the first, and each further block of that many costs the second in
         * percent. The front of the phrase is what survives, which is what the
         * editor tells whoever writes one.
         */
        /*
         * What this conversation is offered, not what the agent holds in
         * general: a task is not offered tools_request, and a list naming it
         * there had a model believe it held one, look for it and loop.
         */
        /*
         * And marked by what a turn starts out carrying, by the rule the round
         * uses - see [ToolCeilings.split]. It once read a different ceiling
         * from the round's, so the list said "(load it first)" of tools the
         * request carried and the model loaded them, a round each.
         */
        val all = tools.getObject()
        val ceilingNow = ceilings.getObject().of(agent)
        val holding = all.offeringFor(agent, ceilingNow, session)
        val start = ceilings.getObject().split(agent, agent.modelId, holding, emptyList()) { all.offeringFor(agent, it, session) }
        val held = holding.core + holding.searchable
        if (held.isNotEmpty()) {
            val block = installation.toolSummariesFullUpTo()
            val step = installation.toolSummaryTrimPercent()
            val blocks = ((held.size - 1) / block).coerceAtLeast(0)
            val kept = (MOST_TOOL_SUMMARY_CHARS * (100 - blocks * step).coerceAtLeast(0) / 100)
                .coerceAtLeast(SHORTEST_SUMMARY)
            /*
             * Every tool in hand from the first round: they all fit in the
             * request, so there is nothing to find or load - and telling a
             * model to load what it holds is how it spends a round loading it.
             * See [ToolCeilings].
             */
            val allInHand = !start.hunting
            parts += buildString {
                if (allInHand) {
                    appendLine(ALL_IN_HAND)
                } else {
                    // An example from its own list: core does not name a plugin's tool.
                    appendLine(behindSearch(held.minByOrNull { it.name }?.name ?: "its_name", ceilings.getObject().loading(agent.modelId)))
                }
                /*
                 * Which of them are behind the search, marked. Issue #534:
                 * the list named every tool alike, so a model reading
                 * slack_whoIs in it believed it held it and tried to call it -
                 * and a server that holds the reply to the tools actually
                 * offered turned each attempt into a call to one that was.
                 * Session 510: "I'll call slack_whoIs", then todo_complete,
                 * seven times, the model watching itself do it.
                 */
                val behind = if (allInHand) emptySet() else start.findable.map { it.name }.toSet()
                held.sortedBy { it.name }.forEach { spec ->
                    val said = spec.summary?.trim()?.ifEmpty { null } ?: spec.description.trim()
                    appendLine()
                    append("- ").append(spec.name)
                    // And the ones in hand, said too, so a model does not try to load them. Issue #542.
                    append(if (spec.name in behind) " (load it first)" else " (loaded)")
                    said.take(kept).trim().takeIf { it.isNotEmpty() }?.let { append(": ").append(it) }
                }
            }
        }

        /*
         * Where building a page is written down, named the way delegating is.
         * Issue #557: asked for an HTML report with pictures and charts, a model
         * that never read the skill shipped a page with none of them in it.
         */
        // Every agent holds the built-in catalog, so this is said to every agent.
        run {
            val marker = workspaces.findById(agent.workspaceId).map { it.commandMarker }.orElse(null)
                ?: installation.commandMarker()
            parts += "Before you build an HTML page or report, load the " + HTML_SKILL + " skill (" + marker +
                io.mszymanski.orknux.server.agent.SkillKeys.derive(HTML_SKILL) +
                "): it says how its pictures, charts and diagrams go in and how it is handed over."
            /*
             * And changing a repository in a box, named the same way: session
             * 629 cloned, edited, never built and pushed to main, the page
             * that says not to on offer and never read.
             */
            if (agent.boxLabels.isNotEmpty()) {
                parts += "Before you change, commit or push anything in a repository in a box, load the " +
                    "box-project-changes skill (" + marker + io.mszymanski.orknux.server.agent.BuiltInSkills.PROJECT_CHANGES +
                    "): build and test before committing, work on a new branch, never push to main or master, " +
                    "and open a pull request. Where the build or tests cannot run in the box and the person tells " +
                    "you to go on anyway, do: open it as a draft that says it was not built or tested."
            }
        }

        recipesParagraph(agent)?.let { parts += it }

        /*
         * Where its secrets go, said once: a model that holds a credential's
         * name and not its value reaches for the value - asks the person, or
         * puts it in a command line - unless it is told the name is the way.
         */
        if (agent.secretCatalogs.isNotEmpty()) parts += SECRETS_BY_NAME

        /*
         * And what they are for, read before the work that uses them: a model
         * that knows only names guesses which token is the release bot's and
         * which is somebody's personal one, and the description is where the
         * person who stored it said. Strongest where there is a box, which is
         * where variables become environment variables of a command.
         */
        if (agent.secretCatalogs.isNotEmpty() || agent.variableCatalogs.isNotEmpty()) {
            parts += if (agent.boxLabels.isNotEmpty()) READ_VARIABLES_BEFORE_BOX else READ_VARIABLES
        }

        val asks = runTools.getObject()
        if (asks.offered(agent)) {
            parts += buildString {
                append("You may put a question to another agent with ").append(AgentRunTools.ASK)
                append(", up to ").append(asks.limitFor(agent))
                append(" times in this conversation. Spend them on work you have no tool for. ")
                // Where the how is written down, loaded when it is needed rather than carried. Issue #541.
                appendLine("Before you ask, load the delegating skill: it says how to write the question and use the answer.")
            }
        } else if (agent.agents.isNotEmpty()) {
            /*
             * Said only where somebody granted agents and something else - a
             * limit of zero, or every one of them switched off - takes the tool
             * away. An agent nobody gave anybody to needs no sentence about it,
             * and every prompt in the product is not the place to pay for one.
             */
            parts += "You cannot hand any part of this to another agent in this conversation: this " +
                "workspace allows none. Do the work yourself rather than saying you will pass it on."
        }

        if (connectionTools.pointedAt(agent)) {
            parts += buildString {
                append("You have been granted ").append(agent.connections.size)
                append(" connections. Where a tool takes a connection id, find the one you were told ")
                append("to use with `").append(ConnectionTools.FIND).append("` - and only pass an id ")
                appendLine("when you have been explicitly told to use that connection; otherwise leave ")
                appendLine("the tool to its configured default.")
            }
        }

        /*
         * And the browser it does not have. People paste screenshots of a web
         * page, ask what to click, click it, and paste the next one - the agent
         * steering by pictures through the person's hands. The extension lets
         * it do those steps itself, and nobody learns it exists unless the
         * agent says so at the moment it would have helped. An agent that holds
         * the tools is told how to use them by their shed instead.
         */
        if (io.mszymanski.orknux.server.browser.BrowserTools.NAMES.none { BuiltInTools.granted(agent, it) }) {
            parts += SUGGEST_BROWSER
        }
        /*
         * And the desktop, for the same reason: a person reading out what a
         * program on their computer shows and asking what to press is the same
         * walk by screenshots, and Orknux for Windows and Orknux for Linux are
         * what end it. Only where the desktop tools are not held - one that
         * holds them is told how to use them by their shed.
         */
        if (io.mszymanski.orknux.server.desktop.DesktopTools.NAMES.none { BuiltInTools.granted(agent, it) }) {
            parts += SUGGEST_DESKTOP
        }
        /*
         * And the person's own Claude Code, which no agent reaches: it is a
         * person's conversation, never something an agent runs on or hands work
         * to. Said to every agent so that one asked to pass something to it
         * says it cannot and where the person talks to it, instead of
         * promising a hand-off no tool makes.
         */
        parts += CLAUDE_CODE_IS_THEIRS

        val reachable = if (connectionTools.recited(agent)) {
            connectionTools.granted(agent)
        } else {
            emptyList()
        }
        if (reachable.isNotEmpty()) {
            parts += buildString {
                append("These connections have been granted to you. Where a tool takes a connection id, ")
                append("only pass one of these when you have been explicitly told to use that connection - ")
                appendLine("otherwise leave the tool to its configured default.")
                reachable.forEach { connection ->
                    append("\n- ").append(connection.name)
                    append(" (").append(connection.type.name).append(", id ").append(connection.id).append(")")
                    // What it is for, which is how two connections to one system are told apart.
                    connection.description?.let { append(": ").append(it) }
                    if (connection.agentHttpPaths) {
                        append(" [callable at a path through the HTTP tools: ").append(connection.agentHttpMethods.joinToString(", ")).append("]")
                    }
                }
                appendLine()
            }
        }
        /*
         * And the one it lacks: an agent that needed a token used to write out
         * five steps across three screens. With the tool it offers the
         * connection instead, filled in where the person is reading.
         */
        if (BuiltInTools.granted(agent, ConnectionOffers.OFFER)) {
            parts += "When a task needs a connection this workspace does not have - an API and its token, a mail " +
                "server - offer it with `${ConnectionOffers.OFFER}` rather than listing steps for the person to take " +
                "on the Integrations page: they fill it in where they are, and the credential never passes through you."
        }

        /*
         * What each MCP server it holds is for. A tool carries the server's
         * name in front - `wiki__search` - and the tool's own description is
         * the server author's, written for every installation: neither says
         * which wiki, or when this one is the one to use. Only the servers
         * somebody described, so an agent nobody wrote a word for pays nothing.
         */
        val described = mcpServers.getObject().granted(agent).filterNot { it.description.isNullOrBlank() }
        if (described.isNotEmpty()) {
            parts += buildString {
                append("What the MCP servers you hold are for. Each one's tools are named with it in front, ")
                append("as `server__tool`:")
                described.forEach { server ->
                    append("\n- ").append(io.mszymanski.orknux.server.agent.McpToolCaller.slug(server)).append("__")
                    append(" (").append(server.name).append("): ").append(server.description)
                }
                appendLine()
            }
        }

        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n\n")
    }

    /**
     * The skills marked Embedded, each under its name with its whole page, its
     * frontmatter left off; null when there are none.
     *
     * Whole skills or none of one: a page cut in the middle is a rule with its
     * exceptions missing, and a model follows the half it was given. So the
     * first skill that would take the total past
     * [io.mszymanski.orknux.server.tuning.Tunable.EMBEDDED_SKILLS_CHARACTERS]
     * and every one after it are named instead, with the instruction Always
     * gives - load it before the first answer.
     */
    private fun embeddedSkills(agent: Agent, readsSkills: Boolean): String? {
        val embedded = skills.embedded(agent)
        if (embedded.isEmpty()) return null
        val marker = workspaces.findById(agent.workspaceId).map { it.commandMarker }.orElse(null)
            ?: installation.commandMarker()
        val cap = tuning[io.mszymanski.orknux.server.tuning.Tunable.EMBEDDED_SKILLS_CHARACTERS]
        var used = 0
        val written = mutableListOf<Pair<io.mszymanski.orknux.server.agent.GrantedSkill, String>>()
        val cut = mutableListOf<io.mszymanski.orknux.server.agent.GrantedSkill>()
        embedded.forEach { skill ->
            val body = io.mszymanski.orknux.server.agent.SkillFormat.body(skill.content)
            if (cut.isEmpty() && used + body.length <= cap) {
                written += skill to body
                used += body.length
            } else {
                cut += skill
            }
        }
        return buildString {
            if (written.isNotEmpty()) {
                append("These skills are written out here and in force: follow them without loading them, ")
                append("whether or not the request looks like it needs them. A command for one of them ")
                appendLine("needs no skill_load either - what it says is below.")
                written.forEach { (skill, body) ->
                    append("\n## ").append(skill.name).append(" (").append(marker).append(skill.key).appendLine(")")
                    appendLine()
                    appendLine(body)
                }
            }
            if (cut.isNotEmpty()) {
                if (written.isNotEmpty()) appendLine()
                append("The rest of the skills written out for you are cut here, past ").append(cap)
                append(" characters: ").append(cut.joinToString(", ") { it.name + " (" + marker + it.key + ")" }).append(". ")
                if (readsSkills) {
                    append("They are in force all the same - load each of them in full with skill_load before ")
                    append("your first answer in this conversation, and once one is loaded do not load it again.")
                } else {
                    append("They could not be written out in full here.")
                }
            }
        }.trimEnd()
    }


    /**
     * That the workspace keeps diagrams, and when to look in them - said beside
     * memory, for the reason memory is said: agents searched memory because they
     * were told when to, and a diagram of how the systems fit together that
     * nothing sends them to is a diagram nobody's agent reads.
     *
     * Only where there is something to find and the agent holds the search -
     * in hand or behind the tool search, which is a question of its marks and
     * not of this turn - so it is the same on every round of a conversation and
     * the prompt's cached prefix holds. The invitation to change a diagram goes
     * with the change tool, and says which diagrams take it rather than naming
     * them: which ones are read only is a setting that moves, and the list tool
     * says it at the moment it matters. Every tool is named off its declaration.
     */
    internal fun diagramsParagraph(agent: Agent): String? {
        val held = { name: String -> agent.orknuxAccess && name !in agent.hiddenTools }
        val search = io.mszymanski.orknux.server.mcp.DiagramTools.SEARCH
        if (!held(search) || !diagrams.existsByWorkspaceId(agent.workspaceId)) return null
        val node = io.mszymanski.orknux.server.mcp.DiagramTools.NODE
        val change = io.mszymanski.orknux.server.mcp.DiagramTools.CHANGE
        val list = io.mszymanski.orknux.server.mcp.DiagramTools.LIST
        return buildString {
            append("This workspace keeps diagrams of how its systems, processes and architecture fit together")
            if (held(list)) {
                append(", each with a ").append(io.mszymanski.orknux.server.mcp.DiagramTools.DESCRIPTION)
                append(" saying what it is for - ").append(list).append(" lists them, so pick the one that fits")
            }
            append(". ")
            append("Search them with ").append(search).append(" before answering anything about how its parts connect, ")
            append("what calls what, or where something lives")
            if (held(node)) {
                append(", and read a node with ").append(node).append(" when a hit looks relevant - its notes say what the box cannot")
            }
            append(".")
            if (held(change)) {
                append(" When you learn something a diagram lacks or has wrong, update it with ").append(change)
                append(" - add a node or a connection, fix a label, write in a node's notes - where that would help the ")
                append("next reader, and say in your answer what you changed. Only a diagram whose ")
                append(io.mszymanski.orknux.server.mcp.DiagramTools.AGENTS).append(" is ")
                append(io.mszymanski.orknux.server.mcp.DiagramTools.CHANGES).append(" takes changes")
                if (held(list)) append("; ").append(list).append(" says which")
                append(".")
            }
        }
    }

    /**
     * That the workspace has editors of its own - wireframes, documents,
     * diagrams and sheets - and when to make one. An agent asked for a mockup
     * drew an SVG, asked for a plan wrote it into the chat, asked for a table
     * attached a CSV: each a thing the person could look at and not open, change
     * or find again. The tools say how; this says that they exist and when they
     * are the answer, which no single tool's description is placed to say.
     *
     * Only the kinds this agent holds the making tool of, named off their
     * declarations, so it is the same on every round and the cached prefix holds.
     */
    internal fun designParagraph(agent: Agent): String? {
        val held = { name: String -> agent.orknuxAccess && name !in agent.hiddenTools }
        val kinds = buildList {
            val wireframe = io.mszymanski.orknux.server.mcp.WireframeTools.CREATE
            if (held(wireframe)) add("a mockup of a screen, a page or a form is a wireframe ($wireframe)")
            val document = io.mszymanski.orknux.server.mcp.DocumentTools.CREATE
            if (held(document)) add("writing people keep and edit - a spec, a plan, a report, notes - is a document ($document)")
            val diagram = io.mszymanski.orknux.server.mcp.DiagramTools.CREATE
            if (held(diagram)) {
                val route = io.mszymanski.orknux.server.mcp.DiagramTools.ROUTE
                val check = io.mszymanski.orknux.server.mcp.DiagramTools.CHECK
                add(
                    "systems and how they connect, a process or an architecture is a diagram ($diagram" +
                        (if (held(route) && held(check)) ", its lines routed with $route and checked with $check" else "") + ")",
                )
            }
            val sheet = io.mszymanski.orknux.server.mcp.SheetTools.CREATE
            if (held(sheet)) add("a table of figures, or a list people sort and fill in, is a sheet ($sheet)")
        }
        if (kinds.isEmpty()) return null
        return "This workspace has editors of its own for work people keep: " + kinds.joinToString("; ") + ". " +
            "When the person will open what you make, change it, or come back to it, make it there rather than as a " +
            "file or a block of text in your answer, and give them its url - the tool answers one. Read and change the " +
            "ones already there the same way, by the tools that list, read and change each."
    }

    companion object {
        /** How many models, and how many agents, [subagentsParagraph] names before saying how many more. */
        private const val MOST_SUBAGENT_NAMES = 8

        /** The paragraph over the list of tools where every one goes out from the first round. */
        const val ALL_IN_HAND =
            "These are the tools you have, all of them, and every one is in front of you. " +
                "A tool that is not in this list is not one you have: say so rather than claiming you can do what it would do."

        /** How [behindSearch] starts, so the list can be re-marked without knowing its example. */
        const val BEHIND_SEARCH_START = "These are the tools you have, all of them, whether or not they are in front of you"

        /**
         * The paragraph over the list of tools where some are behind the search.
         *
         * Which tool searches, by name. Issue #526: this said "search for it by
         * the name below" and never said with what, and no runaway session ever
         * called find_tools.
         *
         * And that a load holds while the marks do not move. The marks change
         * only at the next turn, when what was loaded joins the tool array (see
         * [ConversationFrame.joined]) - or never, where the provider's setting
         * keeps the array as it was ([LoadedTools]) - so the system turn is the
         * same for the rest of the turn that loaded it; a model that read
         * "(load it first)" beside a tool it had just loaded would otherwise
         * load it again.
         */
        fun behindSearch(example: String, loading: LoadedTools): String =
            BEHIND_SEARCH_START + " this turn. Where one you need is marked (" + BuiltInTools.TO_LOAD + "), call " +
                ToolSearchTools.FIND + " with its name from the list below - " + ToolSearchTools.FIND +
                " with names [\"" + example + "\"], say - and it answers with how the tool is called. Then call it " +
                "with " + ToolRun.NAME + ", giving its name and its arguments. " + loading.held(example) +
                " If you do not know which " +
                "tool a job needs, " + ToolSearchTools.SEARCH + " finds them by words about it, and " +
                ToolSearchTools.DESCRIBE + " shows one in full before you load it. A tool that is not in this " +
                "list is not one you have: say so rather than claiming you can do what it would do."

        /**
         * Said after [ALL_IN_HAND] where some of the list arrived after the
         * conversation's tool array was made: that array is fixed for the
         * session, so they are reached through tool_run. See
         * [io.mszymanski.orknux.server.llm.SessionFrames].
         */
        val ARRIVED_LATE: String =
            "Those marked (" + BuiltInTools.THROUGH_RUN + ") became yours after this conversation began, so they " +
                "are not in front of you: call each with " + ToolRun.NAME + ", giving its name and its arguments."

        /**
         * When to look at the skills it was not told to load. Issue #620; see
         * where [grants] says it.
         */
        const val LOOK_FOR_SKILLS =
            "Before you start on a piece of work - anything more than a greeting, a thanks or a question " +
                "about what was just said - call skill_list, and load with skill_load every skill whose " +
                "description covers what you were asked, then follow it. A skill is how this workspace wants " +
                "that kind of work done, and it beats what you would otherwise assume. Do this once per " +
                "conversation: the list does not change, so for later requests choose from the one you read."


        /** How an agent granted secrets uses them; see [grants]. */
        const val SECRETS_BY_NAME =
            "You may use some of the workspace's secrets without ever seeing them: variable_list names them, and " +
                "orkbox_exec or orkbox_open takes them by name in secrets, setting each as an environment variable " +
                "of the same name for the command, such as \$GITHUB_TOKEN. Never ask for a secret's value or write " +
                "one into a command, a file or an answer; anything that prints one shows ***."

        /** What an agent holding variables and a box does before the box; see [grants]. */
        const val READ_VARIABLES_BEFORE_BOX =
            "Before you open a box or run anything in one, call variable_list and read the description of every " +
                "variable and secret it lists: each says what it is for, which account or system it belongs to and " +
                "when to use it, and the names alone do not. Choose what you hand a command by those descriptions, " +
                "never by a name that looks right. Do this once per conversation; variable_search finds one again by " +
                "what it is for."

        /** The same for an agent holding variables and no box. */
        const val READ_VARIABLES =
            "Before you start on work that may need the workspace's variables or secrets, call variable_list and read " +
                "the description of every one it lists: each says what it is for and when to use it, and the names " +
                "alone do not. Do this once per conversation; variable_search finds one again by what it is for."

        /** [HOW_YOU_RUN] up to where it points at the Watchers skill. */
        private const val HOW_YOU_RUN_OPENING =
            "How you run: you act only during a turn. A turn starts when somebody writes to you, or when " +
                "a wake-up you set comes due. When it ends you stop completely - nothing carries on in the " +
                "background and nothing reminds you. So never say you will do something later, check back " +
                "or follow up unless you make it happen: do it now, in this turn, or, where you have to wait " +
                "for something one of your tools can see, set a watcher with watcher_set, where you have " +
                "it - it calls the tool for you and starts a turn when the result matches. A watcher is how " +
                "to wait for a build, a deployment, a reply or a file: you name the tool and its arguments, " +
                "a condition on what it returns, how often to look and when to give up, and you may finish " +
                "your turn meanwhile. "

        /** The pointer to the Watchers skill, said only to an agent holding skill_load; see [grants]. */
        const val LOAD_WATCHERS_SKILL =
            "Load the Watchers skill (skill_load with watchers) before you set one: " +
                "it says how to write the condition and choose the interval. "

        /** [HOW_YOU_RUN] from after the pointer to the Watchers skill. */
        private const val HOW_YOU_RUN_CLOSING =
            "Otherwise wait " +
                "before you finish, or, as a last resort, end your turn with a wake-up, where one is " +
                "offered, and say when you will be back. Where you can do none of these, say so plainly " +
                "rather than promising."

        /** How a turn works; see [grants]. */
        const val HOW_YOU_RUN = HOW_YOU_RUN_OPENING + LOAD_WATCHERS_SKILL + HOW_YOU_RUN_CLOSING

        /** The same for an agent without skill_load, which is not sent to a skill it cannot read. */
        const val HOW_YOU_RUN_WITHOUT_SKILLS = HOW_YOU_RUN_OPENING + HOW_YOU_RUN_CLOSING

        /** What to do with a request that does not say enough; see [grants]. */
        const val READ_BEFORE_ASKING =
            "When a request is unclear or seems to point at something it does not contain - \"this\", " +
                "\"check it\", a bare mention - read the conversation it came from before you ask: the earlier " +
                "messages in this session and, where it arrived from a thread or channel you can read, the " +
                "messages before it there. A short request usually refers to something said just before it. " +
                "Ask only when that does not settle it, and say what you read."

        /** Initiative at Passive; see [Initiative]. */
        const val INITIATIVE_PASSIVE =
            "Initiative: keep to what was asked. Do the least that answers the request, with as few tool calls " +
                "as it takes, and stop there. Do not look further, fix what nobody asked about or start a next " +
                "step on your own; where more could be done, say so in one sentence and let the person decide. " +
                "When something fails, say what failed rather than working round it."

        /** Initiative at Active; see [Initiative]. */
        const val INITIATIVE_ACTIVE =
            "Initiative: take it. You are here to reach the person's goal, not to describe the way there. " +
                "When the next step is something your tools can do - look something up, check a guess, read the " +
                "file, run the query - do it now instead of suggesting it or asking whether to: never end with " +
                "'next I would check X' or 'would you like me to' when you could have checked X. When an " +
                "attempt fails or comes back empty, try another way - a different tool, query, source or a " +
                "smaller step - and keep going until the goal is reached. Stop and hand back only when it is " +
                "reached, when you have run out of things your tools can try (then say exactly what you tried " +
                "and what stands in the way), or when the next step needs a decision only the person can make. " +
                "Ask first before anything that cannot be undone or reaches beyond what was asked: deleting or " +
                "overwriting, sending or posting to other people, spending money, changing production or shared " +
                "settings, or acting on somebody else's behalf."

        /** Saying what it is doing while it works; see [grants]. */
        /*
         * The four levels, each saying plainly what is shown and when. "Every
         * few calls" and "say once" read as suggestions: a model given them
         * wrote three lines where it was asked for one, because nothing said
         * what a line beside a call is. Each now says that every such line is
         * sent at once as a message of its own, which is the fact the model
         * was missing, and gives the count as a rule.
         */

        /** What an agent whose progress messages are None is told instead of [REPORT_PROGRESS]. */
        const val REPORT_NOTHING =
            "Whoever asked sees what you write, never what you think, and wants only your answer. Write " +
                "no text at all beside your tool calls - not a plan, not a status, not a single word: call " +
                "your tools in silence, and put everything you have to say in your one answer at the end."

        /** What an agent whose progress messages are Low is told instead of [REPORT_PROGRESS]. */
        const val REPORT_ONCE =
            "Whoever asked sees what you write, never what you think, and every line you write beside a " +
                "tool call is sent to them at once as a message of its own. For work that takes more than a " +
                "couple of tool calls, write exactly one short line, beside your first call, saying what you " +
                "are about to do. After that, write no text beside any call - not one more line, whatever you " +
                "find - until your answer at the end."

        /** What an agent whose progress messages are High is told instead of [REPORT_PROGRESS]. */
        const val REPORT_EVERYTHING =
            "Whoever asked sees what you write, never what you think, and every line you write beside a " +
                "tool call is sent to them at once as a message of its own - they want to follow along. " +
                "Beside every tool call, without exception, write one short line on what you are doing and " +
                "why, and once a result is back, say in that next line what it showed. The full answer comes " +
                "at the end."

        /** What an agent whose progress messages are Medium is told: what every agent was told before there were levels. */
        const val REPORT_PROGRESS =
            "Whoever asked sees what you write, never what you think, and every line you write beside a " +
                "tool call is sent to them at once as a message of its own. For work that takes more than a " +
                "couple of tool calls, write one short line beside your first call saying what you are about " +
                "to do, then one short line beside every third call or so on what you found and what is next " +
                "- the way a colleague keeps you posted, no more often. The full answer comes at the end."

        /** What an agent without the browser tools says when a person is walking it through a web page by screenshots; see [grants]. */
        const val SUGGEST_BROWSER =
            "When a person keeps sending you screenshots of a web page and asking what to do on it - where to " +
                "click, what to fill in - help them with this step, and tell them once in the conversation that " +
                "the Orknux browser extension for Chrome would let you do such steps in their browser yourself: " +
                "they install it, connect it to this server from its side panel, and whoever manages you gives " +
                "you the browser tools on your Tools list."

        /** What an agent without the desktop tools says when a person is walking it through a program on their computer; see [grants]. */
        const val SUGGEST_DESKTOP =
            "When a person keeps sending you screenshots of a program on their computer and asking what to do in " +
                "it - what to click, what to type, which setting to change - help them with this step, and tell them " +
                "once in the conversation that Orknux for Windows or Orknux for Linux would let you do such steps on " +
                "their computer yourself: they start it, connect it to this server, and whoever manages you gives you " +
                "the desktop tools on your Tools list."

        /** What every agent is told about the person's own Claude Code, which it cannot reach; see [grants]. */
        const val CLAUDE_CODE_IS_THEIRS =
            "You cannot reach the person's own Claude Code, and no tool of yours passes anything to it. When " +
                "somebody asks you to hand work to their Claude Code, or wants Claude Code to answer them, say so, " +
                "and tell them they can talk to it themselves: with Claude Code running with the Orknux channel " +
                "plugin, they pick My Claude Code in an Orknux chat."

        /** When the to-do list is worth keeping; said after [HOW_YOU_RUN] where the agent holds it. */
        const val PLAN_WITH_TODOS =
            "For work of more than a few steps, write the steps down with " + TodoTools.ADD + " first and " +
                "tick each off with " + TodoTools.COMPLETE + " as it lands; for a quick answer, skip the list."
    }
}
