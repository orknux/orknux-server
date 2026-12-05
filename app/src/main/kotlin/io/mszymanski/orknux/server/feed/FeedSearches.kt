package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.embedded.SearchCapability
import io.mszymanski.orknux.server.embedded.SearchHit
import io.mszymanski.orknux.server.embedded.SearchUnavailableException
import io.mszymanski.orknux.server.graphql.Refusal
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * A web search run as a feed: the workspace's own search - its engine, its key,
 * the proxy rules and the result cap, all [SearchCapability]'s - asked a
 * source's query, and each result made an entry.
 *
 * An entry is known by its address, so a result found again on the next run is
 * the item already held - updated, with what anybody read of it kept - and
 * never listed twice; that is [FeedService.merge]'s rule, which every kind of
 * source ends in.
 */
@Component
class FeedSearches(private val search: SearchCapability) {

    fun configured(workspaceId: Long): Boolean = search.configured(workspaceId)

    /** The entries [query] finds now; throws [FeedSearchUnavailableException] where the workspace cannot search. */
    fun entries(workspaceId: Long, query: String, news: Boolean): List<FeedEntry> {
        val hits = try {
            search.hits(workspaceId, query, RESULTS, news)
        } catch (unavailable: SearchUnavailableException) {
            throw FeedSearchUnavailableException(unavailable.message.orEmpty())
        }
        return hits.distinctBy { it.url }.map(::entryOf)
    }

    private fun entryOf(hit: SearchHit): FeedEntry {
        val summary = hit.snippet?.let(FeedText::plain)?.ifBlank { null }
        return FeedEntry(
            guid = FeedText.guidOf(null, hit.url, hit.title),
            title = FeedText.plain(hit.title).ifBlank { hit.url }.take(FeedItem.TITLE_LENGTH),
            link = hit.url,
            summary = summary?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = null,
            author = null,
            imageUrl = null,
            publishedAt = hit.published?.let(::dateOf),
        )
    }

    /** A date as an index writes one: Tavily's RFC 1123, Brave's ISO-8601, with or without a zone. Null where it is neither. */
    private fun dateOf(said: String): OffsetDateTime? {
        val text = said.trim()
        return runCatching { OffsetDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME) }.getOrNull()
            ?: runCatching { OffsetDateTime.parse(text) }.getOrNull()
            ?: runCatching { java.time.LocalDateTime.parse(text).atOffset(ZoneOffset.UTC) }.getOrNull()
    }

    private companion object {
        /** How many results a run asks for; [SearchCapability] holds it to `search.results.most`. */
        const val RESULTS = 10
    }
}

/** The workspace has no web search it can use; the sentence says why and where to set it up. */
class FeedSearchUnavailableException(reason: String) : RuntimeException(reason), Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}
