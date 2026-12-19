package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.AuditRedaction
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.ai.chat.messages.MessageType
import org.springframework.stereotype.Service

/** One line of a My Claude Code chat, as the plugin reads it: who said it, what, and when. */
data class ClaudeCodeHistoryLine(
    /** Where it stands in the thread, counting only what was said: the `before` that pages back past it. */
    val index: Int,
    /** `user` or `assistant`. */
    val role: String,
    val text: String,
    /** ISO-8601, or null where nobody wrote the time down. */
    val at: String?,
    /** Who said it, where the thread names somebody other than the chat's own two; null for the person and their Claude Code. */
    val from: String?,
    /** The names of the files the message came with; the files themselves are not handed over here. */
    val files: List<String>,
)

/** One page of a chat's thread, oldest first, and whether there is more before it. */
data class ClaudeCodeHistoryPage(val messages: List<ClaudeCodeHistoryLine>, val more: Boolean, val total: Int)

/**
 * A My Claude Code chat's thread, read back by the person's own plugin.
 *
 * The thread is Orknux's, in Spring AI's store; a Claude Code session holds only
 * what reached it while it ran. Started again - a restart, a new terminal - it
 * gets the newest message and none of what came before, and answers "proceed"
 * by asking what to proceed with. This is the door it reads the rest through,
 * with its own credential, and the count each message carries ([earlier]) is
 * how it knows there is something to read.
 *
 * Text only: what the person and Claude Code said, with the files named. Tool
 * rows and thinking are left out - a My Claude Code chat has none of Orknux's,
 * and Claude Code keeps its own. The text leaves the installation for the
 * person's Claude session, so it goes through [AuditRedaction.redactObvious]
 * on the way: the thread is stored as written, and a token pasted into a chat
 * months ago should not be handed back on sight.
 */
@Service
class ClaudeCodeHistory(
    private val chats: ChatSessionRepository,
    private val service: ChatService,
    private val history: ChatMemoryRepository,
    private val tuning: Tuning,
) {

    /**
     * [limit] lines of chat [chatId] ending before line [before] - the newest
     * where it is null - oldest first. Null where the chat is not one of
     * [user]'s My Claude Code chats, which the door answers as not found,
     * whatever the reason, so nobody learns which chats exist.
     */
    fun read(user: String, chatId: Long, before: Int?, limit: Int?): ClaudeCodeHistoryPage? {
        val chat = chats.findById(chatId).orElse(null) ?: return null
        if (chat.userId != user || chat.answeredBy != ANSWERED_BY_CLAUDE_CODE) return null
        val said = service.messages(chat).filter { it.role in SAID }
        val most = tuning[Tunable.CLAUDE_CODE_HISTORY_MESSAGES].coerceAtLeast(1)
        val count = (limit ?: most).coerceIn(1, most)
        val end = (before ?: said.size).coerceIn(0, said.size)
        val start = (end - count).coerceAtLeast(0)
        val lines = (start until end).map { at ->
            val line = said[at]
            ClaudeCodeHistoryLine(
                index = at,
                role = line.role,
                text = AuditRedaction.redactObvious(line.content),
                at = line.at,
                from = line.actor,
                files = line.attachments.map { it.filename },
            )
        }
        return ClaudeCodeHistoryPage(lines, more = start > 0, total = said.size)
    }

    /**
     * How many lines of [chat]'s thread came before the message being sent now,
     * [sending]: what the message command carries as `earlier`, so a plugin that
     * has not seen the chat before knows to read it. Where the message is in the
     * thread already - a turn writes it before it is sent, a message written
     * mid-turn after - it is not counted.
     */
    fun earlier(chat: ChatSession, sending: String?): Int {
        val said = history.findByConversationId(chat.conversationId)
            .filter { it.messageType == MessageType.USER || it.messageType == MessageType.ASSISTANT }
        val last = said.lastOrNull()
        val itself = sending != null && last != null && last.messageType == MessageType.USER && last.text.orEmpty().trim() == sending.trim()
        return said.size - if (itself) 1 else 0
    }

    private companion object {
        /** What the person and Claude Code said, as the thread names it; everything else in a thread is working. */
        val SAID = setOf("user", "assistant")
    }
}
