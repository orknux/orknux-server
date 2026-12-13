package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import javax.sql.DataSource

/**
 * The upgrade that put visibility on lists (Postgres V738, SQLite V417):
 * every source the whole workspace saw before goes into a shared list of its
 * adder's, Shared feeds, so nobody loses what they could read; a private one,
 * or one its adder had already put somewhere, is left where it is.
 *
 * Flyway ran the migration on an empty table when the suite started, so its
 * data half is run again here, on this engine's own file, over rows made to
 * look like the ones an upgrade meets.
 */
@SpringBootTest
class FeedListUpgradeTest(
    @Autowired val jdbc: JdbcTemplate,
    @Autowired val dataSource: DataSource,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val lists: FeedListRepository,
    @Autowired val placements: FeedListSourceRepository,
) {

    @Test
    fun `sources everybody saw go into a shared list of their adder's, and nothing else moves`() {
        val stamp = System.nanoTime()
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "upgrade-$stamp")).id)
        val adder = "upgrade-$stamp"
        val seen = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Seen", url = "https://seen.invalid/", createdBy = adder, shared = true))
        val also = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Also", url = "https://also.invalid/", createdBy = adder, shared = true))
        val mine = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Mine", url = "https://mine.invalid/", createdBy = adder, shared = false))

        statements().forEach(jdbc::execute)

        val made = lists.findByWorkspaceIdAndUserName(workspaceId, adder)
        assertThat(made).hasSize(1)
        assertThat(made.single().name).isEqualTo("Shared feeds")
        assertThat(made.single().shared).isTrue()
        assertThat(made.single().isDefault).isFalse()
        val placed = placements.findByIdSourceIdIn(listOf(seen.id!!, also.id!!, mine.id!!))
        assertThat(placed.map { it.id.sourceId }).containsExactlyInAnyOrder(seen.id, also.id)
        assertThat(placed.map { it.listId }.toSet()).containsExactly(made.single().id)

        // Run twice, as a repaired migration might be: nothing is placed again.
        statements().forEach(jdbc::execute)
        assertThat(placements.findByIdSourceIdIn(listOf(seen.id!!, also.id!!))).hasSize(2)
    }

    /** The data half of this engine's migration: its INSERT statements. */
    private fun statements(): List<String> {
        val sqlite = dataSource.connection.use { it.metaData.databaseProductName.contains("SQLite", ignoreCase = true) }
        val file = if (sqlite) "/db/migration/sqlite/V417__feed_list_shared.sql" else "/db/migration/postgresql/V738__feed_list_shared.sql"
        val text = requireNotNull(javaClass.getResource(file)).readText()
        return text.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            .split(";").map { it.trim() }.filter { it.startsWith("INSERT", ignoreCase = true) }
    }
}
