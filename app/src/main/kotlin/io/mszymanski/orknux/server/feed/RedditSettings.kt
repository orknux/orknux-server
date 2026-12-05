package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.security.HeldCredential
import io.mszymanski.orknux.connector.security.HeldSecret
import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretConverter
import io.mszymanski.orknux.connector.security.SecretReferences
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * The workspace's Reddit app: what its Reddit feed sources read with.
 *
 * Reddit answers no anonymous client any more, so a Reddit source needs an app
 * somebody made at reddit.com/prefs/apps - its client id, and its secret. A
 * workspace's own, as the web search key is: the app is whoever made it, and
 * two teams in one installation may reasonably use two.
 *
 * The secret is a secret field like every other (#244): its own copy, encrypted
 * by the column, or a reference to a workspace variable secret, held by id,
 * never both - [SecretReferences] binds and reads it. The client id is not a
 * secret: Reddit shows it on the app's page under its name.
 */
@Entity
@Table(name = "workspace_reddit")
class WorkspaceReddit(
    @Id
    @Column(name = "workspace_id")
    val workspaceId: Long = 0,

    @Column(name = "client_id", length = 200)
    var clientId: String? = null,

    /** Null when the secret is read from [clientSecretVariableId] instead; the two are exclusive. */
    @Convert(converter = SecretConverter::class)
    @Column(name = "client_secret", length = SECRET_COLUMN_LENGTH)
    var clientSecret: String? = null,

    @Column(name = "client_secret_variable_id")
    var clientSecretVariableId: Long? = null,

    @Column(name = "last_modified_at", nullable = false)
    var lastModifiedAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "last_modified_by", nullable = false, length = 120)
    var lastModifiedBy: String = "orknux",
)

interface WorkspaceRedditRepository : JpaRepository<WorkspaceReddit, Long>

/** A client id and its secret, read at the moment a token is asked for. */
data class RedditApp(val clientId: String, val secret: String)

/** Reading and writing the workspace's Reddit app. */
@Service
class RedditSettings(
    private val rows: WorkspaceRedditRepository,
    private val references: SecretReferences,
) {

    fun of(workspaceId: Long): WorkspaceReddit = rows.findByIdOrNull(workspaceId) ?: WorkspaceReddit(workspaceId = workspaceId)

    /**
     * The app, or why there is none in a sentence a person can act on - the
     * ways there is none told apart, as the search key's are.
     */
    fun appOf(workspaceId: Long): Result<RedditApp> {
        val held = of(workspaceId)
        val clientId = held.clientId?.trim()?.ifEmpty { null }
            ?: return Result.failure(RedditUnavailableException("This workspace has no Reddit app set up"))
        return when (val secret = references.read(workspaceId, held.clientSecret, held.clientSecretVariableId)) {
            is HeldCredential.Held -> Result.success(RedditApp(clientId, secret.value))
            HeldCredential.Absent -> Result.failure(RedditUnavailableException("This workspace's Reddit app has no secret set"))
            is HeldCredential.Missing -> Result.failure(
                RedditUnavailableException("This workspace's Reddit secret reads a workspace variable that no longer exists"),
            )
            is HeldCredential.Empty -> Result.failure(
                RedditUnavailableException("This workspace's Reddit secret reads the variable ${secret.name}, which has no value yet"),
            )
            is HeldCredential.Sealed -> Result.failure(
                RedditUnavailableException("This workspace's Reddit secret cannot be read with this installation's secret key; set it again"),
            )
        }
    }

    fun variableOf(held: WorkspaceReddit): HeldSecret? = references.describe(held.workspaceId, held.clientSecretVariableId)

    /** Whether this workspace's Reddit secret reads [variableId]; what the variable's delete guard asks. */
    fun reads(workspaceId: Long, variableId: Long): Boolean = rows.findByIdOrNull(workspaceId)?.clientSecretVariableId == variableId

    @Transactional
    fun set(workspaceId: Long, clientId: String?, clientSecret: String?, clientSecretVariableId: Long?, by: String) {
        val held = of(workspaceId)
        clientId?.let { held.clientId = it.trim().take(CLIENT_ID_LENGTH).ifEmpty { null } }
        // As the search key: a value keeps a copy and drops a reference, a variable the reverse, nothing leaves it.
        val own = clientSecret?.trim()
        val variable = references.bind(workspaceId, clientSecretVariableId, own?.ifEmpty { null })
        when {
            variable != null -> {
                held.clientSecretVariableId = variable
                held.clientSecret = null
            }
            own != null -> {
                held.clientSecret = own.ifEmpty { null }
                held.clientSecretVariableId = null
            }
        }
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        rows.save(held)
    }

    private companion object {
        const val CLIENT_ID_LENGTH = 200
    }
}

/** The workspace cannot read Reddit: no app, or a secret that cannot be read. The sentence says which. */
class RedditUnavailableException(reason: String) : RuntimeException(reason), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}

/**
 * The Reddit section of a workspace's settings. Reading it is anybody's who
 * sees the workspace - the page says whether a Reddit source can be added -
 * and changing it is an administrator's, audited, as the search key is.
 */
@Controller
class RedditSettingsAPI(
    private val settings: RedditSettings,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    @QueryMapping
    fun workspaceReddit(@Argument workspaceId: Long): WorkspaceRedditView {
        access.requireVisible(workspaceId)
        return view(workspaceId)
    }

    @MutationMapping
    fun setWorkspaceReddit(
        @Argument workspaceId: Long,
        @Argument clientId: String?,
        @Argument clientSecret: String?,
        @Argument clientSecretVariableId: Long?,
    ): WorkspaceRedditView {
        access.requireAdministers(workspaceId)
        val before = settings.of(workspaceId)
        val idBefore = before.clientId
        val secretBefore = before.clientSecret to before.clientSecretVariableId
        settings.set(workspaceId, clientId, clientSecret, clientSecretVariableId, SecurityContextHolder.getContext().authentication?.name ?: "system")
        val after = settings.of(workspaceId)
        val changed = buildList {
            if (after.clientId != idBefore) add(if (after.clientId == null) "client id removed" else "client id set")
            if ((after.clientSecret to after.clientSecretVariableId) != secretBefore) {
                add(
                    when {
                        after.clientSecretVariableId != null -> "secret read from ${settings.variableOf(after)?.name ?: "a workspace secret"}"
                        after.clientSecret != null -> "secret set"
                        else -> "secret removed"
                    },
                )
            }
        }
        if (changed.isNotEmpty()) audit.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Reddit changed: ${changed.joinToString(", ")}")
        return view(workspaceId)
    }

    private fun view(workspaceId: Long): WorkspaceRedditView {
        val held = settings.of(workspaceId)
        val variable = settings.variableOf(held)
        return WorkspaceRedditView(
            clientId = held.clientId,
            secretSet = !held.clientSecret.isNullOrBlank(),
            clientSecretVariableId = held.clientSecretVariableId,
            clientSecretVariableName = variable?.name,
            clientSecretVariableCatalog = variable?.catalog,
            clientSecretVariableMissing = held.clientSecretVariableId != null && variable == null,
            ready = settings.appOf(workspaceId).isSuccess,
        )
    }
}

/** The workspace's Reddit app as a screen reads it: never the secret, only whether there is one. */
data class WorkspaceRedditView(
    val clientId: String?,
    val secretSet: Boolean,
    val clientSecretVariableId: Long?,
    val clientSecretVariableName: String?,
    val clientSecretVariableCatalog: String?,
    val clientSecretVariableMissing: Boolean,
    /** Whether a Reddit source can be read with it now. */
    val ready: Boolean,
)
