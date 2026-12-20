package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.LinkTools
import io.mszymanski.orknux.server.groupchat.CreateGroupChatInput
import io.mszymanski.orknux.server.groupchat.GroupChat
import io.mszymanski.orknux.server.groupchat.GroupChatAPI
import io.mszymanski.orknux.server.groupchat.GroupChatAgentInput
import io.mszymanski.orknux.server.groupchat.GroupChatAgents
import io.mszymanski.orknux.server.groupchat.GroupChatEvent
import io.mszymanski.orknux.server.groupchat.GroupChatHub
import io.mszymanski.orknux.server.groupchat.GroupChatMessageView
import io.mszymanski.orknux.server.groupchat.GroupChatReplies
import io.mszymanski.orknux.server.groupchat.GroupChatView
import io.mszymanski.orknux.server.groupchat.GroupChats
import io.mszymanski.orknux.server.groupchat.GroupSaid
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.context.annotation.Lazy
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.TimeUnit

/**
 * A person's channels - group chats and direct conversations - over Orknux's
 * one tool surface. The Chat page remains the authority: every read and every
 * change goes through [GroupChatAPI] and [GroupChats], so membership, the
 * Channels switch, the audit line, the read receipts and the frames every open
 * page is told all hold exactly as they do for a person at their keyboard.
 * There is no second set of rules here.
 *
 * A signed-in person is needed, as for a chat: a channel is a list of people,
 * and an unattended agent has no place on one. The caller acts as itself -
 * [GroupChats.currentUser] is whoever the token belongs to - and never as a
 * name handed in with the call, for the reason [ChatMcpTools] gives. Which
 * channels answer is therefore decided by who is in them, and a channel of
 * another workspace is as absent as it is on the page: the service asks.
 *
 * The agents in a channel answer on their own when its rules call them to;
 * sending is not a request to answer. A caller who wants their replies waits
 * with orknux_channel_wait rather than guessing when one is due.
 */
@Service
class ChannelMcpTools(
    @param:Lazy private val api: GroupChatAPI,
    @param:Lazy private val chats: GroupChats,
    private val answering: GroupChatAgents,
    private val hub: GroupChatHub,
    private val agents: AgentRepository,
    private val access: WorkspaceAccess,
    private val address: InstallationAddress,
    private val web: WebProperties,
    private val mapper: ObjectMapper,
) {
    fun handles(name: String): Boolean = name in NAMES

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(ToolSpec(CHANNELS, "Lists the caller's channels - group chats and direct conversations - in this workspace: title, members with how each agent replies, unread, who is answering now, and the channel's url.", readOnly = true))
        add(ToolSpec(MESSAGES, "Reads a channel's messages oldest to newest, each with its place in the thread, who said it and its reactions, with the notices - who joined, what it was renamed - placed among them. after is the cursor from a previous answer; next is always returned, also on an empty page. Reading a channel marks it read for the caller, as opening it on the page does, so unread is 0 afterwards and their read receipt moves under the messages; unreadBefore is what was unread when the read began. unread_only reads just what they had not read.", listOf(
            param("channel", "The channel id from orknux_channels.", true),
            param("after", "Cursor returned as next by an earlier call; omit to read from the beginning."),
            param("limit", "At most this many messages, 50 by default, 200 at most."),
            param("unread_only", "True to read only what the caller had not read; they are marked read either way."),
            param("notices", "Say false to leave out the notices the page draws between the messages; they are included by default."),
        ), readOnly = true))
        add(ToolSpec(WAIT, "Waits for something new in a channel the caller is in - a message, a reaction, a notice - up to wait_seconds, and answers with what arrived and where to read on. The agents in a channel answer when its rules call them, so this is how their replies are waited for.", listOf(
            param("channel", "The channel id.", true),
            param("after", "Read on from the cursor a previous read or wait returned.", true),
            param("wait_seconds", "Default 60 seconds, maximum 300; zero answers at once with what is there now."),
        ), readOnly = true))
        if (scope.mayWrite) {
            add(ToolSpec(SEND, "Sends the caller's own message to a channel they are in. The agents in it answer on their own when the channel's rules ask them; read their replies with orknux_channel_wait.", listOf(
                param("channel", "The channel id.", true), param("message", "What to say.", true),
            )))
            add(ToolSpec(REACT, "Puts an emoji on a channel message, or takes the caller's own reaction back with off true. Answers with the message's reactions as they now are.", listOf(
                param("channel", "The channel id.", true), param("message", "The message's place in the thread, its index.", true),
                param("emoji", "One emoji, such as a thumbs up.", true), param("off", "True to take the caller's own reaction back instead of putting one on."),
            )))
            add(ToolSpec(MARK_READ, "Marks a channel read up to its newest message, as opening it on the page does: the read receipts show the caller there and its unread count goes to zero.", listOf(
                param("channel", "The channel id.", true),
            )))
            add(ToolSpec(CREATE, "Creates a channel - a group chat - in this workspace, with the caller in it, other people and agents. An agent answers when mentioned or when it judges it should, per replies.", listOf(
                param("title", "What the channel is called.", true),
                ToolParameterSpec("people", "Usernames to start it with.", schema = LIST),
                ToolParameterSpec("agents", "Agents to start it with, each {agent, replies}: agent is a name or id, replies mentioned or judges.",
                    schema = mapOf("type" to "array", "items" to mapOf("type" to "object",
                        "properties" to mapOf("agent" to mapOf("type" to "string"), "replies" to mapOf("type" to "string")),
                        "required" to listOf("agent")))),
            )))
            add(ToolSpec(ADD_MEMBER, "Adds a person or an agent as a member of a channel the caller is in. A direct conversation keeps its two people: create a channel to bring anybody else in.", listOf(
                param("channel", "The channel id.", true),
                param("username", "The person's username; give this or agent."),
                param("agent", "An agent's name or id; give this or username."),
                param("replies", "For an agent: mentioned or judges. mentioned by default."),
            )))
            add(ToolSpec(REMOVE_MEMBER, "Removes a member from a channel the caller is in, by the member id orknux_channels lists. The last person cannot be taken out.", listOf(
                param("channel", "The channel id.", true), param("member", "The member id from the channel's members.", true),
            )))
        }
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (!access.signedIn() || scope.actor != null) return refuse("A signed-in person is needed: channels belong to the people in them")
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val args = mapper.readTree(arguments.ifBlank { "{}" })
        if (!args.isObject) return refuse("The arguments must be a JSON object")
        return when (name) {
            CHANNELS -> list(scope)
            MESSAGES -> messages(args)
            WAIT -> wait(args)
            SEND -> send(args)
            REACT -> react(args)
            MARK_READ -> markRead(args)
            CREATE -> create(scope, args)
            ADD_MEMBER -> addMember(args)
            REMOVE_MEMBER -> removeMember(args)
            else -> refuse("There is no tool called $name")
        }
    }

    private fun list(scope: OrknuxScope): String {
        val held = api.groupChats(scope.workspaceId) + api.directChats(scope.workspaceId)
        return json(mapOf("channels" to held.map { view -> channelView(view) + mapOf("lastMessageAt" to view.lastMessageAt) }))
    }

    /**
     * Reading a channel is what opening it on the page does: the caller's own
     * read receipt moves to the newest message and their unread count goes to
     * zero, told live to every page following the channel - so the answer says
     * what was unread when the read began ([unreadBefore]) and stands the
     * caller among the receipts under the messages. [start] is where the window
     * opens: the cursor a previous answer gave, or the first line they had not
     * read when `unread_only` is asked.
     */
    private fun messages(args: JsonNode): String {
        val group = chats.requireMember(channel(args))
        val id = requireNotNull(group.id)
        val before = chats.unread(listOf(group), chats.currentUser())[id] ?: 0
        val said = chats.thread(group)
        val from = start(args, said.size, before)
        val page = page(id, said, args, from)
        val view = api.markGroupChatRead(id)
        return json(mapOf(
            "id" to id, "url" to link(id),
            "messages" to page,
            "notices" to notices(group, args, from),
            "next" to said.size, "more" to (from + page.size < said.size),
            "unreadBefore" to before, "unread" to view.unreadCount,
            "read" to chats.reads(group),
            "working" to working(id),
        ))
    }

    /** Where a read begins: the cursor it was given, or the first unread line. */
    private fun start(args: JsonNode, length: Int, unread: Int): Long {
        if (args.path("unread_only").isBoolean && args.path("unread_only").asBoolean())
            return (length - unread).coerceAtLeast(0).toLong()
        if (args.has("unread_only") && !args.path("unread_only").isBoolean) throw IllegalArgumentException("unread_only must be true or false")
        return number(args, "after") ?: 0
    }

    /**
     * Listening before the thread is counted, exactly as a page following a
     * channel does, so a message arriving between the two is heard rather than
     * lost; a frame for something the thread already holds is dropped by its
     * place, so nothing is told twice. A reaction, a notice or an agent moving
     * on or off does not end the wait on its own, but is told with whatever
     * does - a caller waiting to hear from an agent hears that it started.
     */
    private fun wait(args: JsonNode): String {
        val group = chats.requireMember(channel(args))
        val id = requireNotNull(group.id)
        val after = number(args, "after") ?: return refuse("Give the after cursor a read or a wait returned")
        val wait = waitSeconds(args) ?: return refuse("wait_seconds must be between 0 and $MAX_WAIT seconds")
        val frames = hub.follow(id)
        try {
            // Something new already, while the caller was not looking: answer at
            // once rather than sit out the wait for a frame that has passed.
            val already = chats.thread(group).drop(after.toInt())
            if (already.isNotEmpty()) {
                val view = api.markGroupChatRead(id)
                return json(mapOf(
                    "id" to id, "url" to link(id), "arrived" to emptyList<Map<String, Any?>>(),
                    "messages" to already.map { message(id, it) }, "next" to (after + already.size).toInt(),
                    "unread" to view.unreadCount,
                    "working" to working(id),
                ))
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wait)
            val heard = mutableListOf<Map<String, Any?>>()
            while (true) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) break
                val frame = try {
                    frames.poll(left, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } ?: break
                if (frame.event == "deleted") {
                    heard += frameOf(frame)
                    break
                }
                val at = (frame.payload as? GroupChatMessageView)?.index
                if (at != null && at < after) continue
                heard += frameOf(frame)
                if (frame.event == "message") break
            }
            val held = chats.group(id) ?: return json(mapOf("id" to id, "deleted" to true, "arrived" to heard))
            val thread = chats.thread(held)
            // What a wait hands over was shown, so it is read, as the page's
            // window is read while somebody looks at it.
            val view = api.markGroupChatRead(id)
            return json(mapOf(
                "id" to id, "url" to link(id),
                "arrived" to heard,
                "messages" to thread.drop(after.toInt()).map { message(id, it) },
                "next" to thread.size,
                "unread" to view.unreadCount,
                "working" to working(id),
            ))
        } finally {
            hub.leave(id, frames)
        }
    }

    private fun send(args: JsonNode): String {
        val id = channel(args)
        val message = text(args, "message")?.takeIf { it.isNotBlank() } ?: return refuse("There is nothing to send")
        val said = api.sendGroupChatMessage(id, message)
        return json(mapOf("id" to id, "url" to link(id), "index" to said.index, "at" to said.at, "working" to working(id)))
    }

    private fun react(args: JsonNode): String {
        val id = channel(args)
        val index = number(args, "message")?.toInt() ?: return refuse("Give the message's place in the thread from orknux_channel_messages")
        val emoji = text(args, "emoji") ?: return refuse("A reaction is one emoji, such as a thumbs up")
        val reactions = api.reactToGroupChatMessage(id, index, emoji, on = !args.path("off").asBoolean(false))
        return json(mapOf("id" to id, "message" to index, "reactions" to reactions))
    }

    private fun markRead(args: JsonNode): String {
        val group = chats.requireMember(channel(args))
        val view = api.markGroupChatRead(requireNotNull(group.id))
        val me = chats.currentUser()
        return json(mapOf(
            "id" to view.id, "url" to link(view.id), "unread" to view.unreadCount,
            "read" to chats.reads(group).filter { it.username == me },
        ))
    }

    private fun create(scope: OrknuxScope, args: JsonNode): String {
        val title = text(args, "title")?.takeIf { it.isNotBlank() } ?: return refuse("A channel needs a title")
        val people = stringList(args, "people") ?: return refuse("people must be an array of usernames")
        val wanted = args.path("agents")
        if (!wanted.isMissingNode && !wanted.isNull && !wanted.isArray) return refuse("agents must be an array of {agent, replies}")
        val theAgents = if (wanted.isArray) wanted.values().map { ask ->
            if (!ask.isObject) return refuse("Each agent is {agent, replies}")
            GroupChatAgentInput(askedAgent(scope.workspaceId, ask.path("agent")), replies(ask.path("replies")))
        } else emptyList()
        return json(channelView(api.createGroupChat(
            CreateGroupChatInput(workspaceId = scope.workspaceId, title = title, people = people, agents = theAgents),
        )))
    }

    private fun addMember(args: JsonNode): String {
        val group = chats.requireMember(channel(args))
        val username = text(args, "username")
        val agent = identifier(args, "agent")
        if ((username == null) == (agent == null)) return refuse("Give exactly one of username or agent")
        val id = requireNotNull(group.id)
        val view = if (username != null) {
            api.addGroupChatPerson(id, username)
        } else {
            api.addGroupChatAgent(id, askedAgent(group.workspaceId, args.path("agent")), replies(args.path("replies")))
        }
        return json(channelView(view))
    }

    private fun removeMember(args: JsonNode): String {
        val id = channel(args)
        val member = id(args, "member") ?: return refuse("Give the member id from orknux_channels")
        return json(channelView(api.removeGroupChatMember(id, member)))
    }

    /** The channel, worded as though it were not there for anybody outside it, as every read words it. */
    private fun channel(args: JsonNode): Long {
        val asked = id(args, "channel") ?: throw IllegalArgumentException("Give a channel id from orknux_channels")
        return requireNotNull(chats.requireMember(asked).id)
    }

    private fun askedAgent(workspaceId: Long, node: JsonNode): Long {
        val named = (node.takeIf { it.isString }?.stringValue() ?: node.takeIf { it.isIntegralNumber }?.asLong()?.toString())
            ?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Give an agent by name or id")
        val found = agents.findByWorkspaceId(workspaceId, Sort.by("name"))
            .filter { !it.temporary && (it.id?.toString() == named || it.name.equals(named, ignoreCase = true)) }
        if (found.isEmpty()) throw IllegalArgumentException("There is no agent called $named here")
        if (found.size > 1) throw IllegalArgumentException("More than one agent matches $named; give its id")
        return requireNotNull(found.single().id)
    }

    private fun replies(node: JsonNode): GroupChatReplies = when (node.takeIf { it.isString }?.stringValue()?.trim()?.lowercase()) {
        null, "", "mentioned" -> GroupChatReplies.MENTIONED
        "judges" -> GroupChatReplies.JUDGES
        else -> throw IllegalArgumentException("replies is mentioned or judges")
    }

    private fun notices(group: GroupChat, args: JsonNode, after: Long): List<Map<String, Any?>> {
        if (args.path("notices").isBoolean && !args.path("notices").asBoolean()) return emptyList()
        return chats.notices(group).filter { it.messageIndex >= after }
            .map { notice -> mapOf("amongMessagesFrom" to notice.messageIndex, "text" to notice.text, "at" to notice.saidAt.toString()) }
    }

    private fun page(groupId: Long, said: List<GroupSaid>, args: JsonNode, from: Long): List<Map<String, Any?>> {
        if ((!args.path("after").isMissingNode && number(args, "after") == null) ||
            (!args.path("limit").isMissingNode && number(args, "limit") == null)) throw IllegalArgumentException("after and limit must be integers")
        val limit = number(args, "limit") ?: 50
        if (from < 0 || from > said.size || limit !in 1..200) throw IllegalArgumentException("after must be a returned cursor and limit must be between 1 and 200")
        return said.drop(from.toInt()).take(limit.toInt()).map { message(groupId, it) }
    }

    private fun message(groupId: Long, said: GroupSaid) = mapOf(
        "index" to said.index, "who" to said.authorName, "username" to said.userId, "agentId" to said.agentId,
        "at" to said.at?.toString(), "text" to said.content,
        "reactions" to chats.reactionsOn(groupId, said.index).map { mapOf("emoji" to it.emoji, "by" to it.authorName) },
    )

    private fun frameOf(frame: GroupChatEvent) = mapOf("event" to frame.event, "payload" to frame.payload)
    private fun working(id: Long) = answering.working(id).map { mapOf("agentId" to it.agentId, "name" to it.name) }

    private fun channelView(view: GroupChatView): Map<String, Any?> = mapOf(
        "id" to view.id, "title" to view.title, "direct" to view.direct, "unread" to view.unreadCount,
        "members" to view.members.map { mapOf("id" to it.id, "kind" to it.kind, "username" to it.username,
            "agentId" to it.agentId, "name" to it.name, "replies" to it.replies, "mention" to it.mention) },
        "mayDelete" to view.mayDelete, "working" to working(view.id), "url" to link(view.id),
    )

    private fun link(id: Long): String = LinkTools.absolute(
        address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty().ifEmpty { "http://localhost:5173" } },
        "/chat/group/$id",
    )

    private fun text(args: JsonNode, key: String): String? = args.path(key).takeIf { it.isString }?.stringValue()
    private fun identifier(args: JsonNode, key: String): String? =
        (text(args, key) ?: args.path(key).takeIf { it.isIntegralNumber }?.asLong()?.toString())
            ?.trim()?.takeIf { it.isNotEmpty() }
    private fun stringList(args: JsonNode, key: String): List<String>? = args.path(key).let { node ->
        when {
            node.isMissingNode || node.isNull -> emptyList()
            !node.isArray -> null
            node.values().any { !it.isString } -> null
            else -> node.values().map { it.stringValue() }
        }
    }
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
        const val CHANNELS = "orknux_channels"
        const val MESSAGES = "orknux_channel_messages"
        const val WAIT = "orknux_channel_wait"
        const val SEND = "orknux_channel_send"
        const val REACT = "orknux_channel_react"
        const val MARK_READ = "orknux_channel_mark_read"
        const val CREATE = "orknux_channel_create"
        const val ADD_MEMBER = "orknux_channel_add_member"
        const val REMOVE_MEMBER = "orknux_channel_remove_member"
        val WRITES = setOf(SEND, REACT, MARK_READ, CREATE, ADD_MEMBER, REMOVE_MEMBER)
        val NAMES = setOf(CHANNELS, MESSAGES, WAIT) + WRITES
        const val DEFAULT_WAIT = 60L
        /** Longer than a chat's wait: an agent in a channel may be queued behind another's turn. */
        const val MAX_WAIT = 300L
        private val LIST = mapOf("type" to "array", "items" to mapOf("type" to "string"))
        private fun param(name: String, description: String, required: Boolean = false) = ToolParameterSpec(name, description, required)
    }
}
