package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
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
import org.springframework.graphql.test.tester.GraphQlTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * Recipes extending recipes, and parameters filled per agent.
 *
 * Pinned: a child reads its parent's whole text, as it is now, then its own
 * under its name, down a chain of several; a loop and a parent that is not
 * there are refused, and so is deleting a parent with children, naming them.
 * A parameter is filled by the agent's settings first, then by the nearest
 * recipe binding it, then by its default; a secret is never written into the
 * text - the agent reads $NAME, set on its commands - and a typed value is
 * refused for one. `{{var:name}}`, the older spelling, still reads as before.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RecipeInheritanceTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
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
    @Autowired val recipeCatalogs: BoxRecipeCatalogRepository,
    @Autowired val recipes: BoxRecipeRepository,
    @Autowired val grants: BoxRecipeCatalogGrantRepository,
    @Autowired val marks: BoxRecipeMarkRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val filler: RecipeVariables,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var agentId = 0L
    private var catalog = 0L

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "recipe-chain")).id)
        conversation = recorder.open(workspaceId, "chat", "browse")
        val vault = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Vault")).id)
        val config = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Config")).id)
        variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = vault, name = "REDDIT_PW", kind = VariableKind.SECRET, value = SECRET))
        variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = config, name = "REDDIT_USER", kind = VariableKind.VALUE, value = "orknux_bot"))
        variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = config, name = "TEAM_USER", kind = VariableKind.VALUE, value = "team_bot"))
        agentId = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Browser", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) }).id,
        )
        catalog = graphQlTester.document("""mutation { createBoxRecipeCatalog(name: "Browsing") { id } }""")
            .execute().path("createBoxRecipeCatalog.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { setBoxRecipeGrants(boxId: "local", catalogIds: [$catalog], always: [], hidden: []) { boxId } }""").execute()
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        marks.deleteAll()
        grants.deleteAll()
        recipes.deleteAll()
        recipeCatalogs.deleteAll(recipeCatalogs.findAll().filterNot { it.isDefault })
        sessions.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        variables.deleteAll()
        catalogs.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll(workspaces.findAll().filter { it.name.startsWith("recipe-chain") })
    }

    private fun agent() = agents.findById(agentId).get()

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(agent(), ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun create(input: Map<String, Any?>): GraphQlTester.Response = graphQlTester.document(
        """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id key } }""",
    ).variable("input", mapOf("catalogId" to catalog) + input).execute()

    private fun recipe(name: String, content: String, extends: String? = null, parameters: List<Map<String, Any?>>? = null, bindings: List<Map<String, Any?>>? = null): Long =
        create(
            buildMap {
                put("name", name)
                put("content", content)
                extends?.let { put("extendsKey", it) }
                parameters?.let { put("parameters", it) }
                bindings?.let { put("bindings", it) }
            },
        ).path("createBoxRecipe.id").entity(Long::class.java).get()

    private fun update(id: Long, name: String, input: Map<String, Any?>) = graphQlTester.document(
        """mutation(${'$'}input: BoxRecipeInput!) { updateBoxRecipe(id: $id, input: ${'$'}input) { id } }""",
    ).variable("input", mapOf("name" to name) + input).execute()

    private fun codeOf(response: GraphQlTester.Response): Any? {
        var code: Any? = null
        response.errors().satisfy { errors ->
            assertThat(errors).hasSize(1)
            code = errors.single().extensions?.get("code")
        }
        return code
    }

    private fun bind(vararg given: Map<String, Any?>) = graphQlTester.document(
        """mutation(${'$'}v: [AgentRecipeVariableInput!]) {
             updateAgent(id: $agentId, input: { name: "Browser", recipeVariables: ${'$'}v }) { recipeVariables { parameter literal } } }""",
    ).variable("v", given.toList()).execute()

    private fun read(name: String): JsonNode = call("orkbox_recipe", mapOf("name" to name))

    /** "Open reddit.com" extends "Chromium in a box", as the request's example has it. */
    private fun reddit(bindings: List<Map<String, Any?>>? = null): Long {
        recipe(
            "Chromium in a box",
            "Open the session on {{param:image}}.",
            parameters = listOf(mapOf("name" to "image", "label" to "Image", "kind" to "TEXT", "default" to "orknux/orkbox-playwright:latest")),
        )
        return recipe(
            "Open reddit.com",
            "Log in as {{param:reddit_user}} with \$REDDIT_PASSWORD, typed from {{param:reddit_password}}.",
            extends = "chromium-in-a-box",
            parameters = listOf(
                mapOf("name" to "reddit_user", "label" to "Reddit user", "kind" to "TEXT", "required" to true),
                mapOf("name" to "reddit_password", "label" to "Reddit password", "kind" to "SECRET", "required" to true),
            ),
            bindings = bindings,
        )
    }

    @Test
    fun `a child reads its parent's text, as it is now, then its own under its name, down a chain`() {
        val root = recipe("Chromium in a box", "Root text.")
        val middle = recipe("Logged-in browsing", "Middle text.", extends = "chromium-in-a-box")
        recipe("Open reddit.com", "Leaf text.", extends = "logged-in-browsing")

        val text = read("open-reddit-com").path("content").stringValue()
        assertThat(text).isEqualTo("Root text.\n\n## Logged-in browsing\n\nMiddle text.\n\n## Open reddit.com\n\nLeaf text.")

        // The parent changed later reaches the child without touching it.
        update(root, "Chromium in a box", mapOf("content" to "Root text, edited."))
        assertThat(read("open-reddit-com").path("content").stringValue()).startsWith("Root text, edited.")

        val middleRead = graphQlTester.document("""query { boxRecipe(id: $middle) { inheritedText extendsName children } }""").execute()
        middleRead.path("boxRecipe.inheritedText").entity(String::class.java).isEqualTo("Root text, edited.")
        middleRead.path("boxRecipe.children").entityList(String::class.java).containsExactly("Open reddit.com")

        // Its marks are its own: the parent is not shown because a child is.
        assertThat(recipes.findAll().map { it.extendsId }).contains(root)
        assertThat(audit.findAll().map { it.message }).contains("Recipe Logged-in browsing now extends Chromium in a box")
    }

    @Test
    fun `a loop, a parent that is not there, and deleting a parent with children are refused in words`() {
        val root = recipe("Chromium in a box", "Root.")
        recipe("Open reddit.com", "Leaf.", extends = "chromium-in-a-box")
        assertThat(codeOf(update(root, "Chromium in a box", mapOf("extendsKey" to "open-reddit-com")))).isEqualTo("BoxRecipeExtendsCycle")
        assertThat(codeOf(update(root, "Chromium in a box", mapOf("extendsKey" to "chromium-in-a-box")))).isEqualTo("BoxRecipeExtendsCycle")
        assertThat(codeOf(create(mapOf("name" to "Orphan", "content" to "x", "extendsKey" to "nothing-here")))).isEqualTo("BoxRecipeParentNotFound")

        graphQlTester.document("""mutation { deleteBoxRecipe(id: $root) }""").execute().errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("BoxRecipeHasChildren")
            assertThat(errors.single().message).contains("Open reddit.com")
        }
        graphQlTester.document("""mutation { deleteBoxRecipeCatalog(id: $catalog) }""").execute()
            .path("deleteBoxRecipeCatalog").entity(Boolean::class.java).isEqualTo(true)
        assertThat(recipes.findAll()).describedAs("a catalog holding both goes with both").isEmpty()
    }

    @Test
    fun `the agent's settings win over a child's binding, which wins over the default`() {
        val leaf = reddit(bindings = listOf(mapOf("name" to "image", "value" to "orknux/orkbox-playwright:1.65")))
        bind(
            mapOf("parameter" to "reddit_user", "catalog" to "Config", "variable" to "REDDIT_USER"),
            mapOf("parameter" to "reddit_password", "catalog" to "Vault", "variable" to "REDDIT_PW"),
        )
        val text = read("open-reddit-com").path("content").stringValue()
        assertThat(text).contains("Open the session on orknux/orkbox-playwright:1.65.", "Log in as orknux_bot with \$REDDIT_PASSWORD, typed from \$REDDIT_PASSWORD.")

        // The parent read on its own has no child binding it: its default holds.
        assertThat(read("chromium-in-a-box").path("content").stringValue()).isEqualTo("Open the session on orknux/orkbox-playwright:latest.")

        // The agent's own value wins over the child's.
        bind(
            mapOf("parameter" to "image", "catalog" to "", "variable" to "", "literal" to "my/image:2"),
            mapOf("parameter" to "reddit_user", "catalog" to "Config", "variable" to "TEAM_USER"),
        )
        val now = read("open-reddit-com")
        assertThat(now.path("content").stringValue()).contains("Open the session on my/image:2.", "Log in as team_bot")
        // The password is no longer set: required, and said, to be asked for.
        assertThat(now.path("variablesNote").stringValue()).contains("{{param:reddit_password}}", "Reddit password", "Ask the person")
        assertThat(recipes.findById(leaf)).isPresent
    }

    @Test
    fun `a secret is never in the text, reaches commands as an environment variable, and cannot be typed`() {
        reddit()
        bind(
            mapOf("parameter" to "reddit_user", "catalog" to "", "variable" to "", "literal" to "typed_user"),
            mapOf("parameter" to "reddit_password", "catalog" to "Vault", "variable" to "REDDIT_PW"),
        )
        val read = read("open-reddit-com")
        assertThat(read.toString()).doesNotContain(SECRET)
        assertThat(read.path("content").stringValue()).contains("typed_user", "\$REDDIT_PASSWORD")
        assertThat(read.path("variablesNote").stringValue()).contains("\$REDDIT_PASSWORD")

        val (env, secrets) = filler.handed(agent())
        assertThat(env).containsEntry("REDDIT_PASSWORD", SECRET).containsEntry("REDDIT_USER", "typed_user").containsEntry("IMAGE", "orknux/orkbox-playwright:latest")
        assertThat(secrets.values).containsExactly(SECRET)

        bind(mapOf("parameter" to "reddit_password", "catalog" to "", "variable" to "", "literal" to "hunter2")).errors().satisfy { errors ->
            assertThat(errors.single().extensions?.get("code")).isEqualTo("AgentRecipeVariableSecretTyped")
        }
        // Nor a child give it a typed value, nor a secret parameter a default.
        assertThat(codeOf(create(mapOf("name" to "Typed", "content" to "x", "extendsKey" to "open-reddit-com",
            "bindings" to listOf(mapOf("name" to "reddit_password", "value" to "hunter2")))))).isEqualTo("BoxRecipeParameterInvalid")
        assertThat(codeOf(create(mapOf("name" to "Defaulted", "content" to "x",
            "parameters" to listOf(mapOf("name" to "pw", "kind" to "SECRET", "default" to "hunter2")))))).isEqualTo("BoxRecipeParameterInvalid")
    }

    @Test
    fun `a child gives its parent's parameter a workspace secret, read in the agent's workspace`() {
        reddit()
        recipe(
            "Team reddit",
            "Post only to r/orknux.",
            extends = "open-reddit-com",
            bindings = listOf(
                mapOf("name" to "reddit_password", "catalog" to "Vault", "variable" to "REDDIT_PW"),
                mapOf("name" to "reddit_user", "catalog" to "Config", "variable" to "TEAM_USER"),
            ),
        )
        val read = read("team-reddit")
        assertThat(read.path("content").stringValue()).contains("Log in as team_bot with \$REDDIT_PASSWORD", "## Team reddit", "Post only to r/orknux.")
        assertThat(read.toString()).doesNotContain(SECRET)
        assertThat(codeOf(create(mapOf("name" to "Unknown", "content" to "x", "extendsKey" to "open-reddit-com",
            "bindings" to listOf(mapOf("name" to "nope", "value" to "x")))))).isEqualTo("BoxRecipeParameterInvalid")

        // The settings list the open ones, and say which recipe already gives one.
        val slots = graphQlTester.document(
            """query { recipeVariableSlots(workspaceId: $workspaceId, boxLabels: ["local"]) { name kind required boundBy label } }""",
        ).execute().path("recipeVariableSlots").entity(List::class.java).get().map { @Suppress("UNCHECKED_CAST") (it as Map<String, Any?>) }
        assertThat(slots.single { it["name"] == "reddit_password" }).containsEntry("kind", "SECRET").containsEntry("boundBy", "Team reddit")
        assertThat(slots.single { it["name"] == "image" }).containsEntry("label", "Image")
    }

    @Test
    fun `the older {{var}} spelling still reads, and an agent's binding of it still fills it`() {
        recipe("Pushing", "Push to {{var:repo}} with {{var:token}}.")
        bind(
            mapOf("parameter" to "repo", "catalog" to "Config", "variable" to "REDDIT_USER"),
            mapOf("parameter" to "token", "catalog" to "Vault", "variable" to "REDDIT_PW"),
        )
        val read = read("pushing")
        assertThat(read.path("content").stringValue()).isEqualTo("Push to orknux_bot with \$TOKEN.")
        bind(mapOf("parameter" to "repo", "catalog" to "Config", "variable" to "REDDIT_USER"))
        assertThat(read("pushing").path("variablesNote").stringValue()).contains("{{var:token}}")
    }

    @Test
    fun `orkbox_recipes finds a recipe by what it inherits, says where a line comes from, and never finds a hidden one`() {
        recipe("Chromium in a box", "Launch it headless; the sandbox is off as root.")
        val leaf = recipe("Open reddit.com", "Log in first.", extends = "chromium-in-a-box")

        val bySandbox = call("orkbox_recipes", mapOf("query" to "sandbox")).path("boxes")[0].path("recipes")
        val found = (0 until bySandbox.size()).associate { bySandbox[it].path("name").stringValue() to bySandbox[it].path("lines") }
        assertThat(found.keys).describedAs(bySandbox.toString()).containsExactlyInAnyOrder("Chromium in a box", "Open reddit.com")
        assertThat(found.getValue("Open reddit.com")[0].stringValue()).isEqualTo("(from Chromium in a box) Launch it headless; the sandbox is off as root.")
        assertThat(found.getValue("Chromium in a box")[0].stringValue()).isEqualTo("Launch it headless; the sandbox is off as root.")

        // A title along the chain counts, and words split between it and the recipe's own text still find it.
        val byTitles = call("orkbox_recipes", mapOf("query" to "chromium reddit")).path("boxes")[0].path("recipes")
        assertThat((0 until byTitles.size()).map { byTitles[it].path("name").stringValue() }).containsExactly("Open reddit.com")

        // Hidden from the agent: never found, whatever it inherits.
        graphQlTester.document(
            """mutation { setAgentRecipeMark(agentId: $agentId, boxId: "local", recipeId: $leaf, mark: HIDE) { visibility } }""",
        ).execute().path("setAgentRecipeMark.visibility").entity(String::class.java).isEqualTo("HIDE")
        val hidden = call("orkbox_recipes", mapOf("query" to "sandbox")).path("boxes")[0].path("recipes")
        assertThat((0 until hidden.size()).map { hidden[it].path("name").stringValue() }).containsExactly("Chromium in a box")
    }

    @Test
    fun `the agent's preview is what orkbox_recipe hands it`() {
        val leaf = reddit()
        bind(mapOf("parameter" to "reddit_user", "catalog" to "", "variable" to "", "literal" to "previewed"))
        graphQlTester.document("""query { agentRecipePreview(agentId: $agentId, recipeId: $leaf) }""").execute()
            .path("agentRecipePreview").entity(String::class.java).isEqualTo(read("open-reddit-com").path("content").stringValue())
    }

    private companion object {
        const val SECRET = "hunter2-very-secret"
    }
}
