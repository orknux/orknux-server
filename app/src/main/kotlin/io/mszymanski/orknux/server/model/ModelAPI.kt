package io.mszymanski.orknux.server.model

import io.mszymanski.orknux.connector.model.ChatParameterSpec
import io.mszymanski.orknux.connector.model.ChatParameters
import io.mszymanski.orknux.connector.model.CreateModelInput
import io.mszymanski.orknux.connector.model.ChatApi
import io.mszymanski.orknux.connector.model.CreateProviderInput
import io.mszymanski.orknux.connector.model.DiscoveredModelView
import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.connector.model.ModelCallLimits
import io.mszymanski.orknux.connector.model.ModelProviderView
import io.mszymanski.orknux.connector.model.ModelQuotasInput
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.connector.model.ModelThrottleInput
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.connector.model.ModelUsageView
import io.mszymanski.orknux.connector.model.ResetInterval
import io.mszymanski.orknux.connector.model.UpdateModelInput
import io.mszymanski.orknux.connector.model.UpdateProviderInput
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
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * The workspace's LLM providers and the models it reaches through them.
 *
 * The connection module holds them, for the same reason it holds MCP servers:
 * a provider carries a key. This checks access, calls the module and writes the
 * audit entry, in that order.
 */
@Controller
class ModelAPI(
    private val models: ModelService,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    /** What uses a model, asked before it is removed. */
    private val dependants: io.mszymanski.orknux.server.dependency.ComponentDependants,
    @param:org.springframework.context.annotation.Lazy
    private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    /** The installation's answer time limit, which a model without its own takes. */
    private val limits: ModelCallLimits,
    /** What switching a model does to the tasks thinking with it. Issue #40. */
    private val taskPauses: io.mszymanski.orknux.server.task.TaskPauses,
) {

    /**
     * What kind of model a listed id probably is, for the Add Model dialog to
     * put the ones of the chosen Type first and mark the rest - Gemini lists
     * embeddings, image and video makers and research agents beside its chat
     * models, and nothing in a listing says which is which. Read off the id;
     * null where it says nothing.
     */
    @SchemaMapping(typeName = "DiscoveredModel", field = "kindGuess")
    fun kindGuess(model: DiscoveredModelView): String? = guessKind(model.modelId)

    /** What an empty answer limit on a model's page means; read per request, as the limit is. Issue #644. */
    @SchemaMapping(typeName = "Model", field = "answerLimitMinutesInherited")
    fun answerLimitMinutesInherited(model: LlmModelView): Int = limits.answer().toMinutes().toInt()

    @QueryMapping
    fun modelProviders(@Argument workspaceId: Long): List<ModelProviderView> {
        requireWorkspaceAccess(workspaceId)
        return models.providers(workspaceId)
    }

    @QueryMapping
    fun modelProvider(@Argument id: Long): ModelProviderView? =
        models.provider(id)?.takeIf { access.canSee(it.workspaceId) }

    @QueryMapping("models")
    fun workspaceModels(@Argument workspaceId: Long): List<LlmModelView> {
        requireWorkspaceAccess(workspaceId)
        return models.models(workspaceId)
    }

    /** Every workspace's chat models, for an administrator choosing the installation's completion model. */
    @QueryMapping
    fun installationChatModels(): List<LlmModelView> {
        access.requireAdmin()
        return workspaces.findAll().flatMap { models.models(requireNotNull(it.id)) }.filter { it.kind == ModelKind.CHAT }
    }

    @QueryMapping
    fun model(@Argument id: Long): LlmModelView? =
        models.model(id)?.takeIf { access.canSee(it.workspaceId) }

    /**
     * A query, because asking a provider what it offers writes nothing: the
     * catalogue only changes when somebody adds one of the answers.
     */
    @QueryMapping
    fun discoveredModels(@Argument providerId: Long): List<DiscoveredModelView> {
        // Another workspace's provider is answered as one that does not exist,
        // since a list cannot be null and a refusal would confirm the id is real.
        models.provider(providerId)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(providerId)
        return models.discoverModels(providerId)
    }

    /**
     * The sampling and reasoning settings a chat model on this provider takes.
     * By provider rather than by type, because an OPENAI provider on OpenAI's
     * own host takes less than a llama.cpp server registered under the same
     * type. Another workspace's provider is one that does not exist, as in
     * [discoveredModels].
     */
    @QueryMapping
    fun chatModelParameters(@Argument providerId: Long): List<ChatParameterSpec> {
        val provider = models.provider(providerId)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(providerId)
        return ChatParameters.forProvider(provider.type, provider.endpoint)
    }

    /**
     * What a model was used for, over the last `days` or over a range.
     *
     * The range wins where one was given, and `days` stays what the page opens
     * on. Every question anybody brings to this page is about a window that is
     * not the last thirty days - what yesterday's run cost, what was spent last
     * month, whether the spike on the 14th was this model - and until there were
     * dates none of them could be asked.
     */
    @QueryMapping
    fun modelUsage(
        @Argument id: Long,
        @Argument days: Int,
        @Argument from: String?,
        @Argument to: String?,
    ): ModelUsageResponse {
        // The same reason as `discoveredModels`: usage is not nullable, so a model
        // the caller cannot see is missing rather than forbidden.
        models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)
        return ModelUsageResponse(models.usage(id, days, day(from, "from"), day(to, "to")))
    }

    /**
     * One end of the range, as the rest of this schema says a date.
     *
     * A string because there is no date scalar here and the view answers in
     * strings, so taking one is the shape the client already reads back. A
     * blank one is nothing asked for, which is what an emptied box sends;
     * anything that is not a date is refused by name, because a window silently
     * falling back to the last thirty days would be a chart quietly answering a
     * different question.
     */
    private fun day(said: String?, which: String): LocalDate? = usageDay(said, which)

    @MutationMapping
    fun createModelProvider(@Argument input: CreateProviderInput): ModelProviderView {
        requireWorkspaceAccess(input.workspaceId)
        val created = models.createProvider(input)
        auditRecorder.record(input.workspaceId, WorkspaceAuditCategory.MODEL, "Provider ${created.name} added")
        if (created.sendsReasoning) {
            auditRecorder.record(
                input.workspaceId,
                WorkspaceAuditCategory.MODEL,
                "Model provider ${created.name} sends thinking back",
            )
        }
        return created
    }

    @MutationMapping
    fun updateModelProvider(@Argument id: Long, @Argument input: UpdateProviderInput): ModelProviderView {
        val provider = models.provider(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(id)

        val updated = models.updateProvider(id, input)
        val message = if (provider.name == updated.name) {
            "Provider ${updated.name} updated"
        } else {
            "Provider ${provider.name} renamed to ${updated.name}"
        }
        auditRecorder.record(provider.workspaceId, WorkspaceAuditCategory.MODEL, message)
        // Said on its own, because it changes which API every chat through the
        // provider is sent to - the first thing to look for when chats start
        // failing after somebody saved the provider.
        val api = updated.chatApi
        if (api != null && provider.chatApi != api) {
            auditRecorder.record(
                provider.workspaceId,
                WorkspaceAuditCategory.MODEL,
                "Provider ${updated.name} chat API set to ${spoken(api)}",
            )
        }
        // Said on its own too: it changes what every later request to the
        // provider carries, for sessions that already ran as much as new ones.
        if (provider.sendsReasoning != updated.sendsReasoning) {
            val now = if (updated.sendsReasoning) "sends thinking back" else "no longer sends thinking back"
            auditRecorder.record(provider.workspaceId, WorkspaceAuditCategory.MODEL, "Model provider ${updated.name} $now")
        }
        // And what an agent on it is handed: every tool up front, loaded tools joining, and how many one request carries.
        if (provider.offersAllTools != updated.offersAllTools) {
            val now = if (updated.offersAllTools) "offers every tool up front" else "no longer offers every tool up front"
            auditRecorder.record(provider.workspaceId, WorkspaceAuditCategory.MODEL, "Model provider ${updated.name} $now")
        }
        if (provider.joinsLoadedTools != updated.joinsLoadedTools) {
            val now = if (updated.joinsLoadedTools) "adds loaded tools to the tool list" else "no longer adds loaded tools to the tool list"
            auditRecorder.record(provider.workspaceId, WorkspaceAuditCategory.MODEL, "Model provider ${updated.name} $now")
        }
        if (provider.toolCap != updated.toolCap) {
            auditRecorder.record(
                provider.workspaceId,
                WorkspaceAuditCategory.MODEL,
                "Model provider ${updated.name} takes up to ${updated.toolCap} tools per request",
            )
        }
        return updated
    }

    /** A chat API as the provider page names it. */
    private fun spoken(api: ChatApi): String = when (api) {
        ChatApi.RESPONSES -> "Responses"
        ChatApi.CHAT_COMPLETIONS -> "Chat completions"
    }

    /**
     * A copy of a provider beside it, under "(copy)", without its models; see
     * [ModelService.duplicateProvider] for what is left behind.
     */
    @MutationMapping
    fun duplicateModelProvider(@Argument id: Long): ModelProviderView {
        val provider = models.provider(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(id)
        val copy = models.duplicateProvider(id)
        auditRecorder.record(
            provider.workspaceId,
            WorkspaceAuditCategory.MODEL,
            "Provider ${provider.name} duplicated as ${copy.name}",
        )
        return copy
    }

    @MutationMapping
    fun removeModelProvider(@Argument id: Long): Boolean {
        val provider = models.provider(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        /*
         * Refused while any of its models is in use, as removing that model is:
         * the provider takes its models with it, so removing it was a way round
         * the model's own refusal. Each model in use is named with what uses it;
         * a provider whose models nothing uses is removed with them, as before.
         */
        val inUse = dependants.of(io.mszymanski.orknux.server.dependency.DependencyKind.MODEL_PROVIDER, id)
            .mapNotNull { model ->
                val users = dependants.of(io.mszymanski.orknux.server.dependency.DependencyKind.MODEL, model.id)
                if (users.isEmpty()) null else "${model.name} (used by ${users.joinToString(", ") { it.phrase }})"
            }
        if (inUse.isNotEmpty()) throw ModelProviderInUseException(provider.name, inUse)
        if (!models.removeProvider(id)) return false
        // Lent to other workspaces, it is not any more.
        sharing.removed(io.mszymanski.orknux.server.sharing.ShareKind.MODEL_PROVIDER, id)

        auditRecorder.record(
            provider.workspaceId,
            WorkspaceAuditCategory.MODEL,
            "Provider ${provider.name} removed, with its models",
        )
        return true
    }

    @MutationMapping
    fun revealModelProviderSecret(@Argument id: Long): String? {
        val provider = models.provider(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(id)

        auditRecorder.record(
            provider.workspaceId,
            WorkspaceAuditCategory.MODEL,
            "Credentials for ${provider.name} revealed",
        )
        return models.revealProviderSecret(id)
    }

    /** The Test Connection button: what comes back is what the provider said. */
    @MutationMapping
    fun testModelProvider(@Argument id: Long): ModelProviderView {
        val provider = models.provider(id)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(id)

        val checked = models.testProvider(id)
        auditRecorder.record(
            provider.workspaceId,
            WorkspaceAuditCategory.MODEL,
            "Provider ${provider.name} checked: ${checked.lastCheckMessage}",
        )
        return checked
    }

    /** Test on the provider form: what it holds, checked without saving or recording anything. */
    @MutationMapping
    fun checkModelProviderDraft(@Argument input: CreateProviderInput, @Argument id: Long?): ModelProviderCheck {
        requireWorkspaceAccess(input.workspaceId)
        id?.let { held -> models.provider(held)?.takeIf { it.workspaceId == input.workspaceId } ?: throw ModelProviderNotFoundException(held) }
        val result = models.checkProviderDraft(input, id)
        return ModelProviderCheck(connected = result.outcome == io.mszymanski.orknux.connector.connection.CheckOutcome.CONNECTED, message = result.message)
    }

    @MutationMapping
    fun createModel(@Argument input: CreateModelInput): LlmModelView {
        val provider = models.provider(input.providerId)?.takeIf { access.canSee(it.workspaceId) }
            ?: throw ModelProviderNotFoundException(input.providerId)

        val created = models.createModel(input)
        auditRecorder.record(
            provider.workspaceId,
            WorkspaceAuditCategory.MODEL,
            "Model ${created.name} added to ${provider.name}",
        )
        return created
    }

    /** A copy of a model beside it, under "(copy)"; see [ModelService.duplicateModel]. */
    @MutationMapping
    fun duplicateModel(@Argument id: Long): LlmModelView {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)
        val copy = models.duplicateModel(id)
        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${model.name} duplicated as ${copy.name}")
        return copy
    }

    @MutationMapping
    fun updateModel(@Argument id: Long, @Argument input: UpdateModelInput): LlmModelView {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)
        // A provider the caller cannot see is one that does not exist, as it is everywhere else here.
        input.providerId?.let { target ->
            models.provider(target)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelProviderNotFoundException(target)
        }

        val updated = models.updateModel(id, input)
        val renamed = model.name != updated.name
        val moved = model.providerId != updated.providerId
        if (renamed) {
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${model.name} renamed to ${updated.name}")
        }
        if (moved) {
            auditRecorder.record(
                model.workspaceId,
                WorkspaceAuditCategory.MODEL,
                "Model ${updated.name} moved to provider ${updated.providerName}",
            )
        }
        val rethought = model.reasoningEffort != updated.reasoningEffort
        if (rethought) {
            val what = updated.reasoningEffort?.let { "set to $it" } ?: "cleared"
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${updated.name} reasoning effort $what")
        }
        val relisted = model.reasoningLevels != updated.reasoningLevels
        if (relisted) {
            val what = updated.reasoningLevels.takeIf { it.isNotEmpty() }?.let { "set to ${it.joinToString(", ")}" } ?: "cleared"
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${updated.name} thinking levels $what")
        }
        val watches = model.takesVideo != updated.takesVideo
        if (watches) {
            val what = if (updated.takesVideo) "takes video" else "no longer takes video"
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${updated.name} $what")
        }
        val hears = model.takesAudio != updated.takesAudio
        if (hears) {
            val what = if (updated.takesAudio) "takes audio" else "no longer takes audio"
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${updated.name} $what")
        }
        if (!renamed && !moved && !rethought && !relisted && !watches && !hears) {
            auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${updated.name} updated")
        }
        return updated
    }

    /**
     * Saves the Quotas and Limits card, whose fields go together: an emptied box
     * is a limit the workspace took off, not one it forgot to mention.
     */
    @MutationMapping
    fun updateModelQuotas(@Argument id: Long, @Argument input: ModelQuotasArgs): LlmModelView {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)

        val updated = models.updateModelQuotas(
            id,
            ModelQuotasInput(
                // Float on the wire, because a token limit outgrows a 32-bit Int.
                tokenLimit = input.tokenLimit?.toLong(),
                resetInterval = input.resetInterval ?: ResetInterval.MONTHLY,
                requestsPerMinute = input.requestsPerMinute,
                answerLimitMinutes = input.answerLimitMinutes,
            ),
        )
        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Quotas for ${model.name} updated")
        return updated
    }

    @MutationMapping
    fun updateModelThrottle(@Argument id: Long, @Argument input: ModelThrottleArgs): LlmModelView {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)

        val updated = models.updateModelThrottle(
            id,
            ModelThrottleInput(
                // Float on the wire, because a token rate outgrows a 32-bit Int.
                throttleTokensPerSecond = input.throttleTokensPerSecond?.toLong(),
                throttleRequestsPerSecond = input.throttleRequestsPerSecond,
                acceptRetryAfter = input.acceptRetryAfter,
            ),
        )
        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Throttle for ${model.name} updated")
        return updated
    }

    @MutationMapping
    fun setModelEnabled(@Argument id: Long, @Argument enabled: Boolean): LlmModelView {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw ModelNotFoundException(id)

        val updated = models.setModelEnabled(id, enabled)
        val what = if (enabled) "activated" else "deactivated"
        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${model.name} $what")
        // The tasks thinking with it pause rather than fail, and carry on when it is back. #40.
        val by = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.name.orEmpty()
        taskPauses.modelSwitched(id, model.name, enabled, by).forEach { task ->
            auditRecorder.record(
                task.workspaceId,
                WorkspaceAuditCategory.TASK,
                "Task ${task.title} ${if (enabled) "resumed: model ${model.name} switched on" else "paused: model ${model.name} switched off"}",
            )
        }
        return updated
    }

    @MutationMapping
    fun removeModel(@Argument id: Long): Boolean {
        val model = models.model(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        /*
         * Refused while something uses it, as an agent or an action is: removed,
         * the agents thinking with it were left with no model and could not run,
         * and the workspace settings naming it pointed at nothing - each found out
         * on its next use rather than here. The page lists the same rows.
         */
        val users = dependants.of(io.mszymanski.orknux.server.dependency.DependencyKind.MODEL, id)
        if (users.isNotEmpty()) {
            throw ModelInUseException(model.name, users.map { it.phrase })
        }
        if (!models.removeModel(id)) return false

        auditRecorder.record(model.workspaceId, WorkspaceAuditCategory.MODEL, "Model ${model.name} removed")
        return true
    }

    private fun requireWorkspaceAccess(workspaceId: Long) {
        access.requireVisible(workspaceId)
    }
}

/** The quotas card's values; the token limit arrives as a Float for its range. */
data class ModelQuotasArgs(
    val tokenLimit: Double? = null,
    val resetInterval: ResetInterval? = null,
    val requestsPerMinute: Int? = null,
    val answerLimitMinutes: Int? = null,
)

/** The throttle card's values; the token rate arrives as a Float for its range. Issue #426. */
data class ModelThrottleArgs(
    val throttleTokensPerSecond: Double? = null,
    val throttleRequestsPerSecond: Double? = null,
    val acceptRetryAfter: Boolean? = null,
)

/** [ModelUsageView] with its dates as the ISO-8601 strings the schema says. */
data class ModelUsageResponse(
    val modelId: Long,
    val days: Int,
    val from: String,
    val to: String,
    val empty: Boolean,
    val requests: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    /** Of inputTokens, how many the provider served from its prompt cache. */
    val cachedInputTokens: Long,
    val totalTokens: Long,
    val averageLatencyMillis: Double,
    val costEstimate: Double?,
    val requestsChange: Double?,
    val tokensChange: Double?,
    val latencyChange: Double?,
    val series: List<ModelUsageDayResponse>,
    val periodStart: String,
    val periodTokens: Long,
) {
    constructor(usage: ModelUsageView) : this(
        modelId = usage.modelId,
        days = usage.days,
        from = usage.from.format(DateTimeFormatter.ISO_LOCAL_DATE),
        to = usage.to.format(DateTimeFormatter.ISO_LOCAL_DATE),
        empty = usage.empty,
        requests = usage.requests,
        inputTokens = usage.inputTokens,
        outputTokens = usage.outputTokens,
        cachedInputTokens = usage.cachedInputTokens,
        totalTokens = usage.totalTokens,
        averageLatencyMillis = usage.averageLatencyMillis,
        costEstimate = usage.costEstimate?.toDouble(),
        requestsChange = usage.requestsChange,
        tokensChange = usage.tokensChange,
        latencyChange = usage.latencyChange,
        series = usage.series.map {
            ModelUsageDayResponse(it.day.format(DateTimeFormatter.ISO_LOCAL_DATE), it.requests, it.tokens)
        },
        periodStart = usage.periodStart.format(DateTimeFormatter.ISO_LOCAL_DATE),
        periodTokens = usage.periodTokens,
    )
}

data class ModelUsageDayResponse(val day: String, val requests: Int, val tokens: Long)

class ModelProviderNotFoundException(val id: Long) : RuntimeException("No model provider with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

class ModelProviderInUseException(val name: String, val models: List<String>) : RuntimeException(
    "$name cannot be removed while its models are in use: ${models.joinToString("; ")}",
), Refusal {

    override val arguments get() = mapOf("name" to name, "models" to models)
}

class ModelInUseException(val name: String, val users: List<String>) : RuntimeException(
    "$name is used by ${users.joinToString(", ")}, so it cannot be removed",
), Refusal {

    override val arguments get() = mapOf("name" to name, "users" to users)
}

class ModelNotFoundException(val id: Long) : RuntimeException("No model with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}


/** One end of a usage range as typed, read the way `modelUsage` reads it; the speed chart takes the same. */
fun usageDay(said: String?, which: String): LocalDate? {
    val trimmed = said?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { LocalDate.parse(trimmed) }.getOrElse { throw UsageRangeInvalidException(which, trimmed) }
}

/**
 * One end of a usage range that is not a date.
 *
 * Refused rather than ignored: a window that quietly fell back to the last
 * thirty days would be a chart answering a different question from the one on
 * screen, which is worse than a sentence saying the date was not read.
 */
class UsageRangeInvalidException(val which: String, val said: String) : RuntimeException(
    "\"$said\" is not a date. Give `$which` as YYYY-MM-DD, or leave it out.",
), Refusal {

    override val arguments get() = mapOf("which" to which, "said" to said)
}

/** What a draft check said: whether the provider answered, and its words. */
data class ModelProviderCheck(val connected: Boolean, val message: String)

/**
 * A listed id's likely kind, read off the words vendors put in their ids: a
 * [ModelKind] name, OTHER for an agent or tool that is no model to chat with,
 * or null where the id says nothing - most chat models.
 */
fun guessKind(modelId: String): String? {
    val id = modelId.lowercase().substringAfterLast('/')
    fun has(vararg words: String) = words.any { id.contains(it) }
    return when {
        has("embed") -> ModelKind.EMBEDDING.name
        has("whisper", "transcribe", "speech-to-text") -> ModelKind.TRANSCRIPTION.name
        has("tts", "text-to-speech") -> ModelKind.SPEECH.name
        has("dall-e", "imagen", "image") -> ModelKind.IMAGE.name
        has("veo", "sora", "video") -> ModelKind.VIDEO.name
        has("deep-research", "antigravity", "robotics", "live", "realtime", "moderation", "computer-use", "decision", "genie", "lyria", "aqa") -> "OTHER"
        else -> null
    }
}
