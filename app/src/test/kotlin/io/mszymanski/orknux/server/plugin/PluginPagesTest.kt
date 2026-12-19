package io.mszymanski.orknux.server.plugin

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
 * A plugin's pages: declared in its code, kept on its row, listed for whoever
 * may open them, drawn as a sandboxed document of the server's, and answered
 * through `handle` - an Admin page for administrators only.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class PluginPagesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val pages: PluginPagesAPI,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun reset() {
        plugins.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "paged-${System.nanoTime()}")).id)
    }

    private fun source(perspective: String = "Flow") = """
        export default class Paged extends OrknuxPlugin {
          id() { return 'paged'; }
          apiVersion() { return 1; }
          pages() {
            return [
              { name: 'board', title: 'Board', description: 'What the board holds.', perspective: '$perspective',
                render: (context) => '<h2>Board of ' + context.workspaceId + '</h2><script>orknux.call("count", { n: 2 })</script>',
                handle: (call, context) => ({ action: call.action, doubled: call.data.n * 2, workspace: context.workspaceId }) },
              { name: 'setup', title: 'Setup', perspective: 'Admin',
                render: (context) => '<p>workspace ' + context.workspaceId + '</p>' },
            ];
          }
        }
    """.trimIndent()

    private fun load(text: String) = upload.upload(MockMultipartFile("file", "paged.js", "text/javascript", text.toByteArray()), null, null)

    /** Loading a plugin is an administrator's; the test is about who opens its pages afterwards. */
    private fun asAdmin(work: () -> Unit) {
        val held = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication =
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "alice", "n/a", listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMINS")),
            )
        try { work() } finally { org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = held }
    }

    @Test
    fun `a page is listed under its section, drawn in a sandbox, and answered by its handle`() {
        load(source())

        graphQlTester.document("{ pluginPages { plugin name title description perspective } }").execute()
            .path("pluginPages[*].name").entityList(String::class.java).containsExactly("board", "setup")
            .path("pluginPages[0].perspective").entity(String::class.java).isEqualTo("FLOW")
            .path("pluginPages[0].description").entity(String::class.java).isEqualTo("What the board holds.")
            .path("pluginPages[1].perspective").entity(String::class.java).isEqualTo("ADMIN")

        val frame = pages.frame("paged", "board", workspaceId)
        val policy = frame.headers.getFirst("Content-Security-Policy").orEmpty()
        assertThat(policy).describedAs("a sandbox with no origin, so the page holds no cookie and reaches no API")
            .contains("sandbox allow-scripts").doesNotContain("allow-same-origin").contains("connect-src 'none'").contains("frame-ancestors 'self'")
        assertThat(frame.body).contains("<h2>Board of $workspaceId</h2>").contains("window.orknux=")

        graphQlTester.document(
            """mutation { callPluginPage(plugin: "paged", page: "board", workspaceId: $workspaceId, action: "count", data: "{\"n\": 21}") }""",
        ).execute().path("callPluginPage").entity(String::class.java).satisfies({ answer ->
            assertThat(answer).contains("\"doubled\":42").contains("\"workspace\":$workspaceId").contains("\"action\":\"count\"")
        })
    }

    @Test
    fun `an Admin page is handed no workspace`() {
        load(source())
        assertThat(pages.frame("paged", "setup", workspaceId).body).contains("<p>workspace null</p>")
    }

    @Test
    fun `an Admin page is told every workspace, and acts in the one it names`() {
        val other = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        load(
            """
            export default class Ledger extends OrknuxPlugin {
              id() { return 'paged'; }
              apiVersion() { return 1; }
              pages() {
                return [
                  { name: 'ledger', title: 'Ledger', perspective: 'Admin',
                    render: (context) => '<p>' + context.workspaces.map((w) => w.id + '=' + w.name).join(',') + '</p>',
                    handle: (call, context) => ({ workspace: context.workspaceId }) },
                  { name: 'board', title: 'Board', perspective: 'Flow',
                    render: () => '<p>board</p>',
                    handle: (call, context) => ({ workspace: context.workspaceId }) },
                ];
              }
            }
            """.trimIndent(),
        )
        val workspaceName = workspaces.findById(workspaceId).get().name
        assertThat(pages.frame("paged", "ledger", null).body).contains("$workspaceId=$workspaceName").contains("$other=other-")

        fun call(page: String, data: String, workspace: String = "") = graphQlTester.document(
            """mutation { callPluginPage(plugin: "paged", page: "$page", $workspace action: "read", data: "${data.replace("\"", "\\\"")}") }""",
        ).execute()

        call("ledger", """{"workspaceId": $other}""").path("callPluginPage").entity(String::class.java).isEqualTo("{\"workspace\":$other}")
        call("ledger", "{}").path("callPluginPage").entity(String::class.java).isEqualTo("{\"workspace\":null}")
        call("ledger", """{"workspaceId": 987654321}""").errors().satisfy { errors ->
            assertThat(errors.map { it.message }).anyMatch { it!!.contains("There is no workspace 987654321") }
        }
        // A workspace's page stays in its own workspace, whatever it names.
        call("board", """{"workspaceId": $other}""", "workspaceId: $workspaceId,").path("callPluginPage").entity(String::class.java)
            .isEqualTo("{\"workspace\":$workspaceId}")
    }

    @Test
    fun `a page with no handle answers nothing, and one outside a workspace is refused in words`() {
        load(source())
        graphQlTester.document("""mutation { callPluginPage(plugin: "paged", page: "setup", action: "x") }""").execute()
            .errors().satisfy { errors -> assertThat(errors.single().message).contains("answers nothing") }
        assertThat(pages.frame("paged", "board", null).body).contains("is opened inside a workspace")
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `somebody who administers nothing is not offered an Admin page, and cannot open one`() {
        asAdmin { load(source()) }
        graphQlTester.document("{ pluginPages { name } }").execute()
            .path("pluginPages[*].name").entityList(String::class.java).containsExactly("board")
        assertThat(pages.frame("paged", "setup", null).body).contains("orknux-trouble").doesNotContain("<p>workspace")
    }

    @Test
    fun `a page listed nowhere the interface has is refused at upload`() {
        assertThatThrownBy { load(source(perspective = "Sidebar")) }.hasMessageContaining("listed under Sidebar, which is no part of the interface")
    }
}
