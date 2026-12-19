package io.mszymanski.orknux.server.model

import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentView
import io.mszymanski.orknux.server.chat.ChatSessionView
import io.mszymanski.orknux.server.groupchat.GroupChatMemberView
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.AssigneeView
import org.springframework.graphql.data.method.annotation.BatchMapping
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional

/**
 * Which kind of provider a model is served by, read for many models at once.
 *
 * What an interface draws as an agent's face where the agent has no picture of
 * its own: the vendor's mark says more about who is answering than one chip
 * drawn beside every agent alike. Two selects for any number of models.
 */
@Component
class ProviderTypes(
    private val models: LlmModelRepository,
    private val providers: ModelProviderRepository,
) {
    @Transactional(readOnly = true)
    fun ofModels(modelIds: Collection<Long?>): Map<Long, ProviderType> {
        val wanted = modelIds.filterNotNull().distinct()
        if (wanted.isEmpty()) return emptyMap()
        val providerOf = models.findAllById(wanted).associate { requireNotNull(it.id) to it.providerId }
        return ofProviders(providerOf.values).let { types ->
            providerOf.mapNotNull { (model, provider) -> types[provider]?.let { model to it } }.toMap()
        }
    }

    @Transactional(readOnly = true)
    fun ofProviders(providerIds: Collection<Long>): Map<Long, ProviderType> {
        val wanted = providerIds.distinct()
        if (wanted.isEmpty()) return emptyMap()
        return providers.findAllById(wanted).associate { requireNotNull(it.id) to it.type }
    }
}

/**
 * `providerType` on everything an interface draws an agent's face for: an
 * agent, a model, a chat, a group chat's member - and a member's own `icon`,
 * which wins over the provider's mark where one was chosen. Each is batched, so a list of
 * forty agents costs two selects rather than eighty. The parents were checked
 * for access by whatever returned them; this says nothing they did not.
 */
@Controller
class ProviderTypeAPI(
    private val types: ProviderTypes,
    private val agents: AgentRepository,
) {
    @BatchMapping(typeName = "Agent", field = "providerType")
    fun agentProviderTypes(listed: List<AgentView>): Map<AgentView, ProviderType> {
        val held = types.ofModels(listed.map { it.modelId })
        return known(listed) { agent -> agent.modelId?.let { held[it] } }
    }

    @BatchMapping(typeName = "Model", field = "providerType")
    fun modelProviderTypes(listed: List<LlmModelView>): Map<LlmModelView, ProviderType> {
        val held = types.ofProviders(listed.map { it.providerId })
        return known(listed) { held[it.providerId] }
    }

    @BatchMapping(typeName = "ChatSession", field = "providerType")
    fun chatProviderTypes(listed: List<ChatSessionView>): Map<ChatSessionView, ProviderType> {
        val held = types.ofModels(listed.map { it.modelId })
        return known(listed) { chat -> chat.modelId?.let { held[it] } }
    }

    @BatchMapping(typeName = "GroupChatMember", field = "providerType")
    @Transactional(readOnly = true)
    fun memberProviderTypes(listed: List<GroupChatMemberView>): Map<GroupChatMemberView, ProviderType> {
        val agentIds = listed.mapNotNull { it.agentId }.distinct()
        val modelOf = if (agentIds.isEmpty()) emptyMap() else agents.findAllById(agentIds).associate { requireNotNull(it.id) to it.modelId }
        val held = types.ofModels(modelOf.values)
        return known(listed) { member -> member.agentId?.let { modelOf[it] }?.let { held[it] } }
    }

    @BatchMapping(typeName = "GroupChatMember", field = "icon")
    @Transactional(readOnly = true)
    fun memberIcons(listed: List<GroupChatMemberView>): Map<GroupChatMemberView, String> {
        val agentIds = listed.mapNotNull { it.agentId }.distinct()
        val iconOf = if (agentIds.isEmpty()) emptyMap() else agents.findAllById(agentIds).associate { requireNotNull(it.id) to it.icon }
        return known(listed) { member -> member.agentId?.let { iconOf[it] }?.takeIf { it.isNotBlank() } }
    }

    /*
     * An issue's assignee and the people and agents its pickers list, so the
     * tracker draws an agent - assigned, commenting, in the history - with the
     * same face a chat does. An agent, or a model assigned directly; a person keeps their initials.
     */
    @BatchMapping(typeName = "Assignee", field = "providerType")
    @Transactional(readOnly = true)
    fun assigneeProviderTypes(listed: List<AssigneeView>): Map<AssigneeView, ProviderType> {
        val modelOf = agentsOf(listed).associate { requireNotNull(it.id) to it.modelId }
        // A model assigned directly is its own answer: its id is the model's.
        val direct = listed.filter { it.kind == AssigneeKind.MODEL }.mapNotNull { it.id.toLongOrNull() }
        val held = types.ofModels(modelOf.values + direct)
        return known(listed) { one ->
            when (one.kind) {
                AssigneeKind.MODEL -> one.id.toLongOrNull()?.let { held[it] }
                else -> agentIdOf(one)?.let { modelOf[it] }?.let { held[it] }
            }
        }
    }

    @BatchMapping(typeName = "Assignee", field = "icon")
    @Transactional(readOnly = true)
    fun assigneeIcons(listed: List<AssigneeView>): Map<AssigneeView, String> {
        val iconOf = agentsOf(listed).associate { requireNotNull(it.id) to it.icon }
        return known(listed) { one -> agentIdOf(one)?.let { iconOf[it] }?.takeIf { it.isNotBlank() } }
    }

    private fun agentIdOf(one: AssigneeView): Long? = one.id.takeIf { one.kind == AssigneeKind.AGENT }?.toLongOrNull()

    private fun agentsOf(listed: List<AssigneeView>) =
        listed.mapNotNull(::agentIdOf).distinct().let { ids -> if (ids.isEmpty()) emptyList() else agents.findAllById(ids) }

    /** Only what is known: a batch may not answer null in a list, and a key left out of a map reads as null. */
    private fun <K, V : Any> known(listed: List<K>, of: (K) -> V?): Map<K, V> =
        buildMap { listed.forEach { key -> of(key)?.let { put(key, it) } } }
}
