package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** One plugin in one workspace, and the required parameters it would run without there. Names only, never a value. */
data class PluginParameterGap(
    val plugin: String,
    val pluginName: String,
    val workspaceId: Long,
    val workspace: String,
    val missing: List<String>,
)

/**
 * Which workspaces leave a plugin's required parameters unset, across the
 * installation: every enabled plugin in every workspace, read with the same
 * rule a workspace's Plugins page uses ([PluginParameters.missingFor]) - a
 * value, a variable that still holds one, or a connection the plugin can
 * reach on its own. An enabled plugin is offered in every workspace, so a
 * gap anywhere is a tool that answers "not configured" there.
 *
 * Read by the health report and by an admin workspace's `admin_plugins`,
 * which could list what the plugins declare but not which workspace had not
 * given it: the question "which workspaces are missing plugin parameters"
 * had no answer anywhere an agent or an administrator could read.
 */
@Service
class PluginParameterGaps(
    private val plugins: PluginRepository,
    private val workspaces: WorkspaceRepository,
    private val parameters: PluginParameters,
) {
    @Transactional(readOnly = true)
    fun all(): List<PluginParameterGap> {
        val everywhere = workspaces.findAll().sortedBy { it.name.lowercase() }
        return plugins.findAllByOrderByNameAsc().filter { it.enabled }.flatMap { plugin ->
            everywhere.mapNotNull { workspace ->
                val id = requireNotNull(workspace.id)
                parameters.missingFor(plugin, id).takeIf { it.isNotEmpty() }
                    ?.let { PluginParameterGap(plugin.key, plugin.name, id, workspace.name, it) }
            }
        }
    }
}
