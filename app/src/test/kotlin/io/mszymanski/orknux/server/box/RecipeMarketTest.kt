package io.mszymanski.orknux.server.box

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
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
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Recipes from orknux.ai, asked of a stub that answers the contract in
 * `docs/orknux-ai/recipes.graphql` - or does not.
 *
 * Pinned: the listing passes orknux.ai's recipes on with the search it was
 * given, the documents sent are the contract's word for word, an install copies
 * into the catalog chosen (the default where none is) and remembers slug and
 * version, an update applies a newer version and refuses to overwrite local
 * edits unless told to, and an orknux.ai that is down or has not heard of the
 * question is refused as RecipeMarketUnavailable - every time, nothing kept.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RecipeMarketTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val catalogs: BoxRecipeCatalogRepository,
    @Autowired val recipes: BoxRecipeRepository,
    @Autowired val marks: BoxRecipeMarkRepository,
    @Autowired val grants: BoxRecipeCatalogGrantRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    @BeforeEach
    fun setUp() {
        clean()
        answer = Answer.RECIPES
        version = 1
        old = false
        asked.clear()
    }

    @AfterEach
    fun clean() {
        marks.deleteAll()
        grants.deleteAll()
        recipes.deleteAll()
        catalogs.deleteAll(catalogs.findAll().filterNot { it.isDefault })
        audit.deleteAll()
    }

    private fun list(query: String? = null) = graphQlTester.document(
        """query(${'$'}q: String) { marketRecipes(query: ${'$'}q) { slug title summary text version updatedAt author tags
             requires { kind value note } installed { id marketVersion } } }""",
    ).variable("q", query).execute()

    private fun install(slug: String, catalogId: Long? = null) = graphQlTester.document(
        """mutation(${'$'}s: String!, ${'$'}c: ID) { installMarketRecipe(slug: ${'$'}s, catalogId: ${'$'}c) {
             id catalogId name key description content marketSlug marketVersion marketEdited } }""",
    ).variable("s", slug).variable("c", catalogId?.toString()).execute()

    private fun update(id: Long, overwrite: Boolean? = null) = graphQlTester.document(
        """mutation(${'$'}id: ID!, ${'$'}o: Boolean) { updateMarketRecipe(id: ${'$'}id, overwrite: ${'$'}o) {
             id name content marketVersion marketEdited } }""",
    ).variable("id", id.toString()).variable("o", overwrite).execute()

    private fun codeOf(response: org.springframework.graphql.test.tester.GraphQlTester.Response): Any? {
        var code: Any? = null
        response.errors().satisfy { errors ->
            assertThat(errors).hasSize(1)
            code = errors.single().extensions?.get("code")
        }
        return code
    }

    @Test
    fun `the listing passes orknux_ai's recipes on, with the search, in the contract's words`() {
        val answered = list("chromium")

        answered.path("marketRecipes[*].slug").entityList(String::class.java).containsExactly("chromium-in-a-box", "docker-in-a-box")
        answered.path("marketRecipes[0].requires[*].kind").entityList(String::class.java).containsExactly("image", "network")
        answered.path("marketRecipes[0].requires[0].value").entity(String::class.java).isEqualTo("orknux/orkbox-playwright:latest")
        answered.path("marketRecipes[0].tags").entityList(String::class.java).containsExactly("browser", "playwright")
        answered.path("marketRecipes[0].author").entity(String::class.java).isEqualTo("Orknux")
        answered.path("marketRecipes[0].installed").valueIsNull()

        val sent = mapper.readTree(asked.single())
        assertThat(sent.path("query").asString()).isEqualTo(
            "query(\$q: String, \$t: String) { marketRecipes(query: \$q, tag: \$t) " +
                "{ slug title summary version updatedAt author tags requires { kind value note } text " +
                "extends parameters { name label description kind default required } } }",
        )
        assertThat(sent.path("variables").path("q").asString()).isEqualTo("chromium")
        assertThat(sent.path("variables").path("t").isNull).isTrue()
    }

    @Test
    fun `an install copies into the default catalog, or the one named, and remembers where it came from`() {
        val installed = install("chromium-in-a-box")
        val defaultId = requireNotNull(catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull()?.id)
        installed.path("installMarketRecipe.catalogId").entity(String::class.java).isEqualTo(defaultId.toString())
        installed.path("installMarketRecipe.name").entity(String::class.java).isEqualTo("Chromium in a box")
        installed.path("installMarketRecipe.key").entity(String::class.java).isEqualTo("chromium-in-a-box")
        installed.path("installMarketRecipe.description").entity(String::class.java).isEqualTo("Headless Chromium with Playwright.")
        installed.path("installMarketRecipe.content").entity(String::class.java).isEqualTo(text(1))
        installed.path("installMarketRecipe.marketSlug").entity(String::class.java).isEqualTo("chromium-in-a-box")
        installed.path("installMarketRecipe.marketVersion").entity(Int::class.java).isEqualTo(1)
        installed.path("installMarketRecipe.marketEdited").entity(Boolean::class.java).isEqualTo(false)
        assertThat(mapper.readTree(asked.last()).path("query").asString()).isEqualTo(
            "query(\$s: String!) { marketRecipe(slug: \$s) " +
                "{ slug title summary text version updatedAt author tags requires { kind value note } " +
                "extends parameters { name label description kind default required } } }",
        )

        val browsers = requireNotNull(catalogs.save(BoxRecipeCatalog(name = "Browsers", createdBy = "alice")).id)
        install("docker-in-a-box", browsers).path("installMarketRecipe.catalogId").entity(String::class.java).isEqualTo(browsers.toString())

        list().path("marketRecipes[0].installed.marketVersion").entity(Int::class.java).isEqualTo(1)
        assertThat(audit.findAll().map { it.message })
            .contains("Recipe Chromium in a box installed from orknux.ai", "Recipe Docker in a box installed from orknux.ai")
    }

    @Test
    fun `an orknux_ai that does not know extends and parameters is asked the first shape, word for word`() {
        old = true
        list("chromium").path("marketRecipes[*].slug").entityList(String::class.java).containsExactly("chromium-in-a-box", "docker-in-a-box")
        assertThat(asked).hasSize(2)
        assertThat(mapper.readTree(asked.last()).path("query").asString()).isEqualTo(
            "query(\$q: String, \$t: String) { marketRecipes(query: \$q, tag: \$t) " +
                "{ slug title summary version updatedAt author tags requires { kind value note } text } }",
        )
        install("chromium-in-a-box").path("installMarketRecipe.marketVersion").entity(Int::class.java).isEqualTo(1)
        assertThat(mapper.readTree(asked.last()).path("query").asString()).isEqualTo(
            "query(\$s: String!) { marketRecipe(slug: \$s) " +
                "{ slug title summary text version updatedAt author tags requires { kind value note } } }",
        )
    }

    @Test
    fun `installing a recipe that extends one not here installs that one too, with its parameters`() {
        val installed = install("open-reddit-com")
        installed.path("installMarketRecipe.name").entity(String::class.java).isEqualTo("Open reddit.com")
        val child = recipes.findByMarketSlug("open-reddit-com")!!
        val parent = recipes.findByMarketSlug("chromium-in-a-box")!!
        assertThat(child.extendsId).isEqualTo(parent.id)
        assertThat(parent.catalogId).isEqualTo(child.catalogId)
        assertThat(RecipeChain.parametersOf(child).map { it.name to it.kind }).containsExactly(
            "reddit_user" to RecipeParameterKind.TEXT,
            "reddit_password" to RecipeParameterKind.SECRET,
        )
        assertThat(audit.findAll().map { it.message }).contains("Recipe Chromium in a box installed from orknux.ai, as what another extends")

        // The parent already here is used, not installed twice.
        recipes.delete(child)
        install("open-reddit-com")
        assertThat(recipes.findAll().count { it.marketSlug == "chromium-in-a-box" }).isEqualTo(1)
    }

    @Test
    fun `the same recipe is not installed twice, and an unknown slug is refused`() {
        install("chromium-in-a-box")
        assertThat(codeOf(install("chromium-in-a-box"))).isEqualTo("MarketRecipeAlreadyInstalled")
        assertThat(codeOf(install("nothing-here"))).isEqualTo("MarketRecipeNotFound")
    }

    @Test
    fun `a newer version is offered and applied, and the same version changes nothing`() {
        val id = installedId()
        list().path("marketRecipes[0].version").entity(Int::class.java).isEqualTo(1)

        update(id).path("updateMarketRecipe.marketVersion").entity(Int::class.java).isEqualTo(1)
        assertThat(audit.findAll().map { it.message }).doesNotContain("Recipe Chromium in a box updated from orknux.ai")

        version = 2
        list().path("marketRecipes[0].version").entity(Int::class.java).isEqualTo(2)
        list().path("marketRecipes[0].installed.marketVersion").entity(Int::class.java).isEqualTo(1)
        val updated = update(id)
        updated.path("updateMarketRecipe.marketVersion").entity(Int::class.java).isEqualTo(2)
        updated.path("updateMarketRecipe.content").entity(String::class.java).isEqualTo(text(2))
        updated.path("updateMarketRecipe.marketEdited").entity(Boolean::class.java).isEqualTo(false)
        assertThat(audit.findAll().map { it.message }).contains("Recipe Chromium in a box updated from orknux.ai")
    }

    @Test
    fun `an installed recipe stays editable, and updating over an edit is refused until overwrite says so`() {
        val id = installedId()
        graphQlTester.document(
            """mutation { updateBoxRecipe(id: $id, input: { name: "Chromium in a box", description: "Headless Chromium with Playwright.",
                 content: "My own way." }) { marketEdited } }""",
        ).execute().path("updateBoxRecipe.marketEdited").entity(Boolean::class.java).isEqualTo(true)

        version = 2
        assertThat(codeOf(update(id))).isEqualTo("MarketRecipeEdited")
        assertThat(recipes.findById(id).get().content).isEqualTo("My own way.")

        update(id, overwrite = true).path("updateMarketRecipe.content").entity(String::class.java).isEqualTo(text(2))
        assertThat(recipes.findById(id).get().marketVersion).isEqualTo(2)
    }

    @Test
    fun `a recipe written here has nothing to update from`() {
        val local = recipes.save(
            BoxRecipe(catalogId = requireNotNull(catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull()?.id), name = "Mine", key = "mine", content = "x", lastModifiedBy = "alice"),
        )
        assertThat(codeOf(update(requireNotNull(local.id)))).isEqualTo("BoxRecipeNotFromMarket")
    }

    @Test
    fun `an orknux_ai that has not heard of the question is refused in words, with a code, and asked again next time`() {
        answer = Answer.UNKNOWN_QUERY
        list().errors().satisfy { errors ->
            assertThat(errors).hasSize(1)
            assertThat(errors.single().message).startsWith("Recipes on orknux.ai can't be reached right now: Validation error")
            assertThat(errors.single().extensions?.get("code")).isEqualTo("RecipeMarketUnavailable")
        }
        assertThat(codeOf(install("chromium-in-a-box"))).isEqualTo("RecipeMarketUnavailable")
        // Each question asked at both rungs, the newest refused and then the first: neither is kept.
        assertThat(asked).hasSize(4)

        answer = Answer.RECIPES
        list().path("marketRecipes[*].slug").entityList(String::class.java).containsExactly("chromium-in-a-box", "docker-in-a-box")
    }

    @Test
    fun `an orknux_ai that cannot be reached is refused, and a failure is not kept`() {
        answer = Answer.DOWN
        assertThat(codeOf(list())).isEqualTo("RecipeMarketUnavailable")
        assertThat(codeOf(list())).isEqualTo("RecipeMarketUnavailable")
        assertThat(asked).hasSize(2)
        answer = Answer.RECIPES
        list().path("marketRecipes").entityList(Any::class.java).hasSize(2)
    }

    @Test
    fun `an update while orknux_ai is down is refused and leaves the recipe as it was`() {
        val id = installedId()
        answer = Answer.DOWN
        assertThat(codeOf(update(id))).isEqualTo("RecipeMarketUnavailable")
        assertThat(recipes.findById(id).get().marketVersion).isEqualTo(1)
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `somebody who is not an administrator can neither list nor install nor update`() {
        list().errors().expect { true }.verify()
        install("chromium-in-a-box").errors().expect { true }.verify()
        update(1).errors().expect { true }.verify()
        assertThat(asked).isEmpty()
        assertThat(recipes.findAll()).isEmpty()
    }

    private fun installedId(): Long =
        install("chromium-in-a-box").path("installMarketRecipe.id").entity(String::class.java).get().toLong()

    private enum class Answer { RECIPES, UNKNOWN_QUERY, DOWN }

    companion object {
        @Volatile private var answer = Answer.RECIPES
        @Volatile private var version = 1

        /** An orknux.ai from before extends and parameters: it refuses a query asking for them. */
        @Volatile private var old = false
        private val asked = CopyOnWriteArrayList<String>()

        private fun text(v: Int) = "# Chromium in a box\n\nVersion $v. Open the session on {{var:image}}.\n"

        private fun chromium() = """
            {"slug":"chromium-in-a-box","title":"Chromium in a box","summary":"Headless Chromium with Playwright.",
             "text":${ObjectMapper().writeValueAsString(text(version))},"version":$version,"updatedAt":"2026-12-05T10:00:00Z",
             "author":"Orknux","tags":["browser","playwright"],
             "requires":[{"kind":"image","value":"orknux/orkbox-playwright:latest","note":null},{"kind":"network","value":"internet","note":null}]}
        """

        private const val REDDIT = """
            {"slug":"open-reddit-com","title":"Open reddit.com","summary":"Log in to reddit.","text":"Log in as {{param:reddit_user}}.",
             "version":1,"updatedAt":"2026-12-05T10:00:00Z","author":"Orknux","tags":["browser"],"requires":[],
             "extends":"chromium-in-a-box",
             "parameters":[{"name":"reddit_user","label":"Reddit user","description":null,"kind":"text","default":null,"required":true},
                           {"name":"reddit_password","label":"Reddit password","description":null,"kind":"secret","default":null,"required":true}]}
        """

        private const val DOCKER = """
            {"slug":"docker-in-a-box","title":"Docker in a box","summary":"Start Docker before Testcontainers.",
             "text":"Run dockerd first.","version":3,"updatedAt":"2026-11-01T10:00:00Z","author":"Someone","tags":["docker"],
             "requires":[{"kind":"tool","value":"docker","note":"Installed on the box."}]}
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
                    val body = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8)
                    asked += body
                    when (answer) {
                        Answer.DOWN -> reply(exchange, 503, "down")
                        Answer.UNKNOWN_QUERY ->
                            reply(exchange, 200, """{"errors":[{"message":"Validation error: Field 'marketRecipes' in type 'Query' is undefined"}]}""")
                        Answer.RECIPES -> {
                            val sent = ObjectMapper().readTree(body)
                            if (old && sent.path("query").asString().contains("extends")) {
                                reply(exchange, 200, """{"errors":[{"message":"Validation error: Field 'extends' in type 'MarketRecipe' is undefined"}]}""")
                            } else if (sent.path("query").asString().contains("marketRecipe(slug")) {
                                val found = when (sent.path("variables").path("s").asString()) {
                                    "chromium-in-a-box" -> chromium()
                                    "docker-in-a-box" -> DOCKER
                                    "open-reddit-com" -> REDDIT
                                    else -> "null"
                                }
                                reply(exchange, 200, """{"data":{"marketRecipe":$found}}""")
                            } else {
                                reply(exchange, 200, """{"data":{"marketRecipes":[${chromium()},$DOCKER]}}""")
                            }
                        }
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
