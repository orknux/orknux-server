package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.server.llm.SessionEventDue
import io.mszymanski.orknux.server.llm.SessionInbox
import io.mszymanski.orknux.workflow.execution.ExecutionStepRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A chat whose agent is owed something starts a turn on its own.
 *
 * Something arrived for the chat's agent after its turn ended - an agent it
 * asked answering, a reminder it set coming due - and nobody is typing. So the
 * server asks the agent itself: the same three calls a person's message is
 * answered with, with nothing added to the thread, because what arrived is read
 * out of the session's inbox by the conversation and written there as said to
 * the agent. What it answers goes into the chat like any other answer.
 *
 * Not while a turn is being answered on that chat: that turn reads the inbox
 * between its rounds by itself. And one at a time per chat, so two things
 * arriving together wake it once.
 */
@Component
class ChatWake(
    private val chats: ChatSessionRepository,
    private val service: ChatService,
    private val chatTools: ChatTools,
    private val generations: ChatGenerations,
    private val inbox: SessionInbox,
    private val steps: ExecutionStepRepository,
    /** The page a tool call named, for the `called` frame. Issue #660. */
    private val links: ItemLinks,
    /** Where a turn answered again is let go of when there turns out to be nothing to answer. */
    @param:org.springframework.context.annotation.Lazy private val ledger: ChatTurnLedger,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Chats a woken turn is running on, so a second event does not start another. */
    private val waking = ConcurrentHashMap.newKeySet<Long>()

    /** Off the thread that posted: that is an ask finishing, or the sweep. */
    private val turns: ExecutorService = Executors.newCachedThreadPool { Thread(it, "chat-wake").apply { isDaemon = true } }

    /*
     * What arrived while a turn was being answered is read by that turn - unless
     * it arrived after the turn's last round. A person writing just as the agent
     * finished left a message nothing read until the sweep came round, so a
     * turn ending with something unread wakes the chat at once.
     */
    init {
        generations.whenIdle { chatId -> answerUnread(chatId) }
    }

    /** Wakes [chatId] where something in its session's inbox is unread and due. */
    private fun answerUnread(chatId: Long) {
        val session = chats.findById(chatId).orElse(null)?.llmSessionId ?: return
        if (inbox.nextDue(session)?.let { !it.isAfter(java.time.OffsetDateTime.now()) } == true) {
            due(SessionEventDue(session))
        }
    }

    /**
     * A woken turn has ended and this chat is no longer [waking]. Its own
     * release told the idle listeners while the chat was still marked, so
     * [due] stood back - and a message written into the turn after its last
     * round was left for nobody. Asked again here, once the mark is gone; only
     * after a turn that ran ([began] set), since one that found nothing to
     * answer would find nothing again.
     */
    private fun woke(id: Long, began: java.time.OffsetDateTime?) {
        waking.remove(id)
        if (began == null || generations.answering(id)) return
        runCatching {
            val session = chats.findById(id).orElse(null)?.llmSessionId ?: return@runCatching
            // Only what arrived during the turn: something it was handed and left unread would wake it for ever.
            if (inbox.dueSince(session, began)) due(SessionEventDue(session))
        }.onFailure { log.warn("Chat {} could not be looked at after its woken turn: {}", id, it.message) }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun due(event: SessionEventDue) {
        val chat = chats.findFirstByLlmSessionId(event.sessionId) ?: return
        /*
         * A run's conversation is the run's, with a chat open on it or not:
         * what arrives there - an agent it asked answering, a reminder, a
         * watcher - wakes the run's agent, whose answer goes on to the run's
         * next node. The chat answers what a person types into it, and nothing
         * else.
         *
         * It used to stand back for a watcher only. "Continue in chat" on a
         * Slack thread's session then made every answer start two turns - this
         * one and the parked step's - which did the same work twice, doubled
         * the rate-limit failures, and when the step's turn failed the chat's
         * carried on and answered into a page nobody had open: the thread
         * heard nothing for twenty minutes, until somebody asked whether it
         * had finished. WatcherFollowUp and SessionWake take all of it now.
         */
        if (steps.existsBySessionId(event.sessionId)) return
        val id = requireNotNull(chat.id)
        if (generations.answering(id) || !waking.add(id)) return
        turns.execute {
            var began: java.time.OffsetDateTime? = null
            try {
                began = answer(id)
            } catch (failure: Exception) {
                log.warn("Chat {} could not be woken: {}", id, failure.message)
            } finally {
                woke(id, began)
            }
        }
    }

    /**
     * Answers again a turn a restart cut off - see [ChatTurnLedger]. As a
     * woken turn, so a page open on the chat picks it up the way it picks up
     * any turn the server started by itself. False where it could not be
     * started at all; true once it is on its way, whatever it then comes to.
     */
    fun resume(id: Long): Boolean {
        if (generations.answering(id) || !waking.add(id)) return true
        return try {
            turns.execute {
                var began: java.time.OffsetDateTime? = null
                try {
                    began = answer(id, resumed = true)
                } catch (failure: Exception) {
                    log.warn("Chat {}'s cut-off answer could not be answered again: {}", id, failure.message)
                } finally {
                    woke(id, began)
                }
            }
            true
        } catch (refused: java.util.concurrent.RejectedExecutionException) {
            waking.remove(id)
            false
        }
    }

    /** The woken turn itself; when it began where one was asked of the model, null where there was nothing to answer. */
    private fun answer(id: Long, resumed: Boolean = false): java.time.OffsetDateTime? {
        val began = java.time.OffsetDateTime.now()
        // Followable like a turn somebody asked for, so a page open on this chat
        // - or opened on it while this is being written - sees it arrive (#201).
        // Claimed before the turn is built, and only where the chat is idle: a
        // person's send arriving while this was being built used to start a
        // second turn beside it.
        val generation = ChatGeneration(woken = true)
        if (!generations.registerIfIdle(id, generation)) return null
        val start = try {
            if (resumed) service.beginResume(id) else service.beginWake(id)
        } catch (failure: Exception) {
            generations.withdraw(id, generation)
            throw failure
        }
        val chat = start?.let { chats.findById(id).orElse(null) }
        if (start == null || chat == null) {
            generations.withdraw(id, generation)
            // Nothing left to answer: the turn is over, and nothing should look for it again.
            if (start == null && resumed) ledger.ended(id)
            return null
        }
        val watch = generation.watch(links)
        try {
            when (val said = service.ask(start, watch, chatTools.shed(chat, watch), generation.hangup)) {
                is ChatCompletion.Answered -> {
                    service.finishSend(
                        id, said.content, said.reasoning, said.reasoningMillis, said.inputTokens, said.outputTokens,
                        said.cachedInputTokens,
                        take = generation.take,
                    )
                    generation.post("chunk", mapOf("text" to said.content))
                }
                is ChatCompletion.Failed -> {
                    /*
                     * Stopped on purpose - Stop pressed, which hangs the turn up - is not a failure: the typed
                     * path says nothing of it either. A goal's iteration stopped this way showed "Nobody was left
                     * to read the answer" in red under the conversation.
                     */
                    if (generation.hangup.hungUp) {
                        log.debug("Chat {} woke and was stopped while answering", id)
                    } else {
                        log.warn("Chat {} woke and could not answer: {}", id, said.reason)
                        // Said to a page following it, as a turn somebody sent says its failure.
                        if (!ledger.stopping) generation.post("error", mapOf("reason" to said.reason))
                    }
                }
                is ChatCompletion.CalledTools -> Unit
            }
        } finally {
            generations.release(id, generation)
        }
        return began
    }
}
