package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.security.HeldCredential
import io.mszymanski.orknux.connector.security.SecretReferences
import org.springframework.stereotype.Component

/**
 * What a stored connection authenticates with, read in one place.
 *
 * It used to be read off the entity: `connection.secret` at six call sites, each
 * one a place that would have to learn the new rule. There is a new rule - a
 * secret field either keeps its own copy or reads a workspace variable, per
 * field - and a credential that resolves differently depending on which of the
 * six asked would be the worst possible outcome of adding it. So the entity's
 * columns are the storage and this is the reading, and the extension functions
 * that used to hand a target out without a bean to hold are gone rather than
 * left as a second door.
 *
 * Every method answers with a [HeldCredential] or with something built from one,
 * so a caller that wants to explain itself can say which of the four ways there
 * was nothing to send, and a caller that only wants the value asks for
 * `.credential`.
 */
@Component
class ConnectionCredentials(
    private val references: SecretReferences,
    /**
     * Mints a GitHub App connection's installation token; null only where a
     * test builds this by hand for connections that are never an App.
     */
    private val githubApps: GithubAppTokens? = null,
) {

    /** The bot token, API credential or mail password this connection holds. */
    fun secretOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.secret, connection.secretVariableId)

    /** Slack's app-level token, which chooses its source separately from the bot token. */
    fun appTokenOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.appToken, connection.appTokenVariableId)

    /** Slack's user token, the one search answers for; chooses its source separately too. */
    fun userTokenOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.userToken, connection.userTokenVariableId)

    /** The connection's client certificate, held as typed or read from a workspace variable. */
    fun clientCertificateOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.clientCertificate, connection.clientCertificateVariableId)

    /** The passphrase the client certificate's private key is protected with, where it is. */
    fun clientKeyPasswordOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.clientKeyPassword, connection.clientKeyPasswordVariableId)

    /** The private key of the connection's client certificate, for mutual TLS; its own source again. */
    fun clientKeyOf(connection: WorkspaceConnection): HeldCredential =
        references.read(connection.workspaceId, connection.clientKey, connection.clientKeyVariableId)

    fun secretOf(server: McpServer): HeldCredential =
        references.read(server.workspaceId, server.secret, server.secretVariableId)

    /**
     * Everything needed to send one HTTP request through this connection.
     *
     * A credential that cannot be produced is left out rather than substituted:
     * the request then goes unauthenticated and comes back a 401, which is what
     * used to happen with an unreadable envelope and is a good deal better than
     * putting `orkx1:…` in an Authorization header.
     */
    fun target(connection: WorkspaceConnection): ConnectionTarget = ConnectionTarget(
        url = connection.effectiveUrl,
        authType = connection.authType,
        secret = if (connection.authType == AuthType.GITHUB_APP) installationTokenOrNull(connection) else secretOf(connection).credential,
        headers = headersOf(connection),
    )

    /**
     * The bearer token a request through this connection is sent with: the
     * stored one for [AuthType.BEARER_TOKEN], a minted installation token for
     * [AuthType.GITHUB_APP], and null for anything else or where there is none.
     * Throws [GithubAppException] when an App's token cannot be had, so a
     * caller that can say why does.
     */
    fun bearerTokenOf(connection: WorkspaceConnection): String? = when (connection.authType) {
        AuthType.BEARER_TOKEN -> secretOf(connection).credential?.takeIf { it.isNotBlank() }
        AuthType.GITHUB_APP -> installationToken(connection).value
        else -> null
    }

    /**
     * A [AuthType.GITHUB_APP] connection as the token minter reads it - its key
     * read now like every credential - or null while it is not one.
     */
    fun githubApp(connection: WorkspaceConnection): GithubApp? {
        if (connection.authType != AuthType.GITHUB_APP) return null
        return GithubApp(
            connectionId = connection.id,
            apiUrl = connection.effectiveUrl,
            appId = connection.clientId?.trim().orEmpty(),
            installationId = connection.installationId?.trim().orEmpty(),
            privateKey = secretOf(connection),
        )
    }

    /** The installation token an App connection acts with now; [GithubAppException] says why there is none. */
    fun installationToken(connection: WorkspaceConnection): GithubAppToken {
        val app = githubApp(connection) ?: throw GithubAppException("${connection.name} is not a GitHub App connection")
        val tokens = githubApps ?: throw GithubAppException("GitHub App tokens are not available here")
        return tokens.token(app)
    }

    /**
     * The same, as [target] wants it: a token that cannot be minted is left out
     * like any credential that cannot be produced, and the far end's 401 then
     * says so. Logged, since that 401 does not say why.
     */
    private fun installationTokenOrNull(connection: WorkspaceConnection): String? = try {
        installationToken(connection).value
    } catch (refused: GithubAppException) {
        log.warn("Connection {} (workspace {}) has no GitHub App token: {}", connection.name, connection.workspaceId, refused.message)
        null
    }

    /**
     * A connection's headers with each reference read now, so a rotated value
     * is sent the next time without anybody saving the connection again. One
     * whose variable has gone or holds nothing is left out, as a credential that
     * cannot be produced is: the far end then answers for what is missing.
     * Copies, never the entity's own rows, which a flush would write back.
     */
    fun headersOf(connection: WorkspaceConnection): List<HttpHeader> = resolved(connection.workspaceId, connection.headers)

    /** An MCP server's headers, read the same way. */
    fun headersOf(server: McpServer): List<HttpHeader> = resolved(server.workspaceId, server.headers)

    private fun resolved(workspaceId: Long, headers: List<HttpHeader>): List<HttpHeader> = headers.mapNotNull { header ->
        val variableId = header.variableId ?: return@mapNotNull HttpHeader(header.name, header.value)
        references.read(workspaceId, null, variableId).credential?.let { HttpHeader(header.name, it) }
    }

    fun target(server: McpServer): ConnectionTarget = ConnectionTarget(
        url = server.address,
        authType = server.authType,
        secret = secretOf(server).credential,
        headers = headersOf(server),
    )

    /**
     * The mail server one connection points at, or null when it does not point
     * at one yet.
     *
     * The counterpart of [target] for the type that is not an HTTP endpoint, so
     * nothing above this module handles a mail password.
     */
    fun smtpServer(connection: WorkspaceConnection): SmtpServer? {
        if (connection.type != ConnectionType.SMTP) return null
        val host = connection.effectiveUrl.trim().ifEmpty { return null }
        val from = connection.smtpFrom?.trim()?.ifEmpty { null } ?: return null
        val user = connection.smtpUsername?.trim()?.ifEmpty { null }

        return SmtpServer(
            host = host,
            port = connection.smtpPort ?: connection.smtpSecurity.defaultPort,
            username = user,
            // Only meaningful with a user to go with it; a password on its own is
            // something left behind by an earlier configuration.
            password = user?.let { secretOf(connection).credential },
            from = from,
            security = connection.smtpSecurity,
        )
    }

    /**
     * The mailbox an IMAP connection reads, or null while it names no server
     * and nobody to log in as. The password is read here like every other
     * credential, and is null where it cannot be produced - which the reader
     * says in words rather than logging in with nothing.
     */
    fun imapServer(connection: WorkspaceConnection): ImapServer? {
        if (connection.type != ConnectionType.IMAP) return null
        val host = connection.effectiveUrl.trim().ifEmpty { return null }
        val user = connection.smtpUsername?.trim()?.ifEmpty { null } ?: return null
        return ImapServer(
            host = host,
            port = connection.smtpPort ?: connection.smtpSecurity.defaultPortFor(ConnectionType.IMAP),
            username = user,
            password = secretOf(connection).credential,
            security = connection.smtpSecurity,
            folder = connection.mailFolder?.trim()?.ifEmpty { null } ?: INBOX,
        )
    }

    /**
     * The app a Reddit connection asks Reddit as: its client id, and its secret
     * read now like every other credential - a [HeldCredential] rather than a
     * value, so a missing or unreadable secret is said in words. Null while it
     * is not a Reddit connection or names no client id.
     */
    fun redditApp(connection: WorkspaceConnection): RedditAppCredentials? {
        if (connection.type != ConnectionType.REDDIT) return null
        val clientId = connection.clientId?.trim()?.ifEmpty { null } ?: return null
        return RedditAppCredentials(clientId, secretOf(connection))
    }

    /**
     * The bot a Teams connection answers as: its app id, its tenant, and its
     * client secret read now. Null while it is not a Teams connection or lacks
     * the id or the tenant.
     */
    fun teamsApp(connection: WorkspaceConnection): TeamsAppCredentials? {
        if (connection.type != ConnectionType.TEAMS) return null
        val clientId = connection.clientId?.trim()?.ifEmpty { null } ?: return null
        val tenantId = connection.tenantId?.trim()?.ifEmpty { null } ?: return null
        return TeamsAppCredentials(clientId, tenantId, secretOf(connection))
    }
}

private val log = org.slf4j.LoggerFactory.getLogger(ConnectionCredentials::class.java)

/** A Reddit app's client id, and its secret as it was read. */
data class RedditAppCredentials(val clientId: String, val secret: HeldCredential)

/** A Teams bot's app id and tenant, and its client secret as it was read. */
data class TeamsAppCredentials(val clientId: String, val tenantId: String, val secret: HeldCredential)
