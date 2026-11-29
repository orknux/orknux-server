package io.mszymanski.orknux.connector.connection

import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

/**
 * Whether a workspace may use a connection another workspace lends it.
 *
 * Declared here and answered by the app, which owns sharing: this module holds
 * connections and knows nothing of who lends what, and may not depend on the
 * app to find out - the same arrangement as `WorkspaceDirectory`.
 */
fun interface ConnectionLending {
    fun lentTo(workspaceId: Long, connectionId: Long): Boolean
}

/**
 * The one check every call through a connection makes on whose behalf it runs.
 *
 * A call made `on` a workspace may use that workspace's own connections and
 * the ones another workspace lends it now; anything else is answered as though
 * the connection were not there. One place, so a lent connection that works for
 * a Slack message also works for a search, a reaction, a mail and a Kafka read.
 * Where no app answers - a test of this module alone - only own connections
 * pass, which is what was true before anything could be lent.
 */
@Component
class ConnectionReach(private val lending: ObjectProvider<ConnectionLending>) {

    fun allows(on: Long?, connection: WorkspaceConnection): Boolean {
        if (on == null || connection.workspaceId == on) return true
        val id = connection.id ?: return false
        return lending.ifAvailable?.lentTo(on, id) ?: false
    }

    companion object {
        /** For a class built by hand in a test: own connections only, as with nothing lent. */
        fun ownOnly(): ConnectionReach =
            ConnectionReach(org.springframework.beans.factory.support.StaticListableBeanFactory().getBeanProvider(ConnectionLending::class.java))
    }
}
