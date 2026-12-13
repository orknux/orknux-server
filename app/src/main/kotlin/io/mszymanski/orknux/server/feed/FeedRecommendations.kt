package io.mszymanski.orknux.server.feed

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.net.URI

/** A feed worth following, and which of the workspace's own sources it was found through. */
data class FeedRecommendationView(
    val title: String,
    /** The feed's own address, ready for addFeedSource. */
    val url: String,
    val description: String?,
    val language: String?,
    /** The topic or country it shares with what is already read: Technology, Poland. */
    val category: String,
    /** The workspace's sources that led here, by name; the reason said beside it. */
    val because: List<String>,
)

/**
 * Feeds to follow next, read off the feeds already followed.
 *
 * The directory Discover offers files each feed under topics and countries.
 * A source the workspace reads is found in it - by its address, or failing
 * that by its site, since a site's feed is often filed under another of its
 * addresses - and the other feeds of the categories it is filed under are the
 * suggestions. A feed is ranked by how many of the workspace's sources lead to
 * it, so the topics somebody reads most come first, and one already followed
 * is never suggested.
 *
 * No model and no request of its own: the directory is the one [FeedCatalog]
 * already keeps, so this costs nothing to ask for on every page. Where the
 * directory cannot be had there is nothing to suggest, and that is answered as
 * nothing rather than as an error - the Feeds page has a reader on it, and a
 * missing suggestion is not something they need to act on.
 */
@Component
class FeedRecommendations(
    private val catalog: FeedCatalog,
    private val sources: FeedSourceRepository,
    private val visibility: FeedVisibility,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun recommend(workspaceId: Long, limit: Int = DEFAULT_LIMIT): List<FeedRecommendationView> {
        // What the person asking reads: never one of their own already, never led to by somebody else's private one.
        val held = visibility.readable(workspaceId).filter { it.kind == FeedSourceKind.RSS }
        if (held.isEmpty()) return emptyList()
        val directory = try {
            catalog.catalog()
        } catch (unavailable: FeedCatalogUnavailableException) {
            log.debug("No feed recommendations for workspace {}: {}", workspaceId, unavailable.message)
            return emptyList()
        }
        return recommend(held, directory, limit)
    }

    companion object {
        const val DEFAULT_LIMIT = 12
        const val MOST = 50

        /** The most categories a site may be filed under and still say which a source belongs to. */
        private const val HOST_CATEGORIES = 3

        private class Filed(val entry: FeedCatalogEntry, val category: String, val key: String)

        /** [held]'s suggestions from [directory]; the whole rule, with nothing to ask of anybody. */
        fun recommend(held: List<FeedSource>, directory: FeedCatalogView, limit: Int = DEFAULT_LIMIT): List<FeedRecommendationView> {
        val filed = directory.groups.flatMap { group ->
            group.categories.flatMap { category -> category.feeds.map { Filed(it, category.name, "${group.key}/${category.key}") } }
        }

        val followed = held.mapNotNull { it.url?.let(::sameAddress) }.toSet()
        // Which categories each source is filed under: by its own address, else by its site.
        val leads = mutableMapOf<String, MutableSet<String>>()
        held.forEach { source ->
            val address = source.url?.let(::sameAddress)
            val hosts = listOfNotNull(source.url, source.siteUrl).mapNotNull(::hostOf).toSet()
            val exact = filed.filter { address != null && sameAddress(it.entry.url) == address }
            // A host filed everywhere - a feed service, a publisher of every desk - says nothing about what is read.
            val found = exact.ifEmpty { filed.filter { hostOf(it.entry.url) in hosts }.takeIf { by -> by.map { it.key }.distinct().size <= HOST_CATEGORIES } ?: emptyList() }
            found.forEach { leads.getOrPut(it.key) { linkedSetOf() } += source.name }
        }
        if (leads.isEmpty()) return emptyList()

        val followedHosts = held.flatMap { listOfNotNull(it.url, it.siteUrl) }.mapNotNull(::hostOf).toSet()
        return filed
            .filter { it.key in leads && sameAddress(it.entry.url) !in followed }
            .groupBy { sameAddress(it.entry.url) }
            .values
            .map { same ->
                val because = same.flatMap { leads.getValue(it.key) }.distinct()
                val best = same.maxBy { leads.getValue(it.key).size }
                Triple(best, because, hostOf(best.entry.url) in followedHosts)
            }
            // Most sources leading to it first; a site already read through another feed after the rest.
            .sortedWith(compareByDescending<Triple<Filed, List<String>, Boolean>> { it.second.size }.thenBy { it.third }.thenBy { it.first.entry.title.lowercase() })
            .take(limit.coerceIn(1, MOST))
            .map { (one, because, _) ->
                FeedRecommendationView(
                    title = one.entry.title,
                    url = one.entry.url,
                    description = one.entry.description,
                    language = one.entry.language,
                    category = one.category,
                    because = because,
                )
            }
        }

        /** An address as the Feeds page compares them: no scheme, no www, no trailing slash, the host in lower case. */
        fun sameAddress(url: String): String {
            val trimmed = url.trim().replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
                .replace(Regex("^www\\.", RegexOption.IGNORE_CASE), "").trimEnd('/')
            val slash = trimmed.indexOf('/')
            return if (slash < 0) trimmed.lowercase() else trimmed.substring(0, slash).lowercase() + trimmed.substring(slash)
        }

        private fun hostOf(url: String): String? =
            runCatching { URI(url.trim()).host }.getOrNull()?.lowercase()?.removePrefix("www.")?.takeIf { it.isNotBlank() }
    }
}
