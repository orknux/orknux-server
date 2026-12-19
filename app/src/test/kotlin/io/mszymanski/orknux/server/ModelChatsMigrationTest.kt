package io.mszymanski.orknux.server

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager

/**
 * What V765 (V444 on SQLite) does to the plain agents a pre-release build made
 * for chatting with a model: their chats become chats on the model, with no
 * agent, and the agents go - all but the ones somebody gave a system prompt
 * and the ones a workflow names, which stay as ordinary agents with their
 * chats.
 *
 * Rows nobody in this suite writes, in a column the code no longer names, so
 * each engine is migrated to the version before, given the rows an
 * installation on that build has, and migrated the rest of the way. Its own
 * databases, as [RetryBackoffMigrationTest]'s, because the suite's is already
 * at the last version.
 */
class ModelChatsMigrationTest {

    @Test
    fun `on Postgres, a plain agent's chat moves to its model and the agent goes`() {
        PostgreSQLContainer("postgres:18")
            .withDatabaseName("orknux")
            .withUsername("orknux")
            .withPassword("orknux")
            .use { postgres ->
                postgres.start()
                fun flyway(target: String) = Flyway.configure()
                    .dataSource(postgres.jdbcUrl, postgres.username, postgres.password)
                    .locations("classpath:db/migration/postgresql")
                    .target(target)
                    .load()
                flyway("764").migrate()
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { writeTheOldRows(it, "TRUE", "FALSE") }
                flyway("latest").migrate()
                DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { assertMigrated(it) }
            }
    }

    @Test
    fun `on SQLite, the same`() {
        val file = Files.createTempDirectory("orknux-model-chats-").resolve("orknux.db")
        fun flyway(target: String) = Flyway.configure()
            .dataSource("jdbc:sqlite:$file", null, null)
            .locations("classpath:db/migration/sqlite")
            .target(target)
            .load()
        flyway("443").migrate()
        DriverManager.getConnection("jdbc:sqlite:$file").use { writeTheOldRows(it, "1", "0") }
        flyway("latest").migrate()
        DriverManager.getConnection("jdbc:sqlite:$file").use { assertMigrated(it) }
    }

    /**
     * One workspace with two models, and four agents on the first: a plain one
     * nobody touched, a plain one somebody wrote a prompt for, a plain one a
     * workflow runs, and one made by hand. A chat on each, and the bare plain
     * agent's hidden tools and a revision, as `plainModelAgent` and a save left
     * them.
     */
    private fun writeTheOldRows(db: Connection, yes: String, no: String) {
        db.createStatement().use { sql ->
            sql.execute("INSERT INTO workspace (id, name) VALUES (70, 'Plain models')")
            sql.execute("INSERT INTO model_provider (id, workspace_id, name, endpoint) VALUES (71, 70, 'Stub', 'http://models.invalid')")
            sql.execute("INSERT INTO llm_model (id, provider_id, name, model_id) VALUES (72, 71, 'Gemma', 'gemma')")
            sql.execute("INSERT INTO llm_model (id, provider_id, name, model_id) VALUES (73, 71, 'Older', 'older')")
            val agents = listOf(
                Triple(80, "Gemma", null),
                Triple(81, "Gemma 2", "'Be brief.'"),
                Triple(82, "Gemma 3", null),
            )
            for ((id, name, prompt) in agents) {
                sql.execute(
                    "INSERT INTO agent (id, workspace_id, name, type, model_id, system_prompt, plain_model, last_modified_at, last_modified_by) " +
                        "VALUES ($id, 70, '$name', 'LLM', 72, ${prompt ?: "NULL"}, $yes, CURRENT_TIMESTAMP, 'alice')",
                )
            }
            sql.execute(
                "INSERT INTO agent (id, workspace_id, name, type, model_id, plain_model, last_modified_at, last_modified_by) " +
                    "VALUES (83, 70, 'Writer', 'LLM', 72, $no, CURRENT_TIMESTAMP, 'alice')",
            )
            sql.execute("INSERT INTO agent_hidden_tool (agent_id, position, name) VALUES (80, 0, 'todo_add')")
            sql.execute(
                "INSERT INTO component_revision (workspace_id, kind, component_id, name, saved_at, saved_by, snapshot) " +
                    "VALUES (70, 'AGENT', 80, 'Gemma', CURRENT_TIMESTAMP, 'alice', '{}')",
            )
            sql.execute("INSERT INTO workflow (id, name) VALUES (90, 'Runs the third')")
            sql.execute(
                "INSERT INTO workflow_node (workflow_id, node_key, kind, name, position_x, position_y, agent_id) " +
                    "VALUES (90, 'ask', 'AGENT', 'Ask', 0, 0, 82)",
            )
            // The bare one's chat names the model it last answered on, not its agent's: the agent's wins.
            for ((chat, agent, model) in listOf(Triple(100, 80, 73), Triple(101, 81, 72), Triple(102, 82, 72), Triple(103, 83, 72))) {
                sql.execute(
                    "INSERT INTO chat_session (id, workspace_id, conversation_id, title, user_id, created_at, model_id, agent_id) " +
                        "VALUES ($chat, 70, 'c-$chat', 'Chat $chat', 'alice', CURRENT_TIMESTAMP, $model, $agent)",
                )
            }
        }
    }

    private fun assertMigrated(db: Connection) {
        val chats = rows(db, "SELECT id, agent_id, model_id FROM chat_session WHERE workspace_id = 70 ORDER BY id")
        assertThat(chats).containsExactly(
            listOf(100L, null, 72L),
            listOf(101L, 81L, 72L),
            listOf(102L, 82L, 72L),
            listOf(103L, 83L, 72L),
        )
        assertThat(rows(db, "SELECT id FROM agent WHERE workspace_id = 70 ORDER BY id").map { it.single() })
            .describedAs("the bare plain agent goes; the prompted one, the one a workflow runs and the hand-made one stay")
            .containsExactly(81L, 82L, 83L)
        assertThat(rows(db, "SELECT agent_id FROM agent_hidden_tool WHERE agent_id = 80")).isEmpty()
        assertThat(rows(db, "SELECT id FROM component_revision WHERE kind = 'AGENT' AND component_id = 80")).isEmpty()
        assertThat(columns(db, "agent")).doesNotContain("plain_model")
    }

    private fun rows(db: Connection, query: String): List<List<Long?>> = db.createStatement().use { sql ->
        sql.executeQuery(query).use { result ->
            val width = result.metaData.columnCount
            buildList {
                while (result.next()) {
                    add((1..width).map { at -> result.getLong(at).takeUnless { result.wasNull() } })
                }
            }
        }
    }

    private fun columns(db: Connection, table: String): List<String> =
        db.metaData.getColumns(null, null, table, null).use { result ->
            buildList { while (result.next()) add(result.getString("COLUMN_NAME").lowercase()) }
        }
}
