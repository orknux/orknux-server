package io.mszymanski.orknux.server.task

import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.OffsetDateTime

/**
 * Whether this process is on its way down, and when it came up.
 *
 * Stopping the application interrupts the turn a task is on, and a turn that is
 * interrupted looks exactly like a model that could not answer - so the loop
 * wrote FAILED, and a task that only had the misfortune to be mid-turn during a
 * deployment was over for good. Said here instead: what an interrupted turn
 * finds is not the model's refusal, and the row is left as it was, RUNNING, for
 * the next process to take up. Issue #28.
 *
 * [startedAt] is what a task's last word is measured against, to tell a task a
 * restart cut off from one that is simply working: a log not written to since
 * before this process existed was last written by another one.
 *
 * Set from the application's events and not from a lifecycle phase, because the
 * flag has to be up before the engine interrupts anything and down before it
 * takes anything up, which no one phase gives both of. A context closed is
 * announced before any lifecycle bean is stopped; a context that is only
 * stopped says nothing, so the engine that interrupts the turns says so itself
 * on the way down ([down]) and on the way up ([cameUp]).
 */
@Component
class TaskShutdown {

    @Volatile
    private var down = false

    /** Whether the application is stopping. */
    val stopping: Boolean get() = down

    /** When this process came up: when this bean was made, which is before any task can be carried. */
    @Volatile
    private var since: OffsetDateTime = OffsetDateTime.now()

    val startedAt: OffsetDateTime get() = since

    /** The application is stopping; whatever is interrupted from here on was not the model's doing. */
    fun down() {
        down = true
    }

    /**
     * Something is about to carry tasks. A context that was stopped and is
     * started again is up again, and what its tasks last said was said by the
     * process before.
     */
    fun cameUp() {
        since = OffsetDateTime.now()
        down = false
    }

    @EventListener
    fun closing(event: ContextClosedEvent) = down()
}
