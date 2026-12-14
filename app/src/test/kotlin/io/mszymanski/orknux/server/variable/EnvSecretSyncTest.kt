package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Environment variables of the server, mapped into workspaces' secrets by the
 * same rules as the mounted files.
 *
 * Asked for as "how can I map an arbitrary env variable to a secret? If it is
 * not possible then fix it". What is pinned: a variable `ORKNUX_ENV_SECRETS`
 * names - by name or with `*` - is placed by the variable rules, matched by
 * its name and never by a file rule, and follows its value; one it does not name is never read; and the server's own
 * settings, `ORKNUX_*` and `SPRING_*`, stay out even when the list names them,
 * because they hold its encryption key and its database password. The page is
 * told the names and never a value.
 *
 * The process environment cannot be set from a test, so the one the sync reads
 * is stood in for by [SecretEnvironment]; no directory is set, so the
 * variables are the whole of what there is to read.
 */
@SpringBootTest(properties = ["orknux.env-secrets=GITHUB_*, PLAIN, ORKNUX_SECRET_KEY, SPRING_*"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class EnvSecretSyncTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val rules: FileSecretRuleRepository,
) {

    @TestConfiguration
    class Environment {
        @Bean
        @Primary
        fun standIn(): SecretEnvironment = SecretEnvironment { HELD }
    }

    private var ops = 0L
    private lateinit var opsName: String

    @BeforeEach
    fun prepare() {
        rules.deleteAll()
        variables.findBySyncedFrom(SecretSource.FILES).forEach { variables.delete(it) }
        HELD.clear()
        HELD.putAll(
            mapOf(
                "GITHUB_TEST_TOKEN_PLAT" to "ghp_one",
                "GITHUB_OTHER" to "ghp_two",
                "PLAIN" to "plain",
                "UNNAMED" to "never read",
                "ORKNUX_SECRET_KEY" to "the key",
                "SPRING_DATASOURCE_PASSWORD" to "the password",
            ),
        )
        opsName = "ops-${System.nanoTime()}"
        ops = requireNotNull(workspaces.save(Workspace(name = opsName)).id)
    }

    @AfterEach
    fun clean() {
        rules.deleteAll()
    }

    private fun inside(catalog: String): Map<String, WorkspaceVariable> {
        val id = catalogs.findByWorkspaceIdAndName(ops, catalog)?.id ?: return emptyMap()
        return variables.findByCatalogId(id).associateBy { it.name }
    }

    @Test
    fun `a named environment variable is placed by the variable rules by its name, and follows its value`() {
        graphQlTester.document(
            """mutation { saveFileSecretRules(rules: [{ kind: REGEX, source: ENVIRONMENT, pattern: "^(.+)$", workspace: "$opsName", catalog: "env", name: "$1" },
                 { kind: REGEX, pattern: "^(.+)$", workspace: "$opsName", catalog: "files", name: "$1" }]) { failure added } }""",
        ).execute().path("saveFileSecretRules.failure").valueIsNull()

        assertThat(inside("files")).describedAs("a file rule never places a variable, however wide its pattern").isEmpty()
        // The catalog says how many of its secrets the server keeps, so the list can mark it.
        graphQlTester.document("query { variableCatalogs(workspaceId: $ops) { name externalCount } }").execute()
            .path("variableCatalogs[?(@.name == 'env')].externalCount").entityList(Int::class.java).containsExactly(3)
        val held = inside("env")
        assertThat(held.keys).containsExactlyInAnyOrder("GITHUB_TEST_TOKEN_PLAT", "GITHUB_OTHER", "PLAIN")
        assertThat(held.getValue("GITHUB_TEST_TOKEN_PLAT").value).isEqualTo("ghp_one")
        assertThat(held.getValue("PLAIN").description).describedAs("says where it came from").contains("environment variable")
        assertThat(held.values.map { it.value }).describedAs("the server's own settings, whatever the list names")
            .doesNotContain("the key", "the password", "never read")

        HELD["GITHUB_TEST_TOKEN_PLAT"] = "ghp_rotated"
        HELD.remove("GITHUB_OTHER")
        graphQlTester.document("mutation { syncFileSecrets { changed removed } }").execute()
            .path("syncFileSecrets.changed").entityList(String::class.java).contains("env/GITHUB_TEST_TOKEN_PLAT")
            .path("syncFileSecrets.removed").entityList(String::class.java).contains("env/GITHUB_OTHER")
        assertThat(inside("env").getValue("GITHUB_TEST_TOKEN_PLAT").value).isEqualTo("ghp_rotated")
    }

    @Test
    fun `the page is told which variables are named and found, and never a value`() {
        graphQlTester.document("query { fileSecrets { available environmentNamed environment } }").execute()
            .path("fileSecrets.available").entity(Boolean::class.java).isEqualTo(true)
            .path("fileSecrets.environment").entityList(String::class.java)
            .containsExactly("GITHUB_OTHER", "GITHUB_TEST_TOKEN_PLAT", "PLAIN")
    }

    companion object {
        val HELD: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
    }
}
