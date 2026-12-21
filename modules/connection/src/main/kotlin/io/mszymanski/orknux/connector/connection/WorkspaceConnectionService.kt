package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.CredentialReader
import io.mszymanski.orknux.connector.security.HeldSecret
import io.mszymanski.orknux.connector.security.SecretReferences
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/**
 * The connections one workspace holds: the admin defaults it was provisioned
 * with plus any it added itself. Credentials are always the workspace's own and are
 * never returned by a listing; [revealWorkspaceConnectionSecret] and
 * [revealWorkspaceConnectionAppToken] hand them over once and log that they did.
 *
 * Workspace visibility is orknux-server's to enforce — it knows the directory groups
 * and the connector does not — so a `workspaceId` that arrives here is already
 * allowed.
 */
@Service
class WorkspaceConnectionService(
    private val workspaceConnections: WorkspaceConnectionRepository,
    private val probe: ConnectionProbe,
    private val mail: OutgoingMail,
    /** The mailbox an IMAP connection reads; asked only to log in and count, for Test. */
    private val inbox: IncomingMail,
    /** Reddit, asked for a token with a Reddit connection's app, for Test. */
    private val reddit: RedditApi,
    private val teams: TeamsBot,
    /** A GitHub App's token minter, for its Test. Issue #79. */
    private val githubApps: GithubAppTokens,
    /** An SMS gateway's Test: a bind and an unbind. */
    private val sms: SmppMessages,
    private val events: ApplicationEventPublisher,
    /** The one place a stored credential is read; see [ConnectionCredentials]. */
    private val credentials: ConnectionCredentials,
    /**
     * The rule a secret field follows when it may keep its own value or read a
     * workspace one. Shared, because a connection has two such fields and they
     * answer separately - see [SecretReferences].
     */
    private val references: SecretReferences,
    /**
     * The plugin's own check for a connection of a kind it declared. Provided
     * rather than injected: the app's answer reaches back into this service for
     * the connection's handle, and a plain dependency would be a cycle.
     */
    private val pluginChecks: org.springframework.beans.factory.ObjectProvider<PluginConnectionChecks>,
) {

    fun workspaceConnections(workspaceId: Long): List<WorkspaceConnectionView> =
        workspaceConnections.findByWorkspaceId(workspaceId, Sort.by("name")).map(::view)

    fun workspaceConnection(id: Long): WorkspaceConnectionView? =
        workspaceConnections.findByIdOrNull(id)?.let(::view)

    /**
     * The connections in this workspace reading [variableId].
     *
     * What `VariableAPI` asks before it removes a variable or takes its secrecy
     * away. A [CredentialReader] rather than the row: the answer is read by
     * somebody, and a connection row is a credential holder this has no business
     * handing out. Either credential counts, and a connection reading it with both
     * is named once — deduplicated by id now rather than by name, which is the
     * same answer and a better question.
     */
    fun connectionsReading(workspaceId: Long, variableId: Long): List<CredentialReader> = (
        workspaceConnections.findByWorkspaceIdAndSecretVariableId(workspaceId, variableId) +
            workspaceConnections.findByWorkspaceIdAndAppTokenVariableId(workspaceId, variableId) +
            workspaceConnections.findByWorkspaceIdAndUserTokenVariableId(workspaceId, variableId) +
            workspaceConnections.findByWorkspaceIdAndClientKeyVariableId(workspaceId, variableId) +
            workspaceConnections.findByWorkspaceIdAndClientCertificateVariableId(workspaceId, variableId) +
            workspaceConnections.findByWorkspaceIdAndClientKeyPasswordVariableId(workspaceId, variableId) +
            // A header reading it holds it in place the same way; few connections, so read rather than queried.
            workspaceConnections.findByWorkspaceId(workspaceId, Sort.unsorted()).filter { held -> held.headers.any { it.variableId == variableId } }
        ).map { CredentialReader(requireNotNull(it.id), it.name) }.distinctBy { it.id }.sortedBy { it.name }

    @Transactional
    fun createWorkspaceConnection(input: CreateWorkspaceConnectionInput): WorkspaceConnectionView {
        val name = input.name.trim()
        val slack = input.type == ConnectionType.SLACK
        // A Slack connection has one endpoint and one way of authenticating, so
        // neither is asked for: the form that asks has only one answer to offer
        // and one more field to get wrong. Filled in here rather than in the
        // caller so that every caller gets it.
        val url = fixedUrl(input.type) ?: typedUrl(input.type, input.url)
        if (name.isEmpty()) throw ConnectionNameInvalidException()
        if (url.isEmpty()) throw ConnectionUrlInvalidException()
        // A plugin's kind of host is an HTTP endpoint with a label over it; on
        // any other type the label would be a lie about the wire. Issue #363.
        val pluginType = input.pluginType?.trim()?.ifEmpty { null }
        if (pluginType != null && input.type != ConnectionType.HTTP) {
            throw ConnectionPluginTypeInvalidException("A plugin's kind of connection is an HTTP connection")
        }
        if (workspaceConnections.findByWorkspaceIdAndName(input.workspaceId, name) != null) {
            throw ConnectionNameTakenException(name)
        }

        // Each credential asks its own question, so each is bound on its own.
        val ownSecret = input.secret?.trim()?.ifEmpty { null }
        val secretVariable = references.bind(input.workspaceId, input.secretVariableId, ownSecret)
        val ownAppToken = input.appToken?.trim()?.ifEmpty { null }
        val appTokenVariable = references.bind(input.workspaceId, input.appTokenVariableId, ownAppToken)
        val ownUserToken = input.userToken?.trim()?.ifEmpty { null }
        val userTokenVariable = references.bind(input.workspaceId, input.userTokenVariableId, ownUserToken)
        val ownClientKey = input.clientKey?.trim()?.ifEmpty { null }
        val clientKeyVariable = references.bind(input.workspaceId, input.clientKeyVariableId, ownClientKey)
        val ownCertificate = input.clientCertificate.certificate()
        val certificateVariable = references.bind(input.workspaceId, input.clientCertificateVariableId, ownCertificate)
        val ownKeyPassword = input.clientKeyPassword?.ifEmpty { null }
        val keyPasswordVariable = references.bind(input.workspaceId, input.clientKeyPasswordVariableId, ownKeyPassword)

        val connection = workspaceConnections.save(
            WorkspaceConnection(
                grantNewAgents = input.grantNewAgents == true,
                agentHttpPaths = input.agentHttpPaths == true,
                agentHttpMethods = input.agentHttpMethods?.let(::methodsGiven) ?: DEFAULT_AGENT_HTTP_METHODS,
                workspaceId = input.workspaceId,
                name = name,
                type = input.type,
                pluginType = pluginType,
                preset = input.preset?.trim()?.ifEmpty { null },
                url = url,
                description = input.description.described(),
                authType = if (slack) AuthType.BEARER_TOKEN else if (input.type == ConnectionType.REDDIT || input.type == ConnectionType.TEAMS) AuthType.NONE else input.authType ?: AuthType.NONE,
                secret = if (secretVariable == null) ownSecret else null,
                secretVariableId = secretVariable,
                appToken = if (appTokenVariable == null) ownAppToken else null,
                appTokenVariableId = appTokenVariable,
                userToken = if (userTokenVariable == null) ownUserToken else null,
                userTokenVariableId = userTokenVariable,
                clientCertificate = if (certificateVariable == null) ownCertificate else null,
                clientCertificateVariableId = certificateVariable,
                clientKey = if (clientKeyVariable == null) ownClientKey else null,
                clientKeyVariableId = clientKeyVariable,
                clientKeyPassword = if (keyPasswordVariable == null) ownKeyPassword else null,
                clientKeyPasswordVariableId = keyPasswordVariable,
                smtpPort = input.smtpPort,
                smtpUsername = input.smtpUsername?.trim()?.ifEmpty { null },
                smtpFrom = input.smtpFrom?.trim()?.ifEmpty { null },
                smtpSecurity = input.smtpSecurity ?: defaultSecurity(input.type),
                mailFolder = folderGiven(input.type, input.mailFolder),
                clientId = clientIdGiven(input.type, input.clientId, input.authType),
                tenantId = tenantIdGiven(input.type, input.tenantId),
                installationId = installationIdGiven(input.type, input.installationId, input.authType),
                headers = referencedHeaders(input.workspaceId, input.headers.orEmpty()),
                pluginFields = if (pluginType == null) mutableListOf() else input.pluginFields.orEmpty().toConnectionFields(),
            ),
        )
        // Checked as soon as the transaction lands, so a connection that was
        // just given a credential does not sit on "Not checked".
        events.publishEvent(WorkspaceConnectionSaved(requireNotNull(connection.id)))
        return view(connection)
    }

    /**
     * A copy of a connection beside it, under "(copy)": every field, its
     * credentials included - its own, re-encrypted on the way in, or the same
     * workspace variables it reads. Somebody copying a connection is usually
     * pointing the same service at another address or account, and a copy that
     * had to be given every key again would be the step they came to skip.
     * What the last check found is not copied: the copy has not been checked.
     * An inherited connection is copied as one of the workspace's own.
     */
    @Transactional
    fun duplicateWorkspaceConnection(id: Long): WorkspaceConnectionView {
        val held = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        val name = generateSequence(1) { it + 1 }
            .map { n -> if (n == 1) "${held.name} (copy)" else "${held.name} (copy $n)" }
            .first { workspaceConnections.findByWorkspaceIdAndName(held.workspaceId, it) == null }
        val copy = workspaceConnections.save(
            WorkspaceConnection(
                workspaceId = held.workspaceId,
                name = name,
                type = held.type,
                url = held.effectiveUrl,
                description = held.description,
                grantNewAgents = held.grantNewAgents,
                agentHttpPaths = held.agentHttpPaths,
                agentHttpMethods = held.agentHttpMethods,
                pluginType = held.pluginType,
                preset = held.preset,
                authType = held.authType,
                smtpPort = held.smtpPort,
                smtpUsername = held.smtpUsername,
                smtpFrom = held.smtpFrom,
                smtpSecurity = held.smtpSecurity,
                mailFolder = held.mailFolder,
                clientId = held.clientId,
                tenantId = held.tenantId,
                installationId = held.installationId,
                headers = held.headers.map { HttpHeader(it.name, it.value, it.variableId) }.toMutableList(),
                pluginFields = held.pluginFields.map { ConnectionField(it.name, it.value) }.toMutableList(),
            ).also {
                it.secret = held.secret
                it.secretVariableId = held.secretVariableId
                it.appToken = held.appToken
                it.appTokenVariableId = held.appTokenVariableId
                it.userToken = held.userToken
                it.userTokenVariableId = held.userTokenVariableId
                it.clientCertificate = held.clientCertificate
                it.clientCertificateVariableId = held.clientCertificateVariableId
                it.clientKey = held.clientKey
                it.clientKeyVariableId = held.clientKeyVariableId
                it.clientKeyPassword = held.clientKeyPassword
                it.clientKeyPasswordVariableId = held.clientKeyPasswordVariableId
            },
        )
        events.publishEvent(WorkspaceConnectionSaved(requireNotNull(copy.id)))
        return view(copy)
    }

    /**
     * Backs the connection settings form. An inherited connection keeps the
     * default's name, type and URL; everything else is the workspace's to set.
     * A null secret leaves the stored credentials alone, an empty one clears them.
     */
    @Transactional
    fun updateWorkspaceConnection(id: Long, input: UpdateWorkspaceConnectionInput): WorkspaceConnectionView {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        applyUpdate(connection, input)
        // Whatever the last probe found described the old configuration.
        connection.forgetLastCheck()
        // And a token minted with the old App, installation or key is not this connection's any more.
        githubApps.forget(id)

        events.publishEvent(WorkspaceConnectionSaved(id))
        return view(connection)
    }

    /**
     * The settings form's Test, on what the form holds rather than on what was
     * last saved: a changed address was otherwise tested only once somebody
     * had already saved it, which is the order nobody wants.
     *
     * The stored row is read and the form laid over it exactly as Save would -
     * one [applyUpdate] for both, so the two cannot disagree about what a field
     * means - and the result is checked and thrown away. Not @Transactional, on
     * purpose: the row is detached the moment it is read, so nothing done to it
     * here can be flushed, and no transaction is held open across a check that
     * reaches the network. What the form leaves alone - a masked credential -
     * is the stored one, which is what testing an edit of it means.
     */
    fun testEditedConnection(id: Long, input: UpdateWorkspaceConnectionInput): CheckResult {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        applyUpdate(connection, input)
        return checkOf(connection, asTyped = true)
    }

    /** What Save does to a row with the form's input, short of saving it. */
    private fun applyUpdate(connection: WorkspaceConnection, input: UpdateWorkspaceConnectionInput) {
        if (!connection.inherited) {
            input.name?.trim()?.let { name ->
                if (name.isEmpty()) throw ConnectionNameInvalidException()
                if (name != connection.name && workspaceConnections.findByWorkspaceIdAndName(connection.workspaceId, name) != null) {
                    throw ConnectionNameTakenException(name)
                }
                connection.name = name
            }
            input.type?.let { connection.type = it }
            // Null leaves the plugin kind alone; an empty string takes it off. Issue #363.
            input.pluginType?.let { connection.pluginType = it.trim().ifEmpty { null } }
            // The same for the preset it was made from: null leaves it, empty makes it a hand-typed one.
            input.preset?.let { connection.preset = it.trim().ifEmpty { null } }
            if (connection.pluginType != null && connection.type != ConnectionType.HTTP) {
                throw ConnectionPluginTypeInvalidException("A plugin's kind of connection is an HTTP connection")
            }
            input.url?.let { typedUrl(connection.type, it) }?.let { url ->
                if (url.isEmpty()) throw ConnectionUrlInvalidException()
                connection.url = url
            }
            // Null leaves it as it is; an empty one takes it off.
            input.description?.let { connection.description = it.described() }
        }

        val signedInAsApp = connection.authType == AuthType.GITHUB_APP
        input.authType?.let { connection.authType = it }
        input.urlOverride?.let { connection.urlOverride = typedUrl(connection.type, it).ifEmpty { null } }
        input.grantNewAgents?.let { connection.grantNewAgents = it }
        input.agentHttpPaths?.let { connection.agentHttpPaths = it }
        input.agentHttpMethods?.let { connection.agentHttpMethods = methodsGiven(it) }

        /*
         * The two credentials, each answering for itself.
         *
         * A value given keeps a copy here and drops any reference that field
         * held; a variable given reads it and drops any copy; nothing given
         * leaves that field exactly as it was, which is what a masked box sends.
         * An emptied box clears the field whichever kind it was, and is the only
         * way back to a connection with nothing configured.
         *
         * One switch for the whole card cannot say this. A Slack connection
         * keeps a bot token and an app-level token, and "this connection reads a
         * workspace secret" cannot mean one of them without meaning the other -
         * which is #244 in a sentence.
         */
        val ownSecret = input.secret?.trim()
        val secretVariable =
            references.bind(connection.workspaceId, input.secretVariableId, ownSecret?.ifEmpty { null })
        when {
            secretVariable != null -> {
                connection.secretVariableId = secretVariable
                connection.secret = null
            }

            ownSecret != null -> {
                connection.secret = ownSecret.ifEmpty { null }
                connection.secretVariableId = null
            }
        }

        val ownAppToken = input.appToken?.trim()
        val appTokenVariable =
            references.bind(connection.workspaceId, input.appTokenVariableId, ownAppToken?.ifEmpty { null })
        when {
            appTokenVariable != null -> {
                connection.appTokenVariableId = appTokenVariable
                connection.appToken = null
            }

            ownAppToken != null -> {
                connection.appToken = ownAppToken.ifEmpty { null }
                connection.appTokenVariableId = null
            }
        }

        val ownUserToken = input.userToken?.trim()
        val userTokenVariable =
            references.bind(connection.workspaceId, input.userTokenVariableId, ownUserToken?.ifEmpty { null })
        when {
            userTokenVariable != null -> {
                connection.userTokenVariableId = userTokenVariable
                connection.userToken = null
            }

            ownUserToken != null -> {
                connection.userToken = ownUserToken.ifEmpty { null }
                connection.userTokenVariableId = null
            }
        }

        val ownCertificate = input.clientCertificate?.trim()
        val certificateVariable =
            references.bind(connection.workspaceId, input.clientCertificateVariableId, ownCertificate?.ifEmpty { null })
        when {
            certificateVariable != null -> {
                connection.clientCertificateVariableId = certificateVariable
                connection.clientCertificate = null
            }

            ownCertificate != null -> {
                connection.clientCertificate = ownCertificate.ifEmpty { null }
                connection.clientCertificateVariableId = null
            }
        }
        val ownClientKey = input.clientKey?.trim()
        val clientKeyVariable =
            references.bind(connection.workspaceId, input.clientKeyVariableId, ownClientKey?.ifEmpty { null })
        when {
            clientKeyVariable != null -> {
                connection.clientKeyVariableId = clientKeyVariable
                connection.clientKey = null
            }

            ownClientKey != null -> {
                connection.clientKey = ownClientKey.ifEmpty { null }
                connection.clientKeyVariableId = null
            }
        }

        // Not trimmed: a passphrase may begin or end with a space.
        val ownKeyPassword = input.clientKeyPassword
        val keyPasswordVariable =
            references.bind(connection.workspaceId, input.clientKeyPasswordVariableId, ownKeyPassword?.ifEmpty { null })
        when {
            keyPasswordVariable != null -> {
                connection.clientKeyPasswordVariableId = keyPasswordVariable
                connection.clientKeyPassword = null
            }

            ownKeyPassword != null -> {
                connection.clientKeyPassword = ownKeyPassword.ifEmpty { null }
                connection.clientKeyPasswordVariableId = null
            }
        }
        input.smtpPort?.let { connection.smtpPort = it.takeIf { port -> port > 0 } }
        input.smtpUsername?.let { connection.smtpUsername = it.trim().ifEmpty { null } }
        input.smtpFrom?.let { connection.smtpFrom = it.trim().ifEmpty { null } }
        input.smtpSecurity?.let { connection.smtpSecurity = it }
        // Null leaves it as it is; an empty one goes back to the inbox.
        input.mailFolder?.let { connection.mailFolder = folderGiven(connection.type, it) }
        // Null leaves it as it is; an empty one takes it off.
        input.clientId?.let { connection.clientId = clientIdGiven(connection.type, it, connection.authType) }
        input.tenantId?.let { connection.tenantId = tenantIdGiven(connection.type, it) }
        input.installationId?.let { connection.installationId = installationIdGiven(connection.type, it, connection.authType) }
        input.headers?.let { connection.headers = referencedHeaders(connection.workspaceId, it) }
        input.pluginFields?.let { connection.pluginFields = if (connection.pluginType == null) mutableListOf() else it.toConnectionFields() }
        // Last, so that neither a URL in the input nor a type changed by this
        // very call can leave a Slack connection pointing anywhere but Slack.
        // Same reason as on create: there is one answer, so nothing asks.
        if (connection.type == ConnectionType.SLACK) {
            connection.url = SLACK_API_URL
            connection.authType = AuthType.BEARER_TOKEN
        }
        // Reddit likewise: one API, asked with a token got from the app, never a header of the form's.
        if (connection.type == ConnectionType.REDDIT) {
            connection.url = REDDIT_API_URL
            connection.authType = AuthType.NONE
        }
        // An installation belongs to an App: a connection that no longer signs in as one keeps no installation id.
        if (connection.authType != AuthType.GITHUB_APP) connection.installationId = null
        // Nor its credential: a private key left behind would be sent to the far end as the bearer token, and a
        // token left behind is no key. One given in this same call is the new way's own, and stays.
        if (signedInAsApp != (connection.authType == AuthType.GITHUB_APP) && secretVariable == null && ownSecret == null) {
            connection.secret = null
            connection.secretVariableId = null
        }
    }

    /**
     * Clears the workspace's credentials. A connection the workspace added itself has
     * nothing to fall back on, so it goes; an inherited one returns to the
     * admin default.
     */
    @Transactional
    fun disconnectWorkspaceConnection(id: Long): Boolean {
        val connection = workspaceConnections.findByIdOrNull(id) ?: return false

        if (connection.inherited) {
            connection.secret = null
            connection.secretVariableId = null
            connection.appToken = null
            connection.appTokenVariableId = null
            connection.userToken = null
            connection.userTokenVariableId = null
            connection.clientCertificate = null
            connection.clientCertificateVariableId = null
            connection.clientKey = null
            connection.clientKeyVariableId = null
            connection.clientKeyPassword = null
            connection.clientKeyPasswordVariableId = null
            // Who the workspace logged in as and sent from is as much its own as
            // the password was, so disconnecting leaves none of it behind.
            connection.smtpUsername = null
            connection.smtpFrom = null
            connection.smtpPort = null
            connection.clientId = null
            connection.tenantId = null
            connection.installationId = null
            connection.urlOverride = null
            connection.headers = mutableListOf()
            connection.forgetLastCheck()
        } else {
            workspaceConnections.delete(connection)
        }
        return true
    }

    /**
     * Calls the other end and keeps what came back, so the workspace screen reports an
     * observation rather than the mere presence of a credential.
     */
    @Transactional
    fun testWorkspaceConnection(id: Long): WorkspaceConnectionView {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)

        // A mail server is not asked whether it serves a page. It is asked
        // whether it opens a session and takes the credentials, which is the only
        // question about it that a check can answer without sending anybody a mail.
        val result = checkOf(connection)
        connection.lastCheckStatus = result.outcome
        connection.lastCheckMessage = result.message
        connection.lastCheckedAt = OffsetDateTime.now()
        return view(connection)
    }

    /**
     * The same question about a connection not yet added: the Add dialog's Test.
     *
     * Nothing is written. The row is built as [createWorkspaceConnection] would
     * build it and handed to the same checks, unsaved - rather than saved and
     * rolled back, because a plugin's check reaches the network, and on SQLite a
     * transaction held open across that holds every other writer with it.
     */
    fun testDraftConnection(input: CreateWorkspaceConnectionInput): CheckResult {
        val slack = input.type == ConnectionType.SLACK
        val url = fixedUrl(input.type) ?: typedUrl(input.type, input.url)
        if (url.isEmpty()) throw ConnectionUrlInvalidException()
        val pluginType = input.pluginType?.trim()?.ifEmpty { null }
        if (pluginType != null && input.type != ConnectionType.HTTP) {
            throw ConnectionPluginTypeInvalidException("A plugin's kind of connection is an HTTP connection")
        }
        val ownSecret = input.secret?.trim()?.ifEmpty { null }
        val secretVariable = references.bind(input.workspaceId, input.secretVariableId, ownSecret)
        val ownClientKey = input.clientKey?.trim()?.ifEmpty { null }
        val clientKeyVariable = references.bind(input.workspaceId, input.clientKeyVariableId, ownClientKey)
        val ownCertificate = input.clientCertificate.certificate()
        val certificateVariable = references.bind(input.workspaceId, input.clientCertificateVariableId, ownCertificate)
        val ownKeyPassword = input.clientKeyPassword?.ifEmpty { null }
        val keyPasswordVariable = references.bind(input.workspaceId, input.clientKeyPasswordVariableId, ownKeyPassword)
        val draft = WorkspaceConnection(
            workspaceId = input.workspaceId,
            name = input.name.trim(),
            type = input.type,
            pluginType = pluginType,
            preset = input.preset?.trim()?.ifEmpty { null },
            url = url,
            authType = if (slack) AuthType.BEARER_TOKEN else if (input.type == ConnectionType.REDDIT || input.type == ConnectionType.TEAMS) AuthType.NONE else input.authType ?: AuthType.NONE,
            secret = if (secretVariable == null) ownSecret else null,
            secretVariableId = secretVariable,
            clientCertificate = if (certificateVariable == null) ownCertificate else null,
            clientCertificateVariableId = certificateVariable,
            clientKey = if (clientKeyVariable == null) ownClientKey else null,
            clientKeyVariableId = clientKeyVariable,
            clientKeyPassword = if (keyPasswordVariable == null) ownKeyPassword else null,
            clientKeyPasswordVariableId = keyPasswordVariable,
            smtpPort = input.smtpPort,
            smtpUsername = input.smtpUsername?.trim()?.ifEmpty { null },
            smtpFrom = input.smtpFrom?.trim()?.ifEmpty { null },
            smtpSecurity = input.smtpSecurity ?: defaultSecurity(input.type),
            mailFolder = folderGiven(input.type, input.mailFolder),
            clientId = clientIdGiven(input.type, input.clientId, input.authType),
            tenantId = tenantIdGiven(input.type, input.tenantId),
            installationId = installationIdGiven(input.type, input.installationId, input.authType),
            headers = referencedHeaders(input.workspaceId, input.headers.orEmpty()),
            pluginFields = if (pluginType == null) mutableListOf() else input.pluginFields.orEmpty().toConnectionFields(),
        )
        return checkOf(draft)
    }

    /**
     * The one question every Test asks of a row, saved or not. A mail server is
     * asked whether it opens a session and takes the credentials; a plugin's kind
     * is asked of the plugin first, whether what answers is the service and not
     * only whether something does; anything else is probed.
     */
    private fun checkOf(connection: WorkspaceConnection, asTyped: Boolean = false): CheckResult =
        if (connection.type == ConnectionType.SMTP) {
            mail.check(connection)
        } else if (connection.type == ConnectionType.IMAP) {
            // Logs in, opens the folder and counts what is in it - read only, so nothing is marked.
            inbox.check(connection)
        } else if (connection.type == ConnectionType.SMPP) {
            // Logs in to the gateway and out again: the one thing a system id and a password are for.
            sms.probe(connection).let { (ok, said) -> CheckResult(if (ok) CheckOutcome.CONNECTED else CheckOutcome.FAILED, said) }
        } else if (connection.type == ConnectionType.REDDIT) {
            // Asks Reddit for an app-only token: the one thing an id and a secret are for.
            reddit.check(connection)
        } else if (connection.type == ConnectionType.TEAMS) {
            // Asks the bot's tenant for a token: the app id, the tenant and the secret have to agree.
            teams.check(connection)
        } else if (connection.authType == AuthType.GITHUB_APP) {
            // Mints an installation token and says which account the installation is on. Issue #79.
            githubApps.check(requireNotNull(credentials.githubApp(connection)))
        } else {
            connection.pluginType?.let { pluginChecks.ifAvailable?.check(connection, asTyped) }
                ?: probe.check(credentials.target(connection), connection.type)
        }

    /**
     * Hands the stored credentials back, for the settings form's "Reveal" action.
     *
     * The audit entry belongs in orknux-server, where it can be attributed to
     * the person who asked; this log line is the connector's own record that a
     * credential left it.
     */
    @Transactional
    fun revealWorkspaceConnectionSecret(id: Long): String? {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        // A field reading a variable reveals nothing here. Revealing a secret is
        // a deliberate act recorded against the secret - `revealVariable` writes
        // "Variable X revealed" into the audit log - and a second door onto the
        // same value through the connection would be that value read with the
        // wrong thing's name on the record.
        if (connection.secretVariableId != null) return null
        log.info("Credentials for connection {} (workspace {}) revealed", connection.name, connection.workspaceId)
        return connection.secret
    }

    /**
     * The same for the app-level token, which is stored the same way and until
     * now could only be written: a token nobody can read back cannot be compared
     * with the one in Slack, so the only way to answer "is the right one in
     * there" was to type it again.
     *
     * A method of its own rather than a flag on [revealWorkspaceConnectionSecret],
     * because the log line is the point of both and it has to say which of the
     * two credentials left.
     */
    @Transactional
    fun revealWorkspaceConnectionAppToken(id: Long): String? {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        if (connection.appTokenVariableId != null) return null
        log.info("App-level token for connection {} (workspace {}) revealed", connection.name, connection.workspaceId)
        return connection.appToken
    }

    /** And for the user token, for the same reason and under the same rule. */
    @Transactional
    fun revealWorkspaceConnectionUserToken(id: Long): String? {
        val connection = workspaceConnections.findByIdOrNull(id) ?: throw ConnectionNotFoundException(id)
        if (connection.userTokenVariableId != null) return null
        log.info("User token for connection {} (workspace {}) revealed", connection.name, connection.workspaceId)
        return connection.userToken
    }

    /**
     * A connection's headers as a save stores them: each typed, or reading one
     * of the workspace's variables - checked now, while somebody can fix it, the
     * way a credential's reference is. A plain value may be read as well as a
     * secret: a header is as often a tenant id as a key.
     */
    private fun referencedHeaders(workspaceId: Long, given: List<HttpHeaderInput>): MutableList<HttpHeader> =
        references.boundHeaders(workspaceId, given)

    /** The methods given, as stored; refused whole where one is not a method the HTTP tools send. */
    private fun methodsGiven(given: List<String>): String =
        agentHttpMethodsOf(given) ?: throw ConnectionMethodInvalidException(given)

    /**
     * A connection as a screen sees it, with the variables its two credentials
     * read named.
     *
     * The names are read here rather than left to the caller so that a broken
     * reference has somewhere to be reported from. Two lookups per connection at
     * worst, and a workspace has a handful of them.
     */
    private fun view(connection: WorkspaceConnection) = WorkspaceConnectionView(
        connection,
        references.describe(connection.workspaceId, connection.secretVariableId),
        references.describe(connection.workspaceId, connection.appTokenVariableId),
        references.describe(connection.workspaceId, connection.userTokenVariableId),
        references.describe(connection.workspaceId, connection.clientKeyVariableId),
        references.describe(connection.workspaceId, connection.clientCertificateVariableId),
        references.describe(connection.workspaceId, connection.clientKeyPasswordVariableId),
        connection.headers.mapNotNull { it.variableId }.distinct()
            .associateWith { references.describe(connection.workspaceId, it)?.name },
    )

    private companion object {
        val log = LoggerFactory.getLogger(WorkspaceConnectionService::class.java)
    }
}

/**
 * Headers as a save stores them, for a connection or an MCP server alike:
 * each typed, or reading one of the workspace's variables - checked now, while
 * somebody can fix it, the way a credential's reference is. A plain value may
 * be read as well as a secret: a header is as often a tenant id as a key.
 */
fun SecretReferences.boundHeaders(workspaceId: Long, given: List<HttpHeaderInput>): MutableList<HttpHeader> = given
    .map { header ->
        val variableId = header.variableId?.let { id -> bindAny(workspaceId, id, header.value.trim().ifEmpty { null }) }
        HttpHeader(name = header.name.trim(), value = if (variableId == null) header.value.trim() else "", variableId = variableId)
    }
    .filter { it.name.isNotEmpty() }
    .toMutableList()

/**
 * How a new mail connection is secured when the form does not say: STARTTLS on
 * 587 for sending, as it always was, and TLS on 993 for reading - which is what
 * every public mailbox provider listens on.
 */
private fun defaultSecurity(type: ConnectionType): MailSecurity = when (type) {
    ConnectionType.IMAP -> MailSecurity.TLS
    // SMPP has no STARTTLS: plain on 2775, or TLS where the gateway offers it.
    ConnectionType.SMPP -> MailSecurity.NONE
    else -> MailSecurity.STARTTLS
}

/**
 * The address a type with only one has, filled in rather than asked for: Slack's
 * API, and Reddit's. Null for every type whose address is the form's.
 */
internal fun fixedUrl(type: ConnectionType): String? = when (type) {
    ConnectionType.SLACK -> SLACK_API_URL
    ConnectionType.REDDIT -> REDDIT_API_URL
    ConnectionType.TEAMS -> TEAMS_API_URL
    else -> null
}

/** An app's client id as it is kept: only on REDDIT and TEAMS, trimmed, and nothing rather than blank. */
private fun clientIdGiven(type: ConnectionType, clientId: String?, authType: AuthType? = null): String? =
    clientId?.trim()?.takeIf {
        (type == ConnectionType.REDDIT || type == ConnectionType.TEAMS || (type == ConnectionType.HTTP && authType == AuthType.GITHUB_APP)) && it.isNotEmpty()
    }?.take(200)

/** A GitHub App connection's installation id; kept only on an HTTP connection signing in as an App. Issue #79. */
private fun installationIdGiven(type: ConnectionType, installationId: String?, authType: AuthType?): String? =
    installationId?.trim()?.takeIf { type == ConnectionType.HTTP && authType == AuthType.GITHUB_APP && it.isNotEmpty() }?.take(32)

/** A Teams bot's tenant as it is kept: only on TEAMS, trimmed, and nothing rather than blank. */
private fun tenantIdGiven(type: ConnectionType, tenantId: String?): String? =
    tenantId?.trim()?.takeIf { type == ConnectionType.TEAMS && it.isNotEmpty() }?.take(64)

/** The folder as it is kept: only on IMAP, trimmed, and nothing rather than blank or the inbox spelled out. */
private fun folderGiven(type: ConnectionType, folder: String?): String? =
    folder?.trim()?.takeIf { type == ConnectionType.IMAP && it.isNotEmpty() && !it.equals(INBOX, ignoreCase = true) }?.take(255)

/** One header as a form sends it: typed, or [variableId] naming the workspace variable it reads. */
data class HttpHeaderInput(val name: String, val value: String, val variableId: Long? = null)

/** A pasted certificate with its edges trimmed; blank is none. */
private fun String?.certificate(): String? = this?.trim()?.ifEmpty { null }

/**
 * Drops blank names so an empty row in the form does not become a header.
 * Typed values only: a reference is checked where it is saved, through
 * [boundHeaders], and one arriving anywhere else is left out rather than
 * stored unchecked.
 */
fun List<HttpHeaderInput>.toHttpHeaders(): MutableList<HttpHeader> = this
    .filter { it.variableId == null }
    .map { HttpHeader(name = it.name.trim(), value = it.value.trim()) }
    .filter { it.name.isNotEmpty() }
    .toMutableList()

data class CreateWorkspaceConnectionInput(
    val workspaceId: Long,
    val name: String,
    val type: ConnectionType,
    /** Which plugin-declared kind of host this is, as `key/name`; only with [ConnectionType.HTTP]. Issue #363. */
    val pluginType: String? = null,
    /** Which plugin's preset of a built-in kind it is made from, as `key/name`; its values are already in this input. */
    val preset: String? = null,
    /** Required, except for the types that have one address: Slack is filled in. */
    val url: String? = null,
    /** What it is for, in a sentence. */
    val description: String? = null,
    /** Ignored for Slack, which is always a bearer token. */
    val authType: AuthType? = null,
    val secret: String? = null,
    /** A workspace secret to read the bot token, credential or password from. */
    val secretVariableId: Long? = null,
    /** Slack's app-level token. Optional: with one the connection also listens. */
    val appToken: String? = null,
    /** A workspace secret to read the app-level token from; its own choice. */
    val appTokenVariableId: Long? = null,
    /** Slack's user token (`xoxp-`). Optional: with one the connection can also search. */
    val userToken: String? = null,
    /** A workspace secret to read the user token from; its own choice. */
    val userTokenVariableId: Long? = null,
    /** A client certificate, PEM, for a far end that asks for one (mutual TLS). */
    val clientCertificate: String? = null,
    /** A workspace secret to read the certificate from instead; its own choice. */
    val clientCertificateVariableId: Long? = null,
    /** Its private key, PEM. */
    val clientKey: String? = null,
    /** A workspace secret to read the private key from; its own choice. */
    val clientKeyVariableId: Long? = null,
    /** The passphrase the private key is protected with, where it is. */
    val clientKeyPassword: String? = null,
    /** A workspace secret to read the passphrase from; its own choice. */
    val clientKeyPasswordVariableId: Long? = null,
    /** Where the mail server listens; null takes the port [smtpSecurity] implies. */
    val smtpPort: Int? = null,
    /** Null sends without authenticating; the password arrives as [secret]. */
    val smtpUsername: String? = null,
    val smtpFrom: String? = null,
    val smtpSecurity: MailSecurity? = null,
    /** The folder an IMAP connection reads; null or empty reads the inbox. */
    val mailFolder: String? = null,
    /** A Reddit connection's app's client id, or a Teams bot's app id; its secret arrives as [secret]. */
    val clientId: String? = null,
    /** A Teams bot's directory. */
    val tenantId: String? = null,
    /** A GitHub App connection's installation id; its App id arrives as [clientId] and its private key as [secret]. */
    val installationId: String? = null,
    val headers: List<HttpHeaderInput>? = null,
    /** Whether new agents start with it granted; null is no. */
    val grantNewAgents: Boolean? = null,
    /** Whether agents granted it may call it at a path through the HTTP tools; null is no. */
    val agentHttpPaths: Boolean? = null,
    /** Which methods those calls may use; null is GET and HEAD. */
    val agentHttpMethods: List<String>? = null,
    /** Values for the fields its plugin's kind declares; only with [pluginType]. */
    val pluginFields: List<ConnectionFieldInput>? = null,
)

data class UpdateWorkspaceConnectionInput(
    /** Ignored for inherited connections, which follow the admin default. */
    val name: String? = null,
    val type: ConnectionType? = null,
    /** Null leaves the plugin kind as it is; an empty string clears it. Issue #363. */
    val pluginType: String? = null,
    /** The preset it was made from. Null leaves it as it is; an empty string clears it. */
    val preset: String? = null,
    val url: String? = null,
    /** Null leaves it as it is; empty takes it off. Ignored for inherited connections. */
    val description: String? = null,
    val urlOverride: String? = null,
    /** Null leaves it as it is. */
    val grantNewAgents: Boolean? = null,
    /** Null leaves it as it is. */
    val agentHttpPaths: Boolean? = null,
    /** Null leaves them as they are; a list replaces them. */
    val agentHttpMethods: List<String>? = null,
    val authType: AuthType? = null,
    /**
     * Null leaves the stored credential alone; empty clears it, reference and
     * all. A value stores a copy here and drops any reference.
     */
    val secret: String? = null,
    /**
     * Points the bot token, credential or password at a workspace secret,
     * dropping any copy it held. Null leaves it as it is; sending it with
     * [secret] is refused.
     */
    val secretVariableId: Long? = null,
    /** The Slack app-level token, with the same null and empty meaning. */
    val appToken: String? = null,
    /** And the app-level token's own reference, chosen separately from [secretVariableId]. */
    val appTokenVariableId: Long? = null,
    /** The Slack user token, with the same null and empty meaning. */
    val userToken: String? = null,
    /** And the user token's own reference, chosen separately again. */
    val userTokenVariableId: Long? = null,
    /** The client certificate, PEM. Null leaves it as it is; empty takes it off, reference and all. */
    val clientCertificate: String? = null,
    /** And the certificate's own reference. */
    val clientCertificateVariableId: Long? = null,
    /** Its private key, with the same null and empty meaning as [secret]. */
    val clientKey: String? = null,
    /** And the private key's own reference. */
    val clientKeyVariableId: Long? = null,
    /** The key's passphrase, with the same null and empty meaning as [secret]. */
    val clientKeyPassword: String? = null,
    /** And the passphrase's own reference. */
    val clientKeyPasswordVariableId: Long? = null,
    val smtpPort: Int? = null,
    val smtpUsername: String? = null,
    val smtpFrom: String? = null,
    val smtpSecurity: MailSecurity? = null,
    /** The folder an IMAP connection reads. Null leaves it as it is; empty goes back to the inbox. */
    val mailFolder: String? = null,
    /** A Reddit connection's app's client id, or a Teams bot's app id. Null leaves it as it is; empty takes it off. */
    val clientId: String? = null,
    /** A Teams bot's directory. Null leaves it as it is; empty takes it off. */
    val tenantId: String? = null,
    /** A GitHub App connection's installation id. Null leaves it as it is; empty takes it off. */
    val installationId: String? = null,
    val headers: List<HttpHeaderInput>? = null,
    /** Null leaves them as they are; a list replaces them all. */
    val pluginFields: List<ConnectionFieldInput>? = null,
)

/**
 * A header as a screen sees it: a typed value, or the variable it reads by id
 * and name - never what that variable holds. A name of null with an id is a
 * reference to a variable that has gone.
 */
data class HttpHeaderView(val name: String, val value: String, val variableId: Long? = null, val variableName: String? = null)

/** One value of a field a plugin's kind of connection declares. */
data class ConnectionFieldInput(val name: String, val value: String)

/** Drops blank values: an empty box is a field left unset, not a field set to nothing. */
fun List<ConnectionFieldInput>.toConnectionFields(): MutableList<ConnectionField> = this
    .map { ConnectionField(name = it.name.trim(), value = it.value.trim()) }
    .filter { it.name.isNotEmpty() && it.value.isNotEmpty() }
    .distinctBy { it.name }
    .toMutableList()

data class ConnectionFieldView(val name: String, val value: String)

data class WorkspaceConnectionView(
    val id: Long,
    val workspaceId: Long,
    val name: String,
    val type: ConnectionType,
    /** The admin default, or the workspace's own URL for a connection it added. */
    val url: String,
    /** What it is for, in a sentence, or null. */
    val description: String?,
    val urlOverride: String?,
    /** Whether a new agent starts with it granted. */
    val grantNewAgents: Boolean,
    /** Whether agents granted it may call it at a path of their own through the HTTP tools. */
    val agentHttpPaths: Boolean = false,
    /** Which methods those calls may use. */
    val agentHttpMethods: List<String> = agentHttpMethodList(DEFAULT_AGENT_HTTP_METHODS),
    /** Where requests actually go: the override when set, the default otherwise. */
    val effectiveUrl: String,
    val authType: AuthType,
    /** Which plugin-declared kind of host this is, as `key/name`, or null. Issue #363. */
    val pluginType: String?,
    /** Which plugin's preset it was made from, as `key/name`, or null for one typed in by hand. */
    val preset: String? = null,
    val headers: List<HttpHeaderView>,
    /** The values of the fields its plugin's kind declares. */
    val pluginFields: List<ConnectionFieldView>,
    /** True while the workspace follows an admin default. */
    val inherited: Boolean,
    /** Whether the connection holds a credential of its own. False for one reading a variable. */
    val secretSet: Boolean,
    /** The workspace secret the credential is read from, or null when it keeps its own copy. */
    val secretVariableId: Long?,
    /** What that variable is called, and which catalog holds it. */
    val secretVariableName: String?,
    val secretVariableCatalog: String?,
    /**
     * A reference pointing at nothing.
     *
     * Should not happen - a variable a connection reads cannot be deleted - but
     * a restore, a workspace removed out from under it or a hand-edited database
     * can each produce one, and a connection that cannot say why it has no token
     * is precisely the failure this design exists to avoid.
     */
    val secretVariableMissing: Boolean,
    /** Whether an app-level token is stored, which is what makes Slack listen as well as send. */
    val appTokenSet: Boolean,
    /** The app-level token's own answers to the same four questions. */
    val appTokenVariableId: Long?,
    val appTokenVariableName: String?,
    val appTokenVariableCatalog: String?,
    val appTokenVariableMissing: Boolean,
    /** Whether a user token is stored, which is what makes Slack searchable. */
    val userTokenSet: Boolean,
    /** The user token's own answers to the same four questions. */
    val userTokenVariableId: Long?,
    val userTokenVariableName: String?,
    val userTokenVariableCatalog: String?,
    val userTokenVariableMissing: Boolean,
    /** The client certificate, PEM, as typed: it is public. Null where there is none. */
    val clientCertificate: String?,
    /** The certificate's answers to the same questions as a credential's: which variable it reads, if one. */
    val clientCertificateVariableId: Long?,
    val clientCertificateVariableName: String?,
    val clientCertificateVariableCatalog: String?,
    val clientCertificateVariableMissing: Boolean,
    /** Whether the certificate's private key is stored as a copy of the connection's own. */
    val clientKeySet: Boolean,
    /** The private key's own answers to the same four questions. */
    val clientKeyVariableId: Long?,
    val clientKeyVariableName: String?,
    val clientKeyVariableCatalog: String?,
    val clientKeyVariableMissing: Boolean,
    /** Whether a passphrase for the key is stored as the connection's own copy, and the four answers for its reference. */
    val clientKeyPasswordSet: Boolean,
    val clientKeyPasswordVariableId: Long?,
    val clientKeyPasswordVariableName: String?,
    val clientKeyPasswordVariableCatalog: String?,
    val clientKeyPasswordVariableMissing: Boolean,
    /** Where a mail connection sends: the port it uses, whoever it logs in as, and who it is from. */
    val smtpPort: Int?,
    val smtpUsername: String?,
    val smtpFrom: String?,
    val smtpSecurity: MailSecurity,
    /** The folder an IMAP connection reads, as it will be read: `INBOX` where none was chosen. Null on any other type. */
    val mailFolder: String?,
    /** A Reddit connection's app's client id, or a Teams bot's app id; null on any other type. */
    val clientId: String?,
    /** A Teams bot's directory; null on any other type. */
    val tenantId: String? = null,
    /** A GitHub App connection's installation id; null on any other. */
    val installationId: String? = null,
    val status: ConnectionStatus,
    /** What the last probe reported, for the settings screen. */
    val lastCheckMessage: String?,
    /** ISO-8601 offset date-time, or null when no probe has run. */
    val lastCheckedAt: String?,
) {
    /**
     * @param secretHeld the variable the credential reads, when it reads one and
     *   that variable is still there.
     * @param appTokenHeld the same for the app-level token, asked separately
     *   because the two fields choose separately.
     */
    constructor(
        connection: WorkspaceConnection,
        secretHeld: HeldSecret? = null,
        appTokenHeld: HeldSecret? = null,
        userTokenHeld: HeldSecret? = null,
        clientKeyHeld: HeldSecret? = null,
        clientCertificateHeld: HeldSecret? = null,
        clientKeyPasswordHeld: HeldSecret? = null,
        /** The name of each variable a header reads, by its id; a missing name is a variable that has gone. */
        headerVariables: Map<Long, String?> = emptyMap(),
    ) : this(
        id = requireNotNull(connection.id),
        workspaceId = connection.workspaceId,
        name = connection.name,
        type = connection.type,
        url = connection.url,
        description = connection.description,
        urlOverride = connection.urlOverride,
        grantNewAgents = connection.grantNewAgents,
        agentHttpPaths = connection.agentHttpPaths,
        agentHttpMethods = agentHttpMethodList(connection.agentHttpMethods),
        effectiveUrl = connection.effectiveUrl,
        authType = connection.authType,
        pluginType = connection.pluginType,
        preset = connection.preset,
        headers = connection.headers.map { HttpHeaderView(it.name, it.value, it.variableId, it.variableId?.let(headerVariables::get)) },
        pluginFields = connection.pluginFields.map { ConnectionFieldView(it.name, it.value) },
        inherited = connection.inherited,
        secretSet = !connection.secret.isNullOrBlank(),
        secretVariableId = connection.secretVariableId,
        secretVariableName = secretHeld?.name,
        secretVariableCatalog = secretHeld?.catalog,
        secretVariableMissing = connection.secretVariableId != null && secretHeld == null,
        appTokenSet = !connection.appToken.isNullOrBlank(),
        appTokenVariableId = connection.appTokenVariableId,
        appTokenVariableName = appTokenHeld?.name,
        appTokenVariableCatalog = appTokenHeld?.catalog,
        appTokenVariableMissing = connection.appTokenVariableId != null && appTokenHeld == null,
        userTokenSet = !connection.userToken.isNullOrBlank(),
        userTokenVariableId = connection.userTokenVariableId,
        userTokenVariableName = userTokenHeld?.name,
        userTokenVariableCatalog = userTokenHeld?.catalog,
        userTokenVariableMissing = connection.userTokenVariableId != null && userTokenHeld == null,
        clientCertificate = connection.clientCertificate,
        clientCertificateVariableId = connection.clientCertificateVariableId,
        clientCertificateVariableName = clientCertificateHeld?.name,
        clientCertificateVariableCatalog = clientCertificateHeld?.catalog,
        clientCertificateVariableMissing = connection.clientCertificateVariableId != null && clientCertificateHeld == null,
        clientKeySet = !connection.clientKey.isNullOrBlank(),
        clientKeyVariableId = connection.clientKeyVariableId,
        clientKeyVariableName = clientKeyHeld?.name,
        clientKeyVariableCatalog = clientKeyHeld?.catalog,
        clientKeyVariableMissing = connection.clientKeyVariableId != null && clientKeyHeld == null,
        clientKeyPasswordSet = !connection.clientKeyPassword.isNullOrEmpty(),
        clientKeyPasswordVariableId = connection.clientKeyPasswordVariableId,
        clientKeyPasswordVariableName = clientKeyPasswordHeld?.name,
        clientKeyPasswordVariableCatalog = clientKeyPasswordHeld?.catalog,
        clientKeyPasswordVariableMissing = connection.clientKeyPasswordVariableId != null && clientKeyPasswordHeld == null,
        // The port as it will be used, so the form shows what sending will do
        // rather than an empty field meaning a default nobody wrote down.
        smtpPort = connection.smtpPort ?: connection.smtpSecurity.defaultPortFor(connection.type),
        smtpUsername = connection.smtpUsername,
        smtpFrom = connection.smtpFrom,
        smtpSecurity = connection.smtpSecurity,
        mailFolder = if (connection.type == ConnectionType.IMAP) connection.mailFolder ?: INBOX else null,
        clientId = connection.clientId,
        tenantId = connection.tenantId,
        installationId = connection.installationId,
        status = connection.status,
        lastCheckMessage = connection.lastCheckMessage,
        lastCheckedAt = connection.lastCheckedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
    )
}
