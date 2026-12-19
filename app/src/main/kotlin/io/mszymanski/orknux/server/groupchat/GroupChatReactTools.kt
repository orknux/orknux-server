package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * An agent reacting to a message in its group chat, as a person does from the
 * page: an emoji under the message rather than a line saying "ok".
 *
 * A channel of people and agents filled up with acknowledgements - "Done.",
 * "Thanks!", "Noted." - each a message everybody's unread count went up by and
 * every other agent read as something said. A thumb under the message says
 * the same and is read by nobody as a turn.
 *
 * **Only in a group chat.** Offered where the turn's session is a group
 * agent's own - the key [GroupChatAgents] writes - and nowhere else, since a
 * chat with one person has nobody to show an emoji to; a call that arrives
 * from anywhere else is answered with why not. Which group chat it reacts in
 * is the session's, never an argument: an agent cannot put a reaction in a
 * channel it is not answering in.
 *
 * A row on the agent's Tools list like every built-in, at Offer
 * ([BuiltInTools.STARTS_OFFERED]), so no migration marks it.
 */
@Service
class GroupChatReactTools(
    private val chats: GroupChats,
    private val sessions: LlmSessionRepository,
    private val hub: GroupChatHub,
    private val mapper: ObjectMapper,
) {

    fun handles(name: String): Boolean = name == REACT

    /** Where it is granted and the session is this agent's in a group chat. */
    fun offered(agent: Agent, session: Long?): Boolean =
        BuiltInTools.granted(agent, REACT) && session != null && groupOf(agent, session) != null

    /** The group chat [session] is [agent]'s own session in, or null where it is not one. */
    private fun groupOf(agent: Agent, session: Long): Long? {
        val held = sessions.findByIdOrNull(session) ?: return null
        val (groupId, agentId) = chats.agentSessionOf(held.workspaceId, held.sessionKey) ?: return null
        return groupId.takeIf { agentId == agent.id }
    }

    fun run(agent: Agent, arguments: String, session: Long?): String {
        val groupId = session?.let { groupOf(agent, it) } ?: return refused("chat_react works only in a group chat, on its messages")
        val group = chats.group(groupId) ?: return refused("This group chat no longer exists")
        val member = chats.membersOf(groupId).firstOrNull { it.agentId == agent.id } ?: return refused("You are no longer in this group chat")
        val args = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()
        val emoji = args?.path(EMOJI)?.takeIf { it.isString }?.stringValue().orEmpty()
        val remove = args?.path(REMOVE)?.let { (it.isBoolean && it.booleanValue()) || (it.isString && it.stringValue().trim() == "true") } ?: false
        val thread = chats.thread(group)
        val index = numberOf(args?.path(MESSAGE))
            ?: thread.lastOrNull { it.agentId != agent.id }?.index
            ?: return refused("There is no message here to react to")
        val message = thread.getOrNull(index) ?: return refused("There is no message #$index in this group chat; the numbers are those before each line")
        return try {
            val changed = chats.react(group, member, index, emoji, on = !remove)
            changed?.let { hub.post(groupId, "reaction", GroupChatReactionFrame.of(it, !remove)) }
            val said = GroupChats.emojiOf(emoji)
            mapper.writeValueAsString(
                linkedMapOf(
                    (if (remove) "removed" else "reacted") to said,
                    "message" to index,
                    "by" to message.authorName,
                    "note" to when {
                        changed != null -> if (remove) "Taken back." else "Shown under the message. Nothing more needs saying for it: answer PASS unless you have something to add."
                        remove -> "You had not reacted with $said to it."
                        else -> "You had already reacted with $said to it."
                    },
                ),
            )
        } catch (refusal: GroupChatReactionInvalidException) {
            refused(refusal.message ?: "A reaction is one emoji")
        } catch (refusal: GroupChatMessageNotFoundException) {
            refused(refusal.message ?: "There is no such message")
        }
    }

    /** A message's number as a model writes it: 12, "12" or "#12". */
    private fun numberOf(node: JsonNode?): Int? = when {
        node == null || node.isMissingNode || node.isNull -> null
        node.isNumber -> node.intValue()
        node.isString -> node.stringValue().trim().removePrefix("#").toIntOrNull()
        else -> null
    }

    private fun refused(why: String): String = mapper.writeValueAsString(mapOf("error" to why))

    companion object {
        const val REACT = "chat_react"
        private const val EMOJI = "emoji"
        private const val MESSAGE = "message"
        private const val REMOVE = "remove"

        val SPEC = ToolSpec(
            name = REACT,
            description = "Reacts to a message in this group chat with an emoji, shown under it as people's reactions are. " +
                "Prefer it to writing a message that only acknowledges - \"ok\", \"thanks\", \"done\", \"on it\", \"agreed\": " +
                "react with 👍, ✅, 🙏 or 👀 instead, then answer PASS unless you have something more to say. " +
                "Each message reaches you numbered (#12); leave the number out to react to the latest message somebody else wrote.",
            parameters = listOf(
                ToolParameterSpec(name = EMOJI, description = "One emoji, such as 👍, ✅, ❤️, 🎉, 👀 or 🙏.", required = true),
                ToolParameterSpec(
                    name = MESSAGE,
                    description = "The message's number, as written before it (#12 is 12). Left out, the latest message somebody else wrote.",
                    required = false,
                    schema = mapOf("type" to "integer"),
                ),
                ToolParameterSpec(
                    name = REMOVE,
                    description = "True to take your own reaction back instead.",
                    required = false,
                    schema = mapOf("type" to "boolean"),
                ),
            ),
        )
    }
}
