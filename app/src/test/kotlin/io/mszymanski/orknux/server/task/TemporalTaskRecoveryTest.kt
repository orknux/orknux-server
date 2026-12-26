package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.workflow.temporal.TemporalProperties
import io.temporal.testing.TestWorkflowEnvironment
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

private const val QUEUE = "task-recovery-test"

/**
 * The net under a Temporal installation, and what stops it running a task twice.
 *
 * Temporal is the installation issue #297 is really about. The inline engine
 * sweeps on the way up, so a stranded task there is recovered by a restart;
 * nothing in a Temporal deployment does anything of the kind, because there is
 * nothing in this process to revive - `begin` is called once, `nudge` does
 * nothing, and a task whose workflow started and could not run leaves a row at
 * QUEUED that nothing will ever look at again. That is not a hypothetical: it
 * is the `Activity Type "AdvanceTask" is not registered` incident written up in
 * [TemporalTaskEngine], and a restart did not help.
 *
 * So [TemporalTaskEngine.recover] starts the workflow again - and the question
 * that decides whether it may is asked here. **A task being carried must not be
 * handed over a second time**, and what answers is the workflow id: it is the
 * task's, so the Temporal server refuses a second start of a run that is still
 * going. That is a promise made by the service rather than by anything this
 * process remembers, which is why it holds across the restart that put the
 * sweep and the workflow in different processes in the first place.
 *
 * A real Temporal, in process, because that promise is the Temporal server's
 * and a stub of it would be this test asserting its own assumption.
 */
class TemporalTaskRecoveryTest {

    private val environment: TestWorkflowEnvironment = TestWorkflowEnvironment.newInstance()

    @AfterEach
    fun close() = environment.close()

    private fun engine(activities: TaskActivities) = TemporalTaskEngine(
        client = environment.workflowClient,
        temporal = TemporalProperties(taskQueue = QUEUE),
        properties = TaskProperties(),
        activities = activities,
    )

    /**
     * A task nothing is carrying is taken back, and a turn is actually taken.
     *
     * The recovery half. Nothing has ever started this task's workflow - which
     * is what a hand-over lost to a restart leaves behind - so the sweep's call
     * is what puts it to work.
     */
    @Test
    fun `a task no workflow is carrying is handed over and worked`() {
        val worker = environment.newWorker(QUEUE)
        val turns = OneTurnThenDone()
        val engine = engine(turns)
        engine.register(worker)
        environment.start()

        assertThat(engine.recover(TASK)).describedAs("nothing was carrying it").isTrue()

        environment.workflowClient
            .newUntypedWorkflowStub(TemporalTaskEngine.temporalWorkflowId(TASK))
            .getResult(Void::class.java)
        assertThat(turns.taken).isEqualTo(1)
    }

    /**
     * And a task whose workflow is still going is left alone.
     *
     * No worker is started here, which is the point rather than a shortcut: the
     * workflow exists and is running, and there is nothing to run it - so the
     * row stays at QUEUED for as long as this test likes, which is exactly the
     * state the sweep meets and cannot tell from a stranded one by looking at
     * the row. The refusal comes from the Temporal server, on the id.
     */
    @Test
    fun `a task whose workflow is already running is not started again`() {
        val engine = engine(OneTurnThenDone())

        engine.begin(TASK)

        assertThat(engine.recover(TASK)).describedAs("somebody already has it").isFalse()
        assertThat(engine.recover(TASK)).describedAs("and asking twice more changes nothing").isFalse()
    }

    /**
     * A turn lost with its worker does not end the task. Issue #28.
     *
     * What a restart does to a turn on Temporal: the activity attempt is written
     * off - by its heartbeat, or its timeout - and the workflow is told. It used
     * to end there with the row saying RUNNING, which the list draws as Working
     * for ever. The loop is written to be entered again, so the workflow asks
     * again, and the task goes on to its end.
     */
    @Test
    fun `a turn lost with its worker is taken again and the task goes on`() {
        val worker = environment.newWorker(QUEUE)
        val turns = LosesFirstTurn()
        val engine = engine(turns)
        engine.register(worker)
        environment.start()

        engine.begin(TASK)
        environment.workflowClient
            .newUntypedWorkflowStub(TemporalTaskEngine.temporalWorkflowId(TASK))
            .getResult(Void::class.java)

        assertThat(turns.taken).describedAs("the lost turn and the one after it").isEqualTo(2)
    }

    /**
     * A turn that outlives the step timeout is not run twice. Task 88 on
     * 2026-12-22: Temporal wrote its turn off at the timeout, the workflow took
     * the turn again, and the first copy - still inside a model call - went on
     * beside the second for half an hour, past two Stops. Here the first turn
     * would hang on for ten seconds against a one-second timeout: it has to be
     * hung up, and the turn taken again must not begin until it has ended.
     * Issue #129.
     */
    @Test
    fun `a turn past the step timeout is hung up and the next begins only once it has ended`() {
        val hangups = TaskHangups { 30L }
        val running = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val taken = java.util.concurrent.atomic.AtomicInteger()
        val firstHungUp = java.util.concurrent.atomic.AtomicBoolean()
        val loop = org.mockito.Mockito.mock(TaskLoop::class.java)
        org.mockito.Mockito.`when`(loop.advance(TASK)).thenAnswer {
            val turn = taken.incrementAndGet()
            val hangup = hangups.open(TASK)
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                if (turn == 1) {
                    // A model call that does not come back by itself; only a hang-up ends it.
                    val until = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos()
                    while (!hangup.hungUp && System.nanoTime() < until) Thread.sleep(20)
                    firstHungUp.set(hangup.hungUp)
                    // Still closing when Temporal's own clock runs out, a moment after the hang-up. One that ended in
                    // between was a turn that finished in time, with nothing written off to note.
                    Thread.sleep(700)
                    TaskTurn.Working
                } else {
                    TaskTurn.Over
                }
            } finally {
                running.decrementAndGet()
                hangups.close(TASK, hangup)
            }
        }
        val recovery = object : io.mszymanski.orknux.workflow.execution.StepRecovery {
            override fun stepHeartbeatSeconds(): Long = 0
            override fun stepTimeoutSeconds(): Long = 1
            override fun restartAttempts(): Int = 1
        }
        val worker = environment.newWorker(QUEUE)
        val engine = TemporalTaskEngine(
            client = environment.workflowClient,
            temporal = TemporalProperties(taskQueue = QUEUE),
            properties = TaskProperties(),
            activities = TaskActivitiesImpl(loop, recovery, hangups),
            recovery = recovery,
        )
        engine.register(worker)
        environment.start()

        engine.begin(TASK)
        environment.workflowClient
            .newUntypedWorkflowStub(TemporalTaskEngine.temporalWorkflowId(TASK))
            .getResult(Void::class.java)

        assertThat(firstHungUp.get()).describedAs("the turn past its timeout was hung up").isTrue()
        assertThat(most.get()).describedAs("turns of the task running at once").isEqualTo(1)
        assertThat(taken.get()).describedAs("the turn written off and the one after it").isEqualTo(2)
        // The turn taken again says so in the task's log.
        org.mockito.Mockito.verify(loop, org.mockito.Mockito.times(1)).retried(TASK, TaskWorkflowImpl.RETRIED_TIMEOUT)
    }

    /**
     * The timeout can run out while a turn is still preparing its prompt,
     * before its rounds listen for a hang-up. The activity holds the task from
     * its first line, so the turn taken again still waits for it, and the late
     * turn finds itself hung up as soon as its rounds begin. ChatGPT's review
     * of #129.
     */
    @Test
    fun `a turn still preparing when its time runs out is waited for too`() {
        val hangups = TaskHangups { 30L }
        val running = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val taken = java.util.concurrent.atomic.AtomicInteger()
        val lateFoundHungUp = java.util.concurrent.atomic.AtomicBoolean()
        val loop = org.mockito.Mockito.mock(TaskLoop::class.java)
        org.mockito.Mockito.`when`(loop.advance(TASK)).thenAnswer {
            val turn = taken.incrementAndGet()
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            try {
                // Preparing: deaf to any hang-up, past the one-second timeout.
                if (turn == 1) Thread.sleep(2_500)
                val hangup = hangups.open(TASK)
                try {
                    if (turn == 1) {
                        lateFoundHungUp.set(hangup.hungUp)
                        TaskTurn.Working
                    } else {
                        TaskTurn.Over
                    }
                } finally {
                    hangups.close(TASK, hangup)
                }
            } finally {
                running.decrementAndGet()
            }
        }
        val recovery = object : io.mszymanski.orknux.workflow.execution.StepRecovery {
            override fun stepHeartbeatSeconds(): Long = 0
            override fun stepTimeoutSeconds(): Long = 1
            override fun restartAttempts(): Int = 1
        }
        val worker = environment.newWorker(QUEUE)
        val engine = TemporalTaskEngine(
            client = environment.workflowClient,
            temporal = TemporalProperties(taskQueue = QUEUE),
            properties = TaskProperties(),
            activities = TaskActivitiesImpl(loop, recovery, hangups),
            recovery = recovery,
        )
        engine.register(worker)
        environment.start()

        engine.begin(TASK)
        environment.workflowClient
            .newUntypedWorkflowStub(TemporalTaskEngine.temporalWorkflowId(TASK))
            .getResult(Void::class.java)

        assertThat(lateFoundHungUp.get()).describedAs("the late turn's rounds began hung up").isTrue()
        assertThat(most.get()).describedAs("turns of the task running at once").isEqualTo(1)
        assertThat(taken.get()).isEqualTo(2)
    }

    /** Only the turn's own time running out is a timeout; a missed heartbeat is a worker lost. ChatGPT's review of #129. */
    @Test
    fun `a missed heartbeat is not called a timeout`() {
        fun timedOut(type: io.temporal.api.enums.v1.TimeoutType) = io.temporal.failure.TimeoutFailure("timed out", null, type)

        assertThat(TaskWorkflowImpl.retriedAfter(timedOut(io.temporal.api.enums.v1.TimeoutType.TIMEOUT_TYPE_START_TO_CLOSE)))
            .isEqualTo(TaskWorkflowImpl.RETRIED_TIMEOUT)
        assertThat(TaskWorkflowImpl.retriedAfter(timedOut(io.temporal.api.enums.v1.TimeoutType.TIMEOUT_TYPE_HEARTBEAT)))
            .isEqualTo(TaskWorkflowImpl.RETRIED_FAILURE)
        assertThat(TaskWorkflowImpl.retriedAfter(timedOut(io.temporal.api.enums.v1.TimeoutType.TIMEOUT_TYPE_SCHEDULE_TO_CLOSE)))
            .isEqualTo(TaskWorkflowImpl.RETRIED_FAILURE)
        assertThat(TaskWorkflowImpl.retriedAfter(IllegalStateException("gone"))).isEqualTo(TaskWorkflowImpl.RETRIED_FAILURE)
        assertThat(TaskWorkflowImpl.retriedAfter(null)).isEqualTo(TaskWorkflowImpl.RETRIED_FAILURE)
    }

    /** A turn that failed rather than ran out of time is noted as that, not as a timeout. ChatGPT's review of #129. */
    @Test
    fun `a turn taken again after a failure says it failed, not that it timed out`() {
        val hangups = TaskHangups { 30L }
        val taken = java.util.concurrent.atomic.AtomicInteger()
        val loop = org.mockito.Mockito.mock(TaskLoop::class.java)
        org.mockito.Mockito.`when`(loop.advance(TASK)).thenAnswer {
            if (taken.incrementAndGet() == 1) throw IllegalStateException("the model provider went away")
            TaskTurn.Over
        }
        val recovery = object : io.mszymanski.orknux.workflow.execution.StepRecovery {
            override fun stepHeartbeatSeconds(): Long = 0
            override fun stepTimeoutSeconds(): Long = 30
            override fun restartAttempts(): Int = 1
        }
        val worker = environment.newWorker(QUEUE)
        val engine = TemporalTaskEngine(
            client = environment.workflowClient,
            temporal = TemporalProperties(taskQueue = QUEUE),
            properties = TaskProperties(),
            activities = TaskActivitiesImpl(loop, recovery, hangups),
            recovery = recovery,
        )
        engine.register(worker)
        environment.start()

        engine.begin(TASK)
        environment.workflowClient
            .newUntypedWorkflowStub(TemporalTaskEngine.temporalWorkflowId(TASK))
            .getResult(Void::class.java)

        assertThat(taken.get()).isEqualTo(2)
        org.mockito.Mockito.verify(loop, org.mockito.Mockito.times(1)).retried(TASK, TaskWorkflowImpl.RETRIED_FAILURE)
        org.mockito.Mockito.verify(loop, org.mockito.Mockito.never()).retried(TASK, TaskWorkflowImpl.RETRIED_TIMEOUT)
    }

    /** Fails the first turn the way a worker that died does, and ends on the second. */
    private class LosesFirstTurn : TaskActivities {
        var taken = 0
        override fun advanceTask(plan: TaskPlan): TaskTurnReport {
            taken += 1
            if (taken == 1) throw IllegalStateException("the worker went away")
            return TaskTurnReport(going = false)
        }
    }

    /**
     * Ends the loop after one turn; the point is that it is reached at all.
     *
     * One per test rather than shared, so a count read in one is a count that
     * test made.
     */
    private class OneTurnThenDone : TaskActivities {
        var taken = 0
        override fun advanceTask(plan: TaskPlan): TaskTurnReport {
            taken += 1
            return TaskTurnReport(going = false)
        }
    }

    private companion object {
        /** One task, so both tests are about the same workflow id. */
        const val TASK = 7L
    }
}
