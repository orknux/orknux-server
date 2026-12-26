package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ChatCodexNotConnectedException
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * "My GPT": a chat answered by the person's own Codex, signed in with their own
 * ChatGPT account on their own computer.
 *
 * The bridge - `orknux-codex`, run by the desktop app or on its own - asks this
 * server for the person's messages, hands each to the Codex running beside it,
 * and posts what Codex says back. OpenAI's sign-in happens in Codex: this
 * server never holds, forwards or uses it, and the message reaches only the
 * Codex of the person whose chat it is. It is a conversation and never a model
 * provider an agent, a workflow, a trigger or a schedule can run on.
 *
 * Two things differ from Claude Code's channel. Codex can be interrupted, so
 * Stop reaches it. And an approval it wants is a card with buttons in the chat
 * ([CodexApprovals]), the turn waiting behind it, rather than a sentence that
 * ends the turn.
 */
@Service
class CodexChats(
    links: DeviceLinks,
    chats: ChatSessionRepository,
    service: ChatService,
    generations: ChatGenerations,
    tuning: Tuning,
    mapper: ObjectMapper,
    web: WebProperties,
    files: ClaudeCodeFiles,
    history: ClaudeCodeHistory,
) : OwnAssistantChats(OwnAssistant.CODEX, links, chats, service, generations, tuning, mapper, web, files, history) {

    /** Approvals open now, by the card's id, and the chat each is in: a turn waiting on one waits on the person. */
    private val open = ConcurrentHashMap<Long, String>()

    override fun notConnectedException(): RuntimeException = ChatCodexNotConnectedException()

    override fun waitsOnPerson(place: String): Boolean = open.containsValue(place)

    override fun stopped(user: String, place: String) {
        links.post(user, assistant.device, "stop", mapper.valueToTree(mapOf("chat_id" to place)))
    }

    /**
     * The card for approval [approvalId] is in chat [chatId] now, in [session]:
     * the page is told to read its cards. A turn waiting there goes on waiting -
     * Codex is stopped in the middle of it, not finished with it. With none
     * waiting, it is shown the way a message that arrives on its own is.
     */
    fun approvalAsked(user: String, chatId: Long, session: Long, approvalId: Long) {
        val place = chatId.toString()
        open[approvalId] = place
        if (waiting[place]?.first == user) {
            generations.current(chatId)?.let {
                it.post("session", mapOf("id" to session.toString()))
                it.post(REQUESTED_EVENT, emptyMap<String, Any>())
            }
            return
        }
        questionAsked(user, chatId, session)
    }

    /** The person's [decision] on [approvalId], sent to their Codex; false where none is connected to take it, and the card stays open. */
    fun decide(user: String, approvalId: Long, decision: String, rule: String?): Boolean {
        val said = mapOf("approval_id" to approvalId.toString(), "decision" to decision) + (rule?.let { mapOf("rule" to it) } ?: emptyMap())
        if (!links.post(user, assistant.device, "approval", mapper.valueToTree(said))) return false
        open.remove(approvalId)
        return true
    }

    /** Approval [approvalId] no longer waits for anybody: Codex went on, or stopped, without it. */
    fun approvalGone(approvalId: Long) {
        val place = open.remove(approvalId) ?: return
        place.toLongOrNull()?.let { generations.current(it) }?.post(REQUESTED_EVENT, emptyMap<String, Any>())
    }

    companion object {
        /** The first sentence of [notConnected]: the message was not sent, and is not kept. */
        const val NOT_CONNECTED = "Your Codex isn't connected, so this was not sent."

        /** How a person starts the bridge without the desktop app, in the folder Codex should work in. */
        const val START_COMMAND = "npx @orknux/codex"

        const val STILL_WORKING = "Codex is still working on this. Its answer will appear here when it is ready."

        const val FINISHED_WITHOUT_REPLY = "Codex finished without sending a reply."

        const val STOPPED = "Stopped."

        const val NOT_TAKEN = "Your Codex did not pick this message up, so it was taken back and not sent. " +
            "It may have lost its connection. Send it again."

        const val NOT_TAKEN_STOPPED = "The message had not reached Codex yet, so it was not sent."
    }
}
