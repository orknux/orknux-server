package io.mszymanski.orknux.server.integration

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.GithubAppTokens
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.ConnectionRequests
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.VariableType
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.ObjectMapper
import javax.sql.DataSource

/**
 * A connection that signs in as a GitHub App (#79), end to end through the
 * Integrations mutations: saved with its App id, installation and private key -
 * the key encrypted like every credential, or read from a workspace secret -
 * tested by minting a token, and used by an agent's HTTP call with the minted
 * token on it and never the key. The stub stands where api.github.com does.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GithubAppConnectionTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val credentials: ConnectionCredentials,
    @Autowired val tokens: GithubAppTokens,
    @Autowired val requests: ConnectionRequests,
    @Autowired val agents: AgentRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val dataSource: DataSource,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun seed() {
        github.seen.clear()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "github-app-${System.nanoTime()}")).id)
    }

    @AfterEach
    fun clean() {
        agents.deleteAll(agents.findAll().filter { it.workspaceId == workspaceId })
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId })
        variables.deleteAll(variables.findAll().filter { it.workspaceId == workspaceId })
        catalogs.deleteAll(catalogs.findAll().filter { it.workspaceId == workspaceId })
        workspaces.deleteById(workspaceId)
    }

    private fun create(extra: Map<String, Any?>): Map<String, Any?> = graphQlTester.document(
        """mutation(${'$'}input: CreateWorkspaceConnectionInput!) {
             createWorkspaceConnection(input: ${'$'}input) { id authType clientId installationId secretSet secretVariableName status } }""",
    ).variable(
        "input",
        mapOf(
            "workspaceId" to workspaceId, "name" to "GitHub as an App", "type" to "HTTP", "url" to "https://api.github.com",
            "authType" to "GITHUB_APP", "clientId" to StubGithubApi.APP_ID, "installationId" to StubGithubApi.INSTALLATION,
        ) + extra,
    ).execute().path("createWorkspaceConnection").entity(Map::class.java).get().let {
        @Suppress("UNCHECKED_CAST")
        it as Map<String, Any?>
    }

    @Test
    fun `an App connection is saved with its ids, its key encrypted, and reported configured`() {
        val made = create(mapOf("secret" to github.privateKeyPem()))
        assertThat(made["authType"]).isEqualTo("GITHUB_APP")
        assertThat(made["clientId"]).isEqualTo(StubGithubApi.APP_ID)
        assertThat(made["installationId"]).isEqualTo(StubGithubApi.INSTALLATION)
        assertThat(made["secretSet"]).isEqualTo(true)
        assertThat(made["status"]).isNotEqualTo("NOT_CONFIGURED")
        // What the column holds is the envelope, not the key.
        val stored = JdbcTemplate(dataSource).queryForObject(
            "SELECT secret FROM workspace_connection WHERE id = ?", String::class.java, (made["id"] as String).toLong(),
        )
        assertThat(stored).startsWith("orkx1:").doesNotContain("PRIVATE KEY")
    }

    @Test
    fun `without the installation it is not configured`() {
        val made = create(mapOf("secret" to github.privateKeyPem(), "installationId" to null))
        assertThat(made["status"]).isEqualTo("NOT_CONFIGURED")
    }

    @Test
    fun `Test mints a token and names the account, and a key that is not the App's is refused in words`() {
        val good = graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { testNewWorkspaceConnection(input: ${'$'}input) { status message } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "draft", "type" to "HTTP", "url" to "https://api.github.com",
                "authType" to "GITHUB_APP", "clientId" to StubGithubApi.APP_ID, "installationId" to StubGithubApi.INSTALLATION,
                "secret" to github.privateKeyPem(),
            ),
        ).execute().path("testNewWorkspaceConnection").entity(Map::class.java).get()
        assertThat(good["status"]).isEqualTo("CONNECTED")
        assertThat(good["message"] as String).contains("installation ${StubGithubApi.INSTALLATION}", "on ${StubGithubApi.ACCOUNT}")

        val other = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val id = (create(mapOf("secret" to github.privateKeyPem(other)))["id"] as String).toLong()
        val bad = graphQlTester.document("""mutation { testWorkspaceConnection(id: $id) { status lastCheckMessage } }""")
            .execute().path("testWorkspaceConnection").entity(Map::class.java).get()
        assertThat(bad["status"]).isEqualTo("FAILED")
        assertThat(bad["lastCheckMessage"] as String).contains("did not accept the App's JWT (401)")
    }

    @Test
    fun `the key may be a workspace secret, read when a token is minted`() {
        val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "GitHub")).id)
        val variable = requireNotNull(
            variables.save(
                WorkspaceVariable(
                    workspaceId = workspaceId, catalogId = catalog, name = "APP_KEY",
                    type = VariableType.STRING, kind = VariableKind.SECRET, value = github.privateKeyPem(),
                ),
            ).id,
        )
        val made = create(mapOf("secretVariableId" to variable))
        assertThat(made["secretVariableName"]).isEqualTo("APP_KEY")
        val row = connections.findById((made["id"] as String).toLong()).get()
        assertThat(credentials.installationToken(row).value).startsWith(StubGithubApi.TOKEN_PREFIX)
    }

    @Test
    fun `an agent's HTTP call through the connection carries the minted token, never the key, and reuses it`() {
        val id = (create(mapOf("secret" to github.privateKeyPem(), "agentHttpPaths" to true)))["id"] as String
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "Reader", type = AgentType.LLM).apply { connections = mutableListOf(id.toLong()) })
        val before = github.minted.get()

        fun prepared(): String {
            val ready = requests.prepare(agent, "http_get", """{"connection":"$id","path":"/repos/owner/repo"}""")
            assertThat(ready).isInstanceOf(ConnectionRequests.Prepared.Ready::class.java)
            return (ready as ConnectionRequests.Prepared.Ready).arguments
        }
        val first = mapper.readTree(prepared())
        val authorization = first.path("headers").path("Authorization").asString()
        assertThat(authorization).startsWith("Bearer ${StubGithubApi.TOKEN_PREFIX}")
        assertThat(first.toString()).doesNotContain("PRIVATE KEY")
        // The second call is sent with the same token: one mint, not one per request.
        assertThat(mapper.readTree(prepared()).path("headers").path("Authorization").asString()).isEqualTo(authorization)
        assertThat(github.minted.get() - before).isEqualTo(1)
    }

    @Test
    fun `a private key is never kept as a bearer token, nor a token as a private key`() {
        fun signIn(id: Any?, input: String) = graphQlTester
            .document("""mutation { updateWorkspaceConnection(id: $id, input: { $input }) { authType secretSet } }""")
            .execute().path("updateWorkspaceConnection").entity(Map::class.java).get()

        val id = create(mapOf("secret" to github.privateKeyPem()))["id"]
        // Saved as an App again with nothing typed, the key stays; as a bearer token it would be sent to the far end.
        assertThat(signIn(id, "authType: GITHUB_APP")["secretSet"]).isEqualTo(true)
        assertThat(signIn(id, "authType: BEARER_TOKEN")["secretSet"]).isEqualTo(false)
        assertThat(signIn(id, """secret: "ghp_a_token" """)["secretSet"]).isEqualTo(true)
        assertThat(signIn(id, "authType: GITHUB_APP")["secretSet"]).isEqualTo(false)
        // A credential given with the change is the new one's, and is kept.
        assertThat(signIn(id, """authType: BEARER_TOKEN, secret: "ghp_another" """)["secretSet"]).isEqualTo(true)
    }

    @Test
    fun `an MCP server cannot be told to sign in as a GitHub App`() {
        graphQlTester.document(
            """mutation { createMcpServer(input: { workspaceId: $workspaceId, name: "x", address: "https://mcp.invalid", authType: GITHUB_APP }) { id } }""",
        ).execute().errors().satisfy { errors ->
            assertThat(errors.map { it.message }).anyMatch { it.orEmpty().contains("a GitHub App is a connection's way of signing in") }
        }
    }

    companion object {
        val github = StubGithubApi()

        @JvmStatic
        @DynamicPropertySource
        fun api(registry: DynamicPropertyRegistry) {
            registry.add("orknux.github-app.api-url") { github.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = github.stop()
    }
}
