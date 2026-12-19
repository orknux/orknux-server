package io.mszymanski.orknux.server.personal

import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.SessionSlackRequester
import io.mszymanski.orknux.server.device.SessionSlackRequesterRepository
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.slack.SlackLinks
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service

/**
 * Orknux Personal: which conversations are a person's own, and whose.
 *
 * Two kinds, and only these: a person's Orknux chat - the session keyed
 * `chat:<conversation id>`, whose owner started it - and a Slack direct
 * message with the bot, from a Slack account linked to them. A session an agent
 * asked from either is the same person's; it is keyed under its asker's key
 * (`LlmSessionRecorder.openUnder`), and walked up by that key.
 *
 * Everything else - a workflow, a task, a Slack channel, a group chat - is the
 * workspace's, as it always was. What a private conversation gets on top is
 * the person's own memories ([PersonalMemories]) and MCP servers
 * ([PersonalMcpServers]), and a Slack direct message is hidden from the
 * workspace ([io.mszymanski.orknux.server.llm.SessionVisibility]).
 */
@Service
class PrivateConversations(
    private val chats: ChatSessionRepository,
    private val sessions: LlmSessionRepository,
    private val requesters: SessionSlackRequesterRepository,
    private val links: SlackLinks,
) {

    /**
     * The person whose own conversation [session] is, or null where it is the
     * workspace's - including a Slack direct message nobody has linked, which
     * is private (see [directMessageOf]) but has nobody here to be private to.
     */
    fun personOf(session: Long?): String? {
        val held = session?.let { sessions.findByIdOrNull(it) } ?: return null
        familyOf(held).forEach { one ->
            chats.findFirstByLlmSessionId(requireNotNull(one.id))?.let { return it.userId }
            requesters.findByIdOrNull(requireNotNull(one.id))?.takeIf { it.direct }?.let { return links.userFor(it.slackTeamId, it.slackUserId) }
        }
        return null
    }

    /**
     * The Slack direct message [session] belongs to - itself, or the
     * conversation it was asked from - or null where it is none. By key, as
     * the privacy query reads it, so the two cannot disagree.
     */
    fun directMessageOf(session: LlmSession): SessionSlackRequester? =
        familyOf(session).firstNotNullOfOrNull { one -> requesters.findByIdOrNull(requireNotNull(one.id))?.takeIf { it.direct } }

    /** Whether [person] is who a direct message's sender is linked to - the test the privacy query makes, word for word. */
    fun linkedTo(requester: SessionSlackRequester, person: String): Boolean = links.isLinked(person, requester.slackTeamId, requester.slackUserId)

    /**
     * [session] and every session whose key its own begins with, at a `:` -
     * the conversations it was asked from - nearest first. A key is at most a
     * few levels deep, so each is one lookup.
     */
    private fun familyOf(session: LlmSession): List<LlmSession> {
        val key = session.sessionKey
        val prefixes = key.indices.filter { key[it] == ':' }.map { key.substring(0, it) }.reversed()
        return listOf(session) + prefixes.mapNotNull { sessions.findByWorkspaceIdAndSessionKey(session.workspaceId, it) }
    }
}
