package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.jsoup.nodes.Entities
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** How a Lemmy source orders a community's posts (`FeedLemmySort`), and the word Lemmy's API takes for it. */
enum class FeedLemmySort(val asked: String) { HOT("Hot"), NEW("New"), TOP_DAY("TopDay") }

/** What a Lemmy source reads: a server, a community on it - or federated to it, as `name@server` - and the order. */
data class LemmyListing(
    /** The server's base address: `https://lemmy.world`. */
    val instance: String,
    /** `technology`, or `technology@lemmy.ml` for a community another server holds. */
    val community: String,
    val sort: FeedLemmySort,
)

/**
 * Lemmy as a feed: a community's posts, read through a server's public API
 * with no account ([FediverseApi]), each post an entry known by its
 * ActivityPub id - so a post read again is the item already held, its score
 * and comments brought up to date, never a second row.
 *
 * A post's link is what it points at, which the reading pane reads: the
 * article of a link post, and the post's own page - on the server it was read
 * from - for a text post, whose text is the entry's content so the pane shows
 * it as it is. The post's page is kept apart as where Open original goes. A
 * link straight to a picture is shown as the picture, not fetched as a page.
 * Posts Lemmy marks NSFW, removed or deleted are left out.
 */
@Component
class FeedLemmy(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** The entries [listing] finds now, in its order. Throws [FediverseRefusedException] where the server says no. */
    fun entries(listing: LemmyListing): List<FeedEntry> {
        val limit = tuning[Tunable.FEED_FEDIVERSE_POSTS].coerceIn(1, MOST_POSTS)
        val path = "/api/v3/post/list?community_name=${encode(listing.community)}&sort=${listing.sort.asked}&limit=$limit"
        val answer = try {
            api.get(listing.instance, path)
        } catch (refused: FediverseRefusedException) {
            if (refused.message.orEmpty().contains("couldnt_find_community")) {
                throw FediverseRefusedException(listing.instance, "${FediverseApi.hostOf(listing.instance)} knows no community !${listing.community}")
            }
            throw refused
        }
        val posts = answer.path("posts").takeIf { it.isArray }
            ?: throw FediverseRefusedException(listing.instance, "${FediverseApi.hostOf(listing.instance)} answered something that is not a list of posts")
        return posts.values().mapNotNull { entryOf(listing.instance, it) }
    }

    private fun entryOf(instance: String, view: JsonNode): FeedEntry? {
        val post = view.path("post")
        if (post.path("nsfw").asBoolean(false) || post.path("removed").asBoolean(false) || post.path("deleted").asBoolean(false)) return null
        val id = post.path("id").takeIf { it.isNumber }?.asLong() ?: return null
        val title = post.path("name").stringValue(null)?.let(FeedText::plain)?.ifBlank { null } ?: return null
        // Read on the server it was listed by, whichever server it was written on.
        val page = "$instance/post/$id"
        val url = post.path("url").stringValue(null)?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        val picture = url?.takeIf { isPicture(it) }
        val body = post.path("body").stringValue(null)?.trim()?.ifEmpty { null }
        val bodyHtml = body?.let { renderer.render(parser.parse(it)) }
        val shown = listOfNotNull(picture?.let { """<p><img src="${Entities.escape(it)}" alt=""></p>""" }, bodyHtml).joinToString("")
        val creator = view.path("creator")
        val name = creator.path("name").stringValue(null)
        val home = creator.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host }.getOrNull() }
        val counts = view.path("counts")
        return FeedEntry(
            guid = FeedText.guidOf(post.path("ap_id").stringValue(null)?.let { "lemmy:$it" } ?: "lemmy:$page", null, title),
            title = FeedText.clip(title, FeedItem.TITLE_LENGTH),
            // A picture is no page to read: the post is, with the picture in it.
            link = if (url == null || picture != null) page else url,
            summary = bodyHtml?.let(FeedText::plain)?.ifBlank { null }?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = shown.ifBlank { null }?.let { FeedText.sanitize(it, page) }?.ifBlank { null },
            author = name?.let { if (home != null) "@$it@$home" else "@$it" }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = post.path("thumbnail_url").stringValue(null)?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: picture,
            publishedAt = post.path("published").stringValue(null)?.let(::dateOf),
            discussionUrl = page,
            points = counts.path("score").takeIf { it.isNumber }?.asInt(),
            comments = counts.path("comments").takeIf { it.isNumber }?.asInt(),
        )
    }

    /** Lemmy 0.19 says a time with its offset; 0.18 said it bare, in UTC. */
    private fun dateOf(said: String): OffsetDateTime? =
        runCatching { OffsetDateTime.parse(said) }.getOrNull()
            ?: runCatching { LocalDateTime.parse(said).atOffset(ZoneOffset.UTC) }.getOrNull()

    private fun isPicture(url: String): Boolean =
        Regex("\\.(?:jpe?g|png|gif|webp|avif)$", RegexOption.IGNORE_CASE).containsMatchIn(url.substringBefore('?').substringBefore('#'))

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

    companion object {
        /** The most posts Lemmy gives in one page. */
        private const val MOST_POSTS = 50

        private val NAME = Regex("^[A-Za-z0-9_]{1,100}$")

        /** A post's Markdown as HTML, with any HTML it carries escaped rather than kept: what a stranger wrote is untrusted. */
        private val parser: Parser = Parser.builder().build()
        private val renderer: HtmlRenderer = HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true).build()

        /**
         * What a person typed or pasted, as a source's listing: a server, and a
         * community as `technology`, `!technology@lemmy.ml`, `technology@lemmy.ml`
         * or its address, `https://lemmy.ml/c/technology`.
         */
        fun listingOf(instance: String?, community: String?, sort: FeedLemmySort?): LemmyListing {
            val server = FediverseApi.instanceOf(instance)
            val here = FediverseApi.hostOf(server)
            val said = community?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("A Lemmy source needs a community: technology, or technology@lemmy.ml")
            val (name, far) = if (said.startsWith("http://") || said.startsWith("https://")) {
                val uri = runCatching { URI(said) }.getOrNull()
                val parts = uri?.path?.trim('/')?.split('/').orEmpty()
                val at = parts.indexOf("c")
                val inner = parts.getOrNull(at + 1)?.takeIf { at >= 0 }?.split('@')
                    ?: throw FeedSourceInvalidException("\"$said\" is not a community's address: write it as technology@lemmy.ml")
                inner[0] to (inner.getOrNull(1) ?: uri?.host)
            } else {
                val parts = said.removePrefix("!").removePrefix("/c/").removePrefix("c/").split('@')
                if (parts.size > 2) throw FeedSourceInvalidException("\"$said\" is not a community: write it as technology or technology@lemmy.ml")
                parts[0] to parts.getOrNull(1)
            }
            if (!NAME.matches(name)) throw FeedSourceInvalidException("\"$said\" is not a community: write it as technology or technology@lemmy.ml")
            val elsewhere = far?.lowercase()?.takeIf { it.isNotBlank() && it != here }
            return LemmyListing(server, if (elsewhere == null) name.lowercase() else "${name.lowercase()}@$elsewhere", sort ?: FeedLemmySort.HOT)
        }

        /** What a Lemmy source is called when nobody names it: the community as Lemmy writes it. */
        fun nameOf(listing: LemmyListing): String =
            if (listing.community.contains('@')) "!${listing.community}" else "!${listing.community}@${FediverseApi.hostOf(listing.instance)}"

        fun listingOf(source: FeedSource): LemmyListing =
            LemmyListing(source.fediverseInstance.orEmpty(), source.fediverseTarget.orEmpty(), source.lemmySort ?: FeedLemmySort.HOT)
    }
}
