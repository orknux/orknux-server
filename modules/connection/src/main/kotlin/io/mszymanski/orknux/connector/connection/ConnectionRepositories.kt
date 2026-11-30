package io.mszymanski.orknux.connector.connection

import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.repository.JpaRepository

interface ConnectionRepository : JpaRepository<Connection, Long> {

    fun findByName(name: String): Connection?

    override fun findAll(pageable: Pageable): Page<Connection>
}

interface WorkspaceConnectionRepository : JpaRepository<WorkspaceConnection, Long> {

    fun findByWorkspaceId(workspaceId: Long, sort: Sort): List<WorkspaceConnection>

    fun findByWorkspaceIdAndName(workspaceId: Long, name: String): WorkspaceConnection?

    fun findByConnectionId(connectionId: Long): List<WorkspaceConnection>

    /** Every workspace's connection to one kind of service, for the listeners. */
    fun findByType(type: ConnectionType): List<WorkspaceConnection>

    /** What is asked before a variable is deleted: which connections read it. */
    fun findByWorkspaceIdAndSecretVariableId(workspaceId: Long, secretVariableId: Long): List<WorkspaceConnection>

    /** And the same for the second credential, which chooses for itself. */
    fun findByWorkspaceIdAndAppTokenVariableId(workspaceId: Long, appTokenVariableId: Long): List<WorkspaceConnection>

    /** And the third, the user token search runs on. */
    fun findByWorkspaceIdAndUserTokenVariableId(workspaceId: Long, userTokenVariableId: Long): List<WorkspaceConnection>

    /** And the fourth, a client certificate's private key. */
    fun findByWorkspaceIdAndClientKeyVariableId(workspaceId: Long, clientKeyVariableId: Long): List<WorkspaceConnection>

    /** And the passphrase of that key. */
    fun findByWorkspaceIdAndClientKeyPasswordVariableId(workspaceId: Long, clientKeyPasswordVariableId: Long): List<WorkspaceConnection>

    /** And the client certificate itself, which may be read from one too. */
    fun findByWorkspaceIdAndClientCertificateVariableId(workspaceId: Long, clientCertificateVariableId: Long): List<WorkspaceConnection>

    fun deleteByWorkspaceId(workspaceId: Long): Long
}

interface McpServerRepository : JpaRepository<McpServer, Long> {

    fun findByWorkspaceId(workspaceId: Long, sort: Sort): List<McpServer>

    fun findByWorkspaceIdAndName(workspaceId: Long, name: String): McpServer?

    /** What is asked before a variable is deleted: which servers read it. */
    fun findByWorkspaceIdAndSecretVariableId(workspaceId: Long, secretVariableId: Long): List<McpServer>

    fun deleteByWorkspaceId(workspaceId: Long): Long
}
