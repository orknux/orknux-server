package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ChatAPI
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatOwnership
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatStreamAPI
import io.mszymanski.orknux.server.chat.GrantRequestTools
import io.mszymanski.orknux.server.chat.LinkTools
import io.mszymanski.orknux.server.chat.QuestionTools
import io.mszymanski.orknux.server.chat.StartChatInput
import io.mszymanski.orknux.server.claude.ClaudeCodeQuestions
import io.mszymanski.orknux.server.interaction.InteractionAPI
import io.mszymanski.orknux.server.interaction.InteractionOptions
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestView
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.sharing.WorkspaceSharing
import org.springframework.context.annotation.Lazy
import org.springframework.data.domain.Sort
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * A person's own chat over Orknux's one tool surface. The page remains the
 * authority: start and reads go through ChatAPI, sends through its streaming
 * turn, and card presses through InteractionAPI. There is no model loop or
 * grant implementation here.
 *
 * A person must actually be signed in. An agent working unattended has a
 * workspace grant but no person's chat, and must not inherit a person's
 * identity from a supplied actor name.
 */
@Service
class ChatMcpTools(
    @param:Lazy private val api: ChatAPI,
    @param:Lazy private val stream: ChatStreamAPI,
    @param:Lazy private val chats: ChatService,
    private val ownership: ChatOwnership,
    private val generations: ChatGenerations,
    private val interactions: Interactions,
    @param:Lazy private val interactionApi: InteractionAPI,
    private val agents: AgentRepository,
    private val models: ModelService,
    private val sharing: WorkspaceSharing,
    private val access: WorkspaceAccess,
    private val address: InstallationAddress,
    private val web: WebProperties,
    private val mapper: ObjectMapper,
) {
    fun handles(name: String): Boolean = name in NAMES

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(ToolSpec(CHATS, "Lists the signed-in person's chats in this workspace, with who answers, unread, running, open requests and the chat's url.", readOnly = true))
        add(ToolSpec(MESSAGES, "Reads a chat's messages, oldest to newest, and the open request cards. after is the cursor from a previous answer; next is always returned, including on an empty page.", listOf(
            param("chat", "The chat id from orknux_chats.", true),
            param("after", "Cursor returned as next by an earlier call; omit to read from the beginning."),
            param("limit", "At most this many messages, 50 by default, 200 at most."),
        ), readOnly = true))
        add(ToolSpec(REQUESTS, "Lists the open grant requests and questions on the person's chat, with options and whether they take several choices or words.", listOf(param("chat", "The chat id.", true)), readOnly = true))
        if (scope.mayWrite) {
            add(ToolSpec(START, "Starts a chat with an agent or model in this workspace, by name or id, optionally sending a first message. The chat belongs to the signed-in caller.", listOf(
                param("agent", "Agent name or id; give this or model."),
                param("model", "Chat model name or id; give this or agent."),
                param("title", "Optional title, otherwise New chat."),
                param("message", "Optional first message."),
                param("wait_seconds", "Wait for the answer, default 60 seconds, maximum 120; zero returns as soon as the turn starts."),
            )))
            add(ToolSpec(SAY, "Sends a message to the person's own chat, waiting for an answer up to wait_seconds. A longer turn continues and can be read later with orknux_chat_messages.", listOf(
                param("chat", "The chat id.", true), param("message", "What to say.", true),
                param("wait_seconds", "Default 60 seconds, maximum 120; zero does not wait for the answer."),
            )))
            add(ToolSpec(ANSWER, "Answers one of this chat's open request cards. For a grant use decision approve or refuse; for a question give option, options, and/or text as the card allows. Grant approval requires permission to administer the workspace.", listOf(
                param("chat", "The chat id.", true), param("request", "The request id from orknux_chat_requests.", true),
                param("decision", "For a grant: approve or refuse."), param("option", "One option id for a question."),
                ToolParameterSpec("options", "Option ids for a multiple-choice question.", schema = mapOf("type" to "array", "items" to mapOf("type" to "string"))),
                param("text", "An answer in words, where the question allows it."),
            )))
            add(ToolSpec(STOP, "Stops the person's own chat's running turn, as the chat page's Stop button does.", listOf(param("chat", "The chat id.", true))))
        }
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (!access.signedIn() || scope.actor != null) return refuse("A signed-in person is needed: chats belong to their owner")
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val args = mapper.readTree(arguments.ifBlank { "{}" })
        if (!args.isObject) return refuse("The arguments must be a JSON object")
        return when (name) {
            CHATS -> list(scope)
            START -> start(scope, args)
            SAY -> say(scope, args)
            MESSAGES -> messages(scope, args)
            REQUESTS -> requests(scope, args)
            ANSWER -> answer(scope, args)
            STOP -> stop(scope, args)
            else -> refuse("There is no tool called $name")
        }
    }

    private fun list(scope: OrknuxScope): String {
        val held = api.chatSessions(scope.workspaceId)
        return json(mapOf("chats" to held.map { view ->
            val chat = owned(scope, view.id)
            val pending = pending(chat)
            mapOf(
                "id" to view.id, "title" to view.title, "agentId" to view.agentId, "agentName" to view.agentName,
                "modelId" to view.modelId, "modelName" to view.modelName, "answeredBy" to view.answeredBy,
                "lastMessageAt" to view.lastMessageAt, "unread" to view.unreadCount,
                "running" to generations.answering(view.id), "waitingOnPerson" to pending.isNotEmpty(),
                "requests" to pending.map { card(it) }, "url" to link(view.id),
            )
        }))
    }

    private fun start(scope: OrknuxScope, args: JsonNode): String {
        val agent = identifier(args, "agent")
        val model = identifier(args, "model")
        if ((agent == null) == (model == null)) return refuse("Give exactly one of agent or model, by name or id")
        val message = text(args, "message")
        if (message != null && message.isBlank()) return refuse("There is nothing to send")
        val wait = waitSeconds(args) ?: return refuse("wait_seconds must be between 0 and $MAX_WAIT seconds")
        val agentId = agent?.let { asked ->
            val found = agents.findByWorkspaceId(scope.workspaceId, Sort.by("name"))
                .filter { !it.temporary && (it.id?.toString() == asked || it.name.equals(asked, ignoreCase = true)) }
            if (found.size != 1) return refuse(if (found.isEmpty()) "There is no agent called $asked here" else "More than one agent matches $asked; give its id")
            found.single().id
        }
        val modelId = model?.let { asked ->
            val found = (models.models(scope.workspaceId) + sharing.modelsLentTo(scope.workspaceId)).distinctBy { it.id }
                .filter { it.id.toString() == asked || it.name.equals(asked, ignoreCase = true) }
            if (found.size != 1) return refuse(if (found.isEmpty()) "There is no model called $asked here" else "More than one model matches $asked; give its id")
            found.single().id
        }
        val made = api.startChat(StartChatInput(workspaceId = scope.workspaceId, title = text(args, "title"), agentId = agentId, modelId = modelId))
        if (message == null) return json(mapOf("id" to made.id, "url" to link(made.id), "running" to false))
        // Keep the new id even if starting its first turn is refused: the chat
        // already exists and should not be hidden behind a generic error.
        return try { send(scope, made.id, message, wait) } catch (failure: Exception) {
            json(mapOf("id" to made.id, "url" to link(made.id), "error" to (failure.message ?: "The message could not be sent")))
        }
    }

    private fun say(scope: OrknuxScope, args: JsonNode): String {
        val id = id(args, "chat") ?: return refuse("Give a chat id from orknux_chats")
        val message = text(args, "message")?.takeIf { it.isNotBlank() } ?: return refuse("There is nothing to send")
        val wait = waitSeconds(args) ?: return refuse("wait_seconds must be between 0 and $MAX_WAIT seconds")
        return send(scope, id, message, wait)
    }

    private fun send(scope: OrknuxScope, id: Long, message: String, wait: Long): String {
        owned(scope, id)
        // A cursor before this send, for fetching the answer without re-reading
        // the whole chat. The same page's message list is used both times.
        val before = api.chatMessages(id).size
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wait)
        val ready = stream.startForMcp(id, message, TimeUnit.SECONDS.toMillis(wait))
        // Registration includes the ledger write and can itself take a moment;
        // without this handshake a zero-wait call could report an idle chat
        // while its send had not even been claimed.
        val refused = try { ready.get(if (wait == 0L) 1L else wait, TimeUnit.SECONDS) } catch (_: TimeoutException) {
            return json(mapOf("id" to id, "url" to link(id), "running" to true, "status" to "starting", "after" to before))
        }
        if (refused != null) return json(mapOf("id" to id, "url" to link(id), "error" to refused))
        val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(0)
        if (left > 0) generations.awaitIdle(id, left)
        val current = owned(scope, id)
        val pending = pending(current)
        val all = api.chatMessages(id)
        return json(mapOf(
            "id" to id, "url" to link(id), "running" to generations.answering(id),
            "waitingOnPerson" to pending.isNotEmpty(), "requests" to pending.map { card(it) },
            "messages" to all.drop(before).mapIndexed { offset, line -> message(before + offset + 1, line) },
            "next" to all.size,
        ))
    }

    private fun messages(scope: OrknuxScope, args: JsonNode): String {
        val chatId = id(args, "chat") ?: return refuse("Give a chat id from orknux_chats")
        val chat = owned(scope, chatId)
        val all = api.chatMessages(chatId)
        if ((!args.path("after").isMissingNode && number(args, "after") == null) ||
            (!args.path("limit").isMissingNode && number(args, "limit") == null)) return refuse("after and limit must be integers")
        val after = number(args, "after") ?: 0
        val limit = number(args, "limit") ?: 50
        if (after < 0 || after > all.size || limit !in 1..200) return refuse("after must be a returned cursor and limit must be between 1 and 200")
        val page = all.drop(after.toInt()).take(limit.toInt())
        val next = after + page.size
        val pending = pending(chat)
        return json(mapOf(
            "id" to chatId, "url" to link(chatId), "messages" to page.mapIndexed { index, line -> message(after.toInt() + index + 1, line) },
            "next" to next, "more" to (next < all.size), "running" to generations.answering(chatId),
            "waitingOnPerson" to pending.isNotEmpty(), "requests" to pending.map { card(it) },
        ))
    }

    private fun requests(scope: OrknuxScope, args: JsonNode): String {
        val chatId = id(args, "chat") ?: return refuse("Give a chat id from orknux_chats")
        val pending = pending(owned(scope, chatId))
        return json(mapOf("id" to chatId, "url" to link(chatId), "waitingOnPerson" to pending.isNotEmpty(), "requests" to pending.map { card(it) }))
    }

    private fun answer(scope: OrknuxScope, args: JsonNode): String {
        val chatId = id(args, "chat") ?: return refuse("Give a chat id from orknux_chats")
        val requestId = id(args, "request") ?: return refuse("Give a request id from orknux_chat_requests")
        val chat = owned(scope, chatId)
        val request = chat.llmSessionId?.let { interactions.of(it) }?.firstOrNull { it.id == requestId }
            ?: return refuse("There is no request $requestId on this chat")
        if (request.chosen != null) return refuse("Request $requestId has already been answered")
        if (request.kind !in CARD_KINDS) return refuse("That card cannot be answered by this tool")
        val option: String?
        val options: List<String>?
        val words: String?
        if (request.kind == GrantRequestTools.KIND) {
            if (text(args, "option") != null || !args.path("options").isMissingNode || text(args, "text") != null) return refuse("For a grant give decision approve or refuse")
            option = when (text(args, "decision")?.lowercase()) {
                "approve" -> {
                    if (!access.canAdminister(scope.workspaceId)) return refuse("Only someone allowed to administer this workspace may approve a grant")
                    val offered = InteractionOptions.ids(request.options)
                    when {
                        GrantRequestTools.ACCEPT in offered -> GrantRequestTools.ACCEPT
                        GrantRequestTools.ACCEPT_AND_LOAD in offered -> GrantRequestTools.ACCEPT_AND_LOAD
                        else -> return refuse("This request offers no approval option")
                    }
                }
                "refuse" -> GrantRequestTools.REFUSE
                else -> return refuse("For a grant give decision approve or refuse")
            }
            options = null
            words = null
        } else {
            if (text(args, "decision") != null) return refuse("For a question give option, options or text, not decision")
            option = text(args, "option")
            val given = args.path("options")
            if (!given.isMissingNode && !given.isNull && !given.isArray) return refuse("options must be an array of option ids")
            if (given.isArray && given.values().any { !it.isString }) return refuse("Each option id must be text")
            options = if (given.isArray) given.values().map { it.stringValue() } else null
            words = text(args, "text")
        }
        // This is the exact mutation the card uses: handler, permission checks,
        // inbox wake and its audit all remain in that one place.
        val answered = interactionApi.answerRequest(requestId, option, options, words)
        return json(mapOf("id" to chatId, "url" to link(chatId), "request" to answered))
    }

    private fun stop(scope: OrknuxScope, args: JsonNode): String {
        val chatId = id(args, "chat") ?: return refuse("Give a chat id from orknux_chats")
        owned(scope, chatId)
        stream.interrupt(chatId)
        return json(mapOf("id" to chatId, "url" to link(chatId), "running" to generations.answering(chatId)))
    }

    private fun owned(scope: OrknuxScope, id: Long): ChatSession {
        val chat = chats.session(id)?.takeIf { it.workspaceId == scope.workspaceId }
            ?: throw IllegalArgumentException("There is no chat $id here")
        if (!ownership.owns(chat)) throw IllegalArgumentException("There is no chat $id here")
        return chat
    }

    private fun pending(chat: ChatSession): List<InteractionRequest> = chat.llmSessionId?.let(interactions::of).orEmpty()
        .filter { it.chosen == null && it.kind in CARD_KINDS }

    private fun card(request: InteractionRequest): InteractionRequestView = InteractionRequestView.of(request, interactions.dismissible(request))

    private fun message(cursor: Int, line: io.mszymanski.orknux.server.chat.ChatMessageView): Map<String, Any?> =
        mapOf("cursor" to cursor, "who" to (line.actor ?: line.role), "role" to line.role, "at" to line.at,
            "text" to if (line.role == "call") "Called ${line.actor ?: "a tool"}" else line.content,
            "url" to line.link?.url)

    private fun link(id: Long): String = LinkTools.absolute(
        address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty().ifEmpty { "http://localhost:5173" } },
        "/chat/$id",
    )
    private fun text(args: JsonNode, key: String): String? = args.path(key).takeIf { it.isString }?.stringValue()
    /**
     * An agent or model asked for by name or by id. A caller over MCP writes an
     * id as a JSON number as readily as a string, so both are taken.
     */
    private fun identifier(args: JsonNode, key: String): String? =
        (text(args, key) ?: args.path(key).takeIf { it.isIntegralNumber }?.asLong()?.toString())
            ?.trim()?.takeIf { it.isNotEmpty() }
    private fun number(args: JsonNode, key: String): Long? = args.path(key).let { node ->
        when { node.isIntegralNumber -> node.asLong(); node.isString -> node.stringValue().trim().toLongOrNull(); else -> null }
    }
    private fun id(args: JsonNode, key: String): Long? = number(args, key)?.takeIf { it > 0 }
    private fun waitSeconds(args: JsonNode): Long? {
        val node = args.path("wait_seconds")
        if (node.isMissingNode || node.isNull) return DEFAULT_WAIT
        return number(args, "wait_seconds")?.takeIf { it in 0..MAX_WAIT }
    }
    private fun json(value: Any): String = mapper.writeValueAsString(value)
    private fun refuse(why: String): String = json(mapOf("error" to why))

    companion object {
        const val CHATS = "orknux_chats"
        const val START = "orknux_start_chat"
        const val SAY = "orknux_chat_say"
        const val MESSAGES = "orknux_chat_messages"
        const val REQUESTS = "orknux_chat_requests"
        const val ANSWER = "orknux_chat_answer_request"
        const val STOP = "orknux_chat_stop"
        val WRITES = setOf(START, SAY, ANSWER, STOP)
        val NAMES = setOf(CHATS, START, SAY, MESSAGES, REQUESTS, ANSWER, STOP)
        /**
         * The cards a tool call may answer. Never a My GPT approval ([io.mszymanski.orknux.server.claude.CodexApprovals]): the Codex
         * asking may hold these very tools, and could then allow its own command. That one is a person's, in the chat.
         */
        val CARD_KINDS = setOf(GrantRequestTools.KIND, QuestionTools.KIND, ClaudeCodeQuestions.KIND)
        const val DEFAULT_WAIT = 60L
        const val MAX_WAIT = 120L
        private fun param(name: String, description: String, required: Boolean = false) = ToolParameterSpec(name, description, required)
    }
}
