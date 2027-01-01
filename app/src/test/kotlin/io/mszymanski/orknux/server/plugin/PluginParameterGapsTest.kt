package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser

/**
 * Which workspaces leave a plugin's required parameters unset - asked of the
 * installation as a whole, which only the per-workspace Plugins page could
 * answer, one workspace at a time. An admin workspace's agent asked it and
 * could not find out. Read by the health report and by `admin_plugins`.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class PluginParameterGapsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val parameters: PluginParameters,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val gaps: PluginParameterGaps,
) {
    private var set = 0L
    private var unset = 0L

    @BeforeEach
    fun arrange() {
        plugins.deleteAll()
        // First by name: the report names twenty pairs, alphabetically, and the suite leaves workspaces of its own behind.
        set = requireNotNull(workspaces.save(Workspace(name = "0-gaps-set-" + System.nanoTime())).id)
        unset = requireNotNull(workspaces.save(Workspace(name = "0-gaps-unset-" + System.nanoTime())).id)
        val source = """
            export default class Wiki extends OrknuxPlugin {
              id() { return 'wiki'; }
              apiVersion() { return 1; }
              parameters() {
                return [
                  new OrknuxParameter({ name: 'space', description: 'Which space.', type: 'string' }),
                  new OrknuxParameter({ name: 'token', description: 'Its token.', type: 'string', secret: true }),
                  new OrknuxParameter({ name: 'footer', description: 'Optional.', type: 'string', required: false }),
                ];
              }
            }
        """.trimIndent()
        upload.upload(MockMultipartFile("file", "wiki.js", "text/javascript", source.toByteArray()), null, null)
        val wiki = requireNotNull(plugins.findByKey("wiki"))
        parameters.set(wiki, set, "space", "ENG", null, "alice")
        parameters.set(wiki, set, "token", "s3cret-token", null, "alice")
        parameters.set(wiki, unset, "space", "OPS", null, "alice")
    }

    @AfterEach
    fun leave() {
        plugins.deleteAll()
    }

    @Test
    fun `each workspace missing a required parameter is named, with the parameter, and never a value`() {
        val found = gaps.all().filter { it.workspaceId == set || it.workspaceId == unset }
        assertThat(found).hasSize(1)
        assertThat(found.single().workspaceId).isEqualTo(unset)
        assertThat(found.single().missing).containsExactly("token")
        assertThat(found.toString()).doesNotContain("s3cret-token").doesNotContain("OPS")
    }

    @Test
    fun `the health report warns, naming the plugin, the workspace and what is missing`() {
        val workspace = requireNotNull(workspaces.findById(unset).orElse(null)).name
        graphQlTester.document("query { doctor { name verdict detail } }").execute()
            .path("doctor[?(@.name == 'Plugin parameters')].verdict").entityList(String::class.java).containsExactly("WARN")
        val detail = graphQlTester.document("query { doctor { name verdict detail } }").execute()
            .path("doctor[?(@.name == 'Plugin parameters')].detail").entityList(String::class.java).get().single()
        assertThat(detail).contains("in $workspace: token").doesNotContain("s3cret-token")
    }

    @Test
    fun `the health report lists it as a tree - workspace, then plugin, then parameter - linking the workspace's Plugins page`() {
        val workspace = requireNotNull(workspaces.findById(unset).orElse(null)).name
        val items = graphQlTester.document(
            "query { doctor { name items { label link items { label link items { label link } } } } }",
        ).execute()
            .path("doctor[?(@.name == 'Plugin parameters')].items[?(@.label == '$workspace')]")
            .entityList(Map::class.java).get()
        assertThat(items).hasSize(1)
        val one = items.single()
        assertThat(one["link"]).isEqualTo("/workspace/$unset/plugins")
        @Suppress("UNCHECKED_CAST")
        val plugin = (one["items"] as List<Map<String, Any?>>).single()
        assertThat(plugin["label"]).isEqualTo(requireNotNull(plugins.findByKey("wiki")).name)
        @Suppress("UNCHECKED_CAST")
        assertThat((plugin["items"] as List<Map<String, Any?>>).map { it["label"] }).containsExactly("token")
        assertThat(items.toString()).doesNotContain("s3cret-token")
    }
}
