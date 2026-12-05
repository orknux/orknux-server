package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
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
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Discover's directory, asked of a stub orknux.ai that answers the contract in
 * `docs/orknux-ai/feeds.graphql` - or does not.
 *
 * Pinned: orknux.ai's answer is passed on, and kept rather than asked for on
 * every opening of the dialog; an orknux.ai that has not heard of the query, or
 * cannot be reached, leaves the copy in the jar answering, whole; and a stale
 * orknux.ai, with an edition older than the jar's, does not replace it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedCatalogTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val catalog: FeedCatalog,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "discover-${System.nanoTime()}")).id)
        answer = Answer.CATALOG
        asked.clear()
        catalog.forget()
    }

    @AfterEach
    fun tearDown() {
        catalog.forget()
        workspaces.deleteById(workspaceId)
    }

    private fun ask() = graphQlTester.document(
        """{ feedCatalog(workspaceId: $workspaceId) { version attribution license
             groups { key name categories { key name feeds { title url description language } } } } }""",
    ).execute()

    @Test
    fun `orknux_ai's catalog is passed on, and kept rather than asked for each time`() {
        val answered = ask()

        answered.path("feedCatalog.version").entity(Int::class.java).isEqualTo(REMOTE_VERSION)
        answered.path("feedCatalog.groups[*].key").entityList(String::class.java).containsExactly("topics")
        answered.path("feedCatalog.groups[0].categories[0].feeds[*].title").entityList(String::class.java).containsExactly("Harbour Gazette")
        answered.path("feedCatalog.groups[0].categories[0].feeds[0].language").entity(String::class.java).isEqualTo("en")
        assertThat(asked.single()).contains("feedCatalog").contains("groups { key name categories { key name feeds { title url description language } } }")

        ask().path("feedCatalog.version").entity(Int::class.java).isEqualTo(REMOTE_VERSION)
        assertThat(asked).hasSize(1)
    }

    @Test
    fun `an orknux_ai that has not heard of the query leaves the bundled catalog answering`() {
        answer = Answer.UNKNOWN_QUERY
        val answered = ask()

        answered.path("feedCatalog.version").entity(Int::class.java).isEqualTo(catalog.bundled.version)
        answered.path("feedCatalog.license").entity(String::class.java).isEqualTo("CC0-1.0")
        assertThat(answered.path("feedCatalog.attribution").entity(String::class.java).get()).contains("awesome-rss-feeds")
        answered.path("feedCatalog.groups[*].key").entityList(String::class.java).containsExactly("topics", "countries")
        val categories = answered.path("feedCatalog.groups[*].categories[*].key").entityList(String::class.java).get()
        assertThat(categories).hasSize(66).contains("tech", "programming", "poland")
        val feeds = answered.path("feedCatalog.groups[*].categories[*].feeds[*].url").entityList(String::class.java).get()
        assertThat(feeds).hasSize(841).allMatch { it.startsWith("http://") || it.startsWith("https://") }
        assertThat(catalog.bundled.groups[1].categories.first { it.key == "poland" }.feeds).allMatch { it.language == "pl" }
    }

    @Test
    fun `an orknux_ai that cannot be reached leaves the bundled catalog answering`() {
        answer = Answer.DOWN
        ask().path("feedCatalog.groups[*].key").entityList(String::class.java).containsExactly("topics", "countries")
    }

    @Test
    fun `an orknux_ai with an older edition than the jar's does not replace it`() {
        answer = Answer.STALE
        ask().path("feedCatalog.groups[*].key").entityList(String::class.java).containsExactly("topics", "countries")
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace is not answered`() {
        ask().errors().expect { true }.verify()
    }

    private enum class Answer { CATALOG, UNKNOWN_QUERY, DOWN, STALE }

    companion object {
        @Volatile private var answer = Answer.CATALOG
        private val asked = CopyOnWriteArrayList<String>()
        private const val REMOTE_VERSION = 99

        private fun edition(version: Int) = """
            {"data":{"feedCatalog":{"version":$version,"updatedAt":"2026-12-05","attribution":"A test.","license":"CC0-1.0",
              "groups":[{"key":"topics","name":"Topics","categories":[{"key":"news","name":"News","feeds":[
                {"title":"Harbour Gazette","url":"https://gazette.example/feed.xml","description":"Local news","language":"en"},
                {"title":"Not a web address","url":"javascript:alert(1)","description":null,"language":null}
              ]}]}]}}}
        """

        private val stub: HttpServer =
            HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
                fun reply(exchange: HttpExchange, status: Int, body: String) {
                    val bytes = body.toByteArray(StandardCharsets.UTF_8)
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                    exchange.close()
                }
                createContext("/graphql") { exchange ->
                    asked += exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    when (answer) {
                        Answer.CATALOG -> reply(exchange, 200, edition(REMOTE_VERSION))
                        Answer.STALE -> reply(exchange, 200, edition(0))
                        Answer.UNKNOWN_QUERY ->
                            reply(exchange, 200, """{"errors":[{"message":"Validation error: Field 'feedCatalog' in type 'Query' is undefined"}]}""")
                        Answer.DOWN -> reply(exchange, 503, "down")
                    }
                }
                start()
            }

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)

        @JvmStatic
        @DynamicPropertySource
        fun marketplace(registry: DynamicPropertyRegistry) {
            registry.add("orknux.marketplace.url") { "http://${stub.address.hostString}:${stub.address.port}/graphql" }
            registry.add("orknux.marketplace.install-key") { "test-key" }
        }
    }
}
