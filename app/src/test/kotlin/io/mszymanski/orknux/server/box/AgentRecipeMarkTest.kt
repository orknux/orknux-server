package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRecipeMark
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionFrame
import io.mszymanski.orknux.server.llm.LlmSessionFrameRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionFrames
import io.mszymanski.orknux.server.revision.ComponentRevisionKind
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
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
 * An agent's own mark on a box's recipe, over the box's: Inherit by default,
 * or Offer, Always or Hide for that agent alone. Pinned: the effective mark is
 * what all four doors use - the briefing's Always names, orkbox_open's text,
 * orkbox_recipes and orkbox_recipe, which refuses a hidden one in words; a
 * running conversation's frame is kept, not made again; the mark is audited
 * and versioned, cleaned up with its recipe or box, and carried by an export.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class AgentRecipeMarkTest(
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
    @Autowired val frames: LlmSessionFrameRepository,
    @Autowired val revisions: ComponentRevisionRecorder,
) {

    @TempDir
    lateinit var root: Path

    private var conversation = 0L
    private var workspaceId = 0L
    private var agentId = 0L
    private var docker = 0L
    private var start = 0L
    private var mirror = 0L
    private var notes = 0L

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "recipe-marks")).id)
        conversation = recorder.open(workspaceId, "chat", "build")
        agentId = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Builder", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) }).id,
        )
        docker = catalog("Docker")
        start = recipe(docker, "Start Docker", "Run wait-for-docker before any test.", "How Docker starts here")
        mirror = recipe(docker, "Registry mirror", "Pull through the mirror at 10.0.0.5.", "Where images come from")
        notes = recipe(docker, "Old notes", "Nothing useful.", "Kept for history")
        // The box: Start Docker Always, Registry mirror Offer, Old notes Hide.
        grant(listOf(docker), always = listOf(start), hidden = listOf(notes))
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
        frames.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun agent(): Agent = agents.findById(agentId).get()

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(agent(), ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun catalog(name: String): Long = graphQlTester.document(
        """mutation { createBoxRecipeCatalog(name: "$name") { id } }""",
    ).execute().path("createBoxRecipeCatalog.id").entity(Long::class.java).get()

    private fun recipe(catalogId: Long, name: String, content: String, description: String): Long = graphQlTester.document(
        """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id } }""",
    ).variable("input", mapOf("catalogId" to catalogId, "name" to name, "content" to content, "description" to description))
        .execute().path("createBoxRecipe.id").entity(Long::class.java).get()

    private fun grant(catalogIds: List<Long>, always: List<Long> = emptyList(), hidden: List<Long> = emptyList()) {
        graphQlTester.document(
            """mutation(${'$'}c: [ID!]!, ${'$'}a: [ID!]!, ${'$'}h: [ID!]!) {
                 setBoxRecipeGrants(boxId: "local", catalogIds: ${'$'}c, always: ${'$'}a, hidden: ${'$'}h) { boxId }
               }""",
        ).variable("c", catalogIds).variable("a", always).variable("h", hidden).execute()
    }

    private fun mark(recipeId: Long, mark: String?) = graphQlTester.document(
        """mutation(${'$'}m: RecipeVisibility) { setAgentRecipeMark(agentId: $agentId, boxId: "local", recipeId: $recipeId, mark: ${'$'}m) {
             name boxVisibility override visibility } }""",
    ).variable("m", mark).execute()

    /** name -> [box's, agent's, effective], as the settings draw them. */
    private fun listed(): Map<String, List<String?>> {
        val rows = graphQlTester.document(
            """query { agentBoxRecipes(agentId: $agentId) { boxId boxName recipes { name boxVisibility override visibility } } }""",
        ).execute().path("agentBoxRecipes[0].recipes").entity(List::class.java).get()
        return rows.associate { row ->
            row as Map<*, *>
            row["name"] as String to listOf(row["boxVisibility"] as String?, row["override"] as String?, row["visibility"] as String?)
        }
    }

    private fun found(query: String? = null): List<String> {
        val answer = call("orkbox_recipes", if (query == null) emptyMap() else mapOf("query" to query))
        val boxes = answer.path("boxes")
        if (boxes.isEmpty) return emptyList()
        val listedRecipes = boxes[0].path("recipes")
        return (0 until listedRecipes.size()).map { listedRecipes[it].path("name").stringValue() }
    }

    @Test
    fun `with no mark of its own an agent inherits every box mark`() {
        assertThat(listed()).containsExactlyInAnyOrderEntriesOf(
            mapOf(
                "Start Docker" to listOf("ALWAYS", null, "ALWAYS"),
                "Registry mirror" to listOf("OFFER", null, "OFFER"),
                "Old notes" to listOf("HIDE", null, "HIDE"),
            ),
        )
        assertThat(found()).containsExactlyInAnyOrder("Start Docker", "Registry mirror")
        assertThat(briefing.grants(agent()).orEmpty()).contains("Start Docker").doesNotContain("Registry mirror (")
    }

    @Test
    fun `Always over the box's Offer is named in the briefing and handed over by orkbox_open`() {
        mark(mirror, "ALWAYS").path("setAgentRecipeMark.visibility").entity(String::class.java).isEqualTo("ALWAYS")
        assertThat(listed()["Registry mirror"]).containsExactly("OFFER", "ALWAYS", "ALWAYS")

        val told = briefing.grants(agent()).orEmpty()
        assertThat(told).contains("Registry mirror (registry-mirror)", "Where images come from", "Start Docker")

        val opened = call("orkbox_open")
        assertThat(opened.path("error").isMissingNode).describedAs(opened.toString()).isTrue()
        val handed = opened.path("recipes").values().map { it.path("name").stringValue() }
        assertThat(handed).containsExactlyInAnyOrder("Start Docker", "Registry mirror")

        assertThat(audit.findAll().map { it.message })
            .contains("Agent Builder: recipe Registry mirror shown Always on box ${LOCAL_BOX_NAME}")
    }

    @Test
    fun `Hide over the box's Always is never found, never handed over, and refused in words`() {
        mark(start, "HIDE")
        assertThat(listed()["Start Docker"]).containsExactly("ALWAYS", "HIDE", "HIDE")

        assertThat(briefing.grants(agent()).orEmpty()).doesNotContain("Start Docker")
        assertThat(found()).containsExactly("Registry mirror")
        assertThat(found("docker")).isEmpty()
        val read = call("orkbox_recipe", mapOf("name" to "Start Docker"))
        assertThat(read.path("error").stringValue()).contains("hidden from you on $LOCAL_BOX_NAME")
        val opened = call("orkbox_open")
        assertThat(opened.path("recipes").isMissingNode).describedAs(opened.toString()).isTrue()
    }

    @Test
    fun `Offer over the box's Hide is found and read, but not handed over before`() {
        mark(notes, "OFFER")
        assertThat(found()).contains("Old notes")
        assertThat(call("orkbox_recipe", mapOf("name" to "old-notes")).path("content").stringValue()).isEqualTo("Nothing useful.")
        mark(start, "OFFER")
        assertThat(briefing.grants(agent()).orEmpty()).doesNotContain("Before you open a session on")
    }

    @Test
    fun `Inherit takes the mark away, and the box's holds again`() {
        mark(start, "HIDE")
        mark(start, null).path("setAgentRecipeMark.override").valueIsNull()
        assertThat(agent().recipeMarks).isEmpty()
        assertThat(listed()["Start Docker"]).containsExactly("ALWAYS", null, "ALWAYS")
        assertThat(audit.findAll().map { it.message })
            .contains("Agent Builder: recipe Start Docker on box $LOCAL_BOX_NAME follows the box again (Always)")
    }

    @Test
    fun `another agent on the same box is not touched`() {
        val other = agents.save(Agent(workspaceId = workspaceId, name = "Other", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })
        mark(start, "HIDE")
        assertThat(service.alwaysOn("local", other).map { it.recipe.name }).containsExactly("Start Docker")
        assertThat(service.alwaysOn("local", agent())).isEmpty()
    }

    @Test
    fun `a mark is versioned, and a running conversation's frame is kept rather than made again`() {
        val before = agent()
        frames.save(
            LlmSessionFrame(
                sessionId = conversation,
                agentId = agentId,
                modelId = 1,
                agentStamp = SessionFrames.stampOf(before.lastModifiedAt),
                agentRevisionId = 0L,
                tools = "[]",
            ),
        )
        Thread.sleep(1100)
        mark(mirror, "ALWAYS")
        val after = agent()
        assertThat(frames.findById(conversation).get().agentStamp)
            .describedAs("taken in, so the next turn says the change instead of framing again")
            .isEqualTo(SessionFrames.stampOf(after.lastModifiedAt))
        assertThat(revisions.history(ComponentRevisionKind.AGENT, agentId, 10)).isNotEmpty()
    }

    @Test
    fun `a recipe the box does not show cannot be marked`() {
        val elsewhere = recipe(catalog("Elsewhere"), "Not granted", "x", "y")
        mark(elsewhere, "ALWAYS").errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("AgentRecipeNotOnBox")
        }
    }

    @Test
    fun `somebody who cannot see the agent's workspace can neither read nor set its marks`() {
        // After the seed, which an administrator wrote: mallory sees no workspace of this one.
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication =
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "mallory", "n/a", listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USERS")),
            )
        graphQlTester.document("""query { agentBoxRecipes(agentId: $agentId) { boxId } }""").execute().errors()
            .satisfy { assertThat(it.single().extensions?.get("code")).isEqualTo("AgentNotFound") }
        mark(start, "HIDE").errors().satisfy { assertThat(it.single().extensions?.get("code")).isEqualTo("AgentNotFound") }
        assertThat(agent().recipeMarks).isEmpty()
    }

    @Test
    fun `deleting a recipe or a box takes the agents' marks on it along`() {
        mark(mirror, "ALWAYS")
        mark(start, "HIDE")
        graphQlTester.document("""mutation { deleteBoxRecipe(id: $mirror) }""").execute()
        assertThat(agent().recipeMarks.map { it.recipeId }).containsExactly(start)

        graphQlTester.document("""mutation { deleteBoxRecipeCatalog(id: $docker) }""").execute()
        assertThat(agent().recipeMarks).isEmpty()

        agents.save(agent().apply { recipeMarks.add(AgentRecipeMark("777", 1, RecipeVisibility.HIDE)) })
        service.forgetBox("777")
        assertThat(agent().recipeMarks).isEmpty()
    }

    @Test
    fun `an export carries the marks by box name and recipe id, and an import puts them back`() {
        mark(mirror, "ALWAYS")
        mark(start, "HIDE")
        val json = graphQlTester.document(
            """query { exportComponent(workspaceId: $workspaceId, kind: AGENT, id: $agentId, depth: SHALLOW) { json } }""",
        ).execute().path("exportComponent.json").entity(String::class.java).get()
        assertThat(json).contains("registry-mirror", "recipeMarks")

        val into = requireNotNull(workspaces.save(Workspace(name = "recipe-marks-into")).id)
        graphQlTester.document(
            """mutation { importComponents(workspaceId: $into, envelope: ${mapper.writeValueAsString(json)}) { importable } }""",
        ).execute().path("importComponents.importable").entity(Boolean::class.java).isEqualTo(true)
        val imported = agents.findAll().single { it.workspaceId == into }
        assertThat(imported.recipeMarks.map { Triple(it.boxRef, it.recipeId, it.mark) }).containsExactlyInAnyOrder(
            Triple("local", mirror, RecipeVisibility.ALWAYS),
            Triple("local", start, RecipeVisibility.HIDE),
        )
    }

    /** A recipe's Used by: rows as kind, name, visibility. */
    private fun usedBy(recipeId: Long): List<List<String?>> {
        val rows = graphQlTester.document("""query { boxRecipe(id: $recipeId) { usedBy { kind name workspaceName visibility } } }""")
            .execute().path("boxRecipe.usedBy").entity(List::class.java).get()
        return rows.map { row ->
            row as Map<*, *>
            listOf(row["kind"] as String?, row["name"] as String?, row["workspaceName"] as String?, row["visibility"] as String?)
        }
    }

    @Test
    fun `a recipe's page says what uses it - the recipes extending it, the boxes offering it and the agents meeting it`() {
        val key = graphQlTester.document("""query { boxRecipe(id: $start) { key } }""").execute().path("boxRecipe.key").entity(String::class.java).get()
        graphQlTester.document(
            """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id } }""",
        ).variable("input", mapOf("catalogId" to docker, "name" to "Start Docker on ARM", "content" to "Then set the platform.", "extendsKey" to key))
            .execute().path("createBoxRecipe.id").entity(Long::class.java).get()
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-desk")).id)
        agents.save(Agent(workspaceId = elsewhere, name = "No boxes", type = AgentType.LLM))

        assertThat(usedBy(start)).containsExactly(
            listOf("RECIPE", "Start Docker on ARM", null, null),
            listOf("BOX", LOCAL_BOX_NAME, null, "ALWAYS"),
            listOf("AGENT", "Builder", "recipe-marks", "ALWAYS"),
        )
        assertThat(usedBy(mirror)).containsExactly(
            listOf("BOX", LOCAL_BOX_NAME, null, "OFFER"),
            listOf("AGENT", "Builder", "recipe-marks", "OFFER"),
        )
        // Hidden by the box: the box still holds it, and no agent meets it.
        assertThat(usedBy(notes)).containsExactly(listOf("BOX", LOCAL_BOX_NAME, null, "HIDE"))
        // The agent's own mark wins over the box's, either way.
        mark(notes, "OFFER")
        assertThat(usedBy(notes)).contains(listOf("AGENT", "Builder", "recipe-marks", "OFFER"))
        mark(mirror, "HIDE")
        assertThat(usedBy(mirror)).containsExactly(listOf("BOX", LOCAL_BOX_NAME, null, "OFFER"))
        // Switched off, it reaches nobody.
        val off = recipes.findById(start).get().apply { enabled = false }
        recipes.save(off)
        assertThat(usedBy(start).map { it[0] }).doesNotContain("AGENT")
    }
}

