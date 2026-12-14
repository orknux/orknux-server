package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.vault.authentication.AppRoleAuthentication
import org.springframework.vault.authentication.AppRoleAuthenticationOptions
import org.springframework.vault.authentication.ClientAuthentication
import org.springframework.vault.authentication.KubernetesAuthentication
import org.springframework.vault.authentication.KubernetesAuthenticationOptions
import org.springframework.vault.authentication.KubernetesServiceAccountTokenFile
import org.springframework.vault.authentication.SimpleSessionManager
import org.springframework.vault.authentication.TokenAuthentication
import org.springframework.vault.client.RestTemplateBuilder
import org.springframework.vault.client.VaultEndpoint
import org.springframework.vault.client.VaultHttpHeaders
import org.springframework.vault.core.VaultKeyValueOperationsSupport.KeyValueBackend
import org.springframework.vault.core.VaultTemplate
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.time.Duration
import java.time.OffsetDateTime

/**
 * Keeps a variable catalog in step with its HashiCorp Vault KV secret.
 *
 * Each key of the secret is one of the catalog's secrets, named after the key:
 * a key Vault has and the catalog does not is added, a value Vault changed is
 * changed, and a variable the sync made whose key Vault no longer holds is
 * removed - unless something still reads it, as a person's delete would be
 * refused, in which case it is kept and the sync says why. A variable somebody
 * made by hand is never touched, even under a name Vault also holds: the sync
 * says it kept the catalog's own.
 *
 * Read with Spring Vault, which knows the KV engines' two address shapes, the
 * namespace header and the AppRole and Kubernetes logins, so none of that
 * protocol is written here; its requests go out through [ProxyRouter] like
 * every other call this server makes, so the administrator's proxy rules and
 * trusted certificates hold for Vault too.
 *
 * Run by [VariableVaultSyncConfig] on a timer - every catalog whose last try
 * is older than [Tunable.VAULT_SYNC_MINUTES] - and by `syncVariableCatalogVault`
 * when somebody asks. Never throws: what went wrong is kept on the source, in
 * words, for the catalog's page to show.
 */
@Service
class VariableVaultSync(
    private val sources: VariableCatalogVaultRepository,
    private val catalogs: VariableCatalogRepository,
    /** The rule a catalog is brought in line by, which the files' sync keeps too. */
    private val synced: SyncedSecrets,
    private val proxies: ProxyRouter,
    private val tuning: Tuning,
    private val audit: WorkspaceAuditRecorder,
    private val mapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactionManager)

    /** Every catalog whose last sync is older than the setting, synced one after another. */
    fun syncDue() {
        val every = Duration.ofMinutes(tuning[Tunable.VAULT_SYNC_MINUTES].toLong())
        val before = OffsetDateTime.now().minus(every)
        sources.findAll()
            .filter { it.lastTriedAt?.isBefore(before) ?: true }
            .forEach { source ->
                runCatching { sync(source.catalogId) }
                    .onFailure { log.warn("The Vault sync of catalog {} failed", source.catalogId, it) }
            }
    }

    /** One catalog synced now. */
    fun sync(catalogId: Long): SyncedSecrets.Outcome {
        val source = sources.findByIdOrNull(catalogId) ?: return SyncedSecrets.Outcome(failure = "This catalog is not synced from Vault.")
        val read = try {
            Result.success(read(source))
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        return writing.execute {
            val held = requireNotNull(sources.findByIdOrNull(catalogId)) { "the source went while it was read" }
            held.lastTriedAt = OffsetDateTime.now()
            val outcome = read.fold(
                onSuccess = { found -> apply(held, found) },
                onFailure = { failure -> SyncedSecrets.Outcome(failure = said(failure)) },
            )
            if (outcome.failure == null) held.lastSyncedAt = held.lastTriedAt
            held.lastError = (listOfNotNull(outcome.failure) + outcome.notes).joinToString(" ").take(ERROR_LENGTH).ifEmpty { null }
            sources.save(held)
            record(held, outcome)
            outcome
        }!!
    }

    /** The secret's keys and their values, as text: a value that is not a string is kept as its JSON. */
    private fun read(source: VariableCatalogVault): Map<String, String> {
        val template = templateFor(source)
        val backend = if (source.kvVersion == 1) KeyValueBackend.unversioned() else KeyValueBackend.versioned()
        val answer = template.opsForKeyValue(source.mount.trim('/'), backend).get(source.path.trim('/'))
            ?: throw VariableVaultInvalidException("Vault has no secret at ${source.mount.trim('/')}/${source.path.trim('/')}")
        val data = answer.data ?: emptyMap()
        return data.mapValues { (_, value) -> if (value is String) value else mapper.writeValueAsString(value) }
    }

    /**
     * A client for this source: its address, its namespace, its sign-in, and
     * requests made the way every other request here is made.
     */
    fun templateFor(source: VariableCatalogVault): VaultTemplate {
        val endpoint = runCatching { VaultEndpoint.from(URI.create(source.address.trim())) }.getOrNull()
            ?: throw VariableVaultInvalidException("\"${source.address}\" is not an address, such as https://vault.example.com:8200")
        val client = proxies.builder().connectTimeout(CONNECT_TIMEOUT).build()
        val requests = JdkClientHttpRequestFactory(client).apply { setReadTimeout(READ_TIMEOUT) }
        val builder = RestTemplateBuilder.builder().endpoint(endpoint).requestFactory(requests)
        source.namespace?.takeIf { it.isNotBlank() }?.let { builder.defaultHeader(VaultHttpHeaders.VAULT_NAMESPACE, it.trim()) }
        val sessions = SimpleSessionManager(authenticationFor(source, builder))
        return VaultTemplate(builder, sessions)
    }

    private fun authenticationFor(source: VariableCatalogVault, builder: RestTemplateBuilder): ClientAuthentication =
        when (source.authMethod) {
            VaultAuthMethod.TOKEN -> TokenAuthentication(
                source.secret?.takeIf { it.isNotBlank() } ?: throw VariableVaultInvalidException("a token is needed to sign in with one"),
            )
            VaultAuthMethod.APPROLE -> {
                val role = source.role?.takeIf { it.isNotBlank() } ?: throw VariableVaultInvalidException("an AppRole sign-in needs its role id")
                val options = AppRoleAuthenticationOptions.builder()
                    .path(source.authMount?.takeIf { it.isNotBlank() }?.trim('/') ?: "approle")
                    .roleId(AppRoleAuthenticationOptions.RoleId.provided(role.trim()))
                    .secretId(
                        source.secret?.takeIf { it.isNotBlank() }?.let { AppRoleAuthenticationOptions.SecretId.provided(it.trim()) }
                            ?: AppRoleAuthenticationOptions.SecretId.absent(),
                    )
                    .build()
                AppRoleAuthentication(options, builder.build())
            }
            VaultAuthMethod.KUBERNETES -> {
                val role = source.role?.takeIf { it.isNotBlank() } ?: throw VariableVaultInvalidException("a Kubernetes sign-in needs the role to sign in as")
                val options = KubernetesAuthenticationOptions.builder()
                    .path(source.authMount?.takeIf { it.isNotBlank() }?.trim('/') ?: "kubernetes")
                    .role(role.trim())
                    .jwtSupplier(KubernetesServiceAccountTokenFile())
                    .build()
                KubernetesAuthentication(options, builder.build())
            }
        }

    /** The catalog brought in line with what Vault holds. */
    private fun apply(source: VariableCatalogVault, found: Map<String, String>): SyncedSecrets.Outcome {
        val notes = mutableListOf<String>()
        val wanted = linkedMapOf<String, String>()
        found.toSortedMap().forEach { (key, value) ->
            val name = SyncedSecrets.nameFor(key)
            when {
                name == null -> notes += "Vault's key \"$key\" has no letter or digit to name a variable after, so it was left out."
                name in wanted -> notes += "Vault's key \"$key\" names the same variable as another key, $name, so it was left out."
                value.length > SyncedSecrets.LONGEST_VALUE -> notes += "$name is longer than the ${SyncedSecrets.LONGEST_VALUE} characters a secret here holds, so it was left out."
                else -> wanted[name] = value
            }
        }
        val where = "${source.mount.trim('/')}/${source.path.trim('/')}"
        return synced.apply(SecretSource.VAULT, source.workspaceId, source.catalogId, wanted, { "From Vault: $where" }) +
            SyncedSecrets.Outcome(notes = notes)
    }

    /** An audit line where the sync changed something or failed; a sync that found nothing new is not news. */
    private fun record(source: VariableCatalogVault, outcome: SyncedSecrets.Outcome) {
        val catalog = catalogs.findByIdOrNull(source.catalogId)?.name ?: return
        val message = when {
            outcome.failure != null -> "Catalog $catalog could not be synced from Vault: ${outcome.failure}"
            !outcome.changedAnything -> return
            else -> "Catalog $catalog synced from Vault: " + listOfNotNull(
                outcome.added.takeIf { it.isNotEmpty() }?.let { "added ${it.joinToString(", ")}" },
                outcome.changed.takeIf { it.isNotEmpty() }?.let { "changed ${it.joinToString(", ")}" },
                outcome.removed.takeIf { it.isNotEmpty() }?.let { "removed ${it.joinToString(", ")}" },
            ).joinToString("; ")
        }
        audit.recordAutomated(source.workspaceId, WorkspaceAuditCategory.WORKFLOW, message, ACTOR)
    }

    /** What went wrong, in a sentence; Vault's own words where it gave some. */
    private fun said(failure: Throwable): String {
        var cause: Throwable = failure
        while (cause.cause != null && cause.cause !== cause && cause.message.isNullOrBlank()) cause = cause.cause!!
        val words = cause.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        return if (failure is VariableVaultInvalidException) words else "Vault could not be read: ${words.ifEmpty { cause.javaClass.simpleName }}"
    }

    companion object {
        /** Who the log and the variables name as having done it: nobody did, Vault did. */
        const val ACTOR = "Vault"

        private const val ERROR_LENGTH = 1000
        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(10)
        private val READ_TIMEOUT: Duration = Duration.ofSeconds(30)
        private val log = LoggerFactory.getLogger(VariableVaultSync::class.java)

    }
}
