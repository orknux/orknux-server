package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.CreateWorkspaceConnectionInput
import io.mszymanski.orknux.connector.connection.UpdateWorkspaceConnectionInput
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretConverter
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import java.time.OffsetDateTime

/**
 * Where a workspace's Reddit app was kept before it was a connection, and is
 * read by nothing now.
 *
 * A Reddit app is a [ConnectionType.REDDIT] connection since V717/V718, which
 * moved every row here into one. The table stays, mapped, because dropping it
 * would break an older jar rolled back to (the rollback floor's rule) - and
 * while it holds a secret column the secret sweep keeps that column encrypted
 * like every other.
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

/** A Reddit source cannot be read with what the workspace has: no Reddit connection, or one that cannot be used. The sentence says which. */
class RedditUnavailableException(reason: String) : RuntimeException(reason), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}

/**
 * The Reddit section workspace settings had, answered from the workspace's
 * first Reddit connection - deprecated, and kept answering because an API a
 * client uses only grows. Reading it is anybody's who sees the workspace;
 * changing it is an administrator's, audited, and makes the connection where
 * there is none, as Integrations would.
 */
@Controller
class RedditSettingsAPI(
    private val connections: WorkspaceConnectionService,
    private val reddits: FeedReddits,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    @QueryMapping
    fun workspaceReddit(@Argument workspaceId: Long): WorkspaceRedditView {
        access.requireVisible(workspaceId)
        return view(reddits.connectionsOf(workspaceId).firstOrNull())
    }

    @MutationMapping
    fun setWorkspaceReddit(
        @Argument workspaceId: Long,
        @Argument clientId: String?,
        @Argument clientSecret: String?,
        @Argument clientSecretVariableId: Long?,
    ): WorkspaceRedditView {
        access.requireAdministers(workspaceId)
        val held = reddits.connectionsOf(workspaceId).firstOrNull()
        val saved = if (held == null) {
            val taken = connections.workspaceConnections(workspaceId).map { it.name }.toSet()
            val name = listOf("Reddit", "Reddit app").firstOrNull { it !in taken } ?: "Reddit ${taken.size + 1}"
            connections.createWorkspaceConnection(
                CreateWorkspaceConnectionInput(
                    workspaceId = workspaceId,
                    name = name,
                    type = ConnectionType.REDDIT,
                    clientId = clientId,
                    secret = clientSecret,
                    secretVariableId = clientSecretVariableId,
                ),
            ).also { audit.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Connection ${it.name} added") }
        } else {
            connections.updateWorkspaceConnection(
                held.id,
                UpdateWorkspaceConnectionInput(
                    // An empty client id clears it, as the section's form did.
                    clientId = clientId,
                    secret = clientSecret,
                    secretVariableId = clientSecretVariableId,
                ),
            ).also { audit.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Connection ${it.name} settings updated") }
        }
        return view(saved)
    }

    private fun view(held: WorkspaceConnectionView?): WorkspaceRedditView = WorkspaceRedditView(
        clientId = held?.clientId,
        secretSet = held?.secretSet == true,
        clientSecretVariableId = held?.secretVariableId,
        clientSecretVariableName = held?.secretVariableName,
        clientSecretVariableCatalog = held?.secretVariableCatalog,
        clientSecretVariableMissing = held?.secretVariableMissing == true,
        ready = held != null && !held.clientId.isNullOrBlank() &&
            (held.secretSet || (held.secretVariableId != null && !held.secretVariableMissing)),
    )
}

/** The workspace's first Reddit connection as the old section read it: never the secret, only whether there is one. */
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
