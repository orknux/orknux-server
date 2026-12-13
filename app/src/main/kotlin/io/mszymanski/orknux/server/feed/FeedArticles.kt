package io.mszymanski.orknux.server.feed

import net.dankito.readability4j.extended.Readability4JExtended
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** What the reading pane shows: sanitized HTML, the same as text, and where it came from. */
data class FeedArticle(
    val html: String,
    val text: String,
    /** True where the feed itself carried it; false where the page was fetched and reduced. */
    val fromFeed: Boolean,
    /** Why the page could not be read, where the pane falls back on the feed's own line. */
    val problem: String? = null,
)

/**
 * An entry, as something to read.
 *
 * Many feeds carry the whole article (`content:encoded`, Atom's `content`), and
 * then that is what is shown: it is what the publisher meant to be read in a
 * reader. Most carry a line, and then the page at the entry's link is fetched
 * and reduced to its article with Readability - Firefox's Reader View, ported -
 * and the result is kept on the item, so the next reader and the summary read
 * the same text without fetching it again.
 *
 * Either way it is sanitized before it is kept ([FeedText.sanitize]): no
 * script, no style, no iframe, no form, no event handler; links open in a new
 * tab, and images are left pointing where the article points, loaded by the
 * reader's browser without a referrer - which is what opening the article
 * would load anyway.
 */
@Component
class FeedArticles(
    private val fetcher: FeedFetcher,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The article for [item], from what it holds where that is enough, else from its page - unless [fetch] is false, when it is what the feed carried. */
    fun of(item: FeedItem, fetch: Boolean = true): FeedArticle {
        /*
         * A picture with a line under it - a comic, a photo - is the whole entry, and its page is the site
         * around it: Readability finds no article there and takes whatever paragraph it can, which on xkcd was
         * the footer's joke about Netscape. So where the feed carries a picture and little text, and what the
         * page gave has no picture, the feed's own entry is what is shown.
         */
        val picture = item.content?.takeIf { pictureWithCaption(it) }
        item.article?.let { held ->
            if (picture != null && !held.contains("<img", ignoreCase = true)) return FeedArticle(picture, pictureText(picture), fromFeed = true)
            return FeedArticle(held, item.articleText.orEmpty(), fromFeed = false)
        }
        /*
         * A post that is its own page - a Mastodon post, a Lemmy text post - is
         * the whole of itself, however short: its link is the post, whose page
         * is the server's application rather than an article to read instead.
         */
        val whole = item.discussionUrl != null && item.link == item.discussionUrl
        val carried = item.content?.takeIf { whole || FeedText.plain(it).length >= CARRIED_ENOUGH }
        if (carried != null) return FeedArticle(carried, FeedText.plain(carried), fromFeed = true)
        /*
         * A podcast episode's notes are what the show wrote to go with it,
         * however short; its link is the episode's page on the show's site,
         * where Readability finds a player and a menu rather than anything
         * better to read.
         */
        if (item.mediaUrl != null && item.mediaType?.startsWith("video/") != true) return fallback(item, null)
        val link = item.link ?: return fallback(item, null)
        if (!fetch) return fallback(item, null)
        return try {
            val page = fetcher.fetch(link, "text/html, application/xhtml+xml;q=0.9, */*;q=0.1")
            val extracted = extract(page.url, String(page.bytes, Charsets.UTF_8))
                ?: return fallback(item, "The page holds no article Readability could find.")
            if (picture != null && !extracted.html.contains("<img", ignoreCase = true)) return FeedArticle(picture, pictureText(picture), fromFeed = true)
            item.article = extracted.html
            item.articleText = extracted.text
            extracted
        } catch (unread: FeedUnreadableException) {
            log.debug("Article {} not read: {}", link, unread.message)
            fallback(item, unread.message)
        }
    }

    /** Readability's article out of a page's HTML, sanitized; null where it found none. */
    fun extract(url: String, html: String): FeedArticle? {
        val article = runCatching { Readability4JExtended(url, html).parse() }
            .onFailure { log.debug("Readability could not read {}: {}", url, it.message) }
            .getOrNull() ?: return null
        val content = article.content?.takeIf { it.isNotBlank() } ?: return null
        val safe = FeedText.sanitize(content, url)
        val text = article.textContent?.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")?.replace(Regex("\\n\\s*\\n+"), "\n\n")?.trim()
            ?: FeedText.plain(safe)
        if (text.isBlank()) return null
        return FeedArticle(safe, text, fromFeed = false)
    }


    /**
     * A picture's words: its caption, and what its alt and title say - xkcd's joke is in the title. Without
     * them the text is empty, and a summary or a listen has nothing to go on.
     */
    private fun pictureText(html: String): String {
        val described = org.jsoup.Jsoup.parseBodyFragment(html).select("img")
            .flatMap { listOf(it.attr("alt"), it.attr("title")) }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        return (listOf(FeedText.plain(html)) + described).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    /** What the feed itself said, where nothing better could be had. */
    private fun fallback(item: FeedItem, problem: String?): FeedArticle {
        val html = item.content ?: item.summary?.let { "<p>${org.jsoup.nodes.Entities.escape(it)}</p>" } ?: ""
        return FeedArticle(html, FeedText.plain(html), fromFeed = true, problem = problem)
    }

    companion object {
        /**
         * A picture and at most a caption: an entry whose picture is the point, not a teaser for an
         * article. The pane shows such an entry as the feed carried it, and [FeedItemTypes] counts it
         * among the pictures - one rule, so what is listed under Images is what reads as one.
         */
        fun pictureWithCaption(html: String): Boolean =
            html.contains("<img", ignoreCase = true) && FeedText.plain(html).length <= CAPTION_MOST

        /**
         * How much text an entry has to carry to be read as it is rather than
         * fetched: a format of what a summary line is, not a behaviour. Below it
         * a feed is giving a teaser, above it the article.
         */
        private const val CARRIED_ENOUGH = 600

        /** The most text a picture's entry carries and still counts as a caption: a format, as above. */
        private const val CAPTION_MOST = 300
    }
}
