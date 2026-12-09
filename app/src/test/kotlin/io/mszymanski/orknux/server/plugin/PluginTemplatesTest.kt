package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.transfer.ComponentTemplate
import io.mszymanski.orknux.server.transfer.ComponentTemplateRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser

/**
 * A plugin's workflow templates: declared in its code, kept as the
 * installation's templates are, used through the same Use template - and owned
 * by the plugin, so they follow it rather than an administrator's edits.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class PluginTemplatesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val templates: ComponentTemplateRepository,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var from = 0L
    private var into = 0L

    @BeforeEach
    fun reset() {
        plugins.deleteAll()
        templates.deleteAll()
        from = requireNotNull(workspaces.save(Workspace(name = "authored-${System.nanoTime()}")).id)
        into = requireNotNull(workspaces.save(Workspace(name = "using-${System.nanoTime()}")).id)
    }

    /** An export of a workflow, as the plugin's author would have taken it from their own Orknux. */
    private fun exported(name: String): String {
        // The workflow's own id, which an export names - not the id of its place in the workspace.
        val id = graphQlTester.document(
            """mutation { createWorkflow(input: { workspaceId: $from, name: "$name", description: "Answers mentions." }) { workflowId } }""",
        ).execute().path("createWorkflow.workflowId").entity(Long::class.java).get()
        return graphQlTester.document("""query { exportComponent(workspaceId: $from, kind: WORKFLOW, id: $id, depth: DEEP) { json } }""")
            .execute().path("exportComponent.json").entity(String::class.java).get()
    }

    /** A plugin whose templates() answers [templates], a JavaScript array literal. */
    private fun load(templates: String) = upload.upload(
        MockMultipartFile(
            "file", "chatty.js", "text/javascript",
            """
            export default class Chatty extends OrknuxPlugin {
              id() { return 'chatty'; }
              apiVersion() { return 1; }
              templates() { return $templates; }
            }
            """.trimIndent().toByteArray(),
        ),
        null, null,
    )

    private fun listed() = graphQlTester.document("{ componentTemplates(holding: WORKFLOW) { id name description fromPlugin kinds } }").execute()

    @Test
    fun `a plugin's template is listed as its own and used like any other`() {
        val envelope = exported("Chatty agent")
        // As the object, the way a plugin's source holds it.
        load("""[{ name: 'Chatty agent', description: 'Answers whoever mentions the bot.', envelope: $envelope }]""")

        val shown = listed()
        shown.path("componentTemplates[0].name").entity(String::class.java).isEqualTo("Chatty agent")
        shown.path("componentTemplates[0].description").entity(String::class.java).isEqualTo("Answers whoever mentions the bot.")
        shown.path("componentTemplates[0].fromPlugin").entity(String::class.java).isEqualTo("chatty")
        shown.path("componentTemplates[0].kinds").entityList(String::class.java).containsExactly("WORKFLOW")
        val id = shown.path("componentTemplates[0].id").entity(Long::class.java).get()

        graphQlTester.document("""mutation { useComponentTemplate(workspaceId: $into, templateId: $id) { importable } }""")
            .execute().path("useComponentTemplate.importable").entity(Boolean::class.java).isEqualTo(true)
        graphQlTester.document("{ workspaceWorkflows(workspaceId: $into) { content { name } } }").execute()
            .path("workspaceWorkflows.content[*].name").entityList(String::class.java).containsExactly("Chatty agent")
    }

    @Test
    fun `loading it again replaces its templates, switching it off hides them, and removing it takes them`() {
        val envelope = exported("Chatty agent")
        load("""[{ name: 'Chatty agent', envelope: ${quoted(envelope)} }]""")
        load("""[{ name: 'Chatty helper', envelope: ${quoted(envelope)} }]""")
        listed().path("componentTemplates[*].name").entityList(String::class.java).containsExactly("Chatty helper")

        val plugin = requireNotNull(plugins.findByKey("chatty"))
        val id = templates.findAllByPluginId(requireNotNull(plugin.id)).single().id
        plugin.enabled = false
        plugins.save(plugin)
        listed().path("componentTemplates").entityList(Any::class.java).hasSize(0)
        graphQlTester.document("""mutation { useComponentTemplate(workspaceId: $into, templateId: $id) { importable } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("no template with id $id") }

        plugin.enabled = true
        plugins.save(plugin)
        graphQlTester.document("mutation { unloadPlugin(id: ${plugin.id}) }").execute()
        assertThat(templates.findAll()).isEmpty()
    }

    @Test
    fun `nobody edits or removes a plugin's template by hand`() {
        load("""[{ name: 'Chatty agent', envelope: ${quoted(exported("Chatty agent"))} }]""")
        val id = templates.findAll().single().id

        graphQlTester.document("""mutation { deleteComponentTemplate(id: $id) }""").execute().errors().satisfy { errors ->
            assertThat(errors.single().message).contains("comes with the plugin chatty")
            assertThat(errors.single().extensions["code"]).isEqualTo("TemplateFromPlugin")
        }
        graphQlTester.document("""mutation { updateComponentTemplate(id: $id, input: { name: "Mine now" }) { id } }""")
            .execute().errors().satisfy { assertThat(it.single().message).contains("comes with the plugin chatty") }
        assertThat(templates.findAll().single().name).isEqualTo("Chatty agent")
    }

    @Test
    fun `a name somebody's template has is not taken from them`() {
        val envelope = exported("Chatty agent")
        templates.save(ComponentTemplate(name = "Chatty agent", envelope = envelope))
        load("""[{ name: 'Chatty agent', envelope: ${quoted(envelope)} }]""")

        assertThat(templates.findAll().map { it.name }).containsExactlyInAnyOrder("Chatty agent", "Chatty agent (chatty)")
    }

    @Test
    fun `a template nobody could use refuses the load`() {
        assertThatThrownBy { load("""[{ name: 'Broken', envelope: { hello: true } }]""") }
            .hasMessageContaining("the template Broken cannot be used")
        assertThatThrownBy { load("""[{ name: 'Empty' }]""") }.hasMessageContaining("the template Empty has no envelope")
        assertThat(plugins.findByKey("chatty")).isNull()
        assertThat(templates.findAll()).isEmpty()
    }

    /** The envelope as a JavaScript string, the other way a plugin may give it. */
    private fun quoted(envelope: String) = "'" + envelope.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n") + "'"
}
