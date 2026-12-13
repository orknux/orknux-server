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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Admin Settings -> Feed sources: the installation's block list or allow list,
 * against a stub feed and a stub Mastodon on the loopback - `127.0.0.1` and
 * `localhost` are the same server under two names, so a rule can name one and
 * not the other. Nothing here reaches the network.
 *
 * Pinned: the policy is an administrator's alone, reading and writing; a block
 * rule refuses an RSS source and a Mastodon one before their servers are
 * asked, with the rule's note, and the previews and suggestions the same way;
 * an existing source the rule names is not read by the clock or by Refresh,
 * says why, keeps its entries, and is counted where the rule is saved; an
 * allow list refuses what it does not name; the tester names the rule that
 * decides; OPML, a workspace copy, the directory and the recommendations
 * leave out what is refused; every change is audited in the words the screen
 * uses; and the matcher's three kinds of rule.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedPolicyTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val items: FeedItemRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val feeds: FeedService,
    @Autowired val transfer: FeedTransfer,
    @Autowired val policy: FeedPolicy,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "feed-policy-${System.nanoTime()}")).id)
        asked.clear()
    }

    @AfterEach
    fun tearDown() {
        // The policy is the installation's: left set, it would refuse the next class's feeds.
        policy.save(FeedPolicyDraft(FeedPolicyMode.OFF, emptyList()), "test")
        listOf(workspaceId).forEach { id ->
            sources.findByWorkspaceIdOrderByNameAsc(id).forEach { source ->
                items.deleteAllById(items.idsOf(requireNotNull(source.id)))
                sources.delete(source)
            }
            workspaces.deleteById(id)
        }
    }

    private val save = """mutation(${'$'}input: FeedPolicyInput!) {
        saveFeedPolicy(input: ${'$'}input) { mode rules { match value kind note } impact { sources workspaces affected { workspaceName kind name address rule } } } }"""

    private fun savePolicy(mode: String, vararg rules: Map<String, Any?>) =
        graphQlTester.document(save).variable("input", mapOf("mode" to mode, "rules" to rules.toList())).execute()

    private fun rule(match: String, value: String, kind: String? = null, note: String? = null) =
        mapOf("match" to match, "value" to value, "kind" to kind, "note" to note)

    private val add = """mutation(${'$'}input: AddFeedSourceInput!) { addFeedSource(input: ${'$'}input) { id name itemCount blocked { outcome what note message } } }"""

    private fun addRss(url: String) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "RSS", "url" to url)).execute()

    private fun addMastodon(instance: String) = graphQlTester.document(add)
        .variable("input", mapOf("workspaceId" to workspaceId, "kind" to "MASTODON", "mastodon" to mapOf("instance" to instance, "timeline" to "TAG", "target" to "rust")))
        .execute()

    private fun codeOf(answer: org.springframework.graphql.test.tester.GraphQlTester.Response): Pair<String?, String?> {
        var said: Pair<String?, String?> = null to null
        answer.errors().satisfy { errors -> said = errors.single().extensions?.get("code") as String? to errors.single().message }
        return said
    }

    private fun auditSaid() = audit.findAll().filter { it.workspaceId == null }.map { it.message }

    @Test
    @WithMockUser(username = "bob")
    fun `somebody who is not an administrator can neither read nor change the policy`() {
        graphQlTester.document("{ feedPolicy { mode } }").execute().errors().satisfy { assertThat(it).hasSize(1) }
        graphQlTester.document("""{ feedPolicyCheck(address: "example.com") { allowed } }""").execute().errors().satisfy { assertThat(it).hasSize(1) }
        savePolicy("BLOCK", rule("HOST", "example.com")).errors().satisfy { assertThat(it).hasSize(1) }
        assertThat(policy.current().mode).isEqualTo(FeedPolicyMode.OFF)
    }

    @Test
    fun `a block rule refuses an RSS source and a Mastodon one before their servers are asked, saying why`() {
        savePolicy("BLOCK", rule("HOST", "127.0.0.1", note = "Our own test box, not news"), rule("SERVER", "localhost", kind = "MASTODON"))
            .path("saveFeedPolicy.mode").entity(String::class.java).isEqualTo("BLOCK")
            .path("saveFeedPolicy.rules[*].value").entityList(String::class.java).containsExactly("127.0.0.1", "localhost")
        assertThat(auditSaid()).contains(
            "Feed policy set to block list",
            "Feed source rule 127.0.0.1 added (blocks)",
            "Feed source rule localhost for Mastodon added (blocks)",
        )

        val (code, message) = codeOf(addRss("http://127.0.0.1:$port/feed.xml"))
        assertThat(code).isEqualTo("FeedSourceBlocked")
        assertThat(message).isEqualTo("Blocked by the installation's feed policy: Our own test box, not news")
        val (mastodonCode, mastodonSaid) = codeOf(addMastodon("http://localhost:$port"))
        assertThat(mastodonCode).isEqualTo("FeedSourceBlockListed")
        assertThat(mastodonSaid).isEqualTo("Blocked by the installation's feed policy: Mastodon on localhost is on its block list")
        assertThat(codeOf(graphQlTester.document("""{ feedPreview(workspaceId: $workspaceId, url: "http://127.0.0.1:$port/feed.xml") { title } }""").execute()).first)
            .isEqualTo("FeedSourceBlocked")
        assertThat(codeOf(graphQlTester.document("""{ feedMastodonPreview(workspaceId: $workspaceId, mastodon: { instance: "http://localhost:$port", timeline: TAG, target: "rust" }) { title } }""").execute()).first)
            .isEqualTo("FeedSourceBlockListed")
        graphQlTester.document("""{ feedFediverseSuggestions(workspaceId: $workspaceId, what: HASHTAG, instance: "http://localhost:$port", prefix: "ru") { value } }""").execute()
            .path("feedFediverseSuggestions").entityList(Any::class.java).hasSize(0)
        assertThat(asked).isEmpty()
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()

        // The same server under the other name, and the RSS rule not about Mastodon: neither is refused.
        addRss("http://localhost:$port/feed.xml").path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)
            .path("addFeedSource.blocked").valueIsNull()
        // A page naming a feed on a blocked host: the page is read, the feed is not asked for.
        asked.clear()
        assertThat(codeOf(addRss("http://localhost:$port/elsewhere")).first).isEqualTo("FeedSourceBlocked")
        assertThat(asked).containsExactly("/elsewhere")
    }

    @Test
    fun `an existing source the policy stops is not read, says why, keeps its entries and is counted`() {
        val id = addRss("http://127.0.0.1:$port/feed.xml").path("addFeedSource.id").entity(Long::class.java).get()
        assertThat(items.countBySourceId(id)).isEqualTo(2)

        savePolicy("BLOCK", rule("ADDRESS", "127.0.0.1:$port/feed", note = "Moved to the intranet"))
            .path("saveFeedPolicy.impact.sources").entity(Int::class.java).isEqualTo(1)
            .path("saveFeedPolicy.impact.workspaces").entity(Int::class.java).isEqualTo(1)
            .path("saveFeedPolicy.impact.affected[0].rule").entity(Int::class.java).isEqualTo(1)
            // A private source is named by its address, never its name.
            .path("saveFeedPolicy.impact.affected[0].name").valueIsNull()
            .path("saveFeedPolicy.impact.affected[0].address").entity(String::class.java).isEqualTo("http://127.0.0.1:$port/feed.xml")

        graphQlTester.document("{ feedSources(workspaceId: $workspaceId) { blocked { outcome what note message } itemCount } }").execute()
            .path("feedSources[0].blocked.outcome").entity(String::class.java).isEqualTo("BLOCKED")
            .path("feedSources[0].blocked.note").entity(String::class.java).isEqualTo("Moved to the intranet")
            .path("feedSources[0].blocked.message").entity(String::class.java).isEqualTo("Blocked by the installation's feed policy: Moved to the intranet")
            .path("feedSources[0].itemCount").entity(Int::class.java).isEqualTo(2)

        asked.clear()
        feeds.fetch(id)
        feeds.tick()
        assertThat(asked).isEmpty()
        assertThat(codeOf(graphQlTester.document("mutation { refreshFeedSource(id: $id) { id } }").execute()).first).isEqualTo("FeedSourceBlocked")
        // Its entries stay readable, as the feed carried them: the article's page is not asked for either.
        val entry = items.findBySourceIdOrderByPublishedAtDescIdDesc(id).first()
        graphQlTester.document("{ feedArticle(itemId: ${entry.id}) { fromFeed } }").execute().path("feedArticle.fromFeed").entity(Boolean::class.java).isEqualTo(true)
        assertThat(asked).isEmpty()

        // Lifted, it is read again at once: nothing was written on it to undo.
        savePolicy("OFF")
        assertThat(auditSaid()).contains("Feed policy switched off", "Feed source rule 127.0.0.1:$port/feed removed")
        feeds.fetch(id)
        assertThat(asked).contains("/feed.xml")
        assertThat(sources.findById(id).get().lastError).isNull()
    }

    @Test
    fun `an allow list refuses what it does not name, and the tester names the rule that decides`() {
        savePolicy("ALLOW", rule("HOST", "localhost"), rule("SERVER", "mastodon.social", kind = "MASTODON"))
        assertThat(auditSaid()).contains("Feed policy set to allow list", "Feed source rule localhost added (allows)")

        val (code, message) = codeOf(addRss("http://127.0.0.1:$port/feed.xml"))
        assertThat(code).isEqualTo("FeedSourceNotAllowed")
        assertThat(message).isEqualTo("Blocked by the installation's feed policy: only the sources on its allow list may be read, and 127.0.0.1 is not on it")
        addRss("http://localhost:$port/feed.xml").path("addFeedSource.itemCount").entity(Int::class.java).isEqualTo(2)

        val check = """query(${'$'}a: String!, ${'$'}k: FeedSourceKind, ${'$'}d: FeedPolicyInput) { feedPolicyCheck(address: ${'$'}a, kind: ${'$'}k, draft: ${'$'}d) { allowed outcome matchedRule what message } }"""
        graphQlTester.document(check).variable("a", "https://news.localhost/rss").execute()
            .path("feedPolicyCheck.allowed").entity(Boolean::class.java).isEqualTo(true)
            .path("feedPolicyCheck.matchedRule").entity(Int::class.java).isEqualTo(1)
        graphQlTester.document(check).variable("a", "mastodon.social").variable("k", "MASTODON").execute()
            .path("feedPolicyCheck.outcome").entity(String::class.java).isEqualTo("ALLOWED")
            .path("feedPolicyCheck.matchedRule").entity(Int::class.java).isEqualTo(2)
        // A server rule about Mastodon says nothing of Lemmy on the same server.
        graphQlTester.document(check).variable("a", "mastodon.social").variable("k", "LEMMY").execute()
            .path("feedPolicyCheck.outcome").entity(String::class.java).isEqualTo("NOT_LISTED")
        // A draft is asked about before it is saved, and nothing is saved by asking.
        graphQlTester.document(check).variable("a", "https://example.com/feed").variable("d", mapOf("mode" to "BLOCK", "rules" to listOf(rule("HOST", "example.com", note = "No")))).execute()
            .path("feedPolicyCheck.outcome").entity(String::class.java).isEqualTo("BLOCKED")
            .path("feedPolicyCheck.message").entity(String::class.java).isEqualTo("Blocked by the installation's feed policy: No")
        assertThat(policy.current().mode).isEqualTo(FeedPolicyMode.ALLOW)
    }

    @Test
    fun `OPML and a workspace copy leave out what is refused, and say so`() {
        val made = addRss("http://127.0.0.1:$port/feed.xml").path("addFeedSource.id").entity(Long::class.java).get()
        assertThat(made).isPositive()
        savePolicy("BLOCK", rule("HOST", "127.0.0.1"))

        val opml = """<opml version="2.0"><body><outline type="rss" text="Blocked" xmlUrl="http://127.0.0.1:$port/other.xml"/><outline type="rss" text="Fine" xmlUrl="http://localhost:$port/other.xml"/></body></opml>"""
        graphQlTester.document("""mutation(${'$'}o: String!) { importFeedOpml(workspaceId: $workspaceId, opml: ${'$'}o) { added { name } skipped { url reason } } }""")
            .variable("o", opml).execute()
            .path("importFeedOpml.added[*].name").entityList(String::class.java).containsExactly("Fine")
            .path("importFeedOpml.skipped[*].reason").entityList(String::class.java).containsExactly("BLOCKED")

        val into = requireNotNull(workspaces.save(Workspace(name = "feed-policy-copy-${System.nanoTime()}")).id)
        try {
            val notes = mutableListOf<String>()
            assertThat(transfer.write(into, transfer.read(workspaceId), "alice", notes)).isEqualTo(1)
            assertThat(notes).anyMatch { it.contains("was left out: blocked by the installation's feed policy: 127.0.0.1 is on its block list") }
        } finally {
            sources.findByWorkspaceIdOrderByNameAsc(into).forEach { sources.delete(it) }
            workspaces.deleteById(into)
        }
    }

    @Test
    fun `a rule that is no host, server or address is refused whole, naming it`() {
        savePolicy("BLOCK", rule("HOST", "example.com"), rule("HOST", "not a host")).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedPolicyRuleInvalid")
            assertThat(errors.single().message).isEqualTo("Rule 2: \"not a host\" is not a host, a server or an address")
        }
        savePolicy("BLOCK", rule("SERVER", "example.com", kind = "RSS")).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedPolicyRuleKind")
        }
        assertThat(policy.current().rules).isEmpty()
    }

    @Test
    fun `the matcher - a host with its subdomains, a server exactly, an address by its start`() {
        fun verdict(mode: FeedPolicyMode, rule: FeedPolicyRule, subject: FeedPolicySubject) =
            policy.verdict(subject, FeedPolicyDraft(mode, listOf(rule))).outcome
        val host = FeedPolicyRule(FeedPolicyMatch.HOST, "https://Example.com/whatever")
        assertThat(verdict(FeedPolicyMode.BLOCK, host, FeedPolicySubject(FeedSourceKind.RSS, url = "news.example.com/feed"))).isEqualTo(FeedPolicyOutcome.BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, host, FeedPolicySubject(FeedSourceKind.RSS, url = "https://notexample.com/feed"))).isEqualTo(FeedPolicyOutcome.NOT_BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, host, FeedPolicySubject(FeedSourceKind.LEMMY, instance = "https://lemmy.example.com", target = "tech"))).isEqualTo(FeedPolicyOutcome.BLOCKED)
        // A workflow or a search names no server, so no rule is about it.
        assertThat(verdict(FeedPolicyMode.ALLOW, host, FeedPolicySubject(FeedSourceKind.SEARCH))).isEqualTo(FeedPolicyOutcome.NOT_GOVERNED)

        val server = FeedPolicyRule(FeedPolicyMatch.SERVER, "lemmy.ml")
        assertThat(verdict(FeedPolicyMode.BLOCK, server, FeedPolicySubject(FeedSourceKind.LEMMY, instance = "https://lemmy.world", target = "linux@lemmy.ml"))).isEqualTo(FeedPolicyOutcome.BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, server, FeedPolicySubject(FeedSourceKind.LEMMY, instance = "https://sub.lemmy.ml", target = "linux"))).isEqualTo(FeedPolicyOutcome.NOT_BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, server, FeedPolicySubject(FeedSourceKind.RSS, url = "https://lemmy.ml/feeds/all.xml"))).isEqualTo(FeedPolicyOutcome.NOT_BLOCKED)

        val address = FeedPolicyRule(FeedPolicyMatch.ADDRESS, "https://www.example.com/feeds/")
        assertThat(verdict(FeedPolicyMode.BLOCK, address, FeedPolicySubject(FeedSourceKind.RSS, url = "http://example.com/feeds/tech.xml"))).isEqualTo(FeedPolicyOutcome.BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, address, FeedPolicySubject(FeedSourceKind.RSS, url = "https://example.com/blog/rss"))).isEqualTo(FeedPolicyOutcome.NOT_BLOCKED)

        val everyPeertube = FeedPolicyRule(FeedPolicyMatch.HOST, "*", FeedSourceKind.PEERTUBE)
        assertThat(verdict(FeedPolicyMode.BLOCK, everyPeertube, FeedPolicySubject(FeedSourceKind.PEERTUBE, instance = "https://framatube.org"))).isEqualTo(FeedPolicyOutcome.BLOCKED)
        assertThat(verdict(FeedPolicyMode.BLOCK, everyPeertube, FeedPolicySubject(FeedSourceKind.RSS, url = "https://framatube.org/feeds"))).isEqualTo(FeedPolicyOutcome.NOT_BLOCKED)
    }

    companion object {
        /** Each path asked of the stub. */
        val asked = CopyOnWriteArrayList<String>()

        private val stub: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            fun answer(path: String, type: String, body: (String) -> String) = createContext(path) { exchange ->
                asked += exchange.requestURI.toString()
                val host = exchange.requestHeaders.getFirst("Host").orEmpty()
                val bytes = body(host).toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", type)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            answer("/feed.xml", "application/rss+xml") { FEED }
            answer("/other.xml", "application/rss+xml") { FEED }
            // A page whose feed lives on the other name of the same server.
            answer("/elsewhere", "text/html") { host ->
                """<html><head><link rel="alternate" type="application/rss+xml" href="http://127.0.0.1:${host.substringAfter(':')}/feed.xml"></head><body>Hi</body></html>"""
            }
            answer("/api/v1/timelines/tag/rust", "application/json") { "[]" }
            answer("/api/v2/search", "application/json") { """{"hashtags":[{"name":"rust"}],"accounts":[]}""" }
            start()
        }

        val port: Int get() = stub.address.port

        @JvmStatic
        @AfterAll
        fun stop() = stub.stop(0)

        private val FEED = """<?xml version="1.0"?><rss version="2.0"><channel><title>Stub</title><link>http://example.invalid/</link>
            <item><title>One</title><link>http://example.invalid/one</link><guid>one</guid><description>First</description></item>
            <item><title>Two</title><link>http://example.invalid/two</link><guid>two</guid><description>Second</description></item>
            </channel></rss>"""
    }
}
