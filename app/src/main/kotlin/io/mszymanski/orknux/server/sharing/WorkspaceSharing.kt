package io.mszymanski.orknux.server.sharing

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * One workspace lending another its components. See V405, and V695 for
 * connections and for lending to every workspace at once.
 *
 * What a share gives is use, not sight: an agent in the workspace a catalog is
 * lent to reads its variables, one there answers on a lent provider's models,
 * and one granted a lent connection calls through it - and the people of that
 * workspace still cannot open the workspace that lent it, nor read the
 * component's page, nor a lent connection's credentials. So everything here is
 * in terms of what an agent may use, and the controller decides who may lend.
 *
 * Distinct from a template, which is a copy that goes its own way: this is
 * the one component, so a price changed or a secret rotated by its owner is
 * what every borrower uses next.
 *
 * A share names one workspace or every workspace. Every question about what
 * is lent *to* a workspace is answered here from both tables, as shares to
 * that workspace, so nothing past this class has to know which kind it holds.
 *
 * Taking a share back takes back its use the same moment: the borrower's
 * agents lose the catalog or the connection from their grants and the model
 * they answered on, each with an audit entry in the borrower's own log, rather
 * than keeping a grant to something they may no longer reach.
 */
@Service
class WorkspaceSharing(
    private val shares: WorkspaceShareRepository,
    private val everyone: WorkspaceShareEveryoneRepository,
    private val catalogs: VariableCatalogRepository,
    private val providers: ModelProviderRepository,
    private val connections: WorkspaceConnectionRepository,
    private val models: ModelService,
    private val agents: AgentRepository,
    private val workspaces: WorkspaceRepository,
    private val audit: WorkspaceAuditRecorder,
) {

    /** The component's name, or null for one that is gone or is not the owner's. */
    fun componentName(kind: ShareKind, componentId: Long, ownerWorkspaceId: Long): String? = when (kind) {
        ShareKind.VARIABLE_CATALOG -> catalogs.findByIdOrNull(componentId)?.takeIf { it.workspaceId == ownerWorkspaceId }?.name
        ShareKind.MODEL_PROVIDER -> providers.findByIdOrNull(componentId)?.takeIf { it.workspaceId == ownerWorkspaceId }?.name
        // An inherited connection is the installation's default, not this workspace's to lend.
        ShareKind.CONNECTION -> connections.findByIdOrNull(componentId)
            ?.takeIf { it.workspaceId == ownerWorkspaceId && !it.inherited }?.name
    }

    @Transactional
    fun share(ownerWorkspaceId: Long, granteeWorkspaceId: Long, kind: ShareKind, componentId: Long, by: String): WorkspaceShare {
        if (ownerWorkspaceId == granteeWorkspaceId) throw ShareToItselfException()
        val name = componentName(kind, componentId, ownerWorkspaceId) ?: throw SharedComponentNotFoundException(componentId)
        val grantee = workspaces.findByIdOrNull(granteeWorkspaceId) ?: throw SharedComponentNotFoundException(granteeWorkspaceId)
        if (everyone.existsByKindAndComponentId(kind, componentId)) throw ShareExistsException(name, EVERY_WORKSPACE)
        if (shares.existsByGranteeWorkspaceIdAndKindAndComponentId(granteeWorkspaceId, kind, componentId)) {
            throw ShareExistsException(name, grantee.name)
        }
        val owner = workspaces.findByIdOrNull(ownerWorkspaceId)?.name
        val saved = shares.save(
            WorkspaceShare(
                ownerWorkspaceId = ownerWorkspaceId,
                granteeWorkspaceId = granteeWorkspaceId,
                kind = kind,
                componentId = componentId,
                createdBy = by,
            ),
        )
        audit.record(ownerWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${kind.said()} $name shared with ${grantee.name}")
        audit.record(granteeWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${kind.said()} $name shared by $owner")
        return saved
    }

    /**
     * Lends a component to every workspace, those made later included.
     *
     * The shares it already had to single workspaces go, since this one covers
     * them: two rows saying one thing is two rows to take back, and taking back
     * only one of them would leave the component lent.
     */
    @Transactional
    fun shareWithEveryone(ownerWorkspaceId: Long, kind: ShareKind, componentId: Long, by: String): WorkspaceShareEveryone {
        val name = componentName(kind, componentId, ownerWorkspaceId) ?: throw SharedComponentNotFoundException(componentId)
        if (everyone.existsByKindAndComponentId(kind, componentId)) throw ShareExistsException(name, EVERY_WORKSPACE)
        shares.deleteAll(shares.findByKindAndComponentId(kind, componentId))
        val saved = everyone.save(
            WorkspaceShareEveryone(ownerWorkspaceId = ownerWorkspaceId, kind = kind, componentId = componentId, createdBy = by),
        )
        audit.record(ownerWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${kind.said()} $name shared with $EVERY_WORKSPACE")
        return saved
    }

    /** Takes a share back, and with it the borrower's use of the component. */
    @Transactional
    fun unshare(share: WorkspaceShare) {
        val name = componentName(share.kind, share.componentId, share.ownerWorkspaceId) ?: "#${share.componentId}"
        val grantee = workspaces.findByIdOrNull(share.granteeWorkspaceId)?.name
        val owner = workspaces.findByIdOrNull(share.ownerWorkspaceId)?.name
        withdraw(share.kind, share.componentId, listOf(share.granteeWorkspaceId))
        shares.delete(share)
        audit.record(share.ownerWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${share.kind.said()} $name no longer shared with $grantee")
        audit.record(share.granteeWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${share.kind.said()} $name no longer shared by $owner")
    }

    /** Takes back a share to every workspace: each of them loses its use. */
    @Transactional
    fun unshare(share: WorkspaceShareEveryone) {
        val name = componentName(share.kind, share.componentId, share.ownerWorkspaceId) ?: "#${share.componentId}"
        withdraw(share.kind, share.componentId, otherWorkspaces(share.ownerWorkspaceId))
        everyone.delete(share)
        audit.record(share.ownerWorkspaceId, WorkspaceAuditCategory.WORKSPACE, "${share.kind.said()} $name no longer shared with $EVERY_WORKSPACE")
    }

    /** A component its owner removed: every share of it goes, and its use with it. */
    @Transactional
    fun removed(kind: ShareKind, componentId: Long) {
        shares.findByKindAndComponentId(kind, componentId).forEach { share ->
            withdraw(kind, componentId, listOf(share.granteeWorkspaceId))
            shares.delete(share)
        }
        everyone.findByKindAndComponentId(kind, componentId).forEach { share ->
            withdraw(kind, componentId, otherWorkspaces(share.ownerWorkspaceId))
            everyone.delete(share)
        }
    }

    /**
     * What is lent to [workspaceId] of [kind]: its own shares, and every share
     * to every workspace that another workspace made, said as a share to this
     * one. The second kind has no id of its own here - nothing that reads a
     * lent component needs one - and is never saved.
     */
    fun lentTo(workspaceId: Long, kind: ShareKind): List<WorkspaceShare> =
        shares.findByGranteeWorkspaceIdAndKind(workspaceId, kind) +
            everyone.findByKind(kind).filter { it.ownerWorkspaceId != workspaceId }.map { it.asShareTo(workspaceId) }

    /** Whether [componentId] of [kind] is lent to [workspaceId], by either kind of share. */
    fun isLentTo(workspaceId: Long, kind: ShareKind, componentId: Long): Boolean =
        shares.existsByGranteeWorkspaceIdAndKindAndComponentId(workspaceId, kind, componentId) ||
            everyone.findByKindAndComponentId(kind, componentId).any { it.ownerWorkspaceId != workspaceId }

    /** Everything lent to [workspaceId], of every kind, for the list of what it was lent. */
    fun receivedBy(workspaceId: Long): List<Pair<WorkspaceShare, WorkspaceShareEveryone?>> =
        shares.findByGranteeWorkspaceIdOrderByCreatedAtAsc(workspaceId).map { it to null } +
            everyone.findAll().filter { it.ownerWorkspaceId != workspaceId }.sortedBy { it.createdAt }
                .map { it.asShareTo(workspaceId) to it }

    /** The catalogs lent to [workspaceId], each with the share that lends it. */
    fun catalogsLentTo(workspaceId: Long): List<Pair<WorkspaceShare, VariableCatalog>> =
        lentTo(workspaceId, ShareKind.VARIABLE_CATALOG).mapNotNull { share ->
            catalogs.findByIdOrNull(share.componentId)?.takeIf { it.workspaceId == share.ownerWorkspaceId }?.let { share to it }
        }

    /**
     * Whether [workspaceId] may use [variable]: its own, or one in a catalog
     * another workspace lends it. What reads a variable by id - a node's
     * binding, a function's or tool's externals, an action's headers, a
     * plugin's parameters, a connection's secret - asks this rather than
     * comparing workspaces, so a lent catalog is usable everywhere its own
     * would be, and stops being the moment the share is taken back.
     */
    fun usable(workspaceId: Long, variable: io.mszymanski.orknux.server.variable.WorkspaceVariable): Boolean =
        variable.workspaceId == workspaceId ||
            lentTo(workspaceId, ShareKind.VARIABLE_CATALOG)
                .any { it.componentId == variable.catalogId && it.ownerWorkspaceId == variable.workspaceId }

    /** A workspace's name, for saying whose a lent component is. */
    fun workspaceName(workspaceId: Long): String? = workspaces.findByIdOrNull(workspaceId)?.name

    /** The models of every provider lent to [workspaceId]. */
    fun modelsLentTo(workspaceId: Long): List<LlmModelView> =
        models.modelsOf(lentTo(workspaceId, ShareKind.MODEL_PROVIDER).map { it.componentId })

    /** Whether [providerId] is lent to [workspaceId]. */
    fun providerLentTo(workspaceId: Long, providerId: Long): Boolean =
        isLentTo(workspaceId, ShareKind.MODEL_PROVIDER, providerId)

    /** The ids of the connections lent to [workspaceId], each still its owner's. */
    fun connectionsLentTo(workspaceId: Long): List<Long> =
        lentTo(workspaceId, ShareKind.CONNECTION).mapNotNull { share ->
            connections.findByIdOrNull(share.componentId)?.takeIf { it.workspaceId == share.ownerWorkspaceId }?.id
        }

    /**
     * Whether [workspaceId] may use connection [connectionId]: its own, or one
     * another workspace lends it. Every place that checks a connection belongs
     * to the workspace asking - an agent's grant, a plugin's argument, an
     * action's connection - asks this instead, so a lent connection works
     * wherever its own would and stops the moment it is taken back.
     */
    fun connectionUsable(workspaceId: Long, connectionId: Long, ownerWorkspaceId: Long): Boolean =
        ownerWorkspaceId == workspaceId || isLentTo(workspaceId, ShareKind.CONNECTION, connectionId)

    /**
     * The grant a lent catalog is held under in an agent's catalog lists.
     *
     * By id rather than by name: a name is the owner's to change, and agents
     * in another workspace are not rewritten when it does - and a name can be
     * the same as one of the borrower's own catalogs.
     */
    fun grantOf(share: WorkspaceShare): String = "$GRANT_PREFIX${share.componentId}"

    private fun WorkspaceShareEveryone.asShareTo(workspaceId: Long) = WorkspaceShare(
        ownerWorkspaceId = ownerWorkspaceId,
        granteeWorkspaceId = workspaceId,
        kind = kind,
        componentId = componentId,
        createdAt = createdAt,
        createdBy = createdBy,
    )

    private fun otherWorkspaces(ownerWorkspaceId: Long): List<Long> =
        workspaces.findAll().mapNotNull { it.id }.filter { it != ownerWorkspaceId }

    /** The borrowers' agents stop using what was lent. */
    private fun withdraw(kind: ShareKind, componentId: Long, granteeWorkspaceIds: List<Long>) {
        granteeWorkspaceIds.forEach { granteeWorkspaceId ->
            val held = agents.findByWorkspaceId(granteeWorkspaceId, org.springframework.data.domain.Sort.unsorted())
            when (kind) {
                ShareKind.VARIABLE_CATALOG -> {
                    val grant = "$GRANT_PREFIX$componentId"
                    held.filter { grant in it.secretCatalogs || grant in it.variableCatalogs }.forEach { agent ->
                        agent.secretCatalogs.removeAll { it == grant }
                        agent.variableCatalogs.removeAll { it == grant }
                        agents.save(agent)
                    }
                }
                ShareKind.MODEL_PROVIDER -> {
                    val lent = models.modelsOf(listOf(componentId)).map { it.id }.toSet()
                    held.filter { it.modelId in lent }.forEach { agent ->
                        agent.modelId = null
                        agents.save(agent)
                        audit.record(
                            granteeWorkspaceId,
                            WorkspaceAuditCategory.AGENT,
                            "Agent ${agent.name} has no model: its provider is no longer shared",
                        )
                    }
                }
                ShareKind.CONNECTION -> held.filter { componentId in it.connections }.forEach { agent: Agent ->
                    agent.connections.removeAll { it == componentId }
                    agents.save(agent)
                    audit.record(
                        granteeWorkspaceId,
                        WorkspaceAuditCategory.AGENT,
                        "Agent ${agent.name} no longer holds a connection: it is no longer shared",
                    )
                }
            }
        }
    }

    private fun ShareKind.said(): String = when (this) {
        ShareKind.VARIABLE_CATALOG -> "Variable catalog"
        ShareKind.MODEL_PROVIDER -> "Model provider"
        ShareKind.CONNECTION -> "Connection"
    }

    companion object {
        /** How a lent catalog is named in an agent's grants: `share:<catalog id>`. */
        const val GRANT_PREFIX = "share:"

        /** What a share to every workspace is said to be with, in an audit line and a refusal. */
        const val EVERY_WORKSPACE = "every workspace"
    }
}

class ShareToItselfException : RuntimeException("A workspace cannot share with itself")

class SharedComponentNotFoundException(val id: Long) : RuntimeException("There is nothing with id $id to share here")

class ShareExistsException(val component: String, val workspace: String) :
    RuntimeException("$component is already shared with $workspace"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("component" to component, "workspace" to workspace)
}
