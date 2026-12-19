package io.mszymanski.orknux.server.model

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderListed
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.OfferedModel
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.transaction.support.TransactionTemplate

/**
 * Fills a model's context window and max output from its provider's own
 * models list, for the providers whose list says them per model: Anthropic's
 * Models API (`max_input_tokens`, `max_tokens`) and Google's model list
 * (`inputTokenLimit`, `outputTokenLimit`). That is the provider's data about
 * its own models, not a price list; prices are typed by hand and nothing here
 * touches them.
 *
 * **Only what is empty.** A limit somebody typed is never written over.
 *
 * **When.** A provider's models listed by a person - Test Connection, the Add
 * Model dialog's discovery - and never by the check sweep, so a limit somebody
 * cleared stays cleared until they list again.
 *
 * Every fill that changed something is in the workspace's audit log, worded
 * "Model X context window and max output filled from Anthropic's model list".
 */
@Service
class ModelLimitFill(
    private val models: LlmModelRepository,
    private val providers: ModelProviderRepository,
    private val audit: WorkspaceAuditRecorder,
    transactions: PlatformTransactionManager,
) {
    private val writing = TransactionTemplate(transactions).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /** A provider's models were listed: each of its models is filled, with what the listing said of it. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun onListed(event: ModelProviderListed) {
        if (event.swept || event.details.isEmpty()) return
        for (model in models.findByProviderId(event.providerId)) {
            val id = model.id ?: continue
            val offered = event.details[model.modelId] ?: continue
            runCatching { fill(id, offered) }
                .onFailure { log.warn("Could not fill the limits of model {}", model.name, it) }
        }
    }

    /** Fills one model's empty limits and records it; answers the fields changed, empty for none. */
    fun fill(modelId: Long, offered: OfferedModel): List<String> =
        writing.execute {
            val model = models.findByIdOrNull(modelId) ?: return@execute emptyList()
            val provider = providers.findByIdOrNull(model.providerId) ?: return@execute emptyList()
            if (provider.type !in LIMITS_LISTED) return@execute emptyList()
            val changed = mutableListOf<String>()
            offered.contextWindow?.let { if (model.contextWindow == null) { model.contextWindow = it; changed += "context window" } }
            offered.maxOutput?.let { if (model.maxOutput == null) { model.maxOutput = it; changed += "max output" } }
            if (changed.isNotEmpty()) {
                record(provider, "Model ${model.name} ${changed.joinToString(" and ")} filled from ${sourceOf(provider)}")
            }
            changed
        } ?: emptyList()

    private fun sourceOf(provider: ModelProvider): String =
        if (provider.type == ProviderType.GEMINI) "Google's model list" else "Anthropic's model list"

    /** Under whoever asked - a person, or an agent through the orknux_* tools - and under Orknux where nobody did. */
    private fun record(provider: ModelProvider, message: String) {
        runCatching { audit.record(provider.workspaceId, WorkspaceAuditCategory.MODEL, message) }
            .getOrElse { audit.recordAutomated(provider.workspaceId, WorkspaceAuditCategory.MODEL, message, "Orknux") }
    }

    private companion object {
        val log = LoggerFactory.getLogger(ModelLimitFill::class.java)

        /** The providers whose own listing says each model's context window and max output. */
        val LIMITS_LISTED = setOf(ProviderType.ANTHROPIC, ProviderType.GEMINI)
    }
}
