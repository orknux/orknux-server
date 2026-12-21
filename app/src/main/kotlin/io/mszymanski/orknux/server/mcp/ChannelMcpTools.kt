package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.groupchat.GroupChat
import io.mszymanski.orknux.server.groupchat.GroupChatAttachments
import io.mszymanski.orknux.server.llm.LlmSessionStore
import io.mszymanski.orknux.server.llm.TemporaryFiles
import io.mszymanski.orknux.server.groupchat.GroupChatAPI
import io.mszymanski.orknux.server.groupchat.GroupChatMessageView
import io.mszymanski.orknux.server.groupchat.GroupChats
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * A channel over Orknux's one tool surface: reading it, and saying something in it - optionally as a reply
 * that quotes a message of it.
 *
 * The page stays the authority. A message is sent through [GroupChatAPI.sendGroupChatMessage], the mutation
 * the composer calls, so the member check, the live frame every open page hears, the notification to the
 * author of a quoted message and the agents woken by an @ are the page's own and not a copy. A channel is
 * the signed-in person's: only one they are in is read or written, and a caller with no person behind it
 * (an agent working a task, which carries a synthetic actor) has none.
 *
 * A message is addressed by its `id`: its place in the channel, from nought, which is how the page and
 * `reply_to` name one. Reading shows each message's quoted message inline - id, author and a snippet, or
 * that it was deleted - in the same answer, never through a tool of its own.
 */
@Service
class ChannelMcpTools(
    @param:Lazy private val api: GroupChatAPI,
    private val chats: GroupChats,
    private val access: WorkspaceAccess,
    private val address: InstallationAddress,
    private val web: WebProperties,
    private val mapper: ObjectMapper,
    /** Where a picture or file sent with a message is filed: the one attachment store, as the page's upload. */
    private val files: GroupChatAttachments,
    /** What a key in the caller's store holds, for a picture sent by its key. */
    private val kept: LlmSessionStore,
    private val mcpFiles: McpFiles,
    private val temporary: TemporaryFiles,
    /** Woken as a message is put in a channel, for [WAIT]. */
    private val bell: io.mszymanski.orknux.server.groupchat.ChannelBell,
    private val tuning: io.mszymanski.orknux.server.tuning.Tuning,
) {

    fun handles(name: String): Boolean = name == READ || name == SEND || name == WAIT

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = READ,
                description = "Reads a channel's messages, oldest first: each with its id (its place in the channel), " +
                    "author, time, text, the emoji put on it, the pictures and files it came with - each with its id, name, " +
                    "type, size and a link to fetch it - and, where it is a reply, the message it quotes " +
                    "(id, author, a snippet, or that it was deleted) and, where it made an @all or @online mention, who that " +
                    "mention reached, and where it is a reply in a thread, the id of the message that opened it (thread), " +
                    "or on a message that opened one, how many replies it holds (replies). Reading marks the channel read for you.",
                parameters = listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("after", "Only messages after this id; omit to read from the beginning.", required = false),
                    ToolParameterSpec("limit", "At most this many messages, $SOME by default and $MOST at most; the newest ones when there are more.", required = false),
                ),
                readOnly = true,
            ),
        )
        add(
            ToolSpec(
                name = WAIT,
                description = "Waits for a channel's next message from somebody else and answers with it, as $READ does - or with " +
                    "none after about ${tuning[io.mszymanski.orknux.server.tuning.Tunable.CHANNEL_WAIT_SECONDS]} seconds, when you ask again with the same \"after\" " +
                    "(the \"next\" of the last answer). This is how a client that cannot be pushed to - Codex, say - hears a channel as it " +
                    "happens, without looking now and then: call it in a loop, say something with $SEND when a message is for you.",
                parameters = listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("after", "Wait for messages after this id, as $READ's \"next\" gives it; omit to wait for what is said from now on.", required = false),
                ),
                readOnly = true,
            ),
        )
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = SEND,
                    description = "Says something in a channel you are in, as you. Markdown is rendered and @name mentions " +
                        "work as in the page, so naming an agent makes it answer. @all notifies everybody in the channel " +
                        "and @online everybody in it who is online now - people with the workspace open or an MCP client " +
                        "connected, agents that are enabled; they are for notifying people, so the agents they reach " +
                        "answer only where the channel's setting says so, and the answer names who the message reached. With reply_to it answers that message " +
                        "by quoting it, as Teams does: the quote is kept with it, and its author is notified as a mention " +
                        "notifies. With thread it is a reply in the thread of that message, not in the channel itself; a reply " +
                        "in a thread may quote as well. With attachments it sends pictures and files with the message: each by the key of a file you keep " +
                        "(contentKey, as ${FileTools.KEEP} answers) or as base64 with its name and type. Answers the new message's id, url and " +
                        "the attachments it carries.",
                    parameters = listOf(
                        ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                        ToolParameterSpec("message", "What to say; may be left out when there are attachments.", required = false),
                        ToolParameterSpec("reply_to", "The id of the message to answer by quoting it, as $READ shows it; omit to quote nothing.", required = false),
                        ToolParameterSpec(
                            "thread",
                            "The id of a message whose thread to reply in, as $READ shows it; a reply's id is its thread's. Omit to say it in the channel.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "attachments",
                            "Pictures and files to send with the message, each {\"contentKey\": \"temp.12\"} for a file you keep " +
                                "(its name and type are the file's own; give filename or contentType to say otherwise), or " +
                                "{\"base64\": \"...\", \"filename\": \"chart.png\", \"contentType\": \"image/png\"}.",
                            required = false,
                            schema = mapOf(
                                "type" to "array",
                                "items" to mapOf(
                                    "type" to "object",
                                    "properties" to mapOf(
                                        "contentKey" to mapOf("type" to "string"),
                                        "base64" to mapOf("type" to "string"),
                                        "filename" to mapOf("type" to "string"),
                                        "contentType" to mapOf("type" to "string"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (!access.signedIn() || scope.actor != null) return refuse("A signed-in person is needed: a channel is read and written as one of its members")
        if (name == SEND && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments must be a JSON object")
        val group = channel(scope, args) ?: return refuse("There is no channel ${text(args, "channel") ?: ""} you are in, in this workspace".replace("  ", " "))
        return when (name) {
            READ -> read(group, args)
            WAIT -> waitFor(group, args)
            SEND -> send(scope, group, args)
            else -> refuse("There is no tool called $name")
        }
    }

    /** The channel named by id or by title that the caller is in, in this workspace; a direct conversation is not one. */
    private fun channel(scope: OrknuxScope, args: JsonNode): GroupChat? {
        val asked = text(args, "channel")?.trim() ?: return null
        val me = chats.currentUser()
        val mine = chats.groupsOf(scope.workspaceId, me)
        return mine.firstOrNull { it.id?.toString() == asked } ?: mine.firstOrNull { it.title.equals(asked, ignoreCase = true) }
    }

    private fun read(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val after = number(args, "after") ?: -1
        val limit = (number(args, "limit") ?: SOME.toLong()).coerceIn(1, MOST.toLong()).toInt()
        val everything = api.groupChatMessages(id)
        val unseen = everything.filter { it.index > after }
        val page = unseen.takeLast(limit)
        chats.markRead(group, chats.currentUser())
        return json(
            mapOf(
                "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                "messages" to page.map { message(id, it) },
                // Where to go on from, also on an empty page; and whether the page left older ones out.
                "next" to (page.lastOrNull()?.index ?: after),
                "more" to (unseen.size > page.size),
            ),
        )
    }

    /**
     * The next message from somebody else, waited for. The caller's own words are not "next": they were
     * there when they said them. A message is answered as [read] answers it, and the place to go on from.
     */
    private fun waitFor(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val me = chats.currentUser()
        val after = number(args, "after")?.toInt() ?: chats.lastIndex(id) ?: -1
        val seconds = tuning[io.mszymanski.orknux.server.tuning.Tunable.CHANNEL_WAIT_SECONDS].toLong()
        val found = bell.waitFor(id, seconds) { if (chats.saidByOthersAfter(id, after, me)) true else null }
        val page = if (found == true) api.groupChatMessages(id).filter { it.index > after }.takeLast(MOST) else emptyList()
        if (page.isNotEmpty()) chats.markRead(group, me)
        return json(
            mapOf(
                "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                "messages" to page.map { message(id, it) },
                "next" to (page.lastOrNull()?.index ?: after),
                "waited" to page.isEmpty(),
            ),
        )
    }

    private fun message(channel: Long, message: GroupChatMessageView): Map<String, Any?> = linkedMapOf(
        "id" to message.index,
        "author" to mapOf(
            "name" to message.authorName,
            "kind" to if (message.agentId != null) "agent" else "person",
            "username" to message.username,
        ),
        "at" to message.at,
        "text" to message.content,
        "reactions" to message.reactions.groupBy { it.emoji }.map { (emoji, who) -> mapOf("emoji" to emoji, "by" to who.map { it.name }) },
        // The message it answers, inline: the same answer, no tool of its own.
        "quote" to message.quote?.let { quote ->
            if (quote.deleted) {
                mapOf("id" to quote.index, "author" to quote.authorName, "deleted" to true)
            } else {
                mapOf("id" to quote.index, "author" to quote.authorName, "snippet" to snippet(quote.text.orEmpty()), "deleted" to false)
            }
        },
        // What it came with, inline: the same answer, no tool of its own.
        "attachments" to message.attachments.map { attachment(it.id, it.filename, it.contentType, it.sizeBytes) },
        "url" to link("/chat/group/$channel?message=${message.index}"),
        // Threads: which one a reply is in, and how many replies one that opened a thread has. Left out where neither.
        "thread" to message.parentIndex,
        "replies" to message.replyCount.takeIf { it > 0 },
        // @all / @online: which, and who it reached when it was said - names, people and agents apart.
        "reached" to reachedOf(message.groupMention, message.reached),
    )

    private fun attachment(id: Long, filename: String, contentType: String, size: Long): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "filename" to filename,
        "contentType" to contentType,
        "size" to size,
        "url" to link("/api/attachments/$id"),
    )

    /** What a group mention reached, as an answer says it; null for a message that made none. */
    private fun reachedOf(mention: io.mszymanski.orknux.server.groupchat.GroupMention?, reached: List<io.mszymanski.orknux.server.groupchat.GroupChatReachedView>): Map<String, Any?>? =
        mention?.let {
            mapOf(
                "mention" to "@${it.word}",
                "people" to reached.filter { who -> who.username != null }.map { who -> who.name },
                "agents" to reached.filter { who -> who.agentId != null }.map { who -> who.name },
            )
        }

    private fun send(scope: OrknuxScope, group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val said = text(args, "message").orEmpty()
        val sending = args.path("attachments")
        if (said.isEmpty() && !(sending.isArray && sending.size() > 0)) return refuse("There is nothing to send")
        val replyTo = messageId(args, "reply_to").getOrElse { return refuse("reply_to is a message id, a number as $READ shows it") }
        val thread = messageId(args, "thread").getOrElse { return refuse("thread is a message id, a number as $READ shows it") }
        // Filed before the message is said, all of them or none: a file that cannot be read says so and nothing is sent.
        val filed = mutableListOf<ChatAttachment>()
        if (sending.isArray) {
            for (one in sending) {
                when (val made = file(scope, group, one)) {
                    is Filed.Kept -> filed += made.attachment
                    is Filed.Refused -> {
                        filed.forEach { files.discard(group, requireNotNull(it.id)) }
                        return refuse(made.says)
                    }
                }
            }
        }
        files.audited(group, filed)
        val sent = api.sendGroupChatMessage(id, said, replyTo, filed.map { requireNotNull(it.id) }, thread)
        return json(
            mapOf(
                "id" to sent.index,
                "attachments" to sent.attachments.map { attachment(it.id, it.filename, it.contentType, it.sizeBytes) },
                "channel" to id,
                "replyTo" to replyTo,
                "thread" to sent.parentIndex,
                "quote" to sent.quote?.let { mapOf("id" to it.index, "author" to it.authorName, "snippet" to snippet(it.text.orEmpty())) },
                "reached" to reachedOf(sent.groupMention, sent.reached),
                "url" to link("/chat/group/$id?message=${sent.index}"),
            ),
        )
    }

    /** A message id given as [name]: absent or blank is null, a number or a numeral is that, anything else a failure. */
    private fun messageId(args: JsonNode, name: String): Result<Int?> = args.path(name).let { node ->
        when {
            node.isNull || node.isMissingNode -> Result.success(null)
            node.isNumber -> Result.success(node.asInt())
            node.isString && node.stringValue().isBlank() -> Result.success(null)
            node.isString -> node.stringValue().trim().toIntOrNull()?.let { Result.success(it) } ?: Result.failure(IllegalArgumentException(name))
            else -> Result.failure(IllegalArgumentException(name))
        }
    }

    private sealed interface Filed {
        data class Kept(val attachment: ChatAttachment) : Filed
        data class Refused(val says: String) : Filed
    }

    /**
     * One of the message's attachments filed in the channel: the bytes of a file the caller keeps, by its key,
     * or the base64 they sent, through the same door the page's upload uses - the attachment store, its
     * switch and its size limit. The name and type are the file's own where it has them, and what the caller
     * said otherwise.
     */
    private fun file(scope: OrknuxScope, group: GroupChat, one: JsonNode): Filed {
        if (!one.isObject) return Filed.Refused("Each attachment is an object: {\"contentKey\": ...} or {\"base64\": ..., \"filename\": ..., \"contentType\": ...}")
        val key = text(one, "contentKey")
        val encoded = text(one, "base64")
        if ((key == null) == (encoded == null)) return Filed.Refused("Each attachment gives its bytes once: as contentKey, or as base64")
        val said = text(one, "filename")?.trim()
        val typed = text(one, "contentType")
        try {
            if (encoded != null) {
                val name = said ?: return Filed.Refused("An attachment given as base64 needs a filename, such as chart.png")
                val bytes = runCatching { java.util.Base64.getMimeDecoder().decode(encoded.substringAfter("base64,").trim()) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() } ?: return Filed.Refused("The base64 of $name is not readable")
                return Filed.Kept(files.file(group, name, typed, bytes.size.toLong(), bytes.inputStream()))
            }
            val session = scope.session ?: mcpFiles.sessionOf(scope.workspaceId, chats.currentUser(), create = false)
                ?: return Filed.Refused("Nothing is kept under $key: you keep no files here")
            val content = kept.content(session, requireNotNull(key))
                ?: return Filed.Refused(kept.nothingUnder(session, key))
            val own = TemporaryFiles.idOf(key)?.let { temporary.live(it) }
            val name = said ?: own?.filename ?: return Filed.Refused("Say what $key is called: filename, such as chart.png")
            return Filed.Kept(files.file(group, name, typed ?: content.kind?.contentType, content.size, content.open()))
        } catch (refusal: RuntimeException) {
            // The limit, attachments being off: said in the words the page's upload says them in.
            return Filed.Refused(refusal.message ?: "That attachment could not be kept")
        }
    }

    private fun snippet(words: String): String {
        val flat = words.replace(Regex("\\s+"), " ").trim()
        return if (flat.length > SNIPPET) flat.take(SNIPPET - 1) + "…" else flat
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun json(value: Any): String = mapper.writeValueAsString(value)

    private fun refuse(says: String): String = json(mapOf("error" to says))

    /** A string argument however it was sent; numbers a model wrote as numbers are read as their text. */
    private fun text(args: JsonNode, name: String): String? = args.path(name).let {
        when {
            it.isString -> it.stringValue()
            it.isNumber -> it.asLong().toString()
            else -> null
        }
    }?.takeIf { it.isNotBlank() }

    private fun number(args: JsonNode, name: String): Long? = args.path(name).let {
        if (it.isNumber) it.asLong() else it.asString("").trim().toLongOrNull()
    }

    companion object {
        const val READ = "orknux_channel_read"
        const val SEND = "orknux_channel_send"
        const val WAIT = "orknux_channel_wait"

        /** How many messages a read answers by default, and at most. */
        const val SOME = 50
        const val MOST = 200

        /** How much of a quoted message an answer shows: the gist, as a card does. */
        const val SNIPPET = 200
    }
}
