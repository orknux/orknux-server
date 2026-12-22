package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.Hangup
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/** One server-sent frame of an answer being written: its event name and what it carries. */
class ChatFrame(val event: String, val payload: Any)

/**
 * One answer being written, and every frame it has produced so far.
 *
 * The answer is composed on a thread of its own and does not belong to any
 * request: the request that asked for it only relays what it produces, and so
 * may any other. That is issue #201. A text chat left while the agent was
 * thinking went on being answered (#335) and the answer was written to the
 * history - but a person who came back *while it was still being written* was
 * shown the question and nothing else, because the frames went down the one
 * connection that had been closed and the page that came back had no way to
 * hear about an answer still being composed. So the frames are kept here, from
 * the first, and whoever opens [ChatStreamAPI.follow] reads them from the start
 * and then live, exactly as the request that asked would have.
 *
 * Kept whole rather than trimmed to a window, because a reader who joins late
 * has to be able to draw the answer from its beginning; what is held is one
 * answer's worth of frames, which the history is about to hold anyway, and it
 * goes when the answer ends.
 */
class ChatGeneration(
    /** How this answer is stopped on purpose: Stop, or the voice panel's circle or a voice talking over it. */
    val hangup: Hangup = Hangup(),
    /**
     * A spoken turn. Stopped on purpose, it is hung up on as an ordinary part
     * of the conversation - somebody talked over it - and recorded as no
     * failure (#671). Its reader leaving stops nothing, as a typed turn's does
     * not (#615).
     */
    val voice: Boolean = false,
    /**
     * Started by the server rather than by somebody sending - [ChatWake]. A page
     * open on the chat did not ask for it and so has no stream reading it; it
     * waits for one of these instead ([ChatGenerations.awaitWoken]).
     */
    val woken: Boolean = false,
    /**
     * Whether a server that stops while this is being written answers it again
     * when it is back - see [ChatTurnLedger]. False only for "My Claude Code",
     * whose answer is the person's own Claude Code's to give and is not ours to
     * ask for twice.
     */
    val durable: Boolean = true,
) {
    /**
     * Where a [woken] turn stands among its chat's woken turns, counted from
     * one as each is registered; nought for any other. A page that followed one
     * waits next for one after it ([ChatGenerations.awaitWoken]'s `after`).
     */
    @Volatile var wokenSeq: Long = 0
        internal set

    private val lock = Object()
    private val frames = ArrayList<ChatFrame>()
    private var over = false

    /**
     * How many times the turn had been taken up again when this one began, as
     * its `chat_turn` row said; null where it has no row. [ChatService.finishSend]
     * keeps an answer only while the row still says the same: a higher count
     * means another server took the turn over - this one was handed over as it
     * stopped, and went on - and the answer is that server's to give.
     */
    @Volatile
    var take: Int? = null

    /** Whether [ChatTurnLedger] made this turn's `chat_turn` row, rather than finding one; a withdrawn claim lets go of only its own. */
    @Volatile
    var wroteLedger: Boolean = false

    /**
     * Which turn this is, as its first frame says. A page that lost its stream
     * and follows again can then tell the answer it was reading from one the
     * server started afresh after a restart, whose frames are not a replay of
     * the ones it has drawn.
     */
    val turn: String = java.util.UUID.randomUUID().toString()

    init {
        frames.add(ChatFrame("turn", mapOf("id" to turn)))
    }

    /** Adds a frame for every reader, present and future. Ignored once [finish]ed. */
    fun post(event: String, payload: Any) {
        synchronized(lock) {
            if (over) return
            frames.add(ChatFrame(event, payload))
            lock.notifyAll()
        }
    }

    /** Waits up to [millis] for the answer to end, and says whether it has. */
    fun awaitOver(millis: Long): Boolean {
        val until = System.nanoTime() + millis * 1_000_000
        synchronized(lock) {
            while (!over) {
                val left = (until - System.nanoTime()) / 1_000_000
                if (left <= 0) return false
                lock.wait(left)
            }
            return true
        }
    }

    /** Whether the answer has ended, so there is nothing left to follow. */
    fun isOver(): Boolean = synchronized(lock) { over }

    /** Every frame so far, without waiting for more: for a test to look at what a reader would be sent. */
    internal fun framesSoFar(): List<ChatFrame> = synchronized(lock) { frames.toList() }

    /** Says there will be no more frames, however the answer ended. */
    fun finish() {
        synchronized(lock) {
            over = true
            lock.notifyAll()
        }
    }

    /**
     * The frame at [at], waiting for it to be written if it has not been yet, or
     * null once the answer is over and there is nothing at [at] to wait for.
     *
     * By position rather than by a queue per reader, so a reader is nothing but
     * a number: one that arrives late starts at nought and catches up, and none
     * of them can take a frame away from another.
     */
    @Throws(InterruptedException::class)
    fun frameAt(at: Int): ChatFrame? {
        synchronized(lock) {
            while (frames.size <= at && !over) lock.wait()
            return frames.getOrNull(at)
        }
    }
}

/**
 * The answers being written right now, so one can be stopped - or followed -
 * from outside the request that is writing it.
 *
 * A text chat that is left goes on being answered - that is the whole of issue
 * #335, and it is why a lost reader no longer stops the model there. So stopping
 * on purpose needs a door of its own: the Stop button closes the stream *and*
 * calls the interrupt endpoint, and this is what that endpoint reaches through
 * to the [Hangup] the answering thread is holding. Without it, Stop in an
 * asynchronous chat would close the browser's connection and leave the model
 * writing - which is exactly the waste #299 set out to end.
 *
 * And coming back needs one too (#201): a page opened on a chat whose answer is
 * still being written asks for it here, and reads it from its first frame.
 *
 * Keyed by chat rather than by turn: a person presses Stop on a chat, not on a
 * turn id they have never seen, and the rare two-in-flight case is stopped
 * together, which is what somebody pressing Stop meant. A generation removes
 * itself when its turn ends, so what is held here is only ever live ones.
 */
@Component
class ChatGenerations {

    private val inFlight = ConcurrentHashMap<Long, MutableList<ChatGeneration>>()

    /** Told of every [register], for pages waiting on a woken turn. */
    private val arrivals = Object()

    /**
     * The woken turns of each chat, with when each began, kept for
     * [WOKEN_KEPT_MILLIS] after it may have ended. A woken turn can be over
     * the moment it is registered - My Claude Code's reply arriving with no
     * turn waiting is written, posted and released in one breath - and a page
     * waiting in [awaitWoken] woke to find nothing in flight, so the reply
     * reached the history and not the page until a reload. Its frames are
     * kept, so it is followed whole all the same.
     */
    private val lastWoken = ConcurrentHashMap<Long, List<Pair<ChatGeneration, Long>>>()

    /** What numbers each woken turn: one count for every chat, so a number is never handed out twice. */
    private val woken = java.util.concurrent.atomic.AtomicLong()

    private fun noteWoken(chatId: Long, generation: ChatGeneration) {
        if (!generation.woken) return
        generation.wokenSeq = woken.incrementAndGet()
        val now = System.currentTimeMillis()
        fun fresh(held: List<Pair<ChatGeneration, Long>>) = held.filter { now - it.second <= WOKEN_KEPT_MILLIS }
        lastWoken.replaceAll { _, held -> fresh(held) }
        lastWoken.values.removeIf { it.isEmpty() }
        lastWoken.merge(chatId, listOf(generation to now)) { held, added -> fresh(held) + added }
    }

    /** Told when a chat has no turn left being answered; see [whenIdle]. */
    private val idle = java.util.concurrent.CopyOnWriteArrayList<(Long) -> Unit>()

    /** Told of every turn that starts; see [whenBusy]. */
    private val busy = java.util.concurrent.CopyOnWriteArrayList<(Long, ChatGeneration) -> Unit>()

    /** Told of every claim taken back unanswered; see [whenWithdrawn]. */
    private val withdrawn = java.util.concurrent.CopyOnWriteArrayList<(Long, ChatGeneration) -> Unit>()

    /** Calls [listener] as each claim is [withdraw]n. How [ChatTurnLedger] lets go of the row the claim made it write. */
    fun whenWithdrawn(listener: (Long, ChatGeneration) -> Unit) {
        withdrawn += listener
    }

    /** Calls [listener] as each turn is registered. How [ChatTurnLedger] writes down that one is being answered. */
    fun whenBusy(listener: (Long, ChatGeneration) -> Unit) {
        busy += listener
    }

    /** The chats a turn is being answered on in this process, for the beat that says they still are. */
    fun answeringChats(): Set<Long> = inFlight.filterValues { it.isNotEmpty() }.keys.toSet()

    /**
     * Calls [listener] each time a chat's last turn is released. How
     * [ChatWake] answers what arrived while a turn ran and that turn never read
     * - a person's message written after its last round, most of all.
     */
    fun whenIdle(listener: (Long) -> Unit) {
        idle += listener
    }

    /** Notes that a turn on this chat is being answered, until [release]. */
    /**
     * [register], but only where nothing is answering on this chat: false, and
     * nothing registered, where something is. Checked and registered in one
     * step, because the two apart let a woken turn and a person's send both
     * find the chat idle and answer it side by side - two turns writing into
     * one conversation, which a page open on it drew as every line twice.
     */
    fun registerIfIdle(chatId: Long, generation: ChatGeneration): Boolean {
        var claimed = false
        inFlight.compute(chatId) { _, held ->
            val list = held ?: java.util.concurrent.CopyOnWriteArrayList()
            if (list.isEmpty()) {
                list.add(generation)
                claimed = true
            }
            list
        }
        if (!claimed) return false
        busy.forEach { listener -> runCatching { listener(chatId, generation) } }
        synchronized(arrivals) {
            noteWoken(chatId, generation)
            arrivals.notifyAll()
        }
        return true
    }

    fun register(chatId: Long, generation: ChatGeneration) {
        inFlight.compute(chatId) { _, held ->
            (held ?: java.util.concurrent.CopyOnWriteArrayList()).apply { add(generation) }
        }
        busy.forEach { listener -> runCatching { listener(chatId, generation) } }
        synchronized(arrivals) {
            noteWoken(chatId, generation)
            arrivals.notifyAll()
        }
    }

    /**
     * The next turn the server starts on this chat by itself - a watcher firing,
     * an agent it asked answering - waiting until there is one, or null once
     * [given] says the reader waiting for it has gone.
     *
     * Only a woken turn: one somebody sent is already being read by the page that
     * sent it, and a second reader on the same page would draw it twice. And not
     * one that has already ended, which the history now holds.
     */
    @Throws(InterruptedException::class)
    fun awaitWoken(
        chatId: Long,
        /**
         * The [ChatGeneration.wokenSeq] of the woken turn the page followed last:
         * one after it is new even where it began and ended before this wait did
         * - in the moment between a page's two waits. Null for a page with none,
         * which waits for one woken after this wait begins.
         */
        after: Long? = null,
        given: () -> Boolean,
    ): ChatGeneration? {
        synchronized(arrivals) {
            // Noted under the same lock it is written under, so a turn woken after this line is one this wait sees.
            val before = after ?: lastWoken[chatId]?.lastOrNull()?.first?.wokenSeq ?: 0
            while (!given()) {
                // The oldest woken since, over already or not, so two in a row are followed in their order - see [lastWoken].
                lastWoken[chatId]?.firstOrNull { it.first.wokenSeq > before }?.let { return it.first }
                inFlight[chatId]?.lastOrNull { it.woken && !it.isOver() }?.let { return it }
                // Bounded, so a reader that left is noticed without a register to wake this.
                arrivals.wait(1_000)
            }
        }
        return null
    }

    /**
     * Forgets a turn that has ended, however it ended, and tells anybody
     * following it that there is nothing more to come. Here rather than left to
     * each door, because a follower waits for that and a door that forgot it
     * would hold a page open on an answer that is long over.
     */
    /**
     * Takes back a claim nothing was answered under - a woken turn that found
     * nothing to answer - without telling the idle listeners, which would only
     * wake it again to find nothing again.
     */
    fun withdraw(chatId: Long, generation: ChatGeneration) {
        generation.finish()
        // Nothing was answered under it, so there is nothing for a page to follow: a page handed it drew an empty turn.
        synchronized(arrivals) { lastWoken.computeIfPresent(chatId) { _, held -> held.filter { it.first !== generation }.ifEmpty { null } } }
        inFlight.computeIfPresent(chatId) { _, held ->
            held.remove(generation)
            held.ifEmpty { null }
        }
        withdrawn.forEach { listener -> runCatching { listener(chatId, generation) } }
    }

    fun release(chatId: Long, generation: ChatGeneration) {
        // Let go before it is said to be over: a reader who hears the end may send the next message at once, and found
        // this turn still here, joined it, and was read the same answer again.
        inFlight.computeIfPresent(chatId) { _, held ->
            held.remove(generation)
            held.ifEmpty { null }
        }
        generation.finish()
        if (!answering(chatId)) idle.forEach { listener -> runCatching { listener(chatId) } }
    }

    /**
     * Waits up to [millis] for nothing to be answering on this chat, and says
     * whether that is so. Stop waits on it, so the page reading the chat back
     * after it reads a turn that has ended - and what that turn did with it.
     */
    fun awaitIdle(chatId: Long, millis: Long): Boolean {
        val until = System.nanoTime() + millis * 1_000_000
        while (true) {
            val left = (until - System.nanoTime()) / 1_000_000
            val held = current(chatId) ?: return true
            if (left <= 0) return false
            // Read again rather than trusted: another turn may have begun by now.
            if (held.awaitOver(left)) Thread.sleep(5)
        }
    }

    /** Whether a turn on this chat is being answered right now. */
    fun answering(chatId: Long): Boolean = inFlight[chatId]?.isNotEmpty() == true

    /** The newest answer being written on this chat, or null where none is. */
    fun current(chatId: Long): ChatGeneration? = inFlight[chatId]?.lastOrNull()

    /**
     * Stops whatever is being answered on this chat, if anything is.
     *
     * Only hangs up: the answering thread reads that on its next piece and puts
     * itself back the way an interrupted turn is. Nothing here waits for that
     * to happen - the caller is a button press, not the turn. A spoken turn is
     * cut short ordinarily: talking over an answer is the conversation working,
     * not a failure (#671).
     */
    fun interrupt(chatId: Long) {
        inFlight[chatId]?.forEach { if (it.voice) it.hangup.hangUpOrdinarily() else it.hangup.hangUp() }
    }

    companion object {
        /** How long a woken turn is still found by a page that began waiting before it; see [lastWoken]. */
        const val WOKEN_KEPT_MILLIS = 30_000L
    }
}
