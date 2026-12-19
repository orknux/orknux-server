package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.groupchat.GroupChatMemberRepository
import io.mszymanski.orknux.server.groupchat.GroupChatRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.data.repository.findByIdOrNull
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component

/**
 * Who is reading sessions, as the one rule in [SessionVisibility] needs it.
 *
 * Three facts and nothing else, because they are also what the list queries
 * are handed - the SQL half of the rule reads exactly these, so the two halves
 * cannot be told different things.
 *
 * @property everyone an installation administrator, who reads every session.
 * @property person the name of whoever is signed in, or the empty string where
 *   nobody is - an agent working on its own. Empty matches no chat, because no
 *   chat is started by nobody.
 * @property chat the private family the reading agent is working in -
 *   `chat:<conversation id>`, or a group chat agent's `group:<id>:agent-<id>`
 *   - or the empty string. An agent may read the conversation it is answering
 *   in and the sessions it asked from there, whether or not a person is signed
 *   in on its thread, and nothing else private.
 */
data class SessionReader(val everyone: Boolean, val person: String, val chat: String)

/**
 * Who may see a session, decided here and nowhere else.
 *
 * A chat is private to the person who started it ([io.mszymanski.orknux.server.chat.ChatOwnership]),
 * and every chat with an agent writes a session keyed `chat:<conversation id>`.
 * That session is the chat's transcript in another form, so it is private in
 * the same way: readable by the chat's owner and by an installation
 * administrator, and to everybody else who can see the workspace it is not
 * there at all - not listed, not counted, and asked for by id it answers
 * exactly as an id nothing was saved under.
 *
 * The sessions an agent asks from a chat are keyed under it
 * (`chat:<id>:ask-…`, [LlmSessionRecorder.openUnder]) and go with it: they are
 * the chat's work, written from what the person said, so they are the chat
 * owner's too.
 *
 * A group chat agent's session (`group:<group chat id>:agent-<agent id>`,
 * written by `GroupChatAgents`) holds what every member said in that group
 * chat, so it is the group chat's in the same way: readable by its members and
 * by an administrator, with the sessions that agent asked going with it. The
 * shape decides here too, and a group chat that has been deleted leaves its
 * agents' sessions to administrators only - though deleting one deletes them.
 *
 * A Slack direct message with the bot is the person's in the same way
 * (Orknux Personal): readable by an administrator and by the Orknux user the
 * sender's Slack account is linked to, and by nobody else - nobody at all but
 * administrators where the sender has not linked one. What marks one is its
 * `session_slack_requester` row, `direct`, on it or on the conversation it was
 * asked from - matched by key, as a chat's family is.
 *
 * Every other session - a workflow's, a task's, a Slack channel's thread - is the
 * workspace's, as it always was, including one a person carried on in a chat
 * with "Continue in chat": that session was keyed by its own work and stays
 * shared.
 *
 * What makes a session a chat's is the shape of its key, `chat:` and a UUID,
 * which only [io.mszymanski.orknux.server.chat.ChatService] composes - and not
 * whether the chat still exists. A chat deleted while its session is kept
 * leaves a session nobody owns, and that is read by administrators only rather
 * than becoming everybody's. [READABLE_SQL] is the same rule for the list
 * queries, so a page, its count and its total are filtered by the database
 * rather than after paging; `SessionPrivacyTest` holds the two halves to one
 * answer.
 */
@Component
class SessionVisibility(
    private val access: WorkspaceAccess,
    private val sessions: LlmSessionRepository,
    private val chats: ChatSessionRepository,
    private val groups: GroupChatRepository,
    private val groupMembers: GroupChatMemberRepository,
    /** Whose own conversation a session is: here, which Slack direct message it belongs to. */
    private val privates: io.mszymanski.orknux.server.personal.PrivateConversations,
) {

    /**
     * The caller, read off the thread.
     *
     * @param within the session the caller is itself working in, where it is an
     *   agent in one - `OrknuxScope.session`. Never something a request names:
     *   a person's door passes nothing.
     */
    fun reader(within: Long? = null): SessionReader = SessionReader(
        everyone = access.isAdmin(),
        person = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name.orEmpty() else "",
        chat = within?.let { sessions.findByIdOrNull(it) }?.let { held ->
            chatOf(held.sessionKey) ?: groupFamilyOf(held.sessionKey)
                // An agent answering a Slack direct message reads that conversation and what it asked from there.
                ?: privates.directMessageOf(held)?.let { dm -> sessions.findByIdOrNull(dm.llmSessionId)?.sessionKey }
        }.orEmpty(),
    )

    /**
     * The privacy half alone: whether [reader] may read this session, given
     * that they can see its workspace. For a door that has settled the
     * workspace already - the orknux_* tools, whose scope is the workspace.
     */
    fun mayRead(session: LlmSession, reader: SessionReader = reader()): Boolean {
        if (reader.everyone) return true
        val key = session.sessionKey
        val chat = chatOf(key)
        if (chat == null && !groupShaped(key)) {
            val direct = privates.directMessageOf(session) ?: return true
            if (reader.chat.isNotEmpty() && (key == reader.chat || key.startsWith(reader.chat + ":"))) return true
            return reader.person.isNotEmpty() && privates.linkedTo(direct, reader.person)
        }
        // Spelled as READABLE_SQL spells it: the family itself, or a key under it.
        if (reader.chat.isNotEmpty() && (key == reader.chat || key.startsWith(reader.chat + ":"))) return true
        if (reader.person.isEmpty()) return false
        if (chat == null) {
            val groupId = GROUP_ID.find(key)?.groupValues?.get(1)?.toLongOrNull() ?: return false
            val group = groups.findByIdOrNull(groupId)?.takeIf { it.workspaceId == session.workspaceId } ?: return false
            return groupMembers.findByGroupChatIdAndUserId(requireNotNull(group.id), reader.person) != null
        }
        val owner = chats.findByConversationId(chat.removePrefix(CHAT_KEY_START))
            ?.takeIf { it.workspaceId == session.workspaceId }
            ?: return false
        return owner.userId == reader.person
    }

    /** The session behind an id, or null where it is not there, its workspace is not the caller's, or it is somebody else's chat. */
    fun readable(id: Long): LlmSession? =
        sessions.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) && mayRead(it) }

    /**
     * The same, for a door that refuses: [LlmSessionNotFoundException] for a
     * session that is not there and for somebody else's chat alike. A workspace
     * the caller cannot see is refused as it always was.
     */
    fun requireReadable(id: Long): LlmSession {
        val session = sessions.findByIdOrNull(id) ?: throw LlmSessionNotFoundException(id)
        access.requireVisible(session.workspaceId)
        if (!mayRead(session)) throw LlmSessionNotFoundException(id)
        return session
    }

    companion object {
        private const val CHAT_KEY_START = "chat:"

        /**
         * `chat:` and a UUID, as a SQL `LIKE` - the spelling [chatOf] checks.
         * The underscores are any one character; the hyphens are the UUID's.
         */
        const val CHAT_KEY_LIKE = "chat:________-____-____-____-____________%"

        /**
         * A group chat agent's session, or one asked from it, as a SQL `LIKE`:
         * `group:<group chat id>:agent-<agent id>`. Looser than the key
         * `GroupChatAgents` writes, because `LIKE` cannot say "digits"; a key
         * that only looks like one is hidden from everybody but administrators,
         * which is the safe way to be wrong. [groupShaped] is the same test.
         */
        const val GROUP_KEY_LIKE = "group:%:agent-%"

        /** The group chat a group-shaped key names, as [READABLE_SQL] compares it: digits, with no leading nought. */
        private val GROUP_ID = Regex("^group:([1-9][0-9]*):agent-")

        /** A family a group agent works in: exactly the key `GroupChatAgents` writes. */
        private val GROUP_FAMILY = Regex("^(group:[1-9][0-9]*:agent-[0-9]+)(:.*)?$")

        /** Whether [key] matches [GROUP_KEY_LIKE], character for character. */
        fun groupShaped(key: String): Boolean = key.startsWith("group:") && key.indexOf(":agent-", 6) >= 0

        /** The group chat agent's session [key] is, or was asked from - `group:<id>:agent-<id>` - or null. */
        fun groupFamilyOf(key: String): String? = GROUP_FAMILY.matchEntire(key)?.groupValues?.get(1)

        /** How long `chat:<uuid>` is. */
        private const val CHAT_KEY_LENGTH = 41

        /**
         * The chat family a session key belongs to - `chat:<conversation id>` -
         * or null for a session that is not a chat's. Spelled to match
         * [CHAT_KEY_LIKE] character for character.
         */
        fun chatOf(key: String): String? {
            if (key.length < CHAT_KEY_LENGTH || !key.startsWith(CHAT_KEY_START)) return null
            if (listOf(13, 18, 23, 28).any { key[it] != '-' }) return null
            return key.substring(0, CHAT_KEY_LENGTH)
        }

        /**
         * The Slack direct message a session aliased `s` belongs to - itself,
         * or the conversation it was asked from, by key - as a subquery
         * binding `r`, the requester row. The key's own `_` and `%` are
         * escaped, so `slack_:1792.33` matches itself and what is keyed under
         * it and not `slackX:1792.33`.
         */
        private const val DIRECT_FAMILY = """
            select r.llmSessionId from io.mszymanski.orknux.server.device.SessionSlackRequester r,
              io.mszymanski.orknux.server.llm.LlmSession p
            where r.direct = true
              and p.id = r.llmSessionId
              and p.workspaceId = s.workspaceId
              and (
                s.sessionKey = p.sessionKey
                or s.sessionKey like concat(replace(replace(replace(p.sessionKey, '\', '\\'), '%', '\%'), '_', '\_'), ':%') escape '\'
              )
        """

        /**
         * [mayRead] in JPQL, over a session aliased `s`, reading the
         * [SessionReader]'s three fields as `:everyone`, `:person` and `:chat`.
         */
        const val READABLE_SQL = """
            (
              :everyone = true
              or (
                s.sessionKey not like '$CHAT_KEY_LIKE' and s.sessionKey not like '$GROUP_KEY_LIKE'
                and not exists ($DIRECT_FAMILY)
              )
              or exists (
                $DIRECT_FAMILY
                  and exists (
                    select l.id from io.mszymanski.orknux.server.slack.SlackLink l
                    where l.userId = :person
                      and l.slackUserId = r.slackUserId
                      and (l.slackTeamId = '' or r.slackTeamId is null or l.slackTeamId = r.slackTeamId)
                  )
              )
              or (:chat <> '' and (s.sessionKey = :chat or s.sessionKey like concat(:chat, ':%')))
              or exists (
                select c.id from io.mszymanski.orknux.server.chat.ChatSession c
                where c.workspaceId = s.workspaceId
                  and c.userId = :person
                  and (
                    s.sessionKey = concat('chat:', c.conversationId)
                    or s.sessionKey like concat('chat:', c.conversationId, ':%')
                  )
              )
              or exists (
                select g.id from io.mszymanski.orknux.server.groupchat.GroupChat g,
                  io.mszymanski.orknux.server.groupchat.GroupChatMember m
                where g.workspaceId = s.workspaceId
                  and m.groupChatId = g.id
                  and m.userId = :person
                  and s.sessionKey like concat('group:', cast(g.id as String), ':agent-%')
              )
            )
        """
    }
}
