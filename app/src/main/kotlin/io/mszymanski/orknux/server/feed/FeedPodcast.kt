package io.mszymanski.orknux.server.feed

import com.rometools.modules.itunes.EntryInformation
import com.rometools.modules.itunes.FeedInformation
import com.rometools.modules.itunes.ITunes
import com.rometools.modules.mediarss.MediaEntryModule
import com.rometools.modules.mediarss.MediaModule
import com.rometools.modules.mediarss.types.MediaContent
import com.rometools.modules.mediarss.types.UrlReference
import com.rometools.rome.feed.synd.SyndEntry
import com.rometools.rome.feed.synd.SyndFeed

/**
 * A podcast episode's audio or video, as an item carries it: where it is, what
 * it is, and what the feed's iTunes tags say about it. Audio is played in the
 * player docked at the bottom of the page; a video (`video/` in [type]) in the
 * reading pane, where there is room to watch it.
 */
data class FeedMedia(
    val url: String,
    val type: String?,
    val bytes: Long?,
    val durationSeconds: Int?,
    val episode: Int? = null,
    val season: Int? = null,
    val explicit: Boolean? = null,
)

/**
 * Podcasts, read through Rome's own modules rather than out of the XML: the
 * enclosure Rome already parses, the iTunes namespace (`itunes:duration`,
 * `itunes:image`, `itunes:episode`, ...) and Media RSS, which some shows use
 * for their audio and many news feeds for their pictures.
 */
object FeedPodcast {

    /** What the address of an enclosure that names no type ends with, where it is audio. */
    private val VIDEO_ENDINGS = Regex("\\.(mp4|m4v|webm|mov)$", RegexOption.IGNORE_CASE)
    private val AUDIO_ENDINGS = Regex("\\.(mp3|m4a|m4b|aac|ogg|oga|opus|wav|flac)$", RegexOption.IGNORE_CASE)

    /**
     * Whether a source is a podcast: at least half of what it holds are
     * episodes to listen to - a feed of videos is a feed of videos. Read off the items rather than kept, so a news feed that
     * carried one recording among its articles stays a news feed, and a show
     * that moved its audio elsewhere stops being drawn as one.
     */
    fun isPodcast(episodes: Int, items: Int): Boolean = episodes > 0 && episodes * 2 >= items

    /** The audio [entry] carries, from its enclosures or its Media RSS content; null where it carries none. */
    fun mediaOf(entry: SyndEntry, absolute: (String) -> String): FeedMedia? {
        val itunes = entry.getModule(ITunes.URI) as? EntryInformation
        // Audio first: a show that offers both is listened to; a video podcast is one that offers only video.
        val enclosure = entry.enclosures.orEmpty().firstOrNull { audio(it.type, it.url) }
            ?: entry.enclosures.orEmpty().firstOrNull { video(it.type, it.url) }
        val (url, type, bytes) = if (enclosure != null) {
            Triple(enclosure.url, enclosure.type, enclosure.length.takeIf { it > 0 })
        } else {
            val content = contentsOf(entry).firstOrNull { (it.medium == "audio" || audio(it.type, urlOf(it))) && urlOf(it) != null }
                ?: contentsOf(entry).firstOrNull { (it.medium == "video" || video(it.type, urlOf(it))) && urlOf(it) != null }
                ?: return null
            Triple(urlOf(content), content.type, content.fileSize?.takeIf { it > 0 })
        }
        val address = url?.trim()?.ifEmpty { null }?.let(absolute) ?: return null
        if (address.length > FeedSource.URL_LENGTH) return null
        val seconds = itunes?.duration?.milliseconds?.let { (it / 1000).toInt() }?.takeIf { it > 0 }
        val said = type?.trim()?.ifEmpty { null }
        // A video that says nothing of its type is named by its ending, so the pane knows to show it rather than dock it.
        val named = said ?: if (video(null, address)) (if (address.substringBefore('?').endsWith(".webm", true)) "video/webm" else "video/mp4") else null
        return FeedMedia(
            url = address,
            type = named?.take(FeedItem.MEDIA_TYPE_LENGTH),
            bytes = bytes,
            durationSeconds = seconds,
            episode = itunes?.episode,
            season = itunes?.season,
            explicit = itunes?.explicitNullable,
        )
    }

    /** An episode's own artwork, else its show's: `itunes:image`, then the channel's image. */
    fun artworkOf(entry: SyndEntry, feed: SyndFeed): String? =
        (entry.getModule(ITunes.URI) as? EntryInformation)?.imageUri?.trim()?.ifEmpty { null }
            ?: showArtworkOf(feed)

    fun showArtworkOf(feed: SyndFeed): String? =
        (feed.getModule(ITunes.URI) as? FeedInformation)?.imageUri?.trim()?.ifEmpty { null }
            ?: feed.image?.url?.trim()?.ifEmpty { null }

    /** An episode's notes where the item has no description of its own: `itunes:summary`, else `itunes:subtitle`. */
    fun notesOf(entry: SyndEntry): String? {
        val itunes = entry.getModule(ITunes.URI) as? EntryInformation ?: return null
        return itunes.summary?.trim()?.ifEmpty { null } ?: itunes.subtitle?.trim()?.ifEmpty { null }
    }

    /**
     * A picture Media RSS names for [entry]: a thumbnail, else a content that
     * is an image. Read here because, with the module registered, Rome no
     * longer leaves `media:*` in the entry's foreign markup.
     */
    fun pictureOf(entry: SyndEntry): String? {
        val media = entry.getModule(MediaModule.URI) as? MediaEntryModule ?: return null
        val thumbnails = listOfNotNull(media.metadata) + media.mediaGroups.orEmpty().mapNotNull { it.metadata } +
            media.mediaContents.orEmpty().mapNotNull { it.metadata }
        thumbnails.flatMap { it.thumbnail.orEmpty().toList() }.firstNotNullOfOrNull { it.url?.toString() }?.let { return it }
        return contentsOf(entry).firstOrNull { it.medium == "image" || it.type?.startsWith("image/") == true }?.let(::urlOf)
    }

    private fun contentsOf(entry: SyndEntry): List<MediaContent> {
        val media = entry.getModule(MediaModule.URI) as? MediaEntryModule ?: return emptyList()
        return media.mediaContents.orEmpty().toList() + media.mediaGroups.orEmpty().flatMap { it.contents.orEmpty().toList() }
    }

    private fun urlOf(content: MediaContent): String? = (content.reference as? UrlReference)?.url?.toString()

    private fun video(type: String?, url: String?): Boolean {
        val said = type?.trim()?.lowercase().orEmpty()
        if (said.startsWith("video/")) return true
        if (said.isEmpty() || said == "application/octet-stream") {
            val path = url?.substringBefore('?')?.substringBefore('#') ?: return false
            return VIDEO_ENDINGS.containsMatchIn(path)
        }
        return false
    }

    private fun audio(type: String?, url: String?): Boolean {
        val said = type?.trim()?.lowercase().orEmpty()
        if (said.startsWith("audio/")) return true
        // Some shows say nothing, or octet-stream; the file's ending is what is left to go by.
        if (said.isEmpty() || said == "application/octet-stream") {
            val path = url?.substringBefore('?')?.substringBefore('#') ?: return false
            return AUDIO_ENDINGS.containsMatchIn(path)
        }
        return false
    }
}

/** A place to resume from asked for on an entry that carries no audio. */
class FeedNotAnEpisodeException(val id: Long) :
    RuntimeException("Feed item $id is not a podcast episode"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("id" to id)
}
