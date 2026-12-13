package io.mszymanski.orknux.server.feed

import com.rometools.rome.feed.synd.SyndEntry
import com.rometools.rome.feed.synd.SyndFeed
import com.rometools.rome.io.SyndFeedInput
import com.rometools.rome.io.XmlReader
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.safety.Safelist
import org.springframework.stereotype.Component
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** One entry as a feed or a workflow said it, before it is a row. */
data class FeedEntry(
    val guid: String,
    val title: String,
    val link: String?,
    val summary: String?,
    /** Sanitized HTML of the whole article, where the source carried it. */
    val content: String?,
    val author: String?,
    val imageUrl: String?,
    val publishedAt: OffsetDateTime?,
    /** Where it is discussed, where that is not [link]: a Lemmy post's page; a Mastodon post's own, which is its link. */
    val discussionUrl: String? = null,
    val points: Int? = null,
    val comments: Int? = null,
    /** A podcast episode's audio, where the entry carries one. */
    val media: FeedMedia? = null,
    /** Whether the server marks it NSFW: kept only where a source asks for such posts, and its pictures hidden until asked. */
    val sensitive: Boolean = false,
)

/** What reading a feed's address found: the feed's own address (after discovery), its title and site, and its entries. */
data class ReadFeed(
    val url: String,
    val title: String?,
    val siteUrl: String?,
    val entries: List<FeedEntry>,
)

/** A feed that could not be read, in words a person can act on. */
class FeedUnreadableException(val url: String, reason: String) :
    RuntimeException("$url could not be read as a feed: $reason"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("url" to url)
}

/**
 * Fetches pages for the feeds: a feed's XML, and an article's HTML.
 *
 * Through [ProxyRouter.builder], as every call out of this application is, so
 * an administrator's proxy rules decide where a feed is fetched from exactly as
 * they decide where a function's `http` goes. Redirects are followed: feeds
 * move, and an address that answers 301 is the most ordinary thing one does.
 *
 * Internal addresses are not refused. A workspace member can already reach
 * them through a function's `orknux.http`, which these rules govern the same
 * way, and a feed on the office network is a reasonable thing to read.
 */
@Component
class FeedFetcher(
    proxies: ProxyRouter,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    private val http: HttpClient = proxies.builder()
        .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    /**
     * The body and what it says it is; throws with the reason where the page
     * could not be had.
     *
     * An address typed without a scheme - `huggingface.co/blog/feed.xml` - is
     * read as a browser's address bar reads it: https first, and http only
     * where https could not be reached at all, so a site answering only on
     * http (or a feed on the office network) is still found. Refused as "not
     * an http or https address" it read as nothing happening.
     */
    fun fetch(url: String, accept: String): Fetched {
        val given = url.trim()
        val bare = !SCHEME.containsMatchIn(given)
        val answer = if (!bare) {
            send(addressOf(url, given), accept, url)
        } else {
            try {
                send(addressOf(url, "https://$given"), accept, null)
            } catch (_: java.io.IOException) {
                send(addressOf(url, "http://$given"), accept, url)
            }
        }
        return read(answer, url)
    }

    private fun addressOf(url: String, candidate: String): URI =
        runCatching { URI(candidate) }.getOrNull()
            ?.takeIf { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() }
            ?: throw FeedUnreadableException(url, "it is not an http or https address")

    /** One request; an IOException is rethrown as it is where [said] is null, for the caller to try another way. */
    private fun send(uri: URI, accept: String, said: String?): HttpResponse<java.io.InputStream> {
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(tuning[Tunable.FEED_FETCH_SECONDS].toLong()))
            .header("Accept", accept)
            // Some sites answer a client that names nobody with a 403; this names the reader honestly.
            .header("User-Agent", USER_AGENT)
            .GET()
            .build()
        return try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (failed: java.io.IOException) {
            if (said == null) throw failed
            throw FeedUnreadableException(said, failed.message ?: failed.javaClass.simpleName)
        } catch (failed: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FeedUnreadableException(said ?: uri.toString(), "it was interrupted")
        }
    }

    private fun read(answer: HttpResponse<java.io.InputStream>, url: String): Fetched {
        val most = tuning[Tunable.FEED_PAGE_MB].toLong() * 1024 * 1024
        val bytes = answer.body().use { it.readNBytes((most + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        if (answer.statusCode() !in 200..299) throw FeedUnreadableException(url, "it answered ${answer.statusCode()}")
        if (bytes.size > most) throw FeedUnreadableException(
            url,
            "it is larger than ${tuning[Tunable.FEED_PAGE_MB]} MB; an administrator can raise that under Admin Settings → Limits → Feeds",
        )
        return Fetched(answer.uri().toString(), answer.headers().firstValue("Content-Type").orElse(""), bytes)
    }

    class Fetched(val url: String, val contentType: String, val bytes: ByteArray) {
        val html: Boolean get() = contentType.lowercase().contains("html")
    }

    private companion object {
        const val CONNECT_SECONDS = 10L
        const val USER_AGENT = "Orknux feed reader"

        /** A scheme written out, `https://`; what an address typed without one lacks. */
        val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    }
}

/**
 * Reads RSS and Atom into [FeedEntry]s, with Rome.
 *
 * Given a page rather than a feed, it looks for the page's
 * `<link rel="alternate" type="application/rss+xml">` - what a browser's feed
 * button reads - and reads that instead, so somebody can paste the site's
 * address they know rather than hunt for the feed's.
 */
@Component
class FeedReader(
    private val fetcher: FeedFetcher,
) {

    /**
     * The feed at [url], or the one the page there names. [guard] is asked
     * about every address on the way - the one given, the one a redirect
     * ended at, the feed a page names - and throws to stop there: what the
     * installation's feed policy ([FeedPolicy]) refuses is not asked for, or,
     * where a redirect took the request there, not kept.
     */
    fun read(url: String, guard: (String) -> Unit = {}): ReadFeed {
        guard(url)
        val fetched = fetcher.fetch(url, ACCEPT)
        guard(fetched.url)
        parsed(fetched)?.let { return it }
        // Not a feed: a page, perhaps, naming its feed.
        val page = runCatching { Jsoup.parse(String(fetched.bytes, Charsets.UTF_8), fetched.url) }.getOrNull()
        val named = page?.let(::alternateOf)
            ?: throw FeedUnreadableException(url, "it is neither RSS nor Atom, and names no feed of its own")
        guard(named)
        val again = fetcher.fetch(named, ACCEPT)
        guard(again.url)
        return parsed(again) ?: throw FeedUnreadableException(named, "it is neither RSS nor Atom")
    }

    /** The feed in [fetched], or null where it is not one. */
    private fun parsed(fetched: FeedFetcher.Fetched): ReadFeed? {
        val feed: SyndFeed = runCatching {
            SyndFeedInput().apply { isAllowDoctypes = false }.build(XmlReader(ByteArrayInputStream(fetched.bytes)))
        }.getOrNull() ?: return null
        return ReadFeed(
            url = fetched.url,
            title = feed.title?.trim()?.ifEmpty { null },
            siteUrl = feed.link?.trim()?.ifEmpty { null },
            entries = feed.entries.mapNotNull { entryOf(it, feed, fetched.url) },
        )
    }

    private fun alternateOf(page: Document): String? =
        page.select("link[rel~=(?i)alternate][type~=(?i)(rss|atom)\\+xml][href]").firstOrNull()?.absUrl("href")?.ifBlank { null }

    private fun entryOf(entry: SyndEntry, feed: SyndFeed, base: String): FeedEntry? {
        val link = entry.link?.trim()?.ifEmpty { null }?.let { absolute(it, base) }
        val title = FeedText.plain(entry.title).ifBlank { null }
        val media = FeedPodcast.mediaOf(entry) { absolute(it, base) }
        // An episode with no description of its own has its notes in the iTunes tags.
        val description = entry.description?.value ?: FeedPodcast.notesOf(entry)
        val content = entry.contents.orEmpty().mapNotNull { it.value }.maxByOrNull { it.length }
        val summary = FeedText.plain(description ?: content).ifBlank { null }
        val heading = title ?: summary?.take(FeedText.TITLE_FROM_SUMMARY) ?: return null
        val image = entry.enclosures.orEmpty().firstOrNull { it.type?.startsWith("image/") == true }?.url
            // An episode's artwork, or its show's: what the player and the list draw beside it.
            ?: media?.let { FeedPodcast.artworkOf(entry, feed) }
            ?: FeedPodcast.pictureOf(entry)
            ?: entry.foreignMarkup.orEmpty()
                .firstOrNull { it.name in setOf("thumbnail", "content") && it.getAttributeValue("url") != null }
                ?.getAttributeValue("url")
        return FeedEntry(
            guid = FeedText.guidOf(entry.uri, link, heading),
            title = heading,
            link = link,
            summary = summary?.let { FeedText.clip(it, FeedText.SUMMARY_LENGTH) },
            content = (content ?: description)?.let { FeedText.sanitize(it, link ?: base) }?.ifBlank { null },
            author = entry.author?.trim()?.ifEmpty { null }?.take(FeedItem.AUTHOR_LENGTH),
            imageUrl = image?.let { absolute(it, base) },
            publishedAt = (entry.publishedDate ?: entry.updatedDate)?.toInstant()?.atOffset(ZoneOffset.UTC),
            media = media,
        )
    }

    private fun absolute(href: String, base: String): String =
        runCatching { URI(base).resolve(href.trim()).toString() }.getOrDefault(href.trim())

    private companion object {
        const val ACCEPT = "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.9, text/html;q=0.5, */*;q=0.1"
    }
}

/** The text rules feeds and articles share: plain text from HTML, sanitizing, ids. */
object FeedText {
    /** How long the stored one-paragraph summary may be; a format, matched by the list's one line. */
    const val SUMMARY_LENGTH = 2000
    const val TITLE_FROM_SUMMARY = 120

    /**
     * What may stay in HTML shown on the page: jsoup's relaxed list - text,
     * headings, lists, tables, quotes, code, links and images - with no script,
     * no style, no iframe and no form. Links and images are made absolute so a
     * relative one does not resolve against this server.
     */
    private val SAFE: Safelist = Safelist.relaxed().preserveRelativeLinks(false)

    fun plain(html: String?): String =
        if (html.isNullOrBlank()) "" else Jsoup.parse(html).text().replace(Regex("\\s+"), " ").trim()

    /**
     * HTML that is safe to put on the page: [SAFE], and every link opening in
     * a new tab without telling the site where it was opened from.
     */
    fun sanitize(html: String, base: String): String {
        val clean = Jsoup.clean(html, base, SAFE)
        val body = Jsoup.parseBodyFragment(clean, base)
        body.select("a[href]").forEach { it.attr("target", "_blank").attr("rel", "noopener noreferrer") }
        body.select("img").forEach { it.attr("loading", "lazy").attr("referrerpolicy", "no-referrer") }
        return body.body().html()
    }

    /** The feed's own id, else the link, else a hash of the title - always something stable and short enough to keep. */
    fun guidOf(given: String?, link: String?, title: String): String {
        val chosen = given?.trim()?.ifEmpty { null } ?: link?.trim()?.ifEmpty { null } ?: "title:${hash(title)}"
        return if (chosen.length <= FeedItem.GUID_LENGTH) chosen else "hash:${hash(chosen)}"
    }

    fun clip(text: String, most: Int): String = if (text.length <= most) text else text.take(most - 1).trimEnd() + "…"

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
