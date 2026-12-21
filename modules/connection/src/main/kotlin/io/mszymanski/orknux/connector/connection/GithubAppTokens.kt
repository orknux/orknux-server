package io.mszymanski.orknux.connector.connection

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.security.HeldCredential
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateKey
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

/** Why a GitHub App could not be given a token, in words a person can act on. */
class GithubAppException(message: String) : RuntimeException(message)

/**
 * A [AuthType.GITHUB_APP] connection as it is read: where GitHub's API is, the
 * App, the installation, and the private key as [ConnectionCredentials] read
 * it - a [HeldCredential], so a key that is missing, unreadable or a variable
 * with nothing in it is said as such rather than as a refused JWT.
 */
data class GithubApp(
    /** The connection's own id, or null for a draft the Add dialog is testing. */
    val connectionId: Long?,
    /** GitHub's API: `https://api.github.com`, or an Enterprise Server's `https://host/api/v3`. */
    val apiUrl: String,
    val appId: String,
    val installationId: String,
    val privateKey: HeldCredential,
) {
    /** Never the key: this is logged and compared. */
    override fun toString(): String = "GithubApp(app $appId, installation $installationId, $apiUrl)"
}

/** An installation access token, with when GitHub says it stops working and what it reached. */
data class GithubAppToken(
    val value: String,
    val expiresAt: Instant,
    /** `all` or `selected`, as GitHub answers it. */
    val repositorySelection: String?,
) {
    override fun toString(): String = "GithubAppToken(until $expiresAt)"
}

/**
 * Turns a GitHub App's id, installation and private key into an installation
 * access token - the one-hour, installation-scoped credential an App acts with.
 * Issue #79.
 *
 * Two documented steps, and nothing more: an RS256 JWT signed with the App's
 * private key (`iss` the App, issued a minute back for clock drift, expiring
 * inside GitHub's ten-minute limit), sent as a bearer to
 * `POST /app/installations/{id}/access_tokens`, which answers the token and
 * when it expires. The JWT is Nimbus's - the library Spring Security's own JOSE
 * support is built on - and the call goes through [ProxyRouter], so GitHub is
 * reached where an administrator allows this server to reach it. No GitHub SDK
 * is brought in for this: `org.kohsuke:github-api` would do the same two steps
 * with its own HTTP stack and a second JSON library, for an API surface this
 * server does not otherwise use.
 *
 * A token is kept until five minutes before GitHub says it expires and then
 * minted again, so a push that takes a while never starts on a token about to
 * lapse. It is kept per connection, App, installation and key - a key rotated
 * on the connection is a different entry, never an old token served for it.
 *
 * A refusal is said and not retried. A `401` means the JWT was not accepted -
 * the key is not the App's, the App id is wrong, or the App was deleted - and
 * a `404` that the installation is not the App's or was uninstalled; asking
 * again would be refused the same way, and GitHub counts the attempts.
 */
@Component
class GithubAppTokens(
    private val router: ProxyRouter,
    private val mapper: ObjectMapper,
    /**
     * Where GitHub's API is reached instead of the connection's own address - the stub a
     * test stands up, as `orknux.box-git.upstream` is for the git host. Empty, the connection's.
     */
    @Value("\${orknux.github-app.api-url:}") private val apiOverride: String = "",
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The clock tokens are issued and kept by; a test moves it. */
    var clock: Clock = Clock.systemUTC()

    private val tokens = ConcurrentHashMap<String, GithubAppToken>()

    /**
     * A token for [app]: the one kept, while it has more than five minutes
     * left, or a new one. Throws [GithubAppException] with the reason when
     * none can be had.
     */
    fun token(app: GithubApp): GithubAppToken {
        val key = privateKeyOf(app)
        val cacheKey = cacheKeyOf(app)
        tokens[cacheKey]?.takeIf { fresh(it) }?.let { return it }
        // One mint at a time per key: a burst of requests on an expired token asks GitHub once.
        return tokens.compute(cacheKey) { _, held -> held?.takeIf { fresh(it) } ?: mint(app, key) }!!
    }

    /** Forgets every token kept for [connectionId], so the next call mints; what a saved edit does. */
    fun forget(connectionId: Long) {
        tokens.keys.removeIf { it.startsWith("$connectionId|") }
    }

    /**
     * The Test: mints a token now, whatever is kept, and asks GitHub which
     * account the installation is on, so the answer names where the App
     * reached and not only that it did.
     */
    fun check(app: GithubApp): CheckResult = try {
        val key = privateKeyOf(app)
        val minted = mint(app, key).also { tokens[cacheKeyOf(app)] = it }
        val account = installationAccount(app, key)
        val reached = buildString {
            append("GitHub gave installation ${app.installationId} of App ${app.appId} a token")
            account?.let { append(" on $it") }
            minted.repositorySelection?.let { append(" ($it repositories)") }
            append(", valid until ${minted.expiresAt}")
        }
        CheckResult(CheckOutcome.CONNECTED, reached)
    } catch (refused: GithubAppException) {
        CheckResult(CheckOutcome.FAILED, refused.message.orEmpty())
    }

    private fun fresh(token: GithubAppToken): Boolean = clock.instant().isBefore(token.expiresAt.minus(MARGIN))

    private fun mint(app: GithubApp, key: RSAPrivateKey): GithubAppToken {
        val address = "${apiOf(app)}/app/installations/${installationOf(app)}/access_tokens"
        val answered = send(
            HttpRequest.newBuilder(URI.create(address))
                .POST(HttpRequest.BodyPublishers.noBody()),
            jwtFor(app, key),
        )
        val body = readJson(answered.body())
        when (answered.statusCode()) {
            201, 200 -> Unit
            401 -> throw GithubAppException(
                "GitHub did not accept the App's JWT (401): is ${app.appId} the App this private key was generated for, and does the App still exist?" +
                    said(body),
            )
            403 -> throw GithubAppException("GitHub refused installation ${app.installationId} a token (403)" + said(body))
            404 -> throw GithubAppException(
                "GitHub has no installation ${app.installationId} of App ${app.appId} (404): the App may have been uninstalled, or the id is another App's",
            )
            else -> throw GithubAppException("GitHub answered ${answered.statusCode()} when asked for an installation token" + said(body))
        }
        val value = body?.path("token")?.stringValue(null)?.ifBlank { null }
            ?: throw GithubAppException("GitHub answered without a token")
        val expires = body.path("expires_at").stringValue(null)?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: clock.instant().plus(DEFAULT_LIFETIME)
        log.info("Minted an installation token for {}, until {}", app, expires)
        return GithubAppToken(value, expires, body.path("repository_selection").stringValue(null))
    }

    /** The login the installation is on - an organization or a person - or null where GitHub does not say. */
    private fun installationAccount(app: GithubApp, key: RSAPrivateKey): String? {
        val answered = send(
            HttpRequest.newBuilder(URI.create("${apiOf(app)}/app/installations/${installationOf(app)}")).GET(),
            jwtFor(app, key),
        )
        if (answered.statusCode() !in 200..299) return null
        return readJson(answered.body())?.path("account")?.path("login")?.stringValue(null)
    }

    /**
     * The App's JWT: RS256, `iss` the App, issued sixty seconds ago so a clock
     * a little ahead of GitHub's is not refused, and expiring nine minutes on -
     * inside GitHub's ten, with the same allowance.
     */
    private fun jwtFor(app: GithubApp, key: RSAPrivateKey): String {
        val now = clock.instant()
        val claims = JWTClaimsSet.Builder()
            .issuer(app.appId.trim())
            .issueTime(Date.from(now.minusSeconds(ISSUED_BACK_SECONDS)))
            .expirationTime(Date.from(now.plusSeconds(LIFETIME_SECONDS)))
            .build()
        val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).build(), claims)
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private fun send(builder: HttpRequest.Builder, jwt: String): HttpResponse<String> {
        val request = builder
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Authorization", "Bearer $jwt")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", API_VERSION)
            .header("User-Agent", "Orknux")
            .build()
        return try {
            router.client().send(router.authorized(request), HttpResponse.BodyHandlers.ofString())
        } catch (failed: java.io.IOException) {
            log.debug("GitHub could not be reached", failed)
            throw GithubAppException("GitHub could not be reached: ${failed.message ?: failed.javaClass.simpleName}")
        } catch (failed: InterruptedException) {
            java.lang.Thread.currentThread().interrupt()
            throw GithubAppException("Interrupted while asking GitHub for a token")
        }
    }

    private fun privateKeyOf(app: GithubApp): RSAPrivateKey {
        if (app.appId.isBlank()) throw GithubAppException("The GitHub App connection needs the App's id")
        installationOf(app)
        val pem = when (val read = app.privateKey) {
            is HeldCredential.Held -> read.value
            HeldCredential.Absent -> throw GithubAppException("The GitHub App connection has no private key set")
            is HeldCredential.Missing -> throw GithubAppException("The GitHub App connection reads a workspace variable that no longer exists for its private key")
            is HeldCredential.Empty -> throw GithubAppException("The GitHub App connection reads the variable ${read.name} for its private key, which has no value yet")
            is HeldCredential.Sealed -> throw GithubAppException(
                "The GitHub App connection's private key cannot be read with this installation's secret key; set it again",
            )
        }
        return ClientCertificate.rsaPrivateKey(pem).getOrElse { throw GithubAppException("The GitHub App's private key cannot be used: ${it.message}") }
    }

    private fun installationOf(app: GithubApp): String {
        val id = app.installationId.trim()
        if (id.isEmpty()) throw GithubAppException("The GitHub App connection needs the installation's id")
        if (!id.all(Char::isDigit)) throw GithubAppException("The installation id is a number - the end of the installation's settings address; $id is not one")
        return id
    }

    private fun apiOf(app: GithubApp): String = apiOverride.trim().ifEmpty { app.apiUrl.trim() }.trimEnd('/')

    private fun cacheKeyOf(app: GithubApp): String {
        val keyHash = (app.privateKey as? HeldCredential.Held)?.value?.let { pem ->
            MessageDigest.getInstance("SHA-256").digest(pem.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        return "${app.connectionId ?: "draft"}|${apiOf(app)}|${app.appId.trim()}|${app.installationId.trim()}|$keyHash"
    }

    private fun readJson(text: String?): JsonNode? = text?.let { runCatching { mapper.readTree(it) }.getOrNull() }

    private fun said(body: JsonNode?): String =
        body?.path("message")?.stringValue(null)?.ifBlank { null }?.let { ": $it" } ?: ""

    companion object {
        /** How long before GitHub's expiry a kept token stops being handed out. */
        val MARGIN: Duration = Duration.ofMinutes(5)

        /** What a token is assumed to last when GitHub does not say: its documented hour. */
        val DEFAULT_LIFETIME: Duration = Duration.ofHours(1)

        const val ISSUED_BACK_SECONDS = 60L
        const val LIFETIME_SECONDS = 540L
        const val TIMEOUT_SECONDS = 20L
        const val API_VERSION = "2022-11-28"
    }
}
