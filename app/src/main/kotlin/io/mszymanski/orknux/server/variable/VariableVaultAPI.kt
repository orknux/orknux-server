package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.format.DateTimeFormatter

/**
 * A variable catalog's link to HashiCorp Vault: set, synced on demand, and
 * taken off. The sync itself is [VariableVaultSync]'s.
 *
 * Who may do it: whoever may read the workspace's secrets. Linking a catalog
 * to Vault puts secrets into it, and its token is a credential of its own.
 */
@Controller
class VariableVaultAPI(
    private val sources: VariableCatalogVaultRepository,
    private val catalogs: VariableCatalogRepository,
    private val variables: WorkspaceVariableRepository,
    private val sync: VariableVaultSync,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val sealing: SealedSecrets,
    private val synced: SyncedSecrets,
) {

    /** The catalog's Vault source, or null where it is the workspace's own. */
    /**
     * How many of the catalog's secrets Admin -> External Secrets keeps - a
     * mounted file or a named environment variable - so the catalog can be
     * marked as one whose secrets come from the server rather than from here.
     */
    @SchemaMapping(typeName = "VariableCatalog", field = "externalCount")
    fun externalCount(catalog: VariableCatalogView): Int =
        variables.countByCatalogIdAndSyncedFrom(catalog.id, SecretSource.FILES).toInt()

    @SchemaMapping(typeName = "VariableCatalog", field = "vault")
    fun vault(catalog: VariableCatalogView): VariableVaultView? = sources.findByIdOrNull(catalog.id)?.let(::describe)

    /**
     * Links the catalog to a Vault secret, or changes the link, and syncs it
     * at once - so a wrong address or token is said now, on the form, rather
     * than found on the next tick. A null secret on a change keeps the one
     * stored, as a secret field's form cannot show it to send it back.
     */
    @MutationMapping
    @Transactional
    fun setVariableCatalogVault(@Argument catalogId: Long, @Argument input: VariableVaultInput): VariableVaultView {
        val catalog = requireCatalog(catalogId)
        access.requireSecretReader(catalog.workspaceId)
        val address = input.address.trim()
        if (!address.startsWith("http://") && !address.startsWith("https://")) {
            throw VariableVaultInvalidException("the address is Vault's http or https address, such as https://vault.example.com:8200")
        }
        val path = input.path.trim().trim('/')
        if (path.isEmpty()) throw VariableVaultInvalidException("which secret? Give its path inside the mount, such as orknux/production")
        val kv = input.kvVersion ?: 2
        if (kv !in setOf(1, 2)) throw VariableVaultInvalidException("the KV engine is version 1 or 2")

        val held = sources.findByIdOrNull(catalogId)
        val source = held ?: VariableCatalogVault(
            catalogId = catalogId,
            workspaceId = catalog.workspaceId,
            address = address,
            path = path,
            createdBy = currentUser(),
        )
        // The server's own identity reads into sealed workspaces only, once any is sealed: see SealedSecrets.
        if (input.authMethod == VaultAuthMethod.KUBERNETES && sealing.active && !sealing.sealedWorkspace(catalog.workspaceId)) {
            throw VariableVaultInvalidException(
                "this server's own Kubernetes identity signs in to Vault for sealed workspaces only; sign in with a token or an AppRole here",
            )
        }
        val methodChanged = held != null && held.authMethod != input.authMethod
        // A stored token goes only where it was given for: a new address or namespace takes a new one.
        val movedAway = held != null && (held.address != address || held.namespace != input.namespace?.trim()?.ifEmpty { null })
        source.address = address
        source.namespace = input.namespace?.trim()?.ifEmpty { null }
        source.mount = input.mount?.trim()?.trim('/')?.ifEmpty { null } ?: "secret"
        source.path = path
        source.kvVersion = kv
        source.authMethod = input.authMethod
        source.role = input.role?.trim()?.ifEmpty { null }
        source.authMount = input.authMount?.trim()?.trim('/')?.ifEmpty { null }
        // A secret kept for one way of signing in means nothing to another.
        when {
            input.authMethod == VaultAuthMethod.KUBERNETES -> source.secret = null
            input.secret != null -> source.secret = input.secret.trim().ifEmpty { null }
            methodChanged || movedAway -> source.secret = null
        }
        when (source.authMethod) {
            VaultAuthMethod.TOKEN -> if (source.secret == null) throw VariableVaultInvalidException("a token is needed to sign in with one")
            VaultAuthMethod.APPROLE -> if (source.role == null) throw VariableVaultInvalidException("an AppRole sign-in needs its role id")
            VaultAuthMethod.KUBERNETES -> if (source.role == null) throw VariableVaultInvalidException("a Kubernetes sign-in needs the role to sign in as")
        }
        sources.saveAndFlush(source)
        audit.record(
            catalog.workspaceId,
            WorkspaceAuditCategory.WORKFLOW,
            "Catalog ${catalog.name} ${if (held == null) "linked to" else "relinked to"} Vault ${source.mount}/${source.path} at ${source.address}",
        )
        sync.sync(catalogId)
        return describe(requireNotNull(sources.findByIdOrNull(catalogId)))
    }

    /** Syncs the catalog now, and answers what the source says afterwards. */
    @MutationMapping
    fun syncVariableCatalogVault(@Argument catalogId: Long): VariableVaultView {
        val catalog = requireCatalog(catalogId)
        access.requireSecretReader(catalog.workspaceId)
        val source = sources.findByIdOrNull(catalogId) ?: throw VariableVaultInvalidException("this catalog is not synced from Vault")
        sync.sync(source.catalogId)
        return describe(requireNotNull(sources.findByIdOrNull(catalogId)))
    }

    /**
     * The stored token or AppRole secret id, shown to whoever may set it - the
     * same person could type a new one, and somebody checking a link needs to
     * see which credential it holds. Written to the audit log. Refused in a
     * sealed workspace: the token reads every secret the seal hides.
     */
    @MutationMapping
    fun revealVariableCatalogVaultSecret(@Argument catalogId: Long): String? {
        val catalog = requireCatalog(catalogId)
        access.requireSecretReader(catalog.workspaceId)
        val source = sources.findByIdOrNull(catalogId) ?: throw VariableVaultInvalidException("this catalog is not synced from Vault")
        if (sealing.sealedWorkspace(catalog.workspaceId)) {
            audit.record(catalog.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Vault sign-in of catalog ${catalog.name} refused to be shown: sealed")
            throw VariableSealedException("The Vault sign-in of ${catalog.name}")
        }
        audit.record(catalog.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Vault sign-in of catalog ${catalog.name} shown")
        return source.secret
    }

    /**
     * Takes the catalog off Vault. What the sync made stays, as the catalog's
     * own from now on - removing a workspace's secrets because a link was
     * taken off would be a surprise nobody asked for.
     */
    @MutationMapping
    @Transactional
    fun removeVariableCatalogVault(@Argument catalogId: Long): Boolean {
        val catalog = requireCatalog(catalogId)
        access.requireSecretReader(catalog.workspaceId)
        val source = sources.findByIdOrNull(catalogId) ?: return false
        val made = variables.findByCatalogId(catalogId).filter { it.syncedFrom == SecretSource.VAULT }
        if (sealing.sealedWorkspace(catalog.workspaceId)) {
            // Handed back, a sealed secret would be an ordinary one anybody with the role could show: it goes instead.
            synced.removing(made)
        } else {
            made.forEach {
                it.syncedFrom = null
                variables.save(it)
            }
        }
        sources.delete(source)
        audit.record(catalog.workspaceId, WorkspaceAuditCategory.WORKFLOW, "Catalog ${catalog.name} no longer synced from Vault")
        return true
    }

    private fun requireCatalog(id: Long): VariableCatalog =
        catalogs.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw VariableCatalogNotFoundException(id)

    private fun describe(source: VariableCatalogVault) = VariableVaultView(
        address = source.address,
        namespace = source.namespace,
        mount = source.mount,
        path = source.path,
        kvVersion = source.kvVersion,
        authMethod = source.authMethod,
        role = source.role,
        authMount = source.authMount,
        secretSet = !source.secret.isNullOrEmpty(),
        lastTriedAt = source.lastTriedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastSyncedAt = source.lastSyncedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        lastError = source.lastError,
        syncedCount = variables.findByCatalogId(source.catalogId).count { it.syncedFrom == SecretSource.VAULT },
    )

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

data class VariableVaultInput(
    val address: String,
    val namespace: String? = null,
    val mount: String? = null,
    val path: String,
    val kvVersion: Int? = null,
    val authMethod: VaultAuthMethod,
    val role: String? = null,
    val authMount: String? = null,
    /** The token, or the AppRole's secret id; null keeps the one stored. */
    val secret: String? = null,
)

/** A catalog's Vault source as its page shows it: everything but the secret, which it only says is set. */
data class VariableVaultView(
    val address: String,
    val namespace: String?,
    val mount: String,
    val path: String,
    val kvVersion: Int,
    val authMethod: VaultAuthMethod,
    val role: String?,
    val authMount: String?,
    val secretSet: Boolean,
    val lastTriedAt: String?,
    val lastSyncedAt: String?,
    val lastError: String?,
    val syncedCount: Int,
)
