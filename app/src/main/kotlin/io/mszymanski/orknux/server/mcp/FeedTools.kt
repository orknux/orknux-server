package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.feed.FeedItemRepository
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.format.DateTimeFormatter

/**
 * The feeds page, for an agent: which sources the workspace reads, and their
 * latest items - enough to answer "what is new" or to summarise the morning's
 * news. Reading only, and offered to a scope that may not write: adding a
 * source is a person's decision about what the workspace reads, and what a
 * person has read is theirs, not an agent's to mark.
 */
@Service
class FeedTools(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val feeds: io.mszymanski.orknux.server.feed.FeedService,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
) {

    fun specs(): List<ToolSpec> = listOf(
        ToolSpec(
            name = SOURCES,
            description = "The workspace's news feeds (Explore -> Feeds): each source's name, whether it is an RSS feed, a workflow or a web search (with its query), how many items it holds and whether its last read failed.",
            parameters = emptyList(),
        ),
        ToolSpec(
            name = ITEMS,
            description = "The latest items of the workspace's feeds, newest first: source, title, link, date and the feed's own line about each. Read the article itself at its link with whatever web tool you hold.",
            parameters = listOf(
                ToolParameterSpec("source", "A source's name or id, for that source only; every source when absent.", required = false),
                ToolParameterSpec("query", "Words an item must all hold, in any case, in its title, summary, author or article text - the Feeds page's search; every item when absent.", required = false),
                ToolParameterSpec("limit", "How many items; $SOME by default, $MOST at most.", required = false),
            ),
        ),
    )

    fun handles(name: String): Boolean = name in NAMES

    fun run(scope: OrknuxScope, name: String, arguments: String): String = when (name) {
        SOURCES -> list(scope)
        ITEMS -> latest(scope, runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull() ?: mapper.createObjectNode())
        else -> refuse("There is no tool called $name")
    }

    private fun list(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "sources" to sources.findByWorkspaceIdOrderByNameAsc(scope.workspaceId).map { source ->
                mapOf(
                    "id" to source.id,
                    "name" to source.name,
                    "kind" to source.kind.name,
                    "url" to source.url,
                    "query" to source.searchQuery,
                    "items" to items.countBySourceId(requireNotNull(source.id)),
                    "lastRead" to source.lastFetchedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    "lastError" to source.lastError,
                )
            },
            "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
        ),
    )

    private fun latest(scope: OrknuxScope, asked: JsonNode): String {
        val held = sources.findByWorkspaceIdOrderByNameAsc(scope.workspaceId)
        val named = asked.path("source").let { if (it.isNumber) it.asLong().toString() else if (it.isString) it.stringValue().trim() else null }
            ?.ifEmpty { null }
        val source = named?.let { wanted ->
            held.firstOrNull { it.id.toString() == wanted || it.name.equals(wanted, ignoreCase = true) }
                ?: return refuse("There is no feed source called $wanted here; $SOURCES lists them")
        }
        val limit = asked.path("limit").let { if (it.isNumber) it.asInt() else it.asString("").toIntOrNull() } ?: SOME
        val query = asked.path("query").takeIf { it.isString }?.stringValue()
        val listed = feeds.page(scope.workspaceId, source?.id, 0, limit.coerceIn(1, MOST), query)
        val names = held.associate { it.id to it.name }
        return mapper.writeValueAsString(
            mapOf(
                "items" to listed.map { item ->
                    mapOf(
                        "source" to names[item.sourceId],
                        "title" to item.title,
                        "link" to item.link,
                        "published" to item.publishedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                        "author" to item.author,
                        "summary" to item.summary,
                    )
                },
            ),
        )
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    companion object {
        const val SOURCES = "orknux_feeds"
        const val ITEMS = "orknux_feed_items"
        val NAMES = setOf(SOURCES, ITEMS)
        private const val SOME = 20
        private const val MOST = 100
    }
}
