package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.feed.FeedItem
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedSource
import io.mszymanski.orknux.server.feed.FeedSourceKind
import io.mszymanski.orknux.server.feed.FeedSourceRepository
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
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The quick chat is told what the page has open, not only which page it is.
 *
 * Asked "what does this article say" with an article in the reading pane of
 * Explore -> Feeds, the model was told only the page's label and path - the
 * same whichever article was open - and answered about the workspace's feed
 * sources. Asserted: an open feed item reaches the model with its title, its
 * source, its link and its text, read from the database rather than from the
 * browser; an item of another workspace is not read; a kind the server does not
 * know is still said as the page described it; and the subject survives being
 * kept with the question, which is how the panel asks.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class QuickChatPageSubjectTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val api: QuickChatAPI,
    @Autowired val asks: QuickChatAskRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        asks.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "subject-${System.nanoTime()}")).id)
        received.clear()
    }

    @AfterEach
    fun stop() {
        if (::server.isInitialized) server.stop(0)
        asks.deleteAll()
    }

    @Test
    fun `an article open in the reading pane reaches the model, text and all`() {
        model()
        val item = article(workspaceId, "Foundry Local is generally available", "Foundry Local now runs on Azure Local clusters.")

        val briefing = ask(PageSubject(kind = PageSubjects.FEED_ITEM, id = item.id.toString(), title = "whatever the browser says"))

        assertThat(briefing).contains("Foundry Local is generally available")
        assertThat(briefing).contains("from InfoQ")
        assertThat(briefing).contains("https://news.invalid/foundry")
        assertThat(briefing).contains("feed item ${item.id}")
        assertThat(briefing).contains("Foundry Local now runs on Azure Local clusters.")
        // The title is the database's, not the browser's.
        assertThat(briefing).doesNotContain("whatever the browser says")

        // Kept with the question, as the panel asks.
        val kept = asks.findAll().single()
        assertThat(mapper.readValue(kept.pageSubject, PageSubject::class.java).id).isEqualTo(item.id.toString())
    }

    @Test
    fun `an article of another workspace is not read`() {
        model()
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        val item = article(elsewhere, "Not yours", "Secret text of another workspace.")

        val briefing = ask(PageSubject(kind = PageSubjects.FEED_ITEM, id = item.id.toString(), title = "Not yours"))

        assertThat(briefing).doesNotContain("Secret text of another workspace.")
    }

    @Test
    fun `a kind the server does not know is said as the page described it`() {
        model()

        val briefing = ask(PageSubject(kind = "diagram", id = "42", title = "Order flow", detail = "Three lanes."))

        assertThat(briefing).contains("the diagram \"Order flow\" (id 42)")
        assertThat(briefing).contains("Three lanes.")
    }

    @Test
    fun `a page that says nothing open is briefed as before`() {
        model()

        val briefing = ask(null)

        assertThat(briefing).contains("The person is looking at Feeds")
        assertThat(briefing).doesNotContain("they have open")
    }

    /** Puts one question through the panel's door and answers with what the model was told. */
    private fun ask(subject: PageSubject?): String {
        val request = QuickChatRequest(
            messages = listOf(QuickChatMessage("user", "What does this article say?")),
            page = PageContext("Feeds", "/workspace/$workspaceId/explore/feeds", subject),
        )
        @Suppress("UNCHECKED_CAST")
        val id = ((api.begin(workspaceId, request).body as Map<String, Any?>)["id"] as String).toLong()
        @Suppress("UNCHECKED_CAST")
        val answered = api.asked(workspaceId, id, 10).body as Map<String, Any?>
        assertThat(answered["status"]).isEqualTo("ANSWERED")
        val body = requireNotNull(received.firstOrNull()) { "the model was never asked anything" }
        return mapper.readTree(body).path("messages").first { it.path("role").asString() == "system" }.path("content").asString()
    }

    private fun article(workspace: Long, title: String, text: String): FeedItem {
        val source = sources.save(
            FeedSource(workspaceId = workspace, kind = FeedSourceKind.RSS, name = "InfoQ", url = "https://news.invalid/feed.xml", createdBy = "alice"),
        )
        return items.save(
            FeedItem(
                sourceId = requireNotNull(source.id),
                workspaceId = workspace,
                guid = "foundry-${System.nanoTime()}",
                title = title,
                link = "https://news.invalid/foundry",
                summary = "A line.",
                publishedAt = OffsetDateTime.now(),
                articleText = text,
            ),
        )
    }

    private fun model() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"It is about Foundry Local."}}]}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        val endpoint = "http://${server.address.hostString}:${server.address.port}"
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().errors().verify()
    }
}
