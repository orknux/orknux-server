package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.plugin.Marketplace
import io.mszymanski.orknux.server.plugin.MarketplaceUnreachableException
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.time.Instant

/** Discover's directory of known feeds; the shape is orknux.ai's `feedCatalog`, see `docs/orknux-ai/feeds.graphql`. */
data class FeedCatalogView(
    /** Which edition: the higher of orknux.ai's and the jar's is the one shown. */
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
 * The directory the Add a source dialog's Discover tab offers.
 *
 * orknux.ai is asked first, through [Marketplace] and so through the proxy
 * rules, because a directory goes stale - feeds move and close - and it can be
 * corrected there without a release. The answer is kept for
 * [Tunable.FEED_CATALOG_HOURS].
 *
 * Where orknux.ai cannot be reached, has no marketplace configured, or has
 * not heard of the query yet, the copy in the jar answers:
 * `feeds/discover.json`, which is exactly the `data.feedCatalog` value
 * orknux.ai serves. A server offline is still a server somebody wants to add a
 * feed on. Whichever of the two has the higher `version` wins, so an orknux.ai
 * lagging behind a newer release cannot hand that release an older list.
 *
 * The jar's copy is converted from awesome-rss-feeds by Plenary
 * (https://github.com/plenaryapp/awesome-rss-feeds) - its categorised topic and
 * country OPML files - which its authors dedicated to the public domain under
 * CC0 1.0. The file carries the same attribution, and the dialog shows it.
 */
@Component
class FeedCatalog(
    private val marketplace: Marketplace,
    private val mapper: ObjectMapper,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Read once: it is in the jar and cannot change under a running server. */
    val bundled: FeedCatalogView by lazy {
        val stream = requireNotNull(javaClass.getResourceAsStream(BUNDLED)) { "$BUNDLED is missing from the jar" }
        requireNotNull(stream.use { read(mapper.readTree(it)) }) { "$BUNDLED is not a feed catalog" }
    }

    @Volatile private var kept: Pair<Instant, FeedCatalogView>? = null

    fun catalog(): FeedCatalogView {
        kept?.let { (at, held) -> if (at.plus(lifetime()).isAfter(Instant.now())) return held }
        synchronized(this) {
            kept?.let { (at, held) -> if (at.plus(lifetime()).isAfter(Instant.now())) return held }
            val asked = asked()
            val chosen = if (asked != null && asked.version >= bundled.version) asked else bundled
            kept = Instant.now() to chosen
            return chosen
        }
    }

    /** Forgets what was kept, so the next [catalog] asks again; for a test that changes what orknux.ai answers. */
    fun forget() {
        kept = null
    }

    private fun asked(): FeedCatalogView? {
        if (!marketplace.configured) return null
        return try {
            read(marketplace.feedCatalog()).also { if (it == null) log.info("orknux.ai answered a feed catalog with nothing in it; the bundled one is used") }
        } catch (unreachable: MarketplaceUnreachableException) {
            log.info("the feed catalog is the bundled one: {}", unreachable.message)
            null
        }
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

    private companion object {
        const val BUNDLED = "/feeds/discover.json"
    }
}
