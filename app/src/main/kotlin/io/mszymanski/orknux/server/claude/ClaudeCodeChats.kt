package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE
import io.mszymanski.orknux.server.chat.ChatGeneration
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.device.DeviceCommand
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** Why "My Claude Code" is or is not offered here, for the picker and the corner. */
data class ClaudeCodeAvailability(val available: Boolean, val reason: String?)

/** A tool-use approval Claude Code is waiting on, as the channel relayed it. */
data class ClaudeCodePermission(val requestId: String, val toolName: String, val description: String, val inputPreview: String)

/**
 * A place a person talks to their Claude Code from that is neither an Orknux
 * chat nor a page waiting on its turn - a Slack thread switched to it. Nothing
 * waits there: a message is left for Claude Code and the replies, and the
 * approvals it wants, are delivered to the place as they come.
 */
interface ClaudeCodeDestination {
    /** Whether [place] is one of this destination's. */
    fun owns(place: String): Boolean

    /** Claude's [text] for [place], delivered; false where the place is not [user]'s or is gone. */
    fun reply(user: String, place: String, text: String): Boolean

    /** An approval Claude Code wants, shown at [place] with a way to answer it; false where it could not be. */
    fun permission(user: String, place: String, request: ClaudeCodePermission): Boolean
}

/** What leaving a message for Claude Code came to, where nothing waits for the reply. */
sealed interface ClaudeCodeLeft {
    /** Left for Claude Code; its reply goes to the place the message came from. */
    data object Sent : ClaudeCodeLeft

    /** Not sent, and why, in words for the person: not connected, or a verdict on an approval answered instead. */
    data class Said(val text: String) : ClaudeCodeLeft
}

/**
 * "My Claude Code": a chat answered by the person's own Claude Code session
 * rather than by a model of this installation's.
 *
 * Orknux carries text and nothing else. The person starts Claude Code
 * themselves, with the Orknux channel plugin; the plugin asks this server for
 * their messages ([DeviceKind.CLAUDE]), pushes each into the session, and posts
 * Claude's replies back here. Every model call is Claude Code's own, under its
 * own sign-in - this server never holds, forwards or uses a Claude credential,
 * which is the line Anthropic's terms draw for a third party.
 *
 * And it is each person's own: delivered only to the session of the person
 * whose chat it is, and never a model an agent, a workflow, a trigger or a
 * schedule can run on - those run for whoever set them off, which is a product using
 * somebody's plan, and they stay on the installation's own providers.
 */
@Service
class ClaudeCodeChats(
    private val links: DeviceLinks,
    private val chats: ChatSessionRepository,
    private val service: ChatService,
    private val generations: ChatGenerations,
    private val tuning: Tuning,
    private val mapper: ObjectMapper,
    private val web: io.mszymanski.orknux.server.security.WebProperties,
    /** The download links a message's files go to the plugin with. */
    private val files: ClaudeCodeFiles,
    /** How much of a chat came before a message, which the message carries as `earlier`; see [threadSoFar]. */
    private val history: ClaudeCodeHistory,
    /** Places other than a chat or a page - a Slack thread - and how a reply reaches each. */
    private val destinations: List<ClaudeCodeDestination> = emptyList(),
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * A turn waiting for its reply, by where it was asked from: a chat's id, or
     * "page-<uuid>" for Quick Chat and an editor's assistant. Completed by a
     * reply, or by an approval Claude Code wants. Held with whose it is.
     */
    private val waiting = ConcurrentHashMap<String, Pair<String, CompletableFuture<String>>>()

    /** Approvals Claude Code is waiting on, by request id: whose, and where it was asked from. */
    private val permissions = ConcurrentHashMap<String, Pair<String, String>>()

    /** Where each person last wrote to their Claude Code from, which is where an approval request is shown. */
    private val lastPlace = ConcurrentHashMap<String, String>()

    /**
     * What a waiting turn has heard of besides its reply, by the same place as
     * [waiting]: the message it sent, the tools Claude Code ran meanwhile
     * ([activity]), and the messages written into it while it waited ([relay]).
     */
    private class Watched(val user: String, val sent: DeviceCommand, val begun: Long) {
        /** The `at` the next tool Claude Code starts is drawn under; a tool's end finds its start by Claude Code's id. */
        val calls = AtomicInteger()
        val started = ConcurrentHashMap<String, Int>()

        /** When Claude Code was last heard from on this turn - its message taken, a tool begun or ended: the wait runs from here. */
        val heard = java.util.concurrent.atomic.AtomicLong(begun)

        /** Whether the plugin has taken the message yet, so its taking counts as being heard from once. */
        var taken = false

        /** Messages written into the turn, with their words, until the plugin takes each: then the page is told it was. */
        val relayed = CopyOnWriteArrayList<Pair<DeviceCommand, String>>()

        /** Whether the page was told the message sits untaken, and then that it was taken. */
        @Volatile var saidUnread = false
        @Volatile var saidTaken = false
    }

    private val watched = ConcurrentHashMap<String, Watched>()

    /**
     * One lock per chat, striped, held while anything is written into a My
     * Claude Code thread: the turn's answer, a reply that arrives on its own,
     * and a message written while a turn waits. Each of those reads the thread
     * and writes it back whole, so two at once lost one of them - a second reply
     * landing as the first was written was never seen again - and a message
     * relayed mid-turn could be answered before it was in the thread, putting
     * the answer above its question.
     */
    private val order = Array(ORDER_STRIPES) { Any() }

    /** [block], with nothing else writing into chat [chatId]'s thread meanwhile; see [order]. */
    fun <T> inOrder(chatId: Long, block: () -> T): T = synchronized(order[Math.floorMod(chatId, ORDER_STRIPES)]) { block() }

    /** Set by a test, which runs on neither the desktop app nor a one-person installation. */
    internal var forceAvailable: Boolean? = null

    /**
     * Whether My Claude Code is offered: to everybody signed in, on every
     * server and in every client. What keeps it within Anthropic's terms is not
     * where it is offered but how it works - each message reaches only the
     * Claude Code of the person whose chat it is, signed in as them, and Orknux
     * never holds or uses a Claude credential - so nobody can use anybody
     * else's plan. A test may switch it off to check the refusal.
     */
    fun availability(): ClaudeCodeAvailability {
        forceAvailable?.let { return ClaudeCodeAvailability(it, if (it) null else UNAVAILABLE) }
        return ClaudeCodeAvailability(true, null)
    }

    fun isClaudeCode(chat: ChatSession): Boolean = chat.answeredBy == ANSWERED_BY_CLAUDE_CODE

    /** Whether [user]'s Claude Code is connected now. */
    fun connected(user: String): Boolean = links.presence(user, DeviceKind.CLAUDE) != null

    /**
     * Whether [user]'s Claude Code is connected now through a plugin that
     * downloads a message's files - one that said [ClaudeCodeFiles.CAPABILITY]
     * when it last asked for messages. An older plugin says nothing, is handed
     * no files, and a message with files to it is refused in words
     * ([io.mszymanski.orknux.server.chat.ChatClaudeCodeFilesException]).
     */
    fun takesFiles(user: String): Boolean =
        links.presence(user, DeviceKind.CLAUDE)?.capabilities?.contains(ClaudeCodeFiles.CAPABILITY) == true

    /**
     * One turn of a chat: [text] said to the person's Claude Code, and what came back.
     *
     * Waits for the session's reply, or for an approval it asks for, or for
     * Stop. A session that takes longer than [Tunable.CLAUDE_CODE_TURN_SECONDS]
     * ends the turn with a sentence saying so; its reply still arrives, as a
     * message of its own ([reply]). Answers in English: the sentences here are
     * Orknux's own, and the replies are whatever language Claude wrote.
     */
    fun ask(
        chat: ChatSession,
        text: String,
        hangup: Hangup,
        /**
         * What came with the message: handed to the plugin as `files`, a link
         * each ([ClaudeCodeFiles]), and only to a plugin that [takesFiles] -
         * the caller refuses them to any other before anything is written.
         */
        attached: List<io.mszymanski.orknux.server.attachment.ChatAttachment> = emptyList(),
    ): String {
        val id = requireNotNull(chat.id)
        val carried: Map<String, Any> =
            if (attached.isEmpty() || !takesFiles(chat.userId)) emptyMap() else mapOf("files" to files.offer(chat.userId, attached))
        return turn(
            chat.userId, id.toString(), text, hangup,
            mapOf("chat_title" to chat.title, "workspace_id" to chat.workspaceId.toString(), "from" to "chat") + carried + threadSoFar(chat, text),
            stopped = STOPPED,
            late = STILL_WORKING,
        )
    }

    /**
     * One turn from Quick Chat or an editor's assistant: [text] said to the
     * person's Claude Code with where they were - [label] at [path] in
     * workspace [workspaceId] - so it can read and change what they are looking
     * at through the Orknux tools the plugin brings. Nothing is kept on this
     * side: those panels keep their conversation in the page, and a reply that
     * comes after the wait has nowhere to go, which the answer says.
     */
    fun askAbout(
        user: String,
        workspaceId: Long,
        label: String?,
        path: String?,
        text: String,
        hangup: Hangup = Hangup(),
        /** What the page has open inside it, as one line; null where it says nothing. */
        subject: String? = null,
    ): String {
        if (!availability().available) throw ClaudeCodeUnavailableException()
        val place = "page-" + UUID.randomUUID()
        val address = path?.takeIf { it.startsWith("/") }?.let { base() + it }
        val context = buildString {
            append(text.trim())
            append("\n\n(Sent from ").append(label?.takeIf { it.isNotBlank() } ?: "a page").append(" in Orknux")
            address?.let { append(", ").append(it) }
            append(".")
            subject?.let { append(" ").append(it) }
            append(" Workspace ").append(workspaceId)
            append(": read and change what this is about with the plugin's orknux_tools and orknux_call, passing that workspace_id. ")
            append("The page reloads after your reply, so make the change itself rather than describing it.)")
        }
        return turn(
            user, place, text, hangup,
            mapOf("workspace_id" to workspaceId.toString(), "from" to "page", "page" to (address ?: "")),
            stopped = "Stopped waiting.",
            late = "Claude Code is still working on this, and this panel cannot wait any longer. Ask in a chat with My Claude Code for long work.",
            content = context,
        )
    }

    /** Sends one message and waits for what answers it; a verdict on an open approval is sent as a verdict instead. */
    private fun turn(
        user: String,
        place: String,
        text: String,
        hangup: Hangup,
        /** Said beside the text: strings the plugin passes on as the event's attributes, and `files`, which it downloads. */
        meta: Map<String, Any>,
        stopped: String,
        late: String,
        content: String = text,
    ): String {
        lastPlace[user] = place

        typedVerdict(user, text)?.let { return it }

        val opened = open(user, place, meta + ("chat_id" to place) + ("text" to content)) ?: return notConnected()
        return awaitTurn(user, place, opened, hangup, stopped, late)
    }

    /** A message left for Claude Code with a turn waiting on [place] for its reply; see [open]. */
    private class Opened(val turn: CompletableFuture<String>, val sent: DeviceCommand)

    /**
     * The first half of a turn: the wait set up before the message is left, so
     * a reply quicker than the next line still finds it, and taken down again
     * where no Claude Code was there to leave it for - null then.
     */
    private fun open(user: String, place: String, payload: Map<String, Any>): Opened? {
        val turn = CompletableFuture<String>()
        waiting.put(place, user to turn)?.second?.complete(STILL_WORKING)
        val sent = links.leave(user, DeviceKind.CLAUDE, "message", mapper.valueToTree(payload))
        if (sent == null) {
            waiting.remove(place, user to turn)
            return null
        }
        return Opened(turn, sent)
    }

    /** The second half: waits for what answers [opened] - a reply, an approval, Stop or the time running out. */
    private fun awaitTurn(user: String, place: String, opened: Opened, hangup: Hangup, stopped: String, late: String): String {
        val turn = opened.turn
        val sent = opened.sent
        // Whether it ever reached Claude Code decides what the end of the wait says: "still working" over a
        // message nobody took was a promise of an answer that could never come, and the chat kept it for ever.
        fun neverTaken() = links.withdraw(user, DeviceKind.CLAUDE, sent)
        /*
         * The wait is for silence, not for the whole turn: every tool Claude Code
         * reports starting or ending moves it on. A fixed deadline ended long work
         * that was plainly going - tools still arriving - with "still working",
         * and nothing it did after that was drawn in the turn.
         */
        val patience = tuning[Tunable.CLAUDE_CODE_TURN_SECONDS] * 1000L
        val watch = Watched(user, sent, System.currentTimeMillis())
        watched[place] = watch
        try {
            while (true) {
                if (hangup.hungUp) return if (neverTaken()) "$stopped $NOT_TAKEN_STOPPED" else stopped
                val left = watch.heard.get() + patience - System.currentTimeMillis()
                if (left <= 0) return if (neverTaken()) NOT_TAKEN else late
                try {
                    return turn.get(minOf(left, POLL_MILLIS), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    // Round again, to notice Stop - and to tell the page what was taken meanwhile.
                    look(place, watch)
                }
            }
        } finally {
            waiting.remove(place, user to turn)
            watched.remove(place, watch)
        }
    }

    /**
     * What the page waiting on [place] is told between the rounds of a wait:
     * that the message has sat untaken past [Tunable.CLAUDE_CODE_UNREAD_SECONDS]
     * - Claude Code busy elsewhere, or no longer listening - and then that it
     * was taken; and, for a message written into the turn, that it reached
     * Claude Code. Only a chat has a page to tell.
     */
    private fun look(place: String, watch: Watched) {
        val generation = place.toLongOrNull()?.let { generations.current(it) } ?: return
        val untaken = links.pending(watch.user, DeviceKind.CLAUDE, watch.sent)
        if (!untaken && !watch.taken) {
            watch.taken = true
            watch.heard.set(System.currentTimeMillis())
        }
        if (!watch.saidUnread && untaken && System.currentTimeMillis() - watch.begun >= tuning[Tunable.CLAUDE_CODE_UNREAD_SECONDS] * 1000L) {
            watch.saidUnread = true
            generation.post(UNREAD_EVENT, mapOf("unread" to true))
        }
        if (watch.saidUnread && !watch.saidTaken && !untaken) {
            watch.saidTaken = true
            generation.post(UNREAD_EVENT, mapOf("unread" to false))
        }
        watch.relayed.filter { !links.pending(watch.user, DeviceKind.CLAUDE, it.first) }.forEach { taken ->
            watch.relayed.remove(taken)
            generation.post("personRead", mapOf("text" to taken.second))
        }
    }

    /**
     * A message written into [chat] while a turn of it is still waiting:
     * handed to the person's Claude Code at once, without opening a second
     * turn. Claude Code queues what it is sent while it is busy and reads it in
     * order, so the turn waiting still ends on the first reply, and any later
     * one arrives as a message of its own ([reply] with nobody waiting).
     *
     * Written into the thread only once the plugin had it to take - a message
     * shown as said that was never sent would be the screen inventing it - and
     * both under [inOrder], so a reply to it cannot be written above it. Only a
     * message that was taken moves [lastPlace], where approvals and unaddressed
     * replies go. A typed verdict on an open approval is answered instead of sent.
     *
     * @return false where no Claude Code is connected to take it; nothing is written then.
     */
    fun relay(chat: ChatSession, text: String, attached: List<io.mszymanski.orknux.server.attachment.ChatAttachment> = emptyList()): Boolean {
        val id = requireNotNull(chat.id)
        val place = id.toString()
        val said = text.trim()
        return inOrder(id) {
            if (!connected(chat.userId)) return@inOrder false
            if (attached.isEmpty()) {
                typedVerdict(chat.userId, said)?.let { verdict ->
                    service.beginClaudeCode(id, said)
                    service.finishSend(id, verdict)
                    return@inOrder true
                }
            }
            val carried: Map<String, Any> =
                if (attached.isEmpty() || !takesFiles(chat.userId)) emptyMap() else mapOf("files" to files.offer(chat.userId, attached))
            val meta = mapOf("chat_title" to chat.title, "workspace_id" to chat.workspaceId.toString(), "from" to "chat", "chat_id" to place, "text" to said) +
                carried + threadSoFar(chat, said)
            val sent = links.leave(chat.userId, DeviceKind.CLAUDE, "message", mapper.valueToTree(meta)) ?: return@inOrder false
            lastPlace[chat.userId] = place
            try {
                service.beginClaudeCode(id, said, attached.mapNotNull { it.id })
            } catch (failure: RuntimeException) {
                // Not in the thread, so not sent either, where it can still be taken back.
                links.withdraw(chat.userId, DeviceKind.CLAUDE, sent)
                throw failure
            }
            watched[place]?.takeIf { it.user == chat.userId }?.relayed?.add(sent to said)
            true
        }
    }

    /**
     * What Claude Code is doing, from the plugin's hooks: a tool starting or
     * ending, drawn in the chat whose turn is waiting as a lookup among the
     * turn's working, so the page shows it is busy and with what; or `stop`,
     * Claude Code finishing its turn, which ends a wait it sent no reply to
     * rather than leaving it to the timeout.
     *
     * The place is [chatId] where the plugin knew it and it is this person's
     * waiting turn, and otherwise where they last wrote from. A stop is taken
     * only once the message was taken: Claude Code cannot have finished with
     * one it never had.
     *
     * @return false where no turn of theirs is waiting to show it.
     */
    fun activity(user: String, phase: String, toolUseId: String, tool: String, summary: String, chatId: String? = null): Boolean {
        val place = chatId?.takeIf { waiting[it]?.first == user } ?: lastPlace[user] ?: return false
        val waiter = waiting[place]?.takeIf { it.first == user } ?: return false
        val watch = watched[place]?.takeIf { it.user == user } ?: return false
        if (phase == PHASE_STOP) {
            if (links.pending(user, DeviceKind.CLAUDE, watch.sent)) return false
            return waiter.second.complete(FINISHED_WITHOUT_REPLY)
        }
        watch.heard.set(System.currentTimeMillis())
        val generation = place.toLongOrNull()?.let { generations.current(it) } ?: return false
        if (phase == PHASE_START) {
            val at = watch.calls.getAndIncrement()
            if (toolUseId.isNotEmpty()) watch.started[toolUseId] = at
            generation.post("call", mapOf("at" to at, "tool" to tool, "arguments" to summary))
        } else {
            val at = watch.started.remove(toolUseId) ?: return true
            generation.post("called", mapOf("at" to at, "result" to summary, "failed" to (phase == PHASE_FAILED), "link" to null))
        }
        return true
    }

    /** Whether a turn asked from [place] is waiting for its reply now; a test waits on this rather than sleeping. */
    internal fun waitingFor(place: String): Boolean = waiting.containsKey(place) && watched.containsKey(place)

    /** "yes abcde" to an approval of [user]'s that is open: a verdict for Claude Code, never a message to Claude. */
    private fun typedVerdict(user: String, text: String): String? {
        val found = VERDICT.matchEntire(text.trim()) ?: return null
        return verdict(user, found.groupValues[2].lowercase(), found.groupValues[1].lowercase().startsWith("y"))
    }

    /**
     * [user]'s answer to the approval [requestId]: sent to their Claude Code,
     * and what to tell them. Null where the approval is not theirs or not open.
     * What a typed "yes abcde" and a Slack thread's Allow button both come to.
     */
    fun verdict(user: String, requestId: String, allow: Boolean): String? {
        if (permissions[requestId]?.first != user) return null
        val sent = links.post(user, DeviceKind.CLAUDE, "permission", mapper.valueToTree(mapOf("request_id" to requestId, "behavior" to if (allow) "allow" else "deny")))
        if (!sent) return notConnected()
        permissions.remove(requestId)
        return if (allow) "Allowed. Claude Code carries on." else "Denied. Claude Code was told no."
    }

    /** Whose the open approval [requestId] is, and where it was shown; null where none is open. */
    fun approvalAt(requestId: String): Pair<String, String>? = permissions[requestId]

    /**
     * [text] left for [user]'s Claude Code from [place], a [ClaudeCodeDestination]'s,
     * without waiting: its reply is delivered there when Claude writes one. A
     * typed verdict on an open approval is answered instead of sent. Nothing is
     * kept for a Claude Code that is not connected, as in a chat.
     */
    fun leave(user: String, place: String, text: String, meta: Map<String, String>): ClaudeCodeLeft {
        if (!availability().available) return ClaudeCodeLeft.Said(UNAVAILABLE)
        lastPlace[user] = place
        typedVerdict(user, text)?.let { return ClaudeCodeLeft.Said(it) }
        val sent = links.leave(user, DeviceKind.CLAUDE, "message", mapper.valueToTree(meta + ("chat_id" to place) + ("text" to text)))
        return if (sent == null) ClaudeCodeLeft.Said(notConnected()) else ClaudeCodeLeft.Sent
    }

    /**
     * What Claude wrote back through the channel's reply tool, for [place]:
     * into the turn waiting for it, or - for a chat with none waiting - into
     * the chat as a message of its own, followable by a page open on it. False
     * where the place is not this person's.
     */
    fun reply(user: String, place: String, text: String): Boolean {
        val said = text.trim()
        val waiter = waiting[place]
        if (waiter != null) {
            if (waiter.first != user) return false
            if (said.isNotEmpty()) waiter.second.complete(said)
            return true
        }
        destinations.firstOrNull { it.owns(place) }?.let { return it.reply(user, place, said) }
        val chatId = place.toLongOrNull() ?: return false
        val chat = chats.findById(chatId).orElse(null) ?: return false
        if (chat.userId != user || !isClaudeCode(chat)) return false
        if (said.isNotEmpty()) arrived(chatId, said)
        return true
    }

    /**
     * An approval Claude Code wants, relayed by the channel. Shown where the
     * person last wrote from, with the words that answer it.
     */
    fun permission(user: String, request: ClaudeCodePermission): Boolean {
        val place = lastPlace[user] ?: return false
        val said = buildString {
            append("Claude Code wants to use **").append(request.toolName).append("**: ").append(request.description)
            if (request.inputPreview.isNotBlank()) append("\n\n```\n").append(request.inputPreview.take(PREVIEW_LENGTH)).append("\n```")
            append("\n\nAnswer **yes ").append(request.requestId).append("** to allow it, or **no ").append(request.requestId).append("** to refuse.")
        }
        val waiter = waiting[place]
        if (waiter != null && waiter.first == user) {
            permissions[request.requestId] = user to place
            waiter.second.complete(said)
            return true
        }
        destinations.firstOrNull { it.owns(place) }?.let { destination ->
            permissions[request.requestId] = user to place
            if (destination.permission(user, place, request)) return true
            permissions.remove(request.requestId)
            return false
        }
        val chatId = place.toLongOrNull() ?: return false
        val chat = chats.findById(chatId).orElse(null) ?: return false
        if (chat.userId != user || !isClaudeCode(chat)) return false
        permissions[request.requestId] = user to place
        arrived(chatId, said)
        return true
    }

    /**
     * A question Claude Code put in chat [chatId] ([ClaudeCodeQuestions]) is
     * there now, in [session]: the page open on the chat is told to read its
     * questions again. A turn waiting there ends on it with nothing said - the
     * card is the turn, as an agent's question is - so the chat is not left
     * saying Claude Code is working while it waits for the person; a reply
     * Claude writes after asking arrives as a message of its own. With no turn
     * waiting, it is shown the way a reply that arrives on its own is.
     */
    fun questionAsked(user: String, chatId: Long, session: Long) {
        val place = chatId.toString()
        lastPlace[user] = place
        val waiter = waiting[place]?.takeIf { it.first == user }
        if (waiter != null) {
            generations.current(chatId)?.let { it.post("session", mapOf("id" to session.toString())); it.post(REQUESTED_EVENT, emptyMap<String, Any>()) }
            waiter.second.complete("")
            return
        }
        val generation = ChatGeneration(woken = true, durable = false)
        if (!generations.registerIfIdle(chatId, generation)) {
            // A turn of the chat's own is running: the page reads its questions again when that ends.
            generations.current(chatId)?.post(REQUESTED_EVENT, emptyMap<String, Any>())
            return
        }
        try {
            generation.post("session", mapOf("id" to session.toString()))
            generation.post(REQUESTED_EVENT, emptyMap<String, Any>())
            generation.post("answered", emptyMap<String, Any>())
        } finally {
            generations.release(chatId, generation)
        }
    }

    /** The questions whose answer went to Claude Code already: a second never goes, whatever two pages pressed at once. */
    private val answeredQuestions = ConcurrentHashMap.newKeySet<Long>()

    /**
     * The person's answer to question [questionId] of [chat], left for their
     * Claude Code as a message from that chat - the way a message reaches it,
     * with `question_id` beside the text so Claude knows which question it
     * answers. False where no Claude Code is connected to take it: nothing is
     * kept, the question stays open, and it can be answered again once one is.
     *
     * Answering is a turn, as sending is: the chat waits for what Claude says
     * to it - "Waiting for My Claude Code" on the page, Stop to give up - and
     * the reply lands as that turn's answer. The turn is a woken one, the
     * server's rather than the page's, so a page open on the chat follows it
     * the way it follows any (and one opened later picks it up). Where a turn
     * of the chat is running already - the person wrote meanwhile - the answer
     * goes into it, as a message written mid-turn does, and its reply ends that
     * turn or arrives on its own.
     *
     * @throws io.mszymanski.orknux.server.interaction.InteractionAlreadyAnsweredException for a question answered once already.
     */
    fun answerQuestion(chat: ChatSession, questionId: Long, text: String): Boolean {
        val id = requireNotNull(chat.id)
        val place = id.toString()
        if (!answeredQuestions.add(questionId)) throw io.mszymanski.orknux.server.interaction.InteractionAlreadyAnsweredException(questionId)
        val meta = mapOf(
            "chat_title" to chat.title, "workspace_id" to chat.workspaceId.toString(), "from" to "chat",
            "chat_id" to place, "question_id" to questionId.toString(), "text" to text,
        )
        val generation = ChatGeneration(woken = true, durable = false)
        if (!generations.registerIfIdle(id, generation)) {
            val sent = inOrder(id) { links.leave(chat.userId, DeviceKind.CLAUDE, "message", mapper.valueToTree(meta + threadSoFar(chat, null))) }
            if (sent == null) {
                answeredQuestions.remove(questionId)
                return false
            }
            lastPlace[chat.userId] = place
            return true
        }
        val opened = try {
            inOrder(id) { open(chat.userId, place, meta + threadSoFar(chat, null)) }
        } catch (failure: RuntimeException) {
            generations.withdraw(id, generation)
            answeredQuestions.remove(questionId)
            throw failure
        }
        if (opened == null) {
            generations.withdraw(id, generation)
            answeredQuestions.remove(questionId)
            return false
        }
        lastPlace[chat.userId] = place
        Thread.ofPlatform().name("chat-$id-claude-code-answer").daemon().start {
            val begun = System.currentTimeMillis()
            try {
                val answer = awaitTurn(
                    chat.userId, place, opened, generation.hangup,
                    stopped = STOPPED,
                    late = STILL_WORKING,
                )
                inOrder(id) { service.finishSend(id, answer) }
                generation.post("chunk", mapOf("text" to answer))
                generation.post("answered", emptyMap<String, Any>())
                generation.post("done", mapOf("millis" to System.currentTimeMillis() - begun))
            } catch (failure: Throwable) {
                log.warn("Chat {} could not hear Claude Code's reply to an answered question", id, failure)
                runCatching { generation.post("error", mapOf("reason" to (failure.message ?: failure.javaClass.simpleName))) }
            } finally {
                generations.release(id, generation)
            }
        }
        return true
    }

    private fun base() = web.baseUrl.trimEnd('/')

    /**
     * `earlier`: how many lines of [chat] came before the message [sending], as
     * a string like everything the plugin passes on - and nothing at all for a
     * chat that starts with it. A Claude Code session started again is handed
     * the newest message and nothing before it; this is what tells its plugin
     * there is a thread to read ([ClaudeCodeHistory]) without asking per
     * message. An older plugin ignores it. Never in the way of sending: a thread
     * that cannot be counted is a message sent without the count.
     */
    private fun threadSoFar(chat: ChatSession, sending: String?): Map<String, String> {
        val count = runCatching { history.earlier(chat, sending) }
            .onFailure { log.debug("Chat {} could not be counted for Claude Code: {}", chat.id, it.message) }
            .getOrDefault(0)
        return if (count > 0) mapOf(EARLIER to count.toString()) else emptyMap()
    }

    /**
     * What a message to a Claude Code that is not connected answers: that it
     * was not sent - nothing is kept for a session that is not there, so it
     * has to be sent again - and the command that starts one, as a block the
     * chat draws with Copy. The page draws the full setup under it, per
     * operating system; this is what an older client or a log shows.
     */
    fun notConnected(): String =
        "$NOT_CONNECTED Start it with the Orknux channel, then send this again:\n\n```\n$START_COMMAND\n```"

    /** A message from Claude Code with no turn waiting for it, written into the chat and shown to a page open on it. */
    private fun arrived(chatId: Long, text: String) {
        try {
            inOrder(chatId) { service.finishSend(chatId, text) }
            /*
             * Shown as a woken turn, which is a claim like any other: never
             * beside a turn already running there, which would be two turns
             * on one chat. Where one is running the message is in the thread
             * all the same, and a page reads the thread back when a My Claude
             * Code turn ends, which is where it shows.
             */
            val generation = ChatGeneration(woken = true, durable = false)
            if (!generations.registerIfIdle(chatId, generation)) {
                log.debug("Chat {} was answering when Claude Code's message arrived; it is in the thread", chatId)
                return
            }
            try {
                generation.post("chunk", mapOf("text" to text))
                generation.post("answered", emptyMap<String, Any>())
            } finally {
                generations.release(chatId, generation)
            }
        } catch (failure: Exception) {
            log.warn("A reply from Claude Code could not be written into chat {}: {}", chatId, failure.message)
        }
    }

    companion object {
        /** "yes abcde", "n abcde": Claude Code's request ids are five letters without l. */
        val VERDICT = Regex("""^\s*(y|yes|n|no)\s+([a-km-z]{5})\s*$""", RegexOption.IGNORE_CASE)

        private const val POLL_MILLIS = 500L
        private const val PREVIEW_LENGTH = 1_500
        private const val ORDER_STRIPES = 64

        /** What a message command carries for a chat with lines before it: how many; see [threadSoFar]. */
        const val EARLIER = "earlier"

        /** The frame telling a page its message sits untaken (`unread` true), and then that it was taken (false). */
        const val UNREAD_EVENT = "claudeCodeUnread"

        /** The frame telling a page a question was put in the chat, so it reads the chat's questions again. */
        const val REQUESTED_EVENT = "requested"

        /** What the plugin's hooks report: a tool starting, ending or failing, and Claude Code finishing its turn. */
        const val PHASE_START = "start"
        const val PHASE_END = "end"
        const val PHASE_FAILED = "failed"
        const val PHASE_STOP = "stop"
        val PHASES = setOf(PHASE_START, PHASE_END, PHASE_FAILED, PHASE_STOP)

        /** The end of a wait Claude Code finished without replying to; a reply it sends later still arrives as a message of its own. */
        const val FINISHED_WITHOUT_REPLY = "Claude Code finished without sending a reply. If it writes one later, it will appear here."

        const val UNAVAILABLE = "My Claude Code is switched off on this server."

        /** The first sentence of [notConnected]: the message was not sent, and is not kept. */
        const val NOT_CONNECTED = "Your Claude Code isn't connected, so this was not sent."

        /**
         * How a person starts Claude Code with the Orknux channel. The
         * development flag while channels are a research preview and this one
         * is not on Anthropic's approved list; plain `--channels` once it is,
         * or where an organisation approves it.
         */
        const val START_COMMAND = "claude --dangerously-load-development-channels plugin:orknux@orknux"

        const val STILL_WORKING = "Claude Code is still working on this. Its answer will appear here when it is ready."

        /** The end of a chat's wait that Stop ended; a reply Claude Code sends later still arrives. */
        const val STOPPED = "Stopped waiting. Claude Code may still answer; its reply will appear here."

        /** The end of the wait for a message Claude Code never picked up: it was taken back, and saying so is the only true thing to say. */
        const val NOT_TAKEN = "Your Claude Code did not pick this message up, so it was taken back and not sent. " +
            "It may be busy with something else, or have lost its connection. Send it again."

        /** Added to the Stop wording when the message had not reached Claude Code yet. */
        const val NOT_TAKEN_STOPPED = "It had not reached Claude Code yet, so it was not sent."
    }
}

class ClaudeCodeUnavailableException : RuntimeException(ClaudeCodeChats.UNAVAILABLE)
