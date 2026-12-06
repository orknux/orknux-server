package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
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
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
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
import javax.sql.DataSource

/**
 * Reddit as a feed source, against a stub Reddit standing at
 * ORKNUX_REDDIT_TOKEN_URL and ORKNUX_REDDIT_API_URL: a Reddit connection's app
 * given an application-only token, and a listing read with it.
 *
 * Pinned: a Reddit connection added with its secret as its own copy and as a
 * workspace variable, its Test asking Reddit for a token and saying a wrong
 * secret in words; a subreddit pasted as an address, previewed and kept, named
 * r/name, reading with the workspace's first Reddit connection or the one
 * chosen, and moved to another by an edit; a link post's link the article and
 * its thread kept apart, a self post's text its content, points and comments on
 * the item, NSFW skipped unless asked for; a read again merging what is new and
 * updating what is not; the token asked for once and asked again once it lapses;
 * a 429 written on the source and waited out without asking Reddit again; a
 * user's posts and a search within a subreddit asking the right listings; no
 * connection refused in words with its code; the deprecated workspaceReddit and
 * setWorkspaceReddit answering from the connection; and the move of a
 * workspace's Reddit app into a connection (V718 / SQLite V397), run again on
 * rows of its own.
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
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val dataSource: DataSource,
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
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId })
        variables.deleteAll(variables.findAll().filter { it.workspaceId == workspaceId })
        catalogs.deleteAll(catalogs.findAll().filter { it.workspaceId == workspaceId })
        workspaces.deleteById(workspaceId)
    }

    /** Adds a Reddit connection through Integrations' own mutation; its id. */
    private fun addConnection(name: String = "Reddit", id: String = clientId, secret: String? = "s3cret", variable: Long? = null): String =
        graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) {
                 createWorkspaceConnection(input: ${'$'}input) { id type url clientId status secretSet secretVariableName } }""",
        ).variable(
            "input",
            mapOf("workspaceId" to workspaceId, "name" to name, "type" to "REDDIT", "clientId" to id) +
                (if (variable != null) mapOf("secretVariableId" to variable) else mapOf("secret" to secret)),
        ).execute()
            .path("createWorkspaceConnection.type").entity(String::class.java).isEqualTo("REDDIT")
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("https://oauth.reddit.com")
            .path("createWorkspaceConnection.clientId").entity(String::class.java).isEqualTo(id)
            .path("createWorkspaceConnection.id").entity(String::class.java).get()

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) {
        addFeedSource(input: ${'$'}input) { id name kind itemCount lastError reddit { target query sort time nsfw connectionId } } }"""

    private fun addReddit(fields: Map<String, Any?>) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "REDDIT") + fields).execute()

    private fun messages() = audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }

    @Test
    fun `a Reddit connection's Test asks Reddit for a token, and says a wrong secret in words`() {
        val id = addConnection()
        assertThat(messages()).contains("Connection Reddit added")
        graphQlTester.document("""mutation { testWorkspaceConnection(id: $id) { status lastCheckMessage } }""").execute()
            .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")
            .path("testWorkspaceConnection.lastCheckMessage").entity(String::class.java).isEqualTo("Reddit gave the app $clientId a token")
        assertThat(tokensGiven[clientId]).isEqualTo(1)

        graphQlTester.document(
            """mutation { testEditedWorkspaceConnection(id: $id, input: { secret: "wrong" }) { status message } }""",
        ).execute()
            .path("testEditedWorkspaceConnection.status").entity(String::class.java).isEqualTo("FAILED")
            .path("testEditedWorkspaceConnection.message").entity(String::class.java).isEqualTo("Reddit refused the app's client id and secret (401)")

        // Without a client id there is nothing to ask with, which the list says before anybody tests it.
        graphQlTester.document("""mutation { updateWorkspaceConnection(id: $id, input: { clientId: "" }) { status clientId } }""").execute()
            .path("updateWorkspaceConnection.status").entity(String::class.java).isEqualTo("NOT_CONFIGURED")
            .path("updateWorkspaceConnection.clientId").valueIsNull()
    }

    @Test
    fun `a subreddit pasted as an address is previewed and kept, its posts the items`() {
        val connection = addConnection()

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
            // Nothing chosen - what a client from before the choice sends - reads with the workspace's first.
            .path("addFeedSource.reddit.connectionId").entity(String::class.java).isEqualTo(connection)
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
        assertThat(messages()).contains("Feed source r/LocalLLaMA added")

        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId) { items { title discussionUrl points commentCount } } }""").execute()
            .path("feedItems.items[*].points").entityList(Int::class.java).contains(120)
    }

    @Test
    fun `a source reads with the connection chosen, and an edit moves it to another`() {
        addConnection(name = "Reddit")
        val other = addConnection(name = "Team Reddit", id = "team-$workspaceId")
        val id = addReddit(mapOf("redditTarget" to "r/LocalLLaMA", "connectionId" to other))
            .path("addFeedSource.reddit.connectionId").entity(String::class.java).isEqualTo(other)
            .path("addFeedSource.id").entity(String::class.java).get()
        assertThat(asked.last()).endsWith("|bearer tok-team-$workspaceId-1")
        assertThat(sources.findById(id.toLong()).get().connectionId).isEqualTo(other.toLong())

        val first = connections.findAll().single { it.workspaceId == workspaceId && it.name == "Reddit" }.id.toString()
        graphQlTester.document(
            """mutation { updateFeedSource(id: $id, reddit: { target: "r/LocalLLaMA", connectionId: $first }) { reddit { connectionId } } }""",
        ).execute().path("updateFeedSource.reddit.connectionId").entity(String::class.java).isEqualTo(first)
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        assertThat(asked.last()).endsWith("|bearer tok-$clientId-1")

        // A connection of another kind, or of another workspace, is not one to read Reddit with.
        val stranger = connections.save(
            io.mszymanski.orknux.connector.connection.WorkspaceConnection(
                workspaceId = workspaceId, name = "Plain", type = io.mszymanski.orknux.connector.connection.ConnectionType.HTTP, url = "http://example.invalid",
            ),
        ).id
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA", "connectionId" to stranger)).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("RedditUnavailable")
        }

        // A source whose connection has gone says so on the source rather than reading with another.
        connections.deleteById(first.toLong())
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute()
            .path("refreshFeedSource.lastError").entity(String::class.java).satisfies({ assertThat(it).contains("no longer exists") })
    }

    @Test
    fun `a read again adds what is new and updates what it had, and the token is asked for once until it lapses`() {
        val connection = addConnection()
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
        graphQlTester.document("""mutation { updateWorkspaceConnection(id: $connection, input: { clientId: "app2-$workspaceId" }) { clientId } }""").execute()
            .path("updateWorkspaceConnection.clientId").entity(String::class.java).isEqualTo("app2-$workspaceId")
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        Thread.sleep(1_200)
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()
        assertThat(tokensGiven["app2-$workspaceId"]).isEqualTo(2)
    }

    @Test
    fun `a 429 is written on the source and waited out without asking Reddit again`() {
        addConnection()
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
        addConnection()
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
    fun `the secret can be a workspace variable, and no connection is refused in words with its code`() {
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("RedditUnavailable")
            assertThat(errors.single().message).contains("no Reddit connection").contains("Integrations")
        }

        val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Keys")).id)
        val secret = requireNotNull(
            variables.save(
                WorkspaceVariable(workspaceId = workspaceId, catalogId = catalog, name = "REDDIT_SECRET", type = VariableType.STRING, kind = VariableKind.SECRET, value = "s3cret"),
            ).id,
        )
        addConnection(secret = null, variable = secret)
        val held = connections.findAll().single { it.workspaceId == workspaceId }
        assertThat(held.secret).isNull()
        assertThat(held.secretVariableId).isEqualTo(secret)
        addReddit(mapOf("redditTarget" to "r/LocalLLaMA")).path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
    }

    @Test
    fun `the deprecated workspaceReddit and setWorkspaceReddit answer from the workspace's Reddit connection`() {
        graphQlTester.document("""{ workspaceReddit(workspaceId: $workspaceId) { ready secretSet clientId } }""").execute()
            .path("workspaceReddit.ready").entity(Boolean::class.java).isEqualTo(false)
            .path("workspaceReddit.clientId").valueIsNull()
        graphQlTester.document(
            """mutation { setWorkspaceReddit(workspaceId: $workspaceId, clientId: "$clientId", clientSecret: "s3cret") { clientId secretSet ready } }""",
        ).execute()
            .path("setWorkspaceReddit.ready").entity(Boolean::class.java).isEqualTo(true)
            .path("setWorkspaceReddit.secretSet").entity(Boolean::class.java).isEqualTo(true)
        val made = connections.findAll().single { it.workspaceId == workspaceId }
        assertThat(made.name).isEqualTo("Reddit")
        assertThat(made.type).isEqualTo(io.mszymanski.orknux.connector.connection.ConnectionType.REDDIT)
        assertThat(made.clientId).isEqualTo(clientId)
        assertThat(apps.findById(workspaceId)).isEmpty
        assertThat(messages()).contains("Connection Reddit added")

        graphQlTester.document("""mutation { setWorkspaceReddit(workspaceId: $workspaceId, clientId: "other") { clientId } }""").execute()
            .path("setWorkspaceReddit.clientId").entity(String::class.java).isEqualTo("other")
        assertThat(connections.findAll().filter { it.workspaceId == workspaceId }).hasSize(1)
        assertThat(messages()).contains("Connection Reddit settings updated")
    }

    @Test
    fun `a workspace's Reddit app is moved into a Reddit connection, and its sources point at it`() {
        // As 0.x left it: the app in workspace_reddit, encrypted by its converter, and a source naming no connection.
        apps.save(WorkspaceReddit(workspaceId = workspaceId, clientId = clientId, clientSecret = "s3cret"))
        connections.save(
            io.mszymanski.orknux.connector.connection.WorkspaceConnection(
                workspaceId = workspaceId, name = "Reddit", type = io.mszymanski.orknux.connector.connection.ConnectionType.HTTP, url = "http://example.invalid",
            ),
        )
        val source = sources.save(
            FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.REDDIT, name = "r/LocalLLaMA", redditTarget = "r/LocalLLaMA", createdBy = "alice"),
        )
        // Another workspace's, with its secret in a variable, to see the reference carried and each source find its own.
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "reddit-elsewhere-${System.nanoTime()}")).id)
        try {
            val catalog = requireNotNull(catalogs.save(VariableCatalog(workspaceId = elsewhere, name = "Keys")).id)
            val variable = requireNotNull(
                variables.save(
                    WorkspaceVariable(workspaceId = elsewhere, catalogId = catalog, name = "FAR_SECRET", type = VariableType.STRING, kind = VariableKind.SECRET, value = "s3cret"),
                ).id,
            )
            apps.save(WorkspaceReddit(workspaceId = elsewhere, clientId = "far", clientSecretVariableId = variable))
            val theirs = sources.save(
                FeedSource(workspaceId = elsewhere, kind = FeedSourceKind.REDDIT, name = "r/far", redditTarget = "r/far", createdBy = "alice"),
            )

            move(setOf(workspaceId, elsewhere))
            move(setOf(workspaceId, elsewhere))

            val moved = connections.findAll().filter { it.workspaceId == workspaceId && it.type == io.mszymanski.orknux.connector.connection.ConnectionType.REDDIT }
            assertThat(moved).hasSize(1)
            // "Reddit" was taken by the HTTP connection.
            assertThat(moved.single().name).isEqualTo("Reddit app")
            assertThat(moved.single().clientId).isEqualTo(clientId)
            assertThat(sources.findById(requireNotNull(source.id)).get().connectionId).isEqualTo(moved.single().id)
            // The ciphertext was copied as it was stored, and opens: Reddit gives the app a token.
            graphQlTester.document("""mutation { testWorkspaceConnection(id: ${moved.single().id}) { status } }""").execute()
                .path("testWorkspaceConnection.status").entity(String::class.java).isEqualTo("CONNECTED")
            graphQlTester.document("""mutation { refreshFeedSource(id: ${source.id}) { lastError itemCount } }""").execute()
                .path("refreshFeedSource.lastError").valueIsNull()
                .path("refreshFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)

            val far = connections.findAll().single { it.workspaceId == elsewhere }
            assertThat(far.name).isEqualTo("Reddit")
            assertThat(far.secret).isNull()
            assertThat(far.secretVariableId).isEqualTo(variable)
            assertThat(sources.findById(requireNotNull(theirs.id)).get().connectionId).isEqualTo(far.id)
        } finally {
            sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(elsewhere))
            apps.findById(elsewhere).ifPresent { apps.delete(it) }
            connections.deleteAll(connections.findAll().filter { it.workspaceId == elsewhere })
            variables.deleteAll(variables.findAll().filter { it.workspaceId == elsewhere })
            catalogs.deleteAll(catalogs.findAll().filter { it.workspaceId == elsewhere })
            workspaces.deleteById(elsewhere)
        }
    }

    /**
     * The move migration, run again as Flyway ran it: the engine's own file,
     * read off the classpath. Other tests' apps are cleared first, so only this
     * test's rows are moved.
     */
    private fun move(keep: Set<Long>) {
        apps.deleteAll(apps.findAll().filter { it.workspaceId !in keep })
        val sqlite = dataSource.connection.use { it.metaData.databaseProductName.contains("SQLite", ignoreCase = true) }
        val script = if (sqlite) "db/migration/sqlite/V397__reddit_connection_data.sql" else "db/migration/postgresql/V718__reddit_connection_data.sql"
        ResourceDatabasePopulator(ClassPathResource(script)).execute(dataSource)
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace can neither read nor set its Reddit app`() {
        graphQlTester.document("""{ workspaceReddit(workspaceId: $workspaceId) { ready } }""").execute().errors().expect { true }.verify()
        graphQlTester.document("""mutation { setWorkspaceReddit(workspaceId: $workspaceId, clientId: "x") { ready } }""").execute().errors().expect { true }.verify()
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
