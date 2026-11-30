package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.ClientCertificate
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

/**
 * A client certificate and key as people hold them, read into the one shape a
 * TLS client takes: the keys `openssl` writes in each of its formats, a pair
 * pasted as one block, and each mistake said as what to fix.
 */
class ClientCertificateTest {

    private fun text(resource: String): String =
        requireNotNull(javaClass.classLoader.getResource("client-certificates/$resource")) { resource }.readText()

    /** The key as Java reads it back: proof the PEM is real PKCS#8 and not only labelled so. */
    private fun algorithmOf(read: ClientCertificate, algorithm: String): String {
        val body = read.key.removePrefix("-----BEGIN PRIVATE KEY-----").removeSuffix("-----END PRIVATE KEY-----")
        return KeyFactory.getInstance(algorithm)
            .generatePrivate(PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(body))).algorithm
    }

    @Test
    fun `a PKCS#8 key is taken as it is`() {
        val read = ClientCertificate.read(text("rsa.crt"), text("rsa-pkcs8.key")).getOrThrow()

        assertThat(read.chain).startsWith("-----BEGIN CERTIFICATE-----")
        assertThat(algorithmOf(read, "RSA")).isEqualTo("RSA")
    }

    @Test
    fun `an RSA key in openssl's older format is wrapped into PKCS#8`() {
        val read = ClientCertificate.read(text("rsa.crt"), text("rsa-pkcs1.key")).getOrThrow()

        assertThat(read.key).startsWith("-----BEGIN PRIVATE KEY-----")
        assertThat(algorithmOf(read, "RSA")).isEqualTo("RSA")
    }

    @Test
    fun `an EC key is wrapped with its curve`() {
        val read = ClientCertificate.read(text("ec.crt"), text("ec-sec1.key")).getOrThrow()

        assertThat(algorithmOf(read, "EC")).isEqualTo("EC")
    }

    @Test
    fun `a certificate and key pasted as one block are found apart`() {
        val read = ClientCertificate.read(null, text("rsa-pkcs8.key") + "\n" + text("rsa.crt")).getOrThrow()

        assertThat(read.chain).startsWith("-----BEGIN CERTIFICATE-----")
    }

    /** A browser takes the line breaks out of anything pasted into a one-line box. */
    @Test
    fun `a key pasted into a one-line box, its line breaks gone, still reads`() {
        val read = ClientCertificate.read(text("rsa.crt"), text("rsa-pkcs1.key").replace("\n", "")).getOrThrow()

        assertThat(algorithmOf(read, "RSA")).isEqualTo("RSA")
    }

    /** Under a passphrase, in both the shapes openssl writes: PKCS#8 with PBES2, and its traditional AES. */
    @Test
    fun `a key under a passphrase is opened with it`() {
        val pkcs8 = ClientCertificate.read(text("rsa.crt"), text("rsa-encrypted.key"), password = "secret").getOrThrow()
        assertThat(algorithmOf(pkcs8, "RSA")).isEqualTo("RSA")

        val traditional = ClientCertificate.read(text("rsa.crt"), text("rsa-pkcs1-encrypted.key"), password = "secret").getOrThrow()
        assertThat(algorithmOf(traditional, "RSA")).isEqualTo("RSA")

        assertThat(ClientCertificate.read(text("rsa.crt"), text("rsa-encrypted.key"), password = "wrong").exceptionOrNull()?.message)
            .contains("passphrase does not open")
    }

    @Test
    fun `each mistake is said as what to fix`() {
        fun refused(certificate: String?, key: String?, clock: Clock = Clock.systemUTC()) =
            ClientCertificate.read(certificate, key, clock).exceptionOrNull()?.message

        assertThat(refused(text("rsa.crt"), text("ec-sec1.key"))).contains("is not the client certificate's")
        assertThat(refused(text("rsa.crt"), text("rsa-encrypted.key"))).contains("protected by a passphrase; give it under Key passphrase")
        assertThat(refused(text("rsa.crt"), null)).contains("no private key")
        assertThat(refused(null, text("rsa-pkcs8.key"))).contains("no client certificate")
        assertThat(refused(text("rsa.crt"), text("rsa-pkcs8.key"), Clock.fixed(Instant.parse("2200-01-01T00:00:00Z"), ZoneOffset.UTC)))
            .contains("expired")
        assertThat(refused("-----BEGIN CERTIFICATE-----\nnot base64!\n-----END CERTIFICATE-----", text("rsa-pkcs8.key")))
            .isNotNull()
    }
}
