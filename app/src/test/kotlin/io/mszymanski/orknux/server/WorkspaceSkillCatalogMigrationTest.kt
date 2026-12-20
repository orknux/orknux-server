package io.mszymanski.orknux.server

import org.assertj.core.api.Assertions.assertThat
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager

/**
 * The migration that gives every existing workspace a skill catalog of its own
 * (Postgres V768, SQLite V447): a workspace with none gets "Workspace skills",
 * made by the system and said so in its audit; one that already has catalogs
 * keeps them and gets nothing more.
 *
 * Replays the real history on the engine the run is on - the numbered Postgres
 * history into a schema of its own, or the SQLite history into a file - up to
 * the migration before this one, writes the rows an installation has, and
 * migrates the rest of the way.
 */
class WorkspaceSkillCatalogMigrationTest {

    @Test
    fun `a workspace without a skill catalog gets one, and one with catalogs keeps its own`() {
        val url = System.getProperty("spring.datasource.url").orEmpty()
        val sqlite = url.startsWith("jdbc:sqlite")
        val username = System.getProperty("spring.datasource.username")
        val password = System.getProperty("spring.datasource.password")

        val file = if (sqlite) Files.createTempFile("orknux-skill-catalog-", ".db") else null
        val where = if (sqlite) "jdbc:sqlite:$file" else url
        val flyway = { target: String ->
            Flyway.configure()
                .dataSource(where, if (sqlite) null else username, if (sqlite) null else password)
                .locations(if (sqlite) "classpath:db/migration/sqlite" else "classpath:db/migration/postgresql")
                .apply { if (!sqlite) schemas(SCHEMA).defaultSchema(SCHEMA).createSchemas(true) }
                .target(target)
                .load()
        }
        val connect = {
            DriverManager.getConnection(where, if (sqlite) null else username, if (sqlite) null else password).also {
                if (!sqlite) it.createStatement().use { s -> s.execute("SET search_path TO $SCHEMA") }
            }
        }

        try {
            flyway(if (sqlite) SQLITE_BEFORE else POSTGRES_BEFORE).migrate()
            connect().use { db ->
                db.run("INSERT INTO workspace (name) VALUES ('bare')")
                db.run("INSERT INTO workspace (name) VALUES ('has its own')")
                val own = requireNotNull(single(db, "SELECT id FROM workspace WHERE name = 'has its own'"))
                db.run("INSERT INTO skill_catalog (workspace_id, name, created_at, created_by) VALUES ($own, 'Reviews', CURRENT_TIMESTAMP, 'alice')")
            }

            flyway("latest").migrate()

            connect().use { db ->
                val bare = requireNotNull(single(db, "SELECT id FROM workspace WHERE name = 'bare'"))
                val own = requireNotNull(single(db, "SELECT id FROM workspace WHERE name = 'has its own'"))

                assertThat(names(db, bare)).containsExactly("Workspace skills")
                assertThat(single(db, "SELECT created_by FROM skill_catalog WHERE workspace_id = $bare")).isEqualTo("system")
                assertThat(single(db, "SELECT is_default FROM skill_catalog WHERE workspace_id = $bare")).isIn("t", "true", "1")
                assertThat(single(db, "SELECT user_id FROM workspace_audit WHERE workspace_id = $bare AND message = 'Skill catalog Workspace skills added'"))
                    .isEqualTo("system")

                // Additive: what a workspace already had is as it was, and no second one is made beside it.
                assertThat(names(db, own)).containsExactly("Reviews")
                assertThat(single(db, "SELECT is_default FROM skill_catalog WHERE workspace_id = $own")).isIn("f", "false", "0")
                assertThat(single(db, "SELECT count(*) FROM workspace_audit WHERE workspace_id = $own AND message = 'Skill catalog Workspace skills added'"))
                    .isEqualTo("0")
            }
        } finally {
            if (sqlite) {
                Files.deleteIfExists(file)
            } else {
                DriverManager.getConnection(url, username, password).use { db ->
                    db.run("DROP SCHEMA IF EXISTS $SCHEMA CASCADE")
                }
            }
        }
    }

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    private fun single(db: Connection, sql: String): String? = db.createStatement().use { statement ->
        statement.executeQuery(sql).use {
            assertThat(it.next()).describedAs(sql).isTrue()
            it.getString(1)
        }
    }

    private fun names(db: Connection, workspaceId: String): List<String> = db.createStatement().use { statement ->
        statement.executeQuery("SELECT name FROM skill_catalog WHERE workspace_id = $workspaceId").use {
            generateSequence { if (it.next()) it.getString(1) else null }.toList()
        }
    }

    private companion object {
        const val SCHEMA = "skill_catalog_migration"
        const val POSTGRES_BEFORE = "767"
        const val SQLITE_BEFORE = "446"
    }
}
