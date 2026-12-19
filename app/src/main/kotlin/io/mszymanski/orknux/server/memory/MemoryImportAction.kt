package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.plugin.PluginActionParamView
import io.mszymanski.orknux.server.plugin.PluginActionView
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode

/**
 * "Sync a memory catalog from a file", the workflow action Orknux itself
 * brings: a .zip or .csv in, the catalog brought in step with it, the counts
 * out. Offered beside the plugins' actions, under Orknux, and run by
 * [MemoryImport] - the same reader and writer the Memory page's Import uses.
 *
 * What it writes is by `workflow`, audited so, and it never reaches a
 * person's private catalog.
 */
@Component
class MemoryImportAction(private val imports: MemoryImport) {

    /** What the action failed on, said in the run's log; nothing was written. */
    class Refused(val why: String) : RuntimeException(why)

    fun run(workspaceId: Long, handed: JsonNode): Map<String, Any> {
        val catalog = handed.get(CATALOG)?.takeIf { !it.isNull }?.asString()?.trim()?.takeIf { it.isNotEmpty() }
        val file = handed.get(FILE)?.takeIf { !it.isNull }?.let { if (it.isString) it.asString() else it.toString() }
            ?.takeIf { it.isNotBlank() } ?: throw Refused("was handed no file to import")
        val prune = handed.get(PRUNE)?.let { it.asBoolean() || it.asString() == "true" } == true
        return try {
            val done = imports.import(workspaceId, catalog, MemoryImport.bytesOf(file), prune, person = null)
            mapOf("catalog" to done.catalog, "created" to done.created, "updated" to done.updated, "unchanged" to done.unchanged, "removed" to done.removed)
        } catch (refused: MemoryImportRefusedException) {
            throw Refused(refused.message.orEmpty())
        }
    }

    companion object {
        const val NAME = "memoryCatalogSync"
        const val CATALOG = "catalog"
        const val FILE = "file"
        const val PRUNE = "prune"

        val DECLARED = PluginActionView(
            pluginKey = "orknux",
            pluginName = "Orknux",
            name = NAME,
            label = "Sync a memory catalog from a file",
            description = "Brings a memory catalog in step with a .zip or .csv in the shape the Memory page exports: adds new memories, updates changed ones and, with prune, deletes the ones the file no longer holds.",
            parameters = listOf(
                PluginActionParamView(CATALOG, "STRING", false, "The catalog's name; made if there is none. Optional when the file holds one catalog and says which."),
                PluginActionParamView(FILE, "STRING", true, "The file: CSV text as it is, or a .zip or .csv as base64 or a data: address."),
                PluginActionParamView(PRUNE, "BOOLEAN", false, "Delete the memories the file does not hold."),
            ),
            outputs = listOf(
                PluginActionParamView("catalog", "STRING", false, "The catalog written."),
                PluginActionParamView("created", "NUMBER", false, "Memories added."),
                PluginActionParamView("updated", "NUMBER", false, "Memories whose text changed."),
                PluginActionParamView("unchanged", "NUMBER", false, "Memories already as the file says."),
                PluginActionParamView("removed", "NUMBER", false, "Memories deleted by prune."),
            ),
        )
    }
}
