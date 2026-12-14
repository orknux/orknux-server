package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretConverter
import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/** How a catalog's Vault sync signs in to Vault. */
enum class VaultAuthMethod {
    /** A Vault token, kept encrypted like every credential. */
    TOKEN,

    /** An AppRole: its role id in [VariableCatalogVault.role] and its secret id kept encrypted. */
    APPROLE,

    /**
     * The service account this server runs as, on Kubernetes: its token is
     * read from the file Kubernetes mounts in every pod, so nothing is kept
     * here but the role it signs in as.
     */
    KUBERNETES,
}

/**
 * Where a variable catalog's secrets come from: one HashiCorp Vault KV secret,
 * each of whose keys is one of the catalog's secrets.
 *
 * One per catalog, keyed by it, so "which catalog is this Vault's" has one
 * answer and a catalog never has two sources disagreeing about a name. Vault
 * is the source of truth for what the sync made - [WorkspaceVariable.syncedFrom]
 * - and nothing else in the catalog: a variable somebody made by hand stays
 * theirs, even under a name Vault also holds.
 */
@Entity
@Table(name = "variable_catalog_vault")
class VariableCatalogVault(
    @Id
    @Column(name = "catalog_id")
    val catalogId: Long,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /** Vault's address, `https://vault.example.com:8200`. */
    @Column(nullable = false, length = 500)
    var address: String,

    /** The Vault Enterprise namespace, sent as `X-Vault-Namespace`; null outside one. */
    @Column(length = 200)
    var namespace: String? = null,

    /** Where the KV engine is mounted, `secret` by default. */
    @Column(nullable = false, length = 200)
    var mount: String = "secret",

    /** The secret inside that mount whose keys are synced, `orknux/production`. */
    @Column(nullable = false, length = 500)
    var path: String,

    /** 1 or 2: an unversioned or a versioned KV engine, which Vault addresses differently. */
    @Column(name = "kv_version", nullable = false)
    var kvVersion: Int = 2,

    @Enumerated(EnumType.STRING)
    @Column(name = "auth_method", nullable = false, length = 16)
    var authMethod: VaultAuthMethod = VaultAuthMethod.TOKEN,

    /** The AppRole's role id, or the Kubernetes role; null for a token. */
    @Column(length = 200)
    var role: String? = null,

    /** Where the AppRole or Kubernetes login is mounted; null for its default, `approle` or `kubernetes`. */
    @Column(name = "auth_mount", length = 200)
    var authMount: String? = null,

    /** The token, or the AppRole's secret id; null for Kubernetes, which reads its own. */
    @Convert(converter = SecretConverter::class)
    @Column(length = SECRET_COLUMN_LENGTH)
    var secret: String? = null,

    /** When a sync last ran, whatever it found. */
    @Column(name = "last_tried_at")
    var lastTriedAt: OffsetDateTime? = null,

    /** When a sync last read Vault successfully. */
    @Column(name = "last_synced_at")
    var lastSyncedAt: OffsetDateTime? = null,

    /** What went wrong on the last sync, or what it could not do; null when it did all of it. */
    @Column(name = "last_error", length = 1000)
    var lastError: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String = "",
)

interface VariableCatalogVaultRepository : JpaRepository<VariableCatalogVault, Long> {
    fun findByWorkspaceId(workspaceId: Long): List<VariableCatalogVault>
}

/** A variable a sync keeps, edited or removed by hand. */
class VariableSyncedException(val name: String, val source: SecretSource) :
    RuntimeException(
        when (source) {
            SecretSource.VAULT -> "$name is kept in step with this catalog's Vault secret, so it is changed in Vault rather than here"
            SecretSource.FILES -> "$name is kept in step with a secret mounted as a file on the server, so it is changed there rather than here"
        } + "; only its description is the workspace's own.",
    ),
    Refusal {
    override val arguments get() = mapOf("name" to name, "source" to source.name)
}

/** A Vault source missing what its sign-in needs, or naming something that cannot be one. */
class VariableVaultInvalidException(val reason: String) :
    RuntimeException("The Vault settings cannot be used: $reason"),
    Refusal {
    override val arguments get() = mapOf("reason" to reason)
}
