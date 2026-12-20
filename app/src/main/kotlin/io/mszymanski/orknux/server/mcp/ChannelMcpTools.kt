package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.groupchat.GroupChat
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
                    "author, time, text, the emoji put on it, and - where it is a reply - the message it quotes " +
                    "(id, author, a snippet, or that it was deleted). Reading marks the channel read for you.",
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
                        "work as in the page, so naming an agent makes it answer. With reply_to it answers that message " +
                        "by quoting it, as Teams does: the quote is kept with it, and its author is notified as a mention " +
                        "notifies. Answers the new message's id and url.",
                    parameters = listOf(
                        ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                        ToolParameterSpec("message", "What to say.", required = true),
                        ToolParameterSpec("reply_to", "The id of the message to answer, as $READ shows it; omit to say it to the channel.", required = false),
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
            SEND -> send(group, args)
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
        "url" to link("/chat/group/$channel?message=${message.index}"),
    )

    private fun send(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val said = text(args, "message") ?: return refuse("There is nothing to send")
        val replyTo = args.path("reply_to").let { node ->
            when {
                node.isNull || node.isMissingNode -> null
                node.isNumber -> node.asInt()
                node.isString && node.stringValue().isBlank() -> null
                node.isString -> node.stringValue().trim().toIntOrNull() ?: return refuse("reply_to is a message id, a number as $READ shows it")
                else -> return refuse("reply_to is a message id, a number as $READ shows it")
            }
        }
        val sent = api.sendGroupChatMessage(id, said, replyTo)
        return json(
            mapOf(
                "id" to sent.index,
                "channel" to id,
                "replyTo" to replyTo,
                "quote" to sent.quote?.let { mapOf("id" to it.index, "author" to it.authorName, "snippet" to snippet(it.text.orEmpty())) },
                "url" to link("/chat/group/$id?message=${sent.index}"),
            ),
        )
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
