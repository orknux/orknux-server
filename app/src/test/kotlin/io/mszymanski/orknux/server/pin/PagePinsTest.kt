package io.mszymanski.orknux.server.pin

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder

/**
 * The footer's pins: pinned, renamed, reordered and unpinned through their
 * own doors, each person's alone, capped, and refused anything that is not an
 * address inside the application.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class PagePinsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val pins: PagePinRepository,
) {

    @BeforeEach
    fun setUp() {
        pins.deleteAll()
        signedInAs("alice")
    }

    @AfterEach
    fun tearDown() = SecurityContextHolder.clearContext()

    private fun signedInAs(name: String) {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(name, null, emptyList())
    }

    private fun pin(address: String, title: String) = graphQlTester
        .document("mutation(\$a: String!, \$t: String!) { pinPage(address: \$a, title: \$t) { id address title position } }")
        .variable("a", address).variable("t", title).execute()

    private fun titles() = graphQlTester.document("{ pagePins { title } }").execute()
        .path("pagePins[*].title").entityList(String::class.java)

    private fun ids(): List<String> = graphQlTester.document("{ pagePins { id } }").execute()
        .path("pagePins[*].id").entityList(String::class.java).get()

    @Test
    fun `a page is pinned with its whole address, once, at the end of the row`() {
        pin("/workspace/1/workflows", "Workflows").path("pinPage[*].title").entityList(String::class.java).containsExactly("Workflows")
        val second = pin("/workspace/1/explore/feeds?source=7#top", "Feeds - Hacker News")
        second.path("pinPage[1].address").entity(String::class.java).isEqualTo("/workspace/1/explore/feeds?source=7#top")
        second.path("pinPage[*].position").entityList(Int::class.java).containsExactly(0, 1)

        pin("/workspace/1/workflows", "Again").path("pinPage[*].title").entityList(String::class.java)
            .containsExactly("Workflows", "Feeds - Hacker News")
    }

    @Test
    fun `a pin is renamed, reordered and unpinned`() {
        pin("/a", "A")
        pin("/b", "B")
        pin("/c", "C")
        val (a, b, c) = ids()

        graphQlTester.document("mutation(\$id: ID!) { renamePagePin(id: \$id, title: \"  Bee  \") { title } }")
            .variable("id", b).execute().path("renamePagePin[*].title").entityList(String::class.java).containsExactly("A", "Bee", "C")

        graphQlTester.document("mutation(\$ids: [ID!]!) { reorderPagePins(ids: \$ids) { title } }")
            .variable("ids", listOf(c, a, b)).execute().path("reorderPagePins[*].title").entityList(String::class.java)
            .containsExactly("C", "A", "Bee")
        titles().containsExactly("C", "A", "Bee")

        graphQlTester.document("mutation(\$ids: [ID!]!) { reorderPagePins(ids: \$ids) { title } }")
            .variable("ids", listOf(c, a)).execute().errors()
            .expect { it.extensions["code"] == "PagePinOrderInvalid" }.verify()

        graphQlTester.document("mutation(\$id: ID!) { unpinPage(id: \$id) { title position } }")
            .variable("id", a).execute().path("unpinPage[*].title").entityList(String::class.java).containsExactly("C", "Bee")
        titles().containsExactly("C", "Bee")
    }

    @Test
    fun `pins are each person's own`() {
        pin("/workspace/1/agents", "Agents")
        val alices = ids().single()

        signedInAs("bob")
        titles().hasSize(0)
        pin("/docs", "Manual")
        titles().containsExactly("Manual")

        graphQlTester.document("mutation(\$id: ID!) { renamePagePin(id: \$id, title: \"Mine now\") { title } }")
            .variable("id", alices).execute().errors().expect { it.extensions["code"] == "PagePinNotFound" }.verify()
        graphQlTester.document("mutation(\$id: ID!) { unpinPage(id: \$id) { title } }")
            .variable("id", alices).execute().errors().expect { it.extensions["code"] == "PagePinNotFound" }.verify()
        graphQlTester.document("mutation(\$ids: [ID!]!) { reorderPagePins(ids: \$ids) { title } }")
            .variable("ids", listOf(ids().single(), alices)).execute().errors()
            .expect { it.extensions["code"] == "PagePinOrderInvalid" }.verify()

        signedInAs("alice")
        titles().containsExactly("Agents")
    }

    @Test
    fun `the row is capped, and only addresses inside the application are pinned`() {
        repeat(PagePins.LIMIT) { pin("/page/$it", "Page $it") }
        pin("/one-too-many", "Too many").errors().expect {
            it.extensions["code"] == "PagePinLimit" && (it.extensions["arguments"] as Map<*, *>)["limit"] == PagePins.LIMIT
        }.verify()
        assertThat(pins.findByUserNameOrderByPositionAscIdAsc("alice")).hasSize(PagePins.LIMIT)

        pins.deleteAll()
        listOf("https://example.invalid/", "//example.invalid/x", "javascript:alert(1)", "/a b", "").forEach { address ->
            pin(address, "Out").errors().expect { it.extensions["code"] == "PagePinAddressInvalid" }.verify()
        }
        pin("/fine", " ").errors().expect { it.extensions["code"] == "PagePinTitleInvalid" }.verify()
        assertThat(pins.count()).isZero()
    }

    @Test
    fun `nobody signed in has no pins`() {
        SecurityContextHolder.clearContext()
        graphQlTester.document("{ pagePins { id } }").execute().errors().expect { it.extensions["code"] == "SignInRequired" }.verify()
    }
}
