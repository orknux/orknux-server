package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionField
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.HttpHeader
import io.mszymanski.orknux.connector.connection.MailSecurity
import io.mszymanski.orknux.connector.connection.McpServer
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.model.ChatApi
import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ProviderAuthMethod
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.connector.model.ResetInterval
import io.mszymanski.orknux.server.workspace.SpeechChunking
import io.mszymanski.orknux.server.workspace.Workspace
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * A whole workspace in one file. Issue #590.
 *
 * What Duplicate carries ([WorkspaceDuplicator]), written down so it can be
 * carried to another installation: the workspace's own settings, its
 * connections, MCP servers, model providers and models, every component as the
 * component export writes it, and the names of its variables. The rules are the
 * component format's ([COMPONENT_FORMAT_VERSION]) and are not restated: no ids
 * travel, no secrets travel, and a version this does not know is refused rather
 * than read in part.
 *
 * **Built on the component envelope, not beside it.** Each component is a
 * shallow envelope of its own, exactly what Duplicate hands the importer, and
 * the import applies them in the duplicator's order with its retry passes - so
 * a reference inside the file resolves against what the file has already
 * brought, by name, the way it does in a copy. Each envelope keeps its own
 * format version, and is refused by the importer's own rule.
 *
 * **Written by hand, field by field**, for the reason the envelope is: a shape
 * in a file outlives the class it came from. Each field is one line in a table
 * below that both writes and reads it, so the two directions cannot disagree,
 * and a field missing from an older file is left at its default rather than
 * refused - adding one here is not a version bump.
 */
const val WORKSPACE_FILE_FORMAT: String = "orknux-workspace"

/**
 * The workspace file this installation writes, and the newest it reads.
 *
 * Compared only with `>`, like [COMPONENT_FORMAT_VERSION]. Bump it when the
 * meaning of something in the file changes; a field an older reader can ignore
 * is not a bump.
 */
const val WORKSPACE_FILE_VERSION: Int = 2

/** One model by what it is called, which is how a file names one. */
data class ModelName(val provider: String, val name: String)

/**
 * One field of an entity, written to a file and read back by one line.
 *
 * [read] leaves the entity alone where the file does not have the key - an
 * older file that never knew a field gets that field's default.
 */
internal class FileField<E, T>(
    val key: String,
    private val get: (E) -> T,
    private val set: (E, T) -> Unit,
    private val codec: Codec<T>,
) {
    fun write(from: E, into: ObjectNode) = codec.write(into, key, get(from))

    fun read(from: JsonNode, into: E) {
        if (from.has(key)) set(into, codec.read(from.get(key), key))
    }

    /** The same field from one entity onto another, for a copy that never leaves the database. */
    fun copy(from: E, into: E) = set(into, get(from))
}

/** How a value of one type is put in a file and taken out again. */
internal class Codec<T>(val write: (ObjectNode, String, T) -> Unit, val read: (JsonNode, String) -> T)

/** A value that cannot be what the file says it is, said with its key. */
private fun bad(key: String, node: JsonNode): Nothing =
    throw WorkspaceFileInvalidException("\"$key\" cannot be ${node.toString().take(40)}")

private fun <T> nullable(read: (JsonNode, String) -> T): (JsonNode, String) -> T? =
    { node, key -> if (node.isNull) null else read(node, key) }

internal val TEXT = Codec<String>({ n, k, v -> n.put(k, v) }, { n, k -> if (n.isString) n.asString() else bad(k, n) })
internal val TEXT_OR_NULL = Codec<String?>({ n, k, v -> n.put(k, v) }, nullable(TEXT.read))
internal val WHOLE_OR_NULL = Codec<Int?>(
    { n, k, v -> if (v == null) n.putNull(k) else n.put(k, v) },
    nullable { n, k -> if (n.canConvertToInt() && n.isIntegralNumber) n.asInt() else bad(k, n) },
)
internal val LONG_OR_NULL = Codec<Long?>(
    { n, k, v -> if (v == null) n.putNull(k) else n.put(k, v) },
    nullable { n, k -> if (n.isIntegralNumber) n.asLong() else bad(k, n) },
)
internal val NUMBER_OR_NULL = Codec<Double?>(
    { n, k, v -> if (v == null) n.putNull(k) else n.put(k, v) },
    nullable { n, k -> if (n.isNumber) n.asDouble() else bad(k, n) },
)
/** Money, kept as text so nothing is rounded on the way through a double. */
internal val DECIMAL_OR_NULL = Codec<BigDecimal?>(
    { n, k, v -> n.put(k, v?.toPlainString()) },
    nullable { n, k -> runCatching { BigDecimal(n.asString()) }.getOrElse { bad(k, n) } },
)
internal val YES_NO = Codec<Boolean>({ n, k, v -> n.put(k, v) }, { n, k -> if (n.isBoolean) n.asBoolean() else bad(k, n) })
internal val YES_NO_OR_NULL = Codec<Boolean?>(
    { n, k, v -> if (v == null) n.putNull(k) else n.put(k, v) },
    nullable(YES_NO.read),
)

/** An enum by its constant's name; one this installation does not have is refused by name. */
internal inline fun <reified T : Enum<T>> choice() = Codec<T>(
    { n, k, v -> n.put(k, v.name) },
    { n, k -> enumValues<T>().firstOrNull { it.name == n.asString() } ?: bad(k, n) },
)

internal inline fun <reified T : Enum<T>> choiceOrNull() = Codec<T?>(
    { n, k, v -> n.put(k, v?.name) },
    nullable { n, k -> enumValues<T>().firstOrNull { it.name == n.asString() } ?: bad(k, n) },
)

/**
 * Extra headers, as name and value. A header is the workspace's own text, like an action's.
 *
 * One reading a variable is written with no value and `fromVariable`, never
 * the variable's id, which means nothing in another installation; the
 * exporter adds the variable's catalog and name beside it and the importer
 * points it at the variable of that catalog and name there
 * ([HeaderVariableNames]). Where there is none it arrives with nothing in it,
 * for somebody to point, the way a credential arrives needed.
 */
internal val HEADERS = Codec<MutableList<HttpHeader>>(
    { n, k, v ->
        n.putArray(k).also { array ->
            v.forEach { header ->
                array.addObject().put("name", header.name).put("value", if (header.variableId == null) header.value else "")
                    .also { if (header.variableId != null) it.put("fromVariable", true) }
            }
        }
    },
    { n, k ->
        if (!n.isArray) bad(k, n)
        n.values().map { HttpHeader(it.path("name").asString(""), it.path("value").asString("")) }.toMutableList()
    },
)

/** The values a plugin's kind of connection declares fields for, as name and value - plain text, like a header. */
internal val CONNECTION_FIELD_VALUES = Codec<MutableList<ConnectionField>>(
    { n, k, v -> n.putArray(k).also { array -> v.forEach { array.addObject().put("name", it.name).put("value", it.value) } } },
    { n, k ->
        if (!n.isArray) bad(k, n)
        n.values().map { ConnectionField(it.path("name").asString(""), it.path("value").asString("")) }
            .filter { it.name.isNotBlank() && it.value.isNotBlank() }.toMutableList()
    },
)

/**
 * The workspace's own settings, which Duplicate carries and a file holds.
 *
 * Not its name - a copy is given one - and not its roles: who may see a
 * workspace is a decision about people, not about the setup. Not the model
 * choices either, which are ids and are carried by name in [WORKSPACE_MODEL_CHOICES].
 * `WorkspaceDuplicateTest` lists every field of [Workspace] as here or left on
 * purpose, so one added to the entity has to be decided on.
 */
internal val WORKSPACE_SETTINGS: List<FileField<Workspace, *>> = listOf(
    FileField("description", { it.description }, { w, v -> w.description = v }, TEXT_OR_NULL),
    FileField("compactAfterTokens", { it.compactAfterTokens }, { w, v -> w.compactAfterTokens = v }, WHOLE_OR_NULL),
    FileField("compactionSummaryTokens", { it.compactionSummaryTokens }, { w, v -> w.compactionSummaryTokens = v }, WHOLE_OR_NULL),
    FileField("quickChatModelAny", { it.quickChatModelAny }, { w, v -> w.quickChatModelAny = v }, YES_NO),
    FileField("quickChatMayWrite", { it.quickChatMayWrite }, { w, v -> w.quickChatMayWrite = v }, YES_NO),
    FileField("chatShowTimestamps", { it.chatShowTimestamps }, { w, v -> w.chatShowTimestamps = v }, YES_NO),
    // How long a diagram's code and Jira shapes keep what they read: a number, carried as it is.
    FileField("diagramFetchMinutes", { it.diagramFetchMinutes }, { w, v -> w.diagramFetchMinutes = v }, WHOLE_OR_NULL),
    FileField("voiceButtonHidden", { it.voiceButtonHidden }, { w, v -> w.voiceButtonHidden = v }, YES_NO),
    FileField("widgetTimerSound", { it.widgetTimerSound }, { w, v -> w.widgetTimerSound = v }, YES_NO),
    FileField("sessionCostShown", { it.sessionCostShown }, { w, v -> w.sessionCostShown = v }, YES_NO),
    FileField("completionModelDefault", { it.completionModelDefault }, { w, v -> w.completionModelDefault = v }, YES_NO),
    FileField("defaultMemoryShare", { it.defaultMemoryShare }, { w, v -> w.defaultMemoryShare = v }, WHOLE_OR_NULL),
    FileField("taskMaxTurns", { it.taskMaxTurns }, { w, v -> w.taskMaxTurns = v }, WHOLE_OR_NULL),
    FileField("agentMaxSubagents", { it.agentMaxSubagents }, { w, v -> w.agentMaxSubagents = v }, WHOLE_OR_NULL),
    FileField("chatMaxRounds", { it.chatMaxRounds }, { w, v -> w.chatMaxRounds = v }, WHOLE_OR_NULL),
    FileField("researchReviewRounds", { it.researchReviewRounds }, { w, v -> w.researchReviewRounds = v }, WHOLE_OR_NULL),
    FileField("researchFollowUps", { it.researchFollowUps }, { w, v -> w.researchFollowUps = v }, WHOLE_OR_NULL),
    FileField("maxRepeatedToolCalls", { it.maxRepeatedToolCalls }, { w, v -> w.maxRepeatedToolCalls = v }, WHOLE_OR_NULL),
    FileField("maxToolCallsAtOnce", { it.maxToolCallsAtOnce }, { w, v -> w.maxToolCallsAtOnce = v }, WHOLE_OR_NULL),
    FileField("sessionCompactAfterTokens", { it.sessionCompactAfterTokens }, { w, v -> w.sessionCompactAfterTokens = v }, WHOLE_OR_NULL),
    FileField("sessionCompactionKeepTurns", { it.sessionCompactionKeepTurns }, { w, v -> w.sessionCompactionKeepTurns = v }, WHOLE_OR_NULL),
    FileField("sessionCompactionSummaryTokens", { it.sessionCompactionSummaryTokens }, { w, v -> w.sessionCompactionSummaryTokens = v }, WHOLE_OR_NULL),
    FileField("sessionCompactionAttempts", { it.sessionCompactionAttempts }, { w, v -> w.sessionCompactionAttempts = v }, WHOLE_OR_NULL),
    FileField("repeatedToolCallsWindowSeconds", { it.repeatedToolCallsWindowSeconds }, { w, v -> w.repeatedToolCallsWindowSeconds = v }, WHOLE_OR_NULL),
    FileField("repeatedToolCallWarnings", { it.repeatedToolCallWarnings }, { w, v -> w.repeatedToolCallWarnings = v }, WHOLE_OR_NULL),
    FileField("unsafeBuiltInTools", { it.unsafeBuiltInTools }, { w, v -> w.unsafeBuiltInTools = v }, YES_NO),
    FileField("commandMarker", { it.commandMarker }, { w, v -> w.commandMarker = v }, TEXT_OR_NULL),
    // How the workspace wants its documents set up, not a document: carried as a setting.
    FileField("documentPageSize", { it.documentPageSize }, { w, v -> w.documentPageSize = v }, TEXT_OR_NULL),
    FileField("functionTimeoutSeconds", { it.functionTimeoutSeconds }, { w, v -> w.functionTimeoutSeconds = v }, WHOLE_OR_NULL),
    FileField("toolTimeoutSeconds", { it.toolTimeoutSeconds }, { w, v -> w.toolTimeoutSeconds = v }, WHOLE_OR_NULL),
    FileField("voicePauseEndsTurnMs", { it.voicePauseEndsTurnMs }, { w, v -> w.voicePauseEndsTurnMs = v }, WHOLE_OR_NULL),
    FileField("voiceSpeechOverRoomPercent", { it.voiceSpeechOverRoomPercent }, { w, v -> w.voiceSpeechOverRoomPercent = v }, WHOLE_OR_NULL),
    FileField("voiceUnattendedMicrophoneMs", { it.voiceUnattendedMicrophoneMs }, { w, v -> w.voiceUnattendedMicrophoneMs = v }, WHOLE_OR_NULL),
    FileField("voiceBargeInMs", { it.voiceBargeInMs }, { w, v -> w.voiceBargeInMs = v }, WHOLE_OR_NULL),
    FileField("voiceBargeInWhileThinking", { it.voiceBargeInWhileThinking }, { w, v -> w.voiceBargeInWhileThinking = v }, YES_NO_OR_NULL),
    FileField("voiceSpeechChunking", { it.voiceSpeechChunking }, { w, v -> w.voiceSpeechChunking = v }, choice<SpeechChunking>()),
)

/**
 * Which of the workspace's models it uses for what, each an id here and a
 * [ModelName] anywhere else. A copy points each at the model it copied under
 * the same names; one that names a model not carried is left unset.
 */
internal class ModelChoice(val key: String, val get: (Workspace) -> Long?, val set: (Workspace, Long?) -> Unit)

internal val WORKSPACE_MODEL_CHOICES: List<ModelChoice> = listOf(
    ModelChoice("companion", { it.companionModelId }, { w, v -> w.companionModelId = v }),
    ModelChoice("transcription", { it.transcriptionModelId }, { w, v -> w.transcriptionModelId = v }),
    ModelChoice("speech", { it.speechModelId }, { w, v -> w.speechModelId = v }),
    ModelChoice("compaction", { it.compactionModelId }, { w, v -> w.compactionModelId = v }),
    ModelChoice("image", { it.imageModelId }, { w, v -> w.imageModelId = v }),
    ModelChoice("quickChat", { it.quickChatModelId }, { w, v -> w.quickChatModelId = v }),
    ModelChoice("completion", { it.completionModelId }, { w, v -> w.completionModelId = v }),
    ModelChoice("sessionCompaction", { it.sessionCompactionModelId }, { w, v -> w.sessionCompactionModelId = v }),
)

/*
 * The externals, as Duplicate copies them: the same fields, and the same ones
 * left behind - the credential and the variable it may be read from, and what
 * the last check found. The name, and what each row cannot be made without, are
 * written apart from these tables because they are the constructor's.
 */

internal val CONNECTION_FIELDS: List<FileField<WorkspaceConnection, *>> = listOf(
    FileField("urlOverride", { it.urlOverride }, { c, v -> c.urlOverride = v }, TEXT_OR_NULL),
    FileField("grantNewAgents", { it.grantNewAgents }, { c, v -> c.grantNewAgents = v }, YES_NO),
    FileField("agentHttpPaths", { it.agentHttpPaths }, { c, v -> c.agentHttpPaths = v }, YES_NO),
    // Read back through the same rule a save goes through: a file that names no method we know reads as reading only.
    FileField("agentHttpMethods", { it.agentHttpMethods }, { c, v ->
        c.agentHttpMethods = io.mszymanski.orknux.connector.connection.agentHttpMethodsOf(v.split(','))
            ?: io.mszymanski.orknux.connector.connection.DEFAULT_AGENT_HTTP_METHODS
    }, TEXT),
    FileField("description", { it.description }, { c, v -> c.description = v }, TEXT_OR_NULL),
    FileField("pluginType", { it.pluginType }, { c, v -> c.pluginType = v }, TEXT_OR_NULL),
    FileField("preset", { it.preset }, { c, v -> c.preset = v }, TEXT_OR_NULL),
    FileField("authType", { it.authType }, { c, v -> c.authType = v }, choice<AuthType>()),
    FileField("smtpPort", { it.smtpPort }, { c, v -> c.smtpPort = v }, WHOLE_OR_NULL),
    FileField("smtpUsername", { it.smtpUsername }, { c, v -> c.smtpUsername = v }, TEXT_OR_NULL),
    FileField("smtpFrom", { it.smtpFrom }, { c, v -> c.smtpFrom = v }, TEXT_OR_NULL),
    FileField("smtpSecurity", { it.smtpSecurity }, { c, v -> c.smtpSecurity = v }, choice<MailSecurity>()),
    FileField("mailFolder", { it.mailFolder }, { c, v -> c.mailFolder = v }, TEXT_OR_NULL),
    // A Reddit app's client id is not a secret - Reddit prints it under the app's name - so carried; its secret is not.
    FileField("clientId", { it.clientId }, { c, v -> c.clientId = v }, TEXT_OR_NULL),
    // A GitHub App connection's installation, beside its App id: neither is a secret, and its private key is not carried.
    FileField("installationId", { it.installationId }, { c, v -> c.installationId = v }, TEXT_OR_NULL),
    // Public, so carried like the address; its private key is a credential and is not.
    FileField("clientCertificate", { it.clientCertificate }, { c, v -> c.clientCertificate = v }, TEXT_OR_NULL),
    FileField("headers", { it.headers }, { c, v -> c.headers = v }, HEADERS),
    // A fresh list on every set: a copy must not share the original's collection.
    FileField(
        "pluginFields",
        { it.pluginFields },
        { c, v -> c.pluginFields = v.map { ConnectionField(it.name, it.value) }.toMutableList() },
        CONNECTION_FIELD_VALUES,
    ),
)

internal val MCP_SERVER_FIELDS: List<FileField<McpServer, *>> = listOf(
    FileField("description", { it.description }, { s, v -> s.description = v }, TEXT_OR_NULL),
    FileField("authType", { it.authType }, { s, v -> s.authType = v }, choice<AuthType>()),
    FileField("headers", { it.headers }, { s, v -> s.headers = v }, HEADERS),
)

internal val PROVIDER_FIELDS: List<FileField<ModelProvider, *>> = listOf(
    FileField("type", { it.type }, { p, v -> p.type = v }, choice<ProviderType>()),
    FileField("authMethod", { it.authMethod }, { p, v -> p.authMethod = v }, choice<ProviderAuthMethod>()),
    FileField("apiVersion", { it.apiVersion }, { p, v -> p.apiVersion = v }, TEXT_OR_NULL),
    FileField("deploymentName", { it.deploymentName }, { p, v -> p.deploymentName = v }, TEXT_OR_NULL),
    FileField("region", { it.region }, { p, v -> p.region = v }, TEXT_OR_NULL),
    FileField("tenantId", { it.tenantId }, { p, v -> p.tenantId = v }, TEXT_OR_NULL),
    FileField("clientId", { it.clientId }, { p, v -> p.clientId = v }, TEXT_OR_NULL),
    FileField("scope", { it.scope }, { p, v -> p.scope = v }, TEXT_OR_NULL),
    FileField("checkEnabled", { it.checkEnabled }, { p, v -> p.checkEnabled = v }, YES_NO),
    FileField("throttleTokensPerSecond", { it.throttleTokensPerSecond }, { p, v -> p.throttleTokensPerSecond = v }, LONG_OR_NULL),
    FileField("throttleRequestsPerSecond", { it.throttleRequestsPerSecond }, { p, v -> p.throttleRequestsPerSecond = v }, NUMBER_OR_NULL),
    FileField("acceptRetryAfter", { it.acceptRetryAfter }, { p, v -> p.acceptRetryAfter = v }, YES_NO),
    FileField("chatApi", { it.chatApi }, { p, v -> p.chatApi = v }, choiceOrNull<ChatApi>()),
    FileField("sendsReasoning", { it.sendsReasoning }, { p, v -> p.sendsReasoning = v }, YES_NO),
    // Null, as a file written before 1.2.0 may hold, is off; see [ModelProvider.offerAllTools].
    FileField("offerAllTools", { it.offerAllTools }, { p, v -> p.offerAllTools = v }, YES_NO_OR_NULL),
    FileField("joinLoadedTools", { it.joinLoadedTools }, { p, v -> p.joinLoadedTools = v }, YES_NO_OR_NULL),
    FileField("editMask", { it.editMask }, { p, v -> p.editMask = v }, choiceOrNull<io.mszymanski.orknux.connector.model.EditMask>()),
    FileField("maxTools", { it.maxTools }, { p, v -> p.maxTools = v }, WHOLE_OR_NULL),
)

internal val MODEL_FIELDS: List<FileField<LlmModel, *>> = listOf(
    FileField("kind", { it.kind }, { m, v -> m.kind = v }, choice<ModelKind>()),
    FileField("contextWindow", { it.contextWindow }, { m, v -> m.contextWindow = v }, WHOLE_OR_NULL),
    FileField("maxOutput", { it.maxOutput }, { m, v -> m.maxOutput = v }, WHOLE_OR_NULL),
    FileField("parallelToolCalls", { it.parallelToolCalls }, { m, v -> m.parallelToolCalls = v }, YES_NO_OR_NULL),
    FileField("reasoningEffort", { it.reasoningEffort }, { m, v -> m.reasoningEffort = v }, TEXT_OR_NULL),
    FileField("reasoningLevels", { it.reasoningLevelsText }, { m, v -> m.reasoningLevelsText = v }, TEXT_OR_NULL),
    FileField("temperature", { it.temperature }, { m, v -> m.temperature = v }, NUMBER_OR_NULL),
    FileField("topP", { it.topP }, { m, v -> m.topP = v }, NUMBER_OR_NULL),
    FileField("topK", { it.topK }, { m, v -> m.topK = v }, WHOLE_OR_NULL),
    FileField("minP", { it.minP }, { m, v -> m.minP = v }, NUMBER_OR_NULL),
    FileField("repeatPenalty", { it.repeatPenalty }, { m, v -> m.repeatPenalty = v }, NUMBER_OR_NULL),
    FileField("enabled", { it.enabled }, { m, v -> m.enabled = v }, YES_NO),
    FileField("tokenLimit", { it.tokenLimit }, { m, v -> m.tokenLimit = v }, LONG_OR_NULL),
    FileField("resetInterval", { it.resetInterval }, { m, v -> m.resetInterval = v }, choice<ResetInterval>()),
    FileField("requestsPerMinute", { it.requestsPerMinute }, { m, v -> m.requestsPerMinute = v }, WHOLE_OR_NULL),
    FileField("throttleTokensPerSecond", { it.throttleTokensPerSecond }, { m, v -> m.throttleTokensPerSecond = v }, LONG_OR_NULL),
    FileField("throttleRequestsPerSecond", { it.throttleRequestsPerSecond }, { m, v -> m.throttleRequestsPerSecond = v }, NUMBER_OR_NULL),
    FileField("acceptRetryAfter", { it.acceptRetryAfter }, { m, v -> m.acceptRetryAfter = v }, YES_NO_OR_NULL),
    FileField("answerLimitMinutes", { it.answerLimitMinutes }, { m, v -> m.answerLimitMinutes = v }, WHOLE_OR_NULL),
    FileField("inputCostPerMillion", { it.inputCostPerMillion }, { m, v -> m.inputCostPerMillion = v }, DECIMAL_OR_NULL),
    FileField("outputCostPerMillion", { it.outputCostPerMillion }, { m, v -> m.outputCostPerMillion = v }, DECIMAL_OR_NULL),
    FileField("cachedInputCostPerMillion", { it.cachedInputCostPerMillion }, { m, v -> m.cachedInputCostPerMillion = v }, DECIMAL_OR_NULL),
    FileField("cacheWriteCostPerMillion", { it.cacheWriteCostPerMillion }, { m, v -> m.cacheWriteCostPerMillion = v }, DECIMAL_OR_NULL),
    FileField("voice", { it.voice }, { m, v -> m.voice = v }, TEXT_OR_NULL),
    FileField("skipEmptyLines", { it.skipEmptyLines }, { m, v -> m.skipEmptyLines = v }, YES_NO),
    FileField("imageCostPerImage", { it.imageCostPerImage }, { m, v -> m.imageCostPerImage = v }, DECIMAL_OR_NULL),
    FileField("takesVideo", { it.takesVideo }, { m, v -> m.takesVideo = v }, YES_NO),
    FileField("takesAudio", { it.takesAudio }, { m, v -> m.takesAudio = v }, YES_NO),
    FileField("negativePrompt", { it.negativePrompt }, { m, v -> m.negativePrompt = v }, TEXT_OR_NULL),
)

/** A connection as a file holds it; [inherits] names the installation's default it reads, if any. */
internal fun connectionNode(held: WorkspaceConnection, inherits: String?, credentialNeeded: Boolean, into: ObjectNode) {
    into.put("name", held.name)
    into.put("type", held.type.name)
    into.put("url", held.url)
    into.put("inherits", inherits)
    into.put("credentialNeeded", credentialNeeded)
    CONNECTION_FIELDS.forEach { it.write(held, into) }
}

/**
 * Whether a connection held a credential of its own, in any of its four
 * fields, as a copy or as a variable: what a file marks as needing one.
 */
internal fun connectionHadCredential(held: WorkspaceConnection): Boolean =
    held.secretVariableId != null || !held.secret.isNullOrBlank() ||
        held.appTokenVariableId != null || !held.appToken.isNullOrBlank() ||
        held.userTokenVariableId != null || !held.userToken.isNullOrBlank() ||
        held.clientKeyVariableId != null || !held.clientKey.isNullOrBlank() ||
        held.clientKeyPasswordVariableId != null || !held.clientKeyPassword.isNullOrEmpty() ||
        // A certificate is carried as typed, but one read from a variable arrives without it.
        held.clientCertificateVariableId != null

internal fun connectionFrom(node: JsonNode, workspaceId: Long, connectionId: Long?): WorkspaceConnection {
    val name = node.required("name", "A connection")
    return WorkspaceConnection(
        workspaceId = workspaceId,
        connectionId = connectionId,
        name = name,
        type = choice<ConnectionType>().read(node.path("type"), "connection $name type"),
        url = node.required("url", "Connection $name"),
    ).also { made -> CONNECTION_FIELDS.forEach { it.read(node, made) } }
}

internal fun mcpServerNode(held: McpServer, credentialNeeded: Boolean, into: ObjectNode) {
    into.put("name", held.name)
    into.put("address", held.address)
    into.put("credentialNeeded", credentialNeeded)
    MCP_SERVER_FIELDS.forEach { it.write(held, into) }
}

internal fun mcpServerFrom(node: JsonNode, workspaceId: Long): McpServer {
    val name = node.required("name", "An MCP server")
    return McpServer(workspaceId = workspaceId, name = name, address = node.required("address", "MCP server $name"))
        .also { made -> MCP_SERVER_FIELDS.forEach { it.read(node, made) } }
}

internal fun providerNode(held: ModelProvider, credentialNeeded: Boolean, into: ObjectNode) {
    into.put("name", held.name)
    into.put("endpoint", held.endpoint)
    into.put("credentialNeeded", credentialNeeded)
    PROVIDER_FIELDS.forEach { it.write(held, into) }
}

internal fun providerFrom(node: JsonNode, workspaceId: Long): ModelProvider {
    val name = node.required("name", "A model provider")
    return ModelProvider(workspaceId = workspaceId, name = name, endpoint = node.required("endpoint", "Model provider $name"))
        .also { made -> PROVIDER_FIELDS.forEach { it.read(node, made) } }
}

internal fun modelNode(held: LlmModel, into: ObjectNode) {
    into.put("name", held.name)
    into.put("modelId", held.modelId)
    MODEL_FIELDS.forEach { it.write(held, into) }
}

internal fun modelFrom(node: JsonNode, providerId: Long, provider: String): LlmModel {
    val name = node.required("name", "A model of $provider")
    return LlmModel(providerId = providerId, name = name, modelId = node.required("modelId", "Model $provider / $name"))
        .also { made -> MODEL_FIELDS.forEach { it.read(node, made) } }
}

/** One component of a file: its kind, its name, and the envelope that carries it. */
internal class FileComponent(val kind: ComponentKind, val name: String, val envelope: JsonNode)

/**
 * A workspace file, checked whole before anything in it is created.
 *
 * Every row is read once into a throwaway entity here, so a value this
 * installation cannot hold - a provider type it has never heard of - refuses
 * the file before a workspace exists, rather than stopping a copy halfway.
 */
internal class WorkspaceFileContent(
    val name: String,
    val producedBy: String?,
    val settings: JsonNode,
    val models: Map<String, ModelName>,
    val connections: List<JsonNode>,
    val mcpServers: List<JsonNode>,
    val providers: List<JsonNode>,
    val components: List<FileComponent>,
    val variables: List<String>,
    /** Version 2: the memory catalogs and what is in them, where the export carried Memories. */
    val memoryCatalogs: List<FileMemoryCatalog> = emptyList(),
    /** Version 2: the chats, where the export carried Chat history. */
    val chats: List<ChatHistoryTransfer.Chat> = emptyList(),
    /** Version 2: the feeds and their entries, where the export carried Feeds. */
    val feeds: List<FeedTransfer.Source> = emptyList(),
    /** Version 2: the variable catalogs and every variable whole, a secret's value only in [credentials]. */
    val variableCatalogs: List<FileVariableCatalog> = emptyList(),
    /**
     * The credentials, opened with the password the import was given: by
     * external kind, then name, then field - and `variables`, by catalog and
     * name, for the secrets' values. Null where the file has none, or none
     * was opened.
     */
    val credentials: JsonNode? = null,
    /** Whether the file holds sealed credentials that were not opened, because no password was given. */
    val credentialsLeftSealed: Boolean = false,
)

internal class FileVariableCatalog(val name: String, val variables: List<FileVariable>)

internal class FileVariable(
    val name: String,
    val description: String?,
    val type: io.mszymanski.orknux.server.variable.VariableType,
    val kind: io.mszymanski.orknux.server.variable.VariableKind,
    val elementType: io.mszymanski.orknux.server.variable.VariableType?,
    val customType: String?,
    val typeArguments: String?,
    /** A value variable's value; a secret's is in the credentials. */
    val value: String?,
)

internal class FileMemoryCatalog(val name: String, val isDefault: Boolean, val memories: List<FileMemory>)

internal class FileMemory(val title: String, val content: String, val createdBy: String?)

internal fun readWorkspaceFile(mapper: tools.jackson.databind.ObjectMapper, content: String, password: String? = null): WorkspaceFileContent {
    val root = try {
        mapper.readTree(content)
    } catch (cause: tools.jackson.core.JacksonException) {
        throw WorkspaceFileUnreadableException("it is not valid JSON")
    }
    if (root == null || !root.isObject) throw WorkspaceFileUnreadableException("it does not hold a JSON object")
    val format = root.path("format").asString("")
    if (format != WORKSPACE_FILE_FORMAT) {
        // The one mistake worth naming: a component export offered as a workspace.
        if (root.has("roots") && root.has("components")) {
            throw WorkspaceFileUnreadableException("it is a component export; import it on a workspace's page instead")
        }
        throw WorkspaceFileUnreadableException("it says nothing about being one")
    }
    val producedBy = root.path("producedBy").takeIf { it.isString }?.asString()
    val version = root.path("formatVersion")
    if (!version.isIntegralNumber || version.asInt() < 1) {
        throw WorkspaceFileUnreadableException("it carries no format version, so there is no telling how to read it")
    }
    if (version.asInt() > WORKSPACE_FILE_VERSION) throw WorkspaceFileVersionUnknownException(version.asInt(), producedBy)

    val workspace = root.path("workspace")
    val name = workspace.required("name", "The workspace")
    val settings = workspace.path("settings")
    Workspace(name = name).also { trial -> WORKSPACE_SETTINGS.forEach { it.read(settings, trial) } }
    val models = WORKSPACE_MODEL_CHOICES.mapNotNull { choice ->
        val chosen = workspace.path("models").path(choice.key)
        if (!chosen.isObject) return@mapNotNull null
        choice.key to ModelName(chosen.required("provider", "The ${choice.key} model"), chosen.required("name", "The ${choice.key} model"))
    }.toMap()

    val connections = root.path("connections").values().toList()
    val mcpServers = root.path("mcpServers").values().toList()
    val providers = root.path("modelProviders").values().toList()
    connections.forEach { connectionFrom(it, 0, null) }
    mcpServers.forEach { mcpServerFrom(it, 0) }
    providers.forEach { provider ->
        val made = providerFrom(provider, 0)
        provider.path("models").values().forEach { modelFrom(it, 0, made.name) }
    }
    listOf("connection" to connections, "MCP server" to mcpServers, "model provider" to providers).forEach { (what, rows) ->
        rows.groupBy { it.path("name").asString() }.filterValues { it.size > 1 }.keys.firstOrNull()?.let {
            throw WorkspaceFileInvalidException("it holds two of the ${what}s called $it")
        }
    }

    val components = root.path("components").values().mapIndexed { at, envelope ->
        val root0 = envelope.path("roots").path(0)
        val kind = ComponentKind.entries.firstOrNull { it.name == root0.path("kind").asString("") }
            ?: throw WorkspaceFileInvalidException("component ${at + 1} is of a kind this installation does not import")
        val called = root0.required("name", "Component ${at + 1}")
        val itsVersion = envelope.path("formatVersion").asInt(0)
        if (itsVersion < 1 || itsVersion > COMPONENT_FORMAT_VERSION) {
            throw WorkspaceFileInvalidException(
                "the ${kind.label} $called is component format version $itsVersion, and this installation reads up to " +
                    "$COMPONENT_FORMAT_VERSION",
            )
        }
        FileComponent(kind, called, envelope)
    }
    val variables = root.path("variables").values().mapNotNull { it.takeIf { v -> v.isString }?.asString() }

    val memoryCatalogs = root.path("memoryCatalogs").values().mapIndexed { at, catalog ->
        val called = catalog.required("name", "Memory catalog ${at + 1}")
        FileMemoryCatalog(
            called,
            catalog.path("default").asBoolean(false),
            catalog.path("memories").values().mapIndexed { index, memory ->
                FileMemory(
                    memory.required("title", "Memory ${index + 1} of the catalog $called"),
                    memory.path("content").asString(""),
                    memory.path("createdBy").takeIf { it.isString }?.asString(),
                )
            },
        )
    }
    val chats = root.path("chats").values().mapIndexed { at, chat ->
        val title = chat.required("title", "Chat ${at + 1}")
        val model = chat.path("model").takeIf { it.isObject }?.let { ModelName(it.required("provider", "The chat $title's model"), it.required("name", "The chat $title's model")) }
        ChatHistoryTransfer.Chat(
            title = title,
            owner = chat.required("owner", "The chat $title"),
            pinned = chat.path("pinned").asBoolean(false),
            agent = chat.path("agent").takeIf { it.isString }?.asString(),
            model = model,
            createdAt = fileTime(chat.path("createdAt")) ?: java.time.OffsetDateTime.now(),
            lines = chat.path("messages").values().mapIndexed { index, line ->
                val type = line.path("type").asString("")
                if (type !in ChatHistoryTransfer.TYPES) {
                    throw WorkspaceFileInvalidException("line ${index + 1} of the chat $title is of a kind this installation does not keep")
                }
                ChatHistoryTransfer.Line(type, line.path("content").asString(""), fileTime(line.path("at")))
            },
        )
    }

    val feeds = root.path("feeds").values().mapIndexed { at, feed -> feedFrom(feed, at) }

    val variableCatalogs = root.path("variableCatalogs").values().mapIndexed { at, catalog ->
        val called = catalog.required("name", "Variable catalog ${at + 1}")
        FileVariableCatalog(
            called,
            catalog.path("variables").values().mapIndexed { index, variable ->
                fun text(key: String) = variable.path(key).takeIf { it.isString }?.asString()
                val what = "Variable ${index + 1} of the catalog $called"
                val vName = variable.required("name", what)
                FileVariable(
                    name = vName,
                    description = text("description"),
                    type = io.mszymanski.orknux.server.variable.VariableType.entries.firstOrNull { it.name == text("type") }
                        ?: throw WorkspaceFileInvalidException("the variable $vName is of a type this installation does not know"),
                    kind = io.mszymanski.orknux.server.variable.VariableKind.entries.firstOrNull { it.name == text("kind") }
                        ?: io.mszymanski.orknux.server.variable.VariableKind.SECRET,
                    elementType = io.mszymanski.orknux.server.variable.VariableType.entries.firstOrNull { it.name == text("elementType") },
                    customType = text("customType"),
                    typeArguments = text("typeArguments"),
                    value = text("value"),
                )
            },
        )
    }
    // Sealed, the credentials are opened now - a wrong password refuses the file before anything is made.
    val sealed = root.path("credentials").takeIf { it.isObject }
    val credentials = if (sealed != null && password != null) SealedCredentials.open(mapper, sealed, password) else null

    return WorkspaceFileContent(
        name, producedBy, settings, models, connections, mcpServers, providers, components, variables, memoryCatalogs, chats, feeds,
        variableCatalogs, credentials, credentialsLeftSealed = sealed != null && credentials == null,
    )
}

/** One feed source off a file, with its entries; refused naming what is wrong with it. */
private fun feedFrom(feed: JsonNode, at: Int): FeedTransfer.Source {
    val name = feed.required("name", "Feed ${at + 1}")
    fun text(node: JsonNode, key: String) = node.path(key).takeIf { it.isString }?.asString()
    val kind = io.mszymanski.orknux.server.feed.FeedSourceKind.entries.firstOrNull { it.name == feed.path("kind").asString("") }
        ?: throw WorkspaceFileInvalidException("the feed $name is of a kind this installation does not read")
    return FeedTransfer.Source(
        kind = kind,
        name = name,
        url = text(feed, "url"),
        siteUrl = text(feed, "siteUrl"),
        workflow = text(feed, "workflow"),
        fetchMinutes = feed.path("fetchMinutes").takeIf { it.isIntegralNumber }?.asInt(),
        searchQuery = text(feed, "searchQuery"),
        searchNews = feed.path("searchNews").asBoolean(false),
        // A file from an older server may carry a Reddit source: its listing is not read, and FeedTransfer leaves the source out.
        fediverseInstance = text(feed, "fediverseInstance"),
        fediverseTarget = text(feed, "fediverseTarget"),
        mastodonTimeline = io.mszymanski.orknux.server.feed.FeedMastodonTimeline.entries.firstOrNull { it.name == text(feed, "mastodonTimeline") },
        lemmySort = io.mszymanski.orknux.server.feed.FeedLemmySort.entries.firstOrNull { it.name == text(feed, "lemmySort") },
        peertubeListing = io.mszymanski.orknux.server.feed.FeedPeertubeListing.entries.firstOrNull { it.name == text(feed, "peertubeListing") },
        lemmyReads = io.mszymanski.orknux.server.feed.FeedLemmyReads.entries.firstOrNull { it.name == text(feed, "lemmyReads") },
        fediverseSensitive = feed.path("fediverseSensitive").asBoolean(false),
        createdBy = text(feed, "createdBy") ?: OPEN_ACCESS_OWNER,
        // A file from before sources could be private carries none: every source there was the whole workspace's.
        shared = feed.path("shared").asBoolean(true),
        placements = feed.path("lists").values().mapNotNull { at ->
            val user = text(at, "user") ?: return@mapNotNull null
            val list = text(at, "list")?.trim()?.ifEmpty { null } ?: return@mapNotNull null
            FeedTransfer.Placement(user, list.take(io.mszymanski.orknux.server.feed.FeedList.NAME_LENGTH), at.path("isDefault").asBoolean(false), at.path("collapsed").asBoolean(false), at.path("shared").asBoolean(false))
        },
        items = feed.path("items").values().mapIndexed { index, item ->
            FeedTransfer.Item(
                guid = item.required("guid", "Entry ${index + 1} of the feed $name"),
                title = text(item, "title") ?: "",
                link = text(item, "link"),
                summary = text(item, "summary"),
                content = text(item, "content"),
                author = text(item, "author"),
                imageUrl = text(item, "imageUrl"),
                publishedAt = fileTime(item.path("publishedAt")) ?: java.time.OffsetDateTime.now(),
                discussionUrl = text(item, "discussionUrl"),
                points = item.path("points").takeIf { it.isIntegralNumber }?.asInt(),
                commentCount = item.path("commentCount").takeIf { it.isIntegralNumber }?.asInt(),
                sensitive = item.path("sensitive").asBoolean(false),
                states = item.path("states").values().mapNotNull { state ->
                    text(state, "user")?.let {
                        FeedTransfer.State(
                            it, fileTime(state.path("readAt")), state.path("bookmarked").asBoolean(false),
                            state.path("position").takeIf { at -> at.isIntegralNumber }?.asInt(),
                        )
                    }
                },
                // A file from before podcasts carries no media, and its entries arrive as the articles they were.
                media = item.path("media").takeIf { it.isObject }?.let { media ->
                    text(media, "url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { url ->
                        io.mszymanski.orknux.server.feed.FeedMedia(
                            url = url.take(io.mszymanski.orknux.server.feed.FeedSource.URL_LENGTH),
                            type = text(media, "type")?.take(io.mszymanski.orknux.server.feed.FeedItem.MEDIA_TYPE_LENGTH),
                            bytes = media.path("bytes").takeIf { it.isIntegralNumber }?.asLong(),
                            durationSeconds = media.path("durationSeconds").takeIf { it.isIntegralNumber }?.asInt(),
                            episode = media.path("episode").takeIf { it.isIntegralNumber }?.asInt(),
                            season = media.path("season").takeIf { it.isIntegralNumber }?.asInt(),
                            explicit = media.path("explicit").takeIf { it.isBoolean }?.asBoolean(),
                        )
                    }
                },
            )
        },
    )
}

/** Who a feed source with no `createdBy` is said to be made by: the importer, as an open-access user's things are. */
private const val OPEN_ACCESS_OWNER = io.mszymanski.orknux.server.security.OPEN_ACCESS_USERNAME

/** An ISO-8601 time off a node, or null where there is none or it cannot be read. */
private fun fileTime(node: JsonNode): java.time.OffsetDateTime? =
    node.takeIf { it.isString }?.asString()?.let { runCatching { java.time.OffsetDateTime.parse(it) }.getOrNull() }

/** A required piece of text off a node, or the file refused naming what lacked it. */
internal fun JsonNode.required(key: String, what: String): String =
    path(key).takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }
        ?: throw WorkspaceFileInvalidException("$what has no $key")

/** The file is not JSON, or not a workspace export at all. */
class WorkspaceFileUnreadableException(val reason: String) :
    RuntimeException("This file is not an Orknux workspace export: $reason."), io.mszymanski.orknux.server.graphql.Refusal {

    override val arguments get() = mapOf("reason" to reason)
}

/**
 * The file was written by a newer Orknux than this one. Refused whole, for the
 * reason a newer component envelope is: what this could read out of it would
 * be a workspace missing whatever the newer version added, with nothing to say
 * which parts.
 */
class WorkspaceFileVersionUnknownException(val found: Int, val producedBy: String?) : RuntimeException(
    "This workspace export is format version $found and this installation reads up to version " +
        "$WORKSPACE_FILE_VERSION" + (producedBy?.let { "; it was produced by $it" } ?: "") +
        ". Upgrade this installation, or export again from one of this version.",
), io.mszymanski.orknux.server.graphql.Refusal {

    override val arguments get() = mapOf("found" to found, "reads" to WORKSPACE_FILE_VERSION, "producedBy" to (producedBy ?: ""))
}

/** The file is a workspace export, and says something that cannot be so. */
class WorkspaceFileInvalidException(val says: String) : RuntimeException(
    "This workspace export cannot be imported: $says. Nothing was imported.",
), io.mszymanski.orknux.server.graphql.Refusal {

    override val arguments get() = mapOf("says" to says)
}
