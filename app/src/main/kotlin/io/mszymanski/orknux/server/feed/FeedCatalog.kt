package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.plugin.Marketplace
import io.mszymanski.orknux.server.plugin.MarketplaceUnreachableException
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant

/** Discover's directory of known feeds; the shape is orknux.ai's `feedCatalog`, see `docs/orknux-ai/feeds.graphql`. */
data class FeedCatalogView(
    /** Which edition, as orknux.ai numbers them. */
    val version: Int,
    val updatedAt: String,
    val attribution: String,
    /** An SPDX identifier. */
    val license: String,
    val groups: List<FeedCatalogGroup>,
)

data class FeedCatalogGroup(val key: String, val name: String, val categories: List<FeedCatalogCategory>)

data class FeedCatalogCategory(val key: String, val name: String, val feeds: List<FeedCatalogEntry>)

data class FeedCatalogEntry(
    val title: String,
    val url: String,
    val description: String?,
    /** BCP 47, where the category's feeds are written in one language. */
    val language: String?,
)

/**
 * The directory the Add a source dialog's Discover tab offers: orknux.ai's,
 * asked through [Marketplace] and so through the proxy rules, because a
 * directory goes stale - feeds move and close - and is corrected there rather
 * than in a release. This server keeps no copy of its own.
 *
 * A catalog that came back is kept for [Tunable.FEED_CATALOG_HOURS]. One that
 * did not - no marketplace configured, orknux.ai unreachable, a query it does
 * not know, an answer with nothing in it - is refused with
 * [FeedCatalogUnavailableException], and not kept: Try again asks again. Why
 * it failed goes to the log; the person is told it cannot be had, and that an
 * address or an OPML file still adds a feed.
 */
@Component
class FeedCatalog(
    private val marketplace: Marketplace,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @Volatile private var kept: Pair<Instant, FeedCatalogView>? = null

    fun catalog(): FeedCatalogView {
        kept?.let { (at, held) -> if (at.plus(lifetime()).isAfter(Instant.now())) return held }
        synchronized(this) {
            kept?.let { (at, held) -> if (at.plus(lifetime()).isAfter(Instant.now())) return held }
            val asked = asked()
            kept = Instant.now() to asked
            return asked
        }
    }

    /** Forgets what was kept, so the next [catalog] asks again; for a test that changes what orknux.ai answers. */
    fun forget() {
        kept = null
    }

    private fun asked(): FeedCatalogView {
        if (!marketplace.configured) throw unavailable("this installation has no marketplace configured")
        val node = try {
            marketplace.feedCatalog()
        } catch (unreachable: MarketplaceUnreachableException) {
            throw unavailable(unreachable.message ?: "orknux.ai could not be reached")
        }
        return read(node) ?: throw unavailable("orknux.ai answered a feed catalog with nothing in it")
    }

    private fun unavailable(why: String): FeedCatalogUnavailableException {
        log.info("The feed directory could not be had from orknux.ai: {}", why)
        return FeedCatalogUnavailableException()
    }

    private fun lifetime(): Duration = Duration.ofHours(tuning[Tunable.FEED_CATALOG_HOURS].toLong())

    /**
     * The catalog, or null where the node is not one. A feed whose address is
     * not http or https is dropped rather than shown: a row offering to add
     * what the reader would refuse is worse than no row.
     */
    private fun read(node: JsonNode): FeedCatalogView? {
        if (!node.isObject) return null
        val groups = node.path("groups").values().mapNotNull { group ->
            val categories = group.path("categories").values().mapNotNull { category ->
                val feeds = category.path("feeds").values().mapNotNull { feed ->
                    val url = text(feed, "url")?.takeIf(FeedOpml::isWebAddress) ?: return@mapNotNull null
                    FeedCatalogEntry(
                        title = text(feed, "title") ?: url,
                        url = url,
                        description = text(feed, "description"),
                        language = text(feed, "language"),
                    )
                }.toList()
                val key = text(category, "key") ?: return@mapNotNull null
                if (feeds.isEmpty()) null else FeedCatalogCategory(key, text(category, "name") ?: key, feeds)
            }.toList()
            val key = text(group, "key") ?: return@mapNotNull null
            if (categories.isEmpty()) null else FeedCatalogGroup(key, text(group, "name") ?: key, categories)
        }.toList()
        if (groups.isEmpty()) return null
        return FeedCatalogView(
            version = node.path("version").asInt(0),
            updatedAt = text(node, "updatedAt").orEmpty(),
            attribution = text(node, "attribution").orEmpty(),
            license = text(node, "license").orEmpty(),
            groups = groups,
        )
    }

    private fun text(node: JsonNode, field: String): String? = node.path(field).stringValue(null)?.trim()?.takeIf { it.isNotEmpty() }

}

/** Discover's directory could not be had; the reason is in the log, and the dialog offers Try again. */
class FeedCatalogUnavailableException :
    RuntimeException("The feed directory on orknux.ai can't be reached right now"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}
