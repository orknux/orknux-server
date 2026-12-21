package io.mszymanski.orknux.server.integration

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for api.github.com's App endpoints, for the tests of a GitHub App
 * connection (#79): it mints an installation token for installation
 * [INSTALLATION] of App [APP_ID] when the JWT is signed with [key], RS256 and
 * inside GitHub's ten minutes, and answers 401 otherwise, as GitHub does.
 * Anything else under it answers who called, so a request sent with a minted
 * token can be seen to carry it.
 */
class StubGithubApi {

    val key: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    /** Path and Authorization of every request, in order. */
    val seen = CopyOnWriteArrayList<Pair<String, String?>>()
    val minted = AtomicInteger()

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val authorization = exchange.requestHeaders.getFirst("Authorization")
            seen += exchange.requestURI.path to authorization
            val path = exchange.requestURI.path
            val (status, body) = when {
                path.startsWith("/app/") && !accepted(authorization?.removePrefix("Bearer ")) ->
                    401 to """{"message":"A JSON web token could not be decoded"}"""
                path == "/app/installations/$INSTALLATION/access_tokens" && exchange.requestMethod == "POST" -> {
                    val n = minted.incrementAndGet()
                    201 to """{"token":"$TOKEN_PREFIX$n","expires_at":"${Instant.now().plusSeconds(3600)}","repository_selection":"selected"}"""
                }
                path == "/app/installations/$INSTALLATION" -> 200 to """{"id":$INSTALLATION,"account":{"login":"$ACCOUNT"}}"""
                path.startsWith("/app/") -> 404 to """{"message":"Not Found"}"""
                else -> 200 to """{"authorization":"${authorization.orEmpty()}"}"""
            }
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    val url: String get() = "http://127.0.0.1:${server.address.port}"

    fun stop() = server.stop(0)

    private fun accepted(jwt: String?): Boolean {
        val parsed = runCatching { SignedJWT.parse(jwt) }.getOrNull() ?: return false
        if (parsed.header.algorithm != JWSAlgorithm.RS256) return false
        if (!parsed.verify(RSASSAVerifier(key.public as RSAPublicKey))) return false
        val claims = parsed.jwtClaimsSet
        val lifetime = claims.expirationTime.toInstant().epochSecond - claims.issueTime.toInstant().epochSecond
        return claims.issuer == APP_ID && lifetime in 1..600
    }

    /** The App's key as GitHub hands it out would be PKCS#1; PKCS#8 is read the same, and is what the JDK writes. */
    fun privateKeyPem(of: KeyPair = key): String =
        "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(of.private.encoded) + "\n-----END PRIVATE KEY-----\n"

    companion object {
        const val APP_ID = "1234"
        const val INSTALLATION = "42"
        const val ACCOUNT = "orknux"
        const val TOKEN_PREFIX = "ghs_minted_"
    }
}
