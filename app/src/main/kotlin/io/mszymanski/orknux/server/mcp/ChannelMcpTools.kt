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
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.groupchat.GroupChatReactionFrame
import io.mszymanski.orknux.server.groupchat.GroupChatReactionView
import io.mszymanski.orknux.server.groupchat.CreateGroupChatInput
import io.mszymanski.orknux.server.groupchat.GroupChatAgentInput
import io.mszymanski.orknux.server.groupchat.GroupChatAgents
import io.mszymanski.orknux.server.groupchat.GroupChatEvent
import io.mszymanski.orknux.server.groupchat.GroupChatHub
import io.mszymanski.orknux.server.groupchat.GroupChatNoticeView
import io.mszymanski.orknux.server.groupchat.GroupChatReplies
import io.mszymanski.orknux.server.groupchat.GroupChatView
import io.mszymanski.orknux.server.groupchat.GroupChats
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.context.annotation.Lazy
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.TimeUnit

/**
 * A channel over Orknux's one tool surface: reading it, and saying something in it - optionally as a reply
 * that quotes a message of it.
 *
 * The page stays the authority. A message is sent through [GroupChatAPI.sendGroupChatMessage], the mutation
 * the composer calls, so the member check, the live frame every open page hears, the notification to the
 * author of a quoted message and the agents woken by an @ are the page's own and not a copy. A channel is
 * the signed-in person's: only one they are in is read or written.
 *
 * An agent's are the ones *it* is a member of, wherever it is working - somebody's chat, a task, a workflow -
 * and it reads and speaks there as itself (#140): see [asAgent]. Who it is comes from its own tool call
 * ([OrknuxScope.agentId]), never from the person it is talking to, whose channels it does not borrow, and
 * never from a name. Making a channel and moving its members stay a person's.
 *
 * A message is addressed by its `id`: its place in the channel, from nought, which is how the page and
 * `reply_to` name one. Reading shows each message's quoted message inline - id, author and a snippet, or
 * that it was deleted - in the same answer, never through a tool of its own. The same `id` is the
 * cursor: `after` is a message id, and an answer's `next` is the id to ask with next, in the read, the
 * wait and the reaction alike.
 *
 * Beside those two, the rest of what the Chat page does to a channel: [CHANNELS] lists the caller's own,
 * [WAIT] sits on one for what arrives next - which is how the agents in it are waited for, since they
 * answer on their own when its rules call them - [REACT] puts an emoji on a message or takes the caller's
 * own back, and [MARK_READ] spends the unread where the caller does not want the messages; [CREATE],
 * [ADD_MEMBER] and [REMOVE_MEMBER] make a channel and move its members. Each is the page's own service
 * again, over a channel only ever one the caller is in: one of another workspace, or one they were never
 * added to, is as absent here as it is on their page, because the service is what asks.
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
    /** Who is answering in a channel now, so an answer can say where to look next. */
    @param:Lazy private val answering: GroupChatAgents,
    /** The frames every page following a channel is told, which is what a wait sits on. */
    @param:Lazy private val hub: GroupChatHub,
    /** For an agent added to a channel by its name rather than by its id. */
    private val agents: AgentRepository,
    /** The rows of what was sent to a channel, for [ATTACHMENT]. */
    private val attachmentRows: io.mszymanski.orknux.server.attachment.ChatAttachmentRepository,
    /** Where those files' bytes are, for [ATTACHMENT]. */
    private val stored: io.mszymanski.orknux.server.attachment.AttachmentStore,
) {

    fun handles(name: String): Boolean = name in NAMES

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = READ,
                description = "Reads a channel's messages, oldest first: each with its id (its place in the channel), " +
                    "author, time, text, the emoji put on it, the pictures and files it came with - each with its id, name, " +
                    "type, size and a link to fetch it - and, where it is a reply, the message it quotes " +
                    "(id, author, a snippet, or that it was deleted) and, where it made an @all or @online mention, who that " +
                    "mention reached, where it is a reply in a thread, the id of the message that opened it (thread), " +
                    "or on a message that opened one, how many replies it holds (replies). Reading marks the channel read for you, " +
                    "and `unread_only` reads from where your own read receipt stands rather than from a cursor you have to remember.", 
                parameters = listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("after", "Only messages after this id; omit to read from the beginning.", required = false),
                    ToolParameterSpec("limit", "At most this many messages, $SOME by default and $MOST at most; the newest ones when there are more.", required = false),
                    ToolParameterSpec(
                        "unread_only",
                        "Only what you had not read yet, from where your own read receipt stands, rather than from an " +
                            "`after` cursor you have to remember. The receipt is the cursor.",
                        required = false,
                        schema = mapOf("type" to "boolean"),
                    ),
                ),
                readOnly = true,
            ),
        )
        add(
            ToolSpec(
                name = SEARCH,
                description = "Searches a channel's messages (including thread replies) by case-insensitive substring match " +
                    "on message text or author name, newest first. Does not mark the channel read.",
                parameters = listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("query", "The text to search for.", required = true),
                    ToolParameterSpec("limit", "At most this many matches, $SOME by default and $MOST at most.", required = false),
                ),
                readOnly = true,
            ),
        )
        add(
            ToolSpec(
                name = ATTACHMENT,
                description = "Reads a file sent in a channel you are in, by the attachment id $READ shows beside its " +
                    "message. A text file - CSV, JSON, a log, Markdown - answers its text, in windows of max_chars: when " +
                    "nextOffset is set, pass it as offset to read on. A picture answers as the picture where the caller " +
                    "can be shown one. Any other file, and any file given a key, is kept by reference in your own value " +
                    "store under that key (attachment.<id> by default), for a tool that reads its type to be handed. " +
                    "A file whose message was deleted is not read.",
                parameters = listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("attachment", "The attachment's id, from the message's attachments.", required = true),
                    ToolParameterSpec("offset", "Where to start reading the text, from nextOffset; 0 by default.", required = false),
                    ToolParameterSpec("max_chars", "The most characters of text to answer, $WINDOW by default and $MOST_CHARS at most.", required = false),
                    ToolParameterSpec("key", "Also keep the file in your value store under this key, for another tool.", required = false),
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
            add(
                ToolSpec(
                    REACT,
                    "Puts an emoji on a channel message as you, or takes your own back with off true. Answers "
                        + "the message's reactions as they now stand.",
                    listOf(
                        ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                        ToolParameterSpec("message", "The message's id, as $READ shows it.", required = true),
                        ToolParameterSpec("emoji", "One emoji, such as a thumbs up.", required = true),
                        ToolParameterSpec("off", "True to take your own reaction back instead of putting one on.", required = false),
                    ),
                ),
            )
            add(
                ToolSpec(
                    MARK_READ,
                    "Marks a channel read up to its newest message, as $READ does and as opening it on the page "
                        + "does: your read receipt moves under the messages, told live to everybody in the channel, "
                        + "and your unread goes to zero. For wanting the receipt without the messages.",
                    listOf(ToolParameterSpec("channel", "The channel's id, or its name.", required = true)),
                ),
            )
            add(
                ToolSpec(
                    CREATE,
                    "Creates a channel - a group chat - in this workspace, with you in it, other people and "
                        + "agents. An agent answers when it is mentioned, or when it judges it should, per replies.",
                    listOf(
                        ToolParameterSpec("title", "What the channel is called.", required = true),
                        ToolParameterSpec("people", "Usernames to start it with.", required = false, schema = LIST),
                        ToolParameterSpec(
                            "agents",
                            "Agents to start it with, each {\"agent\": ..., \"replies\": ...}: agent is a name or "
                                + "an id, replies mentioned or judges.",
                            required = false,
                            schema = mapOf(
                                "type" to "array",
                                "items" to mapOf(
                                    "type" to "object",
                                    "properties" to mapOf(
                                        "agent" to mapOf("type" to "string"),
                                        "replies" to mapOf("type" to "string"),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    ADD_MEMBER,
                    "Adds a person or an agent to a channel you are in. A direct conversation keeps its two "
                        + "people: create a channel to bring anybody else in.",
                    listOf(
                        ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                        ToolParameterSpec("username", "The person's username; give this or agent.", required = false),
                        ToolParameterSpec("agent", "An agent's name or id; give this or username.", required = false),
                        ToolParameterSpec("replies", "For an agent: mentioned or judges. mentioned by default.", required = false),
                    ),
                ),
            )
            add(
                ToolSpec(
                    REMOVE_MEMBER,
                    "Removes a member from a channel you are in, by the member id $CHANNELS lists. The last "
                        + "person cannot be taken out.",
                    listOf(
                        ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                        ToolParameterSpec("member", "The member id, from the channel's members.", required = true),
                    ),
                ),
            )
        }
        add(
            ToolSpec(
                CHANNELS,
                "Lists the channels you are in in this workspace - group chats and direct conversations - each "
                    + "with its members (people and agents, and how each agent replies), your unread, who is "
                    + "answering now, its last message and its url.",
                readOnly = true,
            ),
        )
        add(
            ToolSpec(
                WAIT,
                "Waits for something new in a channel you are in - a message, a reaction, a notice - for up to "
                    + "wait_seconds, then answers with the messages that came since after, the events that "
                    + "arrived, and where to read on. The agents in a channel answer when its rules call them, so "
                    + "this is how their replies are waited for rather than polled for; something already there "
                    + "when the wait begins is answered at once. Like a read, this marks the channel read.",
                listOf(
                    ToolParameterSpec("channel", "The channel's id, or its name.", required = true),
                    ToolParameterSpec("after", "Where to read on from: the next a read or a wait returned.", required = true),
                    ToolParameterSpec(
                        "wait_seconds",
                        "At most this long, $DEFAULT_WAIT by default and $MAX_WAIT at most; 0 answers at once with " +
                            "what is there now.",
                        required = false,
                    ),
                ),
                readOnly = true,
            ),
        )
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        val agent = scope.agentId?.let { agents.findByIdOrNull(it) }?.takeIf { it.workspaceId == scope.workspaceId }
        if (agent == null && (!access.signedIn() || scope.actor != null)) {
            return refuse("A signed-in person is needed: a channel is read and written as one of its members")
        }
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments must be a JSON object")
        if (agent != null) return asAgent(scope, agent, name, args)
        // Everything but making a channel is about one the caller named, resolved here once so that
        // every tool refuses a channel it cannot see in the same words. `create` names none: the
        // channel it answers with is the one it just made.
        val group =
            if (name == CREATE || name == CHANNELS) null
            else channel(scope, args) ?: return refuse("There is no channel ${text(args, "channel") ?: ""} you are in, in this workspace".replace("  ", " "))
        return when (name) {
            READ -> read(requireNotNull(group), args)
            SEARCH -> search(requireNotNull(group), args)
            ATTACHMENT -> attachmentRead(scope, requireNotNull(group), args, scope.session ?: mcpFiles.sessionOf(scope.workspaceId, chats.currentUser(), create = true), pictures = true)
            SEND -> send(scope, requireNotNull(group), args)
            REACT -> react(requireNotNull(group), args)
            MARK_READ -> markRead(requireNotNull(group))
            ADD_MEMBER -> addMember(requireNotNull(group), args)
            REMOVE_MEMBER -> removeMember(requireNotNull(group), args)
            CREATE -> create(scope, args)
            CHANNELS -> list(scope)
            WAIT -> wait(scope, args)
            else -> refuse("There is no tool called $name")
        }
    }

    /**
     * The same tools for an agent, over the channels it is a member of and no others: one it is not in is
     * as absent as it is to a person who is not. What it says is its own, told and heard as its answers are.
     */
    private fun asAgent(scope: OrknuxScope, agent: Agent, name: String, args: JsonNode): String {
        if (name == CREATE || name == ADD_MEMBER || name == REMOVE_MEMBER) {
            return refuse("Only a person makes a channel or changes who is in it: ask somebody in it to")
        }
        val agentId = requireNotNull(agent.id)
        val mine = chats.groupsOfAgent(scope.workspaceId, agentId)
        if (name == CHANNELS) return json(mapOf("channels" to mine.map { agentsView(it, agentId) }))
        val asked = text(args, "channel")?.trim().orEmpty()
        val group = mine.firstOrNull { it.id?.toString() == asked } ?: mine.firstOrNull { it.title.equals(asked, ignoreCase = true) }
            ?: return refuse(
                "There is no channel $asked you are a member of, in this workspace. " +
                    (if (mine.isEmpty()) "You are in none" else "You are in: ${mine.joinToString { it.title }}") +
                    ". Somebody in it can add you",
            )
        val id = requireNotNull(group.id)
        val member = chats.membersOf(id).first { it.agentId == agentId }
        return when (name) {
            READ, WAIT -> {
                val stood = member.readThrough ?: -1
                val unreadOnly = name == READ && (boolean(args, "unread_only") ?: false)
                val after = if (unreadOnly) stood else (number(args, "after")?.toInt() ?: if (name == READ) -1 else return refuse("Give the after cursor a read or a wait returned"))
                val limit = (number(args, "limit") ?: SOME.toLong()).coerceIn(1, MOST.toLong()).toInt()
                var arrived: List<Map<String, Any?>>? = null
                var reader = member
                if (name == WAIT) {
                    val seconds = waitSeconds(args) ?: return refuse("wait_seconds is between 0 and $MAX_WAIT seconds")
                    arrived = listen(id, after.toLong(), seconds) { it.event !in WORK_EVENTS }
                    // Nothing it heard goes with this: with the channel gone, who was in it to the end cannot be asked.
                    if (chats.group(id) == null) return json(mapOf("channel" to id, "deleted" to true))
                    // Who is in it is asked again: one taken out while it waited has no more claim on what was said
                    // since - nor on what was heard - than one that never was in it, and leaves no receipt.
                    reader = chats.membersOf(id).firstOrNull { it.agentId == agentId }
                        ?: return refuse("You are not a member of ${group.title} any more: you were taken out of it while you waited")
                }
                val newer = chats.views(group).filter { it.index > after }
                val page = newer.takeLast(limit)
                page.lastOrNull()?.let { chats.read(reader, it.index) }
                json(
                    mapOf(
                        "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                        "messages" to page.map { message(id, it) },
                        "next" to (page.lastOrNull()?.index ?: after),
                        "more" to (newer.size > page.size),
                        "working" to working(id),
                    ) + (arrived?.let { mapOf("arrived" to it) } ?: emptyMap()),
                )
            }
            SEARCH -> {
                val query = text(args, "query")?.trim()?.takeIf { it.isNotEmpty() } ?: return refuse("query is required")
                val limit = (number(args, "limit") ?: SOME.toLong()).coerceIn(1, MOST.toLong()).toInt()
                val matches = chats.views(group)
                    .filter { !it.deleted && (it.content.contains(query, ignoreCase = true) || it.authorName.contains(query, ignoreCase = true)) }
                    .takeLast(limit).reversed()
                json(
                    mapOf(
                        "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                        "query" to query, "messages" to matches.map { message(id, it) }, "count" to matches.size,
                    ),
                )
            }
            SEND -> {
                // Said rather than dropped: a message that arrived without its file would read as though it had been sent whole.
                if (args.path("attachments").let { it.isArray && it.size() > 0 }) {
                    return refuse("An agent sends words in a channel, not files: nothing was sent. Say where the file is instead, as a link")
                }
                val said = text(args, "message")?.takeIf { it.isNotBlank() } ?: return refuse("There is nothing to send")
                val replyTo = messageId(args, "reply_to").getOrElse { return refuse("reply_to is a message id, a number as $READ shows it") }
                val thread = messageId(args, "thread").getOrElse { return refuse("thread is a message id, a number as $READ shows it") }
                val sent = GroupChatMessageView.of(answering.post(id, agent, said, replyTo, thread))
                json(
                    mapOf(
                        "id" to sent.index, "channel" to id, "as" to agent.name, "replyTo" to replyTo, "thread" to sent.parentIndex,
                        "quote" to sent.quote?.let { mapOf("id" to it.index, "author" to it.authorName, "snippet" to snippet(it.text.orEmpty())) },
                        "reached" to reachedOf(sent.groupMention, sent.reached),
                        "url" to link("/chat/group/$id?message=${sent.index}"),
                    ),
                )
            }
            REACT -> {
                val index = number(args, "message")?.toInt() ?: return refuse("message is a message id, as $READ shows it")
                val emoji = text(args, "emoji") ?: return refuse("A reaction is one emoji, such as a thumbs up")
                val on = !args.path("off").asBoolean(false)
                chats.react(group, member, index, emoji, on)?.let { hub.post(id, "reaction", GroupChatReactionFrame.of(it, on)) }
                json(
                    mapOf(
                        "channel" to id, "message" to index, "reactions" to chats.reactionsOn(id, index).map(GroupChatReactionView::of),
                        "url" to link("/chat/group/$id?message=$index"),
                    ),
                )
            }
            // An agent's store is its conversation's; working where there is none - a workflow step - a file is read as text only.
            ATTACHMENT -> attachmentRead(scope, group, args, scope.session, pictures = false)
            MARK_READ -> {
                chats.lastIndex(id)?.let { chats.read(member, it) }
                json(mapOf("channel" to id, "url" to link("/chat/group/$id"), "unread" to 0))
            }
            else -> refuse("There is no tool called $name")
        }
    }

    /** One of an agent's channels, as [channelView] says a person's. */
    private fun agentsView(group: GroupChat, agentId: Long): Map<String, Any?> {
        val id = requireNotNull(group.id)
        val members = chats.membersOf(id)
        val stood = members.first { it.agentId == agentId }.readThrough ?: -1
        return linkedMapOf(
            "id" to id,
            "name" to group.title,
            "unread" to ((chats.lastIndex(id) ?: -1) - stood).coerceAtLeast(0),
            "lastMessageAt" to group.lastMessageAt?.toString(),
            "members" to members.mapNotNull { member ->
                val person = member.userId
                if (person != null) mapOf("kind" to "PERSON", "username" to person, "name" to chats.nameOf(person))
                else agents.findByIdOrNull(requireNotNull(member.agentId))?.let { mapOf("kind" to "AGENT", "agentId" to it.id, "name" to it.name) }
            },
            "url" to link("/chat/group/$id"),
        )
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
        val unreadOnly = boolean(args, "unread_only") ?: false
        val me = chats.currentUser()
        // Where the caller stood before this read moved them, taken first: it is what `unread_only`
        // reads from, and what the answer tells back, since the receipt is about to move under it.
        val stood = chats.reads(group).firstOrNull { it.username == me }?.index ?: -1
        val everything = api.groupChatMessages(id)
        val unseen = everything.filter { it.index > after }
        // Only what the caller had not read, rather than everything since a cursor they had to guess:
        // their own receipt is the cursor, and a caller coming back to a channel knows nothing else.
        val page = (if (unreadOnly) everything.filter { it.index > stood } else unseen).takeLast(limit)
        chats.markRead(group, me)
        return json(
            mapOf(
                "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                "messages" to page.map { message(id, it) },
                /*
                 * Where to go on from, also on an empty page - a message id, the same currency as after
                 * and as orknux_channel_wait. Under `unread_only` an empty page still has an answer: the
                 * caller stands where their receipt stands, which is where they were, and not at a cursor
                 * they never gave.
                 */
                "next" to (page.lastOrNull()?.index ?: if (unreadOnly) stood else after),
                "more" to (if (unreadOnly) everything.count { it.index > stood } > page.size else unseen.size > page.size),
                // How much was unread as this read began, and the receipt it moved: this read is what
                // opening the channel on the page is, so "Seen by" now shows the caller there for everybody.
                "unreadBefore" to everything.count { it.index > stood },
                "read" to chats.reads(group).filter { it.username == me },
            ),
        )
    }

    private fun search(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val query = text(args, "query")?.trim() ?: return refuse("query is required")
        val limit = (number(args, "limit") ?: SOME.toLong()).coerceIn(1, MOST.toLong()).toInt()
        val matches = api.searchGroupChatMessages(id, query, limit)
        return json(
            mapOf(
                "channel" to mapOf("id" to id, "name" to group.title, "url" to link("/chat/group/$id")),
                "query" to query,
                "messages" to matches.map { message(id, it) },
                "count" to matches.size,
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

    /**
     * A file sent in [group], read for the caller: its text in windows, a picture as a picture where one
     * can be shown, and anything else kept by reference in [session]'s store for a tool that reads it.
     *
     * Only a file one of the channel's messages still carries: an attachment of another channel is as
     * absent as the channel, and one whose message was deleted is gone from the page, so it is gone here.
     * The caller's membership was asked before this, by whichever door they came through. Issue #172:
     * an agent shown a CSV's name, type and link could not see a byte of it.
     */
    private fun attachmentRead(scope: OrknuxScope, group: GroupChat, args: JsonNode, session: Long?, pictures: Boolean): String {
        val channel = requireNotNull(group.id)
        val wanted = number(args, "attachment") ?: return refuse("attachment is the attachment's id, as $READ shows it")
        val carrying = chats.views(group).firstOrNull { view -> view.attachments.any { it.id == wanted } }
        val file = attachmentRows.findByIdOrNull(wanted)?.takeIf { it.groupChatId == channel && carrying != null && !carrying.deleted }
            ?: return refuse("There is no attachment $wanted in ${group.title}: $READ lists what each message came with")
        if (!stored.exists(file.location)) return refuse("${file.filename} could not be read from storage")
        val type = io.mszymanski.orknux.server.attachment.AttachmentTypes.of(file.filename, file.contentType)
        val text = io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.isText(type)
        val described = linkedMapOf<String, Any?>(
            "id" to wanted, "filename" to file.filename, "contentType" to type, "size" to file.sizeBytes,
            "message" to carrying?.index, "url" to link("/api/attachments/$wanted"),
        )
        val picture = pictures && type.startsWith("image/") && !type.startsWith("image/svg") && file.sizeBytes <= MOST_PICTURE
        val asked = text(args, "key")?.trim()
        // Kept where it was asked for, and wherever nothing else here can hand it over.
        val key = asked ?: if (!text && !picture) "${io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.KEY_PREFIX}$wanted" else null
        val keeping = key?.let {
            val store = session ?: return refuse(
                "${file.filename} is $type, which is not read as text, and this conversation has no value store to keep it in " +
                    "for a tool that reads it. Fetch it from ${link("/api/attachments/$wanted")} instead",
            )
            kept.putAttachment(store, it, wanted, io.mszymanski.orknux.workflow.script.StoredKind(type, !text))?.let { why ->
                return refuse("${file.filename} could not be kept under $it: $why")
            }
            it
        }
        val answer = linkedMapOf<String, Any?>("attachment" to described)
        if (keeping != null) answer["key"] = keeping
        when {
            text -> {
                val whole = stored.open(file.location).use { String(it.readAllBytes(), Charsets.UTF_8) }
                val from = (number(args, "offset") ?: 0L).coerceIn(0L, whole.length.toLong()).toInt()
                val most = (number(args, "max_chars") ?: WINDOW.toLong()).coerceIn(1L, MOST_CHARS.toLong()).toInt()
                val end = (from + most).coerceAtMost(whole.length)
                answer["text"] = whole.substring(from, end)
                answer["offset"] = from
                answer["length"] = whole.length
                answer["nextOffset"] = if (end < whole.length) end else null
            }
            picture -> {
                answer["picture"] = stored.open(file.location).use { java.util.Base64.getEncoder().encodeToString(it.readAllBytes()) }
                answer["contentType"] = type
            }
            else -> answer["note"] = "Kept under $keeping in your value store by reference: hand that key to a tool that reads $type."
        }
        return json(answer)
    }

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

    /**
     * Puts a reaction on a message, or takes the caller's own back, through the mutation the page's
     * reaction button calls - so the `reaction` frame reaches every open page exactly as it does for a
     * person who clicked.
     */
    private fun react(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val index = number(args, "message")?.toInt() ?: return refuse("message is a message id, as $READ shows it")
        val emoji = text(args, "emoji") ?: return refuse("A reaction is one emoji, such as a thumbs up")
        val reactions = api.reactToGroupChatMessage(id, index, emoji, on = !args.path("off").asBoolean(false))
        return json(
            mapOf(
                "channel" to id, "message" to index, "reactions" to reactions,
                "url" to link("/chat/group/$id?message=$index"),
            ),
        )
    }

    /**
     * The read receipt without the messages. [READ] does exactly this as it hands the thread over; this is
     * for a caller who wants their name under the messages and nothing else.
     */
    private fun markRead(group: GroupChat): String {
        val id = requireNotNull(group.id)
        val view = api.markGroupChatRead(id)
        val me = chats.currentUser()
        return json(
            mapOf(
                "channel" to id, "url" to link("/chat/group/$id"),
                "unread" to view.unreadCount,
                "read" to chats.reads(group).filter { it.username == me },
            ),
        )
    }

    /** Every channel and direct conversation the caller is in, as the Chat page lists them to them. */
    private fun list(scope: OrknuxScope): String = json(
        mapOf("channels" to (api.groupChats(scope.workspaceId) + api.directChats(scope.workspaceId)).map { channelView(it) }),
    )

    /**
     * Listening exactly as a page following a channel does: the subscription is opened before the thread is
     * read, so a message arriving between the two is heard rather than lost, and a frame for something the
     * thread already holds is dropped by its id. A reaction, a notice or an agent moving on or off does not
     * end the wait on its own but is told with whatever does, so a caller waiting to hear from an agent
     * hears that it started. What a wait hands over was shown, so the channel is marked read - as the
     * page's window is read while somebody is looking at it.
     */
    private fun wait(scope: OrknuxScope, args: JsonNode): String {
        val asked = id(args, "channel") ?: return refuse("channel is the id $CHANNELS lists, or the name $READ takes")
        val group = runCatching { chats.requireMember(asked) }.getOrNull()
            ?: return refuse("There is no channel $asked you are in, in this workspace")
        val id = requireNotNull(group.id)
        val after = number(args, "after") ?: return refuse("Give the after cursor a read or a wait returned")
        val seconds = waitSeconds(args) ?: return refuse("wait_seconds is between 0 and $MAX_WAIT seconds")
        val arrived = listen(id, after, seconds)
        if (chats.group(id) == null) return json(mapOf("channel" to id, "deleted" to true, "arrived" to arrived))
        return heard(id, arrived, api.groupChatMessages(id).filter { it.index > after }, after, seconds)
    }

    /**
     * What happens in channel [id] until a message past [after] is said, it is deleted, or [seconds] are over;
     * nothing where such a message is there already. Whether the caller may still hear it is the caller's to ask.
     */
    private fun listen(id: Long, after: Long, seconds: Long, told: (GroupChatEvent) -> Boolean = { true }): List<Map<String, Any?>> {
        val frames = hub.follow(id)
        try {
            // Something new already, while the caller was not looking: answer at once rather than sit out
            // the wait for a frame that has passed.
            if ((chats.lastIndex(id) ?: -1) > after) return emptyList()
            val arrived = mutableListOf<Map<String, Any?>>()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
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
                    arrived += frameOf(frame)
                    break
                }
                val at = (frame.payload as? GroupChatMessageView)?.index
                if (at != null && at <= after) continue
                if (told(frame)) arrived += frameOf(frame)
                if (frame.event == "message") break
            }
            return arrived
        } finally {
            hub.leave(id, frames)
        }
    }

    /** What a wait hands over: the events it sat through, the messages since the cursor, and the receipt. */
    private fun heard(
        id: Long,
        arrived: List<Map<String, Any?>>,
        messages: List<GroupChatMessageView>,
        after: Long,
        seconds: Long,
    ): String {
        val page = messages.takeLast(MOST)
        val view = api.markGroupChatRead(id)
        return json(
            mapOf(
                "channel" to id, "url" to link("/chat/group/$id"),
                "arrived" to arrived,
                "messages" to page.map { message(id, it) },
                // The same currency as after and as a read's next, so a wait can be chained on a read.
                "next" to (page.lastOrNull()?.index ?: after),
                "more" to (messages.size > page.size),
                "unread" to view.unreadCount,
                "working" to working(id),
                "waited" to seconds,
            ),
        )
    }

    private fun create(scope: OrknuxScope, args: JsonNode): String {
        val title = text(args, "title") ?: return refuse("A channel needs a title")
        val people = stringList(args, "people") ?: return refuse("people is an array of usernames")
        val wanted = args.path("agents")
        if (!wanted.isMissingNode && !wanted.isNull && !wanted.isArray) return refuse("agents is an array of {agent, replies}")
        // A map cannot say no, so each entry is asked for outside one and collected only where all are well.
        val theAgents = mutableListOf<GroupChatAgentInput>()
        if (wanted.isArray) {
            for (ask in wanted) {
                if (!ask.isObject) return refuse("Each agent is {\"agent\": ..., \"replies\": ...}")
                theAgents += GroupChatAgentInput(askedAgent(scope.workspaceId, ask.path("agent")), replies(ask.path("replies")))
            }
        }
        return json(channelView(api.createGroupChat(CreateGroupChatInput(scope.workspaceId, title, people, theAgents))))
    }

    private fun addMember(group: GroupChat, args: JsonNode): String {
        val id = requireNotNull(group.id)
        val username = text(args, "username")
        val agent = identifier(args, "agent")
        if ((username == null) == (agent == null)) return refuse("Give exactly one of username or agent")
        return json(
            channelView(
                if (username != null) api.addGroupChatPerson(id, username)
                else api.addGroupChatAgent(id, askedAgent(group.workspaceId, args.path("agent")), replies(args.path("replies"))),
            ),
        )
    }

    private fun removeMember(group: GroupChat, args: JsonNode): String {
        val member = id(args, "member") ?: return refuse("Give the member id $CHANNELS lists")
        return json(channelView(api.removeGroupChatMember(requireNotNull(group.id), member)))
    }

    private fun frameOf(frame: GroupChatEvent) = mapOf("event" to frame.event, "payload" to frame.payload)

    /** Which of the channel's agents are answering now, so an answer can say where to look next. */
    private fun working(id: Long) = answering.working(id).map { mapOf("agentId" to it.agentId, "name" to it.name) }

    /** One of the caller's channels as an answer says it: its members, the caller's unread, its address. */
    private fun channelView(view: GroupChatView) = linkedMapOf<String, Any?>(
        "id" to view.id,
        "name" to view.title,
        "direct" to view.direct,
        "unread" to view.unreadCount,
        "lastMessageAt" to view.lastMessageAt,
        "members" to view.members.map {
            mapOf(
                "id" to it.id, "kind" to it.kind, "username" to it.username, "agentId" to it.agentId,
                "name" to it.name, "replies" to it.replies, "mention" to it.mention,
            )
        },
        "working" to working(view.id),
        "url" to link("/chat/group/${view.id}"),
    )

    /** An agent named in a call, by id or by name, where that names one here and not several. */
    private fun askedAgent(workspaceId: Long, node: JsonNode): Long {
        val named = (node.takeIf { it.isString }?.stringValue() ?: node.takeIf { it.isIntegralNumber }?.asLong()?.toString())
            ?.trim()?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("Give an agent by name or id")
        val found = agents.findByWorkspaceId(workspaceId, Sort.by("name"))
            .filter { !it.temporary && (it.id?.toString() == named || it.name.equals(named, ignoreCase = true)) }
        if (found.isEmpty()) throw IllegalArgumentException("There is no agent called $named here")
        if (found.size > 1) throw IllegalArgumentException("More than one agent matches $named; give its id")
        return requireNotNull(found.single().id)
    }

    private fun replies(node: JsonNode): GroupChatReplies =
        when (node.takeIf { it.isString }?.stringValue()?.trim()?.lowercase()) {
            null, "", "mentioned" -> GroupChatReplies.MENTIONED
            "judges" -> GroupChatReplies.JUDGES
            else -> throw IllegalArgumentException("replies is mentioned or judges")
        }

    private fun stringList(args: JsonNode, name: String): List<String>? = args.path(name).let {
        when {
            it.isMissingNode || it.isNull -> emptyList()
            !it.isArray -> null
            it.values().any { one -> !one.isString } -> null
            else -> it.values().map { one -> one.stringValue() }
        }
    }

    /** A positive id, which is what a channel, a member and a message are addressed by. */
    private fun id(args: JsonNode, name: String): Long? = number(args, name)?.takeIf { it > 0 }

    private fun waitSeconds(args: JsonNode): Long? {
        val node = args.path("wait_seconds")
        if (node.isMissingNode || node.isNull) return DEFAULT_WAIT
        return number(args, "wait_seconds")?.takeIf { it in 0..MAX_WAIT }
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

    /** An identifier an argument gives, a name or a number written either way. */
    private fun identifier(args: JsonNode, name: String): String? =
        (text(args, name) ?: args.path(name).takeIf { it.isIntegralNumber }?.asLong()?.toString())
            ?.trim()?.takeIf { it.isNotEmpty() }

    private fun number(args: JsonNode, name: String): Long? = args.path(name).let {
        if (it.isNumber) it.asLong() else it.asString("").trim().toLongOrNull()
    }

    /** A flag as a caller writes one: `true`, or the word - an MCP client that can only send strings included. */
    private fun boolean(args: JsonNode, name: String): Boolean? = args.path(name).let {
        when {
            it.isMissingNode || it.isNull -> null
            it.isBoolean -> it.booleanValue()
            else -> it.asString("").trim().takeIf { said -> said.isNotEmpty() }?.toBooleanStrictOrNull()
        }
    }

    companion object {
        const val READ = "orknux_channel_read"
        const val SEARCH = "orknux_channel_search"
        const val SEND = "orknux_channel_send"
        const val CHANNELS = "orknux_channels"
        const val WAIT = "orknux_channel_wait"
        const val REACT = "orknux_channel_react"
        const val MARK_READ = "orknux_channel_mark_read"
        const val CREATE = "orknux_channel_create"
        const val ADD_MEMBER = "orknux_channel_add_member"
        const val REMOVE_MEMBER = "orknux_channel_remove_member"
        const val ATTACHMENT = "orknux_channel_attachment_read"

        /** How much of a text file one read answers by default, and at most. */
        const val WINDOW = 20_000
        const val MOST_CHARS = 100_000

        /** The largest picture answered as a picture; a larger one is kept by key like any other file. */
        private const val MOST_PICTURE = 5L * 1024 * 1024

        /** Agents starting, thinking and stopping: a page draws it live, and to an agent waiting it is noise - its own turn most of all. */
        private val WORK_EVENTS = setOf("working", "work", "reading", "queued", "idle", "passed", "read")

        /** Which calls change a channel, and so need a conversation that may write. */
        val WRITES = setOf(SEND, REACT, MARK_READ, CREATE, ADD_MEMBER, REMOVE_MEMBER)
        val NAMES = setOf(READ, SEARCH, ATTACHMENT, SEND, CHANNELS, WAIT) + WRITES

        /** How long a wait sits by default, and at most. Longer than a chat's wait: an agent in a channel
         * may be queued behind another's turn. */
        const val DEFAULT_WAIT = 60L
        const val MAX_WAIT = 300L

        private val LIST = mapOf("type" to "array", "items" to mapOf("type" to "string"))

        /** How many messages a read answers by default, and at most. */
        const val SOME = 50
        const val MOST = 200

        /** How much of a quoted message an answer shows: the gist, as a card does. */
        const val SNIPPET = 200
    }
}
