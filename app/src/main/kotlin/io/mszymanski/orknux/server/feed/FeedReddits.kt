package io.mszymanski.orknux.server.feed

import org.springframework.stereotype.Component

/**
 * Reddit as a feed: the workspace's Reddit app asked for a listing through
 * [RedditClient], and each post made an entry known by its Reddit id - so a post
 * read again is the item already held, its score and comments brought up to
 * date, never a second row.
 *
 * A post's link is what it points at, which the reading pane reads: the article
 * of a link post, the thread of a self post - whose text is the entry's own
 * content, so the pane shows it without fetching a page Reddit would refuse an
 * anonymous reader. Its thread is kept apart as where Open original goes.
 */
@Component
class FeedReddits(
    private val settings: RedditSettings,
    private val client: RedditClient,
) {

    fun configured(workspaceId: Long): Boolean = settings.appOf(workspaceId).isSuccess

    /** The entries [listing] finds now; throws [RedditUnavailableException] without an app, [RedditRefusedException] where Reddit says no. */
    fun entries(workspaceId: Long, listing: RedditListing): List<FeedEntry> {
        val app = settings.appOf(workspaceId).getOrThrow()
        return client.posts(app, listing, POSTS).map(::entryOf)
    }

    private fun entryOf(post: RedditPost): FeedEntry {
        val text = post.selfText?.let { FeedText.clip(it.trim().replace(Regex("\\s+"), " "), FeedText.SUMMARY_LENGTH) }
        return FeedEntry(
            guid = "reddit:${post.id}",
            title = FeedText.plain(post.title).ifBlank { post.permalink }.take(FeedItem.TITLE_LENGTH),
            link = post.url,
            summary = text,
            // Reddit's HTML of the text arrives already escaped once more, as its API does; unescaped, then sanitized like a feed's.
            content = post.selfHtml?.let { FeedText.sanitize(org.jsoup.parser.Parser.unescapeEntities(it, false), post.permalink) }?.ifBlank { null },
            author = post.author?.let { "u/$it" }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = null,
            publishedAt = post.created,
            discussionUrl = post.permalink,
            points = post.points,
            comments = post.comments,
        )
    }

    companion object {
        /** How many posts a read asks for; Reddit gives at most a hundred a page. */
        const val POSTS = 25

        fun listingOf(source: FeedSource) = RedditListing(
            target = source.redditTarget,
            query = source.redditQuery,
            sort = source.redditSort ?: FeedRedditSort.HOT,
            time = source.redditTime,
            nsfw = source.redditNsfw,
        )

        /**
         * What a person typed or pasted, as a source's target: `r/LocalLLaMA`,
         * `/r/LocalLLaMA/`, `LocalLLaMA`, `u/name`, `/user/name`, or a reddit.com
         * address of either. Null where it names neither - nothing typed is a
         * search of all of Reddit, which needs a query instead.
         */
        fun targetOf(said: String?): String? {
            val text = said?.trim()?.ifEmpty { null } ?: return null
            val path = Regex("^(?:https?://)?(?:[a-z0-9-]+\\.)?reddit\\.com", RegexOption.IGNORE_CASE).replace(text, "")
                .trim('/').split('?')[0]
            val parts = path.split('/').filter { it.isNotBlank() }
            val name = Regex("^[A-Za-z0-9_-]{2,100}$")
            return when {
                parts.size >= 2 && parts[0].equals("r", true) && name.matches(parts[1]) -> "r/${parts[1]}"
                parts.size >= 2 && (parts[0].equals("u", true) || parts[0].equals("user", true)) && name.matches(parts[1]) -> "u/${parts[1]}"
                parts.size == 1 && name.matches(parts[0]) -> "r/${parts[0]}"
                else -> throw FeedSourceInvalidException("\"$text\" is not a subreddit or a user: write it r/name or u/name, or paste its reddit.com address")
            }
        }
    }
}
