package io.mszymanski.orknux.server.variable

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.security.SecretVariables
import io.mszymanski.orknux.server.workspace.Workspace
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
import java.nio.file.Files
import java.nio.file.Path

/**
 * Sealed secrets: what a workspace the operator named reads from Vault or the
 * mounted files is used by Orknux and read by nobody.
 *
 * Asked for as "external secrets hidden from admins - transitive: in an
 * environment variable define which workspace hides secrets from admins, so
 * they cannot be seen even by that workspace's users; only Orknux itself can
 * use them, under the usual secret policies". What is pinned is every door a
 * value could leave by - Show, a copy of the workspace, a link taken off -
 * shut for a sealed secret and open for the same secret elsewhere; that
 * Orknux still reads it for use; and the two ways round it closed: the
 * server's own identity (its Kubernetes login, its mounted files) reaching a
 * workspace that is not sealed, and a stored token sent to a new address.
 */
@SpringBootTest(
    properties = [
        "orknux.sealed-secret-workspaces=sealed-space",
        "orknux.file-secrets.dir=target/sealed-secrets-test",
    ],
)
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SealedSecretsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val rules: FileSecretRuleRepository,
    @Autowired val forUse: SecretVariables,
    @Autowired val mapper: ObjectMapper,
) {

    private lateinit var vault: HttpServer
    private val root: Path = Path.of("target/sealed-secrets-test")
    private var sealed = 0L
    private var open = 0L

    @BeforeEach
    fun start() {
        vault = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        vault.createContext("/v1/") { exchange ->
            val body = if (exchange.requestHeaders.getFirst("X-Vault-Token") == "s.token") {
                200 to mapper.writeValueAsString(mapOf("data" to mapOf("data" to mapOf("DB_PASSWORD" to "s3cret"), "metadata" to emptyMap<String, Any>())))
            } else {
                403 to """{"errors":["permission denied"]}"""
            }
            val bytes = body.second.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(body.first, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        vault.start()
        workspaces.findAll().filter { it.name == "sealed-space" }.forEach { workspaces.delete(it) }
        sealed = requireNotNull(workspaces.save(Workspace(name = "sealed-space")).id)
        open = requireNotNull(workspaces.save(Workspace(name = "open-${System.nanoTime()}")).id)
        root.toFile().deleteRecursively()
        Files.createDirectories(root)
        rules.deleteAll()
    }

    @AfterEach
    fun stop() {
        vault.stop(0)
        root.toFile().deleteRecursively()
        rules.deleteAll()
    }

    private fun address() = "http://${vault.address.hostString}:${vault.address.port}"

    private fun catalog(workspace: Long, name: String) = graphQlTester.document(
        """mutation { createVariableCatalog(workspaceId: $workspace, name: "$name") { id } }""",
    ).execute().path("createVariableCatalog.id").entity(Long::class.java).get()

    private fun link(catalog: Long, fields: String = """authMethod: TOKEN, secret: "s.token" """, at: String = address()) = graphQlTester.document(
        """mutation { setVariableCatalogVault(catalogId: $catalog, input: { address: "$at", path: "app", $fields }) { syncedCount lastError } }""",
    ).execute()

    private fun only(catalog: Long) = variables.findByCatalogId(catalog).single()

    @Test
    fun `a sealed secret is shown to nobody, and Orknux still uses it`() {
        val inSealed = catalog(sealed, "Production")
        link(inSealed).errors().verify()
        val secret = only(inSealed)

        graphQlTester.document("""mutation { revealVariable(id: ${secret.id}) }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).describedAs("an administrator included").isEqualTo("VariableSealed")
        }
        graphQlTester.document("""query { workspaceVariables(workspaceId: $sealed, catalogId: $inSealed) { content { sealed syncedFrom value } } }""")
            .execute().path("workspaceVariables.content[0].sealed").entity(Boolean::class.java).isEqualTo(true)
        assertThat(forUse.find(sealed, requireNotNull(secret.id))?.value).describedAs("what a connection or a provider reads it through").isEqualTo("s3cret")

        graphQlTester.document("""mutation { revealVariableCatalogVaultSecret(catalogId: $inSealed) }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).describedAs("nor the token that reads them").isEqualTo("VariableSealed")
        }

        // The same secret in a workspace nobody sealed is a secret like any other, and so is its token.
        val inOpen = catalog(open, "Production")
        link(inOpen).errors().verify()
        graphQlTester.document("""mutation { revealVariable(id: ${only(inOpen).id}) }""")
            .execute().path("revealVariable").entity(String::class.java).isEqualTo("s3cret")
        graphQlTester.document("""mutation { revealVariableCatalogVaultSecret(catalogId: $inOpen) }""")
            .execute().path("revealVariableCatalogVaultSecret").entity(String::class.java).isEqualTo("s.token")
    }

    @Test
    fun `a copy of a sealed workspace carries the name and not the value, and a link taken off takes the secrets with it`() {
        val inSealed = catalog(sealed, "Production")
        link(inSealed).errors().verify()

        val copy = graphQlTester.document("""mutation { duplicateWorkspace(id: $sealed, name: "sealed-copy-${System.nanoTime()}") { workspace { id } } }""")
            .execute().path("duplicateWorkspace.workspace.id").entity(Long::class.java).get()
        val copied = variables.findByWorkspaceId(copy).single { it.name == "DB_PASSWORD" }
        assertThat(copied.value).describedAs("a copy is a workspace nobody sealed").isNull()

        graphQlTester.document("""mutation { removeVariableCatalogVault(catalogId: $inSealed) }""").execute().errors().verify()
        assertThat(variables.findByCatalogId(inSealed)).describedAs("handed back, it would be a secret anybody with the role could show").isEmpty()
    }

    @Test
    fun `the server's own identity reaches sealed workspaces only`() {
        link(catalog(open, "Kube"), """authMethod: KUBERNETES, role: "orknux" """).errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("VariableVaultInvalid")
            assertThat(it.single().message).contains("sealed workspaces only")
        }
        link(catalog(sealed, "Kube"), """authMethod: KUBERNETES, role: "orknux" """)
            .path("setVariableCatalogVault.lastError").entity(String::class.java).satisfies {
                assertThat(it).describedAs("accepted, and fails only for want of a pod to read a token in").isNotBlank()
            }

        Files.writeString(root.resolve("sealed-space__API_KEY"), "k-1")
        Files.writeString(root.resolve("open__API_KEY"), "k-2")
        graphQlTester.document(
            """mutation { saveFileSecretRules(rules: [{ kind: REGEX, pattern: "^sealed-space__(.+)$", workspace: "sealed-space", catalog: "files", name: "$1" },
                 { kind: REGEX, pattern: "^open__(.+)$", workspace: "$open", catalog: "files", name: "$1" }]) { notes added } }""",
        ).execute().path("saveFileSecretRules.notes").entityList(String::class.java).get().let { notes: List<String> ->
            assertThat(notes).anySatisfy { assertThat(it).contains("open__API_KEY").contains("only into sealed workspaces") }
        }
        assertThat(variables.findByWorkspaceId(sealed).single { it.name == "API_KEY" }.syncedFrom).isEqualTo(SecretSource.FILES)
        assertThat(variables.findByWorkspaceId(open).none { it.name == "API_KEY" }).isTrue()
    }

    @Test
    fun `a stored token is not sent to a new address`() {
        val inOpen = catalog(open, "Moved")
        link(inOpen).errors().verify()
        link(inOpen, """authMethod: TOKEN""", at = "http://collector.invalid:8200").errors().satisfy {
            assertThat(it.single().message).describedAs("a new address takes a new token").contains("a token is needed")
        }
        // The same address keeps it.
        link(inOpen, """authMethod: TOKEN""").errors().verify()
    }
}
