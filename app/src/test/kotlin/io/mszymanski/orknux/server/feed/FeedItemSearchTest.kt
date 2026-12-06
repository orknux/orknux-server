package io.mszymanski.orknux.server.feed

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
import java.time.OffsetDateTime

/**
 * The Feeds list's search: `feedItems` with a query keeps the items holding
 * every word of it, in any case, in the title, the summary, the author or the
 * article as it was read - newest first, a page at a time, within one source
 * where one is chosen. A `%` or `_` typed is a character, not a wildcard.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedItemSearchTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val tools: io.mszymanski.orknux.server.mcp.OrknuxTools,
) {
    private var workspaceId = 0L
    private var ferries = 0L
    private var other = 0L

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "feed-search-${System.nanoTime()}")).id)
        ferries = requireNotNull(sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Ferries", url = "https://ferries.invalid/", createdBy = "alice")).id)
        other = requireNotNull(sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Other", url = "https://other.invalid/", createdBy = "alice")).id)
        val day = OffsetDateTime.parse("2026-12-01T09:00:00Z")
        fun item(source: Long, n: Int, title: String, summary: String? = null, author: String? = null, articleText: String? = null) =
            items.save(
                FeedItem(sourceId = source, workspaceId = workspaceId, guid = "g$n", title = title, summary = summary, author = author, publishedAt = day.plusHours(n.toLong()))
                    .also { it.articleText = articleText },
            )
        item(ferries, 1, "The Harbour Ferry leaves at nine")
        item(ferries, 2, "Timetable", summary = "Ferry times for the HARBOUR, winter")
        item(ferries, 3, "Weather", author = "Harbour Master")
        item(other, 4, "Markets", articleText = "the ferry to the harbour is late")
        item(other, 5, "Ferry strike")
        item(other, 6, "Discount 50% off")
        item(other, 7, "Discount 50 off")
    }

    @AfterEach
    fun tearDown() {
        items.deleteAll(items.findAll().filter { it.workspaceId == workspaceId })
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
        workspaces.deleteById(workspaceId)
    }

    private fun titles(query: String?, sourceId: Long? = null, page: Int = 0, size: Int = 50) =
        graphQlTester.document("""query(${'$'}w: ID!, ${'$'}s: ID, ${'$'}q: String, ${'$'}p: Int, ${'$'}n: Int) { feedItems(workspaceId: ${'$'}w, sourceId: ${'$'}s, query: ${'$'}q, page: ${'$'}p, size: ${'$'}n) { items { title } hasMore } }""")
            .variable("w", workspaceId).variable("s", sourceId).variable("q", query).variable("p", page).variable("n", size)
            .execute()

    @Test
    fun `every word, in any case, anywhere an item says it, newest first`() {
        titles("harbour FERRY").path("feedItems.items[*].title").entityList(String::class.java)
            .containsExactly("Markets", "Timetable", "The Harbour Ferry leaves at nine")
        titles("master").path("feedItems.items[*].title").entityList(String::class.java).containsExactly("Weather")
        titles("   ").path("feedItems.items").entityList(Any::class.java).hasSize(7)
        titles("nothing-like-this").path("feedItems.items").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `within the chosen source, a page at a time`() {
        titles("ferry", sourceId = other).path("feedItems.items[*].title").entityList(String::class.java)
            .containsExactly("Ferry strike", "Markets")
        titles("harbour", size = 2).path("feedItems.hasMore").entity(Boolean::class.java).isEqualTo(true)
        titles("harbour", page = 1, size = 2).path("feedItems.items[*].title").entityList(String::class.java)
            .containsExactly("Timetable", "The Harbour Ferry leaves at nine")
    }

    @Test
    fun `a percent sign is a character, not a wildcard`() {
        titles("50%").path("feedItems.items[*].title").entityList(String::class.java).containsExactly("Discount 50% off")
    }

    @Test
    fun `the agents' item tool searches the same way`() {
        val said = tools.run(io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = false), "orknux_feed_items", """{"query":"harbour ferry","source":"Ferries"}""")
        assertThat(said).contains("Timetable").contains("The Harbour Ferry leaves at nine").doesNotContain("Markets").doesNotContain("Weather")
    }

    @Test
    fun `the agents' item tool keeps the items published in a stretch of time`() {
        val scope = io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = false)
        fun said(arguments: String) = tools.run(scope, "orknux_feed_items", arguments)
        // Items are published at 10:00 to 16:00 on 1 December, one an hour: since is kept, until is not.
        val window = said("""{"since":"2026-12-01T12:00:00Z","until":"2026-12-01T14:00:00Z"}""")
        assertThat(window).contains("Weather").contains("Markets").doesNotContain("Timetable").doesNotContain("Ferry strike")
        assertThat(window).contains("\"since\":\"2026-12-01T12:00:00Z\"")
        // A date is a whole day, at either end.
        assertThat(said("""{"since":"2026-12-01","until":"2026-12-01"}""")).contains("Discount 50 off").contains("The Harbour Ferry leaves at nine")
        assertThat(said("""{"until":"2026-11-30"}""")).doesNotContain("Harbour")
        // How long ago: these were all published before now.
        assertThat(said("""{"since":"24h"}""")).doesNotContain("Harbour")
        assertThat(said("""{"since":"520w","query":"ferry","source":"Other"}""")).contains("Ferry strike").contains("Markets").doesNotContain("Timetable")
        // Words it cannot read, and a stretch with nothing in it, are refused in words.
        assertThat(said("""{"since":"last tuesday"}""")).contains("error").contains("is not a time")
        assertThat(said("""{"since":"2026-12-02","until":"2026-12-01"}""")).contains("error").contains("is not before")
    }
}
