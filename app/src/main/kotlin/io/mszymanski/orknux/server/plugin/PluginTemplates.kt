package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.transfer.ComponentImporter
import io.mszymanski.orknux.server.transfer.ComponentTemplate
import io.mszymanski.orknux.server.transfer.ComponentTemplateRepository
import io.mszymanski.orknux.workflow.script.DeclaredTemplate
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * The workflow templates a plugin brings, kept as the installation's templates
 * are: a row in `component_template` holding the envelope, marked with the
 * plugin it came from.
 *
 * Rows rather than a column on the plugin, so a plugin's template is listed,
 * previewed and used by exactly the code an administrator's is - there is one
 * Use template, not two that agree today. What differs is who owns the row: it
 * is written when the plugin is loaded, replaced whole when it is loaded again,
 * and goes with it through the cascade.
 *
 * A template's envelope is read here, by the same importer that will one day
 * unpack it, before the plugin is kept: a plugin whose template could never be
 * used is refused at the load, where its author is looking, rather than at a
 * Use button somebody presses months later.
 */
@Component
class PluginTemplates(
    private val templates: ComponentTemplateRepository,
    private val importer: ComponentImporter,
) {

    /** What a load may keep: names that are names, each once, and envelopes this installation reads. */
    fun validated(declared: List<DeclaredTemplate>): List<DeclaredTemplate> {
        val names = mutableSetOf<String>()
        return declared.map { one ->
            val name = one.name.trim()
            if (name.isEmpty() || name.length > MOST_NAME) {
                throw PluginDeclarationInvalidException("\"${one.name}\" is not a usable template name; one is 1 to $MOST_NAME characters")
            }
            if (!names.add(name.lowercase())) throw PluginDeclarationInvalidException("it declares the template $name more than once")
            runCatching { importer.describe(one.envelope) }.onFailure {
                throw PluginDeclarationInvalidException("the template $name cannot be used: ${it.message}")
            }
            one.copy(name = name, description = one.description?.trim()?.take(MOST_DESCRIPTION)?.ifEmpty { null })
        }
    }

    /**
     * Replaces the plugin's templates with [declared].
     *
     * A name somebody else's template already has is not taken from them: the
     * plugin's is called "Name (Plugin)" instead, which says where it came from
     * in the one place a person looks.
     */
    fun sync(plugin: Plugin, declared: List<DeclaredTemplate>, by: String) {
        val pluginId = requireNotNull(plugin.id)
        val held = templates.findAllByPluginId(pluginId)
        templates.deleteAll(held)
        // Out before the new ones go in, or a re-upload's same name trips the unique key in one flush.
        templates.flush()
        val now = OffsetDateTime.now()
        declared.forEach { one ->
            templates.save(
                ComponentTemplate(
                    name = freeName(one.name, plugin.name),
                    description = one.description,
                    envelope = one.envelope,
                    createdAt = now,
                    createdBy = by,
                    lastModifiedAt = now,
                    lastModifiedBy = by,
                    pluginId = pluginId,
                ),
            )
        }
    }

    private fun freeName(wanted: String, plugin: String): String {
        if (templates.findByNameIgnoreCase(wanted) == null) return wanted
        val marked = "$wanted ($plugin)".take(MOST_NAME)
        if (templates.findByNameIgnoreCase(marked) == null) return marked
        return (2..99).map { "$wanted ($plugin $it)".take(MOST_NAME) }.first { templates.findByNameIgnoreCase(it) == null }
    }

    private companion object {
        /** The template table's own limits. */
        const val MOST_NAME = 120
        const val MOST_DESCRIPTION = 1000
    }
}
