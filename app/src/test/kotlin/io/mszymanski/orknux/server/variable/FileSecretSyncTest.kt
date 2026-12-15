package io.mszymanski.orknux.server.variable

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
import java.nio.file.Files
import java.nio.file.Path

/**
 * Secrets an operator mounts as files, mapped into workspaces' secrets by the
 * rules Admin -> External Secrets keeps.
 *
 * Asked for as "secrets from the filesystem (a volume on k8s), mapped into
 * workspace secrets by TypeScript or a simple regex replace of the path to a
 * workspace id or name". What is pinned: a regex rule places a file by its
 * path, naming the workspace by name or by id; a script rule does the same
 * with code, and a rule that answers null hands the file on; a Kubernetes
 * Secret volume's own layout - links into a dot-named directory - is read as
 * a pod reads it; what Vault and the files keep follow their source, while a
 * variable somebody made is never touched; a missing directory changes
 * nothing; and a rule that could never place a file is refused by number.
 *
 * The directory is a real one under target, named the way an operator names
 * it, through the property ORKNUX_FILE_SECRETS_DIR sets - set for the whole
 * suite in app/pom.xml, so this class shares the suite's context.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FileSecretSyncTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val rules: FileSecretRuleRepository,
    @Autowired val sync: FileSecretSync,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private val root: Path = Path.of("target/file-secrets-test")
    private var engineering = 0L
    private var billing = 0L
    private lateinit var engineeringName: String

    @BeforeEach
    fun prepare() {
        root.toFile().deleteRecursively()
        Files.createDirectories(root)
        rules.deleteAll()
        variables.findBySyncedFrom(SecretSource.FILES).forEach { variables.delete(it) }
        engineeringName = "engineering-${System.nanoTime()}"
        engineering = requireNotNull(workspaces.save(Workspace(name = engineeringName)).id)
        billing = requireNotNull(workspaces.save(Workspace(name = "billing-${System.nanoTime()}")).id)
    }

    @AfterEach
    fun clean() {
        root.toFile().deleteRecursively()
        rules.deleteAll()
    }

    private fun file(path: String, text: String) {
        val at = root.resolve(path)
        Files.createDirectories(at.parent)
        Files.writeString(at, text)
    }

    private fun save(rules: String) = graphQlTester.document(
        """mutation { saveFileSecretRules(rules: [$rules]) { files failure notes added changed removed } }""",
    ).execute()

    private fun inside(workspace: Long, catalog: String): Map<String, WorkspaceVariable> {
        val id = catalogs.findByWorkspaceIdAndName(workspace, catalog)?.id ?: return emptyMap()
        return variables.findByCatalogId(id).associateBy { it.name }
    }

    private val byPath = """{ kind: REGEX, pattern: "^([^/]+)/([^/]+)/([^/]+)$", workspace: "$1", catalog: "$2", name: "$3" }"""

    @Test
    fun `a regex rule places each file by its path, naming the workspace by name or by id, and the files are followed`() {
        file("$engineeringName/production/DB_PASSWORD", "s3cret")
        file("$billing/stripe/api-key", "sk_live")
        file("nowhere/production/TOKEN", "t")
        file("README", "not a secret")

        save(byPath).path("saveFileSecretRules.files").entity(Int::class.java).isEqualTo(4)
            .path("saveFileSecretRules.notes").entityList(String::class.java).get().let { notes: List<String> ->
                assertThat(notes).anySatisfy { assertThat(it).contains("nowhere/production/TOKEN").contains("no workspace") }
                assertThat(notes).anySatisfy { assertThat(it).contains("README").contains("no rule places it") }
            }

        val production = inside(engineering, "production")
        assertThat(production.getValue("DB_PASSWORD").value).isEqualTo("s3cret")
        assertThat(production.getValue("DB_PASSWORD").kind).isEqualTo(VariableKind.SECRET)
        assertThat(production.getValue("DB_PASSWORD").syncedFrom).isEqualTo(SecretSource.FILES)
        assertThat(catalogs.findByWorkspaceIdAndName(engineering, "production")!!.createdBy).describedAs("a catalog made where it was missing").isEqualTo("Files")
        assertThat(inside(billing, "stripe").getValue("api_key").value).describedAs("the workspace named by its id, the name made an identifier").isEqualTo("sk_live")

        // The file changes, one goes, one arrives; the next sync follows.
        file("$engineeringName/production/DB_PASSWORD", "rotated")
        Files.delete(root.resolve("$billing/stripe/api-key"))
        file("$engineeringName/production/NEW_ONE", "n")
        val outcome = sync.sync().outcome
        assertThat(outcome.changed).containsExactly("production/DB_PASSWORD")
        assertThat(outcome.added).containsExactly("production/NEW_ONE")
        assertThat(outcome.removed).containsExactly("stripe/api_key")
        assertThat(inside(engineering, "production").getValue("DB_PASSWORD").value).isEqualTo("rotated")
        assertThat(inside(billing, "stripe")).isEmpty()
        assertThat(audit.findAll().map { it.message }).anySatisfy { assertThat(it).contains("External secrets synced").contains("changed production/DB_PASSWORD") }
        assertThat(audit.findAll().joinToString { it.message }).describedAs("no value reaches the log").doesNotContain("rotated")
    }

    @Test
    fun `a script rule places files with code, and one answering null hands the file to the next rule`() {
        // Kubernetes Secret keys cannot hold a slash, so a flat volume spells the place in the name.
        file("${engineeringName}__DB_URL", "postgres://db")
        file("$engineeringName/production/KEPT_BY_REGEX", "r")
        // As the browser compiles it: the TypeScript's JavaScript.
        val script = "export default function place(path) { const [workspace, key] = path.split('__'); " +
            "return key === undefined ? null : { workspace, catalog: 'kubernetes', name: key }; }"
        save(
            """{ kind: SCRIPT, script: "export default function place(path: string) { /* ... */ }", scriptJs: ${quoted(script)} }, $byPath""",
        ).path("saveFileSecretRules.failure").valueIsNull()

        assertThat(inside(engineering, "kubernetes").getValue("DB_URL").value).isEqualTo("postgres://db")
        assertThat(inside(engineering, "production").getValue("KEPT_BY_REGEX").value).isEqualTo("r")

        graphQlTester.document(
            """mutation { previewFileSecretRules(rules: [{ kind: SCRIPT, script: "x", scriptJs: ${quoted(script)} }]) { path rule workspaceName catalog name skipped } }""",
        ).execute().path("previewFileSecretRules").entityList(Map::class.java).get().let { placed: List<Map<*, *>> ->
            val flat = placed.single { it["path"] == "${engineeringName}__DB_URL" }
            assertThat(flat["rule"]).isEqualTo(1)
            assertThat(flat["catalog"]).isEqualTo("kubernetes")
            assertThat(placed.single { it["path"] == "$engineeringName/production/KEPT_BY_REGEX" }["skipped"]).isEqualTo("no rule places it")
            assertThat(placed.toString()).describedAs("a preview says where, never what").doesNotContain("postgres://db")
        }
    }

    @Test
    fun `a Kubernetes Secret volume is read as a pod reads it`() {
        // What the kubelet writes: the files in a timestamped directory, ..data linking to it, and a link per key.
        val stamped = root.resolve("..2026_12_14_10_00_00.000000001")
        Files.createDirectories(stamped)
        Files.writeString(stamped.resolve("${engineeringName}__API_KEY"), "k-1")
        Files.createSymbolicLink(root.resolve("..data"), root.relativize(stamped))
        Files.createSymbolicLink(root.resolve("${engineeringName}__API_KEY"), Path.of("..data/${engineeringName}__API_KEY"))

        save("""{ kind: REGEX, pattern: "^(.+)__(.+)$", workspace: "$1", catalog: "kubernetes", name: "$2" }""")
            .path("saveFileSecretRules.files").entity(Int::class.java).isEqualTo(1)
        assertThat(inside(engineering, "kubernetes").getValue("API_KEY").value).isEqualTo("k-1")
    }

    @Test
    fun `a variable made by hand is kept, and a missing directory changes nothing`() {
        file("$engineeringName/production/MANUAL", "from-file")
        file("$engineeringName/production/SYNCED", "s")
        val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = engineering, name = "production")).id)
        variables.save(WorkspaceVariable(workspaceId = engineering, catalogId = catalog, name = "MANUAL", value = "mine"))

        save(byPath).path("saveFileSecretRules.notes").entityList(String::class.java).get().let { notes: List<String> ->
            assertThat(notes).anySatisfy { assertThat(it).contains("production/MANUAL").contains("made by hand") }
        }
        assertThat(inside(engineering, "production").getValue("MANUAL").value).isEqualTo("mine")
        assertThat(inside(engineering, "production").getValue("SYNCED").value).isEqualTo("s")

        // A volume that failed to mount is not every secret deleted.
        root.toFile().deleteRecursively()
        val missed = sync.sync().outcome
        assertThat(missed.failure).contains("not there")
        assertThat(inside(engineering, "production").getValue("SYNCED").value).isEqualTo("s")
    }

    @Test
    fun `a rule that could never place a file is refused, by number`() {
        save("""$byPath, { kind: REGEX, pattern: "([a-z", workspace: "$1", catalog: "c", name: "n" }""").errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("FileSecretRuleInvalid")
            assertThat(it.single().message).startsWith("File rule 2 cannot be used").contains("does not compile")
        }
        save("""{ kind: REGEX, pattern: "^(.+)$", workspace: "$1", catalog: "$2", name: "n" }""").errors().satisfy {
            assertThat(it.single().message).contains("catalog").contains("$2")
        }
        save("""{ kind: SCRIPT, script: "export default () => null" }""").errors().satisfy {
            assertThat(it.single().message).contains("not compiled")
        }
        assertThat(rules.findAll()).describedAs("nothing saved from a refused set").isEmpty()
    }

    @Test
    fun `a rule keeps what its writer said it is for`() {
        save("""{ kind: REGEX, description: "  Team secrets, by folder  ", pattern: "^([^/]+)/([^/]+)/([^/]+)$", workspace: "$1", catalog: "$2", name: "$3" },
                $byPath""").errors().verify()
        graphQlTester.document("""query { fileSecrets { rules { description } } }""").execute()
            .path("fileSecrets.rules[*].description").entityList(String::class.java).get().let { said: List<String?> ->
                assertThat(said).describedAs("trimmed, and absent where nothing was said").containsExactly("Team secrets, by folder", null)
            }
    }

    private fun quoted(text: String) = "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
