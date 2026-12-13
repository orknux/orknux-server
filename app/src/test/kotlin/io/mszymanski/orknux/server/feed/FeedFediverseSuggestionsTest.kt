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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What the Add a source dialog's Lemmy community, hashtag and account fields
 * are offered as somebody types, against a stub answering both APIs on the
 * loopback as their public endpoints do - nothing here reaches the network.
 *
 * Pinned: a Lemmy search asked for what was typed, its rows as the field takes
 * them - a community of another server as `name@host` - with title and
 * subscribers, NSFW left out and `!name@host` narrowed to that host; an empty
 * field asking for the server's biggest communities; hashtags searched with a
 * week's use summed, and a server that keeps search to members offering its
 * trending hashtags narrowed by what was typed; accounts searched, and an empty
 * account field asking nothing; every list held to
 * `feed.fediverse.suggestions`; a server that refuses, answers 429 or is not a
 * server answering nothing rather than an error; and nobody who cannot see the
 * workspace asking anything.
 */
@SpringBootTest(properties = ["orknux.tuning.feed.fediverse.suggestions=3"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedFediverseSuggestionsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var workspaceId = 0L
    private val asked = CopyOnWriteArrayList<String>()

    /** What the stub's search answers with: 200, or a status a server that keeps search to its members gives. */
    @Volatile private var searchStatus = 200

    @Volatile private var everything = 200

    private val stub: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val uri = exchange.requestURI
            asked += uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
            val query = uri.rawQuery.orEmpty()
            when {
                everything != 200 -> FeedFediverseSourceTest.reply(exchange, everything, """{"error":"Too many requests"}""")
                uri.path == "/api/v3/search" -> FeedFediverseSourceTest.reply(exchange, 200, """{"type_":"Communities","communities":[${communities()}],"posts":[]}""")
                uri.path == "/api/v3/community/list" -> FeedFediverseSourceTest.reply(exchange, 200, """{"communities":[${community("world", "World News", "https://$host/c/world", true, 9000)}]}""")
                uri.path == "/api/v2/search" && searchStatus != 200 ->
                    FeedFediverseSourceTest.reply(exchange, searchStatus, """{"error":"This method requires an authenticated user"}""")
                uri.path == "/api/v2/search" && query.contains("type=hashtags") -> FeedFediverseSourceTest.reply(exchange, 200, """{"accounts":[],"statuses":[],"hashtags":[${tag("rust", 3, 4)},${tag("rustlang", 1, 1)}]}""")
                uri.path == "/api/v2/search" && query.contains("type=accounts") -> FeedFediverseSourceTest.reply(exchange, 200, """{"accounts":[${account("Gargron", "Eugen", 300)},${account("gar@far.invalid", "", 5)}],"hashtags":[]}""")
                uri.path == "/api/v1/trends/tags" -> FeedFediverseSourceTest.reply(exchange, 200, "[${tag("Caturday", 50, 60)},${tag("rustconf", 2, 2)},${tag("art", 9, 9)}]")
                else -> FeedFediverseSourceTest.reply(exchange, 404, """{"error":"Not found"}""")
            }
        }
        start()
    }
    private val server get() = "http://${stub.address.hostString}:${stub.address.port}"
    private val host get() = stub.address.hostString

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "fediverse-suggest-${System.nanoTime()}")).id)
    }

    @AfterEach
    fun tearDown() {
        stub.stop(0)
        workspaces.deleteById(workspaceId)
    }

    private fun suggest(what: String, prefix: String?, instance: String = server) = graphQlTester.document(
        """query(${'$'}w: ID!, ${'$'}what: FeedFediverseSuggestionWhat!, ${'$'}i: String!, ${'$'}p: String) {
            feedFediverseSuggestions(workspaceId: ${'$'}w, what: ${'$'}what, instance: ${'$'}i, prefix: ${'$'}p) { value title followers uses } }""",
    ).variable("w", workspaceId).variable("what", what).variable("i", instance).variable("p", prefix).execute()

    @Suppress("UNCHECKED_CAST")
    private fun rows(what: String, prefix: String?, instance: String = server): List<Map<String, Any?>> =
        suggest(what, prefix, instance).path("feedFediverseSuggestions").entity(List::class.java).get() as List<Map<String, Any?>>

    @Test
    fun `a Lemmy community is searched for, another server's written as name at host, NSFW left out`() {
        val found = rows("COMMUNITY", "tech")
        assertThat(asked.single()).isEqualTo("/api/v3/search?q=tech&type_=Communities&listing_type=All&sort=TopAll&limit=3")
        assertThat(found.map { it["value"] }).containsExactly("technology", "technology@lemmy.invalid", "techsupport")
        assertThat(found[0]).isEqualTo(mapOf("value" to "technology", "title" to "Technology", "followers" to 91000, "uses" to null))
        // A title that only repeats the name says nothing.
        assertThat(found[2]["title"]).isNull()

        asked.clear()
        assertThat(rows("COMMUNITY", "!tech@lemmy.inv").map { it["value"] }).containsExactly("technology@lemmy.invalid")
        assertThat(asked.single()).startsWith("/api/v3/search?q=tech&")
    }

    @Test
    fun `an empty community field offers the server's biggest communities`() {
        assertThat(rows("COMMUNITY", "").map { it["value"] }).containsExactly("world")
        assertThat(asked.single()).isEqualTo("/api/v3/community/list?type_=All&sort=TopAll&limit=3")
    }

    @Test
    fun `hashtags are searched for with a week's use, and a server that keeps search to members offers its trends`() {
        val found = rows("HASHTAG", "#rust")
        assertThat(asked.single()).isEqualTo("/api/v2/search?q=rust&type=hashtags&limit=3")
        assertThat(found.map { it["value"] to it["uses"] }).containsExactly("rust" to 7 * 3 + 4 - 3, "rustlang" to 7)

        asked.clear()
        searchStatus = 401
        assertThat(rows("HASHTAG", "RUST").map { it["value"] }).containsExactly("rustconf")
        assertThat(asked).containsExactly("/api/v2/search?q=RUST&type=hashtags&limit=3", "/api/v1/trends/tags?limit=20")

        asked.clear()
        assertThat(rows("HASHTAG", null).map { it["value"] }).containsExactly("Caturday", "rustconf", "art")
        assertThat(asked).containsExactly("/api/v1/trends/tags?limit=20")
    }

    @Test
    fun `accounts are searched for, and an empty field asks nothing`() {
        val found = rows("ACCOUNT", "@gar")
        assertThat(asked.single()).isEqualTo("/api/v2/search?q=gar&type=accounts&limit=3")
        assertThat(found).containsExactly(
            mapOf("value" to "Gargron", "title" to "Eugen", "followers" to 300, "uses" to null),
            mapOf("value" to "gar@far.invalid", "title" to null, "followers" to 5, "uses" to null),
        )
        asked.clear()
        assertThat(rows("ACCOUNT", " ")).isEmpty()
        assertThat(asked).isEmpty()
    }

    @Test
    fun `a server that refuses, asks to wait or is not a server yet answers no suggestions rather than an error`() {
        everything = 500
        assertThat(rows("COMMUNITY", "tech")).isEmpty()
        everything = 429
        assertThat(rows("HASHTAG", "rust")).isEmpty()
        assertThat(rows("ACCOUNT", "gar")).isEmpty()
        assertThat(rows("COMMUNITY", "tech", instance = "mastodon.soc ial")).isEmpty()
        assertThat(rows("COMMUNITY", "tech", instance = "")).isEmpty()
        // The 429 is waited out: only the first of the three reached the server.
        assertThat(asked.filter { it.startsWith("/api/v2/") }).hasSize(1)
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace asks nothing`() {
        suggest("COMMUNITY", "tech").errors().expect { true }.verify()
        assertThat(asked).isEmpty()
    }

    private fun community(name: String, title: String, actor: String, local: Boolean, subscribers: Int, nsfw: Boolean = false) =
        """{"community":{"id":1,"name":"$name","title":"$title","actor_id":"$actor","local":$local,"nsfw":$nsfw,"removed":false,"deleted":false,"description":"long"},""" +
            """"counts":{"subscribers":$subscribers,"posts":10}}"""

    private fun communities() = listOf(
        community("technology", "Technology", "https://$host/c/technology", true, 91000),
        community("technology", "Technology", "https://lemmy.invalid/c/technology", false, 5000),
        community("techporn", "Tech porn", "https://$host/c/techporn", true, 800, nsfw = true),
        community("techsupport", "techsupport", "https://$host/c/techsupport", true, 70),
        community("techno", "Techno", "https://$host/c/techno", true, 10),
    ).joinToString(",")

    /** A hashtag with a week of history: [first] uses on the newest day and [rest] on each of the six before. */
    private fun tag(name: String, rest: Int, first: Int) =
        """{"name":"$name","url":"https://social.invalid/tags/$name","history":[{"day":"1","uses":"$first","accounts":"1"}""" +
            (1..6).joinToString("") { """,{"day":"${it + 1}","uses":"$rest","accounts":"1"}""" } + "]}"

    private fun account(acct: String, name: String, followers: Int) =
        """{"id":"1","username":"${acct.substringBefore('@')}","acct":"$acct","display_name":"$name","followers_count":$followers}"""
}
