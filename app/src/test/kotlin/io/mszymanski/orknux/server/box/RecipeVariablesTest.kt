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
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var token = 0L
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
        val recipe = graphQlTester.document(
            """mutation(${'$'}input: BoxRecipeInput!) { createBoxRecipe(input: ${'$'}input) { id } }""",
        ).variable("input", mapOf("catalogId" to catalog, "name" to "Pushing", "content" to RECIPE))
            .execute().path("createBoxRecipe.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { setBoxRecipeGrants(boxId: "local", catalogIds: [$catalog], always: [$recipe], hidden: []) { boxId } }""",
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
