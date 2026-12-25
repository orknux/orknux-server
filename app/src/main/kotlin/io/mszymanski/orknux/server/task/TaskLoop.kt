package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.usage.PromptSource
import io.mszymanski.orknux.server.usage.Prompter
import io.mszymanski.orknux.server.usage.Prompting
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentConversation
import io.mszymanski.orknux.server.chat.Interjections
import io.mszymanski.orknux.server.chat.RoundWatch
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionMemoryBudgets
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.OffsetDateTime
import kotlin.concurrent.withLock

/**
 * How far a task got in one go, as whatever is carrying it needs to know.
 *
 * The same three answers a workflow step gives — it did some work, it is parked
 * and here is when to come back, or there is nothing further to do — because
 * they are the same three answers, and the engines above this were written
 * against them.
 */
sealed interface TaskTurn {

    /** A turn was taken and the task is still going. Ask again straight away. */
    data object Working : TaskTurn

    /** Stopped for a person. Ask again after this, and not before. */
    /** [retry]: parked over a model that could not be reached, to be tried again [after]; otherwise waiting for a person. */
    data class Parked(val after: Duration, val retry: Boolean = false) : TaskTurn

    /**
     * Held, and not for a person: its agent or its model is switched off. The
     * task is still RUNNING on its row; ask again after this, or when nudged.
     * Issue #40. Its own answer rather than [Parked] because an engine tells a
     * parked task from a working one by its status, and this one has not moved.
     */
    data class Paused(val after: Duration) : TaskTurn

    /** Finished, failed, given up on or stopped. Nothing further to ask. */
    data object Over : TaskTurn

    /**
     * No free place for a turn yet, so the task is Queued. Ask again after this
     * - or sooner, where the engine hears that a place has come free. Issue #41.
     */
    data class Queued(val after: Duration) : TaskTurn
}

/**
 * One turn of a task, and everything that decides whether there is another.
 *
 * A turn is one round of the ordinary agent conversation — the same
 * [AgentConversation] a chat and a workflow's agent node go through, with the
 * same tool loop inside it, writing into the same LLM session. What this adds is
 * the outer loop: it decides what to put in front of the model, what the answer
 * meant, whether the task may have another go, and what to do when the agent
 * stops to ask a person something.
 *
 * **The task's memory is the session, not this class.** Nothing is carried in a
 * field between two turns; each one rebuilds what the model sees out of
 * `llm_session_event`. That is what lets a task be picked up by another process
 * after a restart with nothing lost, and it is why the loop can be re-entered by
 * a Temporal activity that may be delivered twice.
 *
 * It holds no transaction. A turn calls a model and then whatever tools that
 * model asks for, which can be minutes; a database connection held for that long
 * is one nobody else has. Every write here is its own.
 */
@Service
class TaskLoop(
    private val tasks: TaskRepository,
    private val rows: TaskRowWrites,
    private val requests: TaskRequestRepository,
    private val messages: TaskMessageRepository,
    private val conversation: AgentConversation,
    private val briefings: AgentBriefing,
    private val sessions: LlmSessionRecorder,
    private val budgets: SessionMemoryBudgets,
    private val worker: TaskWorker,
    private val tools: TaskTools,
    /** The tools every turn in a session is lent; see [io.mszymanski.orknux.server.chat.SessionSheds]. */
    private val sessionSheds: io.mszymanski.orknux.server.chat.SessionSheds,
    /** save_artifact whatever the agent's list says; see [TaskArtifacts]. */
    private val artifacts: TaskArtifacts,
    /** The agent's setup, written into the log where it changes; see [AgentDetails]. #391, #441. */
    private val agentDetails: io.mszymanski.orknux.server.agent.AgentDetails,
    private val news: TaskNewsDesk,
    /** How long a turn stood in line for a full box, which is not charged to the task. Issue #43. */
    private val boxSlots: io.mszymanski.orknux.server.box.BoxSlots,
    /** The box sessions a task leaves behind are closed when it ends. Issue #43. */
    private val boxSessions: io.mszymanski.orknux.server.box.TaskBoxSessions,
    private val properties: TaskProperties,
    /** What the task's model was sent, sent again as it was; see [io.mszymanski.orknux.server.llm.SessionPrompt]. */
    private val prompt: io.mszymanski.orknux.server.llm.SessionPrompt,
    /** How many times, and how long, a task waits for a model it could not reach. */
    private val tuning: io.mszymanski.orknux.server.tuning.Tuning,
    /** The issue a task was started from, so its pull request can be hung on it by number. */
    private val issues: io.mszymanski.orknux.server.issue.IssueRepository,
    /** The turn in flight, so stopping the task stops it; see [TaskHangups]. */
    private val hangups: TaskHangups,
    /** Whether this process is stopping, and when it last came up; see [TaskShutdown]. */
    private val shutdown: TaskShutdown,
    /** Where a task's last word was written, to tell a task a restart left behind. */
    private val sessionRows: io.mszymanski.orknux.server.llm.LlmSessionRepository,
    /** Recent session events, to detect repeated plain-text turns with no progress. Issue #106. */
    private val sessionEvents: LlmSessionEventRepository,
    /** Whether the agent or the model is switched off, which holds the task rather than failing it. #40. */
    private val pauses: TaskPauses,
    /** Moves the issue a task came from when the task ends; see [IssueTaskOutcome]. */
    private val outcomes: IssueTaskOutcome,
    /** Where a turn gets its place, or does not and the task is Queued. Issue #41. */
    private val bulkheads: io.mszymanski.orknux.server.agent.Bulkheads,
) {

    /** Whether the queue as a restart left it has been read back into [bulkheads]. */
    private val seeded = java.util.concurrent.atomic.AtomicBoolean(false)
    private val seeding = java.util.concurrent.locks.ReentrantLock()

    /**
     * Takes the task one turn further, or says why it did not.
     *
     * Safe to call on a task in any state, including one that is already over:
     * a Temporal activity is delivered at least once, and a second delivery must
     * not start a finished task again.
     */
    fun advance(taskId: Long): TaskTurn {
        val task = tasks.findByIdOrNull(taskId) ?: run {
            bulkheads.forget(taskId)
            return TaskTurn.Over
        }

        when (task.status) {
            TaskStatus.DONE, TaskStatus.FAILED, TaskStatus.STOPPED -> {
                // Over, so it is not in the queue for a place any longer.
                bulkheads.forget(taskId)
                return TaskTurn.Over
            }

            TaskStatus.WAITING -> return waiting(task)

            // A queued task asks for a place below and takes it as running (#41); a running one may be one a restart cut off (#28).
            TaskStatus.QUEUED -> Unit

            TaskStatus.RUNNING -> restarted(task)
        }

        /*
         * Its agent, or its model, is switched off: not a turn, and not a
         * failure. The task stands where it is - nothing is written on its row,
         * because the fact is the agent's and is read from there - and whatever
         * carries it looks again later, or at once when the agent is switched
         * on. Before the allowance is checked, so a held task is not also
         * reported out of turns. Issue #40.
         */
        pauses.holding(task)?.let {
            // Held, so it is not asking for a place: left in the queue it would keep the head of it,
            // and every task behind it, until its silence was noticed. It keeps the time it began to
            // wait, so it comes back where it stood. Issues #40 and #41.
            bulkheads.forget(taskId)
            return TaskTurn.Paused(pauses.pollFor(task))
        }

        spent(task)?.let { return end(task, TaskStatus.FAILED, it, said = null) }

        /*
         * A place for the turn, or the queue. Issue #41.
         *
         * The server runs only so many agent turns at once (Admin, Settings,
         * Bulkheads). A task past that used to wait inside the turn for a
         * couple of minutes and then fail, with the page reading Working all
         * the while. It does not wait here and it does not fail: the task
         * becomes Queued, says why, and is asked again when a place frees -
         * first in, first out, and after any person who is waiting for one.
         */
        seedQueue()
        val since = task.queuedAt ?: OffsetDateTime.now()
        return bulkheads.taskTurn(taskId, since, { why -> queue(task, since, why) }) { turn(taskId) }
    }

    /** The turn itself, once there is a place for it. */
    private fun turn(taskId: Long): TaskTurn {
        // Running from here, and no longer waiting for a place. Not if somebody
        // stopped it while it waited, which is not for this to undo.
        if (tasks.place(taskId, OffsetDateTime.now()) == 0) return TaskTurn.Over
        val task = tasks.findByIdOrNull(taskId) ?: return TaskTurn.Over

        return try {
            take(task)
        } catch (parked: TaskParked) {
            park(task, parked)
        } catch (finished: TaskFinished) {
            /*
             * Not finished if somebody said something first.
             *
             * A message is read at the top of a turn, and for a task that does
             * its work inside one turn there is never a second top to read it
             * at: the agent calls its tools to a conclusion, calls task_done,
             * and a correction sent thirteen seconds in is still sitting
             * unread when the row goes to DONE. That is the shape most tasks
             * have, so the box was taking words nothing would ever look at.
             *
             * So finishing is where the last check happens. What was said is
             * put in front of the agent and it is given the turn it would
             * otherwise not have had, which is the promise the screen makes -
             * a message sent before the task ends is read before it ends. The
             * summary it just wrote is dropped, deliberately: it describes work
             * done without knowing what was wanted, and the agent writes
             * another when it calls task_done again. Nothing loops, because
             * what was delivered is marked delivered.
             */
            // The model was reached to call task_done, so any run of waits for it is over.
            if (!reached(task)) return TaskTurn.Over
            reconsider(task) ?: end(task, TaskStatus.DONE, "finished", finished.summary, finished.delivered)
        } catch (unrunnable: TaskNotRunnableException) {
            // The agent was deleted, or its model is gone. Not something
            // another turn will fix, and not a failure of the model. One
            // switched off between the look above and the worker's is held.
            pauses.holding(task)?.let { TaskTurn.Paused(pauses.pollFor(task)) }
                ?: end(task, TaskStatus.FAILED, unrunnable.message ?: "it could not be run", said = null)
        }
    }

    /**
     * Says in the task's log that this turn is one taken again: the one before
     * it ran past the step timeout, or its worker went, and was stopped first.
     * Otherwise the log shows a turn starting over with nothing to say why - and
     * the agent, reading it, works out for itself where it was. Issue #129.
     */
    fun retried(taskId: Long, after: String) {
        val session = tasks.findByIdOrNull(taskId)?.sessionId ?: return
        sessions.note(session, if (after == TaskWorkflowImpl.RETRIED_TIMEOUT) RETRIED_TIMEOUT else RETRIED_FAILURE)
        log.info("Task {} takes a turn again after the last one was written off ({})", taskId, after)
    }

    /**
     * Tells the agent, once, that the server restarted since it last spoke.
     *
     * A task that is RUNNING and whose log has not been written to since this
     * process came up is one a restart cut off: the turn it was on is lost, and
     * so may be every box session it opened - a box lives in the process or the
     * container the server held, and `session not found` is what it will meet.
     * Said in the log as a turn from the machinery, so it is the newest thing the
     * model reads. Writing it moves the log's last line past the start, which is
     * what makes it once. Issue #28.
     */
    internal fun restarted(task: Task) {
        val up = shutdown.startedAt
        val session = task.sessionId ?: return
        val last = sessionRows.findByIdOrNull(session)?.lastEventAt ?: return
        if (!last.isBefore(up)) return
        boxSessions.reconcileDeadLocal(session)
        val checkpoint = boxSessions.latestCheckpoint(session)
        val notice = if (checkpoint != null) {
            "$RESTARTED A live handover checkpoint (${checkpoint.key}, ${checkpoint.filename}) was preserved before the restart; " +
                "opening a new box session with orkbox_open will automatically restore your committed work once. " +
                "Verify what was already pushed or delivered before repeating any external side effect."
        } else {
            RESTARTED
        }
        sessions.userSaid(session, TASK, notice)
        log.info("Task {} was cut off by a restart and carries on (checkpoint={})", task.id, checkpoint?.key)
    }

    /**
     * No place for the turn: the task is Queued, from [since], and asks again soon.
     * Not a failure and not a turn spent. Nothing is written into the session -
     * the task page says why, from [io.mszymanski.orknux.server.agent.Bulkheads].
     */
    private fun queue(task: Task, since: OffsetDateTime, why: String): TaskTurn {
        val taskId = requireNotNull(task.id)
        if (tasks.queue(taskId, since) == 0) return TaskTurn.Over
        if (task.queuedAt == null) log.info("Task {} is queued: {}", taskId, why)
        return TaskTurn.Queued(QUEUE_POLL)
    }

    /**
     * Reads the queue as a restart left it into [io.mszymanski.orknux.server.agent.Bulkheads],
     * once, so tasks come back in the order they were waiting in and not in the
     * order the engine happens to pick them up.
     */
    private fun seedQueue() {
        if (seeded.get()) return
        // Whoever asks meanwhile waits for it: marked done before it was, the second task to ask found the queue empty
        // and took the place of one that had waited longer.
        seeding.withLock {
            if (seeded.get()) return
            runCatching {
                bulkheads.seed(tasks.waitingForAPlace().mapNotNull { one -> one.queuedAt?.let { requireNotNull(one.id) to it } })
            }.onSuccess { seeded.set(true) }
        }
    }

    /**
     * Another turn, where the agent tried to finish with something unread.
     *
     * Null when there was nothing waiting, which is the ordinary case and means
     * the caller should let the task end.
     */
    private fun reconsider(task: Task): TaskTurn? {
        val taskId = requireNotNull(task.id)
        val session = task.sessionId ?: return null
        if (messages.findByTaskIdAndDeliveredAtIsNullOrderBySentAtAscIdAsc(taskId).isEmpty()) return null

        deliver(taskId, session)
        sessions.userSaid(session, TASK, RECONSIDER)
        log.debug("Task {} was told something before it could finish, so it takes another turn", taskId)
        return TaskTurn.Working
    }

    /** One round of the agent's own conversation, and what its answer meant. */
    private fun take(task: Task): TaskTurn {
        val taskId = requireNotNull(task.id)
        val session = task.sessionId ?: return end(task, TaskStatus.FAILED, "its log is gone", said = null)
        val working = worker.of(task)
        val agent = working.agent
        val budget = budgets.budget(agent.memoryShare, task.workspaceId, working.modelId)

        /*
         * What this turn lends the agent beside its own tools. Built before the
         * setup is written down, because the account of it names what was lent
         * as well as what was granted (#446), and before the turns so the log
         * opens with the setup its words were said under.
         */
        val shed = io.mszymanski.orknux.server.chat.sheds(
            // Drawing and linking are two decisions; see the shed.
            tools.shed(task, mayLink = agent.pictureLinkAccess, blocked = agent.blockedTools.toSet(), agent = agent),
            /*
             * The tools every turn in a session is lent - a note, working
             * files, a to-do list, the clock, a reminder, a watcher - taken
             * whole, so a task cannot come to have different ones from a
             * step or a chat. A task is the longest job here, many turns
             * over hours, so it is where they earn their keep most.
             */
            sessionSheds.of(agent, session),
            // Somewhere a finished file goes, whatever the agent's list says.
            artifacts.shed(agent, session),
        )

        /*
         * The standing instructions this turn is answered under, composed once:
         * the same string goes into the system turn below and into the record of
         * the setup. Issue #454 - the record used to be `agent.systemPrompt`, so
         * a task agent whose instructions are its grants briefing and the task
         * rules read as having no system prompt at all.
         */
        val instructions = instructions(briefings.of(agent, session = session), agent, task)

        // The agent's setup, written into the log where this turn starts if it
        // differs from the last one logged - so the first turn opens the log
        // with it, and an agent edited between turns is a line saying so rather
        // than a silent change. Issues #391, #441. With the shed, so the account
        // names every tool the model is handed, lent ones included. #446.
        sessions.describeAgent(session, agentDetails.snapshot(agent, shed, instructions, session))

        deliver(taskId, session)

        /*
         * What the task's model has already been sent, to send again exactly
         * and add to - with what was said since, a person's message or the
         * "carry on" between turns. Null where nothing is kept, and the turn is
         * built from the log as it always was. See [SessionPrompt].
         */
        val sent = prompt.history(session, budgets.promptCeiling(agent.memoryShare, task.workspaceId, working.modelId))

        val turns = buildList {
            /*
             * The briefing, which is the same on every turn. The count of turns
             * taken used to be in it, so the system turn changed on every turn
             * and a provider caching the prompt by its prefix read the whole
             * task again each time; it is said after the conversation instead.
             */
            add(ChatTurn("system", briefing(instructions, task)))
            if (sent != null) {
                addAll(sent)
            } else {
                /*
                 * What this agent wrote down for itself, at the head of a
                 * conversation started from the log. Issue #371: the log is
                 * trimmed to a share of the window, so what turn three found is
                 * gone by turn thirty - and a note is what survives that. Not in
                 * the system turn, where a note written changed every message
                 * after it; a note written later is in what was sent, as the
                 * call that wrote it.
                 */
                // And the plan it is working down. #405.
                sessionSheds.standing(session)?.let { add(ChatTurn("user", it)) }
                addAll(sessions.remembered(session, budget))
                addAll(sessions.recalled(session, budget))
            }
            add(ChatTurn("user", turnsTaken(task)))
        }

        /*
         * Somebody is watching, and that is the whole of what makes this turn
         * visible while it happens.
         *
         * A round with a watcher is streamed and a round without is one
         * blocking call - see [AgentConversation], where the two paths differ
         * by nothing else. A task used to pass none, so a turn was up to eight
         * HTTP calls that each said nothing until they were over, and a page
         * showing the task had minutes with nothing to draw. It is not the
         * chat's watcher: a chat has a reader on the other end of an open
         * connection and relays to them, while a task has nobody in particular
         * and writes to the session instead. See [SessionThinking].
         */
        val watching = io.mszymanski.orknux.server.llm.SessionThinking(session, agent.name, sessions)

        /*
         * A turn is in progress from here, and says so on the row: nought
         * rounds until the first is asked, then the count at each. What a list
         * reads instead of a turn count that has not moved for an hour. Cleared
         * where the turn is counted, in [record]. Issue #42.
         */
        val counting = TurnRounds(task, tasks, watching)
        counting.round(0)

        val begun = System.nanoTime()
        val hangup = hangups.open(taskId)
        val answer = try {
            // Booked to whoever started the task; one an agent made is nobody's.
            Prompting.by(Prompter(PromptSource.ORKNUX, task.createdBy)) {
                conversation.answer(
                    working.modelId,
                    agent,
                    turns,
                    session,
                    shed,
                    counting,
                    hangup = hangup,
                    interjections = { pickUp(taskId, session) },
                    // The turn already holds its place, taken in [advance] without waiting. Issue #41.
                    gated = false,
                )
            }
        } finally {
            hangups.close(taskId, hangup)
            // Before the turn is counted, and whatever the turn did. A line
            // left open is one a page reads as still being thought, and on a
            // turn that threw there is nothing left to close it later.
            watching.settle()
            // Less what it stood in line for a full box: that is somebody else's work, not this task's. See BoxSlots.
            record(task, Duration.ofNanos(System.nanoTime() - begun).minus(boxSlots.takeWaited(taskId)).coerceAtLeast(Duration.ZERO))
        }

        /*
         * Switched off while the turn was running: switching off pulls the turn's hang-up, as Stop does, so a
         * busy task stops where it stands instead of working on under a "Paused" it only honoured at its next
         * turn - a long turn is dozens of rounds. Held, and the turn given back. Issue #40.
         */
        if (hangup.hungUp && !task.status.over) {
            pauses.holding(task)?.let {
                task.turnsSpent = (task.turnsSpent - 1).coerceAtLeast(0)
                if (!rows.saveIfGoing(task)) return TaskTurn.Over
                return TaskTurn.Paused(pauses.pollFor(task))
            }
        }

        // Stopped while the turn was running: the row already says so, and a torn
        // round must not be written down as the model failing over it. The row is
        // read again rather than trusted from the turn's start: every branch below
        // saves [task], and one loaded before a Stop saved RUNNING back over it -
        // task 88 on 2026-12-22, whose turn the Stop never reached. Issue #129.
        if (hangup.hungUp || task.status.over || tasks.findByIdOrNull(taskId)?.status?.over != false) return TaskTurn.Over

        return when (answer) {
            /*
             * The turn was cut short because this process is stopping, which a
             * model that could not be reached looks exactly like. Not the
             * task's failure and not a turn it used: it is left RUNNING and the
             * process that comes up takes it from what the log says. Issue #28.
             */
            is ChatCompletion.Failed if shutdown.stopping -> {
                task.turnsSpent = (task.turnsSpent - 1).coerceAtLeast(0)
                if (!rows.saveIfGoing(task)) return TaskTurn.Over
                log.info("Task {} was interrupted by the server stopping: {}", taskId, answer.reason)
                TaskTurn.Working
            }

            /*
             * Text and no `task_done`, which is the agent reporting progress.
             * AgentConversation has already written what it said into the
             * session, so all that is left is to ask it to carry on - written
             * down as well, because a transcript in which the agent answers
             * twice in a row with nothing in between reads as a model talking
             * to itself, and because two turns of one role running together is
             * a shape some providers refuse.
             */
            is ChatCompletion.Answered -> {
                if (!reached(task)) return TaskTurn.Over
                val repeated = repeatedWithoutProgress(session)
                if (repeated > 0) {
                    val asks = "The agent repeated the same response $repeated turns in a row without calling any tools " +
                        "or making progress. Reply with new instructions to resume, or stop the task."
                    log.warn("Task {} paused after {} identical plain-text turns without progress", taskId, repeated)
                    return park(task, TaskParked(TaskRequestKind.QUESTION, capability = null, subject = null, asks = asks))
                }
                sessions.userSaid(session, TASK, CARRY_ON)
                log.debug("Task {} took turn {}", taskId, task.turnsSpent)
                TaskTurn.Working
            }

            /*
             * The model could not answer. The task ends here rather than trying
             * again: what the loop would put in front of it next time is what it
             * has just refused, and a task that quietly retries an outage for
             * forty turns is the bill this feature exists to bound. The reason
             * is the model's own words, in the log, for whoever reads it.
             */
            /*
             * Out of rounds is a turn used up, not a failure. Reported: a task
             * with forty turns stopped after one turn's eight rounds, halfway
             * through making a PDF. What it did is in the session, so the next
             * turn carries on from there; the task's own turn limit is what
             * bounds a model that never finishes.
             */
            is ChatCompletion.Failed if answer.outOfRounds -> {
                if (!reached(task)) return TaskTurn.Over
                sessions.userSaid(session, TASK, OUT_OF_ROUNDS)
                log.debug("Task {} used a turn's rounds on turn {}", taskId, task.turnsSpent)
                TaskTurn.Working
            }

            /*
             * The model could not be reached - a rate limit, an outage - which
             * is not the model refusing anything. Parked and tried again,
             * waiting longer each time, a bounded number of times: task 5 ended
             * at the first rate limit Azure gave it, an hour's work gone over
             * a minute's wait. The turn it lost is given back, so waiting costs
             * the task none of its turns.
             */
            is ChatCompletion.Failed if !answer.permanent && !answer.replyFault &&
                task.modelRetries < tuning[Tunable.TASK_MODEL_RETRIES] -> {
                task.modelRetries += 1
                task.turnsSpent = (task.turnsSpent - 1).coerceAtLeast(0)
                if (!rows.saveIfGoing(task)) return TaskTurn.Over
                val wait = retryWait(task.modelRetries)
                sessions.note(
                    session,
                    "The model could not be reached (${answer.reason}); trying again in ${wait.toSeconds()} s " +
                        "(${task.modelRetries} of ${tuning[Tunable.TASK_MODEL_RETRIES]}).",
                )
                log.info("Task {} could not reach its model, try {}: {}", taskId, task.modelRetries, answer.reason)
                TaskTurn.Parked(wait, retry = true)
            }

            /*
             * Switched off while the turn was in flight - the agent, or the
             * model under it - which is what the model then refused over. Held
             * like any other switched-off task, and the turn given back: it
             * was lost to a switch, not spent. Issue #40.
             */
            is ChatCompletion.Failed if pauses.holding(task) != null -> {
                task.turnsSpent = (task.turnsSpent - 1).coerceAtLeast(0)
                if (!rows.saveIfGoing(task)) return TaskTurn.Over
                TaskTurn.Paused(pauses.pollFor(task))
            }

            is ChatCompletion.Failed ->
                end(task, TaskStatus.FAILED, "the model could not answer: ${answer.reason}", said = null)

            // The loop inside runs tools to a conclusion, so nothing here is
            // still asking for one.
            is ChatCompletion.CalledTools ->
                end(task, TaskStatus.FAILED, "the model asked for a tool that could not be run", said = null)
        }
    }

    /**
     * Puts anything a person said while the last turn ran in front of the agent.
     *
     * This is the whole of how a message reaches a task, and it is a read rather
     * than a delivery. Nothing pushes: the row was written by [TaskService.say]
     * whenever somebody pressed send, and the run comes past here at the top of
     * every turn and picks up what is there. Which is why it works the same on
     * the inline engine and on Temporal, why a message sent to a task whose
     * process then died is still read by whichever process picks it up, and why
     * there is no signal to be delivered to a workflow that has moved on.
     *
     * Here rather than at the moment somebody typed, because a turn is minutes
     * long and the agent's answer is written when it ends. A line dropped into
     * the session mid-turn would sit *before* an answer composed without it, and
     * the next turn would read a conversation in which the agent had apparently
     * already replied to something it never saw.
     *
     * Written down first and marked delivered second. A process that dies
     * between the two says the same thing twice, which the agent can read; the
     * other order loses it silently, which nobody can.
     */
    private fun deliver(taskId: Long, session: Long) {
        pickUp(taskId, session)
    }

    /**
     * Everything waiting, written down, marked delivered, and handed back.
     *
     * Handed back because this is also what [Interjections] is answered with:
     * the same rows, the same writes, read from two places in one turn. The top
     * of a turn is one of them, and between the rounds of that turn is the
     * other - and the second is what makes this feature what it says it is.
     *
     * A turn is not one call. An agent drawing three pictures spends minutes
     * inside a single turn, and a correction sent thirteen seconds in used to
     * wait for a turn boundary that, on a task finishing inside its first turn,
     * never arrived at all. Asked between rounds it reaches the model before
     * the second picture.
     *
     * Written down first and marked delivered second, on both roads. A process
     * that dies between the two says the same thing twice, which the agent can
     * read; the other order loses it silently, which nobody can.
     */
    private fun pickUp(taskId: Long, session: Long): List<String> {
        val waiting = messages.findByTaskIdAndDeliveredAtIsNullOrderBySentAtAscIdAsc(taskId)
        if (waiting.isEmpty()) return emptyList()

        val now = OffsetDateTime.now()
        waiting.forEach { message ->
            // Under the name of whoever typed it, so the transcript says who
            // changed the work rather than attributing it to the machinery.
            sessions.userSaid(session, message.saidBy, message.body)
            message.deliveredAt = now
            messages.save(message)
        }
        log.debug("Task {} was told {} thing(s) while it worked", taskId, waiting.size)
        return waiting.map { it.body }
    }

    /**
     * What the model is told about being a task, on top of its agent's briefing.
     *
     * Said every turn rather than once at the start, because it is a system turn
     * and system turns are not remembered - only what was *said* is. It is also
     * where the bounds are named: a model that knows it has forty turns spends
     * them differently from one that thinks it has for ever.
     *
     * Two halves since #454, and the split is what changes between turns. The
     * [instructions] are the standing ones - the agent's briefing and what
     * working on a task means - and are what the log records as the setup this
     * turn was answered under. The count below is a fact about the turn rather
     * than about the setup, and recording it would put a fresh page of prompt in
     * the transcript before every single turn, which is the one thing the
     * setup-changed comparison exists to avoid.
     */
    private fun briefing(instructions: String, task: Task): String = buildString {
        append(instructions)
        appendLine(
            "You have ${task.turnsAllowed} turns. When they run out the task stops unfinished, so if you are " +
                "running short, finish what you can and say so. How many you have taken is said at the start " +
                "of each one.",
        )
    }

    /**
     * Where the task has got to, said as the newest message of a turn rather
     * than in the briefing: a number that moves every turn, put in the system
     * turn, changed the whole prompt every turn.
     */
    private fun turnsTaken(task: Task): String =
        "You have taken ${task.turnsSpent} of ${task.turnsAllowed} turns."

    /** The standing half of the briefing: everything that is the same on every turn. */
    private fun instructions(agentBriefing: String?, agent: io.mszymanski.orknux.server.agent.Agent, task: Task): String = buildString {
        agentBriefing?.let { appendLine(it).appendLine() }
        appendLine(
            "You are working on a task on your own. Nobody is answering between your turns, so do the work " +
                "rather than describing what you would do, and use your tools to actually carry it out.",
        )
        appendLine(
            "Somebody may leave you a message while you work, and it appears as a turn from them. It is the " +
                "newest word on what is wanted, so follow it even where it contradicts the original task, say " +
                "what you are doing differently, and carry on.",
        )
        appendLine(
            "Once you have a plan, call task_progress with your first percent and estimate in minutes. " +
                "Call it again whenever progress has moved by ${tuning[Tunable.TASK_PROGRESS_STEP]} percentage " +
                "points or more since you last published, each time with an updated estimate of minutes left. " +
                "Not more often.",
        )
        appendLine(
            "When the work is finished, call task_done with a summary. Until you do, whatever you write is " +
                "recorded as progress and you will be asked to carry on.",
        )
        appendLine(
            "A file you make for somebody - a PDF, a page, a zip - is not delivered until it is saved: save it " +
                "with save_artifact, passing the contentKey the tool that made it gave you, and put the link it " +
                "answers in your task_done summary. A file left only in this session is one nobody can open.",
        )
        appendLine(
            "Work that changes code in a repository is delivered as a pull request: push a branch and open one - " +
                "with the git host's tool if you have one, or its command line (gh pr create, az repos pr create, " +
                "glab mr create) in your box - and put its link in your task_done summary. Where no pull request " +
                "can be opened, push the branch and put the diff (git diff against the branch you started from) in " +
                "the summary or a saved artifact. Commits left only on a machine are not delivered. Do otherwise " +
                "only where the task or the person says how they want it.",
        )
        pullRequestOnIssue(agent, task)?.let { appendLine(it) }
        appendLine(
            "If you need something you have not been given, call task_request_permission. If you cannot sensibly " +
                "go on without knowing something - most often how what you are producing should be delivered - " +
                "call task_ask. Both stop the task until a person answers, so use them when you mean them.",
        )
    }

    /**
     * Where the pull request of a task on an issue goes besides the summary: onto
     * the issue's Links, so whoever opens the issue finds the change without
     * reading the task.
     *
     * Only the tool the agent really holds is named - the orknux grant, read off
     * the working agent so a grant given during the task counts, and the tool
     * not switched off. Without it the link goes in the summary and a person adds
     * it, which is said rather than left to the agent to guess at.
     */
    private fun pullRequestOnIssue(agent: io.mszymanski.orknux.server.agent.Agent, task: Task): String? {
        val issue = task.issueId?.let { issues.findByIdOrNull(it) } ?: return null
        val update = io.mszymanski.orknux.server.mcp.OrknuxTools.UPDATE_ISSUE
        return if (agent.orknuxAccess && update !in agent.hiddenTools) {
            "This task works on issue #${issue.number}: once the pull request is open, add its link to the issue " +
                "with $update (issue ${issue.number}, add_links) and name it in your task_done summary too."
        } else {
            "This task works on issue #${issue.number}: put the pull request's link in your task_done summary, so " +
                "the person can add it to the issue's Links."
        }
    }

    /** What a task that is standing still should do next. */
    private fun waiting(task: Task): TaskTurn {
        val patience = task.waitingUntil
        if (patience != null && OffsetDateTime.now().isAfter(patience)) {
            val asked = requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(requireNotNull(task.id))
            asked?.let {
                it.decision = TaskDecision.REFUSED
                it.decidedBy = TASK
                it.decidedAt = OffsetDateTime.now()
                requests.save(it)
            }
            return end(task, TaskStatus.FAILED, "nobody answered", said = null)
        }
        return TaskTurn.Parked(pollFor(task))
    }

    /**
     * How long to leave a parked task before looking again.
     *
     * Short at first and long afterwards, because the two are answering
     * different questions. Somebody who approves a request while looking at the
     * page expects the task to move, so the first few minutes are polled
     * closely; a task nobody has come back to in an hour is one that will be
     * answered tomorrow, and asking every thirty seconds until then writes a
     * week of history for a fact that has not changed.
     */
    private fun pollFor(task: Task): Duration {
        val since = task.waitingUntil?.minus(properties.patience) ?: return TaskProperties.POLL_WHILE_WAITING
        val waited = Duration.between(since, OffsetDateTime.now())
        return if (waited < TaskProperties.POLL_WHILE_WAITING.multipliedBy(CLOSE_POLLS)) {
            TaskProperties.POLL_WHILE_WAITING
        } else {
            TaskProperties.POLL_WHILE_WAITING.multipliedBy(CLOSE_POLLS)
        }
    }

    /** Writes down what the agent stopped for, and tells whoever should hear. */
    private fun park(task: Task, parked: TaskParked): TaskTurn {
        val taskId = requireNotNull(task.id)
        val written = requests.save(
            TaskRequest(
                taskId = taskId,
                kind = parked.kind,
                capability = parked.capability,
                subject = parked.subject,
                asks = parked.asks,
            ),
        )

        task.status = TaskStatus.WAITING
        task.waitingUntil = OffsetDateTime.now().plus(properties.patience)
        if (!rows.saveIfGoing(task)) return TaskTurn.Over

        task.sessionId?.let { sessions.note(it, parked.message.orEmpty()) }
        news.waiting(task, written)
        return TaskTurn.Parked(TaskProperties.POLL_WHILE_WAITING)
    }

    /** Adds what this turn cost, whether or not it produced anything. */
    /** The model was reached this turn: the run of waits is over. */
    private fun reached(task: Task): Boolean {
        if (task.modelRetries == 0) return true
        task.modelRetries = 0
        return rows.saveIfGoing(task)
    }

    /** How long before the [attempt]th try: half a minute, doubling, up to the tunable. */
    private fun retryWait(attempt: Int): Duration {
        val longest = tuning[Tunable.TASK_MODEL_RETRY_LONGEST_SECONDS].toLong()
        val seconds = (FIRST_RETRY_SECONDS shl (attempt - 1).coerceIn(0, 20)).coerceAtMost(longest)
        return Duration.ofSeconds(seconds)
    }

    private fun record(task: Task, took: Duration) {
        task.turnsSpent += 1
        // The turn is over, however it ended: no round is in progress. #42.
        task.turnRounds = null
        task.workedSeconds += took.toSeconds()
        /*
         * The row as it is now, not as the turn found it: a task stopped while
         * the turn ran is STOPPED on the row and RUNNING on [task], and saving
         * [task] wrote RUNNING back - the stopped task then took its next turn.
         * Where the row has ended, only the counts are added to it.
         */
        val now = task.id?.let { tasks.findByIdOrNull(it) }
        if (now != null && now.status.over) {
            now.turnsSpent = task.turnsSpent
            now.workedSeconds = task.workedSeconds
            tasks.save(now)
            task.status = now.status
            return
        }
        rows.saveIfGoing(task)
    }

    /**
     * Counts consecutive identical plain-text agent turns at the tail of [session]
     * with no tool call, working note, or human message between them, returning
     * the streak length when it reaches [Tunable.TASK_REPEAT_LIMIT] (or 0 otherwise).
     *
     * Derived from `llm_session_event` rather than an in-memory counter so it
     * survives server restarts and Temporal replays. Any tool call (real work,
     * `task_progress`, `save_artifact`, or a timed wait), any working note, or
     * any human message resets the streak. Issue #106.
     */
    private fun repeatedWithoutProgress(session: Long): Int {
        val limit = tuning[Tunable.TASK_REPEAT_LIMIT]
        if (limit <= 0) return 0

        var target: String? = null
        var streak = 0
        var page = 0
        while (true) {
            val tail = sessionEvents.latest(session, PROGRESS_KINDS, PageRequest.of(page, REPEAT_SCAN_PAGE))
            if (tail.isEmpty()) break
            for (event in tail) {
                when (event.kind) {
                    LlmSessionEventKind.TOOL, LlmSessionEventKind.NOTE -> return 0
                    LlmSessionEventKind.USER -> if (event.actor != TASK) return 0
                    LlmSessionEventKind.AGENT -> {
                        val normalized = normalizeRepeatText(event.content)
                        if (target == null) {
                            target = normalized
                            streak = 1
                        } else if (normalized == target) {
                            streak += 1
                        } else {
                            return 0
                        }
                        if (streak >= limit) return streak
                    }
                    else -> Unit
                }
            }
            if (tail.size < REPEAT_SCAN_PAGE) break
            page += 1
        }
        return 0
    }

    private fun normalizeRepeatText(text: String?): String =
        text.orEmpty().trim().replace(WHITESPACE, " ").lowercase()

    /** Whether the task has run out of something, in the words the page shows. */
    private fun spent(task: Task): String? = when {
        task.turnsSpent >= task.turnsAllowed -> "out of turns after ${task.turnsSpent}"
        task.workedSeconds >= task.secondsAllowed -> "out of time after ${task.workedSeconds}s of work"
        else -> null
    }

    /**
     * Ends the task, one way or another.
     *
     * The one place a task stops, so what is written down when it does cannot
     * differ between the six ways of getting here.
     */
    private fun end(
        task: Task,
        status: TaskStatus,
        because: String,
        said: String?,
        delivered: TaskDelivery? = null,
    ): TaskTurn {
        task.status = status
        // Ended, so no run of waits for the model is still going on.
        task.modelRetries = 0
        task.endedBecause = because.take(Task.TITLE_LENGTH)
        task.outcome = said
        task.finishedAt = OffsetDateTime.now()
        if (status == TaskStatus.DONE) {
            task.progressPercent = 100
            task.expectedFinishAt = null
            tasks.finishProgress(requireNotNull(task.id))
        }
        if (!rows.saveIfGoing(task)) return TaskTurn.Over

        /*
         * Its box sessions end with it, so a place on a full box is not held
         * by work that is over - and whether what it built was pushed is said
         * here, in the last line, where whoever reads a finished task looks.
         */
        val boxes = boxSessions.ended(task)
        task.sessionId?.let {
            sessions.note(
                it,
                (said?.let { summary -> "The task is finished. $summary" } ?: "The task stopped: $because") +
                    boxes?.let { closed -> "\n\n$closed" }.orEmpty(),
            )
        }
        // The issue follows how the task ended (#50). Never allowed to be the reason the task
        // did not end: it is over already, and an issue that could not be moved is one a person fixes.
        runCatching { outcomes.settle(task, delivered) }
            .onFailure { log.warn("Could not move the issue of task {} after it ended", task.id, it) }
        news.finished(task)
        return TaskTurn.Over
    }

    internal companion object {
        /** How long a task with no place waits before asking again, if no place frees and wakes it first. */
        val QUEUE_POLL: Duration = Duration.ofSeconds(10)

        /** The first wait for a model that could not be reached; each after is twice the last. */
        const val FIRST_RETRY_SECONDS = 30L

        /** Who the machinery speaks as in a transcript, beside the agent and the person. */
        const val TASK = "task"

        const val CARRY_ON = "Carry on with the task. Call task_done when it is finished."

        /** Said when a turn ran out of tool rounds: the work so far stands, and this is a new turn. */
        const val OUT_OF_ROUNDS = "That turn used all its tool rounds. What you did is above and still stands; " +
            "this is a new turn, so carry on from where you stopped. Call task_done when it is finished."

        /**
         * Said after a task_done that arrived with something unread above it.
         *
         * It names what happened, because the alternative is an agent that
         * announced it had finished and is then asked to carry on with no
         * explanation - which reads, to the model, as its own summary having
         * been ignored.
         */
        const val RECONSIDER = "You called task_done, but the message above arrived while you were working " +
            "and is the newest word on what is wanted. Take it into account, say what you are doing " +
            "differently, and call task_done again when that is finished."

        /** Noted in a task's log when a turn is taken again after the last was written off; see [retried]. */
        const val RETRIED_TIMEOUT = "The last turn ran past the step timeout and was stopped; this turn takes the task up again from the log above."

        /** Noted when the turn before failed or its worker went, rather than running out of time. */
        const val RETRIED_FAILURE = "The last turn did not finish - it failed, or the worker running it went away; this turn takes the task up again from the log above."

        /** Said to an agent whose task a restart interrupted; see [restarted]. */
        const val RESTARTED = "The server was restarted while you were working, so the turn you were on was lost " +
            "and anything it had not written down with it. Box sessions you opened may be gone as well: " +
            "if a box tool answers that a session does not exist, open a new one and redo what it held. " +
            "What is in the log above is what was done. Carry on with the task, and call task_done when it is finished."

        /** Event kinds inspected for cross-turn repeat-text detection. Issue #106. */
        val PROGRESS_KINDS = listOf(
            LlmSessionEventKind.AGENT,
            LlmSessionEventKind.TOOL,
            LlmSessionEventKind.NOTE,
            LlmSessionEventKind.USER,
        )

        /** Page size when scanning backwards across turns for repeated answers. */
        const val REPEAT_SCAN_PAGE = 50

        val WHITESPACE = Regex("\\s+")

        /** How many close polls a freshly parked task gets before they lengthen. */
        const val CLOSE_POLLS = 10L

        val log = LoggerFactory.getLogger(TaskLoop::class.java)
    }
}

/**
 * Counts the rounds of a task's turn onto its row, and is otherwise the watcher
 * it wraps. Issue #42.
 *
 * The count goes on the copy of the row the turn holds as well as into the
 * table: the loop saves that copy during a turn - a retry count put back to
 * nought, a message picked up - and a save that still said nought rounds would
 * take the count back with it.
 */
internal class TurnRounds(
    private val task: Task,
    private val tasks: TaskRepository,
    private val inner: io.mszymanski.orknux.server.chat.RoundWatch,
) : io.mszymanski.orknux.server.chat.RoundWatch by inner {

    /** [number] is nought where the turn has started and asked nothing yet, which only the loop says. */
    override fun round(number: Int) {
        task.turnRounds = number
        // Its own failure, never the turn's: a count that could not be written is a stale number on a list.
        runCatching { tasks.reachedRound(requireNotNull(task.id), number) }
        if (number > 0) inner.round(number)
    }
}
