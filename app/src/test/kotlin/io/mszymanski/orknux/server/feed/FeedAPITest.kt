package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.workflow.WorkflowNodeRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.execution.ExecutionStatus
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Explore -> Feeds, through the page's own door.
 *
 * Pinned: an RSS source added from a feed served here (and from a site's page
 * naming its feed), named after the feed and audited; the same feed read again
 * updating rather than repeating; read and bookmark marks per person, and the
 * menu's unread counts following them; the reading pane's article fetched and
 * reduced by Readability, scripts gone; a workflow's output - one node marked,
 * two refused - kept on its run and read into a workflow source; the template;
 * a summary from a stub model and from an agent, kept and asked again only when
 * asked to; the agents' read-only tools; and nobody outside the workspace
 * reaching any of it. No test reaches the network: everything is served on the
 * loopback by [serve].
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedAPITest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val executions: WorkflowExecutionRepository,
    @Autowired val nodes: WorkflowNodeRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val articles: FeedArticles,
    @Autowired val feeds: FeedService,
    @Autowired val summaries: FeedItemSummaryRepository,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private lateinit var base: String

    /** What the feed answers; changed between reads to stand for the publisher's next edition. */
    @Volatile private var feed: String = FIRST_EDITION

    /** What the stub model was asked, one body per call. */
    private val asked = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "feeds-${System.nanoTime()}")).id)
        feed = FIRST_EDITION
        asked.clear()
        serve()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
    }

    @Test
    fun `an RSS source is read, named after its feed, audited, and read again without repeating an item`() {
        val source = addRss("$base/feed.xml")
        assertThat(source["name"]).isEqualTo("The Local Gazette")
        assertThat(source["itemCount"]).isEqualTo(2)
        assertThat(source["unreadCount"]).isEqualTo(2)
        // Private, so the workspace's log says something private was added and not what.
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was added").noneMatch { it.contains("Gazette") }

        val listed = itemTitles()
        assertThat(listed).containsExactly("Harbour reopens after storm", "Library extends its hours")

        // The next edition: one item edited, one new, one the same.
        feed = SECOND_EDITION
        refresh(source["id"].toString())
        assertThat(itemTitles()).containsExactly("Council approves the new bridge", "Harbour reopens after the storm", "Library extends its hours")
        assertThat(items.findAll().filter { it.workspaceId == workspaceId }).hasSize(3)

        // The same address twice is the same source.
        graphQlTester.document(addMutation).variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to "$base/feed.xml"))
            .execute().errors().expect { it.extensions?.get("code") == "FeedSourceTaken" }.verify()

        graphQlTester.document("""mutation { renameFeedSource(id: ${source["id"]}, name: "Gazette") { name } }""")
            .execute().path("renameFeedSource.name").entity(String::class.java).isEqualTo("Gazette")
        graphQlTester.document("""mutation { deleteFeedSource(id: ${source["id"]}) }""").execute()
        assertThat(items.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was renamed", "A private feed source was removed").noneMatch { it.contains("Gazette") }
    }

    @Test
    fun `an address typed without its scheme is read as a browser would, and kept with it`() {
        val bare = base.removePrefix("http://")
        val preview = graphQlTester.document("""query(${'$'}w: ID!, ${'$'}u: String!) { feedPreview(workspaceId: ${'$'}w, url: ${'$'}u) { url title } }""")
            .variable("w", workspaceId).variable("u", "$bare/feed.xml").execute()
        // The stub has no https: that attempt fails to connect, and http is tried next.
        preview.path("feedPreview.url").entity(String::class.java).isEqualTo("$base/feed.xml")

        val source = addRss("  $bare/feed.xml ")
        assertThat(source["name"]).isEqualTo("The Local Gazette")
        assertThat(source["itemCount"]).isEqualTo(2)
        assertThat(sources.findById(source["id"].toString().toLong()).get().url).isEqualTo("$base/feed.xml")
    }

    @Test
    fun `a source's address and name are changed together, and what it held is kept`() {
        val source = addRss("$base/feed.xml")
        val id = source["id"].toString()
        val first = itemIds().first()
        graphQlTester.document("""mutation { markFeedItemRead(id: $first, read: true) { read } }""").execute()

        val update = """mutation(${'$'}id: ID!, ${'$'}name: String, ${'$'}url: String) {
            updateFeedSource(id: ${'$'}id, name: ${'$'}name, url: ${'$'}url) { name url siteUrl lastFetchedAt itemCount unreadCount } }"""
        val changed = graphQlTester.document(update).variable("id", id).variable("name", "Harbour news").variable("url", "${base.removePrefix("http://")}/moved.xml").execute()
        changed.path("updateFeedSource.name").entity(String::class.java).isEqualTo("Harbour news")
        changed.path("updateFeedSource.url").entity(String::class.java).isEqualTo("$base/moved.xml")
        changed.path("updateFeedSource.siteUrl").entity(String::class.java).isEqualTo("$base/moved/")
        changed.path("updateFeedSource.lastFetchedAt").hasValue()
        // Two items kept, one new; the harbour item is the same item, still read.
        changed.path("updateFeedSource.itemCount").entity(Int::class.java).isEqualTo(3)
        changed.path("updateFeedSource.unreadCount").entity(Int::class.java).isEqualTo(2)
        assertThat(itemTitles()).containsExactly("Ferry timetable changes", "Harbour reopens after storm", "Library extends its hours")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was changed")

        // Only the name: the address stays.
        graphQlTester.document(update).variable("id", id).variable("name", "Harbour").execute()
            .path("updateFeedSource.url").entity(String::class.java).isEqualTo("$base/moved.xml")

        // An address another source reads, and one that is no feed, are refused in words, and change nothing.
        addRss("$base/feed.xml")
        graphQlTester.document(update).variable("id", id).variable("url", "$base/feed.xml").execute()
            .errors().expect { it.extensions?.get("code") == "FeedSourceTaken" && it.message!!.contains("The Local Gazette") }.verify()
        graphQlTester.document(update).variable("id", id).variable("url", "$base/plain").execute()
            .errors().expect { it.extensions?.get("code") == "FeedUnreadable" && it.message!!.contains("names no feed") }.verify()
        assertThat(sources.findById(id.toLong()).get().url).isEqualTo("$base/moved.xml")
    }

    @Test
    fun `an RSS source's update interval is kept, read back, audited, and decides when the clock reads it`() {
        val source = addRss("$base/feed.xml")
        val id = source["id"].toString()
        val every = """mutation(${'$'}id: ID!, ${'$'}every: FeedUpdateEvery) {
            updateFeedSource(id: ${'$'}id, updateEvery: ${'$'}every) { name url updateEvery defaultUpdateMinutes } }"""
        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { updateEvery defaultUpdateMinutes } }""").execute()
            .path("feedSources[0].updateEvery").entity(String::class.java).isEqualTo("DEFAULT")
            .path("feedSources[0].defaultUpdateMinutes").entity(Int::class.java).isEqualTo(30)

        val changed = graphQlTester.document(every).variable("id", id).variable("every", "MINUTES_15").execute()
        changed.path("updateFeedSource.updateEvery").entity(String::class.java).isEqualTo("MINUTES_15")
        changed.path("updateFeedSource.url").entity(String::class.java).isEqualTo("$base/feed.xml")
        assertThat(sources.findById(id.toLong()).get().fetchMinutes).isEqualTo(15)
        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { updateEvery } }""").execute()
            .path("feedSources[0].updateEvery").entity(String::class.java).isEqualTo("MINUTES_15")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("A private feed source was changed")

        // Read twenty minutes ago: due every fifteen, not by the installation's thirty, never when Off.
        val now = java.time.OffsetDateTime.now()
        val held = sources.findById(id.toLong()).get().apply { lastFetchedAt = now.minusMinutes(20) }
        assertThat(feeds.isDue(held, now)).isTrue()
        held.fetchMinutes = null
        assertThat(feeds.isDue(held, now)).isFalse()
        held.fetchMinutes = FeedUpdateEvery.OFF.minutes
        assertThat(feeds.isDue(held, now)).isFalse()
        held.lastFetchedAt = null
        assertThat(feeds.isDue(held, now)).describedAs("Off, even never read").isFalse()

        graphQlTester.document(every).variable("id", id).variable("every", "OFF").execute()
            .path("updateFeedSource.updateEvery").entity(String::class.java).isEqualTo("OFF")
        assertThat(sources.findById(id.toLong()).get().fetchMinutes).isEqualTo(0)
        graphQlTester.document(every).variable("id", id).variable("every", "DEFAULT").execute()
            .path("updateFeedSource.updateEvery").entity(String::class.java).isEqualTo("DEFAULT")
        assertThat(sources.findById(id.toLong()).get().fetchMinutes).isNull()

        // The clock itself: Off is left alone, the rest read.
        sources.save(sources.findById(id.toLong()).get().apply { fetchMinutes = 0; lastFetchedAt = null; lastError = "untouched" })
        feeds.tick()
        assertThat(sources.findById(id.toLong()).get().lastError).isEqualTo("untouched")
    }

    @Test
    fun `a workflow source takes a new name, and is refused an address`() {
        val workflowSource = sources.save(
            FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.WORKFLOW, name = "Briefing", workflowId = 1, createdBy = "alice"),
        )
        graphQlTester.document("""mutation { updateFeedSource(id: ${workflowSource.id}, url: "$base/feed.xml") { url } }""").execute()
            .errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" && it.message!!.contains("has no address") }.verify()
        graphQlTester.document("""mutation { updateFeedSource(id: ${workflowSource.id}, updateEvery: HOUR) { name } }""").execute()
            .errors().expect { it.extensions?.get("code") == "FeedSourceInvalid" && it.message!!.contains("own schedule") }.verify()
        graphQlTester.document("""mutation { updateFeedSource(id: ${workflowSource.id}, name: "Morning briefing") { name url } }""").execute()
            .path("updateFeedSource.name").entity(String::class.java).isEqualTo("Morning briefing")
    }

    @Test
    fun `a site's address is followed to the feed its page names, and something that is no feed is refused in words`() {
        val preview = graphQlTester.document("""query(${'$'}w: ID!, ${'$'}u: String!) { feedPreview(workspaceId: ${'$'}w, url: ${'$'}u) { url title titles } }""")
            .variable("w", workspaceId).variable("u", "$base/").execute()
        preview.path("feedPreview.url").entity(String::class.java).isEqualTo("$base/feed.xml")
        preview.path("feedPreview.title").entity(String::class.java).isEqualTo("The Local Gazette")
        preview.path("feedPreview.titles").entityList(String::class.java).hasSize(2)

        graphQlTester.document(addMutation).variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to "$base/plain"))
            .execute().errors().expect { it.extensions?.get("code") == "FeedUnreadable" && it.message!!.contains("names no feed") }.verify()
    }

    @Test
    fun `read and bookmark marks are the person's, and the menu's unread count follows them`() {
        val source = addRss("$base/feed.xml")
        val first = itemIds().first()
        graphQlTester.document("""mutation { markFeedItemRead(id: $first, read: true) { read } }""")
            .execute().path("markFeedItemRead.read").entity(Boolean::class.java).isEqualTo(true)
        assertThat(unread()).isEqualTo(1)
        graphQlTester.document("""mutation { bookmarkFeedItem(id: $first, bookmarked: true) { bookmarked } }""")
            .execute().path("bookmarkFeedItem.bookmarked").entity(Boolean::class.java).isEqualTo(true)
        graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId) }""")
            .execute().path("markFeedRead").entity(Int::class.java).isEqualTo(1)
        assertThat(unread()).isEqualTo(0)
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId, sourceId: ${source["id"]}) { items { read bookmarked } hasMore } }""").execute()
            .path("feedItems.items[*].read").entityList(Boolean::class.java).containsExactly(true, true)
    }

    @Test
    @WithMockUser(username = "bob", roles = ["ADMINS"])
    fun `what one person has read is unread for the next`() {
        addRss("$base/feed.xml")
        sources.findAll().filter { it.workspaceId == workspaceId }.forEach { source ->
            items.findBySourceIdOrderByPublishedAtDescIdDesc(requireNotNull(source.id)).forEach {
                graphQlTester.document("""mutation { markFeedItemRead(id: ${it.id}, read: true) { read } }""").execute()
            }
        }
        assertThat(unread()).isEqualTo(0)
    }

    @Test
    fun `the reading pane reduces the article's page to its text, without its scripts`() {
        addRss("$base/feed.xml")
        val harbour = items.findAll().single { it.workspaceId == workspaceId && it.title.startsWith("Harbour") }
        val article = graphQlTester.document("""{ feedArticle(itemId: ${harbour.id}) { html text fromFeed problem } }""").execute()
        article.path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(false)
        article.path("feedArticle.text").entity(String::class.java).satisfies({ assertThat(it).contains(ARTICLE_LINE) })
        article.path("feedArticle.html").entity(String::class.java).satisfies({
            assertThat(it).contains(ARTICLE_LINE).doesNotContain("<script").doesNotContain("stealCookies").doesNotContain("onclick")
        })
        // Kept, so the next reader is not another fetch.
        assertThat(items.findById(requireNotNull(harbour.id)).get().articleText).contains(ARTICLE_LINE)

        // The extractor on its own, from a fixture: the menu and the footer are not the article.
        val extracted = articles.extract("https://example.invalid/a", ARTICLE_PAGE)!!
        assertThat(extracted.text).contains(ARTICLE_LINE).doesNotContain("Subscribe to our newsletter")
    }

    /** xkcd: the feed carries the comic; the comic's page reduced by Readability gave its footer's joke instead. */
    @Test
    fun `a picture the feed carries is the article, not the page's footer`() {
        addRss("$base/comics.xml")
        val comic = items.findAll().single { it.workspaceId == workspaceId && it.title == "Bank Exchange" }
        val article = graphQlTester.document("""{ feedArticle(itemId: ${comic.id}) { html text fromFeed } }""").execute()
        article.path("feedArticle.html").entity(String::class.java).satisfies({
            assertThat(it).contains("bank_exchange.png").doesNotContain("Netscape")
        })
        // Its words are the picture's: the alt and the title, so a summary or a listen has something to read.
        article.path("feedArticle.text").entity(String::class.java).satisfies({ assertThat(it).contains("The rate is fair.") })
    }

    @Test
    fun `a workflow returns what its output node hands on, and two output nodes are refused`() {
        val workflowId = itemsWorkflow()
        val run = graphQlTester.document("""mutation { startExecution(workspaceId: $workspaceId, workflowId: $workflowId) { id } }""")
            .execute().path("startExecution.id").entity(Long::class.java).get()
        assertThat(executions.findById(run).get().status).isEqualTo(ExecutionStatus.COMPLETED)
        graphQlTester.document("""{ execution(id: $run) { output } }""").execute()
            .path("execution.output").entity(String::class.java).satisfies({ assertThat(it).startsWith("{").contains("Made by a workflow") })

        graphQlTester.document(
            """mutation { saveWorkflowGraph(workspaceId: $workspaceId, workflowId: $workflowId, input: {
                 nodes: [
                   { key: "a", kind: OBJECT, name: "One", x: 0, y: 0, workflowOutput: true },
                   { key: "b", kind: OBJECT, name: "Two", x: 200, y: 0, workflowOutput: true }
                 ], edges: [] }) { nodes { key } } }""",
        ).execute().errors().expect { it.extensions?.get("code") == "WorkflowOutputTaken" }.verify()
    }

    @Test
    fun `a workflow source reads the items its workflow returns, and the picker says which workflows return something`() {
        val workflowId = itemsWorkflow()
        graphQlTester.document("""{ feedWorkflows(workspaceId: $workspaceId) { workflowId returnsOutput } }""").execute()
            .path("feedWorkflows[?(@.workflowId == '$workflowId')].returnsOutput").entityList(Boolean::class.java).containsExactly(true)

        val source = graphQlTester.document(addMutation)
            .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "WORKFLOW", "workflowId" to workflowId))
            .execute().path("addFeedSource").entity(Map::class.java).get()
        refresh(source["id"].toString())
        refresh(source["id"].toString())
        // Run twice, listed once.
        assertThat(itemTitles()).containsExactly("Made by a workflow", "Second from the workflow")
        assertThat(sources.findById((source["id"] as String).toLong()).get().lastError).isNull()
    }

    @Test
    fun `a workflow output that is not a list of items is written on the source in words`() {
        val source = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.WORKFLOW, name = "Odd", workflowId = 1, createdBy = "alice"))
        feeds.fromOutput(source, "The news today is that there is no news.")
        assertThat(sources.findById(requireNotNull(source.id)).get().lastError).contains("not JSON")
        feeds.fromOutput(source, "Here you are:\n```json\n[{\"title\":\"Fenced\",\"link\":\"https://example.invalid/f\"}]\n```")
        assertThat(sources.findById(requireNotNull(source.id)).get().lastError).isNull()
        assertThat(items.findBySourceIdOrderByPublishedAtDescIdDesc(requireNotNull(source.id)).map { it.title }).containsExactly("Fenced")
    }

    @Test
    fun `the template draws a scheduled agent whose answer is the workflow's output, and a source reading it`() {
        val source = graphQlTester.document("""mutation { createFeedWorkflow(workspaceId: $workspaceId, name: "Morning news", topic: "the harbour") { name kind workflowId workflowName } }""")
            .execute().path("createFeedWorkflow").entity(Map::class.java).get()
        assertThat(source["kind"]).isEqualTo("WORKFLOW")
        assertThat(source["workflowName"]).isEqualTo("Morning news")
        val drawn = nodes.findByWorkflowId((source["workflowId"] as String).toLong())
        assertThat(drawn.map { it.kind.name }).containsExactlyInAnyOrder("TRIGGER", "AGENT")
        val agent = drawn.single { it.kind.name == "AGENT" }
        assertThat(agent.workflowOutput).isTrue()
        assertThat(agent.mappings.single { it.name == "prompt" }.expression).contains("the harbour").contains("JSON")
        assertThat(audit.findAll().map { it.message }).contains("Workflow Morning news created from the feed template")
    }

    @Test
    fun `the depth chosen is what the model is asked for, and a summary is kept per depth`() {
        addRss("$base/feed.xml")
        val harbour = items.findAll().single { it.workspaceId == workspaceId && it.title.startsWith("Harbour") }
        val model = model()
        fun summarizeAt(depth: String?) = graphQlTester.document(
            """mutation(${'$'}d: FeedSummaryDepth) { summarizeFeedItem(itemId: ${harbour.id}, answeredBy: "model:$model", language: "en", depth: ${'$'}d) }""",
        ).variable("d", depth).execute().path("summarizeFeedItem").entity(String::class.java).get()

        summarizeAt("GIST")
        assertThat(asked.last()).contains("in one or two sentences saying what it says").doesNotContain("a few short paragraphs")
        summarizeAt("BRIEF")
        assertThat(asked.last()).contains("one short paragraph, or three bullet points")
        // Left out, as an older client leaves it: the long one, as before.
        summarizeAt(null)
        assertThat(asked.last()).contains("a few short paragraphs or bullet points")
        assertThat(asked).hasSize(3)

        // Each depth kept on its own: asked again, none goes to the model.
        listOf("GIST", "BRIEF", "DETAILED").forEach { summarizeAt(it) }
        assertThat(asked).hasSize(3)
        assertThat(summaries.findAll().filter { it.itemId == harbour.id }.map { it.depth })
            .containsExactlyInAnyOrder(FeedSummaryDepth.GIST, FeedSummaryDepth.BRIEF, FeedSummaryDepth.DETAILED)
        graphQlTester.document("""{ feedSummary(itemId: ${harbour.id}, answeredBy: "model:$model", language: "en", depth: GIST) }""").execute()
            .path("feedSummary").entity(String::class.java).isEqualTo("Krótkie streszczenie.")

        // The digest of the list takes the depth too.
        graphQlTester.document(
            """mutation { summarizeFeedItems(workspaceId: $workspaceId, itemIds: [${harbour.id}], answeredBy: "model:$model", language: "en", depth: GIST) }""",
        ).execute().path("summarizeFeedItems").entity(String::class.java).isEqualTo("Krótkie streszczenie.")
        assertThat(asked.last()).contains("in one or two sentences saying what the items are about")
    }

    @Test
    fun `a summary is written by the chosen model in the person's language, kept, and asked again only when asked`() {
        addRss("$base/feed.xml")
        val harbour = items.findAll().single { it.workspaceId == workspaceId && it.title.startsWith("Harbour") }
        val model = model()
        val first = summarize(harbour.id!!, "model:$model", again = false)
        assertThat(first).isEqualTo("Krótkie streszczenie.")
        assertThat(asked.single()).contains("Polish").contains(ARTICLE_LINE)
        summarize(harbour.id!!, "model:$model", again = false)
        assertThat(asked).hasSize(1)
        summarize(harbour.id!!, "model:$model", again = true)
        assertThat(asked).hasSize(2)
        graphQlTester.document("""{ feedSummary(itemId: ${harbour.id}, answeredBy: "model:$model", language: "pl") }""").execute()
            .path("feedSummary").entity(String::class.java).isEqualTo("Krótkie streszczenie.")

        // An agent answers as itself: its own instructions go first.
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "Editor", type = AgentType.LLM, modelId = model, systemPrompt = "You are the editor."))
        summarize(harbour.id!!, "agent:${agent.id}", again = false)
        assertThat(asked.last()).contains("You are the editor.")

        // The whole list, by the same choice.
        graphQlTester.document(
            """mutation { summarizeFeedItems(workspaceId: $workspaceId, itemIds: [${harbour.id}], answeredBy: "model:$model", language: "en") }""",
        ).execute().path("summarizeFeedItems").entity(String::class.java).isEqualTo("Krótkie streszczenie.")

        // Nothing chosen, or something that is not this workspace's, is refused in words.
        graphQlTester.document("""mutation { summarizeFeedItem(itemId: ${harbour.id}, answeredBy: "", language: "en") }""")
            .execute().errors().expect { it.extensions?.get("code") == "FeedSummaryAnswererInvalid" }.verify()
        graphQlTester.document("""mutation { summarizeFeedItem(itemId: ${harbour.id}, answeredBy: "model:999999", language: "en") }""")
            .execute().errors().expect { it.extensions?.get("code") == "FeedSummaryAnswererInvalid" }.verify()
    }

    @Test
    fun `an agent reads the workspace's feeds through the orknux tools, without being offered a way to change them`() {
        addRss("$base/feed.xml")
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = false)
        assertThat(tools.specs(scope).map { it.name }).contains("orknux_feeds", "orknux_feed_items")
        assertThat(tools.run(scope, "orknux_feeds", "{}")).contains("The Local Gazette")
        assertThat(tools.run(scope, "orknux_feed_items", """{"source":"The Local Gazette","limit":1}"""))
            .contains("Harbour reopens after storm").doesNotContain("Library")
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace reaches none of its feeds`() {
        val source = sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Hidden", url = "$base/feed.xml", createdBy = "alice"))
        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { name } }""").execute().errors().expect { true }.verify()
        graphQlTester.document("""mutation { deleteFeedSource(id: ${source.id}) }""").execute().errors().expect { true }.verify()
        graphQlTester.document("""mutation { updateFeedSource(id: ${source.id}, name: "Mine") { name } }""").execute().errors().expect { true }.verify()
        graphQlTester.document(addMutation).variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to "$base/feed.xml"))
            .execute().errors().expect { true }.verify()
        assertThat(sources.findById(requireNotNull(source.id))).isPresent
    }

    // ---- Helpers ----

    private val addMutation = """mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id name itemCount unreadCount } }"""

    @Suppress("UNCHECKED_CAST")
    private fun addRss(url: String): Map<String, Any?> = graphQlTester.document(addMutation)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to url))
        .execute().path("addFeedSource").entity(Map::class.java).get() as Map<String, Any?>

    private fun refresh(id: String) =
        graphQlTester.document("""mutation { refreshFeedSource(id: $id) { id lastError } }""").execute().path("refreshFeedSource.lastError").valueIsNull()

    private fun itemTitles(): List<String> =
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId) { items { title } } }""").execute()
            .path("feedItems.items[*].title").entityList(String::class.java).get()

    private fun itemIds(): List<Long> =
        graphQlTester.document("""{ feedItems(workspaceId: $workspaceId) { items { id } } }""").execute()
            .path("feedItems.items[*].id").entityList(Long::class.java).get()

    private fun unread(): Int =
        graphQlTester.document("""{ feedSources(workspaceId: $workspaceId) { unreadCount } }""").execute()
            .path("feedSources[*].unreadCount").entityList(Int::class.java).get().sum()

    private fun summarize(itemId: Long, by: String, again: Boolean): String =
        graphQlTester.document("""mutation { summarizeFeedItem(itemId: $itemId, answeredBy: "$by", language: "pl", again: $again) }""")
            .execute().path("summarizeFeedItem").entity(String::class.java).get()

    /** A workflow whose function returns two items under `news`, and whose action node is marked as the output. */
    private fun itemsWorkflow(): Long {
        val workflowId = graphQlTester.document(
            """mutation { createWorkflow(input: { workspaceId: $workspaceId, name: "News maker ${System.nanoTime()}" }) { workflowId } }""",
        ).execute().path("createWorkflow.workflowId").entity(Long::class.java).get()
        val source = "export default function make() { return { items: [" +
            "{ title: 'Made by a workflow', link: 'https://example.invalid/one', published: '2026-01-02T08:00:00Z' }, " +
            "{ title: 'Second from the workflow', summary: 'No link at all', published: '2026-01-01T08:00:00Z' }, " +
            "{ summary: 'No title, so not an item' } ] }; }"
        val functionId = graphQlTester.document(
            """mutation(${'$'}s: String!) { createFunction(input: { workspaceId: $workspaceId, name: "make", returnType: MAP, source: ${'$'}s, typescript: ${'$'}s, params: [] }) { id } }""",
        ).variable("s", source).execute().path("createFunction.id").entity(Long::class.java).get()
        val actionId = graphQlTester.document(
            """mutation { createAction(input: { workspaceId: $workspaceId, name: "Make the news", type: EXECUTE, subtype: FUNCTION, functionId: $functionId }) { id } }""",
        ).execute().path("createAction.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { saveWorkflowGraph(workspaceId: $workspaceId, workflowId: $workflowId, input: {
                 nodes: [{ key: "make", kind: ACTION, name: "Make the news", actionId: $actionId, outputName: "news", workflowOutput: true, x: 0, y: 0 }],
                 edges: [] }) { nodes { key workflowOutput } } }""",
        ).execute().path("saveWorkflowGraph.nodes[0].workflowOutput").entity(Boolean::class.java).isEqualTo(true)
        return workflowId
    }

    private fun model(): Long {
        val endpoint = base
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    /** The publisher's site, its feed, an article, and a model, all on the loopback. */
    private fun serve() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun answer(path: String, type: String, body: () -> String) = server.createContext(path) { exchange ->
            val bytes = body().toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        answer("/feed.xml", "application/rss+xml") { feed.replace("BASE", base) }
        answer("/article/harbour", "text/html; charset=utf-8") { ARTICLE_PAGE }
        answer("/comics.xml", "application/rss+xml") { COMICS.replace("BASE", base) }
        answer("/comic/3170", "text/html; charset=utf-8") { COMIC_PAGE }
        answer("/moved.xml", "application/rss+xml") { MOVED.replace("BASE", base) }
        answer("/plain", "text/html") { "<html><body><p>Nothing to see.</p></body></html>" }
        answer("/", "text/html") { """<html><head><link rel="alternate" type="application/rss+xml" href="/feed.xml"></head><body>Home</body></html>""" }
        server.createContext("/chat/completions") { exchange ->
            asked += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"Krótkie streszczenie."}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    private companion object {
        const val ARTICLE_LINE = "The harbour master said the quay would be open to ferries again from Monday morning."

        val COMICS = """<?xml version="1.0" encoding="utf-8"?>
            <rss version="2.0"><channel><title>xkcd.com</title><link>BASE/</link><description>Comics</description>
              <item><title>Bank Exchange</title><link>BASE/comic/3170</link><guid>BASE/comic/3170</guid>
                <description>&lt;img src="BASE/comics/bank_exchange.png" title="The rate is fair." alt="Bank Exchange" /&gt;</description>
                <pubDate>Fri, 11 Dec 2026 05:00:00 -0000</pubDate></item>
            </channel></rss>"""

        /** The comic's page, as xkcd draws it: the comic in a div of its own, and the site's paragraphs around it. */
        val COMIC_PAGE = """<html><head><title>xkcd: Bank Exchange</title></head><body>
            <div id="topContainer"><ul><li><a href="/archive">Archive</a></li><li><a href="/about">About</a></li></ul></div>
            <div id="middleContainer"><div id="ctitle">Bank Exchange</div><div id="comic"><img src="/comics/bank_exchange.png" title="The rate is fair." alt="Bank Exchange"></div></div>
            <div id="bottom"><p>xkcd.com is best viewed with Netscape Navigator 4.0 or below on a Pentium 3±1 emulated in Javascript on an Apple IIGS
            at a screen resolution of 1024x1. Please enable your ad blockers, disable high-heat drying, and remove your device
            from Airplane Mode and set it to Boat Mode. For security reasons, please leave caps lock on while browsing.</p>
            <p>This work is licensed under a Creative Commons Attribution-NonCommercial 2.5 License. This means you're free to copy and share these comics.</p></div>
            </body></html>"""

        val FIRST_EDITION = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>The Local Gazette</title><link>BASE/</link><description>News</description>
              <item><title>Harbour reopens after storm</title><link>BASE/article/harbour</link><guid>harbour-1</guid>
                <description>The quay is open again.</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Library extends its hours</title><link>BASE/article/library</link><guid>library-1</guid>
                <description>Open until nine.</description><pubDate>Sun, 04 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""

        /** The same paper at a new address: one item it already had, one new, and a new title the source's own name does not follow. */
        val MOVED = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>The Gazette, moved</title><link>BASE/moved/</link><description>News</description>
              <item><title>Ferry timetable changes</title><link>BASE/article/ferry</link><guid>ferry-1</guid>
                <description>New sailings.</description><pubDate>Wed, 07 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Harbour reopens after storm</title><link>BASE/article/harbour</link><guid>harbour-1</guid>
                <description>The quay is open again.</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""

        val SECOND_EDITION = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>The Local Gazette</title><link>BASE/</link><description>News</description>
              <item><title>Council approves the new bridge</title><link>BASE/article/bridge</link><guid>bridge-1</guid>
                <description>Work starts in spring.</description><pubDate>Tue, 06 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Harbour reopens after the storm</title><link>BASE/article/harbour</link><guid>harbour-1</guid>
                <description>The quay is open again.</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Library extends its hours</title><link>BASE/article/library</link><guid>library-1</guid>
                <description>Open until nine.</description><pubDate>Sun, 04 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""

        val ARTICLE_PAGE = """<!doctype html><html><head><title>Harbour reopens</title>
            <script>function stealCookies() { fetch('/x?c=' + document.cookie) }</script></head>
            <body><nav><a href="/">Home</a> <a href="/news">News</a> <a href="/sport">Sport</a></nav>
            <article><h1>Harbour reopens after storm</h1>
              <p>$ARTICLE_LINE The storm last week tore two moorings loose and closed the harbour for six days, the longest closure in a decade.</p>
              <p onclick="stealCookies()">Fishing boats were the first to return, and the ferry company said its timetable would be back to normal by the weekend, with extra sailings on Saturday.</p>
              <p>Engineers will inspect the breakwater again next month, and the council has set aside money for repairs should they find more damage than the first survey did.</p>
              <script>stealCookies()</script>
            </article>
            <footer><p>Subscribe to our newsletter.</p></footer></body></html>"""
    }
}
