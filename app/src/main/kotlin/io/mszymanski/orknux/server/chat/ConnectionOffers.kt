package io.mszymanski.orknux.server.chat

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.connector.connection.AGENT_HTTP_METHODS
import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.CreateWorkspaceConnectionInput
import io.mszymanski.orknux.connector.connection.MailSecurity
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.interaction.InteractionAlreadyAnsweredException
import io.mszymanski.orknux.server.interaction.InteractionAnswerInvalidException
import io.mszymanski.orknux.server.interaction.InteractionHandler
import io.mszymanski.orknux.server.interaction.InteractionItem
import io.mszymanski.orknux.server.interaction.InteractionItems
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestNotFoundException
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.interaction.InteractionRequestView
import io.mszymanski.orknux.server.interaction.Interactions
import io.mszymanski.orknux.server.llm.SessionEventKind
import io.mszymanski.orknux.server.llm.SessionInbox
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime

/**
 * An agent offering to set up a connection, and the person filling it in where
 * they are reading.
 *
 * An agent that needed a GitHub token used to write out the steps - make a
 * fine-grained token, add an HTTP endpoint connection to api.github.com, paste
 * it, find the agent, grant it there - five screens the person had to find
 * while the conversation waited. [OFFER] puts the connection it means in front
 * of them instead: a card in the chat with the kind, the name, the address and
 * the settings proposed, the credential fields it needs empty, and Create.
 *
 * **The agent never holds the secret.** It names which credential fields are
 * needed, never their values; an argument that looks like a credential is
 * refused before anything is shown, and what it is told afterwards is the
 * connection's name and id, never what was typed. The credential goes from the
 * card to the same mutation the Integrations page uses - [SecretReferences]
 * binding a workspace secret where one was chosen, encrypted otherwise.
 *
 * **Created as the Integrations page creates.** The card's Create is
 * [WorkspaceConnectionAPI.createWorkspaceConnection] itself, with its access
 * check, its presets and its audit line; granting it to the agent is the same
 * write [GrantRequestTools.accept] makes, done only where the person may change
 * the agent, and said otherwise. The answer reaches the agent through its
 * inbox, as every answer that arrives after the turn does.
 *
 * Only a chat - and the quick chat - draws the card, as [QuestionTools] decides.
 * Anywhere else - a Slack direct message, a workflow, a task - nobody could
 * press it, so the tool answers with a link to the Integrations page with the
 * proposal filled in, for the agent to hand on.
 *
 * Stored as an ordinary [InteractionRequest] whose items are the proposal, one
 * per field ([Proposal.items]), so an interface that predates the card draws
 * a list of what is proposed and a Dismiss rather than nothing.
 */
@Service
class ConnectionOffers(
    private val interactions: ObjectProvider<Interactions>,
    private val requests: InteractionRequestRepository,
    private val questions: QuestionTools,
    private val connections: WorkspaceConnectionService,
    private val agents: AgentRepository,
    private val inbox: SessionInbox,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val revisions: ComponentRevisionRecorder,
    private val frames: io.mszymanski.orknux.server.llm.SessionFrames,
    private val access: WorkspaceAccess,
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    /** The Integrations page's own door: creating through it is creating as that page does. */
    @param:org.springframework.context.annotation.Lazy
    private val integrations: io.mszymanski.orknux.server.integration.WorkspaceConnectionAPI,
    /** The kinds of connection the loaded plugins bring, which an agent may offer by their id. */
    private val pluginKinds: io.mszymanski.orknux.server.plugin.PluginConnectionTypes,
    private val mapper: ObjectMapper,
) {

    fun handles(name: String): Boolean = name == OFFER

    /** Wherever it is granted: outside a chat it answers with a link rather than a card. */
    fun offered(agent: Agent): Boolean = BuiltInTools.granted(agent, OFFER)

    /** What the agent proposed: everything but the credential, which it only names. */
    data class Proposal(
        val type: ConnectionType,
        val name: String,
        val address: String?,
        val description: String?,
        /** The non-secret settings, by the names [SETTINGS] gives them. */
        val settings: Map<String, String>,
        val headers: Map<String, String>,
        /** The credential fields the person is asked for, by the names [CREDENTIALS] gives them. */
        val credentials: List<String>,
        val why: String,
        val how: String?,
        /** The plugin's kind of connection this is, as `key/name`; [type] is HTTP then, as such a connection is stored. */
        val pluginType: String? = null,
        /** What the plugin calls that kind, kept with the offer: the plugin may be gone when it is read. */
        val pluginLabel: String? = null,
    ) {
        /** What the kind is called in a sentence. */
        val kind: String get() = pluginLabel ?: pluginType ?: label(type)

        /**
         * As the request's items: one per field, its kind saying which part of
         * the proposal it is. Written by hand and read by hand ([of]), since a
         * shape in a database outlives the class it came from.
         */
        fun items(): List<InteractionItem> = buildList {
            add(InteractionItem(ITEM_TYPE, ITEM_TYPE, type.name))
            pluginType?.let { add(InteractionItem(pluginLabel ?: it, ITEM_PLUGIN_TYPE, it)) }
            add(InteractionItem(ITEM_NAME, ITEM_NAME, name))
            address?.let { add(InteractionItem(ITEM_ADDRESS, ITEM_ADDRESS, it)) }
            description?.let { add(InteractionItem(ITEM_DESCRIPTION, ITEM_DESCRIPTION, it)) }
            settings.forEach { (key, value) -> add(InteractionItem(key, ITEM_SETTING, value)) }
            headers.forEach { (key, value) -> add(InteractionItem(key, ITEM_HEADER, value)) }
            credentials.forEach { add(InteractionItem(it, ITEM_CREDENTIAL, null)) }
            add(InteractionItem(ITEM_WHY, ITEM_WHY, why))
            how?.let { add(InteractionItem(ITEM_HOW, ITEM_HOW, it)) }
        }

        companion object {
            fun of(items: List<InteractionItem>): Proposal? {
                fun one(kind: String) = items.firstOrNull { it.kind == kind }?.description
                val type = one(ITEM_TYPE)?.let { runCatching { ConnectionType.valueOf(it) }.getOrNull() } ?: return null
                return Proposal(
                    type = type,
                    name = one(ITEM_NAME) ?: return null,
                    address = one(ITEM_ADDRESS),
                    description = one(ITEM_DESCRIPTION),
                    settings = items.filter { it.kind == ITEM_SETTING }.associate { it.name to it.description.orEmpty() },
                    headers = items.filter { it.kind == ITEM_HEADER }.associate { it.name to it.description.orEmpty() },
                    credentials = items.filter { it.kind == ITEM_CREDENTIAL }.map { it.name },
                    why = one(ITEM_WHY).orEmpty(),
                    how = one(ITEM_HOW),
                    pluginType = one(ITEM_PLUGIN_TYPE),
                    pluginLabel = items.firstOrNull { it.kind == ITEM_PLUGIN_TYPE }?.name,
                )
            }
        }
    }

    fun run(agent: Agent, arguments: String, sessionId: Long?): String = try {
        val proposal = read(arguments)
        if (connections.workspaceConnections(agent.workspaceId).any { it.name.equals(proposal.name, ignoreCase = true) }) {
            throw Refused(
                "This workspace already has a connection called ${proposal.name}. If it is the one you need, ask to be " +
                    "given it with ${GrantRequestTools.ASK}; if it is another, offer this one under a different name",
            )
        }
        if (sessionId != null && questions.readInOrknux(sessionId)) carded(agent, proposal, sessionId) else linked(agent, proposal)
    } catch (refused: Refused) {
        mapper.writeValueAsString(mapOf("error" to refused.message))
    }

    /** In a chat: the card, and the agent told the answer comes later. */
    private fun carded(agent: Agent, proposal: Proposal, conversation: Long): String {
        // The same connection offered again while the first card is open is the first card.
        val open = requests.findByLlmSessionIdOrderByCreatedAtAscIdAsc(conversation).firstOrNull { request ->
            request.kind == KIND && request.chosen == null &&
                Proposal.of(InteractionItems.decode(request.items))?.name.equals(proposal.name, ignoreCase = true)
        }
        val offered = open ?: interactions.getObject().ask(
            workspaceId = agent.workspaceId,
            llmSessionId = conversation,
            kind = KIND,
            subjectId = agent.id,
            askedBy = agent.name,
            question = "${agent.name} offers to set up the ${proposal.kind} connection ${proposal.name}: ${proposal.why}",
            // None: the card's own form answers it, and an interface that predates the card offers Dismiss alone.
            options = emptyList(),
            items = proposal.items(),
        ).also {
            auditRecorder.recordAutomated(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "${agent.name} offered to set up connection ${proposal.name}",
                agent.name,
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "offered" to offered.id,
                AwaitingPerson.STATUS to AwaitingPerson.PENDING,
                "note" to (if (open != null) "That connection is already offered in this conversation, on the card above. " else "") +
                    "The person has been shown a card with the connection to fill in - the credential they type or choose " +
                    "there never reaches you - and Create or Dismiss. You will be told what they decide, with the " +
                    "connection's id and whether you were given it. Say in a sentence what you offered and why, without " +
                    "listing steps to take elsewhere, and end your turn.",
            ),
        )
    }

    /** Anywhere a card could not be pressed: the Integrations page, filled in, for the person to finish. */
    private fun linked(agent: Agent, proposal: Proposal): String {
        val base = address.base().ifEmpty { FALLBACK_BASE }
        val settingsPage = "$base/workspace/${agent.workspaceId}/agents/${agent.id}/settings"
        return mapper.writeValueAsString(
            mapOf(
                "link" to base + integrationsPath(agent.workspaceId, proposal),
                "note" to "Nobody can fill a card in here - this is not an Orknux chat - so nothing was offered. Send the " +
                    "person the link: it opens the Integrations page with the connection's kind, name and address filled " +
                    "in, where they add it with the credential" + (proposal.how?.let { " ($it)" } ?: "") + ". Then it has " +
                    "to be granted to you under Connections on your settings page, $settingsPage. Give both as links.",
            ),
        )
    }

    /** The proposal out of the arguments, or the sentence that says what was wrong with them. */
    internal fun read(arguments: String): Proposal {
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: throw Refused("The arguments were not a JSON object")
        // A credential is never an argument, under any name.
        args.properties().map { it.key }.firstOrNull { it !in PARAMETERS && credentialLike(it) }?.let {
            throw Refused(NEVER_A_SECRET)
        }
        val said = text(args, TYPE) ?: throw Refused("Say which $TYPE of connection: ${kinds()}")
        val builtIn = said.uppercase().replace(' ', '_').let { typed ->
            runCatching { ConnectionType.valueOf(if (typed == "WEBHOOK") "HTTP" else typed) }.getOrNull()
        }
        // A plugin's kind is stored as an HTTP connection wearing its id, so it is read as one from here on.
        val plugin = if (builtIn == null) pluginKind(said) else null
        val type = builtIn ?: ConnectionType.HTTP
        val kind = plugin?.label ?: label(type)
        val name = text(args, NAME)?.take(NAME_LENGTH) ?: throw Refused("Suggest a $NAME for the connection")
        val why = text(args, WHY) ?: throw Refused("Say in $WHY what you need the connection for - the person reads it before deciding")

        val address = text(args, ADDRESS)?.let { given -> checkedAddress(type, given) }
        if (address == null && type in ADDRESSED && plugin?.defaultUrl == null) {
            throw Refused("${withArticle(kind).replaceFirstChar { it.uppercase() }} connection needs an $ADDRESS: " + if (type == ConnectionType.HTTP) "the API's base URL" else "the server's host name")
        }

        val settings = linkedMapOf<String, String>()
        args.path(SETTINGS_ARGUMENT).takeIf { it.isObject }?.properties()?.forEach { (key, value) ->
            // A plain value the plugin declares, by the plugin's own name for it: only what is in it can be a credential.
            val fields = plugin?.fields.orEmpty().map { it.name }
            if (key in fields) {
                val given = if (value.isString) value.stringValue().trim() else value.toString()
                if (looksLikeSecret(given)) throw Refused(NEVER_A_SECRET)
                settings[key] = given.take(VALUE_LENGTH)
                return@forEach
            }
            if (credentialLike(key)) throw Refused(NEVER_A_SECRET)
            val allowed = SETTINGS[type].orEmpty() + fields
            if (key !in allowed) {
                throw Refused(
                    "$key is not a setting of ${withArticle(kind)} connection; " +
                        (if (allowed.isEmpty()) "it takes none" else "its settings are ${allowed.joinToString(", ")}"),
                )
            }
            settings[key] = setting(key, value)
        }
        if (type == ConnectionType.HTTP && SETTING_AUTH !in settings) {
            settings[SETTING_AUTH] = if (args.path(CREDENTIALS_ARGUMENT).isEmpty) AuthType.NONE.name else AuthType.BEARER_TOKEN.name
        }

        val headers = linkedMapOf<String, String>()
        args.path(HEADERS).takeIf { it.isObject }?.properties()?.forEach { (key, value) ->
            if (type != ConnectionType.HTTP) throw Refused("Only an HTTP connection sends headers of its own")
            val header = key.trim()
            if (!HEADER_NAME.matches(header)) throw Refused("\"$header\" is not a header name")
            if (credentialHeader(header)) throw Refused(NEVER_A_SECRET)
            val said = if (value.isString) value.stringValue().trim() else value.toString()
            if (looksLikeSecret(said)) throw Refused(NEVER_A_SECRET)
            headers[header] = said.take(VALUE_LENGTH)
        }

        val asked = args.path(CREDENTIALS_ARGUMENT).let { node ->
            when {
                node.isMissingNode || node.isNull -> emptyList()
                node.isArray -> node.values().map { if (it.isString) it.stringValue().trim() else throw Refused(NAMES_ONLY) }
                node.isString -> node.stringValue().split(',').map { it.trim() }
                else -> throw Refused(NAMES_ONLY)
            }
        }.filter { it.isNotEmpty() }
        val allowed = CREDENTIALS.getValue(type)
        val credentials = asked.map { given ->
            val field = CREDENTIAL_ALIASES[given.lowercase().replace("-", "").replace("_", "")] ?: given
            if (field !in allowed) {
                throw Refused(
                    if (looksLikeSecret(given) || given.length > FIELD_NAME_LENGTH) NAMES_ONLY
                    else "$given is not a credential of a ${label(type)} connection; name ${allowed.joinToString(" or ")}",
                )
            }
            field
        }.distinct()
        if (type == ConnectionType.HTTP && settings[SETTING_AUTH] != AuthType.NONE.name && ConnectionField.SECRET !in credentials) {
            throw Refused("An HTTP connection authenticated by ${settings[SETTING_AUTH]} needs ${ConnectionField.SECRET} in $CREDENTIALS_ARGUMENT")
        }
        if (type != ConnectionType.HTTP && ConnectionField.SECRET !in credentials && type != ConnectionType.SMTP) {
            throw Refused("A ${label(type)} connection needs ${ConnectionField.SECRET} in $CREDENTIALS_ARGUMENT")
        }

        val description = text(args, DESCRIPTION)?.take(VALUE_LENGTH)
        val how = text(args, HOW)?.take(HOW_LENGTH)
        listOfNotNull(name, why, description, how).firstOrNull(::looksLikeSecret)?.let { throw Refused(NEVER_A_SECRET) }
        return Proposal(
            type, name, address, description, settings, headers, credentials, why.take(HOW_LENGTH), how,
            pluginType = plugin?.id, pluginLabel = plugin?.label,
        )
    }

    /**
     * The kind of connection a loaded plugin brings that [said] names: its id
     * (`key/name`), or its own name or label where only one plugin has it.
     */
    private fun pluginKind(said: String): io.mszymanski.orknux.server.plugin.PluginConnectionTypeView {
        val all = pluginKinds.all()
        all.firstOrNull { it.id.equals(said, ignoreCase = true) }?.let { return it }
        val named = all.filter { it.name.equals(said, ignoreCase = true) || it.label.equals(said, ignoreCase = true) }
        return when (named.size) {
            1 -> named.single()
            0 -> throw Refused("$said is not a kind of connection; the kinds are ${kinds()}")
            else -> throw Refused("More than one plugin has a kind called $said; name it by its id: ${named.joinToString(", ") { it.id }}")
        }
    }

    /** Every kind that can be offered here: the built-in ones, then the loaded plugins' by id. */
    private fun kinds(): String = (
        ConnectionType.entries.map { it.name } + pluginKinds.all().map { if (it.label == it.id) it.id else "${it.id} (${it.label})" }
    ).joinToString(", ")

    /** One setting's value, written as text and checked against what the form would take. */
    private fun setting(key: String, value: JsonNode): String {
        val said = when {
            value.isArray -> value.values().joinToString(",") { if (it.isString) it.stringValue() else it.toString() }
            value.isString -> value.stringValue()
            value.isNull -> ""
            else -> value.toString()
        }.trim()
        if (looksLikeSecret(said)) throw Refused(NEVER_A_SECRET)
        return when (key) {
            SETTING_AUTH -> said.uppercase().replace(' ', '_').takeIf { it in AuthType.entries.map { auth -> auth.name } }
                ?: throw Refused("$key is one of ${AuthType.entries.joinToString(", ") { it.name }}")
            SETTING_SECURITY -> said.uppercase().takeIf { it in MailSecurity.entries.map { security -> security.name } }
                ?: throw Refused("$key is one of ${MailSecurity.entries.joinToString(", ") { it.name }}")
            SETTING_PORT -> said.toIntOrNull()?.takeIf { it in 1..65535 }?.toString() ?: throw Refused("$key is a port number")
            SETTING_PATHS -> said.lowercase().toBooleanStrictOrNull()?.toString() ?: throw Refused("$key is true or false")
            SETTING_METHODS -> said.split(',').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.let { methods ->
                methods.firstOrNull { it !in AGENT_HTTP_METHODS }?.let {
                    throw Refused("$it is not a method a connection allows; they are ${AGENT_HTTP_METHODS.joinToString(", ")}")
                }
                methods.distinct().joinToString(",")
            }
            else -> said.take(VALUE_LENGTH)
        }
    }

    /** The address as it will be stored, or a refusal where it carries something it must not. */
    private fun checkedAddress(type: ConnectionType, given: String): String? {
        if (type !in ADDRESSED) return null
        if (looksLikeSecret(given)) throw Refused(NEVER_A_SECRET)
        if (type != ConnectionType.HTTP) return given.take(VALUE_LENGTH)
        val uri = runCatching { URI.create(if ("://" in given) given else "https://$given") }.getOrNull()
            ?.takeIf { it.scheme?.lowercase() in setOf("http", "https") && !it.host.isNullOrBlank() }
            ?: throw Refused("\"$given\" is not an http or https address")
        // Credentials ride on an address too: in its user part, or a query parameter.
        if (uri.rawUserInfo != null) throw Refused(NEVER_A_SECRET)
        uri.rawQuery?.split('&')?.map { it.substringBefore('=') }?.firstOrNull(::credentialLike)?.let { throw Refused(NEVER_A_SECRET) }
        return uri.toString().take(VALUE_LENGTH)
    }

    /**
     * The person pressed Create: the connection made through the Integrations
     * page's own door, granted to the agent where they may change it, and the
     * agent told - by name and id, never by what was typed.
     */
    @Transactional
    fun create(request: InteractionRequest, input: CreateWorkspaceConnectionInput, by: String): InteractionRequest {
        if (request.chosen != null) throw InteractionAlreadyAnsweredException(requireNotNull(request.id))
        if (!access.canSee(request.workspaceId)) throw ConnectionOfferForbiddenException()
        if (input.workspaceId != request.workspaceId) {
            throw ConnectionOfferInvalidException("The connection is made in the workspace the offer was made in")
        }
        // An interface that predates plugins' kinds on the card sends none, and would make the plain HTTP connection
        // the plugin then refuses.
        val offered = Proposal.of(InteractionItems.decode(request.items))
        val created = integrations.createWorkspaceConnection(
            if (input.pluginType == null && offered?.pluginType != null) input.copy(pluginType = offered.pluginType) else input,
        )

        val agent = request.subjectId?.let { agents.findByIdOrNull(it) }
        val granted = agent != null && mayGrant(agent)
        if (agent != null && granted && created.id !in agent.connections) {
            // What it is about to stop being: a grant is a change to the agent like any save on its page.
            val wasRevisionId = frames.currentRevisionId(agent.id)
            revisions.saved(agent)
            agent.connections.add(created.id)
            val was = agent.lastModifiedAt
            agent.lastModifiedAt = OffsetDateTime.now()
            agent.lastModifiedBy = by
            agents.save(agent)
            // The conversation keeps its frame, and is told of the grant in its next turn; see GrantRequestTools.accept.
            frames.absorb(request.llmSessionId, agent.id, was, agent.lastModifiedAt, wasRevisionId)
            auditRecorder.record(
                agent.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Agent ${agent.name} granted connection ${created.name} (offered in chat)",
            )
        }

        val base = address.base().ifEmpty { FALLBACK_BASE }
        inbox.post(
            request.llmSessionId,
            SessionEventKind.ANSWER,
            buildString {
                append("$by created the connection you offered: ${created.name} (${created.pluginType ?: created.type.name}, id ${created.id}).")
                if (granted) {
                    append(" It is granted to you: where a tool takes a connection, pass id ${created.id}")
                    if (created.agentHttpPaths) {
                        append(", and the HTTP tools may call it at a path with its credential (${created.agentHttpMethods.joinToString(", ")})")
                    }
                    append(".")
                } else {
                    append(
                        " It is not granted to you: $by may not change your settings, so an administrator of this " +
                            "workspace has to grant it under Connections on your settings page, " +
                            "$base/workspace/${request.workspaceId}/agents/${request.subjectId}/settings. Tell $by so.",
                    )
                }
            },
        )
        request.chosen = "$CREATED${created.id}"
        request.chosenBy = by
        request.chosenAt = OffsetDateTime.now()
        request.outcome = "Created ${created.name}" + when {
            granted -> " - granted to ${agent?.name}"
            agent == null -> ""
            else -> " - an administrator has to grant it to ${agent.name}"
        }
        return requests.save(request)
    }

    /** The person closed the card: the agent is told, and stops waiting for a connection. */
    fun declined(request: InteractionRequest, by: String): String {
        val name = Proposal.of(InteractionItems.decode(request.items))?.name ?: "the connection"
        inbox.post(
            request.llmSessionId,
            SessionEventKind.ANSWER,
            "$by dismissed your offer to set up $name; nothing was created. Do not offer it again. Carry on without it, " +
                "or say in one short line what you cannot do without it.",
        )
        return "Dismissed"
    }

    /** Whether the person asking may give [agent] a connection: whoever may change its settings may. */
    fun mayGrant(agent: Agent): Boolean = access.canSee(agent.workspaceId)

    /** Whether the person asking may add connections where [request] was made. */
    fun mayCreate(request: InteractionRequest): Boolean = access.canSee(request.workspaceId)

    private fun text(args: JsonNode, name: String): String? =
        args.path(name).takeIf { it.isString }?.stringValue()?.trim()?.ifEmpty { null }

    private class Refused(override val message: String) : RuntimeException(message)

    /** The credential fields of the create input, by the names the tool and the card use. */
    object ConnectionField {
        const val SECRET = "secret"
        const val APP_TOKEN = "appToken"
        const val USER_TOKEN = "userToken"
    }

    companion object {
        const val OFFER = "connection_offer"

        /** The kind of [InteractionRequest] an offer is, answered by [ConnectionOfferRequests]. */
        const val KIND = "connection.offer"

        /** What [InteractionRequest.chosen] holds once it is created, before the connection's id. */
        const val CREATED = "created:"

        const val TYPE = "type"
        const val NAME = "name"
        const val ADDRESS = "address"
        const val DESCRIPTION = "description"
        const val SETTINGS_ARGUMENT = "settings"
        const val HEADERS = "headers"
        const val CREDENTIALS_ARGUMENT = "credentials"
        const val WHY = "why"
        const val HOW = "how"
        private val PARAMETERS = setOf(TYPE, NAME, ADDRESS, DESCRIPTION, SETTINGS_ARGUMENT, HEADERS, CREDENTIALS_ARGUMENT, WHY, HOW)

        const val SETTING_AUTH = "authType"
        const val SETTING_PORT = "port"
        const val SETTING_SECURITY = "security"
        const val SETTING_USERNAME = "username"
        const val SETTING_FROM = "from"
        const val SETTING_FOLDER = "folder"
        const val SETTING_CLIENT_ID = "clientId"
        const val SETTING_TENANT_ID = "tenantId"
        const val SETTING_PATHS = "httpPaths"
        const val SETTING_METHODS = "httpMethods"

        /** The settings each kind takes - the Integrations form's fields, less the credentials. */
        val SETTINGS: Map<ConnectionType, List<String>> = mapOf(
            ConnectionType.HTTP to listOf(SETTING_AUTH, SETTING_PATHS, SETTING_METHODS),
            ConnectionType.SMTP to listOf(SETTING_PORT, SETTING_SECURITY, SETTING_USERNAME, SETTING_FROM),
            ConnectionType.IMAP to listOf(SETTING_PORT, SETTING_SECURITY, SETTING_USERNAME, SETTING_FOLDER),
            ConnectionType.SMPP to listOf(SETTING_PORT, SETTING_SECURITY, SETTING_USERNAME, SETTING_FROM),
            ConnectionType.REDDIT to listOf(SETTING_CLIENT_ID),
            ConnectionType.TEAMS to listOf(SETTING_CLIENT_ID, SETTING_TENANT_ID),
            ConnectionType.SLACK to emptyList(),
        )

        /** The credential fields each kind has, which the person fills in. */
        val CREDENTIALS: Map<ConnectionType, List<String>> = ConnectionType.entries.associateWith {
            if (it == ConnectionType.SLACK) {
                listOf(ConnectionField.SECRET, ConnectionField.APP_TOKEN, ConnectionField.USER_TOKEN)
            } else {
                listOf(ConnectionField.SECRET)
            }
        }

        /** What a model calls the one credential most kinds have. */
        private val CREDENTIAL_ALIASES: Map<String, String> = mapOf(
            "secret" to ConnectionField.SECRET, "token" to ConnectionField.SECRET, "apikey" to ConnectionField.SECRET,
            "key" to ConnectionField.SECRET, "password" to ConnectionField.SECRET, "bottoken" to ConnectionField.SECRET,
            "clientsecret" to ConnectionField.SECRET, "accesstoken" to ConnectionField.SECRET,
            "bearertoken" to ConnectionField.SECRET, "credential" to ConnectionField.SECRET,
            "apptoken" to ConnectionField.APP_TOKEN, "usertoken" to ConnectionField.USER_TOKEN,
        )

        /** The kinds whose address is typed: a URL, or a mail or SMS server's host. */
        private val ADDRESSED = setOf(ConnectionType.HTTP, ConnectionType.SMTP, ConnectionType.IMAP, ConnectionType.SMPP)

        private const val ITEM_TYPE = "type"
        private const val ITEM_PLUGIN_TYPE = "pluginType"
        private const val ITEM_NAME = "name"
        private const val ITEM_ADDRESS = "address"
        private const val ITEM_DESCRIPTION = "description"
        private const val ITEM_SETTING = "setting"
        private const val ITEM_HEADER = "header"
        private const val ITEM_CREDENTIAL = "credential"
        private const val ITEM_WHY = "why"
        private const val ITEM_HOW = "how"

        private const val NAME_LENGTH = 255
        private const val VALUE_LENGTH = 2000
        private const val HOW_LENGTH = 2000
        private const val FIELD_NAME_LENGTH = 32

        /** What a link begins with where no address is set, as the briefing's do. */
        private const val FALLBACK_BASE = "http://localhost:5173"

        private val HEADER_NAME = Regex("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,128}$")

        private const val NEVER_A_SECRET = "Never pass a credential - not as an argument, a setting, a header, in the " +
            "address or in your text. Name the field in $CREDENTIALS_ARGUMENT (such as [\"secret\"]) and the person " +
            "types it into the card, where you never see it; say in $HOW how they get one"
        private const val NAMES_ONLY = "$CREDENTIALS_ARGUMENT takes the names of the fields the person fills in, " +
            "such as [\"secret\"], never their values"

        /** A name a credential goes by: `password`, `api_key`, `X-Auth-Token`. */
        fun credentialLike(name: String): Boolean {
            val flat = name.lowercase().replace("-", "").replace("_", "")
            return flat in setOf("secret", "password", "passwd", "token", "apikey", "key", "apptoken", "usertoken",
                "clientsecret", "accesstoken", "bearertoken", "credential", "auth", "sig", "signature", "pat") ||
                listOf("password", "secret", "token", "apikey", "privatekey").any { it in flat }
        }

        /** A header that carries a credential, whatever it is called by. */
        private fun credentialHeader(name: String): Boolean =
            name.lowercase() in setOf("authorization", "proxy-authorization", "cookie") || credentialLike(name)

        /** The prefixes the commonest tokens are written with, and the two schemes that wrap one. */
        private val SECRET_SHAPES = listOf(
            Regex("""\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{20,}"""),
            Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}"""),
            Regex("""\bglpat-[A-Za-z0-9_-]{16,}"""),
            Regex("""\bxox[abposr]-[A-Za-z0-9-]{10,}"""),
            Regex("""\bxapp-[A-Za-z0-9-]{10,}"""),
            Regex("""\bsk-[A-Za-z0-9_-]{16,}"""),
            Regex("""\borkx_[A-Za-z0-9]{8,}"""),
            Regex("""\bAKIA[0-9A-Z]{16}\b"""),
            Regex("""\bAIza[0-9A-Za-z_-]{30,}"""),
            Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{12,}"""),
            Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----"""),
        )

        /** Whether [text] holds something written the way a credential is. */
        fun looksLikeSecret(text: String): Boolean = SECRET_SHAPES.any { it.containsMatchIn(text) }

        private fun withArticle(kind: String): String = if (kind.first().lowercaseChar() in "aeiou") "an $kind" else "a $kind"

        /** What a kind is called in a sentence. */
        fun label(type: ConnectionType): String = when (type) {
            ConnectionType.HTTP -> "HTTP endpoint"
            ConnectionType.SLACK -> "Slack"
            ConnectionType.SMTP -> "mail (SMTP)"
            ConnectionType.IMAP -> "mailbox (IMAP)"
            ConnectionType.SMPP -> "text message (SMPP)"
            ConnectionType.REDDIT -> "Reddit"
            ConnectionType.TEAMS -> "Microsoft Teams bot"
        }

        /**
         * The workspace's Integrations page with [proposal] filled into its Add
         * Connection dialog - the parameters the page reads - as a path, for an
         * interface that puts its own address in front.
         */
        fun integrationsPath(workspaceId: Long, proposal: Proposal?): String {
            val path = "/workspace/$workspaceId/integrations"
            if (proposal == null) return path
            fun encoded(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
            val query = listOfNotNull(
                "connection" to "new",
                "type" to (proposal.pluginType ?: proposal.type.name),
                "name" to proposal.name,
                proposal.address?.let { "url" to it },
                proposal.description?.let { "description" to it },
            ).joinToString("&") { (key, value) -> "$key=${encoded(value)}" }
            return "$path?$query"
        }

        val SPEC = ToolSpec(
            name = OFFER,
            description = "Offers the person a connection to set up - an API with a token, a mail server, a Slack " +
                "bot - when what you are asked to do needs one this workspace does not have. In an Orknux chat it puts " +
                "a card in the conversation with what you propose filled in; the person types the credential there, " +
                "tests it, and presses Create, and the connection is made and given to you where they may. You never " +
                "pass or see the credential: name the fields it needs in $CREDENTIALS_ARGUMENT, and say in $HOW how " +
                "the person gets one (which token, which scopes). You are told later what they decided, with the " +
                "connection's id. Use this rather than listing steps for the person to take on the Integrations page. " +
                "Outside a chat it answers with a link to that page with the connection filled in, to give the person.",
            parameters = listOf(
                ToolParameterSpec(
                    name = TYPE,
                    description = "The kind of connection: HTTP (an API or any HTTP endpoint), SLACK, SMTP (sending " +
                        "mail), IMAP (reading a mailbox), SMPP (text messages), REDDIT or TEAMS - or a kind a loaded " +
                        "plugin brings, by its id (plugin/kind). Where a plugin's tool needs the connection, offer " +
                        "the plugin's own kind: its tools refuse a plain HTTP one. A kind there is none of is " +
                        "answered with the ones there are.",
                    required = true,
                ),
                ToolParameterSpec(name = NAME, description = "A name for it, such as \"GitHub\"; the person may change it.", required = true),
                ToolParameterSpec(
                    name = ADDRESS,
                    description = "Where it is: an HTTP connection's base URL, such as https://api.github.com, or a " +
                        "mail or SMS server's host name. Left out for Slack, Reddit and Teams, which have their own.",
                ),
                ToolParameterSpec(name = DESCRIPTION, description = "What it is for, in a sentence, shown beside its name."),
                ToolParameterSpec(
                    name = SETTINGS_ARGUMENT,
                    description = "Settings that are not credentials, by name. HTTP: authType (NONE, API_KEY, " +
                        "BEARER_TOKEN, BASIC; BEARER_TOKEN where a credential is named), httpPaths (true lets you call " +
                        "it at a path through the HTTP tools), httpMethods (such as [\"GET\"]). SMTP and SMPP: port, " +
                        "security (NONE, STARTTLS, TLS), username, from. IMAP: port, security, username, folder. " +
                        "REDDIT: clientId. TEAMS: clientId, tenantId. A plugin's kind: HTTP's, and the fields it declares.",
                    schema = mapOf("type" to "object"),
                ),
                ToolParameterSpec(
                    name = HEADERS,
                    description = "Headers an HTTP connection sends on every request, by name, such as " +
                        "{\"Accept\": \"application/vnd.github+json\"} - never one that carries a credential.",
                    schema = mapOf("type" to "object"),
                ),
                ToolParameterSpec(
                    name = CREDENTIALS_ARGUMENT,
                    description = "The credential fields the person fills in, by name and never by value: [\"secret\"] " +
                        "for an HTTP connection's token or key, a mail or SMS server's password, a Reddit app's or a " +
                        "Teams bot's client secret, or a Slack bot token; a Slack connection may add \"appToken\" " +
                        "and \"userToken\".",
                    schema = mapOf("type" to "array", "items" to mapOf("type" to "string")),
                ),
                ToolParameterSpec(name = WHY, description = "One sentence on what you need it for, which the person reads first.", required = true),
                ToolParameterSpec(
                    name = HOW,
                    description = "How the person gets the credential: where it is made and what it needs, such as " +
                        "\"a fine-grained token at github.com/settings/personal-access-tokens with Contents: read\".",
                ),
            ),
            summary = "offer the person a connection to set up, filled in where they are",
        )
    }
}

/** The person closing an offer, [ConnectionOffers.OFFER]; Create is the card's own mutation. */
@Component
class ConnectionOfferRequests(private val offers: ConnectionOffers) : InteractionHandler {
    override val kind = ConnectionOffers.KIND

    override fun answered(request: InteractionRequest, option: String, by: String): String =
        throw InteractionAnswerInvalidException("This offer is answered by creating the connection on its card, or by dismissing it")

    override val dismissible: Boolean get() = true

    override fun dismissed(request: InteractionRequest, by: String): String = offers.declined(request, by)
}

/** One setting or header of an offer, as the card draws it. */
data class ConnectionOfferValue(val name: String, val value: String)

/** An offer as the card draws it: what was proposed, and what the person reading it may do with it. */
data class ConnectionOfferView(
    /** Where it would be made: the workspace the offer was made in. */
    val workspaceId: Long,
    val type: ConnectionType,
    val name: String,
    val address: String?,
    val description: String?,
    val settings: List<ConnectionOfferValue>,
    val headers: List<ConnectionOfferValue>,
    val credentials: List<String>,
    val why: String,
    val how: String?,
    val agentId: Long?,
    val agentName: String?,
    val mayCreate: Boolean,
    val mayGrant: Boolean,
    val integrationsUrl: String,
    val connectionId: Long?,
    /** The plugin's kind it is made as, as `key/name`, and what the plugin calls it; null for a built-in kind. */
    val pluginType: String? = null,
    val pluginLabel: String? = null,
)

/** The card's half: the offer read off its request, and Create. */
@Controller
class ConnectionOfferAPI(
    private val offers: ConnectionOffers,
    private val requests: InteractionRequestRepository,
    private val agents: AgentRepository,
    private val visibility: io.mszymanski.orknux.server.llm.SessionVisibility,
) {

    @SchemaMapping(typeName = "InteractionRequest", field = "connectionOffer")
    fun connectionOffer(request: InteractionRequestView): ConnectionOfferView? {
        if (request.kind != ConnectionOffers.KIND) return null
        val row = requests.findByIdOrNull(request.id) ?: return null
        val proposal = ConnectionOffers.Proposal.of(InteractionItems.decode(row.items)) ?: return null
        val agent = row.subjectId?.let { agents.findByIdOrNull(it) }
        return ConnectionOfferView(
            workspaceId = row.workspaceId,
            type = proposal.type,
            name = proposal.name,
            address = proposal.address,
            description = proposal.description,
            settings = proposal.settings.map { ConnectionOfferValue(it.key, it.value) },
            headers = proposal.headers.map { ConnectionOfferValue(it.key, it.value) },
            credentials = proposal.credentials,
            why = proposal.why,
            how = proposal.how,
            agentId = agent?.id,
            agentName = agent?.name ?: row.askedBy,
            mayCreate = offers.mayCreate(row),
            mayGrant = agent != null && offers.mayGrant(agent),
            integrationsUrl = ConnectionOffers.integrationsPath(row.workspaceId, proposal),
            connectionId = row.chosen?.takeIf { it.startsWith(ConnectionOffers.CREATED) }
                ?.removePrefix(ConnectionOffers.CREATED)?.toLongOrNull(),
            pluginType = proposal.pluginType,
            pluginLabel = proposal.pluginLabel,
        )
    }

    /**
     * The card's Create: the connection as the person filled it in, made as the
     * Integrations page makes one. Refused in words where they may not add
     * connections there, and once the offer has been answered.
     */
    @MutationMapping
    fun createOfferedConnection(@Argument id: Long, @Argument input: CreateWorkspaceConnectionInput): InteractionRequestView {
        val request = requests.findByIdOrNull(id)?.takeIf { it.kind == ConnectionOffers.KIND }
            ?: throw InteractionRequestNotFoundException(id)
        // Somebody else's chat answers as not there; a workspace they may not add to is said in words.
        if (offers.mayCreate(request)) visibility.requireReadable(request.llmSessionId)
        val by = SecurityContextHolder.getContext().authentication?.name ?: "system"
        return InteractionRequestView.of(offers.create(request, input, by), dismissible = true)
    }
}

/** Accepting an offer where the person may not add connections. */
class ConnectionOfferForbiddenException :
    RuntimeException(
        "You may not add connections to the workspace this offer was made in, so it cannot be accepted by you. " +
            "Somebody who works in that workspace can add it on its Integrations page.",
    ),
    Refusal {
    override val arguments: Map<String, Any?> get() = emptyMap()
}

/** An accepted offer whose connection does not fit it. */
class ConnectionOfferInvalidException(val why: String) : RuntimeException(why), Refusal {
    override val arguments get() = mapOf("why" to why)
}

@Component
class ConnectionOfferExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? {
        val type = when (exception) {
            is ConnectionOfferForbiddenException -> ErrorType.FORBIDDEN
            is ConnectionOfferInvalidException -> ErrorType.BAD_REQUEST
            else -> return null
        }
        return refused(exception, type, environment)
    }
}
