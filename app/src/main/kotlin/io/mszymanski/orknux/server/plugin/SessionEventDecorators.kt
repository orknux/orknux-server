package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.action.ScriptTimeouts
import io.mszymanski.orknux.server.llm.LlmSessionEventView
import io.mszymanski.orknux.workflow.script.PluginRunner
import io.mszymanski.orknux.workflow.script.ScriptResult
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Plugins' `sessionEvent` decorators, run over a page of a session's transcript
 * on its way to the page.
 *
 * Presentation only: what is stored, searched and handed to a model is the
 * line as it was written, and a decorator changes only the `actor`, `content`
 * or `result` drawn - the line says which plugin changed it, in `decoratedBy`.
 * The Slack plugin's turns a Slack member's id into "Name (U0123…)", as the
 * usage report already names them.
 *
 * A page is read every second while somebody watches a session, so each
 * decorator's answer for a line is kept for [KEPT], keyed by the plugin's
 * build and the line's words - a line that changes is asked about again, and
 * so is every line once the plugin is replaced. A decorator that fails or is
 * slow leaves its lines as they were: the transcript is never refused over its
 * decoration.
 */
@Component
class SessionEventDecorators(
    private val plugins: PluginRepository,
    private val declarations: PluginDeclarations,
    private val parameters: PluginParameters,
    private val permissions: PluginPermissions,
    private val capabilities: PluginCapabilities,
    private val sources: PluginSources,
    private val runner: PluginRunner,
    private val timeouts: ScriptTimeouts,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** What a decorator answered for one line: the three fields, each null where it left that one alone. */
    private data class Change(val actor: String?, val content: String?, val result: String?)

    private class Kept(val change: Change?, val at: Instant)

    private val kept = ConcurrentHashMap<String, Kept>()

    fun decorate(workspaceId: Long, events: List<LlmSessionEventView>): List<LlmSessionEventView> {
        if (events.isEmpty()) return events
        var shown = events
        plugins.findAllByOrderByNameAsc().filter { it.enabled }.forEach { plugin ->
            declarations.readDecorators(plugin.declaredDecorators).filter { it.target == TARGET }.forEach { decorator ->
                val build = "${plugin.id}:${plugin.sha256}:${decorator.name}"
                val keys = shown.map { "$build:${it.id}:${(it.actor + '\u0000' + it.content + '\u0000' + it.result).hashCode()}" }
                val now = Instant.now()
                val missing = shown.indices.filter { at -> kept[keys[at]]?.takeIf { it.at.plus(KEPT).isAfter(now) } == null }
                if (missing.isNotEmpty()) {
                    val asked = missing.map { shown[it] }
                    // A decorator that failed is not asked again on every refresh: its lines stay plain for as long as an answer would be kept.
                    val answered = ask(plugin, decorator.name, workspaceId, asked)
                    missing.forEachIndexed { index, at -> kept[keys[at]] = Kept(answered?.getOrNull(index), now) }
                    if (kept.size > MOST_KEPT) kept.entries.removeIf { it.value.at.plus(KEPT).isBefore(now) }
                }
                shown = shown.mapIndexed { at, event ->
                    val change = kept[keys[at]]?.change ?: return@mapIndexed event
                    event.copy(
                        actor = change.actor ?: event.actor,
                        content = change.content ?: event.content,
                        result = change.result ?: event.result,
                        decoratedBy = event.decoratedBy + plugin.name,
                    )
                }
            }
        }
        return shown
    }

    /** One call for the lines not kept; null where the decorator failed, which leaves them as they are. */
    private fun ask(plugin: Plugin, name: String, workspaceId: Long, events: List<LlmSessionEventView>): List<Change?>? {
        val items = events.map { mapOf("id" to it.id, "kind" to it.kind.name, "actor" to it.actor, "content" to it.content, "result" to it.result) }
        val result = runCatching {
            runner.call(
                sources.sourceOf(plugin), name,
                listOf(mapper.writeValueAsString(items), mapper.writeValueAsString(mapOf("workspaceId" to workspaceId, "target" to TARGET))),
                parameters.settingsFor(plugin, workspaceId),
                permissions.grantedTo(plugin), capabilities.grantedTo(plugin),
                on = workspaceId, surface = SURFACE,
                libraries = sources.librariesOf(plugin),
                owner = plugin.key,
                timeoutMillis = minOf(timeouts.forFunction(null, workspaceId) ?: MOST_MILLIS, MOST_MILLIS),
            )
        }.getOrElse { failure ->
            log.warn("Decorator {} of plugin {} could not be run", name, plugin.key, failure)
            return null
        }
        return when (result) {
            is ScriptResult.Returned -> {
                val answer = result.json?.let { runCatching { mapper.readTree(it) }.getOrNull() }
                if (answer == null || !answer.isArray) {
                    log.warn("Decorator {} of plugin {} did not answer with a list", name, plugin.key)
                    return null
                }
                events.indices.map { at ->
                    val one = answer.get(at)?.takeIf { it.isObject } ?: return@map null
                    val text = { field: String -> one.get(field)?.takeIf { it.isTextual }?.asString() }
                    Change(text("actor"), text("content"), text("result")).takeIf { it.actor != null || it.content != null || it.result != null }
                }
            }
            is ScriptResult.Failed -> {
                log.warn("Decorator {} of plugin {} failed: {}", name, plugin.key, result.reason)
                null
            }
        }
    }

    private companion object {
        const val TARGET = "sessionEvent"
        const val SURFACE = "decorators"

        /** How long an answer for a line is used before it is asked again. */
        val KEPT: Duration = Duration.ofMinutes(10)
        const val MOST_KEPT = 20_000

        /** A transcript waits on this at most; a slower decorator leaves its lines as they were. */
        const val MOST_MILLIS = 5_000L
    }
}
