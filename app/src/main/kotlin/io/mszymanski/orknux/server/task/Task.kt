package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.repository.query.Param
import org.springframework.data.jpa.repository.Query
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * Where a task has got to.
 *
 * Six, and the interesting one is [WAITING]. A workflow run has three states
 * because a graph either walks or it does not; a task has a fourth thing it can
 * be doing, which is standing still because it asked somebody a question. That
 * is not a failure and it is not progress, and calling it either would lose the
 * one fact the person looking at the list needs.
 */
enum class TaskStatus {
    /**
     * Recorded and not yet picked up - or, with [Task.queuedAt] set, waiting for a
     * free place among the server's agent turns (Admin, Settings, Bulkheads) and
     * taking its turn the moment one frees. Issue #41.
     */
    QUEUED,

    /** An agent is working at it. */
    RUNNING,

    /**
     * Stopped, and waiting for a person.
     *
     * There is exactly one unanswered [TaskRequest] whenever a task is in this
     * state, and answering it is what moves the task back to [RUNNING].
     */
    WAITING,

    /** The agent said it had finished, and what it said is the outcome. */
    DONE,

    /** It could not be finished: out of turns, out of time, or the model refused. */
    FAILED,

    /** Somebody stopped it. */
    STOPPED,
    ;

    /** Whether there is anything left to do, which is what a sweep and a page both ask. */
    val over: Boolean get() = this == DONE || this == FAILED || this == STOPPED
}

/**
 * Something an agent may be given that it was not granted.
 *
 * The same things an agent's own page grants, named the same way, because
 * approving one here is the same decision taken for one task instead of for
 * ever. There is deliberately none meaning "everything": a blanket
 * approval is not a decision anybody can be held to, and the whole point of
 * parking a task is that somebody looks at what was asked for.
 */
enum class TaskCapability {
    /** Asking orknux about orknux, scoped to the task's own workspace. */
    ORKNUX,

    /**
     * Retired: shells were removed. Nothing offers it, and a grant of it - a
     * request from before the removal can still be answered - widens nothing.
     *
     * Kept because `task_request` and `task_grant` rows written before the
     * removal may hold it, and a row whose enum constant no longer exists
     * fails to load - which would take the whole task page with it. See
     * [offered] for the list an agent may actually ask from.
     */
    SHELLS,

    /** One of the workspace's own tools, by name. */
    TOOL,

    /** One registered MCP server, by name. */
    MCP_SERVER,

    /** One skill catalog, by name. */
    SKILL_CATALOG,

    /** One memory catalog, by name. */
    MEMORY_CATALOG,

    /**
     * The boxes of one label, named in `subject` - the label alone, as the
     * agent page grants it. Approved, the label is added to the agent's own
     * Boxes for good - see TaskService.approve - and the orkbox_* tools come
     * with it. Before it, a task told by its
     * briefing to ask for `box:local` could only ask for a *tool* of that
     * name, and approving that granted nothing that runs.
     */
    BOX,
    ;

    /** Whether this capability names one thing, or is the whole of itself. */
    val named: Boolean get() = this != ORKNUX && this != SHELLS

    companion object {
        /** What an agent may ask for: everything but the retired [SHELLS]. */
        val offered: List<TaskCapability> get() = entries.filter { it != SHELLS }
    }
}

/** What the agent stopped for. */
enum class TaskRequestKind {
    /** It wants something it was not granted. */
    PERMISSION,

    /**
     * It wants to be told something.
     *
     * The issue asks for this where the delivery of what a task produces is not
     * clear from the prompt, and it is the same mechanism as a permission for
     * that reason: park, tell somebody, resume with exactly what they said.
     */
    QUESTION,
}

/**
 * What a finished task delivered, as the agent said it in `task_done`.
 *
 * The issue it came from is moved on from this (#50): a pull request or a hand-over
 * puts the issue in review, and the delivery is linked from the issue's thread. Written
 * by the agent, so the server checks only its shape, never that the link is real.
 */
sealed interface TaskDelivery {
    /** One or more pull requests, by their links. */
    data class PullRequests(val urls: List<String>) : TaskDelivery

    /** Handed over somewhere that is not a pull request, said in words. */
    data class Handover(val where: String) : TaskDelivery
}

/** What a person decided about a request. */
enum class TaskDecision {
    GRANTED,
    REFUSED,
    ANSWERED,
}

/**
 * A problem given to an agent, and the agent working at it until it is done.
 *
 * The row is small because the record is elsewhere: [sessionId] points at an LLM
 * session, and every tool the agent called, everything it was told and
 * everything it said is written there by the recorder every other agent in this
 * application already writes through. What is here is what the session cannot
 * answer - who asked, what it may spend, and whether it is still going.
 *
 * Nothing here is a workflow. A workflow is a graph somebody drew; this is a
 * loop, and what happens in it is the agent's decision at every turn.
 */
@Entity
@Table(name = "task")
class Task(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(nullable = false, length = TITLE_LENGTH)
    var title: String,

    @Column(nullable = false, columnDefinition = "text")
    val prompt: String,

    /**
     * The agent doing the work, or null for a task given to a bare model.
     *
     * A bare model has no grants at all, which is a coherent thing to want: it
     * has the three tools every task has, it can ask for anything else, and
     * whoever approves is approving for something that started with nothing.
     */
    @Column(name = "agent_id")
    var agentId: Long? = null,

    /** What it thinks with. Falls back to the agent's own model where null. */
    @Column(name = "model_id")
    var modelId: Long? = null,

    /**
     * How hard it thinks, for the whole task: a level of its model's, or
     * [DEFAULT_EFFORT] where neither whoever started it nor its agent chose one.
     * Null for a task from before this, which reads its agent's as it did.
     *
     * Settled at the start and never changed: on some models - GLM is one - the
     * level is the first line of the prompt, so another one in the middle makes
     * the server read the whole conversation again. Issue #149.
     */
    @Column(name = "reasoning_effort", length = 16)
    val reasoningEffort: String? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var status: TaskStatus = TaskStatus.QUEUED,

    /** The event log. See the migration for why there is not a second one. */
    @Column(name = "session_id")
    var sessionId: Long? = null,

    /** The issue this was started from, and the reason its observers hear about it. */
    @Column(name = "issue_id")
    val issueId: Long? = null,

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "started_at")
    var startedAt: OffsetDateTime? = null,

    /**
     * When the task began waiting for a free place among the server's agent
     * turns, or null while it is not waiting for one. Issue #41.
     *
     * It is the task's place in the queue, oldest first - first in, first out -
     * and it is on the row rather than in memory so that a restart puts the
     * queue back in the order it was in.
     */
    @Column(name = "queued_at")
    var queuedAt: OffsetDateTime? = null,

    @Column(name = "finished_at")
    var finishedAt: OffsetDateTime? = null,

    /** The agent's most recent estimate, absent until it publishes one. */
    @Column(name = "progress_percent", insertable = false, updatable = false)
    var progressPercent: Int? = null,

    @Column(name = "progress_note", length = 200, insertable = false, updatable = false)
    var progressNote: String? = null,

    @Column(name = "progress_at", insertable = false, updatable = false)
    var progressAt: OffsetDateTime? = null,

    @Column(name = "expected_finish_at", insertable = false, updatable = false)
    var expectedFinishAt: OffsetDateTime? = null,

    @Column(name = "turns_spent", nullable = false)
    var turnsSpent: Int = 0,

    /**
     * Turns in a row on which the model could not be reached - a rate limit,
     * an outage - and that were tried again after a wait. Back to nought at
     * the next turn that reaches it. See TaskLoop.
     */
    @Column(name = "model_retries", nullable = false)
    var modelRetries: Int = 0,

    /**
     * Rounds begun in the turn in progress, and null when no turn is. Issue #42.
     *
     * [turnsSpent] counts turns that have ended, and a task's first turn can run
     * for an hour of model rounds and tool calls - so a list saying 0 of 5000
     * said the same of a task hard at work and of one that was stuck. Nought
     * from the moment a turn starts, written at every round it asks, and null
     * again when the turn is counted. On the row rather than in memory, so it
     * is the same answer on whichever node is asked, and so a turn a restart
     * cut off still reads the round it had reached - beside a last step that
     * is no longer recent, which is how the two are told apart.
     */
    @Column(name = "turn_rounds")
    var turnRounds: Int? = null,

    /**
     * Seconds actually worked, and not wall clock.
     *
     * Time spent parked belongs to whoever has not answered yet, and charging it
     * to the task would make "why did this fail" answerable with "you went
     * home".
     */
    @Column(name = "worked_seconds", nullable = false)
    var workedSeconds: Long = 0,

    /**
     * What [workedSeconds] came to in the runs before this one: it starts again
     * each time the task is asked to carry on. Null where that is not known - a
     * task carried on before this was kept (V788).
     */
    @Column(name = "worked_before_seconds")
    var workedBeforeSeconds: Long? = 0,

    /** How often it was asked to carry on after it had ended. */
    @Column(name = "times_carried_on", nullable = false)
    var timesCarriedOn: Int = 0,

    /**
     * Copied from the installation's settings when the task was made, so a
     * later change to them does not move the goalposts under a running task.
     *
     * Settable, and only ever at one moment: [TaskService.carryOn], where a
     * finished task is asked to carry on and both allowances are taken again
     * from the settings as they stand. Nothing else writes them, and nothing
     * writes them while the task is working - which is what the paragraph above
     * is about.
     */
    @Column(name = "turns_allowed", nullable = false)
    var turnsAllowed: Int,

    @Column(name = "seconds_allowed", nullable = false)
    var secondsAllowed: Long,

    /** When a parked task gives up on being answered. Null unless waiting. */
    @Column(name = "waiting_until")
    var waitingUntil: OffsetDateTime? = null,

    @Column(columnDefinition = "text")
    var outcome: String? = null,

    @Column(name = "ended_because", length = 200)
    var endedBecause: String? = null,
) {
    companion object {
        /** Matches the column, and the issue title beside it in the news. */
        const val TITLE_LENGTH = 200

        /** What a delegating agent says for the agent's own level, and what a task holds where there is none. */
        const val DEFAULT_EFFORT = "default"
    }
}

/**
 * Something the agent stopped to ask for.
 *
 * One row per stop. A task has at most one of these unanswered at a time, which
 * is what makes "the task is waiting" and "this is what it is waiting for" the
 * same fact rather than two that could disagree.
 */
@Entity
@Table(name = "task_request")
class TaskRequest(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "task_id", nullable = false)
    val taskId: Long,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    val kind: TaskRequestKind,

    /** Set on a permission and null on a question. */
    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    val capability: TaskCapability? = null,

    /** Which one, where the capability names one. */
    @Column(length = 200)
    val subject: String? = null,

    /** The question, or why the agent says it needs the thing. Never null: it
     * is what the person reads before deciding. */
    @Column(nullable = false, columnDefinition = "text")
    val asks: String,

    @Column(name = "asked_at", nullable = false)
    val askedAt: OffsetDateTime = OffsetDateTime.now(),

    @Enumerated(EnumType.STRING)
    @Column(length = 16)
    var decision: TaskDecision? = null,

    /** What the person said, on a question. */
    @Column(columnDefinition = "text")
    var answer: String? = null,

    @Column(name = "decided_by", length = 120)
    var decidedBy: String? = null,

    @Column(name = "decided_at")
    var decidedAt: OffsetDateTime? = null,
) {
    /** Whether this is the one the task is standing still for. */
    val open: Boolean get() = decision == null
}

/**
 * Something a person let one task do that its agent may not.
 *
 * On the task rather than on the agent, and that is the safety argument in one
 * sentence: approving a tool for an afternoon's work must not arm the agent in
 * every chat for ever. The row is read while this task runs and is thrown away
 * with it.
 */
@Entity
@Table(name = "task_grant")
class TaskGrant(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "task_id", nullable = false)
    val taskId: Long,

    @Column(name = "request_id")
    val requestId: Long? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    val capability: TaskCapability,

    @Column(length = 200)
    val subject: String? = null,

    @Column(name = "granted_by", nullable = false, length = 120)
    val grantedBy: String,

    @Column(name = "granted_at", nullable = false)
    val grantedAt: OffsetDateTime = OffsetDateTime.now(),
)

/**
 * Something a person said to a task while it was working.
 *
 * The other direction from [TaskRequest]. A request is the agent stopping to ask
 * and somebody answering; this is nobody having asked - the work is going,
 * somebody watching it wants it shaped differently, and they say so without
 * stopping the task and starting it again.
 *
 * **This is a doorstep and not a second transcript.** The row holds the words
 * only until the loop picks them up: at the top of its next turn [TaskLoop]
 * writes them into the task's LLM session as a turn from whoever typed them -
 * the same thing [TaskService] already does with the answer to a question - and
 * stamps [deliveredAt] here. From that moment the session is the account of what
 * was said and this row is the receipt.
 *
 * Held rather than written straight into the session because of ordering. A turn
 * is minutes long and the agent's answer is written when it ends, so a message
 * dropped in mid-turn lands *before* an answer composed without it, and the next
 * turn reads a conversation in which the agent appears to have already replied
 * to something it never saw.
 */
@Entity
@Table(name = "task_message")
class TaskMessage(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "task_id", nullable = false)
    val taskId: Long,

    /** Whoever typed it, by username. The transcript carries their name. */
    @Column(name = "said_by", nullable = false, length = 120)
    val saidBy: String,

    @Column(nullable = false, columnDefinition = "text")
    val body: String,

    @Column(name = "sent_at", nullable = false)
    val sentAt: OffsetDateTime = OffsetDateTime.now(),

    /**
     * When the loop put it in front of the agent, and null until it did.
     *
     * What lets the page be honest. A message typed while the model is mid-turn
     * has not been read yet, and a message typed at a task that finishes before
     * its next turn is never read at all - which somebody should be told rather
     * than left to assume.
     */
    @Column(name = "delivered_at")
    var deliveredAt: OffsetDateTime? = null,
) {
    /** Whether the agent has seen it, which is what the page draws. */
    val read: Boolean get() = deliveredAt != null
}

interface TaskRepository : JpaRepository<Task, Long>, org.springframework.data.jpa.repository.JpaSpecificationExecutor<Task> {

    /**
     * Holds [id]'s row for the rest of the transaction, where the task is not
     * over: an update that changes nothing, which on Postgres takes the row's
     * lock as any update does, and on SQLite is inside the one writer's
     * `BEGIN IMMEDIATE`. Zero where the task is over. Issue #129.
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("update Task t set t.status = t.status where t.id = :id and t.status not in :over")
    fun holdGoing(@Param("id") id: Long, @Param("over") over: Collection<TaskStatus>): Int

    /** Narrow writes: a model turn holds a detached task while people can stop it. */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("""update Task t set t.progressPercent = :percent, t.progressNote = :note,
        t.progressAt = :at, t.expectedFinishAt = :finish where t.id = :id and t.status = :status""")
    fun publishProgress(
        @Param("id") id: Long, @Param("status") status: TaskStatus,
        @Param("percent") percent: Int, @Param("note") note: String?,
        @Param("at") at: OffsetDateTime, @Param("finish") finish: OffsetDateTime,
    ): Int

    /** Sets progress on any non-terminal task via MCP (#94). */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("""update Task t set t.progressPercent = :percent, t.progressNote = :note,
        t.progressAt = :at, t.expectedFinishAt = :finish where t.id = :id and t.status in :statuses""")
    fun publishProgressForStatuses(
        @Param("id") id: Long, @Param("statuses") statuses: Collection<TaskStatus>,
        @Param("percent") percent: Int, @Param("note") note: String?,
        @Param("at") at: OffsetDateTime, @Param("finish") finish: OffsetDateTime?,
    ): Int

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("update Task t set t.progressPercent = 100, t.expectedFinishAt = null where t.id = :id")
    fun finishProgress(@Param("id") id: Long): Int

    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("""update Task t set t.progressPercent = null, t.progressNote = null,
        t.progressAt = null, t.expectedFinishAt = null where t.id = :id""")
    fun clearProgress(@Param("id") id: Long): Int

    /** The task whose conversation this is, for something arriving at it; see [TaskService.wake]. */
    fun findFirstBySessionId(sessionId: Long): Task?

    /**
     * The workspace's tasks, newest first, optionally narrowed to a status.
     *
     * Two methods rather than a nullable status, the way the tracker's filter
     * is two: "no filter" is the caller's decision and not a value to pass
     * down.
     */
    /*
     * Ordered by the page request rather than by a name or an ORDER BY. A fixed
     * order wins over the sort on the `Pageable`, so a list to be read in
     * whichever order somebody pressed a heading for cannot be fetched through
     * one. Issue #358. Newest first is what the caller asks for when nobody has
     * asked for anything else.
     */
    fun findByWorkspaceId(workspaceId: Long, pageable: Pageable): Page<Task>

    /**
     * The same, narrowed to what a word appears in the title.
     *
     * The title is what a row shows and what somebody is remembering. Asked of
     * the database rather than sieved in the browser because the list is paged
     * - narrowing what arrived on page one would hide matches on page four.
     *
     * The status still applies where one is set, for the reason the two
     * unsearched queries are two queries: "no filter" is a decision here and
     * not a value.
     */
    @Query(
        """
        SELECT t FROM Task t
        WHERE t.workspaceId = :workspaceId
          AND LOWER(t.title) LIKE LOWER(CONCAT('%', :looking, '%'))
        """,
    )
    fun searching(
        @Param("workspaceId") workspaceId: Long,
        @Param("looking") looking: String,
        pageable: Pageable,
    ): Page<Task>

    @Query(
        """
        SELECT t FROM Task t
        WHERE t.workspaceId = :workspaceId AND t.status = :status
          AND LOWER(t.title) LIKE LOWER(CONCAT('%', :looking, '%'))
        """,
    )
    fun searchingWithStatus(
        @Param("workspaceId") workspaceId: Long,
        @Param("status") status: TaskStatus,
        @Param("looking") looking: String,
        pageable: Pageable,
    ): Page<Task>

    fun findByWorkspaceIdAndStatus(
        workspaceId: Long,
        status: TaskStatus,
        pageable: Pageable,
    ): Page<Task>

    /** What this agent is doing that is not over yet: what switching it off pauses. Issue #40. */
    fun findByAgentIdAndStatusInOrderByIdAsc(agentId: Long, statuses: Collection<TaskStatus>): List<Task>

    /** The same for a model. */
    fun findByModelIdAndStatusInOrderByIdAsc(modelId: Long, statuses: Collection<TaskStatus>): List<Task>

    /** Everything this issue started, for the link back the tracker draws. */
    fun findByIssueIdOrderByCreatedAtDescIdDesc(issueId: Long): List<Task>

    /**
     * Marks a task as waiting for a free place, keeping the time it first began
     * to. Answers how many rows changed: 0 where the task was stopped, finished
     * or put to wait for a person in the meantime, which is not for this to
     * undo. Issue #41.
     *
     * An update of its own rather than a save of the row, because the row held
     * here was read before the wait and a save would write back whatever it said
     * then - including a status somebody changed since.
     */
    @Modifying(clearAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Task t SET t.status = io.mszymanski.orknux.server.task.TaskStatus.QUEUED, " +
            "t.queuedAt = COALESCE(t.queuedAt, :at) WHERE t.id = :id AND t.status IN " +
            "(io.mszymanski.orknux.server.task.TaskStatus.QUEUED, io.mszymanski.orknux.server.task.TaskStatus.RUNNING)",
    )
    fun queue(@Param("id") id: Long, @Param("at") at: OffsetDateTime): Int

    /**
     * Takes the place: the task is running, no longer waiting, and started now if
     * it never had. 0 where it was no longer queued or running. Issue #41.
     */
    @Modifying(clearAutomatically = true)
    @Transactional
    @Query(
        "UPDATE Task t SET t.status = io.mszymanski.orknux.server.task.TaskStatus.RUNNING, t.queuedAt = null, " +
            "t.startedAt = COALESCE(t.startedAt, :at) WHERE t.id = :id AND t.status IN " +
            "(io.mszymanski.orknux.server.task.TaskStatus.QUEUED, io.mszymanski.orknux.server.task.TaskStatus.RUNNING)",
    )
    fun place(@Param("id") id: Long, @Param("at") at: OffsetDateTime): Int

    /**
     * How many tasks are waiting for a place ahead of one that began to wait at
     * [at], first in first out; ties go to the lower id. Issue #41.
     */
    @Query(
        "SELECT COUNT(t) FROM Task t WHERE t.status = io.mszymanski.orknux.server.task.TaskStatus.QUEUED " +
            "AND t.queuedAt IS NOT NULL AND (t.queuedAt < :at OR (t.queuedAt = :at AND t.id < :id))",
    )
    fun waitingAhead(@Param("id") id: Long, @Param("at") at: OffsetDateTime): Long

    /** Waiting for a free place, oldest first: the order the queue is taken in. Issue #41. */
    @Query(
        "SELECT t FROM Task t WHERE t.status = io.mszymanski.orknux.server.task.TaskStatus.QUEUED " +
            "AND t.queuedAt IS NOT NULL ORDER BY t.queuedAt ASC, t.id ASC",
    )
    fun waitingForAPlace(): List<Task>

    /**
     * The round the turn in progress has reached. Issue #42.
     *
     * One column in one statement, because it is written from inside a turn
     * while the turn's own copy of the row is held elsewhere and other doors -
     * a message, a stop - save theirs: a whole-row save here would put back
     * whatever this copy last read of everything else.
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying
    @Query("update Task t set t.turnRounds = :rounds where t.id = :id")
    fun reachedRound(@Param("id") id: Long, @Param("rounds") rounds: Int): Int

    /**
     * What was going when the process stopped, for the revival on the way back up.
     *
     * Read across every workspace, because a restart is not a workspace's
     * business.
     */
    @Query("select t from Task t where t.status in :statuses")
    fun inState(statuses: Collection<TaskStatus>): List<Task>

    /**
     * Tasks that have been queued longer than they should be, ids only.
     *
     * What [TaskSweeper] reads, and the reason `task_queued_idx` exists: it is
     * asked on a timer for the life of the installation, across every workspace,
     * and on a healthy one it answers nothing. Ids rather than rows because
     * nothing about a task is wanted here except which one to hand over - the
     * engine reads the row it needs on its own thread.
     *
     * QUEUED is the only state with this shape. It is set once, when the row is
     * written, so `created_at` is when the task entered it and no second column
     * is needed to say so.
     *
     * A task waiting for a free place (`queued_at` set, issue #41) is in here
     * too, and that is harmless: handing it over only makes it ask for its place
     * again a little early, and it is the net under a queue whose engine lost it.
     */
    @Query("select t.id from Task t where t.status = :status and t.createdAt < :before")
    fun idsInStateSince(status: TaskStatus, before: OffsetDateTime): List<Long>

    /**
     * Tasks in [status] that started before [before], ids only. #28.
     *
     * What [TaskSweeper] reads for RUNNING: a task that has been going for a few
     * minutes is the one a restart can have left with nothing carrying it, and
     * [TaskEngine.recover] says whether anything is. A task with no start time
     * is counted, which is a row nothing has ever worked on.
     */
    @Query("select t.id from Task t where t.status = :status and (t.startedAt is null or t.startedAt < :before)")
    fun idsStartedBefore(status: TaskStatus, before: OffsetDateTime): List<Long>

    /**
     * Which of these sessions a task in [status] is writing into. Issue #448.
     *
     * The tasks' half of the sessions list's status dot, beside the runs' half
     * in the execution module: a tool call left without a result lights a
     * session only while something that writes into it is still going, and a
     * task's log is a session. Asked with RUNNING - a task parked for a person
     * is not at work, and a queued one has said nothing yet.
     */
    @Query("select t.sessionId from Task t where t.sessionId in :sessionIds and t.status = :status")
    fun sessionsOfTasksIn(sessionIds: Collection<Long>, status: TaskStatus): List<Long>
}

interface TaskRequestRepository : JpaRepository<TaskRequest, Long> {

    fun findByTaskIdOrderByAskedAtAscIdAsc(taskId: Long): List<TaskRequest>

    /** The one a waiting task is standing still for; at most one exists. */
    fun findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId: Long): TaskRequest?
}

interface TaskGrantRepository : JpaRepository<TaskGrant, Long> {

    fun findByTaskIdOrderByGrantedAtAscIdAsc(taskId: Long): List<TaskGrant>
}

interface TaskMessageRepository : JpaRepository<TaskMessage, Long> {

    fun findByTaskIdOrderBySentAtAscIdAsc(taskId: Long): List<TaskMessage>

    /**
     * What the agent has not been shown yet, oldest first.
     *
     * The read the loop makes at the top of every turn. Oldest first because two
     * messages typed in a row are one person changing their mind, and the second
     * only means what it means after the first.
     */
    fun findByTaskIdAndDeliveredAtIsNullOrderBySentAtAscIdAsc(taskId: Long): List<TaskMessage>
}

class TaskNotFoundException(val id: Long) : RuntimeException("No task with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

class TaskRequestNotFoundException(val id: Long) : RuntimeException("No task request with id $id"), Refusal {

    override val arguments get() = mapOf("id" to id)
}

/**
 * A request somebody has already decided.
 *
 * Said plainly rather than accepted quietly: two people looking at the same
 * parked task will both press the button, and the second one needs to be told
 * the task is already moving rather than left thinking they approved it.
 */
class TaskRequestSettledException :
    RuntimeException("That has already been decided, and the task has moved on")

open class TaskNotRunnableException(val what: String) : RuntimeException(what), Refusal {

    override val arguments get() = mapOf("what" to what)
}

class TaskPromptMissingException : RuntimeException("A task needs something to work on")

/**
 * An empty message.
 *
 * Its own refusal rather than a silent no-op, because the box it comes from is
 * beside a working agent: somebody who presses send and is told nothing assumes
 * the agent has been told something.
 */
class TaskMessageMissingException : RuntimeException("A message needs something in it")
