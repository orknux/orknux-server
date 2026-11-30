package io.mszymanski.orknux.server.sharing

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import java.time.format.DateTimeFormatter

/**
 * Workspace Settings > Sharing: what a workspace lends others, and what it is
 * lent. See [WorkspaceSharing].
 *
 * Lending is an administrator's of the workspace that owns the component, and
 * only to a workspace that administrator can see - so nobody learns another
 * workspace's name from the picker. What a workspace is lent is readable by
 * anybody who can see it, because its agents use it: the agent form lists
 * the lent catalogs and models beside its own.
 */
@Controller
class WorkspaceShareAPI(
    private val sharing: WorkspaceSharing,
    private val shares: WorkspaceShareRepository,
    private val everyone: WorkspaceShareEveryoneRepository,
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionService,
    private val access: WorkspaceAccess,
    private val workspaces: WorkspaceRepository,
) {

    /** What [workspaceId] lends, and to whom. Its administrators. */
    @QueryMapping
    fun workspaceSharesGiven(@Argument workspaceId: Long): List<WorkspaceShareView> {
        access.requireAdministers(workspaceId)
        return everyone.findByOwnerWorkspaceIdOrderByCreatedAtAsc(workspaceId).map(::viewOfEveryone) +
            shares.findByOwnerWorkspaceIdOrderByCreatedAtAsc(workspaceId).map(::view)
    }

    /** What other workspaces lend [workspaceId]. Anybody who can see it. */
    @QueryMapping
    fun workspaceSharesReceived(@Argument workspaceId: Long): List<WorkspaceShareView> {
        access.requireVisible(workspaceId)
        // A share to every workspace is listed here as one to this workspace, with the every-workspace id.
        return sharing.receivedBy(workspaceId).map { (share, every) -> if (every == null) view(share) else view(share).copy(id = "$EVERY_ID${every.id}", everyWorkspace = true) }
    }

    /**
     * The connections other workspaces lend this one, for its agents to be
     * granted and its people to see that they are there.
     *
     * Without what would let anybody here use them by hand: a header's value
     * can be an API key, and the workspace secret a credential is read from is
     * the owner's, so neither travels. The credentials themselves never did -
     * revealing one asks for the owner's workspace.
     */
    @QueryMapping
    fun sharedConnections(@Argument workspaceId: Long): List<io.mszymanski.orknux.connector.connection.WorkspaceConnectionView> {
        access.requireVisible(workspaceId)
        return sharing.connectionsLentTo(workspaceId).mapNotNull { connections.workspaceConnection(it) }.map(::masked)
    }

    /** The models of the providers lent to [workspaceId], for its agents to answer on. */
    @QueryMapping
    fun sharedModels(@Argument workspaceId: Long): List<LlmModelView> {
        access.requireVisible(workspaceId)
        return sharing.modelsLentTo(workspaceId)
    }

    @MutationMapping
    fun shareWithWorkspace(@Argument input: ShareInput): WorkspaceShareView {
        access.requireAdministers(input.workspaceId)
        val by = SecurityContextHolder.getContext().authentication?.name ?: "system"
        if (input.everyWorkspace == true) {
            return viewOfEveryone(sharing.shareWithEveryone(input.workspaceId, input.kind, input.componentId, by))
        }
        val grantee = input.granteeWorkspaceId ?: throw ShareGranteeMissingException()
        // A workspace the caller cannot see is one that does not exist, as everywhere else.
        access.requireVisible(grantee)
        return view(sharing.share(input.workspaceId, grantee, input.kind, input.componentId, by))
    }

    /** An id from either list: a share to one workspace, or `every:<id>` for one to every workspace. */
    @MutationMapping
    fun removeWorkspaceShare(@Argument id: String): Boolean {
        if (id.startsWith(EVERY_ID)) {
            val share = id.removePrefix(EVERY_ID).toLongOrNull()?.let { everyone.findByIdOrNull(it) } ?: return false
            access.requireAdministers(share.ownerWorkspaceId)
            sharing.unshare(share)
            return true
        }
        val share = id.toLongOrNull()?.let { shares.findByIdOrNull(it) } ?: return false
        access.requireAdministers(share.ownerWorkspaceId)
        sharing.unshare(share)
        return true
    }

    private fun masked(view: io.mszymanski.orknux.connector.connection.WorkspaceConnectionView) = view.copy(
        headers = view.headers.map { it.copy(value = "") },
        secretVariableId = null,
        secretVariableName = null,
        secretVariableCatalog = null,
        appTokenVariableId = null,
        appTokenVariableName = null,
        appTokenVariableCatalog = null,
        userTokenVariableId = null,
        userTokenVariableName = null,
        userTokenVariableCatalog = null,
        clientKeyVariableId = null,
        clientCertificateVariableId = null,
        clientCertificateVariableName = null,
        clientCertificateVariableCatalog = null,
        clientKeyPasswordVariableId = null,
        clientKeyPasswordVariableName = null,
        clientKeyPasswordVariableCatalog = null,
        clientKeyVariableName = null,
        clientKeyVariableCatalog = null,
        smtpUsername = null,
    )

    private fun viewOfEveryone(share: WorkspaceShareEveryone) = WorkspaceShareView(
        id = "$EVERY_ID${requireNotNull(share.id)}",
        kind = share.kind,
        componentId = share.componentId,
        componentName = sharing.componentName(share.kind, share.componentId, share.ownerWorkspaceId),
        grant = "${WorkspaceSharing.GRANT_PREFIX}${share.componentId}",
        ownerWorkspaceId = share.ownerWorkspaceId,
        ownerWorkspaceName = workspaces.findByIdOrNull(share.ownerWorkspaceId)?.name,
        granteeWorkspaceId = null,
        granteeWorkspaceName = null,
        everyWorkspace = true,
        createdAt = share.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        createdBy = share.createdBy,
    )

    private fun view(share: WorkspaceShare): WorkspaceShareView {
        val names = workspaces.findAllById(listOf(share.ownerWorkspaceId, share.granteeWorkspaceId)).associate { it.id to it.name }
        return WorkspaceShareView(
            id = share.id?.toString() ?: "",
            kind = share.kind,
            componentId = share.componentId,
            componentName = sharing.componentName(share.kind, share.componentId, share.ownerWorkspaceId),
            grant = sharing.grantOf(share),
            ownerWorkspaceId = share.ownerWorkspaceId,
            ownerWorkspaceName = names[share.ownerWorkspaceId],
            granteeWorkspaceId = share.granteeWorkspaceId,
            granteeWorkspaceName = names[share.granteeWorkspaceId],
            everyWorkspace = false,
            createdAt = share.createdAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            createdBy = share.createdBy,
        )
    }
}

data class ShareInput(
    val workspaceId: Long,
    /** The workspace it is lent to; left out where [everyWorkspace] is. */
    val granteeWorkspaceId: Long? = null,
    val kind: ShareKind,
    val componentId: Long,
    /** True lends it to every workspace, those made later included. */
    val everyWorkspace: Boolean? = null,
)

data class WorkspaceShareView(
    val id: String,
    val kind: ShareKind,
    val componentId: Long,
    /** Null for a component that has gone since. */
    val componentName: String?,
    /** What an agent's catalog grant holds for a lent catalog. */
    val grant: String,
    val ownerWorkspaceId: Long,
    val ownerWorkspaceName: String?,
    val granteeWorkspaceId: Long?,
    val granteeWorkspaceName: String?,
    /** Lent to every workspace rather than to [granteeWorkspaceId]. */
    val everyWorkspace: Boolean,
    val createdAt: String,
    val createdBy: String,
)

@Component
class WorkspaceShareExceptionResolver : DataFetcherExceptionResolverAdapter() {

    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val type = when (exception) {
            is ShareToItselfException, is ShareExistsException, is ShareGranteeMissingException -> ErrorType.BAD_REQUEST
            is SharedComponentNotFoundException -> ErrorType.NOT_FOUND
            else -> return null
        }
        return refused(exception, type, environment)
    }
}

/** What an id from the every-workspace list starts with, so one removal takes either kind. */
private const val EVERY_ID = "every:"

class ShareGranteeMissingException : RuntimeException("Say which workspace to share with, or share with every workspace")
