package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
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

/**
 * Recipes a workspace writes for itself, and what each box shows a workspace's
 * agents: its own catalogs wherever it gives them, and the installation's as
 * the administrator assigned them - or as the workspace chose, where it
 * overrides a box and Admin Settings let it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceBoxRecipeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val catalogs: BoxRecipeCatalogRepository,
    @Autowired val recipes: BoxRecipeRepository,
    @Autowired val grants: BoxRecipeCatalogGrantRepository,
    @Autowired val marks: BoxRecipeMarkRepository,
    @Autowired val workspaceGrants: WorkspaceBoxRecipeGrantRepository,
    @Autowired val workspaceMarks: WorkspaceBoxRecipeMarkRepository,
    @Autowired val overrides: WorkspaceBoxRecipeOverrideRepository,
    @Autowired val shown: BoxRecipes,
) {

    private var ours = 0L
    private var theirs = 0L
    private lateinit var ourAgent: Agent
    private lateinit var theirAgent: Agent

    @BeforeEach
    fun seed() {
        clean()
        ours = requireNotNull(workspaces.save(Workspace(name = "ours")).id)
        theirs = requireNotNull(workspaces.save(Workspace(name = "theirs")).id)
        ourAgent = agents.save(Agent(workspaceId = ours, name = "Ours", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })
        theirAgent = agents.save(Agent(workspaceId = theirs, name = "Theirs", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        workspaceMarks.deleteAll()
        workspaceGrants.deleteAll()
        overrides.deleteAll()
        marks.deleteAll()
        grants.deleteAll(grants.findAll().filter { grant -> catalogs.findById(grant.catalogId).map { !it.isDefault }.orElse(true) })
        recipes.deleteAll()
        // The installation's default stays; a workspace's goes with its workspace.
        catalogs.deleteAll(catalogs.findAll().filter { !it.isDefault || it.workspaceId != null })
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun catalog(name: String, workspaceId: Long? = null): Long = graphQlTester.document(
        """mutation(${'$'}w: ID) { createBoxRecipeCatalog(name: "$name", workspaceId: ${'$'}w) { id } }""",
    ).variable("w", workspaceId).execute().path("createBoxRecipeCatalog.id").entity(Long::class.java).get()

    private fun recipe(catalogId: Long, name: String, key: String? = null, extendsKey: String? = null): Long = graphQlTester.document(
        """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id } }""",
    ).variable("input", mapOf("catalogId" to catalogId, "name" to name, "key" to key, "content" to "How $name goes.", "extendsKey" to extendsKey))
        .execute().path("createBoxRecipe.id").entity(Long::class.java).get()

    private fun adminGrant(catalogIds: List<Long>, always: List<Long> = emptyList()) {
        graphQlTester.document(
            """mutation(${'$'}c: [ID!]!, ${'$'}a: [ID!]!) { setBoxRecipeGrants(boxId: "local", catalogIds: ${'$'}c, always: ${'$'}a, hidden: []) { boxId } }""",
        ).variable("c", catalogIds).variable("a", always).execute()
    }

    private fun workspaceGrant(override: Boolean, catalogIds: List<Long>, always: List<Long> = emptyList(), hidden: List<Long> = emptyList()) =
        graphQlTester.document(
            """mutation(${'$'}w: ID!, ${'$'}o: Boolean!, ${'$'}c: [ID!]!, ${'$'}a: [ID!]!, ${'$'}h: [ID!]!) {
                 setWorkspaceBoxRecipeGrants(workspaceId: ${'$'}w, boxId: "local", override: ${'$'}o, catalogIds: ${'$'}c, always: ${'$'}a, hidden: ${'$'}h) {
                   overridden catalogIds
                 }
               }""",
        ).variable("w", ours).variable("o", override).variable("c", catalogIds).variable("a", always).variable("h", hidden).execute()

    private fun seen(agent: Agent): Map<String, RecipeVisibility> =
        shown.ofBox(LOCAL_BOX_LABEL, agents.findById(requireNotNull(agent.id)).get()).associate { it.recipe.name to it.visibility }

    @Test
    fun `a workspace's catalog is its own - listed there, given to every box at once, and met only by its agents`() {
        val own = catalog("Ours", ours)
        recipe(own, "Our build")

        graphQlTester.document("""query(${'$'}w: ID) { boxRecipeCatalogs(workspaceId: ${'$'}w) { name workspaceId } }""").variable("w", ours).execute()
            .path("boxRecipeCatalogs[*].name").entityList(String::class.java).containsExactly("General", "Ours")
        graphQlTester.document("""query { boxRecipeCatalogs { name } }""").execute()
            .path("boxRecipeCatalogs[*].name").entityList(String::class.java).doesNotContain("Ours")
        graphQlTester.document("""query(${'$'}w: ID) { boxRecipes(workspaceId: ${'$'}w, withInstallation: true) { name workspaceId } }""").variable("w", ours).execute()
            .path("boxRecipes[*].name").entityList(String::class.java).contains("Our build")

        assertThat(seen(ourAgent)).containsEntry("Our build", RecipeVisibility.OFFER)
        assertThat(seen(theirAgent)).doesNotContainKey("Our build")
        assertThat(audit.findAll().filter { it.workspaceId == ours }.map { it.message }).contains("Recipe catalog Ours added", "Recipe Our build added")
    }

    @Test
    fun `a workspace starts with one catalog of its own, given to every box, which can be renamed and not deleted`() {
        val listed = { graphQlTester.document("""query(${'$'}w: ID) { boxRecipeCatalogs(workspaceId: ${'$'}w) { id name } }""").variable("w", ours).execute() }
        listed().path("boxRecipeCatalogs[*].name").entityList(String::class.java).containsExactly("General")
        // Looked at again, still the one: it is made once.
        listed().path("boxRecipeCatalogs[*].name").entityList(String::class.java).containsExactly("General")
        val general = requireNotNull(catalogs.findFirstByWorkspaceIdAndIsDefaultTrue(ours)?.id)
        assertThat(catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull()?.workspaceId).isNull()

        // A recipe written there reaches the workspace's agents with nothing else done.
        recipe(general, "Our habits")
        assertThat(seen(ourAgent)).containsEntry("Our habits", RecipeVisibility.OFFER)
        assertThat(seen(theirAgent)).doesNotContainKey("Our habits")

        graphQlTester.document("""mutation { deleteBoxRecipeCatalog(id: $general) }""").execute()
            .errors().expect { it.message.orEmpty().contains("General") }.verify()
        graphQlTester.document("""mutation { renameBoxRecipeCatalog(id: $general, name: "Ours") { name } }""").execute()
            .path("renameBoxRecipeCatalog.name").entity(String::class.java).isEqualTo("Ours")
    }

    @Test
    fun `a key is unique in its scope, and never one the installation and a workspace could both answer`() {
        val installation = catalog("Shared")
        recipe(installation, "Gradle", key = "gradle")
        val own = catalog("Ours", ours)
        val other = catalog("Theirs", theirs)

        // Two workspaces may each have "deploy"; neither may have the installation's "gradle".
        recipe(own, "Deploy", key = "deploy")
        recipe(other, "Deploy", key = "deploy")
        graphQlTester.document("""mutation(${'$'}c: ID!) { createBoxRecipe(input: { catalogId: ${'$'}c, name: "G", key: "gradle", content: "" }) { id } }""")
            .variable("c", own).execute().errors().expect { it.message?.contains("already has the id") == true }
        // Nor may the installation take a key a workspace uses.
        graphQlTester.document("""mutation(${'$'}c: ID!) { createBoxRecipe(input: { catalogId: ${'$'}c, name: "D", key: "deploy", content: "" }) { id } }""")
            .variable("c", installation).execute().errors().expect { it.message?.contains("already has the id") == true }
        // A derived key steps round the installation's.
        val derived = recipe(own, "Gradle")
        assertThat(recipes.findById(derived).get().key).isNotEqualTo("gradle")
    }

    @Test
    fun `a workspace's recipe may extend the installation's, and the installation's may not extend a workspace's`() {
        val installation = catalog("Shared")
        recipe(installation, "JDK", key = "jdk")
        val own = catalog("Ours", ours)
        val child = recipe(own, "Our JDK", extendsKey = "jdk")
        assertThat(recipes.findById(child).get().extendsId).isNotNull()

        recipe(own, "Ours only", key = "ours-only")
        graphQlTester.document("""mutation(${'$'}c: ID!) { createBoxRecipe(input: { catalogId: ${'$'}c, name: "X", content: "", extendsKey: "ours-only" }) { id } }""")
            .variable("c", installation).execute().errors().expect { it.message != null }
    }

    @Test
    fun `overriding a box lets the workspace choose the installation's recipes there, until Admin Settings say no`() {
        val installation = catalog("Shared")
        val gradle = recipe(installation, "Gradle")
        adminGrant(listOf(installation), always = listOf(gradle))
        val own = catalog("Ours", ours)
        val mine = recipe(own, "Mine")

        assertThat(seen(ourAgent)).containsEntry("Gradle", RecipeVisibility.ALWAYS).containsEntry("Mine", RecipeVisibility.OFFER)

        // Not overriding, the installation's catalogs sent along are not this workspace's to give.
        workspaceGrant(false, listOf(installation, own), always = listOf(mine), hidden = listOf(gradle))
            .path("setWorkspaceBoxRecipeGrants.overridden").entity(Boolean::class.java).isEqualTo(false)
        assertThat(seen(ourAgent)).containsEntry("Gradle", RecipeVisibility.ALWAYS).containsEntry("Mine", RecipeVisibility.ALWAYS)

        // Overriding, it hides the administrator's Always here - for its own agents and nobody else's.
        workspaceGrant(true, listOf(installation, own), always = listOf(mine), hidden = listOf(gradle))
            .path("setWorkspaceBoxRecipeGrants.overridden").entity(Boolean::class.java).isEqualTo(true)
        assertThat(seen(ourAgent)).containsEntry("Gradle", RecipeVisibility.HIDE)
        assertThat(seen(theirAgent)).containsEntry("Gradle", RecipeVisibility.ALWAYS).doesNotContainKey("Mine")

        graphQlTester.document("""query(${'$'}w: ID!) { workspaceBoxes(workspaceId: ${'$'}w) { id recipesOverridden shownRecipes ownRecipes agents } }""")
            .variable("w", ours).execute()
            .path("workspaceBoxes[0].recipesOverridden").entity(Boolean::class.java).isEqualTo(true)
            .path("workspaceBoxes[0].ownRecipes").entity(Int::class.java).isEqualTo(1)
            .path("workspaceBoxes[0].agents").entity(Int::class.java).isEqualTo(1)

        // Switched off: the administrator's choice holds again, what the workspace chose is kept, and choosing again is refused.
        graphQlTester.document("""mutation { setBoxRecipeWorkspaceOverride(allowed: false) { boxRecipeWorkspaceOverride } }""").execute()
            .path("setBoxRecipeWorkspaceOverride.boxRecipeWorkspaceOverride").entity(Boolean::class.java).isEqualTo(false)
        assertThat(seen(ourAgent)).containsEntry("Gradle", RecipeVisibility.ALWAYS).containsEntry("Mine", RecipeVisibility.ALWAYS)
        assertThat(overrides.existsByWorkspaceIdAndBoxRef(ours, LOCAL_BOX_LABEL)).isTrue()
        workspaceGrant(true, listOf(installation, own)).errors().expect { it.message?.contains("switched off in Admin Settings") == true }

        graphQlTester.document("""mutation { setBoxRecipeWorkspaceOverride(allowed: true) { boxRecipeWorkspaceOverride } }""").execute()
        assertThat(seen(ourAgent)).containsEntry("Gradle", RecipeVisibility.HIDE)
        assertThat(audit.findAll().filter { it.workspaceId == ours }.map { it.message }).contains("Box local: this workspace chooses its recipes")
    }

    @Test
    fun `another workspace's catalog is not this one's to give`() {
        val other = catalog("Theirs", theirs)
        workspaceGrant(false, listOf(other)).errors().expect { it.message?.contains("no recipe catalog") == true }
    }
}
