package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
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
import java.nio.file.Files

/**
 * Importing and exporting a workspace's feeds as OPML, through the page's door.
 *
 * Pinned: feeds found in outlines nested at any depth, with the folders they
 * sit in; a feed already a source, one listed twice and one with no usable
 * address each skipped with its reason, before and during the import; only the
 * chosen ones added, nothing fetched, one audit entry; a file declaring a
 * DOCTYPE - the external-entity attack - refused whole, with nothing read from
 * the file it names; a file too large or listing too many refused; and the
 * export carrying the RSS sources and not the workflow ones. No address here
 * is ever fetched: they are all `.invalid`.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class FeedOpmlAPITest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "opml-${System.nanoTime()}")).id)
        sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Already here", url = "https://here.invalid/feed.xml", createdBy = "alice"))
    }

    @AfterEach
    fun tearDown() {
        sources.deleteAll(sources.findByWorkspaceIdOrderByNameAsc(workspaceId))
        workspaces.deleteById(workspaceId)
    }

    @Test
    fun `the dialog is shown every feed of nested outlines, each marked as the import would treat it`() {
        val answered = graphQlTester.document(
            """query(${'$'}w: ID!, ${'$'}opml: String!) { feedOpml(workspaceId: ${'$'}w, opml: ${'$'}opml) { title url siteUrl category added problem } }""",
        ).variable("w", workspaceId).variable("opml", NESTED).execute()

        answered.path("feedOpml[*].title").entityList(String::class.java)
            .containsExactly("Top level", "Harbour Gazette", "Deep one", "Already here", "Harbour again", "Broken", "https://bare.invalid/rss")
        assertThat(answered.path("feedOpml[*].category").entityList(String::class.java).get())
            .containsExactly(null, "News", "News / Local", "News", "News", "Tech", null)
        answered.path("feedOpml[1].siteUrl").entity(String::class.java).isEqualTo("https://gazette.invalid/")
        answered.path("feedOpml[*].added").entityList(Boolean::class.java).containsExactly(false, false, false, true, false, false, false)
        assertThat(answered.path("feedOpml[*].problem").entityList(String::class.java).get())
            .containsExactly(null, null, null, "ALREADY_A_SOURCE", "DUPLICATE", "INVALID_ADDRESS", null)
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).hasSize(1)
    }

    @Test
    fun `an import adds the new feeds, skips the rest with reasons, and is audited once`() {
        val answered = import(NESTED, null)

        answered.path("importFeedOpml.added[*].name").entityList(String::class.java)
            .containsExactly("Top level", "Harbour Gazette", "Deep one", "bare.invalid")
        answered.path("importFeedOpml.added[0].lastFetchedAt").valueIsNull()
        answered.path("importFeedOpml.skipped[*].reason").entityList(String::class.java)
            .containsExactly("ALREADY_A_SOURCE", "DUPLICATE", "INVALID_ADDRESS")
        answered.path("importFeedOpml.skipped[*].url").entityList(String::class.java)
            .containsExactly("https://here.invalid/feed.xml", "https://gazette.invalid/feed.xml", "ftp://broken.invalid/feed")
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId).map { it.url })
            .containsExactlyInAnyOrder(
                "https://here.invalid/feed.xml", "https://top.invalid/rss", "https://gazette.invalid/feed.xml",
                "https://deep.invalid/atom", "https://bare.invalid/rss",
            )
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).containsOnlyOnce("4 feeds imported from OPML")
    }

    @Test
    fun `only the feeds ticked are imported`() {
        import(NESTED, listOf("https://deep.invalid/atom", "https://here.invalid/feed.xml"))
            .path("importFeedOpml.added[*].name").entityList(String::class.java).containsExactly("Deep one")
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId).map { it.name }).containsExactlyInAnyOrder("Already here", "Deep one")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }).contains("1 feed imported from OPML")
    }

    @Test
    fun `a file declaring an external entity is refused whole, and the file it names is never read`() {
        val secret = Files.createTempFile("opml-secret", ".txt").also { Files.writeString(it, "the secret of the host") }
        val attack = """<?xml version="1.0"?>
            <!DOCTYPE opml [ <!ENTITY secret SYSTEM "${secret.toUri()}"> ]>
            <opml version="2.0"><body><outline text="&secret;" xmlUrl="https://xxe.invalid/&secret;"/></body></opml>"""
        try {
            import(attack, null).errors().satisfy { errors ->
                assertThat(errors).hasSize(1)
                assertThat(errors.single().message).contains("DOCTYPE").doesNotContain("secret of the host")
                assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedOpmlInvalid")
            }
            assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).hasSize(1)
            assertThat(sources.findAll().mapNotNull { it.url }).noneMatch { "secret" in it }
        } finally {
            Files.deleteIfExists(secret)
        }
    }

    @Test
    fun `something that is not OPML is refused in words`() {
        import("<rss><channel/></rss>", null).errors().satisfy { errors ->
            assertThat(errors.single().message).isEqualTo("That file could not be read as OPML: its root element is <rss>, not <opml>")
        }
        import("not xml at all", null).errors().satisfy { errors ->
            assertThat(errors.single().message).contains("not well-formed")
        }
    }

    @Test
    fun `a bare ampersand in an address, as readers write them, is read rather than refused`() {
        val loose = """<opml version="1.0"><body><outline text="Loose" xmlUrl="https://loose.invalid/rss?a=1&b=2"/></body></opml>"""
        import(loose, null).path("importFeedOpml.added[0].url").entity(String::class.java).isEqualTo("https://loose.invalid/rss?a=1&b=2")
    }

    @Test
    fun `a file listing more feeds than the cap is refused before anything is added`() {
        val many = (1..501).joinToString("") { """<outline text="F$it" xmlUrl="https://many.invalid/$it"/>""" }
        import("""<opml version="2.0"><body>$many</body></opml>""", null).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("FeedOpmlTooMany")
            assertThat(errors.single().message).isEqualTo("That OPML file lists more feeds than this server imports at once: at most 500")
        }
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).hasSize(1)
    }

    @Test
    fun `the export is the RSS sources as OPML, without the workflow ones, and imports back`() {
        sources.save(FeedSource(workspaceId = workspaceId, kind = FeedSourceKind.WORKFLOW, name = "A workflow", workflowId = 1, createdBy = "alice"))
        sources.save(
            FeedSource(
                workspaceId = workspaceId, kind = FeedSourceKind.RSS, name = "Q & A", url = "https://qa.invalid/rss?x=1&y=2",
                siteUrl = "https://qa.invalid/", createdBy = "alice",
            ),
        )
        val exported = graphQlTester.document("""{ feedOpmlExport(workspaceId: $workspaceId) }""").execute()
            .path("feedOpmlExport").entity(String::class.java).get()

        assertThat(exported).contains("<opml version=\"2.0\">", "xmlUrl=\"https://qa.invalid/rss?x=1&amp;y=2\"", "text=\"Q &amp; A\"", "htmlUrl=\"https://qa.invalid/\"")
            .doesNotContain("A workflow")
        assertThat(FeedOpml.read(exported).map { it.url }).containsExactly("https://here.invalid/feed.xml", "https://qa.invalid/rss?x=1&y=2")
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who cannot see the workspace can neither import nor export`() {
        import(NESTED, null).errors().expect { true }.verify()
        graphQlTester.document("""{ feedOpmlExport(workspaceId: $workspaceId) }""").execute().errors().expect { true }.verify()
        assertThat(sources.findByWorkspaceIdOrderByNameAsc(workspaceId)).hasSize(1)
    }

    private fun import(opml: String, urls: List<String>?) = graphQlTester.document(
        """mutation(${'$'}w: ID!, ${'$'}opml: String!, ${'$'}urls: [String!]) {
             importFeedOpml(workspaceId: ${'$'}w, opml: ${'$'}opml, urls: ${'$'}urls) {
               added { name url lastFetchedAt } skipped { title url reason } } }""",
    ).variable("w", workspaceId).variable("opml", opml).variable("urls", urls).execute()

    private companion object {
        val NESTED = """<?xml version="1.0" encoding="UTF-8"?>
            <opml version="2.0">
              <head><title>Subscriptions</title></head>
              <body>
                <outline text="Top level" type="rss" xmlUrl="https://top.invalid/rss"/>
                <outline text="News">
                  <outline title="Harbour Gazette" text="ignored" type="rss" xmlUrl="https://gazette.invalid/feed.xml" htmlUrl="https://gazette.invalid/"/>
                  <outline text="Local">
                    <outline text="Deep one" type="rss" xmlUrl="https://deep.invalid/atom"/>
                  </outline>
                  <outline text="Already here" type="rss" xmlUrl="https://here.invalid/feed.xml"/>
                  <outline text="Harbour again" type="rss" xmlUrl="https://gazette.invalid/feed.xml"/>
                </outline>
                <outline text="Tech">
                  <outline text="Broken" type="rss" xmlUrl="ftp://broken.invalid/feed"/>
                </outline>
                <outline type="rss" xmlUrl="https://bare.invalid/rss"/>
              </body>
            </opml>"""
    }
}
