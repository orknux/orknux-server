package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.core.io.InputStreamResource
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.JsonNode

/**
 * Whether "My Claude Code" is offered here, whether the person's session is
 * connected now, and whether what is connected downloads a message's files.
 */
data class ClaudeCodeChatStatus(val available: Boolean, val reason: String?, val connected: Boolean, val files: Boolean = false)

/**
 * What the Orknux channel plugin posts back: Claude's replies, the questions
 * it puts to the person, and the approvals Claude Code wants. It takes its
 * messages through the shared door, `/api/claude/next`
 * ([io.mszymanski.orknux.server.device.DeviceAPI]); these are its own because
 * nothing is waiting on a command id - a reply comes when Claude writes one.
 *
 * All are the signed-in person's: a reply to a chat that is not theirs, or not
 * a Claude Code chat, is refused as not found.
 */
@RestController
class ClaudeCodeAPI(
    private val own: OwnAssistants,
    /** The approvals a person's Codex wants, as cards in the chat. */
    private val approvals: CodexApprovals,
    private val bridge: ClaudeCodeChats,
    /** The links a message's files go to the plugin with. */
    private val files: ClaudeCodeFiles,
    /** Where a question from the plugin's `ask` tool is put in the chat. */
    private val questions: ClaudeCodeQuestions,
    /** A chat's thread, for a Claude Code session that has not seen it - the plugin's `history` tool. */
    private val history: ClaudeCodeHistory,
) {

    /**
     * Chat [chatId]'s thread, for the plugin's `history` tool: `{"messages": [{"index", "role": "user"|"assistant",
     * "text", "at", "from", "files"}], "more": true, "total": 40}`, oldest first - the newest `limit` lines, or those
     * before line `before`, `more` saying whether any come before them. `limit` is at most
     * [io.mszymanski.orknux.server.tuning.Tunable.CLAUDE_CODE_HISTORY_MESSAGES], and that where it is left out.
     * Signed in as the plugin signs in for its messages; 404 where the chat is not one of the person's My Claude Code
     * chats, which is also what an older server answers for a door it does not have.
     */
    @GetMapping("/api/{client:claude|codex}/chats/{chatId}/messages")
    fun messages(
        @PathVariable client: String,
        @PathVariable chatId: String,
        @org.springframework.web.bind.annotation.RequestParam(required = false) before: Int?,
        @org.springframework.web.bind.annotation.RequestParam(required = false) limit: Int?,
    ): ResponseEntity<ClaudeCodeHistoryPage> {
        val id = chatId.trim().toLongOrNull() ?: return ResponseEntity.notFound().build()
        val page = history.read(currentUser(), id, before, limit, assistant(client)) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(page)
    }

    /**
     * One file of a message, for the plugin that was handed its link: the
     * bytes, once. Signed in as the plugin signs in for its messages - its own
     * credential, or the person's token - and only the person whose message it
     * was gets anything: anybody else is told there is no such file, and the
     * link stays good for its person. 410 for that person's link used already
     * or run out, so the plugin can say the file came too late.
     */
    @GetMapping("/api/{client:claude|codex}/files/{token}")
    fun file(@PathVariable client: String, @PathVariable token: String): ResponseEntity<InputStreamResource> =
        when (val taken = files.take(currentUser(), token)) {
            ClaudeCodeFileTaken.Unknown -> ResponseEntity.notFound().build()
            ClaudeCodeFileTaken.Gone -> ResponseEntity.status(HttpStatus.GONE).build()
            is ClaudeCodeFileTaken.Taken -> {
                val file = taken.file
                val type = runCatching { MediaType.parseMediaType(file.contentType) }.getOrDefault(MediaType.APPLICATION_OCTET_STREAM)
                ResponseEntity.ok()
                    .contentType(type)
                    .contentLength(file.size)
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.name, Charsets.UTF_8).build().toString())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff")
                    .body(InputStreamResource(file.open()))
            }
        }

    /** `{"chat_id": "12", "text": "..."}` from the reply tool. */
    @PostMapping("/api/{client:claude|codex}/replies")
    fun reply(@PathVariable client: String, @RequestBody body: JsonNode): ResponseEntity<Void> {
        val place = body.path("chat_id").asString("").trim().ifEmpty { return ResponseEntity.badRequest().build() }
        val text = body.path("text").asString("").take(TEXT_LENGTH)
        val taken = own[assistant(client)].reply(currentUser(), place, text)
        return ResponseEntity.status(if (taken) HttpStatus.NO_CONTENT else HttpStatus.NOT_FOUND).build()
    }

    /**
     * A question from the plugin's `ask` tool: `{"chat_id": "12", "question": "...", "options": [{"label": "...",
     * "description": "..."}], "multi_select": false, "allow_other": true}`. Answers 201 `{"question_id": "34"}` once
     * the card is in the chat; the person's answer comes to Claude Code later, as a message ([ClaudeCodeQuestions]).
     * 400 for a question without words or with fewer than two or more than eight different options; 404 where
     * `chat_id` is not one of the person's My Claude Code chats - a Slack thread, a page's assistant - which is also
     * what an older server answers for a door it does not have, and either way the plugin asks in a reply instead.
     */
    @PostMapping("/api/claude/questions")
    fun question(@RequestBody body: JsonNode): ResponseEntity<Map<String, String>> {
        val place = body.path("chat_id").asString("").trim().ifEmpty { return ResponseEntity.badRequest().build() }
        val question = body.path("question").asString("").trim().take(QUESTION_LENGTH).ifEmpty { return ResponseEntity.badRequest().build() }
        val options = body.path("options").takeIf { it.isArray }?.values()?.mapNotNull { one ->
            when {
                one.isString -> one.asString("").trim().take(LABEL_LENGTH).ifEmpty { null }?.let { it to null }
                one.isObject -> one.path("label").asString("").trim().take(LABEL_LENGTH).ifEmpty { null }
                    ?.let { it to one.path("description").asString("").trim().take(DESCRIPTION_LENGTH).ifEmpty { null } }
                else -> null
            }
        }.orEmpty()
        if (options.size !in ClaudeCodeQuestions.FEWEST_OPTIONS..ClaudeCodeQuestions.MOST_OPTIONS) return ResponseEntity.badRequest().build()
        if (options.map { it.first.lowercase() }.toSet().size != options.size) return ResponseEntity.badRequest().build()
        val asked = questions.ask(
            currentUser(),
            place,
            ClaudeCodeQuestion(
                question = question,
                options = options,
                multiple = body.path("multi_select").let { it.isBoolean && it.asBoolean() },
                allowsOther = body.path("allow_other").let { !it.isBoolean || it.asBoolean() },
            ),
        ) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.status(HttpStatus.CREATED).body(mapOf("question_id" to asked.toString()))
    }

    /** `{"request_id", "tool_name", "description", "input_preview"}`, as Claude Code relayed them to the channel. */
    @PostMapping("/api/claude/permissions")
    fun permission(@RequestBody body: JsonNode): ResponseEntity<Void> {
        val id = body.path("request_id").asString("")
        if (!OwnAssistantChats.VERDICT.matches("yes $id")) return ResponseEntity.badRequest().build()
        val request = ClaudeCodePermission(
            requestId = id,
            toolName = body.path("tool_name").asString("").take(200),
            description = body.path("description").asString("").take(2_000),
            inputPreview = body.path("input_preview").asString("").take(4_000),
        )
        val shown = bridge.permission(currentUser(), request)
        return ResponseEntity.status(if (shown) HttpStatus.NO_CONTENT else HttpStatus.NOT_FOUND).build()
    }

    /**
     * What Claude Code is doing, from the plugin's hooks - `{"phase": "start"|"end"|"failed"|"stop",
     * "id": "<tool use id>", "tool": "Bash", "summary": "ls -la", "chat_id": "12"}` - shown in the chat
     * whose turn is waiting ([ClaudeCodeChats.activity]). `chat_id` is optional: the plugin sends it where
     * it knows which chat Claude Code is working for. 404 where no turn of the person's is waiting to show
     * it, which the hook ignores, as it ignores an older server that has no such door.
     */
    @PostMapping("/api/{client:claude|codex}/activity")
    fun activity(@PathVariable client: String, @RequestBody body: JsonNode): ResponseEntity<Void> {
        val phase = body.path("phase").asString("")
        if (phase !in OwnAssistantChats.PHASES) return ResponseEntity.badRequest().build()
        val shown = own[assistant(client)].activity(
            currentUser(),
            phase,
            toolUseId = body.path("id").asString("").take(200),
            tool = body.path("tool").asString("").take(200),
            summary = body.path("summary").asString("").take(SUMMARY_LENGTH),
            chatId = body.path("chat_id").asString("").trim().ifEmpty { null },
        )
        return ResponseEntity.status(if (shown) HttpStatus.NO_CONTENT else HttpStatus.NOT_FOUND).build()
    }

    /**
     * Something the person's Codex may not do without their word:
     * `{"chat_id": "12", "question": "...", "subject": "git push", "detail": "...", "rule": "git push.*"}`.
     * Answers 201 `{"approval_id": "34"}` once the card is in the chat; what the person decides comes to the
     * bridge as an `approval` command. 404 where `chat_id` is not one of their My GPT chats, and the bridge refuses.
     */
    @PostMapping("/api/codex/approvals")
    fun approval(@RequestBody body: JsonNode): ResponseEntity<Map<String, String>> {
        val place = body.path("chat_id").asString("").trim().ifEmpty { return ResponseEntity.badRequest().build() }
        fun said(name: String, most: Int) = body.path(name).asString("").trim().take(most).ifEmpty { null }
        val question = said("question", QUESTION_LENGTH) ?: return ResponseEntity.badRequest().build()
        val asked = approvals.ask(
            currentUser(), place,
            CodexApproval(question, said("subject", SUBJECT_LENGTH), said("detail", QUESTION_LENGTH), said("rule", RULE_LENGTH)),
        ) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.status(HttpStatus.CREATED).body(mapOf("approval_id" to asked.toString()))
    }

    /** `{"outcome": "Stopped"}`: approval [id] waits for nobody any more, so its card says so and takes no answer. */
    @PostMapping("/api/codex/approvals/{id}/settled")
    fun settled(@PathVariable id: Long, @RequestBody body: JsonNode): ResponseEntity<Void> {
        val outcome = body.path("outcome").asString("").trim().take(LABEL_LENGTH).ifEmpty { "No longer needed" }
        val done = approvals.settle(currentUser(), id, outcome)
        return ResponseEntity.status(if (done) HttpStatus.NO_CONTENT else HttpStatus.NOT_FOUND).build()
    }

    private fun assistant(client: String): OwnAssistant = requireNotNull(OwnAssistant.ofDevice(client))

    private fun currentUser(): String =
        requireNotNull(SecurityContextHolder.getContext().authentication?.name) { "Nobody is signed in." }

    private companion object {
        const val SUBJECT_LENGTH = 4_000
        const val RULE_LENGTH = 1_000
        const val TEXT_LENGTH = 100_000
        const val SUMMARY_LENGTH = 500
        const val QUESTION_LENGTH = 2_000
        const val LABEL_LENGTH = 200
        const val DESCRIPTION_LENGTH = 500
    }
}

/** One turn of an editor's assistant conversation, as the page holds it. */
data class ClaudeCodeTurnInput(val role: String, val content: String)

data class ClaudeCodeAnswer(val answer: String)

/** The status the chat page and the corner ask for, and the door the editors' assistants ask through. */
@Controller
class ClaudeCodeStatusAPI(
    private val bridge: ClaudeCodeChats,
    private val own: OwnAssistants,
    private val links: DeviceLinks,
    private val access: io.mszymanski.orknux.server.security.WorkspaceAccess,
) {

    /**
     * An editor's assistant - a document's, a diagram's, a wireframe's, a
     * sheet's - answered by the person's own Claude Code. The newest question
     * goes, with the page it was asked on; Claude Code changes the item through
     * the Orknux tools the plugin brings, and the page reloads it afterwards.
     */
    @org.springframework.graphql.data.method.annotation.MutationMapping
    fun askClaudeCode(
        @org.springframework.graphql.data.method.annotation.Argument workspaceId: Long,
        @org.springframework.graphql.data.method.annotation.Argument label: String?,
        @org.springframework.graphql.data.method.annotation.Argument path: String?,
        @org.springframework.graphql.data.method.annotation.Argument messages: List<ClaudeCodeTurnInput>,
    ): ClaudeCodeAnswer {
        access.requireVisible(workspaceId)
        val person = requireNotNull(SecurityContextHolder.getContext().authentication?.name) { "Nobody is signed in." }
        val question = messages.lastOrNull { it.role != "assistant" && it.content.isNotBlank() }?.content
            ?: throw io.mszymanski.orknux.server.chat.ChatMessageEmptyException()
        return ClaudeCodeAnswer(bridge.askAbout(person, workspaceId, label, path, question))
    }

    @QueryMapping
    fun claudeCodeChat(): ClaudeCodeChatStatus {
        val availability = bridge.availability()
        val user = SecurityContextHolder.getContext().authentication?.name
        val connected = user != null && links.presence(user, DeviceKind.CLAUDE) != null
        return ClaudeCodeChatStatus(availability.available, availability.reason, connected, user != null && bridge.takesFiles(user))
    }

    /** The same for My GPT, the person's own Codex. */
    @QueryMapping
    fun codexChat(): ClaudeCodeChatStatus {
        val bridge = own[OwnAssistant.CODEX]
        val availability = bridge.availability()
        val user = SecurityContextHolder.getContext().authentication?.name
        return ClaudeCodeChatStatus(availability.available, availability.reason, user != null && bridge.connected(user), user != null && bridge.takesFiles(user))
    }
}
