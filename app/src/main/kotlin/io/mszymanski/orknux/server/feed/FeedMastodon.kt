package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.jsoup.nodes.Entities
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder
import java.time.OffsetDateTime

/** What a Mastodon source lists (`FeedMastodonTimeline`). */
enum class FeedMastodonTimeline {
    /** The posts carrying a hashtag, as the server knows them. */
    TAG,

    /** One account's own posts, without its replies. */
    ACCOUNT,

    /** Everything posted by the server's own accounts. */
    LOCAL,

    /** Everything the server knows of, from every server it federates with. */
    PUBLIC,
}

/** What a Mastodon source reads: a server, a timeline on it, and the hashtag or account the timeline needs. */
data class MastodonListing(
    /** The server's base address: `https://mastodon.social`. */
    val instance: String,
    val timeline: FeedMastodonTimeline,
    /** A hashtag without its `#` on TAG, an account as `name` or `name@server` on ACCOUNT; null on the timelines. */
    val target: String?,
)

/**
 * Mastodon as a feed: a hashtag, an account's posts, or a server's local or
 * federated timeline, read through the server's public API with no account
 * ([FediverseApi]), each post an entry known by its ActivityPub id - so a post
 * read again, or reached through somebody's boost, is the item already held,
 * its counts brought up to date.
 *
 * A post has no title, so its first words are one, or its content warning
 * where it carries one - the post itself kept behind it until it is opened.
 * The post is its own article: the pane shows its text with its pictures, and
 * Open original goes to it on its server.
 */
@Component
class FeedMastodon(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** The entries [listing] finds now, newest first. Throws [FediverseRefusedException] where the server says no. */
    fun entries(listing: MastodonListing): List<FeedEntry> {
        val limit = "limit=${tuning[Tunable.FEED_FEDIVERSE_POSTS].coerceIn(1, MOST_POSTS)}"
        val base = listing.instance
        val statuses = when (listing.timeline) {
            FeedMastodonTimeline.TAG -> members(base) { api.get(base, "/api/v1/timelines/tag/${encode(requireNotNull(listing.target))}?$limit") }
            FeedMastodonTimeline.LOCAL -> members(base) { api.get(base, "/api/v1/timelines/public?local=true&$limit") }
            FeedMastodonTimeline.PUBLIC -> members(base) { api.get(base, "/api/v1/timelines/public?$limit") }
            FeedMastodonTimeline.ACCOUNT -> {
                val account = requireNotNull(listing.target)
                val found = try {
                    api.get(base, "/api/v1/accounts/lookup?acct=${encode(account)}")
                } catch (refused: FediverseRefusedException) {
                    if (refused.message.orEmpty().contains(" answered 404")) {
                        throw FediverseRefusedException(base, "${FediverseApi.hostOf(base)} knows no account @$account")
                    }
                    throw refused
                }
                val id = found.path("id").stringValue(null) ?: throw FediverseRefusedException(base, "${FediverseApi.hostOf(base)} knows no account @$account")
                api.get(base, "/api/v1/accounts/${encode(id)}/statuses?exclude_replies=true&$limit")
            }
        }
        if (!statuses.isArray) throw FediverseRefusedException(base, "${FediverseApi.hostOf(base)} answered something that is not a list of posts")
        return statuses.values().mapNotNull(::entryOf)
    }

    /**
     * [read], said in words where the server keeps the timeline to its own
     * members - mastodon.social answers its local timeline 422 "This method
     * requires an authenticated user" - which an administrator may choose.
     */
    private fun members(base: String, read: () -> JsonNode): JsonNode = try {
        read()
    } catch (refused: FediverseRefusedException) {
        val said = refused.message.orEmpty()
        if (said.contains(" answered 401") || said.contains(" answered 422")) {
            throw FediverseRefusedException(base, "${FediverseApi.hostOf(base)} shows this timeline only to accounts signed in to it ($said)")
        }
        throw refused
    }

    private fun entryOf(status: JsonNode): FeedEntry? {
        // A boost is the post boosted: the same item as the post itself, wherever it was seen.
        val post = status.path("reblog").takeIf { it.isObject } ?: status
        val uri = post.path("uri").stringValue(null) ?: return null
        val link = post.path("url").stringValue(null)?.takeIf { isWeb(it) } ?: uri.takeIf { isWeb(it) } ?: return null
        val html = post.path("content").stringValue(null).orEmpty()
        val text = FeedText.plain(html)
        val warning = post.path("spoiler_text").stringValue(null)?.trim()?.ifEmpty { null }
        val media = post.path("media_attachments").values().toList()
        val account = post.path("account")
        val acct = account.path("acct").stringValue(null)
        val name = account.path("display_name").stringValue(null)?.trim()?.ifEmpty { null }
        val handle = acct?.let { "@$it" }
        val pictures = media.mapNotNull { one ->
            val preview = one.path("preview_url").stringValue(null)?.takeIf { isWeb(it) } ?: return@mapNotNull null
            val full = one.path("url").stringValue(null)?.takeIf { isWeb(it) } ?: preview
            val alt = Entities.escape(one.path("description").stringValue(null).orEmpty())
            """<p><a href="${Entities.escape(full)}"><img src="${Entities.escape(preview)}" alt="$alt"></a></p>"""
        }
        val card = post.path("card").takeIf { it.isObject }
        val cardLink = card?.path("url")?.stringValue(null)?.takeIf { isWeb(it) }?.let { url ->
            val title = card.path("title").stringValue(null)?.ifBlank { null } ?: url
            """<p><a href="${Entities.escape(url)}">${Entities.escape(title)}</a></p>"""
        }
        val content = (html + pictures.joinToString("") + (cardLink ?: "")).takeIf { it.isNotBlank() }
            ?.let { FeedText.sanitize(it, link) }?.ifBlank { null }
        val title = warning?.let { "CW: $it" }
            ?: text.ifBlank { null }?.let { FeedText.clip(it, FeedText.TITLE_FROM_SUMMARY) }
            ?: media.firstNotNullOfOrNull { it.path("description").stringValue(null)?.ifBlank { null } }?.let { FeedText.clip(it, FeedText.TITLE_FROM_SUMMARY) }
            ?: "A post by ${handle ?: "somebody"}"
        val counted = { field: String -> post.path(field).takeIf { it.isNumber }?.asInt() }
        val boosts = counted("reblogs_count")
        val favourites = counted("favourites_count")
        return FeedEntry(
            guid = FeedText.guidOf("mastodon:$uri", null, title),
            title = title.take(FeedItem.TITLE_LENGTH),
            link = link,
            // Behind its warning, a post says nothing in the list; opening it is choosing to read it.
            summary = if (warning != null) null else text.ifBlank { null }?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = content,
            author = listOfNotNull(name, handle).joinToString(" ").ifBlank { null }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = media.firstNotNullOfOrNull { it.path("preview_url").stringValue(null)?.takeIf(::isWeb) }
                ?: card?.path("image")?.stringValue(null)?.takeIf(::isWeb),
            publishedAt = post.path("created_at").stringValue(null)?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() },
            // The post is its own page: the pane reads its text, and Open original goes to it.
            discussionUrl = link,
            points = if (boosts == null && favourites == null) null else (boosts ?: 0) + (favourites ?: 0),
            comments = counted("replies_count"),
        )
    }

    private fun isWeb(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    companion object {
        /** The most posts Mastodon gives in one page. */
        private const val MOST_POSTS = 40

        private val TAG = Regex("^[\\p{L}\\p{N}_]{1,100}$")
        private val NAME = Regex("^[A-Za-z0-9_.-]{1,100}$")

        /**
         * What a person typed or pasted, as a source's listing: a server, a
         * timeline, and for a hashtag `#rust`, `rust` or the tag's address on
         * the server, for an account `@name`, `name@server`, `@name@server` or
         * its profile's address.
         */
        fun listingOf(instance: String?, timeline: FeedMastodonTimeline?, target: String?): MastodonListing {
            val server = FediverseApi.instanceOf(instance)
            val chosen = timeline ?: throw FeedSourceInvalidException("A Mastodon source needs a timeline: a hashtag, an account, local or federated")
            val said = target?.trim()?.ifEmpty { null }
            return when (chosen) {
                FeedMastodonTimeline.TAG -> {
                    val path = said?.let { pathOf(it) }
                    val tag = (path?.let { Regex("^tags/([^/]+)").find(it)?.groupValues?.get(1) } ?: said)?.removePrefix("#")?.trim()
                        ?: throw FeedSourceInvalidException("A hashtag source needs the hashtag: #rust")
                    if (!TAG.matches(tag)) throw FeedSourceInvalidException("\"$said\" is not a hashtag: write it as #rust")
                    MastodonListing(server, chosen, tag.lowercase())
                }
                FeedMastodonTimeline.ACCOUNT -> {
                    val given = said ?: throw FeedSourceInvalidException("An account source needs the account: @name or @name@server")
                    MastodonListing(server, chosen, accountOf(given, server))
                }
                FeedMastodonTimeline.LOCAL, FeedMastodonTimeline.PUBLIC -> MastodonListing(server, chosen, null)
            }
        }

        /** `@name`, `name@server`, `@name@server`, or `https://server/@name` as `name`, or `name@server` where that is not [instance]. */
        private fun accountOf(said: String, instance: String): String {
            val here = FediverseApi.hostOf(instance)
            val (name, server) = if (said.startsWith("http://") || said.startsWith("https://")) {
                val uri = runCatching { URI(said) }.getOrNull()
                val part = uri?.path?.trim('/')?.split('/')?.firstOrNull { it.startsWith("@") }
                    ?: throw FeedSourceInvalidException("\"$said\" is not an account's address: write it as @name@server")
                val inner = part.removePrefix("@").split('@')
                inner[0] to (inner.getOrNull(1) ?: uri.host)
            } else {
                val parts = said.removePrefix("@").split('@')
                if (parts.size > 2) throw FeedSourceInvalidException("\"$said\" is not an account: write it as @name or @name@server")
                parts[0] to parts.getOrNull(1)
            }
            if (!NAME.matches(name)) throw FeedSourceInvalidException("\"$said\" is not an account: write it as @name or @name@server")
            val far = server?.lowercase()?.takeIf { it.isNotBlank() && it != here }
            return if (far == null) name else "$name@$far"
        }

        private fun pathOf(said: String): String? =
            if (said.startsWith("http://") || said.startsWith("https://")) runCatching { URI(said).path?.trim('/') }.getOrNull() else null

        /** What a Mastodon source is called when nobody names it. */
        fun nameOf(listing: MastodonListing): String {
            val host = FediverseApi.hostOf(listing.instance)
            return when (listing.timeline) {
                FeedMastodonTimeline.TAG -> "#${listing.target} on $host"
                FeedMastodonTimeline.ACCOUNT -> listing.target.orEmpty().let { if (it.contains('@')) "@$it" else "@$it@$host" }
                FeedMastodonTimeline.LOCAL -> "$host, local"
                FeedMastodonTimeline.PUBLIC -> "$host, federated"
            }
        }

        fun listingOf(source: FeedSource): MastodonListing =
            MastodonListing(source.fediverseInstance.orEmpty(), source.mastodonTimeline ?: FeedMastodonTimeline.LOCAL, source.fediverseTarget)
    }
}
