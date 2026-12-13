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
 * A Mastodon, Lemmy, Pixelfed or PeerTube server asked a GET of its public
 * API, as JSON, with no account: what [FeedMastodon], [FeedLemmy],
 * [FeedPixelfed] and [FeedPeertube] read a source with.
 *
 * Hand-written, on purpose and against the rule that a vendor's SDK is used
 * where there is one. Neither project publishes a Java or Kotlin client - the
 * only official one is Lemmy's, in TypeScript - and the community clients
 * (BigBone for Mastodon) are written for signing in and posting, bring an HTTP
 * stack of their own that [ProxyRouter]'s rules would not govern, and would be
 * a dependency for four GETs. What is asked is the versioned, documented,
 * public part of each API - `/api/v1/timelines/...` and `/api/v1/accounts/...`
 * on Mastodon, `/api/v3/post/list` on Lemmy - read down to a handful of fields,
 * so a change elsewhere in either does not reach here. Pixelfed and PeerTube
 * came later and the same holds: neither publishes a JVM client (PeerTube's
 * official one is a generated TypeScript/Python package, Pixelfed has none),
 * and what is read is a few public GETs of each.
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
        // Every server ever told to wait was kept for ever; the ones whose time is up go as anything is asked.
        val now = Instant.now()
        waits.entries.removeIf { !it.value.isAfter(now) }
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
        /*
         * The whole exchange is held to the fetch's time, body included. The
         * request's own timeout ends at the headers, and a server that sent
         * them and then trickled its body - or never finished it - held the
         * feed sweep's thread for as long as it liked.
         */
        val patience = tuning[Tunable.FEED_FETCH_SECONDS].toLong()
        val most = tuning[Tunable.FEED_PAGE_MB].toLong() * 1024 * 1024
        val asking = http.sendAsync(request) { Capped(most) }
        val answer = try {
            asking.get(patience, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            asking.cancel(true)
            throw FediverseRefusedException(base, "$host did not answer within ${patience}s")
        } catch (failed: java.util.concurrent.ExecutionException) {
            val cause = failed.cause ?: failed
            throw FediverseRefusedException(base, "$host could not be reached: ${cause.message ?: cause.javaClass.simpleName}")
        } catch (_: InterruptedException) {
            asking.cancel(true)
            Thread.currentThread().interrupt()
            throw FediverseRefusedException(base, "reading $host was interrupted")
        }
        val bytes = answer.body()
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
            // Mastodon and Pixelfed say why in an `error` field in words, Lemmy as a code such as couldnt_find_community;
            // Pixelfed's validation says it in `message`, and PeerTube in a problem document's `detail`.
            val said = listOf("error", "message", "detail").firstNotNullOfOrNull { field -> read?.path(field)?.stringValue(null)?.takeIf { it.isNotBlank() } }
            throw FediverseRefusedException(base, "$host answered $status" + (said?.let { ": ${it.take(SAID_LENGTH)}" } ?: ""))
        }
        return read ?: throw FediverseRefusedException(base, "$host answered something that is not JSON")
    }

    /** How many servers are being waited out; for tests and nothing else. */
    internal fun waiting(): Int = waits.size

    /**
     * A body read up to one byte past [most] and no further: enough to tell
     * that it was too large, without holding the rest of it.
     */
    private class Capped(private val most: Long) : HttpResponse.BodySubscriber<ByteArray> {
        private val read = java.io.ByteArrayOutputStream()
        private val done = java.util.concurrent.CompletableFuture<ByteArray>()
        private var subscription: java.util.concurrent.Flow.Subscription? = null

        override fun getBody(): java.util.concurrent.CompletionStage<ByteArray> = done

        override fun onSubscribe(subscription: java.util.concurrent.Flow.Subscription) {
            this.subscription = subscription
            subscription.request(1)
        }

        override fun onNext(item: List<java.nio.ByteBuffer>) {
            for (buffer in item) {
                val room = (most + 1 - read.size()).coerceAtMost(buffer.remaining().toLong()).toInt()
                if (room > 0) ByteArray(room).also { buffer.get(it) }.let { read.write(it) }
            }
            if (read.size() > most) {
                subscription?.cancel()
                done.complete(read.toByteArray())
            } else {
                subscription?.request(1)
            }
        }

        override fun onError(throwable: Throwable) {
            done.completeExceptionally(throwable)
        }

        override fun onComplete() {
            done.complete(read.toByteArray())
        }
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
open class FediverseRefusedException(val server: String, reason: String) : RuntimeException(reason), Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("server" to FediverseApi.hostOf(server))
}

/**
 * A Mastodon server that keeps a timeline to its own members - mastodon.social
 * answers its local and federated timelines 422 "This method requires an
 * authenticated user". Said plainly, with what can be read there instead,
 * because the server's own words are about a method and an authentication
 * nobody here chose; they are kept as [detail], for a tooltip and a log.
 */
open class FediverseMembersOnlyException protected constructor(server: String, val detail: String, sentence: String) : FediverseRefusedException(server, sentence) {
    constructor(server: String, detail: String) : this(
        server,
        detail,
        "${FediverseApi.hostOf(server)} shows this timeline only to accounts signed in to it. A hashtag or an account's posts can be read there instead.",
    )

    override val arguments: Map<String, Any?> get() = mapOf("server" to FediverseApi.hostOf(server), "detail" to detail)
}

/**
 * A Pixelfed server that shows its hashtags only to its own members - pxlmo.com
 * answers `/api/v2/discover/tag` 403 - said as [FediverseMembersOnlyException]
 * says a timeline, with what can be read there instead: an account's posts,
 * which every Pixelfed server asked so far shows to anybody.
 */
class FediverseHashtagMembersOnlyException(server: String, detail: String) : FediverseMembersOnlyException(
    server,
    detail,
    "${FediverseApi.hostOf(server)} shows its hashtags only to accounts signed in to it. An account's posts can be read there instead.",
)
