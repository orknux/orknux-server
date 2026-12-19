package io.mszymanski.orknux.server.device

import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.slack.SlackLinkMessages
import io.mszymanski.orknux.server.slack.SlackLinks
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.resolvedRoleIds
import io.mszymanski.orknux.server.workspace.WorkspaceExcludedUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime

/** Who wrote the Slack message a conversation's latest turn answers. */
@Entity
@Table(name = "session_slack_requester")
class SessionSlackRequester(
    @Id
    @Column(name = "llm_session_id", nullable = false)
    val llmSessionId: Long = 0,

    @Column(name = "connection_id")
    var connectionId: Long? = null,

    @Column(name = "slack_team_id", length = 40)
    var slackTeamId: String? = null,

    @Column(nullable = false, length = 40)
    var channel: String = "",

    @Column(name = "channel_type", length = 20)
    var channelType: String? = null,

    @Column(name = "slack_user_id", nullable = false, length = 40)
    var slackUserId: String = "",

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),

    /** Whether it was a one-to-one direct message with the bot: what makes the conversation the person's own. */
    @Column(nullable = false)
    var direct: Boolean = false,

    /** The thread the conversation answers in: where a reply to it goes. */
    @Column(name = "thread_ts", length = 40)
    var threadTs: String? = null,
)

interface SessionSlackRequesterRepository : JpaRepository<SessionSlackRequester, Long>

/** Whose Chrome a Slack-started conversation may use, or why none. */
sealed interface SlackRequester {
    /** A direct message from somebody linked, who may see the workspace. */
    data class Person(val userId: String) : SlackRequester

    /** Started in a Slack channel - private or not - where the browser is never used. */
    data object InChannel : SlackRequester

    /** A direct message from a Slack account nobody here has linked. */
    data class NotLinked(val slackUserId: String) : SlackRequester

    /** Linked, but to somebody who cannot see the agent's workspace. */
    data class NotMember(val userId: String) : SlackRequester

    /** Not a Slack-started conversation at all. */
    data object None : SlackRequester
}

/**
 * Who is behind a conversation a Slack message started.
 *
 * Recorded by every step that a Slack message starts - so each turn is answered
 * for whoever sent that message, and a thread with several people follows the
 * latest - and read by the browser tools, which use that person's Chrome only
 * in a one-to-one direct message with the bot. Everybody in a channel sees what
 * an agent reads from a browser, a private channel included; a direct message
 * is the person and the bot.
 */
@Service
class SlackRequesters(
    /** What a person not signed in may do in a workspace. */
    private val access: io.mszymanski.orknux.server.personal.PersonalAccess,
    private val requesters: SessionSlackRequesterRepository,
    private val sessions: LlmSessionRepository,
    private val links: SlackLinks,
    private val users: AppUserRepository,
    private val roles: RoleRepository,
    private val workspaces: WorkspaceRepository,
    private val exclusions: WorkspaceExcludedUserRepository,
) {

    /**
     * The sender of the Slack message in [started], a trigger's payload, as
     * the one [session] now answers. Anything that is not a Slack message -
     * a manual run, a schedule, a Teams message - leaves the conversation as
     * it was.
     */
    @Transactional
    fun heard(session: Long, started: JsonNode?) {
        if (started == null || !started.isObject) return
        fun text(field: String) = started.path(field).takeIf { it.isString }?.stringValue()?.ifBlank { null }
        if (text("source") != null) return
        val connection = text("connection")?.toLongOrNull() ?: return
        val channel = text("channel") ?: return
        val user = text("user") ?: return
        val held = requesters.findByIdOrNull(session) ?: SessionSlackRequester(llmSessionId = session)
        held.connectionId = connection
        held.slackTeamId = text("slackWorkspaceId")
        held.channel = channel.take(40)
        held.channelType = text("channelType")?.take(20)
        held.slackUserId = user.take(40)
        held.threadTs = (text("threadTs") ?: text("ts"))?.take(40)
        held.direct = SlackLinkMessages.isDirect(buildMap {
            put("channel", channel)
            held.channelType?.let { put("channelType", it) }
        })
        held.updatedAt = OffsetDateTime.now()
        requesters.save(held)
    }

    /**
     * Whose Chrome [session] may use, for an agent of [workspaceId]: walked up
     * the conversations that asked it, as a chat's owner is, so a subagent asked
     * from a direct message reaches the same person.
     */
    @Transactional(readOnly = true)
    fun resolve(session: Long, workspaceId: Long): SlackRequester {
        var at: Long? = session
        repeat(ASKED_DEPTH) {
            val here = at ?: return SlackRequester.None
            requesters.findByIdOrNull(here)?.let { return judged(it, workspaceId) }
            at = sessions.findByIdOrNull(here)?.parentSessionId
        }
        return SlackRequester.None
    }

    /** The Slack message [session] answers - where it was, and who sent it - walked up as [resolve] is; null where Slack started nothing. */
    @Transactional(readOnly = true)
    fun rowOf(session: Long): SessionSlackRequester? {
        var at: Long? = session
        repeat(ASKED_DEPTH) {
            val here = at ?: return null
            requesters.findByIdOrNull(here)?.let { return it }
            at = sessions.findByIdOrNull(here)?.parentSessionId
        }
        return null
    }

    private fun judged(row: SessionSlackRequester, workspaceId: Long): SlackRequester {
        val context = buildMap {
            put("channel", row.channel)
            row.channelType?.let { put("channelType", it) }
        }
        if (!SlackLinkMessages.isDirect(context)) return SlackRequester.InChannel
        val userId = links.userFor(row.slackTeamId, row.slackUserId) ?: return SlackRequester.NotLinked(row.slackUserId)
        return if (member(userId, workspaceId)) SlackRequester.Person(userId) else SlackRequester.NotMember(userId)
    }

    /** Whether [userId] may see [workspaceId]: [io.mszymanski.orknux.server.personal.PersonalAccess]'s answer. */
    private fun member(userId: String, workspaceId: Long): Boolean = access.memberOf(userId, workspaceId)

    private companion object {
        const val ASKED_DEPTH = 8
    }
}
