package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpExchange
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
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource

/**
 * Mastodon and Lemmy as feed sources, against a stub server on the loopback
 * answering both APIs as their public endpoints do - nothing here reaches the
 * network - and Reddit sources an older server left, which are no longer read.
 *
 * Pinned: a hashtag previewed and kept, named after it, each post an entry
 * with its first words for a title, its pictures in its content, boosts and
 * favourites as its score and replies as its comments, a content warning for a
 * title with the post kept behind it, and a boost the same entry as the post;
 * an account looked up by name and its own posts read, one that does not exist
 * said in words; a local timeline asking for local posts; a Lemmy community on
 * another server, sorted as asked, a link post's link the article and its page
 * kept apart, a text post its own content, a picture shown rather than fetched,
 * NSFW left out, a read again updating scores and adding what is new, an edit
 * changing the order; a 429 written on the source and waited out without
 * asking the server again, and the last request of a window waited out the
 * same way; a timeline a server keeps to its members said so; a Reddit
 * source kept with its items, saying why it is not read, refused as a new one
 * and left out of a copy; and what cannot be read as a server, hashtag or
 * community refused in words.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedFediverseSourceTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val feeds: FeedService,
    @Autowired val transfer: FeedTransfer,
    @Autowired val dataSource: DataSource,
    @Autowired val proxies: io.mszymanski.orknux.connector.proxy.ProxyRouter,
    @Autowired val mapper: tools.jackson.databind.ObjectMapper,
) {

    private var workspaceId = 0L
    private val server get() = "http://${stub.address.hostString}:${stub.address.port}"
    private val host get() = stub.address.hostString

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "fediverse-feed-${System.nanoTime()}")).id)
        more = 0
        asked.clear()
    }

    @AfterEach
    fun tearDown() = forget(workspaceId)

    private fun forget(id: Long) {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(id))
        workspaces.deleteById(id)
    }

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) {
        addFeedSource(input: ${'$'}input) { id name kind itemCount lastError mastodon { instance timeline target } lemmy { instance community sort } } }"""

    private fun addMastodon(timeline: String, target: String? = null, instance: String = server) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "MASTODON", "mastodon" to mapOf("instance" to instance, "timeline" to timeline, "target" to target)))
        .execute()

    private fun addLemmy(community: String, sort: String? = null, instance: String = server) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "LEMMY", "lemmy" to mapOf("instance" to instance, "community" to community, "sort" to sort)))
        .execute()

    private fun held() = items.findAll().filter { it.workspaceId == workspaceId }

    @Test
    fun `a hashtag is previewed and kept, each post an entry with its words, pictures and counts`() {
        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedMastodonPreview(workspaceId: ${'$'}w, mastodon: { instance: ${'$'}i, timeline: TAG, target: "#Rust" }) { title url } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            .path("feedMastodonPreview[*].title").entityList(String::class.java)
            .containsExactly("Rust 2.0 is out, with a picture of the crab", "CW: spoilers for the release", "Rust 2.0 is out, with a picture of the crab")
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()
        assertThat(asked.last()).isEqualTo("/api/v1/timelines/tag/rust?limit=40")

        addMastodon("TAG", "#Rust")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("#rust on $host")
            .path("addFeedSource.kind").entity(String::class.java).isEqualTo("MASTODON")
            .path("addFeedSource.mastodon.target").entity(String::class.java).isEqualTo("rust")
            .path("addFeedSource.mastodon.instance").entity(String::class.java).isEqualTo(server)
            // The boost is the post it boosted: two entries, not three.
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("Feed source #rust on $host added")

        val byTitle = held().associateBy { it.title }
        val post = byTitle.getValue("Rust 2.0 is out, with a picture of the crab")
        assertThat(post.link).isEqualTo("https://social.invalid/@alice/1")
        assertThat(post.discussionUrl).isEqualTo(post.link)
        assertThat(post.author).isEqualTo("Alice @alice")
        assertThat(post.points).isEqualTo(7 + 12)
        assertThat(post.commentCount).isEqualTo(3)
        assertThat(post.imageUrl).isEqualTo("https://files.invalid/crab-small.png")
        assertThat(post.content).contains("<img", "https://files.invalid/crab-small.png", "alt=\"A crab\"").doesNotContain("<script")
        assertThat(post.summary).isEqualTo("Rust 2.0 is out, with a picture of the crab")
        val warned = byTitle.getValue("CW: spoilers for the release")
        assertThat(warned.summary).isNull()
        assertThat(warned.content).contains("It has a crab.")
        // The post is its own article, however short: its page is not fetched.
        graphQlTester.document("""{ feedArticle(itemId: ${post.id}) { fromFeed problem html } }""").execute()
            .path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(true)
            .path("feedArticle.problem").valueIsNull()
    }

    @Test
    fun `an account is looked up by name and its own posts read, and one that does not exist is said in words`() {
        addMastodon("ACCOUNT", "https://$host/@alice")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("@alice@$host")
            .path("addFeedSource.mastodon.target").entity(String::class.java).isEqualTo("alice")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
        assertThat(asked).contains("/api/v1/accounts/lookup?acct=alice", "/api/v1/accounts/109/statuses?exclude_replies=true&limit=40")

        addMastodon("ACCOUNT", "@nobody").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseRefused")
            assertThat(errors.single().message).isEqualTo("$host knows no account @nobody")
        }
        // An account on another server is asked of this one by its whole name.
        addMastodon("ACCOUNT", "@bob@far.invalid").path("addFeedSource.name").entity(String::class.java).isEqualTo("@bob@far.invalid")
        assertThat(asked).contains("/api/v1/accounts/lookup?acct=bob%40far.invalid")

        addMastodon("LOCAL").path("addFeedSource.name").entity(String::class.java).isEqualTo("$host, local")
        assertThat(asked.last()).isEqualTo("/api/v1/timelines/public?local=true&limit=40")
        addMastodon("PUBLIC").path("addFeedSource.name").entity(String::class.java).isEqualTo("$host, federated")
        assertThat(asked.last()).isEqualTo("/api/v1/timelines/public?limit=40")
    }

    @Test
    fun `a Lemmy community is read as asked, a link post's article and page kept apart, and read again`() {
        graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}i: String!) { feedLemmyPreview(workspaceId: ${'$'}w, lemmy: { instance: ${'$'}i, community: "!technology@lemmy.invalid" }) { title url } }""",
        ).variable("w", workspaceId).variable("i", server).execute()
            .path("feedLemmyPreview[*].title").entityList(String::class.java).containsExactly("A new model", "What I run at home", "My desk")
        assertThat(asked.last()).isEqualTo("/api/v3/post/list?community_name=technology%40lemmy.invalid&sort=Hot&limit=40")

        val id = addLemmy("https://lemmy.invalid/c/technology", sort = "TOP_DAY")
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("!technology@lemmy.invalid")
            .path("addFeedSource.lemmy.community").entity(String::class.java).isEqualTo("technology@lemmy.invalid")
            .path("addFeedSource.lemmy.sort").entity(String::class.java).isEqualTo("TOP_DAY")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
            .path("addFeedSource.id").entity(String::class.java).get()
        assertThat(asked.last()).contains("sort=TopDay")

        val byTitle = held().associateBy { it.title }
        val link = byTitle.getValue("A new model")
        assertThat(link.link).isEqualTo("https://example.invalid/model")
        assertThat(link.discussionUrl).isEqualTo("$server/post/1")
        assertThat(link.points).isEqualTo(120)
        assertThat(link.commentCount).isEqualTo(33)
        assertThat(link.author).isEqualTo("@someone@lemmy.invalid")
        assertThat(link.imageUrl).isEqualTo("https://lemmy.invalid/pictrs/thumb.jpg")
        assertThat(link.publishedAt).isEqualTo(OffsetDateTime.parse("2026-12-01T10:00:00Z"))
        val text = byTitle.getValue("What I run at home")
        assertThat(text.link).isEqualTo(text.discussionUrl)
        assertThat(text.content).contains("<strong>two</strong> GPUs").doesNotContain("<script")
        // Markup a stranger wrote is text, never markup.
        assertThat(text.summary).isEqualTo("I run it on two GPUs. <script>alert(1)</script>")
        // 0.18 said its times without an offset, in UTC.
        assertThat(text.publishedAt).isEqualTo(OffsetDateTime.parse("2026-11-30T09:00:00Z"))
        val picture = byTitle.getValue("My desk")
        assertThat(picture.link).isEqualTo("$server/post/3")
        assertThat(picture.content).contains("<img", "https://pics.invalid/desk.jpg")
        assertThat(byTitle).doesNotContainKey("Not safe")

        more = 1
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount lastError } }""").execute()
            .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(4)
            .path("refreshFeedSource.lastError").valueIsNull()
        assertThat(held().single { it.title == "A new model" }.points).isEqualTo(121)

        graphQlTester.document(
            """mutation(${'$'}i: String!) { updateFeedSource(id: $id, lemmy: { instance: ${'$'}i, community: "technology@lemmy.invalid", sort: NEW }) { lemmy { sort } itemCount } }""",
        ).variable("i", server).execute()
            .path("updateFeedSource.lemmy.sort").entity(String::class.java).isEqualTo("NEW")
            .path("updateFeedSource.itemCount").entity(Int::class.java).isEqualTo(4)
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        assertThat(asked.last()).contains("sort=New")

        addLemmy("nope").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseRefused")
            assertThat(errors.single().message).isEqualTo("$host knows no community !nope")
        }
    }

    @Test
    fun `a 429 is written on the source and waited out without asking the server again`() {
        val limited = Stub()
        try {
            val id = addMastodon("LOCAL", instance = limited.base).path("addFeedSource.id").entity(String::class.java).get()
            limited.status = 429
            limited.headers = mapOf("Retry-After" to "30")
            graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount lastError } }""").execute()
                .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
                .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("429").contains("30s") })
            val before = limited.asked.size
            limited.status = 200
            graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute()
                .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("asked to wait") })
            assertThat(limited.asked).hasSize(before)
        } finally {
            limited.stop()
        }
    }

    @Test
    fun `a timeline a server keeps to its members is said so in words`() {
        val closed = Stub()
        try {
            closed.status = 422
            addMastodon("LOCAL", instance = closed.base).errors().satisfy { errors ->
                // Plainly, with what can be read instead; the server's own words stay as a detail, not the sentence.
                assertThat(errors.single().extensions?.get("code")).isEqualTo("FediverseMembersOnly")
                assertThat(errors.single().message)
                    .isEqualTo("$host shows this timeline only to accounts signed in to it. A hashtag or an account's posts can be read there instead.")
                @Suppress("UNCHECKED_CAST")
                val arguments = errors.single().extensions?.get("arguments") as Map<String, Any?>
                assertThat(arguments["server"]).isEqualTo(host)
                assertThat(arguments["detail"] as String).contains("answered 422")
            }
        } finally {
            closed.stop()
        }
    }

    @Test
    fun `the last request a window allows is waited out until the window resets`() {
        val window = Stub()
        try {
            window.headers = mapOf("X-RateLimit-Remaining" to "0", "X-RateLimit-Reset" to OffsetDateTime.now().plusMinutes(2).toString())
            val id = addMastodon("LOCAL", instance = window.base)
                .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(1)
                .path("addFeedSource.id").entity(String::class.java).get()
            graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute()
                .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("asked to wait") })
            assertThat(window.asked).hasSize(1)
        } finally {
            window.stop()
        }
    }

    @Test
    fun `a Reddit source is kept with its items, says why it is not read, and is refused as a new one`() {
        val jdbc = JdbcTemplate(dataSource)
        jdbc.update(
            "INSERT INTO feed_source (workspace_id, kind, name, reddit_target, created_by) VALUES (?, 'REDDIT', 'r/LocalLLaMA', 'r/LocalLLaMA', 'alice')",
            workspaceId,
        )
        val reddit = sources.findByWorkspaceIdOrderByNameAsc(workspaceId).single()
        assertThat(reddit.kind).isEqualTo(FeedSourceKind.REDDIT)
        items.save(FeedItem(sourceId = requireNotNull(reddit.id), workspaceId = workspaceId, guid = "reddit:t3_a", title = "Kept post", publishedAt = OffsetDateTime.now()))

        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { kind lastError itemCount } }""").execute()
            .path("feedSources[0].kind").entity(String::class.java).isEqualTo("REDDIT")
            .path("feedSources[0].lastError").entity(String::class.java).isEqualTo(REDDIT_RETIRED)
            .path("feedSources[0].itemCount").entity(Int::class.java).isEqualTo(1)
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId) { items { title } } }""").execute()
            .path("feedItems.items[*].title").entityList(String::class.java).containsExactly("Kept post")
        // Refresh reads nothing and changes nothing; the clock never finds it due.
        graphQlTester.document("""mutation { refreshFeedSource(id: ${reddit.id}) { lastError itemCount } }""").execute()
            .path("refreshFeedSource.lastError").entity(String::class.java).isEqualTo(REDDIT_RETIRED)
        assertThat(feeds.isDue(sources.findById(requireNotNull(reddit.id)).get(), OffsetDateTime.now())).isFalse()
        // Renamed, with what it read left as it was - the CHECK on what a Reddit source reads still holds.
        graphQlTester.document("""mutation { updateFeedSource(id: ${reddit.id}, name: "Old Reddit") { name } }""").execute()
            .path("updateFeedSource.name").entity(String::class.java).isEqualTo("Old Reddit")
        assertThat(jdbc.queryForObject("SELECT reddit_target FROM feed_source WHERE id = ?", String::class.java, reddit.id)).isEqualTo("r/LocalLLaMA")

        graphQlTester.document(add).variable("input", mapOf("workspaceId" to workspaceId, "kind" to "REDDIT", "name" to "r/new")).execute()
            .errors().satisfy { errors -> assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedRedditRetired") }

        // A copy carries the Mastodon source and leaves the Reddit one out, saying so.
        addMastodon("TAG", "rust")
        val into = requireNotNull(workspaces.save(Workspace(name = "fediverse-copy-${System.nanoTime()}")).id)
        try {
            val notes = mutableListOf<String>()
            assertThat(transfer.write(into, transfer.read(workspaceId), "alice", notes)).isEqualTo(1)
            assertThat(notes).containsExactly("the feed Old Reddit was left out: Reddit is no longer read")
            val copied = sources.findByWorkspaceIdOrderByNameAsc(into).single()
            assertThat(copied.kind).isEqualTo(FeedSourceKind.MASTODON)
            assertThat(copied.fediverseInstance).isEqualTo(server)
            assertThat(copied.fediverseTarget).isEqualTo("rust")
            assertThat(copied.mastodonTimeline).isEqualTo(FeedMastodonTimeline.TAG)
        } finally {
            forget(into)
        }

        graphQlTester.document("""mutation { deleteFeedSource(id: ${reddit.id}) }""").execute().path("deleteFeedSource").entity(Boolean::class.java).isEqualTo(true)
    }

    @Test
    fun `what cannot be read as a server, a hashtag or a community is refused in words`() {
        addMastodon("TAG", "#rust", instance = "not a server").errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()
        addMastodon("TAG", null).errors().expect { it.message == "A hashtag source needs the hashtag: #rust" }.verify()
        addMastodon("TAG", "two words").errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()
        addLemmy("not/a community").errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()
        assertThat(asked).isEmpty()
    }

    /**
     * A file is anybody's JSON. A Mastodon source with no timeline, or a Lemmy
     * one with no server, met the table's CHECK and the refusal undid the whole
     * import; each is left out with a note instead, as a workflow source whose
     * workflow did not come is, and the rest of the file comes.
     */
    @Test
    fun `an imported fediverse source that does not say what it reads is left out, and the rest comes`() {
        fun source(kind: FeedSourceKind, name: String, instance: String?, target: String?, timeline: FeedMastodonTimeline?) = FeedTransfer.Source(
            kind = kind, name = name, url = null, siteUrl = null, workflow = null, fetchMinutes = null, searchQuery = null, searchNews = false,
            fediverseInstance = instance, fediverseTarget = target, mastodonTimeline = timeline, lemmySort = null, createdBy = "alice", items = emptyList(),
        )
        val notes = mutableListOf<String>()
        val written = transfer.write(
            workspaceId,
            listOf(
                source(FeedSourceKind.MASTODON, "No timeline", server, "rust", null),
                source(FeedSourceKind.LEMMY, "No server", null, "technology", null),
                source(FeedSourceKind.LEMMY, "Fine", server, "Technology", null),
            ),
            "alice",
            notes,
        )
        assertThat(written).isEqualTo(1)
        assertThat(notes).hasSize(2)
        assertThat(notes[0]).startsWith("the feed No timeline was left out: A Mastodon source needs a timeline")
        assertThat(notes[1]).startsWith("the feed No server was left out: Say which server to read")
        val kept = sources.findByWorkspaceIdOrderByNameAsc(workspaceId).single()
        assertThat(kept.name to kept.fediverseTarget).isEqualTo("Fine" to "technology")
        assertThat(kept.lemmySort).isEqualTo(FeedLemmySort.HOT)
    }

    /**
     * The fetch's time holds the whole answer, body included. The request's
     * own timeout ends at the headers, so a server that sent them and then
     * trickled its body kept the reader for as long as it went on.
     */
    @Test
    fun `a server that sends its headers and then stalls is given up on within the fetch time`() {
        val stalling = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            createContext("/") { exchange ->
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 1_000)
                runCatching {
                    exchange.responseBody.write("[".toByteArray())
                    exchange.responseBody.flush()
                    Thread.sleep(8_000)
                }
                exchange.close()
            }
            start()
        }
        try {
            val quick = FediverseApi(proxies, mapper) { if (it == io.mszymanski.orknux.server.tuning.Tunable.FEED_FETCH_SECONDS) 1 else it.fallback }
            val began = System.nanoTime()
            val refused = org.junit.jupiter.api.assertThrows<FediverseRefusedException> {
                quick.get("http://${stalling.address.hostString}:${stalling.address.port}", "/api/v1/timelines/public")
            }
            assertThat(refused.message).contains("did not answer within 1s")
            assertThat((System.nanoTime() - began) / 1_000_000).isLessThan(5_000)
        } finally {
            stalling.stop(0)
        }
    }

    /** A server told to wait is forgotten once its time is up, rather than kept for as long as the process runs. */
    @Test
    fun `a wait that has run out is forgotten`() {
        val limited = Stub()
        try {
            limited.status = 429
            limited.headers = mapOf("Retry-After" to "1")
            val api = FediverseApi(proxies, mapper)
            org.junit.jupiter.api.assertThrows<FediverseRefusedException> { api.get(limited.base, "/api/v1/timelines/public") }
            assertThat(api.waiting()).isEqualTo(1)
            Thread.sleep(1_100)
            api.get(server, "/api/v1/timelines/public")
            assertThat(api.waiting()).isZero()
        } finally {
            limited.stop()
        }
    }

    /** A server of its own for a test that makes it wait, so the wait does not reach the shared stub. */
    private class Stub {
        @Volatile var status = 200
        @Volatile var headers: Map<String, String> = emptyMap()
        val asked = CopyOnWriteArrayList<String>()
        private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                asked += exchange.requestURI.toString()
                reply(exchange, status, if (status == 200) "[${toot("1", "Local news", "local")}]" else """{"error":"Too many requests"}""", headers)
            }
            start()
        }
        val base get() = "http://${server.address.hostString}:${server.address.port}"
        fun stop() = server.stop(0)
    }

    companion object {
        @Volatile private var more = 0

        /** Each path asked of the shared stub, with its query. */
        private val asked = CopyOnWriteArrayList<String>()

        fun reply(exchange: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }

        fun toot(id: String, text: String, account: String, extra: String = "") =
            """{"id":"$id","uri":"https://social.invalid/users/$account/statuses/$id","url":"https://social.invalid/@$account/$id",""" +
                """"created_at":"2026-12-0${id.last()}T10:00:00.000Z","content":"<p>$text</p>","spoiler_text":"",""" +
                """"account":{"acct":"$account","display_name":"${account.replaceFirstChar { it.uppercase() }}"},""" +
                """"reblogs_count":7,"favourites_count":12,"replies_count":3,"media_attachments":[],"reblog":null$extra}"""

        private fun tag(): String {
            val crab = toot("1", "Rust 2.0 is out, with a picture of the crab<script>alert(1)</script>", "alice")
                .replace(""""media_attachments":[]""", """"media_attachments":[{"type":"image","url":"https://files.invalid/crab.png","preview_url":"https://files.invalid/crab-small.png","description":"A crab"}]""")
            val warned = toot("2", "It has a crab.", "bob").replace("\"spoiler_text\":\"\"", "\"spoiler_text\":\"spoilers for the release\"")
            val boost = """{"id":"3","uri":"https://social.invalid/users/carol/statuses/3/activity","url":null,"created_at":"2026-12-03T10:00:00.000Z",""" +
                """"content":"","account":{"acct":"carol"},"reblog":$crab}"""
            return "[$crab,$warned,$boost]"
        }

        private fun lemmyPost(id: Int, name: String, post: String, counts: String) =
            """{"post":{"id":$id,"name":"$name","ap_id":"https://lemmy.invalid/post/$id","nsfw":false,"removed":false,"deleted":false$post},""" +
                """"creator":{"name":"someone","actor_id":"https://lemmy.invalid/u/someone"},"community":{"name":"technology"},"counts":{$counts}}"""

        private fun lemmy(): String {
            val posts = buildList {
                if (more > 0) add(lemmyPost(9, "Fresh news", ""","url":"https://example.invalid/fresh","published":"2026-12-02T10:00:00Z"""", """"score":5,"comments":0"""))
                add(lemmyPost(1, "A new model", ""","url":"https://example.invalid/model","thumbnail_url":"https://lemmy.invalid/pictrs/thumb.jpg","published":"2026-12-01T10:00:00Z"""", """"score":${120 + more},"comments":33"""))
                add(lemmyPost(2, "What I run at home", ""","body":"I run it on **two** GPUs. <script>alert(1)</script>","published":"2026-11-30T09:00:00.000000"""", """"score":40,"comments":12"""))
                add(lemmyPost(3, "My desk", ""","url":"https://pics.invalid/desk.jpg","published":"2026-11-29T09:00:00Z"""", """"score":4,"comments":1"""))
                add(lemmyPost(4, "Not safe", ""","url":"https://example.invalid/nsfw","published":"2026-11-28T09:00:00Z","nsfw":true""", """"score":1,"comments":0"""))
            }
            return """{"posts":[${posts.joinToString(",")}]}"""
        }

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                createContext("/") { exchange ->
                    val uri = exchange.requestURI
                    val said = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
                    asked += said
                    when {
                        uri.path.startsWith("/api/v1/timelines/tag/") -> reply(exchange, 200, tag())
                        uri.path == "/api/v1/timelines/public" -> reply(exchange, 200, "[${toot("4", "Local news", "dave")}]")
                        uri.path == "/api/v1/accounts/lookup" && uri.rawQuery == "acct=alice" -> reply(exchange, 200, """{"id":"109","acct":"alice"}""")
                        uri.path == "/api/v1/accounts/lookup" && uri.rawQuery == "acct=bob%40far.invalid" -> reply(exchange, 200, """{"id":"110","acct":"bob@far.invalid"}""")
                        uri.path == "/api/v1/accounts/lookup" -> reply(exchange, 404, """{"error":"Record not found"}""")
                        uri.path.startsWith("/api/v1/accounts/") -> reply(exchange, 200, "[${toot("5", "My own post", "alice")}]")
                        uri.path == "/api/v3/post/list" && uri.rawQuery.orEmpty().startsWith("community_name=nope") ->
                            reply(exchange, 404, """{"error":"couldnt_find_community"}""")
                        uri.path == "/api/v3/post/list" -> reply(exchange, 200, lemmy())
                        else -> reply(exchange, 404, """{"error":"Not found"}""")
                    }
                }
                start()
            }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)
    }
}
