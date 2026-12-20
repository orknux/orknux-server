package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.ConnectionTools
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.net.URI

/**
 * Lets a box session push to a git host with a connection its agent holds,
 * without the token ever entering the conversation.
 *
 * A session opened for an agent that holds a connection whose address is an
 * API on a git host - `api.github.com` - gets git a credential helper for that
 * host's HTTPS remote only (`github.com`, the API's name with `api.` taken off),
 * and the token itself as an environment variable the helper reads. Git asks
 * the helper for `https://github.com` and nothing else, so an SSH remote, or
 * any other host, is never sent the token.
 *
 * The token is read here, from the connection, when the session opens - the
 * same reading the HTTP tools use - and it is given to the session as a secret:
 * masked in every answer, log and kept output the way a workspace secret is,
 * and remembered by the connection's id, not its value, so masking outlives a
 * restart. The session's environment dies with the session, which is what makes
 * the grant short-lived.
 *
 * Only a connection the agent is granted is read, through [ConnectionTools.granted].
 * Only one with bearer-token authentication is used, since its secret is the
 * token itself. A POSIX shell helper is written, so a Windows host gets none.
 */
@Service
class BoxGitCredentials(
    private val grants: ConnectionTools,
    private val rows: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
) {

    /** What a session opened for an agent is given for git: environment and the masking keys with their values. */
    class Handed(val env: Map<String, String>, val secrets: Map<String, String>) {
        companion object {
            val NONE = Handed(emptyMap(), emptyMap())
        }
    }

    /** The git credential for [agent]'s session, or nothing where the agent holds no git connection. */
    fun handed(agent: Agent): Handed {
        if (isWindows()) return Handed.NONE
        val view = grants.granted(agent).firstNotNullOfOrNull { connection ->
            gitHostOf(connection.effectiveUrl)?.let { host -> connection to host }
        } ?: return Handed.NONE
        val (connection, host) = view
        if (connection.authType != AuthType.BEARER_TOKEN) return Handed.NONE
        val row = rows.findByIdOrNull(connection.id) ?: return Handed.NONE
        val token = credentials.secretOf(row).credential?.takeIf { it.isNotBlank() } ?: return Handed.NONE
        return Handed(
            env = mapOf(
                "GIT_CONFIG_COUNT" to "1",
                "GIT_CONFIG_KEY_0" to "credential.https://$host.helper",
                "GIT_CONFIG_VALUE_0" to HELPER,
                TOKEN_ENV to token,
            ),
            secrets = mapOf(keyOf(connection.id) to token),
        )
    }

    /** The token a masking key stands for, read back from its connection; null where the connection is gone or holds none. */
    fun tokenOf(key: String): String? {
        val id = key.removePrefix(KEY_PREFIX).toLongOrNull() ?: return null
        val row = rows.findByIdOrNull(id) ?: return null
        return credentials.secretOf(row).credential?.takeIf { it.isNotBlank() }
    }

    companion object {
        /** How a masking key for a connection's token begins; the rest is the connection's id. */
        const val KEY_PREFIX = "connection:"

        /** The environment variable the helper reads the token from. */
        const val TOKEN_ENV = "ORKNUX_GIT_TOKEN"

        /** The helper git runs for `https://<host>`: answers only a `get`, with the token as the password. */
        private const val HELPER = "!f() { [ \"\$1\" = get ] || exit 0; echo username=x-access-token; echo \"password=\$ORKNUX_GIT_TOKEN\"; }; f"

        fun keyOf(connectionId: Long?): String = "$KEY_PREFIX$connectionId"

        /**
         * The git host an API address stands for, or null where it is not
         * GitHub's API: `api.github.com` is `github.com`, and nothing else
         * qualifies, so no other host is ever given a token.
         */
        internal fun gitHostOf(url: String): String? {
            val host = runCatching { URI.create(url.trim()) }.getOrNull()
                ?.takeIf { it.scheme.equals("https", ignoreCase = true) }
                ?.host?.lowercase() ?: return null
            return if (host == "api.github.com") "github.com" else null
        }

        private fun isWindows() = System.getProperty("os.name").startsWith("Windows")
    }
}
