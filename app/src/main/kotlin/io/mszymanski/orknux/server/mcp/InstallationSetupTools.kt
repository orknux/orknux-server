package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * The plugins and libraries a workspace's work stands on, read and installed
 * through the `orknux_*` tools - the half of copying a workspace to another
 * server that belongs to the installation rather than to the workspace.
 *
 * A plugin and a library are installation-wide, so installing one is an
 * administrator's, as it is on Admin -> Plugins and Admin -> Libraries: each
 * install goes through that page's own controller, whose `requireAdmin` is
 * the check and whose audit entry is the record. A conversation that is not an
 * administrator's is refused there, in words. Reading what is installed is
 * anybody's who may see the workspace, as the workspace's Plugins page and the
 * function editor's library picker are.
 *
 * A plugin is installed from the marketplace this server already uses, by its
 * key: what was loaded from a file has no key to install by there, and says so.
 * Its permissions are agreed the way the page agrees them - the first call
 * answers what it asks for, and only a call naming them in `accept` installs
 * it. That agreement is a person's, which the tool's description says.
 *
 * What a plugin is told in this workspace - its parameters - is the
 * workspace's, and is read and set here too, by name: a connection parameter
 * by the connection's name, a secret one never answered back.
 */
@Service
class InstallationSetupTools(
    /** Admin -> Plugins' marketplace install. Lazy: it is a controller. */
    @param:Lazy private val marketplaceApi: io.mszymanski.orknux.server.plugin.MarketplaceAPI,
    /** The workspace's Plugins page: its list and its parameters. Lazy: it is a controller. */
    @param:Lazy private val workspacePluginApi: io.mszymanski.orknux.server.plugin.WorkspacePluginAPI,
    /** Admin -> Libraries' install from the registry, and the function editor's picker. Lazy: it is a controller. */
    @param:Lazy private val libraryApi: io.mszymanski.orknux.server.library.ScriptLibraryAPI,
    private val marketplace: io.mszymanski.orknux.server.plugin.Marketplace,
    private val plugins: PluginRepository,
    private val connections: WorkspaceConnectionService,
    private val setup: WorkspaceSetupTools,
    private val access: WorkspaceAccess,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
) {

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = PLUGINS,
                description = "The plugins installed on this server, each with its version, whether it came from the " +
                    "marketplace (and so can be installed elsewhere with $INSTALL_PLUGIN by its key), whether it is on, " +
                    "and what this workspace has told it: its parameters, under the names $SET_PLUGIN_PARAMETER takes. " +
                    "A secret parameter is never answered - `valueSet` says whether one is kept.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = LIBRARIES,
                description = "The JavaScript libraries installed on this server, which functions import: each with " +
                    "`spec` - package@version - where it came from the registry, which is what $INSTALL_LIBRARY takes.",
                parameters = emptyList(),
            ),
        )
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = INSTALL_PLUGIN,
                    description = "Installs a plugin from the marketplace, or updates one, as Admin -> Plugins does - for " +
                        "the whole server, so only an administrator may. The first call answers what the plugin asks to " +
                        "be allowed; it is installed only when called again with `accept` naming exactly that, which is " +
                        "the person's agreement to give, not yours - ask them first.",
                    parameters = listOf(
                        ToolParameterSpec("plugin", "Its key in the marketplace, as $PLUGINS answers it: slack, github.", required = true),
                        ToolParameterSpec(
                            "version",
                            "The version wanted. The marketplace installs its current release; a different one is refused, saying which is current.",
                            required = false,
                        ),
                        ToolParameterSpec("accept", "What the person agreed to, exactly as the first call's `accept` answered it.", required = false),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = INSTALL_LIBRARY,
                    description = "Installs a JavaScript library from the npm registry for the whole server, as Admin -> " +
                        "Libraries does - so only an administrator may. A package that is more than one file is answered " +
                        "with what would be bundled, and installed only when called again with `bundle` true.",
                    parameters = listOf(
                        ToolParameterSpec("spec", "The package and its exact version: date-fns@3.6.0, as $LIBRARIES answers it.", required = true),
                        ToolParameterSpec("bundle", "Whether a package of several files may be bundled into one.", required = false, schema = mapOf("type" to "boolean")),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = SET_PLUGIN_PARAMETER,
                    description = "Tells a plugin one of its parameters in this workspace, as the workspace's Plugins page " +
                        "does: a value, or a workspace secret to read it from. A connection parameter takes the " +
                        "connection's name; a secret one is stored and never answered back.",
                    parameters = listOf(
                        ToolParameterSpec("plugin", "The plugin: its key or name, from $PLUGINS.", required = true),
                        ToolParameterSpec("name", "The parameter, as the plugin declares it.", required = true),
                        ToolParameterSpec("value", "What it is set to; for a connection parameter, the connection's name.", required = false),
                        ToolParameterSpec("variable", "A workspace variable to read it from instead, as Catalog/Name, a name, or an id.", required = false),
                    ),
                ),
            )
        }
    }

    fun handles(name: String): Boolean = name in NAMES

    /** One call, answered as JSON; a refusal is thrown and said by [OrknuxTools]. Run inside the scope's workspace. */
    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        return when (name) {
            PLUGINS -> pluginList(scope)
            LIBRARIES -> libraryList(scope)
            INSTALL_PLUGIN -> installPlugin(node)
            INSTALL_LIBRARY -> installLibrary(node)
            SET_PLUGIN_PARAMETER -> setParameter(scope, node)
            else -> refuse("There is no tool called $name")
        }
    }

    private fun pluginList(scope: OrknuxScope): String {
        val held = workspacePluginApi.workspacePlugins(scope.workspaceId)
        val named = setup.variableNames(scope.workspaceId)
        val connectionNames = connections.workspaceConnections(scope.workspaceId).associate { it.id.toString() to it.name }
        return mapper.writeValueAsString(
            mapOf(
                "plugins" to held.map { workspace ->
                    val plugin = workspace.plugin
                    mapOf(
                        "key" to plugin.key,
                        "name" to plugin.name,
                        "version" to (plugin.marketplaceVersion ?: plugin.version),
                        // Installable elsewhere by its key; one loaded from a file has to be loaded from that file again.
                        "fromMarketplace" to (plugin.marketplaceKey != null),
                        "enabled" to plugin.enabled,
                        "parameters" to workspace.parameters.map { parameter ->
                            buildMap<String, Any?> {
                                put("name", parameter.name)
                                put("type", parameter.type)
                                put("required", parameter.required)
                                put("secret", parameter.secret)
                                when {
                                    parameter.variableId != null -> put("variable", named[parameter.variableId.toLongOrNull()])
                                    // Set, and not what it is set to: it was written, and is not read back.
                                    parameter.secret -> put("valueSet", parameter.secretSet)
                                    parameter.connectionType != null -> put("value", parameter.literal?.let { connectionNames[it] ?: it })
                                    else -> put("value", parameter.literal)
                                }
                            }
                        },
                        "missing" to workspace.missing,
                    )
                },
                "url" to link("/workspace/${scope.workspaceId}/plugins"),
            ),
        )
    }

    private fun libraryList(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "libraries" to libraryApi.workspaceLibraries(scope.workspaceId).map { library ->
                mapOf(
                    "key" to library.key,
                    "name" to library.name,
                    // What the install takes; an uploaded file has none, and is uploaded again on the other server.
                    "spec" to library.registry?.let { "${it.packageName}@${it.version}" },
                    "bundled" to (library.bundledFrom != null),
                    "sha256" to library.sha256,
                )
            },
        ),
    )

    private fun installPlugin(node: JsonNode): String {
        // Asked before the marketplace is, so nobody but an administrator has this server call it on their behalf.
        access.requireAdmin()
        val key = said(node, "plugin") ?: return refuse("Which plugin? Give its key in the marketplace.")
        said(node, "version")?.let { wanted ->
            val offering = marketplace.offering(key) ?: return refuse("The marketplace offers no plugin called $key")
            if (offering.version != wanted) {
                return refuse(
                    "The marketplace's current release of $key is ${offering.version}, and that is the one it installs; " +
                        "$wanted cannot be installed from it here. Install ${offering.version}, or load $wanted from its file on Admin -> Plugins.",
                )
            }
        }
        val answered = marketplaceApi.installMarketplacePlugin(key, said(node, "accept"))
        val installed = answered.plugin
            ?: return mapper.writeValueAsString(
                mapOf(
                    "installed" to false,
                    "permissions" to answered.needsPermissions.map { mapOf("name" to it.name, "allows" to it.summary) },
                    "capabilities" to answered.needsCapabilities.map { mapOf("name" to it.name, "allows" to it.summary) },
                    "libraries" to answered.needsLibraries,
                    // Exactly what a second call takes, once the person has agreed to it.
                    "accept" to (answered.needsPermissions.map { it.name } + answered.needsCapabilities.map { it.name } + answered.needsLibraries).joinToString(","),
                    "note" to (answered.message ?: "It asks to be allowed these.") +
                        " Ask the person whether they agree; if they do, call $INSTALL_PLUGIN again with this `accept`.",
                ),
            )
        return mapper.writeValueAsString(
            mapOf(
                "installed" to installed.key,
                "name" to installed.name,
                "version" to (installed.marketplaceVersion ?: installed.version),
                "enabled" to installed.enabled,
                "parameters" to installed.declaredParameters.map { mapOf("name" to it.name, "required" to it.required, "secret" to it.secret) },
                "url" to link("/admin/plugins"),
            ),
        )
    }

    private fun installLibrary(node: JsonNode): String {
        val spec = said(node, "spec") ?: return refuse("Which package? Give it as package@version.")
        val bundle = node.get("bundle")?.let { if (it.isBoolean) it.booleanValue() else said(node, "bundle")?.toBooleanStrictOrNull() }
        val answered = libraryApi.installScriptLibrary(spec, bundle)
        val installed = answered.installed
            ?: return mapper.writeValueAsString(
                mapOf(
                    "installed" to false,
                    "why" to answered.proposed?.why,
                    "files" to answered.proposed?.files,
                    "packages" to answered.proposed?.parts?.map { listOfNotNull(it.name, it.version).joinToString("@") },
                    "note" to "It is more than one file. Ask the person whether it may be bundled into one; if so, call $INSTALL_LIBRARY again with bundle true.",
                ),
            )
        return mapper.writeValueAsString(
            mapOf(
                "installed" to installed.key,
                "spec" to installed.registry?.let { "${it.packageName}@${it.version}" },
                "bundled" to (installed.bundledFrom != null),
                "members" to installed.members.map { it.name },
                "url" to link("/admin/libraries"),
            ),
        )
    }

    private fun setParameter(scope: OrknuxScope, node: JsonNode): String {
        val asked = said(node, "plugin") ?: return refuse("Which plugin? Give its key or name, from $PLUGINS.")
        val plugin = plugins.findByKey(asked) ?: plugins.findAllByOrderByNameAsc().firstOrNull { it.name.equals(asked, ignoreCase = true) }
            ?: return refuse("There is no plugin called $asked on this server - $PLUGINS lists them")
        val name = said(node, "name") ?: return refuse("Which parameter? Give its name.")
        val variable = said(node, "variable")?.let { setup.variableId(scope.workspaceId, it) }
        val declared = workspacePluginApi.workspacePlugins(scope.workspaceId).firstOrNull { it.plugin.key == plugin.key }
            ?.parameters?.firstOrNull { it.name == name }
        val value = said(node, "value")?.let { given ->
            if (declared?.connectionType == null) {
                given
            } else {
                // A connection parameter holds the connection's id, which means nothing on another server; its name does.
                val held = connections.workspaceConnections(scope.workspaceId)
                (held.firstOrNull { it.name.equals(given, ignoreCase = true) } ?: held.firstOrNull { it.id.toString() == given })?.id?.toString()
                    ?: return refuse("There is no connection called $given in this workspace")
            }
        }
        val set = workspacePluginApi.setPluginParameter(scope.workspaceId, requireNotNull(plugin.id), name, value, variable)
        val now = set.parameters.firstOrNull { it.name == name }
        return mapper.writeValueAsString(
            mapOf(
                "plugin" to plugin.key,
                "parameter" to name,
                "set" to (now?.literal != null || now?.secretSet == true || now?.variableId != null),
                "missing" to set.missing,
                "url" to link("/workspace/${scope.workspaceId}/plugins"),
            ),
        )
    }

    private fun said(node: JsonNode, name: String): String? = node.get(name)?.takeUnless { it.isNull }?.let {
        if (it.isString) it.stringValue().trim().ifEmpty { null } else if (it.isNumber || it.isBoolean) it.asString() else null
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    companion object {
        const val PLUGINS = "orknux_plugins"
        const val LIBRARIES = "orknux_libraries"
        /** Installs a plugin for the whole server; starts hidden on every agent. */
        const val INSTALL_PLUGIN = "orknux_install_plugin"
        /** Installs a library for the whole server; starts hidden on every agent. */
        const val INSTALL_LIBRARY = "orknux_install_library"
        const val SET_PLUGIN_PARAMETER = "orknux_set_plugin_parameter"

        private val WRITES = setOf(INSTALL_PLUGIN, INSTALL_LIBRARY, SET_PLUGIN_PARAMETER)
        val NAMES = setOf(PLUGINS, LIBRARIES) + WRITES
    }
}
