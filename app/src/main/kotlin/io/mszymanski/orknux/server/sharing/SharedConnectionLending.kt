package io.mszymanski.orknux.server.sharing

import io.mszymanski.orknux.connector.connection.ConnectionLending
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Component

/**
 * The connection module's question, answered from sharing: whether a call made
 * on behalf of a workspace may go through a connection another workspace owns.
 * Yes while that workspace lends it - to this one or to every workspace - and
 * no the moment it stops.
 */
@Component
class SharedConnectionLending(@param:Lazy private val sharing: WorkspaceSharing) : ConnectionLending {
    override fun lentTo(workspaceId: Long, connectionId: Long): Boolean =
        sharing.isLentTo(workspaceId, ShareKind.CONNECTION, connectionId)
}
