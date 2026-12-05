package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.VariableType
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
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
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Reddit as a feed source, against a stub Reddit standing at
 * ORKNUX_REDDIT_TOKEN_URL and ORKNUX_REDDIT_API_URL: an application-only token
 * for the workspace's app, and a listing read with it.
 *
 * Pinned: the app set with its secret as its own copy and as a workspace
 * variable, audited; a subreddit pasted as an address, previewed and kept,
 * named r/name; a link post's link the article and its thread kept apart, a
 * self post's text its content, points and comments on the item, NSFW skipped
 * unless asked for; a read again merging what is new and updating what is
 * not; the token asked for once and asked again once it lapses; a 429 written on
 * the source and waited out without asking Reddit again; a user's posts and a
 * search within a subreddit asking the right listings; and no app refused in
 * words with its code.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedRedditSourceTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val apps: WorkspaceRedditRepository,
) {

    private var workspaceId = 0L

    /** Each test its own app, so a token or a wait one keeps does not carry into the next. */
    private val clientId get() = "app-$workspaceId"

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "reddit-feed-${System.nanoTime()}")).id)
        more = 0
        expiresIn = 3600
        limited = false
        asked.clear()
        tokensGiven.clear()
    }

    @AfterEach
    fun tearDown() {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
        apps.findById(workspaceId).ifPresent { apps.delete(it) }
        variables.deleteAll(variables.findAll().filter { it.workspaceId == workspaceId })
        catalogs.deleteAll(catalogs.findAll().filter { it.workspaceId == workspaceId })
        workspaces.deleteById(workspaceId)
    }

    private fun setApp(secret: String = "\"s3cret\"", variable: Long? = null) = graphQlTester.document(
        """mutation { setWorkspaceReddit(workspaceId: $workspaceId, clientId: "$clientId",
             ${if (variable != null) "clientSecretVariableId: $variable" else "clientSecret: $secret"}) {
             clientId secretSet clientSecretVariableId clientSecretVariableName ready } }""",
    ).execute()

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) {
        addFeedSource(input: ${'$'}input) { id name kind itemCount lastError reddit { target query sort time nsfw } } }"""

    private fun addReddit(fields: Map<String, Any?>) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "REDDIT") + fields).execute()

    @Test
    fun `a subreddit pasted as an address is previewed and kept, its posts the items`() {
        setApp().path("setWorkspaceReddit.ready").entity(Boolean::class.java).isEqualTo(true)
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("Reddit changed: client id set, secret set")

        graphQlTester.document(
            """query(${'$'}w: ID!) { feedRedditPreview(workspaceId: ${'$'}w, reddit: { target: "https://www.reddit.com/r/LocalLLaMA/", sort: NEW }) { title url } }""",
        ).variable("w", workspaceId).execute()
            .path("feedRedditPreview[*].title").entityList(String::class.java).containsExactly("A new model", "What I run at home")
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()
        assertThat(asked.last()).startsWith("/r/LocalLLaMA/new?").contains("raw_json=1")

        val made = addReddit(mapOf("redditTarget" to "r/LocalLLaMA", "redditSort" to "TOP", "redditTime" to "MONTH"))
        made.path("addFeedSource.name").entity(String::class.java).isEqualTo("r/LocalLLaMA")
            .path("addFeedSource.kind").entity(String::class.java).isEqualTo("REDDIT")
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
            .path("addFeedSource.reddit.time").entity(String::class.java).isEqualTo("MONTH")
        assertThat(asked.last()).startsWith("/r/LocalLLaMA/top?").contains("t=month")

        val held = items.findAll().filter { it.workspaceId == workspaceId }.associateBy { it.title }
        val link = held.getValue("A new model")
        assertThat(link.link).isEqualTo("https://example.invalid/model")
        assertThat(link.discussionUrl).isEqualTo("https://www.reddit.com/r/LocalLLaMA/comments/aaa/a_new_model/")
        assertThat(link.points).isEqualTo(120)
        assertThat(link.commentCount).isEqualTo(33)
        assertThat(link.author).isEqualTo("u/someone")
        val self = held.getValue("What I run at home")
        assertThat(self.link).isEqualTo(self.discussionUrl)
        assertThat(self.content).contains("<strong>two</strong> GPUs").doesNotContain("&lt;")
        assertThat(self.summary).isEqualTo("I run it on two GPUs.")
        assertThat(held).doesNotContainKey("Not safe")
        // The self post's text is its article, however short: its thread is not fetched.
        graphQlTester.document("""{ feedArticle(itemId: ${self.id}) { fromFeed html problem } }""").execute()
            .path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(true)
            .path("feedArticle.problem").valueIsNull()
            .path("feedArticle.html").entity(String::class.java).satisfies({ assertThat(it).contains("<strong>two</strong>") })
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("Feed source r/LocalLLaMA added")

        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId) { items { title discussionUrl points commentCount } } }""").execute()
            .path("feedItems.items[*].points").entityList(Int::class.java).contains(120)
    }

    @Test
    fun `a read again adds what is new and updates what it had, and the token is asked for once until it lapses`() {
        setApp()
        val id = addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).path("addFeedSource.id").entity(String::class.java).get()
        more = 1
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount lastError } }""").execute()
            .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
            .path("refreshFeedSource.lastError").valueIsNull()
        assertThat(items.findAll().first { it.workspaceId == workspaceId && it.title == "A new model" }.points).isEqualTo(121)
        assertThat(tokensGiven[clientId]).isEqualTo(1)
        assertThat(asked.filter { it.startsWith("/r/") }).allMatch { it.endsWith("|bearer tok-$clientId-1") }

        // A token Reddit says lasts a minute and a second is kept for a second: the next read asks for another.
        expiresIn = 61
        apps.save(apps.findById(workspaceId).get().apply { clientId = "app2-$workspaceId" })
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        Thread.sleep(1_200)
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        assertThat(tokensGiven["app2-$workspaceId"]).isEqualTo(2)
    }

    @Test
    fun `a 429 is written on the source and waited out without asking Reddit again`() {
        setApp()
        val id = addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).path("addFeedSource.id").entity(String::class.java).get()
        limited = true
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { itemCount lastError } }""").execute()
            .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
            .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("429").contains("30s") })
        val before = asked.size
        limited = false
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute()
            .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("asked to wait") })
        assertThat(asked).hasSize(before)
    }

    @Test
    fun `NSFW posts are kept only where the source asks, and a user and a search ask their own listings`() {
        setApp()
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA", "redditNsfw" to true, "name" to "With all"))
            .path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
        addReddit(mapOf("redditTarget" to "/user/someone/", "redditSort" to "NEW"))
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("u/someone")
        assertThat(asked.last()).startsWith("/user/someone/submitted?sort=new")
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA", "redditQuery" to "qwen 4"))
            .path("addFeedSource.name").entity(String::class.java).isEqualTo("r/LocalLLaMA: qwen 4")
        assertThat(asked.last()).startsWith("/r/LocalLLaMA/search?q=qwen+4&restrict_sr=1")
        addReddit(mapOf("redditQuery" to "qwen")).path("addFeedSource.name").entity(String::class.java).isEqualTo("Reddit: qwen")
        assertThat(asked.last()).startsWith("/search?q=qwen&")
        addReddit(mapOf("redditTarget" to "not a sub!")).errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" }.verify()
    }

    @Test
    fun `the secret can be a workspace variable, and no app is refused in words with its code`() {
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("RedditUnavailable")
            assertThat(errors.single().message).contains("no Reddit app")
        }
        graphQlTester.document("""{ workspaceReddit(workspaceId: $workspaceId) { ready secretSet } }""").execute()
            .path("workspaceReddit.ready").entity(Boolean::class.java).isEqualTo(false)

        val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Keys")).id)
        val secret = requireNotNull(
            variables.save(
                WorkspaceVariable(workspaceId = workspaceId, catalogId = catalog, name = "REDDIT_SECRET", type = VariableType.STRING, kind = VariableKind.SECRET, value = "s3cret"),
            ).id,
        )
        setApp(variable = secret)
            .path("setWorkspaceReddit.clientSecretVariableName").entity(String::class.java).isEqualTo("REDDIT_SECRET")
            .path("setWorkspaceReddit.secretSet").entity(Boolean::class.java).isEqualTo(false)
            .path("setWorkspaceReddit.ready").entity(Boolean::class.java).isEqualTo(true)
        assertThat(apps.findById(workspaceId).get().clientSecret).isNull()
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("Reddit changed: client id set, secret read from REDDIT_SECRET")
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace can neither read nor set its Reddit app`() {
        graphQlTester.document("""{ workspaceReddit(workspaceId: $workspaceId) { ready } }""").execute().errors().expect { true }.verify()
        setApp().errors().expect { true }.verify()
    }

    companion object {
        @Volatile private var more = 0
        @Volatile private var expiresIn = 3600
        @Volatile private var limited = false

        /** Each listing asked for, as `path|authorization`. */
        private val asked = CopyOnWriteArrayList<String>()
        private val tokensGiven = ConcurrentHashMap<String, Int>()

        private fun post(id: String, title: String, extra: String) =
            """{"kind":"t3","data":{"name":"t3_$id","title":"$title","permalink":"/r/LocalLLaMA/comments/$id/${title.lowercase().replace(' ', '_')}/",$extra}}"""

        private fun listing(): String {
            val posts = buildList {
                if (more > 0) add(post("ccc", "Fresh news", """"url":"https://example.invalid/fresh","is_self":false,"author":"other","score":5,"num_comments":0,"created_utc":1764900000.0,"over_18":false"""))
                add(post("aaa", "A new model", """"url":"https://example.invalid/model","is_self":false,"author":"someone","score":${120 + more},"num_comments":33,"created_utc":1764800000.0,"over_18":false"""))
                add(post("bbb", "What I run at home", """"url":"https://www.reddit.com/r/LocalLLaMA/comments/bbb/","is_self":true,"selftext":"I run it on two GPUs.","selftext_html":"&lt;div&gt;&lt;p&gt;I run it on &lt;strong&gt;two&lt;/strong&gt; GPUs.&lt;/p&gt;&lt;/div&gt;","author":"someone","score":40,"num_comments":12,"created_utc":1764700000.0,"over_18":false"""))
                add(post("nsf", "Not safe", """"url":"https://example.invalid/nsfw","is_self":false,"author":"x","score":1,"num_comments":0,"created_utc":1764600000.0,"over_18":true"""))
            }
            return """{"kind":"Listing","data":{"children":[${posts.joinToString(",")}]}}"""
        }

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                fun reply(exchange: HttpExchange, status: Int, body: String, headers: Map<String, String> = emptyMap()) {
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                    exchange.close()
                }
                createContext("/api/v1/access_token") { exchange ->
                    val basic = exchange.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("Basic ")
                    val (id, secret) = String(Base64.getDecoder().decode(basic)).split(":", limit = 2)
                    val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    if (secret != "s3cret" || body != "grant_type=client_credentials" || exchange.requestHeaders.getFirst("User-Agent")?.startsWith("orknux:feeds:") != true) {
                        reply(exchange, 401, """{"error":"unauthorized"}""")
                        return@createContext
                    }
                    val given = tokensGiven.merge(id, 1, Int::plus)!!
                    reply(exchange, 200, """{"access_token":"tok-$id-$given","token_type":"bearer","expires_in":$expiresIn,"scope":"*"}""")
                }
                createContext("/") { exchange ->
                    asked += exchange.requestURI.toString() + "|" + exchange.requestHeaders.getFirst("Authorization")
                    if (limited) {
                        reply(exchange, 429, """{"message":"Too Many Requests"}""", mapOf("Retry-After" to "30"))
                        return@createContext
                    }
                    reply(exchange, 200, listing(), mapOf("X-Ratelimit-Remaining" to "99.0", "X-Ratelimit-Reset" to "300"))
                }
                start()
            }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)

        @JvmStatic
        @DynamicPropertySource
        fun reddit(registry: DynamicPropertyRegistry) {
            registry.add("orknux.reddit.token-url") { "http://${stub.address.hostString}:${stub.address.port}/api/v1/access_token" }
            registry.add("orknux.reddit.api-url") { "http://${stub.address.hostString}:${stub.address.port}" }
        }
    }
}
