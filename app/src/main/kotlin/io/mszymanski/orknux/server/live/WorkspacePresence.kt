package io.mszymanski.orknux.server.live

import io.mszymanski.orknux.server.mcp.McpClientSessionRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Who is online in a workspace now: has it open in a tab they are looking at, or has an MCP client connected to it.
 * What `@online` in a channel reaches (issue #46).
 *
 * The same notion of presence the live editors keep - a person is there while something of theirs is open and
 * heard from - widened from one editor's room to the workspace, because a channel's members are not all in one
 * editor. Three things count, and each is only as old as the window ([Tunable.WORKSPACE_ONLINE_SECONDS]):
 *
 *  - the interface's own heartbeat, sent every half minute by any page of the workspace while its tab is in view
 *    ([WorkspacePresenceAPI]);
 *  - a stream the person holds open on one of the workspace's channels, which [seen] is called from;
 *  - an MCP client of theirs that has said something in this workspace lately - `Claude` and `ChatGPT`, who talk
 *    in channels from other machines, are online through that.
 *
 * **Held in this process's memory**, as [LiveRooms] is: nothing here is worth keeping across a restart, and the
 * first heartbeat after one puts everybody back.
 */
@Component
class WorkspacePresence(
    private val tuning: Tuning,
    private val mcp: McpClientSessionRepository,
) {

    private data class Key(val workspaceId: Long, val username: String)

    private val heard = ConcurrentHashMap<Key, Instant>()

    /** [username] is looking at workspace [workspaceId] now. */
    fun seen(workspaceId: Long, username: String) {
        heard[Key(workspaceId, username.lowercase())] = Instant.now()
    }

    /** Whether [username] is online in [workspaceId]: heard from within the window, or an MCP client of theirs is. */
    fun online(workspaceId: Long, username: String): Boolean {
        val window = tuning[Tunable.WORKSPACE_ONLINE_SECONDS].toLong()
        val last = heard[Key(workspaceId, username.lowercase())]
        if (last != null && last.isAfter(Instant.now().minusSeconds(window))) return true
        return mcp.existsByWorkspaceIdAndUsernameIgnoreCaseAndEndedAtIsNullAndLastSeenAtAfter(
            workspaceId, username, OffsetDateTime.now().minusSeconds(window),
        )
    }

    /** Forgets everybody; for tests, which start from nobody online. */
    fun clear() = heard.clear()
}

/** The page's heartbeat: the one door that says a person is looking at a workspace. */
@Controller
class WorkspacePresenceAPI(
    private val presence: WorkspacePresence,
    private val access: WorkspaceAccess,
) {

    @MutationMapping
    fun workspacePresent(@Argument workspaceId: Long): Boolean {
        access.requireVisible(workspaceId)
        val me = SecurityContextHolder.getContext().authentication?.name ?: return false
        presence.seen(workspaceId, me)
        return true
    }
}
