package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.transfer.FeedTransfer
import io.mszymanski.orknux.server.workspace.Workspace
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PieFed as a feed source, against a stub on the loopback answering
 * `/api/alpha` as piefed.social, piefed.world and feddit.online were found to
 * answer without an account - nothing here reaches the network.
 *
 * Pinned: a community read through `/api/alpha/post/list` with Lemmy's
 * parameters, each post an entry - its `title` the title where Lemmy says
 * `name`, its author's `user_name` the author, its score and comments, a
 * text post's body its content, a picture shown as the picture - and an NSFW
 * post left out; a community of another server kept as `name@host`; the
 * empty list PieFed answers for a community it does not know checked against
 * `/api/alpha/community` and said in words; the preview; an edit changing the
 * order; a copy carrying the source; and the community field suggesting from
 * PieFed's search and community list with its own subscriber count.
 *
 * And what a server's whole listing, its feeds and topics, and its posts
 * marked NSFW take: a listing read with `type_` and no community, each kind
 * of post shown as what it is - a gallery's pictures, a video's file, a
 * picture whose address ends in nothing, a note with no title titled by its
 * first line; a community marked NSFW refused in words until the source asks
 * for such posts, and then read with each post marked; a feed and a topic
 * found by name among those nested in `/feed/list` and `/topic/list`, and
 * suggested from there; and Lemmy refused what only PieFed has.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedPiefedTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val transfer: FeedTransfer,
) {

    private var workspaceId = 0L
    private val server get() = "http://${stub.address.hostString}:${stub.address.port}"

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "piefed-${System.nanoTime()}")).id)
        asked.clear()
    }

    @AfterEach
    fun tearDown() = forget(workspaceId)

    private fun forget(id: Long) {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(id))
        workspaces.deleteById(id)
    }

    private fun addPiefed(community: String?, sort: String? = null, reads: String? = null, sensitive: Boolean? = null, kind: String = "PIEFED") = graphQlTester.document(
        """mutation(${'$'}input: AddFeedSourceInput!) {
            addFeedSource(input: ${'$'}input) { id name kind itemCount lastError lemmy { community } piefed { instance community sort reads sensitive } } }""",
    ).variable(
        "input",
        mapOf(
            "workspaceId" to workspaceId, "kind" to kind,
            (if (kind == "PIEFED") "piefed" else "lemmy") to mapOf("instance" to server, "community" to community, "sort" to sort, "reads" to reads, "sensitive" to sensitive),
        ),
    ).execute()

    private fun held() = items.findAll().filter { it.workspaceId == workspaceId }.associateBy { it.title }

    @Test
    fun `a whole listing of the server is read, each kind of post shown as what it is`() {
        addPiefed(null, sort = "TOP_WEEK", reads = "LOCAL")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("${stub.address.hostString} · Local")
            .path("addFeedSource.piefed.reads").entity(String::class.java).isEqualTo("LOCAL")
            .path("addFeedSource.piefed.community").entity(String::class.java).isEqualTo("")
            .path("addFeedSource.piefed.sort").entity(String::class.java).isEqualTo("TOP_WEEK")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(4)
        assertThat(asked.single()).isEqualTo("/api/alpha/post/list?type_=Local&sort=TopWeek&limit=40")
        val held = held()
        assertThat(held.keys).containsExactlyInAnyOrder("Two by the sea", "A short clip", "Morning light over the harbour", "A cat")

        val gallery = held.getValue("Two by the sea")
        assertThat(gallery.link).isEqualTo("$server/post/11")
        assertThat(gallery.content).contains("<img src=\"https://pics.invalid/one.jpeg\"").contains("<img src=\"https://pics.invalid/two.jpeg\"")
        assertThat(gallery.imageUrl).isEqualTo("https://pics.invalid/small.webp")
        val video = held.getValue("A short clip")
        assertThat(video.link).isEqualTo("$server/post/12")
        assertThat(video.mediaUrl).isEqualTo("https://media.invalid/clip.mp4")
        assertThat(video.mediaType).isEqualTo("video/mp4")
        // A note with no title is titled by its first line, its marks dropped.
        val note = held.getValue("Morning light over the harbour")
        assertThat(note.content).contains("A second line")
        // A picture post whose address ends in nothing is still a picture, with the alt text it carries.
        val picture = held.getValue("A cat")
        assertThat(picture.link).isEqualTo("$server/post/14")
        assertThat(picture.content).contains("<img src=\"https://pics.invalid/image?id=7\" alt=\"A tabby asleep\"")
        assertThat(held.values.map { it.sensitive }).containsOnly(false)
        // Each listed under the type the Feeds filter chooses by: the gallery and the picture as pictures, the clip as a video, the note as news.
        assertThat(held.mapValues { it.value.type }).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "Two by the sea" to FeedItemType.IMAGE,
                "A short clip" to FeedItemType.VIDEO,
                "Morning light over the harbour" to FeedItemType.NEWS,
                "A cat" to FeedItemType.IMAGE,
            ),
        )

        // Lemmy has the server's listings too, but not PieFed's Popular, feeds or topics.
        addPiefed(null, reads = "POPULAR", kind = "LEMMY").errors().satisfy {
            assertThat(it.single().message).isEqualTo("Only a PieFed server has a Popular listing, feeds and topics")
        }
    }

    @Test
    fun `a community marked sensitive is said so until the source asks for such posts, which arrive marked`() {
        addPiefed("spicy").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseSensitiveCommunity")
            assertThat(errors.single().message).isEqualTo("!spicy is marked sensitive on ${stub.address.hostString}: its posts are read only with Include posts marked sensitive switched on")
        }
        asked.clear()
        addPiefed("spicy", sensitive = true)
            .path("addFeedSource.piefed.sensitive").entity(Boolean::class.java).isEqualTo(true)
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
        assertThat(asked.single()).isEqualTo("/api/alpha/post/list?community_name=spicy&sort=Hot&limit=40&nsfw=Include")
        assertThat(held().getValue("Marked").sensitive).isTrue()

        // A source that asks keeps the marked post among the others, marked; one that does not leaves it out, as before.
        addPiefed("technology@lemmy.invalid", sensitive = true).path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(4)
        assertThat(held().getValue("Not safe").sensitive).isTrue()
        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedFediverseSuggestions(workspaceId: ${'$'}w, what: COMMUNITY, instance: ${'$'}i, prefix: "tech", kind: PIEFED, sensitive: true) { value } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            .path("feedFediverseSuggestions[*].value").entityList(String::class.java).containsExactly("technology", "technology@lemmy.invalid", "nsfwtech@lemmy.invalid")
    }

    @Test
    fun `a PieFed feed and topic are read by name, and suggested`() {
        addPiefed("games", reads = "FEED")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("~games@${stub.address.hostString}")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
        assertThat(asked).containsExactly("/api/alpha/feed/list?include_communities=false", "/api/alpha/post/list?feed_id=470&sort=Hot&limit=40")
        asked.clear()
        // A topic nested under another, by its address.
        addPiefed("https://piefed.invalid/topic/comics", reads = "TOPIC").path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
        assertThat(asked.last()).isEqualTo("/api/alpha/post/list?topic_id=55&sort=Hot&limit=40")
        addPiefed("nosuch", reads = "TOPIC").errors().satisfy { assertThat(it.single().message).isEqualTo("${stub.address.hostString} knows no topic nosuch") }

        fun suggest(what: String, prefix: String) = graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!, ${'$'}p: String) { feedFediverseSuggestions(workspaceId: ${'$'}w, what: $what, instance: ${'$'}i, prefix: ${'$'}p, kind: PIEFED) { value title } }""",
        ).variable("w", workspaceId).variable("i", server).variable("p", prefix).execute()
        // Matched on the title too, a feed of another server as name@server, and one marked NSFW left out.
        suggest("FEED", "gam").path("feedFediverseSuggestions[*].value").entityList(String::class.java).containsExactly("games", "allgames@far.invalid")
        suggest("TOPIC", "com").path("feedFediverseSuggestions[*].value").entityList(String::class.java).containsExactly("comics")
    }

    @Test
    fun `a PieFed community is read through its alpha API, each post an entry`() {
        val id = addPiefed("!technology@lemmy.invalid", sort = "TOP_DAY")
            .path("addFeedSource.kind").entity(String::class.java).isEqualTo("PIEFED")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("!technology@lemmy.invalid")
            .path("addFeedSource.piefed.community").entity(String::class.java).isEqualTo("technology@lemmy.invalid")
            .path("addFeedSource.piefed.sort").entity(String::class.java).isEqualTo("TOP_DAY")
            .path("addFeedSource.lemmy").valueIsNull()
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
            .path("addFeedSource.id").entity(String::class.java).get()
        assertThat(asked.single()).isEqualTo("/api/alpha/post/list?community_name=technology%40lemmy.invalid&sort=TopDay&limit=40")

        val held = items.findAll().filter { it.workspaceId == workspaceId }.associateBy { it.title }
        assertThat(held.keys).containsExactlyInAnyOrder("A new model", "What I run at home", "My desk")
        val link = held.getValue("A new model")
        assertThat(link.link).isEqualTo("https://example.invalid/model")
        assertThat(link.discussionUrl).isEqualTo("$server/post/1")
        assertThat(link.author).isEqualTo("@someone@lemmy.invalid")
        assertThat(link.points).isEqualTo(120)
        assertThat(link.commentCount).isEqualTo(33)
        assertThat(link.guid).isEqualTo("piefed:https://lemmy.invalid/post/1")
        val text = held.getValue("What I run at home")
        assertThat(text.link).isEqualTo("$server/post/2")
        assertThat(text.content).contains("<strong>two</strong>").doesNotContain("<script>")
        val picture = held.getValue("My desk")
        assertThat(picture.link).isEqualTo("$server/post/3")
        assertThat(picture.content).contains("<img src=\"https://pics.invalid/desk.avif\"")

        asked.clear()
        graphQlTester.document("""mutation { updateFeedSource(id: $id, piefed: { instance: "$server", community: "technology@lemmy.invalid", sort: NEW }) { piefed { sort } } }""")
            .execute().path("updateFeedSource.piefed.sort").entity(String::class.java).isEqualTo("NEW")
        graphQlTester.document("""mutation { updateFeedSource(id: $id, lemmy: { instance: "$server", community: "technology" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).isEqualTo("Only a Lemmy source reads Lemmy") }
    }

    @Test
    fun `a community PieFed has never heard of is said in words, and the preview reads as a source would`() {
        addPiefed("nosuch").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseRefused")
            assertThat(errors.single().message).isEqualTo("${stub.address.hostString} knows no community !nosuch")
        }
        assertThat(asked).containsExactly(
            "/api/alpha/post/list?community_name=nosuch&sort=Hot&limit=40",
            "/api/alpha/community?name=nosuch",
        )
        // A community it knows with nothing in it yet is no refusal.
        addPiefed("quiet").path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(0)

        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedPiefedPreview(workspaceId: ${'$'}w, piefed: { instance: ${'$'}i, community: "https://piefed.invalid/c/technology@lemmy.invalid" }) { title url } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            .path("feedPiefedPreview[*].title").entityList(String::class.java).containsExactly("A new model", "What I run at home", "My desk")
    }

    @Test
    fun `the community field suggests from PieFed's own search and list`() {
        fun suggest(prefix: String) = graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!, ${'$'}p: String) { feedFediverseSuggestions(workspaceId: ${'$'}w, what: COMMUNITY, instance: ${'$'}i, prefix: ${'$'}p, kind: PIEFED) { value title followers } }""",
        ).variable("w", workspaceId).variable("i", server).variable("p", prefix).execute()

        suggest("tech").path("feedFediverseSuggestions[*].value").entityList(String::class.java).containsExactly("technology", "technology@lemmy.invalid")
            .path("feedFediverseSuggestions[1].followers").entity(Int::class.java).isEqualTo(69000)
            .path("feedFediverseSuggestions[1].title").entity(String::class.java).isEqualTo("Technology news")
        assertThat(asked.single()).isEqualTo("/api/alpha/search?q=tech&type_=Communities&listing_type=All&sort=TopAll&limit=8")
        asked.clear()
        suggest("").path("feedFediverseSuggestions[*].value").entityList(String::class.java).containsExactly("world@quokk.invalid")
        assertThat(asked.single()).isEqualTo("/api/alpha/community/list?type_=All&sort=TopAll&limit=8")
    }

    @Test
    fun `a copy carries a PieFed source with what it reads`() {
        addPiefed("technology@lemmy.invalid", sort = "NEW", sensitive = true)
        addPiefed(null, reads = "ALL")
        val into = requireNotNull(workspaces.save(Workspace(name = "piefed-copy-${System.nanoTime()}")).id)
        try {
            val notes = mutableListOf<String>()
            assertThat(transfer.write(into, transfer.read(workspaceId), "alice", notes)).isEqualTo(2)
            assertThat(notes).isEmpty()
            val (copied, all) = sources.findByWorkspaceIdOrderByNameAsc(into).partition { it.fediverseTarget != null }.let { it.first.single() to it.second.single() }
            assertThat(copied.kind).isEqualTo(FeedSourceKind.PIEFED)
            assertThat(copied.fediverseTarget).isEqualTo("technology@lemmy.invalid")
            assertThat(copied.lemmySort).isEqualTo(FeedLemmySort.NEW)
            assertThat(copied.fediverseSensitive).isTrue()
            assertThat(listOf(all.lemmyReads, all.fediverseSensitive)).containsExactly(FeedLemmyReads.ALL, false)
            assertThat(items.findBySourceIdOrderByPublishedAtDescIdDesc(copied.id!!).filter { it.sensitive }.map { it.title }).containsExactly("Not safe")
        } finally {
            forget(into)
        }
    }

    companion object {
        private val asked = CopyOnWriteArrayList<String>()

        /** A post as PieFed shapes it: `title` and `user_name` where Lemmy says `name`. */
        private fun post(id: Int, title: String, post: String, counts: String) =
            """{"post":{"id":$id,"title":"$title","ap_id":"https://lemmy.invalid/post/$id","nsfw":false,"removed":false,"deleted":false,"post_type":"Link"$post},""" +
                """"creator":{"id":4,"user_name":"someone","actor_id":"https://lemmy.invalid/u/someone"},"community":{"name":"technology"},"counts":{$counts}}"""

        private val posts = listOf(
            post(1, "A new model", ""","url":"https://example.invalid/model","thumbnail_url":"https://media.invalid/thumb.webp","published":"2026-12-01T10:00:00.900099Z"""", """"score":120,"comments":33"""),
            post(2, "What I run at home", ""","body":"I run it on **two** GPUs. <script>alert(1)</script>","published":"2026-11-30T09:00:00Z"""", """"score":40,"comments":12"""),
            post(3, "My desk", ""","url":"https://pics.invalid/desk.avif","published":"2026-11-29T09:00:00Z"""", """"score":4,"comments":1"""),
            post(4, "Not safe", ""","url":"https://example.invalid/nsfw","nsfw":true""", """"score":1,"comments":0"""),
        ).joinToString(",")

        /** What a server's own listing holds: a gallery, a video, a note with no title, a picture at an address with no ending. */
        private val local = listOf(
            post(11, "Two by the sea", ""","post_type":"Gallery","url":"http://here.invalid/c/photos/p/11/two-by-the-sea","thumbnail_url":"https://pics.invalid/small.webp","gallery":["https://pics.invalid/one.jpeg","https://pics.invalid/two.jpeg"]""", """"score":9,"comments":0"""),
            post(12, "A short clip", ""","post_type":"Video","url":"https://media.invalid/clip.mp4"""", """"score":3,"comments":1"""),
            post(13, "", ""","post_type":"Discussion","body":"**Morning light** over the harbour\n\nA second line"""", """"score":2,"comments":0"""),
            post(14, "A cat", ""","post_type":"Image","url":"https://pics.invalid/image?id=7","alt_text":"A tabby asleep"""", """"score":5,"comments":2"""),
        ).joinToString(",")

        private val marked = post(21, "Marked", ""","url":"https://pics.invalid/marked.png","nsfw":true""", """"score":1,"comments":0""")

        private fun group(id: Int, name: String, title: String, extra: String = "", children: String = "") =
            """{"id":$id,"name":"$name","title":"$title","local":true,"nsfw":false$extra,"children":[$children]}"""

        private val feeds = listOf(
            group(470, "games", "General gaming", ""","subscriptions_count":40"""),
            group(471, "allgames", "All Gaming Feed", ""","local":false,"ap_domain":"far.invalid","subscriptions_count":12"""),
            group(472, "adult", "Gaming, marked", ""","nsfw":true"""),
        ).joinToString(",")

        private val topics = group(1, "chilling", "Chill", children = group(55, "comics", "Comics") + "," + group(24, "funny", "Funny"))

        private fun community(name: String, title: String, actor: String, local: Boolean, subscribers: Int) =
            """{"community":{"name":"$name","title":"$title","actor_id":"$actor","local":$local,"nsfw":false},"counts":{"subscriptions_count":12,"total_subscriptions_count":$subscribers}}"""

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    val uri = exchange.requestURI
                    val query = uri.rawQuery.orEmpty()
                    asked += uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
                    val here = exchange.localAddress.hostString
                    fun reply(status: Int, body: String) = FeedFediverseSourceTest.reply(exchange, status, body)
                    when {
                        uri.path == "/api/v3/post/list" -> reply(404, "Not found")
                        uri.path == "/api/alpha/post/list" && (query.contains("community_name=nosuch") || query.contains("community_name=quiet")) ->
                            reply(200, """{"posts":[],"next_page":null}""")
                        uri.path == "/api/alpha/post/list" && query.contains("community_name=spicy") ->
                            reply(200, if (query.contains("nsfw=Include")) """{"posts":[$marked]}""" else """{"posts":[]}""")
                        uri.path == "/api/alpha/post/list" && query.startsWith("type_=") -> reply(200, """{"posts":[$local],"next_page":"2"}""")
                        uri.path == "/api/alpha/community" && query == "name=spicy" -> reply(200, """{"community_view":{"community":{"name":"spicy","nsfw":true}}}""")
                        uri.path == "/api/alpha/feed/list" -> reply(200, """{"feeds":[$feeds]}""")
                        uri.path == "/api/alpha/topic/list" -> reply(200, """{"topics":[$topics]}""")
                        uri.path == "/api/alpha/post/list" -> reply(200, """{"posts":[$posts],"next_page":"2"}""")
                        uri.path == "/api/alpha/community" && query == "name=quiet" -> reply(200, """{"community_view":{"community":{"name":"quiet"}}}""")
                        uri.path == "/api/alpha/community" ->
                            reply(400, """{"code":400,"message":"error - unknown community. Please wait a sec and try again.","status":"Bad Request"}""")
                        uri.path == "/api/alpha/search" -> reply(
                            200,
                            """{"comments":[],"communities":[${community("technology", "Technology", "http://$here/c/technology", true, 900)},""" +
                                """${community("technology", "Technology news", "https://lemmy.invalid/c/technology", false, 69000)}""" +
                                // As PieFed: its search returns communities marked NSFW only when asked with nsfw=Include.
                                (if (query.contains("nsfw=Include")) """,{"community":{"name":"nsfwtech","actor_id":"https://lemmy.invalid/c/nsfwtech","nsfw":true},"counts":{}}""" else "") +
                                """],"posts":[]}""",
                        )
                        uri.path == "/api/alpha/community/list" -> reply(200, """{"communities":[${community("world", "World", "https://quokk.invalid/c/world", false, 1278)}]}""")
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
