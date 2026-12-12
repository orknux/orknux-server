package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.security.SECRET_COLUMN_LENGTH
import io.mszymanski.orknux.connector.security.SecretConverter
import jakarta.persistence.Column
import jakarta.persistence.Convert
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/**
 * Where a workspace's Reddit app was kept before it was a connection, and is
 * read by nothing now.
 *
 * A Reddit app became a `REDDIT` connection in V717/V718, which moved every row
 * here into one, and Reddit stopped being a feed source after 1.5.7. The table
 * stays, mapped, because dropping it would break an older jar rolled back to
 * (the rollback floor's rule) - and while it holds a secret column the secret
 * sweep keeps that column encrypted like every other.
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
