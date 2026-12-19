package io.mszymanski.orknux.server.chat

import kotlin.math.ln
import kotlin.math.roundToInt
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * An agent that looks for the tool it needs instead of carrying all of them.
 *
 * ### What it is for
 *
 * Everything an agent held was declared on every call, and an agent granted
 * more tools than the provider accepts could not answer at all: OpenAI and
 * Azure refuse the whole request - "Invalid 'tools': array too long. Expected an
 * array with maximum length 128" - and what reached the person who asked was
 * that sentence, in a Slack thread. Nothing counted them until the provider
 * did. Raising the cap is not available, because the number is the provider's.
 * Not sending all of them is.
 *
 * So above the ceiling an agent is handed the tools it uses constantly, and
 * `find_tools`. It searches what the agent was granted and answers with what
 * matches. Loading a tool used to put it in the array for the next round; the
 * array does not move inside a turn (see
 * [io.mszymanski.orknux.server.llm.SessionFrames]), because a provider caching
 * the prompt by its prefix read all of it again for one tool added. So
 * `tool_load` answers with how each tool is called, the model calls it through
 * [ToolRun] for the rest of that turn, and from the next the tool is in the
 * array under its own name - see [ConversationFrame.joined].
 *
 * ### What it is not
 *
 * Not a grant, and not a way past one. What can be found is exactly what the
 * agent was granted; search decides what is *declared*, never what is allowed.
 * An agent granted nothing finds nothing.
 *
 * And not on until it is needed. Below the provider's ceiling every tool is
 * declared exactly as it always was: the cost of finding is a round, and
 * spending one to discover a tool that would have fitted in the request is a
 * round spent on nothing. Which means an installation whose agents hold twelve
 * tools never meets any of this.
 *
 * ### Why what is found stays found
 *
 * A tool searched for in one turn stays loaded for the rest of the session
 * rather than searched for again. An agent that looks something up, is asked a
 * follow-up and has to rediscover the same tool spends a round per turn on a
 * question it has already answered - and the second search is not guaranteed to
 * return what the first did, so the agent's own account of what it can do would
 * change under it between turns.
 */
@Service
class ToolSearchTools(
    private val mapper: ObjectMapper,
    /** For how many findable tools are named outright; Admin -> Settings decides. Issue #442. */
    private val settings: io.mszymanski.orknux.server.attachment.InstallationSettings,
    /** The numbers this reads from Admin -> Settings. Issue #453. */
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /**
     * A shed over [searchable], writing what it finds into [found].
     *
     * [found] is the round loop's own set: this adds names to it, and the loop
     * reads it when it builds the next request. Handed in rather than kept here
     * because what is found belongs to one answer in progress, and this is a
     * service every answer shares.
     *
     * @param searchable everything the agent was granted and is not carrying.
     * @param found the names discovered so far, added to in place.
     * @param room how many more tools the next request has space for. A search
     *   that would overflow the array answers with the best of what it matched
     *   and says so, rather than being refused by the provider.
     * @param forget what to give up where there is not enough room; see the
     *   field. Defaulting to giving up nothing keeps the #368 behaviour for a
     *   caller that has no budget to manage - it refuses instead.
     *
     * Both are named rather than trailing on purpose. `room` was the trailing
     * lambda and `forget` landing after it rebound every existing call silently,
     * which the compiler caught here and would not have in a language with
     * looser types.
     */
    fun shed(
        searchable: List<ToolSpec>,
        found: MutableSet<String>,
        room: () -> Int,
        /** The tools the agent already carries, so loading one is answered "already loaded". Issue #542. */
        carried: Set<String> = emptySet(),
        /**
         * The id of the agent's skill a name is, or null: asked only of a name
         * that is no tool, so a skill's id handed to tool_load is said to be a
         * skill rather than a tool that does not exist. Session 896. Before
         * [forget], which callers pass as the trailing lambda.
         */
        skill: (String) -> String? = { null },
        /** How a loaded tool is called from then on, and so what is said of it; the provider's. See [LoadedTools]. */
        loading: LoadedTools = LoadedTools.JOIN,
        /**
         * Whether a name that is no tool here was granted in this conversation
         * all the same, so it is said to be usable from the next turn rather
         * than not to exist. Session 910 was told "you have no tool called" of
         * three tools a person had just granted.
         */
        granted: (String) -> Boolean = { false },
        /** What the round would lend but cannot here, with why; found and described, never loaded. See [ToolShed.withheld]. */
        withheld: () -> Map<String, Pair<ToolSpec, String>> = { emptyMap() },
        forget: (Int) -> List<String> = { emptyList() },
    ): ToolShed = Shed(searchable, found, room, forget, carried, skill, loading, granted, withheld)

    private inner class Shed(
        private val searchable: List<ToolSpec>,
        private val found: MutableSet<String>,
        private val room: () -> Int,
        /**
         * Gives up that many of the tools already found, oldest first, and
         * answers with what was given up.
         *
         * Issue #372. An agent that has filled its budget and needs something
         * else should lose what it looked up longest ago rather than be told it
         * is full: "you cannot have any more" is a dead end for a model, where
         * forgetting is what a person does without noticing. What it is using
         * now was found most recently and is the last thing to go.
         */
        private val forget: (Int) -> List<String>,
        private val carried: Set<String> = emptySet(),
        private val skill: (String) -> String? = { null },
        private val loading: LoadedTools = LoadedTools.JOIN,
        private val granted: (String) -> Boolean = { false },
        private val switchedOff: () -> Map<String, Pair<ToolSpec, String>> = { emptyMap() },
    ) : ToolShed {

        /** Why [name] is not to be had here, where it is one the round would lend but cannot. */
        private fun withheldSaid(name: String): String? = switchedOff().entries
            .firstOrNull { it.key.equals(name, ignoreCase = true) }
            ?.let { (named, held) -> "$named is ${held.second}. It cannot be loaded or called until then: tell the person." }

        /**
         * The names of everything findable, where there are few enough to say.
         *
         * A model told it holds seventeen tools "too many to be listed" was
         * being told something untrue, and paid for it: it had to guess words
         * for a search when the names would have fitted in the sentence. Names
         * are short and a model reads a list of them at a glance, so up to as
         * many as Admin -> Settings allows go into the tool's own description -
         * the model then asks for one by name and the search is a lookup. Above
         * that the list really would be the cost the whole mechanism exists to
         * avoid, and the description says how many there are, as before. The
         * number is the installation's to set, not this file's: zero turns the
         * listing off. Issue #442.
         */
        private fun listed(): String =
            if (searchable.size <= settings.toolsNamedInSearch()) searchable.map { it.name }.sorted().joinToString(", ") else ""

        override fun specs(): List<ToolSpec> = listOf(
            ToolSpec(
                name = SEARCH,
                readOnly = true,
                description = "Finds which tools you could load for a job, by words about it, and says what " +
                    "each does. It loads nothing: call " + FIND + " with the names you want. You can load " +
                    "${searchable.size} tools" + (listed().takeIf { it.isNotEmpty() }?.let { ": $it." } ?: ".") +
                    " If what you need is not among them, you cannot do it - say so rather than claiming you can.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = QUERIES,
                        description = "What the job needs, as a list: [\"send a message in Slack\", \"jira issue\"].",
                        required = true,
                    ),
                ),
            ),
            ToolSpec(
                name = FIND,
                readOnly = true,
                description = "Loads tools by their exact names: it answers with how each is called. " +
                    loading.described + " A name you cannot load is said to be one, " +
                    "with the nearest real names - it is never swapped for another tool. Load everything the " +
                    "job needs in one call.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = NAMES,
                        description = "The tools' exact names, as a list: [\"slack_post\", \"slack_whoIs\"]. " +
                            "Call " + SEARCH + " first if you do not know them.",
                        required = true,
                    ),
                ),
            ),
            ToolSpec(
                name = DESCRIBE,
                readOnly = true,
                description = "Shows tools in full before you load them: the whole description and every " +
                    "parameter, with what it takes and whether it is required. It loads nothing. Use it when " +
                    "you are not sure how a tool is called, rather than guessing its arguments.",
                parameters = listOf(
                    ToolParameterSpec(
                        name = NAMES,
                        description = "The tools' exact names, as a list: [\"pdf_fromHtmlZip\"].",
                        required = true,
                    ),
                ),
            ),
        )

        /*
         * And the name it had, for a conversation that remembers it. Issue
         * #535: a session older than the rename carries find_tools in its
         * recorded history, and a model reading that asks for find_tools
         * again - it is answered, not refused, though only tool_load is offered.
         */
        override fun handles(name: String): Boolean =
            name == SEARCH || name == FIND || name == DESCRIBE || name == FORMERLY

        /*
         * Two tools and the name the pair used to be. Issue #538.
         *
         * One tool searched by words and loaded whatever ranked highest, and
         * that is two jobs with two different failures. Asked for an exact name
         * the agent did not hold - github_openPull, in session 514 - it ranked
         * everything else and loaded validate_format, and the model concluded
         * the tool was broken and then that it could use GitHub after all. So
         * finding says what there is and loads nothing, loading takes names and
         * says plainly when one does not exist, and the old name keeps doing
         * what it did for a conversation that remembers it.
         */
        override fun run(call: ToolCall): String = when (call.name) {
            SEARCH -> find(call)
            FIND -> load(call)
            DESCRIBE -> described(call)
            else -> searchAndLoad(call)
        }

        /**
         * Tools in full, loading none of them. Issue #564.
         *
         * tool_find shows the first two hundred characters of a description and
         * no parameters, so a model about to use a tool it had found could only
         * load it to learn how it is called - or guess, which is what it did:
         * pdf_fromHtmlZip's arguments guessed, and a detour through save_artifact
         * planned to make a key it already held.
         */
        private fun described(call: ToolCall): String {
            val asked = argument(call, NAMES).take(tuning[Tunable.TOOL_SEARCHES_AT_ONCE])
            if (asked.isEmpty()) return "Say which tools to describe: $NAMES is a list of their exact names."
            val byName = searchable.associateBy { it.name.lowercase() }
            val inHand = (carried + found).map { it.lowercase() }.toSet()
            return asked.joinToString("\n\n") { name ->
                val spec = byName[name.lowercase()]
                when {
                    spec != null -> buildString {
                        append(spec.name)
                        append(if (spec.name.lowercase() in inHand) " (loaded)" else " (not loaded yet)")
                        append("\n").append(spec.description.trim())
                        if (spec.parameters.isEmpty()) {
                            append("\nParameters: none.")
                        } else {
                            append("\nParameters:")
                            spec.parameters.forEach { param ->
                                append("\n- ").append(param.name)
                                append(if (param.required) " (required)" else " (optional)")
                                param.description.trim().takeIf { it.isNotEmpty() }?.let { append(": ").append(it) }
                            }
                        }
                        // Not in the request's array, which does not move inside a turn; see [ToolRun].
                        append("\nCall it with ").append(ToolRun.NAME).append(", giving its name and its arguments.")
                        // And on llama.cpp with nothing joining, that this is the only way. See [LoadedTools.RUN_ONLY].
                        loading.listing(spec.name)?.let { append("\n").append(it) }
                    }
                    name.lowercase() in inHand -> "$name is already loaded: its description and parameters are " +
                        "in your list of tools, so call it directly."
                    else -> withheldSaid(name)?.let { said ->
                        switchedOff().entries.first { it.key.equals(name, ignoreCase = true) }.value.first.description.trim() + "\n" + said
                    } ?: skillSaid(name) ?: grantedSaid(name) ?: "You have no tool called $name."
                }
            }
        }

        /** What there is for the job, by words: names and what each does. Loads nothing. */
        private fun find(call: ToolCall): String {
            val searches = argument(call).take(tuning[Tunable.TOOL_SEARCHES_AT_ONCE])
            if (searches.isEmpty()) {
                return "Say what you are looking for: $QUERIES is a list of words about the job."
            }
            val byQuery = searches.associateWith { scored(it) }
            // How well each matched, the best of the searches it came up in.
            val how = byQuery.values.flatten().groupBy({ it.first.name }, { it.second }).mapValues { (_, all) -> all.max() }
            val matches = interleaved(searches.map { query -> byQuery.getValue(query).map { it.first } })
            // What the round would lend but cannot here, matched by the same words and said with why.
            val off = switchedOff().values.filter { (spec, _) -> searches.any { scoredAmong(it, listOf(spec)).isNotEmpty() } }
                .joinToString("") { (spec, why) -> "\n\n${spec.name} - ${spec.description.take(DESCRIPTION)}\nNot available: ${spec.name} is $why." }
            if (matches.isEmpty() && off.isNotEmpty()) {
                return "Nothing you can load matches \"${searches.joinToString(", ")}\", but this does:" + off +
                    "\n\nTell the person what is switched off and who turns it on, rather than saying it cannot be done."
            }
            if (matches.isEmpty()) {
                return "Nothing among the ${searchable.size} tools you can load matches " +
                    "\"${searches.joinToString(", ")}\". " +
                    (listed().takeIf { it.isNotEmpty() }?.let { "They are: $it." }
                        ?: "Try the name of the system rather than the action, or fewer words.")
            }
            return buildString {
                append("These match, each with how well it matches what you asked - 100% is every word, as well as any tool does. ")
                append("None is loaded yet: call ").append(FIND)
                appendLine(" with the names you want. Low matches may not be what you meant; search again with other words.")
                matches.take(tuning[Tunable.TOOLS_LOADED_AT_ONCE]).forEach { spec ->
                    append("\n").append(spec.name)
                    how[spec.name]?.let { append(" (").append((it * 100).roundToInt().coerceIn(1, 100)).append("%)") }
                    if (spec.name in found) append(" (already loaded)")
                    append(" - ").append(spec.description.take(DESCRIPTION))
                }
                if (matches.size > tuning[Tunable.TOOLS_LOADED_AT_ONCE]) {
                    append("\n\n").append(matches.size - tuning[Tunable.TOOLS_LOADED_AT_ONCE]).append(" more matched; narrower words find them.")
                }
                // Said before the load as well as after it: the belief is formed where the tool is first met.
                loading.listing(matches.first().name)?.let { append("\n\n").append(it) }
                append(off)
            }
        }

        /**
         * The tools named, loaded. A name that is not a tool the agent can load
         * is said to be one, with the nearest real names - never swapped for
         * whatever ranked highest.
         */
        private fun load(call: ToolCall): String {
            val asked = argument(call, NAMES).take(tuning[Tunable.TOOL_SEARCHES_AT_ONCE])
            if (asked.isEmpty()) {
                return "Say which tools to load: $NAMES is a list of their exact names. " +
                    "Call $SEARCH first if you do not know them."
            }
            val byName = searchable.associateBy { it.name.lowercase() }
            /*
             * Already in hand: carried from the start, or loaded earlier. Issue
             * #542: save_artifact is carried, so it is not among the tools to
             * load, and asking for it was answered "you have no tool called
             * save_artifact" - which is false, and sent the model looking for a
             * way round a tool it had all along.
             */
            /*
             * Carried is in the array, and is called directly - a tool loaded
             * in an earlier turn is carried, having joined the array at the
             * start of this one. Loaded in this turn is not, and is answered
             * again with how it is called: the array does not move inside a
             * turn, so it is reached through tool_run until the next.
             */
            val inHand = carried.map { it.lowercase() }.toSet()
            val already = asked.filter { it.lowercase() in inHand }
            val present = asked.filter { it.lowercase() !in inHand }.mapNotNull { byName[it.lowercase()] }
                .distinctBy { it.name }
            val unmatched = asked.filter { it.lowercase() !in inHand && it.lowercase() !in byName }
            // A skill's id is not a tool that does not exist, and is said apart from one.
            val saidOf = unmatched.associateWith { withheldSaid(it) ?: skillSaid(it) ?: grantedSaid(it) }
            val skills = saidOf.values.filterNotNull().joinToString("\n")
            val missing = unmatched.filter { saidOf[it] == null }
            val none = buildString {
                missing.forEach { name ->
                    val near = matching(name).take(NEAREST).map { it.name }
                    append("You have no tool called ").append(name).append(".")
                    if (near.isNotEmpty()) append(" Nearest: ").append(near.joinToString(", ")).append(".")
                    append("\n")
                }
            }.trim()
            val held = if (already.isEmpty()) {
                ""
            } else {
                "Already loaded, so call " + (if (already.size == 1) "it" else "them") + " directly: " +
                    already.joinToString(", ") + "."
            }
            if (present.isEmpty()) {
                return listOf(held, skills, none.takeIf { it.isNotEmpty() }?.let {
                    it + "\n\nNothing " + (if (held.isEmpty() && skills.isEmpty()) "" else "else ") + "was loaded. Do not say you can do what these would have done."
                }.orEmpty()).filter { it.isNotEmpty() }.joinToString("\n\n")
            }
            val loaded = loadInto(present, present.map { it.name }, present.associate { it.name to listOf(it) })
            return listOf(loaded, held, skills, none).filter { it.isNotEmpty() }.joinToString("\n\n")
        }

        /**
         * What a skill's name is told where a tool's was expected. Session 896:
         * a Qwen agent handed tool_load the id of a skill, ending-a-slack-turn,
         * was answered "You have no tool called ending-a-slack-turn" with three
         * tools that looked alike, and concluded the skill was not there. It
         * was; it is read with another tool, which is named off its declaration.
         */
        private fun skillSaid(name: String): String? = skill(name)?.let { id ->
            "$name is a skill, not a tool: read it with " + io.mszymanski.orknux.server.agent.SkillTool.LOAD.name +
                ", passing " + id + "."
        }

        /** What a name granted in this conversation and not reachable in this turn is told; see [granted]. */
        private fun grantedSaid(name: String): String? = if (granted(name)) {
            "$name was granted to you in this conversation, and is usable from your next turn - not in this one."
        } else {
            null
        }

        private fun searchAndLoad(call: ToolCall): String {
            val searches = argument(call).take(tuning[Tunable.TOOL_SEARCHES_AT_ONCE])
            if (searches.isEmpty()) {
                return "Say what you are looking for: $QUERIES is a list of words about the job."
            }
            val asked = searches.joinToString(", ")

            /*
             * One call, as many searches as the job needs. Issue #464.
             *
             * A job is rarely about one system - read the thread, file the
             * issue, post the answer - and one search per system meant one
             * round per system, each of them a paid call to the model before
             * the work had begun. Separated by a semicolon or a new line
             * because those are what a model reaches for unprompted; each is
             * scored on its own, and what comes back is drawn from all of them
             * in turn, so a broad search does not take the whole of the room
             * from a narrow one beside it.
             */
            val byQuery = searches.associateWith { matching(it) }
            val matches = interleaved(searches.map { byQuery.getValue(it) })
            if (matches.isEmpty()) {
                // The names, where they fit: a miss that lists what there is
                // ends the guessing, where "try fewer words" invites another go.
                return "Nothing among the ${searchable.size} tools you hold matches \"$asked\". " +
                    (listed().takeIf { it.isNotEmpty() }?.let { "They are: $it. Ask for one by name." }
                        ?: "Try the name of the system rather than the action, or fewer words.")
            }

            return loadInto(matches, searches, byQuery)
        }

        private fun loadInto(
            matches: List<ToolSpec>,
            searches: List<String>,
            byQuery: Map<String, List<ToolSpec>>,
        ): String {
            /*
             * Only as many as the next request has space for. The point of all
             * this is that the array fits, and a search that filled it past the
             * ceiling would fail the very call it was meant to make possible -
             * with the provider's sentence, which is where this started.
             */
            val free = room().coerceAtLeast(0)

            /*
             * Free room is filled in bulk; room that has to be made is made one
             * tool at a time. Issue #372.
             *
             * The two halves are deliberately different. Filling space nobody is
             * using costs nothing, and a job usually needs two or three tools
             * from the same system - so a search that finds room takes what it
             * found. Making space costs something the agent already has, and a
             * broad query would otherwise trade eight tools it was holding for
             * eight it merely asked about. So when the budget is full, one
             * search buys one tool.
             *
             * Which is also the honest reading of what an agent is doing when it
             * searches a full toolset: it has hit a wall on one thing, not
             * decided to re-equip.
             */
            val space = if (free > 0) minOf(free, matches.size, tuning[Tunable.TOOLS_LOADED_AT_ONCE]) else 0
            val dropped = if (space == 0) forget(1) else emptyList()
            val taking = if (space > 0) space else dropped.size

            val taken = matches.take(taking)
            found += taken.map { it.name }

            return buildString {
                if (taken.isEmpty()) {
                    append(
                        "There is no room for another tool and none could be given up. " +
                            "Finish with the ones you have.",
                    )
                    return@buildString
                }
                // "Loaded", matching the name: the tools are now the agent's to call. Issue #535.
                append("Loaded ${taken.size} of the ${matches.size} that matched. ")
                /*
                 * And how they are called, whole: the request's tool array does
                 * not move inside a turn - one tool added to it and a provider
                 * caching the prompt by its prefix reads all of it again - so a
                 * loaded tool joins it at the next turn (see
                 * [ConversationFrame.joined]) and is called through tool_run
                 * until then. The list in the briefing keeps its marks until
                 * then too, and a model reading "(load it first)" there beside
                 * a tool it has just loaded needs telling which to believe.
                 * Past the provider's cap a tool does not join, and tool_run
                 * goes on reaching it - and where the provider does not join
                 * loaded tools at all, tool_run is the way for the rest of the
                 * conversation; on llama.cpp said as a rule. See [LoadedTools].
                 */
                append(loading.loaded(taken.first().name))
                taken.forEach { append("\n").append(ToolRun.described(it)).append("\n") }
                /*
                 * Said rather than done quietly. A tool the agent called two
                 * turns ago and is about to call again has just gone, and an
                 * agent told so searches for it again instead of concluding it
                 * has lost the ability.
                 */
                if (dropped.isNotEmpty()) {
                    append("\n\nTo make room, these are no longer in your hands: ${dropped.joinToString(", ")}. ")
                    append("Load one again with ").append(FIND).append(" if you need it back.")
                }
                /*
                 * And which of several searches found nothing, by name. A model
                 * that asked for three things and was handed tools for two has
                 * no way to tell which of the three to think again about, and
                 * the one it needed may be the one that missed.
                 */
                val empty = searches.filter { byQuery.getValue(it).isEmpty() }
                if (searches.size > 1 && empty.isNotEmpty()) {
                    append("\n\nNothing matched: ")
                    append(empty.joinToString("; ") { "\"" + it + "\"" })
                    append(".")
                }
                if (taken.size < matches.size) {
                    append(
                        "\n\n${matches.size - taken.size} more matched and were left out. " +
                            "Call " + SEARCH + " with narrower words if none of these is the one.",
                    )
                }
            }
        }

        /**
         * Several searches' results as one list: the best of each, then the
         * next best of each. Issue #464.
         *
         * Round-robin rather than one list after another, because the room is
         * shared and the first search would otherwise spend it all - an agent
         * that asked for Slack and for Jira would be handed eight Slack tools
         * and told there was no room for the rest, which is the opposite of
         * what asking for both meant. A tool matched by two searches is taken
         * once, at the first place it comes up.
         */
        private fun interleaved(lists: List<List<ToolSpec>>): List<ToolSpec> {
            if (lists.size <= 1) return lists.firstOrNull().orEmpty()
            val out = mutableListOf<ToolSpec>()
            val seen = mutableSetOf<String>()
            val deepest = lists.maxOf { it.size }
            for (at in 0 until deepest) {
                lists.forEach { list ->
                    list.getOrNull(at)?.let { spec -> if (seen.add(spec.name)) out += spec }
                }
            }
            return out
        }

        /**
         * What matches, best first.
         *
         * [scored], without the scores.
         */
        private fun matching(asked: String): List<ToolSpec> = scored(asked).map { it.first }

        /**
         * What matches, best first, each with how well: 1 for a tool that
         * matches every word of the query as well as any tool does.
         *
         * Full-text ranking - BM25, the scheme search engines use - over the
         * words of each tool's name and description. Every word of the query
         * counts by how rare it is among the tools the agent can load, so the
         * words a model pads a search with - "the", "read", "page", "person" -
         * count for little and the one that names the thing counts for most.
         * The plain sum it replaces counted every word alike, and an agent
         * asking to "control the person's browser, click and read a page in
         * their Chrome" was handed diagram and sheet tools, whose long
         * descriptions carried more of the common words. A word in the name
         * still counts for [NAME_WORTH] in the description, because a model
         * asking for "jira" means the tools called `jira_*`.
         *
         * By the word rather than by the letters, the rule the memory search
         * settled on: a name is split on `_` and on the case change inside it -
         * `slack_uploadBinary` is slack, upload, binary - and two words meet
         * when equal or when one is a prefix of the other from [STEM] letters
         * on. Issue #451.
         *
         * How well is said beside each match, so a model can tell a search that
         * found what it wanted from one that found only what was nearest; and a
         * match far below the best ([WEAK] of its score) is left out, being noise
         * beside it. Still no index: a few hundred short strings in memory.
         */
        private fun scored(asked: String): List<Pair<ToolSpec, Double>> = scoredAmong(asked, searchable)

        /** [scored], over [among] rather than over what may be loaded. */
        private fun scoredAmong(asked: String, among: List<ToolSpec>): List<Pair<ToolSpec, Double>> {
            val words = asked.lowercase().split(NOT_A_WORD).filter { it.length > 1 && it !in FILLER }.distinct()
            if (words.isEmpty() || among.isEmpty()) return emptyList()

            val docs = among.map { tool ->
                Doc(tool, wordsOfName(tool.name), tool.description.lowercase().split(NOT_A_WORD).filter { it.isNotEmpty() })
            }
            val averageLength = docs.map { it.described.size }.average().coerceAtLeast(1.0)
            val count = docs.size.toDouble()
            // Each word's contribution to each tool, weighted by how rare the word is.
            val worth = words.map { word ->
                val hits = docs.map { doc ->
                    when {
                        doc.named.any { carries(it, word) } -> NAME_WORTH * (K1 + 1)
                        // Inside a part of the name - "box" in `orkbox_exec` - which is the name, if less plainly.
                        word.length >= INSIDE && doc.named.any { it.contains(word) } -> NAME_WORTH / 2 * (K1 + 1)
                        else -> {
                            val often = doc.described.count { carries(it, word) }.toDouble()
                            if (often == 0.0) 0.0 else DESCRIPTION_WORTH * often * (K1 + 1) /
                                (often + K1 * (1 - B + B * doc.described.size / averageLength))
                        }
                    }
                }
                val holding = hits.count { it > 0 }
                val rarity = if (holding == 0) 0.0 else ln(1 + (count - holding + 0.5) / (holding + 0.5))
                hits.map { it * rarity }
            }
            /*
             * What the best any tool does on every word, added up: a match of 1.
             * A word no tool has counts as a whole match missed, at the weight
             * of the rarest word - it is the word that names what is not
             * there, and leaving it out said 43% of the nearest thing when an
             * agent asked for a browser it did not hold.
             */
            val missed = NAME_WORTH * (K1 + 1) * ln(1 + (count + 0.5) / 0.5)
            val perfect = worth.sumOf { it.maxOrNull()?.takeIf { best -> best > 0 } ?: missed }
            if (perfect <= 0.0) return emptyList()
            val ranked = docs.indices
                .map { at -> docs[at].tool to worth.sumOf { it[at] } }
                .filter { (_, score) -> score > 0 }
                .sortedWith(compareByDescending<Pair<ToolSpec, Double>> { it.second }.thenBy { it.first.name })
            val best = ranked.firstOrNull()?.second ?: return emptyList()
            return ranked.filter { it.second >= best * WEAK }.map { (tool, score) -> tool to score / perfect }
        }

        /** A tool as the search reads it: the words of its name, and of its description. */
        private inner class Doc(val tool: ToolSpec, val named: List<String>, val described: List<String>)

        /** The words a tool's name is made of: `slack_uploadBinary` is slack, upload, binary. */
        private fun wordsOfName(name: String): List<String> =
            name.replace(CASE_CHANGE, "$1 $2").lowercase().split(NOT_A_WORD).filter { it.isNotEmpty() }

        /** Equal, the one the other with an s, or one a prefix of the other from [STEM] letters on - so "uploads" and "upload" meet, "run" and "runs", and "up" meets nothing. */
        private fun carries(held: String, word: String): Boolean =
            held == word || held == word + "s" || word == held + "s" || held == word + "es" || word == held + "es" ||
                (minOf(held.length, word.length) >= STEM && (held.startsWith(word) || word.startsWith(held)))

        /**
         * The searches asked for. Issue #517.
         *
         * A list, because it used to be one string with the searches separated
         * by a semicolon and a model writing structure inside a string is a
         * model that can break the string. It did: `{"query":"diagram_render;`
         * arrived truncated, llama.cpp refused the whole call with a 500, and
         * the round was spent on nothing. An array cannot come apart that way -
         * the separator is the format's own.
         *
         * A bare string is still read, because that is what a model trained on
         * the old shape will send and refusing it would spend a round teaching
         * it. Split on the old separators for the same reason.
         */
        private fun argument(call: ToolCall, key: String = QUERIES): List<String> = runCatching {
            val sent = mapper.readTree(call.arguments)
            // The key asked for, then the others, so a name sent as queries still loads. Issue #538.
            val given = listOf(key, NAMES, QUERIES, QUERY).map { sent.path(it) }.firstOrNull { !it.isMissingNode }
                ?: sent.path(key)
            // A list sent as the text of one - every parameter reaches the model typed as a string. Issue #538.
            val listed = if (given.isTextual) {
                runCatching { mapper.readTree(given.stringValue()) }.getOrNull()?.takeIf { it.isArray } ?: given
            } else {
                given
            }
            val written = when {
                listed.isArray -> listed.mapNotNull { one -> one.takeIf { it.isTextual }?.stringValue() }
                listed.isTextual -> listed.stringValue().orEmpty().split(SEARCH_SEPARATOR)
                else -> emptyList()
            }
            written.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }.getOrDefault(emptyList())
    }

    companion object {

        /**
         * `tool_load`, noun first like `skill_load` beside it. Issue #535: it
         * was `find_tools`, which reads as a lookup, and a model that believed
         * it already held a tool and only needed to find out about it tried to
         * call the tool instead - session 510.
         */
        const val FIND = "tool_load"

        /** What it used to be called, still answered - searching and loading at once, as it did. Issue #535. */
        const val FORMERLY = "find_tools"

        /** Finding by words, loading nothing. Issue #538. */
        const val SEARCH = "tool_find"

        /** Tools in full, loading none. Issue #564. */
        const val DESCRIBE = "tool_describe"

        /** How many tools the finder itself takes of the array: find, load, describe. */
        const val OFFERED = 3

        /** What tool_load takes: exact names. Issue #538. */
        const val NAMES = "names"

        /** How many near names a missing one is answered with. */
        private const val NEAREST = 3
        /** What it takes now: a list. Issue #517. */
        const val QUERIES = "queries"

        /** And what it used to take, still read so an older habit is not punished. */
        const val QUERY = "query"

        /** A word in the name is worth three in the description; see `scored`. */
        private const val NAME_WORTH = 3.0
        private const val DESCRIPTION_WORTH = 1.0

        /** BM25's two constants, at the values it is usually run with: how fast repeating a word stops counting, and how much a long description is discounted. */
        private const val K1 = 1.2
        private const val B = 0.75

        /**
         * The words a search is padded with, which name nothing: dropped before
         * scoring, so one that no tool carries is not counted as a miss. Plain
         * English only - what a model writes its searches in.
         */
        private val FILLER = setOf(
            "the", "an", "and", "or", "of", "in", "on", "to", "for", "with", "from", "by", "at", "as", "into", "about",
            "is", "are", "be", "it", "its", "this", "that", "these", "those", "their", "them", "they", "my", "your",
            "our", "his", "her", "me", "we", "you", "some", "any", "all", "can", "do", "does", "how", "what", "which",
        )

        /** A match under this share of the best one's score is left out: beside it, it is noise. */
        private const val WEAK = 0.25

        /**
         * How much of a tool's description comes back per match.
         *
         * Enough to choose by, and no more: the whole point is an array that
         * fits, and an answer quoting forty full descriptions would spend on
         * the reply what it saved on the request.
         */
        private const val DESCRIPTION = 200

        /**
         * How many one search puts in the agent's hands at once.
         *
         * A bulk load rather than one at a time - a job usually needs two or
         * three tools from the same system, and making the agent search once
         * per tool spends a round on each. Bounded, because a query matching
         * forty would otherwise evict everything the agent was holding to make
         * room for a list it did not mean to ask for. Tunable.TOOLS_LOADED_AT_ONCE,
         * issue #453.
         */

        private val NOT_A_WORD = Regex("[^a-z0-9]+")

        /**
         * What separates one search from the next in a single call: a semicolon
         * or a new line. Issue #464. Not a comma - "jira, slack" is one phrase
         * as often as it is two, and a model writing a list of words usually
         * means them as one search.
         */
        private val SEARCH_SEPARATOR = Regex("[;\n\r]+")

        /**
         * How many searches one call may carry. Enough for a job that touches
         * three or four systems, and a bound so a paragraph pasted into the box
         * is not read as forty searches of one word each. Tunable.TOOL_SEARCHES_AT_ONCE,
         * issue #453.
         */

        /** Where a name changes case, which is where its words meet: `uploadBinary`. */
        private val CASE_CHANGE = Regex("([a-z0-9])([A-Z])")

        /**
         * From how many letters a prefix counts as the same word. Four, as the
         * memory search has it: shorter and "post" would meet "postpone" but so
         * would "up" meet "upload", which is the substring rule back again.
         */
        private const val STEM = 4

        /** From how many letters a word found inside a part of a name counts: "box" in `orkbox`, never "up" in `setup`. */
        private const val INSIDE = 3
    }
}
