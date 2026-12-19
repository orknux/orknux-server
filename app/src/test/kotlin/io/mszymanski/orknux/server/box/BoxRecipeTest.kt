package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * Recipes: skills bound to boxes. Written by an administrator in catalogs, granted
 * to a box with a mark per recipe, and met by an agent that may use the box -
 * named in its briefing and handed over on orkbox_open when Always, found with
 * orkbox_recipes when Offer, never when Hide.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxRecipeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val briefing: AgentBriefing,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val catalogs: BoxRecipeCatalogRepository,
    @Autowired val recipes: BoxRecipeRepository,
    @Autowired val grants: BoxRecipeCatalogGrantRepository,
    @Autowired val marks: BoxRecipeMarkRepository,
    @Autowired val service: BoxRecipes,
) {

    @TempDir
    lateinit var root: Path

    private var conversation = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "recipes")).id)
        conversation = recorder.open(workspaceId, "chat", "build")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Builder", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        marks.deleteAll()
        grants.deleteAll()
        recipes.deleteAll()
        catalogs.deleteAll(catalogs.findAll().filterNot { it.isDefault })
        sessions.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(agent, ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun catalog(name: String): Long = graphQlTester.document(
        """mutation { createBoxRecipeCatalog(name: "$name") { id } }""",
    ).execute().path("createBoxRecipeCatalog.id").entity(Long::class.java).get()

    private fun recipe(catalogId: Long, name: String, content: String, description: String? = null): Long = graphQlTester.document(
        """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id key } }""",
    ).variable("input", mapOf("catalogId" to catalogId, "name" to name, "content" to content, "description" to description))
        .execute().path("createBoxRecipe.id").entity(Long::class.java).get()

    private fun grant(catalogIds: List<Long>, always: List<Long> = emptyList(), hidden: List<Long> = emptyList()) {
        graphQlTester.document(
            """mutation(${'$'}c: [ID!]!, ${'$'}a: [ID!]!, ${'$'}h: [ID!]!) {
                 setBoxRecipeGrants(boxId: "local", catalogIds: ${'$'}c, always: ${'$'}a, hidden: ${'$'}h) { boxId }
               }""",
        ).variable("c", catalogIds).variable("a", always).variable("h", hidden).execute()
    }

    @Test
    fun `a recipe is written in a catalog, given an id from its name, and every change is audited`() {
        val docker = catalog("Docker")
        val id = recipe(docker, "Testcontainers here", "Run wait-for-docker first.")
        val made = recipes.findById(id).get()
        assertThat(made.key).isEqualTo("testcontainers-here")

        // A second recipe of the same name gets an id of its own; a second catalog of the same name is refused.
        val again = recipe(docker, "Testcontainers here", "Other.")
        assertThat(recipes.findById(again).get().key).isNotEqualTo(made.key)
        graphQlTester.document("""mutation { createBoxRecipeCatalog(name: "docker") { id } }""").execute()
            .errors().expect { it.message?.contains("already exists") == true }

        graphQlTester.document("""query { boxRecipeCatalogs { name recipeCount } }""").execute()
            .path("boxRecipeCatalogs[0].recipeCount").entity(Int::class.java).isEqualTo(2)

        assertThat(audit.findAll().map { it.message }).contains("Recipe catalog Docker added", "Recipe Testcontainers here added")
    }

    @Test
    fun `a box shows the recipes of the catalogs it grants, each Always, Offer or Hide`() {
        val docker = catalog("Docker")
        val always = recipe(docker, "Start Docker", "dockerd is started by the image.")
        val offered = recipe(docker, "Registry mirror", "Pull through the mirror at 10.0.0.5.")
        val hidden = recipe(docker, "Old notes", "Nothing useful.")
        catalog("Unused").also { recipe(it, "Elsewhere", "Not granted.") }
        grant(listOf(docker), always = listOf(always), hidden = listOf(hidden))

        val shown = graphQlTester.document(
            """query { boxRecipeGrants(boxId: "local") { catalogIds recipes { recipe { name } visibility } } }""",
        ).execute().path("boxRecipeGrants.recipes[*].visibility").entityList(String::class.java).get()
        assertThat(shown).containsExactlyInAnyOrder("ALWAYS", "OFFER", "HIDE")

        val listed = call("orkbox_recipes").path("boxes")[0].path("recipes")
        val names = (0 until listed.size()).map { listed[it].path("name").stringValue() }
        assertThat(names).describedAs(listed.toString()).containsExactlyInAnyOrder("Start Docker", "Registry mirror")
        assertThat(names).doesNotContain("Old notes", "Elsewhere")
        assertThat(recipes.findById(offered).isPresent).isTrue()
    }

    @Test
    fun `a search finds recipes by title and by what they say, with the lines that say it`() {
        val docker = catalog("Docker")
        recipe(docker, "Testcontainers", "Before a Maven build:\nrun wait-for-docker\nthen mvn verify")
        recipe(docker, "Proxy", "Maven goes through the proxy at proxy:3128.\nnpm does too.")
        grant(listOf(docker))

        val byText = call("orkbox_recipes", mapOf("query" to "maven proxy")).path("boxes")[0].path("recipes")
        assertThat(byText.size()).describedAs(byText.toString()).isEqualTo(1)
        assertThat(byText[0].path("name").stringValue()).isEqualTo("Proxy")
        assertThat(byText[0].path("lines")[0].stringValue()).contains("proxy:3128")

        val byTitle = call("orkbox_recipes", mapOf("query" to "testcontainers")).path("boxes")[0].path("recipes")
        assertThat(byTitle[0].path("name").stringValue()).isEqualTo("Testcontainers")

        val none = call("orkbox_recipes", mapOf("query" to "kubernetes"))
        assertThat(none.path("note").stringValue()).contains("kubernetes")

        val read = call("orkbox_recipe", mapOf("name" to "testcontainers"))
        assertThat(read.path("content").stringValue()).contains("wait-for-docker")
        assertThat(call("orkbox_recipe", mapOf("name" to "nothing")).path("error").stringValue()).contains("orkbox_recipes")
    }

    @Test
    fun `a long recipe is read in parts by its lines, and says how many it has`() {
        val docker = catalog("Docker")
        recipe(docker, "Build", (1..40).joinToString("\n") { "step $it" })
        grant(listOf(docker))

        val whole = call("orkbox_recipe", mapOf("name" to "build"))
        assertThat(whole.path("lineCount").asInt()).isEqualTo(40)
        assertThat(whole.path("content").stringValue()).contains("step 1\n", "step 40")

        val part = call("orkbox_recipe", mapOf("name" to "build", "start_line" to 21, "end_line" to 23))
        assertThat(part.path("content").stringValue()).isEqualTo("step 21\nstep 22\nstep 23")
        assertThat(part.path("lines").stringValue()).isEqualTo("21-23 of 40")
        assertThat(call("orkbox_recipe", mapOf("name" to "build", "start_line" to 39)).path("content").stringValue()).isEqualTo("step 39\nstep 40")

        // What a cut answer tells the model to read the rest by: this tool's own lines, not a repeat of the same call.
        val spec = BoxTools.SPECS.first { it.name == "orkbox_recipe" }
        assertThat(io.mszymanski.orknux.server.chat.TurnWindow.paging(spec)).isEqualTo("start_line")
    }

    @Test
    fun `an Always recipe is named before the box is opened and handed over when it is`() {
        val docker = catalog("Docker")
        val always = recipe(docker, "Start Docker", "Run wait-for-docker before any test.", "How Docker starts here")
        recipe(docker, "Registry mirror", "Use the mirror.")
        grant(listOf(docker), always = listOf(always))

        val told = briefing.grants(agent).orEmpty()
        assertThat(told).contains("Before you open a session on local", "Start Docker", "orkbox_recipe", "How Docker starts here")
        assertThat(told).describedAs("named, not inlined").doesNotContain("Run wait-for-docker before any test.")
        assertThat(told).contains("1 recipe more", "orkbox_recipes")

        val opened = call("orkbox_open")
        assertThat(opened.path("error").isMissingNode).describedAs(opened.toString()).isTrue()
        assertThat(opened.path("recipes")[0].path("content").stringValue()).isEqualTo("Run wait-for-docker before any test.")
        assertThat(opened.path("recipes").size()).describedAs("only the Always ones").isEqualTo(1)
    }

    @Test
    fun `an agent with no recipe on its boxes is told nothing about recipes`() {
        assertThat(briefing.grants(agent).orEmpty()).doesNotContain("Your boxes have recipes", "Before you open a session on")
        assertThat(call("orkbox_open").path("recipes").isMissingNode).isTrue()
    }

    @Test
    fun `deleting a catalog takes its recipes and what boxes granted of it`() {
        val docker = catalog("Docker")
        val always = recipe(docker, "Start Docker", "x")
        grant(listOf(docker), always = listOf(always))
        graphQlTester.document("""mutation { deleteBoxRecipeCatalog(id: $docker) }""").execute()
        assertThat(recipes.findAll()).isEmpty()
        assertThat(grants.findAll()).isEmpty()
        assertThat(marks.findAll()).isEmpty()
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `only an administrator reads or writes recipes`() {
        graphQlTester.document("""query { boxRecipeCatalogs { id } }""").execute().errors().expect { true }
        graphQlTester.document("""mutation { createBoxRecipeCatalog(name: "Mine") { id } }""").execute().errors().expect { true }
        assertThat(catalogs.findAll().filterNot { it.isDefault }).isEmpty()
    }

    @Test
    fun `there is one default catalog, which can be renamed but not deleted, and a new box is given it`() {
        val default = requireNotNull(catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull())
        assertThat(default.name).isEqualTo("General")
        graphQlTester.document("""query { boxRecipeCatalogs { name isDefault } }""").execute()
            .path("boxRecipeCatalogs[?(@.isDefault == true)].name").entityList(String::class.java).containsExactly("General")

        graphQlTester.document("""mutation { deleteBoxRecipeCatalog(id: ${default.id}) }""").execute()
            .errors().expect { it.message?.contains("can be renamed but not deleted") == true }
        assertThat(catalogs.findById(requireNotNull(default.id))).isPresent

        graphQlTester.document("""mutation { renameBoxRecipeCatalog(id: ${default.id}, name: "Everywhere") { name isDefault } }""").execute()
            .path("renameBoxRecipeCatalog.isDefault").entity(Boolean::class.java).isEqualTo(true)

        service.welcomeBox("42")
        assertThat(grants.findByBoxRef("42").map { it.catalogId }).containsExactly(default.id)
        graphQlTester.document("""mutation { renameBoxRecipeCatalog(id: ${default.id}, name: "General") { name } }""").execute()
    }
}
