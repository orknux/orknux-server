package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service

/**
 * The workspaces whose secrets from outside - a Vault, the mounted files - are
 * sealed: used by Orknux and readable by nobody, its administrators and the
 * workspace's own people included.
 *
 * Named by the operator, `ORKNUX_SEALED_SECRET_WORKSPACES`, ids or names, and
 * by nothing in the interface: an administrator who could switch it off could
 * read what it hides, so only whoever runs the server decides it. A sealed
 * secret is used where any secret is - a connection's or a provider's
 * credential, a function's external parameter, an action's header, a box
 * command's secret, each under the rules a secret already keeps (masked in
 * what comes back, never shown to a model) - and there is no door that hands
 * its value to a person: not Show, not a copy of the workspace, not an
 * export, not a link taken off.
 *
 * **Transitive.** What the server holds on its own behalf - its Kubernetes
 * identity at Vault, the directory mounted beside it - is what an operator
 * seals, so with any workspace sealed those reach sealed workspaces only: a
 * catalog elsewhere could otherwise read the same Vault paths or the same
 * files and show them. A Vault link with a token of its own is the token
 * holder's, and is not held to that.
 */
@Service
class SealedSecrets(
    private val workspaces: WorkspaceRepository,
    @param:Value("\${orknux.sealed-secret-workspaces:}") configured: String,
) {

    /** What the operator wrote, one id or name each. */
    private val named: List<String> = configured.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** Whether any workspace is sealed, which is when the server's own secrets reach sealed ones only. */
    val active: Boolean get() = named.isNotEmpty()

    /** Whether [workspaceId] is one the operator sealed, named by its id or its name. */
    fun sealedWorkspace(workspaceId: Long): Boolean {
        if (!active) return false
        if (named.any { it == workspaceId.toString() }) return true
        val name = workspaces.findByIdOrNull(workspaceId)?.name ?: return false
        return named.any { it.equals(name, ignoreCase = true) }
    }

    /** Whether this variable's value is sealed: one a sync keeps, in a sealed workspace. */
    fun sealed(variable: WorkspaceVariable): Boolean =
        variable.syncedFrom != null && variable.kind == VariableKind.SECRET && sealedWorkspace(variable.workspaceId)
}

/** A sealed secret asked to be shown, copied or handed out. */
class VariableSealedException(val name: String) :
    RuntimeException(
        "$name is sealed: this server's operator keeps the secrets this workspace reads from outside out of " +
            "everybody's sight, administrators included. Orknux uses it; nobody can read it here.",
    ),
    Refusal {
    override val arguments get() = mapOf("name" to name)
}
