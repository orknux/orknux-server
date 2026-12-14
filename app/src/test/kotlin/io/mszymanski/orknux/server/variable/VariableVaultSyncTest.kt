package io.mszymanski.orknux.server.variable

import com.sun.net.httpserver.HttpServer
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
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * A variable catalog kept in step with a HashiCorp Vault KV secret.
 *
 * Asked for as "take secrets from Vault and synchronise them into Orknux
 * secrets". What is pinned: each key of the secret is one of the catalog's
 * secrets and follows Vault - added, changed, removed - while a variable
 * somebody made by hand is never touched; a synced variable is changed in
 * Vault rather than here; a Vault that refuses leaves the catalog as it was
 * and says why; and KV v1, KV v2, a namespace and an AppRole sign-in are all
 * spoken the way Vault speaks them.
 *
 * Vault is a local HTTP server answering Vault's own API shapes, which is the
 * part Spring Vault reads.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class VariableVaultSyncTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val sync: VariableVaultSync,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private lateinit var vault: HttpServer

    /** What the stand-in Vault holds, by the path it is read at, and what it was asked. */
    private val secrets = ConcurrentHashMap<String, Map<String, Any>>()
    private val seenTokens = mutableListOf<String?>()
    private val seenNamespaces = mutableListOf<String?>()
    private var token = "s.good-token"

    private var workspace = 0L

    @BeforeEach
    fun start() {
        vault = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        vault.createContext("/v1/") { exchange ->
            val path = exchange.requestURI.path.removePrefix("/v1/")
            val (status, body) = when {
                path == "auth/approle/login" -> {
                    val sent = mapper.readTree(exchange.requestBody.readAllBytes())
                    if (sent.path("role_id").asString() == "role-1" && sent.path("secret_id").asString() == "secret-1") {
                        200 to """{"auth":{"client_token":"s.from-approle","lease_duration":3600,"renewable":true,"policies":["default"]}}"""
                    } else {
                        400 to """{"errors":["invalid role or secret ID"]}"""
                    }
                }
                else -> {
                    val sent = exchange.requestHeaders.getFirst("X-Vault-Token")
                    seenTokens += sent
                    seenNamespaces += exchange.requestHeaders.getFirst("X-Vault-Namespace")
                    val held = secrets[path]
                    when {
                        sent != token && sent != "s.from-approle" -> 403 to """{"errors":["permission denied"]}"""
                        held == null -> 404 to """{"errors":[]}"""
                        path.contains("/data/") -> 200 to mapper.writeValueAsString(mapOf("data" to mapOf("data" to held, "metadata" to mapOf("version" to 1))))
                        else -> 200 to mapper.writeValueAsString(mapOf("data" to held, "lease_duration" to 0))
                    }
                }
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        vault.start()
        workspace = requireNotNull(workspaces.save(Workspace(name = "vault sync ${System.nanoTime()}")).id)
    }

    @AfterEach
    fun stop() = vault.stop(0)

    private fun address() = "http://${vault.address.hostString}:${vault.address.port}"

    private fun catalog(name: String) = graphQlTester.document(
        """mutation { createVariableCatalog(workspaceId: $workspace, name: "$name") { id } }""",
    ).execute().path("createVariableCatalog.id").entity(Long::class.java).get()

    private fun link(catalog: Long, fields: String) = graphQlTester.document(
        """mutation { setVariableCatalogVault(catalogId: $catalog, input: { address: "${address()}", $fields }) {
             syncedCount lastError lastSyncedAt secretSet authMethod } }""",
    ).execute()

    private fun held(catalog: Long) = variables.findByCatalogId(catalog).associateBy { it.name }

    @Test
    fun `each key of a KV v2 secret becomes a secret of the catalog, and follows Vault`() {
        secrets["secret/data/orknux/prod"] = mapOf("DB_PASSWORD" to "first", "api-key" to "k-1", "port" to 5432, "MANUAL" to "from-vault")
        val catalog = catalog("Production")
        graphQlTester.document(
            """mutation { createVariable(input: { workspaceId: $workspace, catalogId: $catalog, name: "MANUAL", type: STRING, kind: SECRET, value: "mine" }) { id } }""",
        ).execute()

        link(catalog, """path: "orknux/prod", authMethod: TOKEN, secret: "s.good-token" """)
            .path("setVariableCatalogVault.syncedCount").entity(Int::class.java).isEqualTo(3)
            .path("setVariableCatalogVault.secretSet").entity(Boolean::class.java).isEqualTo(true)
            .path("setVariableCatalogVault.lastError").entity(String::class.java).satisfies {
                assertThat(it).describedAs("a hand-made variable under Vault's name is kept, and the sync says so").contains("MANUAL").contains("made by hand")
            }

        val first = held(catalog)
        assertThat(first.keys).containsExactlyInAnyOrder("DB_PASSWORD", "api_key", "port", "MANUAL")
        assertThat(first.getValue("DB_PASSWORD").value).isEqualTo("first")
        assertThat(first.getValue("api_key").value).describedAs("named as a function can receive it").isEqualTo("k-1")
        assertThat(first.getValue("port").value).describedAs("a value that is not text is kept as its JSON").isEqualTo("5432")
        assertThat(first.getValue("DB_PASSWORD").kind).isEqualTo(VariableKind.SECRET)
        assertThat(first.getValue("DB_PASSWORD").syncedFrom).isEqualTo(SecretSource.VAULT)
        assertThat(first.getValue("MANUAL").value).describedAs("never touched").isEqualTo("mine")
        assertThat(first.getValue("MANUAL").syncedFrom).isNull()
        assertThat(seenTokens).contains("s.good-token")

        // Vault changes one, drops one and gains one; the next sync follows.
        secrets["secret/data/orknux/prod"] = mapOf("DB_PASSWORD" to "second", "api-key" to "k-1", "NEW_ONE" to "n")
        val outcome = sync.sync(catalog)
        assertThat(outcome.added).containsExactly("NEW_ONE")
        assertThat(outcome.changed).containsExactly("DB_PASSWORD")
        assertThat(outcome.removed).containsExactly("port")
        val second = held(catalog)
        assertThat(second.keys).containsExactlyInAnyOrder("DB_PASSWORD", "api_key", "NEW_ONE", "MANUAL")
        assertThat(second.getValue("DB_PASSWORD").value).isEqualTo("second")
        assertThat(audit.findAll().map { it.message }).anySatisfy {
            assertThat(it).contains("synced from Vault").contains("added NEW_ONE").contains("changed DB_PASSWORD").contains("removed port")
        }
        assertThat(audit.findAll().joinToString { it.message }).describedAs("no value reaches the log").doesNotContain("second")
    }

    @Test
    fun `a synced variable is changed in Vault, not here, and taking the link off hands it back`() {
        secrets["secret/data/app"] = mapOf("TOKEN" to "t")
        val catalog = catalog("App")
        link(catalog, """path: "app", authMethod: TOKEN, secret: "s.good-token" """).errors().verify()
        val id = requireNotNull(held(catalog).getValue("TOKEN").id)

        graphQlTester.document("""query { workspaceVariables(workspaceId: $workspace, catalogId: $catalog) { content { name syncedFrom } } }""")
            .execute().path("workspaceVariables.content[0].syncedFrom").entity(String::class.java).isEqualTo("VAULT")

        graphQlTester.document("""mutation { updateVariable(id: $id, input: { value: "changed here" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().extensions["code"]).isEqualTo("VariableSynced") }
        graphQlTester.document("""mutation { deleteVariable(id: $id) }""")
            .execute().errors().satisfy { assertThat(it.single().extensions["code"]).isEqualTo("VariableSynced") }
        // Its description is the workspace's own.
        graphQlTester.document("""mutation { updateVariable(id: $id, input: { description: "The deploy token" }) { description } }""")
            .execute().path("updateVariable.description").entity(String::class.java).isEqualTo("The deploy token")

        graphQlTester.document("""mutation { removeVariableCatalogVault(catalogId: $catalog) }""")
            .execute().path("removeVariableCatalogVault").entity(Boolean::class.java).isEqualTo(true)
        val after = held(catalog).getValue("TOKEN")
        assertThat(after.value).describedAs("kept, as the catalog's own").isEqualTo("t")
        assertThat(after.syncedFrom).isNull()
        graphQlTester.document("""mutation { updateVariable(id: $id, input: { value: "now mine" }) { id } }""").execute().errors().verify()
    }

    @Test
    fun `a Vault that refuses leaves the catalog as it was, and says why`() {
        secrets["secret/data/app"] = mapOf("TOKEN" to "t")
        val catalog = catalog("Refused")
        link(catalog, """path: "app", authMethod: TOKEN, secret: "s.good-token" """).errors().verify()

        token = "s.rotated"
        val outcome = sync.sync(catalog)
        assertThat(outcome.failure).contains("permission denied")
        assertThat(held(catalog).getValue("TOKEN").value).isEqualTo("t")
        graphQlTester.document("""query { variableCatalogs(workspaceId: $workspace) { name vault { lastError lastSyncedAt lastTriedAt } } }""")
            .execute().path("variableCatalogs[0].vault.lastError").entity(String::class.java).satisfies {
                assertThat(it).contains("permission denied")
            }
    }

    @Test
    fun `KV v1, a namespace and an AppRole sign-in are spoken as Vault speaks them`() {
        secrets["kv/team/app"] = mapOf("ONE" to "1")
        val catalog = catalog("Team")
        link(
            catalog,
            """namespace: "team-a", mount: "kv", path: "team/app", kvVersion: 1, authMethod: APPROLE, role: "role-1", secret: "secret-1" """,
        ).path("setVariableCatalogVault.syncedCount").entity(Int::class.java).isEqualTo(1)
            .path("setVariableCatalogVault.authMethod").entity(String::class.java).isEqualTo("APPROLE")

        assertThat(held(catalog).getValue("ONE").value).isEqualTo("1")
        assertThat(seenTokens.last()).describedAs("read with the token the AppRole sign-in gave").isEqualTo("s.from-approle")
        assertThat(seenNamespaces.last()).isEqualTo("team-a")
    }

    @Test
    fun `settings that cannot sign in are refused on the form`() {
        val catalog = catalog("Incomplete")
        link(catalog, """path: "app", authMethod: TOKEN""").errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("VariableVaultInvalid")
            assertThat(it.single().message).contains("token")
        }
        link(catalog, """path: "app", authMethod: KUBERNETES""").errors().satisfy {
            assertThat(it.single().message).contains("role")
        }
    }

    @Test
    fun `a Vault key is named as a function can receive it`() {
        assertThat(SyncedSecrets.nameFor("db-password")).isEqualTo("db_password")
        assertThat(SyncedSecrets.nameFor("1st")).isEqualTo("_1st")
        assertThat(SyncedSecrets.nameFor("---")).isNull()
        assertThat(SyncedSecrets.nameFor("a".repeat(80))).hasSize(64)
    }
}
