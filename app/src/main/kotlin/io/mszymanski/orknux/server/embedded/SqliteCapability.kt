package io.mszymanski.orknux.server.embedded

import io.mszymanski.orknux.server.action.ValueType
import io.mszymanski.orknux.server.attachment.AttachmentTypes
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection
import org.sqlite.SQLiteLimits
import org.sqlite.SQLiteOpenMode
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reading a SQLite database somebody attached: what is in it, and a SELECT
 * against it, without the file entering the turn.
 *
 * The file is a stranger's, so it is opened the way nothing can come of it:
 * a private copy, opened read-only and `immutable` - no journal, no lock, no
 * file written beside it - with ATTACH limited to none, so a query cannot reach
 * another file on this server; extensions are never loaded. One statement, and
 * one that reads: a SELECT, WITH, VALUES, EXPLAIN or PRAGMA - which keeps out
 * `VACUUM INTO`, the one way a read-only connection still writes a file. And it
 * is interrupted past its time, since a join of two big tables is a loop the
 * model did not mean to write.
 */
@Component
class SqliteCapability(
    private val files: StoredFiles,
    private val tuning: Tuning,
    private val mapper: ObjectMapper,
) : EmbeddedCapability {

    override val key = CAPABILITY
    override val name = "SQLite"

    override fun tools(): List<EmbeddedTool> = listOf(
        EmbeddedTool(
            name = TABLES,
            readOnly = true,
            summary = "Lists the tables of a SQLite database kept under a key, with their columns and row counts.",
            description = "Lists what is in a SQLite database file (.sqlite, .sqlite3, .db) kept under a $KEY in this session - " +
                "an attachment, a download, a kept answer: every table and view with its columns, their types and " +
                "keys, and how many rows each table holds. Start here, then ask with $QUERY_TOOL.",
            params = listOf(
                EmbeddedParam(KEY, ValueType.STRING, "The key the database file is kept under.", required = true),
            ),
            asks = StoredReader(READS, KEY),
        ),
        EmbeddedTool(
            name = QUERY,
            readOnly = true,
            summary = "Runs one read-only SQL query against a SQLite database kept under a key.",
            description = "Runs one SQL statement that reads - SELECT, WITH, VALUES, EXPLAIN or PRAGMA - against a SQLite " +
                "database file kept under a $KEY in this session, and answers the columns and a page of rows. Nothing " +
                "in the file can be changed. Let SQL do the work - count(*), GROUP BY, sum(), a WHERE - and ask for " +
                "the answer rather than the rows. Pass $OFFSET to page through a long result; the answer says when " +
                "there are more. See the tables first with $TABLES_TOOL.",
            params = listOf(
                EmbeddedParam(KEY, ValueType.STRING, "The key the database file is kept under.", required = true),
                EmbeddedParam(SQL, ValueType.STRING, "The one statement to run, in SQLite's SQL.", required = true),
                EmbeddedParam(OFFSET, ValueType.NUMBER, "How many rows of the result to skip, for the next page. Left out, 0."),
                EmbeddedParam(LIMIT, ValueType.NUMBER, "How many rows to answer. Left out, as many as allowed."),
            ),
        ),
    )

    override fun run(name: String, arguments: String, workspaceId: Long, sessionId: Long?): String {
        if (name != TABLES && name != QUERY) return refusal("There is no tool called ${CAPABILITY}_$name.")
        val asked = runCatching { mapper.readTree(arguments) }.getOrNull() ?: return refusal("That is not valid JSON.")
        val named = text(asked, KEY)?.trim()?.ifEmpty { null } ?: return refusal("Give the $KEY of a SQLite database file.")
        if (sessionId == null) return refusal("Nothing is kept outside a session, so there is no \"$named\" to read.")
        val sql = if (name == QUERY) {
            val said = text(asked, SQL)?.trim()?.ifEmpty { null } ?: return refusal("Give the $SQL to run.")
            reading(said)?.let { return refusal(it) }
            said
        } else {
            null
        }
        val held = files.find(named, sessionId) ?: return refusal(files.nothingUnder(named, sessionId))
        if (!isSqlite(held.bytes)) return refusal("\"$named\" is not a SQLite database: it does not start the way one does.")

        val copy = Files.createTempFile("orknux-sqlite-", ".db")
        return try {
            Files.write(copy, held.bytes)
            opened(copy).use { connection ->
                bounded(connection) {
                    if (sql == null) tables(connection) else query(connection, sql, asked)
                }
            }
        } catch (failed: SQLException) {
            refusal(said(failed))
        } finally {
            Files.deleteIfExists(copy)
        }
    }

    /** What is in it: each table and view, its columns, and a table's rows counted. */
    private fun tables(connection: Connection): String {
        val found = mutableListOf<Pair<String, String>>()
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT name, type FROM sqlite_schema WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite\\_%' ESCAPE '\\' ORDER BY type, name",
            ).use { rows -> while (rows.next()) found += rows.getString(1) to rows.getString(2) }
        }
        val described = found.map { (table, type) ->
            val quoted = "\"" + table.replace("\"", "\"\"") + "\""
            val columns = connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info($quoted)").use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                linkedMapOf<String, Any?>("name" to rows.getString("name"), "type" to rows.getString("type")).apply {
                                    if (rows.getInt("pk") > 0) put("primaryKey", true)
                                    if (rows.getInt("notnull") == 1) put("notNull", true)
                                },
                            )
                        }
                    }
                }
            }
            linkedMapOf<String, Any?>("name" to table, "type" to type, "columns" to columns).apply {
                if (type == "table") {
                    put("rows", connection.createStatement().use { it.executeQuery("SELECT count(*) FROM $quoted").use { rows -> rows.next(); rows.getLong(1) } })
                }
            }
        }
        return mapper.writeValueAsString(mapOf("tables" to described))
    }

    /** One statement's columns and a page of its rows, cut where the answer would grow past what a model is handed. */
    private fun query(connection: Connection, sql: String, asked: JsonNode): String {
        val most = tuning[Tunable.SQLITE_ROWS_MOST]
        val offset = XmlCapability.number(asked, OFFSET)?.coerceAtLeast(0) ?: 0
        val limit = (XmlCapability.number(asked, LIMIT)?.takeIf { it > 0 } ?: most).coerceAtMost(most)
        val characters = tuning[Tunable.SQLITE_ANSWER_CHARACTERS]
        val cell = tuning[Tunable.SQLITE_VALUE_CHARACTERS]
        return connection.prepareStatement(sql).use { statement ->
            statement.executeQuery().use { rows ->
                val meta = rows.metaData
                val columns = (1..meta.columnCount).map { meta.getColumnLabel(it) }
                var skipped = 0
                while (skipped < offset && rows.next()) skipped++
                val page = mutableListOf<List<Any?>>()
                var size = 0
                var cut = false
                var more = false
                while (true) {
                    if (!rows.next()) break
                    if (page.size >= limit) {
                        more = true
                        break
                    }
                    val row = columns.indices.map { valueOf(rows, it + 1, cell) }
                    size += mapper.writeValueAsString(row).length
                    if (size > characters && page.isNotEmpty()) {
                        cut = true
                        more = true
                        break
                    }
                    page += row
                }
                val answer = linkedMapOf<String, Any?>("columns" to columns, "rows" to page)
                if (offset > 0) answer[OFFSET] = offset
                if (more) {
                    val next = offset + page.size
                    answer["more"] = (if (cut) "The answer is cut at ${page.size} rows to stay short. " else "") +
                        "There are more rows; pass $OFFSET $next for the next ones, or let the query count or group them."
                }
                mapper.writeValueAsString(answer)
            }
        }
    }

    /** One cell as JSON can carry it: a number as a number, text cut to [cap], bytes said rather than sent. */
    private fun valueOf(rows: ResultSet, column: Int, cap: Int): Any? = when (val value = rows.getObject(column)) {
        null -> null
        is ByteArray -> "(${value.size} bytes)"
        is Number, is Boolean -> value
        else -> XmlCapability.cut(value.toString(), cap)
    }

    /**
     * Opened so that only reading is possible: read-only and immutable - the
     * copy is ours and nothing else holds it, so no lock or journal is needed
     * or written - with nothing attachable and no extension loadable.
     */
    private fun opened(file: Path): Connection {
        val config = SQLiteConfig().apply {
            setReadOnly(true)
            setOpenMode(SQLiteOpenMode.READONLY)
            setOpenMode(SQLiteOpenMode.OPEN_URI)
            enableLoadExtension(false)
        }
        val connection = config.createConnection("jdbc:sqlite:" + file.toUri().toString() + "?immutable=1")
        try {
            connection.unwrap(SQLiteConnection::class.java).setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0)
        } catch (failed: SQLException) {
            connection.close()
            throw failed
        }
        return connection
    }

    /** [work] on [connection], interrupted once it has run past the installation's time for one query. */
    private fun <T> bounded(connection: Connection, work: () -> T): T {
        val seconds = tuning[Tunable.SQLITE_QUERY_SECONDS].toLong()
        val database = connection.unwrap(SQLiteConnection::class.java).database
        val late = java.util.concurrent.atomic.AtomicBoolean(false)
        val alarm = WATCHDOG.schedule({
            late.set(true)
            runCatching { database.interrupt() }
        }, seconds, TimeUnit.SECONDS)
        return try {
            work()
        } catch (failed: SQLException) {
            if (late.get()) throw SQLException("the query ran past $seconds seconds and was stopped; let it do less - a WHERE, a LIMIT") else throw failed
        } finally {
            alarm.cancel(false)
        }
    }

    private fun said(failed: SQLException): String =
        (failed.message ?: "the query failed").removePrefix("[SQLITE_ERROR] SQL error or missing database ").trim()

    private fun text(node: JsonNode, name: String): String? = node.path(name).takeIf { it.isString }?.stringValue()

    private fun refusal(said: String): String = mapper.writeValueAsString(mapOf("error" to said))

    companion object {
        const val CAPABILITY = "sqlite"
        const val TABLES = "tables"
        const val QUERY = "query"

        /** What a model calls to see what a database holds, as the tool list names it. */
        const val TABLES_TOOL = CAPABILITY + "_" + TABLES

        /** What a model calls to ask a database a question, as the tool list names it. */
        const val QUERY_TOOL = CAPABILITY + "_" + QUERY

        const val KEY = "key"
        const val SQL = "sql"
        const val OFFSET = "offset"
        const val LIMIT = "limit"

        /** The kinds of stored file it answers about; it goes by the file's first bytes whatever it was filed as. */
        val READS = setOf(AttachmentTypes.SQLITE, "application/x-sqlite3", "application/vnd.sqlite3")

        /** The words a statement that only reads may begin with. */
        private val READING_WORDS = setOf("SELECT", "WITH", "VALUES", "EXPLAIN", "PRAGMA")

        private val HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

        private val WATCHDOG = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "sqlite-query-watchdog").apply { isDaemon = true }
        }

        /** Whether [bytes] begin as every SQLite database file does. */
        fun isSqlite(bytes: ByteArray): Boolean =
            bytes.size >= HEADER.size && HEADER.indices.all { bytes[it] == HEADER[it] }

        /**
         * Why [sql] is not one statement that reads, or null where it is. The
         * driver would quietly run the first of two statements and drop the
         * rest, so a second one is refused rather than ignored.
         */
        fun reading(sql: String): String? {
            val statements = split(sql)
            if (statements.size != 1) return "Run one statement at a time; this holds ${statements.size}."
            val first = firstWord(statements.single()).uppercase()
            if (first !in READING_WORDS) {
                return "Only reading is possible here: a statement beginning SELECT, WITH, VALUES, EXPLAIN or PRAGMA, " +
                    "not ${first.ifEmpty { "nothing" }}. The database cannot be changed."
            }
            return null
        }

        /** The statements in [sql], split at semicolons outside quotes and comments, the empty ones left out. */
        private fun split(sql: String): List<String> {
            val statements = mutableListOf<String>()
            val current = StringBuilder()
            var at = 0
            while (at < sql.length) {
                val char = sql[at]
                when {
                    char == '\'' || char == '"' || char == '`' || char == '[' -> {
                        val close = if (char == '[') ']' else char
                        val end = sql.indexOf(close, at + 1).let { if (it < 0) sql.length - 1 else it }
                        current.append(sql, at, end + 1)
                        at = end + 1
                        continue
                    }
                    sql.startsWith("--", at) -> {
                        val end = sql.indexOf('\n', at).let { if (it < 0) sql.length else it }
                        current.append(' ')
                        at = end
                        continue
                    }
                    sql.startsWith("/*", at) -> {
                        val end = sql.indexOf("*/", at + 2).let { if (it < 0) sql.length else it + 2 }
                        current.append(' ')
                        at = end
                        continue
                    }
                    char == ';' -> {
                        statements += current.toString()
                        current.setLength(0)
                    }
                    else -> current.append(char)
                }
                at++
            }
            statements += current.toString()
            return statements.map { it.trim() }.filter { it.isNotEmpty() }
        }

        private fun firstWord(statement: String): String =
            statement.trimStart('(', ' ', '\t', '\n', '\r').takeWhile { it.isLetter() }
    }
}
