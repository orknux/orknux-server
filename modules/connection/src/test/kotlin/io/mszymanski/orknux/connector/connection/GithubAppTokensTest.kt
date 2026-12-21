package io.mszymanski.orknux.connector.connection

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.ProxyRuleSource
import io.mszymanski.orknux.connector.security.HeldCredential
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A GitHub App connection's token: an RS256 JWT signed with the App's key,
 * exchanged at `/app/installations/{id}/access_tokens`, kept until five minutes
 * before it expires and minted again after. Issue #79.
 *
 * The stub stands where api.github.com does, and checks what GitHub would: the
 * JWT's signature against the App's public key, its algorithm, its issuer and
 * that its lifetime is inside ten minutes. A key that is not the App's is
 * answered 401, as GitHub answers it.
 */
class GithubAppTokensTest {

    private val appKey: KeyPair = rsa()
    private val otherKey: KeyPair = rsa()

    /** What the stub was asked, and the JWT each request carried. */
    private val seen = CopyOnWriteArrayList<Pair<String, String?>>()
    private val minted = AtomicInteger()

    /** What the stub answers for the next mint, where a test wants something other than a token. */
    @Volatile
    private var answerStatus = 201

    private var now: Instant = Instant.parse("2026-12-21T12:00:00Z")
    private lateinit var stub: HttpServer
    private lateinit var tokens: GithubAppTokens

    @BeforeEach
    fun start() {
        stub = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val jwt = exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer ")
                seen += exchange.requestURI.path to jwt
                val (status, body) = when {
                    !accepted(jwt) -> 401 to """{"message":"A JSON web token could not be decoded"}"""
                    exchange.requestURI.path == "/app/installations/42/access_tokens" && exchange.requestMethod == "POST" ->
                        if (answerStatus != 201) {
                            answerStatus to """{"message":"refused"}"""
                        } else {
                            val n = minted.incrementAndGet()
                            201 to """{"token":"ghs_installation_$n","expires_at":"${now.plusSeconds(3600)}","repository_selection":"selected"}"""
                        }
                    exchange.requestURI.path == "/app/installations/42" && exchange.requestMethod == "GET" ->
                        200 to """{"id":42,"account":{"login":"orknux"}}"""
                    else -> 404 to """{"message":"Not Found"}"""
                }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        tokens = GithubAppTokens(ProxyRouter(ProxyRuleSource { emptyList() }), ObjectMapper())
        tokens.clock = object : Clock() {
            override fun getZone() = ZoneOffset.UTC
            override fun withZone(zone: java.time.ZoneId?) = this
            override fun instant(): Instant = now
        }
    }

    @AfterEach
    fun stop() = stub.stop(0)

    /** What GitHub checks of an App's JWT, checked the same way. */
    private fun accepted(jwt: String?): Boolean {
        val parsed = runCatching { SignedJWT.parse(jwt) }.getOrNull() ?: return false
        if (parsed.header.algorithm != JWSAlgorithm.RS256) return false
        if (!parsed.verify(RSASSAVerifier(appKey.public as RSAPublicKey))) return false
        val claims = parsed.jwtClaimsSet
        if (claims.issuer != "1234") return false
        val lifetime = claims.expirationTime.toInstant().epochSecond - claims.issueTime.toInstant().epochSecond
        return lifetime in 1..600 && !claims.issueTime.toInstant().isAfter(now)
    }

    private fun app(key: KeyPair = appKey, installation: String = "42", pem: String = pkcs1(key)) = GithubApp(
        connectionId = 7,
        apiUrl = "http://127.0.0.1:${stub.address.port}",
        appId = "1234",
        installationId = installation,
        privateKey = HeldCredential.Held(pem),
    )

    @Test
    fun `a token is minted with a JWT GitHub accepts, and says until when`() {
        val token = tokens.token(app())
        assertThat(token.value).isEqualTo("ghs_installation_1")
        assertThat(token.expiresAt).isEqualTo(now.plusSeconds(3600))
        val (path, jwt) = seen.single()
        assertThat(path).isEqualTo("/app/installations/42/access_tokens")
        val claims = SignedJWT.parse(jwt).jwtClaimsSet
        // Issued a minute back for clock drift, expiring inside GitHub's ten minutes.
        assertThat(claims.issueTime.toInstant()).isEqualTo(now.minusSeconds(60))
        assertThat(claims.expirationTime.toInstant()).isAfter(now).isBeforeOrEqualTo(now.plusSeconds(540))
    }

    @Test
    fun `the token is reused until five minutes before it expires, then minted again`() {
        val first = tokens.token(app())
        now = now.plusSeconds(3600 - 301)
        assertThat(tokens.token(app())).isEqualTo(first)
        assertThat(minted.get()).isEqualTo(1)
        now = now.plusSeconds(2)
        val second = tokens.token(app())
        assertThat(second.value).isEqualTo("ghs_installation_2")
        assertThat(minted.get()).isEqualTo(2)
    }

    @Test
    fun `a key in PKCS#8, or pasted without its line breaks, is read as well as GitHub's PKCS#1`() {
        assertThat(tokens.token(app(pem = pkcs8(appKey))).value).startsWith("ghs_")
        val oneLine = pkcs1(appKey).replace("\n", " ")
        tokens.forget(7)
        assertThat(tokens.token(app(pem = oneLine)).value).startsWith("ghs_")
    }

    @Test
    fun `a key that is not the App's is refused in words, and not asked again`() {
        assertThatThrownBy { tokens.token(app(key = otherKey)) }
            .isInstanceOf(GithubAppException::class.java)
            .hasMessageContaining("did not accept the App's JWT (401)")
            .hasMessageContaining("1234")
        assertThat(seen).hasSize(1)
        assertThat(minted.get()).isZero()
    }

    @Test
    fun `a revoked installation is read as no, not retried, and nothing is kept for it`() {
        tokens.token(app())
        tokens.forget(7)
        answerStatus = 401
        assertThatThrownBy { tokens.token(app()) }.isInstanceOf(GithubAppException::class.java).hasMessageContaining("401")
        assertThatThrownBy { tokens.token(app()) }.isInstanceOf(GithubAppException::class.java)
        // One mint that worked, then exactly one request per ask - no retry loop.
        assertThat(seen).hasSize(3)
    }

    @Test
    fun `an installation that is not the App's is said as such`() {
        assertThatThrownBy { tokens.token(app(installation = "99")) }
            .isInstanceOf(GithubAppException::class.java)
            .hasMessageContaining("no installation 99")
    }

    @Test
    fun `what cannot be a key or an installation is refused before GitHub is asked`() {
        assertThatThrownBy { tokens.token(app(pem = "not a key")) }
            .hasMessageContaining("private key cannot be used").hasMessageContaining("not a PEM private key")
        assertThatThrownBy { tokens.token(app(installation = "my-org")) }
            .hasMessageContaining("installation id is a number")
        assertThatThrownBy { tokens.token(app().copy(privateKey = HeldCredential.Absent)) }
            .hasMessageContaining("no private key set")
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertThatThrownBy { tokens.token(app(pem = pem("PRIVATE KEY", ec.private.encoded))) }
            .hasMessageContaining("not an RSA key")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `the Test mints now and names the account the installation is on`() {
        val result = tokens.check(app())
        assertThat(result.outcome).isEqualTo(CheckOutcome.CONNECTED)
        assertThat(result.message).contains("installation 42", "App 1234", "on orknux", "selected repositories")
        val failed = tokens.check(app(key = otherKey))
        assertThat(failed.outcome).isEqualTo(CheckOutcome.FAILED)
        assertThat(failed.message).contains("401")
    }

    @Test
    fun `a connection that signs in as an App sends the minted token as a bearer, never the key`() {
        val target = ConnectionTarget("https://api.github.com", AuthType.GITHUB_APP, "ghs_x", emptyList())
        assertThat(target.requestHeaders().toMap()["Authorization"]).isEqualTo("Bearer ghs_x")
    }

    private companion object {
        fun rsa(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

        fun pem(kind: String, der: ByteArray) =
            "-----BEGIN $kind-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $kind-----\n"

        fun pkcs8(key: KeyPair) = pem("PRIVATE KEY", key.private.encoded)

        /**
         * The key as GitHub hands it out: PKCS#1, `BEGIN RSA PRIVATE KEY`. The
         * PKCS#8 encoding the JDK writes ends with exactly those bytes, inside
         * an OCTET STRING - the last element - so they are cut out of it.
         */
        fun pkcs1(key: KeyPair): String {
            val der = key.private.encoded
            // version INTEGER 0 (3 bytes) + the 15-byte rsaEncryption AlgorithmIdentifier follow the outer header.
            var at = 1
            val first = der[at++].toInt() and 0xff
            if (first >= 0x80) at += first and 0x7f
            at += 3 + 15
            check(der[at].toInt() == 0x04) { "expected the OCTET STRING" }
            at++
            val size = der[at++].toInt() and 0xff
            if (size >= 0x80) at += size and 0x7f
            return pem("RSA PRIVATE KEY", der.copyOfRange(at, der.size))
        }
    }
}
