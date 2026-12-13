package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.embedded.WorkspaceSearch
import io.mszymanski.orknux.server.embedded.WorkspaceSearchRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A feed source that is a web search, run through the workspace's own search
 * against a stub Tavily (ORKNUX_SEARCH_TAVILY_URL pointed at the loopback).
 *
 * Pinned: the preview and the source made from it, its results as items with
 * the index's text and date; Refresh running the query again and adding only
 * what is new; news only asked of the index as Tavily's news topic; a workspace
 * without search refused in words with its code; a failed run written on the
 * source; a changed query keeping what the old one found; Off never due; and
 * the agents' tool naming the kind and the query.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedSearchSourceTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val searches: WorkspaceSearchRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val feeds: FeedService,
    @Autowired val tools: io.mszymanski.orknux.server.mcp.OrknuxTools,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "search-feed-${System.nanoTime()}")).id)
        searches.save(WorkspaceSearch(workspaceId = workspaceId, engine = "tavily", apiKey = "tvly-test"))
        more = 0
        failing = false
        asked.clear()
    }

    @AfterEach
    fun tearDown() {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
        searches.deleteById(workspaceId)
        workspaces.deleteById(workspaceId)
    }

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id name kind query news itemCount lastError } }"""

    private fun addSearch(query: String, news: Boolean = false) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "SEARCH", "query" to query, "news" to news)).execute()

    @Test
    fun `a query is previewed, and kept as a source named after it whose items are the results`() {
        val preview = graphQlTester.document(
            """query(${'$'}w: ID!) { feedSearchPreview(workspaceId: ${'$'}w, query: "harbour news") { title url snippet publishedAt } }""",
        ).variable("w", workspaceId).execute()
        preview.path("feedSearchPreview[*].title").entityList(String::class.java).containsExactly("Harbour 1", "Harbour 2")
        preview.path("feedSearchPreview[0].snippet").entity(String::class.java).isEqualTo("About the harbour, 1.")
        // The first result came with no date, as an ordinary Tavily search's do; the second with one.
        val found = preview.path("feedSearchPreview").entity(List::class.java).get()
        assertThat(found.map { (it as Map<*, *>)["title"] to it["publishedAt"] })
            .containsExactly("Harbour 1" to null, "Harbour 2" to "2026-12-01T09:00:00Z")
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()
        assertThat(asked.last()).contains("\"query\":\"harbour news\"").contains("Bearer tvly-test")

        val made = addSearch("harbour news")
        made.path("addFeedSource.name").entity(String::class.java).isEqualTo("harbour news")
        made.path("addFeedSource.kind").entity(String::class.java).isEqualTo("SEARCH")
        made.path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
        assertThat(items.findAll().filter { it.workspaceId == workspaceId }.map { it.link })
            .containsExactlyInAnyOrder("$base/a/1", "$base/a/2")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was added")
    }

    @Test
    fun `a run adds what is new and keeps what it found before, read marks and all`() {
        val id = addSearch("harbour").path("addFeedSource.id").entity(String::class.java).get()
        val first = items.findAll().first { it.workspaceId == workspaceId && it.link == "$base/a/1" }
        graphQlTester.document("""mutation { markFeedItemRead(id: ${first.id}, read: true) { read } }""").execute()

        more = 1
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount unreadCount lastError } }""").execute()
            .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
            .path("refreshFeedSource.unreadCount").entity(Int::class.java).isEqualTo(2)
        assertThat(items.findAll().filter { it.workspaceId == workspaceId }.map { it.link })
            .containsExactlyInAnyOrder("$base/a/1", "$base/a/2", "$base/a/3")
    }

    @Test
    fun `news only is asked of the index as its news topic`() {
        addSearch("harbour", news = true).path("addFeedSource.news").entity(Boolean::class.java).isEqualTo(true)
        assertThat(asked.last()).contains("\"topic\":\"news\"").contains("\"days\":7")
    }

    @Test
    fun `a workspace without web search is refused in words, with a code`() {
        searches.deleteById(workspaceId)
        graphQlTester.document("""{ feedSearchConfigured(workspaceId: $workspaceId) }""").execute()
            .path("feedSearchConfigured").entity(Boolean::class.java).isEqualTo(false)
        addSearch("harbour").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedSearchUnavailable")
            assertThat(errors.single().message).contains("no search key set")
        }
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()
    }

    @Test
    fun `a failed run is written on the source, and the rest of it stays`() {
        val id = addSearch("harbour").path("addFeedSource.id").entity(String::class.java).get()
        failing = true
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount lastError } }""").execute()
            .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
            .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("500") })
    }

    @Test
    fun `a changed query keeps what the old one found, and Off is never due`() {
        val id = addSearch("harbour").path("addFeedSource.id").entity(String::class.java).get()
        graphQlTester.document("""mutation { updateFeedSource(id: $id, query: "ferries", news: true, updateEvery: OFF) { query news updateEvery itemCount } }""")
            .execute()
            .path("updateFeedSource.query").entity(String::class.java).isEqualTo("ferries")
            .path("updateFeedSource.news").entity(Boolean::class.java).isEqualTo(true)
            .path("updateFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was changed")

        val held = sources.findById(id.toLong()).get()
        val now = OffsetDateTime.now()
        assertThat(feeds.isDue(held, now)).isFalse()
        held.lastFetchedAt = null
        assertThat(feeds.isDue(held, now)).isFalse()
        held.fetchMinutes = null
        assertThat(feeds.isDue(held, now)).describedAs("never read, on the default").isTrue()

        // An RSS source takes no query.
        val rss = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "R", url = "https://r.invalid/", createdBy = "alice"))
        graphQlTester.document("""mutation { updateFeedSource(id: ${rss.id}, query: "x") { name } }""").execute()
            .errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()
    }

    @Test
    fun `the agents' feed tool names the kind and the query`() {
        addSearch("harbour")
        val said = tools.run(io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = false), "orknux_feeds", "{}")
        assertThat(said).contains("\"kind\":\"SEARCH\"").contains("\"query\":\"harbour\"")
    }

    companion object {
        @Volatile private var more = 0
        @Volatile private var failing = false
        private val asked = CopyOnWriteArrayList<String>()

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                fun reply(exchange: HttpExchange, status: Int, body: String) {
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                    exchange.close()
                }
                createContext("/search") { exchange ->
                    asked += exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8) + " " + exchange.requestHeaders.getFirst("authorization")
                    if (failing) {
                        reply(exchange, 500, """{"detail":"the index is down"}""")
                        return@createContext
                    }
                    val base = "http://${address.hostString}:${address.port}"
                    // Tavily gives a date only on its news topic: an ordinary search's results have no
                    // published_date at all, which is the shape the first one here takes.
                    val results = (1..2 + more).map { n ->
                        if (n == 1) """{"title":"Harbour $n","url":"$base/a/$n","content":"About the harbour, $n."}"""
                        else """{"title":"Harbour $n","url":"$base/a/$n","content":"About the harbour, $n.","published_date":"Tue, 01 Dec 2026 09:00:00 GMT"}"""
                    }
                    reply(exchange, 200, """{"query":"q","results":[${results.joinToString(",")}]}""")
                }
                start()
            }

        val base: String get() = "http://${stub.address.hostString}:${stub.address.port}"

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)

        @JvmStatic
        @DynamicPropertySource
        fun search(registry: DynamicPropertyRegistry) {
            registry.add("orknux.search.tavily-url") { "http://${stub.address.hostString}:${stub.address.port}/search" }
        }
    }
}
