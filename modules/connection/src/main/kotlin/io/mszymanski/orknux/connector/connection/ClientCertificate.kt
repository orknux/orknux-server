package io.mszymanski.orknux.connector.connection

import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.util.Base64

/**
 * A client certificate and its private key, as pasted, made into what a TLS
 * client is handed: the chain as PEM, and the key as unencrypted PKCS#8 PEM -
 * the one shape Kafka's PEM key store reads.
 *
 * What people actually hold is wider than that. `openssl` wrote PKCS#1
 * (`BEGIN RSA PRIVATE KEY`) for years, an EC key comes as SEC1
 * (`BEGIN EC PRIVATE KEY`), and a provider such as Aiven hands out a key and a
 * certificate that are often pasted as one block. All of those are read here:
 * the older key formats are wrapped into PKCS#8 - which is only a header around
 * the same bytes - and a certificate pasted beside the key is found there.
 *
 * Checked before anything is dialled, because the handshake that finds the
 * mistake says only that it failed: a key that is not the certificate's, a
 * certificate that has expired, or a key under a passphrase each come back here
 * as a sentence about what to fix.
 */
data class ClientCertificate(
    /** The certificate and any intermediates, PEM, the client's own first. */
    val chain: String,
    /** The private key, PKCS#8 PEM. */
    val key: String,
) {
    companion object {

        private val BLOCK = Regex(
            "-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----",
            RegexOption.DOT_MATCHES_ALL,
        )

        /** The reading, or why there is none - a sentence for whoever pasted it. */
        fun read(
            certificate: String?,
            key: String?,
            clock: Clock = Clock.systemUTC(),
            password: String? = null,
        ): Result<ClientCertificate> {
            val certText = certificate.orEmpty()
            val keyText = key.orEmpty()
            val blocks = BLOCK.findAll("$certText\n$keyText").map { it.groupValues[1] to it.groupValues[2] }.toList()

            val certificates = blocks.filter { it.first == "CERTIFICATE" }.map { (_, body) ->
                val der = decoded(body) ?: return failure("the client certificate is not readable PEM")
                try {
                    CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
                } catch (_: CertificateException) {
                    return failure("the client certificate is not an X.509 certificate")
                }
            }
            val keys = blocks.filter { it.first.endsWith("PRIVATE KEY") }
            if (certificates.isEmpty()) {
                return failure("there is a private key but no client certificate; paste the certificate, BEGIN CERTIFICATE, beside it")
            }
            if (keys.isEmpty()) {
                return failure("there is a client certificate but no private key; paste its key, BEGIN PRIVATE KEY")
            }
            if (keys.size > 1) return failure("there is more than one private key; paste only the certificate's")

            val (kind, body) = keys.single()
            val locked = kind == "ENCRYPTED PRIVATE KEY" || "Proc-Type: 4,ENCRYPTED" in body
            if (locked && password.isNullOrEmpty()) {
                return failure("the private key is protected by a passphrase; give it under Key passphrase")
            }
            val sealed = decoded(body) ?: return failure("the private key is not readable PEM")
            /*
             * Opened here rather than handed to Kafka with its password, because
             * the key is matched against the certificate below - and a wrong
             * passphrase is then said as one, not as a handshake that failed.
             */
            val raw = when {
                kind == "ENCRYPTED PRIVATE KEY" -> openedPkcs8(sealed, password!!)
                    ?: return failure("the key passphrase does not open the private key")
                locked -> openedTraditional(body, sealed, password!!).getOrElse { return failure(it.message.orEmpty()) }
                else -> sealed
            }
            val pkcs8 = when (kind) {
                "PRIVATE KEY", "ENCRYPTED PRIVATE KEY" -> raw
                "RSA PRIVATE KEY" -> wrapped(RSA_ALGORITHM, raw)
                "EC PRIVATE KEY" -> {
                    val curve = curveOf(raw) ?: return failure("the EC private key does not say which curve it is on")
                    wrapped(der(0x30, EC_PUBLIC_KEY + curve), raw)
                }
                else -> return failure("$kind is not a private key this reads; paste a PKCS#8, RSA or EC key")
            }

            val leaf = certificates.first()
            val now = clock.instant()
            if (now.isAfter(leaf.notAfter.toInstant())) {
                return failure("the client certificate expired on ${leaf.notAfter.toInstant()}")
            }
            if (now.isBefore(leaf.notBefore.toInstant())) {
                return failure("the client certificate is not valid until ${leaf.notBefore.toInstant()}")
            }
            val algorithm = leaf.publicKey.algorithm
            val private = privateKey(algorithm, pkcs8)
                ?: return failure("the private key is not the client certificate's: the certificate is $algorithm and the key is not")
            if (!matches(private, leaf)) {
                return failure("the private key is not the client certificate's; paste the key it was issued for")
            }

            return Result.success(
                ClientCertificate(
                    chain = certificates.joinToString("\n") { pem("CERTIFICATE", it.encoded) },
                    key = pem("PRIVATE KEY", pkcs8),
                ),
            )
        }

        private fun failure(reason: String): Result<ClientCertificate> = Result.failure(IllegalArgumentException(reason))

        /**
         * An RSA private key on its own, as pasted - the `.pem` GitHub hands out
         * for an App, which is PKCS#1 (`BEGIN RSA PRIVATE KEY`), or the same key
         * converted to PKCS#8. Read by the same rules as a certificate's key,
         * line breaks lost in a one-line box included; or why it cannot be, as
         * a sentence. Issue #79.
         */
        fun rsaPrivateKey(pem: String): Result<java.security.interfaces.RSAPrivateKey> {
            val blocks = BLOCK.findAll(pem).map { it.groupValues[1] to it.groupValues[2] }.filter { it.first.endsWith("PRIVATE KEY") }.toList()
            fun refused(why: String) = Result.failure<java.security.interfaces.RSAPrivateKey>(IllegalArgumentException(why))
            if (blocks.isEmpty()) return refused("it is not a PEM private key; paste the whole .pem file GitHub gave, BEGIN RSA PRIVATE KEY to its END line")
            if (blocks.size > 1) return refused("there is more than one private key; paste only the App's")
            val (kind, body) = blocks.single()
            if (kind == "ENCRYPTED PRIVATE KEY" || "Proc-Type: 4,ENCRYPTED" in body) {
                return refused("the private key is protected by a passphrase; GitHub's is not - paste the .pem as downloaded")
            }
            val der = decoded(body) ?: return refused("the private key is not readable PEM")
            val pkcs8 = when (kind) {
                "PRIVATE KEY" -> der
                "RSA PRIVATE KEY" -> wrapped(RSA_ALGORITHM, der)
                else -> return refused("$kind is not an RSA key; a GitHub App's key is RSA")
            }
            val key = privateKey("RSA", pkcs8) as? java.security.interfaces.RSAPrivateKey
                ?: return refused("the private key is not an RSA key; a GitHub App's key is RSA")
            return Result.success(key)
        }

        /** PKCS#8 under a passphrase - PBES2 as openssl writes it today, or an older PBE scheme - opened, or null on a wrong one. */
        private fun openedPkcs8(der: ByteArray, password: String): ByteArray? = runCatching {
            val info = javax.crypto.EncryptedPrivateKeyInfo(der)
            val parameters = info.algParameters
            val scheme = parameters?.toString() ?: info.algName
            val secret = javax.crypto.SecretKeyFactory.getInstance(scheme)
                .generateSecret(javax.crypto.spec.PBEKeySpec(password.toCharArray()))
            val cipher = javax.crypto.Cipher.getInstance(scheme)
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secret, parameters)
            info.getKeySpec(cipher).encoded
        }.getOrNull()

        /**
         * A key in openssl's traditional format under a passphrase: `Proc-Type`
         * and `DEK-Info` headers, the cipher's key derived with MD5 from the
         * passphrase and the first eight bytes of the IV - openssl's own
         * `EVP_BytesToKey`, which no JDK class names.
         */
        private fun openedTraditional(body: String, der: ByteArray, password: String): Result<ByteArray> = runCatching {
            val info = body.lines().firstOrNull { it.trim().startsWith("DEK-Info:") }
                ?.substringAfter(':')?.trim()
                ?: throw IllegalArgumentException("the private key says it is encrypted but not how")
            val (name, ivHex) = info.split(',', limit = 2).map { it.trim() }
            val (transform, algorithm, length) = when (name.uppercase()) {
                "AES-128-CBC" -> Triple("AES/CBC/PKCS5Padding", "AES", 16)
                "AES-192-CBC" -> Triple("AES/CBC/PKCS5Padding", "AES", 24)
                "AES-256-CBC" -> Triple("AES/CBC/PKCS5Padding", "AES", 32)
                "DES-EDE3-CBC" -> Triple("DESede/CBC/PKCS5Padding", "DESede", 24)
                "DES-CBC" -> Triple("DES/CBC/PKCS5Padding", "DES", 8)
                else -> throw IllegalArgumentException("the private key is encrypted with $name, which this does not open; convert it with openssl pkcs8 -topk8")
            }
            val iv = ivHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val derived = ByteArrayOutputStream()
            var previous = ByteArray(0)
            while (derived.size() < length) {
                val md5 = java.security.MessageDigest.getInstance("MD5")
                md5.update(previous)
                md5.update(password.toByteArray())
                md5.update(iv, 0, 8)
                previous = md5.digest()
                derived.write(previous)
            }
            val cipher = javax.crypto.Cipher.getInstance(transform)
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(derived.toByteArray().copyOf(length), algorithm),
                javax.crypto.spec.IvParameterSpec(iv),
            )
            try {
                cipher.doFinal(der)
            } catch (_: javax.crypto.BadPaddingException) {
                throw IllegalArgumentException("the key passphrase does not open the private key")
            }
        }

        private fun decoded(body: String): ByteArray? {
            /*
             * A traditional OpenSSL block may carry headers before a blank line;
             * the base64 is after them. All whitespace goes, because a key
             * pasted into a one-line box arrives with its line breaks removed.
             */
            val base64 = body.lines().filter { ':' !in it }.joinToString("").replace(Regex("\\s"), "")
            return runCatching { Base64.getDecoder().decode(base64) }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        private fun pem(kind: String, der: ByteArray): String =
            "-----BEGIN $kind-----\n" +
                Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) +
                "\n-----END $kind-----"

        private fun privateKey(algorithm: String, pkcs8: ByteArray): PrivateKey? =
            runCatching { KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8)) }.getOrNull()

        /** Whether [key] signs what [certificate]'s public key verifies: the one test of a pair that needs no parsing. */
        private fun matches(key: PrivateKey, certificate: X509Certificate): Boolean = runCatching {
            val scheme = when (key.algorithm) {
                "RSA" -> "SHA256withRSA"
                "EC" -> "SHA256withECDSA"
                "Ed25519", "EdDSA" -> "Ed25519"
                else -> return@runCatching true
            }
            val probe = "orknux client certificate".toByteArray()
            val signed = Signature.getInstance(scheme).apply { initSign(key); update(probe) }.sign()
            Signature.getInstance(scheme).apply { initVerify(certificate.publicKey); update(probe) }.verify(signed)
        }.getOrDefault(false)

        /** PKCS#8 around a key in its own algorithm's format: version 0, the algorithm, and the key as an octet string. */
        private fun wrapped(algorithm: ByteArray, key: ByteArray): ByteArray =
            der(0x30, byteArrayOf(0x02, 0x01, 0x00) + algorithm + der(0x04, key))

        /** The named curve a SEC1 key carries in its `[0]` parameters, as the full DER of its OID. */
        private fun curveOf(sec1: ByteArray): ByteArray? = runCatching {
            var at = 0
            fun length(): Int {
                val first = sec1[at++].toInt() and 0xff
                if (first < 0x80) return first
                var value = 0
                repeat(first and 0x7f) { value = (value shl 8) or (sec1[at++].toInt() and 0xff) }
                return value
            }
            if (sec1[at++].toInt() != 0x30) return null
            length()
            while (at < sec1.size) {
                val tag = sec1[at++].toInt() and 0xff
                val size = length()
                if (tag == 0xa0) {
                    val oid = sec1.copyOfRange(at, at + size)
                    return if (oid.firstOrNull()?.toInt() == 0x06) oid else null
                }
                at += size
            }
            null
        }.getOrNull()

        private fun der(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val size = content.size
            when {
                size < 0x80 -> out.write(size)
                size < 0x100 -> { out.write(0x81); out.write(size) }
                size < 0x10000 -> { out.write(0x82); out.write(size shr 8); out.write(size and 0xff) }
                else -> { out.write(0x83); out.write(size shr 16); out.write((size shr 8) and 0xff); out.write(size and 0xff) }
            }
            out.write(content)
            return out.toByteArray()
        }

        /** rsaEncryption with its NULL parameters. */
        private val RSA_ALGORITHM = byteArrayOf(
            0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00,
        )

        /** id-ecPublicKey; the curve follows it. */
        private val EC_PUBLIC_KEY = byteArrayOf(0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01)
    }
}
