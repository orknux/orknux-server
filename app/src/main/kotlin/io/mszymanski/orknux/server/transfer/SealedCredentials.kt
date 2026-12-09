package io.mszymanski.orknux.server.transfer

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A workspace file's credentials, sealed with a password the person exporting
 * chose.
 *
 * Not the installation's own key: that one never leaves the server it
 * protects, and the file is for another installation, which holds a different
 * one. So the person exporting picks a password, it is stretched into a key
 * with PBKDF2 (SHA-256, [ITERATIONS] rounds, a fresh salt), and the whole
 * credentials object is sealed with AES-256-GCM under a fresh nonce - which
 * also authenticates it, so a wrong password, or a file somebody edited, is
 * refused rather than read as garbage. Everything else in the file stays
 * readable; only this block is sealed, and only where somebody asked for it.
 *
 * The JDK's own primitives, deliberately: this is the standard construction
 * and there is no protocol here for a library to keep up with.
 */
object SealedCredentials {

    const val ALGORITHM = "AES-256-GCM/PBKDF2-SHA256"
    private const val ITERATIONS = 310_000
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private val random = SecureRandom()

    /** [plain], sealed with [password], as the node a file holds. */
    fun seal(mapper: ObjectMapper, plain: JsonNode, password: String): ObjectNode {
        require(password.isNotEmpty()) { "Give the credentials a password." }
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyOf(password, salt, ITERATIONS), GCMParameterSpec(TAG_BITS, nonce))
        val sealed = cipher.doFinal(mapper.writeValueAsBytes(plain))
        val encoder = Base64.getEncoder()
        return mapper.createObjectNode()
            .put("algorithm", ALGORITHM)
            .put("iterations", ITERATIONS)
            .put("salt", encoder.encodeToString(salt))
            .put("nonce", encoder.encodeToString(nonce))
            .put("data", encoder.encodeToString(sealed))
    }

    /** What [sealed] holds, opened with [password]; refused in words where the password is wrong or the block was changed. */
    fun open(mapper: ObjectMapper, sealed: JsonNode, password: String): JsonNode {
        if (sealed.path("algorithm").asString("") != ALGORITHM) {
            throw WorkspaceFileInvalidException("its credentials are sealed in a way this installation does not read")
        }
        val decoder = Base64.getDecoder()
        val opened = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                keyOf(password, decoder.decode(sealed.path("salt").asString("")), sealed.path("iterations").asInt(ITERATIONS)),
                GCMParameterSpec(TAG_BITS, decoder.decode(sealed.path("nonce").asString(""))),
            )
            cipher.doFinal(decoder.decode(sealed.path("data").asString("")))
        } catch (_: AEADBadTagException) {
            throw WorkspaceFilePasswordException()
        } catch (_: IllegalArgumentException) {
            throw WorkspaceFileInvalidException("its credentials block is damaged")
        }
        return mapper.readTree(opened)
    }

    private fun keyOf(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}

/** The file's credentials did not open with the password given. Nothing was imported. */
class WorkspaceFilePasswordException : RuntimeException(
    "That password does not open this file's credentials. Nothing was imported; try again, or import without its credentials.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = emptyMap<String, Any>()
}
