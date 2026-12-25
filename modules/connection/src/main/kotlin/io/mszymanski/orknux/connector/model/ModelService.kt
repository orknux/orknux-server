package io.mszymanski.orknux.connector.model

import io.mszymanski.orknux.connector.Addresses
import io.mszymanski.orknux.connector.CredentialReader
import io.mszymanski.orknux.connector.connection.CheckOutcome
import io.mszymanski.orknux.connector.security.HeldSecret
import io.mszymanski.orknux.connector.security.SecretCipher
import io.mszymanski.orknux.connector.security.SecretReferences
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * The LLM providers a workspace has, the models it reaches through them, and what
 * those models have been used for.
 *
 * The metrics are a sum over `model_usage_day`, which nothing writes to yet:
 * there is no runtime that calls a model. A workspace that has not used one is told
 * so rather than shown a number, which is the same rule an action with no
 * runtime follows.
 */
@Service
class ModelService(
    private val providers: ModelProviderRepository,
    private val models: LlmModelRepository,
    private val usage: ModelUsageRepository,
    private val probe: ModelProviderProbe,
    private val events: ApplicationEventPublisher,
    /** Only to recognise a credential that never came out of its envelope. */
    private val cipher: SecretCipher,
    /**
     * The rule about a field that may keep its own value or read a workspace
     * one. Shared, because it is every secret field in the product and not this
     * one - see [SecretReferences].
     */
    private val references: SecretReferences,
    /** Asked whether a provider's server is stable-diffusion.cpp's; see [recognised]. */
    private val imageServers: ModelImageClient,
    /** Defaulted rather than a bean, the way `ConditionEvaluator` takes one. */
    private val clock: Clock = Clock.systemDefaultZone(),
) {

    fun providers(workspaceId: Long): List<ModelProviderView> =
        providers.findByWorkspaceId(workspaceId, Sort.by("name")).map(::view)

    fun provider(id: Long): ModelProviderView? =
        providers.findByIdOrNull(id)?.let(::view)

    /**
     * The providers in this workspace reading [variableId].
     *
     * What `VariableAPI` asks before it removes a variable or takes its secrecy
     * away. A [CredentialReader] rather than the row: the answer is read by
     * somebody, and a provider row is a credential holder this has no business
     * handing out. The id travels with the name so that whoever is told about it
     * can open it.
     */
    fun providersReading(workspaceId: Long, variableId: Long): List<CredentialReader> =
        providers.findByWorkspaceIdAndSecretVariableId(workspaceId, variableId)
            .map { CredentialReader(requireNotNull(it.id), it.name) }
            .sortedBy { it.name }

    /** Every model the workspace may reach, provider first and then name. */
    fun models(workspaceId: Long): List<LlmModelView> {
        val byId = providers.findByWorkspaceId(workspaceId, Sort.by("name")).associateBy { requireNotNull(it.id) }
        if (byId.isEmpty()) return emptyList()

        return models.findByProviderIdIn(byId.keys, Sort.by("name"))
            .map { LlmModelView(it, requireNotNull(byId[it.providerId])) }
            .sortedWith(compareBy({ it.providerName }, { it.name }))
    }

    /** The models reached through [providerIds], wherever those live; for a provider another workspace lends. */
    fun modelsOf(providerIds: Collection<Long>): List<LlmModelView> {
        if (providerIds.isEmpty()) return emptyList()
        val byId = providers.findAllById(providerIds).associateBy { requireNotNull(it.id) }
        return models.findByProviderIdIn(byId.keys, Sort.by("name"))
            .map { LlmModelView(it, requireNotNull(byId[it.providerId])) }
            .sortedWith(compareBy({ it.providerName }, { it.name }))
    }

    fun model(id: Long): LlmModelView? {
        val model = models.findByIdOrNull(id) ?: return null
        val provider = providers.findByIdOrNull(model.providerId) ?: return null
        return LlmModelView(model, provider)
    }

    /**
     * The reasoning efforts [modelId] may be asked for, as its provider spells
     * them; empty for a model whose provider takes none, a model that is not a
     * chat model, and a model that is gone. The levels listed on the model's
     * page come first; without any, its provider's list. See [ChatParameters.efforts].
     */
    fun reasoningEfforts(modelId: Long): List<String> {
        val model = models.findByIdOrNull(modelId) ?: return emptyList()
        val provider = providers.findByIdOrNull(model.providerId) ?: return emptyList()
        return ChatParameters.efforts(provider, model)
    }

    /**
     * [given] as a reasoning effort for [modelId]: trimmed, null where blank,
     * and refused where the model's provider does not take one or not that word.
     * What a chat's own effort is checked with before it is kept.
     */
    fun heldReasoningEffort(modelId: Long, given: String?): String? {
        val model = models.findByIdOrNull(modelId) ?: throw ModelNotFoundException(modelId)
        val provider = providers.findByIdOrNull(model.providerId) ?: throw ModelNotFoundException(modelId)
        return ChatParameters.heldEffort(provider, model, given)
    }

    /**
     * The model's own level: one of [levels], or a word its provider's list has.
     * The second is allowed beside a list that lacks it, and so is the one it
     * [held] already: the page says it is not on the list, and saving the list
     * must not be refused over it.
     */
    private fun heldDefault(provider: ModelProvider, kind: ModelKind, given: String?, levels: List<String>, held: String? = null): String? {
        val value = given?.trim()?.ifEmpty { null } ?: return null
        val known = value == held || levels.any { it.trim() == value }
        if (known && kind == ModelKind.CHAT && ChatParameters.takes(provider, ChatParameters.REASONING_EFFORT)) return value
        return ChatParameters.held(provider, kind, ChatParameters.REASONING_EFFORT, value)
    }

    /** A provider as the form describes it, not yet saved: what a create saves and a draft check probes. */
    private fun built(input: CreateProviderInput, name: String, endpoint: String, own: String?, reference: Long?): ModelProvider {
        val provider = ModelProvider(
            workspaceId = input.workspaceId,
            name = name,
            type = input.type ?: ProviderType.OPENAI,
            endpoint = endpoint,
            authMethod = input.authMethod ?: ProviderAuthMethod.API_KEY,
            secret = if (reference == null) own else null,
            secretVariableId = reference,
            apiVersion = input.apiVersion?.trim()?.ifEmpty { null },
            deploymentName = input.deploymentName?.trim()?.ifEmpty { null },
            region = input.region?.trim()?.ifEmpty { null },
            tenantId = input.tenantId?.trim()?.ifEmpty { null },
            clientId = input.clientId?.trim()?.ifEmpty { null },
            scope = input.scope?.trim()?.ifEmpty { null },
            checkEnabled = input.checkEnabled ?: true,
        )
        provider.throttleTokensPerSecond = input.throttleTokensPerSecond?.toLong()
        provider.throttleRequestsPerSecond = input.throttleRequestsPerSecond
        input.acceptRetryAfter?.let { provider.acceptRetryAfter = it }
        provider.sendsReasoning = input.sendsReasoning ?: false
        provider.offerAllTools = input.offerAllTools ?: false
        provider.joinLoadedTools = input.joinLoadedTools
        provider.editMask = input.editMask
        provider.maxTools = toolCapOf(input.maxTools)
        provider.chatApi = chatApiFor(provider.type, input.chatApi, null)
        recognised(provider)
        return provider
    }

    /**
     * The check the Test button runs, on what the form holds rather than what
     * is stored - so testing saves nothing. Test on a provider used to save it
     * first, because the check could read only a stored row. With [id], a
     * secret the form left blank is the stored one, as a save would keep it.
     */
    fun checkProviderDraft(input: CreateProviderInput, id: Long?): io.mszymanski.orknux.connector.connection.CheckResult {
        val stored = id?.let { providers.findByIdOrNull(it) ?: throw ModelProviderNotFoundException(it) }
        val endpoint = Addresses.withScheme(input.endpoint)
        if (endpoint.isEmpty()) throw ModelProviderEndpointInvalidException()
        val typed = input.secret?.trim()
        val own = typed?.ifEmpty { null }
        val reference = references.bind(input.workspaceId, input.secretVariableId, own)
        val draft = built(input, input.name.trim(), endpoint, own, reference)
        if (typed == null && reference == null && stored != null) {
            draft.secret = stored.secret
            draft.secretVariableId = stored.secretVariableId
        }
        return probe.check(draft)
    }

    @Transactional
    fun createProvider(input: CreateProviderInput): ModelProviderView {
        val name = input.name.trim()
        val endpoint = Addresses.withScheme(input.endpoint)
        if (name.isEmpty()) throw ModelProviderNameInvalidException()
        if (endpoint.isEmpty()) throw ModelProviderEndpointInvalidException()
        if (providers.findByWorkspaceIdAndName(input.workspaceId, name) != null) {
            throw ModelProviderNameTakenException(name)
        }

        val own = input.secret?.trim()?.ifEmpty { null }
        val reference = references.bind(input.workspaceId, input.secretVariableId, own)

        val provider = built(input, name, endpoint, own, reference)
        provider.forgetCheck()
        val saved = providers.save(provider)
        // Checked as soon as the transaction lands, so a provider that was just
        // given a key does not sit on "Not checked" until the next sweep.
        events.publishEvent(ModelProviderSaved(requireNotNull(saved.id)))
        return view(saved)
    }

    /**
     * Backs the provider form; a null secret keeps the stored one, empty clears it.
     *
     * The credential is a choice of two and the choice is made by what arrives.
     * A key given is a provider keeping its own copy, so any reference it held is
     * dropped; a variable given is a provider reading one, so any copy it held is
     * dropped with it. An empty key clears the credential whichever kind it was,
     * which is the only way back to a provider with nothing configured. Both at
     * once is refused rather than resolved by precedence: the caller has not
     * chosen, and guessing for them is how a key ends up somewhere nobody
     * intended.
     *
     * Anything saved here can change what a check would find, so the last one is
     * forgotten rather than left to describe a provider that has moved.
     */
    @Transactional
    fun updateProvider(id: Long, input: UpdateProviderInput): ModelProviderView {
        val provider = providers.findByIdOrNull(id) ?: throw ModelProviderNotFoundException(id)

        val name = input.name.trim()
        val endpoint = Addresses.withScheme(input.endpoint)
        if (name.isEmpty()) throw ModelProviderNameInvalidException()
        if (endpoint.isEmpty()) throw ModelProviderEndpointInvalidException()
        if (name != provider.name && providers.findByWorkspaceIdAndName(provider.workspaceId, name) != null) {
            throw ModelProviderNameTakenException(name)
        }

        val own = input.secret?.trim()
        val reference = references.bind(provider.workspaceId, input.secretVariableId, own?.ifEmpty { null })

        provider.name = name
        provider.endpoint = endpoint
        val was = provider.type
        input.type?.let { provider.type = it }
        input.authMethod?.let { provider.authMethod = it }
        when {
            reference != null -> {
                provider.secretVariableId = reference
                provider.secret = null
            }

            own != null -> {
                provider.secret = own.ifEmpty { null }
                provider.secretVariableId = null
            }
        }
        provider.apiVersion = input.apiVersion?.trim()?.ifEmpty { null }
        provider.deploymentName = input.deploymentName?.trim()?.ifEmpty { null }
        provider.region = input.region?.trim()?.ifEmpty { null }
        provider.tenantId = input.tenantId?.trim()?.ifEmpty { null }
        provider.clientId = input.clientId?.trim()?.ifEmpty { null }
        provider.scope = input.scope?.trim()?.ifEmpty { null }
        // Null leaves it alone, unlike the fields above: those are the form's
        // own and it sends all of them, while a caller written before this
        // column existed would otherwise turn checking back on every save.
        input.checkEnabled?.let { provider.checkEnabled = it }
        // The provider form sends both rates, so they are set as given and a
        // cleared field is no default throttle. Retry-After is a checkbox that
        // is always sent, but left as it is when it is not. Issue #426.
        provider.throttleTokensPerSecond = input.throttleTokensPerSecond?.toLong()
        provider.throttleRequestsPerSecond = input.throttleRequestsPerSecond
        input.acceptRetryAfter?.let { provider.acceptRetryAfter = it }
        input.sendsReasoning?.let { provider.sendsReasoning = it }
        // Null leaves both alone, like the switch above: a caller written before
        // they came back would otherwise reset somebody's choice on every save.
        input.offerAllTools?.let { provider.offerAllTools = it }
        input.joinLoadedTools?.let { provider.joinLoadedTools = it }
        provider.editMask = input.editMask
        provider.maxTools = toolCapOf(input.maxTools)
        // A choice belongs to the type it was made on: Azure's Responses is its default, and would
        // otherwise become an OpenAI provider's explicit pick the day the type is changed.
        provider.chatApi = chatApiFor(provider.type, input.chatApi, provider.chatApi.takeIf { provider.type == was })
        recognised(provider)

        provider.forgetCheck()
        events.publishEvent(ModelProviderSaved(id))
        return view(provider)
    }

    /**
     * The chat API a provider of [type] holds, given what was asked and what it
     * held. Azure OpenAI and OpenAI choose: each keeps what it held where nothing
     * was asked, Azure starting on Responses and OpenAI on none, which is
     * "whichever the request needs". Any other type holds none, and asking one
     * for a choice it does not have is refused rather than stored unread.
     */
    /**
     * An OpenAI provider whose server is stable-diffusion.cpp's is saved as
     * that type: it speaks the OpenAI shape and reads a picture edit's mask its
     * own way, so as a generic provider it takes edits and changes nothing. The
     * server is asked - `/sdcpp/v1/capabilities` answers there alone - and one
     * that does not answer stays as it was.
     */
    private fun recognised(provider: ModelProvider) {
        if (provider.type != ProviderType.OPENAI) return
        if (imageServers.servesStableDiffusionCpp(provider)) {
            provider.type = ProviderType.STABLE_DIFFUSION_CPP
            // It does not chat, so it holds no chat API either.
            provider.chatApi = null
        }
    }

    /** A cap as given, or refused outside the range; null is the type's own. */
    private fun toolCapOf(asked: Int?): Int? {
        if (asked != null && asked !in ModelProviderToolCaps.FEWEST..ModelProviderToolCaps.MOST) {
            throw ModelProviderToolCapInvalidException(asked)
        }
        return asked
    }

    private fun chatApiFor(type: ProviderType, asked: ChatApi?, held: ChatApi?): ChatApi? {
        if (type != ProviderType.AZURE_OPENAI && type != ProviderType.OPENAI) {
            if (asked != null) throw ProviderChatApiNotTakenException(type)
            return null
        }
        if (type == ProviderType.OPENAI) return asked ?: held
        return asked ?: held ?: ChatApi.RESPONSES
    }

    /**
     * A provider as a screen sees it, with the variable it reads named.
     *
     * The name is read here rather than left to the caller so that a broken
     * reference has somewhere to be reported from. There is one lookup per
     * provider and a workspace has a handful of them, which is not a query
     * budget worth complicating this for.
     */
    private fun view(provider: ModelProvider): ModelProviderView {
        val held = references.describe(provider.workspaceId, provider.secretVariableId)
        return ModelProviderView(provider, held)
    }

    /**
     * Asks the provider whether it is there, and records what it said.
     *
     * This is the Test Connection button. What comes back is the provider's own
     * answer — a refused credential is a failure, anything else that replies is
     * a provider that can be reached.
     */
    @Transactional
    fun testProvider(id: Long, swept: Boolean = false): ModelProviderView {
        val provider = providers.findByIdOrNull(id) ?: throw ModelProviderNotFoundException(id)

        val listing = probe.list(provider)
        val result = probe.checked(listing)
        // What the listing said of each model - its context window and max output - for the app to fill in.
        events.publishEvent(
            ModelProviderListed(id, (listing as? ModelProviderProbe.Listing.Models)?.details ?: emptyMap(), swept),
        )
        provider.status = when (result.outcome) {
            CheckOutcome.CONNECTED -> ProviderStatus.CONNECTED
            CheckOutcome.FAILED -> ProviderStatus.FAILED
        }
        provider.lastCheckMessage = result.message.take(MESSAGE_LENGTH)
        provider.lastCheckedAt = OffsetDateTime.now(clock)
        return view(provider)
    }

    /**
     * What the provider offers, against what the workspace has already added.
     *
     * A suggestion, not an import. Half of a model row is workspace policy —
     * what people call it, its quotas, whether it is on — and none of that is
     * discoverable. What is discoverable is the id, which is the part nobody
     * should have to transcribe from a provider's documentation.
     *
     * Nothing is written here, so this is a query: asking what is on offer
     * changes nothing until somebody adds one.
     */
    fun discoverModels(providerId: Long): List<DiscoveredModelView> {
        val provider = providers.findByIdOrNull(providerId) ?: throw ModelProviderNotFoundException(providerId)

        val listing = when (val listing = probe.list(provider)) {
            is ModelProviderProbe.Listing.Failed -> throw ModelDiscoveryFailedException(provider.name, listing.reason)
            is ModelProviderProbe.Listing.Models -> listing
        }

        val added = models.findByProviderIdIn(setOf(providerId), Sort.by("name")).map { it.modelId }.toSet()
        return listing.ids.sorted().map {
            DiscoveredModelView(
                modelId = it,
                added = it in added,
                contextWindow = listing.details[it]?.contextWindow,
                selfHosted = listing.details[it]?.selfHosted ?: false,
                maxOutput = listing.details[it]?.maxOutput,
            )
        }.also { events.publishEvent(ModelProviderListed(providerId, listing.details, swept = false)) }
    }

    /** Takes the models with it, which is what the cascade is for. */
    @Transactional
    fun removeProvider(id: Long): Boolean {
        val provider = providers.findByIdOrNull(id) ?: return false
        providers.delete(provider)
        return true
    }

    @Transactional
    fun createModel(input: CreateModelInput): LlmModelView {
        val provider = providers.findByIdOrNull(input.providerId)
            ?: throw ModelProviderNotFoundException(input.providerId)

        val name = input.name.trim()
        val modelId = input.modelId.trim()
        if (name.isEmpty()) throw ModelNameInvalidException()
        if (modelId.isEmpty()) throw ModelIdInvalidException()
        if (models.findByProviderIdAndName(input.providerId, name) != null) {
            throw ModelNameTakenException(name)
        }
        requireKindOffered(provider, input.kind ?: ModelKind.CHAT)
        val kind = input.kind ?: ModelKind.CHAT

        val model = models.save(
            LlmModel(
                providerId = input.providerId,
                name = name,
                modelId = modelId,
                kind = input.kind ?: ModelKind.CHAT,
                contextWindow = input.contextWindow,
                maxOutput = input.maxOutput,
                parallelToolCalls = input.parallelToolCalls,
                // Each held to what the provider takes: see ChatParameters.
                reasoningEffort = heldDefault(provider, kind, input.reasoningEffort, input.reasoningLevels.orEmpty()),
                reasoningLevelsText = ChatParameters.heldLevels(provider, kind, input.reasoningLevels),
                temperature = ChatParameters.held(
                    provider, kind, ChatParameters.TEMPERATURE, sampled(input.temperature, "temperature", 0.0, 2.0),
                ),
                topP = ChatParameters.held(provider, kind, ChatParameters.TOP_P, sampled(input.topP, "top-p", 0.0, 1.0)),
                topK = ChatParameters.held(
                    provider, kind, ChatParameters.TOP_K,
                    input.topK?.also { require(it in 0..1000) { "Top-k has to be between 0 and 1000." } },
                ),
                minP = ChatParameters.held(provider, kind, ChatParameters.MIN_P, sampled(input.minP, "min-p", 0.0, 1.0)),
                repeatPenalty = ChatParameters.held(
                    provider, kind, ChatParameters.REPEAT_PENALTY, sampled(input.repeatPenalty, "repeat penalty", 0.0, 2.0),
                ),
                tokenLimit = input.tokenLimit,
                resetInterval = input.resetInterval ?: ResetInterval.MONTHLY,
                requestsPerMinute = input.requestsPerMinute,
                inputCostPerMillion = input.inputCostPerMillion?.toBigDecimal(),
                outputCostPerMillion = input.outputCostPerMillion?.toBigDecimal(),
                cachedInputCostPerMillion = input.cachedInputCostPerMillion?.toBigDecimal(),
                cacheWriteCostPerMillion = input.cacheWriteCostPerMillion?.toBigDecimal(),
                voice = input.voice?.trim()?.ifEmpty { null },
                skipEmptyLines = input.skipEmptyLines ?: false,
                imageCostPerImage = input.imageCostPerImage?.toBigDecimal(),
                takesVideo = ChatParameters.held(provider, kind, ChatParameters.TAKES_VIDEO, input.takesVideo),
                takesAudio = ChatParameters.held(provider, kind, ChatParameters.TAKES_AUDIO, input.takesAudio),
                negativePrompt = NegativePrompts.held(provider, name, input.negativePrompt),
            ),
        )
        return LlmModelView(model, provider)
    }

    /**
     * Backs the model's own details: what it is called, what the API is given,
     * what it costs, and which provider it is reached through. The form sends
     * all of them, so a null is a cleared field rather than one nobody
     * mentioned - except the provider, where null is where it already is.
     *
     * A move keeps the model's id, so every agent and setting pointing at it
     * follows; it stays inside the workspace, and its name has to be free on
     * the provider it arrives at, as it would for one made there.
     */
    @Transactional
    fun updateModel(id: Long, input: UpdateModelInput): LlmModelView {
        val model = models.findByIdOrNull(id) ?: throw ModelNotFoundException(id)
        val current = providers.findByIdOrNull(model.providerId)
            ?: throw ModelProviderNotFoundException(model.providerId)
        val provider = input.providerId?.takeIf { it != model.providerId }?.let { target ->
            val moved = providers.findByIdOrNull(target) ?: throw ModelProviderNotFoundException(target)
            if (moved.workspaceId != current.workspaceId) throw ModelProviderInAnotherWorkspaceException(moved.name)
            moved
        } ?: current
        val providerId = requireNotNull(provider.id)

        val name = input.name.trim()
        val modelId = input.modelId.trim()
        if (name.isEmpty()) throw ModelNameInvalidException()
        if (modelId.isEmpty()) throw ModelIdInvalidException()
        if ((name != model.name || providerId != model.providerId) &&
            models.findByProviderIdAndName(providerId, name) != null
        ) {
            throw ModelNameTakenException(name)
        }

        requireKindOffered(provider, input.kind ?: model.kind)
        model.providerId = providerId
        model.name = name
        model.modelId = modelId
        model.kind = input.kind ?: model.kind
        model.contextWindow = input.contextWindow
        model.maxOutput = input.maxOutput
        model.parallelToolCalls = input.parallelToolCalls
        // Each held to the provider it is arriving at: a move to one that does
        // not take a setting is refused rather than carried silently.
        val kind = model.kind
        // Left out - an interface from before the list - keeps it, and a move to a provider that takes no effort drops it.
        val levels = input.reasoningLevels ?: model.reasoningLevels.takeIf { ChatParameters.takes(provider, ChatParameters.REASONING_EFFORT) }
        model.reasoningEffort = heldDefault(provider, kind, input.reasoningEffort, levels.orEmpty(), model.reasoningEffort)
        model.reasoningLevelsText = ChatParameters.heldLevels(provider, kind, levels)
        model.temperature = ChatParameters.held(
            provider, kind, ChatParameters.TEMPERATURE, sampled(input.temperature, "temperature", 0.0, 2.0),
        )
        model.topP = ChatParameters.held(provider, kind, ChatParameters.TOP_P, sampled(input.topP, "top-p", 0.0, 1.0))
        model.topK = ChatParameters.held(
            provider, kind, ChatParameters.TOP_K,
            input.topK?.also { require(it in 0..1000) { "Top-k has to be between 0 and 1000." } },
        )
        model.minP = ChatParameters.held(provider, kind, ChatParameters.MIN_P, sampled(input.minP, "min-p", 0.0, 1.0))
        model.repeatPenalty = ChatParameters.held(
            provider, kind, ChatParameters.REPEAT_PENALTY, sampled(input.repeatPenalty, "repeat penalty", 0.0, 2.0),
        )
        model.inputCostPerMillion = input.inputCostPerMillion?.toBigDecimal()
        model.outputCostPerMillion = input.outputCostPerMillion?.toBigDecimal()
        model.cachedInputCostPerMillion = input.cachedInputCostPerMillion?.toBigDecimal()
        model.cacheWriteCostPerMillion = input.cacheWriteCostPerMillion?.toBigDecimal()
        model.voice = input.voice?.trim()?.ifEmpty { null }
        // Absent means off, as it does on the form: the box is either ticked or
        // it is not, and there is no third thing for a null to mean.
        model.skipEmptyLines = input.skipEmptyLines ?: false
        model.imageCostPerImage = input.imageCostPerImage?.toBigDecimal()
        input.takesVideo?.let { model.takesVideo = ChatParameters.held(provider, kind, ChatParameters.TAKES_VIDEO, it) }
        input.takesAudio?.let { model.takesAudio = ChatParameters.held(provider, kind, ChatParameters.TAKES_AUDIO, it) }
        // As the form sends it, so empty clears it; refused on a provider that takes none.
        model.negativePrompt = NegativePrompts.held(provider, name, input.negativePrompt)
        return LlmModelView(model, provider)
    }

    /**
     * Backs the Quotas and Limits card, which saves its three fields together.
     *
     * A null is no limit — an emptied box on that form means the workspace took the
     * limit off, which is a thing it has to be able to do.
     */
    @Transactional
    fun updateModelQuotas(id: Long, input: ModelQuotasInput): LlmModelView {
        val model = models.findByIdOrNull(id) ?: throw ModelNotFoundException(id)
        val provider = providers.findByIdOrNull(model.providerId)
            ?: throw ModelProviderNotFoundException(model.providerId)

        val answerLimit = input.answerLimitMinutes
        if (answerLimit != null && answerLimit !in ModelCallLimits.FEWEST_MINUTES..ModelCallLimits.MOST_MINUTES) {
            throw ModelAnswerLimitInvalidException(answerLimit)
        }

        model.tokenLimit = input.tokenLimit
        model.resetInterval = input.resetInterval
        model.requestsPerMinute = input.requestsPerMinute
        model.answerLimitMinutes = answerLimit
        return LlmModelView(model, provider)
    }

    /**
     * Sets a model's rate throttle, overriding its provider's default. Issue #426.
     *
     * The card sends all three, so they are set as given: a null rate inherits
     * the provider, a 0 turns it off, and a null Retry-After inherits too. All
     * are valid stored values, which is why this is a plain set and not the
     * null-leaves-alone the provider fields use.
     */
    @Transactional
    fun updateModelThrottle(id: Long, input: ModelThrottleInput): LlmModelView {
        val model = models.findByIdOrNull(id) ?: throw ModelNotFoundException(id)
        val provider = providers.findByIdOrNull(model.providerId)
            ?: throw ModelProviderNotFoundException(model.providerId)

        model.throttleTokensPerSecond = input.throttleTokensPerSecond
        model.throttleRequestsPerSecond = input.throttleRequestsPerSecond
        model.acceptRetryAfter = input.acceptRetryAfter
        return LlmModelView(model, provider)
    }

    @Transactional
    fun setModelEnabled(id: Long, enabled: Boolean): LlmModelView {
        val model = models.findByIdOrNull(id) ?: throw ModelNotFoundException(id)
        val provider = providers.findByIdOrNull(model.providerId)
            ?: throw ModelProviderNotFoundException(model.providerId)

        model.enabled = enabled
        return LlmModelView(model, provider)
    }

    /**
     * A copy of a model beside it, on the same provider: "GPT-4o (copy)", or the
     * first number after it that is free. Every setting comes; what it has
     * recorded - its checks, its usage - does not.
     */
    @Transactional
    fun duplicateModel(id: Long): LlmModelView {
        val model = models.findByIdOrNull(id) ?: throw ModelNotFoundException(id)
        val provider = providers.findByIdOrNull(model.providerId) ?: throw ModelProviderNotFoundException(model.providerId)
        val name = generateSequence(1) { it + 1 }
            .map { n -> if (n == 1) "${model.name} (copy)" else "${model.name} (copy $n)" }
            .first { models.findByProviderIdAndName(model.providerId, it) == null }
        return LlmModelView(models.save(model.copied(providerId = model.providerId, name = name)), provider)
    }

    /**
     * A copy of a provider beside it, "Local (copy)" or the first number after
     * it that is free - the provider alone. Its models used to come too, and a
     * second endpoint is wanted for its own models far more often than for a
     * twin of every one; asked for: duplicating a provider does not duplicate
     * its models. A model is duplicated from its own row.
     *
     * Its credential comes with it, whichever it is: its own key, re-encrypted
     * by the converter, or the workspace secret it reads. A copy that left its
     * key behind could not answer until somebody found the key again, and a
     * second endpoint on the same account is the usual reason to duplicate.
     */
    @Transactional
    fun duplicateProvider(id: Long): ModelProviderView {
        val provider = providers.findByIdOrNull(id) ?: throw ModelProviderNotFoundException(id)
        val name = generateSequence(1) { it + 1 }
            .map { n -> if (n == 1) "${provider.name} (copy)" else "${provider.name} (copy $n)" }
            .first { providers.findByWorkspaceIdAndName(provider.workspaceId, it) == null }

        val copy = provider.copied(workspaceId = provider.workspaceId, name = name)
        copy.secretVariableId = provider.secretVariableId
        copy.secret = provider.secret
        copy.forgetCheck()
        val saved = providers.save(copy)
        val savedId = requireNotNull(saved.id)
        events.publishEvent(ModelProviderSaved(savedId))
        return view(saved)
    }

    @Transactional
    fun removeModel(id: Long): Boolean {
        val model = models.findByIdOrNull(id) ?: return false
        models.delete(model)
        return true
    }

    /**
     * Hands the stored key back, for the provider form's "Reveal" action.
     *
     * One that could not be decrypted comes back as null rather than as its
     * envelope: `orkx1:…` in a reveal box looks like the credential somebody
     * saved, and copying it somewhere would be copying nothing usable.
     *
     * A provider reading a variable reveals nothing here, and that is not an
     * omission. Revealing a secret is a deliberate act recorded against the
     * secret - `revealVariable` writes "Variable X revealed" into the audit log -
     * and a second door onto the same value through the provider would be the
     * same value read with the wrong thing's name on the record.
     */
    @Transactional
    fun revealProviderSecret(id: Long): String? {
        val provider = providers.findByIdOrNull(id) ?: throw ModelProviderNotFoundException(id)
        if (provider.secretVariableId != null) return null
        log.info("Credentials for model provider {} (workspace {}) revealed", provider.name, provider.workspaceId)
        return provider.secret?.takeUnless { cipher.isEncrypted(it) }
    }

    /**
     * What one model has been used for over the last [days], and how that
     * compares with the [days] before it.
     *
     * Everything here is a sum over the recorded days, so a model nothing has
     * called reports zero and says the window is empty, rather than showing a
     * shape with no numbers behind it.
     */
    /**
     * What a model was used for, over a window and against the one before it.
     *
     * @param days the window as a count back from today, which is what the page
     *   opens on and what every caller asked for until there were dates.
     * @param from the first day, where the window is a range somebody chose.
     *   With [to] this replaces [days] entirely: every question anybody brings
     *   to this page is about a window that is not the last thirty days - what
     *   yesterday's run cost, what was spent last month, whether the spike on
     *   the 14th was this model - and none of them could be asked.
     * @param to the last day. Defaults to today where only [from] was given,
     *   because "since the 1st" is a range and asking somebody to type today's
     *   date to say "until now" is asking them to type what the server knows.
     */
    fun usage(
        modelId: Long,
        days: Int = USAGE_DAYS,
        from: LocalDate? = null,
        to: LocalDate? = null,
    ): ModelUsageView {
        val model = models.findByIdOrNull(modelId) ?: throw ModelNotFoundException(modelId)

        val today = LocalDate.now(clock)

        val (since, until) = usageWindow(days, from, to, today)
        val span = ChronoUnit.DAYS.between(since, until).toInt() + 1
        val previousFrom = since.minusDays(span.toLong())

        val current = usage.findByModelIdAndDayBetweenOrderByDayAsc(modelId, since, until)
        val previous = usage.findByModelIdAndDayBetweenOrderByDayAsc(modelId, previousFrom, since.minusDays(1))

        val totals = Totals(current)
        val before = Totals(previous)

        // The quota runs on its own clock, which is rarely the reporting window.
        val periodStart = periodStart(model.resetInterval, today)
        val inPeriod = Totals(usage.findByModelIdAndDayBetweenOrderByDayAsc(modelId, periodStart, today))

        return ModelUsageView(
            modelId = modelId,
            // What the window actually came to, which is the number the headings
            // say. A range of three days that was asked for as a range is three
            // days here, not the thirty nobody asked for.
            days = span,
            from = since,
            to = until,
            requests = totals.requests,
            inputTokens = totals.inputTokens,
            outputTokens = totals.outputTokens,
            cachedInputTokens = totals.cachedTokens,
            totalTokens = totals.tokens,
            averageLatencyMillis = totals.averageLatencyMillis,
            costEstimate = cost(model, totals),
            requestsChange = change(totals.requests.toDouble(), before.requests.toDouble()),
            tokensChange = change(totals.tokens.toDouble(), before.tokens.toDouble()),
            latencyChange = change(totals.averageLatencyMillis, before.averageLatencyMillis),
            // Every day in the window, including the ones nothing happened on.
            // Only the days with a row used to be sent, so a model used once was
            // a series of one point — and a line through one point draws nothing,
            // which is why a real request looked like no chart at all.
            series = daily(since, until, current),
            periodStart = periodStart,
            periodTokens = inPeriod.tokens,
        )
    }

    /** One entry per day between the two, zero where nothing was recorded. */
    private fun daily(from: LocalDate, to: LocalDate, recorded: List<ModelUsageDay>): List<ModelUsageDayView> {
        val byDay = recorded.associateBy { it.day }
        return generateSequence(from) { it.plusDays(1) }
            .takeWhile { !it.isAfter(to) }
            .map { day ->
                val held = byDay[day]
                ModelUsageDayView(
                    day = day,
                    requests = held?.requests ?: 0,
                    tokens = held?.let { it.inputTokens + it.outputTokens } ?: 0,
                )
            }
            .toList()
    }

    /**
     * When the current quota period began.
     *
     * A quota that never resets counts from the first day anything was recorded,
     * which for these purposes is far enough back to be "everything".
     */
    private fun periodStart(interval: ResetInterval, today: LocalDate): LocalDate = when (interval) {
        ResetInterval.DAILY -> today
        ResetInterval.WEEKLY -> today.minusDays((today.dayOfWeek.value - 1).toLong())
        ResetInterval.MONTHLY -> today.withDayOfMonth(1)
        ResetInterval.NEVER -> today.minus(FOREVER_YEARS, ChronoUnit.YEARS)
    }

    /**
     * What the window cost, at what the provider is recorded as charging. Null
     * when the model carries no prices, because a guess would be worse.
     *
     * An image model is costed on its requests rather than on its tokens, and
     * that is not a refinement — it is the difference between a number and a
     * lie. These models are billed per picture and report no tokens at all, so
     * the token arithmetic returns `0.00` for a month that was paid for. One
     * request is one picture because [ModelImageClient] asks for exactly one.
     */
    private fun cost(model: LlmModel, totals: Totals): BigDecimal? =
        if (model.kind == ModelKind.IMAGE) {
            ModelPricing.imageCost(model, totals.requests.toLong())
        } else {
            ModelPricing.cost(model, totals.inputTokens, totals.outputTokens, ModelPricing.WINDOW_SCALE, totals.cachedTokens, totals.cacheWriteTokens)
        }

    /**
     * What one call cost, for a caller holding the counts a model reported.
     *
     * The same arithmetic the window above is reported with, at the finer scale
     * a single answer needs - see [ModelPricing]. Null for a model that has been
     * removed as well as for one carrying no prices: both mean there is nothing
     * to cost it at, and a caller that shows nothing either way does not need to
     * tell them apart.
     */
    fun costOf(modelId: Long, inputTokens: Long, outputTokens: Long, cachedTokens: Long = 0, cacheWriteTokens: Long = 0): BigDecimal? {
        val model = models.findByIdOrNull(modelId) ?: return null
        return ModelPricing.cost(model, inputTokens, outputTokens, cachedTokens = cachedTokens, cacheWriteTokens = cacheWriteTokens)
    }

    /**
     * What a number of pictures cost, for the chat that has just drawn one.
     *
     * The twin of [costOf], and separate from it because the question is a
     * different one: that asks what tokens cost, and an image model has none.
     * Null for a removed model as well as for one carrying no per-image price,
     * since a caller that shows nothing either way need not tell them apart.
     */
    fun imageCostOf(modelId: Long, images: Long): BigDecimal? {
        val model = models.findByIdOrNull(modelId) ?: return null
        return ModelPricing.imageCost(model, images)
    }

    /** The change from one window to the next, as a fraction. Null when there was nothing to compare with. */
    private fun change(now: Double, before: Double): Double? {
        if (before == 0.0) return null
        return (now - before) / before
    }

    /** One window's worth of days, added up. */
    private class Totals(days: List<ModelUsageDay>) {
        val requests: Int = days.sumOf { it.requests }
        val inputTokens: Long = days.sumOf { it.inputTokens }
        val outputTokens: Long = days.sumOf { it.outputTokens }
        val cachedTokens: Long = days.sumOf { it.cachedTokens }
        val cacheWriteTokens: Long = days.sumOf { it.cacheWriteTokens }
        val tokens: Long = inputTokens + outputTokens
        val averageLatencyMillis: Double =
            if (requests == 0) 0.0 else days.sumOf { it.latencyMillisTotal }.toDouble() / requests
    }

    private companion object {
        val log = LoggerFactory.getLogger(ModelService::class.java)

        /** The window the metrics card reports on. */
        const val USAGE_DAYS = 30

        /** Matches the column. */
        const val MESSAGE_LENGTH = 500
        const val FOREVER_YEARS = 100L
    }
}

/**
 * The days a model's figures are over, from a count back from [today] or a
 * range somebody chose: the usage card's window, and the speed chart's, which
 * follows the same dates and has to read them the same way.
 */
fun usageWindow(days: Int, from: LocalDate?, to: LocalDate?, today: LocalDate): Pair<LocalDate, LocalDate> {
    /*
     * The window, from whichever of the two was asked for.
     *
     * A range the wrong way round is read rather than refused: somebody who
     * picked the two dates in the other order meant the days between them,
     * and a chart that answers is better than an error about which box was
     * which. A range running past today is cut off at today - there is no
     * usage in the future, and drawing empty days after the last one would
     * squash the part somebody is looking at.
     */
    val since: LocalDate
    val until: LocalDate
    when {
        from != null && to != null -> {
            // Either way round: somebody who picked the two dates in the
            // other order meant the days between them, and an error about
            // which box was which answers nothing they asked.
            until = minOf(maxOf(from, to), today)
            since = minOf(minOf(from, to), until)
        }
        // One end and nothing else is a half-open range, read the way it is
        // said: "since the 1st" runs to now, and "up to the 14th" is the
        // window ending there - asking somebody to type today's date to mean
        // "until now" is asking them to type what the server already knows.
        from != null -> {
            until = today
            since = minOf(from, until)
        }
        to != null -> {
            until = minOf(to, today)
            since = until.minusDays((days - 1).toLong())
        }
        else -> {
            until = today
            since = until.minusDays((days - 1).toLong())
        }
    }
    return since to until
}

data class CreateProviderInput(
    val workspaceId: Long,
    val name: String,
    val endpoint: String,
    val type: ProviderType? = null,
    val authMethod: ProviderAuthMethod? = null,
    /** The API key, or the Entra client secret; not with [secretVariableId]. */
    val secret: String? = null,
    /** A workspace secret to read the credential from instead of keeping a copy. */
    val secretVariableId: Long? = null,
    val apiVersion: String? = null,
    val deploymentName: String? = null,
    val region: String? = null,
    val tenantId: String? = null,
    val clientId: String? = null,
    val scope: String? = null,
    /**
     * Whether the sweep may call this provider. Null on create is on, which is
     * what a provider somebody has just configured wants.
     */
    val checkEnabled: Boolean? = null,
    /** The default throttle, as on [UpdateProviderInput]. Issue #426. */
    val throttleTokensPerSecond: Double? = null,
    val throttleRequestsPerSecond: Double? = null,
    /** Null is on, which is the column's own default. */
    val acceptRetryAfter: Boolean? = null,
    /** Azure OpenAI and OpenAI only; null is Responses on Azure and automatic on OpenAI. Refused on any other type. */
    val chatApi: ChatApi? = null,
    /** Whether the model's earlier thinking is sent back; null is off. See [ModelProvider.sendsReasoning]. */
    val sendsReasoning: Boolean? = null,
    /** Every tool from the first request, up to the cap; null is off. See [ModelProvider.offerAllTools]. */
    val offerAllTools: Boolean? = null,
    /** Whether a loaded tool joins the array at the next turn; null is the type's default. See [ModelProvider.joinLoadedTools]. */
    val joinLoadedTools: Boolean? = null,
    /** How a picture edit's mask is drawn; null is its type's. See [EditMask]. */
    val editMask: EditMask? = null,
    /** The most tools one request carries; null is the type's. See [ModelProvider.maxTools]. */
    val maxTools: Int? = null,
)

data class UpdateProviderInput(
    val name: String,
    val endpoint: String,
    val type: ProviderType? = null,
    val authMethod: ProviderAuthMethod? = null,
    /**
     * Null leaves the stored credential alone; empty clears it, reference and
     * all. A value stores a copy here and drops any reference.
     */
    val secret: String? = null,
    /**
     * Points the provider at a workspace secret, dropping any copy it held.
     * Null leaves the credential as it is; sending it with [secret] is refused.
     */
    val secretVariableId: Long? = null,
    val apiVersion: String? = null,
    val deploymentName: String? = null,
    val region: String? = null,
    val tenantId: String? = null,
    val clientId: String? = null,
    val scope: String? = null,
    /** Null leaves it as it is, so a caller that does not know about it cannot turn it off. */
    val checkEnabled: Boolean? = null,
    /**
     * The default throttle for this provider's models. The provider form sends
     * these with the rest, so they are set as given - a null clears the rate to
     * no default. Issue #426.
     */
    val throttleTokensPerSecond: Double? = null,
    val throttleRequestsPerSecond: Double? = null,
    /** Null leaves it as it is, like [checkEnabled]. Issue #426. */
    val acceptRetryAfter: Boolean? = null,
    /** Azure OpenAI and OpenAI only; null leaves it as it is. Refused on any other type. */
    val chatApi: ChatApi? = null,
    /** Whether the model's earlier thinking is sent back; null leaves it as it is. */
    val sendsReasoning: Boolean? = null,
    /** Every tool from the first request; null leaves it as it is. See [ModelProvider.offerAllTools]. */
    val offerAllTools: Boolean? = null,
    /** Whether a loaded tool joins the array at the next turn; null leaves it as it is. See [ModelProvider.joinLoadedTools]. */
    val joinLoadedTools: Boolean? = null,
    /** Set as given: null is its type's. See [EditMask]. */
    val editMask: EditMask? = null,
    /** Set as given: null is the type's cap. See [ModelProvider.maxTools]. */
    val maxTools: Int? = null,
)

data class CreateModelInput(
    val providerId: Long,
    val name: String,
    val modelId: String,
    val kind: ModelKind? = null,
    val contextWindow: Int? = null,
    val maxOutput: Int? = null,
    /** Null lets the provider decide; false is one tool call per reply. Issue #530. */
    val parallelToolCalls: Boolean? = null,
    /** How hard a reasoning model thinks; null sends nothing. Only where [ChatParameters] declares it. */
    val reasoningEffort: String? = null,
    /** The levels it has, least thinking first; empty clears the list, null leaves it as it is. Issue #149. */
    val reasoningLevels: List<String>? = null,
    /** How the model picks its words; null sends nothing. Issue #533. */
    val temperature: Double? = null,
    val topP: Double? = null,
    val topK: Int? = null,
    val minP: Double? = null,
    val repeatPenalty: Double? = null,
    val tokenLimit: Long? = null,
    val resetInterval: ResetInterval? = null,
    val requestsPerMinute: Int? = null,
    val inputCostPerMillion: Double? = null,
    val outputCostPerMillion: Double? = null,
    /** What cached input costs, per million; null charges it at the input price. */
    val cachedInputCostPerMillion: Double? = null,
    /** What writing input into the cache costs, per million; null charges it at the input price. */
    val cacheWriteCostPerMillion: Double? = null,
    /** Only meaningful for a SPEECH model; the names belong to the provider. */
    val voice: String? = null,
    /** Whether a SPEECH model is handed text with its empty lines taken out. */
    val skipEmptyLines: Boolean? = null,
    /** Only meaningful for an IMAGE model, which is billed per picture rather than per token. */
    val imageCostPerImage: Double? = null,
    /** Whether a video attached to a chat is sent to it; on only where [ChatParameters] declares it. */
    val takesVideo: Boolean? = null,
    /** Whether a sound attached to a chat is sent to it; on only where [ChatParameters] declares it. */
    val takesAudio: Boolean? = null,
    /** What its pictures must not contain, by default; only where [ProviderType.takesNegativePrompt]. */
    val negativePrompt: String? = null,
)

/** The model's own details, all of them, as the form that edits them sends them. */
data class UpdateModelInput(
    val name: String,
    val modelId: String,
    val kind: ModelKind? = null,
    val contextWindow: Int? = null,
    val maxOutput: Int? = null,
    /** Null lets the provider decide; false is one tool call per reply. Issue #530. */
    val parallelToolCalls: Boolean? = null,
    /** How hard a reasoning model thinks; null sends nothing. Only where [ChatParameters] declares it. */
    val reasoningEffort: String? = null,
    /** The levels it has, least thinking first; empty clears the list, null leaves it as it is. Issue #149. */
    val reasoningLevels: List<String>? = null,
    /** How the model picks its words; null sends nothing. Issue #533. */
    val temperature: Double? = null,
    val topP: Double? = null,
    val topK: Int? = null,
    val minP: Double? = null,
    val repeatPenalty: Double? = null,
    val inputCostPerMillion: Double? = null,
    val outputCostPerMillion: Double? = null,
    /** What cached input costs, per million; null charges it at the input price. */
    val cachedInputCostPerMillion: Double? = null,
    /** What writing input into the cache costs, per million; null charges it at the input price. */
    val cacheWriteCostPerMillion: Double? = null,
    /** Only meaningful for a SPEECH model; the names belong to the provider. */
    val voice: String? = null,
    /** Whether a SPEECH model is handed text with its empty lines taken out. */
    val skipEmptyLines: Boolean? = null,
    /** Only meaningful for an IMAGE model, which is billed per picture rather than per token. */
    val imageCostPerImage: Double? = null,
    /**
     * Whether a video attached to a chat is sent to it; on only where
     * [ChatParameters] declares it. Null leaves it as it is, so a caller
     * written before the switch existed does not turn it off by not knowing it.
     */
    val takesVideo: Boolean? = null,
    /** Whether a sound attached to a chat is sent to it; null leaves it as it is, as [takesVideo]. */
    val takesAudio: Boolean? = null,
    /**
     * The provider it is reached through. Null leaves it where it is, unlike
     * the fields above: a caller written before a model could move would
     * otherwise have nowhere to put it.
     */
    val providerId: Long? = null,
    /**
     * What its pictures must not contain, by default. Sent with the rest, so
     * null clears it; refused on a provider whose type takes none.
     */
    val negativePrompt: String? = null,
)

/** The Quotas and Limits card, which saves its fields together. Null is no limit. */
data class ModelQuotasInput(
    val tokenLimit: Long? = null,
    val resetInterval: ResetInterval = ResetInterval.MONTHLY,
    val requestsPerMinute: Int? = null,
    /** How long one call may take, in minutes; null takes the installation's. Issue #644. */
    val answerLimitMinutes: Int? = null,
)

/**
 * The Throttle card on the model page, which saves its fields together. A null
 * rate inherits the provider's default; a 0 turns that dimension off; a null
 * acceptRetryAfter inherits the provider's choice. Issue #426.
 */
data class ModelThrottleInput(
    val throttleTokensPerSecond: Long? = null,
    val throttleRequestsPerSecond: Double? = null,
    val acceptRetryAfter: Boolean? = null,
)

data class ModelProviderView(
    val id: Long,
    val workspaceId: Long,
    val name: String,
    val type: ProviderType,
    val endpoint: String,
    val authMethod: ProviderAuthMethod,
    val apiVersion: String?,
    val deploymentName: String?,
    val region: String?,
    val tenantId: String?,
    val clientId: String?,
    val scope: String?,
    /**
     * Whether the sweep calls this provider. Off is a provider nobody wants
     * polled - a model server that is only sometimes running - and it is why
     * the status beside it may be "Not checked" indefinitely.
     */
    val checkEnabled: Boolean,
    /** The default throttle this provider's models inherit; null on a rate is none. Issue #426. */
    val throttleTokensPerSecond: Long?,
    val throttleRequestsPerSecond: Double?,
    /** Whether a 429's Retry-After is obeyed by default. Issue #426. */
    val acceptRetryAfter: Boolean,
    /** Which API an Azure OpenAI or OpenAI provider's chats go through; null on OpenAI is automatic, and on every other type there is no choice. */
    val chatApi: ChatApi?,
    /** Whether the model's earlier thinking is sent back to this provider. */
    val sendsReasoning: Boolean,
    /** How a picture edit's mask is drawn; null is its type's. */
    val editMask: EditMask?,
    /** Every tool from the first request, as set; null is off, which [offersAllTools] resolves. */
    val offerAllTools: Boolean?,
    /** Whether it does. */
    val offersAllTools: Boolean,
    /** Whether a loaded tool joins the array at the next turn, as set; null is the type's default. */
    val joinLoadedTools: Boolean?,
    /** Whether it does, the default resolved. */
    val joinsLoadedTools: Boolean,
    /** Whether its models draw with a negative prompt; see [ProviderType.takesNegativePrompt]. */
    val takesNegativePrompt: Boolean,
    /** The most tools one request carries, as set; null is the type's, which [toolCap] resolves. */
    val maxTools: Int?,
    /** How many it is, the default resolved. */
    val toolCap: Int,
    val status: ProviderStatus,
    val lastCheckMessage: String?,
    /** ISO-8601, as `WorkspaceConnectionView` reports its own. */
    val lastCheckedAt: String?,
    /** Whether the provider holds a copy of its own. False for one reading a variable. */
    val secretSet: Boolean,
    /** The workspace secret it reads instead, or null when it keeps its own copy. */
    val secretVariableId: Long?,
    /** What that variable is called, and which catalog holds it. */
    val secretVariableName: String?,
    val secretVariableCatalog: String?,
    /**
     * A reference pointing at nothing.
     *
     * Should not happen - a variable a provider reads cannot be deleted - but a
     * restore, a workspace removed out from under it or a hand-edited database
     * can each produce one, and a provider that cannot say why it has no key is
     * precisely the failure this design exists to avoid. So it is reported here
     * as well as in the check's own words.
     */
    val secretVariableMissing: Boolean,
) {
    constructor(provider: ModelProvider, held: HeldSecret? = null) : this(
        id = requireNotNull(provider.id),
        workspaceId = provider.workspaceId,
        name = provider.name,
        type = provider.type,
        endpoint = provider.endpoint,
        authMethod = provider.authMethod,
        apiVersion = provider.apiVersion,
        deploymentName = provider.deploymentName,
        region = provider.region,
        tenantId = provider.tenantId,
        clientId = provider.clientId,
        scope = provider.scope,
        checkEnabled = provider.checkEnabled,
        throttleTokensPerSecond = provider.throttleTokensPerSecond,
        throttleRequestsPerSecond = provider.throttleRequestsPerSecond,
        acceptRetryAfter = provider.acceptRetryAfter,
        chatApi = when (provider.type) {
            ProviderType.AZURE_OPENAI -> provider.chatApi ?: ChatApi.RESPONSES
            // Null is "whichever the request needs"; the page says so.
            ProviderType.OPENAI -> provider.chatApi
            else -> null
        },
        sendsReasoning = provider.sendsReasoning,
        editMask = provider.editMask,
        offerAllTools = provider.offerAllTools,
        offersAllTools = provider.offersAllTools(),
        joinLoadedTools = provider.joinLoadedTools,
        joinsLoadedTools = provider.joinsLoadedTools(),
        takesNegativePrompt = provider.type.takesNegativePrompt,
        maxTools = provider.maxTools,
        toolCap = provider.toolCap(),
        status = provider.status,
        lastCheckMessage = provider.lastCheckMessage,
        lastCheckedAt = provider.lastCheckedAt?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
        secretSet = !provider.secret.isNullOrBlank(),
        secretVariableId = provider.secretVariableId,
        secretVariableName = held?.name,
        secretVariableCatalog = held?.catalog,
        secretVariableMissing = provider.secretVariableId != null && held == null,
    )
}

data class LlmModelView(
    val id: Long,
    val providerId: Long,
    val workspaceId: Long,
    val providerName: String,
    val name: String,
    val modelId: String,
    val kind: ModelKind,
    val contextWindow: Int?,
    val maxOutput: Int?,
    val parallelToolCalls: Boolean?,
    /** How hard a reasoning model thinks; null sends nothing. */
    val reasoningEffort: String?,
    /** The levels listed on its page, least first; empty where nobody listed any. Issue #149. */
    val reasoningLevels: List<String> = emptyList(),
    /** The levels it can be asked for: the listed ones, else its provider's own. Empty where it takes none. */
    val reasoningEfforts: List<String> = emptyList(),
    val temperature: Double?,
    val topP: Double?,
    val topK: Int?,
    val minP: Double?,
    val repeatPenalty: Double?,
    val enabled: Boolean,
    val tokenLimit: Long?,
    val resetInterval: ResetInterval,
    val requestsPerMinute: Int?,
    /** This model's own throttle; null on a rate inherits the provider, 0 turns it off. Issue #426. */
    val throttleTokensPerSecond: Long?,
    val throttleRequestsPerSecond: Double?,
    /** Whether it obeys a 429's Retry-After; null inherits the provider. Issue #426. */
    val acceptRetryAfter: Boolean?,
    /** How long one call may take, in minutes; null takes the installation's. Issue #644. */
    val answerLimitMinutes: Int?,
    val inputCostPerMillion: Double?,
    val outputCostPerMillion: Double?,
    val cachedInputCostPerMillion: Double?,
    /** What writing input into the cache costs, per million; null charges it at the input price. */
    val cacheWriteCostPerMillion: Double?,
    /** Which voice a SPEECH model reads in; null sends none. */
    val voice: String?,
    /** Whether a SPEECH model is handed text with its empty lines taken out. */
    val skipEmptyLines: Boolean,
    /** What one picture costs on an IMAGE model; null is not recorded, which is not free. */
    val imageCostPerImage: Double?,
    /** Whether a video attached to a chat is sent to it. See [LlmModel.takesVideo]. */
    val takesVideo: Boolean = false,
    /** Whether a sound attached to a chat is sent to it. See [LlmModel.takesAudio]. */
    val takesAudio: Boolean = false,
    /** What its pictures must not contain, by default; null is none. See [LlmModel.negativePrompt]. */
    val negativePrompt: String? = null,
    /** Whether its provider draws with a negative prompt, so whether one is offered at all. */
    val takesNegativePrompt: Boolean = false,
) {
    constructor(model: LlmModel, provider: ModelProvider) : this(
        id = requireNotNull(model.id),
        providerId = model.providerId,
        workspaceId = provider.workspaceId,
        providerName = provider.name,
        name = model.name,
        modelId = model.modelId,
        kind = model.kind,
        contextWindow = model.contextWindow,
        maxOutput = model.maxOutput,
        parallelToolCalls = model.parallelToolCalls,
        reasoningEffort = model.reasoningEffort,
        reasoningLevels = model.reasoningLevels,
        reasoningEfforts = ChatParameters.efforts(provider, model),
        temperature = model.temperature,
        topP = model.topP,
        topK = model.topK,
        minP = model.minP,
        repeatPenalty = model.repeatPenalty,
        enabled = model.enabled,
        tokenLimit = model.tokenLimit,
        resetInterval = model.resetInterval,
        requestsPerMinute = model.requestsPerMinute,
        throttleTokensPerSecond = model.throttleTokensPerSecond,
        throttleRequestsPerSecond = model.throttleRequestsPerSecond,
        acceptRetryAfter = model.acceptRetryAfter,
        answerLimitMinutes = model.answerLimitMinutes,
        inputCostPerMillion = model.inputCostPerMillion?.toDouble(),
        outputCostPerMillion = model.outputCostPerMillion?.toDouble(),
        cachedInputCostPerMillion = model.cachedInputCostPerMillion?.toDouble(),
        cacheWriteCostPerMillion = model.cacheWriteCostPerMillion?.toDouble(),
        voice = model.voice,
        skipEmptyLines = model.skipEmptyLines,
        imageCostPerImage = model.imageCostPerImage?.toDouble(),
        takesVideo = model.takesVideo,
        takesAudio = model.takesAudio,
        negativePrompt = model.negativePrompt,
        takesNegativePrompt = provider.type.takesNegativePrompt,
    )
}

/**
 * A model the provider says it can run.
 *
 * [added] rather than filtering the ones already in the catalogue out: a picker
 * that silently drops them looks like the provider stopped offering them.
 */
data class DiscoveredModelView(
    val modelId: String,
    val added: Boolean,
    /** The context the provider runs it with, where its listing said; the form fills Context Window with it. */
    val contextWindow: Int? = null,
    /** A llama.cpp server's own model: free per token, so the form fills the prices with nothing. */
    val selfHosted: Boolean = false,
    /** The most it writes in one answer, where its listing said - Anthropic's `max_tokens`. */
    val maxOutput: Int? = null,
)

/** One day of the chart. */
data class ModelUsageDayView(
    val day: LocalDate,
    val requests: Int,
    val tokens: Long,
)

data class ModelUsageView(
    val modelId: Long,
    val days: Int,
    val from: LocalDate,
    val to: LocalDate,
    val requests: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    /** Of [inputTokens], how many the provider served from its prompt cache. */
    val cachedInputTokens: Long,
    val totalTokens: Long,
    val averageLatencyMillis: Double,
    /** Null when the model carries no prices to work it out from. */
    val costEstimate: BigDecimal?,
    /** Fractions against the window before this one; null when there was none. */
    val requestsChange: Double?,
    val tokensChange: Double?,
    val latencyChange: Double?,
    /** Only the days something happened on, so an untouched model has none. */
    val series: List<ModelUsageDayView>,
    /** Where the quota is counting from, which follows the reset interval. */
    val periodStart: LocalDate,
    val periodTokens: Long,
) {
    /**
     * True when nothing has been recorded, which the screen says rather than
     * showing zeros as a result. Asked of the totals rather than the series:
     * the series has an entry per day whether or not anything happened on it.
     */
    val empty: Boolean get() = requests == 0 && totalTokens == 0L
}

/** A sampling value inside its range, or refused in words. Issue #533. */
internal fun sampled(value: Double?, called: String, lowest: Double, highest: Double): Double? =
    value?.also { require(it in lowest..highest) { "The $called has to be between $lowest and $highest." } }
