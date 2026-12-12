package io.mszymanski.orknux.server.feed

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * A Mastodon or Lemmy server asked a GET of its public API, as JSON, with no
 * account: what [FeedMastodon] and [FeedLemmy] read a source with.
 *
 * Hand-written, on purpose and against the rule that a vendor's SDK is used
 * where there is one. Neither project publishes a Java or Kotlin client - the
 * only official one is Lemmy's, in TypeScript - and the community clients
 * (BigBone for Mastodon) are written for signing in and posting, bring an HTTP
 * stack of their own that [ProxyRouter]'s rules would not govern, and would be
 * a dependency for four GETs. What is asked is the versioned, documented,
 * public part of each API - `/api/v1/timelines/...` and `/api/v1/accounts/...`
 * on Mastodon, `/api/v3/post/list` on Lemmy - read down to a handful of fields,
 * so a change elsewhere in either does not reach here.
 *
 * Every server is somebody else's, and both kinds say how much they will take:
 * Mastodon in `X-RateLimit-Remaining` and `X-RateLimit-Reset`, and either with a
 * 429 and perhaps `Retry-After`. A server that says to wait is waited out - the
 * next read of any source on it is refused in words without asking it, until
 * the time it named, or `feed.fediverse.wait.seconds` where it named none.
 */
@Component
class FediverseApi(
    proxies: ProxyRouter,
    private val mapper: ObjectMapper,
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    private val http: HttpClient = proxies.builder()
        .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    /** Until when each server, by its host and port, asked not to be asked again. */
    private val waits = ConcurrentHashMap<String, Instant>()

    /**
     * [path] asked of [base] - `https://mastodon.social` - as JSON. Throws
     * [FediverseRefusedException] with the reason where the server could not
     * be reached, said no, answered something that is not JSON, or asked to be
     * left alone for now.
     */
    fun get(base: String, path: String): JsonNode {
        val uri = runCatching { URI(base + path) }.getOrNull() ?: throw FediverseRefusedException(base, "it is not a web address")
        val server = uri.authority ?: throw FediverseRefusedException(base, "it is not a web address")
        val host = uri.host ?: server
        waits[server]?.let { until ->
            val left = secondsUntil(until)
            if (left > 0) throw FediverseRefusedException(base, "$host asked to wait; it is asked again in ${left}s")
            waits.remove(server, until)
        }
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(tuning[Tunable.FEED_FETCH_SECONDS].toLong()))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .GET()
            .build()
        val answer = try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (failed: java.io.IOException) {
            throw FediverseRefusedException(base, "$host could not be reached: ${failed.message ?: failed.javaClass.simpleName}")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw FediverseRefusedException(base, "reading $host was interrupted")
        }
        val most = tuning[Tunable.FEED_PAGE_MB].toLong() * 1024 * 1024
        val bytes = answer.body().use { it.readNBytes((most + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
        val status = answer.statusCode()
        val headers = answer.headers()
        if (status == TOO_MANY) {
            val until = retryAfter(headers) ?: resetAt(headers) ?: Instant.now().plusSeconds(tuning[Tunable.FEED_FEDIVERSE_WAIT_SECONDS].toLong())
            val bounded = until.coerceAtMost(Instant.now().plus(LONGEST_WAIT))
            waits[server] = bounded
            val seconds = secondsUntil(bounded).coerceAtLeast(1)
            throw FediverseRefusedException(base, "$host answered 429, too many requests; it is asked again in ${seconds}s")
        }
        // The last request the window allows: wait for the window to reset rather than spend a 429 finding out.
        val remaining = headers.firstValue("X-RateLimit-Remaining").orElse(null)?.trim()?.toDoubleOrNull()
        if (remaining != null && remaining < 1) {
            resetAt(headers)?.let { waits[server] = it.coerceAtMost(Instant.now().plus(LONGEST_WAIT)) }
        }
        if (bytes.size > most) throw FediverseRefusedException(base, "$host answered more than ${tuning[Tunable.FEED_PAGE_MB]} MB")
        val read = runCatching { mapper.readTree(bytes) }.getOrNull()
        if (status !in 200..299) {
            // Both say why in an `error` field: Mastodon in words, Lemmy as a code such as couldnt_find_community.
            val said = read?.path("error")?.stringValue(null)?.takeIf { it.isNotBlank() }
            throw FediverseRefusedException(base, "$host answered $status" + (said?.let { ": ${it.take(SAID_LENGTH)}" } ?: ""))
        }
        return read ?: throw FediverseRefusedException(base, "$host answered something that is not JSON")
    }

    /** Whole seconds from now to [until], rounded up, so a wait of 30 seconds is said as 30 a moment later. */
    private fun secondsUntil(until: Instant): Long = (Duration.between(Instant.now(), until).toMillis() + 999).floorDiv(1000)

    /** `Retry-After` as seconds or as an HTTP date. */
    private fun retryAfter(headers: HttpHeaders): Instant? {
        val said = headers.firstValue("Retry-After").orElse(null)?.trim() ?: return null
        said.toLongOrNull()?.let { return Instant.now().plusSeconds(it.coerceAtLeast(1)) }
        return runCatching { ZonedDateTime.parse(said, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull()
    }

    /**
     * `X-RateLimit-Reset`: an ISO-8601 time on Mastodon; seconds since the
     * epoch, or seconds from now, where a server in front of one says it that way.
     */
    private fun resetAt(headers: HttpHeaders): Instant? {
        val said = headers.firstValue("X-RateLimit-Reset").orElse(null)?.trim() ?: return null
        runCatching { OffsetDateTime.parse(said).toInstant() }.getOrNull()?.let { return it }
        val number = said.toDoubleOrNull()?.toLong() ?: return null
        return if (number > EPOCH_SECONDS_FROM) Instant.ofEpochSecond(number) else Instant.now().plusSeconds(number.coerceAtLeast(1))
    }

    companion object {
        /** Formats: a connection's patience, the reader's name, how much of a server's reason is kept. */
        private const val CONNECT_SECONDS = 10L
        private const val USER_AGENT = "Orknux feed reader"
        private const val SAID_LENGTH = 300
        private const val TOO_MANY = 429

        /** A number this large is a time, not a span: 2001, in seconds since the epoch. */
        private const val EPOCH_SECONDS_FROM = 1_000_000_000L

        /** However long a server asks for, no longer than this: a clock wrong by a day must not silence a source for one. */
        private val LONGEST_WAIT: Duration = Duration.ofHours(1)

        /**
         * A server as somebody typed or pasted it - `mastodon.social`,
         * `https://lemmy.world/c/technology` - as its base address:
         * `https://mastodon.social`. https where no scheme is given; a path
         * is dropped, since it is the server and not a page on it.
         */
        fun instanceOf(said: String?): String {
            val text = said?.trim()?.removePrefix("@")?.ifEmpty { null }
                ?: throw FeedSourceInvalidException("Say which server to read: mastodon.social, lemmy.world")
            val given = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(text)) text else "https://$text"
            val uri = runCatching { URI(given) }.getOrNull()
            val scheme = uri?.scheme?.lowercase()
            val host = uri?.host?.lowercase()
            if (uri == null || scheme !in setOf("http", "https") || host.isNullOrBlank() || !host.contains('.') && host != "localhost") {
                throw FeedSourceInvalidException("\"$text\" is not a server: write its name, as mastodon.social or lemmy.world")
            }
            return "$scheme://$host" + if (uri.port > 0) ":${uri.port}" else ""
        }

        /** The name a server goes by in a sentence: its host. */
        fun hostOf(instance: String): String = runCatching { URI(instance).host }.getOrNull() ?: instance
    }
}

/** A Mastodon or Lemmy server that could not be read, said no, or asked to wait; the sentence says which, and the source shows it. */
class FediverseRefusedException(val server: String, reason: String) : RuntimeException(reason), Refusal {
    override val arguments get() = mapOf("server" to FediverseApi.hostOf(server))
}
