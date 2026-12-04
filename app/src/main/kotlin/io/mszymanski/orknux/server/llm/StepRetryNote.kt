package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.workflow.execution.ExecutionStepRepository
import io.mszymanski.orknux.workflow.execution.StepRetrying
import io.mszymanski.orknux.workflow.execution.retryAt
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * Says in a step's session when its next attempt is.
 *
 * The session read "could not answer: ... rate limit" and then nothing, while
 * the run sat parked for its backoff, so whoever was watching could not tell a
 * run waiting to try again from one that had given up. The run's log said when;
 * the conversation, which is where people look, did not. An asked agent's
 * retry and a watcher's turn already write the same line where they run.
 *
 * Called inside the transaction that parks the step, so the line is there as
 * soon as the step is shown waiting.
 */
@Component
class StepRetryNote(
    private val steps: ExecutionStepRepository,
    private val sessions: LlmSessionRecorder,
    private val installation: InstallationSettings,
) {

    @EventListener
    fun retrying(event: StepRetrying) {
        val session = steps.findByExecutionIdAndNodeKey(event.executionId, event.nodeKey)?.sessionId ?: return
        sessions.note(session, said(event.attempt + 1, event.attempts, event.wait, Instant.now(), installation.workingZone()))
    }

    companion object {
        /** The line, for [next] of [of] after [wait] from [now]. */
        fun said(next: Int, of: Int, wait: Duration, now: Instant, zone: ZoneId): String =
            "Trying again at ${retryAt(now, wait, zone)}, in ${wait.toSeconds()}s: attempt $next of $of."
    }
}
