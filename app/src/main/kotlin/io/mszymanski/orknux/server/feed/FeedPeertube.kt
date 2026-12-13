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
import java.time.OffsetDateTime

/** What a PeerTube source lists (`FeedPeertubeListing`). */
enum class FeedPeertubeListing {
    /** One channel's videos, newest first. */
    CHANNEL,

    /** One account's videos, from every channel it has, newest first. */
    ACCOUNT,

    /** The videos carrying a tag, as the server knows them, newest first. */
    TAG,

    /** The server's own videos, newest first. */
    LOCAL,

    /** What the server shows as trending, its own and those it federates. */
    TRENDING,
}

/** What a PeerTube source reads: a server, what on it, and the channel, account or tag that needs one. */
data class PeertubeListing(
    /** The server's base address: `https://framatube.org`. */
    val instance: String,
    val listing: FeedPeertubeListing,
    /** A channel or account as `name` or `name@server`, a tag without its `#`; null on LOCAL and TRENDING. */
    val target: String?,
)

/**
 * PeerTube as a feed: a channel's videos, an account's, a tag's, or a
 * server's own or trending ones, read through its public REST API with no
 * account ([FediverseApi]) - every listing asked here answers without one on
 * the servers tried (framatube.org, tilvids.com, peertube.tv, on 7.x). Each
 * video is an entry known by its address, so a video read again is the item
 * already held, its likes and comments brought up to date.
 *
 * A video's entry is its thumbnail, its name, its length and views in its
 * summary, its likes as its score and its comments as its comments. The pane
 * shows the large thumbnail linking to the video's page, a Watch link, and the
 * description, rendered from its Markdown with any HTML in it escaped.
 *
 * **The video is not embedded**, though PeerTube offers a player at
 * `/videos/embed/{id}` that its servers let anybody frame. Two things refuse it
 * here, both on purpose: the interface's Content-Security-Policy allows a
 * frame only from the server itself (`frame-src 'self'`), and every article is
 * sanitized without iframes ([FeedText.sanitize]). Letting one in would be
 * letting a frame from any server somebody names into every page of the
 * product. The pane plays the video's own file in a `<video>` element instead
 * ([filesOf], asked when the entry is opened), which the policy's
 * `media-src https:` allows and which runs nothing of the server's.
 *
 * NSFW videos are left out, as Lemmy's NSFW posts are: asked `nsfw=false`, and
 * skipped where a server answers one anyway.
 */
@Component
class FeedPeertube(
    private val api: FediverseApi,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /** The entries [listing] finds now, in its order. Throws [FediverseRefusedException] where the server says no. */
    fun entries(listing: PeertubeListing): List<FeedEntry> {
        val base = listing.instance
        val host = FediverseApi.hostOf(base)
        val count = "count=${tuning[Tunable.FEED_FEDIVERSE_POSTS].coerceIn(1, MOST_VIDEOS)}"
        val target = listing.target.orEmpty()
        val path = when (listing.listing) {
            FeedPeertubeListing.LOCAL -> "/api/v1/videos?isLocal=true&sort=-publishedAt&nsfw=false&$count"
            FeedPeertubeListing.TRENDING -> "/api/v1/videos?sort=-trending&nsfw=false&$count"
            FeedPeertubeListing.CHANNEL -> "/api/v1/video-channels/${handle(target)}/videos?sort=-publishedAt&nsfw=false&$count"
            FeedPeertubeListing.ACCOUNT -> "/api/v1/accounts/${handle(target)}/videos?sort=-publishedAt&nsfw=false&$count"
            FeedPeertubeListing.TAG -> "/api/v1/search/videos?tagsOneOf=${encode(target)}&sort=-publishedAt&nsfw=false&$count"
        }
        val answer = try {
            api.get(base, path)
        } catch (refused: FediverseRefusedException) {
            if (refused.message.orEmpty().contains(" answered 404")) {
                when (listing.listing) {
                    FeedPeertubeListing.CHANNEL -> throw FediverseRefusedException(base, "$host knows no channel $target")
                    FeedPeertubeListing.ACCOUNT -> throw FediverseRefusedException(base, "$host knows no account @$target")
                    else -> throw refused
                }
            }
            throw refused
        }
        val videos = answer.path("data").takeIf { it.isArray }
            ?: throw FediverseRefusedException(base, "$host answered something that is not a list of videos")
        return videos.values().mapNotNull { videoOf(base, it) }.distinctBy { it.guid }
    }

    private fun videoOf(instance: String, video: JsonNode): FeedEntry? {
        if (video.path("nsfw").asBoolean(false)) return null
        val page = video.path("url").stringValue(null)?.takeIf(::isWeb)
            ?: video.path("uuid").stringValue(null)?.let { "$instance/videos/watch/$it" }
            ?: return null
        val name = video.path("name").stringValue(null)?.let(FeedText::plain)?.ifBlank { null } ?: return null
        val thumbnails = video.path("thumbnails").values().mapNotNull { one ->
            val url = one.path("fileUrl").stringValue(null)?.takeIf(::isWeb) ?: return@mapNotNull null
            one.path("width").asInt(0) to url
        }.sortedBy { it.first }
        // The paths are on the server listing it, which keeps a copy of every video it shows.
        val small = thumbnails.firstOrNull { it.first >= SMALL_WIDTH }?.second ?: thumbnails.lastOrNull()?.second
            ?: video.path("thumbnailPath").stringValue(null)?.let { instance + it }
        val large = thumbnails.lastOrNull { it.first <= LARGE_WIDTH }?.second ?: thumbnails.lastOrNull()?.second
            ?: video.path("previewPath").stringValue(null)?.let { instance + it } ?: small
        val seconds = video.path("duration").takeIf { it.isNumber }?.asInt()
        val length = seconds?.let(::lengthOf)
        val views = video.path("views").takeIf { it.isNumber }?.asInt()
        val live = video.path("isLive").asBoolean(false)
        val description = video.path("description").stringValue(null)?.trim()?.ifEmpty { null }
            ?: video.path("truncatedDescription").stringValue(null)?.trim()?.ifEmpty { null }
        val described = description?.let { renderer.render(parser.parse(it)) }
        val watch = Entities.escape(page)
        val where = runCatching { URI(page).host }.getOrNull() ?: FediverseApi.hostOf(instance)
        val shown = buildString {
            if (large != null) append("""<p><a href="$watch"><img src="${Entities.escape(large)}" alt="${Entities.escape(name)}"></a></p>""")
            append("""<p><a href="$watch">▶ ${if (live) "Watch live" else "Watch"} on ${Entities.escape(where)}""")
            if (length != null && !live) append(" ($length)")
            append("</a></p>")
            if (described != null) append(described)
        }
        val channel = video.path("channel")
        val channelName = channel.path("displayName").stringValue(null)?.trim()?.ifEmpty { null }
        val handle = channel.path("name").stringValue(null)?.let { called ->
            channel.path("host").stringValue(null)?.let { "@$called@$it" } ?: "@$called"
        }
        val said = listOfNotNull(
            if (live) "Live" else length,
            views?.let { if (it == 1) "1 view" else "$it views" },
            described?.let(FeedText::plain)?.ifBlank { null },
        ).joinToString(" · ")
        return FeedEntry(
            guid = FeedText.guidOf("peertube:$page", null, name),
            title = FeedText.clip(name, FeedItem.TITLE_LENGTH),
            link = page,
            summary = said.ifBlank { null }?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = FeedText.sanitize(shown, page).ifBlank { null },
            author = listOfNotNull(channelName, handle).joinToString(" ").ifBlank { null }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = small,
            publishedAt = (video.path("originallyPublishedAt").stringValue(null) ?: video.path("publishedAt").stringValue(null))
                ?.let { runCatching { OffsetDateTime.parse(it) }.getOrNull() },
            // The video's page is its own: the pane shows what is held, and Open original goes to it.
            discussionUrl = page,
            points = video.path("likes").takeIf { it.isNumber }?.asInt(),
            comments = video.path("comments").takeIf { it.isNumber }?.asInt(),
        )
    }

    /**
     * The files a video can be played from in the reading pane, largest first:
     * its web videos (`files`), else the fragmented MP4s its HLS playlist is
     * made of, each a whole file a `<video>` element plays as it is - so no HLS
     * player is needed. Asked of the server the source reads, which knows every
     * video it lists, by the id at the end of the video's page (a uuid or the
     * short one `/w/` addresses carry). Nothing where the video is live, or the
     * server answers no files; the pane keeps its Watch link either way.
     */
    fun filesOf(instance: String, page: String): List<FeedVideoFile> {
        val id = runCatching { URI(page).path }.getOrNull()?.trimEnd('/')?.substringAfterLast('/')
            ?.takeIf { VIDEO_ID.matches(it) } ?: return emptyList()
        val video = api.get(instance, "/api/v1/videos/$id")
        if (video.path("isLive").asBoolean(false)) return emptyList()
        fun playable(files: List<JsonNode>) = files.mapNotNull { file ->
            val url = file.path("fileUrl").stringValue(null)?.takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            val height = file.path("resolution").path("id").asInt(0)
            // An audio-only rendition, resolution 0, is not a video to show - and a server may keep only that as a web video.
            if (height <= 0) return@mapNotNull null
            FeedVideoFile(url, height, file.path("resolution").path("label").stringValue(null) ?: "${height}p", typeOf(url))
        }.distinctBy { it.height }.sortedByDescending { it.height }
        return playable(video.path("files").values().toList())
            .ifEmpty { playable(video.path("streamingPlaylists").values().flatMap { it.path("files").values() }) }
    }

    private fun typeOf(url: String): String = if (url.substringBefore('?').endsWith(".webm")) "video/webm" else "video/mp4"

    /** A channel or account as a path segment: `name` or `name@server`, the `@` kept, as PeerTube writes a handle. */
    private fun handle(target: String): String = encode(target).replace("%40", "@")

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

    private fun isWeb(url: String): Boolean = url.startsWith("https://") || url.startsWith("http://")

    companion object {
        /** The most videos PeerTube gives in one page; it refuses a larger count. */
        private const val MOST_VIDEOS = 100

        /** Formats: the smallest thumbnail wide enough for an entry's picture, and the largest the pane needs. */
        private const val SMALL_WIDTH = 280
        private const val LARGE_WIDTH = 1280

        private val NAME = Regex("^[A-Za-z0-9_.-]{1,100}$")

        /** A video's id as its page ends: a uuid, or the short id `/w/` addresses use. */
        private val VIDEO_ID = Regex("^[A-Za-z0-9-]{8,40}$")
        private val TAG = Regex("^[\\p{L}\\p{N}_ .+-]{1,100}$")

        /** A description's Markdown as HTML, with any HTML it carries escaped: what a stranger wrote is untrusted. */
        private val parser: Parser = Parser.builder().build()
        private val renderer: HtmlRenderer = HtmlRenderer.builder().escapeHtml(true).sanitizeUrls(true).build()

        /** A length as a player shows it: `4:05`, `1:02:03`. */
        fun lengthOf(seconds: Int): String {
            val hours = seconds / 3600
            val minutes = seconds % 3600 / 60
            val rest = seconds % 60
            return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, rest) else "%d:%02d".format(minutes, rest)
        }

        /**
         * What a person typed or pasted, as a source's listing: a server, what
         * on it, and for a channel `name`, `name@server` or its address
         * (`https://framatube.org/c/name`, `.../video-channels/name`), for an
         * account `@name`, `name@server` or its address (`.../a/name`,
         * `.../accounts/name`), for a tag `#linux` or `linux`.
         */
        fun listingOf(instance: String?, listing: FeedPeertubeListing?, target: String?): PeertubeListing {
            val server = FediverseApi.instanceOf(instance)
            val here = FediverseApi.hostOf(server)
            val chosen = listing ?: throw FeedSourceInvalidException("A PeerTube source needs what to read: a channel, an account, a tag, the server's own videos or its trending ones")
            val said = target?.trim()?.ifEmpty { null }
            return when (chosen) {
                FeedPeertubeListing.LOCAL, FeedPeertubeListing.TRENDING -> PeertubeListing(server, chosen, null)
                FeedPeertubeListing.TAG -> {
                    val tag = said?.removePrefix("#")?.trim()?.ifEmpty { null } ?: throw FeedSourceInvalidException("A tag source needs the tag: #linux")
                    if (!TAG.matches(tag)) throw FeedSourceInvalidException("\"$said\" is not a tag: write it as #linux")
                    PeertubeListing(server, chosen, tag)
                }
                FeedPeertubeListing.CHANNEL, FeedPeertubeListing.ACCOUNT -> {
                    val channel = chosen == FeedPeertubeListing.CHANNEL
                    val example = if (channel) "name@framatube.org" else "@name@framatube.org"
                    val given = said ?: throw FeedSourceInvalidException(if (channel) "A channel source needs the channel: $example" else "An account source needs the account: $example")
                    val (name, far) = if (given.startsWith("http://") || given.startsWith("https://")) {
                        val uri = runCatching { URI(given) }.getOrNull()
                        val parts = uri?.path?.trim('/')?.split('/').orEmpty()
                        val marks = if (channel) setOf("c", "video-channels") else setOf("a", "accounts")
                        val at = parts.indexOfFirst { it in marks }
                        val inner = parts.getOrNull(at + 1)?.takeIf { at >= 0 }?.split('@')
                            ?: throw FeedSourceInvalidException("\"$given\" is not ${if (channel) "a channel's" else "an account's"} address: write it as $example")
                        inner[0] to (inner.getOrNull(1) ?: uri?.host)
                    } else {
                        val parts = given.removePrefix("@").split('@')
                        if (parts.size > 2) throw FeedSourceInvalidException("\"$given\" is not ${if (channel) "a channel" else "an account"}: write it as $example")
                        parts[0] to parts.getOrNull(1)
                    }
                    if (!NAME.matches(name)) throw FeedSourceInvalidException("\"$given\" is not ${if (channel) "a channel" else "an account"}: write it as $example")
                    val elsewhere = far?.lowercase()?.takeIf { it.isNotBlank() && it != here }
                    PeertubeListing(server, chosen, if (elsewhere == null) name else "$name@$elsewhere")
                }
            }
        }

        /** What a PeerTube source is called when nobody names it. */
        fun nameOf(listing: PeertubeListing): String {
            val host = FediverseApi.hostOf(listing.instance)
            val target = listing.target.orEmpty()
            val handle = if (target.contains('@')) target else "$target@$host"
            return when (listing.listing) {
                FeedPeertubeListing.CHANNEL -> handle
                FeedPeertubeListing.ACCOUNT -> "@$handle"
                FeedPeertubeListing.TAG -> "#$target on $host"
                FeedPeertubeListing.LOCAL -> "$host, its own videos"
                FeedPeertubeListing.TRENDING -> "$host, trending"
            }
        }

        fun listingOf(source: FeedSource): PeertubeListing =
            PeertubeListing(source.fediverseInstance.orEmpty(), source.peertubeListing ?: FeedPeertubeListing.LOCAL, source.fediverseTarget)
    }
}

/** One file a video can be played from: its address, its height, what PeerTube calls it (`720p`), and its type. */
data class FeedVideoFile(val url: String, val height: Int, val label: String, val type: String)
