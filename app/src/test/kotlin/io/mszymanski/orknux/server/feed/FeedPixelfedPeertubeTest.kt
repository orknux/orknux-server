package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.transfer.FeedTransfer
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pixelfed and PeerTube as feed sources, and what their fields suggest,
 * against a stub on the loopback answering both APIs as their public endpoints
 * were found to answer without an account - nothing here reaches the network.
 *
 * Pinned, Pixelfed: a hashtag read through `/api/v2/discover/tag`, page after
 * page until an empty one, each post an entry whose image is its first photo,
 * whose content shows every photo whole with its description as alt text and
 * the caption under them, its likes its score and its `reply_count` its
 * comments; a post marked sensitive behind a warning with no picture in the
 * list; a reblog the post it reblogged; a hashtag a server keeps to its members
 * said so with what can be read instead; an account looked up and its posts
 * read through `/api/pixelfed/v1`, one that does not exist said in words; the
 * timelines, which no server shows without an account, refused.
 *
 * PeerTube: every listing asked where it lives, NSFW asked away and left out
 * where answered anyway; a video an entry with its thumbnail, length and views,
 * likes and comments, its pane a large thumbnail and a Watch link to its page
 * and its description - never an iframe; a channel that does not exist said in
 * words; an edit changing what a source reads; a copy carrying both kinds.
 *
 * Suggestions: Pixelfed's hashtag as it is typed - its own page with the
 * tags its posts carry beside it, the tags of its trending posts (gathered
 * once, and what an empty field is offered), and past those the hashtag
 * server's, each asked of the Pixelfed server: one it has never heard of
 * left out, one it could not be asked about offered naming where it was
 * found; its account typed whole; PeerTube's channels, accounts as their
 * owners, and tags gathered from its videos' own pages, counted by the
 * server, the ones it holds no video of left out.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedPixelfedPeertubeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val transfer: FeedTransfer,
) {

    private var workspaceId = 0L
    private val server get() = "http://${stub.address.hostString}:${stub.address.port}"
    private val host get() = stub.address.hostString

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "pixelfed-peertube-${System.nanoTime()}")).id)
        asked.clear()
    }

    @AfterEach
    fun tearDown() = forget(workspaceId)

    private fun forget(id: Long) {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(id))
        workspaces.deleteById(id)
    }

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) {
        addFeedSource(input: ${'$'}input) { id name kind itemCount lastError pixelfed { instance timeline target } peertube { instance listing target } } }"""

    private fun addPixelfed(timeline: String, target: String?, instance: String = server) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "PIXELFED", "pixelfed" to mapOf("instance" to instance, "timeline" to timeline, "target" to target)))
        .execute()

    private fun addPeertube(listing: String, target: String? = null, instance: String = server) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "PEERTUBE", "peertube" to mapOf("instance" to instance, "listing" to listing, "target" to target)))
        .execute()

    private fun held() = items.findAll().filter { it.workspaceId == workspaceId }

    private fun suggest(kind: String, what: String, prefix: String?) = graphQlTester.document(
        """query(${'$'}w: ID!, ${'$'}i: String!, ${'$'}p: String) { feedFediverseSuggestions(workspaceId: ${'$'}w, what: $what, instance: ${'$'}i, prefix: ${'$'}p, kind: $kind) { value title followers uses videos elsewhere } }""",
    ).variable("w", workspaceId).variable("i", server).variable("p", prefix).execute()

    @Test
    fun `a Pixelfed hashtag is read page by page, each post its photos, its caption and its likes`() {
        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedPixelfedPreview(workspaceId: ${'$'}w, pixelfed: { instance: ${'$'}i, timeline: TAG, target: "#Photography" }) { title } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            .path("feedPixelfedPreview[*].title").entityList(String::class.java)
            .containsExactly("Morning at the lake", "CW: sensitive media", "A photo by @carol@far.invalid")
        assertThat(asked).containsExactly(
            "/api/v2/discover/tag?hashtag=photography",
            "/api/v2/discover/tag?hashtag=photography&page=2",
            "/api/v2/discover/tag?hashtag=photography&page=3",
        )
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()

        addPixelfed("TAG", "https://$host/discover/tags/photography")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("#photography on $host")
            .path("addFeedSource.kind").entity(String::class.java).isEqualTo("PIXELFED")
            .path("addFeedSource.pixelfed.timeline").entity(String::class.java).isEqualTo("TAG")
            .path("addFeedSource.pixelfed.target").entity(String::class.java).isEqualTo("photography")
            // The reblog is the post it reblogged: three entries, not four.
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was added")

        val byTitle = held().associateBy { it.title }
        val lake = byTitle.getValue("Morning at the lake")
        assertThat(lake.link).isEqualTo("https://pixel.invalid/p/alice/1")
        assertThat(lake.discussionUrl).isEqualTo(lake.link)
        assertThat(lake.imageUrl).isEqualTo("https://files.invalid/lake_thumb.jpg")
        assertThat(lake.points).isEqualTo(12)
        assertThat(lake.commentCount).isEqualTo(4)
        assertThat(lake.author).isEqualTo("Alice @alice")
        // Both photos whole, each with its description, and the caption after them.
        val content = requireNotNull(lake.content)
        assertThat(content).contains("src=\"https://files.invalid/lake.jpg\"", "alt=\"Mist over still water\"", "src=\"https://files.invalid/heron.jpg\"", "alt=\"A heron\"")
            .doesNotContain("<script")
        assertThat(content.indexOf("heron.jpg")).isLessThan(content.indexOf("Morning at the lake"))
        val sensitive = byTitle.getValue("CW: sensitive media")
        assertThat(sensitive.summary).isNull()
        assertThat(sensitive.imageUrl).isNull()
        assertThat(sensitive.content).contains("https://files.invalid/night.jpg")
        // No caption: its photo's description is no title either, and none is invented beyond who posted it.
        assertThat(byTitle.getValue("A photo by @carol@far.invalid").imageUrl).isEqualTo("https://files.invalid/fern.jpg")
        // A photo post is a picture whatever its caption says, behind a warning or not.
        assertThat(byTitle.values.map { it.type }).containsOnly(FeedItemType.IMAGE)
        graphQlTester.document("""{ feedArticle(itemId: ${lake.id}) { fromFeed problem } }""").execute()
            .path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(true)
            .path("feedArticle.problem").valueIsNull()
    }

    @Test
    fun `a Pixelfed account is read, and what a server will not show is said in words`() {
        addPixelfed("ACCOUNT", "https://$host/alice")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("@alice@$host")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
        assertThat(asked).containsExactly("/api/v1/accounts/lookup?acct=alice", "/api/pixelfed/v1/accounts/7/statuses?limit=24")

        addPixelfed("ACCOUNT", "@nobody").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseRefused")
            assertThat(errors.single().message).isEqualTo("$host knows no account @nobody")
        }
        addPixelfed("TAG", "nothing").errors().satisfy { errors ->
            assertThat(errors.single().message).isEqualTo("$host knows no hashtag #nothing")
        }
        addPixelfed("TAG", "closed").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseHashtagMembersOnly")
            assertThat(errors.single().message).isEqualTo("$host shows its hashtags only to accounts signed in to it. An account's posts can be read there instead.")
            @Suppress("UNCHECKED_CAST")
            val arguments = errors.single().extensions?.get("arguments") as Map<String, Any?>
            assertThat(arguments["server"]).isEqualTo(host)
            assertThat(arguments["detail"] as String).contains("answered 403")
        }
        asked.clear()
        addPixelfed("LOCAL", null).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedSourceInvalid")
            assertThat(errors.single().message).contains("only to accounts signed in to it")
        }
        assertThat(asked).isEmpty()
    }

    @Test
    fun `a PeerTube listing is asked where it lives, each video its thumbnail, length, likes and a way to watch it`() {
        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedPeertubePreview(workspaceId: ${'$'}w, peertube: { instance: ${'$'}i, listing: LOCAL }) { title snippet } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            // The NSFW video the server answered anyway is left out.
            .path("feedPeertubePreview[*].title").entityList(String::class.java).containsExactly("Installing Linux")
        assertThat(asked.last()).isEqualTo("/api/v1/videos?isLocal=true&sort=-publishedAt&nsfw=false&count=40")

        addPeertube("CHANNEL", "https://$host/c/fsf_channel/videos")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("fsf_channel@$host")
            .path("addFeedSource.peertube.listing").entity(String::class.java).isEqualTo("CHANNEL")
            .path("addFeedSource.peertube.target").entity(String::class.java).isEqualTo("fsf_channel")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
        assertThat(asked.last()).isEqualTo("/api/v1/video-channels/fsf_channel/videos?sort=-publishedAt&nsfw=false&count=40")
        val video = held().single()
        assertThat(video.link).isEqualTo("https://tube.invalid/videos/watch/abc")
        assertThat(video.discussionUrl).isEqualTo(video.link)
        assertThat(video.imageUrl).isEqualTo("https://tube.invalid/thumb-280.jpg")
        assertThat(video.summary).startsWith("1:02:03 · 151 views · How to install it, step by step.")
        assertThat(video.points).isEqualTo(9)
        assertThat(video.commentCount).isEqualTo(2)
        assertThat(video.author).isEqualTo("Free Software @fsf_channel@tube.invalid")
        // A PeerTube entry carries no enclosure, and is a video all the same.
        assertThat(video.type).isEqualTo(FeedItemType.VIDEO)
        assertThat(video.content).contains("src=\"https://tube.invalid/thumb-1280.jpg\"", "▶ Watch on tube.invalid (1:02:03)", "<strong>step</strong>")
            .doesNotContain("<iframe", "<script")

        addPeertube("ACCOUNT", "@framasoft@far.invalid").path("addFeedSource.name").entity(String::class.java).isEqualTo("@framasoft@far.invalid")
        assertThat(asked.last()).isEqualTo("/api/v1/accounts/framasoft@far.invalid/videos?sort=-publishedAt&nsfw=false&count=40")
        addPeertube("TAG", "#Linux").path("addFeedSource.name").entity(String::class.java).isEqualTo("#Linux on $host")
        assertThat(asked.last()).isEqualTo("/api/v1/search/videos?tagsOneOf=Linux&sort=-publishedAt&nsfw=false&count=40")
        val trending = addPeertube("TRENDING").path("addFeedSource.id").entity(String::class.java).get()
        assertThat(asked.last()).isEqualTo("/api/v1/videos?sort=-trending&nsfw=false&count=40")

        addPeertube("CHANNEL", "nope").errors().satisfy { errors ->
            assertThat(errors.single().message).isEqualTo("$host knows no channel nope")
        }
        addPeertube("CHANNEL", null).errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()

        // An edit changes what it reads, whole.
        graphQlTester.document(
            """mutation(${'$'}i: String!) { updateFeedSource(id: $trending, peertube: { instance: ${'$'}i, listing: LOCAL }) { name peertube { listing target } } }""",
        ).variable("i", server).execute()
            .path("updateFeedSource.peertube.listing").entity(String::class.java).isEqualTo("LOCAL")
            .path("updateFeedSource.peertube.target").valueIsNull()
        graphQlTester.document("""mutation { refreshFeedSource(id: $trending) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        graphQlTester.document(
            """mutation(${'$'}i: String!) { updateFeedSource(id: $trending, pixelfed: { instance: ${'$'}i, timeline: TAG, target: "cats" }) { name } }""",
        ).variable("i", server).execute()
            .errors().expect { it.message == "Only a Pixelfed source reads Pixelfed" }.verify()
    }

    @Test
    fun `a copy carries a Pixelfed and a PeerTube source with what they read`() {
        addPixelfed("TAG", "photography")
        addPeertube("CHANNEL", "fsf_channel")
        val into = requireNotNull(workspaces.save(Workspace(name = "pixelfed-peertube-copy-${System.nanoTime()}")).id)
        try {
            val notes = mutableListOf<String>()
            assertThat(transfer.write(into, transfer.read(workspaceId), "alice", notes)).isEqualTo(2)
            assertThat(notes).isEmpty()
            val copied = sources.findByWorkspaceIdOrderByNameAsc(into).associateBy { it.kind }
            assertThat(copied.getValue(FeedSourceKind.PIXELFED).mastodonTimeline).isEqualTo(FeedMastodonTimeline.TAG)
            assertThat(copied.getValue(FeedSourceKind.PIXELFED).fediverseTarget).isEqualTo("photography")
            assertThat(copied.getValue(FeedSourceKind.PEERTUBE).peertubeListing).isEqualTo(FeedPeertubeListing.CHANNEL)
            assertThat(copied.getValue(FeedSourceKind.PEERTUBE).fediverseTarget).isEqualTo("fsf_channel")
        } finally {
            forget(into)
        }
    }

    @Test
    fun `the fields suggest what each server shows without an account`() {
        // An empty field is offered the hashtags of the server's trending posts, a sensitive post's left out; gathered once.
        suggest("PIXELFED", "HASHTAG", "").path("feedFediverseSuggestions[*].value").entityList(String::class.java)
            .containsExactly("photography", "sunset", "photomode")
        assertThat(asked).containsExactly(
            "/api/pixelfed/v2/discover/posts/trending?range=daily",
            "/api/pixelfed/v2/discover/posts/trending?range=monthly",
        )
        asked.clear()
        suggest("PIXELFED", "HASHTAG", "#photo").path("feedFediverseSuggestions[*].value").entityList(String::class.java)
            .containsExactly("photo", "photography", "photomode", "photowalk", "photoclub")
            .path("feedFediverseSuggestions[4].elsewhere").entity(String::class.java).isEqualTo("localhost")
            .path("feedFediverseSuggestions[3].elsewhere").valueIsNull()
            .path("feedFediverseSuggestions[0].uses").valueIsNull()
        assertThat(asked).noneMatch { it.contains("trending") }
        assertThat(asked).contains("/api/v2/search?q=photo&type=hashtags&limit=8", "/api/v2/discover/tag?hashtag=photon")
        // A server that keeps its hashtags to members offers none.
        suggest("PIXELFED", "HASHTAG", "closed").path("feedFediverseSuggestions").entityList(Any::class.java).hasSize(0)
        suggest("PIXELFED", "ACCOUNT", "@alice").path("feedFediverseSuggestions[0].value").entity(String::class.java).isEqualTo("alice")
            .path("feedFediverseSuggestions[0].followers").entity(Int::class.java).isEqualTo(40)
        suggest("PIXELFED", "ACCOUNT", "nobody").path("feedFediverseSuggestions").entityList(Any::class.java).hasSize(0)

        suggest("PEERTUBE", "CHANNEL", "fra").path("feedFediverseSuggestions[*].value").entityList(String::class.java)
            .containsExactly("framasoft_videos", "frames@far.invalid")
        suggest("PEERTUBE", "CHANNEL", "fra").path("feedFediverseSuggestions[0].title").entity(String::class.java).isEqualTo("Framasoft's videos")
        // An account is the owner of a channel that matches, and itself where typed whole.
        suggest("PEERTUBE", "ACCOUNT", "framasoft").path("feedFediverseSuggestions[*].value").entityList(String::class.java)
            .containsExactly("framasoft", "jo@far.invalid")
        suggest("PEERTUBE", "HASHTAG", "#linux").path("feedFediverseSuggestions[0].value").entity(String::class.java).isEqualTo("linux")
            .path("feedFediverseSuggestions[0].videos").entity(Int::class.java).isEqualTo(7)
        // Tags gathered from the videos' own pages, beginning with what is typed, counted by the server; one with no video left out.
        suggest("PEERTUBE", "HASHTAG", "lin").path("feedFediverseSuggestions[*].value").entityList(String::class.java)
            .containsExactly("linux", "LinuxGaming")
            .path("feedFediverseSuggestions[*].videos").entityList(Int::class.java).containsExactly(7, 3)
        assertThat(asked).contains("/api/v1/videos/abc", "/api/v1/videos?sort=-trending&count=20&nsfw=false", "/api/v1/search/videos?search=lin&count=20&nsfw=false")
        suggest("PEERTUBE", "HASHTAG", "nothing").path("feedFediverseSuggestions").entityList(Any::class.java).hasSize(0)
        assertThat(asked).contains("/api/v1/search/videos?tagsOneOf=linux&nsfw=false&count=0")
    }

    companion object {
        /** The hashtag server is the same stub, under a name of its own: a server is not its own hashtag server. */
        @JvmStatic
        @DynamicPropertySource
        fun hashtagServer(registry: DynamicPropertyRegistry) {
            registry.add("orknux.feed.hashtag-server") { "http://localhost:${stub.address.port}" }
        }

        /** Each path asked of the stub, with its query. */
        private val asked = CopyOnWriteArrayList<String>()

        private fun photo(name: String, alt: String) =
            """{"type":"image","url":"https://files.invalid/$name.jpg","preview_url":"https://files.invalid/${name}_thumb.jpg","description":"$alt"}"""

        private fun status(id: String, account: String, caption: String, media: String, extra: String = "") =
            """{"id":"$id","uri":"https://pixel.invalid/p/$account/$id","url":"https://pixel.invalid/p/$account/$id","created_at":"2026-12-0${id.last()}T10:00:00.000Z",""" +
                """"content":"$caption","spoiler_text":"","sensitive":false,"account":{"acct":"$account","display_name":"${account.replaceFirstChar { it.uppercase() }}"},""" +
                """"reblogs_count":30,"favourites_count":12,"reply_count":4,"media_attachments":[$media],"reblog":null,""" +
                """"tags":[{"name":"photography"},{"name":"Photo"},{"name":"lake"}]$extra}"""

        private fun tagPage(page: Int): String {
            val statuses = when (page) {
                1 -> {
                    val lake = status("1", "alice", "Morning at the lake<script>alert(1)</script>", photo("lake", "Mist over still water") + "," + photo("heron", "A heron"))
                    val night = status("2", "bob", "Night swim", photo("night", "")).replace("\"sensitive\":false", "\"sensitive\":true")
                    val reblog = """{"id":"9","uri":"https://pixel.invalid/p/dave/9","url":null,"content":"","account":{"acct":"dave"},"media_attachments":[],"reblog":$lake}"""
                    listOf(lake, night, reblog)
                }
                // A photo with no caption and no description, from another server; it has no thumbnail of its own.
                2 -> listOf(status("3", "carol@far.invalid", "", """{"type":"image","url":"https://files.invalid/fern.jpg","description":null}"""))
                else -> emptyList()
            }
            return """{"hashtag":{"name":"photography"},"tags":[${statuses.joinToString(",") { """{"status":$it}""" }}]}"""
        }

        private fun video(name: String, extra: String = "") =
            """{"uuid":"abc","url":"https://tube.invalid/videos/watch/abc","name":"$name","nsfw":false,"duration":3723,"views":151,"likes":9,"comments":2,""" +
                """"description":"How to install it, **step** by step. <script>alert(1)</script>","publishedAt":"2026-12-09T20:39:00.136Z",""" +
                """"thumbnails":[{"width":1920,"fileUrl":"https://tube.invalid/thumb-1920.jpg"},{"width":280,"fileUrl":"https://tube.invalid/thumb-280.jpg"},{"width":1280,"fileUrl":"https://tube.invalid/thumb-1280.jpg"}],""" +
                """"channel":{"name":"fsf_channel","displayName":"Free Software","host":"tube.invalid"}$extra}"""

        private fun videos(): String {
            val nsfw = video("Not for work").replace("\"nsfw\":false", "\"nsfw\":true").replace("/abc", "/def")
            return """{"total":2,"data":[${video("Installing Linux")},$nsfw]}"""
        }

        private fun channel(name: String, display: String, host: String, owner: String, ownerHost: String) =
            """{"name":"$name","displayName":"$display","host":"$host","followersCount":401,"ownerAccount":{"name":"$owner","host":"$ownerHost","displayName":"$owner"}}"""

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    val uri = exchange.requestURI
                    val query = uri.rawQuery.orEmpty()
                    asked += uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
                    val here = exchange.localAddress.hostString
                    fun reply(status: Int, body: String) = FeedFediverseSourceTest.reply(exchange, status, body)
                    when {
                        uri.path == "/api/v2/discover/tag" && query.startsWith("hashtag=closed") -> reply(403, """{"error":""}""")
                        uri.path == "/api/v2/discover/tag" && query == "hashtag=photowalk" -> reply(200, """{"hashtag":{"name":"photowalk"},"tags":[]}""")
                        uri.path == "/api/v2/discover/tag" && query == "hashtag=photoclub" -> reply(500, """{"error":"Server Error"}""")
                        uri.path == "/api/pixelfed/v2/discover/posts/trending" -> reply(
                            200,
                            "[" + listOf(
                                """{"id":"1","sensitive":false,"tags":[{"name":"photography"},{"name":"sunset"}]}""",
                                """{"id":"2","sensitive":false,"tags":[{"name":"Photography"},{"name":"photomode"}]}""",
                                """{"id":"3","sensitive":true,"tags":[{"name":"hidden"}]}""",
                            ).joinToString(",") + "]",
                        )
                        uri.path == "/api/v2/search" && query.contains("type=hashtags") ->
                            reply(200, """{"hashtags":[{"name":"photo"},{"name":"photon"},{"name":"photowalk"},{"name":"photoclub"},{"name":"nophoto"}]}""")
                        uri.path == "/api/v1/videos/abc" -> reply(200, """{"uuid":"abc","tags":["linux","LinuxGaming","debian"]}""")
                        uri.path == "/api/v1/search/videos" && query.startsWith("tagsOneOf=LinuxGaming") && query.endsWith("count=0") -> reply(200, """{"total":3,"data":[]}""")
                        uri.path == "/api/v2/discover/tag" && query.startsWith("hashtag=photo&") || query == "hashtag=photo" ->
                            reply(200, tagPage(1).replace("""{"hashtag":{"name":"photography"}""", """{"hashtag":{"name":"photo"}"""))
                        uri.path == "/api/v2/discover/tag" && query.startsWith("hashtag=photography") ->
                            reply(200, tagPage(Regex("page=(\\d+)").find(query)?.groupValues?.get(1)?.toInt() ?: 1))
                        uri.path == "/api/v2/discover/tag" -> reply(404, """{"error":"No query results for model [App\\Models\\Hashtag]."}""")
                        uri.path == "/api/v1/accounts/lookup" && query == "acct=alice" ->
                            reply(200, """{"id":"7","acct":"alice","display_name":"Alice","followers_count":40}""")
                        uri.path == "/api/v1/accounts/lookup" -> reply(400, """{"error":"Record not found"}""")
                        uri.path == "/api/pixelfed/v1/accounts/7/statuses" -> reply(200, "[${status("5", "alice", "My own photo", photo("own", "Mine"))}]")
                        uri.path == "/api/v1/videos" -> reply(200, videos())
                        uri.path == "/api/v1/video-channels/nope/videos" -> reply(404, """{"title":"Not Found","detail":"Video channel not found","status":404}""")
                        uri.path.endsWith("/videos") && (uri.path.startsWith("/api/v1/video-channels/") || uri.path.startsWith("/api/v1/accounts/")) ->
                            reply(200, """{"total":1,"data":[${video("Installing Linux")}]}""")
                        uri.path == "/api/v1/search/videos" && query.startsWith("tagsOneOf=linux") && query.endsWith("count=0") -> reply(200, """{"total":7,"data":[]}""")
                        uri.path == "/api/v1/search/videos" && query.endsWith("count=0") -> reply(200, """{"total":0,"data":[]}""")
                        uri.path == "/api/v1/search/videos" -> reply(200, videos())
                        uri.path == "/api/v1/search/video-channels" -> reply(
                            200,
                            """{"total":2,"data":[${channel("framasoft_videos", "Framasoft's videos", here, "framasoft", here)},${channel("frames", "frames", "far.invalid", "jo", "far.invalid")}]}""",
                        )
                        uri.path == "/api/v1/accounts/framasoft" -> reply(200, """{"name":"framasoft","host":"$here","displayName":"Framasoft","followersCount":900}""")
                        else -> reply(404, """{"error":"Not found"}""")
                    }
                }
                start()
            }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)
    }
}
