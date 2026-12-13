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

/**
 * How a Lemmy source orders a community's posts (`FeedLemmySort`), and the
 * word Lemmy's API takes for it. Every one is a word both Lemmy 0.19's
 * `post/list` and PieFed's take; the old three keep their names, which are
 * what a source already holds.
 */
enum class FeedLemmySort(val asked: String) {
    HOT("Hot"), NEW("New"), TOP_DAY("TopDay"),
    ACTIVE("Active"), SCALED("Scaled"),
    TOP_HOUR("TopHour"), TOP_SIX_HOUR("TopSixHour"), TOP_TWELVE_HOUR("TopTwelveHour"),
    TOP_WEEK("TopWeek"), TOP_MONTH("TopMonth"), TOP_YEAR("TopYear"), TOP_ALL("TopAll"),
}

/**
 * What a Lemmy or PieFed source reads (`FeedLemmyReads`): one community, the
 * server's own posts or everything it knows of - the `type_` its API takes as
 * [asked] - and, on PieFed only, its Popular listing, one of its feeds or one
 * of its topics, which each gather communities under a name. [named] says
 * whether the listing needs a name: the community's, the feed's or the topic's.
 */
enum class FeedLemmyReads(val asked: String?, val piefedOnly: Boolean, val named: Boolean) {
    COMMUNITY(null, false, true),
    LOCAL("Local", false, false),
    ALL("All", false, false),
    POPULAR("Popular", true, false),
    FEED(null, true, true),
    TOPIC(null, true, true),
}

/**
 * What a Lemmy or PieFed source reads: a server, what on it ([reads]) - a
 * community, held or federated as `name@server`, a feed or a topic by its
 * name, or a whole listing of the server - and the order. [kind] is LEMMY or
 * PIEFED, which says which API the server is asked through. [sensitive] asks
 * for the posts the server marks NSFW as well, which are otherwise left out.
 */
data class LemmyListing(
    /** The server's base address: `https://lemmy.world`. */
    val instance: String,
    /** `technology`, or `technology@lemmy.ml` for a community another server holds; a feed's or topic's name; null for a listing that takes none. */
    val community: String?,
    val sort: FeedLemmySort,
    val kind: FeedSourceKind = FeedSourceKind.LEMMY,
    val reads: FeedLemmyReads = FeedLemmyReads.COMMUNITY,
    val sensitive: Boolean = false,
)

/**
 * A community a server marks NSFW, read without Include posts marked
 * sensitive: the server lists nothing of it, and an empty source with no word
 * of why is what that looked like before this was said.
 */
class FediverseSensitiveCommunityException(server: String, val community: String) :
    FediverseRefusedException(server, "!$community is marked sensitive on ${FediverseApi.hostOf(server)}: its posts are read only with Include posts marked sensitive switched on") {
    override val arguments: Map<String, Any?> get() = mapOf("server" to FediverseApi.hostOf(server), "community" to community)
}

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
 * Posts removed or deleted are left out, and so are those marked NSFW unless
 * the source asks for them ([LemmyListing.sensitive]) - asked of the server
 * too, which lists none to somebody not signed in otherwise (Lemmy's
 * `show_nsfw`, PieFed's `nsfw=Include`), and each kept marked
 * ([FeedEntry.sensitive]) so the pane hides its pictures until asked.
 *
 * PieFed says what kind of post each is (`post_type`), and a picture, a
 * gallery and a video are each shown as what they are: a picture post's
 * picture whatever its address ends in, with the alt text it carries; a
 * gallery's pictures, whose `url` is only the post's own page; and a video
 * post's file, where it links one, played by the pane ([FeedEntry.media]). A
 * post with no title - a note federated from a microblog - is titled by the
 * first line of its text.
 *
 * **PieFed is read here too.** It is a link aggregator of its own, federating
 * with Lemmy, whose public API under `/api/alpha` is Lemmy's v3 read down to
 * what is used here - `post/list` with the same `community_name`, `sort` and
 * `limit`, the same post view - with three differences, each handled where it
 * is read: a post's title is `title` where Lemmy says `name`, an author's name
 * `user_name` where Lemmy says `name`, and a community the server does not
 * know answers an empty list rather than `couldnt_find_community`, so an empty
 * list is checked against `/api/alpha/community` before it is believed.
 * Asked of piefed.social, piefed.world and feddit.online, PieFed 1.7 and 1.9,
 * all without an account.
 */
@Component
class FeedLemmy(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** The entries [listing] finds now, in its order. Throws [FediverseRefusedException] where the server says no. */
    fun entries(listing: LemmyListing): List<FeedEntry> {
        val limit = tuning[Tunable.FEED_FEDIVERSE_POSTS].coerceIn(1, MOST_POSTS)
        val base = apiOf(listing.kind)
        val what = when (listing.reads) {
            FeedLemmyReads.COMMUNITY -> "community_name=${encode(listing.community.orEmpty())}"
            FeedLemmyReads.FEED -> "feed_id=${groupOf(listing, "feed")}"
            FeedLemmyReads.TOPIC -> "topic_id=${groupOf(listing, "topic")}"
            else -> "type_=${listing.reads.asked}"
        }
        // Asked for by name: neither server lists a post marked NSFW to somebody not signed in unless asked.
        val sensitive = when {
            !listing.sensitive -> ""
            listing.kind == FeedSourceKind.PIEFED -> "&nsfw=Include"
            else -> "&show_nsfw=true"
        }
        val path = "$base/post/list?$what&sort=${listing.sort.asked}&limit=$limit$sensitive"
        val unknown = { FediverseRefusedException(listing.instance, "${FediverseApi.hostOf(listing.instance)} knows no community !${listing.community}") }
        val answer = try {
            api.get(listing.instance, path)
        } catch (refused: FediverseRefusedException) {
            if (refused.message.orEmpty().contains("couldnt_find_community")) throw unknown()
            throw refused
        }
        val posts = answer.path("posts").takeIf { it.isArray }
            ?: throw FediverseRefusedException(listing.instance, "${FediverseApi.hostOf(listing.instance)} answered something that is not a list of posts")
        val prefix = if (listing.kind == FeedSourceKind.PIEFED) "piefed:" else "lemmy:"
        val found = posts.values().mapNotNull { entryOf(listing.instance, it, prefix, listing.sensitive) }
        // An empty community is asked about: PieFed lists nothing for one it has never heard of, and either server nothing of one marked NSFW.
        if (found.isEmpty() && listing.reads == FeedLemmyReads.COMMUNITY && (listing.kind == FeedSourceKind.PIEFED || !listing.sensitive)) {
            val community = try {
                api.get(listing.instance, "$base/community?name=${encode(listing.community.orEmpty())}").path("community_view").path("community")
            } catch (refused: FediverseRefusedException) {
                val said = refused.message.orEmpty()
                if (said.contains("unknown community") || said.contains("couldnt_find_community")) throw unknown()
                throw refused
            }
            if (!listing.sensitive && community.path("nsfw").asBoolean(false)) throw FediverseSensitiveCommunityException(listing.instance, listing.community.orEmpty())
        }
        return found
    }

    /**
     * A PieFed feed's or topic's id, by the name the source keeps: feeds are
     * listed whole at `/feed/list` and topics at `/topic/list`, each with
     * those nested under it, and `post/list` takes the id. A feed another
     * server holds is written `name@server`, as a community is.
     */
    private fun groupOf(listing: LemmyListing, called: String): Long {
        val said = listing.community.orEmpty()
        val name = said.substringBefore('@')
        val far = said.substringAfter('@', "").lowercase().ifEmpty { null }
        val answer = api.get(listing.instance, "${apiOf(listing.kind)}/$called/list?include_communities=false")
        val all = generateSequence(answer.path("${called}s").values().toList()) { level -> level.flatMap { it.path("children").values() }.ifEmpty { null } }.flatten().toList()
        val matching = all.filter { it.path("name").stringValue("").equals(name, ignoreCase = true) }
        val chosen = if (far != null) {
            matching.firstOrNull { (it.path("ap_domain").stringValue(null) ?: hostOf(it))?.lowercase() == far }
        } else {
            matching.firstOrNull { it.path("local").asBoolean(true) } ?: matching.firstOrNull()
        }
        return chosen?.path("id")?.takeIf { it.isNumber }?.asLong()
            ?: throw FediverseRefusedException(listing.instance, "${FediverseApi.hostOf(listing.instance)} knows no $called $said")
    }

    private fun hostOf(group: JsonNode): String? = group.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host }.getOrNull() }

    private fun entryOf(instance: String, view: JsonNode, prefix: String, sensitive: Boolean): FeedEntry? {
        val post = view.path("post")
        val marked = post.path("nsfw").asBoolean(false) || view.path("community").path("nsfw").asBoolean(false)
        if ((marked && !sensitive) || post.path("removed").asBoolean(false) || post.path("deleted").asBoolean(false)) return null
        val id = post.path("id").takeIf { it.isNumber }?.asLong() ?: return null
        val body = post.path("body").stringValue(null)?.trim()?.ifEmpty { null }
        // A note federated from a microblog may come with no title: its first line is what it says.
        val title = (post.path("name").stringValue(null) ?: post.path("title").stringValue(null))?.let(FeedText::plain)?.ifBlank { null }
            ?: body?.let { firstLineOf(it) }
            ?: return null
        // Read on the server it was listed by, whichever server it was written on.
        val page = "$instance/post/$id"
        val type = post.path("post_type").stringValue(null)
        val url = post.path("url").stringValue(null)?.takeIf(::isWeb)
        // PieFed says what a post is; Lemmy says nothing, and an address ending as a picture's does is one.
        val picture = url?.takeIf { type == "Image" || isPicture(it) }
        val video = url?.takeIf { videoTypeOf(it) != null }
        val gallery = post.path("gallery").values().mapNotNull { it.stringValue(null)?.takeIf(::isWeb) }
        val alt = post.path("alt_text").stringValue(null)?.trim().orEmpty()
        val bodyHtml = body?.let { renderer.render(parser.parse(it)) }
        val pictures = (listOfNotNull(picture) + gallery).distinct()
        val shown = (pictures.map { """<p><img src="${Entities.escape(it)}" alt="${Entities.escape(if (it == picture) alt else "")}"></p>""" } + listOfNotNull(bodyHtml)).joinToString("")
        val creator = view.path("creator")
        // PieFed says user_name where Lemmy says name.
        val name = creator.path("name").stringValue(null) ?: creator.path("user_name").stringValue(null)
        val home = creator.path("actor_id").stringValue(null)?.let { runCatching { URI(it).host }.getOrNull() }
        val counts = view.path("counts")
        return FeedEntry(
            guid = FeedText.guidOf(post.path("ap_id").stringValue(null)?.let { "$prefix$it" } ?: "$prefix$page", null, title),
            title = FeedText.clip(title, FeedItem.TITLE_LENGTH),
            // A picture, a gallery or a video file is no page to read: the post is, with them in it. A gallery's url is that page already.
            link = if (url == null || picture != null || video != null || gallery.isNotEmpty()) page else url,
            summary = bodyHtml?.let(FeedText::plain)?.ifBlank { null }?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = shown.ifBlank { null }?.let { FeedText.sanitize(it, page) }?.ifBlank { null },
            author = name?.let { if (home != null) "@$it@$home" else "@$it" }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = post.path("thumbnail_url").stringValue(null)?.takeIf(::isWeb) ?: picture ?: gallery.firstOrNull(),
            publishedAt = post.path("published").stringValue(null)?.let(::dateOf),
            discussionUrl = page,
            points = counts.path("score").takeIf { it.isNumber }?.asInt(),
            comments = counts.path("comments").takeIf { it.isNumber }?.asInt(),
            media = video?.let { FeedMedia(it, videoTypeOf(it), null, null) },
            sensitive = marked,
        )
    }

    /** A post's first line, as plain text, for a title: the Markdown read and its marks dropped. */
    private fun firstLineOf(body: String): String? {
        val line = body.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        return FeedText.plain(renderer.render(parser.parse(line))).ifBlank { null }?.let { FeedText.clip(it, FIRST_LINE) }
    }

    private fun isWeb(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

    /** A file a `<video>` plays, by what its address ends in; a page that shows a video - YouTube's - is a link. */
    private fun videoTypeOf(url: String): String? = when (url.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "webm" -> "video/webm"
        else -> null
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

        /** How much of a post's first line titles a post that came without one. */
        private const val FIRST_LINE = 140

        private val NAME = Regex("^[A-Za-z0-9_]{1,100}$")

        /** Where each kind keeps the API read here: Lemmy's v3, and PieFed's Lemmy-shaped alpha. */
        fun apiOf(kind: FeedSourceKind?): String = if (kind == FeedSourceKind.PIEFED) "/api/alpha" else "/api/v3"

        private fun called(kind: FeedSourceKind): String = if (kind == FeedSourceKind.PIEFED) "PieFed" else "Lemmy"

        /** A post's Markdown as HTML, with any HTML it carries escaped rather than kept: what a stranger wrote is untrusted. */
        private val parser: Parser = Parser.builder().build()
        private val renderer: HtmlRenderer = HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true).build()

        /** A PieFed feed's or topic's name: a topic may carry a hyphen, `arts-craft`. */
        private val GROUP = Regex("^[A-Za-z0-9_-]{1,100}$")

        /**
         * What a person typed or pasted, as a source's listing: a server, what
         * on it ([reads], a community where left out), and a community as
         * `technology`, `!technology@lemmy.ml`, `technology@lemmy.ml` or its
         * address, `https://lemmy.ml/c/technology` - or a PieFed feed or topic
         * as its name or address (`/f/name`, `/topic/name`). A listing of the
         * whole server takes no name, and whatever was typed for one is dropped.
         */
        fun listingOf(
            instance: String?,
            community: String?,
            sort: FeedLemmySort?,
            kind: FeedSourceKind = FeedSourceKind.LEMMY,
            reads: FeedLemmyReads? = null,
            sensitive: Boolean? = null,
        ): LemmyListing {
            val server = FediverseApi.instanceOf(instance)
            val here = FediverseApi.hostOf(server)
            val what = reads ?: FeedLemmyReads.COMMUNITY
            if (what.piefedOnly && kind != FeedSourceKind.PIEFED) throw FeedSourceInvalidException("Only a PieFed server has a Popular listing, feeds and topics")
            val target = when (what) {
                FeedLemmyReads.COMMUNITY -> communityOf(community, here, kind)
                FeedLemmyReads.FEED -> groupOf(community, here, "f", "feed")
                // A topic is a server's own, never federated: an address on another server names the same topic here.
                FeedLemmyReads.TOPIC -> groupOf(community, here, "topic", "topic").substringBefore('@')
                else -> null
            }
            return LemmyListing(server, target, sort ?: FeedLemmySort.HOT, kind, what, sensitive ?: false)
        }

        private fun communityOf(community: String?, here: String, kind: FeedSourceKind): String {
            val said = community?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("A ${called(kind)} source needs a community: technology, or technology@lemmy.ml")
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
            return if (elsewhere == null) name.lowercase() else "${name.lowercase()}@$elsewhere"
        }

        /** A feed's or topic's name, as typed, `name@server`, or its address on a PieFed server: `/f/name`, `/topic/name`. */
        private fun groupOf(said: String?, here: String, segment: String, called: String): String {
            val typed = said?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("A PieFed $called source needs the $called's name")
            val (name, far) = if (typed.startsWith("http://") || typed.startsWith("https://")) {
                val uri = runCatching { URI(typed) }.getOrNull()
                val parts = uri?.path?.trim('/')?.split('/').orEmpty()
                val at = parts.indexOf(segment)
                val inner = parts.getOrNull(at + 1)?.takeIf { at >= 0 }?.split('@')
                    ?: throw FeedSourceInvalidException("\"$typed\" is not a $called's address")
                inner[0] to (inner.getOrNull(1) ?: uri?.host)
            } else {
                val parts = typed.removePrefix("~").removePrefix("/$segment/").removePrefix("$segment/").split('@')
                if (parts.size > 2) throw FeedSourceInvalidException("\"$typed\" is not a $called's name")
                parts[0] to parts.getOrNull(1)
            }
            if (!GROUP.matches(name)) throw FeedSourceInvalidException("\"$typed\" is not a $called's name")
            val elsewhere = far?.lowercase()?.takeIf { it.isNotBlank() && it != here }
            return if (elsewhere == null) name.lowercase() else "${name.lowercase()}@$elsewhere"
        }

        /** What a Lemmy or PieFed source is called when nobody names it: the community as Lemmy writes it, or the listing and its server. */
        fun nameOf(listing: LemmyListing): String {
            val host = FediverseApi.hostOf(listing.instance)
            val target = listing.community.orEmpty()
            return when (listing.reads) {
                FeedLemmyReads.COMMUNITY -> if (target.contains('@')) "!$target" else "!$target@$host"
                FeedLemmyReads.LOCAL -> "$host · Local"
                FeedLemmyReads.ALL -> "$host · All"
                FeedLemmyReads.POPULAR -> "$host · Popular"
                FeedLemmyReads.FEED -> if (target.contains('@')) "~$target" else "~$target@$host"
                FeedLemmyReads.TOPIC -> "$host · topic $target"
            }
        }

        fun listingOf(source: FeedSource): LemmyListing {
            val reads = source.lemmyReads ?: FeedLemmyReads.COMMUNITY
            return LemmyListing(
                source.fediverseInstance.orEmpty(),
                if (reads.named) source.fediverseTarget.orEmpty() else null,
                source.lemmySort ?: FeedLemmySort.HOT,
                source.kind,
                reads,
                source.fediverseSensitive,
            )
        }

        /** Writes [listing] onto [source], whole: what an add and an edit both do. */
        fun keep(listing: LemmyListing, source: FeedSource) {
            source.fediverseInstance = listing.instance
            source.fediverseTarget = listing.community
            source.lemmySort = listing.sort
            source.lemmyReads = listing.reads
            source.fediverseSensitive = listing.sensitive
        }
    }
}
