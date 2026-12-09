package io.mszymanski.orknux.server.integration

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.McpServerRepository
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.transfer.IntegrationTemplateAPI
import io.mszymanski.orknux.server.transfer.WorkspaceDuplicator
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * A connection's custom header reading a workspace variable - a secret or a
 * plain value - rather than holding what was typed: stored by id with nothing
 * in the value column, shown by the variable's name and never its value, read
 * afresh each time a request is built, and holding the variable in place - on a
 * connection and an MCP server alike, and carried through a file by the
 * variable's catalog and name.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ConnectionHeaderVariablesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val credentials: ConnectionCredentials,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mcpServers: McpServerRepository,
    @Autowired val transfer: IntegrationTemplateAPI,
    @Autowired val duplicator: WorkspaceDuplicator,
) {

    private var workspaceId = 0L
    private var otherWorkspace = 0L
    private var key = 0L
    private var tenant = 0L
    private var elsewhere = 0L

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "headers")).id)
        otherWorkspace = requireNotNull(workspaces.save(Workspace(name = "headers-other")).id)
        val vault = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Vault")).id)
        val theirs = requireNotNull(catalogs.save(VariableCatalog(workspaceId = otherWorkspace, name = "Vault")).id)
        key = requireNotNull(
            variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = vault, name = "API_KEY", kind = VariableKind.SECRET, value = "key-1")).id,
        )
        tenant = requireNotNull(
            variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = vault, name = "TENANT", kind = VariableKind.VALUE, value = "acme")).id,
        )
        elsewhere = requireNotNull(
            variables.save(WorkspaceVariable(workspaceId = otherWorkspace, catalogId = theirs, name = "THEIRS", kind = VariableKind.SECRET, value = "no")).id,
        )
    }

    @AfterEach
    fun clean() {
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId || it.workspaceId == otherWorkspace })
        mcpServers.deleteAll(mcpServers.findAll().filter { it.workspaceId == workspaceId || it.workspaceId == otherWorkspace })
        variables.deleteAll()
        catalogs.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll(workspaces.findAll().filter { it.name.startsWith("headers") })
    }

    private fun create(headers: List<Map<String, Any?>>) = graphQlTester.document(
        """mutation(${'$'}input: CreateWorkspaceConnectionInput!) {
             createWorkspaceConnection(input: ${'$'}input) { id headers { name value variableId variableName } } }""",
    ).variable(
        "input",
        mapOf("workspaceId" to workspaceId, "name" to "Billing", "type" to "HTTP", "url" to "https://billing.invalid", "headers" to headers),
    ).execute()

    private fun sent(id: Long): Map<String, String> =
        credentials.target(requireNotNull(connections.findByIdOrNull(id))).requestHeaders().toMap()

    @Test
    fun `a header reads a secret or a value, is shown by name, and is read afresh on every request`() {
        val made = create(
            listOf(
                mapOf("name" to "X-Api-Key", "value" to "", "variableId" to key.toString()),
                mapOf("name" to "X-Tenant", "value" to "", "variableId" to tenant.toString()),
                mapOf("name" to "X-Plain", "value" to "typed"),
            ),
        )
        val id = made.path("createWorkspaceConnection.id").entity(Long::class.java).get()
        made.path("createWorkspaceConnection.headers[0].value").entity(String::class.java).isEqualTo("")
        made.path("createWorkspaceConnection.headers[0].variableName").entity(String::class.java).isEqualTo("API_KEY")
        made.path("createWorkspaceConnection.headers[1].variableName").entity(String::class.java).isEqualTo("TENANT")
        made.path("createWorkspaceConnection.headers[2].value").entity(String::class.java).isEqualTo("typed")
        made.path("createWorkspaceConnection.headers[2].variableId").valueIsNull()

        assertThat(sent(id)).containsEntry("X-Api-Key", "key-1").containsEntry("X-Tenant", "acme").containsEntry("X-Plain", "typed")
        // Nothing of the variable's in the row itself.
        assertThat(connections.findByIdOrNull(id)!!.headers.map { it.value }).containsExactly("", "", "typed")

        // Rotated in one place, sent everywhere, without saving the connection again.
        variables.save(variables.findByIdOrNull(key)!!.apply { value = "key-2" })
        assertThat(sent(id)).containsEntry("X-Api-Key", "key-2")
    }

    @Test
    fun `a header that is both, or reads another workspace's variable, is refused`() {
        create(listOf(mapOf("name" to "X-Api-Key", "value" to "typed", "variableId" to key.toString())))
            .errors().expect { it.message.orEmpty().contains("not both") }
        create(listOf(mapOf("name" to "X-Api-Key", "value" to "", "variableId" to elsewhere.toString())))
            .errors().expect { it.message.orEmpty().contains("No workspace variable") }
        assertThat(connections.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
    }

    @Test
    fun `a variable a header reads cannot be deleted, and a variable gone leaves the header out`() {
        val id = create(listOf(mapOf("name" to "X-Api-Key", "value" to "", "variableId" to key.toString())))
            .path("createWorkspaceConnection.id").entity(Long::class.java).get()
        graphQlTester.document("mutation { deleteVariable(id: $key) }").execute()
            .errors().expect { it.message.orEmpty().contains("the connection Billing") }
        assertThat(variables.findByIdOrNull(key)).isNotNull()

        // Gone behind the application's back - a restore - the header is left out rather than sent empty.
        variables.deleteById(key)
        assertThat(sent(id)).doesNotContainKey("X-Api-Key")
        graphQlTester.document("query { workspaceConnection(id: $id) { headers { variableId variableName } } }").execute()
            .path("workspaceConnection.headers[0].variableId").entity(String::class.java).isEqualTo(key.toString())
            .path("workspaceConnection.headers[0].variableName").valueIsNull()
    }

    @Test
    fun `an MCP server's header reads a variable the same way`() {
        val made = graphQlTester.document(
            """mutation(${'$'}input: CreateMcpServerInput!) { createMcpServer(input: ${'$'}input) { id headers { name value variableId variableName } } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "wiki", "address" to "https://wiki.invalid/mcp",
                "headers" to listOf(mapOf("name" to "X-Api-Key", "value" to "", "variableId" to key.toString()), mapOf("name" to "X-Plain", "value" to "p")),
            ),
        ).execute()
        val id = made.path("createMcpServer.id").entity(Long::class.java).get()
        made.path("createMcpServer.headers[*].name").entityList(String::class.java).containsExactly("X-Api-Key", "X-Plain")
        made.path("createMcpServer.headers[0].variableName").entity(String::class.java).isEqualTo("API_KEY")
        made.path("createMcpServer.headers[0].value").entity(String::class.java).isEqualTo("")

        val server = requireNotNull(mcpServers.findByIdOrNull(id))
        assertThat(credentials.target(server).requestHeaders().toMap()).containsEntry("X-Api-Key", "key-1").containsEntry("X-Plain", "p")
        assertThat(server.headers.map { it.value }).containsExactly("", "p")

        graphQlTester.document("mutation { deleteVariable(id: $key) }").execute()
            .errors().expect { it.message.orEmpty().contains("the MCP server wiki") }
        create(listOf(mapOf("name" to "X-Api-Key", "value" to "", "variableId" to elsewhere.toString())))
            .errors().expect { it.message.orEmpty().contains("No workspace variable") }
    }

    @Test
    fun `a file names the variable a header reads, and an import points it at its own of that name`() {
        val id = create(listOf(mapOf("name" to "X-Tenant", "value" to "", "variableId" to tenant.toString())))
            .path("createWorkspaceConnection.id").entity(Long::class.java).get()
        val file = String(requireNotNull(transfer.exportConnection(workspaceId, id).body))
        assertThat(file).contains("\"catalog\" : \"Vault\"", "\"name\" : \"TENANT\"").doesNotContain("acme")
        /*
         * A workspace file carries its variables whole since the export chose
         * its parts, so TENANT's own value is in it, as the variable's - but a
         * secret never is, in clear, and the header still names the variable
         * rather than holding a value of its own.
         */
        val workspaceFile = duplicator.export(workspaceId)
        assertThat(workspaceFile).contains("\"catalog\" : \"Vault\"", "\"name\" : \"TENANT\"").doesNotContain("key-1")
        assertThat(workspaceFile.substringAfter("\"connections\"").substringBefore("\"variableCatalogs\"")).doesNotContain("acme")

        fun import() = graphQlTester.document(
            """mutation(${'$'}content: String!) { importIntegrations(workspaceId: $otherWorkspace, content: ${'$'}content) {
                 connections needsCredential { name } } }""",
        ).variable("content", file).execute()

        // A workspace without a TENANT in its Vault: the header arrives empty, and the connection is said to need it.
        import().path("importIntegrations.needsCredential[*].name").entityList(String::class.java).containsExactly("Billing")
        val bare = requireNotNull(connections.findByWorkspaceIdAndName(otherWorkspace, "Billing"))
        assertThat(bare.headers.single().variableId).isNull()
        connections.delete(bare)

        // One with its own: pointed at it, and sends its value, not the exporter's.
        val theirs = requireNotNull(catalogs.findByWorkspaceIdAndName(otherWorkspace, "Vault")).id!!
        val own = variables.save(WorkspaceVariable(workspaceId = otherWorkspace, catalogId = theirs, name = "TENANT", kind = VariableKind.VALUE, value = "globex")).id
        import().path("importIntegrations.needsCredential").entityList(Any::class.java).hasSize(0)
        val pointed = requireNotNull(connections.findByWorkspaceIdAndName(otherWorkspace, "Billing"))
        assertThat(pointed.headers.single().variableId).isEqualTo(own)
        assertThat(sent(requireNotNull(pointed.id))).containsEntry("X-Tenant", "globex")
    }
}
