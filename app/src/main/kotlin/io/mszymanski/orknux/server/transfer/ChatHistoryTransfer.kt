package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import org.springframework.data.domain.Pageable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/**
 * A workspace's chats, carried to another workspace: by a copy, or in an
 * export file and back. The Chat history part of either.
 *
 * What travels is each chat's thread as the store holds it - every line's
 * kind, words and time, in order - with its title, its owner, whether it was
 * pinned, and the agent and model it talked to by name. The rows are written
 * straight into Spring AI's table rather than through its repository, which
 * stamps every line with the moment it is saved: a chat imported from last
 * month would otherwise read as said a second ago, all at once.
 *
 * What does not travel, said here so nobody goes looking: an answer's earlier
 * takes and its thinking, files attached to a message, and the session a chat
 * with an agent records its tool calls in. Those are this installation's rows
 * and files; the words are the conversation. A chat that arrives with an agent
 * opens a session of its own on its first send, as a new one does.
 */
@Component
class ChatHistoryTransfer(
    private val chats: ChatSessionRepository,
    private val agents: AgentRepository,
    private val jdbc: JdbcTemplate,
) {

    /** One line of a chat's thread: USER, ASSISTANT, SYSTEM or TOOL, what it said, and when. */
    data class Line(val type: String, val content: String, val at: OffsetDateTime?)

    /** One chat, as it travels. */
    data class Chat(
        val title: String,
        val owner: String,
        val pinned: Boolean,
        /** The agent it talked to, by name; null for a chat with a bare model, or one whose agent is gone. */
        val agent: String?,
        /** The model it talked to, by provider and name; null where there was none or it is gone. */
        val model: ModelName?,
        val createdAt: OffsetDateTime,
        val lines: List<Line>,
    )

    /** Every chat in [workspaceId], oldest first, with [modelName] naming a model id the way a file does. */
    fun read(workspaceId: Long, modelName: (Long) -> ModelName?): List<Chat> {
        val names = agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content.associate { it.id to it.name }
        return chats.findByWorkspaceIdOrderByIdDesc(workspaceId, Pageable.unpaged()).content.reversed().map { held ->
            Chat(
                title = held.title,
                owner = held.userId,
                pinned = held.pinned,
                agent = held.agentId?.let { names[it] },
                model = held.modelId?.let(modelName),
                createdAt = held.createdAt,
                lines = linesOf(held.conversationId),
            )
        }
    }

    /**
     * [given] written into [into]: each a new chat with a conversation of its
     * own, pointed at the agent of the same name there and the model of the
     * same provider and name. One whose agent did not come still arrives, with
     * no agent, and is readable; [notes] gets one line an agent saying how
     * many of its chats came that way, rather than a line a chat. A chat owned
     * by the open-access user of a server nobody signs in to becomes [by]'s:
     * chats are private, and nobody signed in here is that user.
     *
     * @return how many chats were written.
     */
    fun write(into: Long, given: List<Chat>, modelIds: Map<ModelName, Long>, notes: MutableList<String>, by: String): Int {
        val agentIds = agents.findByWorkspaceId(into, Pageable.unpaged()).content.associate { it.name to it.id }
        val orphaned = linkedMapOf<String, Int>()
        given.forEach { chat ->
            val agentId = chat.agent?.let { agentIds[it] }
            if (chat.agent != null && agentId == null) orphaned[chat.agent] = (orphaned[chat.agent] ?: 0) + 1
            val made = chats.save(
                ChatSession(
                    workspaceId = into,
                    conversationId = UUID.randomUUID().toString(),
                    title = chat.title.take(200),
                    // A chat from a server nobody signs in to is the importer's; see FeedTransfer.ownerOf.
                    userId = FeedTransfer.ownerOf(chat.owner, by),
                    agentId = agentId,
                    modelId = chat.model?.let { modelIds[it] },
                    pinned = chat.pinned,
                    createdAt = chat.createdAt,
                    lastMessageAt = chat.lines.lastOrNull()?.at,
                ),
            )
            chat.lines.forEachIndexed { at, line ->
                jdbc.update(
                    """insert into SPRING_AI_CHAT_MEMORY (conversation_id, content, type, "timestamp", sequence_id) values (?, ?, ?, ?, ?)""",
                    made.conversationId,
                    line.content,
                    line.type,
                    Timestamp.valueOf((line.at ?: chat.createdAt).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime()),
                    at.toLong(),
                )
            }
        }
        orphaned.forEach { (agent, count) ->
            notes += "${if (count == 1) "1 chat" else "$count chats"} with the agent $agent came without it, because the agent did not come"
        }
        return given.size
    }

    private fun linesOf(conversationId: String): List<Line> =
        jdbc.query(
            """select type, content, "timestamp" from SPRING_AI_CHAT_MEMORY where conversation_id = ? order by "timestamp", sequence_id""",
            { row, _ -> Line(row.getString(1), row.getString(2), timeOf(row.getObject(3))) },
            conversationId,
        )

    /** A stored time, whichever shape the engine hands it back in: Postgres a timestamp, SQLite text or a number. */
    private fun timeOf(held: Any?): OffsetDateTime? = when (held) {
        null -> null
        is Timestamp -> held.toLocalDateTime().atZone(ZoneId.systemDefault()).toOffsetDateTime()
        is LocalDateTime -> held.atZone(ZoneId.systemDefault()).toOffsetDateTime()
        is OffsetDateTime -> held
        is Number -> java.time.Instant.ofEpochMilli(held.toLong()).atZone(ZoneId.systemDefault()).toOffsetDateTime()
        else -> runCatching { LocalDateTime.parse(held.toString().replace(" ", "T")).atZone(ZoneId.systemDefault()).toOffsetDateTime() }.getOrNull()
    }

    /** The kinds a line may be: what the table's CHECK allows, so a file cannot write a row it refuses. */
    companion object {
        val TYPES = setOf("USER", "ASSISTANT", "SYSTEM", "TOOL")
    }
}
