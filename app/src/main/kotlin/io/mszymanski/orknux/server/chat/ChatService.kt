package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.claude.OwnAssistant
import io.mszymanski.orknux.server.usage.PromptSource
import io.mszymanski.orknux.server.usage.Prompter
import io.mszymanski.orknux.server.usage.Prompting
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.llm.LlmSessionKey
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionThinking
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.RememberedTurn
import io.mszymanski.orknux.server.llm.SessionMemoryBudget
import io.mszymanski.orknux.server.llm.SessionMemoryBudgets
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.MessageType
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import jakarta.persistence.EntityManager
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Chats, and the history in them.
 *
 * The history is Spring AI's — [ChatMemoryRepository], keyed by the session's
 * conversation id. Nothing here keeps its own copy of a message, which is what
 * makes this reusable: a workflow run will key a conversation the same way, and
 * every agent in that run will read and append to one thread instead of each
 * carrying its own.
 *
 * Spring AI's store holds a role, some text and an order, and nothing else. What
 * a message was answered by, and how long it took, are this application's
 * business, so they are on the session rather than pretended into the store.
 */
@Service
class ChatService(
    /** The person's own Claude Code, for a chat handed to it; lazily, because it writes answers through this. */
    private val own: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.claude.OwnAssistants>,
    private val sessions: ChatSessionRepository,
    private val history: ChatMemoryRepository,
    private val takes: ChatAnswerTakeRepository,
    private val thoughts: ChatMessageThinkingRepository,
    private val catalogue: ModelService,
    private val agents: AgentRepository,
    private val briefing: AgentBriefing,
    private val conversation: AgentConversation,
    private val entityManager: EntityManager,
    private val llmSessions: LlmSessionRepository,
    private val recorder: LlmSessionRecorder,
    private val budgets: SessionMemoryBudgets,
    /** Keeps a long chat inside the window its model will accept; see [ChatCompaction]. */
    private val compaction: ChatCompaction,
    private val workspaces: WorkspaceRepository,
    /** The tools every turn in a session is lent, a chat's included; see [SessionSheds]. */
    private val sessionSheds: SessionSheds,
    /** What the chat's model was sent, sent again as it was; see [io.mszymanski.orknux.server.llm.SessionPrompt]. */
    private val prompt: io.mszymanski.orknux.server.llm.SessionPrompt,
    /** The agent's setup as a session line; a provider, because it reads the tools that read the chats. */
    private val agentDetails: org.springframework.beans.factory.ObjectProvider<io.mszymanski.orknux.server.agent.AgentDetails>,
    /** The files a chat holds, placed under the message each came with. */
    private val files: io.mszymanski.orknux.server.attachment.ChatAttachmentRepository,
    /** Where a message written while the agent answers waits for its next round. */
    private val inbox: io.mszymanski.orknux.server.llm.SessionInbox,
    /** Puts a message's non-picture files where the agent's tools can read them. */
    private val shelf: io.mszymanski.orknux.server.attachment.ChatAttachmentShelf,
    /** Ties what a message brought to its chat, by the rule a send uses: the chat's workspace, the person's own uploads. */
    private val attaching: io.mszymanski.orknux.server.attachment.ChatAttachments,
    /** What plan and auto mode lend the agent; see [ChatModes]. Issue #653. */
    private val modes: ChatModes,
    /** The page a call read back out of the session named. Issue #660. */
    private val links: ItemLinks,
    /** The turns being written, one of which [finishSend] ends. */
    private val turns: ChatTurnRepository,
    /** Which chats are answering now: a turn still running draws its own working, and the read leaves it out. */
    private val generations: ChatGenerations,
    /** A command in the message naming a skill the workspace has and the agent cannot see; see [UngrantedSkills]. */
    private val ungrantedSkills: org.springframework.beans.factory.ObjectProvider<UngrantedSkills>,
    /** A chat on a model and no agent: which model it may be put on, and the agent it answers as. */
    private val modelChats: ModelChats,
    transactions: PlatformTransactionManager,
) {

    /** What [beginSend] writes, and only that; see there for why it is not the whole method. */
    private val writing = TransactionTemplate(transactions)

    /**
     * Something the person wrote while the agent was answering.
     *
     * Left in the session's inbox rather than starting a turn: the turn that is
     * running reads it between its rounds, as the person speaking, so the agent
     * can change course without being stopped. It reaches the chat's thread when
     * the agent reads it - see [personSaidInTurn] - so the thread holds it where
     * the answer took it into account. A turn that ends before reading it leaves
     * it waiting, and the chat is woken to answer it (see [ChatWake]).
     *
     * My Claude Code is the exception to the inbox: there is no round of ours
     * to read it in, but Claude Code queues what it is sent while it is busy and
     * reads it in order, so the message goes to it at once and is written into
     * the thread once it was taken - no second turn is opened, and the one
     * waiting still ends on the first reply. See [io.mszymanski.orknux.server.claude.ClaudeCodeChats.relay].
     *
     * @throws ChatCannotBeToldMidTurnException for a chat with nobody of ours
     *   answering it - no agent and no model - which has no round to read
     *   anything between.
     * @throws ChatClaudeCodeNotConnectedException for My Claude Code with no
     *   session connected to take it; nothing is written.
     */
    fun postDuringTurn(id: Long, saidBy: String, text: String, attachmentIds: List<Long> = emptyList()) {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val bridge = own.getObject().of(session)
        if (bridge != null) {
            if (!bridge.connected(session.userId)) throw bridge.notConnectedException()
            // Files go as links to a plugin that downloads them, and are refused before anything is sent to one that does not.
            val files = if (attachmentIds.isEmpty()) {
                emptyList()
            } else {
                if (!bridge.takesFiles(session.userId)) throw ChatClaudeCodeFilesException()
                attaching.claimable(session, attachmentIds)
            }
            if (text.isBlank() && files.isEmpty()) throw ChatMessageEmptyException()
            if (!bridge.relay(session, text, files)) throw bridge.notConnectedException()
            return
        }
        if (session.agentId == null && !modelChats.onModel(session)) throw ChatCannotBeToldMidTurnException()
        val into = writing.execute { recording(session) } ?: throw ChatCannotBeToldMidTurnException()
        /*
         * What came with it, kept where the agent's tools reach it and said under the text - a picture too, since
         * this is read between rounds as text and not handed to the model as a turn's picture is. A picture pasted
         * while the agent worked used to arrive as an empty message: the page queued it, the server took the text
         * alone, and the agent never had the picture. Placed under the message when the turn reads it; see
         * [personSaidInTurn].
         */
        val files = if (attachmentIds.isEmpty()) {
            emptyList()
        } else {
            writing.execute { attaching.attach(session, attachmentIds).filter { it.messageIndex == null }.also { files.saveAll(it) } }.orEmpty()
        }
        val note = files.takeIf { it.isNotEmpty() }?.let { shelf.shelve(into, it, pictures = true) }
        val body = listOfNotNull(text.trim().takeIf { it.isNotEmpty() }, note).joinToString("\n\n")
        if (body.isEmpty()) throw ChatMessageEmptyException()
        inbox.postFromPerson(into, saidBy, body)
    }

    /**
     * Takes back what [saidBy] wrote into the chat's turn and the agent has not
     * read yet, answering how many messages went. What the agent already read
     * is in the turn and stays; so does anything somebody else left there.
     * Files that came with a message stay with the chat, unplaced, so the page
     * can send them again with the text.
     */
    fun takeBackDuringTurn(id: Long, saidBy: String): Int {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val into = session.llmSessionId ?: return 0
        return inbox.takeBackFromPerson(into, saidBy)
    }

    /**
     * A message the person wrote mid-turn, read by the agent: into the thread
     * now, so a reload shows it where the agent took it in, and the answer
     * written after it follows it.
     */
    @org.springframework.context.event.EventListener
    fun personSaidInTurn(said: io.mszymanski.orknux.server.llm.PersonSaidInTurn) {
        val session = sessions.findFirstByLlmSessionId(said.sessionId) ?: return
        val thread = history.findByConversationId(session.conversationId)
        // The note on what came with it is the agent's; the person's thread shows the files under the message instead.
        val noted = said.text.indexOf(io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.NOTE)
        val shown = io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.personsPart(said.text)
        if (noted >= 0) {
            val ids = ATTACHED_KEY.findAll(said.text.substring(noted)).map { it.groupValues[1].toLong() }.toList()
            files.findAllById(ids).filter { it.chatSessionId == session.id && it.messageIndex == null }.forEach {
                it.messageIndex = thread.size
                files.save(it)
            }
        }
        history.saveAll(session.conversationId, thread + UserMessage(shown))
        session.lastMessageAt = OffsetDateTime.now()
        sessions.save(session)
    }

    /**
     * How much of a session this chat is allowed to carry.
     *
     * The agent's share of the model the chat is actually using, which for a
     * chat is not always the agent's own: the picker at the top of a chat can
     * point it at another model, and the budget has to be a share of the window
     * the request will really be made against.
     *
     * A chat with no agent has no share of its own and falls through to the
     * workspace default, which is the same step an agent that sets nothing
     * takes - the default is the workspace's answer for the sessions held in
     * it, and a chat is one of those. Where the workspace has set none either,
     * it is the built-in allowance, which is what every chat had before.
     */
    private fun budget(chat: ChatSession): SessionMemoryBudget {
        val share = chat.agentId?.let { agents.findByIdOrNull(it)?.memoryShare }
        return budgets.budget(share, chat.workspaceId, chat.modelId)
    }

    /**
     * What the chat's model has been sent so far, to send again exactly, or
     * null where nothing is kept and the turn is built from the thread as it
     * always was. See [io.mszymanski.orknux.server.llm.SessionPrompt].
     */
    private fun sentBefore(chat: ChatSession, into: Long?): List<ChatTurn>? {
        val session = into ?: return null
        val share = chat.agentId?.let { agents.findByIdOrNull(it)?.memoryShare }
        return prompt.history(session, budgets.promptCeiling(share, chat.workspaceId, chat.modelId))
    }

    fun sessions(workspaceId: Long, userId: String): List<ChatSession> =
        sessions.sidebar(workspaceId, userId)

    /**
     * The caller's chats in this workspace that said the given thing.
     *
     * Titles are searched on the screen, where every chat is already held; this
     * is the other question — what was actually said — and it is asked of the
     * store rather than by loading every conversation to look through it.
     *
     * Read straight from Spring AI's table because its repository knows one way
     * of finding a message, by conversation. Only the ids come back: the screen
     * has the chats and only needs to know which of them to keep.
     */
    fun mentioning(workspaceId: Long, userId: String, text: String): List<Long> {
        val looking = text.trim()
        if (looking.isEmpty()) return emptyList()

        val held = sessions(workspaceId, userId).associateBy { it.conversationId }
        if (held.isEmpty()) return emptyList()

        @Suppress("UNCHECKED_CAST")
        val found = entityManager
            .createNativeQuery(
                """
                SELECT DISTINCT conversation_id FROM spring_ai_chat_memory
                WHERE conversation_id IN (:conversations) AND LOWER(content) LIKE :looking ESCAPE '!'
                """.trimIndent(),
            )
            .setParameter("conversations", held.keys)
            // LOWER and LIKE rather than ILIKE, which is Postgres's alone: on SQLite it
            // failed every search, and the page shows a failed search as nothing found.
            // Escaped, so a chat about 100% or a file_name is searched for and
            // not turned into a wildcard by the search itself.
            .setParameter("looking", "%" + looking.lowercase().replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%")
            .resultList as List<String>

        return found.mapNotNull { held[it]?.id }
    }

    fun session(id: Long): ChatSession? = sessions.findByIdOrNull(id)

    /**
     * How many answers each of these conversations holds, by conversation id -
     * one query for a whole sidebar. What the model said, not what the person
     * did: a message they wrote themselves is never news to them.
     */
    fun answersIn(conversationIds: Collection<String>): Map<String, Int> {
        if (conversationIds.isEmpty()) return emptyMap()
        @Suppress("UNCHECKED_CAST")
        val rows = entityManager
            .createNativeQuery(
                """
                SELECT conversation_id, COUNT(*) FROM spring_ai_chat_memory
                WHERE conversation_id IN (:conversations) AND type = 'ASSISTANT'
                GROUP BY conversation_id
                """.trimIndent(),
            )
            .setParameter("conversations", conversationIds)
            .resultList as List<Array<Any?>>
        return rows.associate { (it[0] as String) to (it[1] as Number).toInt() }
    }

    /** What has arrived in [chat] since its owner last read it; never below nought. */
    fun unread(chat: ChatSession, answers: Map<String, Int> = answersIn(listOf(chat.conversationId))): Int =
        ((answers[chat.conversationId] ?: 0) - chat.readAnswers).coerceAtLeast(0)

    /**
     * Read up to now. Set to what is there rather than added to, so a thread a
     * summary made shorter is read again from where it now stands.
     */
    @Transactional
    fun markRead(id: Long): ChatSession? {
        val chat = sessions.findByIdOrNull(id) ?: return null
        val now = answersIn(listOf(chat.conversationId))[chat.conversationId] ?: 0
        if (chat.readAnswers != now) {
            chat.readAnswers = now
            sessions.save(chat)
        }
        return chat
    }

    /**
     * Everything said in one chat, oldest first, as the store kept it - and for
     * a chat continuing a session, who said the part it did not say itself, and
     * what was looked up in between.
     *
     * The store keeps a role and some text, so a turn carried in from a session
     * comes back indistinguishable from one this chat produced, and the screen
     * signs every one of them with the chat's own model. In a chat opened to
     * work out what an agent did, that is the most misleading line on the page:
     * the agent's own words, under somebody else's name. So the names are put
     * back here, from the session they came out of.
     *
     * And with them the calls, which were never in the thread at all - [seed]
     * copies what was *said*, for a reason written there that has not changed.
     * That reason is about the prompt. This is the reading, and an answer shown
     * with no sign of the lookup that produced it reads as the agent having
     * known something it went and found out. Two audiences, two answers: what
     * goes to the model is [ChatMemoryRepository]'s thread and is untouched by
     * any of this, and what goes on the page is assembled here.
     *
     * **And the calls this chat's own agent made, which used to be left out.**
     * The reason they were is worth keeping, because it still holds for the
     * other case: a session is shared by key, so a line written into somebody
     * else's session after this chat opened may have been written by a run that
     * has nothing to do with this chat, and a lookup drawn under an answer that
     * did not make it is a worse lie than the one this fixes.
     *
     * A chat's own session is the one shape that argument does not cover. It is
     * opened by [recording] under this chat's conversation id, which nothing
     * else can compute and nothing else writes into - so every line in it was
     * written by this chat, and there is no other run to confuse it with. That
     * is the whole of why [ownSession] is asked, and why it is asked of the key
     * rather than of a flag somebody would have to keep true.
     *
     * The placing is [carried]'s and is unchanged: the thread keeps a role,
     * some text and an order and no clock at all, so the calls are put back by
     * matching words and only inside the stretch that lined up. A chat whose
     * thread does not line up shows the calls it can be sure of, which for a
     * chat that has drifted is none - the same safe wrong answer as before.
     */
    /**
     * @param reveal whether the reader administers the installation, and so is
     *   shown the calls to the concealed tools - flagging the conversation - that
     *   everybody else reads it without. Off unless a caller says so: a reader
     *   added later shows a person what a person may see. See
     *   [io.mszymanski.orknux.server.flag.ConcealedTools].
     */
    fun messages(session: ChatSession, reveal: Boolean = false): List<ChatMessage> =
        read(session).filter { reveal || it.role != RememberedTurn.CALL || !io.mszymanski.orknux.server.flag.ConcealedTools.conceals(it.actor, it.content) }

    private fun read(session: ChatSession): List<ChatMessage> {
        /*
         * What each answer said the times it was asked again, put back beside
         * the one that stands. Keyed by place in the thread, which is what the
         * take was written against - so this reads the thread once, with its
         * own index, before anything below reorders or interleaves it.
         */
        val earlier = takes
            .findByChatSessionIdOrderByIdAsc(requireNotNull(session.id))
            .groupBy { it.messageIndex }
        /*
         * And what the model thought on the way to each of them, put back
         * beside the answer it belongs to.
         *
         * Keyed by place in the thread, the same as a take and read the same
         * way - which is what makes every answer carry its own rather than only
         * the one being written now. The first build of this kept none of it,
         * so reloading the page lost the reasoning for every answer on it.
         */
        val thought = thoughts.findByChatSessionId(requireNotNull(session.id)).associateBy { it.messageIndex }
        /*
         * When each line was sent, read straight off the store's own table.
         *
         * Spring AI's repository answers content and role and keeps the
         * timestamp to itself, so the column is read here and zipped by place
         * in the thread - the same ordering the repository reads by. Two lines
         * written in the same millisecond could in principle swap, and would
         * then display the same time, which is the answer either way.
         */
        val sentAt = sentAt(session.conversationId)
        val said = history.findByConversationId(session.conversationId)
        val filed = filesByMessage(requireNotNull(session.id), said, sentAt)
        val thread = said
            .mapIndexed { at, message ->
                ChatMessage(message).copy(
                    takes = earlier[at]?.map { it.content }.orEmpty(),
                    thinking = thought[at]?.content,
                    thinkingMillis = thought[at]?.millis?.takeIf { it > 0 },
                    at = sentAt.getOrNull(at)?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    attachments = filed[at].orEmpty(),
                )
            }
        val llmSessionId = session.llmSessionId ?: return thread
        /*
         * How far into the session to read, which is two different questions.
         *
         * A chat continuing somebody else's session reads it as it stood when
         * this chat opened, under the same budget the copy was taken under, so
         * the page shows the stretch that was actually carried rather than one
         * merely like it.
         *
         * A chat that opened a session of its own reads the whole of it. There
         * was no copy and so no boundary: every line in that session was
         * written by this chat, and `createdAt` is before all of them - which
         * is why an agent's lookups were on the screen while it made them and
         * gone the moment somebody reloaded the page.
         */
        val own = ownSession(session)
        val upTo = if (own) OffsetDateTime.now() else session.createdAt
        // The working after the last question, where the turn it belongs to ended with no answer: only a chat's own
        // session has it, and only once nothing is answering, since a turn still running is drawn off its stream.
        val unanswered = own && thread.lastOrNull()?.role == USER_ROLE && !generations.answering(requireNotNull(session.id))
        return carried(thread, recorder.readBefore(llmSessionId, upTo, budget(session), trailing = unanswered), unanswered)
    }

    /**
     * The chat's files by the place in the thread of the message each came with.
     *
     * A file that says its place is put there, while that place is still in the
     * thread. One that does not - kept before the column existed, or claimed by
     * a send that then failed - goes under the first message the person wrote
     * at or after it was uploaded, which is the message it was attached to, and
     * failing that under the last thing the person said.
     */
    private fun filesByMessage(
        chatId: Long,
        thread: List<Message>,
        sentAt: List<OffsetDateTime>,
    ): Map<Int, List<io.mszymanski.orknux.server.attachment.ChatAttachment>> {
        val held = files.findByChatSessionIdOrderByUploadedAtAsc(chatId)
        if (held.isEmpty()) return emptyMap()
        val asked = thread.indices.filter { thread[it].messageType == MessageType.USER }
        return held.mapNotNull { file ->
            val place = file.messageIndex?.takeIf { it in thread.indices }
                ?: asked.firstOrNull { at -> sentAt.getOrNull(at)?.let { !it.isBefore(file.uploadedAt) } == true }
                ?: asked.lastOrNull()
            place?.let { it to file }
        }.groupBy({ it.first }, { it.second })
    }

    /**
     * When each line of a conversation was written, in thread order.
     *
     * Straight off the store's table with a native query, because Spring AI's
     * repository reads the same rows and does not pass the column on. Ordered
     * the way the repository orders - time, then the sequence that breaks
     * ties - so index N here is index N there.
     *
     * The column is a bare TIMESTAMP written by this JVM, so it is read back in
     * this JVM's zone; a chat is not a flight log, and same-machine round
     * tripping is the contract the store itself relies on.
     */
    private fun sentAt(conversationId: String): List<OffsetDateTime> =
        entityManager
            .createNativeQuery(
                """select "timestamp" from SPRING_AI_CHAT_MEMORY where conversation_id = ?1 order by "timestamp", sequence_id""",
            )
            .setParameter(1, conversationId)
            .resultList
            .map { held ->
                when (held) {
                    is java.sql.Timestamp -> held.toLocalDateTime().atZone(java.time.ZoneId.systemDefault()).toOffsetDateTime()
                    is OffsetDateTime -> held
                    // SQLite hands back text; anything unreadable is a line with no time.
                    else -> runCatching { java.time.LocalDateTime.parse(held.toString().replace(" ", "T")) }
                        .getOrNull()?.atZone(java.time.ZoneId.systemDefault())?.toOffsetDateTime()
                }
            }
            .mapNotNull { it }

    /**
     * Whether the session this chat is bound to is one it opened itself.
     *
     * Asked of the key rather than kept in a column, because the key is already
     * the answer: [recording] opens a chat's own session under [CHAT_PREFIX]
     * and this chat's conversation id, which nothing else can compute. A
     * session bound by [start] was named by whoever opened the chat and carries
     * whatever key its own work chose.
     *
     * A column saying the same thing would be a second answer to a question the
     * data already answers, and one that could be wrong.
     */
    /**
     * Files what the model thought under the answer it belongs to.
     *
     * Replaced rather than added to, which is what makes a regenerate correct:
     * asking again produces a new answer at the same place in the thread, and
     * leaving the old thinking under it would be the same lie as a lookup drawn
     * under an answer that did not make it. The unique constraint says the same
     * thing; this is what keeps the constraint from being the thing that
     * reports it.
     *
     * Nothing is written for a model that thought nothing, so a chat with an
     * ordinary model puts no rows here at all - and a message with no row is
     * drawn with no container rather than an empty one.
     *
     * It never throws. What the model thought is worth keeping and is not worth
     * failing an answer over: the answer is already in the thread by this
     * point, and losing the reasoning leaves a chat that reads exactly as it
     * did before this feature existed.
     */
    private fun keepThinking(session: ChatSession, at: Int, thinking: String, millis: Long) {
        if (thinking.isBlank()) return
        val chatId = session.id ?: return
        try {
            val held = thoughts.findByChatSessionIdAndMessageIndex(chatId, at)
            if (held == null) {
                thoughts.save(
                    ChatMessageThinking(
                        chatSessionId = chatId,
                        messageIndex = at,
                        content = thinking,
                        millis = millis,
                    ),
                )
            } else {
                held.content = thinking
                held.millis = millis
                held.thoughtAt = OffsetDateTime.now()
                thoughts.save(held)
            }
        } catch (failure: Exception) {
            log.warn("What the model thought on chat {} could not be kept", chatId, failure)
        }
    }

    private fun sentAtOf(line: RememberedTurn): String? = line.at?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)

    /**
     * Whether this chat writes into a session other than its own - one it was
     * continued from, which the whole workspace reads - rather than the
     * private session every chat has under [CHAT_PREFIX].
     */
    fun sharesSession(session: ChatSession): Boolean = session.llmSessionId != null && !ownSession(session)

    private fun ownSession(session: ChatSession): Boolean {
        val id = session.llmSessionId ?: return false
        val mine = runCatching { LlmSessionKey.of(CHAT_PREFIX, session.conversationId) }.getOrNull() ?: return false
        return llmSessions.findByIdOrNull(id)?.sessionKey == mine
    }

    /**
     * Puts the session's names back on the turns that came from it, and its
     * calls back between them.
     *
     * Matched rather than counted. Nothing recorded how many turns were seeded,
     * and nothing should have to: [seed] copies a run of the session's lines
     * into the head of the thread, so the run can be found again by looking for
     * it - the longest stretch of the thread's opening that reads word for word
     * like a stretch of the session.
     *
     * Which makes the wrong answer the safe one. A thread that does not line up
     * - because the session was emptied, or because the bounds on what is
     * remembered have since moved - names fewer turns rather than naming them
     * wrongly, and a chat that names none of them is exactly the chat we had
     * before.
     *
     * The matching is against what was said and nothing else. A call was never
     * copied into the thread, so a thread turn is never compared with one;
     * counting one as a turn would put every comparison after it a line out and
     * lose the alignment the paragraph above depends on. The calls are put back
     * afterwards, at the places they were recorded in, and only inside the
     * stretch that did line up - outside it there is nothing to be sure they
     * belong between.
     *
     * **And the asides, which the thread never held either.** A round can
     * answer with a message and tool calls in the same reply, and
     * [io.mszymanski.orknux.server.chat.AgentConversation] writes that message
     * into the session before the calls it came with. The thread keeps only
     * what the round finally answered, so an aside is a said line with no turn
     * opposite it - and matched one for one it would knock every comparison
     * after it a line out, which is exactly what a call would have done. So it
     * is stepped over the same way and drawn off the session the same way,
     * under the agent's own name.
     *
     * Only an agent's line is ever stepped over. A person's turn that does not
     * match ends the run, because a thread missing something somebody said is
     * a thread that has drifted rather than one missing an aside.
     *
     * @param read the session as it stood when this chat opened, calls and all.
     */
    private fun carried(thread: List<ChatMessage>, read: List<RememberedTurn>, unanswered: Boolean = false): List<ChatMessage> {
        if (thread.isEmpty() || read.isEmpty()) return thread

        val where = read.indices.filter { !read[it].working }
        val said = where.map { read[it] }
        if (said.isEmpty()) return thread

        var found = 0
        var spans = 0
        var from = 0
        for (start in said.indices.reversed()) {
            val run = aligned(thread, said, start)
            if (run.first > found) {
                found = run.first
                spans = run.second
                from = start
            }
        }

        if (found == 0) return thread

        /*
         * Walked over the session rather than over the thread, because the
         * session is the one that has the calls in it. Every line between the
         * two ends that matched is either a turn the thread holds - taken in
         * order, which is what matching them established - a call, or an aside,
         * and the last two only the session ever held.
         *
         * The same test [aligned] made, in the same order over the same lines,
         * so this walk retraces that alignment rather than guessing at one.
         */
        var turn = 0
        val head = mutableListOf<ChatMessage>()
        // Where the working since the last turn of the thread begins in [head].
        var since = 0
        for (at in where[from]..where[from + spans - 1]) {
            val line = read[at]
            when {
                line.called -> head += ChatMessage(
                    role = RememberedTurn.CALL,
                    content = line.content,
                    actor = line.actor,
                    at = sentAtOf(line),
                    link = links.of(line.result),
                    result = line.result,
                )
                line.thought -> head += ChatMessage(
                    role = RememberedTurn.THOUGHT,
                    content = "",
                    actor = line.actor,
                    thinking = line.content,
                    thinkingMillis = line.millis?.takeIf { it > 0 },
                    at = sentAtOf(line),
                )
                turn < thread.size && same(thread[turn], line) -> {
                    val reached = thread[turn++].copy(actor = line.actor)
                    head += thoughtsPlaced(head.subList(since, head.size), reached)
                    since = head.size
                }
                /* An answer finished as something arrived: the thread's next answer opens with it, so it is not drawn twice. #161. */
                line.role == AGENT_ROLE && toldIn(thread.drop(turn).firstOrNull { it.role == AGENT_ROLE }, line) -> Unit
                /* A line only the session holds - an aside between calls - takes its time from there, or it is drawn with none. */
                else -> head += ChatMessage(role = line.role, content = line.content, actor = line.actor, at = sentAtOf(line))
            }
        }
        /*
         * And a turn that ended on no answer - stopped, or failed - with what it
         * said and did on the way. The stretch above ends at the last turn the
         * thread holds, the question, so everything after it was dropped: the
         * remarks the agent wrote between its calls, read as they arrived, were
         * gone the moment Stop was pressed, and on every reload after. Only the
         * agent's own lines, up to the first one that is not, and only where
         * the whole thread lined up, so they are this turn's and no other's.
         */
        if (unanswered && found == thread.size) {
            var at = where[from + spans - 1] + 1
            while (at < read.size) {
                val line = read[at++]
                head += when {
                    line.called -> ChatMessage(
                        role = RememberedTurn.CALL, content = line.content, actor = line.actor, at = sentAtOf(line),
                        link = links.of(line.result), result = line.result,
                    )
                    line.thought -> ChatMessage(
                        role = RememberedTurn.THOUGHT, content = "", actor = line.actor, thinking = line.content,
                        thinkingMillis = line.millis?.takeIf { it > 0 }, at = sentAtOf(line),
                    )
                    line.role == AGENT_ROLE -> ChatMessage(role = line.role, content = line.content, actor = line.actor, at = sentAtOf(line))
                    else -> break
                }
            }
        }
        return head + thread.drop(found)
    }

    /**
     * Decides whether the thinking in front of an answer is drawn where it
     * happened, or left on the answer as one block - and takes the lines out
     * of [working] where it is left.
     *
     * A model that thinks, calls a tool and thinks again was drawn live as
     * exactly that, and on a reload as one block of thought on the answer,
     * below every call it made - so what it concluded from a tool's answer
     * read as if it came before the lookup. The session has each round's
     * thinking as a line of its own, timed and in order among the calls, so a
     * reload draws those instead and the answer keeps none.
     *
     * Only where the two accounts agree. The answer's thinking is every
     * round's joined, so the session's lines just before it, joined the same
     * way, must say the same thing - counted from the answer backwards,
     * because a regenerated answer has the earlier take's thinking further up
     * the same stretch. Anything else - a session that missed a round, a
     * blocking turn that wrote its thinking once after the answer, a line in
     * front of a person's turn - is left out, and the answer keeps its block,
     * which is how every reload looked before this.
     *
     * And only where there is a call to put it among. Thinking that ends in
     * no lookup is one block whichever way it is read, and it stays on the
     * answer, where a model that thinks once has always had it.
     */
    private fun thoughtsPlaced(working: MutableList<ChatMessage>, reached: ChatMessage): ChatMessage {
        val thoughts = working.indices.filter { working[it].role == RememberedTurn.THOUGHT }
        if (thoughts.isEmpty()) return reached
        val joined = reached.thinking?.takeIf { reached.role == AGENT_ROLE }?.let(::squeezed)
        val kept = joined?.let {
            (thoughts.size downTo 1).firstOrNull { count ->
                squeezed(thoughts.takeLast(count).joinToString("\n\n") { at -> working[at].thinking.orEmpty() }) == it
            }
        }?.let { count -> thoughts.takeLast(count) }
        val placed = kept != null && (kept.first() until working.size).any { working[it].role == RememberedTurn.CALL }
        val dropped = if (placed) thoughts - kept.orEmpty().toSet() else thoughts
        dropped.asReversed().forEach { working.removeAt(it) }
        return if (placed) reached.copy(thinking = null, thinkingMillis = null) else reached
    }

    /** Thinking compared without its whitespace, which the two accounts of it break differently. */
    private fun squeezed(text: String): String = text.filterNot { it.isWhitespace() }

    /**
     * How far the thread lines up with the session read from [start].
     *
     * @return how many of the thread's turns matched, and how many of the
     *   session's said lines that stretch covers - the second being the larger
     *   of the two wherever the agent said something the thread never kept. The
     *   stretch ends at the last match, so a run is never padded with asides
     *   that lead nowhere.
     */
    private fun aligned(thread: List<ChatMessage>, said: List<RememberedTurn>, start: Int): Pair<Int, Int> {
        var found = 0
        var spans = 0
        var step = 0
        while (found < thread.size && start + step < said.size) {
            val line = said[start + step]
            when {
                same(thread[found], line) -> {
                    found++
                    step++
                    spans = step
                }

                line.role == AGENT_ROLE -> step++
                else -> return found to spans
            }
        }
        return found to spans
    }

    /*
     * A message written mid-turn with a file is in the session with the note
     * on the file under it - the agent's - and in the thread without: so it is
     * compared on what the person wrote. Compared whole, it never matched, the
     * alignment stopped at it, and a turn stopped after it lost everything it
     * had said and looked up from the screen, the stretch before it included.
     */
    private fun same(message: ChatMessage, line: RememberedTurn) =
        message.role == line.role &&
            (message.content == line.content ||
                // An answer kept with the ones it was finished after: the session holds each on a line of its own. See [AgentConversation.answer].
                (line.role == AGENT_ROLE && line.content.isNotBlank() && message.content.endsWith("\n\n" + line.content.trim())) ||
                (line.role == USER_ROLE && message.content == io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.personsPart(line.content)))

    /** Whether [answer] holds [line] before its last part, as an answer finished when something arrived is kept. */
    private fun toldIn(answer: ChatMessage?, line: RememberedTurn): Boolean {
        val said = line.content.trim()
        return answer != null && said.isNotEmpty() &&
            (answer.content.startsWith(said + "\n\n") || answer.content.contains("\n\n" + said + "\n\n"))
    }

    /**
     * Opens a chat, optionally continuing an LLM session.
     *
     * @param llmSessionId the session this chat carries on, or null for the
     *   ordinary chat that carries on nothing. What was already said there is
     *   copied into this chat's thread as it opens, which is what makes it a
     *   continuation rather than a blank box — and is why nothing reads the
     *   session again on any later send: the thread already holds it, and
     *   putting it in front of the model twice would have it hear everything
     *   said so far in duplicate.
     */
    @Transactional
    fun start(
        workspaceId: Long,
        userId: String,
        title: String,
        agentId: Long?,
        llmSessionId: Long? = null,
        /** [OPENED_IN_SHELL] for a chat opened in Orknux Shell; null for the browser. */
        openedIn: String? = null,
        /** A chat model to talk to directly, where no [agentId] is named; see [ModelChats]. */
        modelId: Long? = null,
    ): ChatSession {
        val trimmed = title.trim().ifEmpty { throw ChatTitleInvalidException() }
        // Checked before anything is written: a chat bound to a session it may
        // not write into looks like a continuation and is not one.
        llmSessionId?.let { continuable(workspaceId, it) }

        /*
         * What answers: the agent named, or the one this person last talked to.
         *
         * A pair rather than an agent alone because the model comes with it and
         * is written onto the row - the same reasoning [chooseAgent] gives for
         * setting both. Or a model and no agent, where one was named: a chat on
         * the model alone. See [ModelChats].
         */
        /*
         * And a chat that continues a session is answered by the agent that
         * spoke there, rather than whoever this person last talked to: "Continue
         * in chat" opened on an unrelated agent, which then carried on a
         * conversation it had never been part of. Where that agent is gone,
         * switched off or has no model, the usual choice applies.
         */
        // My Claude Code or My GPT where it carries on from the last chat, or where nothing else could answer.
        val theirs = if (agentId == null && modelId == null && llmSessionId == null) ownNext(workspaceId, userId) else null
        val answering = if (theirs != null) null else when {
            agentId != null -> answering(workspaceId, agentId)
            modelId != null -> Answering(requireNotNull(modelChats.usable(workspaceId, modelId).id), null)
            else -> llmSessionId?.let { spokeIn(workspaceId, it) } ?: lastUsed(workspaceId, userId)
        }

        val opened = sessions.save(
            ChatSession(
                workspaceId = workspaceId,
                conversationId = UUID.randomUUID().toString(),
                title = trimmed.take(TITLE_LENGTH),
                userId = userId,
                modelId = answering?.modelId,
                agentId = answering?.agentId,
                answeredBy = theirs?.key,
                openedIn = openedIn,
                llmSessionId = llmSessionId,
                createdAt = OffsetDateTime.now(),
                // A new chat goes ahead without asking. It lifts the asking, not the grants; a chat made before this keeps its mode.
                mode = ChatMode.AUTO,
            ),
        )
        llmSessionId?.let { seed(opened, it) }
        return opened
    }

    /**
     * Refuses a session this workspace has no business continuing.
     *
     * A session belongs to one workspace, the same way an agent does, and the
     * chat is opened from that workspace's page — so the only way the two
     * disagree is somebody naming an id that is not theirs. Refused by name
     * rather than by silence, because the caller who meant the right session and
     * mistyped deserves to know which half was wrong.
     */
    private fun continuable(workspaceId: Long, llmSessionId: Long) {
        val session = llmSessions.findByIdOrNull(llmSessionId)
            ?: throw ChatLlmSessionUnusableException("That session no longer exists")
        if (session.workspaceId != workspaceId) {
            throw ChatLlmSessionUnusableException("That session belongs to another workspace")
        }
    }

    /**
     * Puts what was already said into the new chat's thread.
     *
     * [LlmSessionRecorder.remembered] rather than the whole transcript: it is
     * already the tail a model can be shown — what was *said*, bounded, oldest
     * first — and the chat wants exactly that. Tool calls and system notes are
     * not turns in a conversation, and a thread holding one would put it in
     * front of the model on every send after this: a call the model never made
     * in this exchange, with no result threaded to it.
     *
     * Which is about the thread, and only the thread. [messages] shows the
     * calls to whoever is reading the chat, off the session and beside the
     * turns rather than in them - the page and the prompt being two different
     * audiences with two different answers.
     */
    private fun seed(chat: ChatSession, llmSessionId: Long) {
        val said = recorder.remembered(llmSessionId, budget(chat))
        if (said.isEmpty()) return
        history.saveAll(
            chat.conversationId,
            said.map { if (it.role == "user") UserMessage(it.content) else AssistantMessage(it.content) },
        )
    }

    /**
     * Imports one or more parsed Claude conversations as new chats owned by
     * [userId]. Thinking blocks are saved in `chat_message_thinking` rather
     * than in Spring AI's thread, and `readAnswers` is initialized to the
     * imported assistant count so newly imported history never shows as unread.
     */
    @Transactional
    fun importClaudeChats(
        workspaceId: Long,
        userId: String,
        imported: List<ParsedClaudeChat>,
        agentId: Long? = null,
        modelId: Long? = null,
        useClaudeCode: Boolean = false,
    ): List<ChatSession> {
        if (imported.isEmpty()) throw ChatImportEmptyException()
        val theirs = when {
            useClaudeCode -> {
                if (!own.getObject()[OwnAssistant.CLAUDE].availability().available) {
                    throw io.mszymanski.orknux.server.claude.ClaudeCodeUnavailableException()
                }
                OwnAssistant.CLAUDE
            }
            agentId != null || modelId != null -> null
            else -> ownNext(workspaceId, userId)
        }
        val answering = if (theirs != null) null else when {
            agentId != null -> answering(workspaceId, agentId)
            modelId != null -> Answering(requireNotNull(modelChats.usable(workspaceId, modelId).id), null)
            else -> lastUsed(workspaceId, userId)
        }
        val now = OffsetDateTime.now()
        return imported.map { conv ->
            val assistantCount = conv.messages.count { it.role == "assistant" }
            val created = sessions.save(
                ChatSession(
                    workspaceId = workspaceId,
                    conversationId = UUID.randomUUID().toString(),
                    title = conv.title.trim().ifEmpty { "Imported Claude chat" }.take(TITLE_LENGTH),
                    userId = userId,
                    modelId = answering?.modelId,
                    agentId = answering?.agentId,
                    answeredBy = theirs?.key,
                    createdAt = conv.createdAt ?: now,
                    lastMessageAt = conv.updatedAt ?: conv.createdAt ?: now,
                    readAnswers = assistantCount,
                    mode = ChatMode.AUTO,
                ),
            )
            /*
             * Written with each message's own time, not through [history]: Spring AI's
             * saveAll stamps every message with now, so an imported conversation read
             * as if all of it had been said at the moment of the import (#57). The same
             * insert ChatHistoryTransfer makes for a workspace copy; a message the
             * export gave no time keeps the conversation's.
             */
            conv.messages.forEachIndexed { index, msg ->
                val at = msg.at ?: created.createdAt
                entityManager
                    .createNativeQuery(
                        """insert into SPRING_AI_CHAT_MEMORY (conversation_id, content, type, "timestamp", sequence_id) values (?1, ?2, ?3, ?4, ?5)""",
                    )
                    .setParameter(1, created.conversationId)
                    .setParameter(2, msg.content)
                    .setParameter(3, if (msg.role == "user") "USER" else "ASSISTANT")
                    .setParameter(4, java.sql.Timestamp.valueOf(at.atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime()))
                    .setParameter(5, index.toLong())
                    .executeUpdate()
            }
            val sessionId = requireNotNull(created.id)
            conv.messages.forEachIndexed { index, msg ->
                val thought = msg.thinking?.takeIf { msg.role == "assistant" && it.isNotBlank() } ?: return@forEachIndexed
                thoughts.save(
                    ChatMessageThinking(
                        chatSessionId = sessionId,
                        messageIndex = index,
                        content = thought,
                        millis = 0,
                        thoughtAt = msg.at ?: created.createdAt,
                    ),
                )
            }
            created
        }
    }

    /**
     * What a chat answers with: an agent and the model that agent thinks with,
     * or a model alone with no agent - a chat on the model; see [ModelChats].
     */
    private data class Answering(val modelId: Long, val agentId: Long?)

    /**
     * The agent somebody named, checked the way [chooseAgent] checks one.
     *
     * The same four refusals in the same words, because an agent this would
     * accept and the picker would refuse - or the other way round - is two
     * screens disagreeing about the same agent.
     */
    private fun answering(workspaceId: Long, agentId: Long): Answering {
        val agent = agents.findByIdOrNull(agentId) ?: throw ChatAgentUnusableException("That agent no longer exists")
        if (agent.workspaceId != workspaceId) {
            throw ChatAgentUnusableException("That agent belongs to another workspace")
        }
        if (!agent.enabled) throw ChatAgentUnusableException("${agent.name} is not active")
        val model = agent.modelId
            ?: throw ChatAgentUnusableException("${agent.name} has no model chosen, so it cannot answer")
        return Answering(model, agentId)
    }

    /** The agent that spoke in [llmSessionId], where it can still answer here. */
    private fun spokeIn(workspaceId: Long, llmSessionId: Long): Answering? {
        val agent = recorder.agentOf(llmSessionId)?.let { agents.findByIdOrNull(it) } ?: return null
        if (agent.workspaceId != workspaceId || !agent.enabled) return null
        return agent.modelId?.let { Answering(it, requireNotNull(agent.id)) }
    }

    /**
     * What a chat answers with when the caller named nobody: whichever agent
     * this person last chatted with in this workspace.
     *
     * ## Why it is remembered here rather than in the browser
     *
     * It is not remembered anywhere. It is *read* — off `chat_session`, which
     * already carries a user, a workspace, an agent, a model and when the chat
     * was last spoken in. Nothing new is stored because there is nothing new to
     * store, and that answer is better than either of the two this could have
     * copied.
     *
     * `recentlyOpened` keeps a trail in local storage on the argument that
     * where somebody has been is theirs and belongs to the machine they are
     * sitting at. `chat_cost_shown` went onto `app_user` on the argument that
     * watching what you spend is a decision that should follow you. This is
     * neither: it is not a preference somebody set, and it is not a trail
     * through the interface — it is a fact about the conversations that exist,
     * and the row it is a fact about is already in the database. A copy in
     * local storage would disagree with it on a second machine and go stale the
     * moment an agent is deleted; a column on `app_user` would be a second
     * place to write on every send, saying what the chat rows already said.
     *
     * ## Scope, and the first visit
     *
     * Per person and per workspace, which falls out of the query rather than
     * being decided: a workspace's agents do not exist in the next one, and
     * pointing a new chat at one of them would be pointing it at nothing.
     *
     * A workspace nobody has chatted in yet has nothing to read, and the
     * fallback is the first agent the workspace has that could answer, in the
     * order the Agents screen lists them. It used to be the first chat model,
     * which was the last place in the product that made a chat on a bare model
     * without anybody asking for one: a fresh workspace's first conversation was
     * inherently bare, whatever the interface offered (issue #295).
     *
     * ## What has since been deleted
     *
     * Read forward through the chats until one of them still names an agent that
     * could answer, rather than taking the newest and hoping. An agent that was
     * deleted, disabled, moved or left without a model fails the same four
     * checks [chooseAgent] applies, so the answer here can never be one the
     * picker would refuse — and a person whose last agent is gone gets the one
     * before it rather than an empty picker.
     *
     * A chat on a model is skipped rather than repeated. The row cannot say
     * whether somebody picked the model or the agent it was on was deleted -
     * deleting one leaves its chats on its model - and a person whose agent is
     * gone should be handed one that is still there, not its model. The page
     * that knows a model was picked says so: "+ New" from a chat on a model
     * names that model (`StartChatInput.modelId`).
     *
     * ## When there is nothing
     *
     * A workspace with no agent at all is refused, by name, rather than given
     * something. That case is new — it is what removing the bare model created —
     * and the screen answers it by saying to add an agent and offering the way,
     * which is a better answer than a conversation nothing can reply to.
     */
    /**
     * The assistant of the person's own a new chat goes to - their Claude Code,
     * their Codex: the one their last chat here was with, or where no agent of
     * the workspace could answer it, one that is connected. Null for neither.
     */
    private fun ownNext(workspaceId: Long, userId: String): OwnAssistant? {
        val bridges = own.getObject()
        val last = sessions(workspaceId, userId).maxByOrNull { it.lastMessageAt ?: it.createdAt }
        val next = OwnAssistant.ofKey(last?.answeredBy)
            // Only where one is there to answer: otherwise "add an agent" is the truer thing to say.
            ?: bridges.connected(userId)?.takeIf { agents.findByWorkspaceId(workspaceId, Sort.by("name")).none { it.enabled && it.modelId != null } }
        return next?.takeIf { bridges[it].availability().available }
    }

    private fun lastUsed(workspaceId: Long, userId: String): Answering {
        val recent = sessions(workspaceId, userId).sortedByDescending { it.lastMessageAt ?: it.createdAt }

        for (chat in recent) {
            val agent = chat.agentId?.let { agents.findByIdOrNull(it) } ?: continue
            if (agent.workspaceId == workspaceId && agent.enabled) {
                agent.modelId?.let { return Answering(it, requireNotNull(agent.id)) }
            }
        }

        val first = agents.findByWorkspaceId(workspaceId, Sort.by("name"))
            .firstOrNull { it.enabled && it.modelId != null }
            ?: throw ChatAgentMissingException()
        return Answering(requireNotNull(first.modelId), requireNotNull(first.id))
    }

    /**
     * The model a turn in this chat is answered with: the agent's as it is now.
     *
     * A chat keeps the model it began with, and every turn used that copy - so
     * an agent moved to another model, or another provider, went on calling the
     * old one in every chat it already had, and only a new chat followed the
     * change. The copy is brought up to date here, so the header, the title
     * and anything else that reads it says the same model the turn uses. A
     * chat with no agent, or an agent with no model, keeps what it has.
     */
    /**
     * The model that will answer this chat's next message, without moving the
     * chat to it: what a check made before the message is written asks.
     */
    fun modelAnswering(session: ChatSession): Long? =
        session.agentId?.let { agents.findByIdOrNull(it) }?.modelId ?: session.modelId

    private fun answeringModel(session: ChatSession): Long? {
        val current = session.agentId?.let { agents.findByIdOrNull(it) }?.modelId ?: return session.modelId
        if (current != session.modelId) {
            session.modelId = current
            sessions.save(session)
        }
        return current
    }

    @Transactional
    fun rename(id: Long, title: String): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        session.title = title.trim().ifEmpty { throw ChatTitleInvalidException() }.take(TITLE_LENGTH)
        // Named by a person now, and never renamed under them.
        session.titleGenerated = false
        return session
    }

    @Transactional
    fun setPinned(id: Long, pinned: Boolean): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        session.pinned = pinned
        return session
    }

    /**
     * How hard the chat's model thinks from the next turn on, or null for the
     * model's own setting. Checked against the model answering now, and
     * refused for one whose provider takes no effort or not this word - the
     * same refusal the model page gives. See [ChatSession.reasoningEffort].
     */
    @Transactional
    fun setReasoningEffort(id: Long, effort: String?): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val given = effort?.trim()?.ifEmpty { null }
        session.reasoningEffort = if (given == null) {
            null
        } else {
            val modelId = modelAnswering(session) ?: throw ChatModelNotChosenException()
            catalogue.heldReasoningEffort(modelId, given)
        }
        return session
    }

    /**
     * Switches how the agent works in this chat, from its next turn on - a
     * turn already running finishes as it began. [ChatMode.DEFAULT] is stored
     * as nothing, which is what a chat nobody switched holds. Issue #653.
     */
    @Transactional
    fun setMode(id: Long, mode: ChatMode): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        session.mode = mode.takeUnless { it == ChatMode.DEFAULT }
        return session
    }

    /**
     * Hands the chat to one of the workspace's agents.
     *
     * The agent's model becomes the chat's, because an agent that cannot be run
     * is not one to hand a conversation to — and a chat answering on some other
     * model would not be answering as what the screen says it is.
     *
     * [chooseModel] is the way to a model instead.
     */
    @Transactional
    fun chooseAgent(id: Long, agentId: Long): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val answering = answering(session.workspaceId, agentId)

        session.agentId = answering.agentId
        session.modelId = answering.modelId
        // An agent answers now, not the person's Claude Code.
        session.answeredBy = null
        return session
    }

    /**
     * Hands the chat to one of the workspace's chat models, to talk to
     * directly: the agent comes off and the model answers by itself, as
     * [ModelChats] makes it. A turn already running finishes as it began; the
     * next is the model's, and its session's frame is made again for it.
     */
    @Transactional
    fun chooseModel(id: Long, modelId: Long): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val model = modelChats.usable(session.workspaceId, modelId)
        session.agentId = null
        session.modelId = model.id
        // The model answers now, not the person's Claude Code.
        session.answeredBy = null
        return session
    }

    /**
     * Whoever answers [chat] as an agent: its own agent, or for a chat on a
     * model, the bare agent that model answers as ([ModelChats.agentFor]).
     * Null for a chat our side does not answer - My Claude Code - or one
     * whose agent is gone.
     */
    fun answerer(chat: ChatSession): io.mszymanski.orknux.server.agent.Agent? = when {
        chat.agentId != null -> agents.findByIdOrNull(chat.agentId!!)
        modelChats.onModel(chat) -> modelChats.agentFor(chat.workspaceId, requireNotNull(chat.modelId))
        else -> null
    }

    /** The chat answered by [assistant] of the person's own from now on; refused where it is not offered. */
    @Transactional
    fun chooseOwn(id: Long, assistant: OwnAssistant): ChatSession {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        if (!own.getObject()[assistant].availability().available) throw io.mszymanski.orknux.server.claude.ClaudeCodeUnavailableException()
        session.answeredBy = assistant.key
        session.agentId = null
        return session
    }

    /**
     * What the person said to an assistant of their own, written into the chat's
     * history as any message is. No model is asked here and nothing is recorded
     * in an LLM session: the answer is the assistant's, which keeps its own.
     */
    fun beginOwn(
        id: Long,
        text: String,
        /** Files sent with it, already checked by the caller: tied to the chat and placed under this message. */
        attachmentIds: List<Long> = emptyList(),
    ): ChatSession = requireNotNull(
        writing.execute {
            val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
            val message = text.trim()
            if (message.isEmpty() && attachmentIds.isEmpty()) throw ChatMessageEmptyException()
            val thread = history.findByConversationId(session.conversationId)
            history.saveAll(session.conversationId, thread + UserMessage(message))
            if (attachmentIds.isNotEmpty()) {
                attaching.attach(session, attachmentIds).filter { it.messageIndex == null }.forEach {
                    it.messageIndex = thread.size
                    files.save(it)
                }
            }
            session.lastMessageAt = OffsetDateTime.now()
            if (thread.isEmpty() && !session.titleGenerated) session.title = message.lineSequence().first().take(TITLE_LENGTH).ifBlank { session.title }
            sessions.save(session)
        },
    )

    /**
     * Deletes the chat and the history with it.
     *
     * The store is keyed by conversation, not by us, so it has to be told: a
     * deleted chat that left its messages behind would be a conversation nobody
     * can reach and nobody can clear.
     */
    @Transactional
    fun delete(id: Long): Boolean {
        val session = sessions.findByIdOrNull(id) ?: return false
        history.deleteByConversationId(session.conversationId)
        sessions.delete(session)
        return true
    }

    /**
     * Asks, in whatever way this chat answers, and in no transaction at all.
     *
     * The middle of a send, and the reason a send is three calls rather than
     * one. Asking a model takes as long as the model takes, and an agent's turn
     * is longer still: the loop calls tools, and every tracker tool opens its
     * own transaction because [io.mszymanski.orknux.server.mcp.IssueTools] says
     * why. A transaction held open across all of that is a connection held out
     * of the pool for a minute on Postgres — and on SQLite it is the whole
     * database, which takes one writer at a time. There the turn's transaction
     * held the write lock, the tool's `REQUIRES_NEW` asked for it on a second
     * connection, waited out the busy timeout twice over and failed at commit:
     * every tracker tool an agent called from a chat came back to the model as
     * `Unable to commit against JDBC Connection`, sixty seconds later, whatever
     * the tool had actually answered - including the sentence naming the title
     * limit, which had been composed and was then thrown away by the commit.
     *
     * So nothing here is transactional, and what has to be written is written
     * either side of it: [beginSend] before, [finishSend] after. It is the shape
     * `ChatStreamAPI` was already composed in, said once for both callers.
     */
    /**
     * @param shed what the door is lending the agent for this round - the chat's
     *   own tools, which are not the agent's and are gone when the round ends.
     *   Built by the caller rather than here, because [ChatTools] has to reach
     *   this service to file what it draws and a bean that reached back would be
     *   a cycle. It is also where `TaskLoop` builds one, and for the same
     *   reason: the thing running the loop is the thing that knows where what
     *   the model makes has to be filed.
     * @param hangup somebody who may give up on this answer while it is still
     *   being worked out, or null for the caller with nobody to walk away. Only
     *   the streaming door passes one: it is the only caller here that has a
     *   reader on the other end of a connection, and therefore the only one that
     *   can lose them.
     */
    fun ask(
        start: ChatSendStart,
        watch: RoundWatch? = null,
        shed: ToolShed? = null,
        hangup: Hangup? = null,
    ): ChatCompletion = Prompting.by(prompterOf(start)) {
        try {
            asked(start, watch, shed, hangup)
        } finally {
            // What the door's shed held back to the end of the turn, above the answer the door writes next. Chat 979.
            runCatching { shed?.settle() }.onFailure { log.warn("What a chat turn held back could not be put in the chat", it) }
        }
    }

    /**
     * Who a chat's turn is booked to in Admin > Reports: the person whose chat it
     * is, whether they typed the message or a reminder they set woke it.
     */
    private fun prompterOf(start: ChatSendStart): Prompter =
        sessions.findByConversationId(start.conversationId)?.let { Prompter(PromptSource.ORKNUX, it.userId) }
            // A turn with no chat of its own - a group chat's agent - is booked to whoever its caller says.
            ?: Prompting.current()
            ?: Prompter.NOBODY

    private fun asked(
        start: ChatSendStart,
        watch: RoundWatch?,
        shed: ToolShed?,
        hangup: Hangup?,
    ): ChatCompletion =
        run {
            /*
             * An agent may need its tools before it can answer; a bare model
             * cannot. Beside what the door lent, the tools every turn in a
             * session is lent - a note, working files, a to-do list, the clock,
             * a reminder, a watcher - the same set a step or a task takes. A
             * chat had only the scratchpads, the timer and the watchers, so
             * the agent that kept a plan in a workflow could not in a chat.
             * Lent here rather than by each door, so the streaming, blocking
             * and waking doors cannot come to lend different things. #445.
             */
            /*
             * The agent, or for a chat on a model the bare agent it answers as -
             * the same loop either way, so a model's turn is recorded, read
             * mid-turn and woken as an agent's is. See [ModelChats].
             */
            val agent = start.agentId?.let { agents.findByIdOrNull(it) }
                ?: if (start.agentId == null) chatOf(start)?.let { modelChats.agentFor(it.workspaceId, start.modelId) } else null
            if (agent == null) return@run ChatCompletion.Failed("That agent no longer exists")
            /*
             * The chat's mode, read once for the whole turn: switching it while
             * a turn runs changes the next one, never the rest of this. Plan
             * mode lends the way to present a plan and keeps back every tool
             * that changes something; auto mode lends a paragraph. Issue #653.
             */
            val mode = sessions.findByConversationId(start.conversationId)?.mode ?: ChatMode.DEFAULT
            val lent = sheds(
                shed,
                modes.shed(mode, agent, start.llmSessionId),
                sessionSheds.of(agent, start.llmSessionId),
            )
            val planning = mode == ChatMode.PLAN
            /*
             * The thinking goes into the session too, as a task's and a
             * workflow step's always has. A chat relayed it only to the page
             * that asked and kept it with the chat's own message, so the
             * session view - the one place every kind of turn is read the same
             * way - showed a chat's tool calls and answers and never what led
             * to them. A chat read back draws these lines among its calls
             * and then not on the answer as well - see [thoughtsPlaced].
             *
             * Beside a page that is watching, the line grows as the model
             * thinks. Without one it is written once the answer is in: handing
             * the loop a watch would turn a blocking request into a streaming
             * one, which is a different request rather than a quieter one.
             */
            val session = start.llmSessionId
            val name = agent.name
            /*
             * The agent's setup, written where this turn starts when it differs
             * from the last one the session holds - as a workflow step and a
             * task have always done. A chat wrote none, so its session had no
             * Agent details line to say what model, prompt and tools a turn was
             * answered under. The instructions are the system turn this turn is
             * sent with, the same string the model reads.
             */
            if (session != null) {
                val instructed = start.turns.firstOrNull { it.role == "system" }?.content
                runCatching { recorder.describeAgent(session, agentDetails.getObject().snapshot(agent, lent, instructed)) }
                    .onFailure { log.warn("The setup of agent {} could not be written into session {}", agent.id, session, it) }
            }
            val started = System.currentTimeMillis()
            try {
            if (session != null && watch != null) {
                val written = SessionThinking(session, name, recorder)
                try {
                    conversation.answer(
                        start.modelId, agent, start.turns, session, lent, Both(watch, written), hangup,
                        reasoningEffort = start.reasoningEffort,
                        readOnly = planning,
                        quiet = quiet(start, agent),
                    )
                } finally {
                    written.settle()
                }
            } else {
                conversation.answer(
                    start.modelId, agent, start.turns, session, lent, watch, hangup,
                    reasoningEffort = start.reasoningEffort,
                    readOnly = planning,
                    quiet = quiet(start, agent),
                ).also { done ->
                    if (session != null && done is ChatCompletion.Answered && done.reasoning.isNotBlank()) {
                        recorder.thoughtFor(recorder.thinking(session, name, done.reasoning), done.reasoning, done.reasoningMillis)
                    }
                }
            }
            } catch (presented: PlanPresented) {
                // The plan is drawn as its own card with the buttons; the answer only says what is being waited for.
                ChatCompletion.Answered(PLAN_WAITING, System.currentTimeMillis() - started)
            }
        }

    /** Whether prose beside the calls is kept from the reader: as this turn's progress command asked, or the agent's own level. */
    private fun quiet(start: ChatSendStart, agent: io.mszymanski.orknux.server.agent.Agent): Boolean =
        (start.progress ?: agent.chattiness) == io.mszymanski.orknux.server.agent.Chattiness.NONE

    /** The chat a turn is for, by its conversation; null for a turn with none, a group chat's. */
    private fun chatOf(start: ChatSendStart): ChatSession? = sessions.findByConversationId(start.conversationId)

    /** A round watched twice: by the page that asked, and by the session it is written into. */
    private class Both(private val first: RoundWatch?, private val second: RoundWatch) : RoundWatch {
        override fun thinking(text: String) {
            first?.thinking(text)
            second.thinking(text)
        }

        override fun answering() {
            first?.answering()
            second.answering()
        }

        override fun drew(markdown: String) {
            first?.drew(markdown)
            second.drew(markdown)
        }

        override fun filed(id: Long, filename: String, contentType: String, sizeBytes: Long) {
            first?.filed(id, filename, contentType, sizeBytes)
            second.filed(id, filename, contentType, sizeBytes)
        }

        override fun played(url: String, filename: String, contentType: String) {
            first?.played(url, filename, contentType)
            second.played(url, filename, contentType)
        }

        override fun widgets(widgets: List<io.mszymanski.orknux.server.widget.WidgetView>) {
            first?.widgets(widgets)
            second.widgets(widgets)
        }

        override fun waiting(why: String, seconds: Long, attempt: Int, of: Int) {
            first?.waiting(why, seconds, attempt, of)
            second.waiting(why, seconds, attempt, of)
        }

        override fun said(text: String) {
            first?.said(text)
            second.said(text)
        }

        /* The page's alone: the session measures and writes its own line for the round. */
        override fun thought(text: String, millis: Long) {
            first?.thought(text, millis)
        }

        override fun writing(tool: String?, chars: Int) {
            first?.writing(tool, chars)
            second.writing(tool, chars)
        }

        override fun reading(total: Long, cached: Long, processed: Long) {
            first?.reading(total, cached, processed)
            second.reading(total, cached, processed)
        }

        override fun called(at: Int, tool: String, arguments: String) {
            first?.called(at, tool, arguments)
            second.called(at, tool, arguments)
        }

        override fun returned(at: Int, result: String, failed: Boolean) {
            first?.returned(at, result, failed)
            second.returned(at, result, failed)
        }
    }

    /**
     * The first half of a send: everything settled before the model is asked.
     *
     * Split from [finishSend] because a streaming answer takes as long as the
     * model takes, and holding a database transaction open for a minute holds a
     * connection out of the pool for a minute. The user's turn is still written
     * before the call, for the same reason [send] writes it first.
     *
     * The compaction comes before the transaction, not inside it. Its summary
     * is a model call, and the call records its usage in a transaction of its
     * own - which on SQLite waited out the busy timeout for the lock this one
     * held, failed, and left its connection unusable for the next caller.
     */
    /**
     * @param images pictures sent with this message, as `data:` URLs.
     *
     * Handed to the model as part of the turn rather than described in it: a
     * model that can see is sent the picture, and one that cannot ignores the
     * part. They are not written to the history — that store keeps text, and a
     * base64 image in a conversation log is a conversation log nobody can read.
     */
    fun beginSend(
        id: Long,
        text: String,
        images: List<String> = emptyList(),
        /** Called before the summariser is asked, so the stream can say so. */
        compacting: () -> Unit = {},
        /** The files sent with this message, already claimed for the chat; they are placed under it. */
        attachmentIds: List<Long> = emptyList(),
        /**
         * Videos sent with this message, as `data:` URLs, for a model that
         * takes video - the caller has refused the message already where it
         * does not. Never written to the history, as pictures are not.
         */
        videos: List<String> = emptyList(),
        /** Sounds sent with this message, for a model that takes audio; refused already where it does not, and never written to the history. */
        audios: List<io.mszymanski.orknux.connector.model.AudioClip> = emptyList(),
    ): ChatSendStart {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        // A picture or a file is something said: only a message with nothing at all in it is refused.
        val message = text.trim()
        if (message.isEmpty() && images.isEmpty() && attachmentIds.isEmpty()) throw ChatMessageEmptyException()
        val modelId = answeringModel(session) ?: throw ChatModelNotChosenException()

        /*
         * Compacted before the turn is built rather than after one lands, so
         * the turn that would have overflowed is the one that fits. A workspace
         * that has not asked for it is untouched, which is every workspace until
         * somebody sets a threshold. Issue #286.
         */
        val compacted = workspaces.findByIdOrNull(session.workspaceId)?.let { workspace ->
            compaction.compactIfNeeded(workspace, session.conversationId, modelId, beginning = compacting)
        }

        return requireNotNull(writing.execute { recorded(id, message, images, compacted, attachmentIds, videos, audios) })
    }

    private fun recorded(
        id: Long,
        message: String,
        images: List<String>,
        compacted: Compacted?,
        attachmentIds: List<Long> = emptyList(),
        videos: List<String> = emptyList(),
        audios: List<io.mszymanski.orknux.connector.model.AudioClip> = emptyList(),
    ): ChatSendStart {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val modelId = answeringModel(session) ?: throw ChatModelNotChosenException()
        val thread = history.findByConversationId(session.conversationId)
        history.saveAll(session.conversationId, thread + UserMessage(message))
        // Placed under the message they came with, whose place is the thread's length before it was added.
        val attached = if (attachmentIds.isEmpty()) {
            emptyList()
        } else {
            files.findAllById(attachmentIds)
                .filter { it.chatSessionId == session.id && it.messageIndex == null }
                .onEach {
                    it.messageIndex = thread.size
                    files.save(it)
                }
        }
        session.lastMessageAt = OffsetDateTime.now()
        val into = recording(session)
        /*
         * Files that are not pictures, put where the agent's tools can read
         * them, and the keys said with the message - in what the model reads,
         * the session, and not in the thread the person reads back, which
         * already shows the files. See [ChatAttachmentShelf].
         */
        val shelved = into?.let { shelf.shelve(it, attached) }
        val toModel = if (shelved == null) message else "$message\n\n$shelved".trimStart()
        /*
         * A progress command asks for a level for this turn: said with the
         * message the model reads now, and not kept in the session, so the
         * turn after it is answered at the agent's own level again.
         */
        val answerer = answerer(session)
        val progress = answerer?.let {
            io.mszymanski.orknux.server.trigger.ProgressCommands.levelIn(message, briefing.markerOf(session.workspaceId))
        }
        val progressed = progress?.let { "$toModel\n\n" + io.mszymanski.orknux.server.trigger.ProgressCommands.note(it) } ?: toModel
        /*
         * A command for a skill the workspace has and this agent cannot see:
         * said with the message, so the agent answers `!boxes` with what it is
         * and how to come by it rather than "there is no such command". In what
         * the model reads, not in the thread the person reads back.
         */
        val unseen = answerer?.let { agent ->
            runCatching { ungrantedSkills.getObject().inMessage(agent, message, into) }.getOrNull()
        }
        val toModelNow = unseen?.let { "$progressed\n\n$it" } ?: progressed
        /*
         * A summary took the place of the thread's beginning, so what was sent
         * before is not what the model is to read now: dropped, and the turn is
         * built from the thread as it stands.
         */
        if (compacted != null) into?.let { prompt.reset(it) }
        // Read before the message is written into the session, or it would come
        // back as something said since and be sent twice.
        val sent = sentBefore(session, into)
        recordSaid(session, into, toModel)

        return ChatSendStart(
            modelId = modelId,
            agentId = session.agentId,
            llmSessionId = into,
            conversationId = session.conversationId,
            reasoningEffort = session.reasoningEffort,
            // The turn being sent now is built on its own rather than picked out
            // of the thread by its position, because it is no longer the last
            // thing in the list: what the tools returned goes between.
            turns = briefed(session) +
                (sent ?: (standing(session, into) + thread.map { ChatTurn(role(it), it.text.orEmpty()) } + recalled(session, into))) +
                ChatTurn("user", toModelNow, images, videos = videos, audios = audios),
            compacted = compacted,
            progress = progress,
        )
    }

    /**
     * The first half of a turn nobody typed: something arrived for the chat's
     * agent - an answer it asked for, a reminder it set - after its turn ended.
     *
     * [beginSend] without the person's message. Nothing is added to the thread:
     * what arrived is read out of the session's inbox by the conversation itself,
     * and written there as said to the agent. Null for a chat with no agent, which
     * has nothing that could have arrived, and for one whose model is gone.
     */
    fun beginWake(id: Long): ChatSendStart? = writing.execute {
        val session = sessions.findByIdOrNull(id) ?: return@execute null
        val modelId = answeringModel(session) ?: return@execute null
        if (session.agentId == null && !modelChats.onModel(session)) return@execute null
        val thread = history.findByConversationId(session.conversationId)
        val into = recording(session)
        ChatSendStart(
            modelId = modelId,
            agentId = session.agentId,
            llmSessionId = into,
            conversationId = session.conversationId,
            reasoningEffort = session.reasoningEffort,
            turns = briefed(session) +
                (sentBefore(session, into) ?: (standing(session, into) + thread.map { ChatTurn(role(it), it.text.orEmpty()) } + recalled(session, into))),
        )
    }

    /**
     * The first half of answering again a turn a restart cut off. See
     * [ChatTurnLedger].
     *
     * [beginWake] for any chat: the message being answered is in the thread
     * already, and an agent's rounds so far are in its session, so the turn is
     * built from what was written down. A chat with no agent is answered only
     * where its thread still ends on what the person said - a model's answer
     * after it means the turn was over after all. Null where there is nothing
     * to answer, or no model to answer it with.
     *
     * Pictures, videos and sounds sent with the message are not asked again:
     * they went to the model with the turn and were never written to the
     * history, as [beginSend] says. The words are.
     */
    fun beginResume(id: Long): ChatSendStart? = writing.execute {
        val session = sessions.findByIdOrNull(id) ?: return@execute null
        val modelId = answeringModel(session) ?: return@execute null
        val thread = history.findByConversationId(session.conversationId)
        // A thread that ends on an answer was answered after all - the turn's row outlived it - for an agent as for a bare model.
        if (thread.lastOrNull()?.messageType != MessageType.USER) return@execute null
        val into = recording(session)
        ChatSendStart(
            modelId = modelId,
            agentId = session.agentId,
            llmSessionId = into,
            conversationId = session.conversationId,
            reasoningEffort = session.reasoningEffort,
            turns = briefed(session) +
                (sentBefore(session, into) ?: (standing(session, into) + thread.map { ChatTurn(role(it), it.text.orEmpty()) } + recalled(session, into))),
        )
    }

    /**
     * The first half of asking the last answer again.
     *
     * [beginSend] with the question already asked. What the chat said last is
     * taken off the thread and kept as a take, and the model is handed the
     * conversation as it stood the moment before it answered — so it is
     * answering the same question rather than answering itself.
     *
     * Nothing is written into the LLM session on the way in, because nobody
     * said anything: [beginSend] records the person's turn there, and a
     * regenerate has no turn of its own to record. The answer is recorded as
     * usual by [finishSend], which is right — it was said, and a transcript
     * that hides the second attempt is a transcript that cannot explain the
     * session's own shape.
     *
     * **Whatever answers now is whatever the chat says answers now.** That is
     * the model or agent the answer was produced with, unless the picker has
     * been moved since — which is the point of moving it, and the reason
     * "regenerate on a different model" needs no second control.
     *
     * What does not come again is a picture. Images are handed to the model as
     * part of the turn and are deliberately never written to the thread — a
     * base64 image in a conversation log is a log nobody can read — and nothing
     * records which message a file arrived with, so there is nothing here to
     * put back. A regenerate asks the words again.
     */
    @Transactional
    fun beginRegenerate(id: Long): ChatSendStart {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val modelId = answeringModel(session) ?: throw ChatModelNotChosenException()

        val thread = history.findByConversationId(session.conversationId)
        val last = thread.lastOrNull()
            ?: throw ChatNothingToRegenerateException("Nothing has been said in this chat yet")
        /*
         * A chat ending on the person's own message - its turn died, was
         * stopped, or the page lost it - is answered as it stands: nothing to
         * take off and no take to keep, and retyping it was the only way out.
         */
        val unanswered = last.messageType == MessageType.USER
        if (!unanswered && last.messageType != MessageType.ASSISTANT) {
            throw ChatNothingToRegenerateException("The last thing in this chat is not an answer")
        }

        val asked = if (unanswered) thread else thread.dropLast(1)
        if (asked.none { it.messageType == MessageType.USER }) {
            throw ChatNothingToRegenerateException("There is no question here to ask again")
        }

        if (!unanswered) {
            // Kept before it comes off, so a press that turns out to have been a
            // mistake has left the answer somewhere it can be read.
            takes.save(
                ChatAnswerTake(
                    chatSessionId = requireNotNull(session.id),
                    messageIndex = thread.size - 1,
                    content = last.text.orEmpty(),
                ),
            )
            history.saveAll(session.conversationId, asked)
        }

        val into = recording(session)
        /*
         * And what the model was sent loses the answer too, with the rounds that
         * led to it - but keeps the question, pictures and all, which is asked
         * again exactly as it was.
         */
        into?.let { prompt.rewind(it) }
        return ChatSendStart(
            modelId = modelId,
            agentId = session.agentId,
            llmSessionId = into,
            conversationId = session.conversationId,
            reasoningEffort = session.reasoningEffort,
            turns = briefed(session) +
                (sentBefore(session, into) ?: (standing(session, into) + asked.map { ChatTurn(role(it), it.text.orEmpty()) } + recalled(session, into))),
        )
    }

    /**
     * Puts the answer back where asking again came to nothing.
     *
     * [beginRegenerate] takes the answer off the thread before the model is
     * called, because that is the only way to ask the same question twice. A
     * provider that then refuses would leave the conversation ending on the
     * question, with the answer readable only as a take of a turn that is no
     * longer there — which is a worse outcome than the answer somebody did not
     * like, and one they did not ask for.
     *
     * Found by where it would have sat: the take was written against the index
     * the missing answer had, and that index is now the length of the thread.
     * The newest such take is the one this call took off, and it is deleted as
     * it goes back — nothing was displaced, so there is no earlier take to
     * remember.
     */
    /**
     * "Ask again" in a chat answered by the person's own Claude Code: the last
     * thing they said, sent to their Claude Code once more - after it was not
     * connected, most often. The answer under it comes off first, kept as a
     * take as a model's regenerated answer is, so the chat ends on the
     * question again and the new answer takes its place.
     *
     * @return the chat, and the words to send.
     */
    /**
     * The files that went with the last thing the person said in chat [id]:
     * what "Send it again" to My Claude Code sends with the words, so a
     * message sent while it was not connected arrives whole once it is.
     */
    fun filesOfLastQuestion(id: Long): List<io.mszymanski.orknux.server.attachment.ChatAttachment> {
        val session = sessions.findByIdOrNull(id) ?: return emptyList()
        val at = history.findByConversationId(session.conversationId).indexOfLast { it.messageType == MessageType.USER }
        if (at < 0) return emptyList()
        return files.findByChatSessionIdOrderByUploadedAtAsc(id).filter { it.messageIndex == at }
    }

    @Transactional
    fun beginOwnAgain(id: Long): Pair<ChatSession, String> {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val thread = history.findByConversationId(session.conversationId)
        val last = thread.lastOrNull() ?: throw ChatNothingToRegenerateException("Nothing has been said in this chat yet")
        val unanswered = last.messageType == MessageType.USER
        if (!unanswered && last.messageType != MessageType.ASSISTANT) {
            throw ChatNothingToRegenerateException("The last thing in this chat is not an answer")
        }
        val asked = if (unanswered) thread else thread.dropLast(1)
        val question = asked.lastOrNull { it.messageType == MessageType.USER }?.text?.trim()
            ?.takeIf { it.isNotEmpty() } ?: throw ChatNothingToRegenerateException("There is no question here to ask again")
        if (!unanswered) {
            takes.save(ChatAnswerTake(chatSessionId = requireNotNull(session.id), messageIndex = thread.size - 1, content = last.text.orEmpty()))
            history.saveAll(session.conversationId, asked)
        }
        session.lastMessageAt = OffsetDateTime.now()
        sessions.save(session)
        return session to question
    }

    @Transactional
    fun abandonRegenerate(id: Long) {
        val session = sessions.findByIdOrNull(id) ?: return
        val thread = history.findByConversationId(session.conversationId)
        val put = takes.findByChatSessionIdOrderByIdAsc(requireNotNull(session.id))
            .lastOrNull { it.messageIndex == thread.size }
            ?: return
        history.saveAll(session.conversationId, thread + AssistantMessage(put.content))
        takes.delete(put)
    }

    /**
     * The second half: what the model finally said goes into the history.
     *
     * Read back rather than appended to what [beginSend] had, because the model
     * was thinking for a while and the thread is the source of truth for what
     * is in it.
     *
     * **And the turn's counts go onto the chat's running total, here.** This is
     * the one place an answered turn passes through - the blocking door, the
     * streaming door and a regenerate all end here - so it is the one place the
     * total can be added to without a second caller being able to forget. It is
     * also, exactly, the place a turn that failed halfway never reaches:
     * `ChatStreamAPI` gives up rather than finishing, and nothing is added,
     * which is the honest answer because a failure carries no counts to add.
     *
     * @param inputTokens what the provider charged for over the whole turn,
     *   every round of it, which is the same figure #227 puts on the answer.
     *   Nought where the provider reported nothing, and nought adds nothing.
     */
    @Transactional
    fun finishSend(
        id: Long,
        answer: String,
        thinking: String = "",
        thinkingMillis: Long = 0,
        inputTokens: Long = 0,
        outputTokens: Long = 0,
        /** How many of [inputTokens] the provider reused from its cache, where it said. */
        cachedInputTokens: Long = 0,
        /** The turn's take, [ChatGeneration.take]; null for a turn with no row, which is kept as it always was. */
        take: Int? = null,
    ) {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        /*
         * Another server took this turn over while this one went on writing it -
         * handed over as this server stopped - and that server's answer is the
         * one to keep: keeping this one too would end the chat on two answers.
         * What this one cost is still counted.
         */
        val takenOver = take != null && turns.findByIdOrNull(id)?.let { it.resumes != take } == true
        if (takenOver) {
            log.info("Chat {}'s answer was taken over by another server; this one is not kept", id)
            session.spentInputTokens += inputTokens
            session.spentOutputTokens += outputTokens
            session.spentCachedInputTokens += cachedInputTokens
            sessions.save(session)
            return
        }
        val thread = history.findByConversationId(session.conversationId)
        /*
         * A turn that said nothing writes nothing. The one there is asked the
         * person something and ended as it was told to (see [AwaitingPerson]):
         * the question's card is the turn, and an assistant message with no
         * words would be sent back to the provider in the middle of the thread
         * with every later turn - which some refuse the whole request over.
         * What it cost is still counted below.
         */
        val said = answer.isNotBlank()
        if (said) history.saveAll(session.conversationId, thread + AssistantMessage(answer))
        /*
         * And the turn is no longer one to answer again, in the same
         * transaction as the answer: a server stopped between the two would
         * otherwise answer it a second time when it came back. See [ChatTurnLedger].
         */
        if (turns.existsById(id)) turns.deleteById(id)
        /*
         * Added, never assigned.
         *
         * A regenerated answer counts on top of the one it replaced, because
         * both were paid for. #245 keeps the displaced answer as a take on the
         * ground that it was really said; it was really billed too, and a total
         * that fell when somebody pressed a button that spends money would be
         * the one thing a bill may never do.
         */
        session.spentInputTokens += inputTokens
        session.spentOutputTokens += outputTokens
        session.spentCachedInputTokens += cachedInputTokens
        // The answer's place in the thread, which is what its thinking is
        // filed under. Taken before nothing else can move it: the thread is
        // only appended to, so the turn just added sits where the old one
        // ended.
        // Filed under a message, so not where there is none to file it under.
        if (said) keepThinking(session, thread.size, thinking, thinkingMillis)
        session.lastMessageAt = OffsetDateTime.now()
        // Read off the chat rather than opened: [beginSend] has already opened
        // whatever this chat records into, and opening one here would be a
        // session for an answer whose question was never written down.
        if (said) recordAnswer(session, session.llmSessionId, answer)
    }

    /**
     * Writes a drawn picture into the chat, as the one line it is.
     *
     * [beginSend] and [finishSend] one after the other would be the obvious way
     * and would be wrong twice over: they are for a turn a chat model answered,
     * so between them they choose a model this chat may not even have, budget a
     * context window nobody is filling, and hand the description to the chat
     * model as a question it never gets to answer. A picture is complete by the
     * time it arrives here.
     *
     * What goes in is a markdown image pointing at the attachment. In the thread
     * rather than in a table of its own, which is the whole reason a picture
     * survives being drawn: the history is what the chat is read back out of,
     * and a second record of which message carried which file is a second record
     * to keep in step.
     *
     * **The description does not go in with it, and used to.** While a person
     * pressed a button to draw, what they typed was a turn they had taken and
     * belonged in the thread as one. #294 made the drawing something the agent
     * decides on inside its own round, so the description is the model's - and
     * writing it as a user turn would put words in somebody's mouth and then
     * hand them back to the model on the next send as though they had said them.
     *
     * Into the LLM session as well where this chat records into one, under the
     * name a drawing is signed with - a transcript that stops at the picture
     * cannot explain the conversation around it.
     */
    /**
     * Where the answer being written will sit in the thread: after everything
     * in it now. A file an agent attaches during its turn is filed there, so a
     * reload draws it under the answer it came with, as the open chat did.
     */
    @Transactional(readOnly = true)
    fun answerPlace(id: Long): Int {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        return history.findByConversationId(session.conversationId).size
    }

    @Transactional
    /** @return the picture's place in the thread, which the file it shows is filed under. */
    fun recordPicture(id: Long, said: String): Int {
        val session = sessions.findByIdOrNull(id) ?: throw ChatSessionNotFoundException(id)
        val thread = history.findByConversationId(session.conversationId)
        history.saveAll(session.conversationId, thread + AssistantMessage(said))
        // Counted, and counted as a picture. An image model reports no tokens,
        // so a drawing that only touched the two token columns would leave them
        // where they were and read as a turn that cost nothing.
        session.spentPictures += 1
        session.lastMessageAt = OffsetDateTime.now()

        recording(session)?.let { recorder.agentSaid(it, PICTURE_ACTOR, said) }
        return thread.size
    }

    /**
     * The session this chat records into, opened the first time it needs one.
     *
     * Two ways a chat comes to have one. It was opened from a session's page,
     * in which case it is continuing somebody else's conversation and the
     * pointer was set before it existed. Or it has an agent, in which case it
     * needs one of its own - because an agent calls tools, and what a tool
     * returned has nowhere else to survive the round it was fetched in. Without
     * that, the second question about a lookup is answered out of the model's
     * own account of the first.
     *
     * A chat on a model gets one too. It calls no tools, but it answers
     * through the same loop as the bare agent it stands for (see
     * [ModelChats]), and that loop is what reads a message written mid-turn,
     * keeps what the model was sent to send again, and wakes the chat - all
     * of it through the session. Where the rule this bends - that a chat
     * computes no key - is bent, it is bent as narrowly as it can be: the key
     * is the conversation id, which is this chat's and nothing else's, so
     * nothing can arrive at it by accident and it is plainly not pretending to
     * be a shared conversation.
     *
     * Opened on the first send rather than when the chat is started, because an
     * agent can be chosen at any point in a chat's life and a chat that never
     * gets one should cost nothing.
     */
    /**
     * The session a review of this chat is booked to, or null for a chat with
     * neither a session nor an answer. A chat with a bare model never needed one - see
     * [recording] - so it is opened here, on the same key, the first time the
     * person reviews it.
     */
    fun reviewSession(chat: ChatSession): Long? {
        // A chat that keeps a session has been answered in it, carried lines included.
        chat.llmSessionId?.let { return it }
        if ((answersIn(listOf(chat.conversationId))[chat.conversationId] ?: 0) == 0) return null
        return recorder.open(chat.workspaceId, CHAT_PREFIX, chat.conversationId)
            .also { chat.llmSessionId = it; sessions.save(chat) }
    }

    /**
     * The session a question put in this chat is kept in - the one the chat
     * already has, or its own opened on the same key where it has none, as
     * [reviewSession] opens one. A My Claude Code chat records no turns, so
     * until its Claude Code asks something it has no session at all; a
     * question card belongs to a session, which is where the page reads its
     * questions from. Null where there is no such chat.
     */
    fun questionSession(id: Long): Long? = writing.execute {
        val chat = sessions.findByIdOrNull(id) ?: return@execute null
        chat.llmSessionId ?: recorder.open(chat.workspaceId, CHAT_PREFIX, chat.conversationId)
            .also { chat.llmSessionId = it; sessions.save(chat) }
    }

    /**
     * The session a goal on this chat runs in: the one its turns are recorded
     * in, opened the way the first turn would open it where none is yet. Null
     * for a chat with no agent, which has no turns to judge.
     */
    fun goalSession(id: Long): Long? = writing.execute {
        val chat = sessions.findByIdOrNull(id) ?: return@execute null
        recording(chat)?.also { sessions.save(chat) }
    }

    private fun recording(chat: ChatSession): Long? {
        chat.llmSessionId?.let { return it }
        if (chat.agentId == null && !modelChats.onModel(chat)) return null
        return recorder.open(chat.workspaceId, CHAT_PREFIX, chat.conversationId)
            .also { chat.llmSessionId = it }
    }

    /**
     * What this chat's tools returned lately, to go in front of the model.
     *
     * Between the thread and the question rather than inside the thread. The
     * thread is what was said and is appended to for ever; a result put in it
     * would be paid for on every send from then on, with nothing able to drop
     * the oldest one. Read from the session instead, it is bounded, newest
     * first, and assembled fresh each time - which is what lets a chat carry
     * data it could not afford to carry as history.
     */
    private fun recalled(chat: ChatSession, into: Long?): List<ChatTurn> =
        into?.let { recorder.recalled(it, budget(chat)) }.orEmpty()

    /**
     * What the chat's agent wrote down for itself and the to-do list it is
     * working down, as a user turn at the head of a conversation rebuilt from
     * the thread - as a step, a task and a watcher's follow-up put it. Never in
     * the system turn, where writing a note would change every message after
     * it; where what was sent is kept, the calls that wrote them are in it and
     * this is not added. Empty for a chat with no agent, which has neither.
     */
    private fun standing(chat: ChatSession, into: Long?): List<ChatTurn> =
        if (chat.agentId == null) {
            emptyList()
        } else {
            listOfNotNull(sessionSheds.standing(into)?.let { ChatTurn("user", it) })
        }

    /**
     * What the person said, into the session this chat is continuing.
     *
     * Under their own name rather than the chat's title, because a transcript
     * that cannot say who spoke is not a transcript — and the point of this is
     * that a later run reading the session finds what a person told it, not
     * another line from an agent.
     *
     * Written before the model is asked, for the same reason the user's turn
     * goes into the history first: a provider that fails should leave the
     * session holding what was actually said.
     */
    private fun recordSaid(session: ChatSession, into: Long?, said: String) {
        into?.let { recorder.userSaid(it, session.userId, said) }
    }

    /**
     * And what answered, once the answer is whole.
     *
     * Only for a bare model. An agent's answer is already written by
     * [AgentConversation] as its round ends — tool calls and all, which is a
     * record this could not produce — and writing it again here would put every
     * agent answer in the session twice. A bare model has no such round, so
     * nothing else would ever write the line.
     *
     * Called from the end of a send rather than from the stream, so an answer
     * that arrives in eighty pieces is one line in the transcript rather than
     * eighty.
     */
    private fun recordAnswer(session: ChatSession, into: Long?, answer: String) {
        if (into == null) return
        // A chat on a model answers through the same loop, which wrote the line already.
        if (session.agentId != null || modelChats.onModel(session)) return
        val named = session.modelId?.let { catalogue.model(it) }?.name ?: FALLBACK_ACTOR
        recorder.agentSaid(into, named, answer)
    }

    /** Spring AI's types, in the words a provider's API uses. */
    private fun role(message: Message): String = when (message.messageType) {
        MessageType.USER -> "user"
        MessageType.ASSISTANT -> "assistant"
        MessageType.SYSTEM -> "system"
        MessageType.TOOL -> "tool"
    }

    private companion object {
        /** A turn that ended on a plan put to the person says only what it is waiting for. */
        const val PLAN_WAITING = "I've put the plan to you above. I'll carry it out once you approve it."

        val log = LoggerFactory.getLogger(ChatService::class.java)

        /** Matches the column. */
        const val TITLE_LENGTH = 200

        /** What a bare model's answer is signed with once the model it named is gone. */
        const val FALLBACK_ACTOR = "model"

        /**
         * The role an agent's own lines read under, in both a thread and a
         * session. Named because [carried] steps over one and never over
         * anybody else's.
         */
        const val AGENT_ROLE = "assistant"
        /** An attachment's key in the note a mid-turn message carries, by its id. */
        private val ATTACHED_KEY = Regex(Regex.escape(io.mszymanski.orknux.server.attachment.ChatAttachmentShelf.KEY_PREFIX) + "(\\d+)")

        const val USER_ROLE = "user"

        /**
         * Who a drawn picture is signed by in a transcript.
         *
         * Not the chat's model: the chat's model did not draw it, and a
         * transcript that says it did is a transcript that would have somebody
         * looking for the picture in the wrong provider's bill.
         */
        const val PICTURE_ACTOR = "image model"

        /**
         * What a chat's own session is namespaced under.
         *
         * So the list of sessions says which of them are one chat's private
         * record and which are conversations an agent is having across runs.
         * The two are read very differently and there is nothing else on the
         * row to tell them apart.
         */
        const val CHAT_PREFIX = "chat"
    }

    /**
     * The system turn a chat with an agent opens with.
     *
     * A list rather than a nullable turn so both send paths can prepend it
     * without either having to ask whether there is one — for a chat with a bare
     * model it is simply empty.
     */
    private fun briefed(session: ChatSession): List<ChatTurn> {
        val agent = answerer(session) ?: return emptyList()
        val said = briefing.of(agent) ?: return emptyList()
        return listOf(ChatTurn("system", said))
    }
}

/**
 * One message out of the history.
 *
 * [actor] is who said it in the session this chat is continuing, and is null
 * for everything the chat said itself. Null is therefore also the boundary: the
 * turns that were already there when the chat opened, and the ones said since.
 */
data class ChatMessage(
    val role: String,
    val content: String,
    val actor: String? = null,
    /**
     * What this answer said the earlier times it was given, oldest first, for
     * an answer that has been asked for again. Empty for every other line.
     *
     * The one that stands is [content] and is not in here: this is what a
     * regenerate displaced, kept so that pressing the button is not a way of
     * losing the answer somebody was about to keep.
     */
    val takes: List<String> = emptyList(),
    /**
     * What the model thought on its way to this answer, or null where it
     * thought nothing anybody kept.
     *
     * Null rather than empty, and the difference is drawn: a model that emits
     * no reasoning gets no container at all, rather than an empty one asserting
     * there was thinking to see.
     *
     * Never part of [content]. That is the whole arrangement rather than a
     * detail - the copy control, the speech model and the next turn's prompt
     * all read the content, and they are correct because the string they read
     * does not hold this, not because three places remember to strip it.
     */
    val thinking: String? = null,
    /**
     * How long that thinking went on for, or null where nobody measured it.
     *
     * Null rather than nought, and never the turn's own time: the turn is
     * already reported on the answer's disclosure, and a screen showing two
     * numbers that look like the same measurement and are not is worse than one
     * that shows a number less.
     */
    val thinkingMillis: Long? = null,
    /**
     * When it was sent, as ISO-8601, or null where nobody wrote it down.
     *
     * The store has carried a timestamp per line since the table was made; this
     * is the first thing to read it back. Null covers lines carried in from the
     * LLM session a chat continues - they were said before this chat existed,
     * and inventing a time for them would be worse than none. Issue #323.
     */
    val at: String? = null,
    /**
     * The files this message came with: what the person sent with it, or what
     * the agent's side filed during the turn this answer ends.
     */
    val attachments: List<io.mszymanski.orknux.server.attachment.ChatAttachment> = emptyList(),
    /**
     * For a call, the page of the item it named - a run it started, an issue it
     * filed - read off what it returned; null for every other line. Issue #660.
     */
    val link: ItemLink? = null,
    /**
     * For a call, what it got back, as the session recorded it - trimmed by the
     * recorder rather than every byte - or null where nothing was recorded.
     */
    val result: String? = null,
) {
    constructor(message: Message) : this(message.messageType.name.lowercase(), message.text.orEmpty())
}

/**
 * What a send needs before the model is called.
 *
 * [agentId] is set when an agent is answering, and null for a chat on a model,
 * which answers as the bare agent [ModelChats] makes for the turn.
 */
data class ChatSendStart(
    val modelId: Long,
    val conversationId: String,
    val turns: List<ChatTurn>,
    val agentId: Long? = null,
    /**
     * The LLM session this round is recorded into, or null for a chat
     * continuing none. Carried here for the same reason [agentId] is: the
     * streaming endpoint runs outside the transaction that read the chat and
     * cannot ask it again.
     */
    val llmSessionId: Long? = null,
    /**
     * What compaction did to this conversation on the way in, or null.
     *
     * Carried out to the stream because the chat has to say it. Everything else
     * this feature does is invisible by design - messages are replaced by a
     * summary and the old ones are gone - and invisible is exactly how a person
     * comes to believe the product lost their conversation.
     */
    val compacted: Compacted? = null,
    /**
     * The effort the chat's composer chose over the model's own, or null for
     * the model as configured. Carried for the reason [agentId] is. See
     * [ChatSession.reasoningEffort].
     */
    val reasoningEffort: String? = null,
    /**
     * How much the agent says while it works, where the message asked for a
     * level with a progress command - for this turn only; null for the agent's
     * own. See [io.mszymanski.orknux.server.trigger.ProgressCommands].
     */
    val progress: io.mszymanski.orknux.server.agent.Chattiness? = null,
)
