package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.ImageOptions
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.chat.AgentRoundHalted
import io.mszymanski.orknux.server.chat.ToolShed
import io.mszymanski.orknux.server.workflow.DrawToolParameters
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * The things an agent can say to the task it is working on, and the one thing it
 * can make.
 *
 * They are tools rather than a convention about what the model writes, because a
 * tool call is the only channel a model has for saying something structured. "I
 * have finished" written in prose is a sentence somebody has to parse and will
 * eventually parse wrongly; `task_done` is a fact.
 *
 * Two of them park the task, and they park it the same way on purpose: a
 * question about how to deliver something and a request for permission are one
 * mechanism seen from two angles. Stop, write down what is being asked, tell
 * whoever should hear about it, and come back with exactly what they said.
 *
 * **`task_draw_picture` is the odd one, and it is here rather than on the agent
 * for one reason: what it produces belongs to this task.** Everything else in
 * this application that draws is a door somebody pressed - the chat's button
 * files its picture on the chat, because that is where a person will look for
 * it. A task has no chat and nobody watching, so the picture is filed against
 * the task and shown with its outcome, and knowing which task that is is
 * something only the loop lending the shed can say. It is offered only to a task
 * that could actually use it: see [TaskPictures.offered].
 */
@Service
class TaskTools(
    private val mapper: ObjectMapper,
    private val progressTasks: TaskRepository,
    private val pictures: TaskPictures,
    /**
     * Where a drawn picture's bytes go so that something else can send them:
     * the session's own store, which every tool that uploads bytes reads from.
     */
    private val scratch: io.mszymanski.orknux.workflow.script.SessionScratch,
    /**
     * The width, height and quality the drawing takes, as the workspace's
     * model takes them. See [DrawToolParameters] for why the list is the
     * model's and why a size arrives as two numbers.
     */
    private val parameters: DrawToolParameters,
    /** The boxes there are, whose labels a task may ask for. */
    private val boxes: io.mszymanski.orknux.server.box.Boxes,
    /** What the agent could be granted, which a tool asked for has to be among. A provider: it reaches far. */
    private val grantables: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.chat.GrantRequestTools>,
    /** Whether the worker has an advisor it must ask before it may finish. */
    private val advisors: io.mszymanski.orknux.server.chat.AdvisorTools,
) {

    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    /**
     * The shed for one task's round.
     *
     * A park is recorded by the loop that catches [TaskParked]. Progress is
     * saved immediately with a narrow update, so a long turn is visible while
     * it happens without overwriting a stop made by somebody watching it.
     * A drawn picture is also kept immediately; [TaskPictures.draw] says why.
     */
    fun shed(
        task: Task,
        /**
         * Whether this task's agent may ask for a picture's address as well as
         * draw one. On for every agent until somebody turns it off; see
         * [io.mszymanski.orknux.server.agent.Agent.pictureLinkAccess].
         */
        mayLink: Boolean = true,
        /**
         * The tools Blocked for this task's agent,
         * [io.mszymanski.orknux.server.agent.Agent.blockedTools]. Asked for,
         * it is refused as something that is not there, as a chat refuses it.
         */
        blocked: Set<String> = emptySet(),
        /**
         * The worker taking the turn, for what a tool asked for has to be: one
         * it holds or could be given. Null asks nothing of a tool's name.
         */
        agent: io.mszymanski.orknux.server.agent.Agent? = null,
    ): ToolShed = Shed(task, mayLink, blocked, agent)

    private inner class Shed(
        private val task: Task,
        private val mayLink: Boolean,
        private val blocked: Set<String>,
        private val agent: io.mszymanski.orknux.server.agent.Agent?,
    ) : ToolShed {

        /**
         * What this task is offered, which is not always all of them.
         *
         * `AgentTools` states the rule and it holds here: a model is only ever
         * offered tools that will run. An installation with attachments off or
         * a workspace that has chosen no image model has nothing to draw with,
         * and offering the tool anyway spends a turn teaching the model that.
         */
        override fun specs(): List<ToolSpec> =
            when {
                !pictures.offered(task) -> SPECS
                // The drawing as this workspace's model takes it, read every
                // turn: the workspace can change its model between two of them.
                mayLink -> SPECS + drawing() + LINKING
                else -> SPECS + drawing()
            }

        private fun drawing(): ToolSpec = parameters.offering(DRAWING, pictures.modelFor(task))

        override fun handles(name: String): Boolean =
            name in NAMES && (mayLink || name != LINK)

        override fun run(call: ToolCall): String = when (call.name) {
            /*
             * An address for a picture, asked for when there is a use for one.
             *
             * The drawing answers with a key and never a link: a key is what a
             * tool that uploads a file takes, and a link handed over unasked is
             * a link pasted into a chat that cannot resolve it. What that left
             * out is the agent that wants the picture *inside* what it writes -
             * a report with the diagram at the point it is being discussed -
             * which has to name it somehow. This is that door, and being a
             * door is the whole of the difference: it is asked for.
             */
            LINK -> linkFor(argument(call, "key"))

            DRAW -> {
                val description = argument(call, "description")?.trim()
                // The size and quality, held to what the model takes before the
                // provider is asked; a refusal names what it does take, where
                // the provider's would be a 400 about a field name.
                val asked = parameters.asked(pictures.modelFor(task), call.arguments)
                if (description.isNullOrBlank()) {
                    refuse("Say what the picture should be of: task_draw_picture takes a description.")
                } else {
                    when (asked) {
                        is DrawToolParameters.Asked.Refused -> refuse(asked.reason)
                        is DrawToolParameters.Asked.Options -> drawn(description, asked.options)
                    }
                }
            }

            PROGRESS -> progress(call)

            DONE -> finishing(call)

            ASK -> {
                val question = argument(call, "question")
                if (question.isNullOrBlank()) {
                    refuse("Say what you want to know: task_ask takes a question.")
                } else {
                    park(TaskRequestKind.QUESTION, null, null, question)
                }
            }

            PERMISSION -> {
                val asked = argument(call, "capability")
                val capability = TaskCapability.offered.firstOrNull { it.name.equals(asked?.trim(), true) }
                val given = argument(call, "name")?.trim()
                // A box is named by its label; box:local is how the briefing lists it, and means the same.
                val name = if (capability == TaskCapability.BOX) given?.removePrefix(BOX_PREFIX)?.trim() else given
                val why = argument(call, "why")?.trim()
                val labels = if (capability == TaskCapability.BOX) boxLabels() else emptyList()
                when {
                    capability == null -> refuse(
                        "There is nothing called $asked to ask for. It is one of: " +
                            TaskCapability.offered.joinToString { it.name.lowercase() } + ".",
                    )

                    /*
                     * Session 127 asked for a tool named box:local when box was
                     * not a capability, and a person approved a grant of a tool
                     * that does not exist. A box is asked for as a box.
                     */
                    capability == TaskCapability.TOOL && given != null && given.startsWith(BOX_PREFIX) -> refuse(
                        "There is no tool called $given. To ask for a box, use capability box with its label as name: " +
                            "{\"capability\": \"box\", \"name\": \"${given.removePrefix(BOX_PREFIX)}\", \"why\": \"...\"}.",
                    )

                    capability == TaskCapability.TOOL && !given.isNullOrBlank() && !aTool(given) -> refuse(
                        "There is no tool called $given that this task could be given. Ask for one of this workspace's " +
                            "tools by its name; a box is asked for with capability box, a server with mcp_server.",
                    )

                    capability == TaskCapability.BOX && !name.isNullOrBlank() && labels.none { it.equals(name, true) } -> refuse(
                        "There is no box labelled $name. " +
                            (if (labels.isEmpty()) "This installation has no box to give." else "The labels there are: ${labels.joinToString(", ")}."),
                    )

                    blockedFor(capability, name) -> refuse(
                        "There is nothing called ${name ?: capability.name.lowercase()} that " +
                            "you could be given here. Do not ask for it again.",
                    )

                    capability.named && name.isNullOrBlank() -> refuse(
                        "Asking for ${capability.name.lowercase()} means naming one; pass its name.",
                    )

                    why.isNullOrBlank() -> refuse(
                        "Say why you need it. Somebody has to read that before deciding.",
                    )

                    else -> park(
                        TaskRequestKind.PERMISSION,
                        capability,
                        // A box by its label as the boxes carry it, which is what the worker is granted.
                        (if (capability == TaskCapability.BOX) labels.first { it.equals(name, true) } else name)
                            .takeIf { capability.named },
                        why,
                    )
                }
            }

            else -> refuse("There is no tool called ${call.name}")
        }

        /** Whether [capability], or the one of it called [name], is Blocked for this agent. */
        private fun blockedFor(capability: TaskCapability, name: String?): Boolean = when (capability) {
            TaskCapability.ORKNUX -> "orknux" in blocked
            TaskCapability.TOOL, TaskCapability.MCP_SERVER -> name != null && blocked.any { it.equals(name, ignoreCase = true) }
            // Blocked as the agent page and tools_ungranted name it.
            TaskCapability.BOX -> name != null && blocked.any { it.equals("$BOX_PREFIX$name", ignoreCase = true) }
            else -> false
        }

        /** Every label a box carries now, each once. */
        private fun boxLabels(): List<String> = boxes.all().mapNotNull { it.label }.distinct().sorted()

        /**
         * Whether [name] is a tool the worker holds or could be given by name -
         * the workspace's, a plugin's, or a built-in that is granted by adding
         * it. Without the worker it is not asked.
         */
        private fun aTool(name: String): Boolean {
            val worker = agent ?: return true
            if (worker.tools.any { it.equals(name, true) }) return true
            val grants = grantables.ifAvailable ?: return true
            return runCatching {
                grants.everything(worker).any { one ->
                    one.name.equals(name, true) && when (one.kind) {
                        io.mszymanski.orknux.server.chat.GrantRequestTools.Kind.WORKSPACE_TOOL,
                        io.mszymanski.orknux.server.chat.GrantRequestTools.Kind.PLUGIN_TOOL -> true
                        io.mszymanski.orknux.server.chat.GrantRequestTools.Kind.BUILT_IN ->
                            io.mszymanski.orknux.server.chat.BuiltInTools.reaches(one.name)
                        else -> false
                    }
                }
            }.getOrDefault(true)
        }

        /**
         * The drawing itself, and what the model is told about it.
         *
         * The markdown goes back to the model, and the sentence beside it says
         * it does not have to be used. The picture is already filed and will be
         * shown under the outcome whatever the model does next - see
         * [TaskPictures.outcomeOf] - so this is an offer of where to *place* it
         * rather than the only way it will be seen. Handing over a link and
         * depending on the model to repeat it would be a picture lost every
         * time one forgot.
         */
        private fun drawn(description: String, options: ImageOptions): String =
            when (val drawn = pictures.draw(task, description, options)) {
                is Drawing.Refused -> refuse(drawn.reason)
                is Drawing.Drawn -> {
                    /*
                     * A key first, because a key is the thing that can be
                     * *delivered*.
                     *
                     * The bytes go into this task's session store, which is
                     * what every tool that uploads a file reads from - a
                     * content key rather than the bytes themselves. Which tools
                     * those are depends on the plugins an installation loaded,
                     * so this does not name one. Handed only markdown, a model
                     * that wanted to show somebody a picture pasted a link, and
                     * a chat client with no document to resolve it against
                     * printed the construction instead.
                     */
                    val key = keyFor(drawn)
                    mapper.writeValueAsString(
                        buildMap {
                            put("drawn", true)
                            if (key != null) put("key", key)
                            /*
                             * The markdown a task's outcome carries is composed
                             * by `TaskPictures.outcomeOf` from the row, so the
                             * model never needed it - and handed a link with no
                             * other way to deliver anything, it pasted one into
                             * a chat that printed the construction.
                             *
                             * The note has to say what `key` is *not*, as well
                             * as what it is. Told to place a picture and given
                             * one string, a model wrote `![a tower](picture.18)`
                             * - the store key as a URL - and the outcome drew
                             * "This picture is gone" four times.
                             */
                            put("note", noteFor(key))
                        },
                    )
                }
            }

        /**
         * The bytes, where something else can reach them by name, or null.
         *
         * Null for a task with no session and null where the store refused
         * them - said rather than hidden, because an answer with no key is a
         * picture the model cannot hand over, and it should not promise one.
         */
        private fun keyFor(drawn: Drawing.Drawn): String? {
            val session = task.sessionId ?: return null
            val key = "picture." + requireNotNull(drawn.picture.id)

            // A JSON-encoded *string*: the sandbox parses what it reads, and the
            // upload doors require what comes out to be a string of base64.
            val refused = scratch.put(session, key, mapper.writeValueAsString(drawn.base64), io.mszymanski.orknux.workflow.script.StoredKind(drawn.picture.contentType, true))
            if (refused != null) {
                log.info("A task's picture was not put in session {}'s store: {}", session, refused)
                return null
            }
            return key
        }

        /** What to say about a picture that can be handed over, and one that cannot. */
        private fun noteFor(key: String?): String = if (key != null) {
            "The picture is drawn and its bytes are in this task's session store under `key`. Two " +
                "things to do with that key: pass it to whichever of your " +
                "tools sends or uploads a file, to put the picture in front of somebody; or pass it " +
                "to task_picture_link, which answers with markdown for placing the picture at a " +
                "point in what you write. The key is not an address. The picture is also shown with " +
                "this task's outcome, so it does not have to be placed to be seen." +
                // Where the rest is written down, found by the word this answer carries. Issue #558.
                " For anything else - an HTML page, a PDF, an archive - call skill_search with contentKey: " +
                "the skills say how a key is used in each."
        } else {
            "The picture is drawn and shown with this task's outcome. Its bytes could not be left " +
                "anywhere this session can reach, so nothing here can upload it - say where it is " +
                "rather than promising to send it."
        }

        /**
         * Markdown for one of this task's pictures, or a refusal.
         *
         * The key is `picture.<id>` - the store key the drawing answered with -
         * so the id is read back out of it; a bare number is the same id and is
         * taken too, because refusing it would be a round trip spent on
         * punctuation. Only this task's own pictures: a key is a row id, and a
         * model that guessed a number is told there is nothing under it rather
         * than handed somebody else's work.
         */
        private fun linkFor(key: String?): String {
            val id = key?.trim()?.removePrefix("picture.")?.toLongOrNull()
            val picture = id?.let { wanted -> pictures.of(requireNotNull(task.id)).firstOrNull { it.id == wanted } }
                ?: return refuse(
                    "No picture of this task has that key. Use the key $DRAW answered with, exactly as it " +
                        "was given.",
                )

            return mapper.writeValueAsString(
                mapOf(
                    "markdown" to pictures.linkTo(picture),
                    "note" to "Put the markdown where the picture belongs in what you are writing. Every " +
                        "picture is shown with this task's outcome anyway, so one you do not place is " +
                        "still seen - and a summary that places one is not given a second copy underneath.",
                ),
            )
        }

        /**
         * The agent said it finished, and what it delivered.
         *
         * `delivered` is read when it is given; a value that is not one of the two shapes is
         * refused rather than dropped, because a dropped delivery would move the issue back to
         * open for work that was handed over.
         */
        private fun finishing(call: ToolCall): String {
            advisors.owed(agent, task.sessionId, io.mszymanski.orknux.server.agent.AdvisorMoment.BEFORE_FINISHING)?.let { return refuse(it) }
            val tree = runCatching { mapper.readTree(call.arguments) }.getOrNull()
            val node = tree?.path("delivered")
            val given = node != null && !node.isMissingNode && !node.isNull
            val delivered = node?.takeIf { given }?.let(::deliveryOf)
            if (given && delivered == null) return refuse(BAD_DELIVERY)
            val verification = tree?.path("verification")?.takeIf { it.isObject }?.let(::verificationSummary)
            val base = argument(call, "summary").orEmpty().ifBlank { "The work is finished." }
            val fullSummary = if (verification == null) base else "$base\n\nVerification: $verification"
            throw TaskFinished(fullSummary, delivered)
        }

        private fun verificationSummary(node: JsonNode): String? {
            fun field(name: String): String? =
                node.path(name).takeIf { it.isString }?.stringValue()?.trim()?.takeIf(String::isNotEmpty)
            val parts = listOfNotNull(
                field("branch")?.let { "branch=$it" },
                field("commit")?.let { "commit=$it" },
                field("pr")?.let { "pr=$it" },
                field("target_release")?.let { "target_release=$it" },
                field("ci_result")?.let { "ci_result=$it" },
                field("notes")?.let { "notes=$it" },
            )
            return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
        }

        private fun deliveryOf(node: JsonNode): TaskDelivery? = when (node.path("kind").stringValue()) {
            "pr" -> node.path("urls").takeIf { it.isArray }
                ?.mapNotNull { it.stringValue()?.trim()?.takeIf(String::isNotEmpty) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { TaskDelivery.PullRequests(it) }
            "handover" -> node.path("where").stringValue()?.trim()?.takeIf(String::isNotEmpty)?.let { TaskDelivery.Handover(it) }
            else -> null
        }

        /** Write immediately so people following a long turn see the estimate while it is being worked. */
        private fun progress(call: ToolCall): String {
            val args = runCatching { mapper.readTree(call.arguments) }.getOrNull()
                ?: return refuse("Pass percent and remaining as whole numbers.")
            fun integer(name: String): Int? {
                val value = args.path(name)
                return when {
                    value.isIntegralNumber -> value.asText().toIntOrNull()
                    value.isTextual -> value.stringValue()?.toIntOrNull()
                    else -> null
                }
            }
            val percent = integer("percent")
                ?: return refuse("Pass percent as a whole number from 0 to 100.")
            if (percent !in 0..100) return refuse("Percent must be between 0 and 100.")
            val minutes = integer("remaining")
                ?: return refuse("Pass remaining as a non-negative whole number of minutes.")
            if (minutes < 0) return refuse("Remaining must be a non-negative number of minutes.")
            val noteNode = args.path("note")
            if (!noteNode.isMissingNode && !noteNode.isNull && !noteNode.isTextual) {
                return refuse("The note must be one short line of text.")
            }
            val note = if (noteNode.isTextual) noteNode.stringValue().trim().takeIf { it.isNotEmpty() } else null
            if (note != null && (note.length > 200 || note.contains('\n') || note.contains('\r'))) {
                return refuse("The note must be one short line of at most 200 characters.")
            }
            val previous = task.progressPercent
            if (previous != null && percent < previous - 5 && note == null) {
                return refuse(
                    "Progress cannot go backwards by more than 5 percentage points (it was $previous%) " +
                        "without a short note explaining why.",
                )
            }
            val now = java.time.OffsetDateTime.now()
            val finish = now.plusMinutes(minutes.toLong())
            val saved = progressTasks.publishProgress(requireNotNull(task.id), TaskStatus.RUNNING, percent, note, now, finish)
            if (saved == 0) return refuse("This task is no longer working, so progress was not published.")
            task.progressPercent = percent
            task.progressNote = note
            task.progressAt = now
            task.expectedFinishAt = finish
            return mapper.writeValueAsString(mapOf("published" to true, "percent" to percent))
        }

        private fun park(
            kind: TaskRequestKind,
            capability: TaskCapability?,
            subject: String?,
            asks: String,
        ): String = throw TaskParked(kind, capability, subject, asks)

        private fun refuse(why: String): String = mapper.writeValueAsString(mapOf("error" to why))

        private fun argument(call: ToolCall, name: String): String? = runCatching {
            mapper.readTree(call.arguments).path(name).stringValue()
        }.getOrNull()
    }

    companion object {
        /** How a box is written where it is listed beside tools; see GrantRequestTools.BOX_PREFIX. */
        private const val BOX_PREFIX = io.mszymanski.orknux.server.chat.GrantRequestTools.BOX_PREFIX

        const val PROGRESS = "task_progress"
        const val DONE = "task_done"

        /** Said when `delivered` is given and is neither shape: the agent is asked to send it again. */
        const val BAD_DELIVERY = "delivered takes kind pr with urls, or kind handover with where, such as " +
            "{\"kind\": \"pr\", \"urls\": [\"https://...\"]}. Call task_done again with that, or leave delivered out."
        const val ASK = "task_ask"
        const val PERMISSION = "task_request_permission"
        const val DRAW = "task_draw_picture"

        /*
         * Every name the shed answers to, including one it does not always
         * offer. A model that was offered the drawing tool on an earlier turn -
         * before somebody turned attachments off, say - and calls it now must
         * be told why it will not run, and a name the shed disowns falls through
         * to the agent's own tools and comes back as "there is no tool called
         * task_draw_picture", which is not what happened.
         */
        const val LINK = "task_picture_link"

        val NAMES = setOf(PROGRESS, DONE, ASK, PERMISSION, DRAW, LINK)

        /**
         * What an agent calls when it wants the picture *in* what it writes.
         *
         * Separate from the drawing on purpose. The drawing answers with a key
         * because a key is the thing that can be delivered; a link is only
         * useful for placing one, so it is asked for by whoever has somewhere
         * to place it.
         */
        val LINKING = ToolSpec(
            name = LINK,
            description = "Answers with markdown for a picture you have drawn, so you can put it at a " +
                "particular point in what you write. Pass the key task_draw_picture gave you. Ask for it " +
                "only when the picture belongs at a place in your text: every picture is shown with the " +
                "task's outcome anyway, and to send one to somebody you pass the key to a tool that " +
                "uploads a file rather than writing a link.",
            parameters = listOf(
                ToolParameterSpec(
                    name = "key",
                    description = "The key task_draw_picture answered with, such as picture.22.",
                    required = true,
                ),
            ),
        )

        val SPECS = listOf(
            ToolSpec(
                name = PROGRESS,
                description = "Publish this task's progress and updated estimate together. Remaining is the " +
                    "estimated number of whole minutes left, counted from now. A later call replaces the last.",
                parameters = listOf(
                    ToolParameterSpec("percent", "Whole percentage of the work done, from 0 to 100.", required = true, schema = mapOf("type" to "integer")),
                    ToolParameterSpec("remaining", "Estimated whole minutes left, zero or more.", required = true, schema = mapOf("type" to "integer")),
                    ToolParameterSpec("note", "Short line on what was just done (at most 200 characters); required when progress drops by more than 5 percentage points."),
                ),
            ),
            ToolSpec(
                name = DONE,
                description =
                    "Call this when the task is finished and there is nothing further to do. Say in the summary " +
                        "what you did and where the result is - that summary is what whoever asked for this reads, " +
                        "and it is the last thing you will say. Do not call it to report progress: anything you " +
                        "write without calling a tool is recorded as progress and you will be asked to carry on.",
                parameters = listOf(
                    ToolParameterSpec("summary", "What you did, and where the result is.", required = true),
                    ToolParameterSpec(
                        "delivered",
                        "What the work delivered, when it did: {\"kind\": \"pr\", \"urls\": [...]} for pull requests, " +
                            "or {\"kind\": \"handover\", \"where\": \"...\"} for anything else. Left out when nothing was delivered.",
                        required = false,
                        schema = mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "kind" to mapOf("type" to "string", "enum" to listOf("pr", "handover")),
                                "urls" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                                "where" to mapOf("type" to "string"),
                            ),
                        ),
                    ),
                    ToolParameterSpec(
                        "verification",
                        "Optional build/review traceability recorded with the task outcome: branch, commit SHA, pull request URL, target release, CI result, and verification notes.",
                        required = false,
                        schema = mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "branch" to mapOf("type" to "string"),
                                "commit" to mapOf("type" to "string"),
                                "pr" to mapOf("type" to "string"),
                                "target_release" to mapOf("type" to "string"),
                                "ci_result" to mapOf("type" to "string"),
                                "notes" to mapOf("type" to "string"),
                            ),
                        ),
                    ),
                ),
            ),
            ToolSpec(
                name = ASK,
                description =
                    "Stops and asks whoever is responsible for this task a question, then waits for the answer. " +
                        "Use it when you cannot sensibly go on without knowing something - most often when the " +
                        "prompt does not say how the thing you are producing should be delivered. It may be hours " +
                        "before you are answered, and you will be told what they said. Ask one clear question; " +
                        "guessing is worse than waiting, and asking about something the prompt already answers is " +
                        "worse than either.",
                parameters = listOf(
                    ToolParameterSpec("question", "What you need to know, in one question.", required = true),
                ),
            ),
            ToolSpec(
                name = PERMISSION,
                description =
                    "Stops and asks for something you have not been given, then waits for a decision. " +
                        "`capability` is one of: orknux (asking this application about itself and starting " +
                        "workflows), tool (one of this workspace's own tools), mcp_server, skill_catalog, " +
                        "memory_catalog, box (a sandbox with a shell, by its label - local, say; its orkbox_* tools " +
                        "come with it). All but orknux name one thing, which goes in `name`. Say in `why` what you " +
                        "need it for: a person reads that and decides - for this task only, except a box, which is " +
                        "added to your settings for good.",
                parameters = listOf(
                    ToolParameterSpec(
                        "capability",
                        "orknux, tool, mcp_server, skill_catalog, memory_catalog or box.",
                        required = true,
                    ),
                    ToolParameterSpec("name", "Which one, for all but orknux; a box's label.", required = false),
                    ToolParameterSpec("why", "What you need it for.", required = true),
                ),
            ),
        )

        /**
         * The fourth, offered only where there is something to draw with.
         *
         * The description spends most of its words on when *not* to call it,
         * because the failure this feature invites is a model that illustrates
         * a report nobody asked to have illustrated - one picture is tens of
         * seconds and real money, and an agent working alone has nobody to stop
         * it. It also says what happens to the picture afterwards: a model that
         * believes the result vanishes unless it repeats the link will repeat
         * it, and the outcome will show the picture twice.
         *
         * One fixed parameter. The width, height and quality are added per
         * turn by [DrawToolParameters.offering], because which of them there
         * are and what they may be is the workspace's model's to say.
         */
        val DRAWING = ToolSpec(
            name = DRAW,
            description =
                "Draws a picture from a description, using the model this workspace draws with, and keeps it " +
                    "with the task. Call it when a picture is what was asked for - an illustration, a diagram, " +
                    "a mock-up, an image to go with something you are producing - and not to decorate an answer " +
                    "that is prose: each one takes time and costs money. Describe what should be in the picture " +
                    "rather than instructing a model, since the description is sent to a drawing model and not " +
                    "to you. Everything you draw is shown with the task's outcome whether or not you mention " +
                    "it, so you never have to place it. What comes back is `key`: pass it to a tool that " +
                    "sends or uploads a file to put the picture in front of somebody, or to " +
                    "task_picture_link to get markdown for putting the picture at a particular point in " +
                    "what you write. The key is not an address and there is nothing to guess: those two " +
                    "tools are what it is for. Width and height, and quality where offered, are optional: " +
                    "leave them out for the model's defaults.",
            parameters = listOf(
                ToolParameterSpec("description", "What the picture should be of.", required = true),
            ),
        )
    }
}

/**
 * The agent said it had finished.
 *
 * @param summary what it wants whoever asked to read, which becomes the task's
 *   outcome.
 */
class TaskFinished(val summary: String, val delivered: TaskDelivery? = null) : AgentRoundHalted(summary)

/**
 * The agent stopped to ask for something.
 *
 * Carries the whole of what was asked, because the loop that catches it is what
 * writes it down: the round it came out of holds no transaction, and a request
 * written from inside a model call would be one written before anybody knew
 * whether the round survived.
 */
class TaskParked(
    val kind: TaskRequestKind,
    val capability: TaskCapability?,
    val subject: String?,
    val asks: String,
) : AgentRoundHalted(
    when (kind) {
        TaskRequestKind.QUESTION -> "Waiting for an answer: $asks"
        TaskRequestKind.PERMISSION -> "Waiting for permission: ${capability?.name?.lowercase()}" +
            (subject?.let { " $it" } ?: "") + " - $asks"
    },
)
