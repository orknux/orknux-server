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
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path

/**
 * A recipe's `{{var:name}}` slots, filled per agent from the workspace's
 * variables: a value written into the recipe, a secret read as an environment
 * variable that every box command of the agent is given and that is masked in
 * what it prints, a slot nobody filled said so. Against the local box on the
 * `local` runtime, as [BoxSecretsTest] is.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RecipeVariablesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val events: BoxSessionEventRepository,
    @Autowired val outputs: BoxSessionOutputRepository,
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
    @Autowired val shares: io.mszymanski.orknux.server.sharing.WorkspaceShareRepository,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var token = 0L
    private var recipeId = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "recipe-vars")).id)
        conversation = recorder.open(workspaceId, "chat", "build")
        val vault = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Vault")).id)
        val config = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Config")).id)
        token = requireNotNull(
            variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = vault, name = "GH_TOKEN", kind = VariableKind.SECRET, value = SECRET)).id,
        )
        variables.save(WorkspaceVariable(workspaceId = workspaceId, catalogId = config, name = "REPO", kind = VariableKind.VALUE, value = "acme/app"))
        // No catalog grant at all: the slot set on its settings is the grant of that one variable.
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Pusher", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })

        val catalog = graphQlTester.document("""mutation { createBoxRecipeCatalog(name: "Git") { id } }""")
            .execute().path("createBoxRecipeCatalog.id").entity(Long::class.java).get()
        recipeId = graphQlTester.document(
            """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id } }""",
        ).variable("input", mapOf("catalogId" to catalog, "name" to "Pushing", "content" to RECIPE))
            .execute().path("createBoxRecipe.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { setBoxRecipeGrants(boxId: "local", catalogIds: [$catalog], always: [$recipeId], hidden: []) { boxId } }""",
        ).execute()
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        marks.deleteAll()
        grants.deleteAll()
        recipes.deleteAll()
        recipeCatalogs.deleteAll(recipeCatalogs.findAll().filterNot { it.isDefault })
        events.deleteAll()
        outputs.deleteAll()
        sessions.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        shares.deleteAll()
        variables.deleteAll()
        catalogs.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll(workspaces.findAll().filter { it.name.startsWith("recipe-vars") })
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(agent, ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun bind(vararg slots: Triple<String, String, String>) = graphQlTester.document(
        """mutation(${'$'}v: [AgentRecipeVariableInput!]) {
             updateAgent(id: ${agent.id}, input: { name: "Pusher", recipeVariables: ${'$'}v }) {
               recipeVariables { parameter catalog variable kind variableId } } }""",
    ).variable("v", slots.map { mapOf("parameter" to it.first, "catalog" to it.second, "variable" to it.third) }).execute()

    private fun printing(name: String) =
        if (System.getProperty("os.name").startsWith("Windows")) "echo token=%$name%" else "echo token=\$$name"

    @Test
    fun `the slots on an agent's boxes are listed, and the settings fill them with a secret or a value`() {
        val slots = graphQlTester.document(
            """{ recipeVariableSlots(workspaceId: $workspaceId, boxLabels: ["local"]) { name environment recipes } }""",
        ).execute()
        slots.path("recipeVariableSlots[*].name").entityList(String::class.java).containsExactly("git_token", "missing", "repo")
        slots.path("recipeVariableSlots[0].environment").entity(String::class.java).isEqualTo("GIT_TOKEN")
        slots.path("recipeVariableSlots[0].recipes[0]").entity(String::class.java).isEqualTo("Pushing")
        graphQlTester.document("""{ recipeVariableSlots(workspaceId: $workspaceId, boxLabels: ["elsewhere"]) { name } }""")
            .execute().path("recipeVariableSlots").entityList(Any::class.java).hasSize(0)

        // An empty variable is "not set", and is dropped rather than stored.
        val saved = bind(Triple("git_token", "Vault", "GH_TOKEN"), Triple("repo", "Config", "REPO"), Triple("missing", "", ""))
        saved.path("updateAgent.recipeVariables[*].parameter").entityList(String::class.java).containsExactly("git_token", "repo")
        saved.path("updateAgent.recipeVariables[0].kind").entity(String::class.java).isEqualTo("SECRET")
        saved.path("updateAgent.recipeVariables[0].variableId").entity(String::class.java).isEqualTo(token.toString())
        saved.path("updateAgent.recipeVariables[1].kind").entity(String::class.java).isEqualTo("VALUE")
        assertThat(audit.findAll().map { it.message }).contains("Agent Pusher: recipe variable git_token reads Vault / GH_TOKEN")

        bind(Triple("git_token", "Vault", "NOPE")).errors().expect { it.message.orEmpty().contains("no variable NOPE in catalog Vault") }
        bind(Triple("git-token", "Vault", "GH_TOKEN")).errors().expect { it.message.orEmpty().contains("letters, digits and underscores") }
        assertThat(agents.findById(requireNotNull(agent.id)).get().recipeVariables.map { it.parameter }).containsExactly("git_token", "repo")
    }

    @Test
    fun `the agent reads the recipe filled in, a secret as its environment variable, and an unfilled slot said`() {
        bind(Triple("git_token", "Vault", "GH_TOKEN"), Triple("repo", "Config", "REPO"))

        val read = call("orkbox_recipe", mapOf("name" to "Pushing"))
        val content = read.path("content").stringValue()
        assertThat(content)
            .contains("git push https://x-access-token:\$GIT_TOKEN@github.com/acme/app.git")
            .contains("{{var:missing}}")
            // Another template language's braces are not a slot.
            .contains("{{ .Values.image }}")
            .doesNotContain(SECRET)
        assertThat(read.path("variablesNote").stringValue()).contains("\$GIT_TOKEN").contains("{{var:missing}}")

        // Handed over on open too, as an Always recipe is.
        val opened = call("orkbox_open")
        assertThat(opened.path("recipes")[0].path("content").stringValue()).contains("\$GIT_TOKEN@github.com/acme/app.git")

        // And the command has it without naming it, masked in what it prints, and not listed as asked for.
        val session = opened.path("session").asLong()
        val ran = call("orkbox_exec", mapOf("session" to session, "command" to printing("GIT_TOKEN")))
        assertThat(ran.path("error").isMissingNode).describedAs(ran.toString()).isTrue()
        assertThat(ran.path("stdout").stringValue()).contains("token=***").doesNotContain(SECRET)
        assertThat(ran.has("environment")).isFalse()
        assertThat(call("orkbox_exec", mapOf("session" to session, "command" to printing("REPO"))).path("stdout").stringValue())
            .contains("token=acme/app")
        assertThat(lines.findAll().map { it.content.orEmpty() + it.result.orEmpty() }).noneMatch { it.contains(SECRET) }
    }

    /**
     * A secret of a catalog another workspace lends this one fills a slot as
     * one of its own does, bound as `share:<catalog id>` - and stops filling it
     * the moment the share is taken back.
     */
    @Test
    fun `a slot can read a secret of a catalog lent to the workspace, while the share stands`() {
        val owner = requireNotNull(workspaces.save(Workspace(name = "recipe-vars-owner")).id)
        val keys = requireNotNull(catalogs.save(VariableCatalog(workspaceId = owner, name = "Keys")).id)
        variables.save(WorkspaceVariable(workspaceId = owner, catalogId = keys, name = "LENT_TOKEN", kind = VariableKind.SECRET, value = SECRET))

        bind(Triple("git_token", "share:$keys", "LENT_TOKEN")).errors()
            .expect { it.message.orEmpty().contains("no variable LENT_TOKEN") }

        graphQlTester.document(
            """mutation { shareWithWorkspace(input: { workspaceId: $owner, granteeWorkspaceId: $workspaceId, kind: VARIABLE_CATALOG, componentId: $keys }) { id } }""",
        ).execute().errors().verify()
        val saved = bind(Triple("git_token", "share:$keys", "LENT_TOKEN"), Triple("repo", "Config", "REPO"))
        saved.path("updateAgent.recipeVariables[0].kind").entity(String::class.java).isEqualTo("SECRET")

        val opened = call("orkbox_open")
        assertThat(opened.path("recipes")[0].path("content").stringValue()).contains("\$GIT_TOKEN@github.com/acme/app.git").doesNotContain(SECRET)
        val ran = call("orkbox_exec", mapOf("session" to opened.path("session").asLong(), "command" to printing("GIT_TOKEN")))
        assertThat(ran.path("stdout").stringValue()).describedAs(ran.toString()).contains("token=***").doesNotContain(SECRET)

        shares.deleteAll()
        val after = call("orkbox_recipe", mapOf("name" to "Pushing"))
        assertThat(after.path("variablesNote").stringValue()).describedAs(after.toString()).contains("git_token")
    }

    private fun bindAll(vararg slots: Map<String, Any?>) = graphQlTester.document(
        """mutation(${'$'}v: [AgentRecipeVariableInput!]) {
             updateAgent(id: ${agent.id}, input: { name: "Pusher", recipeVariables: ${'$'}v }) {
               recipeVariables { parameter catalog variable kind boxRef literal } } }""",
    ).variable("v", slots.toList()).execute()

    /** One value for every box by default, and a box's own over it where one is given. */
    @Test
    fun `a box may read its own value over the shared one`() {
        val saved = bindAll(
            mapOf("parameter" to "git_token", "catalog" to "Vault", "variable" to "GH_TOKEN"),
            mapOf("parameter" to "repo", "catalog" to "", "variable" to "", "literal" to "acme/shared"),
            mapOf("parameter" to "repo", "catalog" to "", "variable" to "", "literal" to "acme/here", "boxRef" to "local"),
            mapOf("parameter" to "repo", "catalog" to "", "variable" to "", "literal" to "acme/elsewhere", "boxRef" to "42"),
        )
        saved.path("updateAgent.recipeVariables[2].boxRef").entity(String::class.java).isEqualTo("local")
        assertThat(audit.findAll().map { it.message }).contains("Agent Pusher: recipe parameter repo set to a typed value on box local")

        // On the local box: its own repo, not the shared one nor the other box's.
        val opened = call("orkbox_open")
        assertThat(opened.path("recipes")[0].path("content").stringValue()).contains("github.com/acme/here.git")
        val session = opened.path("session").asLong()
        assertThat(call("orkbox_exec", mapOf("session" to session, "command" to "echo repo=\$REPO")).path("stdout").stringValue()).contains("repo=acme/here")

        // Its own taken away, the local box reads the shared value again.
        bindAll(
            mapOf("parameter" to "git_token", "catalog" to "Vault", "variable" to "GH_TOKEN"),
            mapOf("parameter" to "repo", "catalog" to "", "variable" to "", "literal" to "acme/shared"),
        )
        assertThat(call("orkbox_exec", mapOf("session" to session, "command" to "echo repo=\$REPO")).path("stdout").stringValue()).contains("repo=acme/shared")
    }

    /**
     * A secret parameter given its value on the recipe itself: stored
     * encrypted, never sent back, handed to box commands and masked in what they
     * print, kept on a save that does not name it - and an agent's own binding
     * still comes first.
     */
    @Test
    fun `a recipe may hold its secret parameter's value, typed in place`() {
        val typed = "typed-in-recipe-0123456789"
        fun save(token: Map<String, Any?>) = graphQlTester.document(
            """mutation(${'$'}input: BoxRecipeInput!) { updateBoxRecipe(id: $recipeId, input: ${'$'}input) {
                 parameters { name kind secretSet } chainParameters { parameter { name secretSet } } } }""",
        ).variable(
            "input",
            mapOf("name" to "Pushing", "content" to RECIPE, "parameters" to listOf(mapOf("name" to "git_token", "kind" to "SECRET") + token)),
        ).execute()

        val saved = save(mapOf("secret" to typed))
        saved.path("updateBoxRecipe.parameters[0].secretSet").entity(Boolean::class.java).isEqualTo(true)
        saved.path("updateBoxRecipe.chainParameters[0].parameter.secretSet").entity(Boolean::class.java).isEqualTo(true)
        assertThat(saved.path("updateBoxRecipe").entity(Any::class.java).get().toString()).doesNotContain(typed)
        assertThat(recipes.findById(recipeId).get().parameterSecrets).contains(typed)
        assertThat(audit.findAll().map { it.message }).contains("Recipe Pushing: secret git_token set")
        assertThat(audit.findAll().joinToString { it.message }).doesNotContain(typed)

        // An agent that binds nothing reads the recipe's own, as $GIT_TOKEN, masked.
        val opened = call("orkbox_open")
        assertThat(opened.path("recipes")[0].path("content").stringValue()).contains("\$GIT_TOKEN@").doesNotContain(typed)
        val session = opened.path("session").asLong()
        val read = call("orkbox_exec", mapOf("session" to session, "command" to "test \"\$GIT_TOKEN\" = \"$typed\" && echo from-recipe; echo \$GIT_TOKEN"))
        assertThat(read.path("stdout").stringValue()).describedAs(read.toString()).contains("from-recipe").contains("***").doesNotContain(typed)

        // Shown on the recipe's page when asked, and the asking audited.
        graphQlTester.document("""mutation { revealBoxRecipeSecret(id: $recipeId, parameter: "git_token") }""").execute()
            .path("revealBoxRecipeSecret").entity(String::class.java).isEqualTo(typed)
        assertThat(audit.findAll().map { it.message }).contains("Recipe Pushing: secret git_token revealed")

        // Saved again without naming it: kept.
        save(emptyMap()).path("updateBoxRecipe.parameters[0].secretSet").entity(Boolean::class.java).isEqualTo(true)

        // The agent's own binding comes first.
        bind(Triple("git_token", "Vault", "GH_TOKEN"))
        val own = call("orkbox_exec", mapOf("session" to session, "command" to "test \"\$GIT_TOKEN\" = \"$SECRET\" && echo from-agent"))
        assertThat(own.path("stdout").stringValue()).describedAs(own.toString()).contains("from-agent")
        bind()

        // Cleared: nothing fills it.
        save(mapOf("clearSecret" to true)).path("updateBoxRecipe.parameters[0].secretSet").entity(Boolean::class.java).isEqualTo(false)
        assertThat(recipes.findById(recipeId).get().parameterSecrets).isNull()
        assertThat(audit.findAll().map { it.message }).contains("Recipe Pushing: secret git_token removed")
    }

    @Test
    fun `a variable a slot reads is held in place, and a rename is followed`() {
        bind(Triple("git_token", "Vault", "GH_TOKEN"))
        graphQlTester.document("mutation { deleteVariable(id: $token) }").execute()
            .errors().expect { it.message.orEmpty().contains("the agent Pusher") }

        graphQlTester.document("""mutation { updateVariable(id: $token, input: { name: "BOT_TOKEN" }) { name } }""").execute()
            .path("updateVariable.name").entity(String::class.java).isEqualTo("BOT_TOKEN")
        val vault = requireNotNull(catalogs.findByWorkspaceIdAndName(workspaceId, "Vault")).id
        graphQlTester.document("""mutation { renameVariableCatalog(id: $vault, name: "Keys") { name } }""").execute()
        assertThat(agents.findById(requireNotNull(agent.id)).get().recipeVariables.single().let { it.catalog to it.variable })
            .isEqualTo("Keys" to "BOT_TOKEN")
        assertThat(call("orkbox_recipe", mapOf("name" to "Pushing")).path("content").stringValue()).contains("\$GIT_TOKEN@")
    }

    companion object {
        const val SECRET = "ghp-bot-0000-secret"

        val RECIPE = """
            # Pushing
            Push with `git push https://x-access-token:{{var:git_token}}@github.com/{{ var:repo }}.git`.
            Deploy with {{var:missing}}.
            The chart reads {{ .Values.image }}.
        """.trimIndent()
    }
}
