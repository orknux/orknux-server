package io.mszymanski.orknux.server.embedded

import io.mszymanski.orknux.server.attachment.AttachmentTypes
import io.mszymanski.orknux.server.llm.LlmSession
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.LlmSessionStore
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.StoredKind
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Base64

/**
 * sqlite_tables and sqlite_query as an agent calls them: a database somebody
 * attached, kept under a key, asked what it holds and asked a question -
 * and kept from being changed, or from reaching any other file.
 */
@SpringBootTest
class SqliteQueryToolsTest(
    @Autowired val embedded: EmbeddedCapabilities,
    @Autowired val scratch: LlmSessionStore,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val tunables: io.mszymanski.orknux.server.tuning.Tunables,
) {

    private var workspaceId = 0L
    private var sessionId = 0L

    @BeforeEach
    fun keep() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "Sqlite ${System.nanoTime()}")).id)
        sessionId = requireNotNull(sessions.save(LlmSession(workspaceId = workspaceId, sessionKey = "sqlite-${System.nanoTime()}")).id)
        val bytes = database(
            "CREATE TABLE orders (id INTEGER PRIMARY KEY, customer TEXT NOT NULL, total REAL, note TEXT, scan BLOB)",
            "CREATE VIEW big AS SELECT * FROM orders WHERE total > 100",
            *(1..250).map { "INSERT INTO orders (customer, total, note, scan) VALUES ('c${it % 7}', ${it * 1.5}, '${"x".repeat(it * 4)}', x'0102')" }.toTypedArray(),
        )
        scratch.put(sessionId, "shop.db", mapper.writeValueAsString(Base64.getEncoder().encodeToString(bytes)), StoredKind(AttachmentTypes.SQLITE, true))
    }

    @Test
    fun `the tables are listed with their columns and how many rows they hold`() {
        val tables = call("sqlite_tables", mapOf("key" to "shop.db")).path("tables")
        val orders = tables.single { it.path("name").stringValue() == "orders" }
        assertThat(orders.path("rows").asLong()).isEqualTo(250)
        assertThat(orders.path("columns").toList().map { it.path("name").stringValue() }).containsExactly("id", "customer", "total", "note", "scan")
        assertThat(orders.path("columns").get(0).path("primaryKey").asBoolean()).isTrue()
        assertThat(orders.path("columns").get(1).path("notNull").asBoolean()).isTrue()
        val view = tables.single { it.path("name").stringValue() == "big" }
        assertThat(view.path("type").stringValue()).isEqualTo("view")
        assertThat(view.has("rows")).isFalse()
    }

    @Test
    fun `a question is answered as columns and rows, a page at a time`() {
        val grouped = call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT customer, count(*) AS n FROM orders GROUP BY customer ORDER BY customer"))
        assertThat(grouped.path("columns").toList().map { it.stringValue() }).containsExactly("customer", "n")
        assertThat(grouped.path("rows").get(0).toList().map { it.asString() }).containsExactly("c0", "35")
        assertThat(grouped.has("more")).isFalse()

        val page = call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT id, scan FROM orders ORDER BY id", "limit" to 10, "offset" to 20))
        assertThat(page.path("rows").size()).isEqualTo(10)
        assertThat(page.path("rows").get(0).get(0).asInt()).isEqualTo(21)
        assertThat(page.path("rows").get(0).get(1).stringValue()).isEqualTo("(2 bytes)")
        assertThat(page.path("more").stringValue()).contains("offset 30")

        val cut = call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT note FROM orders WHERE id = 250"))
        assertThat(cut.path("rows").get(0).get(0).stringValue()).endsWith("(1000 characters)").hasSizeLessThan(600)
    }

    @Test
    fun `nothing is changed, and no other file is reached`() {
        val dir = Files.createTempDirectory("sqlite-test")
        val outside = dir.resolve("out.db")
        for (sql in listOf(
            "DELETE FROM orders",
            "UPDATE orders SET total = 0",
            "VACUUM INTO '$outside'",
            "ATTACH DATABASE '$outside' AS other",
            "SELECT 1; DELETE FROM orders",
            "SELECT 1; VACUUM INTO '$outside'",
        )) {
            val refused = call("sqlite_query", mapOf("key" to "shop.db", "sql" to sql))
            assertThat(refused.path("error").isMissingNode).describedAs(sql).isFalse()
        }
        // A writing statement inside a reading one is the read-only connection's to refuse.
        val inside = call("sqlite_query", mapOf("key" to "shop.db", "sql" to "WITH x AS (SELECT 1) DELETE FROM orders"))
        assertThat(inside.path("error").stringValue()).describedAs(inside.toString()).isNotEmpty()
        // ATTACH as a function of a SELECT is not reachable either, and nothing was written.
        assertThat(call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT load_extension('x')")).path("error").isMissingNode).isFalse()
        assertThat(Files.exists(outside)).isFalse()
        assertThat(call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT count(*) FROM orders")).path("rows").get(0).get(0).asInt()).isEqualTo(250)
        // A semicolon inside a string is part of the string.
        assertThat(call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT 'a;b' -- trailing; comment\n;")).path("rows").get(0).get(0).stringValue()).isEqualTo("a;b")
    }

    /** A query that would run for ever is interrupted at the installation's time, and the agent told to ask for less. */
    @Test
    fun `a query past its time is stopped, saying so`() {
        tunables.set(io.mszymanski.orknux.server.tuning.Tunable.SQLITE_QUERY_SECONDS, 1, "test")
        try {
            val started = System.nanoTime()
            val stopped = call(
                "sqlite_query",
                mapOf("key" to "shop.db", "sql" to "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n) SELECT count(*) FROM n"),
            )
            assertThat((System.nanoTime() - started) / 1_000_000_000).isLessThan(10)
            assertThat(stopped.path("error").stringValue()).describedAs(stopped.toString()).contains("ran past 1 seconds")
        } finally {
            tunables.set(io.mszymanski.orknux.server.tuning.Tunable.SQLITE_QUERY_SECONDS, null, "test")
        }
    }

    @Test
    fun `a file that is no database, or a missing key, is refused saying so`() {
        scratch.put(sessionId, "notes.txt", mapper.writeValueAsString("hello"), StoredKind("text/plain", false))
        assertThat(call("sqlite_tables", mapOf("key" to "notes.txt")).path("error").stringValue()).contains("not a SQLite database")
        assertThat(call("sqlite_query", mapOf("key" to "nothing.db", "sql" to "SELECT 1")).path("error").stringValue()).isNotEmpty()
        assertThat(call("sqlite_query", mapOf("key" to "shop.db", "sql" to "SELECT * FROM missing")).path("error").stringValue()).contains("missing")
    }

    @Test
    fun `a filename ending db, sqlite or sqlite3 is filed as a database`() {
        assertThat(AttachmentTypes.of("shop.db", "application/octet-stream")).isEqualTo(AttachmentTypes.SQLITE)
        assertThat(AttachmentTypes.of("shop.sqlite3", null)).isEqualTo(AttachmentTypes.SQLITE)
    }

    private fun database(vararg statements: String): ByteArray {
        val file = Files.createTempFile("sqlite-test", ".db")
        DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
            connection.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
        }
        return Files.readAllBytes(file).also { Files.delete(file) }
    }

    private fun call(name: String, arguments: Map<String, Any?>): JsonNode =
        mapper.readTree(embedded.run(name, mapper.writeValueAsString(arguments), workspaceId, sessionId))
}
