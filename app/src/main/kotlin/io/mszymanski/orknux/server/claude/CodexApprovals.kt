package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ChatCodexNotConnectedException
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.interaction.InteractionAnswerInvalidException
import io.mszymanski.orknux.server.interaction.InteractionHandler
import io.mszymanski.orknux.server.interaction.InteractionItem
import io.mszymanski.orknux.server.interaction.InteractionOption
import io.mszymanski.orknux.server.interaction.InteractionRequest
import io.mszymanski.orknux.server.interaction.InteractionRequestNotFoundException
import io.mszymanski.orknux.server.interaction.Interactions
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Service

/** What Codex wants to do and may not without a person's word, as the bridge posts it. */
data class CodexApproval(
    /** The question in one line: "Codex wants to run a command". */
    val question: String,
    /** The command, or the files a change touches. */
    val subject: String?,
    /** Where it would happen, and why Codex says it needs to. */
    val detail: String?,
    /** A rule the bridge suggests for commands like this one; null where a rule makes no sense, and none is offered. */
    val rule: String?,
)

/**
 * An approval the person's Codex wants, as a card in the chat: Allow, Allow in
 * this chat, Always allow commands like this, Refuse.
 *
 * The answer goes back to the Codex that asked, on the person's computer. A
 * rule is theirs to keep there: this server passes on the words the person
 * confirmed and stores nothing it could loosen later.
 */
@Service
class CodexApprovals(
    private val interactions: ObjectProvider<Interactions>,
    private val chats: ChatSessionRepository,
    /** Both reached when used: a handler is built with [Interactions], and these sit on the far side of beans that reach it. */
    private val services: ObjectProvider<ChatService>,
    private val bridges: ObjectProvider<CodexChats>,
) : InteractionHandler {

    override val kind: String = KIND

    /** Puts [approval] in the chat [place] of [user]'s and answers its id; null where it is not one of their My GPT chats. */
    fun ask(user: String, place: String, approval: CodexApproval): Long? {
        val chatId = place.toLongOrNull() ?: return null
        val chat = chats.findById(chatId).orElse(null) ?: return null
        val bridge = bridges.getObject()
        if (chat.userId != user || !bridge.answers(chat)) return null
        val session = services.getObject().questionSession(chatId) ?: return null
        val asked = interactions.getObject().ask(
            workspaceId = chat.workspaceId,
            llmSessionId = session,
            kind = KIND,
            subjectId = chatId,
            askedBy = ASKED_BY,
            question = approval.question,
            options = listOfNotNull(
                InteractionOption(ALLOW, "Allow", "primary"),
                InteractionOption(ALLOW_IN_CHAT, "Allow in this chat", null),
                // The rule offered is the option's description, for the card to put in a field the person can change.
                approval.rule?.let { InteractionOption(ALLOW_ALWAYS, "Always allow commands like this", null, it) },
                InteractionOption(REFUSE, "Refuse", null),
            ),
            items = listOfNotNull(approval.subject?.let { InteractionItem(it, null, approval.detail) }),
            allowsText = approval.rule != null,
        )
        val id = requireNotNull(asked.id)
        bridge.approvalAsked(user, chatId, session, id)
        return id
    }

    /** [user]'s approval [id] is settled without them - Codex was stopped, or went on - so the card says [outcome]; false where it is not theirs or not open. */
    fun settle(user: String, id: Long, outcome: String): Boolean {
        val request = interactions.getObject().find(id)?.takeIf { it.kind == KIND } ?: return false
        if (ownerOf(request) != user) return false
        interactions.getObject().settle(request, outcome, ASKED_BY)
        bridges.getObject().approvalGone(id)
        return true
    }

    override fun answered(request: InteractionRequest, option: String, by: String): String = answered(request, listOf(option), null, by)

    override fun answered(request: InteractionRequest, options: List<String>, text: String?, by: String): String {
        val id = requireNotNull(request.id)
        if (ownerOf(request) != by) throw InteractionRequestNotFoundException(id)
        val option = options.singleOrNull() ?: throw InteractionAnswerInvalidException("Choose one of the options")
        val rule = text?.trim()?.ifEmpty { null }
        if (option == ALLOW_ALWAYS && rule == null) throw InteractionAnswerInvalidException("Write the rule to keep")
        if (option != ALLOW_ALWAYS && rule != null) throw InteractionAnswerInvalidException("A rule goes with Always allow only")
        if (!bridges.getObject().decide(by, id, option, rule)) throw ChatCodexNotConnectedException()
        return when (option) {
            ALLOW -> "Allowed"
            ALLOW_IN_CHAT -> "Allowed in this chat"
            ALLOW_ALWAYS -> "Always allowed: $rule"
            else -> "Refused"
        }
    }

    private fun ownerOf(request: InteractionRequest): String? = request.subjectId?.let { chats.findById(it).orElse(null) }?.userId

    companion object {
        const val KIND = "codex.approval"
        const val ASKED_BY = "Codex"
        const val ALLOW = "allow"
        const val ALLOW_IN_CHAT = "allow-in-chat"
        const val ALLOW_ALWAYS = "allow-always"
        const val REFUSE = "refuse"
    }
}
