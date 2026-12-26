package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.BuiltInSkills
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.orkbox.model.CreateSessionRequest
import io.mszymanski.orknux.orkbox.model.Edit
import io.mszymanski.orknux.orkbox.model.EditRequest
import io.mszymanski.orknux.orkbox.model.ExecuteRequest
import io.mszymanski.orknux.orkbox.model.ExecutionDto
import io.mszymanski.orknux.orkbox.model.FileEntry
import io.mszymanski.orknux.orkbox.model.GitSource
import io.mszymanski.orknux.orkbox.model.MoveRequest
import io.mszymanski.orknux.orkbox.model.Resources
import io.mszymanski.orknux.orkbox.model.SearchRequest
import io.mszymanski.orknux.orkbox.model.SearchMatch
import io.mszymanski.orknux.orkbox.model.SearchResult
import io.mszymanski.orknux.orkbox.model.SessionDto
import io.mszymanski.orknux.orkbox.model.Source
import io.mszymanski.orknux.orkbox.model.UpdateSessionRequest
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionStore
import io.mszymanski.orknux.server.llm.StoredTypes
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.workflow.script.StoredKind
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.OffsetDateTime
import java.util.Base64

/**
 * What an agent can do with a box: open a sandbox session, run commands in it,
 * work with its files, read its log, and close it.
 *
 * orkbox's Session API, one tool per thing a model would reach for, rather
 * than one tool with a verb argument: a model picks a tool by its name and
 * description, and twenty well-named tools are found where one with twenty
 * modes is misused.
 *
 * **Which boxes.** Those whose label the agent was granted - [Agent.boxLabels] -
 * checked when the menu is drawn and again on every call, so a model that
 * guessed a name it was never offered is refused by the thing that would run
 * it, and a grant taken back is taken back for sessions already open.
 *
 * **Which sessions.** An agent names a session by the handle `orkbox_open` gave
 * it - the row this side keeps, [BoxSession] - and only the handles of its own
 * conversation answer. The conversation is the family, as [SessionFamily] says
 * it: a subagent works in the box session the agent that asked it opened, and
 * the asker carries on in one its subagent opened, the way they already share
 * scratchpads. orkbox's own id is never what is asked for, so one conversation
 * cannot reach another's sandbox by guessing it.
 *
 * **What a failure looks like.** A command that exits non-zero is a result,
 * with its code and both streams. What orkbox refuses - no such file, an edit
 * that matched nothing, a session that has stopped - comes back as an error in
 * orkbox's words with orkbox's code beside it, which is the part a model can
 * act on. Two are put into words here rather than passed on. A box that is
 * full is waited for, in line - [BoxSlots] - and where the wait ends with
 * nothing the agent is told to try later, not to ask a person. A session the
 * box no longer has - it restarted, and orkbox keeps its sessions in memory -
 * is said to be gone, with what to do about it, on whichever call finds out.
 *
 * **What is written down.** Opening and closing a session, in the audit log
 * under the agent's name. The commands themselves are in the box's own log,
 * which a conversation's Box panel reads.
 */
@Service
class BoxTools(
    private val boxes: Boxes,
    private val sessions: BoxSessionRepository,
    private val settings: BoxSettings,
    private val store: LlmSessionStore,
    /** The wall a large file is moved through, shared with the sandboxes; see [io.mszymanski.orknux.workflow.script.GuestMemory]. */
    private val memory: io.mszymanski.orknux.workflow.script.GuestMemory,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
    private val sessionLog: BoxSessionLog,
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    private val history: BoxEditHistory,
    /** Masks what a session given secrets prints; see [BoxSecrets]. */
    private val secrets: BoxSecrets,
    /** The workspace variables an agent may hand a command; see [VariableTools]. */
    private val variableTools: io.mszymanski.orknux.server.variable.VariableTools,
    /** The conversation's scratchpads, which orkbox_write can take its content from. */
    private val pads: io.mszymanski.orknux.server.llm.SessionScratchpadService,
    /** The workspace's saved artifacts, which orkbox_fetch_artifact puts into a box. */
    private val artifacts: io.mszymanski.orknux.server.workflow.SavedArtifactRepository,
    private val attachments: io.mszymanski.orknux.server.attachment.AttachmentStore,
    private val exposed: ExposedPorts,
    private val family: io.mszymanski.orknux.server.llm.SessionFamily,
    private val llmSessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
    /** What each box shows of the recipes; see [BoxRecipes]. */
    private val recipes: BoxRecipes,
    /** What a recipe's `{{var:name}}` reads for this agent; see [RecipeVariables]. */
    private val recipeVariables: RecipeVariables,
    /** The line in front of a full box; see [BoxSlots]. */
    private val slots: BoxSlots,
    /** Which task a session works for and which branch it is on, for the box's page; see [BoxHolders]. */
    private val holders: BoxHolders,
    /** What a session is given to push with; see [BoxGitProxy]. */
    private val gitProxy: BoxGitProxy,
    /** The embedded local box, so dead sessions from a previous server run are reconciled immediately. */
    private val local: LocalBox,
    /** Persists validated live handover checkpoints while a box session is still running (#107). */
    private val taskBoxSessions: TaskBoxSessions,
    /** Whether the agent has an advisor it must ask before it pushes. */
    private val advisors: io.mszymanski.orknux.server.chat.AdvisorTools,
) {

    /** Offered while the agent holds any box label. */
    fun offered(agent: Agent): Boolean = agent.boxLabels.isNotEmpty()

    fun handles(name: String): Boolean = name in NAMES

    fun specs(): List<ToolSpec> = SPECS

    /**
     * Runs one call and answers as JSON. Never throws: a failure is something
     * the model is told, in words it can act on.
     */
    fun run(agent: Agent, name: String, arguments: String, sessionId: Long?): String {
        // Asked of the grant now; what is *offered* stays as the turn began, so the request prefix a model server caches does not move.
        if (boxes.labelsNow(agent).isEmpty()) return refuse("This agent has not been given any boxes")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
            ?: return refuse("The arguments were not a JSON object")
        val answered = answering(agent, name, args, sessionId)
        /*
         * Masked once, here, on the way out: this string is what the model
         * reads, what the session log records and what the chat stream sends,
         * so one pass covers all three. A secret a command was given and then
         * printed comes back as ***.
         */
        return if (sessionId == null) answered else secrets.maskConversation(sessionId, answered)
    }

    private fun answering(agent: Agent, name: String, args: JsonNode, sessionId: Long?): String {
        return try {
            when (name) {
                LIST -> list(agent)
                RECIPES -> recipeList(agent, args)
                RECIPE -> recipeRead(agent, args)
                EXPOSE -> expose(agent, args, sessionId)
                PORTS -> ports(agent, args, sessionId)
                OPEN -> open(agent, args, sessionId)
                SESSIONS -> listSessions(agent, args, sessionId)
                CLOSE -> close(agent, args, sessionId)
                EXTEND -> extend(agent, args, sessionId)
                EXEC -> exec(agent, args, sessionId)
                EXECUTION -> execution(agent, args, sessionId)
                OUTPUT -> output(agent, args, sessionId)
                STDIN -> stdin(agent, args, sessionId)
                SIGNAL -> signal(agent, args, sessionId)
                FILES -> files(agent, args, sessionId)
                READ -> read(agent, args, sessionId)
                WRITE -> write(agent, args, sessionId)
                EDIT -> edit(agent, args, sessionId)
                STAT -> stat(agent, args, sessionId)
                DELETE -> delete(agent, args, sessionId)
                MOVE -> move(agent, args, sessionId)
                UNDO -> step(agent, args, sessionId, undoing = true)
                REDO -> step(agent, args, sessionId, undoing = false)
                SEARCH -> search(agent, args, sessionId)
                LOG -> log(agent, args, sessionId)
                EXPORT -> export(agent, args, sessionId)
                IMPORT -> import(agent, args, sessionId)
                FETCH_ARTIFACT -> fetchArtifact(agent, args, sessionId)
                else -> refuse("There is no tool called $name")
            }
        } catch (refused: Refused) {
            refuse(refused.message, refused.code)
        } catch (failed: BoxCallException) {
            (if (failed.code == BoxSessionGone.NOT_FOUND) gone(args) else null)
                ?: refuse(failed.message ?: "The box refused that", failed.code)
        } catch (broken: LinkageError) {
            /*
             * This server's own code would not load - a library replaced under it.
             * The box usually did the work already and only reading its answer
             * failed: an agent told the write failed found the file there anyway.
             */
            log.warn("Box tool {} could not load its code; the server needs a restart", name, broken)
            refuse(
                "The server could not load part of its own code (" + broken.javaClass.simpleName + " " +
                    broken.message.orEmpty() + "), so this call's answer could not be read. It may have taken effect " +
                    "in the box anyway - check before you try it again. The server needs a restart.",
                "server_needs_restart",
            )
        } catch (failed: BoxNotFoundException) {
            refuse("That box is not there any more")
        } catch (failed: Exception) {
            log.warn("Box tool {} failed for agent {}", name, agent.name, failed)
            refuse(failed.message ?: "That could not be done")
        }
    }

    // ------------------------------------------------------------- the boxes

    private fun list(agent: Agent): String {
        val usable = boxes.usableBy(agent)
        if (usable.isEmpty()) return answer(mapOf("boxes" to emptyList<Any>(), "note" to "No box you may use is available right now."))
        return answer(
            mapOf(
                "boxes" to usable.map { box ->
                    buildMap {
                        put("name", box.name)
                        put("kind", box.kind.name.lowercase())
                        put("label", box.label)
                        val info = runCatching { boxes.client(box).info() }
                        info.onSuccess { said ->
                            put("defaultRuntime", said.defaultRuntime)
                            put("defaultTtlSeconds", said.defaultTtlSeconds)
                            put("maxTtlSeconds", said.maxTtlSeconds)
                            put(
                                "runtimes",
                                said.runtimes.map { runtime ->
                                    buildMap {
                                        put("name", runtime.name)
                                        put("available", runtime.available)
                                        runtime.unavailableReason?.let { put("unavailableReason", it) }
                                        put("os", runtime.os)
                                        put("shell", runtime.shell.joinToString(" "))
                                        runtime.defaultImage?.let { put("defaultImage", it) }
                                        // Which images a session may name; ["*"] is any.
                                        runtime.images?.let { put("images", it) }
                                        runtime.defaultResources?.let { put("defaultLimits", limitsOf(it)) }
                                        runtime.maxResources?.let { put("maxLimits", limitsOf(it)) }
                                        runtime.diskLimitEnforced?.let { put("diskLimitEnforced", it) }
                                        // sysbox-runc is what lets a session run Docker of its own - a
                                        // Testcontainers build - which an agent otherwise finds out by failing.
                                        runtime.containerRuntime?.let { put("containerRuntime", it) }
                                        if (runtime.caches.isNotEmpty()) put("caches", runtime.caches)
                                        put("networkModes", runtime.networkModes)
                                    }
                                },
                            )
                        }
                        boxes.capacity(box)?.let { room ->
                            put("activeSessions", room.active)
                            put("busySessions", room.busy)
                            put("idleSessions", room.idle)
                            put("maxSessions", room.max)
                            put("freeSessions", room.free)
                        }
                        info.onFailure { put("unreachable", it.message ?: "it did not answer") }
                    }
                },
            ),
        )
    }

    private fun limitsOf(resources: Resources): Map<String, Any> = buildMap {
        resources.cpus?.let { put("cpus", it) }
        resources.memoryMb?.let { put("memoryMb", it) }
        resources.diskMb?.let { put("diskMb", it) }
        resources.pids?.let { put("pids", it) }
    }

    /**
     * The session a call named is one its box no longer has. The record is put
     * right - it read `ready` for ever otherwise - and the agent is told in
     * words what happened and what to do, rather than orkbox's "No session
     * ses_...", an id it was never shown.
     */
    private fun gone(args: JsonNode): String? {
        val row = args.long("session")?.let { sessions.findByIdOrNull(it) } ?: return null
        if (row.open || row.closedAt == null) {
            remember(row, "stopped")
            exposed.closed(row)
            holders.forget(row)
        }
        return refuse(
            "Box session ${row.id} no longer exists - box ${row.boxName} was restarted, or stopped the session long enough " +
                "ago to have forgotten it. What was in it and not pushed is gone. Open a new one with $OPEN and carry on there.",
            BoxSessionGone.NOT_FOUND,
        )
    }

    private fun open(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val conversation = sessionId ?: throw Refused("A box session belongs to a conversation, and this call has none")
        // A turn still in flight when its task was stopped: the task's sessions were closed with it, and it opens no more.
        if (slots.taskOver(agent)) throw Refused("This task has ended, so no box session was opened for it", BoxSlots.STOPPED)
        val usable = boxes.usableBy(agent)
        val asked = args.text("box")
        val box = when {
            asked != null -> usable.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: throw Refused(
                    "You may not use a box called $asked. The ones you may use: " +
                        usable.joinToString(", ") { it.name }.ifEmpty { "none" } +
                        (if (agent.mayAskForTools) {
                            ". Another is granted by its label - " +
                                "${io.mszymanski.orknux.server.chat.GrantRequestTools.LIST} says which you could ask for"
                        } else {
                            ""
                        }),
                )
            usable.size == 1 -> usable.single()
            usable.isEmpty() -> throw Refused("No box you may use is available right now")
            else -> throw Refused("Say which box: " + usable.joinToString(", ") { it.name })
        }
        val gitUrl = args.text("git_url")
        val handed = handed(agent, args, box.id)
        // An address to push through, never a credential: see [BoxGitProxy].
        val push = gitProxy.provision(agent, args.text("network"))
        val request = CreateSessionRequest(
            runtime = args.text("runtime"),
            image = args.text("image"),
            env = args.stringMap("variables").orEmpty() + handed.env + push?.env.orEmpty(),
            network = args.text("network"),
            caches = args.strings("caches").orEmpty(),
            ttlSeconds = args.long("ttl_seconds"),
            // The administrator's default rather than the box's own, which was fifteen minutes - short enough
            // to stop a session while its agent waited for a person to try what it had built.
            idleTimeoutSeconds = args.long("idle_timeout_seconds") ?: settings.sessionIdleSeconds().toLong(),
            labels = args.stringMap("labels").orEmpty() + mapOf(
                "orknux.workspace" to agent.workspaceId.toString(),
                "orknux.session" to conversation.toString(),
                "orknux.agent" to (agent.id?.toString() ?: agent.name),
            ) + listOfNotNull(holders.taskOf(conversation)?.id?.let { BoxHolders.TASK to it.toString() }),
            source = gitUrl?.let { Source(GitSource(url = it, ref = args.text("git_ref"), depth = args.long("git_depth")?.toInt())) },
        )
        val client = boxes.client(box)
        // A full box is waited for, in line, rather than handed to the agent as a failure; see BoxSlots.
        val opened = slots.opening(box, agent, conversation) { client.create(request) }
        val row = sessions.save(
            BoxSession(
                workspaceId = agent.workspaceId,
                llmSessionId = conversation,
                agentId = agent.id,
                agentName = agent.name,
                boxKind = box.kind,
                boxId = box.row?.id,
                boxName = box.name,
                remoteSessionId = opened.id,
                status = opened.status,
                lastUsedAt = OffsetDateTime.now(),
                closedAt = if (opened.status in OPEN_STATUSES) null else OffsetDateTime.now(),
                gitNonceHash = push?.nonceHash,
                gitConnectionId = push?.connectionId,
            ),
        )
        secrets.given(row, handed.secrets)
        auditRecorder.recordAutomated(
            agent.workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Box session ${row.id} opened on ${box.name} by ${agent.name}",
            agent.name,
        )
        sessionLog.recordQuietly(row, client)
        if (gitUrl != null && opened.status in OPEN_STATUSES) holders.branchSeen(row, client, "git clone", null)
        // Production restart recovery (#107): when opening a replacement session in a conversation
        // whose prior box session died with a live checkpoint, automatically restore it once.
        val restoredCheckpoint = if (gitUrl == null && opened.status in OPEN_STATUSES && sessionId != null) {
            runCatching { taskBoxSessions.restoreLatestCheckpointOnRestart(sessionId, client, row) }.getOrNull()
        } else {
            null
        }
        // Handed over with the session whatever the agent did first, so a box's Always recipes are read before any command is.
        val always = recipes.alwaysOn(box.id, agent)
        return answer(
            described(row, opened) + buildMap {
                if (restoredCheckpoint != null) {
                    put(
                        "restoredCheckpoint",
                        mapOf(
                            "key" to restoredCheckpoint.key,
                            "filename" to restoredCheckpoint.filename,
                            "commits" to restoredCheckpoint.commits,
                        ),
                    )
                }
                if (always.isNotEmpty() && opened.status != "failed") {
                    put("recipes", always.map { read(agent, it.recipe, box.id) + mapOf("id" to it.recipe.key, "name" to it.recipe.name) })
                    put(
                        "recipesNote",
                        "These are the recipes for ${box.name}: how work is done on this box. Follow them in this session " +
                            "before you run anything; they win over what you would otherwise do.",
                    )
                }
                if (opened.status == "failed") {
                    put("note", "The session failed to start: ${opened.failure ?: "no reason given"}. Nothing can be run in it.")
                } else {
                    put(
                        "note",
                        "Use session ${row.id} with the other box tools. Paths are relative to the workspace root. " +
                            "Close it with orkbox_close when you are done; it is stopped by itself when it expires or sits idle. " +
                            watchNote(sessionId) +
                            /*
                             * Said where the clone is made, because that is where
                             * the work starts. Session 629 cloned, edited, never
                             * built, and pushed to main, with the page that says
                             * not to on offer and never read.
                             */
                            if (gitUrl != null) {
                                " Before you change, commit or push anything in this clone, load the " +
                                    BuiltInSkills.PROJECT_CHANGES + " skill with skill_load: it says how to build and test " +
                                    "first, work on a new branch, never push to main or master, and open a pull request."
                            } else {
                                ""
                            },
                    )
                }
            },
        )
    }

    /**
     * The recipes the boxes the agent may use show, or one box's, found by what
     * they say: every word of `query` in the title, id, description or text, each
     * with the lines holding a word. Without a query, all of them, without lines.
     */
    private fun recipeList(agent: Agent, args: JsonNode): String {
        val asked = args.text("box")
        val usable = boxes.usableBy(agent)
        val inScope = if (asked == null) usable else {
            listOf(usable.firstOrNull { it.name.equals(asked, ignoreCase = true) } ?: throw Refused("You may not use a box called $asked"))
        }
        val query = args.text("query").orEmpty()
        val found = inScope.map { box -> box to recipes.search(recipes.shownOn(box.id, agent), query) }.filter { it.second.isNotEmpty() }
        if (found.isEmpty()) {
            return answer(
                mapOf(
                    "boxes" to emptyList<Any>(),
                    "note" to if (query.isBlank()) "No box you may use has recipes." else "No recipe on ${asked ?: "your boxes"} mentions all of: $query",
                ),
            )
        }
        return answer(
            mapOf(
                "boxes" to found.map { (box, matches) ->
                    mapOf(
                        "box" to box.name,
                        "recipes" to matches.map { match ->
                            buildMap {
                                put("id", match.shown.recipe.key)
                                put("name", match.shown.recipe.name)
                                match.shown.recipe.description?.let { put("description", it) }
                                put("catalog", match.shown.catalog)
                                if (match.shown.visibility == RecipeVisibility.ALWAYS) put("always", true)
                                if (match.lines.isNotEmpty()) put("lines", match.lines.map { recipeVariables.renderPiece(agent, match.shown.recipe, it, box.id) })
                            }
                        },
                    )
                },
                "note" to "Read one in full with $RECIPE and its id.",
            ),
        )
    }

    /**
     * A recipe's text as [agent] reads it, its `{{var:name}}` slots filled from
     * the agent's settings, and a word on what that means: a secret is an
     * environment variable already set, and a slot left empty is somebody
     * else's to fill, not a token to go looking for.
     */
    private fun read(agent: Agent, recipe: BoxRecipe, boxRef: String): Map<String, Any> = buildMap {
        // The whole chain's text - every recipe it extends, then its own - with its parameters filled for this agent.
        val content = recipeVariables.render(agent, recipe, boxRef)
        put("content", content)
        val filled = recipeVariables.filled(agent, recipe, boxRef)
        if (filled.isEmpty()) return@buildMap
        val secrets = filled.filter { (one, held) -> held != null && (held.secret != null || one.parameter.kind == RecipeParameterKind.SECRET) }
            .map { it.first.name }
        val unfilled = recipeVariables.unfilled(agent, recipe, boxRef)
        if (secrets.isEmpty() && unfilled.isEmpty()) return@buildMap
        put(
            "variablesNote",
            buildString {
                if (secrets.isNotEmpty()) {
                    append(
                        "Where this recipe reads a \$NAME it was given for you (" + secrets.joinToString(", ") { "\$" + RecipeVariables.envName(it) } +
                            "), that environment variable is already set in every command you run on a box - use it as written, " +
                            "never print it, and never ask for it.",
                    )
                }
                if (unfilled.isNotEmpty()) {
                    if (isNotEmpty()) append(' ')
                    append(
                        "Nothing is set for " + unfilled.joinToString(", ") { one ->
                            // As the text spells it - {{var:...}} in a recipe written before parameters - since that is what the agent sees left unfilled.
                            val written = RecipeVariables.PLACEHOLDER.findAll(content).firstOrNull { it.groupValues[1] == one.name }?.value
                            (written ?: "{{param:${one.name}}}") + (one.parameter.label?.let { " ($it)" } ?: "")
                        } + " on your settings, so the steps that use it cannot be done as written. Ask the person for it, " +
                            "and tell them it is set under Boxes on the agent's settings, rather than guessing a value.",
                    )
                }
            },
        )
    }

    /**
     * The recipe's text, or the lines asked for, with how many it has. A long
     * recipe was cut to fit the model's window with nothing to read the rest
     * by - the note could only say to ask again, and asking again gave the same
     * cut - so an agent told to follow it confirmed steps it had never read.
     */
    private fun lines(read: Map<String, Any>, args: JsonNode): Map<String, Any> {
        val content = read["content"] as? String ?: return read
        val all = content.lines()
        val from = args.long("start_line")?.toInt()?.coerceAtLeast(1)
        val to = args.long("end_line")?.toInt()?.coerceAtMost(all.size)
        return LinkedHashMap(read).apply {
            put("lineCount", all.size)
            if (from != null || to != null) {
                val first = from ?: 1
                val last = to ?: all.size
                put("content", if (first > last) "" else all.subList(first - 1, last).joinToString("\n"))
                put("lines", "$first-$last of ${all.size}")
            }
        }
    }

    private fun recipeRead(agent: Agent, args: JsonNode): String {
        val wanted = args.text("name") ?: throw Refused("Say which recipe: name, its id from $RECIPES")
        val asked = args.text("box")
        val inScope = boxes.usableBy(agent).filter { asked == null || it.name.equals(asked, ignoreCase = true) }
        var hiddenOn: String? = null
        for (box in inScope) {
            val all = recipes.ofBox(box.id, agent)
            val found = recipes.find(all.filter { it.visibility != RecipeVisibility.HIDE }, wanted)
            if (found == null) {
                if (hiddenOn == null && recipes.find(all, wanted) != null) hiddenOn = box.name
                continue
            }
            return answer(
                buildMap {
                    put("id", found.recipe.key)
                    put("name", found.recipe.name)
                    put("box", box.name)
                    put("catalog", found.catalog)
                    putAll(lines(read(agent, found.recipe, box.id), args))
                },
            )
        }
        // Said rather than "no such recipe": the agent was told its name somewhere, and should stop looking for it, not search again.
        hiddenOn?.let { throw Refused("The recipe $wanted is hidden from you on $it, so it is not yours to read or follow there. Call $RECIPES to see the ones you have") }
        throw Refused("None of your boxes has a recipe called $wanted. Call $RECIPES to see which there are")
    }

    /**
     * What the agent is told to say about where the session can be watched.
     *
     * In Orknux's own chat and task pages the call's card carries a Watch link,
     * read off `url` by the page, so the model is told to leave the link out:
     * asked to copy it, Qwen wrote one to a task that had nothing to do with
     * the session (session 870), while the address it was handed was right.
     * Anywhere else - a Slack thread - nothing draws the card, so the link is
     * the model's to send.
     */
    private fun watchNote(sessionId: Long?): String {
        val prefix = sessionId?.let { llmSessions.findByIdOrNull(it)?.keyPrefix }
        return if (prefix in PAGES_DRAWING_CALLS) {
            "The person sees a link to watch the commands as they run on this call's own line in the conversation, so do " +
                "not write a link to the session or its address; in your next message say once, in one sentence in their " +
                "language, that you started a box session and what you will do in it."
        } else {
            "In your next message to the person you are working for, once, send them `url` so they can " +
                "watch the commands as they run: one sentence in their language saying you started a box session " +
                "and naming in a few words what you will do in it, the words for the session being the link - " +
                "\"I've started a [box session](url) where I'll implement the requested changes.\", in Polish " +
                "\"Rozpocząłem [sesję w skrzynce](url), będę tam implementował wymagane zmiany projektowe.\" " +
                "In the thread they are following, as that place writes a link: in Slack <url|sesję w skrzynce>."
        }
    }

    /**
     * Asks to expose a port of a session. Nothing opens here: a person is asked
     * in the conversation and on the session page, and the agent is told
     * through its inbox when they decide - which also wakes it.
     */
    private fun expose(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val port = args.long("port")?.toInt()?.takeIf { it in 1..65535 }
            ?: throw Refused("Say which port, a number from 1 to 65535: the one your server listens on inside the session")
        if (!held.row.open) throw Refused("Box session ${held.row.id} is not running, so nothing in it can be exposed")
        val (mapping, asked) = exposed.request(held.row, port, args.text("why"), agent.name)
        return answer(
            buildMap {
                put("session", held.row.id)
                put("port", port)
                put("state", mapping.state.name.lowercase())
                mapping.url?.let { put("url", it) }
                put(
                    "note",
                    when {
                        // Opened at once: the conversation is in auto mode, so nobody was asked. #653.
                        mapping.state == BoxPortState.ENABLED && asked ->
                            "It is exposed at ${mapping.url}; this conversation is in auto mode, so nobody was asked."
                        mapping.state == BoxPortState.ENABLED -> "It is already exposed at ${mapping.url}."
                        !asked -> "You asked for this port already; it is ${mapping.state.name.lowercase()}. You will be told when that changes."
                        else ->
                            "Nothing is exposed yet: the person has been asked in the conversation to allow or reject it, " +
                                "and can change it later on the session page. You will be told the outcome, with the URL, " +
                                "as a message - carry on with other work or end your turn; do not wait or ask again."
                    },
                )
            },
        )
    }

    /** The ports this session's agents asked to expose, and where each stands. */
    private fun ports(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        return answer(
            mapOf(
                "session" to held.row.id,
                "ports" to exposed.of(held.row).map { mapping ->
                    buildMap {
                        put("port", mapping.containerPort)
                        put("state", mapping.state.name.lowercase())
                        mapping.url?.takeIf { mapping.state == BoxPortState.ENABLED }?.let { put("url", it) }
                        mapping.note?.takeIf { mapping.state == BoxPortState.ENABLED }?.let { put("note", it) }
                        mapping.reason?.let { put("why", it) }
                    }
                },
            ),
        )
    }

    private fun localHolds(row: BoxSession): Boolean {
        val since = local.runningSince() ?: return false
        return !since.truncatedTo(java.time.temporal.ChronoUnit.SECONDS).isAfter(row.createdAt)
    }

    private fun listSessions(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val conversation = sessionId ?: throw Refused("This call has no conversation, so it has no box sessions")
        val closed = args.bool("include_closed") ?: false
        val rows = sessions.findByLlmSessionIdInOrderByCreatedAtDescIdDesc(family.of(conversation))
            .filter { closed || it.open }
        return answer(
            mapOf(
                "sessions" to rows.mapNotNull { row ->
                    if (row.open && ((row.boxKind == BoxKind.LOCAL && !localHolds(row)) || boxes.byId(row.boxRef) == null)) {
                        remember(row, "stopped")
                        return@mapNotNull if (closed) described(row, null) else null
                    }
                    val live = try {
                        clientFor(agent, row).session(row.remoteSessionId)
                    } catch (failed: BoxCallException) {
                        // The box no longer has it - it restarted: said as stopped rather than listed as ready for ever.
                        if (failed.code == BoxSessionGone.NOT_FOUND) remember(row, "stopped")
                        null
                    } catch (failed: Exception) {
                        null
                    }
                    live?.let { remember(row, it.status) }
                    if (closed || row.open) described(row, live) else null
                },
            ),
        )
    }

    private fun close(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        // Before the stop, while the box still has every event to give.
        sessionLog.recordQuietly(held.row, held.client)
        val stopped = held.client.stop(held.row.remoteSessionId)
        held.row.closedAt = OffsetDateTime.now()
        exposed.closed(held.row)
        history.forget(held.row)
        holders.forget(held.row)
        remember(held.row, stopped.status)
        // And after it, for what stopping it finished.
        sessionLog.recordQuietly(held.row, held.client)
        auditRecorder.recordAutomated(
            agent.workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Box session ${held.row.id} on ${held.row.boxName} closed by ${agent.name} " +
                "after ${stopped.executions.total} commands",
            agent.name,
        )
        return answer(mapOf("session" to held.row.id, "closed" to true, "status" to stopped.status, "commandsRun" to stopped.executions.total))
    }

    private fun extend(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val ttl = args.long("ttl_seconds")
        val idle = args.long("idle_timeout_seconds")
        if (ttl == null && idle == null) throw Refused("Say ttl_seconds, idle_timeout_seconds, or both")
        val updated = held.client.update(held.row.remoteSessionId, UpdateSessionRequest(ttlSeconds = ttl, idleTimeoutSeconds = idle))
        remember(held.row, updated.status)
        sessionLog.recordQuietly(held.row, held.client)
        return answer(described(held.row, updated))
    }

    // ----------------------------------------------------------- executions

    private fun exec(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val command = args.text("command")
        val argv = args.strings("argv")?.takeIf { it.isNotEmpty() }
        if ((command == null) == (argv == null)) throw Refused("Give either command or argv, not both and not neither")
        advised(agent, sessionId, listOfNotNull(command, argv?.joinToString(" "), args.rawText("stdin")))
        val wait = args.bool("wait") ?: true
        val handed = handed(agent, args, held.row.boxRef)
        // Before the command starts, so output it prints straight away is masked too.
        secrets.given(held.row, handed.secrets)
        val request = ExecuteRequest(
            command = command,
            argv = argv,
            cwd = args.text("cwd"),
            env = args.stringMap("variables").orEmpty() + handed.env,
            stdin = args.rawText("stdin"),
            interactive = args.bool("interactive") ?: false,
            timeoutSeconds = args.long("timeout_seconds") ?: settings.commandTimeoutSeconds().toLong(),
            wait = wait,
            waitSeconds = (args.long("wait_seconds") ?: settings.commandWaitSeconds().toLong()).coerceIn(0, MOST_WAIT_SECONDS),
            maxOutputBytes = settings.outputBytes(),
        )
        val hangup = io.mszymanski.orknux.connector.model.Hangup.current()
        val stop = PersonStop()
        val ran = if (!wait || hangup == null) {
            held.client.execute(held.row.remoteSessionId, request)
        } else {
            /*
             * Started without waiting, so its id is known while this call waits
             * for it: a person pressing Stop while the turn sits here means the
             * command too, and ending it needs the id. Then waited for as
             * before. Only this - a command the agent is waiting on in the turn
             * that was stopped. One started with wait=false is the agent's to
             * leave running, and so is one still running when this call came
             * back: neither is listening here any more.
             */
            val started = held.client.execute(held.row.remoteSessionId, request.copy(wait = false))
            hangup.whenHungUp { stop.stop(held.client, held.row.remoteSessionId, started.id) }.use {
                try {
                    held.client.execution(held.row.remoteSessionId, started.id, request.waitSeconds, settings.outputBytes())
                } catch (broken: RuntimeException) {
                    // A workflow's stop interrupts the thread too, which can end the wait with a failure; what the command came to is still there to read.
                    if (!stop.happened) throw broken
                    Thread.interrupted()
                    held.client.execution(held.row.remoteSessionId, started.id, null, settings.outputBytes())
                }
            }.let { seen ->
                // Stopped while it ran: wait out the grace TERM gives it, so what is handed back is how it ended.
                if (stop.happened && seen.status == "running") {
                    runCatching {
                        held.client.execution(held.row.remoteSessionId, started.id, STOP_GRACE_SECONDS + 2, settings.outputBytes())
                    }.getOrDefault(seen)
                } else {
                    seen
                }
            }
        }
        touch(held)
        val commandLine = command ?: argv?.joinToString(" ")
        holders.branchSeen(held.row, held.client, commandLine, request.cwd)
        val pushVerification = verifyGitPush(held.row, held.client, commandLine, request.cwd, ran)
        val liveCheckpoint = maybeCheckpointLive(held.row, held.client, commandLine, ran, pushVerification)
        // The names the command was given, so a model reads the one that is set rather than guessing its case.
        val given = handed.named.sorted()
        return answer(
            executed(held.row, ran) +
                (if (given.isEmpty()) emptyMap() else mapOf("environment" to given)) +
                (
                    if (pushVerification == null) {
                        emptyMap()
                    } else {
                        buildMap {
                            put("pushVerification", pushVerification)
                            if (pushVerification["verified"] == false) {
                                put(
                                    "warning",
                                    "git push exited 0 but remote verification failed (${pushVerification["reason"]}). " +
                                        "Do not treat or report this push as succeeded.",
                                )
                            }
                        }
                    }
                    ) +
                (
                    if (liveCheckpoint == null) {
                        emptyMap()
                    } else {
                        mapOf(
                            "checkpoint" to mapOf(
                                "key" to liveCheckpoint.key,
                                "filename" to liveCheckpoint.filename,
                                "bytes" to liveCheckpoint.size,
                                "commits" to liveCheckpoint.commits,
                            ),
                        )
                    }
                    ) +
                (
                    if (!stop.happened) {
                        emptyMap()
                    } else {
                        // Said in the result, which the session keeps: a conversation taken up again reads why it stopped.
                        mapOf(
                            "stoppedByPerson" to true,
                            "note" to "The person stopped this turn while the command was running, so it was stopped " +
                                "(TERM, then KILL if it had not ended within $STOP_GRACE_SECONDS seconds). Its output so far is above. " +
                                "Do not run it again unless they ask.",
                        )
                    }
                    ),
        )
    }

    /**
     * Ending a command a person stopped: TERM straight away, and KILL after
     * [STOP_GRACE_SECONDS] if it is still running - on a thread of its own,
     * because the thread that calls this is whoever pressed Stop, and that
     * press should not wait out the grace.
     */
    private class PersonStop {
        @Volatile var happened = false
            private set

        fun stop(client: BoxClient, session: String, execution: String) {
            happened = true
            runCatching { client.signal(session, execution, "TERM") }
            STOPPER.schedule(
                {
                    runCatching {
                        if (client.execution(session, execution, null, 1).status == "running") client.signal(session, execution, "KILL")
                    }
                },
                STOP_GRACE_SECONDS,
                java.util.concurrent.TimeUnit.SECONDS,
            )
        }
    }

    private fun execution(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val wait = args.long("wait_seconds")?.coerceIn(0, MOST_WAIT_SECONDS)
        val seen = held.client.execution(held.row.remoteSessionId, executionOf(args), wait, settings.outputBytes())
        touch(held)
        return answer(executed(held.row, seen))
    }

    private fun output(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val most = settings.outputBytes()
        val stream = args.text("stream") ?: "combined"
        val chunk = held.client.output(
            held.row.remoteSessionId,
            executionOf(args),
            stream,
            args.long("offset")?.coerceAtLeast(0) ?: 0,
            (args.long("limit")?.toInt() ?: most).coerceIn(1, most),
        )
        touch(held)
        return answer(
            mapOf(
                "stream" to stream,
                "offset" to chunk.offset,
                "nextOffset" to chunk.next,
                "status" to chunk.status,
                "text" to chunk.text,
                "note" to "Pass nextOffset as offset to read on. An empty text with a finished status is the end.",
            ),
        )
    }

    /**
     * Refuses a push, or opening a pull request, while the agent still has to
     * ask an advisor first. Read off the command as it was written: a reminder
     * an agent cannot forget, not a fence - a script of its own that pushes is
     * not looked into.
     */
    private fun advised(agent: Agent, sessionId: Long?, written: List<String>) {
        if (written.none { GIT_PUSH_PATTERN.containsMatchIn(it) || PULL_REQUEST_PATTERN.containsMatchIn(it) }) return
        advisors.owed(agent, sessionId, io.mszymanski.orknux.server.agent.AdvisorMoment.BEFORE_PULL_REQUEST)?.let { throw Refused(it) }
    }

    private fun stdin(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val text = args.rawText("text") ?: throw Refused("Say what text to send")
        advised(agent, sessionId, listOf(text))
        val close = args.bool("close") ?: false
        held.client.stdin(held.row.remoteSessionId, executionOf(args), text, close)
        touch(held)
        return answer(mapOf("sent" to text.toByteArray().size, "closed" to close))
    }

    private fun signal(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val signalled = held.client.signal(held.row.remoteSessionId, executionOf(args), args.text("signal") ?: "TERM")
        touch(held)
        return answer(executed(held.row, signalled))
    }

    // ---------------------------------------------------------------- files

    private fun files(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val listing = held.client.files(
            held.row.remoteSessionId,
            args.text("path"),
            args.long("depth")?.toInt(),
            args.text("glob"),
            args.bool("include_hidden") ?: false,
            (args.long("limit")?.toInt() ?: DEFAULT_LIST).coerceIn(1, MOST_LIST),
        )
        touch(held)
        return answer(
            mapOf(
                "path" to listing.path,
                "entries" to listing.entries.map(::entry),
                "truncated" to listing.truncated,
            ),
        )
    }

    private fun read(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val path = args.text("path") ?: throw Refused("Say which file to read")
        val file = held.client.read(held.row.remoteSessionId, path, args.long("start_line")?.toInt(), args.long("end_line")?.toInt())
        touch(held)
        if (!file.text) {
            return answer(
                mapOf(
                    "path" to path,
                    "size" to file.size,
                    "binary" to true,
                    "note" to "This file is not text. $EXPORT with this path takes it out as itself into the session store, " +
                        "under a key you can look at, attach or upload.",
                ),
            )
        }
        val most = settings.outputBytes()
        val whole = String(file.bytes, Charsets.UTF_8)
        val cut = file.bytes.size > most
        return answer(
            buildMap {
                put("path", path)
                put("size", file.size)
                file.lineCount?.let { put("lineCount", it) }
                file.etag?.let { put("etag", it) }
                put("content", if (cut) String(file.bytes, 0, most, Charsets.UTF_8) else whole)
                if (cut) {
                    put("truncated", "Only the first $most bytes are here. Read the rest by start_line and end_line.")
                }
            },
        )
    }

    private fun write(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val path = args.text("path") ?: throw Refused("Say which file to write")
        /*
         * Or a scratchpad's content, by name. A draft written in a scratchpad had
         * no way into a box but to be pasted back through the model whole - an
         * agent zipped one, failed to import the zip, and tried to download it
         * from inside a container that cannot reach this server.
         */
        val fromPad = args.text("from_scratchpad")
        val given = args.rawText("content")
        if (fromPad != null && given != null) throw Refused("Give content or from_scratchpad, not both")
        val bytes = if (fromPad != null) {
            val pad = pads.find(held.conversation, fromPad)
                ?: throw Refused("This conversation has no scratchpad named $fromPad")
            // A scratchpad holding a file keeps it as base64 under its type; text is kept as itself.
            if (pad.contentType.isNullOrBlank()) {
                pad.content.toByteArray()
            } else {
                runCatching { Base64.getDecoder().decode(pad.content.trim()) }.getOrNull()
                    ?: throw Refused("Scratchpad $fromPad does not hold the bytes of a file")
            }
        } else {
            (given ?: throw Refused("Say what to write - content, or from_scratchpad naming a scratchpad; an empty string writes an empty file"))
                .toByteArray()
        }
        val mode = args.text("mode")
        val before = snapshot(held, path)
        val written = held.client.write(held.row.remoteSessionId, path, bytes, mode)
        val kept = kept(held, written.path, before, bytes, mode ?: before?.mode)
        touch(held)
        return answer(mapOf("path" to written.path, "size" to written.size, "etag" to written.etag) + kept)
    }

    private fun edit(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val path = args.text("path") ?: throw Refused("Say which file to edit")
        val edits = parsed(args.path("edits"))
            ?.takeIf { it.isArray && !it.isEmpty }
            ?.values()
            ?.map { one ->
                val startLine = (one.long("start_line") ?: one.long("startLine"))?.toInt()
                val endLine = (one.long("end_line") ?: one.long("endLine"))?.toInt()
                val oldText = one.rawText("old_text") ?: one.rawText("oldText")
                if (oldText == null && startLine == null) {
                    throw Refused("Every edit needs old_text, the text to replace, or start_line, the first line to replace")
                }
                if (endLine != null && startLine == null) throw Refused("end_line needs start_line")
                Edit(
                    oldText = oldText,
                    newText = one.rawText("new_text") ?: one.rawText("newText") ?: "",
                    replaceAll = one.bool("replace_all") ?: one.bool("replaceAll") ?: false,
                    startLine = startLine,
                    endLine = endLine,
                    regex = one.bool("regex") ?: false,
                )
            }
            ?: throw Refused("Give edits: an array of {old_text or start_line and end_line, new_text, replace_all, regex}")
        val before = snapshot(held, path)
        val result = held.client.edit(held.row.remoteSessionId, EditRequest(path, edits))
        val after = before?.let { runCatching { held.client.read(held.row.remoteSessionId, result.path, null, null).bytes }.getOrNull() }
        val kept = kept(held, result.path, before, after, before?.mode)
        touch(held)
        return answer(
            mapOf("path" to result.path, "size" to result.size, "etag" to result.etag, "replacements" to result.replacements) + kept,
        )
    }

    private fun stat(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val found = held.client.stat(held.row.remoteSessionId, args.text("path") ?: "")
        touch(held)
        return answer(entry(found))
    }

    private fun delete(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val path = args.text("path") ?: throw Refused("Say what to delete")
        held.client.delete(held.row.remoteSessionId, path, args.bool("recursive") ?: false)
        touch(held)
        return answer(mapOf("path" to path, "deleted" to true))
    }

    private fun move(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val from = args.text("from") ?: throw Refused("Say what to move: from")
        val to = args.text("to") ?: throw Refused("Say where to move it: to")
        held.client.move(held.row.remoteSessionId, MoveRequest(from, to, args.bool("overwrite") ?: false))
        touch(held)
        return answer(mapOf("from" to from, "to" to to, "moved" to true))
    }

    // ----------------------------------------------------------- undo, redo

    /** What a file held before a change; [bytes] null is a file that was not there. */
    private class Snapshot(val bytes: ByteArray?, val mode: String?)

    /**
     * What a file holds before a change, where the change can be kept for
     * undoing: null when the history is switched off, or the file is not one
     * to keep - a directory, a link, or larger than an agent is handed of a
     * command's output.
     */
    private fun snapshot(held: Held, path: String): Snapshot? {
        if (settings.editUndoSteps() <= 0) return null
        val entry = try {
            held.client.stat(held.row.remoteSessionId, path)
        } catch (failed: BoxCallException) {
            return if (failed.code == FILE_NOT_FOUND) Snapshot(null, null) else null
        }
        if (entry.type != "file" || (entry.size ?: 0) > settings.outputBytes()) return null
        val file = runCatching { held.client.read(held.row.remoteSessionId, path, null, null) }.getOrNull() ?: return null
        return Snapshot(file.bytes, entry.mode?.takeIf { MODE.matches(it) })
    }

    /** Keeps the change for orkbox_undo where it can be, and says so in the answer where it cannot. */
    private fun kept(held: Held, path: String, before: Snapshot?, after: ByteArray?, afterMode: String?): Map<String, Any> {
        val session = held.row
        val steps = settings.editUndoSteps()
        if (steps <= 0) return emptyMap()
        val most = settings.outputBytes()
        if (before == null || after == null || after.size > most) {
            history.changedUnrecorded(session)
            return mapOf("undo" to "This change cannot be taken back with orkbox_undo: the file is not a plain file of at most $most bytes.")
        }
        history.record(
            session,
            BoxEditHistory.Change(path, before.bytes, before.mode, after, afterMode?.takeIf { MODE.matches(it) }),
            steps,
            Duration.ofSeconds(settings.localMaxTtlSeconds().toLong()),
        )
        return emptyMap()
    }

    /** What the file holds now; null is not there. */
    private fun current(held: Held, path: String): ByteArray? = try {
        held.client.read(held.row.remoteSessionId, path, null, null).bytes
    } catch (failed: BoxCallException) {
        if (failed.code == FILE_NOT_FOUND) null else throw failed
    }

    /** Makes the file hold [bytes], or removes it where [bytes] is null. */
    private fun restore(held: Held, path: String, bytes: ByteArray?, mode: String?) {
        if (bytes == null) {
            held.client.delete(held.row.remoteSessionId, path, false)
        } else {
            held.client.write(held.row.remoteSessionId, path, bytes, mode)
        }
    }

    /**
     * Takes back ([undoing]) or puts again up to `steps` changes, newest
     * first. Each is checked against the file first: one that no longer holds
     * what the step expects - a command, a move or another write got there
     * since - is not clobbered. That step is dropped, since it can never apply
     * cleanly again, and the call stops there.
     */
    private fun step(agent: Agent, args: JsonNode, sessionId: Long?, undoing: Boolean): String {
        val held = held(agent, args, sessionId)
        val session = held.row
        val verb = if (undoing) "undo" else "redo"
        if (!held.row.open) throw Refused("Session ${held.row.id} is closed, and what could be undone in it went with it", "session_closed")
        if (settings.editUndoSteps() <= 0) {
            throw Refused("Box edits are not kept for undoing on this installation: Box edit undo steps is 0 in Admin Settings", "undo_off")
        }
        val steps = (args.long("steps") ?: 1).coerceIn(1, MAX_BOX_EDIT_UNDO_STEPS.toLong()).toInt()
        val done = ArrayList<Map<String, Any?>>()
        var stopped: String? = null
        history.using(session) { stacks ->
            val from = if (undoing) stacks.undo else stacks.redo
            val onto = if (undoing) stacks.redo else stacks.undo
            for (i in 0 until steps) {
                val change = from.removeLastOrNull() ?: break
                val expected = if (undoing) change.after else change.before
                val now = current(held, change.path)
                val unchanged = if (expected == null) now == null else now != null && now.contentEquals(expected)
                if (!unchanged) {
                    stopped = "${change.path} has changed since (by a command, a move or another tool), so it was left " +
                        "as it is and that step dropped from the history. Read the file and edit it instead."
                    break
                }
                if (undoing) {
                    restore(held, change.path, change.before, change.beforeMode)
                } else {
                    restore(held, change.path, change.after, change.afterMode)
                }
                onto.addLast(change)
                done += mapOf(
                    "path" to change.path,
                    "now" to when {
                        undoing && change.before == null -> "removed, as it did not exist before"
                        !undoing && change.before == null -> "created again"
                        else -> "restored"
                    },
                )
            }
        }
        touch(held)
        if (done.isEmpty()) {
            stopped?.let { throw Refused(it, "file_changed") }
            throw Refused("There is nothing to $verb in session ${held.row.id}", "nothing_to_$verb")
        }
        val (left, ahead) = history.depth(session)
        return answer(
            buildMap {
                put(if (undoing) "undone" else "redone", done)
                put("canUndo", left)
                put("canRedo", ahead)
                stopped?.let { put("stopped", it) }
            },
        )
    }

    /**
     * A search of the whole workspace, made one top-level entry at a time.
     *
     * orkbox 0.1.0 hands ripgrep no path when asked to search the workspace
     * root, and ripgrep given no path reads stdin whenever stdin is not a
     * terminal - which under `docker exec` and a ProcessBuilder it never is - so
     * a root search on any runtime with `rg` came back empty while the same
     * search under a folder found everything. Naming each top-level entry
     * gives ripgrep a path every time. Hidden entries are skipped, as ripgrep
     * skips them itself. Fixed in orkbox after 0.1.0; this stays while the pin
     * and any remote box may still be on 0.1.0.
     */
    private fun searchWorkspace(client: BoxClient, id: String, request: SearchRequest): SearchResult {
        val top = client.files(id, null, 1, null, false, 1000)
        val matches = ArrayList<SearchMatch>()
        var truncated = top.truncated
        for (entry in top.entries) {
            if (entry.path.substringAfterLast('/').startsWith('.')) continue
            if (entry.type != "file" && entry.type != "directory") continue
            val left = request.maxResults - matches.size
            if (left <= 0) {
                truncated = true
                break
            }
            val part = client.search(id, request.copy(path = entry.path, maxResults = left))
            matches += part.matches
            if (part.truncated) truncated = true
        }
        return SearchResult(matches, truncated)
    }

    private fun search(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val pattern = args.rawText("pattern")?.takeIf { it.isNotEmpty() } ?: throw Refused("Say what to search for: pattern")
        val request = SearchRequest(
            pattern = pattern,
            regex = args.bool("regex") ?: false,
            path = args.text("path"),
            glob = args.text("glob"),
            caseSensitive = args.bool("case_sensitive") ?: true,
            contextLines = args.long("context_lines")?.toInt()?.coerceIn(0, 20) ?: 0,
            maxResults = args.long("max_results")?.toInt()?.coerceIn(1, 10_000) ?: 200,
        )
        val found = if (request.path.isNullOrBlank() || request.path!!.trim().trim('/', '.').isEmpty()) {
            searchWorkspace(held.client, held.row.remoteSessionId, request)
        } else {
            held.client.search(held.row.remoteSessionId, request)
        }
        touch(held)
        return answer(
            mapOf(
                "matches" to found.matches.map { match ->
                    buildMap {
                        put("path", match.path)
                        put("line", match.line)
                        put("column", match.column)
                        put("text", match.text)
                        if (match.before.isNotEmpty()) put("before", match.before)
                        if (match.after.isNotEmpty()) put("after", match.after)
                    }
                },
                "truncated" to found.truncated,
            ),
        )
    }

    private fun log(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val since = args.long("since")?.coerceAtLeast(0) ?: 0
        val page = held.client.logs(
            held.row.remoteSessionId,
            since,
            (args.long("limit")?.toInt() ?: DEFAULT_LOG).coerceIn(1, MOST_LOG),
            args.strings("types")?.takeIf { it.isNotEmpty() }?.toSet(),
        )
        touch(held)
        return answer(
            mapOf(
                "events" to page.events.map { event ->
                    mapOf("seq" to event.seq, "at" to event.at, "type" to event.type, "data" to mapper.readTree(event.data))
                },
                "nextSeq" to page.nextSeq,
            ),
        )
    }

    // ------------------------------------------------------------- archives

    private fun export(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val conversation = held.conversation
        val path = args.text("path")
        /*
         * One file goes out as itself. A picture curled into a box came out as a
         * .tar.gz of one entry, which nothing that looks at, attaches or uploads
         * a file can read - so a file made in a box could only be described.
         */
        if (path != null && path.trim().trim('/', '.').isNotEmpty()) {
            val entry = held.client.stat(held.row.remoteSessionId, path)
            if (entry.type == "file") return exportFile(held, path, entry.size, args.text("key"))
        }
        val key = args.text("key") ?: "box.${held.row.id}.archive"
        /*
         * Bounded by what the store would keep, and while it is read: it used to
         * be read whole, copied again as base64, and only then refused by the
         * store for its size. One limit, the store's, rather than a second
         * number for the same thing.
         */
        val bytes = try {
            held.client.exportArchive(held.row.remoteSessionId, path, store.mostBinaryBytes())
        } catch (tooLarge: BoxArchiveTooLargeException) {
            throw Refused(tooLarge.message ?: "The archive is too large to keep")
        }
        touch(held)
        store.put(conversation, key, mapper.writeValueAsString(Base64.getEncoder().encodeToString(bytes)), StoredKind(ARCHIVE_TYPE, true))
            ?.let { throw Refused("The archive could not be kept: $it") }
        return answer(
            mapOf(
                "key" to key,
                "bytes" to bytes.size,
                "contentType" to ARCHIVE_TYPE,
                "note" to "A .tar.gz of ${path ?: "the workspace"}. Hand the key to a tool that takes a file, or to $IMPORT.",
            ),
        )
    }

    /**
     * One file into the store as itself: its bytes, and what they are by their
     * magic and then by its name. Text is kept as text and anything else as
     * base64, as the store's rule says. Bounded by the store's limit, as an
     * archive is, and asked of the size the box reports before anything is read.
     */
    private fun exportFile(held: Held, path: String, size: Long?, asked: String?): String {
        val most = store.mostBinaryBytes()
        fun tooLarge(bytes: Long) = Refused(
            "$path is ${kilobytes(bytes)} KB, more than ${kilobytes(most)} KB, which is the most a value in this " +
                "conversation's store holds, so it was not kept",
        )
        if (size != null && size > most) throw tooLarge(size)
        val file = held.client.read(held.row.remoteSessionId, path, null, null)
        touch(held)
        if (file.bytes.size > most) throw tooLarge(file.bytes.size.toLong())
        val name = path.trimEnd('/').substringAfterLast('/')
        val key = asked ?: "box.${held.row.id}.$name".take(MOST_KEY)
        val sniffed = StoredTypes.typeOf(file.bytes, name)
        val text = (sniffed == null || StoredTypes.isText(sniffed)) && StoredTypes.readsAsText(file.bytes)
        val type = sniffed ?: if (text) "text/plain" else "application/octet-stream"
        val value = if (text) String(file.bytes, Charsets.UTF_8) else Base64.getEncoder().encodeToString(file.bytes)
        store.put(held.conversation, key, mapper.writeValueAsString(value), StoredKind(type, !text))
            ?.let { throw Refused("$path could not be kept: $it") }
        return answer(
            mapOf(
                "key" to key,
                "bytes" to file.bytes.size,
                "contentType" to type,
                "note" to "$path as itself, not an archive. Hand the key to a tool that takes a file" +
                    (if (type.startsWith("image/")) ", or to ${AgentTools.VIEW_TOOL.name} to look at it." else "."),
            ),
        )
    }

    /** Whole kilobytes, rounded down as the archive's refusal rounds them. */
    private fun kilobytes(bytes: Long) = bytes / 1024

    /**
     * What the store holds, put into a box: an archive unpacked, anything else
     * written as one file.
     *
     * A file that is not an archive used to be refused - text outright, and
     * anything else read as a tar that was not one. So a 176 MB CSV somebody
     * sent over Slack, kept as text because it is text, had no way into a box
     * at all, and the agent tried to read it whole through its own answer
     * instead, which no limit could ever let through.
     */
    private fun import(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val key = args.text("key") ?: throw Refused("Say which key holds the file")
        if (!store.has(held.conversation, key)) {
            throw Refused(store.nothingUnder(held.conversation, key, "This conversation holds nothing under $key"))
        }
        val kind = store.kindOf(held.conversation, key)
        val size = store.sizeOf(held.conversation, key) ?: 0L
        return try {
            memory.holding(size, key) { imported(held, key, kind, args) }
        } catch (refused: io.mszymanski.orknux.workflow.script.GuestMemory.Refused) {
            throw Refused(refused.message)
        }
    }

    private fun imported(held: Held, key: String, kind: io.mszymanski.orknux.workflow.script.StoredKind?, args: JsonNode): String {
        val bytes = store.content(held.conversation, key)?.bytes()
            ?: throw Refused("$key does not hold the bytes of a file")
        val path = args.text("path")
        val named = args.text("name")
        val zipped = BoxArchives.isZip(bytes)
        if (named == null && (kind == null || kind.binary) && (zipped || BoxArchives.isTar(bytes))) {
            held.client.importArchive(held.row.remoteSessionId, path, if (zipped) BoxArchives.zipToTar(bytes) else bytes)
            touch(held)
            return answer(
                mapOf(
                    "key" to key,
                    "format" to if (zipped) "zip" else "tar",
                    "bytes" to bytes.size,
                    "unpackedInto" to (path ?: "the workspace root"),
                ),
            )
        }
        val file = named ?: BoxArchives.fileNameFor(key, kind?.contentType)
        if (file.contains('/') || file.contains('\\') || file == "." || file == "..") {
            throw Refused("name is a file name, not a path - give the directory as path")
        }
        val target = path?.trimEnd('/')?.takeIf { it.isNotEmpty() }?.let { "$it/$file" } ?: file
        val before = snapshot(held, target)
        val written = held.client.write(held.row.remoteSessionId, target, bytes, null)
        val kept = kept(held, written.path, before, bytes, before?.mode)
        touch(held)
        return answer(mapOf("key" to key, "path" to written.path, "size" to written.size, "etag" to written.etag) + kept)
    }

    /**
     * A saved artifact put into a box: as a file, or unpacked when it is an archive.
     *
     * A box cannot reach this server's addresses, so an artifact's link is no use
     * inside one - an agent spent most of an hour trying to download one from a
     * container. The server reads the bytes and hands them over. Only the
     * agent's own workspace's artifacts.
     */
    private fun fetchArtifact(agent: Agent, args: JsonNode, sessionId: Long?): String {
        val held = held(agent, args, sessionId)
        val named = args.text("artifact") ?: args.long("artifact")?.toString()
            ?: throw Refused("Say which artifact: its number, as save_artifact answered or its link ends")
        val id = ARTIFACT_NUMBER.find(named.trim().trimEnd('/'))?.groupValues?.get(1)?.toLongOrNull()
            ?: throw Refused("$named is not an artifact number or link")
        val artifact = artifacts.findByIdOrNull(id)?.takeIf { it.workspaceId == agent.workspaceId }
            ?: throw Refused("This workspace has no artifact $id")
        val bytes = attachments.open(artifact.location).use { it.readAllBytes() }
        if (args.bool("unpack") == true) {
            val zipped = BoxArchives.isZip(bytes)
            val directory = args.text("path")
            held.client.importArchive(held.row.remoteSessionId, directory, if (zipped) BoxArchives.zipToTar(bytes) else bytes)
            touch(held)
            return answer(
                mapOf(
                    "artifact" to id,
                    "name" to artifact.name,
                    "format" to if (zipped) "zip" else "tar",
                    "bytes" to bytes.size,
                    "unpackedInto" to (directory ?: "the workspace root"),
                ),
            )
        }
        val path = args.text("path") ?: artifact.name
        val before = snapshot(held, path)
        val written = held.client.write(held.row.remoteSessionId, path, bytes, null)
        val kept = kept(held, written.path, before, bytes, before?.mode)
        touch(held)
        return answer(mapOf("artifact" to id, "name" to artifact.name, "path" to written.path, "size" to written.size) + kept)
    }

    // -------------------------------------------------------------- sessions

    /**
     * What a call hands its command from the workspace's variables: the
     * environment, the secrets among it by id, and the names the call itself
     * asked for - what the answer lists, rather than every recipe slot again.
     */
    private class Handed(val env: Map<String, String>, val secrets: Map<String, String>, val named: Set<String> = env.keys)

    /**
     * The `secrets` and `values` a call names, resolved here from the
     * variables this agent may use - refused whole if one is not, so a command
     * never starts with half its credentials. Each becomes an environment
     * variable of its own name.
     */
    private fun handed(agent: Agent, args: JsonNode, boxRef: String): Handed {
        val asked = asked(agent, args)
        // And every recipe slot the agent's settings fill, on every command: the recipe says $GIT_TOKEN and means it.
        // What the call named wins where both set one name.
        val (slotEnv, slotSecrets) = recipeVariables.handed(agent, boxRef)
        if (slotEnv.isEmpty()) return asked
        return Handed(env = slotEnv + asked.env, secrets = slotSecrets + asked.secrets, named = asked.env.keys)
    }

    /** The `secrets` and `values` the call itself names; see [handed]. */
    private fun asked(agent: Agent, args: JsonNode): Handed {
        val secretNames = args.strings("secrets").orEmpty().filter { it.isNotBlank() }
        val valueNames = args.strings("values").orEmpty().filter { it.isNotBlank() }
        if (secretNames.isEmpty() && valueNames.isEmpty()) return Handed(emptyMap(), emptyMap())
        val (heldSecrets, heldValues) = try {
            variableTools.secrets(agent, secretNames) to variableTools.values(agent, valueNames)
        } catch (refused: io.mszymanski.orknux.server.variable.VariableTools.Refused) {
            throw Refused(refused.message)
        }
        val unset = (heldSecrets + heldValues).filter { it.value == null }
        if (unset.isNotEmpty()) throw Refused("No value is set for " + unset.joinToString(", ") { it.name })
        val named = heldValues.associate { it.name to it.value.orEmpty() } + heldSecrets.associate { it.name to it.value.orEmpty() }
        return Handed(env = withUpperCase(named), secrets = heldSecrets.associate { it.id.toString() to it.value.orEmpty() })
    }

    /**
     * Each name as it is spelled, and upper-cased beside it.
     *
     * Environment variables are upper-case by habit and case-sensitive in
     * fact: a model handed `github_token` read `$GITHUB_TOKEN`, found it empty,
     * and spent a dozen rounds deciding the token was bad. An upper-cased
     * copy is set where the name is not already upper-case and nothing else
     * claims it.
     */
    private fun withUpperCase(named: Map<String, String>): Map<String, String> {
        val upper = named.entries
            .map { (name, value) -> name.uppercase() to value }
            .filter { (alias, _) -> alias !in named && ENVIRONMENT_NAME.matches(alias) }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size == 1 }
            .mapValues { it.value.single() }
        return named + upper
    }

    /** [conversation] is the caller's, which is not [row]'s where the session was opened elsewhere in the family. */
    private class Held(val row: BoxSession, val client: BoxClient, val conversation: Long)

    /**
     * The session a call names, if it is this conversation's and its box is
     * still one this agent may use.
     */
    private fun held(agent: Agent, args: JsonNode, sessionId: Long?): Held {
        val conversation = sessionId ?: throw Refused("This call has no conversation, so it has no box sessions")
        val handle = args.long("session") ?: throw Refused("Say which session: the number orkbox_open answered with")
        val row = sessions.findByIdOrNull(handle)
            ?.takeIf { it.llmSessionId == conversation || it.llmSessionId in family.of(conversation) }
            ?: throw Refused("This conversation has no box session $handle. orkbox_sessions lists the ones it has.")
        return Held(row, clientFor(agent, row), conversation)
    }

    private fun clientFor(agent: Agent, row: BoxSession): BoxClient {
        val box = boxes.byId(row.boxRef) ?: throw Refused("Box ${row.boxName} is no longer configured")
        if (!boxes.mayUseSession(agent, box, row.agentId)) throw Refused("You may no longer use box ${row.boxName}")
        return boxes.client(box)
    }

    /**
     * Marks the session used, and copies what its log gained into this side's
     * record of it - so a conversation can still show what was run after the
     * box has forgotten the session. A copy that fails fails quietly: the call
     * that ran is the agent's answer, and the next call copies again.
     */
    private fun touch(held: Held) {
        held.row.lastUsedAt = OffsetDateTime.now()
        sessions.save(held.row)
        sessionLog.recordQuietly(held.row, held.client)
    }

    private fun remember(row: BoxSession, status: String) {
        row.status = status
        if (status !in OPEN_STATUSES && row.closedAt == null) row.closedAt = OffsetDateTime.now()
        if (status !in OPEN_STATUSES) {
            exposed.closed(row)
            history.forget(row)
            holders.forget(row)
        }
        row.lastUsedAt = OffsetDateTime.now()
        sessions.save(row)
    }

    /**
     * Persists a live handover checkpoint while the box is still running after a
     * `git commit` succeeds or a `git push` fails/cannot be verified (issue #107),
     * so a mid-task server or box restart can recover the exact commit.
     */
    private fun maybeCheckpointLive(
        row: BoxSession,
        client: BoxClient,
        commandLine: String?,
        ran: ExecutionDto,
        pushVerification: Map<String, Any?>?,
    ): TaskBoxSessions.HandoverCheckpoint? {
        if (commandLine == null || ran.status == "running" || ran.status == "timed_out") return null
        val committed = GIT_COMMIT_PATTERN.containsMatchIn(commandLine) && ran.exitCode == 0
        val failedPush = GIT_PUSH_PATTERN.containsMatchIn(commandLine) &&
            (ran.exitCode != 0 || pushVerification?.get("verified") == false)
        if (!committed && !failedPush) return null
        return runCatching { taskBoxSessions.checkpointLive(row, client) }.getOrNull()
    }

    /**
     * After a `git push` that exited 0, verifies both that stdout/stderr did not
     * contain a fatal auth/push rejection error and that the actual destination
     * remote and refspec(s) advertise the expected source commit SHA (issue #107).
     */
    private fun verifyGitPush(
        row: BoxSession,
        client: BoxClient,
        commandLine: String?,
        cwd: String?,
        ran: ExecutionDto,
    ): Map<String, Any?>? {
        if (commandLine == null || !GIT_PUSH_PATTERN.containsMatchIn(commandLine)) return null
        if (ran.status == "running" || ran.status == "timed_out" || ran.exitCode != 0) return null
        val parsed = parseGitPushTargets(commandLine) ?: return null
        if (parsed.dryRun) return null
        val combined = buildString {
            ran.stdout?.let { append(it).append('\n') }
            ran.stderr?.let { append(it) }
        }
        val errorMatch = GIT_PUSH_ERROR_PATTERN.find(combined)
        if (errorMatch != null) {
            return mapOf(
                "verified" to false,
                "reason" to "git push exited 0 but printed an error (${errorMatch.value.trim()})",
            )
        }
        if (parsed.unsupportedReason != null) {
            return mapOf(
                "verified" to false,
                "reason" to parsed.unsupportedReason,
            )
        }
        val targets = parsed.refspecs.ifEmpty { listOf(PushRefspec(src = null, dst = null)) }
        var lastVerified: Map<String, Any?>? = null
        for (spec in targets) {
            val check = runCatching {
                client.execute(
                    row.remoteSessionId,
                    ExecuteRequest(
                        argv = listOf("sh", "-c", GIT_PUSH_VERIFY_SCRIPT),
                        cwd = cwd,
                        env = buildMap {
                            put("GIT_TERMINAL_PROMPT", "0")
                            parsed.remote?.let { put("ORKNUX_PUSH_REMOTE", it) }
                            spec.src?.let { put("ORKNUX_PUSH_SRC", it) }
                            spec.dst?.let { put("ORKNUX_PUSH_DST", it) }
                        },
                        timeoutSeconds = 15L,
                        wait = true,
                        waitSeconds = 15L,
                        maxOutputBytes = 16_384,
                    ),
                )
            }.getOrNull() ?: return mapOf(
                "verified" to false,
                "reason" to "could not run remote SHA verification after git push",
            )
            val fields = check.stdout.orEmpty().lines()
                .mapNotNull { line ->
                    val idx = line.indexOf('=')
                    if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                }
                .toMap()
            val expectedSha = fields["expected_sha"].orEmpty()
            val dstRef = fields["dst_ref"].orEmpty()
            val remote = fields["remote"].orEmpty()
            val remoteSha = fields["remote_sha"].orEmpty()
            if (expectedSha.length != 40 || dstRef.isEmpty() || remote.isEmpty()) {
                return mapOf(
                    "verified" to false,
                    "remote" to remote.ifEmpty { null },
                    "ref" to dstRef.ifEmpty { null },
                    "reason" to "could not establish destination remote/ref and source commit SHA for push verification (remote=$remote, ref=$dstRef, sha=$expectedSha)",
                )
            }
            if (remoteSha != expectedSha) {
                return mapOf(
                    "verified" to false,
                    "commit" to expectedSha,
                    "ref" to dstRef,
                    "branch" to dstRef.removePrefix("refs/heads/"),
                    "remote" to remote,
                    "remoteCommit" to remoteSha.ifEmpty { null },
                    "reason" to "expected commit $expectedSha on $remote $dstRef, but remote has ${remoteSha.ifEmpty { "nothing" }}",
                )
            }
            lastVerified = mapOf(
                "verified" to true,
                "commit" to expectedSha,
                "ref" to dstRef,
                "branch" to dstRef.removePrefix("refs/heads/"),
                "remote" to remote,
            )
        }
        return lastVerified
    }

    private data class PushRefspec(val src: String?, val dst: String?)
    private data class ParsedGitPush(
        val remote: String?,
        val refspecs: List<PushRefspec>,
        val dryRun: Boolean = false,
        val unsupportedReason: String? = null,
    )

    /** Parses the explicit destination remote and refspec(s) from the `git ... push` segment of [commandLine]. */
    private fun parseGitPushTargets(commandLine: String): ParsedGitPush? {
        val match = GIT_PUSH_PATTERN.find(commandLine) ?: return null
        val tail = commandLine.substring(match.range.last + 1)
            .split(Regex("""[;\n|&]"""), limit = 2)
            .first()
            .trim()
        val tokens = splitShellTokens(tail)
        var remote: String? = null
        val refspecs = mutableListOf<PushRefspec>()
        var dryRun = false
        var unsupported: String? = null
        var i = 0
        var afterDoubleDash = false
        while (i < tokens.size) {
            val tok = tokens[i]
            if (!afterDoubleDash && tok == "--") {
                afterDoubleDash = true
                i++
                continue
            }
            if (!afterDoubleDash && tok.startsWith("-")) {
                when {
                    tok == "-n" || tok == "--dry-run" -> dryRun = true
                    tok == "--all" || tok == "--branches" || tok == "--mirror" || tok == "--tags" || tok == "-d" || tok == "--delete" ->
                        unsupported = "cannot deterministically verify non-single-ref push flag '$tok'"
                    tok.startsWith("--repo=") -> remote = tok.substringAfter("--repo=").ifBlank { null }
                    tok == "--repo" -> {
                        remote = tokens.getOrNull(i + 1)
                        i++
                    }
                    tok == "-o" || tok == "--push-option" || tok == "--receive-pack" || tok == "--exec" || tok == "--signed" || tok == "--force-with-lease" || tok == "--force-if-includes" -> {
                        if (tok == "-o" || tok == "--push-option" || tok == "--receive-pack" || tok == "--exec") i++
                    }
                }
                i++
                continue
            }
            if (remote == null) {
                remote = tok
            } else {
                val cleaned = tok.removePrefix("+")
                if (cleaned.contains(':')) {
                    val src = cleaned.substringBefore(':').ifBlank { null }
                    val dst = cleaned.substringAfter(':').ifBlank { null }
                    if (src == null || dst == null) {
                        unsupported = "cannot verify deletion or empty refspec '$tok'"
                    } else {
                        refspecs += PushRefspec(src = src, dst = dst)
                    }
                } else {
                    refspecs += PushRefspec(src = cleaned, dst = cleaned)
                }
            }
            i++
        }
        return ParsedGitPush(remote = remote, refspecs = refspecs, dryRun = dryRun, unsupportedReason = unsupported)
    }

    private fun splitShellTokens(text: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var escaped = false
        for (ch in text) {
            if (escaped) {
                cur.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\' && quote != '\'') {
                escaped = true
                continue
            }
            if (quote != null) {
                if (ch == quote) quote = null else cur.append(ch)
                continue
            }
            when (ch) {
                '\'', '"' -> quote = ch
                ' ', '\t' -> if (cur.isNotEmpty()) {
                    out += cur.toString()
                    cur.setLength(0)
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    private fun described(row: BoxSession, live: SessionDto?): Map<String, Any?> = buildMap {
        put("session", row.id)
        put("box", row.boxName)
        put("openedBy", row.agentName)
        put("status", live?.status ?: row.status)
        live?.let { session ->
            put("runtime", session.runtime)
            session.image?.let { put("image", it) }
            session.workdir?.let { put("workdir", it) }
            put("network", session.network)
            put("expiresAt", session.expiresAt)
            put("idleTimeoutSeconds", session.idleTimeoutSeconds)
            session.failure?.let { put("failure", it) }
            put("commandsRun", session.executions.total)
            put("commandsRunning", session.executions.running)
        }
        put("openedAt", row.createdAt.toString())
        put("url", linkOf(row))
    }

    /**
     * The conversation's page with this session open, where a person can
     * watch its commands as they run. Absolute, because it is handed to a
     * model that pastes it somewhere with no address of its own.
     */
    private fun linkOf(row: BoxSession): String =
        address.base().ifEmpty { "http://localhost:5173" } +
            "/workspace/${row.workspaceId}/sessions/${row.llmSessionId}?box=${row.id}"

    private fun executed(row: BoxSession, ran: ExecutionDto): Map<String, Any?> = buildMap {
        put("session", row.id)
        put("execution", ran.id)
        put("status", ran.status)
        ran.exitCode?.let { put("exitCode", it) }
        ran.signal?.let { put("signal", it) }
        ran.durationMs?.let { put("durationMs", it) }
        put("cwd", ran.cwd)
        ran.stdout?.let { put("stdout", it) }
        ran.stderr?.let { put("stderr", it) }
        put("stdoutBytes", ran.stdoutBytes)
        put("stderrBytes", ran.stderrBytes)
        if (ran.truncated == true) {
            put(
                "truncated",
                "The output was longer than you are handed at once, so its middle was cut and a line says how much. " +
                    "Read all of it with orkbox_output.",
            )
        }
        if (ran.status == "running") {
            put(
                "note",
                "Still running. Call orkbox_execution with wait_seconds to wait for it, orkbox_output to read what it has " +
                    "printed so far, or orkbox_signal to stop it.",
            )
        } else if (ran.status == "timed_out") {
            put("note", "It ran past its timeout and was stopped. Give timeout_seconds to allow longer.")
        }
    }

    private fun entry(found: FileEntry): Map<String, Any?> = buildMap {
        put("path", found.path)
        put("type", found.type)
        found.size?.let { put("size", it) }
        found.mode?.let { put("mode", it) }
        found.modifiedAt?.let { put("modifiedAt", it) }
        found.target?.let { put("target", it) }
    }

    private fun executionOf(args: JsonNode): String =
        args.text("execution") ?: throw Refused("Say which execution: the id orkbox_exec answered with")

    // ------------------------------------------------------------ arguments

    /** A value a model may have sent as JSON or as JSON in a string. */
    private fun parsed(node: JsonNode): JsonNode? = when {
        node.isMissingNode || node.isNull -> null
        node.isString -> runCatching { mapper.readTree(node.stringValue()) }.getOrNull()
        else -> node
    }

    private fun JsonNode.rawText(name: String): String? = path(name).let {
        when {
            it.isString -> it.stringValue()
            it.isNumber || it.isBoolean -> it.toString()
            else -> null
        }
    }

    private fun JsonNode.text(name: String): String? = rawText(name)?.trim()?.ifEmpty { null }

    private fun JsonNode.long(name: String): Long? = path(name).let {
        when {
            it.isNumber -> it.asLong()
            it.isString -> it.stringValue().trim().toDoubleOrNull()?.toLong()
            else -> null
        }
    }

    private fun JsonNode.bool(name: String): Boolean? = path(name).let {
        when {
            it.isBoolean -> it.asBoolean()
            it.isString -> it.stringValue().trim().lowercase().toBooleanStrictOrNull()
            else -> null
        }
    }

    private fun JsonNode.strings(name: String): List<String>? {
        val node = path(name)
        if (node.isString && !node.stringValue().trim().startsWith("[")) {
            return node.stringValue().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        return parsed(node)?.takeIf { it.isArray }?.values()?.mapNotNull { one ->
            if (one.isString) one.stringValue() else if (one.isNumber) one.toString() else null
        }
    }

    private fun JsonNode.stringMap(name: String): Map<String, String>? =
        parsed(path(name))?.takeIf { it.isObject }?.properties()?.associate { (key, value) ->
            key to (if (value.isString) value.stringValue() else value.toString())
        }

    private fun answer(value: Any): String = mapper.writeValueAsString(value)

    private fun refuse(why: String?, code: String? = null): String =
        mapper.writeValueAsString(buildMap {
            put("error", why ?: "That could not be done")
            code?.let { put("code", it) }
        })

    /** Something this side refuses before a box is asked. */
    internal class Refused(override val message: String, val code: String? = null) : RuntimeException(message)

    companion object {
        private val log = LoggerFactory.getLogger(BoxTools::class.java)

        /** How long a command a person stopped is given after TERM before it is killed. */
        const val STOP_GRACE_SECONDS = 3L

        /** Where the KILL after a stop's grace waits; a daemon, so it never holds the server up. */
        private val STOPPER: java.util.concurrent.ScheduledExecutorService =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "orkbox-stop").apply { isDaemon = true }
            }

        const val LIST = "orkbox_list"
        const val RECIPES = "orkbox_recipes"
        const val RECIPE = "orkbox_recipe"
        const val OPEN = "orkbox_open"

        /** The sessions read on Orknux's own chat and task pages, whose call lines draw the Watch link themselves. */
        val PAGES_DRAWING_CALLS = setOf("chat", "task")
        const val SESSIONS = "orkbox_sessions"
        const val CLOSE = "orkbox_close"
        const val EXTEND = "orkbox_extend"
        const val EXEC = "orkbox_exec"
        const val EXECUTION = "orkbox_execution"
        const val OUTPUT = "orkbox_output"
        const val STDIN = "orkbox_stdin"
        const val SIGNAL = "orkbox_signal"
        const val FILES = "orkbox_files"
        const val READ = "orkbox_read"
        const val WRITE = "orkbox_write"
        const val EDIT = "orkbox_edit"
        const val STAT = "orkbox_stat"
        const val DELETE = "orkbox_delete"
        const val MOVE = "orkbox_move"
        const val SEARCH = "orkbox_search"
        const val LOG = "orkbox_log"
        const val EXPORT = "orkbox_export"
        const val IMPORT = "orkbox_import"

        /** The longest key the store takes. */
        private const val MOST_KEY = 200
        const val FETCH_ARTIFACT = "orkbox_fetch_artifact"
        const val EXPOSE = "orkbox_expose"
        const val PORTS = "orkbox_ports"

        /** The number an artifact is addressed by: alone, or at the end of its link. */
        private val ARTIFACT_NUMBER = Regex("(\\d+)$")
        const val UNDO = "orkbox_undo"
        const val REDO = "orkbox_redo"

        private const val FILE_NOT_FOUND = "file_not_found"

        /** A mode orkbox's write takes; anything else a runtime reports is not handed back to it. */
        private val MODE = Regex("[0-7]{3,4}")

        /** Matches a shell invocation containing `git ... push` so exit-0 pushes are verified against the remote. */
        private val GIT_PUSH_PATTERN = Regex("""(^|[;&|\s])git(\s+-[^\s]+(\s+[^\s]+)?)*\s+push(\s|$)""")

        /** Opening a pull request from a command: GitHub's and GitLab's own clients. */
        private val PULL_REQUEST_PATTERN = Regex("""(^|[;&|\s])(gh\s+pr|glab\s+mr)\s+create(\s|$)""")

        /** Matches a shell invocation containing `git ... commit` so live checkpoints are persisted while the box is up. */
        private val GIT_COMMIT_PATTERN = Regex("""(^|[;&|\s])git(\s+-[^\s]+(\s+[^\s]+)?)*\s+commit(\s|$)""")

        /** Fatal git push / authentication failure markers that must never be treated as push success even on exit 0. */
        private val GIT_PUSH_ERROR_PATTERN = Regex(
            """(?i)(fatal:|authentication failed|could not read from remote repository|permission denied|!\s*\[(?:remote )?rejected\]|failed to push some refs|error:\s*failed to push)""",
        )

        /** Resolves expected source SHA, destination remote, destination ref, and remote SHA without prompting. */
        private val GIT_PUSH_VERIFY_SCRIPT = """
            branch=${'$'}(git symbolic-ref --short -q HEAD 2>/dev/null || true)
            src="${'$'}{ORKNUX_PUSH_SRC:-HEAD}"
            expected_sha=${'$'}(git rev-parse --verify "${'$'}{src}^{commit}" 2>/dev/null || true)
            remote="${'$'}{ORKNUX_PUSH_REMOTE:-}"
            if [ -z "${'$'}remote" ] && [ -n "${'$'}branch" ]; then
              remote=${'$'}(git config "branch.${'$'}branch.pushRemote" 2>/dev/null || git config remote.pushDefault 2>/dev/null || git config "branch.${'$'}branch.remote" 2>/dev/null || true)
            fi
            if [ -z "${'$'}remote" ]; then
              remote="origin"
            fi
            dst="${'$'}{ORKNUX_PUSH_DST:-${'$'}branch}"
            dst_ref=""
            if [ -n "${'$'}dst" ]; then
              case "${'$'}dst" in
                refs/*) dst_ref="${'$'}dst" ;;
                HEAD) [ -n "${'$'}branch" ] && dst_ref="refs/heads/${'$'}branch" ;;
                *) dst_ref="refs/heads/${'$'}dst" ;;
              esac
            fi
            remote_sha=""
            push_target=""
            if [ -n "${'$'}remote" ] && [ -n "${'$'}dst_ref" ]; then
              push_target=${'$'}(git remote get-url --push "${'$'}remote" 2>/dev/null || true)
              if [ -z "${'$'}push_target" ]; then
                case "${'$'}remote" in
                  *://*|/*|./*|../*|*:*/*) push_target="${'$'}remote" ;;
                esac
              fi
              if [ -n "${'$'}push_target" ]; then
                remote_sha=${'$'}(GIT_TERMINAL_PROMPT=0 git ls-remote "${'$'}push_target" "${'$'}dst_ref" 2>/dev/null | awk 'NR==1 {print ${'$'}1}')
              fi
            fi
            printf 'expected_sha=%s\ndst_ref=%s\nremote=%s\npush_target=%s\nremote_sha=%s\n' "${'$'}expected_sha" "${'$'}dst_ref" "${'$'}remote" "${'$'}push_target" "${'$'}remote_sha"
        """.trimIndent()

        /** What orkbox waits for at most, whatever it is asked. */
        const val MOST_WAIT_SECONDS = 3600L
        const val DEFAULT_LIST = 1000
        const val MOST_LIST = 10_000
        const val DEFAULT_LOG = 200
        const val MOST_LOG = 2000
        const val ARCHIVE_TYPE = "application/gzip"

        private fun number(name: String, description: String, required: Boolean = false) =
            ToolParameterSpec(name, description, required, mapOf("type" to "integer"))

        private fun flag(name: String, description: String) =
            ToolParameterSpec(name, description, false, mapOf("type" to "boolean"))

        private fun text(name: String, description: String, required: Boolean = false) =
            ToolParameterSpec(name, description, required)

        private fun names(name: String, description: String) =
            ToolParameterSpec(name, description, false, mapOf("type" to "array", "items" to mapOf("type" to "string")))

        private fun pairs(name: String, description: String) =
            ToolParameterSpec(name, description, false, mapOf("type" to "object", "additionalProperties" to mapOf("type" to "string")))

        /** A name a shell can read as $NAME. */
        private val ENVIRONMENT_NAME = Regex("[A-Z_][A-Z0-9_]*")

        private val SESSION = number("session", "The session number orkbox_open answered with.", required = true)

        private val SECRETS = names(
            "secrets",
            "Workspace secrets to set as environment variables, by name from variable_list. Each is set under its name " +
                "exactly as listed and upper-cased too: github_token is \$github_token and \$GITHUB_TOKEN. You never see " +
                "its value, and output that prints it shows ***. Never paste a secret into a command.",
        )
        private val VALUES = names(
            "values",
            "Plain workspace variables to set as environment variables, by name from variable_list, under the name as " +
                "listed and upper-cased too.",
        )
        private val EXECUTION_ID = text("execution", "The execution id orkbox_exec answered with.", required = true)

        /**
         * The ones that only look - at the boxes, a session's files, what a
         * command printed. Opening a session, running anything and every
         * write are left out, so a chat in plan mode reads a box session an
         * earlier turn opened and changes nothing in it. Issue #653.
         */
        private val READING = setOf(LIST, RECIPES, RECIPE, SESSIONS, EXECUTION, OUTPUT, FILES, READ, STAT, SEARCH, LOG, PORTS)

        val SPECS: List<ToolSpec> = listOf(
            ToolSpec(
                LIST,
                "Lists the boxes you may use - sandboxes where you can open a session with its own workspace and run " +
                    "commands - with what each offers: its runtimes, their operating system and shell, default " +
                    "image and the images a session may name, default and maximum limits (cpus, memoryMb, diskMb, pids), " +
                    "the container runtime (sysbox-runc means a session can run Docker of its own, with an image that has it), " +
                    "and freeSessions - how many more sessions may work on it now. Only sessions running a " +
                    "command count; with none free, orkbox_open waits in line for one and a command in an idle session is refused until one finishes. Call it first to choose where to open a session.",
            ),
            ToolSpec(
                RECIPES,
                "Finds the recipes of the boxes you may use - pages saying how work is done on a box: where its tools " +
                    "are, how its builds run, what to avoid there. Give query to find the ones that mention what you " +
                    "need, by title or by what they say: every word must appear, and each match shows the lines that " +
                    "hold one. Without a query, lists them all. Read one with $RECIPE. A box's recipes marked always " +
                    "are handed to you when you open a session on it.",
                listOf(
                    text("query", "Words to look for in the recipes' titles and text, such as testcontainers docker or maven proxy."),
                    text("box", "Only this box's recipes, by name from orkbox_list; all your boxes' otherwise."),
                ),
            ),
            ToolSpec(
                RECIPE,
                "Reads one box recipe in full, by the id $RECIPES gave it. The answer says its lineCount; a long one " +
                    "can be read in parts by start_line and end_line.",
                listOf(
                    text("name", "The recipe's id, or its name.", required = true),
                    text("box", "The box it belongs to, where two of your boxes show recipes of that name."),
                    number("start_line", "The first line to read, counting from 1; from the start otherwise."),
                    number("end_line", "The last line to read, included; to the end otherwise."),
                ),
            ),
            ToolSpec(
                OPEN,
                "Opens a session on a box: an empty workspace directory of your own, or a clone of a git repository, " +
                    "where you can run commands and work with files. Answers with the session number every other " +
                    "box tool takes. Close it with orkbox_close when done; it also stops by itself when it expires or " +
                    "goes idle_timeout_seconds with no command - and waiting for a person counts as idle, so before you " +
                    "hand over for something that may take a while (trying an exposed port, answering you), give a " +
                    "longer idle_timeout_seconds here or raise it with orkbox_extend. The answer says the timeout. To read or search more than a handful of a repository's files, clone it here with " +
                    "git_url and use orkbox_search and orkbox_read rather than fetching files one at a time from a " +
                    "code-hosting service: one clone answers every later search at once. On a box that is full this " +
                    "call waits in line for a session - minutes, sometimes - rather than failing; if it gives up, carry " +
                    "on with what needs no box and call it again later. A full box is not something to ask a person about.",
                listOf(
                    text("box", "Which box, by name from orkbox_list. May be left out when you may use only one."),
                    text("runtime", "docker or local, where the box offers both; its default otherwise."),
                    text("image", "The container image, for the docker runtime; the box's default otherwise."),
                    text("git_url", "A repository to clone into the workspace."),
                    text("git_ref", "The branch, tag or commit to check out; the remote's default otherwise."),
                    number("git_depth", "A shallow clone of this many commits; the full history otherwise."),
                    names("caches", "Shared dependency caches to mount, such as maven, gradle or npm (docker only)."),
                    text("network", "full or none (docker only)."),
                    pairs("variables", "Environment variables set for every command in the session, as name: value."),
                    SECRETS,
                    VALUES,
                    number("ttl_seconds", "How long the session may live; the box's default otherwise."),
                    number(
                        "idle_timeout_seconds",
                        "How long it may go with no command before its box stops it - waiting for a person to try " +
                            "something or answer you counts as idle. The administrator's default otherwise.",
                    ),
                    pairs("labels", "Labels to put on the session, for your own bookkeeping."),
                ),
            ),
            ToolSpec(
                EXPOSE,
                "Asks to make a port of a running session reachable from outside it, so a person can open what you " +
                    "serve there - a dev server, a page. Nothing opens until a person allows it: they are asked in the " +
                    "conversation, with Allow and Reject, and can enable, disable or remove it on the session page at " +
                    "any time. You are told the outcome, with the URL, as a message; carry on or end your turn " +
                    "meanwhile. Start the server first, listening on 0.0.0.0 or 127.0.0.1 inside the session.",
                listOf(
                    SESSION,
                    number("port", "The port your server listens on inside the session.", required = true),
                    text("why", "What it is for, in a sentence the person reads before deciding."),
                ),
            ),
            ToolSpec(
                PORTS,
                "Lists the ports asked to be exposed in a session and where each stands - pending, enabled (with " +
                    "the URL it answers at), disabled or refused.",
                listOf(SESSION),
            ),
            ToolSpec(
                SESSIONS,
                "Lists the box sessions opened in this conversation - by you, by the agent that asked you, or by " +
                    "the agents you asked; any of them can be used - with their state, runtime and when they expire.",
                listOf(flag("include_closed", "Also list the ones that have stopped.")),
            ),
            ToolSpec(
                CLOSE,
                "Closes a session: stops what is running and destroys its workspace and everything in it. Take " +
                    "anything you still need out first - orkbox_read, or orkbox_export for many files.",
                listOf(SESSION),
            ),
            ToolSpec(
                EXTEND,
                "Changes how long a session lives from now (ttl_seconds), how long it may go with no command " +
                    "before it is stopped (idle_timeout_seconds), or both. Raise the idle timeout before handing over to " +
                    "a person for something that may take a while: waiting for them counts as idle, and any command " +
                    "also keeps a session alive.",
                listOf(
                    SESSION,
                    number("ttl_seconds", "How long it may live from now."),
                    number(
                        "idle_timeout_seconds",
                        "How long it may go with no command before it is stopped; waiting for a person counts as idle.",
                    ),
                ),
            ),
            ToolSpec(
                EXEC,
                "Runs one command in a session, in its workspace, and answers with the exit code and both output " +
                    "streams. A non-zero exit is an answer and not an error - read the code and the output. Waits " +
                    "for it to finish up to wait_seconds; a command still running then comes back with its " +
                    "execution id to follow with orkbox_execution or orkbox_output. Long output is cut in the middle; " +
                    "orkbox_output reads all of it.",
                listOf(
                    SESSION,
                    text("command", "The command line, run through the runtime's shell, so pipes and && work."),
                    names("argv", "Or the program and its arguments, run without a shell."),
                    text("cwd", "The directory to run in, relative to the workspace root; the root otherwise."),
                    pairs("variables", "Environment variables set for this command only, as name: value."),
                    SECRETS,
                    VALUES,
                    text("stdin", "Text written to its standard input, which is then closed."),
                    flag("interactive", "Keep standard input open for orkbox_stdin."),
                    number("timeout_seconds", "Stop it after this long; the installation's default otherwise."),
                    flag("wait", "false answers at once with the execution id and leaves it running. true by default."),
                    number("wait_seconds", "How long to wait for it before answering; the installation's default otherwise."),
                ),
            ),
            ToolSpec(
                EXECUTION,
                "The state of one execution - running, succeeded, failed, timed_out or killed - with its exit code " +
                    "and output. Give wait_seconds to wait for it to finish first.",
                listOf(SESSION, EXECUTION_ID, number("wait_seconds", "Wait up to this long for it to finish.")),
            ),
            ToolSpec(
                OUTPUT,
                "Reads an execution's output from a byte offset, whole rather than cut: to read what orkbox_exec cut " +
                    "short, or to follow a command that is still running.",
                listOf(
                    SESSION,
                    EXECUTION_ID,
                    text("stream", "stdout, stderr or combined; combined by default."),
                    number("offset", "Where to start, in bytes; 0 by default. Pass the nextOffset you were given to read on."),
                    number("limit", "How many bytes at most."),
                ),
            ),
            ToolSpec(
                STDIN,
                "Writes text to the standard input of a command started with interactive true.",
                listOf(
                    SESSION,
                    EXECUTION_ID,
                    text("text", "What to write; add a newline where the program reads lines.", required = true),
                    flag("close", "Close its standard input afterwards."),
                ),
            ),
            ToolSpec(
                SIGNAL,
                "Sends a signal to a running command: TERM to ask it to stop, KILL to force it, INT or HUP.",
                listOf(SESSION, EXECUTION_ID, text("signal", "INT, TERM, KILL or HUP; TERM by default.")),
            ),
            ToolSpec(
                FILES,
                "Lists a directory in a session's workspace, honouring .gitignore.",
                listOf(
                    SESSION,
                    text("path", "The directory, relative to the workspace root; the root by default."),
                    number("depth", "How deep to go; 1 by default, unlimited with a glob."),
                    text("glob", "Only paths matching this, such as **/*.kt."),
                    flag("include_hidden", "Include hidden files."),
                    number("limit", "At most this many entries."),
                ),
            ),
            ToolSpec(
                READ,
                "Reads a text file from a session's workspace, whole or by line range.",
                listOf(
                    SESSION,
                    text("path", "The file, relative to the workspace root.", required = true),
                    number("start_line", "The first line to read, from 1."),
                    number("end_line", "The last line to read."),
                ),
            ),
            ToolSpec(
                WRITE,
                "Writes a file in a session's workspace, creating it and its directories, replacing what was there. " +
                    "The content is given whole, or taken from one of this conversation's scratchpads by name - the way " +
                    "to move a draft into a box without copying it back through your reply. orkbox_undo takes a write back.",
                listOf(
                    SESSION,
                    text("path", "The file, relative to the workspace root.", required = true),
                    text("content", "The whole new content. Leave it out when from_scratchpad is given."),
                    text("from_scratchpad", "The name of a scratchpad in this conversation whose content is written, instead of content."),
                    text("mode", "Its permissions in octal, such as 755."),
                ),
            ),
            ToolSpec(
                EDIT,
                "Edits a file in a session's workspace, all edits or none, applied in order. Each edit replaces exact " +
                    "text (old_text), a regular expression's matches (old_text with regex true; new_text may use \$1), " +
                    "or lines by number (start_line to end_line, as a read or a search numbered them; old_text is then " +
                    "an optional guard that those lines still hold it). Line numbers count in the file as the edits " +
                    "before left it, so give several line edits bottom-up. An old_text that is not found, or found " +
                    "more than once without replace_all, refuses the whole edit. orkbox_undo takes an edit back.",
                listOf(
                    SESSION,
                    text("path", "The file, relative to the workspace root.", required = true),
                    ToolParameterSpec(
                        "edits",
                        "The replacements, applied in order.",
                        true,
                        mapOf(
                            "type" to "array",
                            "items" to mapOf(
                                "type" to "object",
                                "properties" to mapOf(
                                    "old_text" to mapOf(
                                        "type" to "string",
                                        "description" to "The exact text to replace, or the pattern with regex. " +
                                            "Give old_text or start_line.",
                                    ),
                                    "new_text" to mapOf("type" to "string", "description" to "What to put there."),
                                    "replace_all" to mapOf("type" to "boolean", "description" to "Replace every occurrence."),
                                    "start_line" to mapOf(
                                        "type" to "integer",
                                        "description" to "Replace lines by number instead, from this one (from 1). " +
                                            "Give old_text or start_line.",
                                    ),
                                    "end_line" to mapOf("type" to "integer", "description" to "The last line replaced; start_line when left out."),
                                    "regex" to mapOf(
                                        "type" to "boolean",
                                        "description" to "old_text is a regular expression, multiline: ^ and \$ match at line breaks.",
                                    ),
                                ),
                                "required" to listOf("new_text"),
                            ),
                        ),
                    ),
                ),
            ),
            ToolSpec(
                STAT,
                "Says whether a path exists in a session's workspace, and what it is: its type, size, mode and when it changed.",
                listOf(SESSION, text("path", "The path, relative to the workspace root.", required = true)),
            ),
            ToolSpec(
                DELETE,
                "Deletes a file or directory in a session's workspace. orkbox_undo cannot take a delete back.",
                listOf(
                    SESSION,
                    text("path", "The path, relative to the workspace root.", required = true),
                    flag("recursive", "Needed for a directory that is not empty."),
                ),
            ),
            ToolSpec(
                MOVE,
                "Moves or renames a file or directory in a session's workspace. orkbox_undo cannot take a move back.",
                listOf(
                    SESSION,
                    text("from", "Where it is.", required = true),
                    text("to", "Where it goes.", required = true),
                    flag("overwrite", "Replace what is already there."),
                ),
            ),
            ToolSpec(
                UNDO,
                "Takes back the last changes orkbox_edit and orkbox_write made in a session, newest first: each file " +
                    "goes back to what it held before, and a file a write created is removed. A file changed since by " +
                    "anything else - a command, orkbox_move - is left as it is and that step refused. Deletes and moves " +
                    "cannot be taken back. Only a limited number of steps is kept, in memory: the history is lost when " +
                    "the session closes or the server restarts.",
                listOf(SESSION, number("steps", "How many changes to take back; 1 by default.")),
            ),
            ToolSpec(
                REDO,
                "Puts back changes orkbox_undo took back, the most recently undone first. A new edit or write ends " +
                    "what can be redone.",
                listOf(SESSION, number("steps", "How many changes to put back; 1 by default.")),
            ),
            ToolSpec(
                SEARCH,
                "Searches the files in a session's workspace for text, like grep, and answers with each match's " +
                    "file, line and column.",
                listOf(
                    SESSION,
                    text("pattern", "What to find.", required = true),
                    flag("regex", "Read pattern as a regular expression."),
                    text("path", "Only under this directory."),
                    text("glob", "Only files matching this, such as **/*.kt."),
                    flag("case_sensitive", "true by default."),
                    number("context_lines", "Lines of context around each match, up to 20."),
                    number("max_results", "At most this many matches; 200 by default."),
                ),
            ),
            ToolSpec(
                LOG,
                "Reads a session's event log: what started and finished, files written, commands run and how they ended.",
                listOf(
                    SESSION,
                    number("since", "Only events after this sequence number; pass the nextSeq you were given to read on."),
                    names("types", "Only these event types, such as execution.finished; execution.output only when named."),
                    number("limit", "At most this many events."),
                ),
            ),
            ToolSpec(
                EXPORT,
                "Takes a file or a directory out of a session's workspace into this conversation's store, under a " +
                    "key any tool that takes a file can be handed. One file goes as itself, with its type - a " +
                    "picture to look at with ${AgentTools.VIEW_TOOL.name}, a PDF to attach or upload; a directory, " +
                    "or the whole workspace, goes as a .tar.gz.",
                listOf(
                    SESSION,
                    text("path", "What to take, relative to the workspace root: a file, or a directory; the whole workspace by default."),
                    text("key", "The key to keep it under; one is made up otherwise."),
                ),
            ),
            ToolSpec(
                IMPORT,
                "Puts a file held in this conversation's store into a session's workspace. An archive - a .zip, .tar " +
                    "or .tar.gz, told apart by its contents rather than its name - is unpacked, keeping its folders; " +
                    "anything else, text included, is written as one file. This is how a file you saved, were sent or " +
                    "exported (an artifact, an attachment, a download, orkbox_export) gets into a box, whatever its " +
                    "size: the box cannot reach this server or its links, so do not try to download it from inside the " +
                    "box, and do not read a large file into the conversation to write it again - import it and work on " +
                    "it there. Files already at those paths are overwritten.",
                listOf(
                    SESSION,
                    text("key", "The store key the file is held under, such as artifact.18 or the key orkbox_export answered with.", required = true),
                    text("path", "The directory in the workspace to put it in, created if missing; the workspace root by default."),
                    text("name", "The file name to write it as, for a file that is not unpacked; given, even an archive is written as one file. Left out, one is made from the key and its type."),
                ),
            ),
            ToolSpec(
                FETCH_ARTIFACT,
                "Puts a saved artifact - a file save_artifact kept, or one somebody saved in this workspace - into a " +
                    "session's workspace. This is how an artifact gets into a box: the box cannot reach this server or " +
                    "its links, so do not try to download it from inside. Written as one file, or unpacked with unpack " +
                    "when it is a .zip, .tar or .tar.gz. orkbox_undo takes a written file back.",
                listOf(
                    SESSION,
                    text("artifact", "The artifact's number, or its link, which ends in that number.", required = true),
                    text("path", "Where it goes: the file to write, the artifact's own name by default; with unpack, the directory to unpack into, the workspace root by default."),
                    flag("unpack", "Unpack it as an archive instead of writing it as one file."),
                ),
            ),
        ).map { if (it.name in READING) it.copy(readOnly = true) else it }

        val NAMES: Set<String> = SPECS.map { it.name }.toSet()
    }
}
