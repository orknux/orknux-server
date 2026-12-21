package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * An agent speaking in its group chat *while its turn goes on*: the one-line "on it" that says what it took on and
 * whether it is working at it here or in a task, and later a piece of progress or a blocker.
 *
 * Until this a turn said nothing in the channel until it ended - the page drew "is working" for the whole of it,
 * however long that was, and a person who had handed it a job could not tell it from an agent that never heard.
 * What is said here is a reply quoting the message the turn is answering, so a request, its acknowledgement, its
 * progress and its answer are one thread on that message, which a second member sees while the work is still
 * running and finds again after a reload.
 *
 * **Only in a group chat, only mid-turn.** Offered where the session is a group agent's own, as [GroupChatReactTools]
 * is, and refused once the turn is over: the turn's final answer is its last word, and a late call cannot post after it.
 * Which channel, and which message, are the turn's - never arguments, so an agent cannot speak in a channel it is not
 * answering in or hang its words on another message.
 *
 * A row on the agent's Tools list like every built-in, at Offer ([BuiltInTools.STARTS_OFFERED]), so no migration marks it.
 */
@Service
class GroupChatSayTools(
    private val chats: GroupChats,
    private val sessions: LlmSessionRepository,
    @param:Lazy private val answering: GroupChatAgents,
    private val mapper: ObjectMapper,
) {

    fun handles(name: String): Boolean = name == SAY

    /** Where it is granted and the session is this agent's in a group chat. */
    fun offered(agent: Agent, session: Long?): Boolean =
        BuiltInTools.granted(agent, SAY) && session != null && groupOf(agent, session) != null

    private fun groupOf(agent: Agent, session: Long): Long? {
        val held = sessions.findByIdOrNull(session) ?: return null
        val (groupId, agentId) = chats.agentSessionOf(held.workspaceId, held.sessionKey) ?: return null
        return groupId.takeIf { agentId == agent.id }
    }

    fun run(agent: Agent, arguments: String, session: Long?): String {
        val groupId = session?.let { groupOf(agent, it) } ?: return refused("chat_say works only in a group chat, during a turn there")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
        val text = args?.path(MESSAGE)?.takeIf { it.isString }?.stringValue()?.trim().orEmpty()
        if (text.isEmpty()) return refused("Say something: message is what to post")
        if (chats.membersOf(groupId).none { it.agentId == agent.id }) return refused("You are no longer in this group chat")
        val said = answering.say(groupId, agent, text) ?: return refused("Your turn in this group chat is over: what you write now is your answer")
        return mapper.writeValueAsString(
            linkedMapOf(
                "posted" to said.index,
                "inReplyTo" to said.quote?.index,
                "note" to "Shown in the channel as a reply to the message you are answering. Carry on with the work; your final answer goes in the same thread.",
            ),
        )
    }

    private fun refused(why: String): String = mapper.writeValueAsString(mapOf("error" to why))

    companion object {
        const val SAY = "chat_say"
        private const val MESSAGE = "message"

        val SPEC = ToolSpec(
            name = SAY,
            description = "Says something in this group chat now, before your turn ends, as a reply to the message you are answering. " +
                "Use it first when the request is work that will not be finished in this turn - one line saying what you took on and " +
                "whether you do it yourself here or in a task (with its link) - and again for a real piece of progress or a blocker. " +
                "Your final answer is posted by itself, in the same thread; do not repeat it here.",
            parameters = listOf(
                ToolParameterSpec(name = MESSAGE, description = "What to say, in a line or two; Markdown is rendered and @name mentions work.", required = true),
            ),
        )
    }
}
