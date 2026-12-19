package io.mszymanski.orknux.server.personal

import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.resolvedRoleIds
import io.mszymanski.orknux.server.workspace.WorkspaceAdminUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceExcludedUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * What a person may do in a workspace when they are not the one signed in -
 * somebody writing to the bot in Slack, linked to their Orknux account. Read
 * off what is stored, the way the workspace's Members list reads it, since
 * [io.mszymanski.orknux.server.security.WorkspaceAccess] can only be asked
 * about the caller:
 *
 * - an installation administrator sees and administers every workspace;
 * - anybody else sees one a role of theirs opens, unless it removed them, and
 *   administers it through one of its administering roles or by being named
 *   on it as an administrator. An admin workspace is administrators' only.
 */
@Service
class PersonalAccess(
    private val users: AppUserRepository,
    private val roles: RoleRepository,
    private val workspaces: WorkspaceRepository,
    private val exclusions: WorkspaceExcludedUserRepository,
    private val named: WorkspaceAdminUserRepository,
) {

    @Transactional(readOnly = true)
    fun memberOf(userId: String, workspaceId: Long): Boolean = decide(userId, workspaceId, administering = false)

    @Transactional(readOnly = true)
    fun administers(userId: String, workspaceId: Long): Boolean = decide(userId, workspaceId, administering = true)

    private fun decide(userId: String, workspaceId: Long, administering: Boolean): Boolean {
        val user = users.findByUsername(userId) ?: return false
        val workspace = workspaces.findByIdOrNull(workspaceId) ?: return false
        val known = roles.findAll().associateBy { it.id }
        val held = user.roles + user.resolvedRoleIds().mapNotNull { known[it] }
        if (user.resolvedAdmin || held.any { it.administers }) return true
        if (workspace.adminWorkspace) return false
        if (exclusions.existsByIdWorkspaceIdAndIdUsername(workspaceId, userId)) return false
        val heldIds = held.mapNotNull { it.id }.toSet()
        if (administering) {
            return workspace.adminRoles.any { it.id in heldIds } || named.existsByIdWorkspaceIdAndIdUsername(workspaceId, userId)
        }
        return (workspace.roles + workspace.adminRoles).any { it.id in heldIds }
    }
}
