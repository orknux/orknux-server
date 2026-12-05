package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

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
 * Reddit's official API, the two calls a feed needs: an application-only token,
 * and a listing read with it.
 *
 * Written by hand, and that is a decision the "never hand-roll" rule asks to
 * have said: the one Java client there was, JRAW, has not been released since
 * 2018 and targets an API surface Reddit has since changed, and there is no
 * maintained Kotlin or Java client to take instead. What is here is two
 * requests - `client_credentials` against Reddit's token address, and a GET on
 * `oauth.reddit.com` - with nothing negotiated beyond them.
 *
 * Everything goes through [ProxyRouter], as every outbound call here does. The
 * User-Agent is unique and descriptive, as Reddit's rules require of every
 * client - a generic one is refused. A token is kept until shortly before it
 * expires, per app. Reddit's rate headers are read on every answer: when it says
 * nothing is left, the app waits out the reset rather than asking again, and a
 * 429 does the same - the caller writes the refusal on the source.
 */
@Component
class RedditClient(
    private val router: ProxyRouter,
    private val mapper: ObjectMapper,
    @Value("\${orknux.reddit.token-url:https://www.reddit.com/api/v1/access_token}") private val tokenUrl: String = TOKEN_URL,
    @Value("\${orknux.reddit.api-url:https://oauth.reddit.com}") private val apiUrl: String = API_URL,
    @Value("\${orknux.version:unknown}") version: String = "unknown",
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Reddit asks for `<platform>:<app id>:<version> (by <who>)`. */
    private val userAgent = "orknux:feeds:$version (by Orknux)"

    private data class Token(val value: String, val until: Instant)

    /** Tokens by app, the secret hashed so a changed secret is a new key and no secret sits in a map. */
    private val tokens = ConcurrentHashMap<String, Token>()

    /** When an app may ask again, where Reddit said to wait. */
    private val waitUntil = ConcurrentHashMap<String, Instant>()

    /** The posts [listing] finds now, newest as Reddit orders them; throws [RedditRefusedException] where Reddit says no. */
    fun posts(app: RedditApp, listing: RedditListing, limit: Int): List<RedditPost> {
        val key = keyOf(app)
        waitUntil[key]?.let { until ->
            if (until.isAfter(Instant.now())) {
                throw RedditRefusedException("Reddit asked to wait; it may be asked again in ${Duration.between(Instant.now(), until).seconds + 1}s")
            }
            waitUntil.remove(key)
        }
        val answer = get(app, key, pathOf(listing, limit))
        val read = runCatching { mapper.readTree(answer) }.getOrNull() ?: throw RedditRefusedException("Reddit answered something that is not JSON")
        return read.path("data").path("children").values().mapNotNull { child -> postOf(child.path("data")) }
            .filter { listing.nsfw || !it.nsfw }
    }

    private fun get(app: RedditApp, key: String, path: String, again: Boolean = true): String {
        val token = tokenFor(app, key)
        val request = HttpRequest.newBuilder(URI.create(apiUrl.trimEnd('/') + path))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Authorization", "bearer ${token.value}")
            .header("User-Agent", userAgent)
            .header("Accept", "application/json")
            .GET()
            .build()
        val answered = send(request)
        noteRate(key, answered)
        return when (answered.statusCode()) {
            in 200..299 -> answered.body().orEmpty()
            // A token Reddit no longer takes: forget it and ask for a new one, once.
            401 -> if (again) {
                tokens.remove(key)
                get(app, key, path, again = false)
            } else {
                throw RedditRefusedException("Reddit refused the app's token (401)")
            }
            429 -> {
                val wait = secondsOf(answered, "Retry-After") ?: secondsOf(answered, "X-Ratelimit-Reset") ?: DEFAULT_WAIT_SECONDS
                waitUntil[key] = Instant.now().plusSeconds(wait.toLong())
                throw RedditRefusedException("Reddit is rate-limiting this app (429); it may be asked again in ${wait.toLong()}s")
            }
            403 -> throw RedditRefusedException("Reddit refused that listing (403): it may be private, quarantined or banned")
            404 -> throw RedditRefusedException("Reddit has no such subreddit, user or listing (404)")
            else -> throw RedditRefusedException("Reddit answered ${answered.statusCode()}")
        }
    }

    private fun tokenFor(app: RedditApp, key: String): Token {
        tokens[key]?.takeIf { it.until.isAfter(Instant.now()) }?.let { return it }
        val basic = Base64.getEncoder().encodeToString("${app.clientId}:${app.secret}".toByteArray(Charsets.UTF_8))
        val request = HttpRequest.newBuilder(URI.create(tokenUrl))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Authorization", "Basic $basic")
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
            .build()
        val answered = send(request)
        if (answered.statusCode() == 401) throw RedditRefusedException("Reddit refused the app's client id and secret (401)")
        if (answered.statusCode() !in 200..299) throw RedditRefusedException("Reddit's token address answered ${answered.statusCode()}")
        val read = runCatching { mapper.readTree(answered.body()) }.getOrNull()
        val value = read?.path("access_token")?.stringValue(null)?.ifBlank { null }
            ?: throw RedditRefusedException("Reddit gave no token: ${read?.path("error")?.stringValue(null) ?: "the answer was not one"}")
        val seconds = read.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS)
        // Kept until a minute before Reddit says it lapses, so no request goes out on a token about to be refused.
        return Token(value, Instant.now().plusSeconds((seconds - TOKEN_MARGIN_SECONDS).coerceAtLeast(1))).also { tokens[key] = it }
    }

    private fun send(request: HttpRequest): HttpResponse<String> = try {
        router.client().send(router.authorized(request), HttpResponse.BodyHandlers.ofString())
    } catch (failed: java.io.IOException) {
        throw RedditRefusedException("Reddit could not be reached: ${failed.message ?: failed.javaClass.simpleName}")
    } catch (failed: InterruptedException) {
        Thread.currentThread().interrupt()
        throw RedditRefusedException("the request to Reddit was interrupted")
    }

    /** Nothing left this window: wait out the reset rather than spend the next request on a refusal. */
    private fun noteRate(key: String, answered: HttpResponse<String>) {
        val remaining = answered.headers().firstValue("X-Ratelimit-Remaining").orElse(null)?.toDoubleOrNull() ?: return
        if (remaining >= 1.0) return
        val reset = secondsOf(answered, "X-Ratelimit-Reset") ?: DEFAULT_WAIT_SECONDS
        waitUntil[key] = Instant.now().plusSeconds(reset.toLong())
        log.info("Reddit says this app has no requests left; waiting {}s", reset.toLong())
    }

    private fun secondsOf(answered: HttpResponse<String>, header: String): Double? =
        answered.headers().firstValue(header).orElse(null)?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 }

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

    private fun keyOf(app: RedditApp): String =
        app.clientId + ":" + MessageDigest.getInstance("SHA-256").digest(app.secret.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    private fun encode(text: String): String = URLEncoder.encode(text, Charsets.UTF_8)

    /** `r/Local LLaMA` as a path: each part encoded, the slash kept. */
    private fun encodePath(target: String): String = target.split('/').joinToString("/") { encode(it) }

    companion object {
        const val TOKEN_URL = "https://www.reddit.com/api/v1/access_token"
        const val API_URL = "https://oauth.reddit.com"

        /** Where a permalink is read from; Reddit's own pages, not the API host. */
        const val REDDIT = "https://www.reddit.com"
        const val TIMEOUT_SECONDS = 20L
        const val DEFAULT_TOKEN_SECONDS = 3600L
        const val TOKEN_MARGIN_SECONDS = 60L
        const val DEFAULT_WAIT_SECONDS = 60.0
    }
}

/** Reddit said no, or could not be asked; the sentence says which, and the source shows it. */
class RedditRefusedException(reason: String) : RuntimeException(reason), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any?>()
}
