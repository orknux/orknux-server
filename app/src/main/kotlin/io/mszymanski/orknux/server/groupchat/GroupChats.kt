package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.AttachmentStore
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.attachment.ChatAttachmentRepository
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.resolvedRoleIds
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceExcludedUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.MessageType
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

/** A message was put on the end of channel [groupId], at [index]; what waits for one looks again. */
data class ChannelSaid(val groupId: Long, val index: Int)

/** One message of a group chat, with who said it. */
data class GroupSaid(
    val index: Int,
    val content: String,
    val userId: String?,
    val agentId: Long?,
    val authorName: String,
    val at: OffsetDateTime?,
    /** The message this one answers, where it quotes one. */
    val quote: GroupQuote? = null,
    /** The pictures and files it came with, oldest first; empty for a message of words alone. */
    val attachments: List<ChatAttachment> = emptyList(),
    /** The group mention it made - @all or @online - or null. */
    val groupMention: GroupMention? = null,
    /** Who that mention reached when it was said; empty for a message that made none. */
    val reached: List<GroupReached> = emptyList(),
    /**
     * The place of the message whose thread this is a reply in, or null for a message of the channel itself.
     * Not [quote]: a reply that quotes is a line of the channel with a card above it, and a reply in a thread
     * is a line under another one; a line in a thread may quote too.
     */
    val parentIndex: Int? = null,
    /** When this message was last edited, or null if it has never been edited. Issue #126. */
    val editedAt: OffsetDateTime? = null,
    /** Whether this message has been deleted (tombstoned with its words wiped). Issue #126. */
    val deleted: Boolean = false,
)

/**
 * A mention that names a group of the channel's members rather than one of them. `@all` is everybody in the
 * channel, people and agents; `@online` is those of them online now - a person with the workspace open or an MCP
 * client connected (see [io.mszymanski.orknux.server.live.WorkspacePresence]), an agent that is enabled.
 *
 * They are for notifying people: each person reached is told as a mention tells them, and an agent reached does
 * not answer unless the channel's [GroupChat.groupMentionsAskAgents] is on.
 */
enum class GroupMention(val word: String) { ALL("all"), ONLINE("online") }

/** One member a group mention reached: a person by [username], or an agent by [agentId]; [name] as they were called then. */
data class GroupReached(val username: String?, val agentId: Long?, val name: String)

/**
 * The message a line answers, as it is drawn on a card above the line: who said it, when, and what -
 * the words as they were when it was answered, so an original edited afterwards does not rewrite
 * what was answered. [index] is the reference: the place in the thread of the message answered.
 *
 * [deleted] is read when the thread is, off the reference: a place that holds no message reads as
 * one that was deleted, and then [text] is null - what was said is not handed out for a message
 * that is gone, though who said it and when still are, so the card can say whose it was.
 */
data class GroupQuote(
    val index: Int,
    val userId: String?,
    val agentId: Long?,
    val authorName: String,
    val text: String?,
    val at: OffsetDateTime?,
    val deleted: Boolean,
)

/**
 * A group chat's members and its thread: who may read it, who is in it, and
 * what was said, in that order of importance.
 *
 * **Members only.** A group chat is read and written by the people in it and
 * by nobody else - the rule `ChatOwnership` holds for a chat, widened from one
 * person to a list. Seeing the workspace is needed as well, so somebody a role
 * no longer lets into the workspace loses its group chats with it. Anybody else
 * is answered as though there were no such group chat, for the reason a chat
 * is: which conversations colleagues are having is not a fact to hand out.
 *
 * **The thread is written under a lock per group chat.** Spring AI's store
 * saves a conversation whole - every save rewrites it - so two people writing
 * at the same instant would each save the thread with only their own line on
 * the end, and one line would be lost. One server process holds the lock,
 * which is what an installation is.
 */
@Service
class GroupChats(
    private val groups: GroupChatRepository,
    private val members: GroupChatMemberRepository,
    private val lines: GroupChatLineRepository,
    private val notices: GroupChatNoticeRepository,
    private val threadReads: GroupChatThreadReadRepository,
    private val agentThreadReads: GroupChatAgentThreadReadRepository,
    /** The emoji put on messages; see [react]. */
    private val reactionRows: GroupChatReactionRepository,
    private val history: ChatMemoryRepository,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val agents: AgentRepository,
    private val users: AppUserRepository,
    private val roles: RoleRepository,
    private val exclusions: WorkspaceExcludedUserRepository,
    transactions: PlatformTransactionManager,
    /** Where a read receipt that moved is told; everything else said in a group chat is told by its caller. */
    private val hub: GroupChatHub,
    /** The bell, for the author of a message somebody quoted; see [notifyQuoted]. */
    private val desk: io.mszymanski.orknux.server.issue.IssueNewsDesk,
    /** The rows of what was attached to a message; the bytes are [store]'s, as a chat's are. */
    private val attached: ChatAttachmentRepository,
    private val store: AttachmentStore,
    /** Who is online, for @online. */
    private val presence: io.mszymanski.orknux.server.live.WorkspacePresence,
    /** Told once a message is in the thread, so what waits for one - a push, a long poll - looks; see [ChannelSaid]. */
    private val publisher: org.springframework.context.ApplicationEventPublisher,
) {

    private val writing = TransactionTemplate(transactions)

    private val locks = ConcurrentHashMap<Long, Any>()

    fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"

    fun group(id: Long): GroupChat? = groups.findByIdOrNull(id)

    /** Whether the caller is in [group] and can still open its workspace. */
    fun isMember(group: GroupChat, user: String = currentUser()): Boolean {
        val workspace = workspaces.findByIdOrNull(group.workspaceId) ?: return false
        return access.canSee(workspace) && members.findByGroupChatIdAndUserId(requireNotNull(group.id), user) != null
    }

    /** The group chat, where the caller is in it; anything else is refused as one that is not there. */
    fun requireMember(id: Long): GroupChat {
        val group = groups.findByIdOrNull(id) ?: throw GroupChatNotFoundException(id)
        if (!isMember(group)) throw GroupChatNotFoundException(id)
        return group
    }

    fun workspaceOf(group: GroupChat): Workspace = requireNotNull(workspaces.findByIdOrNull(group.workspaceId))

    fun membersOf(groupId: Long): List<GroupChatMember> = members.findByGroupChatIdOrderByIdAsc(groupId)

    fun groupsOf(workspaceId: Long, user: String): List<GroupChat> = groups.of(workspaceId, user)

    /** The channels the agent [agentId] is a member of, in a workspace. */
    fun groupsOfAgent(workspaceId: Long, agentId: Long): List<GroupChat> = groups.ofAgent(workspaceId, agentId)

    /** The direct conversations [user] holds in a workspace and has not hidden. */
    fun directOf(workspaceId: Long, user: String): List<GroupChat> = groups.directOf(workspaceId, user)

    /** One serialises every start of a direct conversation, so two pressed at once make one and not two. */
    private val starting = Any()

    /**
     * The direct conversation between the caller and [other] in a workspace,
     * started if there is none - and shown again to the caller if they had
     * hidden it. True beside it where it was started now.
     *
     * Under a lock and in a transaction of its own, rather than the caller's:
     * the unique pair is what stops a second one, and a second one found by a
     * failed insert would have spoilt the caller's transaction on Postgres.
     */
    fun startDirect(workspaceId: Long, other: AppUser): Pair<GroupChat, Boolean> = synchronized(starting) {
        requireNotNull(
            writing.execute {
                val me = currentUser()
                val pair = GroupChat.pairOf(me, other.username)
                val held = groups.findByWorkspaceIdAndDirectPair(workspaceId, pair)
                if (held != null) {
                    members.findByGroupChatIdAndUserId(requireNotNull(held.id), me)?.takeIf { it.hidden }?.let {
                        it.hidden = false
                        members.save(it)
                    }
                    return@execute held to false
                }
                val group = groups.save(
                    GroupChat(
                        workspaceId = workspaceId,
                        conversationId = java.util.UUID.randomUUID().toString(),
                        // Never shown - each of the two sees the other's name - but it is what the audit says.
                        title = "$me and ${other.username}".take(TITLE_LENGTH),
                        createdBy = me,
                        directPair = pair,
                    ),
                )
                val id = requireNotNull(group.id)
                members.save(GroupChatMember(groupChatId = id, userId = me, addedBy = me))
                members.save(GroupChatMember(groupChatId = id, userId = other.username, addedBy = me))
                group to true
            },
        )
    }

    /** Takes a direct conversation out of [user]'s list until somebody writes in it again. */
    fun hide(group: GroupChat, user: String) {
        val member = members.findByGroupChatIdAndUserId(requireNotNull(group.id), user) ?: return
        member.hidden = true
        members.save(member)
    }

    /** For a direct conversation: the person in it who is not [user]. */
    fun otherOf(group: GroupChat, user: String): String? =
        membersOf(requireNotNull(group.id)).mapNotNull { it.userId }.firstOrNull { !it.equals(user, ignoreCase = true) }

    /** How many of each group chat's messages [user] has not read, by group id. */
    fun unread(held: List<GroupChat>, user: String): Map<Long, Int> {
        if (held.isEmpty()) return emptyMap()
        val seen = members.findByGroupChatIdInAndUserId(held.mapNotNull { it.id }, user).associate { it.groupChatId to it.seen }
        return held.associate { group ->
            val id = requireNotNull(group.id)
            id to (history.findByConversationId(group.conversationId).size - (seen[id] ?: 0)).coerceAtLeast(0)
        }
    }

    /**
     * Unread message index ranges (`seen until total`) per channel/direct chat for [user] in [workspaceId] (#96).
     * Used by [io.mszymanski.orknux.server.issue.NotificationAPI.myNotificationCounts] to compute the exact
     * distinct union of unread messages and unread mention notifications without double-counting.
     */
    fun unreadRanges(workspaceId: Long, user: String): Map<Long, IntRange> {
        val held = groupsOf(workspaceId, user) + directOf(workspaceId, user)
        if (held.isEmpty()) return emptyMap()
        val seen = members.findByGroupChatIdInAndUserId(held.mapNotNull { it.id }, user).associate { it.groupChatId to it.seen }
        val result = HashMap<Long, IntRange>(held.size)
        for (group in held) {
            val id = group.id ?: continue
            val total = history.findByConversationId(group.conversationId).size
            val start = (seen[id] ?: 0).coerceAtLeast(0)
            if (total > start) {
                result[id] = start until total
            }
        }
        return result
    }

    /**
     * The people who may be put in a group chat of [workspace]: everybody a
     * role lets into it, less those it has removed. The same reading of
     * membership the workspace's own Members list makes; somebody let in by a
     * directory group alone is known once they have signed in once.
     */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    fun peopleOf(workspace: Workspace): List<AppUser> {
        val opening = (workspace.roles + workspace.adminRoles).mapNotNull { it.id }.toSet()
        val excluded = exclusions.findAllByIdWorkspaceId(requireNotNull(workspace.id)).map { it.id.username }.toSet()
        val known = roles.findAll().associateBy { it.id }
        return users.findAll()
            .filter { it.username !in excluded }
            .filter { user ->
                user.resolvedAdmin ||
                    (user.roles + user.resolvedRoleIds().mapNotNull { known[it] }).any { it.id in opening || it.administers }
            }
            .sortedBy { it.displayName.lowercase() }
    }

    /** What a person is called in a group chat: their display name, or their username where there is no row. */
    fun nameOf(username: String): String = users.findByUsername(username)?.displayName?.takeIf { it.isNotBlank() } ?: username

    /** An agent that can be put in a group chat of [workspaceId], or the refusal saying why not. */
    fun usableAgent(workspaceId: Long, agentId: Long): Agent {
        val agent = agents.findByIdOrNull(agentId) ?: throw GroupChatAgentUnusableException("That agent no longer exists")
        if (agent.workspaceId != workspaceId) throw GroupChatAgentUnusableException("That agent belongs to another workspace")
        if (!agent.enabled) throw GroupChatAgentUnusableException("${agent.name} is not active")
        if (agent.modelId == null) throw GroupChatAgentUnusableException("${agent.name} has no model chosen, so it cannot answer")
        return agent
    }

    /** A person who can be put in a group chat of [workspace]; their username as the directory spells it. */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    fun requirePerson(workspace: Workspace, username: String): AppUser =
        peopleOf(workspace).firstOrNull { it.username.equals(username.trim(), ignoreCase = true) }
            ?: throw GroupChatPersonUnknownException(username.trim())

    fun create(workspaceId: Long, title: String): GroupChat {
        val named = title.trim().take(TITLE_LENGTH)
        if (named.isEmpty()) throw GroupChatTitleInvalidException()
        val me = currentUser()
        val group = groups.save(
            GroupChat(workspaceId = workspaceId, conversationId = java.util.UUID.randomUUID().toString(), title = named, createdBy = me),
        )
        members.save(GroupChatMember(groupChatId = requireNotNull(group.id), userId = me, addedBy = me))
        return group
    }

    fun addPerson(group: GroupChat, username: String): GroupChatMember {
        val groupId = requireNotNull(group.id)
        members.findByGroupChatIdAndUserId(groupId, username)?.let { return it }
        if (group.direct) throw DirectChatPeopleFixedException()
        // Somebody joining reads from now on, not the whole history as unread.
        val length = history.findByConversationId(group.conversationId).size
        return members.save(GroupChatMember(groupChatId = groupId, userId = username, seen = length, threadsFrom = length, addedBy = currentUser()))
    }

    fun addAgent(group: GroupChat, agentId: Long, replies: GroupChatReplies): GroupChatMember {
        val groupId = requireNotNull(group.id)
        members.findByGroupChatIdAndAgentId(groupId, agentId)?.let { held ->
            held.replies = replies
            return members.save(held)
        }
        return members.save(GroupChatMember(groupChatId = groupId, agentId = agentId, replies = replies, addedBy = currentUser()))
    }

    fun saveMember(member: GroupChatMember): GroupChatMember = members.save(member)

    fun member(group: GroupChat, memberId: Long): GroupChatMember =
        members.findByIdOrNull(memberId)?.takeIf { it.groupChatId == group.id } ?: throw GroupChatMemberNotFoundException(memberId)

    /** Takes somebody out; the last person cannot be, because a group chat of agents alone is one nobody can open. */
    fun remove(group: GroupChat, member: GroupChatMember) {
        // An agent invited into a direct conversation may go again; either of its two people may not.
        if (group.direct && member.userId != null) throw DirectChatPeopleFixedException()
        if (member.userId != null && membersOf(requireNotNull(group.id)).count { it.userId != null } <= 1) throw GroupChatLastPersonException()
        members.delete(member)
    }

    fun rename(group: GroupChat, title: String): GroupChat {
        if (group.direct) throw DirectChatNotRenamableException()
        val named = title.trim().take(TITLE_LENGTH)
        if (named.isEmpty()) throw GroupChatTitleInvalidException()
        group.title = named
        return groups.save(group)
    }

    /** The group chat and everything said in it; the members and the lines go with it by the foreign keys. */
    fun delete(group: GroupChat) {
        /*
         * What was attached goes with it: the rows by the foreign key, but the bytes only by being asked, since
         * the store is the one thing that knows where they are. Files never sent - still in somebody's
         * composer - are the channel's too, and go.
         */
        attached.findByGroupChatIdOrderByUploadedAtAsc(requireNotNull(group.id)).also { gone ->
            gone.forEach { store.remove(it.location) }
            attached.deleteAll(gone)
        }
        history.deleteByConversationId(group.conversationId)
        groups.delete(group)
        // A lock per group chat ever written in would otherwise outlive every one of them.
        group.id?.let { locks.remove(it) }
    }

    /**
     * The group chat and agent a session is the group agent's session of, or
     * null where it is not one: the key `GroupChatAgents` writes, naming a
     * group chat of the session's own workspace. The key alone is not enough,
     * because a workflow's agent node may be given any prefix - `group`
     * included - and a session in another workspace must not wake a turn in
     * this one's group chat. Whether the agent is still in it is the turn's
     * question, not this one's.
     */
    fun agentSessionOf(workspaceId: Long, sessionKey: String): Pair<Long, Long>? {
        val (groupId, agentId) = GroupChatAgents.ofSessionKey(sessionKey) ?: return null
        groups.findByIdOrNull(groupId)?.takeIf { it.workspaceId == workspaceId } ?: return null
        return groupId to agentId
    }

    /** Everything said, with who said it, in order. */
    fun thread(group: GroupChat): List<GroupSaid> {
        val said = history.findByConversationId(group.conversationId)
        val who = lines.findByGroupChatIdOrderByMessageIndexAsc(requireNotNull(group.id)).associateBy { it.messageIndex }
        val files = attached.findByGroupChatIdOrderByUploadedAtAsc(requireNotNull(group.id)).filter { it.messageIndex != null }.groupBy { it.messageIndex }
        return said.mapIndexed { at, message ->
            val line = who[at]
            val gone = line?.deletedAt != null
            GroupSaid(
                index = at,
                content = if (gone) "" else message.text.orEmpty(),
                userId = line?.userId,
                agentId = line?.agentId,
                authorName = line?.authorName ?: if (message.messageType == MessageType.USER) "somebody" else "an agent",
                at = line?.saidAt,
                quote = line?.let { quoteOf(it, said.size, who) },
                attachments = if (gone) emptyList() else files[at].orEmpty(),
                groupMention = if (gone) null else line?.groupMention?.let { word -> GroupMention.entries.firstOrNull { it.name == word } },
                reached = if (gone) emptyList() else line?.groupReached?.let(::reachedFrom).orEmpty(),
                parentIndex = line?.parentIndex,
                editedAt = if (gone) null else line?.editedAt,
                deleted = gone,
            )
        }
    }

    /** Everything attached to messages of [group], oldest first: what an agent's turn reads its pictures from. */
    fun attachmentsOf(group: GroupChat): List<ChatAttachment> =
        attached.findByGroupChatIdOrderByUploadedAtAsc(requireNotNull(group.id)).filter { it.messageIndex != null }

    /** What happened in [group], in the order it happened, each placed by the thread's length at the time. */
    fun notices(group: GroupChat): List<GroupChatNotice> = notices.findByGroupChatIdOrderByMessageIndexAscIdAsc(requireNotNull(group.id))

    /**
     * Says in [group]'s conversation that the caller did something - added
     * [people] or [agents], took them out, left, renamed it. Placed after
     * everything said so far, under the thread's lock so a line being written
     * at the same instant cannot take the same place. Written inside the
     * caller's transaction, beside the change it reports; it is not a message,
     * so it wakes nobody and makes nothing unread.
     */
    fun notice(
        group: GroupChat,
        kind: GroupChatNoticeKind,
        people: List<String> = emptyList(),
        agents: List<String> = emptyList(),
        detail: String? = null,
    ): GroupChatNotice {
        val groupId = requireNotNull(group.id)
        val me = currentUser()
        return synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            notices.save(
                GroupChatNotice(
                    groupChatId = groupId,
                    messageIndex = history.findByConversationId(group.conversationId).size,
                    kind = kind,
                    actorId = me,
                    actorName = nameOf(me).take(TITLE_LENGTH),
                    people = people.joinToString("\n").ifEmpty { null },
                    agents = agents.joinToString("\n").ifEmpty { null },
                    detail = detail?.take(TITLE_LENGTH),
                ),
            )
        }
    }

    /**
     * What [line] quotes as a card draws it, or null where it quotes nothing; [size] is how many messages the
     * thread holds now and [who] its lines by place. The original is deleted where its place holds no message
     * or its line is marked ([markDeleted]) - read here, every time, so a deletion made after the reply was
     * written still shows on it.
     */
    private fun quoteOf(line: GroupChatLine, size: Int, who: Map<Int, GroupChatLine>): GroupQuote? {
        val at = line.quoteIndex ?: return null
        val gone = at < 0 || at >= size || who[at]?.deletedAt != null
        return GroupQuote(
            index = at,
            userId = line.quoteUserId,
            agentId = line.quoteAgentId,
            authorName = line.quoteAuthor.orEmpty(),
            text = if (gone) null else line.quoteText.orEmpty(),
            at = line.quoteAt,
            deleted = gone,
        )
    }

    /**
     * Edits the message at [index] of [group] written by [editor]. Refused for non-authors, deleted messages,
     * or empty text when the message has no attachments. Issue #126.
     */
    fun editMessage(group: GroupChat, index: Int, text: String, editor: String): GroupSaid {
        val groupId = requireNotNull(group.id)
        val trimmed = text.trim()
        return synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            requireNotNull(
                writing.execute {
                    val thread = history.findByConversationId(group.conversationId)
                    if (index < 0 || index >= thread.size) throw GroupChatMessageNotFoundException(index)
                    val line = lines.findByGroupChatIdAndMessageIndex(groupId, index)
                        ?: throw GroupChatMessageNotEditableException()
                    if (line.userId == null || !line.userId.equals(editor, ignoreCase = true)) {
                        throw GroupChatMessageNotEditableException()
                    }
                    if (line.deletedAt != null) throw GroupChatMessageDeletedException()
                    val files = attached.findByGroupChatIdOrderByUploadedAtAsc(groupId).filter { it.messageIndex == index }
                    if (trimmed.isEmpty() && files.isEmpty()) throw GroupChatMessageEmptyException()
                    val updated = thread.toMutableList()
                    updated[index] = UserMessage(trimmed)
                    history.saveAll(group.conversationId, updated)
                    line.editedAt = OffsetDateTime.now()
                    lines.save(line)
                    val who = lines.findByGroupChatIdOrderByMessageIndexAsc(groupId).associateBy { it.messageIndex }
                    GroupSaid(
                        index = index,
                        content = trimmed,
                        userId = line.userId,
                        agentId = line.agentId,
                        authorName = line.authorName,
                        at = line.saidAt,
                        quote = quoteOf(line, thread.size, who),
                        attachments = files,
                        groupMention = line.groupMention?.let { word -> GroupMention.entries.firstOrNull { it.name == word } },
                        reached = line.groupReached?.let(::reachedFrom).orEmpty(),
                        parentIndex = line.parentIndex,
                        editedAt = line.editedAt,
                        deleted = false,
                    )
                },
            )
        }
    }

    /**
     * Deletes the message at [index] of [group] (soft-delete tombstone with words, attachments, and reactions wiped).
     * Allowed for the message's author, or for a workspace administrator in a channel ([isAdmin]). Issue #126.
     */
    fun deleteMessage(group: GroupChat, index: Int, actor: String, isAdmin: Boolean): GroupSaid {
        val groupId = requireNotNull(group.id)
        return synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            requireNotNull(
                writing.execute {
                    val thread = history.findByConversationId(group.conversationId)
                    if (index < 0 || index >= thread.size) throw GroupChatMessageNotFoundException(index)
                    val line = lines.findByGroupChatIdAndMessageIndex(groupId, index)
                    val isAuthor = line?.userId != null && line.userId.equals(actor, ignoreCase = true)
                    if (!isAuthor && !isAdmin) throw GroupChatMessageNotDeletableException()
                    val now = OffsetDateTime.now()
                    val target = if (line != null) {
                        if (line.deletedAt == null) {
                            line.deletedAt = now
                            line.editedAt = null
                            lines.save(line)
                        }
                        line
                    } else {
                        lines.save(
                            GroupChatLine(
                                groupChatId = groupId,
                                messageIndex = index,
                                authorName = if (thread[index].messageType == MessageType.USER) "somebody" else "an agent",
                                saidAt = now,
                                deletedAt = now,
                            ),
                        )
                    }
                    // Wipe the stored words so deleted content (such as an accidental secret) is removed from the DB.
                    val updated = thread.toMutableList()
                    updated[index] = if (thread[index].messageType == MessageType.USER) UserMessage("") else AssistantMessage("")
                    history.saveAll(group.conversationId, updated)
                    // Remove attachments and reactions on the deleted message.
                    attached.findByGroupChatIdOrderByUploadedAtAsc(groupId).filter { file -> file.messageIndex == index }.also { gone ->
                        gone.forEach { file -> store.remove(file.location) }
                        if (gone.isNotEmpty()) attached.deleteAll(gone)
                    }
                    reactionRows.findByGroupChatIdAndMessageIndexOrderByIdAsc(groupId, index).also { gone ->
                        if (gone.isNotEmpty()) reactionRows.deleteAll(gone)
                    }
                    val who = lines.findByGroupChatIdOrderByMessageIndexAsc(groupId).associateBy { it.messageIndex }
                    GroupSaid(
                        index = index,
                        content = "",
                        userId = target.userId,
                        agentId = target.agentId,
                        authorName = target.authorName,
                        at = target.saidAt,
                        quote = quoteOf(target, thread.size, who),
                        attachments = emptyList(),
                        groupMention = null,
                        reached = emptyList(),
                        parentIndex = target.parentIndex,
                        editedAt = null,
                        deleted = true,
                    )
                },
            )
        }
    }

    /**
     * Marks the message at [index] deleted, which is what a quote of it then says. Not a door of its own: nothing
     * in a channel deletes a message yet, and whatever does - its words blanked, its author or an administrator
     * asking - calls this rather than writing the column. Nothing happens for a place nothing was said at.
     */
    fun markDeleted(groupId: Long, index: Int) {
        synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            writing.executeWithoutResult {
                lines.findByGroupChatIdAndMessageIndex(groupId, index)?.let {
                    it.deletedAt = OffsetDateTime.now()
                    lines.save(it)
                    // A deleted message keeps no picture of its own: the bytes and the rows go with it.
                    attached.findByGroupChatIdOrderByUploadedAtAsc(groupId).filter { file -> file.messageIndex == index }.also { gone ->
                        gone.forEach { file -> store.remove(file.location) }
                        attached.deleteAll(gone)
                    }
                }
            }
        }
    }

    /**
     * Who [mention] reaches in [group] when [author] - a person, or an agent - says it: every member but the author;
     * for @online only the people online now in the channel's workspace and the agents that are enabled. Read when
     * the message is said and kept with it, because who was online is a fact of that moment.
     */
    fun reachOf(group: GroupChat, mention: GroupMention, author: String?, authorAgent: Long?): List<GroupReached> {
        val online = mention == GroupMention.ONLINE
        return membersOf(requireNotNull(group.id)).mapNotNull { member ->
            val person = member.userId
            when {
                person != null -> {
                    if (person.equals(author, ignoreCase = true)) return@mapNotNull null
                    if (online && !presence.online(group.workspaceId, person)) return@mapNotNull null
                    GroupReached(person, null, nameOf(person))
                }
                else -> {
                    val id = member.agentId ?: return@mapNotNull null
                    if (id == authorAgent) return@mapNotNull null
                    val agent = agents.findByIdOrNull(id) ?: return@mapNotNull null
                    if (online && !agent.enabled) return@mapNotNull null
                    GroupReached(null, id, agent.name)
                }
            }
        }
    }

    /** What @all and @online would reach for the caller now, for the composer's hint: how many people and agents, each. */
    fun reachCounts(group: GroupChat): Map<GroupMention, Int> =
        GroupMention.entries.associateWith { reachOf(group, it, currentUser(), null).size }

    /** Sets whether @all and @online also ask the agents of [group] to answer. */
    fun setGroupMentionsAskAgents(group: GroupChat, on: Boolean): GroupChat {
        group.groupMentionsAskAgents = on
        return groups.save(group)
    }

    /** Sets whether a person's reply to an agent's message in [group] asks it to answer. */
    fun setRepliesWakeAgents(group: GroupChat, on: Boolean): GroupChat {
        group.repliesWakeAgents = on
        return groups.save(group)
    }

    /** Sets whether the threads of [group] show who has seen their replies. */
    fun setThreadReceipts(group: GroupChat, on: Boolean): GroupChat {
        group.threadReceipts = on
        return groups.save(group)
    }

    /**
     * Tells each person [said]'s group mention reached, as a mention tells the person it names: their bell, and the
     * mail or the phone where they chose those. Never the author. An agent reached gets no bell; whether it
     * answers is [GroupChatAgents.heard]'s question and the channel's setting.
     */
    fun notifyGroupMention(group: GroupChat, said: GroupSaid) {
        val mention = said.groupMention ?: return
        said.reached.mapNotNull { it.username }.filterNot { it.equals(said.userId, ignoreCase = true) }.forEach { to ->
            desk.note(
                workspaceId = group.workspaceId,
                actor = said.authorName,
                says = "${said.authorName} mentioned @${mention.word} in ${if (group.direct) "your conversation" else group.title}: ${said.content.take(NOTIFIED_LENGTH)}",
                link = "/chat/group/${group.id}?message=${said.index}",
                to = io.mszymanski.orknux.server.issue.NewsReader(io.mszymanski.orknux.server.issue.AssigneeKind.USER, to),
            )
        }
    }

    /**
     * Tells each person [said] names with @, as @all and a quote-reply already tell theirs: their bell, and the
     * mail or the phone where they chose those. A person was told of a quote and of @all but not of being
     * named, the one a mention exists for (cross-testing 1.7.1). Never the author, nobody outside the channel,
     * and not twice: one reached by the message's @all or @online, or whose message it quotes, is told there.
     */
    fun notifyMentioned(group: GroupChat, said: GroupSaid) {
        val people = membersOf(requireNotNull(group.id)).mapNotNull { it.userId }
        if (people.isEmpty()) return
        val toldElsewhere = buildSet {
            if (said.groupMention != null) said.reached.mapNotNull { it.username }.forEach { add(it.lowercase()) }
            said.quote?.takeUnless { it.deleted }?.userId?.let { add(it.lowercase()) }
        }
        mentioned(said.content, people)
            .map { people[it] }
            .filterNot { it.equals(said.userId, ignoreCase = true) || it.lowercase() in toldElsewhere }
            .forEach { to ->
                desk.note(
                    workspaceId = group.workspaceId,
                    actor = said.authorName,
                    says = "${said.authorName} mentioned you in ${if (group.direct) "your conversation" else group.title}: ${said.content.take(NOTIFIED_LENGTH)}",
                    link = "/chat/group/${group.id}?message=${said.index}",
                    to = io.mszymanski.orknux.server.issue.NewsReader(io.mszymanski.orknux.server.issue.AssigneeKind.USER, to),
                )
            }
    }

    /**
     * Tells the people in the thread [said] is a reply in - whoever opened it and whoever has replied there - that
     * somebody answered, as a thread does in any chat: the conversation went on under a message they may no longer
     * have open. Never the author, nobody no longer in the channel, and not twice: one named with @, reached by
     * @all or @online, or whose message it quotes is told there instead. Nothing for a message of the channel itself.
     */
    fun notifyThread(group: GroupChat, said: GroupSaid) {
        val root = said.parentIndex ?: return
        val groupId = requireNotNull(group.id)
        val people = membersOf(groupId).mapNotNull { it.userId }
        if (people.isEmpty()) return
        val toldElsewhere = buildSet {
            if (said.groupMention != null) said.reached.mapNotNull { it.username }.forEach { add(it.lowercase()) }
            said.quote?.takeUnless { it.deleted }?.userId?.let { add(it.lowercase()) }
            mentioned(said.content, people).forEach { add(people[it].lowercase()) }
            said.userId?.let { add(it.lowercase()) }
        }
        val inThread = lines.findByGroupChatIdOrderByMessageIndexAsc(groupId)
            .filter { (it.messageIndex == root || it.parentIndex == root) && it.deletedAt == null }
            .mapNotNull { it.userId }
        val present = people.associateBy { it.lowercase() }
        inThread.map { it.lowercase() }.distinct()
            .filterNot { it in toldElsewhere }
            .mapNotNull { present[it] }
            .forEach { to ->
                desk.note(
                    workspaceId = group.workspaceId,
                    actor = said.authorName,
                    says = "${said.authorName} replied in a thread in ${group.title}: ${said.content.take(NOTIFIED_LENGTH)}",
                    link = "/chat/group/${group.id}?message=${said.index}",
                    to = io.mszymanski.orknux.server.issue.NewsReader(io.mszymanski.orknux.server.issue.AssigneeKind.USER, to),
                )
            }
    }

    /**
     * Tells the person whose message [said] quotes, as a mention tells the person it names: their bell,
     * and the mail or the phone where they chose those. Not the one who wrote it - nobody is told of their
     * own reply - and not somebody no longer in the channel, who could not open it. An agent that was
     * quoted is not told here: it is woken, as a mention wakes it, by [GroupChatAgents.heard].
     */
    fun notifyQuoted(group: GroupChat, said: GroupSaid) {
        val quote = said.quote?.takeUnless { it.deleted } ?: return
        val to = quote.userId ?: return
        if (to.equals(said.userId, ignoreCase = true)) return
        if (members.findByGroupChatIdAndUserId(requireNotNull(group.id), to) == null) return
        // A NOTE, as an agent's reminder is: its words are the line the bell and the lock screen show, and its
        // link opens the channel at the reply. Its own kind of news would be one an older jar cannot read.
        desk.note(
            workspaceId = group.workspaceId,
            actor = said.authorName,
            says = "${said.authorName} replied to your message in ${if (group.direct) "your conversation" else group.title}: ${said.content.take(NOTIFIED_LENGTH)}",
            link = "/chat/group/${group.id}?message=${said.index}",
            to = io.mszymanski.orknux.server.issue.NewsReader(io.mszymanski.orknux.server.issue.AssigneeKind.USER, to),
        )
    }

    /**
     * What [username] says, put on the end of the thread. [replyTo] is a message it quotes; [inThread] a message
     * of the channel it is a reply under - a reply to a reply goes under the message that opened its thread.
     */
    fun sayAsPerson(
        groupId: Long,
        username: String,
        text: String,
        replyTo: Int? = null,
        attachmentIds: List<Long> = emptyList(),
        inThread: Int? = null,
        asName: String? = null,
    ): GroupSaid {
        val message = text.trim()
        // A picture or a file is something said: only a message with nothing at all in it is refused.
        if (message.isEmpty() && attachmentIds.isEmpty()) throw GroupChatMessageEmptyException()
        return append(groupId, message, userId = username, agentId = null, name = asName ?: nameOf(username), replyTo = replyTo, attachmentIds = attachmentIds, inThread = inThread)
    }

    /**
     * One short line from the tracker - "Claude claimed #44" - put on the end of the thread under the tracker's own
     * name, with nobody and no agent behind it: it wakes no agent, and reaches a member's Claude Code as any
     * message not meant for it does.
     */
    fun sayAsTracker(groupId: Long, text: String): GroupSaid =
        append(groupId, text.trim().take(TRACKER_LINE), userId = null, agentId = null, name = TRACKER_NAME)

    /** The place of the newest message of [groupId], or null where none was said. */
    fun lastIndex(groupId: Long): Int? = lines.lastIndex(groupId)

    /** Whether anybody but [user] said something in [groupId] after the place [after]. */
    fun saidByOthersAfter(groupId: Long, after: Int, user: String): Boolean = lines.saidByOthersAfter(groupId, after, user)

    /** Links the channel to the tracker, or takes the link away. */
    fun linkToTracker(group: GroupChat, linked: Boolean): GroupChat {
        group.trackerLinked = linked
        return groups.save(group)
    }

    /** What an agent answered, put on the end of the thread - quoting [replyTo] and inside [inThread] where set. */
    fun sayAsAgent(groupId: Long, agent: Agent, text: String, replyTo: Int? = null, inThread: Int? = null): GroupSaid =
        append(groupId, text.trim(), userId = null, agentId = agent.id, name = agent.name, replyTo = replyTo, inThread = inThread)

    /**
     * The message that opened the thread [index] belongs to: [index] itself where it is a message of the channel,
     * its parent where it is a reply. Null where nothing was said at [index] of a thread [size] long.
     */
    private fun rootOf(groupId: Long, index: Int, size: Int): Int? {
        if (index < 0 || index >= size) return null
        return lines.findByGroupChatIdAndMessageIndex(groupId, index)?.parentIndex ?: index
    }

    private fun append(
        groupId: Long,
        text: String,
        userId: String?,
        agentId: Long?,
        name: String,
        replyTo: Int? = null,
        attachmentIds: List<Long> = emptyList(),
        inThread: Int? = null,
    ): GroupSaid =
        synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            val said = requireNotNull(
                writing.execute {
                    val group = groups.findByIdOrNull(groupId) ?: throw GroupChatNotFoundException(groupId)
                    val thread = history.findByConversationId(group.conversationId)
                    /*
                     * Threads are a channel's. A direct conversation is one line of talk between two people, and a
                     * reply there is refused rather than quietly stored as a message of the conversation.
                     */
                    val parent = inThread?.let { at ->
                        if (group.direct) throw DirectChatNoThreadsException()
                        rootOf(groupId, at, thread.size) ?: throw GroupChatMessageNotFoundException(at)
                    } ?: replyTo?.let { at ->
                        /*
                         * A reply to a message in a thread is said in that thread unless a thread was named: a
                         * client that knows nothing of threads answers by quoting, and its answer landed in the
                         * channel, out of the conversation it answered (alice, rc.14).
                         */
                        lines.findByGroupChatIdAndMessageIndex(groupId, at)?.parentIndex
                    }
                    /*
                     * A reply keeps what it answers: the place, and a snapshot of who said it, when, and
                     * what - taken now, under the lock, so what is quoted is what the thread held when it
                     * was answered. Refused for a place nothing was said at.
                     */
                    // A group mention: who it reaches is settled now, under the lock, and kept with the line.
                    val made = groupMentionsIn(text)
                    val groupMade = if (GroupMention.ALL in made) GroupMention.ALL else made.firstOrNull()
                    val reachedNow = groupMade?.let { reachOf(group, it, userId, agentId) }.orEmpty()
                    val answered = replyTo?.let { at ->
                        if (at < 0 || at >= thread.size) throw GroupChatMessageNotFoundException(at)
                        val original = lines.findByGroupChatIdAndMessageIndex(groupId, at)
                        val words = thread[at].text.orEmpty()
                        GroupChatLine(
                            groupChatId = groupId, messageIndex = thread.size, userId = userId, agentId = agentId,
                            authorName = name.take(TITLE_LENGTH), saidAt = OffsetDateTime.now(),
                            quoteIndex = at,
                            quoteUserId = original?.userId,
                            quoteAgentId = original?.agentId,
                            quoteAuthor = (original?.authorName ?: if (thread[at].messageType == MessageType.USER) "somebody" else "an agent").take(TITLE_LENGTH),
                            quoteText = if (words.length > QUOTE_LENGTH) words.take(QUOTE_LENGTH - 1) + "…" else words,
                            quoteAt = original?.saidAt,
                            groupMention = groupMade?.name,
                            groupReached = reachedNow.takeIf { groupMade != null }?.let(::reachedText),
                            parentIndex = parent,
                        )
                    }
                    /*
                     * The files it came with are the channel's from here: only ones sent to this channel, by
                     * the one saying it, and not yet put under a message - an id from anywhere else is dropped
                     * rather than argued with, as a chat's is. Placed under the message by its place.
                     */
                    val claimed = if (attachmentIds.isEmpty() || userId == null) {
                        emptyList()
                    } else {
                        attached.findAllById(attachmentIds.distinct())
                            .filter { it.groupChatId == groupId && it.messageIndex == null && it.uploadedBy == userId && it.workspaceId == group.workspaceId }
                            .sortedBy { attachmentIds.indexOf(it.id) }
                            .onEach {
                                it.messageIndex = thread.size
                                attached.save(it)
                            }
                    }
                    if (text.isEmpty() && claimed.isEmpty()) throw GroupChatMessageEmptyException()
                    val message = if (userId != null) UserMessage(text) else AssistantMessage(text)
                    val now = OffsetDateTime.now()
                    /*
                     * Who said it and what was said commit together in this transaction: [ChatMemoryConfig] wires
                     * the message store onto the application's transaction manager so `history.saveAll` joins
                     * `writing` instead of committing early on its own connection. Issue #90.
                     */
                    val line = lines.save(
                        answered ?: GroupChatLine(
                            groupChatId = groupId, messageIndex = thread.size, userId = userId, agentId = agentId,
                            authorName = name.take(TITLE_LENGTH), saidAt = now,
                            groupMention = groupMade?.name,
                            groupReached = reachedNow.takeIf { groupMade != null }?.let(::reachedText),
                            parentIndex = parent,
                        ),
                    )
                    history.saveAll(group.conversationId, thread + message)
                    group.lastMessageAt = now
                    groups.save(group)
                    // Something new said in a direct conversation brings it back to whoever had hidden it.
                    if (group.direct) {
                        members.findByGroupChatIdOrderByIdAsc(groupId).filter { it.hidden }.forEach {
                            it.hidden = false
                            members.save(it)
                        }
                    }
                    // Who wrote it has read it - and an agent that writes has read what it answered.
                    (userId?.let { members.findByGroupChatIdAndUserId(groupId, it) } ?: agentId?.let { members.findByGroupChatIdAndAgentId(groupId, it) })?.let {
                        if (userId != null) it.seen = thread.size + 1
                        read(it, thread.size)
                    }
                    GroupSaid(
                        thread.size, text, userId, agentId, name, now,
                        quote = replyTo?.let { at -> quoteOf(line, thread.size + 1, listOfNotNull(lines.findByGroupChatIdAndMessageIndex(groupId, at)).associateBy { it.messageIndex }) },
                        groupMention = groupMade,
                        reached = reachedNow,
                        attachments = claimed,
                        parentIndex = parent,
                    )
                },
            )
            // Committed by now, where this was not called inside a transaction of somebody's: what waits may look.
            announce(groupId, said.index)
            said
        }

    /** Tells what waits on [groupId] that message [index] is there, once it is committed; at once where nothing is being committed. */
    private fun announce(groupId: Long, index: Int) {
        val event = ChannelSaid(groupId, index)
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                object : org.springframework.transaction.support.TransactionSynchronization {
                    override fun afterCommit() = publisher.publishEvent(event)
                },
            )
        } else {
            publisher.publishEvent(event)
        }
    }

    /** Message [index] of [group] with who said it, or null where there is none. */
    fun said(group: GroupChat, index: Int): GroupSaid? = thread(group).getOrNull(index)

    /** What was said in [group] after the place [after], oldest first. */
    fun since(group: GroupChat, after: Int): List<GroupSaid> = thread(group).filter { it.index > after }

    /** The thread as it is shown: each message with the reactions on it and, on one that opened a thread, how many replies it holds. */
    fun views(group: GroupChat): List<GroupChatMessageView> {
        val reacted = reactions(group).groupBy { it.messageIndex }
        val thread = thread(group)
        val replies = thread.filterNot { it.deleted }.mapNotNull { it.parentIndex }.groupingBy { it }.eachCount()
        return thread.map {
            GroupChatMessageView.of(it, if (it.deleted) emptyList() else reacted[it.index].orEmpty().map(GroupChatReactionView::of), replies[it.index] ?: 0)
        }
    }

    /** The group chat read up to now by [user]. */
    fun markRead(group: GroupChat, user: String) {
        val groupId = requireNotNull(group.id)
        val member = members.findByGroupChatIdAndUserId(groupId, user) ?: return
        val length = history.findByConversationId(group.conversationId).size
        if (member.seen != length) {
            member.seen = length
            members.save(member)
        }
        if (length > 0) read(member, length - 1)
    }

    /**
     * [member] has read the thread up to the message at [index]: its read
     * receipt moves there, and every page following the group chat is told
     * with a `read` frame. Only ever forward - a page showing an older
     * window, or an agent judging a message it read already, moves nothing.
     */
    fun read(member: GroupChatMember, index: Int) {
        // Against what was recorded, not what seen implies: seen may just have been moved by the caller.
        val held = member.readIndex
        if (held != null && held >= index) return
        member.readIndex = index
        member.readAt = OffsetDateTime.now()
        members.save(member)
        hub.post(member.groupChatId, "read", readView(member) ?: return)
    }

    /** Where every member of [group] has read up to, for the receipts under its messages. */
    fun reads(group: GroupChat): List<GroupChatReadView> = membersOf(requireNotNull(group.id)).mapNotNull(::readView)

    /**
     * How far each member now in [group] - people and agents - has read each of its threads, for the receipts under
     * the replies; empty where the channel does not show them.
     */
    fun threadReceipts(group: GroupChat): List<GroupChatThreadSeenView> {
        if (!group.threadReceipts) return emptyList()
        val id = requireNotNull(group.id)
        val within = membersOf(id)
        val people = within.filter { it.userId != null }.associateBy { it.userId }
        val asked = within.filter { it.agentId != null }.associateBy { it.agentId }
        return threadReads.findByGroupChatIdOrderByRootIndexAsc(id).mapNotNull { one -> people[one.userId]?.let { seenView(it, one.rootIndex, one.readIndex, one.readAt) } } +
            agentThreadReads.findByGroupChatIdOrderByRootIndexAsc(id).mapNotNull { one -> asked[one.agentId]?.let { seenView(it, one.rootIndex, one.readIndex, one.readAt) } }
    }

    /** [member], an agent, has taken the thread of the message at [root] in, up to [through]: what its turn there was given to read. */
    fun agentReadThread(group: GroupChat, member: GroupChatMember, root: Int, through: Int) {
        val id = requireNotNull(group.id)
        val agentId = requireNotNull(member.agentId)
        if (through <= root) return
        val moved = synchronized(locks.computeIfAbsent(id) { Any() }) {
            writing.execute {
                val held = agentThreadReads.findByGroupChatIdAndAgentIdAndRootIndex(id, agentId, root)
                when {
                    held == null -> agentThreadReads.save(
                        GroupChatAgentThreadRead(groupChatId = id, agentId = agentId, rootIndex = root, readIndex = through, readAt = OffsetDateTime.now()),
                    )
                    held.readIndex >= through -> null
                    else -> agentThreadReads.save(
                        held.apply {
                            readIndex = through
                            readAt = OffsetDateTime.now()
                        },
                    )
                }
            }
        } ?: return
        if (group.threadReceipts) seenView(member, root, moved.readIndex, moved.readAt)?.let { hub.post(id, THREAD_SEEN, it) }
    }

    /** Null for an agent that is gone. */
    private fun seenView(member: GroupChatMember, root: Int, index: Int, at: OffsetDateTime?): GroupChatThreadSeenView? {
        val person = member.userId
        val name = if (person != null) nameOf(person) else agents.findByIdOrNull(requireNotNull(member.agentId))?.name ?: return null
        return GroupChatThreadSeenView(
            parentIndex = root,
            memberId = requireNotNull(member.id).toString(),
            kind = if (person != null) GroupChatMemberKind.PERSON else GroupChatMemberKind.AGENT,
            username = person,
            agentId = member.agentId?.toString(),
            name = name,
            index = index,
            at = at?.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }

    /** How far [user] has read the threads of [group]: nobody else is told, but for the [threadReceipts] of a channel that shows them. */
    fun threadReads(group: GroupChat, user: String): GroupChatThreadReadsView {
        val id = requireNotNull(group.id)
        return GroupChatThreadReadsView(
            from = members.findByGroupChatIdAndUserId(id, user)?.threadsFrom ?: 0,
            threads = threadReads.findByGroupChatIdAndUserIdOrderByRootIndexAsc(id, user).map { GroupChatThreadReadView(it.rootIndex, it.readIndex) },
        )
    }

    /**
     * [user] has read the thread of the message at [root] up to the one at
     * [through] - what their page had, so a reply that arrived meanwhile is
     * still new. Only ever forward, and told to their own other pages alone - and to everybody's where the
     * channel shows who has seen its replies.
     */
    fun readThread(group: GroupChat, user: String, root: Int, through: Int) {
        val id = requireNotNull(group.id)
        val moved = synchronized(locks.computeIfAbsent(id) { Any() }) {
            writing.execute {
                // Nothing further than what was said: a place in the future would keep replies from ever being new.
                val index = minOf(through, lines.lastIndex(id) ?: return@execute null)
                val held = threadReads.findByGroupChatIdAndUserIdAndRootIndex(id, user, root)
                when {
                    lines.findByGroupChatIdAndMessageIndex(id, root) == null || index <= root -> null
                    held == null -> threadReads.save(GroupChatThreadRead(groupChatId = id, userId = user, rootIndex = root, readIndex = index, readAt = OffsetDateTime.now()))
                    held.readIndex >= index -> null
                    else -> threadReads.save(
                        held.apply {
                            readIndex = index
                            readAt = OffsetDateTime.now()
                        },
                    )
                }
            }
        } ?: return
        hub.post(id, THREAD_READ, GroupChatThreadReadFrame(user, moved.rootIndex, moved.readIndex))
        if (group.threadReceipts) {
            members.findByGroupChatIdAndUserId(id, user)?.let { seenView(it, root, moved.readIndex, moved.readAt) }?.let { hub.post(id, THREAD_SEEN, it) }
        }
    }

    private fun readView(member: GroupChatMember): GroupChatReadView? {
        val index = member.readThrough ?: return null
        val person = member.userId
        val name = if (person != null) nameOf(person) else agents.findByIdOrNull(requireNotNull(member.agentId))?.name ?: return null
        return GroupChatReadView(
            memberId = requireNotNull(member.id).toString(),
            kind = if (person != null) GroupChatMemberKind.PERSON else GroupChatMemberKind.AGENT,
            username = person,
            agentId = member.agentId?.toString(),
            name = name,
            index = index,
            at = member.readAt?.format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }

    /** Every reaction in [group], by the message's place and then in the order they were put on. */
    fun reactions(group: GroupChat): List<GroupChatReaction> = reactionRows.findByGroupChatIdOrderByMessageIndexAscIdAsc(requireNotNull(group.id))

    /** The reactions on one message, in the order they were put on. */
    fun reactionsOn(groupId: Long, index: Int): List<GroupChatReaction> = reactionRows.findByGroupChatIdAndMessageIndexOrderByIdAsc(groupId, index)

    /**
     * Puts [emoji] on the message at [index] for [member], or takes it back
     * where [on] is false. The row added or removed, or null where there was
     * nothing to do - the same emoji put on twice, or one taken back that was
     * never there - which is not a refusal: pressing a chip twice on two pages
     * is one person meaning the same thing.
     *
     * Under the thread's lock, so two presses at once are one row rather than
     * a broken unique constraint, and refused for a place nothing was said at.
     */
    fun react(group: GroupChat, member: GroupChatMember, index: Int, emoji: String, on: Boolean): GroupChatReaction? {
        val groupId = requireNotNull(group.id)
        val said = emojiOf(emoji)
        return synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            writing.execute {
                if (index < 0 || index >= history.findByConversationId(group.conversationId).size) throw GroupChatMessageNotFoundException(index)
                if (lines.findByGroupChatIdAndMessageIndex(groupId, index)?.deletedAt != null) throw GroupChatMessageDeletedException()
                val held = reactionRows.findByGroupChatIdAndMessageIndexOrderByIdAsc(groupId, index)
                    .firstOrNull { it.emoji == said && it.userId == member.userId && it.agentId == member.agentId }
                when {
                    on && held == null -> {
                        val name = member.userId?.let(::nameOf)
                            ?: agents.findByIdOrNull(requireNotNull(member.agentId))?.name
                            ?: "an agent"
                        reactionRows.save(
                            GroupChatReaction(
                                groupChatId = groupId, messageIndex = index, userId = member.userId, agentId = member.agentId,
                                authorName = name.take(TITLE_LENGTH), emoji = said,
                            ),
                        )
                    }
                    !on && held != null -> held.also { reactionRows.delete(it) }
                    else -> null
                }
            }
        }
    }

    companion object {
        /** Matches the column. */
        const val TITLE_LENGTH = 200

        /** The frame a person's own pages hear when they read a thread. */
        const val THREAD_READ = "thread_read"

        /** Somebody read a thread, told to every page of a channel that shows it. Not [THREAD_READ], which a page takes for its own reader's. */
        const val THREAD_SEEN = "thread_seen"

        /** What the tracker is called where it speaks in a channel, and the most one of its lines says. */
        const val TRACKER_NAME = "Tracker"
        const val TRACKER_LINE = 300

        /** Matches the reaction's column. */
        const val EMOJI_LENGTH = 32

        /** How much of a quoted message is kept: a card shows two or three lines of it, and the rest would only be carried. */
        const val QUOTE_LENGTH = 500

        /** How much of a reply the bell carries: it is read on a lock screen. */
        private const val NOTIFIED_LENGTH = 140

        /**
         * [raw] as a reaction: one emoji, trimmed. A picture rather than a
         * word - at least one symbol, no letters and no spaces - and short
         * enough for its column; a flag, a skin tone or a family joined with
         * zero-width joiners is still one. Anything else is refused.
         */
        fun emojiOf(raw: String): String {
            val said = raw.trim()
            if (said.isEmpty() || said.length > EMOJI_LENGTH) throw GroupChatReactionInvalidException()
            val points = said.codePoints().toArray()
            val pictured = points.any { Character.getType(it) == Character.OTHER_SYMBOL.toInt() || it == KEYCAP }
            val worded = points.any { Character.isLetter(it) || Character.isWhitespace(it) || Character.isISOControl(it) }
            if (!pictured || worded) throw GroupChatReactionInvalidException()
            return said
        }

        /** The combining keycap that makes 1️⃣ of a digit. */
        private const val KEYCAP = 0x20E3

        /** `@all` or `@online`, whole and case-blind, after anything that cannot carry a name on, as a name's mention is. */
        private val GROUP_MENTION = Regex("(^|[^\\w@])@(all|online)(?![\\w-])", RegexOption.IGNORE_CASE)

        /** The group mentions [text] makes. */
        fun groupMentionsIn(text: String): Set<GroupMention> =
            GROUP_MENTION.findAll(text).map { found -> GroupMention.entries.first { it.word.equals(found.groupValues[2], ignoreCase = true) } }.toSet()

        /** [reached] as the column keeps it: one line each, kind, id and name apart by tabs. */
        fun reachedText(reached: List<GroupReached>): String = reached.joinToString("\n") {
            val name = it.name.replace(Regex("[\\t\\r\\n]+"), " ")
            if (it.username != null) "P\t${it.username}\t$name" else "A\t${it.agentId}\t$name"
        }

        /** What [reachedText] wrote, read back. */
        fun reachedFrom(text: String): List<GroupReached> = text.lines().filter { it.isNotBlank() }.mapNotNull { row ->
            val parts = row.split('\t', limit = 3)
            if (parts.size < 3) return@mapNotNull null
            when (parts[0]) {
                "P" -> GroupReached(parts[1], null, parts[2])
                "A" -> parts[1].toLongOrNull()?.let { GroupReached(null, it, parts[2]) }
                else -> null
            }
        }

        /**
         * Which of [names] a message @-mentions, by the name's position in the
         * list. A name is matched whole and case-blind, followed by anything
         * that cannot carry a name on - so `@Helper,` names Helper and
         * `@Helpers` does not - and longest first, so an agent called "Code
         * Review" is not read as one called "Code" with " Review" after it.
         * A name may have spaces in it, because an agent's often does, and the
         * composer writes it out whole.
         */
        fun mentioned(text: String, names: List<String>): Set<Int> {
            val found = mutableSetOf<Int>()
            var rest = text
            names.withIndex().sortedByDescending { it.value.length }.forEach { (at, name) ->
                if (name.isBlank()) return@forEach
                val pattern = Regex("(^|[^\\w@])@" + Regex.escape(name) + "(?![\\w-])", RegexOption.IGNORE_CASE)
                if (pattern.containsMatchIn(rest)) {
                    found += at
                    // Taken out once found, so a shorter name inside it is not found again in the same words.
                    rest = pattern.replace(rest) { it.groupValues[1] }
                }
            }
            return found
        }
    }
}
