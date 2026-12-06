package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.connection.RedditApi
import io.mszymanski.orknux.connector.connection.RedditApiException
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Which posts a Reddit source lists (`FeedRedditSort`). */
enum class FeedRedditSort(val asked: String) { HOT("hot"), NEW("new"), TOP("top") }

/** The time range a TOP listing covers (`FeedRedditTime`). */
enum class FeedRedditTime(val asked: String) { DAY("day"), WEEK("week"), MONTH("month"), YEAR("year"), ALL("all") }

/** What a Reddit source reads: a subreddit or a user's posts, or a search - of all of Reddit or within one subreddit. */
data class RedditListing(
    /** `r/name` or `u/name`; null for a search of all of Reddit. */
    val target: String?,
    val query: String?,
    val sort: FeedRedditSort,
    val time: FeedRedditTime?,
    val nsfw: Boolean,
)

/** One post as Reddit answered it, read down to what an item keeps. */
data class RedditPost(
    val id: String,
    val title: String,
    val permalink: String,
    /** Where a link post points; the thread itself for a self post. */
    val url: String,
    val selfText: String?,
    /** Reddit's own HTML of a self post's text, already escaped as Reddit escapes it. */
    val selfHtml: String?,
    val author: String?,
    val points: Int?,
    val comments: Int?,
    val created: OffsetDateTime?,
    val nsfw: Boolean,
    val self: Boolean,
)

/**
 * A Reddit listing read through a Reddit connection: what to ask for, and what
 * the answer says, down to the posts a feed keeps.
 *
 * The asking itself - the app's token, the GET, Reddit's rate limits, the proxy
 * rules - is the connection module's [RedditApi], which is where the app's
 * secret is read; this side never holds it. A refusal there arrives here as
 * [RedditUnavailableException] where the connection cannot be used and as
 * [RedditRefusedException] where Reddit said no, and the source shows either.
 */
@Component
class RedditClient(
    private val api: RedditApi,
    private val mapper: ObjectMapper,
) {

    /** The posts [listing] finds now, newest as Reddit orders them, read with [connectionId] on behalf of [workspaceId]. */
    fun posts(connectionId: Long, workspaceId: Long, listing: RedditListing, limit: Int): List<RedditPost> {
        val answer = try {
            api.get(connectionId, pathOf(listing, limit), workspaceId)
        } catch (refused: RedditApiException) {
            val reason = refused.message.orEmpty()
            throw if (refused.unavailable) RedditUnavailableException(reason) else RedditRefusedException(reason)
        }
        val read = runCatching { mapper.readTree(answer) }.getOrNull() ?: throw RedditRefusedException("Reddit answered something that is not JSON")
        return read.path("data").path("children").values().mapNotNull { child -> postOf(child.path("data")) }
            .filter { listing.nsfw || !it.nsfw }
    }

    private fun pathOf(listing: RedditListing, limit: Int): String {
        val time = (listing.time ?: FeedRedditTime.WEEK).asked
        val common = "limit=$limit&raw_json=1" + if (listing.sort == FeedRedditSort.TOP) "&t=$time" else ""
        val target = listing.target
        val query = listing.query?.trim()?.ifEmpty { null }
        return when {
            query != null && target != null && target.startsWith("r/") ->
                "/${encodePath(target)}/search?q=${encode(query)}&restrict_sr=1&sort=${listing.sort.asked}&type=link&$common"
            query != null -> "/search?q=${encode(query)}&sort=${listing.sort.asked}&type=link&$common"
            target != null && target.startsWith("u/") ->
                "/user/${encode(target.removePrefix("u/"))}/submitted?sort=${listing.sort.asked}&$common"
            target != null -> "/${encodePath(target)}/${listing.sort.asked}?$common"
            else -> throw RedditRefusedException("A Reddit source needs a subreddit, a user or a search")
        }
    }

    private fun postOf(node: JsonNode): RedditPost? {
        val id = node.path("name").stringValue(null) ?: node.path("id").stringValue(null) ?: return null
        val permalink = node.path("permalink").stringValue(null)?.let { REDDIT + it } ?: return null
        val self = node.path("is_self").asBoolean(false)
        return RedditPost(
            id = id,
            title = node.path("title").stringValue(null) ?: return null,
            permalink = permalink,
            url = if (self) permalink else node.path("url").stringValue(null) ?: permalink,
            selfText = node.path("selftext").stringValue(null)?.ifBlank { null },
            selfHtml = node.path("selftext_html").stringValue(null)?.ifBlank { null },
            author = node.path("author").stringValue(null),
            points = node.path("score").takeIf { it.isNumber }?.asInt(),
            comments = node.path("num_comments").takeIf { it.isNumber }?.asInt(),
            created = node.path("created_utc").takeIf { it.isNumber }?.asDouble()?.let {
                OffsetDateTime.ofInstant(Instant.ofEpochSecond(it.toLong()), ZoneOffset.UTC)
            },
            nsfw = node.path("over_18").asBoolean(false),
            self = self,
        )
    }

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

    /** `r/Local LLaMA` as a path: each part encoded, the slash kept. */
    private fun encodePath(target: String): String = target.split('/').joinToString("/") { encode(it) }

    companion object {
        /** Where a permalink is read from; Reddit's own pages, not the API host. */
        const val REDDIT = "https://www.reddit.com"
    }
}

/** Reddit said no, or could not be asked; the sentence says which, and the source shows it. */
class RedditRefusedException(reason: String) : RuntimeException(reason), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}
