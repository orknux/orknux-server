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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * Podcasts in Explore -> Feeds.
 *
 * Pinned: an RSS item's audio enclosure and its iTunes tags kept on the item
 * - address, type, length, duration, episode, season, explicit, artwork (the
 * episode's own, else the show's) and notes where it has no description; a
 * feed of episodes read as a podcast and a news feed with a picture, a video
 * or a single recording not; the place each person stopped kept for them
 * alone, and an episode played to the end read with nowhere to resume; an
 * episode's pane its own notes rather than its page fetched; and the Media RSS
 * thumbnail a news feed carries still found now that Rome's modules read
 * `media:*`. Everything served on the loopback; nothing reaches the network.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedPodcastTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val feedItems: FeedItemRepository,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val pageFetches = AtomicInteger()

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "podcasts-${System.nanoTime()}")).id)
        pageFetches.set(0)
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun answer(path: String, type: String, body: () -> String) = server.createContext(path) { exchange ->
            val bytes = body().replace("BASE", base).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        answer("/podcast.xml", "application/rss+xml") { PODCAST }
        answer("/news.xml", "application/rss+xml") { NEWS }
        json("/api/v1/videos/webfiles1") {
            """{"isLive":false,"files":[{"resolution":{"id":480,"label":"480p"},"fileUrl":"https://cdn.invalid/v-480.webm"},""" +
                """{"resolution":{"id":0,"label":"Audio"},"fileUrl":"https://cdn.invalid/v-audio.mp4"},""" +
                """{"resolution":{"id":1080,"label":"1080p"},"fileUrl":"https://cdn.invalid/v-1080.mp4"}],"streamingPlaylists":[]}"""
        }
        json("/api/v1/videos/0f2b6a1e-0000-0000-0000-000000000000") {
            // As framatube.org answers: its one web video the audio alone, the pictures only in the HLS playlist.
            """{"isLive":false,"files":[{"resolution":{"id":0,"label":"Audio only"},"fileUrl":"https://cdn.invalid/audio-0.mp4"}],""" +
                """"streamingPlaylists":[{"playlistUrl":"https://cdn.invalid/master.m3u8",""" +
                """"files":[{"resolution":{"id":720,"label":"720p"},"fileUrl":"https://cdn.invalid/hls-720-fragmented.mp4"}]}]}"""
        }
        json("/api/v1/videos/livevideo1") { """{"isLive":true,"files":[],"streamingPlaylists":[]}""" }
        page("/episode/") {
            pageFetches.incrementAndGet()
            "<html><body><article><p>${"The show's web page, with a player and a menu. ".repeat(40)}</p></article></body></html>"
        }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    private fun json(path: String, body: () -> String) = server.createContext(path) { exchange ->
        val bytes = body().toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun page(path: String, body: () -> String) = server.createContext(path) { exchange ->
        val bytes = body().toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `an episode keeps its audio and iTunes tags, and a feed of them is a podcast while a news feed is not`() {
        val podcast = add("$base/podcast.xml")
        val news = add("$base/news.xml")
        val podcasts = graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { id podcast } }""").execute()
            .path("feedSources").entityList(Map::class.java).get().associate { it["id"].toString() to it["podcast"] }
        assertThat(podcasts).containsEntry(podcast, true).containsEntry(news, false)

        val episodes = items(podcast)
        assertThat(episodes.map { it["title"] }).containsExactly("Episode 2: Tides", "Episode 1: Harbours")
        val second = episodes[0]
        @Suppress("UNCHECKED_CAST")
        val media = second["media"] as Map<String, Any?>
        assertThat(media["url"]).isEqualTo("https://cdn.invalid/ep2.mp3")
        assertThat(media["type"]).isEqualTo("audio/mpeg")
        assertThat((media["bytes"] as Number).toLong()).isEqualTo(24_000_000L)
        assertThat(media["durationSeconds"]).isEqualTo(3723)
        assertThat(media["episode"]).isEqualTo(2)
        assertThat(media["season"]).isEqualTo(1)
        assertThat(media["explicit"]).isEqualTo(false)
        // Its own artwork; the first episode has none and wears the show's.
        assertThat(second["imageUrl"]).isEqualTo("https://cdn.invalid/ep2.jpg")
        assertThat(episodes[1]["imageUrl"]).isEqualTo("https://cdn.invalid/show.jpg")
        // An enclosure with no type, known by its ending; notes from itunes:summary where there is no description.
        @Suppress("UNCHECKED_CAST")
        val first = episodes[1]["media"] as Map<String, Any?>
        assertThat(first["url"]).isEqualTo("https://cdn.invalid/ep1.m4a?source=rss")
        assertThat(first["durationSeconds"]).isEqualTo(754)
        assertThat(episodes[1]["summary"]).isEqualTo("Where ships wait for the tide.")

        val articles = items(news)
        assertThat(articles.map { it["title"] }).containsExactly("Council meets", "Video of the storm", "Mayor's address, recorded")
        assertThat(articles.single { it["title"] == "Council meets" }["imageUrl"]).isEqualTo("https://img.invalid/council-thumb.jpg")
        // A video and one recording among articles are kept as media, in a feed that is still news.
        @Suppress("UNCHECKED_CAST")
        val storm = articles.single { it["title"] == "Video of the storm" }["media"] as Map<String, Any?>
        assertThat(storm["type"]).isEqualTo("video/mp4")
        assertThat(articles.single { it["title"] == "Mayor's address, recorded" }["media"]).isNotNull()
        // The video plays in the pane from its enclosure; an article has nothing to play.
        val stormId = articles.single { it["title"] == "Video of the storm" }["id"].toString()
        graphQlTester.document("""{ feedVideo(itemId: $stormId) { url type } }""").execute()
            .path("feedVideo[*].url").entityList(String::class.java).containsExactly("https://cdn.invalid/storm.mp4")
        val council = articles.single { it["title"] == "Council meets" }["id"].toString()
        graphQlTester.document("""{ feedVideo(itemId: $council) { url } }""").execute().path("feedVideo").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `a PeerTube video is played from its own files, asked of its server when opened, largest first and never live or audio-only`() {
        val source = sources.save(
            FeedSource(
                workspaceId = workspaceId, kind = FeedSourceKind.PEERTUBE, name = "Tube", fediverseInstance = base,
                peertubeListing = FeedPeertubeListing.LOCAL, createdBy = "alice", shared = true,
            ),
        )
        fun video(guid: String, page: String) = feedItems.save(
            FeedItem(
                sourceId = source.id!!, workspaceId = workspaceId, guid = guid, title = guid, link = page, discussionUrl = page,
                publishedAt = java.time.OffsetDateTime.now(),
            ),
        ).id!!
        val web = video("web", "https://tube.invalid/w/webfiles1")
        val streamed = video("hls", "https://tube.invalid/videos/watch/0f2b6a1e-0000-0000-0000-000000000000")
        val live = video("live", "https://tube.invalid/w/livevideo1")

        val files = graphQlTester.document("""{ feedVideo(itemId: $web) { url height label type } }""").execute()
            .path("feedVideo").entityList(Map::class.java).get()
        assertThat(files.map { it["height"] }).containsExactly(1080, 480)
        assertThat(files.map { it["type"] }).containsExactly("video/mp4", "video/webm")
        assertThat(files.first()["label"]).isEqualTo("1080p")
        // Only HLS, besides the audio: the fragmented MP4s it is made of, which a video element plays whole.
        graphQlTester.document("""{ feedVideo(itemId: $streamed) { url } }""").execute()
            .path("feedVideo[*].url").entityList(String::class.java).containsExactly("https://cdn.invalid/hls-720-fragmented.mp4")
        graphQlTester.document("""{ feedVideo(itemId: $live) { url } }""").execute().path("feedVideo").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `where somebody stopped is theirs alone, and an episode played to the end is read with nowhere to resume`() {
        val podcast = add("$base/podcast.xml", shared = true)
        val episode = items(podcast)[0]["id"].toString()

        val saved = graphQlTester.document("""mutation { saveFeedEpisodePosition(id: $episode, seconds: 1234) { position read } }""").execute()
        saved.path("saveFeedEpisodePosition.position").entity(Int::class.java).isEqualTo(1234)
        saved.path("saveFeedEpisodePosition.read").entity(Boolean::class.java).isEqualTo(false)
        assertThat(items(podcast)[0]["position"]).isEqualTo(1234)

        // Somebody else listening to the same shared show starts at the beginning.
        asPerson("bob") {
            assertThat(items(podcast)[0]["position"]).isNull()
            graphQlTester.document("""mutation { saveFeedEpisodePosition(id: $episode, seconds: 60) { position } }""").execute()
                .path("saveFeedEpisodePosition.position").entity(Int::class.java).isEqualTo(60)
        }
        assertThat(items(podcast)[0]["position"]).isEqualTo(1234)

        val finished = graphQlTester.document("""mutation { saveFeedEpisodePosition(id: $episode, seconds: 3723, finished: true) { position read } }""").execute()
        finished.path("saveFeedEpisodePosition.position").valueIsNull()
        finished.path("saveFeedEpisodePosition.read").entity(Boolean::class.java).isEqualTo(true)
        assertThat(unread(podcast)).isEqualTo(1)
        asPerson("bob") { assertThat(items(podcast)[0]["read"]).isEqualTo(false) }

        // An article has nothing to resume.
        val news = add("$base/news.xml")
        val article = items(news).single { it["title"] == "Council meets" }["id"].toString()
        graphQlTester.document("""mutation { saveFeedEpisodePosition(id: $article, seconds: 10) { id } }""").execute()
            .errors().expect { it.extensions?.get("code") == "FeedNotAnEpisode" }.verify()
    }

    @Test
    fun `an episode's pane is its show notes, not its web page`() {
        val podcast = add("$base/podcast.xml")
        val episode = items(podcast)[0]["id"].toString()
        val article = graphQlTester.document("""{ feedArticle(itemId: $episode) { html fromFeed problem } }""").execute()
        article.path("feedArticle.html").entity(String::class.java).satisfies({ assertThat(it).contains("Tides and the moon").contains("<a") })
        article.path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(true)
        article.path("feedArticle.problem").valueIsNull()
        assertThat(pageFetches.get()).isZero()
    }

    /** An RSS source added through the page's door; [shared] made so on its row, which is all this test needs of sharing. */
    private fun add(url: String, shared: Boolean = false): String {
        val id = graphQlTester.document("""mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id } }""")
            .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to url))
            .execute().path("addFeedSource.id").entity(String::class.java).get()
        if (shared) sources.save(sources.findById(id.toLong()).get().apply { this.shared = true })
        return id
    }

    @Suppress("UNCHECKED_CAST")
    private fun items(sourceId: String): List<Map<String, Any?>> =
        graphQlTester.document(
            """{ feedItems(workspaceId: $workspaceId, sourceId: $sourceId) { items { id title summary imageUrl read position
                media { url type bytes durationSeconds episode season explicit } } } }""",
        ).execute().path("feedItems.items").entityList(Map::class.java).get() as List<Map<String, Any?>>

    private fun unread(sourceId: String): Int =
        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { id unreadCount } }""").execute()
            .path("feedSources").entityList(Map::class.java).get().single { it["id"].toString() == sourceId }["unreadCount"] as Int

    private fun <T> asPerson(name: String, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(name, "n/a", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    private companion object {
        val PODCAST = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel>
              <title>Harbour Hours</title><link>https://harbour.invalid/</link><description>A show about harbours.</description>
              <itunes:image href="https://cdn.invalid/show.jpg"/>
              <item>
                <title>Episode 2: Tides</title><link>BASE/episode/2</link><guid>ep-2</guid>
                <pubDate>Tue, 01 Dec 2026 08:00:00 GMT</pubDate>
                <description><![CDATA[<p>Tides and the moon, with <a href="https://harbour.invalid/notes">notes</a>.</p>]]></description>
                <enclosure url="https://cdn.invalid/ep2.mp3" type="audio/mpeg" length="24000000"/>
                <itunes:duration>1:02:03</itunes:duration>
                <itunes:image href="https://cdn.invalid/ep2.jpg"/>
                <itunes:episode>2</itunes:episode><itunes:season>1</itunes:season>
                <itunes:explicit>false</itunes:explicit>
              </item>
              <item>
                <title>Episode 1: Harbours</title><link>BASE/episode/1</link><guid>ep-1</guid>
                <pubDate>Tue, 24 Nov 2026 08:00:00 GMT</pubDate>
                <itunes:summary>Where ships wait for the tide.</itunes:summary>
                <enclosure url="https://cdn.invalid/ep1.m4a?source=rss" length="0" type=""/>
                <itunes:duration>754</itunes:duration>
              </item>
            </channel></rss>"""

        val NEWS = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/">
            <channel>
              <title>The Gazette</title><link>https://gazette.invalid/</link><description>News</description>
              <item>
                <title>Council meets</title><link>https://gazette.invalid/council</link><guid>n-1</guid>
                <pubDate>Wed, 02 Dec 2026 09:00:00 GMT</pubDate><description>The council met.</description>
                <media:thumbnail url="https://img.invalid/council-thumb.jpg"/>
              </item>
              <item>
                <title>Video of the storm</title><link>https://gazette.invalid/storm</link><guid>n-2</guid>
                <pubDate>Tue, 01 Dec 2026 09:00:00 GMT</pubDate><description>Watch it.</description>
                <enclosure url="https://cdn.invalid/storm.mp4" type="video/mp4" length="1000"/>
              </item>
              <item>
                <title>Mayor's address, recorded</title><link>https://gazette.invalid/address</link><guid>n-3</guid>
                <pubDate>Mon, 30 Nov 2026 09:00:00 GMT</pubDate><description>Listen to it.</description>
                <enclosure url="https://cdn.invalid/address.mp3" type="audio/mpeg" length="1000"/>
              </item>
            </channel></rss>"""
    }
}
