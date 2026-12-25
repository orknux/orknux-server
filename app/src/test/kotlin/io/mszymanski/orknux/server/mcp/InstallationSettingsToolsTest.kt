package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Installation-wide Admin Settings read and updated via `orknux_settings` and
 * `orknux_set_settings` (#131): offered only to administrators, non-admins refused,
 * changes validated and audited identically to the Admin Settings page.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class InstallationSettingsToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val settings: InstallationSettings,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private val made = mutableListOf<Long>()
    private val originalAnswerLimit = settings.modelAnswerLimitMinutes()
    private val originalStepTimeout = settings.workflowStepTimeoutSeconds().toInt()
    private val originalStepHeartbeat = settings.workflowStepHeartbeatSeconds().toInt()

    @AfterEach
    fun clear() {
        settings.setModelAnswerLimitMinutes(originalAnswerLimit, "test-cleanup")
        settings.setWorkflowStepTimeoutSeconds(originalStepTimeout.toLong(), "test-cleanup")
        settings.setWorkflowStepHeartbeatSeconds(originalStepHeartbeat.toLong(), "test-cleanup")
        workspaces.deleteAllById(made)
    }

    private fun workspace(): Long =
        requireNotNull(workspaces.save(Workspace(name = "settings-mcp-${System.nanoTime()}")).id).also { made += it }

    private fun call(
        workspaceId: Long,
        name: String,
        arguments: Map<String, Any?> = emptyMap(),
        write: Boolean = true,
    ): JsonNode = mapper.readTree(
        tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = write), name, mapper.writeValueAsString(arguments)),
    )

    @Test
    fun `administrator reads and updates model answer limit, step timeout, and heartbeat with audit entries`() {
        val ws = workspace()
        val offered = tools.specs(OrknuxScope(workspaceId = ws, mayWrite = true)).map { it.name }
        assertThat(offered).contains(InstallationSettingsTools.SETTINGS, InstallationSettingsTools.SET_SETTINGS)
        assertThat(OrknuxTools.STARTS_HIDDEN).contains(InstallationSettingsTools.SET_SETTINGS)

        val beforeAuditCount = audit.count()
        val updated = call(
            ws,
            InstallationSettingsTools.SET_SETTINGS,
            mapOf(
                "settings" to mapOf(
                    "modelAnswerLimitMinutes" to 10,
                    "workflowStepTimeoutSeconds" to 900,
                    "workflowStepHeartbeatSeconds" to 45,
                ),
            ),
        )
        assertThat(updated.has("error")).describedAs(updated.toString()).isFalse()
        assertThat(updated.path("updated").values().map { it.asString() })
            .containsExactly("modelAnswerLimitMinutes", "workflowStepTimeoutSeconds", "workflowStepHeartbeatSeconds")

        val readBack = call(ws, InstallationSettingsTools.SETTINGS)
        assertThat(readBack.path("settings").path("modelAnswerLimitMinutes").asInt()).isEqualTo(10)
        assertThat(readBack.path("settings").path("workflowStepTimeoutSeconds").asInt()).isEqualTo(900)
        assertThat(readBack.path("settings").path("workflowStepHeartbeatSeconds").asInt()).isEqualTo(45)
        assertThat(readBack.path("url").asString()).endsWith("/admin/settings")

        assertThat(audit.count()).isGreaterThanOrEqualTo(beforeAuditCount + 3)
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("10") }
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `non-administrator is neither offered nor allowed to call orknux_settings or orknux_set_settings`() {
        val ws = workspace()
        val offered = tools.specs(OrknuxScope(workspaceId = ws, mayWrite = true)).map { it.name }
        assertThat(offered).doesNotContain(InstallationSettingsTools.SETTINGS, InstallationSettingsTools.SET_SETTINGS)

        for ((name, args) in listOf(
            InstallationSettingsTools.SETTINGS to emptyMap(),
            InstallationSettingsTools.SET_SETTINGS to mapOf("settings" to mapOf("modelAnswerLimitMinutes" to 10)),
        )) {
            val res = call(ws, name, args)
            assertThat(res.path("error").asString()).describedAs(name).contains("requires the administrator role")
        }
        assertThat(settings.modelAnswerLimitMinutes()).isEqualTo(originalAnswerLimit)
    }

    @Test
    fun `read-only scope hides and refuses orknux_set_settings and unknown keys are rejected without partial writes`() {
        val ws = workspace()
        val offered = tools.specs(OrknuxScope(workspaceId = ws, mayWrite = false)).map { it.name }
        assertThat(offered).contains(InstallationSettingsTools.SETTINGS).doesNotContain(InstallationSettingsTools.SET_SETTINGS)

        val readOnlyRes = call(
            ws,
            InstallationSettingsTools.SET_SETTINGS,
            mapOf("settings" to mapOf("modelAnswerLimitMinutes" to 12)),
            write = false,
        )
        assertThat(readOnlyRes.path("error").asString()).contains("may read what is here, but not change it")

        val badKeyRes = call(
            ws,
            InstallationSettingsTools.SET_SETTINGS,
            mapOf("settings" to mapOf("modelAnswerLimitMinutes" to 12, "notARealSetting" to 1)),
        )
        assertThat(badKeyRes.path("error").asString()).contains("notARealSetting")
        // Atomic pre-validation: the earlier valid key was NOT applied when another key was unknown.
        assertThat(settings.modelAnswerLimitMinutes()).isEqualTo(originalAnswerLimit)
    }

    @Test
    fun `range validation failure on a later setting rolls back earlier settings and audit entries atomically`() {
        val ws = workspace()
        val beforeAuditCount = audit.count()

        val res = call(
            ws,
            InstallationSettingsTools.SET_SETTINGS,
            mapOf(
                "settings" to linkedMapOf(
                    "modelAnswerLimitMinutes" to 10,
                    "workflowStepHeartbeatSeconds" to -1,
                ),
            ),
        )
        assertThat(res.has("error")).describedAs(res.toString()).isTrue()
        assertThat(settings.modelAnswerLimitMinutes()).isEqualTo(originalAnswerLimit)
        assertThat(settings.workflowStepHeartbeatSeconds().toInt()).isEqualTo(originalStepHeartbeat)
        assertThat(audit.count()).isEqualTo(beforeAuditCount)
    }
}
