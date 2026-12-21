package io.mszymanski.orknux.server.integration

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Copying a connection, from its row on Integrations: the same service on
 * another account or address, so the copy carries everything but the name and
 * the last check - its credentials included, its own or the workspace
 * variables it reads.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ConnectionDuplicateTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val credentials: ConnectionCredentials,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "connection-copied-${System.nanoTime()}")).id)
    }

    private fun id(document: String, path: String): Long =
        graphQlTester.document(document).execute().errors().verify().path(path).entity(Long::class.java).get()

    private fun duplicate(id: Long): Long =
        id("""mutation { duplicateWorkspaceConnection(id: $id) { id } }""", "duplicateWorkspaceConnection.id")

    @Test
    fun `a copy is named beside it and carries its settings and both its tokens`() {
        val original = id(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Slack ops", description: "the ops team",
                 type: SLACK, url: "https://slack.com/api", secret: "xoxb-own", appToken: "xapp-own" }) { id } }""",
            "createWorkspaceConnection.id",
        )

        val first = connections.findById(duplicate(original)).orElseThrow()
        val second = connections.findById(duplicate(original)).orElseThrow()

        assertThat(first.name).isEqualTo("Slack ops (copy)")
        assertThat(second.name).describedAs("past the names taken").isEqualTo("Slack ops (copy 2)")
        assertThat(first.workspaceId).isEqualTo(workspaceId)
        assertThat(first.type.name).isEqualTo("SLACK")
        assertThat(first.description).isEqualTo("the ops team")
        assertThat(credentials.secretOf(first).credential).isEqualTo("xoxb-own")
        assertThat(first.appToken).isEqualTo("xapp-own")
        assertThat(first.lastCheckedAt).isNull()
        assertThat(audit.findAll().map { it.message }).contains("Connection Slack ops copied as Slack ops (copy)")
    }

    @Test
    fun `a connection reading a workspace secret is copied reading the same one`() {
        val catalog = id("""mutation { createVariableCatalog(workspaceId: $workspaceId, name: "Keys") { id } }""", "createVariableCatalog.id")
        val token = id(
            """mutation { createVariable(input: { workspaceId: $workspaceId, catalogId: $catalog, name: "slack_bot",
                 type: STRING, kind: SECRET, value: "xoxb-shared" }) { id } }""",
            "createVariable.id",
        )
        val original = id(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Slack shared",
                 type: SLACK, url: "https://slack.com/api", secretVariableId: $token }) { id } }""",
            "createWorkspaceConnection.id",
        )

        val copy = connections.findById(duplicate(original)).orElseThrow()

        assertThat(copy.secretVariableId).isEqualTo(token)
        assertThat(copy.secret).isNull()
        assertThat(credentials.secretOf(copy).credential).isEqualTo("xoxb-shared")
    }

    /**
     * Every field of a connection is decided on: copied, or left on purpose. A
     * field added to [WorkspaceConnection] and not listed here fails until
     * somebody decides whether a copy carries it.
     */
    @Test
    fun `every field of a connection is either copied or left on purpose`() {
        val fields = WorkspaceConnection::class.java.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic && !it.name.startsWith("$") }
            .map { it.name }.toSet()
        val copied = setOf(
            "workspaceId", "name", "type", "url", "description", "grantNewAgents", "agentHttpPaths", "agentHttpMethods",
            "pluginType", "preset", "authType", "smtpPort", "smtpUsername", "smtpFrom", "smtpSecurity", "mailFolder", "clientId", "tenantId", "installationId",
            "headers", "pluginFields", "secret", "secretVariableId", "appToken", "appTokenVariableId", "userToken",
            "userTokenVariableId", "clientCertificate", "clientCertificateVariableId", "clientKey", "clientKeyVariableId",
            "clientKeyPassword", "clientKeyPasswordVariableId",
        )
        // Its own row; an inherited one is copied as the workspace's own, its address written in; the copy is not checked yet.
        val left = setOf("id", "connectionId", "urlOverride", "lastCheckStatus", "lastCheckMessage", "lastCheckedAt")
        assertThat(fields - copied - left).describedAs("fields of WorkspaceConnection the copy has not decided on").isEmpty()
    }
}
