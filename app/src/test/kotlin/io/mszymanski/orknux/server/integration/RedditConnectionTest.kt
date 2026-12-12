package io.mszymanski.orknux.server.integration

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.feed.WorkspaceReddit
import io.mszymanski.orknux.server.feed.WorkspaceRedditRepository
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.VariableType
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.core.io.ClassPathResource
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * A Reddit connection, against a stub Reddit standing at
 * ORKNUX_REDDIT_TOKEN_URL: its app given an application-only token.
 *
 * Feeds no longer read Reddit, but the connection type stays - a plugin's
 * preset may ask for one and a workspace may hold one - so what is pinned here
 * is the connection's own half: added with its secret as its own copy or a
 * workspace variable, its Test asking Reddit for a token and saying a wrong
 * secret in words; and the move of a workspace's Reddit app into a connection
 * (V718 / SQLite V397), run again on rows of its own, which an installation
 * from before it still goes through on upgrade.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RedditConnectionTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val apps: WorkspaceRedditRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val dataSource: DataSource,
) {

    private var workspaceId = 0L
    private val jdbc by lazy { JdbcTemplate(dataSource) }

    /** Each test its own app, so a token one keeps does not carry into the next. */
    private val clientId get() = "app-$workspaceId"

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "reddit-connection-${System.nanoTime()}")).id)
        tokensGiven.clear()
    }

    @AfterEach
    fun tearDown() = forget(workspaceId)

    private fun forget(id: Long) {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(id))
        apps.findById(id).ifPresent { apps.delete(it) }
        connections.deleteAll(connections.findAll().filter { it.workspaceId == id })
        variables.deleteAll(variables.findAll().filter { it.workspaceId == id })
        catalogs.deleteAll(catalogs.findAll().filter { it.workspaceId == id })
        workspaces.deleteById(id)
    }

    /** Adds a Reddit connection through Integrations' own mutation; its id. */
    private fun addConnection(name: String = "Reddit", id: String = clientId, secret: String? = "s3cret", variable: Long? = null): String =
        graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) {
                 createWorkspaceConnection(input: ${'$'}input) { id type url clientId status secretSet secretVariableName } }""",
        ).variable(
            "input",
            mapOf("workspaceId" to workspaceId, "name" to name, "type" to "REDDIT", "clientId" to id) +
                (if (variable != null) mapOf("secretVariableId" to variable) else mapOf("secret" to secret)),
        ).execute()
            .path("createWorkspaceConnection.type").entity(String::class.java).isEqualTo("REDDIT")
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("https://oauth.reddit.com")
            .path("createWorkspaceConnection.clientId").entity(String::class.java).isEqualTo(id)
            .path("createWorkspaceConnection.id").entity(String::class.java).get()

    private fun messages() = audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }

    @Test
    fun `a Reddit connection's Test asks Reddit for a token, and says a wrong secret in words`() {
        val id = addConnection()
        assertThat(messages()).contains("Connection Reddit added")
        graphQlTester.document("""mutation { testWorkspaceConnection(id: $id) { status lastCheckMessage } }""").execute()
            .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")
            .path("testWorkspaceConnection.lastCheckMessage").entity(String::class.java).isEqualTo("Reddit gave the app $clientId a token")
        assertThat(tokensGiven[clientId]).isEqualTo(1)

        graphQlTester.document(
            """mutation { testEditedWorkspaceConnection(id: $id, input: { secret: "wrong" }) { status message } }""",
        ).execute()
            .path("testEditedWorkspaceConnection.status").entity(String::class.java).isEqualTo("FAILED")
            .path("testEditedWorkspaceConnection.message").entity(String::class.java).isEqualTo("Reddit refused the app's client id and secret (401)")

        // Without a client id there is nothing to ask with, which the list says before anybody tests it.
        graphQlTester.document("""mutation { updateWorkspaceConnection(id: $id, input: { clientId: "" }) { status clientId } }""").execute()
            .path("updateWorkspaceConnection.status").entity(String::class.java).isEqualTo("NOT_CONFIGURED")
            .path("updateWorkspaceConnection.clientId").valueIsNull()
    }

    @Test
    fun `the secret can be a workspace variable, and Test reads it`() {
        val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Keys")).id)
        val secret = requireNotNull(
            variables.save(
                WorkspaceVariable(workspaceId = workspaceId, catalogId = catalog, name = "REDDIT_SECRET", type = VariableType.STRING, kind = VariableKind.SECRET, value = "s3cret"),
            ).id,
        )
        val id = addConnection(secret = null, variable = secret)
        val held = connections.findAll().single { it.workspaceId == workspaceId }
        assertThat(held.secret).isNull()
        assertThat(held.secretVariableId).isEqualTo(secret)
        graphQlTester.document("""mutation { testWorkspaceConnection(id: $id) { status } }""").execute()
            .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")
    }

    @Test
    fun `a workspace's Reddit app is moved into a Reddit connection, and its sources point at it`() {
        // As 0.x left it: the app in workspace_reddit, encrypted by its converter, and a source naming no connection.
        apps.save(WorkspaceReddit(workspaceId = workspaceId, clientId = clientId, clientSecret = "s3cret"))
        connections.save(WorkspaceConnection(workspaceId = workspaceId, name = "Reddit", type = ConnectionType.HTTP, url = "http://example.invalid"))
        val source = redditSource(workspaceId, "r/LocalLLaMA")
        // Another workspace's, with its secret in a variable, to see the reference carried and each source find its own.
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "reddit-elsewhere-${System.nanoTime()}")).id)
        try {
            val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = elsewhere, name = "Keys")).id)
            val variable = requireNotNull(
                variables.save(
                    WorkspaceVariable(workspaceId = elsewhere, catalogId = catalog, name = "FAR_SECRET", type = VariableType.STRING, kind = VariableKind.SECRET, value = "s3cret"),
                ).id,
            )
            apps.save(WorkspaceReddit(workspaceId = elsewhere, clientId = "far", clientSecretVariableId = variable))
            val theirs = redditSource(elsewhere, "r/far")

            move(setOf(workspaceId, elsewhere))
            move(setOf(workspaceId, elsewhere))

            val moved = connections.findAll().filter { it.workspaceId == workspaceId && it.type == ConnectionType.REDDIT }
            assertThat(moved).hasSize(1)
            // "Reddit" was taken by the HTTP connection.
            assertThat(moved.single().name).isEqualTo("Reddit app")
            assertThat(moved.single().clientId).isEqualTo(clientId)
            assertThat(connectionOf(source)).isEqualTo(moved.single().id)
            // The ciphertext was copied as it was stored, and opens: Reddit gives the app a token.
            graphQlTester.document("""mutation { testWorkspaceConnection(id: ${moved.single().id}) { status } }""").execute()
                .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")

            val far = connections.findAll().single { it.workspaceId == elsewhere }
            assertThat(far.name).isEqualTo("Reddit")
            assertThat(far.secret).isNull()
            assertThat(far.secretVariableId).isEqualTo(variable)
            assertThat(connectionOf(theirs)).isEqualTo(far.id)
        } finally {
            forget(elsewhere)
        }
    }

    /** A Reddit feed source as an older server wrote it - the entity no longer maps what it read, so it is written by hand. */
    private fun redditSource(workspace: Long, target: String): Long {
        jdbc.update(
            "INSERT INTO feed_source (workspace_id, kind, name, reddit_target, created_by) VALUES (?, 'REDDIT', ?, ?, 'alice')",
            workspace, target, target,
        )
        return jdbc.queryForObject("SELECT max(id) FROM feed_source WHERE workspace_id = ?", Long::class.java, workspace)!!
    }

    private fun connectionOf(source: Long): Long? =
        jdbc.queryForObject("SELECT connection_id FROM feed_source WHERE id = ?", Long::class.javaObjectType, source)

    /**
     * The move migration, run again as Flyway ran it: the engine's own file,
     * read off the classpath. Other tests' apps are cleared first, so only this
     * test's rows are moved.
     */
    private fun move(keep: Set<Long>) {
        apps.deleteAll(apps.findAll().filter { it.workspaceId !in keep })
        val sqlite = dataSource.connection.use { it.metaData.databaseProductName.contains("SQLite", ignoreCase = true) }
        val script = if (sqlite) "db/migration/sqlite/V397__reddit_connection_data.sql" else "db/migration/postgresql/V718__reddit_connection_data.sql"
        ResourceDatabasePopulator(ClassPathResource(script)).execute(dataSource)
    }

    companion object {
        private val tokensGiven = ConcurrentHashMap<String, Int>()

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                fun reply(exchange: HttpExchange, status: Int, body: String) {
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                    exchange.close()
                }
                createContext("/api/v1/access_token") { exchange ->
                    val basic = exchange.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Basic ")
                    val (id, secret) = String(Base64.getDecoder().decode(basic)).split(":", limit = 2)
                    val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    if (secret != "s3cret" || body != "grant_type=client_credentials") {
                        reply(exchange, 401, """{"error":"unauthorized"}""")
                        return@createContext
                    }
                    val given = tokensGiven.merge(id, 1, Int::plus)!!
                    reply(exchange, 200, """{"access_token":"tok-$id-$given","token_type":"bearer","expires_in":3600,"scope":"*"}""")
                }
                start()
            }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)

        @JvmStatic
        @DynamicPropertySource
        fun reddit(registry: DynamicPropertyRegistry) {
            registry.add("orknux.reddit.token-url") { "http://${stub.address.hostString}:${stub.address.port}/api/v1/access_token" }
            registry.add("orknux.reddit.api-url") { "http://${stub.address.hostString}:${stub.address.port}" }
        }
    }
}
