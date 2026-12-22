package io.mszymanski.orknux.server.integration

import io.mszymanski.orknux.connector.connection.CheckOutcome
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.ConnectionPresetInvalidException
import io.mszymanski.orknux.connector.connection.CreateWorkspaceConnectionInput
import io.mszymanski.orknux.connector.connection.SlackDirectory
import io.mszymanski.orknux.connector.connection.SlackSocketService
import io.mszymanski.orknux.connector.connection.SlackSocketState
import io.mszymanski.orknux.connector.connection.SlackSocketStatus
import io.mszymanski.orknux.connector.connection.SlackSuggestion
import io.mszymanski.orknux.connector.connection.SlackSuggestions
import io.mszymanski.orknux.connector.connection.SlackTargetCheck
import io.mszymanski.orknux.connector.connection.SlackTargetKind
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.connection.UpdateWorkspaceConnectionInput
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.stereotype.Controller
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The connections one workspace holds. The connection module holds them and the
 * credentials; this checks the caller may see the workspace and records what they
 * did — including that a credential was revealed, which is a person's action.
 */
@Controller
class WorkspaceConnectionAPI(
    @param:org.springframework.context.annotation.Lazy private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    private val connections: WorkspaceConnectionService,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val slackDirectory: SlackDirectory,
    /** The kinds of host the loaded plugins declare, to refuse one nothing declares. Issue #363. */
    private val pluginKinds: io.mszymanski.orknux.server.plugin.PluginConnectionTypes,
    /** A Slack connection's socket: its state, and the Reconnect press. #592. */
    private val slackSockets: SlackSocketService,
    private val agents: io.mszymanski.orknux.server.agent.AgentRepository,
) {

    @QueryMapping
    fun workspaceConnections(@Argument workspaceId: Long): List<WorkspaceConnectionView> {
        requireWorkspaceAccess(workspaceId)
        return connections.workspaceConnections(workspaceId)
    }

    @QueryMapping
    fun workspaceConnection(@Argument id: Long): WorkspaceConnectionView? =
        connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }

    /**
     * Whether a Slack connection can see the user or channel typed into an
     * action's target field.
     *
     * A query and not a mutation, because it changes nothing and records
     * nothing: the connection's own check is a mutation because it stores what
     * it found and writes an audit entry, and this stores nothing. The shape it
     * follows is `memoryBudget` instead - a form asking a question about
     * something it has not saved yet, and being answered rather than refused.
     *
     * **Nothing here gates a save.** `createAction` and `updateAction` neither
     * call this nor know it exists, and `targetName` stays free text. The
     * answers it can give are wrong about a correct name often enough - a
     * private channel the bot is not in, a member who joined a minute ago, an
     * id from elsewhere - that refusing on them would cost more than the typos
     * it catches. So it advises and the person decides.
     *
     * **The target is a narrowing, not a requirement.** Omitted, both halves of
     * the connection are asked and the answers merged, and the answer says which
     * kind it turned out to be. That is the shape every caller has, because an
     * action stores no kind: there is one field, holding what somebody typed,
     * and this says what that turned out to be rather than being told first.
     *
     * Access is the one thing it does refuse on, and for the usual reason: the
     * question is asked of somebody else's connection or of none.
     */
    @QueryMapping
    fun slackTarget(
        @Argument connectionId: Long,
        @Argument target: MessageTarget?,
        @Argument name: String,
    ): SlackTargetCheck {
        requireSlackConnection(connectionId)
        return slackDirectory.check(connectionId, target?.let(::kindOf), name)
    }

    /**
     * The users or channels a Slack connection can see that match what somebody
     * has typed into an action's target field so far.
     *
     * The same question as `slackTarget` asked the other way round, and it
     * answers in the same vocabulary: an outcome and one line, with `UNCHECKED`
     * where there are no suggestions and why. A picker that empties itself with
     * nothing said under it reads as a broken connection, and the commonest
     * reason for it to empty is a bot token carrying no read scope - which is
     * what a token set up to post looks like.
     *
     * **This suggests and never gates.** `targetName` is free text and stays
     * free text: an id pasted out of somebody else's message, a member who
     * joined a minute ago and a private channel this bot is not in are all
     * unsuggestable and all perfectly valid, so the field has to accept what
     * this never offered. `createAction` and `updateAction` do not call it.
     *
     * **The target is a narrowing here too.** Omitted, one list comes back
     * holding both, every row saying which it is, so the one target field has a
     * single list to draw - and picking a row fills that field in, which is all
     * an action holds.
     *
     * Cheap to call on a keystroke, which is what it is for: the module reads
     * each connection's list once and filters it in memory. A merged question
     * reads the same two per-connection lists rather than a third of its own.
     * Access is the one thing it refuses on.
     */
    @QueryMapping
    fun slackSuggestions(
        @Argument connectionId: Long,
        @Argument target: MessageTarget?,
        @Argument typed: String?,
    ): SlackSuggestions {
        requireSlackConnection(connectionId)
        return slackDirectory.suggest(connectionId, target?.let(::kindOf), typed.orEmpty())
    }

    /**
     * Which of the two a suggested row is, in the vocabulary the caller sends
     * with.
     *
     * The row carries the module's own kind and the schema says [MessageTarget],
     * because a merged list holds both and a row that could not say which it is
     * would be undrawable. It is a mark beside a name and nothing an action
     * stores: what picking a row fills in is `targetName`, which is the whole of
     * where a send goes.
     */
    @SchemaMapping(typeName = "SlackSuggestion", field = "target")
    fun suggestionTarget(suggestion: SlackSuggestion): MessageTarget = targetOf(suggestion.kind)

    /** The same, for the one name a check settled - and null when it settled none. */
    @SchemaMapping(typeName = "SlackTargetCheck", field = "target")
    fun checkTarget(check: SlackTargetCheck): MessageTarget? = check.kind?.let(::targetOf)

    /**
     * Matched by hand rather than by name, so that adding a target the module
     * cannot look up is a compiler error here and not a surprise at runtime. The
     * module holds no notion of an action.
     */
    private fun kindOf(target: MessageTarget) = when (target) {
        MessageTarget.CHANNEL -> SlackTargetKind.CHANNEL
        MessageTarget.USER -> SlackTargetKind.USER
    }

    /** And back, for the same reason. */
    private fun targetOf(kind: SlackTargetKind) = when (kind) {
        SlackTargetKind.CHANNEL -> MessageTarget.CHANNEL
        SlackTargetKind.USER -> MessageTarget.USER
    }

    /** Access, and nothing else: what the connection turns out to be is the module's answer to give. */
    private fun requireSlackConnection(connectionId: Long) {
        connections.workspaceConnection(connectionId)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(connectionId)
    }

    @MutationMapping
    fun createWorkspaceConnection(@Argument input: CreateWorkspaceConnectionInput): WorkspaceConnectionView {
        requireWorkspaceAccess(input.workspaceId)
        requireKnownKind(input.pluginType)
        val created = connections.createWorkspaceConnection(withPreset(withDefaultUrl(input)))
        auditRecorder.record(input.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Connection ${created.name} added")
        return created
    }

    /** A copy of a connection beside it, credentials and all; see the service's duplicateWorkspaceConnection. */
    @MutationMapping
    fun duplicateWorkspaceConnection(@Argument id: Long): WorkspaceConnectionView {
        val held = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        val copy = connections.duplicateWorkspaceConnection(id)
        auditRecorder.record(held.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Connection ${held.name} copied as ${copy.name}")
        return copy
    }

    /**
     * The Add dialog's Test: what checking the connection would find, before it
     * is added. Nothing is stored, so the entry says it was tried, not changed.
     */
    @MutationMapping
    fun testNewWorkspaceConnection(@Argument input: CreateWorkspaceConnectionInput): ConnectionDraftCheck {
        requireWorkspaceAccess(input.workspaceId)
        requireKnownKind(input.pluginType)
        val result = connections.testDraftConnection(withPreset(withDefaultUrl(input)))
        val name = input.name.trim().ifEmpty { input.url.orEmpty().trim() }
        auditRecorder.record(
            input.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Connection $name tried before adding: ${result.outcome.name.lowercase()}",
        )
        return ConnectionDraftCheck(result.outcome, result.message)
    }

    /**
     * Backs the connection settings form. An inherited connection keeps the
     * default's name, type and URL; everything else is the workspace's to set.
     */
    @MutationMapping
    fun updateWorkspaceConnection(@Argument id: Long, @Argument input: UpdateWorkspaceConnectionInput): WorkspaceConnectionView {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)

        requireKnownKind(input.pluginType)
        val updated = connections.updateWorkspaceConnection(id, withPreset(connection, input))
        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Connection ${updated.name} settings updated",
        )
        return updated
    }

    /**
     * A plugin kind has to be one an enabled plugin declares: a label nothing
     * will ever offer to a picker is a connection nobody can choose. An empty
     * string is the clearing of one and passes. Issue #363.
     */
    /**
     * The input with its kind's default address where the URL was left empty -
     * AnkiConnect is http://localhost:8765 unless told otherwise. Here, where the
     * plugins are known, so that the module's own rule - a URL is required -
     * still holds for every other caller.
     */
    private fun withDefaultUrl(input: CreateWorkspaceConnectionInput): CreateWorkspaceConnectionInput {
        if (!input.url.isNullOrBlank()) return input
        val kind = input.pluginType?.trim()?.ifEmpty { null } ?: return input
        return pluginKinds.defaultUrl(kind)?.let { input.copy(url = it) } ?: input
    }

    /**
     * The input with its preset's values in, where it was made from one: the
     * preset's host always - that is what choosing Gmail means, so a typo cannot
     * send Gmail's password somewhere else - and the port, the security and the
     * folder where the form left them out, since a firewall that allows only
     * one port is the deployment's to answer. Here, where the plugins are
     * known; the module only keeps the preset's name.
     */
    private fun withPreset(input: CreateWorkspaceConnectionInput): CreateWorkspaceConnectionInput {
        val wanted = input.preset?.trim()?.ifEmpty { null } ?: return input
        val preset = requirePreset(wanted, input.type)
        return input.copy(
            preset = wanted,
            url = preset.url ?: input.url,
            smtpPort = input.smtpPort ?: preset.smtpPort,
            smtpSecurity = input.smtpSecurity ?: preset.smtpSecurity,
            mailFolder = input.mailFolder?.trim()?.ifEmpty { null } ?: preset.mailFolder,
        )
    }

    /**
     * The same on an edit: the host stays the preset's for as long as the
     * connection wears one. A preset whose plugin has since gone is left as it
     * is - the connection is an ordinary one of its kind and goes on working -
     * and an empty `preset` takes it off, after which the host is anybody's.
     */
    private fun withPreset(current: WorkspaceConnectionView, input: UpdateWorkspaceConnectionInput): UpdateWorkspaceConnectionInput {
        val wanted = (input.preset ?: current.preset)?.trim()?.ifEmpty { null } ?: return input
        val type = input.type ?: current.type
        val preset = if (input.preset == null) {
            pluginKinds.preset(wanted)?.also { held ->
                if (held.basedOn != type) throw presetMismatch(wanted, held.basedOn, type)
            } ?: return input
        } else {
            requirePreset(wanted, type)
        }
        return input.copy(url = preset.url ?: input.url)
    }

    /** A preset an enabled plugin declares, of the connection's own kind - or a refusal saying which it is not. */
    private fun requirePreset(id: String, type: ConnectionType): io.mszymanski.orknux.server.plugin.PluginConnectionPresetView {
        val preset = pluginKinds.preset(id)
            ?: throw ConnectionPresetInvalidException("No loaded plugin declares a connection preset called $id")
        if (preset.basedOn != type) throw presetMismatch(id, preset.basedOn, type)
        return preset
    }

    private fun presetMismatch(id: String, basedOn: ConnectionType, type: ConnectionType) =
        ConnectionPresetInvalidException("The preset $id makes ${basedOn.name} connections, and this one is ${type.name}")

    private fun requireKnownKind(pluginType: String?) {
        val wanted = pluginType?.trim()?.ifEmpty { null } ?: return
        if (!pluginKinds.known(wanted)) {
            throw io.mszymanski.orknux.connector.connection.ConnectionPluginTypeInvalidException(
                "No loaded plugin declares a connection kind called $wanted",
            )
        }
    }

    /**
     * Clears the workspace's credentials. A connection the workspace added itself has
     * nothing to fall back on, so it goes; an inherited one returns to the
     * admin default.
     */
    @MutationMapping
    fun disconnectWorkspaceConnection(@Argument id: Long): Boolean {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        if (!connections.disconnectWorkspaceConnection(id)) return false
        // Lent to other workspaces, it stops being lent: their agents lose the grant with it.
        sharing.removed(io.mszymanski.orknux.server.sharing.ShareKind.CONNECTION, id)

        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Connection ${connection.name} disconnected",
        )
        // Gone rather than back to its default: this workspace's own agents lose the grant too. Left behind it was an
        // id naming nothing, and every later save of the agent was refused over it.
        if (connections.workspaceConnection(id) == null) {
            agents.findGrantedConnection(connection.workspaceId, id).forEach { agent ->
                agent.connections.removeAll { it == id }
                agents.save(agent)
                auditRecorder.record(
                    connection.workspaceId,
                    WorkspaceAuditCategory.AGENT,
                    "Agent ${agent.name} no longer holds connection ${connection.name}: it was deleted",
                )
            }
        }
        return true
    }

    /** Calls the service and keeps what came back, which is what status reports. */
    @MutationMapping
    fun testWorkspaceConnection(@Argument id: Long): WorkspaceConnectionView {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)

        val checked = connections.testWorkspaceConnection(id)
        auditRecorder.record(
            checked.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Connection ${checked.name} checked: ${checked.status.name.lowercase().replace('_', ' ')}",
        )
        return checked
    }

    /**
     * The settings form's Test: the saved connection with the form's unsaved
     * changes laid over it. Stores nothing, the last check included - the
     * status a list shows describes what is saved, and this is not that yet.
     */
    @MutationMapping
    fun testEditedWorkspaceConnection(@Argument id: Long, @Argument input: UpdateWorkspaceConnectionInput): ConnectionDraftCheck {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        requireKnownKind(input.pluginType)
        val result = connections.testEditedConnection(id, withPreset(connection, input))
        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Connection ${connection.name} tried with unsaved changes: ${result.outcome.name.lowercase()}",
        )
        return ConnectionDraftCheck(result.outcome, result.message)
    }

    /** Hands the stored credentials to the settings form behind the "Reveal" action. */
    @MutationMapping
    fun revealWorkspaceConnectionSecret(@Argument id: Long): String? {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        access.requireSecretReader(connection.workspaceId)

        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Credentials for ${connection.name} revealed",
        )
        return connections.revealWorkspaceConnectionSecret(id)
    }

    /**
     * The same for the app-level token, which had no way back out at all.
     *
     * The entry names the credential rather than saying "Credentials", because
     * there are two now and a log that cannot tell them apart answers neither
     * question anybody asks it. The bot token's entry keeps its own wording, so
     * the lines already in the table go on meaning exactly what they meant.
     */
    @MutationMapping
    fun revealWorkspaceConnectionAppToken(@Argument id: Long): String? {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        access.requireSecretReader(connection.workspaceId)

        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "App-level token for ${connection.name} revealed",
        )
        return connections.revealWorkspaceConnectionAppToken(id)
    }

    /** And the user token, named the same way in the audit trail for the same reason. */
    @MutationMapping
    fun revealWorkspaceConnectionUserToken(@Argument id: Long): String? {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        access.requireSecretReader(connection.workspaceId)

        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "User token for ${connection.name} revealed",
        )
        return connections.revealWorkspaceConnectionUserToken(id)
    }

    /**
     * Closes a Slack connection's socket and opens it again, here and on every
     * other replica. #592.
     *
     * What used to be the only way to do this was a restart: a socket re-opened
     * only when its token changed, so one that died without the client noticing
     * stayed "open" and heard nothing. The audit entry is the person's action,
     * and is written whatever the socket then does - a press that ended in a
     * refused token was still a press.
     */
    @MutationMapping
    fun reconnectSlackConnection(@Argument id: Long): SlackSocketView {
        val connection = connections.workspaceConnection(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ConnectionNotFoundException(id)
        if (connection.type != ConnectionType.SLACK) throw ConnectionNotSlackException(id, connection.name)

        val state = slackSockets.reconnect(id)
        auditRecorder.record(
            connection.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            "Slack connection ${connection.name} reconnected",
        )
        return SlackSocketView.of(state)
    }

    /**
     * The socket's state, asked for by the one page that shows it.
     *
     * A field rather than a query of its own so the page reads it with the
     * connection; the list of connections does not select it, and so asks
     * nothing about sockets it does not draw.
     */
    @SchemaMapping(typeName = "WorkspaceConnection", field = "slackSocket")
    fun slackSocket(connection: WorkspaceConnectionView): SlackSocketView? =
        if (connection.type == ConnectionType.SLACK) SlackSocketView.of(slackSockets.stateOf(connection.id)) else null

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }
}

/** A Slack connection's socket, with its times written the way every other date here is. */
data class SlackSocketView(
    val status: SlackSocketStatus,
    val connectedSince: String?,
    val lastEventAt: String?,
    val lastFailure: String?,
    val lastFailureAt: String?,
    val appConnections: Int?,
    val sharedWithOthers: Boolean,
) {
    companion object {
        fun of(state: SlackSocketState) = SlackSocketView(
            status = state.status,
            connectedSince = state.connectedSince?.let(::written),
            lastEventAt = state.lastEventAt?.let(::written),
            lastFailure = state.lastFailure,
            lastFailureAt = state.lastFailureAt?.let(::written),
            appConnections = state.appConnections,
            sharedWithOthers = state.sharedWithOthers,
        )

        private fun written(at: Instant): String =
            at.atOffset(ZoneOffset.UTC).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    }
}

class ConnectionNotFoundException(val id: Long) : RuntimeException("No connection with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

/** Reconnecting a socket is a Slack connection's business; nothing else holds one. */
class ConnectionNotSlackException(val id: Long, val name: String) :
    RuntimeException("Connection $name is not a Slack connection, and has no socket to reconnect"), Refusal {

    override val arguments get() = mapOf("name" to name)
}

/**
 * Which of Slack's two kinds of name a lookup was asked about, or turned up.
 *
 * Here rather than on an action because nothing stores it. An action used to
 * carry one beside its target name and it never reached Slack; sending resolves
 * the name itself now, so which of the two it belongs to is found out at the
 * time. All that is left for this is picking which endpoint a lookup reads, and
 * a lookup asked without one reads both and says which the name turned out to
 * be.
 *
 * The connection module has its own `SlackTargetKind` and this is translated
 * into it by hand at the boundary, because the module holds no notion of the
 * server's vocabulary.
 */
enum class MessageTarget {
    CHANNEL,
    USER,
}

/** What testing a connection not yet added found. */
data class ConnectionDraftCheck(val status: CheckOutcome, val message: String)
