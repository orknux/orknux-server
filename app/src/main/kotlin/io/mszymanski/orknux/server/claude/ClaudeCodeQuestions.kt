package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ChatClaudeCodeNotConnectedException
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.interaction.InteractionHandler
import io.mszymanski.orknux.server.interaction.InteractionOption
import io.mszymanski.orknux.server.interaction.InteractionOptions
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestNotFoundException
import io.mszymanski.orknux.server.interaction.Interactions
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service

/** A question as the plugin's `ask` tool posts it: the options each a label and a line on what it means. */
data class ClaudeCodeQuestion(
    val question: String,
    val options: List<Pair<String, String?>>,
    val multiple: Boolean,
    /** Whether the person may answer in their own words as well. */
    val allowsOther: Boolean,
)

/**
 * A question the person's Claude Code puts to them in a My Claude Code chat,
 * with the answers it can think of: drawn as the card an agent's `ask_person`
 * question is - the same [InteractionRequest], in the chat's session, so the
 * same card - rather than as "a) b) c), answer with a letter" in a reply.
 *
 * The answer goes back to Claude Code the way the person's messages do
 * ([ClaudeCodeChats.answerQuestion]), as a message saying which question it
 * answers. Nothing waits for it on this side or in the plugin: the tool that
 * asked has returned long before, because a person may answer in a minute or
 * tomorrow, and a tool call held open that long would hold Claude's whole turn
 * and every other message the person wrote meanwhile.
 *
 * Only the person whose chat it is can answer: the card is in their chat, and
 * the answer is said to their Claude Code as their words.
 */
@Service
class ClaudeCodeQuestions(
    private val interactions: ObjectProvider<Interactions>,
    private val chats: ChatSessionRepository,
    /** Both reached when used: a handler is built with [Interactions], and these sit on the far side of beans that reach it. */
    private val services: ObjectProvider<ChatService>,
    private val bridges: ObjectProvider<ClaudeCodeChats>,
) : InteractionHandler {

    private val service get() = services.getObject()
    private val bridge get() = bridges.getObject()

    override val kind: String = KIND

    /** Closed without an answer, Claude Code is told so - see [dismissed]. */
    override val dismissible: Boolean = true

    /**
     * Puts [question] in the chat [place] of [user]'s, and answers its id; null
     * where [place] is not one of their My Claude Code chats - a Slack thread,
     * a page's assistant, somebody else's chat - where no card can be drawn, so
     * the plugin asks in a reply instead.
     */
    fun ask(user: String, place: String, question: ClaudeCodeQuestion): Long? {
        val chatId = place.toLongOrNull() ?: return null
        val chat = chats.findById(chatId).orElse(null) ?: return null
        if (chat.userId != user || !bridge.isClaudeCode(chat)) return null
        val session = service.questionSession(chatId) ?: return null
        val asked = interactions.getObject().ask(
            workspaceId = chat.workspaceId,
            llmSessionId = session,
            kind = KIND,
            subjectId = chatId,
            askedBy = ASKED_BY,
            question = question.question,
            options = question.options.mapIndexed { at, (label, description) -> InteractionOption((at + 1).toString(), label, null, description) },
            multiple = question.multiple,
            allowsText = question.allowsOther,
        )
        bridge.questionAsked(user, chatId, session)
        return asked.id
    }

    override fun answered(request: InteractionRequest, option: String, by: String): String =
        answered(request, listOf(option), null, by)

    override fun answered(request: InteractionRequest, options: List<String>, text: String?, by: String): String {
        val labels = InteractionOptions.decode(request.options).associate { it.id to it.label }
        val chosen = options.mapNotNull { labels[it] }
        val said = buildString {
            append("Answer to your question \"").append(request.question).append("\" (question_id ").append(request.id).append("): ")
            append(chosen.joinToString(", ") { "\"$it\"" })
            if (text != null) {
                if (chosen.isNotEmpty()) append(", and wrote: ") else append("in their own words: ")
                append("\"").append(text).append("\"")
            }
        }
        send(request, said, by)
        return (chosen + listOfNotNull(text?.let { "\"$it\"" })).joinToString(", ")
    }

    override fun dismissed(request: InteractionRequest, by: String): String {
        send(
            request,
            "The person dismissed your question \"${request.question}\" (question_id ${request.id}) without answering it. " +
                "Do not ask it again; carry on without the answer where you can.",
            by,
        )
        return "Dismissed"
    }

    /** [said] to the Claude Code of the chat [request] was asked in, by its person only; refused in words where none is connected. */
    private fun send(request: InteractionRequest, said: String, by: String) {
        val id = requireNotNull(request.id)
        val chat = request.subjectId?.let { chats.findById(it).orElse(null) }
            ?.takeIf { it.userId == by } ?: throw InteractionRequestNotFoundException(id)
        if (!bridge.answerQuestion(chat, id, said)) throw ChatClaudeCodeNotConnectedException()
    }

    companion object {
        const val KIND = "claude.question"

        /** Who the card says is asking. */
        const val ASKED_BY = "Claude Code"

        /** Two, or it is not a choice; eight, or it is not a menu anybody reads - as for an agent's question. */
        const val FEWEST_OPTIONS = 2
        const val MOST_OPTIONS = 8
    }
}
