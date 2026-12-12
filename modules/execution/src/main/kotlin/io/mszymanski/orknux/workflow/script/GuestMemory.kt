package io.mszymanski.orknux.workflow.script

import io.mszymanski.orknux.workflow.ExecutionKnob
import io.mszymanski.orknux.workflow.ExecutionTuning
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The wall between one large file and the rest of the server.
 *
 * A sandbox reads a stored file whole: `orknux.session.store.get` hands a
 * 150 MB ZIP to a plugin's `upload` or a `code_run` program as a 200 MB base64
 * string, which the guest copies into a string of its own, decodes, and hands
 * back - several copies of the file alive at once, on the server's one heap.
 * Two of those together, or one beside a busy afternoon of chats, and the JVM
 * ran out of memory: every chat, run and page went with it, and the person
 * who asked saw a 502. Nothing in between said no.
 *
 * So every large read is charged against one budget, shared by both sandboxes
 * and by orkbox_import, which reads a file whole into a box: a share of the heap,
 * [ExecutionKnob.LARGE_FILES_HEAP_PERCENT]. A read that does not fit waits for
 * room, up to [ExecutionKnob.LARGE_FILES_WAIT_SECONDS], and is then refused
 * with a sentence saying why - and a file that could never fit is refused at
 * once, pointing at the box, where large files are worked on outside this
 * heap. The charge is held until the sandbox call that made it ends, because
 * that is when its copies can be collected.
 */
@Component
class GuestMemory(
    private val tuning: ExecutionTuning = ExecutionTuning.DEFAULTS,
    /** The heap the share is of; replaced in tests, which cannot size a real one. */
    private val heap: () -> Long = { Runtime.getRuntime().maxMemory() },
) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val lock = ReentrantLock()
    private val freed = lock.newCondition()
    private var held = 0L

    /** What the sandbox call running on this thread has charged, released when it ends; null outside one. */
    private val scope = ThreadLocal<LongArray?>()

    /** The whole budget, in bytes. */
    fun budget(): Long = heap() / 100 * tuning.valueOf(ExecutionKnob.LARGE_FILES_HEAP_PERCENT).coerceIn(1, 90)

    /** What is charged now, for the screen and for tests. */
    fun heldBytes(): Long = lock.withLock { held }

    /**
     * Runs one sandbox call, releasing what its reads charged when it ends. A
     * call made inside another - a plugin reached from a program - charges the
     * outer one, which ends last.
     */
    fun <T> scoped(body: () -> T): T {
        if (scope.get() != null) return body()
        val mine = LongArray(1)
        scope.set(mine)
        try {
            return body()
        } finally {
            scope.remove()
            release(mine[0])
        }
    }

    /**
     * Charges a read of [size] stored bytes to the call on this thread, as the
     * [copies] of it the read will make. Outside a sandbox call nothing is held
     * after the read, so nothing is charged.
     *
     * @throws Refused where it cannot be held, with the sentence to say.
     */
    fun charge(size: Long, what: String, copies: Int = GUEST_COPIES) {
        val mine = scope.get() ?: return
        val bytes = size * copies
        reserve(bytes, size, what)
        mine[0] += bytes
    }

    /** Runs [body] with [size] held for it, as orkbox_import moving a file into a box does. */
    fun <T> holding(size: Long, what: String, copies: Int = HOST_COPIES, body: () -> T): T {
        val bytes = size * copies
        reserve(bytes, size, what)
        try {
            return body()
        } finally {
            release(bytes)
        }
    }

    private fun reserve(bytes: Long, size: Long, what: String) {
        if (bytes < FREE_BELOW) {
            lock.withLock { held += bytes }
            return
        }
        val budget = budget()
        if (bytes > budget) {
            log.warn("Refused {}: {} MB would need {} MB of the {} MB large files may take", what, mb(size), mb(bytes), mb(budget))
            throw Refused(
                "$what is ${mb(size)} MB, which this server cannot hold in memory here: reading it takes about " +
                    "${mb(bytes)} MB, and large files may take ${mb(budget)} MB at once. Work on it in a box " +
                    "instead - orkbox_import puts a stored file into one, outside this server's memory - or an " +
                    "administrator can raise Large files' share of the heap under Admin -> Settings -> Limits.",
            )
        }
        val wait = tuning.valueOf(ExecutionKnob.LARGE_FILES_WAIT_SECONDS).toLong().coerceAtLeast(0)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(wait)
        lock.withLock {
            while (held + bytes > budget()) {
                val left = deadline - System.nanoTime()
                if (left <= 0L) {
                    log.warn("Refused {}: {} MB of large files were already held", what, mb(held))
                    throw Refused(
                        "$what is ${mb(size)} MB, and other large files already take what this server keeps for " +
                            "them (${mb(held)} of ${mb(budget())} MB); it waited $wait seconds for room. Try again " +
                            "in a moment, or work on it in a box with orkbox_import.",
                        settled = false,
                    )
                }
                freed.await(minOf(left, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS)
            }
            held += bytes
        }
    }

    private fun release(bytes: Long) {
        if (bytes == 0L) return
        lock.withLock {
            held = (held - bytes).coerceAtLeast(0)
            freed.signalAll()
        }
    }

    /**
     * A read this server would not hold. [settled] is false where waiting
     * longer could change the answer - other files were holding the room.
     */
    class Refused(message: String, val settled: Boolean = true) : RuntimeException("$REFUSED_MARK $message") {
        override val message: String get() = super.message.orEmpty().removePrefix("$REFUSED_MARK ")
    }

    companion object {
        /** What a refusal's words start with as they cross a guest, so one wrapped by Python is still known. */
        const val REFUSED_MARK = "[large file] Refused:"

        /**
         * How many copies of a file one sandbox read makes: the stored text,
         * the string handed across, the guest's own (two bytes a character),
         * and what it decodes into.
         */
        const val GUEST_COPIES = 5

        /** How many orkbox_import makes: the bytes and the archive built from them. */
        const val HOST_COPIES = 3

        /** Below this a read is counted but never waits or is refused: a megabyte is not what takes a server down. */
        private const val FREE_BELOW = 8L * 1024 * 1024

        private fun mb(bytes: Long): Long = (bytes + 1024 * 1024 - 1) / (1024 * 1024)
    }
}
