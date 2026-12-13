package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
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

/** One message of a group chat, with who said it. */
data class GroupSaid(
    val index: Int,
    val content: String,
    val userId: String?,
    val agentId: Long?,
    val authorName: String,
    val at: OffsetDateTime?,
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
    private val history: ChatMemoryRepository,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val agents: AgentRepository,
    private val users: AppUserRepository,
    private val roles: RoleRepository,
    private val exclusions: WorkspaceExcludedUserRepository,
    transactions: PlatformTransactionManager,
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
        return members.save(GroupChatMember(groupChatId = groupId, userId = username, seen = length, addedBy = currentUser()))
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
        return said.mapIndexed { at, message ->
            val line = who[at]
            GroupSaid(
                index = at,
                content = message.text.orEmpty(),
                userId = line?.userId,
                agentId = line?.agentId,
                authorName = line?.authorName ?: if (message.messageType == MessageType.USER) "somebody" else "an agent",
                at = line?.saidAt,
            )
        }
    }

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

    /** What [username] says, put on the end of the thread. */
    fun sayAsPerson(groupId: Long, username: String, text: String): GroupSaid {
        val message = text.trim()
        if (message.isEmpty()) throw GroupChatMessageEmptyException()
        return append(groupId, message, userId = username, agentId = null, name = nameOf(username))
    }

    /** What an agent answered, put on the end of the thread. */
    fun sayAsAgent(groupId: Long, agent: Agent, text: String): GroupSaid =
        append(groupId, text.trim(), userId = null, agentId = agent.id, name = agent.name)

    private fun append(groupId: Long, text: String, userId: String?, agentId: Long?, name: String): GroupSaid =
        synchronized(locks.computeIfAbsent(groupId) { Any() }) {
            requireNotNull(
                writing.execute {
                    val group = groups.findByIdOrNull(groupId) ?: throw GroupChatNotFoundException(groupId)
                    val thread = history.findByConversationId(group.conversationId)
                    val message = if (userId != null) UserMessage(text) else AssistantMessage(text)
                    history.saveAll(group.conversationId, thread + message)
                    val now = OffsetDateTime.now()
                    lines.save(
                        GroupChatLine(
                            groupChatId = groupId, messageIndex = thread.size, userId = userId, agentId = agentId,
                            authorName = name.take(TITLE_LENGTH), saidAt = now,
                        ),
                    )
                    group.lastMessageAt = now
                    groups.save(group)
                    // Something new said in a direct conversation brings it back to whoever had hidden it.
                    if (group.direct) {
                        members.findByGroupChatIdOrderByIdAsc(groupId).filter { it.hidden }.forEach {
                            it.hidden = false
                            members.save(it)
                        }
                    }
                    // Who wrote it has read it.
                    userId?.let { members.findByGroupChatIdAndUserId(groupId, it) }?.let {
                        it.seen = thread.size + 1
                        members.save(it)
                    }
                    GroupSaid(thread.size, text, userId, agentId, name, now)
                },
            )
        }

    /** The group chat read up to now by [user]. */
    fun markRead(group: GroupChat, user: String) {
        val member = members.findByGroupChatIdAndUserId(requireNotNull(group.id), user) ?: return
        val length = history.findByConversationId(group.conversationId).size
        if (member.seen != length) {
            member.seen = length
            members.save(member)
        }
    }

    companion object {
        /** Matches the column. */
        const val TITLE_LENGTH = 200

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
