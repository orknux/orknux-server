package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.view
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.format.DateTimeFormatter

/**
 * Group chats, from the Chat page.
 *
 * Every read and every change asks [GroupChats.requireMember] first - the
 * workspace must be visible and the caller must be in the group chat - and
 * every change to who is in one, or to what it is called, is an audit line in
 * the CHAT category, worded as the screen would say it. What people say in it
 * is not: a message is the conversation, and the thread is its record.
 */
@Controller
class GroupChatAPI(
    private val chats: GroupChats,
    private val answering: GroupChatAgents,
    private val hub: GroupChatHub,
    private val access: WorkspaceAccess,
    private val agents: AgentRepository,
    private val audit: WorkspaceAuditRecorder,
    /** Whether this door is switched off in Admin -> Settings -> Modules. */
    private val pages: io.mszymanski.orknux.server.modules.ModuleSwitches,
    /** The composer's sentence completion, asked as a chat's is; see [groupChatCompletion]. */
    private val sentences: io.mszymanski.orknux.server.chat.ChatSentences,
) {

    @QueryMapping
    fun groupChats(@Argument workspaceId: Long): List<GroupChatView> {
        access.requireVisible(workspaceId)
        val me = chats.currentUser()
        val held = chats.groupsOf(workspaceId, me)
        val unread = chats.unread(held, me)
        return held.map { describe(it, unread[it.id] ?: 0) }
    }

    /**
     * The caller's direct conversations - each with one other person - in a
     * workspace, less those they have hidden. The Chat page lists them among
     * the person's Chats, not among Channels, which `groupChats` alone is.
     */
    @QueryMapping
    fun directChats(@Argument workspaceId: Long): List<GroupChatView> {
        access.requireVisible(workspaceId)
        val me = chats.currentUser()
        val held = chats.directOf(workspaceId, me)
        val unread = chats.unread(held, me)
        return held.map { describe(it, unread[it.id] ?: 0) }
    }

    /**
     * Starts a direct conversation between the caller and [username], or
     * reopens the one already there - shown again if the caller had hidden it.
     * It is the channel machinery with two people in it, so it is behind the
     * Channels switch: with that off there are no person-to-person chats either.
     */
    @MutationMapping
    fun startDirectChat(@Argument workspaceId: Long, @Argument username: String): GroupChatView {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val workspace = access.requireVisible(workspaceId)
        val other = chats.requirePerson(workspace, username)
        if (other.username.equals(chats.currentUser(), ignoreCase = true)) throw DirectChatWithYourselfException()
        val (group, started) = chats.startDirect(workspaceId, other)
        if (started) {
            audit.record(workspaceId, WorkspaceAuditCategory.CHAT, "Direct conversation between ${chats.currentUser()} and ${other.username} started")
        }
        return describe(group)
    }

    @QueryMapping
    fun groupChat(@Argument id: Long): GroupChatView? {
        val group = chats.group(id)?.takeIf { chats.isMember(it) } ?: return null
        return describe(group)
    }

    /** The thread, each message with the reactions on it and, on one that opened a thread, how many replies it holds. */
    @QueryMapping
    fun groupChatMessages(@Argument id: Long): List<GroupChatMessageView> {
        return chats.views(chats.requireMember(id))
    }

    /** Messages in a group chat whose text or author name matches [query] (case-insensitive), newest first. */
    @QueryMapping
    fun searchGroupChatMessages(@Argument id: Long, @Argument query: String, @Argument limit: Int?): List<GroupChatMessageView> {
        val group = chats.requireMember(id)
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        val cap = (limit ?: 50).coerceIn(1, 200)
        val reacted = chats.reactions(group).groupBy { it.messageIndex }
        val thread = chats.thread(group)
        val replies = thread.filterNot { it.deleted }.mapNotNull { it.parentIndex }.groupingBy { it }.eachCount()
        return thread
            .filter { !it.deleted && (it.content.lowercase().contains(needle) || it.authorName.lowercase().contains(needle)) }
            .takeLast(cap)
            .reversed()
            .map {
                GroupChatMessageView.of(it, reacted[it.index].orEmpty().map(GroupChatReactionView::of), replies[it.index] ?: 0)
            }
    }

    /**
     * Puts an emoji on a message, or takes the caller's own back with
     * [on] false; the message's reactions as they now are. A member's, as
     * reading is: anybody else is answered as though there were no such group
     * chat. Every page following it is told with a `reaction` frame. Not
     * audited, as a message is not - it is the conversation.
     */
    @MutationMapping
    fun reactToGroupChatMessage(
        @Argument groupChatId: Long,
        @Argument messageIndex: Int,
        @Argument emoji: String,
        @Argument on: Boolean,
    ): List<GroupChatReactionView> {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(groupChatId)
        val me = chats.membersOf(groupChatId).first { it.userId == chats.currentUser() }
        chats.react(group, me, messageIndex, emoji, on)?.let { hub.post(groupChatId, "reaction", GroupChatReactionFrame.of(it, on)) }
        return chats.reactionsOn(groupChatId, messageIndex).map(GroupChatReactionView::of)
    }

    /**
     * How the sentence the caller is typing in a group chat might go on, from
     * the workspace's completion model - the one-to-one composer's suggestion,
     * asked with the channel's latest lines. A query: nothing is written. A
     * member's only, as reading the thread is; null where there is nothing to
     * suggest or Channels is switched off.
     */
    @QueryMapping
    fun groupChatCompletion(@Argument id: Long, @Argument text: String): String? {
        val group = chats.requireMember(id)
        if (!pages.allows(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)) return null
        val me = chats.currentUser()
        return sentences.inGroupChat(
            workspaceId = group.workspaceId,
            key = "$id:$me",
            title = if (group.direct) null else group.title,
            recent = chats.thread(group).map { it.authorName to it.content },
            writer = chats.nameOf(me),
            typed = text,
        )
    }

    /**
     * What happened in a group chat - who was added, who left, what it is
     * called now - in order, each placed among the messages by `index`.
     */
    @QueryMapping
    fun groupChatNotices(@Argument id: Long): List<GroupChatNoticeView> {
        val group = chats.requireMember(id)
        return chats.notices(group).map(GroupChatNoticeView::of)
    }

    /**
     * Where each member of a group chat - people and agents - has read up to:
     * the read receipts under its messages. One entry per member who has read
     * anything, at the newest message they have.
     */
    @QueryMapping
    fun groupChatReads(@Argument id: Long): List<GroupChatReadView> {
        val group = chats.requireMember(id)
        return chats.reads(group)
    }

    /** Who has read the threads of a channel, and how far; empty where the channel does not show it. */
    @QueryMapping
    fun groupChatThreadSeen(@Argument id: Long): List<GroupChatThreadSeenView> = chats.threadReceipts(chats.requireMember(id))

    /** How far the caller has read each thread of a channel: what says which replies are new to them. */
    @QueryMapping
    fun groupChatThreadReads(@Argument id: Long): GroupChatThreadReadsView {
        val group = chats.requireMember(id)
        return chats.threadReads(group, chats.currentUser())
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun groupChatCandidates(@Argument workspaceId: Long): GroupChatCandidatesView {
        val workspace = access.requireVisible(workspaceId)
        val people = chats.peopleOf(workspace).map { GroupChatPersonView(it.username, it.displayName.ifBlank { it.username }) }
        val theAgents = agents.findByWorkspaceId(workspaceId, Sort.by("name")).map {
            GroupChatAgentCandidateView(requireNotNull(it.id), it.name, it.enabled && it.modelId != null)
        }
        return GroupChatCandidatesView(people, theAgents)
    }

    @MutationMapping
    @Transactional
    fun createGroupChat(@Argument input: CreateGroupChatInput): GroupChatView {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val workspace = access.requireVisible(input.workspaceId)
        // Everything refused before anything is written, so a bad name leaves no half-made group chat behind.
        val people = input.people.orEmpty().filter { !it.equals(chats.currentUser(), ignoreCase = true) }
            .map { chats.requirePerson(workspace, it) }
        val theAgents = input.agents.orEmpty().map { chats.usableAgent(input.workspaceId, it.agentId) to it.replies }
        val group = chats.create(input.workspaceId, input.title)
        audit.record(input.workspaceId, WorkspaceAuditCategory.CHAT, "Group chat ${group.title} started")
        chats.notice(group, GroupChatNoticeKind.STARTED)
        people.forEach { person ->
            chats.addPerson(group, person.username)
            audit.record(input.workspaceId, WorkspaceAuditCategory.CHAT, "${person.username} added to group chat ${group.title}")
        }
        theAgents.forEach { (agent, replies) ->
            chats.addAgent(group, requireNotNull(agent.id), replies)
            audit.record(input.workspaceId, WorkspaceAuditCategory.CHAT, agentAdded(agent.name, group.title, replies))
        }
        // Everybody it was started with, as one line: one act, one notice.
        if (people.isNotEmpty() || theAgents.isNotEmpty()) {
            chats.notice(
                group,
                GroupChatNoticeKind.ADDED,
                people = people.map { chats.nameOf(it.username) },
                agents = theAgents.map { it.first.name },
            )
        }
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun renameGroupChat(@Argument id: Long, @Argument title: String): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatNotRenamableException()
        val before = group.title
        val renamed = chats.rename(group, title)
        if (before != renamed.title) {
            audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "Group chat $before renamed to ${renamed.title}")
            told(chats.notice(renamed, GroupChatNoticeKind.RENAMED, detail = renamed.title))
        }
        hub.post(id, "members", mapOf<String, Any>())
        return describe(renamed)
    }

    /**
     * Whether @all and @online also ask the agents of a channel to answer: off by default, because the two are
     * for notifying people. Any member may change it, as any member may add somebody; it is said in the channel
     * and audited, as the other changes to it are.
     */
    @MutationMapping
    @Transactional
    fun setGroupChatGroupMentionsAskAgents(@Argument id: Long, @Argument on: Boolean): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatPeopleFixedException()
        if (group.groupMentionsAskAgents != on) {
            chats.setGroupMentionsAskAgents(group, on)
            audit.record(
                group.workspaceId, WorkspaceAuditCategory.CHAT,
                "@all and @online in group chat ${group.title} now ${if (on) "also ask the agents to answer" else "only notify people"}",
            )
            hub.post(id, "members", mapOf<String, Any>())
        }
        return describe(group)
    }

    /** Whether a reply to an agent's message asks it to answer, or only an @mention does. On by default; any member may change it. */
    @MutationMapping
    @Transactional
    fun setGroupChatRepliesWakeAgents(@Argument id: Long, @Argument on: Boolean): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatPeopleFixedException()
        if (group.repliesWakeAgents != on) {
            chats.setRepliesWakeAgents(group, on)
            audit.record(
                group.workspaceId, WorkspaceAuditCategory.CHAT,
                "A reply to an agent in group chat ${group.title} now ${if (on) "asks it to answer" else "wakes nobody without an @mention"}",
            )
            hub.post(id, "members", mapOf<String, Any>())
        }
        return describe(group)
    }

    /** Whether the threads of a channel show who has seen their replies. Off by default; any member may change it. */
    @MutationMapping
    @Transactional
    fun setGroupChatThreadReceipts(@Argument id: Long, @Argument on: Boolean): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatPeopleFixedException()
        if (group.threadReceipts != on) {
            chats.setThreadReceipts(group, on)
            audit.record(
                group.workspaceId, WorkspaceAuditCategory.CHAT,
                "Threads in group chat ${group.title} ${if (on) "now show" else "no longer show"} who has seen their replies",
            )
            hub.post(id, "members", mapOf<String, Any>())
        }
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun deleteGroupChat(@Argument id: Long): Boolean {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatNotDeletableException()
        if (!mayDelete(group)) throw GroupChatNotDeletableException()
        answering.forget(group)
        chats.delete(group)
        audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "Group chat ${group.title} deleted")
        hub.post(id, "deleted", mapOf<String, Any>())
        return true
    }

    @MutationMapping
    @Transactional
    fun addGroupChatPerson(@Argument id: Long, @Argument username: String): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatPeopleFixedException()
        val person = chats.requirePerson(chats.workspaceOf(group), username)
        val already = chats.membersOf(id).any { it.userId == person.username }
        chats.addPerson(group, person.username)
        if (!already) {
            audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "${person.username} added to group chat ${group.title}")
            told(chats.notice(group, GroupChatNoticeKind.ADDED, people = listOf(chats.nameOf(person.username))))
        }
        hub.post(id, "members", mapOf<String, Any>())
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun addGroupChatAgent(@Argument id: Long, @Argument agentId: Long, @Argument replies: GroupChatReplies): GroupChatView {
        val group = chats.requireMember(id)
        val agent = chats.usableAgent(group.workspaceId, agentId)
        val held = chats.membersOf(id).firstOrNull { it.agentId == agentId }
        val before = held?.replies
        chats.addAgent(group, agentId, replies)
        audit.record(
            group.workspaceId,
            WorkspaceAuditCategory.CHAT,
            if (held == null) agentAdded(agent.name, group.title, replies) else "Agent ${agent.name} in group chat ${group.title} now ${said(replies)}",
        )
        when {
            held == null -> told(chats.notice(group, GroupChatNoticeKind.ADDED, agents = listOf(agent.name)))
            before != replies -> told(chats.notice(group, GroupChatNoticeKind.REPLIES, agents = listOf(agent.name), detail = replies.name))
        }
        hub.post(id, "members", mapOf<String, Any>())
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun removeGroupChatMember(@Argument id: Long, @Argument memberId: Long): GroupChatView {
        val group = chats.requireMember(id)
        val member = chats.member(group, memberId)
        chats.remove(group, member)
        member.agentId?.let { answering.stop(id, it) }
        audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "${nameOf(member)} removed from group chat ${group.title}")
        val person = member.userId
        val agentName = member.agentId?.let { agents.findByIdOrNull(it)?.name } ?: "an agent"
        told(
            if (person != null) {
                chats.notice(group, GroupChatNoticeKind.REMOVED, people = listOf(chats.nameOf(person)))
            } else {
                chats.notice(group, GroupChatNoticeKind.REMOVED, agents = listOf(agentName))
            },
        )
        hub.post(id, "members", mapOf<String, Any>())
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun leaveGroupChat(@Argument id: Long): Boolean {
        val group = chats.requireMember(id)
        /*
         * Leaving a direct conversation is hiding it: taking one of its two
         * people out would leave a conversation of one. Not audited - it is
         * the caller's own list, as reading a conversation is - and it comes
         * back when somebody writes in it again.
         */
        if (group.direct) {
            chats.hide(group, chats.currentUser())
            return true
        }
        val me = chats.membersOf(id).first { it.userId == chats.currentUser() }
        chats.remove(group, me)
        audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "${chats.currentUser()} left group chat ${group.title}")
        told(chats.notice(group, GroupChatNoticeKind.LEFT))
        hub.post(id, "members", mapOf<String, Any>())
        return true
    }

    /**
     * Says something, and hands it to the agents. Not inside a transaction of
     * its own: the line is written in one, and the agents start once it has
     * committed, on a thread of theirs - so this answers as soon as the words
     * are in, and everybody following hears them at once.
     */
    @MutationMapping
    fun sendGroupChatMessage(
        @Argument id: Long,
        @Argument text: String,
        @Argument replyTo: Int?,
        /** Files uploaded to this channel with `POST /api/group-chats/{id}/attachments`; they go with the message. */
        @Argument attachmentIds: List<Long>?,
        /** A message of the channel this is a reply in the thread of; a channel's only. Not [replyTo], which quotes. */
        @Argument parentIndex: Int?,
    ): GroupChatMessageView {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(id)
        val said = chats.sayAsPerson(id, chats.currentUser(), text, replyTo = replyTo, attachmentIds = attachmentIds.orEmpty(), inThread = parentIndex)
        val view = GroupChatMessageView.of(said)
        /*
         * Told before the message is drawn anywhere: a page clears the notifications of what it shows, once, the
         * moment it shows it - and one written after that stayed unread for good. Issue #128.
         */
        try {
            // The author of what was quoted is told as a mention tells; an agent among them is woken by heard().
            chats.notifyQuoted(group, said)
            // @all and @online: each person reached is told as a direct mention tells them; agents only where the channel says.
            chats.notifyGroupMention(group, said)
            chats.notifyMentioned(group, said)
            // A reply in a thread: those who wrote in it are told the conversation went on.
            chats.notifyThread(group, said)
        } finally {
            hub.post(id, "message", view)
        }
        answering.heard(id, said)
        return view
    }

    /** Edits a message the caller wrote in a channel or direct chat and broadcasts `message_edited`. Issue #126. */
    @MutationMapping
    fun editGroupChatMessage(
        @Argument id: Long,
        @Argument index: Int,
        @Argument text: String,
    ): GroupChatMessageView {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(id)
        val updated = chats.editMessage(group, index, text, chats.currentUser())
        val reactions = chats.reactionsOn(id, index).map(GroupChatReactionView::of)
        val replyCount = chats.thread(group).count { !it.deleted && it.parentIndex == index }
        val view = GroupChatMessageView.of(updated, reactions, replyCount)
        hub.post(id, "message_edited", view)
        return view
    }

    /** Deletes a message in a channel or direct chat (author or channel workspace admin) and broadcasts `message_deleted`. Issue #126. */
    @MutationMapping
    fun deleteGroupChatMessage(
        @Argument id: Long,
        @Argument index: Int,
    ): GroupChatMessageView {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(id)
        val isAdmin = !group.direct && access.canAdminister(chats.workspaceOf(group))
        val deleted = chats.deleteMessage(group, index, chats.currentUser(), isAdmin)
        val replyCount = chats.thread(group).count { !it.deleted && it.parentIndex == index }
        val view = GroupChatMessageView.of(deleted, emptyList(), replyCount)
        hub.post(id, "message_deleted", view)
        return view
    }

    @MutationMapping
    @Transactional
    fun linkGroupChatToTracker(@Argument id: Long, @Argument linked: Boolean): GroupChatView {
        val group = chats.requireMember(id)
        if (group.direct) throw DirectChatPeopleFixedException()
        chats.linkToTracker(group, linked)
        audit.record(group.workspaceId, WorkspaceAuditCategory.CHAT, "Group chat ${group.title} ${if (linked) "linked to" else "unlinked from"} the tracker")
        return describe(group)
    }

    @MutationMapping
    @Transactional
    fun markGroupChatRead(@Argument id: Long): GroupChatView {
        val group = chats.requireMember(id)
        chats.markRead(group, chats.currentUser())
        return describe(group, unread = 0)
    }

    /** Not transactional here: the row is written under the channel's lock, in a transaction of its own. */
    @MutationMapping
    fun markGroupChatThreadRead(@Argument id: Long, @Argument parentIndex: Int, @Argument through: Int): Boolean {
        val group = chats.requireMember(id)
        chats.readThread(group, chats.currentUser(), parentIndex, through)
        return true
    }

    @MutationMapping
    fun stopGroupChatAgent(@Argument id: Long, @Argument agentId: Long): Boolean {
        chats.requireMember(id)
        return answering.stop(id, agentId)
    }

    /** A notice, told to every page following the group chat once the change it reports has committed. */
    private fun told(notice: GroupChatNotice) {
        hub.post(notice.groupChatId, "notice", GroupChatNoticeView.of(notice))
    }

    private fun mayDelete(group: GroupChat): Boolean =
        !group.direct && (group.createdBy == chats.currentUser() || access.canAdminister(chats.workspaceOf(group)))

    private fun nameOf(member: GroupChatMember): String =
        member.userId ?: member.agentId?.let { agents.findByIdOrNull(it)?.name?.let { name -> "Agent $name" } } ?: "An agent"

    private fun describe(group: GroupChat, unread: Int? = null): GroupChatView {
        val id = requireNotNull(group.id)
        val held = chats.membersOf(id)
        val me = chats.currentUser()
        return GroupChatView(
            id = id,
            workspaceId = group.workspaceId,
            // A direct conversation is called, for each of its two, by the other's name.
            title = if (group.direct) chats.otherOf(group, me)?.let(chats::nameOf) ?: group.title else group.title,
            createdBy = group.createdBy,
            createdAt = group.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            lastMessageAt = group.lastMessageAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            unreadCount = unread ?: chats.unread(listOf(group), chats.currentUser())[id] ?: 0,
            members = held.mapNotNull { member ->
                val person = member.userId
                when {
                    person != null -> GroupChatMemberView(
                        requireNotNull(member.id), GroupChatMemberKind.PERSON, person, null, chats.nameOf(person), null, person,
                    )
                    else -> agents.findByIdOrNull(requireNotNull(member.agentId))?.let { agent ->
                        GroupChatMemberView(requireNotNull(member.id), GroupChatMemberKind.AGENT, null, agent.id, agent.name, member.replies, agent.name)
                    }
                }
            },
            mayDelete = mayDelete(group),
            mayModerate = !group.direct && access.canAdminister(chats.workspaceOf(group)),
            direct = group.direct,
            groupMentionsAskAgents = group.groupMentionsAskAgents,
            repliesWakeAgents = group.repliesWakeAgents,
            threadReceipts = group.threadReceipts,
            groupMentions = if (group.direct) emptyList() else GroupMention.entries.map { mention ->
                val reach = chats.reachOf(group, mention, me, null)
                GroupChatGroupMentionView(mention, reach.count { it.username != null }, reach.count { it.agentId != null })
            },
            trackerLinked = group.trackerLinked,
        )
    }

    private companion object {
        fun said(replies: GroupChatReplies) = when (replies) {
            GroupChatReplies.MENTIONED -> "replying when mentioned"
            GroupChatReplies.JUDGES -> "replying when it judges it should"
        }

        fun agentAdded(name: String, title: String, replies: GroupChatReplies) = "Agent $name added to group chat $title, ${said(replies)}"
    }
}

enum class GroupChatMemberKind { PERSON, AGENT }

data class GroupChatView(
    val id: Long,
    val workspaceId: Long,
    val title: String,
    val createdBy: String,
    val createdAt: String,
    val lastMessageAt: String?,
    val unreadCount: Int,
    val members: List<GroupChatMemberView>,
    val mayDelete: Boolean,
    /** Whether the caller may delete other members' messages in this channel. */
    val mayModerate: Boolean = false,
    /** A direct conversation between two people, listed among Chats, rather than a channel. */
    val direct: Boolean = false,
    /** Whether @all and @online also ask the agents of the channel to answer. */
    val groupMentionsAskAgents: Boolean = false,
    /** Whether a reply to an agent's message asks it to answer, as an @mention does. */
    val repliesWakeAgents: Boolean = true,
    /** Whether its threads show who has seen their replies. */
    val threadReceipts: Boolean = false,
    /** What @all and @online reach for the caller now; empty for a direct conversation, which has no group. */
    val groupMentions: List<GroupChatGroupMentionView> = emptyList(),
    /** Whether the tracker posts its lines here. */
    val trackerLinked: Boolean = false,
)

data class GroupChatMemberView(
    val id: Long,
    val kind: GroupChatMemberKind,
    val username: String?,
    val agentId: Long?,
    val name: String,
    val replies: GroupChatReplies?,
    val mention: String,
)

/** What says which replies in a channel's threads are new to one person: those from [from] on, past what they read of each thread. */
data class GroupChatThreadReadsView(val from: Int, val threads: List<GroupChatThreadReadView>)

data class GroupChatThreadReadView(val parentIndex: Int, val index: Int)

/** How far one member has read one thread, and when; also what the `thread_seen` frame carries to a channel that shows it. */
data class GroupChatThreadSeenView(
    val parentIndex: Int,
    val memberId: String,
    val kind: GroupChatMemberKind,
    val username: String?,
    val agentId: String?,
    val name: String,
    val index: Int,
    val at: String?,
)

/** What the `thread_read` frame carries, to [username]'s own pages. */
data class GroupChatThreadReadFrame(val username: String, val parentIndex: Int, val index: Int)

/**
 * How far one member has read, and when they got there; also what the `read`
 * frame carries. [index] is the newest message's place in the thread.
 */
data class GroupChatReadView(
    val memberId: String,
    val kind: GroupChatMemberKind,
    val username: String?,
    val agentId: String?,
    val name: String,
    val index: Int,
    val at: String?,
)

/** One message as the page draws it; also what the `message` frame carries. */
data class GroupChatMessageView(
    val index: Int,
    val content: String,
    val username: String?,
    val agentId: String?,
    val authorName: String,
    val at: String?,
    /** The emoji put on it, in the order they were; empty on a message just said. */
    val reactions: List<GroupChatReactionView> = emptyList(),
    /** The message it answers, where it quotes one: a card drawn above its words. */
    val quote: GroupChatQuoteView? = null,
    /** The pictures and files it came with, as a chat's message shows them. */
    val attachments: List<io.mszymanski.orknux.server.attachment.ChatAttachmentView> = emptyList(),
    /** The group mention it made - ALL or ONLINE - or null; see [reached]. */
    val groupMention: GroupMention? = null,
    /** Who that mention reached when it was said; empty for a message that made none. */
    val reached: List<GroupChatReachedView> = emptyList(),
    /** Where it is a reply in a thread: the place of the message that opened it. Null on a message of the channel itself. */
    val parentIndex: Int? = null,
    /**
     * How many replies the thread this message opened holds. Nought on a message just said, and on a reply:
     * a page counts a `message` frame carrying a [parentIndex] against that parent as it arrives.
     */
    val replyCount: Int = 0,
    /** When this message was last edited, or null if never edited. Issue #126. */
    val editedAt: String? = null,
    /** Whether this message has been deleted (tombstoned with words wiped). Issue #126. */
    val deleted: Boolean = false,
) {
    companion object {
        fun of(said: GroupSaid, reactions: List<GroupChatReactionView> = emptyList(), replyCount: Int = 0) = GroupChatMessageView(
            index = said.index,
            content = said.content,
            username = said.userId,
            agentId = said.agentId?.toString(),
            authorName = said.authorName,
            at = said.at?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            reactions = reactions,
            quote = said.quote?.let(GroupChatQuoteView::of),
            attachments = said.attachments.map { it.view() },
            groupMention = said.groupMention,
            reached = said.reached.map { GroupChatReachedView(if (it.username != null) GroupChatMemberKind.PERSON else GroupChatMemberKind.AGENT, it.username, it.agentId?.toString(), it.name) },
            parentIndex = said.parentIndex,
            replyCount = replyCount,
            editedAt = said.editedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            deleted = said.deleted,
        )
    }
}

/** One member a group mention reached: a person by [username], an agent by [agentId], as they were called then. */
data class GroupChatReachedView(val kind: GroupChatMemberKind, val username: String?, val agentId: String?, val name: String)

/** What @all and @online reach in a channel now, for the composer's hint: [people] and [agents] each reaches, for the caller. */
data class GroupChatGroupMentionView(val mention: GroupMention, val people: Int, val agents: Int)

/**
 * The message a line answers, as its card draws it. [index] is the reference - where the original sits in
 * the thread, which a click scrolls to. [text] is what it said when it was answered, and null where the
 * original is [deleted]: the card then says so and carries no words.
 */
data class GroupChatQuoteView(
    val index: Int,
    val username: String?,
    val agentId: String?,
    val authorName: String,
    val text: String?,
    val at: String?,
    val deleted: Boolean,
) {
    companion object {
        fun of(quote: GroupQuote) = GroupChatQuoteView(
            index = quote.index,
            username = quote.userId,
            agentId = quote.agentId?.toString(),
            authorName = quote.authorName,
            text = quote.text,
            at = quote.at?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            deleted = quote.deleted,
        )
    }
}

/** One emoji one member put on a message, as the page groups them into chips. */
data class GroupChatReactionView(
    val emoji: String,
    val kind: GroupChatMemberKind,
    val username: String?,
    val agentId: String?,
    val name: String,
    val at: String,
) {
    companion object {
        fun of(reaction: GroupChatReaction) = GroupChatReactionView(
            emoji = reaction.emoji,
            kind = if (reaction.userId != null) GroupChatMemberKind.PERSON else GroupChatMemberKind.AGENT,
            username = reaction.userId,
            agentId = reaction.agentId?.toString(),
            name = reaction.authorName,
            at = reaction.reactedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        )
    }
}

/** What the `reaction` frame carries: a reaction put on ([on]) or taken back, and the message's place. */
data class GroupChatReactionFrame(
    val index: Int,
    val on: Boolean,
    val emoji: String,
    val kind: GroupChatMemberKind,
    val username: String?,
    val agentId: String?,
    val name: String,
    val at: String,
) {
    companion object {
        fun of(reaction: GroupChatReaction, on: Boolean): GroupChatReactionFrame = GroupChatReactionView.of(reaction).let {
            GroupChatReactionFrame(reaction.messageIndex, on, it.emoji, it.kind, it.username, it.agentId, it.name, it.at)
        }
    }
}

/**
 * One notice as the page draws it, and what the `notice` frame carries. The
 * page builds its own sentence from [kind] and the names, so it can be said in
 * the reader's language; [text] is the English an agent reads.
 */
data class GroupChatNoticeView(
    val id: String,
    val index: Int,
    val kind: GroupChatNoticeKind,
    val actorUsername: String,
    val actorName: String,
    val people: List<String>,
    val agents: List<String>,
    val detail: String?,
    val at: String,
    val text: String,
) {
    companion object {
        fun of(notice: GroupChatNotice) = GroupChatNoticeView(
            id = requireNotNull(notice.id).toString(),
            index = notice.messageIndex,
            kind = notice.kind,
            actorUsername = notice.actorId,
            actorName = notice.actorName,
            people = notice.peopleNamed,
            agents = notice.agentsNamed,
            detail = notice.detail,
            at = notice.saidAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            text = notice.text,
        )
    }
}

data class GroupChatCandidatesView(val people: List<GroupChatPersonView>, val agents: List<GroupChatAgentCandidateView>)

data class GroupChatPersonView(val username: String, val displayName: String)

data class GroupChatAgentCandidateView(val id: Long, val name: String, val usable: Boolean)

data class CreateGroupChatInput(
    val workspaceId: Long,
    val title: String,
    val people: List<String>? = null,
    val agents: List<GroupChatAgentInput>? = null,
)

data class GroupChatAgentInput(val agentId: Long, val replies: GroupChatReplies)
