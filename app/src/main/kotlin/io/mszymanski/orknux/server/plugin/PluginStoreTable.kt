package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.workflow.script.PluginStore
import io.mszymanski.orknux.workflow.script.SessionOrigins
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.Serializable
import java.time.OffsetDateTime

@Embeddable
data class PluginStoreId(
    @Column(name = "plugin_key", nullable = false, length = 120)
    val pluginKey: String = "",
    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long = 0,
    @Column(name = "store_key", nullable = false, length = 400)
    val key: String = "",
) : Serializable

/** One value a plugin keeps, in one workspace. */
@Entity
@Table(name = "plugin_store")
class PluginStoreEntry(
    @EmbeddedId
    val id: PluginStoreId = PluginStoreId(),
    @Column(nullable = false, columnDefinition = "TEXT")
    var value: String = "null",
    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
)

interface PluginStoreRepository : JpaRepository<PluginStoreEntry, PluginStoreId> {
    fun countByIdPluginKeyAndIdWorkspaceId(pluginKey: String, workspaceId: Long): Long
    fun findByIdPluginKeyAndIdWorkspaceIdAndIdKeyStartingWithOrderByIdKeyAsc(
        pluginKey: String,
        workspaceId: Long,
        prefix: String,
        page: org.springframework.data.domain.Pageable,
    ): List<PluginStoreEntry>
    fun deleteByIdPluginKey(pluginKey: String)
}

/**
 * `orknux.store`: a plugin's own data, one space per plugin per workspace.
 * Values are JSON, at most [MOST_VALUE] characters each and [MOST_KEYS] keys a
 * space, so a plugin's memory is bounded by something other than its manners.
 */
@Component
class PluginStoreTable(
    private val entries: PluginStoreRepository,
    private val mapper: ObjectMapper,
) : PluginStore {

    @Transactional
    override fun act(owner: String, workspaceId: Long, request: String): String {
        val asked = runCatching { mapper.readTree(request) }.getOrNull() ?: return refuse("the request is not JSON")
        val op = asked.path("op").asString("")
        val key = asked.path("key").asString("")
        return when (op) {
            "get" -> checkedKey(key) ?: mapper.writeValueAsString(
                mapOf("value" to entries.findByIdOrNull(PluginStoreId(owner, workspaceId, key))?.let { mapper.readTree(it.value) }),
            )
            "put" -> checkedKey(key) ?: put(owner, workspaceId, key, asked.path("value"))
            "delete" -> checkedKey(key) ?: run {
                entries.findByIdOrNull(PluginStoreId(owner, workspaceId, key))?.let(entries::delete)
                OK
            }
            "list" -> {
                val limit = asked.path("limit").asInt(100).coerceIn(1, MOST_LISTED)
                val found = entries.findByIdPluginKeyAndIdWorkspaceIdAndIdKeyStartingWithOrderByIdKeyAsc(
                    owner, workspaceId, asked.path("prefix").asString(""), org.springframework.data.domain.PageRequest.of(0, limit),
                )
                mapper.writeValueAsString(mapOf("entries" to found.map { mapOf("key" to it.id.key, "value" to mapper.readTree(it.value)) }))
            }
            else -> refuse("there is no store operation \"$op\": get, put, delete or list")
        }
    }

    private fun put(owner: String, workspaceId: Long, key: String, value: JsonNode): String {
        val text = mapper.writeValueAsString(value)
        if (text.length > MOST_VALUE) return refuse("a value is at most $MOST_VALUE characters as JSON, and this one is ${text.length}")
        val id = PluginStoreId(owner, workspaceId, key)
        val held = entries.findByIdOrNull(id)
        if (held == null && entries.countByIdPluginKeyAndIdWorkspaceId(owner, workspaceId) >= MOST_KEYS) {
            return refuse("this plugin keeps $MOST_KEYS keys in this workspace already; delete some first")
        }
        val entry = held ?: PluginStoreEntry(id)
        entry.value = text
        entry.updatedAt = OffsetDateTime.now()
        entries.save(entry)
        return OK
    }

    private fun checkedKey(key: String): String? = when {
        key.isEmpty() -> refuse("a key has to be given")
        key.length > MOST_KEY -> refuse("a key is at most $MOST_KEY characters")
        else -> null
    }

    private fun refuse(why: String) = mapper.writeValueAsString(mapOf("error" to why))

    companion object {
        const val MOST_KEY = 400
        const val MOST_VALUE = 65_536
        const val MOST_KEYS = 10_000L
        const val MOST_LISTED = 500
        private const val OK = """{"ok":true}"""
    }
}

/**
 * `orknux.session.origin()`: the Slack thread a Slack-started conversation
 * answers in - its own, or the one the conversation that asked it answers in.
 * Read off what the step recorded ([io.mszymanski.orknux.server.device.SlackRequesters]).
 */
@Component
class SlackSessionOrigins(
    private val sessions: LlmSessionRepository,
    private val requesters: io.mszymanski.orknux.server.device.SessionSlackRequesterRepository,
    private val mapper: ObjectMapper,
) : SessionOrigins {

    @Transactional(readOnly = true)
    override fun of(sessionId: Long): String? {
        var at: Long? = sessionId
        repeat(8) {
            val here = at ?: return null
            requesters.findByIdOrNull(here)?.let { row ->
                return mapper.writeValueAsString(
                    mapOf(
                        "source" to "slack",
                        "connection" to row.connectionId,
                        "channel" to row.channel,
                        "threadTs" to row.threadTs,
                        "user" to row.slackUserId,
                        "direct" to row.direct,
                    ),
                )
            }
            at = sessions.findByIdOrNull(here)?.parentSessionId
        }
        return null
    }
}
