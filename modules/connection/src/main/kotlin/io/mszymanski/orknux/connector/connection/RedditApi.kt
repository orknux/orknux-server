package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.security.HeldCredential
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Something Reddit could not be asked or would not answer, in words a person
 * can act on. [unavailable] is the connection's own fault - no app, a secret
 * that cannot be read, a connection that is not there - as opposed to Reddit
 * saying no.
 */
class RedditApiException(message: String, val unavailable: Boolean = false) : RuntimeException(message)

/**
 * Reddit's official API as a [ConnectionType.REDDIT] connection reaches it: an
 * application-only token got with the app's client id and secret, and a GET
 * made with it.
 *
 * Here rather than in the app for the reason [IncomingMail] is: this is where
 * the secret is read, so the app asks for a path through a connection id and is
 * handed what Reddit answered, never the credential. What to ask for and what
 * the answer means - listings, posts - is the feed's, in the app.
 *
 * Written by hand, and that is a decision the "never hand-roll" rule asks to
 * have said: the one Java client there was, JRAW, has not been released since
 * 2018 and targets an API surface Reddit has since changed, and there is no
 * maintained Kotlin or Java client to take instead. What is here is two
 * requests - `client_credentials` against Reddit's token address, and a GET on
 * its API - with nothing negotiated beyond them.
 *
 * Everything goes through [ProxyRouter], so an administrator's proxy rules
 * decide whether and how Reddit is reached, as for every other outbound call.
 * The User-Agent is unique and descriptive, as Reddit's rules require of every
 * client - a generic one is refused. A token is kept until shortly before it
 * expires, per app. Reddit's rate headers are read on every answer: when it says
 * nothing is left, the app waits out the reset rather than asking again, and a
 * 429 does the same.
 *
 * Where Reddit is asked is the installation's `orknux.reddit.token-url` and
 * `orknux.reddit.api-url` rather than the connection's address, so a gateway in
 * front of Reddit - or a test's stand-in - is set once.
 */
@Component
class RedditApi(
    private val connections: WorkspaceConnectionRepository,
    private val reach: ConnectionReach,
    private val credentials: ConnectionCredentials,
    private val router: ProxyRouter,
    private val mapper: ObjectMapper,
    @Value("\${orknux.reddit.token-url:$TOKEN_URL}") private val tokenUrl: String = TOKEN_URL,
    @Value("\${orknux.reddit.api-url:$REDDIT_API_URL}") private val apiUrl: String = REDDIT_API_URL,
    @Value("\${orknux.version:unknown}") version: String = "unknown",
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Reddit asks for `<platform>:<app id>:<version> (by <who>)`. */
    private val userAgent = "orknux:feeds:$version (by Orknux)"

    private data class App(val clientId: String, val secret: String)

    private data class Token(val value: String, val until: Instant)

    /** Tokens by app, the secret hashed so a changed secret is a new key and no secret sits in a map. */
    private val tokens = ConcurrentHashMap<String, Token>()

    /** When an app may ask again, where Reddit said to wait. */
    private val waitUntil = ConcurrentHashMap<String, Instant>()

    /**
     * The Test button's question: does Reddit give this app a token? A new one
     * is asked for whatever is kept, because a test that answered from memory
     * would pass a secret somebody has since revoked.
     */
    fun check(connection: WorkspaceConnection): CheckResult = try {
        val app = appOf(connection)
        val key = keyOf(app)
        tokens.remove(key)
        tokenFor(app, key)
        CheckResult(CheckOutcome.CONNECTED, "Reddit gave the app ${app.clientId} a token")
    } catch (refused: RedditApiException) {
        CheckResult(CheckOutcome.FAILED, refused.message.orEmpty())
    }

    /**
     * What Reddit answers a GET on [path] (`/r/name/hot?limit=25`) with,
     * through connection [connectionId], on behalf of workspace [on].
     *
     * @throws RedditApiException where the connection cannot be used or Reddit says no.
     */
    fun get(connectionId: Long, path: String, on: Long?): String {
        val connection = connections.findByIdOrNull(connectionId)?.takeIf { reach.allows(on, it) }
            ?: throw RedditApiException("The Reddit connection this reads with no longer exists; choose another", unavailable = true)
        if (connection.type != ConnectionType.REDDIT) {
            throw RedditApiException("${connection.name} is a ${connection.type} connection, not a Reddit app", unavailable = true)
        }
        val app = appOf(connection)
        val key = keyOf(app)
        waitUntil[key]?.let { until ->
            if (until.isAfter(Instant.now())) {
                throw RedditApiException("Reddit asked to wait; it may be asked again in ${Duration.between(Instant.now(), until).seconds + 1}s")
            }
            waitUntil.remove(key)
        }
        return get(app, key, path)
    }

    /** The app a connection holds, or why it holds none, said the way the connection's own page would. */
    private fun appOf(connection: WorkspaceConnection): App {
        val held = credentials.redditApp(connection)
            ?: throw RedditApiException("The Reddit connection ${connection.name} has no client id", unavailable = true)
        val secret = when (val read = held.secret) {
            is HeldCredential.Held -> read.value
            HeldCredential.Absent -> throw RedditApiException("The Reddit connection ${connection.name} has no secret set", unavailable = true)
            is HeldCredential.Missing -> throw RedditApiException(
                "The Reddit connection ${connection.name} reads a workspace variable that no longer exists",
                unavailable = true,
            )
            is HeldCredential.Empty -> throw RedditApiException(
                "The Reddit connection ${connection.name} reads the variable ${read.name}, which has no value yet",
                unavailable = true,
            )
            is HeldCredential.Sealed -> throw RedditApiException(
                "The Reddit connection ${connection.name}'s secret cannot be read with this installation's secret key; set it again",
                unavailable = true,
            )
        }
        return App(held.clientId, secret)
    }

    private fun get(app: App, key: String, path: String, again: Boolean = true): String {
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
                throw RedditApiException("Reddit refused the app's token (401)")
            }
            429 -> {
                val wait = secondsOf(answered, "Retry-After") ?: secondsOf(answered, "X-Ratelimit-Reset") ?: DEFAULT_WAIT_SECONDS
                waitUntil[key] = Instant.now().plusSeconds(wait.toLong())
                throw RedditApiException("Reddit is rate-limiting this app (429); it may be asked again in ${wait.toLong()}s")
            }
            403 -> throw RedditApiException("Reddit refused that listing (403): it may be private, quarantined or banned")
            404 -> throw RedditApiException("Reddit has no such subreddit, user or listing (404)")
            else -> throw RedditApiException("Reddit answered ${answered.statusCode()}")
        }
    }

    private fun tokenFor(app: App, key: String): Token {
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
        if (answered.statusCode() == 401) throw RedditApiException("Reddit refused the app's client id and secret (401)")
        if (answered.statusCode() !in 200..299) throw RedditApiException("Reddit's token address answered ${answered.statusCode()}")
        val read = runCatching { mapper.readTree(answered.body()) }.getOrNull()
        val value = read?.path("access_token")?.stringValue(null)?.ifBlank { null }
            ?: throw RedditApiException("Reddit gave no token: ${read?.path("error")?.stringValue(null) ?: "the answer was not one"}")
        val seconds = read.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS)
        // Kept until a minute before Reddit says it lapses, so no request goes out on a token about to be refused.
        return Token(value, Instant.now().plusSeconds((seconds - TOKEN_MARGIN_SECONDS).coerceAtLeast(1))).also { tokens[key] = it }
    }

    private fun send(request: HttpRequest): HttpResponse<String> = try {
        router.client().send(router.authorized(request), HttpResponse.BodyHandlers.ofString())
    } catch (failed: java.io.IOException) {
        throw RedditApiException("Reddit could not be reached: ${failed.message ?: failed.javaClass.simpleName}")
    } catch (failed: InterruptedException) {
        java.lang.Thread.currentThread().interrupt()
        throw RedditApiException("the request to Reddit was interrupted")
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

    private fun keyOf(app: App): String =
        app.clientId + ":" + MessageDigest.getInstance("SHA-256").digest(app.secret.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)

    companion object {
        const val TOKEN_URL = "https://www.reddit.com/api/v1/access_token"
        const val TIMEOUT_SECONDS = 20L
        const val DEFAULT_TOKEN_SECONDS = 3600L
        const val TOKEN_MARGIN_SECONDS = 60L
        const val DEFAULT_WAIT_SECONDS = 60.0
    }
}
