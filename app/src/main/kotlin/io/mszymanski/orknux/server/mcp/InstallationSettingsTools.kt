package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.attachment.InstallationSettingsAPI
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Installation-wide Admin Settings (limits, timeouts, heartbeats, retention, etc.)
 * read and changed through the `orknux_*` tools (#131).
 *
 * Offered only to an administrator's token and delegated directly to
 * [InstallationSettingsAPI] so every validation rule, config-override guard,
 * and audit entry matches the Admin Settings page.
 */
@Service
class InstallationSettingsTools(
    /** Admin -> Settings controller. Lazy: it is a controller. */
    @param:Lazy private val settingsApi: InstallationSettingsAPI,
    private val access: WorkspaceAccess,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
    transactions: PlatformTransactionManager,
) {

    private val writing = TransactionTemplate(transactions)

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = SETTINGS,
                description = "Reads the installation-wide Admin Settings (model answer time limit, step timeout, " +
                    "step heartbeat, agent/chat/workflow limits, retention, and switches), as Admin -> Settings shows them. " +
                    "Only an administrator may call it.",
                parameters = emptyList(),
            ),
        )
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = SET_SETTINGS,
                    description = "Changes one or more installation-wide Admin Settings, as Admin -> Settings does " +
                        "(audited and validated the same way). Only an administrator may call it. Pass a `settings` " +
                        "object mapping setting names from $SETTINGS (such as `modelAnswerLimitMinutes`, " +
                        "`workflowStepTimeoutSeconds`, `workflowStepHeartbeatSeconds`, `chatMaxRounds`, etc.) to their " +
                        "new values.",
                    parameters = listOf(
                        ToolParameterSpec(
                            "settings",
                            "Object mapping Admin Settings names (from $SETTINGS) to their new values.",
                            required = true,
                            schema = mapOf("type" to "object"),
                        ),
                    ),
                ),
            )
        }
    }

    fun handles(name: String): Boolean = name in NAMES

    /** One call, answered as JSON; refusals from [InstallationSettingsAPI] or [WorkspaceAccess] are said by [OrknuxTools]. */
    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        access.requireAdmin()
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        return when (name) {
            SETTINGS -> readSettings()
            SET_SETTINGS -> writeSettings(node)
            else -> refuse("There is no tool called $name")
        }
    }

    private fun readSettings(): String {
        val view = settingsApi.installationSettings()
        val payload = linkedMapOf<String, Any?>(
            "settings" to view,
            "url" to link("/admin/settings"),
        )
        return mapper.writeValueAsString(payload)
    }

    private fun writeSettings(node: JsonNode): String {
        val updates = node.get("settings")?.takeIf { it.isObject }
            ?: node.takeIf { it.size() > 0 && !it.has("settings") }
            ?: return refuse("Pass a `settings` JSON object with at least one setting to change (names from $SETTINGS).")
        if (updates.size() == 0) {
            return refuse("No settings were given to change. Pass at least one key from $SETTINGS.")
        }

        val entries = mutableListOf<Pair<String, JsonNode>>()
        val names = updates.propertyNames().iterator()
        while (names.hasNext()) {
            val key = names.next()
            if (key !in SETTERS) {
                return refuse("Unknown or read-only setting `$key`. Call $SETTINGS to see valid setting names.")
            }
            val value = updates.get(key)
            val err = validateValue(key, value)
            if (err != null) return refuse(err)
            entries += key to value
        }

        // Run the entire batch in one transaction so a range/config validation failure on a later
        // setting rolls back earlier settings AND their audit entries atomically (#131).
        writing.executeWithoutResult {
            for ((key, value) in entries) {
                applySetting(key, value)
            }
        }

        return mapper.writeValueAsString(
            linkedMapOf(
                "updated" to entries.map { it.first },
                "settings" to settingsApi.installationSettings(),
                "url" to link("/admin/settings"),
            ),
        )
    }

    private fun validateValue(key: String, value: JsonNode?): String? {
        if (key == "chatCompletionModelId") {
            if (value == null || value.isNull) return null
            return if (asLong(value) != null) null else "Setting `$key` must be an integer model id or null."
        }
        if (value == null || value.isNull) return "Setting `$key` cannot be null."
        return when (SETTERS[key]) {
            Kind.INT -> if (asInt(value) != null) null else "Setting `$key` must be an integer."
            Kind.LONG -> if (asLong(value) != null) null else "Setting `$key` must be an integer."
            Kind.DOUBLE -> if (asDouble(value) != null) null else "Setting `$key` must be a number."
            Kind.BOOL -> if (value.isBoolean) null else "Setting `$key` must be a boolean."
            Kind.STRING -> if (value.isString) null else "Setting `$key` must be a string."
            null -> "Unknown setting `$key`."
        }
    }

    private fun applySetting(key: String, value: JsonNode) {
        when (key) {
            "chatCompletionModelId" -> settingsApi.setChatCompletionModel(if (value.isNull) null else asLong(value))
            "releasesKept" -> settingsApi.setReleasesKept(asInt(value)!!)
            "releaseBootAttempts" -> settingsApi.setReleaseBootAttempts(asInt(value)!!)
            "releaseFollowSeconds" -> settingsApi.setReleaseFollowSeconds(asInt(value)!!)
            "releaseMaxMb" -> settingsApi.setReleaseMaxMb(asInt(value)!!)
            "releaseRestartDelaySeconds" -> settingsApi.setReleaseRestartDelaySeconds(asInt(value)!!)
            "releaseDownloadSeconds" -> settingsApi.setReleaseDownloadSeconds(asInt(value)!!)
            "releaseDownloadAttempts" -> settingsApi.setReleaseDownloadAttempts(asInt(value)!!)
            "releaseDownloadBackoffSeconds" -> settingsApi.setReleaseDownloadBackoffSeconds(asInt(value)!!)
            "releaseDownloadBackoffMaxSeconds" -> settingsApi.setReleaseDownloadBackoffMaxSeconds(asInt(value)!!)
            "scratchpadKeepDays" -> settingsApi.setScratchpadKeepDays(asInt(value)!!)
            "scratchpadFileBudgetBytes" -> settingsApi.setScratchpadFileBudgetBytes(asLong(value)!!)
            "toolSummariesFullUpTo" -> settingsApi.setToolSummariesFullUpTo(asInt(value)!!)
            "toolSummaryTrimPercent" -> settingsApi.setToolSummaryTrimPercent(asInt(value)!!)
            "toolsNamedInSearch" -> settingsApi.setToolsNamedInSearch(asInt(value)!!)
            "sessionsActiveWindowSeconds" -> settingsApi.setSessionsActiveWindowSeconds(asInt(value)!!)
            "noteMaxCount" -> settingsApi.setNoteMaxCount(asInt(value)!!)
            "reviewsPerSession" -> settingsApi.setReviewsPerSession(asInt(value)!!)
            "diagramPicturesInternal" -> settingsApi.setDiagramPicturesInternal(value.booleanValue())
            "slackListening" -> settingsApi.setSlackListening(value.booleanValue())
            "emptyAnswerRetries" -> settingsApi.setEmptyAnswerRetries(asInt(value)!!)
            "unusableReplyRetries" -> settingsApi.setUnusableReplyRetries(asInt(value)!!)
            "modelAnswerLimitMinutes" -> settingsApi.setModelAnswerLimitMinutes(asInt(value)!!)
            "writingProgressMillis" -> settingsApi.setWritingProgressMillis(asInt(value)!!)
            "writingForgottenSeconds" -> settingsApi.setWritingForgottenSeconds(asInt(value)!!)
            "readingShownAfterSeconds" -> settingsApi.setReadingShownAfterSeconds(asInt(value)!!)
            "workflowAutosaveMillis" -> settingsApi.setWorkflowAutosaveMillis(asInt(value)!!)
            "widgetsPerChat" -> settingsApi.setWidgetsPerChat(asInt(value)!!)
            "widgetTimerMaxSeconds" -> settingsApi.setWidgetTimerMaxSeconds(asInt(value)!!)
            "sessionValueMaxMb" -> settingsApi.setSessionValueMaxMb(asInt(value)!!)
            "sessionStoreMaxKeys" -> settingsApi.setSessionStoreMaxKeys(asInt(value)!!)
            "noteMaxCharacters" -> settingsApi.setNoteMaxCharacters(asInt(value)!!)
            "rateLimitBackoffSeconds" -> settingsApi.setRateLimitBackoffSeconds(asInt(value)!!)
            "workspaceCopyLockWaitSeconds" -> settingsApi.setWorkspaceCopyLockWaitSeconds(asInt(value)!!)
            "chatEnabled" -> settingsApi.setChatEnabled(value.booleanValue())
            "attachmentsEnabled" -> settingsApi.setAttachmentsEnabled(value.booleanValue())
            "metricsAnonymous" -> settingsApi.setMetricsAnonymous(value.booleanValue())
            "revisionRetentionDays" -> settingsApi.setRevisionRetentionDays(asInt(value)!!)
            "executionRetentionDays" -> settingsApi.setExecutionRetentionDays(asInt(value)!!)
            "taskSweepMinutes" -> settingsApi.setTaskSweepMinutes(asInt(value)!!)
            "pluginTimeoutSeconds" -> settingsApi.setPluginTimeoutSeconds(asInt(value)!!)
            "objectMaxDepth" -> settingsApi.setObjectMaxDepth(asInt(value)!!)
            "chatTitleSeconds" -> settingsApi.setChatTitleSeconds(asInt(value)!!)
            "chatRetitleEvery" -> settingsApi.setChatRetitleEvery(asInt(value)!!)
            "chatCompletionContextTurns" -> settingsApi.setChatCompletionContextTurns(asInt(value)!!)
            "chatCompletionMaxTokens" -> settingsApi.setChatCompletionMaxTokens(asInt(value)!!)
            "chatCompletionTimeoutMillis" -> settingsApi.setChatCompletionTimeoutMillis(asInt(value)!!)
            "chatCompletionPauseMillis" -> settingsApi.setChatCompletionPauseMillis(asInt(value)!!)
            "chatReplySuggestions" -> settingsApi.setChatReplySuggestions(asInt(value)!!)
            "chatReplySuggestionsMaxTokens" -> settingsApi.setChatReplySuggestionsMaxTokens(asInt(value)!!)
            "chatReplySuggestionsTimeoutMillis" -> settingsApi.setChatReplySuggestionsTimeoutMillis(asInt(value)!!)
            "chatVideoMaxMb" -> settingsApi.setChatVideoMaxMb(asInt(value)!!)
            "attachmentMaxFileSizeMb" -> settingsApi.setAttachmentMaxFileSizeMb(asInt(value)!!)
            "imageDrawsAtOnce" -> settingsApi.setImageDrawsAtOnce(asInt(value)!!)
            "imageHarmonizeStrength" -> settingsApi.setImageHarmonizeStrength(asDouble(value)!!)
            "imageHarmonizeSize" -> settingsApi.setImageHarmonizeSize(asInt(value)!!)
            "imageMaxPrompt" -> settingsApi.setImageMaxPrompt(asInt(value)!!)
            "chatMaxRounds" -> settingsApi.setChatMaxRounds(asInt(value)!!)
            "agentSleepSeconds" -> settingsApi.setAgentSleepSeconds(asInt(value)!!)
            "agentSleepTimes" -> settingsApi.setAgentSleepTimes(asInt(value)!!)
            "agentMaxSubagents" -> settingsApi.setAgentMaxSubagents(asInt(value)!!)
            "workflowStepHeartbeatSeconds" -> settingsApi.setWorkflowStepHeartbeatSeconds(asInt(value)!!)
            "workflowStepTimeoutSeconds" -> settingsApi.setWorkflowStepTimeoutSeconds(asInt(value)!!)
            "clusterLeaseSeconds" -> settingsApi.setClusterLeaseSeconds(asInt(value)!!)
            "workflowRestartAttempts" -> settingsApi.setWorkflowRestartAttempts(asInt(value)!!)
            "workflowCallCheckSeconds" -> settingsApi.setWorkflowCallCheckSeconds(asInt(value)!!)
            "workflowStepsAtOnce" -> settingsApi.setWorkflowStepsAtOnce(asInt(value)!!)
            "agentMaxSubagentsAtOnce" -> settingsApi.setAgentMaxSubagentsAtOnce(asInt(value)!!)
            "maxRepeatedToolCalls" -> settingsApi.setMaxRepeatedToolCalls(asInt(value)!!)
            "sessionCompactAfterTokens" -> settingsApi.setSessionCompactAfterTokens(asInt(value)!!)
            "sessionCompactionKeepTurns" -> settingsApi.setSessionCompactionKeepTurns(asInt(value)!!)
            "sessionCompactionSummaryTokens" -> settingsApi.setSessionCompactionSummaryTokens(asInt(value)!!)
            "sessionCompactionAttempts" -> settingsApi.setSessionCompactionAttempts(asInt(value)!!)
            "drawingScale" -> settingsApi.setDrawingScale(asInt(value)!!)
            "longestStoredValue" -> settingsApi.setLongestStoredValue(asInt(value)!!)
            "maxToolCallsAtOnce" -> settingsApi.setMaxToolCallsAtOnce(asInt(value)!!)
            "repeatedToolCallsWindowSeconds" -> settingsApi.setRepeatedToolCallsWindowSeconds(asInt(value)!!)
            "repeatedToolCallWarnings" -> settingsApi.setRepeatedToolCallWarnings(asInt(value)!!)
            "scratchpadBudgetBytes" -> settingsApi.setScratchpadBudgetBytes(asInt(value)!!)
            "commandMarker" -> settingsApi.setCommandMarker(value.stringValue())
            "sessionsRemovable" -> settingsApi.setSessionsRemovable(value.booleanValue())
            "concealedCallsHiddenInChats" -> settingsApi.setConcealedCallsHiddenInChats(value.booleanValue())
            "sessionFlaggingEnabled" -> settingsApi.setSessionFlaggingEnabled(value.booleanValue())
            "sessionFlagToolsAdjustable" -> settingsApi.setSessionFlagToolsAdjustable(value.booleanValue())
            "pluginMaxSourceKb" -> settingsApi.setPluginMaxSourceKb(asInt(value)!!)
        }
    }

    private fun asInt(node: JsonNode): Int? = when {
        node.isIntegralNumber && node.canConvertToInt() -> node.intValue()
        else -> null
    }

    private fun asLong(node: JsonNode): Long? = when {
        node.isIntegralNumber && node.canConvertToLong() -> node.longValue()
        else -> null
    }

    private fun asDouble(node: JsonNode): Double? = when {
        node.isNumber -> node.doubleValue()
        else -> null
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    private enum class Kind { INT, LONG, DOUBLE, BOOL, STRING }

    companion object {
        const val SETTINGS = "orknux_settings"
        const val SET_SETTINGS = "orknux_set_settings"

        val NAMES: Set<String> = setOf(SETTINGS, SET_SETTINGS)
        private val WRITES: Set<String> = setOf(SET_SETTINGS)

        private val SETTERS: Map<String, Kind> = mapOf(
            "chatCompletionModelId" to Kind.LONG,
            "releasesKept" to Kind.INT,
            "releaseBootAttempts" to Kind.INT,
            "releaseFollowSeconds" to Kind.INT,
            "releaseMaxMb" to Kind.INT,
            "releaseRestartDelaySeconds" to Kind.INT,
            "releaseDownloadSeconds" to Kind.INT,
            "releaseDownloadAttempts" to Kind.INT,
            "releaseDownloadBackoffSeconds" to Kind.INT,
            "releaseDownloadBackoffMaxSeconds" to Kind.INT,
            "scratchpadKeepDays" to Kind.INT,
            "scratchpadFileBudgetBytes" to Kind.LONG,
            "toolSummariesFullUpTo" to Kind.INT,
            "toolSummaryTrimPercent" to Kind.INT,
            "toolsNamedInSearch" to Kind.INT,
            "sessionsActiveWindowSeconds" to Kind.INT,
            "noteMaxCount" to Kind.INT,
            "reviewsPerSession" to Kind.INT,
            "diagramPicturesInternal" to Kind.BOOL,
            "slackListening" to Kind.BOOL,
            "emptyAnswerRetries" to Kind.INT,
            "unusableReplyRetries" to Kind.INT,
            "modelAnswerLimitMinutes" to Kind.INT,
            "writingProgressMillis" to Kind.INT,
            "writingForgottenSeconds" to Kind.INT,
            "readingShownAfterSeconds" to Kind.INT,
            "workflowAutosaveMillis" to Kind.INT,
            "widgetsPerChat" to Kind.INT,
            "widgetTimerMaxSeconds" to Kind.INT,
            "sessionValueMaxMb" to Kind.INT,
            "sessionStoreMaxKeys" to Kind.INT,
            "noteMaxCharacters" to Kind.INT,
            "rateLimitBackoffSeconds" to Kind.INT,
            "workspaceCopyLockWaitSeconds" to Kind.INT,
            "chatEnabled" to Kind.BOOL,
            "attachmentsEnabled" to Kind.BOOL,
            "metricsAnonymous" to Kind.BOOL,
            "revisionRetentionDays" to Kind.INT,
            "executionRetentionDays" to Kind.INT,
            "taskSweepMinutes" to Kind.INT,
            "pluginTimeoutSeconds" to Kind.INT,
            "objectMaxDepth" to Kind.INT,
            "chatTitleSeconds" to Kind.INT,
            "chatRetitleEvery" to Kind.INT,
            "chatCompletionContextTurns" to Kind.INT,
            "chatCompletionMaxTokens" to Kind.INT,
            "chatCompletionTimeoutMillis" to Kind.INT,
            "chatCompletionPauseMillis" to Kind.INT,
            "chatReplySuggestions" to Kind.INT,
            "chatReplySuggestionsMaxTokens" to Kind.INT,
            "chatReplySuggestionsTimeoutMillis" to Kind.INT,
            "chatVideoMaxMb" to Kind.INT,
            "attachmentMaxFileSizeMb" to Kind.INT,
            "imageDrawsAtOnce" to Kind.INT,
            "imageHarmonizeStrength" to Kind.DOUBLE,
            "imageHarmonizeSize" to Kind.INT,
            "imageMaxPrompt" to Kind.INT,
            "chatMaxRounds" to Kind.INT,
            "agentSleepSeconds" to Kind.INT,
            "agentSleepTimes" to Kind.INT,
            "agentMaxSubagents" to Kind.INT,
            "workflowStepHeartbeatSeconds" to Kind.INT,
            "workflowStepTimeoutSeconds" to Kind.INT,
            "clusterLeaseSeconds" to Kind.INT,
            "workflowRestartAttempts" to Kind.INT,
            "workflowCallCheckSeconds" to Kind.INT,
            "workflowStepsAtOnce" to Kind.INT,
            "agentMaxSubagentsAtOnce" to Kind.INT,
            "maxRepeatedToolCalls" to Kind.INT,
            "sessionCompactAfterTokens" to Kind.INT,
            "sessionCompactionKeepTurns" to Kind.INT,
            "sessionCompactionSummaryTokens" to Kind.INT,
            "sessionCompactionAttempts" to Kind.INT,
            "drawingScale" to Kind.INT,
            "longestStoredValue" to Kind.INT,
            "maxToolCallsAtOnce" to Kind.INT,
            "repeatedToolCallsWindowSeconds" to Kind.INT,
            "repeatedToolCallWarnings" to Kind.INT,
            "scratchpadBudgetBytes" to Kind.INT,
            "commandMarker" to Kind.STRING,
            "sessionsRemovable" to Kind.BOOL,
            "concealedCallsHiddenInChats" to Kind.BOOL,
            "sessionFlaggingEnabled" to Kind.BOOL,
            "sessionFlagToolsAdjustable" to Kind.BOOL,
            "pluginMaxSourceKb" to Kind.INT,
        )
    }
}
