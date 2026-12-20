package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.lang.management.ManagementFactory
import java.lang.management.MemoryPoolMXBean
import java.lang.management.MemoryType
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The walls between one agent turn and the rest of the server. Issue #616.
 *
 * A turn holds its whole conversation in memory - the briefing, every page a
 * skill_load brought in, every tool result, the pictures on the message - and
 * sends all of it again on every round. One fat turn is a few hundred
 * megabytes at its peak; a handful of them at once, which is what pressing
 * Re-run on a run that is still going does, is the heap. Nothing said no: the
 * server carried on into an OutOfMemoryError and took every other run, chat
 * and page down with it.
 *
 * So three walls, each one an administrator's switch with its number beside
 * it, and each read when it is needed rather than at start-up:
 *
 * - **Turns at once.** How many agent turns - workflow agent steps, chats and
 *   tasks together - may be running in this process. One more waits for a
 *   place, for as long as [BulkheadValues.turnWaitSeconds] says, and is then
 *   refused with a sentence that says why. A subagent runs inside the turn that
 *   asked for it and takes no place of its own, or a parent holding the last
 *   place would wait on a child that is waiting on it.
 * - **Heap after GC.** Before a turn starts and before each of its rounds, the
 *   old generation as the last collection left it. Usage *after* a collection
 *   and not raw usage, because raw usage is mostly garbage nobody has swept yet
 *   and would stop turns for churn; what is left after a collection is what is
 *   really held. Above the line, the turn ends with a refusal rather than
 *   carrying on into an OutOfMemoryError.
 * - **What a turn holds.** No single tool result kept longer than
 *   [BulkheadValues.toolResultKb], and the results together held to
 *   [BulkheadValues.turnMemoryMb] - the oldest ones first replaced by a line
 *   saying what was dropped and how to get it back, the way the session's own
 *   memory budget already treats what it carries between turns.
 *
 * Off restores exactly what happened before each wall existed.
 */
@Component
class Bulkheads(
    private val settings: InstallationSettingRepository,
    /** Where Tasks at once comes from; see [taskTurn]. */
    private val tuning: Tuning,
    /**
     * Whether the real heap is read at all. Off only in the test build, whose
     * one JVM holds a cache of Spring contexts and sits above any sensible line
     * for reasons that have nothing to do with a turn - 0.9.9.18's build had the
     * guard refuse the turns of a test that was not about it. The tests of the
     * guard hand it their own readings.
     */
    @org.springframework.beans.factory.annotation.Value("\${orknux.bulkheads.read-heap:true}") readHeap: Boolean = true,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Turns running now, guarded by [lock]; a counter rather than a Semaphore so the cap can change while held. */
    private var running = 0
    private val lock = ReentrantLock()
    private val freed = lock.newCondition()

    /**
     * Turns that are waiting, blocked, for a place: a chat, a Slack reply, a
     * workflow's agent step. Guarded by [lock]. A task never waits that way, and
     * it never takes a place one of these is waiting for. Issue #41.
     */
    private var peopleWaiting = 0

    /** Of the [running] turns, how many are a task's. Guarded by [lock]. */
    private var tasksRunning = 0

    /**
     * Tasks that asked for a place and were told to come back, oldest first -
     * first in, first out. Guarded by [lock]. It is a copy of what each task's
     * `queued_at` says, kept in memory so that taking a place is a decision made
     * under the lock; a restart rebuilds it as the tasks ask again, in the order
     * the engine picks them up. Issue #41.
     */
    private val queue = ArrayList<Waiting>()

    private class Waiting(val taskId: Long, val since: OffsetDateTime, var seen: Long)

    /** Told, outside the lock, that a place has come free; see [onPlaceFree]. */
    private val whenFree = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Where the heap reading comes from; replaced in tests, which cannot fill a real heap on purpose. */
    internal var heapAfterGc: () -> Int? = if (readHeap) ::oldGenerationAfterGcPercent else { -> null }

    /** What is set now, each value at its default where nobody has set it. */
    fun values(): BulkheadValues {
        val held = settings.findAllById(NAMES).associate { it.name to it.value }
        fun flag(name: String, default: Boolean) = held[name]?.toBooleanStrictOrNull() ?: default
        fun number(name: String, default: Int) = held[name]?.toIntOrNull() ?: default
        return BulkheadValues(
            turnsEnabled = flag(TURNS_ENABLED, BulkheadValues.DEFAULT.turnsEnabled),
            turnsAtOnce = number(TURNS_AT_ONCE, BulkheadValues.DEFAULT.turnsAtOnce),
            turnWaitSeconds = number(TURN_WAIT_SECONDS, BulkheadValues.DEFAULT.turnWaitSeconds),
            heapEnabled = flag(HEAP_ENABLED, BulkheadValues.DEFAULT.heapEnabled),
            heapPercent = number(HEAP_PERCENT, BulkheadValues.DEFAULT.heapPercent),
            memoryEnabled = flag(MEMORY_ENABLED, BulkheadValues.DEFAULT.memoryEnabled),
            turnMemoryMb = number(TURN_MEMORY_MB, BulkheadValues.DEFAULT.turnMemoryMb),
            toolResultKb = number(TOOL_RESULT_KB, BulkheadValues.DEFAULT.toolResultKb),
        )
    }

    /** Stores all of them at once, refusing the lot if one is out of range. */
    @Transactional
    fun save(values: BulkheadValues, by: String) {
        check(TURNS_AT_ONCE, values.turnsAtOnce, 1, 1000)
        check(TURN_WAIT_SECONDS, values.turnWaitSeconds, 0, 3600)
        check(HEAP_PERCENT, values.heapPercent, 50, 99)
        check(TURN_MEMORY_MB, values.turnMemoryMb, 1, 4096)
        check(TOOL_RESULT_KB, values.toolResultKb, 4, 65536)
        write(TURNS_ENABLED, values.turnsEnabled.toString(), by)
        write(TURNS_AT_ONCE, values.turnsAtOnce.toString(), by)
        write(TURN_WAIT_SECONDS, values.turnWaitSeconds.toString(), by)
        write(HEAP_ENABLED, values.heapEnabled.toString(), by)
        write(HEAP_PERCENT, values.heapPercent.toString(), by)
        write(MEMORY_ENABLED, values.memoryEnabled.toString(), by)
        write(TURN_MEMORY_MB, values.turnMemoryMb.toString(), by)
        write(TOOL_RESULT_KB, values.toolResultKb.toString(), by)
    }

    /** How many turns hold a place now, for the screen and for tests. */
    fun runningTurns(): Int = lock.withLock { running }

    /**
     * Runs [body] in a place, or answers [refused] with the reason where none
     * came free in time. With the wall off, [body] simply runs.
     */
    fun <T> turn(refused: (String) -> T, body: () -> T): T {
        val asked = values()
        if (!asked.turnsEnabled) return body()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(asked.turnWaitSeconds.toLong())
        lock.withLock {
            peopleWaiting += 1
            try {
                while (running >= values().turnsAtOnce.coerceAtLeast(1)) {
                    val left = deadline - System.nanoTime()
                    if (left <= 0L) {
                        log.warn("An agent turn was refused: {} were already running", running)
                        return refused(
                            "the server was already running ${asked.turnsAtOnce} agent turns at once and this one " +
                                "waited ${asked.turnWaitSeconds} seconds for a place - it can be asked again, and " +
                                "an administrator can raise Agent turns at once under Admin, Settings, Bulkheads",
                        )
                    }
                    // Woken by a turn ending, and at least every second, so a cap raised
                    // on the screen lets a waiting turn in without one having to end.
                    freed.await(minOf(left, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS)
                }
            } finally {
                peopleWaiting -= 1
            }
            running += 1
        }
        try {
            return body()
        } finally {
            lock.withLock {
                running -= 1
                freed.signalAll()
            }
            placeFreed()
        }
    }

    /**
     * Runs [body] - one turn of a task - in a place if there is one for it now,
     * and otherwise does not wait: answers [queued] with why, and the task is
     * Queued. Issue #41.
     *
     * A task is background work and nobody is on the other end of it, so it
     * never blocks a thread waiting, and it is never failed for there being no
     * place. It asks again - a few seconds on, and at once when a place frees,
     * see [onPlaceFree] - and takes its turn when it is its turn:
     *
     * - **First in, first out.** Only the task at the head of the queue, the one
     *   that has waited longest, may take a place; one that has not been here
     *   before waits behind those that have.
     * - **People first.** While a chat, a Slack reply or a step is blocked for a
     *   place, no task takes one. A person arriving when a place is free is
     *   never held up by the tasks queued: [turn] does not look at the queue.
     * - **Tasks at once.** Where [Tunable.TASKS_AT_ONCE] is set, no more tasks
     *   than that hold a place together, so they cannot take all of them.
     *
     * With the turns wall off the places are not counted at all - only the
     * Tasks at once number still applies, being an administrator's own choice.
     *
     * @param since when this task began waiting, which is its place in the queue;
     *   now where it has not been waiting.
     */
    fun <T> taskTurn(taskId: Long, since: OffsetDateTime, queued: (String) -> T, body: () -> T): T {
        val asked = values()
        val tasksCap = tuning[Tunable.TASKS_AT_ONCE]
        val counted = asked.turnsEnabled
        lock.withLock {
            prune()
            val full = counted && running >= asked.turnsAtOnce.coerceAtLeast(1)
            val tasksFull = tasksCap > 0 && tasksRunning >= tasksCap
            val head = queue.firstOrNull()
            val behind = head != null && head.taskId != taskId
            val people = counted && peopleWaiting > 0
            if (full || tasksFull || behind || people) {
                queue.firstOrNull { it.taskId == taskId }?.also { it.seen = System.nanoTime() }
                    ?: Waiting(taskId, since, System.nanoTime()).also { entered ->
                        queue.add(entered)
                        queue.sortWith(compareBy<Waiting> { it.since }.thenBy { it.taskId })
                    }
                return queued(why(asked, tasksCap))
            }
            queue.removeAll { it.taskId == taskId }
            if (counted) running += 1
            tasksRunning += 1
        }
        try {
            return body()
        } finally {
            lock.withLock {
                if (counted) running -= 1
                tasksRunning -= 1
                freed.signalAll()
            }
            placeFreed()
        }
    }

    /** Why a task has no place now, in the words the task page shows. Under [lock]. */
    private fun why(asked: BulkheadValues, tasksCap: Int): String {
        fun turns(n: Int) = if (n == 1) "1 agent turn is" else "$n agent turns are"
        fun tasks(n: Int) = if (n == 1) "1 task is" else "$n tasks are"
        return "waiting for a free place - " + when {
            tasksCap > 0 && tasksRunning >= tasksCap -> "${tasks(tasksRunning)} running, the most that tasks may at once ($tasksCap)"
            asked.turnsEnabled && running >= asked.turnsAtOnce.coerceAtLeast(1) -> "${turns(running)} running"
            asked.turnsEnabled && peopleWaiting > 0 -> "people are waiting for a place and go first"
            else -> "tasks that were waiting before it go first"
        }
    }

    /**
     * What holds a queued task back right now, for a page that says why: the
     * words [taskTurn] answered it with, but read afresh, and said kindly of the
     * one at the head of the queue that has only to be woken. Issue #41.
     */
    fun placeReason(taskId: Long): String {
        val asked = values()
        val tasksCap = tuning[Tunable.TASKS_AT_ONCE]
        return lock.withLock {
            val head = queue.firstOrNull()?.taskId == taskId
            val full = (asked.turnsEnabled && running >= asked.turnsAtOnce.coerceAtLeast(1)) ||
                (tasksCap > 0 && tasksRunning >= tasksCap)
            if (head && !full && !(asked.turnsEnabled && peopleWaiting > 0)) {
                "waiting for a free place - one has just come free and it is next"
            } else {
                why(asked, tasksCap)
            }
        }
    }

    /**
     * Puts tasks that were waiting before a restart back in the queue, in the
     * order they were waiting in, so the first to ask again is not the first to
     * be let in. Issue #41.
     */
    fun seed(waiting: List<Pair<Long, OffsetDateTime>>) {
        lock.withLock {
            waiting.forEach { (id, since) ->
                if (queue.none { it.taskId == id }) queue.add(Waiting(id, since, System.nanoTime()))
            }
            queue.sortWith(compareBy<Waiting> { it.since }.thenBy { it.taskId })
        }
    }

    /** Forgets a task that is not going to ask again - over, stopped, deleted. */
    fun forget(taskId: Long) {
        lock.withLock { queue.removeAll { it.taskId == taskId } }
    }

    /**
     * Drops tasks that stopped asking, so one that was stopped or lost does not
     * hold the head of the queue for ever. A task waiting asks every few
     * seconds, so a minute and a half of silence is a task gone.
     */
    private fun prune() {
        val now = System.nanoTime()
        queue.removeAll { now - it.seen > TimeUnit.SECONDS.toNanos(QUEUE_SILENCE_SECONDS) }
    }

    /** Tasks holding a place now, for the screen and for tests. */
    fun runningTasks(): Int = lock.withLock { tasksRunning }

    /** Tasks waiting for a place now, in the order they will be let in. */
    fun queuedTasks(): List<Long> = lock.withLock { prune(); queue.map { it.taskId } }

    /** Called, outside the lock, whenever a turn lets go of its place: how waiting tasks hear of it at once. */
    fun onPlaceFree(listener: () -> Unit) {
        whenFree.add(listener)
    }

    private fun placeFreed() {
        whenFree.forEach { runCatching { it() }.onFailure { why -> log.warn("A place-freed listener failed", why) } }
    }

    /**
     * Why a turn must not go on, or null where it may: the old generation fuller
     * after its last collection than the line allows.
     */
    fun heapRefusal(): String? {
        val asked = values()
        if (!asked.heapEnabled) return null
        val now = heapAfterGc() ?: return null
        if (now < asked.heapPercent) return null
        log.warn("An agent turn was stopped: the heap was {}% full after its last collection", now)
        return "the server's memory was $now% full after its last clean-up, above the ${asked.heapPercent}% an " +
            "agent turn may start or carry on at, so this turn was stopped rather than risk the whole server - " +
            "it can be asked again once the server is less busy"
    }

    /**
     * Holds the tool results in [conversation] to what one turn may keep, in
     * place. Answers how many were cut or dropped.
     *
     * The newest result is never dropped whole, only cut: it is the one the
     * model is about to read. Everything else is dropped oldest first, its
     * place kept by a line so the call it answered still has an answer.
     */
    fun bound(conversation: MutableList<ChatTurn>): Int {
        val asked = values()
        if (!asked.memoryEnabled) return 0
        val longest = asked.toolResultKb * 1024
        var changed = 0
        val results = conversation.indices.filter { conversation[it].respondingTo != null }
        for (at in results) {
            val one = conversation[at]
            /*
             * Not twice. A result already cut is longer than the limit by its
             * own note, so it was cut again on every round - the same text with
             * a different count in the note - and the request stopped extending
             * the last one there, which is what a provider caching the prompt
             * by its prefix needs it to do.
             */
            if (one.content.length > longest && CUT_MARK !in one.content) {
                conversation[at] = one.copy(content = cut(one.content, longest))
                changed += 1
            }
        }
        val budget = asked.turnMemoryMb.toLong() * 1024 * 1024
        var held = results.sumOf { conversation[it].content.length.toLong() }
        /*
         * Once over, down to half rather than just under. Dropping only what
         * tipped it over drops one more result on every round from then on,
         * each changing the request at a new place; dropping to half changes
         * it once and leaves room for the rounds after.
         */
        val target = if (held > budget) budget / 2 else budget
        for (at in results.dropLast(1)) {
            if (held <= target) break
            val one = conversation[at]
            if (one.content.startsWith(DROPPED)) continue
            val note = "$DROPPED ${one.content.length} characters, to keep this turn within the memory it may " +
                "hold. Call the tool again if you still need what it said.]"
            held -= one.content.length - note.length
            conversation[at] = one.copy(content = note)
            changed += 1
        }
        return changed
    }

    private fun cut(said: String, longest: Int): String =
        said.take(longest) + "\n[${said.length - longest}$CUT_MARK " +
            "tool result may hold ${longest / 1024} KB in a turn. Ask for less - a narrower query, fewer pages - " +
            "rather than calling it the same way again.]"

    private fun check(name: String, value: Int, min: Int, max: Int) {
        if (value !in min..max) throw BulkheadValueOutOfRangeException(name, value, min, max)
    }

    private fun write(name: String, value: String, by: String) {
        val held = settings.findById(name).orElse(null) ?: InstallationSetting(name = name)
        held.value = value
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    companion object {
        const val TURNS_ENABLED = "bulkhead.turns.enabled"
        const val TURNS_AT_ONCE = "bulkhead.turns.at.once"
        const val TURN_WAIT_SECONDS = "bulkhead.turn.wait.seconds"
        const val HEAP_ENABLED = "bulkhead.heap.enabled"
        const val HEAP_PERCENT = "bulkhead.heap.percent"
        const val MEMORY_ENABLED = "bulkhead.memory.enabled"
        const val TURN_MEMORY_MB = "bulkhead.turn.memory.mb"
        const val TOOL_RESULT_KB = "bulkhead.tool.result.kb"
        val NAMES = listOf(
            TURNS_ENABLED, TURNS_AT_ONCE, TURN_WAIT_SECONDS, HEAP_ENABLED, HEAP_PERCENT,
            MEMORY_ENABLED, TURN_MEMORY_MB, TOOL_RESULT_KB,
        )

        /** What a cut result says, so a second pass leaves it alone. */
        /** How long a queued task may go without asking again before it is taken to be gone. */
        const val QUEUE_SILENCE_SECONDS = 90L

        const val CUT_MARK = " more characters of this result were not kept: one"

        /** How a dropped result begins, so a second pass leaves it alone. */
        const val DROPPED = "[This tool result was dropped:"

        /**
         * The largest heap pool - the old generation under Serial, Parallel and
         * G1 alike - as full as its last collection left it, in percent.
         */
        private val tenured: MemoryPoolMXBean? = runCatching {
            ManagementFactory.getMemoryPoolMXBeans()
                .filter { it.type == MemoryType.HEAP && it.isValid && it.isCollectionUsageThresholdSupported }
                .filter { (it.usage?.max ?: -1) > 0 }
                .maxByOrNull { it.usage.max }
        }.getOrNull()

        fun oldGenerationAfterGcPercent(): Int? {
            val after = tenured?.collectionUsage ?: return null
            val max = after.max.takeIf { it > 0 } ?: return null
            return (after.used * 100 / max).toInt()
        }
    }
}

/** The three walls as set; see [Bulkheads]. */
data class BulkheadValues(
    val turnsEnabled: Boolean,
    val turnsAtOnce: Int,
    val turnWaitSeconds: Int,
    val heapEnabled: Boolean,
    val heapPercent: Int,
    val memoryEnabled: Boolean,
    val turnMemoryMb: Int,
    val toolResultKb: Int,
) {
    companion object {
        /**
         * What protects a server of two or three gigabytes: four fat turns at
         * once is about a gigabyte at their peak, 85% after a collection is
         * still room for the turn in flight to finish its round, and 48 MB of
         * tool results is far past what any model's window takes - so a turn
         * that hits it was going to be refused by its provider anyway.
         */
        val DEFAULT = BulkheadValues(
            turnsEnabled = true,
            turnsAtOnce = 4,
            turnWaitSeconds = 120,
            heapEnabled = true,
            heapPercent = 85,
            memoryEnabled = true,
            turnMemoryMb = 48,
            toolResultKb = 512,
        )
    }
}

class BulkheadValueOutOfRangeException(val setting: String, val value: Int, val min: Int, val max: Int) :
    RuntimeException("$value is not a value $setting can take. Choose between $min and $max."), Refusal {
    override val arguments get() = mapOf("setting" to setting, "value" to value, "min" to min, "max" to max)
}
