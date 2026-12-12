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

    /** The article for [item], from what it holds where that is enough, else from its page. */
    fun of(item: FeedItem): FeedArticle {
        item.article?.let { held -> return FeedArticle(held, item.articleText.orEmpty(), fromFeed = false) }
        /*
         * A post that is its own page - a Mastodon post, a Lemmy text post - is
         * the whole of itself, however short: its link is the post, whose page
         * is the server's application rather than an article to read instead.
         */
        val whole = item.discussionUrl != null && item.link == item.discussionUrl
        val carried = item.content?.takeIf { whole || FeedText.plain(it).length >= CARRIED_ENOUGH }
        if (carried != null) return FeedArticle(carried, FeedText.plain(carried), fromFeed = true)
        val link = item.link ?: return fallback(item, null)
        return try {
            val page = fetcher.fetch(link, "text/html, application/xhtml+xml;q=0.9, */*;q=0.1")
            val extracted = extract(page.url, String(page.bytes, Charsets.UTF_8))
                ?: return fallback(item, "The page holds no article Readability could find.")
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

    /** What the feed itself said, where nothing better could be had. */
    private fun fallback(item: FeedItem, problem: String?): FeedArticle {
        val html = item.content ?: item.summary?.let { "<p>${org.jsoup.nodes.Entities.escape(it)}</p>" } ?: ""
        return FeedArticle(html, FeedText.plain(html), fromFeed = true, problem = problem)
    }

    private companion object {
        /**
         * How much text an entry has to carry to be read as it is rather than
         * fetched: a format of what a summary line is, not a behaviour. Below it
         * a feed is giving a teaser, above it the article.
         */
        const val CARRIED_ENOUGH = 600
    }
}
