package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.OffsetDateTime

/**
 * One conversation held by several people and several agents. V733.
 *
 * A chat (`ChatSession`) is one person's and is answered by one agent; this is
 * the other shape, and is kept apart from it rather than folded in with a flag,
 * because almost nothing about the two agrees - who may read it, who answers,
 * when, and what a turn is. What they do share is where the words live: the
 * messages are Spring AI's, in `SPRING_AI_CHAT_MEMORY` under [conversationId],
 * a person's as a USER line and an agent's as an ASSISTANT line. Who said each
 * one is [GroupChatLine], beside the thread rather than in it.
 */
@Entity
@Table(name = "group_chat")
class GroupChat(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /** A UUID: Spring AI's column is VARCHAR(36), which is exactly one. */
    @Column(name = "conversation_id", nullable = false, length = 36)
    val conversationId: String,

    @Column(nullable = false, length = 200)
    var title: String,

    /** The username of whoever started it; it may delete it, as may a workspace administrator. */
    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    /** Orders the sidebar's section; null on a group chat nobody has said anything in. */
    @Column(name = "last_message_at")
    var lastMessageAt: OffsetDateTime? = null,

    /**
     * Set on a direct conversation - two people, listed among their Chats and
     * not among Channels - and null on a channel. V742. The two usernames,
     * lower-cased, sorted and joined with `|`: unique per workspace, which is
     * what makes starting one with somebody reopen the one already there.
     */
    @Column(name = "direct_pair", length = 250)
    val directPair: String? = null,

    /**
     * Whether @all and @online also ask the agents they reach to answer. V775. Off: the two are for
     * notifying people, and a message to everybody does not start every agent working.
     */
    @Column(name = "group_mentions_ask_agents", nullable = false)
    var groupMentionsAskAgents: Boolean = false,

    /**
     * Whether a person's reply to an agent's message asks that agent to answer, with no @. V783. On, as it was before
     * it could be chosen. Off: only a mention does, for a channel where members reply to remark and not to ask.
     */
    @Column(name = "replies_wake_agents", nullable = false)
    var repliesWakeAgents: Boolean = true,

    /**
     * Whether its threads show who has seen their replies, as the channel's messages do. V792, on since V793. Off: which
     * threads somebody opened is theirs alone to know.
     */
    @Column(name = "thread_receipts", nullable = false)
    var threadReceipts: Boolean = true,

    /**
     * Whether this channel is where the tracker talks: a claim, a filing and a
     * status change in the workspace each post one short line here. V779.
     */
    @Column(name = "tracker_linked", nullable = false)
    var trackerLinked: Boolean = false,
) {
    /** Whether this is a direct conversation between two people rather than a channel. */
    val direct: Boolean get() = directPair != null

    companion object {
        /** The [directPair] of a conversation between [one] and [other], whichever of them starts it. */
        fun pairOf(one: String, other: String): String =
            listOf(one.lowercase(), other.lowercase()).sorted().joinToString("|")
    }
}

/** When an agent in a group chat answers. */
enum class GroupChatReplies {
    /** Only when a message names it with @. */
    MENTIONED,

    /**
     * Also when it judges that a person's message is for it: one short call
     * to its model, asked yes or no, decides whether it takes a turn at all.
     */
    JUDGES,
}

/**
 * Somebody in a group chat: a person, by username, or an agent with how it
 * replies. The database's `CHECK` holds the two shapes apart.
 */
@Entity
@Table(name = "group_chat_member")
class GroupChatMember(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "user_id", length = 120)
    val userId: String? = null,

    @Column(name = "agent_id")
    val agentId: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    var replies: GroupChatReplies? = null,

    /**
     * For a person, how many of the thread's messages they have read - the
     * count beside the group chat's name is the thread's length less this.
     * For an agent, how many it has been handed in its own LLM session, so a
     * turn writes there only what was said since its last.
     */
    @Column(nullable = false)
    var seen: Int = 0,

    @Column(name = "added_by", nullable = false, length = 120)
    val addedBy: String,

    @Column(name = "added_at", nullable = false)
    val addedAt: OffsetDateTime = OffsetDateTime.now(),

    /**
     * A person's "Hide conversation" on a direct one: it is out of their list
     * until somebody writes in it again, or they start it again. V742. Their
     * own view only - the other person keeps it, and nothing said is lost.
     */
    @Column(nullable = false)
    var hidden: Boolean = false,

    /**
     * The place in the thread of the newest message this member has read -
     * what a read receipt is drawn under. V760. Not [seen]: an agent's seen
     * counts what was written into its own session, and an agent that only
     * judged whether a message was for it has read it without that. Null
     * where nothing was read since the column came; a person's is then read
     * off [seen].
     */
    @Column(name = "read_index")
    var readIndex: Int? = null,

    @Column(name = "read_at")
    var readAt: OffsetDateTime? = null,

    /**
     * Where a person's threads begin to count, as a place in the channel: a
     * reply there or after it is new to them until they open its thread
     * ([GroupChatThreadRead]). V787. Replies from before they joined, and from
     * before this was kept, are not.
     */
    @Column(name = "threads_from", nullable = false)
    val threadsFrom: Int = 0,
) {
    /** The newest message read, by its place in the thread, or null where none is known to be. */
    val readThrough: Int?
        get() = readIndex ?: if (userId != null && seen > 0) seen - 1 else null
}

/**
 * How far one person has read one thread of a channel. Beside
 * [GroupChatMember.readIndex] and not in it: that covers the channel, and
 * looking at the channel is not opening a thread. No row where they never
 * opened it.
 */
@Entity
@Table(name = "group_chat_thread_read")
class GroupChatThreadRead(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "user_id", nullable = false, length = 120)
    val userId: String,

    /** The place of the message that opened the thread. */
    @Column(name = "root_index", nullable = false)
    val rootIndex: Int,

    /** The place of the newest message of it they have read. */
    @Column(name = "read_index", nullable = false)
    var readIndex: Int,

    /** When they read it; null for what was read before this was kept. V792. */
    @Column(name = "read_at")
    var readAt: OffsetDateTime? = null,
)

/**
 * Who said one message of a group chat's thread.
 *
 * Not the messages table the rules forbid: it holds no words. Spring AI's store
 * keeps a role, some text and an order and nothing else, and a group chat has
 * to say which of five people and two agents a line came from - so that is
 * kept here, keyed by the message's place in the thread, the shape
 * `chat_message_thinking` and `chat_answer_take` already have. The thread is
 * only ever appended to, so a place holds for the life of the group chat.
 *
 * [authorName] is kept, not looked up: an agent removed, or a person renamed,
 * still has their lines read under the name they were said under.
 */
@Entity
@Table(name = "group_chat_line")
class GroupChatLine(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "message_index", nullable = false)
    val messageIndex: Int,

    @Column(name = "user_id", length = 120)
    val userId: String? = null,

    @Column(name = "agent_id")
    val agentId: Long? = null,

    @Column(name = "author_name", nullable = false, length = 200)
    val authorName: String,

    @Column(name = "said_at", nullable = false)
    val saidAt: OffsetDateTime = OffsetDateTime.now(),

    /**
     * The place in the thread of the message this one answers, where it quotes
     * one. V766. A reference, not a copy: whether that message is still there
     * is read when the thread is, and a place that holds none reads as deleted.
     */
    @Column(name = "quote_index")
    val quoteIndex: Int? = null,

    /** Who said the quoted message, as it was then: a person by username, an agent by id. */
    @Column(name = "quote_user_id", length = 120)
    val quoteUserId: String? = null,

    @Column(name = "quote_agent_id")
    val quoteAgentId: Long? = null,

    @Column(name = "quote_author", length = 200)
    val quoteAuthor: String? = null,

    /**
     * What the quoted message said when it was answered, cut to what a card shows
     * ([GroupChats.QUOTE_LENGTH]). Kept so that an original edited afterwards does
     * not rewrite what was answered.
     */
    @Column(name = "quote_text", columnDefinition = "TEXT")
    val quoteText: String? = null,

    /** When the quoted message was said. */
    @Column(name = "quote_at")
    val quoteAt: OffsetDateTime? = null,

    /**
     * When this message was deleted, or null. V766. A quote of it reads as deleted and carries none of
     * its words; see [GroupChats.markDeleted].
     */
    @Column(name = "deleted_at")
    var deletedAt: OffsetDateTime? = null,

    /** When this message was last edited, or null if it has never been edited. V785, issue #126. */
    @Column(name = "edited_at")
    var editedAt: OffsetDateTime? = null,

    /** Which group mention the message made - `ALL` or `ONLINE` - or null for one that made none. V767. */
    @Column(name = "group_mention", length = 8)
    val groupMention: String? = null,

    /**
     * Who that mention reached when the message was said, one per line: `P` or `A` for a person or an agent,
     * the username or agent id, and the name, separated by tabs. Kept rather than worked out again on reading,
     * because who was online is a fact of the moment. See [GroupChats.reachedOf].
     */
    @Column(name = "group_reached", columnDefinition = "TEXT")
    val groupReached: String? = null,

    /**
     * The place of the message this one is a reply under, or null for a message of the channel itself. V776.
     * One level: it is always the message that opened the thread, never another reply. Only a channel has
     * threads; a direct conversation's lines are all null. Not [quoteIndex], which is what a line answers by
     * quoting and is drawn wherever the line is.
     */
    @Column(name = "parent_index")
    val parentIndex: Int? = null,
)

/**
 * An emoji a member put on one message of a group chat. V761.
 *
 * The message is addressed by its place in the thread, as a [GroupChatLine]
 * is, and the member as a [GroupChatMember] is - a person by username or an
 * agent by id, the database's `CHECK` holding the two apart. One of each emoji
 * per member per message; taking it back deletes the row. [authorName] is the
 * name they had then, as a line keeps its author's.
 *
 * Not audited, as a message is not: it is part of the conversation, and the
 * conversation is its own record.
 */
@Entity
@Table(name = "group_chat_reaction")
class GroupChatReaction(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "message_index", nullable = false)
    val messageIndex: Int,

    @Column(name = "user_id", length = 120)
    val userId: String? = null,

    @Column(name = "agent_id")
    val agentId: Long? = null,

    @Column(name = "author_name", nullable = false, length = 200)
    val authorName: String,

    @Column(nullable = false, length = 32)
    val emoji: String,

    @Column(name = "reacted_at", nullable = false)
    val reactedAt: OffsetDateTime = OffsetDateTime.now(),
)

/** What a [GroupChatNotice] says happened. */
enum class GroupChatNoticeKind {
    /** The channel was started; never written for a direct conversation, which is started by opening it. */
    STARTED,

    /** People, agents or both were put in, in one go. */
    ADDED,

    /** Somebody was taken out by somebody else. */
    REMOVED,

    /** Somebody took themselves out. Hiding a direct conversation is not leaving it, and says nothing. */
    LEFT,

    /** The channel was given a new name, held in `detail`. */
    RENAMED,

    /** An agent already in it was told to reply differently; the setting is in `detail`. */
    REPLIES,
}

/**
 * Something that happened in a group chat, said in the conversation: who was
 * added, who left, what it is called now. V744.
 *
 * Kept beside the thread and not in it. A line in Spring AI's store would be
 * handed to an agent as somebody's words, counted as unread, and read by the
 * wake logic as the last thing said - and a notice is none of those: it never
 * makes a channel unread, never wakes an agent, and spends nothing of the
 * allowance agents answer each other with. What it is to an agent is context,
 * written into its turn plainly ([text]) between the lines it falls between.
 *
 * [messageIndex] is where it falls: the thread's length when it happened, so
 * it is drawn before the message of that index. The names are kept as they
 * were said, as a line's author is - one per line in [people] and [agents].
 */
@Entity
@Table(name = "group_chat_notice")
class GroupChatNotice(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "message_index", nullable = false)
    val messageIndex: Int,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val kind: GroupChatNoticeKind,

    /** The username of whoever did it. */
    @Column(name = "actor_id", nullable = false, length = 120)
    val actorId: String,

    @Column(name = "actor_name", nullable = false, length = 200)
    val actorName: String,

    @Column(columnDefinition = "TEXT")
    val people: String? = null,

    @Column(columnDefinition = "TEXT")
    val agents: String? = null,

    @Column(length = 200)
    val detail: String? = null,

    @Column(name = "said_at", nullable = false)
    val saidAt: OffsetDateTime = OffsetDateTime.now(),
) {
    val peopleNamed: List<String> get() = people?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    val agentsNamed: List<String> get() = agents?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()

    /**
     * The notice in plain English: what an agent reads, and what the interface
     * falls back to. The interface draws its own sentence from the parts, so
     * it can be translated; this one stays English, as everything an agent and
     * a log read does.
     */
    val text: String get() {
        val who = englishList(peopleNamed + agentsNamed.map { "the agent $it" })
        return when (kind) {
            GroupChatNoticeKind.STARTED -> "$actorName started the channel"
            GroupChatNoticeKind.ADDED -> "$actorName added $who"
            GroupChatNoticeKind.REMOVED -> "$actorName removed $who"
            GroupChatNoticeKind.LEFT -> "$actorName left"
            GroupChatNoticeKind.RENAMED -> "$actorName renamed the channel to $detail"
            GroupChatNoticeKind.REPLIES -> "$actorName set the agent ${agentsNamed.firstOrNull().orEmpty()} to " +
                if (detail == GroupChatReplies.JUDGES.name) "reply when it judges it should" else "reply only when named"
        }
    }

    private companion object {
        fun englishList(names: List<String>): String = when (names.size) {
            0 -> "nobody"
            1 -> names.single()
            else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
        }
    }
}

interface GroupChatRepository : JpaRepository<GroupChat, Long> {

    /** The channels [userId] is in, in one workspace, most recently spoken in first; direct conversations are not channels. */
    @Query(
        "select g from GroupChat g where g.workspaceId = :workspaceId and g.directPair is null and exists " +
            "(select m.id from GroupChatMember m where m.groupChatId = g.id and m.userId = :userId) " +
            "order by coalesce(g.lastMessageAt, g.createdAt) desc, g.id desc",
    )
    fun of(workspaceId: Long, userId: String): List<GroupChat>

    /** The channels the agent [agentId] is in, in one workspace, most recently spoken in first. */
    @Query(
        "select g from GroupChat g where g.workspaceId = :workspaceId and g.directPair is null and exists " +
            "(select m.id from GroupChatMember m where m.groupChatId = g.id and m.agentId = :agentId) " +
            "order by coalesce(g.lastMessageAt, g.createdAt) desc, g.id desc",
    )
    fun ofAgent(workspaceId: Long, agentId: Long): List<GroupChat>

    /** The direct conversations [userId] is one of the two people in and has not hidden, most recently spoken in first. */
    @Query(
        "select g from GroupChat g where g.workspaceId = :workspaceId and g.directPair is not null and exists " +
            "(select m.id from GroupChatMember m where m.groupChatId = g.id and m.userId = :userId and m.hidden = false) " +
            "order by coalesce(g.lastMessageAt, g.createdAt) desc, g.id desc",
    )
    fun directOf(workspaceId: Long, userId: String): List<GroupChat>

    fun findByWorkspaceIdAndDirectPair(workspaceId: Long, directPair: String): GroupChat?

    /** The channels of a workspace that the tracker posts its lines to. */
    @Query("select g from GroupChat g where g.workspaceId = :workspaceId and g.trackerLinked = true and g.directPair is null")
    fun trackerLinkedIn(workspaceId: Long): List<GroupChat>
}

interface GroupChatMemberRepository : JpaRepository<GroupChatMember, Long> {
    fun findByGroupChatIdOrderByIdAsc(groupChatId: Long): List<GroupChatMember>
    fun findByGroupChatIdAndUserId(groupChatId: Long, userId: String): GroupChatMember?
    fun findByGroupChatIdAndAgentId(groupChatId: Long, agentId: Long): GroupChatMember?
    fun findByGroupChatIdInAndUserId(groupChatIds: Collection<Long>, userId: String): List<GroupChatMember>

    /** Every channel or conversation [userId] is in, whatever its workspace. */
    fun findByUserId(userId: String): List<GroupChatMember>
}

/**
 * How far one agent has read one thread of a channel: a turn asked under a message takes that thread in, and no other.
 * No foreign key to the agent - one deleted is no member any more, and only members are shown.
 */
@Entity
@Table(name = "group_chat_agent_thread_read")
class GroupChatAgentThreadRead(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "agent_id", nullable = false)
    val agentId: Long,

    @Column(name = "root_index", nullable = false)
    val rootIndex: Int,

    @Column(name = "read_index", nullable = false)
    var readIndex: Int,

    @Column(name = "read_at", nullable = false)
    var readAt: OffsetDateTime,
)

interface GroupChatAgentThreadReadRepository : JpaRepository<GroupChatAgentThreadRead, Long> {
    fun findByGroupChatIdOrderByRootIndexAsc(groupChatId: Long): List<GroupChatAgentThreadRead>

    fun findByGroupChatIdAndAgentIdAndRootIndex(groupChatId: Long, agentId: Long, rootIndex: Int): GroupChatAgentThreadRead?
}

interface GroupChatThreadReadRepository : JpaRepository<GroupChatThreadRead, Long> {
    fun findByGroupChatIdOrderByRootIndexAsc(groupChatId: Long): List<GroupChatThreadRead>

    fun findByGroupChatIdAndUserIdOrderByRootIndexAsc(groupChatId: Long, userId: String): List<GroupChatThreadRead>
    fun findByGroupChatIdAndUserIdAndRootIndex(groupChatId: Long, userId: String, rootIndex: Int): GroupChatThreadRead?
}

interface GroupChatNoticeRepository : JpaRepository<GroupChatNotice, Long> {
    fun findByGroupChatIdOrderByMessageIndexAscIdAsc(groupChatId: Long): List<GroupChatNotice>
}

interface GroupChatLineRepository : JpaRepository<GroupChatLine, Long> {
    fun findByGroupChatIdOrderByMessageIndexAsc(groupChatId: Long): List<GroupChatLine>
    fun findByGroupChatIdAndMessageIndex(groupChatId: Long, messageIndex: Int): GroupChatLine?

    /** The place of the newest message, or null where nothing was said. */
    @Query("select max(l.messageIndex) from GroupChatLine l where l.groupChatId = :groupChatId")
    fun lastIndex(groupChatId: Long): Int?

    /** What was said after [after], oldest first. */
    fun findByGroupChatIdAndMessageIndexGreaterThanOrderByMessageIndexAsc(groupChatId: Long, after: Int): List<GroupChatLine>

    /** Whether anybody but [user] - an agent, a tracker line or another person - said something after [after]. */
    @Query("select count(l) > 0 from GroupChatLine l where l.groupChatId = :groupChatId and l.messageIndex > :after and (l.userId is null or l.userId <> :user)")
    fun saidByOthersAfter(groupChatId: Long, after: Int, user: String): Boolean
}

/**
 * How far a member's client has been handed a channel: the place of the last
 * message delivered to [client] (`claude`, `desktop`) of [userId]. V767.
 * What is newer is still to deliver, which is how a client that was away is
 * given what it missed once, and nothing twice.
 */
@Entity
@Table(name = "group_chat_delivery")
class GroupChatDelivery(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "group_chat_id", nullable = false)
    val groupChatId: Long,

    @Column(name = "user_id", nullable = false, length = 120)
    val userId: String,

    @Column(nullable = false, length = 16)
    val client: String,

    @Column(nullable = false)
    var delivered: Int,

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
)

interface GroupChatDeliveryRepository : JpaRepository<GroupChatDelivery, Long> {
    fun findByGroupChatIdAndUserIdAndClient(groupChatId: Long, userId: String, client: String): GroupChatDelivery?
}

interface GroupChatReactionRepository : JpaRepository<GroupChatReaction, Long> {
    fun findByGroupChatIdOrderByMessageIndexAscIdAsc(groupChatId: Long): List<GroupChatReaction>
    fun findByGroupChatIdAndMessageIndexOrderByIdAsc(groupChatId: Long, messageIndex: Int): List<GroupChatReaction>
}

/** The most a person may ask the sidebar to list, and the least. */
val GROUP_CHATS_SHOWN_RANGE = 1..50

/** Somebody else's group chat reads as one that is not there, as somebody else's chat does. */
class GroupChatNotFoundException(val id: Long) : RuntimeException("No group chat with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class GroupChatTitleInvalidException : RuntimeException("A group chat needs a title")

class GroupChatMessageEmptyException : RuntimeException("There is nothing to send")

/** A reaction to a place in the thread nothing was said at. */
class GroupChatMessageNotFoundException(val index: Int) :
    RuntimeException("There is no message $index in this group chat"), Refusal {
    override val arguments get() = mapOf("index" to index)
}

/** Only the person who wrote a message may edit it. Issue #126. */
class GroupChatMessageNotEditableException :
    RuntimeException("Only the author of a message may edit it")

/** Only the person who wrote a message, or a workspace administrator in a channel, may delete it. Issue #126. */
class GroupChatMessageNotDeletableException :
    RuntimeException("Only the author of a message, or a workspace administrator, may delete it")

/** A deleted message cannot be edited or reacted to. Issue #126. */
class GroupChatMessageDeletedException :
    RuntimeException("This message has been deleted")

/** A reply in a direct conversation: threads are a channel's, and a direct conversation is read as one line of talk. */
class DirectChatNoThreadsException :
    RuntimeException("A direct conversation has no threads; write in the conversation itself")

/** A reaction is one emoji - a picture, not a word - and short. */
class GroupChatReactionInvalidException :
    RuntimeException("A reaction is one emoji, such as 👍")

/** A person who is not a user of this installation, or cannot open the group chat's workspace. */
class GroupChatPersonUnknownException(val username: String) :
    RuntimeException("$username cannot be added: there is no such person who can open this workspace"), Refusal {
    override val arguments get() = mapOf("username" to username)
}

/** An agent of another workspace, one switched off, or one with no model to answer with. */
class GroupChatAgentUnusableException(val says: String) : RuntimeException(says), Refusal {
    override val arguments get() = mapOf("says" to says)
}

class GroupChatMemberNotFoundException(val id: Long) : RuntimeException("No member with id $id in this group chat"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

/** The last person cannot leave: a group chat with only agents in it is one nobody can read. */
class GroupChatLastPersonException :
    RuntimeException("The last person in a group chat cannot leave it; delete it instead")

/** Deleting is for whoever started it, or somebody who administers the workspace. */
class GroupChatNotDeletableException :
    RuntimeException("Only the person who started a group chat, or a workspace administrator, may delete it")

/** Nobody holds a direct conversation with themselves. */
class DirectChatWithYourselfException : RuntimeException("A direct conversation is with somebody else")

/** A direct conversation is its two people: nobody is added to it, and neither is taken out. */
class DirectChatPeopleFixedException :
    RuntimeException("A direct conversation is between its two people; start a channel to bring anybody else in")

/** A direct conversation is called by the other person's name, for each of the two. */
class DirectChatNotRenamableException :
    RuntimeException("A direct conversation is named after the person it is with, and cannot be renamed")

/** Deleting would take it from the other person too; each of the two hides it instead. */
class DirectChatNotDeletableException :
    RuntimeException("A direct conversation is not deleted, because it is the other person's too; hide it instead")

class GroupChatsShownInvalidException(val least: Int, val most: Int) :
    RuntimeException("The number of group chats shown must be between $least and $most"), Refusal {
    override val arguments get() = mapOf("least" to least, "most" to most)
}
