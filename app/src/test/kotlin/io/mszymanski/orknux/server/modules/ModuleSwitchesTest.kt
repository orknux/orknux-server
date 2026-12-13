package io.mszymanski.orknux.server.modules

import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.database.isSqlite
import io.mszymanski.orknux.server.database.jdbcUrlOf
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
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
import org.springframework.core.io.ClassPathResource
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser

/**
 * Orknux Modular: Admin -> Settings -> Modules, through its own door and
 * through the doors it switches.
 *
 * Pinned: every module on by default and the registry listing each
 * perspective with its pages, doors, tools and jobs; a page switched off and
 * on again, audited in the UI's words; an enforced module's GraphQL doors
 * refusing a non-administrator with a translatable code while an
 * administrator still gets in; a perspective switched off taking its pages with
 * it; its tools leaving the orknux_* list and refusing in words; the old chat
 * switch pressing the Chat perspective's; the reset; and V741 carrying an
 * existing chat-off setting to the new name, on whichever engine this runs.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ModuleSwitchesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val switches: ModuleSwitches,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val settings: InstallationSettings,
    @Autowired val rows: InstallationSettingRepository,
    @Autowired val jdbc: JdbcTemplate,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun setUp() {
        switches.reset()
        val role = roles.findByName(ROLE) ?: roles.save(Role(name = ROLE))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "modules-${System.nanoTime()}", roles = mutableSetOf(role))).id)
    }

    @AfterEach
    fun tearDown() {
        switches.reset()
    }

    @Test
    fun `every module is on until switched, and the registry says what each owns`() {
        val response = graphQlTester.document("{ modules { id perspective label enabled enforced doors tools jobs setting } }").execute()
        assertThat(response.path("modules[*].enabled").entityList(Boolean::class.java).get()).isNotEmpty.allMatch { it }
        response.path("modules[?(@.perspective == null)].id").entityList(String::class.java)
            .containsExactly("ai", "chat", "design", "explore", "flow", "workspace")
        response.path("modules[?(@.perspective == 'explore')].id").entityList(String::class.java)
            .containsExactly("explore.research", "explore.diagrams", "explore.feeds")

        val feeds = response.path("modules[?(@.id == 'explore.feeds')]").entityList(Map::class.java).get().single()
        assertThat(feeds["enforced"]).isEqualTo(true)
        assertThat(feeds["doors"] as List<*>).contains("Query.feedSources", "Mutation.addFeedSource")
        assertThat(feeds["tools"] as List<*>).contains("orknux_feeds", "orknux_feed_items")
        assertThat(feeds["jobs"] as List<*>).containsExactly("feed-fetch")
        assertThat(feeds["setting"]).isEqualTo("modules.explore.feeds.enabled")

        graphQlTester.document("{ modulesSwitchedOff }").execute()
            .path("modulesSwitchedOff").entityList(String::class.java).hasSize(0)
    }

    @Test
    fun `a page switched off is audited, listed, and switched back on`() {
        graphQlTester.document("""mutation { setModuleEnabled(id: "explore.feeds", enabled: false) { id enabled } }""").execute()
            .path("setModuleEnabled[?(@.id == 'explore.feeds')].enabled").entityList(Boolean::class.java).containsExactly(false)
        graphQlTester.document("{ modulesSwitchedOff }").execute()
            .path("modulesSwitchedOff").entityList(String::class.java).containsExactly("explore.feeds")

        graphQlTester.document("""mutation { setModuleEnabled(id: "design", enabled: false) { id } }""").execute()
        graphQlTester.document("""mutation { setModuleEnabled(id: "explore.feeds", enabled: true) { id } }""").execute()
        graphQlTester.document("{ modulesSwitchedOff }").execute()
            .path("modulesSwitchedOff").entityList(String::class.java).containsExactly("design")

        assertThat(audit.findAll().map { it.message }).contains(
            "Module Feeds switched off for users",
            "Perspective Design switched off for users",
            "Module Feeds switched on for users",
        )

        graphQlTester.document("""mutation { setModuleEnabled(id: "explore.nothing", enabled: false) { id } }""").execute()
            .errors().expect { it.extensions?.get("code") == "UnknownModule" }.verify()

        graphQlTester.document("mutation { resetModules { id } }").execute()
        graphQlTester.document("{ modulesSwitchedOff }").execute()
            .path("modulesSwitchedOff").entityList(String::class.java).hasSize(0)
        assertThat(audit.findAll().map { it.message }).contains("Every module switched back on for users")
    }

    @Test
    @WithMockUser(username = "bob", roles = [ROLE_AUTHORITY])
    fun `nobody but an administrator switches anything, but anybody may ask what is off`() {
        graphQlTester.document("""mutation { setModuleEnabled(id: "explore.feeds", enabled: false) { id } }""").execute()
            .errors().expect { it.message?.contains("denied", ignoreCase = true) == true || it.errorType.toString() == "FORBIDDEN" }.verify()
        graphQlTester.document("{ modulesSwitchedOff }").execute()
            .path("modulesSwitchedOff").entityList(String::class.java).hasSize(0)
    }

    @Test
    @WithMockUser(username = "bob", roles = [ROLE_AUTHORITY])
    fun `an enforced module's doors refuse somebody who is not an administrator while it is off`() {
        graphQlTester.document("query(\$w: ID!) { feedSources(workspaceId: \$w) { id } }").variable("w", workspaceId).execute()
            .path("feedSources").entityList(Any::class.java).hasSize(0)

        switches.set("explore.feeds", false, "alice")
        graphQlTester.document("query(\$w: ID!) { feedSources(workspaceId: \$w) { id } }").variable("w", workspaceId).execute()
            .errors().expect {
                it.extensions?.get("code") == "ModuleSwitchedOff" &&
                    (it.extensions?.get("arguments") as? Map<*, *>)?.get("module") == "Feeds" &&
                    it.message == "Feeds is switched off by your administrator"
            }.verify()

        // A perspective takes its pages with it.
        graphQlTester.document("query(\$w: ID!) { documents(workspaceId: \$w) { id } }").variable("w", workspaceId).execute()
            .path("documents").entityList(Any::class.java).hasSize(0)
        switches.set("design", false, "alice")
        graphQlTester.document("query(\$w: ID!) { documents(workspaceId: \$w) { id } }").variable("w", workspaceId).execute()
            .errors().expect { it.extensions?.get("code") == "ModuleSwitchedOff" }.verify()
    }

    @Test
    fun `an administrator still opens a switched-off module's doors, to check it`() {
        switches.set("explore.feeds", false, "alice")
        graphQlTester.document("query(\$w: ID!) { feedSources(workspaceId: \$w) { id } }").variable("w", workspaceId).execute()
            .path("feedSources").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `a switched-off module's tools are not offered, and refuse in words if called`() {
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        assertThat(tools.specs(scope).map { it.name }).contains("orknux_feeds", "orknux_documents", "orknux_start_research")

        switches.set("explore.feeds", false, "alice")
        switches.set("explore.research", false, "alice")
        val offered = tools.specs(scope).map { it.name }
        assertThat(offered).doesNotContain("orknux_feeds", "orknux_feed_items", "orknux_start_research", "orknux_research")
            .contains("orknux_documents", "orknux_workflows")
        assertThat(tools.run(scope, "orknux_feeds", "{}")).contains("Feeds is switched off by the administrator")
    }

    @Test
    fun `the chat switch is the Chat perspective's`() {
        graphQlTester.document("mutation { setChatEnabled(enabled: false) { chatEnabled } }").execute()
            .path("setChatEnabled.chatEnabled").entity(Boolean::class.java).isEqualTo(false)
        assertThat(switches.off()).contains("chat")
        assertThat(audit.findAll().map { it.message }).contains("Perspective Chat switched off for users")

        graphQlTester.document("""mutation { setModuleEnabled(id: "chat", enabled: true) { id } }""").execute()
        assertThat(settings.chatEnabled()).isTrue()

        // The Chats page alone is chat switched off too, for what asks the old question.
        switches.set("chat.chats", false, "alice")
        assertThat(settings.chatEnabled()).isFalse()
    }

    @Test
    fun `V741 carries a chat switched off before it to the Chat perspective's switch`() {
        rows.save(InstallationSetting(name = "chat.enabled", value = "false", lastModifiedBy = "alice"))
        val file = if (isSqlite(jdbc.dataSource?.let { jdbcUrlOf(it) })) {
            "db/migration/sqlite/V420__chat_switch_is_a_module_switch.sql"
        } else {
            "db/migration/postgresql/V741__chat_switch_is_a_module_switch.sql"
        }
        ClassPathResource(file).inputStream.reader().readText()
            .lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            .split(";").map { it.trim() }.filter { it.isNotEmpty() }
            .forEach { jdbc.execute(it) }

        assertThat(rows.findById("chat.enabled")).isEmpty
        assertThat(rows.findById("modules.chat.enabled").map { it.value }).contains("false")
        assertThat(settings.chatEnabled()).isFalse()
        assertThat(switches.off()).contains("chat")
    }

    companion object {
        const val ROLE = "modulereaders"
        const val ROLE_AUTHORITY = "MODULEREADERS"
    }
}
