package io.mszymanski.orknux.server.feed

import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * What an entry is to look at (`FeedItemType`): what the list's filter chips
 * choose between and the icon at the start of a row says.
 */
enum class FeedItemType {
    /** Everything that is none of the others: an article, a post, a link. */
    NEWS,

    /** An episode: an audio enclosure. */
    AUDIO,

    /** A video enclosure, a PeerTube video, a fediverse post of a video file. */
    VIDEO,

    /** A photo post, a gallery, a picture with a caption under it - a comic, a photo. */
    IMAGE,
}

/**
 * The one place an entry's [FeedItemType] is decided, written on the row
 * whenever it is ([FeedService.merge], a workspace import, [FeedItemTypeSweep])
 * so the list, its mark-all-read and the digest of what it lists all go by the
 * same answer.
 *
 * Kept on the row rather than worked out in the query because two of the
 * rules are not SQL: a picture with a caption is a picture and *little text*,
 * which is the text of the HTML rather than its length, and a Lemmy picture
 * post is told from a text post by the picture its content opens with.
 *
 * "Has a thumbnail" is deliberately not a rule: most news carries one.
 */
object FeedItemTypes {
    fun of(item: FeedItem, source: FeedSourceKind): FeedItemType {
        if (item.mediaUrl != null) return if (item.mediaType?.startsWith("video/") == true) FeedItemType.VIDEO else FeedItemType.AUDIO
        when (source) {
            FeedSourceKind.PEERTUBE -> return FeedItemType.VIDEO
            FeedSourceKind.PIXELFED -> return FeedItemType.IMAGE
            else -> {}
        }
        val content = item.content ?: return FeedItemType.NEWS
        if (FeedArticles.pictureWithCaption(content)) return FeedItemType.IMAGE
        /*
         * A Lemmy or PieFed picture or gallery post is its pictures first and its body under them, and its
         * link is the post itself; a long body does not make it an article.
         */
        val community = source == FeedSourceKind.LEMMY || source == FeedSourceKind.PIEFED
        if (community && item.link != null && item.link == item.discussionUrl && OPENS_WITH_PICTURE.containsMatchIn(content)) return FeedItemType.IMAGE
        return FeedItemType.NEWS
    }

    /** Content that opens with a picture, linked or not, before any word. */
    private val OPENS_WITH_PICTURE = Regex("""^\s*<p>\s*(<a\b[^>]*>\s*)?<img\b""", RegexOption.IGNORE_CASE)
}

/**
 * Types the entries a database held before there was a type and that the
 * migration could not decide in SQL - those carrying a picture - once, at
 * start, a batch at a time. Until it has, such an entry reads as NEWS.
 */
@Component
class FeedItemTypeSweep(
    private val items: FeedItemRepository,
    private val sources: FeedSourceRepository,
    transactions: PlatformTransactionManager,
) {
    private val writing = TransactionTemplate(transactions)
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        runCatching { sweep() }.onFailure { log.warn("Feed entries could not be typed: {}", it.message) }
    }

    /** Types every untyped entry; how many were typed. */
    fun sweep(): Int {
        var typed = 0
        while (true) {
            val done = writing.execute {
                val batch = items.findByTypeIsNull(PageRequest.of(0, BATCH))
                if (batch.isEmpty()) return@execute 0
                val kinds = sources.findAllById(batch.map { it.sourceId }.toSet()).associate { it.id to it.kind }
                batch.forEach { it.type = FeedItemTypes.of(it, kinds[it.sourceId] ?: FeedSourceKind.RSS) }
                items.saveAll(batch)
                batch.size
            } ?: 0
            if (done == 0) break
            typed += done
        }
        if (typed > 0) log.info("Typed {} feed entries", typed)
        return typed
    }

    private companion object {
        const val BATCH = 200
    }
}
