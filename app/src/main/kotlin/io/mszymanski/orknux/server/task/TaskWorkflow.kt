package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.Hangup
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.activity.ActivityOptions
import io.temporal.failure.ActivityFailure
import io.temporal.common.RetryOptions
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.time.Duration

/**
 * A task, carried durably.
 *
 * It is a loop rather than a walk, which is the whole difference between this
 * and the workflow that runs a graph beside it: there is no plan, no list of
 * steps and no edges, because what happens next is the agent's decision at every
 * turn. What Temporal is here for is exactly what it is there for - the turn is
 * an activity, so a worker that dies takes at most the turn it was on, and the
 * waiting is a timer, so a task parked for a week holds nothing at all.
 *
 * The Temporal SDK converts payloads with Jackson 2 and no Kotlin module, so
 * every creator here is bound explicitly, as everywhere else that crosses this
 * boundary.
 */
@WorkflowInterface
interface TaskWorkflow {

    @WorkflowMethod
    fun run(plan: TaskPlan)
}

/**
 * What the workflow is handed: an id.
 *
 * Deliberately nothing else. An activity's arguments and results are written
 * into Temporal's event history and kept for the life of the run, and a task's
 * state is a growing transcript - carrying any of it here would record the whole
 * conversation again at every turn.
 */
data class TaskPlan @JsonCreator constructor(
    @JsonProperty("taskId") val taskId: Long,
    /**
     * How long one turn may take, from Admin Settings' Step timeout as the task
     * started. Null - a task started before this - keeps the worker's timeout.
     */
    @JsonProperty("turnTimeoutSeconds") val turnTimeoutSeconds: Long? = null,
    /**
     * How long a turn may go without its worker saying it is alive, from Admin
     * Settings' step heartbeat as the task started. Null or zero is none, as
     * for a task started before this. Issue #28.
     */
    @JsonProperty("heartbeatSeconds") val heartbeatSeconds: Long? = null,
    /**
     * Set on a turn taken again after the one before was written off: [RETRIED_TIMEOUT]
     * when its time ran out, [RETRIED_FAILURE] when it failed or its worker went. #129.
     */
    @JsonProperty("retriedAfter") val retriedAfter: String? = null,
)

/** What one turn did, as the workflow needs to know it. */
data class TaskTurnReport @JsonCreator constructor(
    /** True while there is another turn to take. */
    @JsonProperty("going") val going: Boolean,
    /** Set when the task parked: how long before it is asked again. */
    @JsonProperty("askAgainAfterSeconds") val askAgainAfterSeconds: Long? = null,
    /** The Step timeout as the installation has it now, for the next turn; history, so a replay reads it back. */
    @JsonProperty("turnTimeoutSeconds") val turnTimeoutSeconds: Long? = null,
    /** The heartbeat as the installation has it now, for the next turn; history, so a replay reads it back. */
    @JsonProperty("heartbeatSeconds") val heartbeatSeconds: Long? = null,
)

@ActivityInterface
interface TaskActivities {

    /** Takes the task one turn further, or says why it did not. */
    @ActivityMethod
    fun advanceTask(plan: TaskPlan): TaskTurnReport
}

/**
 * The activity, which is one turn and nothing else.
 *
 * A turn is one round of the agent's conversation, so it is bounded by the same
 * start-to-close timeout a workflow step is - which is the right bound: a model
 * that has not answered in five minutes is not going to.
 */
@Component
@ConditionalOnProperty(name = ["orknux.temporal.enabled"], havingValue = "true", matchIfMissing = true)
class TaskActivitiesImpl(
    private val loop: TaskLoop,
    private val recovery: io.mszymanski.orknux.workflow.execution.StepRecovery,
    private val hangups: TaskHangups,
) : TaskActivities {

    /**
     * Says the turn is still being worked on, while it is. Issue #28.
     *
     * A server killed in the middle of a turn cannot say it died, so without
     * this the only thing that noticed was the turn's whole timeout - half an
     * hour of a task reading Working with nothing running it. With a heartbeat
     * Temporal notices within the timeout of it, and the workflow takes the
     * turn again. Off the activity's thread, which is inside a model call that
     * may not come back for minutes.
     */
    private val heart = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "orknux-task-heartbeat").apply { isDaemon = true }
    }

    @jakarta.annotation.PreDestroy
    fun shutdown() {
        heart.shutdownNow()
    }

    override fun advanceTask(plan: TaskPlan): TaskTurnReport {
        val context = runCatching { io.temporal.activity.Activity.getExecutionContext() }.getOrNull()
        val worker = Thread.currentThread()
        // This attempt's own: what its timers hang up is its claim and nothing else, whichever thread runs what later.
        val attempt = Attempt()
        val beating = context?.let { heartbeat(it, attempt) }
        val deadline = context?.let { deadline(it, attempt) }
        var claim: Hangup? = null
        try {
            // The task is this attempt's from here to the end: a turn Temporal wrote off is stopped and waited for first. #129.
            claim = hangups.claim(plan.taskId)
            attempt.claimed(claim)
            // Written off itself while it waited: the attempt after it is already waiting, and what this one returned would be thrown away.
            if (attempt.writtenOff) throw TaskTurnWrittenOffException(plan.taskId)
            plan.retriedAfter?.let { loop.retried(plan.taskId, it) }
            return turn(plan)
        } finally {
            beating?.cancel(false)
            deadline?.cancel(false)
            claim?.let { hangups.release(plan.taskId, it) }
        }
    }

    /**
     * When Temporal writes this attempt off - its timeout ran out - it tells
     * nobody but whoever heartbeats, and the code still running is not stopped:
     * the workflow takes the turn again beside it. Issue #129. So the beat that
     * hears it is over hangs up this attempt's own turn.
     */
    private fun heartbeat(
        context: io.temporal.activity.ActivityExecutionContext,
        attempt: Attempt,
    ): java.util.concurrent.ScheduledFuture<*>? {
        val timeout = context.info.heartbeatTimeout
        if (timeout == null || timeout.isZero || timeout.isNegative) return null
        // A third of the timeout apart, so two can be lost before Temporal counts the worker dead.
        val every = (timeout.toMillis() / 3).coerceAtLeast(MIN_BEAT_MILLIS)
        return heart.scheduleAtFixedRate({
            try {
                context.heartbeat(null)
            } catch (over: io.temporal.client.ActivityCompletionException) {
                attempt.writeOff()
                throw over
            }
        }, 0, every, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /**
     * The attempt's start-to-close timeout, kept on this side as well: with no
     * heartbeat nothing would ever tell the turn its time was up. Issue #129.
     */
    private fun deadline(
        context: io.temporal.activity.ActivityExecutionContext,
        attempt: Attempt,
    ): java.util.concurrent.ScheduledFuture<*>? {
        val timeout = context.info.startToCloseTimeout
        if (timeout == null || timeout.isZero || timeout.isNegative) return null
        return heart.schedule({ attempt.writeOff() }, timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun turn(plan: TaskPlan): TaskTurnReport {
        val timeout = recovery.stepTimeoutSeconds()
        val beat = recovery.stepHeartbeatSeconds()
        return when (val turn = loop.advance(plan.taskId)) {
            is TaskTurn.Working -> TaskTurnReport(going = true, turnTimeoutSeconds = timeout, heartbeatSeconds = beat)
            is TaskTurn.Parked -> TaskTurnReport(
                going = true,
                askAgainAfterSeconds = turn.after.toSeconds(),
                turnTimeoutSeconds = timeout,
                heartbeatSeconds = beat,
            )
            // Held for a switched-off agent or model: the same sleep, and the same look at the row afterwards. #40.
            is TaskTurn.Paused -> TaskTurnReport(
                going = true,
                askAgainAfterSeconds = turn.after.toSeconds(),
                turnTimeoutSeconds = timeout,
                heartbeatSeconds = beat,
            )
            // No place for it: asked again after a wait, as a parked task is. Issue #41.
            is TaskTurn.Queued -> TaskTurnReport(
                going = true,
                askAgainAfterSeconds = turn.after.toSeconds(),
                turnTimeoutSeconds = timeout,
                heartbeatSeconds = beat,
            )
            is TaskTurn.Over -> TaskTurnReport(going = false)
        }
    }

    private companion object {
        /** However short the timeout, not a heartbeat call in a tight loop. */
        const val MIN_BEAT_MILLIS = 200L
    }
}

/**
 * Ask, and sleep for as long as the task says it is not ready.
 *
 * The same shape a parked workflow step has, for the same reasons: the activity
 * answers straight away either way, so no worker is held while a task waits for
 * somebody to approve something, the timer outlives every process involved, and
 * what it costs is one history event per look.
 *
 * There is no signal. An approval could wake this directly, and it deliberately
 * does not: a signal is a second way for a task to move, it can be delivered to a
 * workflow that is not there, and the poll below is what the inline engine's
 * restart already has to be correct without. One mechanism, and it is the row in
 * the database.
 */
class TaskWorkflowImpl : TaskWorkflow {

    private val activities = Workflow.newActivityStub(TaskActivities::class.java)

    /** One stub per turn timeout and heartbeat the task has used, since a stub's options are fixed when it is made. */
    private val timed = mutableMapOf<Pair<Long?, Long?>, TaskActivities>()

    /**
     * A turn held to Admin Settings' Step timeout and heartbeat, or the worker's
     * own where no number came with the plan. Built whole rather than over the
     * worker's defaults, which a stub's options are not merged with - so the one
     * attempt the registration gives a turn is said again here.
     */
    private fun turnActivities(seconds: Long?, heartbeat: Long?): TaskActivities {
        val limit = seconds?.takeIf { it > 0 }
        val beat = heartbeat?.takeIf { it > 0 }
        if (limit == null && beat == null) return activities
        return timed.getOrPut(limit to beat) {
            val options = ActivityOptions.newBuilder()
                .setStartToCloseTimeout(Duration.ofSeconds(limit ?: DEFAULT_TURN_SECONDS))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
            beat?.let { options.setHeartbeatTimeout(Duration.ofSeconds(it)) }
            Workflow.newActivityStub(TaskActivities::class.java, options.build())
        }
    }

    override fun run(plan: TaskPlan) {
        var timeout = plan.turnTimeoutSeconds
        var heartbeat = plan.heartbeatSeconds
        var lost = 0
        var lostTo: String? = null
        while (true) {
            val turn = try {
                turnActivities(timeout, heartbeat).advanceTask(if (lost > 0) plan.copy(retriedAfter = lostTo) else plan)
            } catch (failure: ActivityFailure) {
                /*
                 * The worker taking the turn died or went quiet - a restart is
                 * the ordinary cause - and the activity was written off. The turn
                 * is not on the row and the loop is written to be entered again,
                 * so the next one starts from what the log says, and the task
                 * goes on rather than ending the workflow with its row saying
                 * RUNNING for ever. A turn that keeps failing is not a restart,
                 * so a few in a row end it. Issue #28.
                 */
                if (++lost > MAX_LOST_TURNS) throw failure
                lostTo = retriedAfter(failure.cause)
                Workflow.sleep(Duration.ofSeconds(LOST_TURN_PAUSE_SECONDS))
                continue
            }
            lost = 0
            turn.turnTimeoutSeconds?.let { timeout = it }
            turn.heartbeatSeconds?.let { heartbeat = it }
            // Nothing is returned. Which of the four endings it reached is on
            // the task's own row, and a second answer here could only ever be
            // the same fact written twice.
            if (!turn.going) return
            turn.askAgainAfterSeconds?.let { Workflow.sleep(Duration.ofSeconds(it)) }
        }
    }

    companion object {
        /** [TaskPlan.retriedAfter]: the turn before ran past its timeout. */
        const val RETRIED_TIMEOUT = "TIMEOUT"

        /** [TaskPlan.retriedAfter]: the turn before failed, or its worker went. */
        const val RETRIED_FAILURE = "FAILURE"

        /**
         * Why the turn before was written off: its start-to-close time ran out,
         * or anything else - a heartbeat missed because the worker went quiet
         * is a lost worker, not a turn that took too long.
         */
        fun retriedAfter(cause: Throwable?): String =
            if ((cause as? io.temporal.failure.TimeoutFailure)?.timeoutType == io.temporal.api.enums.v1.TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE) {
                RETRIED_TIMEOUT
            } else {
                RETRIED_FAILURE
            }

        /** A turn's timeout where only a heartbeat was given; the installation's own default. */
        const val DEFAULT_TURN_SECONDS = 1800L

        /** Turns in a row that may be lost before the workflow gives up. */
        const val MAX_LOST_TURNS = 3

        const val LOST_TURN_PAUSE_SECONDS = 5L
    }
}

/**
 * One attempt at a task's turn, as its timers see it: written off, and the
 * claim to hang up when it is. Keyed to the attempt rather than to a thread or
 * a task, so a timer that outlives its attempt can only ever reach that
 * attempt's own claim - never a later one that a reused worker thread runs.
 * #129.
 */
internal class Attempt {
    @Volatile var writtenOff = false
        private set
    @Volatile private var claim: Hangup? = null

    fun claimed(hangup: Hangup) {
        claim = hangup
        if (writtenOff) hangup.hangUp()
    }

    fun writeOff() {
        writtenOff = true
        claim?.hangUp()
    }
}
