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
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The feeds page, for an agent: which sources the workspace reads, and their
 * latest items - those the person behind the call sees, which for an agent
 * working with nobody signed in is the sources shared with the workspace - enough to answer "what is new" or to summarise the morning's
 * news. Reading only, and offered to a scope that may not write: adding a
 * source is a person's decision about what the workspace reads, and what a
 * person has read is theirs, not an agent's to mark.
 */
@Service
class FeedTools(
    private val sources: FeedSourceRepository,
    private val items: FeedItemRepository,
    private val feeds: io.mszymanski.orknux.server.feed.FeedService,
    private val visibility: io.mszymanski.orknux.server.feed.FeedVisibility,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
    private val policy: io.mszymanski.orknux.server.feed.FeedPolicy,
) {

    fun specs(): List<ToolSpec> = listOf(
        ToolSpec(
            name = SOURCES,
            description = "The workspace's news feeds (Explore -> Feeds): each source's name, whether it is an RSS feed, a workflow or a web search (with its query), how many items it holds and whether its last read failed.",
            parameters = emptyList(),
        ),
        ToolSpec(
            name = ITEMS,
            description = "The latest items of the workspace's feeds, newest first: source, title, link, date and the feed's own line about each - of one source, holding some words, published in a stretch of time, or any of those together. Read the article itself at its link with whatever web tool you hold.",
            parameters = listOf(
                ToolParameterSpec("source", "A source's name or id, for that source only; every source when absent.", required = false),
                ToolParameterSpec("query", "Words an item must all hold, in any case, in its title, summary, author or article text - the Feeds page's search; every item when absent.", required = false),
                ToolParameterSpec("since", "Only items published at or after this: a date (`2026-12-01`, from its start, UTC), a date and time with its offset (`2026-12-01T08:00:00+01:00`), or how long ago (`24h`, `7d`, `90m`, `2w`); no lower bound when absent.", required = false),
                ToolParameterSpec("until", "Only items published before this, in the same forms; a date runs to its end, so `since` and `until` both `2026-12-01` is that one day; no upper bound when absent.", required = false),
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

    private fun list(scope: OrknuxScope): String {
        val judge = policy.judge()
        return list(scope, judge)
    }

    private fun list(scope: OrknuxScope, judge: (io.mszymanski.orknux.server.feed.FeedPolicySubject) -> io.mszymanski.orknux.server.feed.FeedPolicyVerdict): String = mapper.writeValueAsString(
        mapOf(
            "sources" to visibility.readable(scope.workspaceId).map { source ->
                mapOf(
                    // Why the installation's feed policy stops it being read; absent where it does not. Its items stay.
                    "blocked" to judge(io.mszymanski.orknux.server.feed.FeedPolicySubject.of(source)).message,
                    "id" to source.id,
                    "name" to source.name,
                    "kind" to source.kind.name,
                    // Whether everybody in the workspace reads it, or only the person who added it.
                    "shared" to source.shared,
                    "url" to source.url,
                    "query" to source.searchQuery,
                    // A Mastodon, Lemmy, Pixelfed, PeerTube or PieFed source's server, and the hashtag, account, community or channel it reads there.
                    "server" to source.fediverseInstance,
                    // A Lemmy or PieFed source reading a whole listing of its server names that listing instead: local, all or popular.
                    "reads" to (source.fediverseTarget ?: source.lemmyReads?.name?.lowercase()),
                    "items" to items.countBySourceId(requireNotNull(source.id)),
                    "lastRead" to source.lastFetchedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    "lastError" to if (source.kind == io.mszymanski.orknux.server.feed.FeedSourceKind.REDDIT) {
                        io.mszymanski.orknux.server.feed.REDDIT_RETIRED
                    } else {
                        source.lastError
                    },
                )
            },
            "url" to link("/workspace/${scope.workspaceId}/explore/feeds"),
        ),
    )

    private fun latest(scope: OrknuxScope, asked: JsonNode): String {
        // What the person behind the call sees - an agent with nobody signed in, the shared sources alone.
        val held = visibility.readable(scope.workspaceId)
        val named = asked.path("source").let { if (it.isNumber) it.asLong().toString() else if (it.isString) it.stringValue().trim() else null }
            ?.ifEmpty { null }
        val source = named?.let { wanted ->
            held.firstOrNull { it.id.toString() == wanted || it.name.equals(wanted, ignoreCase = true) }
                ?: return refuse("There is no feed source called $wanted here; $SOURCES lists them")
        }
        val limit = asked.path("limit").let { if (it.isNumber) it.asInt() else it.asString("").toIntOrNull() } ?: SOME
        val query = asked.path("query").takeIf { it.isString }?.stringValue()
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        val since = asked.path("since").asString("").trim().ifEmpty { null }?.let { said ->
            momentOf(said, now, endOfDay = false) ?: return refuse(unreadable("since", said))
        }
        val until = asked.path("until").asString("").trim().ifEmpty { null }?.let { said ->
            momentOf(said, now, endOfDay = true) ?: return refuse(unreadable("until", said))
        }
        if (since != null && until != null && !since.isBefore(until)) {
            return refuse("since (${since.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}) is not before until (${until.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}), so no item can be between them")
        }
        val listed = feeds.page(scope.workspaceId, source?.id, 0, limit.coerceIn(1, MOST), query, since, until, among = held.mapNotNull { it.id })
        val names = held.associate { it.id to it.name }
        return mapper.writeValueAsString(
            mapOf(
                // What the bounds were read as, so a model can say which stretch it looked at.
                "since" to since?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                "until" to until?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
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

    private fun unreadable(field: String, said: String) =
        "$field \"$said\" is not a time: give a date (2026-12-01), a date and time with its offset (2026-12-01T08:00:00Z), or how long ago (24h, 7d, 90m, 2w)"

    companion object {
        const val SOURCES = "orknux_feeds"
        const val ITEMS = "orknux_feed_items"
        val NAMES = setOf(SOURCES, ITEMS)
        private const val SOME = 20
        private const val MOST = 100

        private val AGO = Regex("""^(\d{1,6})\s*([mhdw])$""", RegexOption.IGNORE_CASE)

        /**
         * A bound as an agent writes one: how long ago, a date, or a date and
         * time. A date is a whole day in UTC - its start as a lower bound and
         * the next day's start as an upper one, so a day given as both is that
         * day. A date and time without an offset is read as UTC.
         */
        fun momentOf(said: String, now: OffsetDateTime, endOfDay: Boolean): OffsetDateTime? {
            AGO.find(said)?.let { match ->
                val count = match.groupValues[1].toLong()
                return when (match.groupValues[2].lowercase()) {
                    "m" -> now.minusMinutes(count)
                    "h" -> now.minusHours(count)
                    "d" -> now.minusDays(count)
                    else -> now.minusWeeks(count)
                }
            }
            runCatching { return OffsetDateTime.parse(said) }
            runCatching { return LocalDateTime.parse(said).atOffset(ZoneOffset.UTC) }
            runCatching {
                val day = LocalDate.parse(said)
                return (if (endOfDay) day.plusDays(1) else day).atStartOfDay().atOffset(ZoneOffset.UTC)
            }
            return null
        }
    }
}
