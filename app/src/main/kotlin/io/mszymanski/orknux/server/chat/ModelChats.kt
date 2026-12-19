package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.sharing.WorkspaceSharing
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * A chat on a model: `chat_session.model_id` set, `agent_id` null, and nobody
 * else answering. What a person who picks a model rather than an agent is
 * talking to.
 *
 * ## Why it answers as an agent nobody saved
 *
 * It used to be a saved one - V756's plain agent, made per model the first
 * time it was picked, with every built-in hidden - because a chat's turn is the
 * agent loop and the loop wants an agent. That put a row on the Agents list
 * for every model anybody had talked to, which nobody made and nobody could
 * tell apart from their own; V765 turned those chats into chats on the model
 * and deleted the rows.
 *
 * What is kept is the loop. The turn still runs through [AgentConversation] -
 * a session that records it, a message written mid-turn read between rounds,
 * the inbox and the wake-up, compaction, a goal - as the same bare agent, now
 * made here for each turn and never saved: [Agent.plainModel] set, which
 * offers it no tool at all, lends it nothing and briefs it with nothing. Its
 * id is null, which is what keys its session's frame apart from any agent's
 * (see [io.mszymanski.orknux.server.llm.SessionFrames]), and its model is the
 * other half of that key, so moving a chat to another model makes the frame
 * again. Its stamp is fixed, so the frame is otherwise kept from turn to turn.
 *
 * Its name is the model's: that is what a session line, a report or a rating
 * says answered.
 */
@Component
class ModelChats(
    private val models: ModelService,
    private val sharing: WorkspaceSharing,
    /** Lazily: the built-ins reach the orknux_* tools, which reach the chats. */
    private val builtIns: ObjectProvider<BuiltInTools>,
) {

    /**
     * The model a chat in [workspaceId] may be put on: one of its own, or one
     * on a provider another workspace lends it, and one that answers
     * questions - the rule an agent's model is held to.
     *
     * @throws ChatModelUnreachableException for one that is gone or not this workspace's to use.
     * @throws ChatModelNotChatException for one that does not chat.
     */
    fun usable(workspaceId: Long, modelId: Long): LlmModelView {
        val model = models.model(modelId)
            ?.takeIf { it.workspaceId == workspaceId || sharing.providerLentTo(workspaceId, it.providerId) }
            ?: throw ChatModelUnreachableException(modelId)
        if (model.kind != ModelKind.CHAT) throw ChatModelNotChatException(model.name)
        return model
    }

    /**
     * The agent a chat on [modelId] answers as, for one turn. Given nothing:
     * every built-in and every orknux_* tool hidden, no grants, no asking for
     * more, no ceiling - and [Agent.plainModel], which keeps what a session or
     * a chat would lend it away as well.
     */
    fun agentFor(workspaceId: Long, modelId: Long): Agent = Agent(
        workspaceId = workspaceId,
        name = models.model(modelId)?.name ?: FALLBACK_NAME,
        type = AgentType.LLM,
        modelId = modelId,
        // The bot, as a fresh agent's.
        icon = "bot",
        hiddenTools = (BuiltInTools.GRANTED + builtIns.getObject().orknuxNames()).distinct().toMutableList(),
        orknuxAccess = false,
        mayAskForTools = false,
        maxTools = null,
        plainModel = true,
        // Fixed, so a session's frame is kept from one turn to the next; see the class.
        lastModifiedAt = STAMP,
    )

    /** Whether [chat] is answered by its model alone. */
    fun onModel(chat: ChatSession): Boolean =
        chat.agentId == null && chat.answeredBy == null && chat.modelId != null

    companion object {
        /** What it is called once the model it named is gone. */
        const val FALLBACK_NAME = "model"

        private val STAMP: OffsetDateTime = OffsetDateTime.of(2000, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
    }
}
