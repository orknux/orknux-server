package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.mcp.PageSubject
import io.mszymanski.orknux.server.mcp.PageSubjects
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.transfer.FeedTransfer
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime

/**
 * Who sees a feed source, through every door: private to whoever added it
 * until they share it, and then read - not changed - by everybody else in the
 * workspace; and each person's lists, the default one named after them.
 *
 * Three people in one workspace: [owner] and [other] are members, [lead]
 * administers it. The installation administrator of the other feed tests sees
 * every workspace by definition, which is exactly what must not decide this.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class FeedVisibilityTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val subjects: PageSubjects,
    @Autowired val transfer: FeedTransfer,
    @Autowired val placements: FeedListSourceRepository,
    @Autowired val audit: io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository,
) {

    private val stamp = System.nanoTime()
    private val owner = "fv-owner-$stamp"
    private val other = "fv-other-$stamp"
    private val lead = "fv-lead-$stamp"
    private val members = "fvmembers$stamp"
    private val leads = "fvleads$stamp"
    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private lateinit var base: String

    @BeforeEach
    fun setUp() {
        val member = roles.save(Role(name = members))
        val leading = roles.save(Role(name = leads))
        workspaceId = requireNotNull(
            workspaces.save(Workspace(name = "fv-$stamp", roles = mutableSetOf(member, leading), adminRoles = mutableSetOf(leading))).id,
        )
        users.save(AppUser(username = owner, displayName = "Olga Owner", type = UserType.INTERNAL))
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/feed.xml") { exchange ->
            val bytes = FEED.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/rss+xml")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        SecurityContextHolder.clearContext()
    }

    @Test
    fun `a new source is its adder's alone, through every door`() {
        val id = asOwner { add(shared = null) }
        val item = items.findBySourceIdOrderByPublishedAtDescIdDesc(id).first().id!!
        asOwner {
            val mine = source(id)
            assertThat(mine["shared"]).isEqualTo(false)
            assertThat(mine["canEdit"]).isEqualTo(true)
            assertThat(itemTitles(null)).contains("Private harbour news")
        }

        asOther {
            // The page: not listed, no items, and its id answers as not there.
            assertThat(sourceNames()).doesNotContain("Gazette")
            assertThat(itemTitles(null)).isEmpty()
            refused("""query { feedItems(workspaceId: $workspaceId, sourceId: $id) { items { id } } }""", "FeedSourceNotFound")
            refused("""query { feedItems(workspaceId: $workspaceId, sourceIds: [$id]) { items { id } } }""", "FeedSourceNotFound")
            refused("""query { feedArticle(itemId: $item) { text } }""", "FeedItemNotFound")
            refused("""query { feedSummary(itemId: $item, answeredBy: "model:1", language: "en") }""", "FeedItemNotFound")
            refused("""mutation { markFeedItemRead(id: $item, read: true) { id } }""", "FeedItemNotFound")
            refused("""mutation { bookmarkFeedItem(id: $item, bookmarked: true) { id } }""", "FeedItemNotFound")
            refused("""mutation { refreshFeedSource(id: $id) { id } }""", "FeedSourceNotFound")
            refused("""mutation { renameFeedSource(id: $id, name: "Mine now") { id } }""", "FeedSourceNotFound")
            refused("""mutation { deleteFeedSource(id: $id) }""", "FeedSourceNotFound")
            refused("""mutation { moveFeedSource(sourceId: $id) { id } }""", "FeedSourceNotFound")
            graphQlTester.document("""mutation { markFeedRead(workspaceId: $workspaceId) }""").execute()
                .path("markFeedRead").entity(Int::class.java).isEqualTo(0)
            graphQlTester.document("""query { feedOpmlExport(workspaceId: $workspaceId) }""").execute()
                .path("feedOpmlExport").entity(String::class.java).satisfies({ assertThat(it).doesNotContain("feed.xml") })
            // The agents' tools through the MCP door, where the token's owner is signed in.
            val scope = OrknuxScope(workspaceId = workspaceId)
            assertThat(tools.run(scope, "orknux_feeds", "{}")).doesNotContain("Gazette")
            assertThat(tools.run(scope, "orknux_feed_items", "{}")).doesNotContain("Private harbour news")
            assertThat(tools.run(scope, "orknux_feed_items", """{"source":"$id"}""")).contains("error")
            // Quick Chat's reading pane: an item of a source they cannot see is not described.
            assertThat(subjects.describe(PageSubject(kind = PageSubjects.FEED_ITEM, id = item.toString()), workspaceId)).doesNotContain("Private harbour news")
        }

        // An agent with nobody signed in reads the shared sources and no others.
        SecurityContextHolder.clearContext()
        val agent = OrknuxScope(workspaceId = workspaceId, actor = owner)
        assertThat(tools.run(agent, "orknux_feeds", "{}")).doesNotContain("Gazette")
        assertThat(tools.run(agent, "orknux_feed_items", "{}")).doesNotContain("Private harbour news")

        // Nor does an administrator of the workspace see somebody's private reading.
        asLead { assertThat(sourceNames()).doesNotContain("Gazette") }
    }

    @Test
    fun `a shared source is read by everybody and changed only by its adder or an administrator`() {
        val id = asOwner { add(shared = true) }
        asOther {
            val seen = source(id)
            assertThat(seen["shared"]).isEqualTo(true)
            assertThat(seen["owner"]).isEqualTo(owner)
            assertThat(seen["canEdit"]).isEqualTo(false)
            // Somebody else's, never placed: Shared in this workspace.
            assertThat(seen["listId"]).isNull()
            assertThat(itemTitles(null)).contains("Private harbour news")
            assertThat(tools.run(OrknuxScope(workspaceId = workspaceId), "orknux_feeds", "{}")).contains("Gazette")
            refused("""mutation { renameFeedSource(id: $id, name: "Mine now") { id } }""", "FeedSourceReadOnly")
            refused("""mutation { deleteFeedSource(id: $id) }""", "FeedSourceReadOnly")
            // Read marks stay a person's own.
            val item = items.findBySourceIdOrderByPublishedAtDescIdDesc(id).first().id!!
            graphQlTester.document("""mutation { markFeedItemRead(id: $item, read: true) { read } }""").execute()
                .path("markFeedItemRead.read").entity(Boolean::class.java).isEqualTo(true)
        }
        asOwner { assertThat(source(id)["unreadCount"]).isEqualTo(2) }
        SecurityContextHolder.clearContext()
        assertThat(tools.run(OrknuxScope(workspaceId = workspaceId), "orknux_feed_items", "{}")).contains("Private harbour news")

        asLead {
            assertThat(source(id)["canEdit"]).isEqualTo(true)
            graphQlTester.document("""mutation { renameFeedSource(id: $id, name: "The Gazette") { name } }""").execute()
                .path("renameFeedSource.name").entity(String::class.java).isEqualTo("The Gazette")
        }
        // Moved by its adder into a private list - their default - it is theirs alone again.
        asOwner {
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $id) { shared } }""").execute()
                .path("moveFeedSource.shared").entity(Boolean::class.java).isEqualTo(false)
        }
        assertThat(log()).contains("Feed source The Gazette made private")
        asOther { assertThat(sourceNames()).doesNotContain("The Gazette") }
    }

    @Test
    fun `each person has a default list named after them, and lists of their own to read`() {
        val gazette = asOwner { add(shared = true) }
        val quiet = asOwner { opml("Quiet times", "https://quiet.invalid/feed.xml") }
        val quietItem = items.save(FeedItem(sourceId = quiet, workspaceId = workspaceId, guid = "q-1", title = "Nothing happened", publishedAt = OffsetDateTime.now()))
        asOwner {
            val lists = lists()
            // The default first, named after them; then the shared list the Gazette went into.
            assertThat(lists.map { it["name"] }).containsExactly("Olga Owner", "Out loud")
            assertThat(lists.first()["isDefault"]).isEqualTo(true)
            val default = lists.first()["id"].toString()
            assertThat(source(quiet)["listId"].toString()).isEqualTo(default)
            assertThat(source(quiet)["shared"]).isEqualTo(false)

            graphQlTester.document("""mutation { updateFeedList(id: $default, name: "Olga's reading", collapsed: true) { name collapsed } }""").execute()
                .path("updateFeedList.name").entity(String::class.java).isEqualTo("Olga's reading")
            refused("""mutation { deleteFeedList(id: $default) }""", "FeedListDefault")

            val calm = graphQlTester.document("""mutation { createFeedList(workspaceId: $workspaceId, name: "Calm") { id } }""").execute()
                .path("createFeedList.id").entity(String::class.java).get()
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $quiet, listId: $calm) { listId } }""").execute()
                .path("moveFeedSource.listId").entity(String::class.java).isEqualTo(calm)
            assertThat(lists().map { it["name"] }).containsExactly("Olga's reading", "Calm", "Out loud")
            // A list read on its own: its sources' items and nobody else's.
            assertThat(itemTitles(listOf(quiet))).containsExactly("Nothing happened")

            // Removed, its sources go back to the default list.
            graphQlTester.document("""mutation { deleteFeedList(id: $calm) }""").execute().path("deleteFeedList").entity(Boolean::class.java).isEqualTo(true)
            assertThat(source(quiet)["listId"].toString()).isEqualTo(default)
        }
        asOther {
            // Their own default, named by how they sign in where no name was written down for them.
            assertThat(lists().map { it["name"] }).containsExactly(other)
            val mine = lists().single()["id"].toString()
            // Somebody else's list is not theirs to change, and is not there for them.
            val owners = asOwner { lists().single { it["isDefault"] == true }["id"].toString() }
            refused("""mutation { updateFeedList(id: $owners, name: "Taken") { id } }""", "FeedListNotFound")
            refused("""mutation { moveFeedSource(sourceId: $gazette, listId: $owners) { id } }""", "FeedListNotFound")
            // A shared source of somebody else's, put in their own list.
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $gazette, listId: $mine) { listId } }""").execute()
                .path("moveFeedSource.listId").entity(String::class.java).isEqualTo(mine)
        }
        // The owner's own filing of it is untouched by somebody else's.
        asOwner { assertThat(source(gazette)["listId"]).isNotNull() }
        assertThat(quietItem.id).isNotNull()
    }

    @Test
    fun `a copy carries every source as private or shared as it was, with where each person put it`() {
        val shared = asOwner { add(shared = true) }
        val private = asOwner { opml("Quiet times", "https://quiet.invalid/feed.xml") }
        asOwner {
            val calm = graphQlTester.document("""mutation { createFeedList(workspaceId: $workspaceId, name: "Calm") { id } }""").execute()
                .path("createFeedList.id").entity(String::class.java).get()
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $private, listId: $calm) { id } }""").execute()
        }
        val carried = transfer.read(workspaceId)
        assertThat(carried.associate { it.name to it.shared }).containsEntry("Gazette", true).containsEntry("Quiet times", false)

        val into = requireNotNull(workspaces.save(Workspace(name = "fv-copy-$stamp")).id)
        transfer.write(into, carried, "somebody", mutableListOf())
        val copied = sources.findByWorkspaceIdOrderByNameAsc(into).associateBy { it.name }
        assertThat(copied.getValue("Quiet times").shared).isFalse()
        assertThat(copied.getValue("Quiet times").createdBy).isEqualTo(owner)
        assertThat(copied.getValue("Gazette").shared).isTrue()
        val placed = placements.findByIdSourceIdIn(listOf(copied.getValue("Quiet times").id!!)).single()
        assertThat(placed.id.userName).isEqualTo(owner)
        assertThat(shared).isNotNull()
    }

    @Test
    fun `a shared list is read by everybody, changed by its owner or an administrator, and never shows a source its readers cannot see`() {
        val quiet = asOwner { opml("Quiet times", "https://quiet.invalid/feed.xml") }
        items.save(FeedItem(sourceId = quiet, workspaceId = workspaceId, guid = "q-1", title = "Nothing happened", publishedAt = OffsetDateTime.now()))
        val calm = asOwner {
            val calm = graphQlTester.document("""mutation { createFeedList(workspaceId: $workspaceId, name: "Calm") { id } }""").execute()
                .path("createFeedList.id").entity(String::class.java).get()
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $quiet, listId: $calm) { id } }""").execute()
            calm
        }
        // Private: not drawn for anybody else, and the workspace's log does not name it or its source.
        asOther { assertThat(lists(all = true).map { it["name"] }).doesNotContain("Calm") }
        assertThat(log()).contains("A private feed list was added").noneMatch { it.contains("Calm") || it.contains("Quiet times") }

        // Shared: its private source goes with it, and both are named from then on.
        asOwner {
            graphQlTester.document("""mutation { updateFeedList(id: $calm, shared: true) { shared } }""").execute()
                .path("updateFeedList.shared").entity(Boolean::class.java).isEqualTo(true)
            assertThat(source(quiet)["shared"]).isEqualTo(true)
        }
        assertThat(log()).contains("Feed list Calm shared with the workspace", "Feed source Quiet times shared with the workspace")
        asOther {
            val seen = lists(all = true).single { it["name"] == "Calm" }
            assertThat(seen["mine"]).isEqualTo(false)
            assertThat(seen["canEdit"]).isEqualTo(false)
            assertThat(seen["ownerName"]).isEqualTo("Olga Owner")
            assertThat(seen["sourceIds"] as List<*>).containsExactly(quiet.toString())
            assertThat(itemTitles(listOf(quiet))).containsExactly("Nothing happened")
            refused("""mutation { updateFeedList(id: $calm, name: "Mine now") { id } }""", "FeedListReadOnly")
            refused("""mutation { deleteFeedList(id: $calm) }""", "FeedListReadOnly")
            refused("""mutation { moveFeedSource(sourceId: $quiet, listId: $calm) { id } }""", "FeedListReadOnly")
            // Their own filing of its source, in a list of theirs.
            val mine = lists().single { it["isDefault"] == true && it["mine"] == true }["id"].toString()
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $quiet, listId: $mine) { listId } }""").execute()
                .path("moveFeedSource.listId").entity(String::class.java).isEqualTo(mine)
        }

        // What the owner puts in it afterwards, or adds straight into it, is shared with it.
        val later = asOwner { opml("Later times", "https://later.invalid/feed.xml") }
        asOwner {
            assertThat(source(later)["shared"]).isEqualTo(false)
            graphQlTester.document("""mutation { moveFeedSource(sourceId: $later, listId: $calm) { shared } }""").execute()
                .path("moveFeedSource.shared").entity(Boolean::class.java).isEqualTo(true)
            val input = mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to "$base/feed.xml", "name" to "Gazette", "listId" to calm)
            graphQlTester.document("""mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { shared listId } }""")
                .variable("input", input).execute().path("addFeedSource.shared").entity(Boolean::class.java).isEqualTo(true)
        }

        // An administrator of the workspace may change it.
        asLead {
            graphQlTester.document("""mutation { updateFeedList(id: $calm, name: "Calm news") { name canEdit } }""").execute()
                .path("updateFeedList.canEdit").entity(Boolean::class.java).isEqualTo(true)
        }
        assertThat(log()).contains("Feed list Calm renamed to Calm news")

        // Private again: its sources go with it, gone for everybody else - wherever they had filed them.
        asOwner {
            graphQlTester.document("""mutation { updateFeedList(id: $calm, shared: false) { shared } }""").execute()
            assertThat(source(quiet)["shared"]).isEqualTo(false)
        }
        assertThat(log()).contains("Feed list Calm news made private", "Feed source Quiet times made private")
        asOther {
            assertThat(lists(all = true).map { it["name"] }).doesNotContain("Calm news")
            assertThat(sourceNames()).doesNotContain("Quiet times")
        }

        // The default list shared: a source that lands there with no list asked for is shared too.
        asOwner {
            val default = lists().single { it["isDefault"] == true }["id"].toString()
            graphQlTester.document("""mutation { updateFeedList(id: $default, shared: true) { shared } }""").execute()
            val landed = opml("Landed", "https://landed.invalid/feed.xml")
            assertThat(source(landed)["shared"]).isEqualTo(true)
        }
    }

    private fun log(): List<String> = audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }

    // ---- helpers ----

    /** A source added as its adder would: into their default list, private, or - [shared] - into a shared list of theirs. */
    private fun add(shared: Boolean?): Long {
        val input = mutableMapOf<String, Any?>("workspaceId" to workspaceId, "kind" to "RSS", "url" to "$base/feed.xml", "name" to "Gazette")
        if (shared == true) input["listId"] = sharedList()
        return graphQlTester.document("""mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id } }""")
            .variable("input", input).execute().path("addFeedSource.id").entity(Long::class.java).get()
    }

    /** The asking person's shared list Out loud, made where there is none. */
    private fun sharedList(): String {
        lists().firstOrNull { it["name"] == "Out loud" && it["mine"] == true }?.let { return it["id"].toString() }
        val id = graphQlTester.document("""mutation { createFeedList(workspaceId: $workspaceId, name: "Out loud") { id } }""").execute()
            .path("createFeedList.id").entity(String::class.java).get()
        graphQlTester.document("""mutation { updateFeedList(id: $id, shared: true) { id } }""").execute()
        return id
    }

    private fun opml(title: String, url: String): Long {
        val file = """<?xml version="1.0"?><opml version="2.0"><head><title>t</title></head><body><outline type="rss" text="$title" title="$title" xmlUrl="$url"/></body></opml>"""
        return graphQlTester.document("""mutation(${'$'}w: ID!, ${'$'}o: String!) { importFeedOpml(workspaceId: ${'$'}w, opml: ${'$'}o) { added { id } } }""")
            .variable("w", workspaceId).variable("o", file).execute().path("importFeedOpml.added[0].id").entity(Long::class.java).get()
    }

    @Suppress("UNCHECKED_CAST")
    private fun source(id: Long): Map<String, Any?> =
        (
            graphQlTester.document("""query { feedSources(workspaceId: $workspaceId) { id name shared owner canEdit listId unreadCount } }""")
                .execute().path("feedSources").entity(List::class.java).get() as List<Map<String, Any?>>
            ).single { it["id"].toString() == id.toString() }

    @Suppress("UNCHECKED_CAST")
    private fun sourceNames(): List<String> =
        (
            graphQlTester.document("""query { feedSources(workspaceId: $workspaceId) { name } }""")
                .execute().path("feedSources").entity(List::class.java).get() as List<Map<String, Any?>>
            ).map { it["name"].toString() }

    @Suppress("UNCHECKED_CAST")
    /** The asking person's own lists, or - [all] - with the lists other people share. */
    private fun lists(all: Boolean = false): List<Map<String, Any?>> =
        (
            graphQlTester.document("""query { feedLists(workspaceId: $workspaceId) { id name isDefault collapsed shared mine canEdit ownerName sourceIds } }""")
                .execute().path("feedLists").entity(List::class.java).get() as List<Map<String, Any?>>
            ).filter { all || it["mine"] == true }

    @Suppress("UNCHECKED_CAST")
    private fun itemTitles(among: List<Long>?): List<String> {
        val filter = among?.let { ", sourceIds: [${it.joinToString()}]" }.orEmpty()
        return (
            graphQlTester.document("""query { feedItems(workspaceId: $workspaceId$filter) { items { title } } }""")
                .execute().path("feedItems.items").entity(List::class.java).get() as List<Map<String, Any?>>
            ).map { it["title"].toString() }
    }

    private fun refused(document: String, code: String) {
        graphQlTester.document(document).execute().errors().expect { it.extensions?.get("code") == code }.verify()
    }

    private fun <T> asOwner(block: () -> T): T = asPerson(owner, members, block)
    private fun <T> asOther(block: () -> T): T = asPerson(other, members, block)
    private fun <T> asLead(block: () -> T): T = asPerson(lead, leads, block)

    private fun <T> asPerson(name: String, role: String, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(name, "n/a", listOf(SimpleGrantedAuthority("ROLE_${role.uppercase()}")))
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    private companion object {
        val FEED = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel><title>The Gazette</title><link>https://gazette.invalid/</link><description>News</description>
              <item><title>Private harbour news</title><link>https://gazette.invalid/harbour</link><guid>h-1</guid>
                <description>The quay is open.</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Library hours</title><link>https://gazette.invalid/library</link><guid>l-1</guid>
                <description>Until nine.</description><pubDate>Sun, 04 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""
    }
}
