package io.mszymanski.orknux.server.trigger

import io.mszymanski.orknux.workflow.execution.ExecutionStepRepository
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/**
 * The Slack "is typing" mark for work in a session after its step finished:
 * a turn a goal, a watcher, a reminder or an answer woke, and a goal's
 * reviewer judging one. The session's last step names the run, and the run's
 * input is the Slack message it came from; [TriggerWorking.following] does the
 * rest, and only where the trigger marked that message.
 */
@Component
class SessionWorkingMark(
    private val steps: ExecutionStepRepository,
    private val executions: WorkflowExecutionRepository,
    private val working: TriggerWorking,
) {
    fun <T> during(session: Long?, body: () -> T): T {
        val run = session?.let { steps.findFirstBySessionIdOrderByIdDesc(it) }?.let { executions.findByIdOrNull(it.executionId) }
            ?: return body()
        return working.following(run.input, run.workspaceId, body)
    }
}
