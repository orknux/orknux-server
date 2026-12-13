package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * The Feeds list's type filter: News, Audio, Video, Images.
 *
 * Pinned: an entry's type decided on the server as it is read - an audio
 * enclosure is AUDIO, a video enclosure VIDEO, a picture with only a caption
 * under it (xkcd's shape) IMAGE, and an article stays NEWS though it carries a
 * thumbnail; `feedItems(type:)` lists only that type, within a source, a list
 * and a search alike; `markFeedRead(type:)` marks only that type read; and an
 * entry from before there were types reads as news until the sweep types it.
 * Everything served on the loopback; nothing reaches the network.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedItemTypeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val feedItems: FeedItemRepository,
    @Autowired val sweep: FeedItemTypeSweep,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private lateinit var base: String

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "feed-types-${System.nanoTime()}")).id)
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/mixed.xml") { exchange ->
            val bytes = MIXED.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/rss+xml")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `each entry is typed as it is read, and the list keeps one type where it is asked`() {
        val source = add("$base/mixed.xml")
        assertThat(listed(source, null).associate { it["title"] to it["type"] }).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "Episode 7: Harbours" to "AUDIO",
                "The storm, filmed" to "VIDEO",
                "Barrel - Part 1" to "IMAGE",
                // A thumbnail is not a picture post: most news has one.
                "Council meets" to "NEWS",
            ),
        )
        assertThat(titles(source, "AUDIO")).containsExactly("Episode 7: Harbours")
        assertThat(titles(source, "VIDEO")).containsExactly("The storm, filmed")
        assertThat(titles(source, "IMAGE")).containsExactly("Barrel - Part 1")
        assertThat(titles(source, "NEWS")).containsExactly("Council meets")

        // Within every source, a list's sources and a search alike.
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, type: VIDEO) { items { title } hasMore } }""").execute()
            .path("feedItems.items[*].title").entityList(String::class.java).containsExactly("The storm, filmed")
            .path("feedItems.hasMore").entity(Boolean::class.java).isEqualTo(false)
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, sourceIds: [$source], type: IMAGE) { items { title } } }""").execute()
            .path("feedItems.items[*].title").entityList(String::class.java).containsExactly("Barrel - Part 1")
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, query: "storm", type: AUDIO) { items { title } } }""").execute()
            .path("feedItems.items").entityList(Any::class.java).hasSize(0)
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, query: "storm", type: VIDEO) { items { title } } }""").execute()
            .path("feedItems.items[*].title").entityList(String::class.java).containsExactly("The storm, filmed")
    }

    @Test
    fun `pinned lists only the asker's bookmarks, with the type, the list and the search still applied`() {
        val source = add("$base/mixed.xml")
        val ids = feedItems.findAll().filter { it.workspaceId == workspaceId }.associate { it.title to requireNotNull(it.id) }
        for (title in listOf("Episode 7: Harbours", "The storm, filmed")) {
            graphQlTester.document("""mutation { bookmarkFeedItem(id: ${ids.getValue(title)}, bookmarked: true) { id } }""").execute()
        }
        fun pinned(filters: String) = graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, bookmarked: true$filters) { items { title } } }""")
            .execute().path("feedItems.items[*].title").entityList(String::class.java)
        pinned("").containsExactly("Episode 7: Harbours", "The storm, filmed")
        pinned(", type: VIDEO").containsExactly("The storm, filmed")
        pinned(", sourceIds: [$source], type: AUDIO").containsExactly("Episode 7: Harbours")
        pinned(", query: \"storm\"").containsExactly("The storm, filmed")
        pinned(", type: NEWS").hasSize(0)
        // Somebody else's bookmarks are theirs: bob has pinned nothing.
        val bob = org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
            "bob", "x", listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMINS")),
        )
        val held = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = bob
        try {
            pinned("").hasSize(0)
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = held
        }
        // Left out, every entry, as before.
        assertThat(listed(source, null)).hasSize(4)
    }

    @Test
    fun `mark all read marks only the type being looked at`() {
        val source = add("$base/mixed.xml")
        graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId, sourceId: $source, type: AUDIO) }""").execute()
            .path("markFeedRead").entity(Int::class.java).isEqualTo(1)
        assertThat(listed(source, null).associate { it["title"] to it["read"] }).containsExactlyInAnyOrderEntriesOf(
            mapOf("Episode 7: Harbours" to true, "The storm, filmed" to false, "Barrel - Part 1" to false, "Council meets" to false),
        )
        graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId, sourceIds: [$source], type: NEWS) }""").execute()
            .path("markFeedRead").entity(Int::class.java).isEqualTo(1)
        // Left out, every type, as before there was a choice.
        graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId) }""").execute()
            .path("markFeedRead").entity(Int::class.java).isEqualTo(2)
    }

    @Test
    fun `an entry from before there were types reads as news until the sweep types it`() {
        val source = add("$base/mixed.xml")
        val comic = feedItems.findAll().single { it.workspaceId == workspaceId && it.title == "Barrel - Part 1" }
        feedItems.save(comic.apply { type = null })

        assertThat(titles(source, "NEWS")).containsExactlyInAnyOrder("Council meets", "Barrel - Part 1")
        assertThat(titles(source, "IMAGE")).isEmpty()
        graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId, sourceId: $source, type: NEWS) }""").execute()
            .path("markFeedRead").entity(Int::class.java).isEqualTo(2)

        assertThat(sweep.sweep()).isGreaterThanOrEqualTo(1)
        assertThat(feedItems.findById(requireNotNull(comic.id)).get().type).isEqualTo(FeedItemType.IMAGE)
        assertThat(titles(source, "IMAGE")).containsExactly("Barrel - Part 1")
    }

    private fun add(url: String): String =
        graphQlTester.document("""mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id } }""")
            .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to url))
            .execute().path("addFeedSource.id").entity(String::class.java).get()

    @Suppress("UNCHECKED_CAST")
    private fun listed(sourceId: String, type: String?): List<Map<String, Any?>> =
        graphQlTester.document(
            """{ feedItems(workspaceId: $workspaceId, sourceId: $sourceId${type?.let { ", type: $it" }.orEmpty()}) { items { title type read } } }""",
        ).execute().path("feedItems.items").entityList(Map::class.java).get() as List<Map<String, Any?>>

    private fun titles(sourceId: String, type: String): List<Any?> = listed(sourceId, type).map { it["title"] }

    private companion object {
        val MIXED = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/" xmlns:content="http://purl.org/rss/1.0/modules/content/">
            <channel>
              <title>A bit of everything</title><link>https://mixed.invalid/</link><description>Mixed</description>
              <item>
                <title>Episode 7: Harbours</title><link>https://mixed.invalid/ep7</link><guid>m-1</guid>
                <pubDate>Thu, 03 Dec 2026 09:00:00 GMT</pubDate><description>Where ships wait.</description>
                <enclosure url="https://cdn.invalid/ep7.mp3" type="audio/mpeg" length="1000"/>
              </item>
              <item>
                <title>The storm, filmed</title><link>https://mixed.invalid/storm</link><guid>m-2</guid>
                <pubDate>Wed, 02 Dec 2026 09:00:00 GMT</pubDate><description>Watch the storm.</description>
                <enclosure url="https://cdn.invalid/storm.mp4" type="video/mp4" length="1000"/>
              </item>
              <item>
                <title>Barrel - Part 1</title><link>https://mixed.invalid/1/</link><guid>m-3</guid>
                <pubDate>Tue, 01 Dec 2026 09:00:00 GMT</pubDate>
                <description>&lt;img src="https://imgs.invalid/barrel.png" title="Don't we all." alt="Barrel - Part 1" /&gt;</description>
              </item>
              <item>
                <title>Council meets</title><link>https://mixed.invalid/council</link><guid>m-4</guid>
                <pubDate>Mon, 30 Nov 2026 09:00:00 GMT</pubDate>
                <description>The council met on Monday to discuss the budget for next year.</description>
                <media:thumbnail url="https://img.invalid/council-thumb.jpg"/>
              </item>
            </channel></rss>"""
    }
}
