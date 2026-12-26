package io.mszymanski.orknux.server.chat

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.attachment.ChatAttachments
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.stream.ReaderWatch
import io.mszymanski.orknux.server.stream.ServerSentEvents
import io.mszymanski.orknux.server.stream.Untimed
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import tools.jackson.databind.ObjectMapper

/**
 * What the browser sends to say something.
 *
 * The creator is bound explicitly for the same reason `LoginRequest` binds its
 * own: Boot 4 ships Jackson 3, which has no Kotlin module on the classpath, so
 * constructor parameter names are not enough to deserialize from.
 */
data class ChatStreamRequest @JsonCreator constructor(
    @JsonProperty("text") val text: String,
    /**
     * What was attached to this message, by id.
     *
     * Sent with the message rather than linked afterwards, because the model is
     * called during the send: a picture that arrives after the answer is a
     * picture the answer could not have seen.
     */
    @JsonProperty("attachmentIds") val attachmentIds: List<Long> = emptyList(),
    /**
     * Whether the voice panel asked: a spoken turn, with speakers to play to.
     *
     * It no longer decides what a lost reader means. #299 made a spoken turn's
     * reader walking away stop the model, and so leaving voice mode or
     * switching chat while it thought threw the answer away (#615). Now a spoken
     * turn is kept as a typed one is (#335), and interrupting it is the panel's
     * own call to `/interrupt`, as Stop is for a typed turn. False - a text turn
     * - unless the voice panel says otherwise.
     */
    @JsonProperty("voice") val voice: Boolean = false,
)

/**
 * The one part of the chat that is not GraphQL.
 *
 * A model composes an answer over seconds — a large local one over minutes —
 * and a single mutation can only return when it has finished, which is a blank
 * screen for the whole of that time. This sends the answer as it arrives.
 *
 * Server-sent events over a POST rather than a GraphQL subscription: the browser
 * client here is `fetch`, not a GraphQL client, so a subscription would mean
 * adding a websocket transport and the `graphql-ws` protocol to send one string.
 * Everything else about a chat — starting one, listing them, reading the
 * history — stays where it was.
 */
@RestController
class ChatStreamAPI(
    /** "My Claude Code": a chat the person's own Claude Code answers, through the channel plugin. */
    /** The assistants of the person's own a chat may be answered by: their Claude Code, their Codex. */
    private val own: io.mszymanski.orknux.server.claude.OwnAssistants,
    private val chats: ChatService,
    /** Only to cost an answer: the prices are the model's. */
    private val models: ModelService,
    private val titles: ChatTitles,
    private val ownership: ChatOwnership,
    private val attachments: ChatAttachments,
    private val settings: InstallationSettings,
    /** How this endpoint finds out that the person who asked has walked away. */
    private val readers: ReaderWatch,
    /** The in-flight answers, so the Stop button can reach one it is not inside. */
    private val generations: ChatGenerations,
    /** A running goal, which Stop ends as well. */
    @param:org.springframework.context.annotation.Lazy private val goals: ChatGoals,
    private val mapper: ObjectMapper,
    private val chatTools: ChatTools,
    /** Whether the videos on a message may go to the model answering it. */
    private val videos: ChatVideos,
    /** Whether the sounds on a message may go to the model answering it, and in which format. */
    private val audios: ChatAudios,
    private val sessions: io.mszymanski.orknux.server.llm.LlmSessionRecorder,
    /** The page a tool call named, for the `called` frame. Issue #660. */
    private val links: ItemLinks,
    /** Where a Shell that writes in a chat claims it, so the commands its agent runs go to that computer. */
    private val deviceLinks: io.mszymanski.orknux.server.device.DeviceLinks,
    /** Whether this server is stopping, which makes a turn that ends now one to answer again rather than a failure. */
    private val ledger: ChatTurnLedger,
    /** Whether this door is switched off in Admin -> Settings -> Modules. */
    private val pages: io.mszymanski.orknux.server.modules.ModuleSwitches,
) {

    /**
     * Says something, and streams the answer back.
     *
     * Six events are sent: `chunk` for each piece of the answer as it lands,
     * `thinking` for each piece of a reasoning model's thinking, `call` for a
     * lookup the moment an agent makes one, `called` for what that lookup gave
     * back, `done` with what the turn took and what it cost, and `error` when it
     * could not answer. The whole answer is written to the history when the
     * stream ends, so a chat reloaded afterwards reads exactly as it did live.
     *
     * Access is checked before anything is written, because after the first byte
     * the status code has already been sent and there is no way to say no.
     *
     * [Untimed], as are the other two streams here: an answer takes as long as
     * the model thinks, and the container's async timeout cut a 637-second
     * round off at 330. The relay ends with the answer, and [ReaderWatch]
     * ends it sooner for a reader who has gone.
     */
    @Untimed
    @PostMapping("/api/chats/{id}/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun stream(
        @PathVariable id: Long,
        @RequestBody request: ChatStreamRequest,
        response: HttpServletResponse,
        /** The Orknux Shell writing this message, by its id for its process: the chat is that Shell's from now on. */
        @org.springframework.web.bind.annotation.RequestHeader(SHELL_HEADER, required = false) shell: String? = null,
    ): StreamingResponseBody {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        shell?.takeIf { it.isNotBlank() }?.let { deviceLinks.claim(session.userId, io.mszymanski.orknux.server.device.DeviceKind.SHELL, id.toString(), it) }

        // Answered by the person's own Claude Code or Codex: text in, text out, and no model of ours asked.
        val assistant = own.of(session)
        if (assistant != null) {
            /*
             * Files go as download links the plugin fetches with its own credential - only to a plugin that says it
             * does, and refused before anything is written to one that does not, so they stay in the composer. To a
             * Claude Code that is not connected they go with the message, whose answer says so, and "Send it again"
             * sends them too.
             */
            val files = if (request.attachmentIds.isEmpty()) {
                emptyList()
            } else {
                if (assistant.connected(session.userId) && !assistant.takesFiles(session.userId)) throw ChatClaudeCodeFilesException()
                attachments.claimable(session, request.attachmentIds).onEach { settings.requireUploadable(it.filename, it.sizeBytes) }
            }
            return ownAnswering(assistant, id, request.text, response, session, files)
        }

        // A video the model may not be sent is refused before anything is claimed or written.
        // So is a sound, and a model is only sent sound in a format its server decodes.
        val claimable = attachments.claimable(session, request.attachmentIds)
        videos.refuseUnwatchable(session, claimable)
        audios.refuseUnheard(session, claimable)
        // Tied to the chat here, and read for anything the model can look at.
        val sent = attachments.attach(session, request.attachmentIds)
        val asked = SecurityContextHolder.getContext().authentication?.name ?: "system"
        /*
         * Built inside the stream rather than before it, because compacting a
         * long conversation takes as long as a model takes to read forty turns -
         * and until this that time was spent with the response not yet open and
         * nothing on screen. The frames are the first thing the chat hears.
         *
         * Everything that can be refused cheaply has been refused already, above:
         * the chat exists, it is this person's, and the installation has a chat
         * at all. What is left inside the body is the work.
         */
        return answering(
            id,
            { send ->
                chats.beginSend(
                    id, request.text, attachments.imagesOf(sent), { send("compacting", mapOf<String, Any>()) }, sent.mapNotNull { it.id },
                    videos = attachments.videosOf(sent),
                    audios = attachments.audiosOf(sent),
                )
            },
            request.text,
            response,
            session,
            voice = request.voice,
            joining = { chats.postDuringTurn(id, asked, request.text, sent.mapNotNull { it.id }) },
        )
    }

    /**
     * Asks the last answer again, and streams the new one back the same way.
     *
     * A door of its own rather than a flag on [stream], because nothing is
     * being said: there is no text, nothing is attached, and the turn that goes
     * to the model is the conversation with its own last answer taken off.
     * Everything after that is identical, which is why both end in [answering].
     *
     * The chat is not renamed off a regenerate. A name is taken from the first
     * exchange, and this is not one - it is the same exchange, answered again,
     * and letting the second attempt rename a chat somebody has already found
     * in the sidebar would move it out from under them.
     */
    /**
     * A turn of "My Claude Code": the message written into the chat, handed to
     * the person's Claude Code through the channel plugin, and whatever comes
     * back - a reply, an approval it wants, or word that it is still working -
     * written in as the answer. On a worker of its own and through a
     * [ChatGeneration], as a model's turn is, so Stop stops the wait and a page
     * that comes back while it waits sees it arrive.
     */
    private fun ownAnswering(
        assistant: io.mszymanski.orknux.server.claude.OwnAssistantChats,
        id: Long,
        text: String,
        response: HttpServletResponse,
        session: ChatSession,
        files: List<io.mszymanski.orknux.server.attachment.ChatAttachment> = emptyList(),
    ): StreamingResponseBody {
        response.setHeader("Cache-Control", "no-cache, no-transform")
        response.setHeader("X-Accel-Buffering", "no")
        // One turn at a time here too: a second message while Claude Code is still answering the first is refused before it is written.
        if (generations.answering(id)) throw ChatAnsweringException()
        val started = assistant.inOrder(id) { chats.beginOwn(id, text, files.mapNotNull { it.id }) }
        return ownStream(assistant, id, started, text, response, session, files)
    }

    /** Claude Code's answer, relayed as a model's is: the half a send and an "ask again" share. */
    private fun ownStream(
        assistant: io.mszymanski.orknux.server.claude.OwnAssistantChats,
        id: Long,
        started: ChatSession,
        text: String,
        response: HttpServletResponse,
        session: ChatSession,
        files: List<io.mszymanski.orknux.server.attachment.ChatAttachment> = emptyList(),
    ): StreamingResponseBody {
        val asker = SecurityContextHolder.getContext()
        ServerSentEvents.open(response)
        return StreamingResponseBody { _ ->
            val stream = ServerSentEvents(response, mapper)
            val generation = ChatGeneration(durable = false)
            if (!generations.registerIfIdle(id, generation)) {
                (response as? McpChatResponse)?.refused(ChatAnsweringException().message ?: "This chat is answering already")
                runCatching { stream.send("error", mapOf("reason" to ChatAnsweringException().message)) }
                return@StreamingResponseBody
            }
            (response as? McpChatResponse)?.claimed()
            val worker = Thread.ofPlatform().name("chat-$id-own-assistant").daemon().start {
                SecurityContextHolder.setContext(asker)
                val begun = System.currentTimeMillis()
                try {
                    if (started.title != session.title) generation.post("titled", mapOf("title" to started.title))
                    val answer = assistant.ask(started, text, generation.hangup, files)
                    // Never beside a reply or a message written into the thread at the same moment; see ClaudeCodeChats.inOrder.
                    assistant.inOrder(id) { chats.finishSend(id, answer) }
                    generation.post("chunk", mapOf("text" to answer))
                    generation.post("answered", mapOf<String, Any>())
                    generation.post("done", mapOf("millis" to System.currentTimeMillis() - begun))
                } catch (failure: Throwable) {
                    log.warn("Chat {} could not reach {}", id, assistant.assistant.program, failure)
                    runCatching { generation.post("error", mapOf("reason" to (failure.message ?: failure.javaClass.simpleName))) }
                } finally {
                    generations.release(id, generation)
                    SecurityContextHolder.clearContext()
                }
            }
            relay(stream, generation) {}
            if (!worker.isAlive) log.debug("Chat {} heard from {} before its reader left", id, assistant.assistant.program)
        }
    }

    @Untimed
    @PostMapping("/api/chats/{id}/regenerate", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun regenerate(
        @PathVariable id: Long,
        @RequestParam(defaultValue = "false") voice: Boolean,
        response: HttpServletResponse,
    ): StreamingResponseBody {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        // A question still being answered is not one to answer twice at once.
        if (generations.answering(id)) throw ChatNothingToRegenerateException("This chat is answering already; wait for it, or stop it first")

        // A chat answered by the person's own assistant asks it again, not a model.
        val assistant = own.of(session)
        if (assistant != null) {
            response.setHeader("Cache-Control", "no-cache, no-transform")
            response.setHeader("X-Accel-Buffering", "no")
            // What came with the question goes again with it, and is refused, as a send is, to a plugin that takes no files.
            val files = chats.filesOfLastQuestion(id)
            if (files.isNotEmpty() && assistant.connected(session.userId) && !assistant.takesFiles(session.userId)) throw ChatClaudeCodeFilesException()
            val (started, question) = assistant.inOrder(id) { chats.beginOwnAgain(id) }
            return ownStream(assistant, id, started, question, response, session, files)
        }
        return answering(id, { chats.beginRegenerate(id) }, said = null, response = response, session = session, voice = voice) {
            chats.abandonRegenerate(id)
        }
    }

    /**
     * Stops the answer being written on this chat, when somebody presses Stop.
     *
     * A text chat no longer stops on a lost reader - it is a record and the
     * answer is wanted when the person returns (#335) - so stopping on purpose
     * is a call of its own rather than the side effect of closing the stream
     * that it used to be. It reaches the answering thread's [Hangup] through
     * [ChatGenerations]; the stream the browser is reading closes on its own
     * once the thread puts the interrupted turn back.
     */
    @PostMapping("/api/chats/{id}/interrupt")
    fun interrupt(@PathVariable id: Long) {
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        // Stop ends a goal as well: pressed during one, it is the goal somebody wants to stop.
        goals.stop(id, SecurityContextHolder.getContext().authentication?.name ?: "somebody")
        generations.interrupt(id)
        /*
         * Answered once the turn has ended, or a few seconds on where it has not - a tool already running is let
         * finish. The page reads the chat back the moment this answers, and a turn still running is drawn without
         * what it said on the way, which is kept only once it is over.
         */
        generations.awaitIdle(id, STOP_WAIT_MILLIS)
    }

    /**
     * The asking itself, once what to ask has been settled.
     *
     * @param said what the person typed, for naming a chat that has no name
     *   yet, or null where nothing was said - a regenerate.
     * @param giveUp what to undo where no answer arrives. A regenerate has
     *   already taken the old answer off the thread by this point, so a
     *   provider that refuses would otherwise leave the chat ending on the
     *   question - the one outcome worse than the answer somebody did not like.
     * @param shed the chat's own tools, lent to the agent for this round. The
     *   same shed the blocking door lends: what an agent may do must not depend
     *   on which of the two the browser used.
     */
    private fun answering(
        id: Long,
        /**
         * The turn to send, built once the stream is open.
         *
         * A value until compaction needed somewhere to announce itself from: it
         * happens while this is being built, so the thing that builds it has to
         * run where frames can be sent. It is handed `send` for that and for
         * nothing else.
         */
        begin: (send: (String, Any) -> Unit) -> ChatSendStart,
        said: String?,
        response: HttpServletResponse,
        session: ChatSession,
        /**
         * Whether the voice panel asked: a spoken turn. Neither kind is stopped
         * by a lost reader (#335, #615): each is written to the history whether
         * anybody is still reading or not. Stopping on purpose - Stop, or the
         * voice panel's interrupt - goes through [interrupt] and the
         * [ChatGenerations] registry, not this.
         */
        voice: Boolean,
        /**
         * What to do with what was sent where a turn is already running on
         * this chat - a woken one this page had not picked up yet: write it
         * into that turn, as a message said mid-turn is. Null where the caller
         * refuses a busy chat itself, as Regenerate does.
         */
        joining: (() -> Unit)? = null,
        giveUp: () -> Unit = {},
    ): StreamingResponseBody {
        // Nothing between here and the browser may hold a piece of the answer
        // back. See the task stream, which sets these for the same reason.
        response.setHeader("Cache-Control", "no-cache, no-transform")
        response.setHeader("X-Accel-Buffering", "no")

        /*
         * Who asked, captured while this is still their request thread.
         *
         * The answer is composed on a thread of this endpoint's own (below),
         * and Spring Security's context does not follow it there the way it
         * follows Spring's async machinery. It has to: the turn writes audit
         * lines - a drawn picture is recorded against the person whose chat
         * drew it - and an audit line with nobody to attribute to is refused
         * by the recorder, rightly.
         */
        val asker = SecurityContextHolder.getContext()

        ServerSentEvents.open(response)
        return StreamingResponseBody { _ ->
            /*
             * The frames themselves are [ServerSentEvents]', which is also what
             * put the pieces on the wire.
             *
             * They used to be written here by hand, as `out.write` and
             * `out.flush` - and that flush did nothing. Spring hands a
             * `StreamingResponseBody` a stream whose `flush` is a no-op, so this
             * answer moved when the container's buffer filled at eight kilobytes
             * rather than when the model produced a piece of it. It was
             * invisible because a model writing prose does eventually fill eight
             * kilobytes: a long answer appeared to stream, in lurches, and a
             * short one arrived whole at the end and read as a slow model.
             */
            val stream = ServerSentEvents(response, mapper)

            /*
             * The answer is composed on a thread of its own, and this thread -
             * the container's - only relays frames to the browser.
             *
             * That split is what actually delivers #335. The first build kept
             * the model call on this thread and wrote frames best-effort, on
             * the reasoning that a lost reader only shows up as failed writes -
             * but a lost reader is not a quiet reader: Spring cancels the
             * streaming task when the connection errors, and the cancellation
             * *interrupts this thread*, which is at that moment inside the
             * model call. The interrupt surfaced as an `InterruptedIOException`
             * out of the provider's client, the turn died with it, and the
             * answer the person left to come back to was exactly the thing
             * that was lost. So the work now runs where the container cannot
             * reach it, and what the interrupt kills is only the relay.
             *
             * Frames cross through the [ChatGeneration]. The worker never
             * touches the response - a thread writing into a response the
             * container has completed and recycled could land bytes in
             * somebody else's request, which is a worse bug than the one being
             * fixed - and the generation keeps every frame, because what
             * accumulates after the reader leaves is one answer's worth, and
             * because a page that comes back while the answer is still being
             * written reads it from there, from the first frame (#201).
             *
             * Its [io.mszymanski.orknux.connector.model.Hangup] is what the
             * model call is stopped by on purpose: the Stop button (through
             * [ChatGenerations]) and a voice turn's lost reader both reach for
             * it.
             */
            val generation = ChatGeneration(voice = voice)
            val hangup = generation.hangup
            fun send(event: String, payload: Any) = generation.post(event, payload)
            /*
             * One turn at a time on a chat. A send that found one running used
             * to start a second beside it - both answering one conversation,
             * and the page following both drew every line twice. The message
             * goes into the running turn instead, read at its next round, and
             * this stream follows that turn to its end.
             */
            /*
             * Claimed, joined or refused - never registered beside a running
             * turn, which is what this used to fall back to. The turn found
             * running may end between the claim failing and the join, leaving
             * nothing to join and the chat idle, so the claim is tried again a
             * few times. A join that is refused - a chat nobody of ours
             * answers, which reads nothing mid-turn - is said in words, and
             * nothing is written.
             */
            var claimed = false
            var refusal: Throwable? = null
            for (attempt in 1..CLAIM_ATTEMPTS) {
                if (generations.registerIfIdle(id, generation)) {
                    claimed = true
                    break
                }
                val running = generations.current(id) ?: continue
                if (joining == null) break
                val joined = runCatching {
                    SecurityContextHolder.setContext(asker)
                    try { joining() } finally { SecurityContextHolder.clearContext() }
                }
                if (joined.isSuccess) {
                    (response as? McpChatResponse)?.joined()
                    relay(stream, running) {}
                    return@StreamingResponseBody
                }
                refusal = joined.exceptionOrNull()
                break
            }
            if (!claimed) {
                val reason = refusal?.message ?: ChatAnsweringException().message
                (response as? McpChatResponse)?.refused(reason ?: "This chat is answering already")
                runCatching { stream.send("error", mapOf("reason" to reason)) }
                return@StreamingResponseBody
            }

            (response as? McpChatResponse)?.claimed()
            val worker = Thread.ofPlatform().name("chat-$id-answer").daemon().start {
                // The person who asked, carried onto this thread so the turn's
                // audit lines have somebody to be attributed to.
                SecurityContextHolder.setContext(asker)
                // Set the moment the answer is safely in the history, so the
                // rescue below cannot run on top of one that did arrive.
                var kept = false
                // Where a turn that breaks says so: the session view is where somebody looks when a chat goes quiet.
                var recordedIn: Long? = null
                try {
                    /*
                     * The turn, built here so that compacting can be announced
                     * while it happens. `compacting` goes out before the
                     * summariser is asked and `compacted` after it, with what it
                     * came to - and a conversation nowhere near its threshold
                     * produces neither, which is every conversation until
                     * somebody turns it on. Issue #286.
                     */
                    val start = begin { event, payload -> send(event, payload) }
                    // The session this turn is recorded in, said at once: a chat opens its session with its first
                    // turn, and the page's link to it waited for the turn to end, or for a reload.
                    recordedIn = start.llmSessionId
                    start.llmSessionId?.let { send("session", mapOf("id" to it.toString())) }
                    /*
                     * A new chat named from its first message at once, beside the
                     * answer, where a companion model other than the chat's own can
                     * do it: the list said New chat for as long as a long turn ran.
                     * The turn's end finds it named, or being named, and leaves it.
                     */
                    if (said != null && runCatching { titles.namesEarly(id) }.getOrDefault(false)) {
                        Thread.ofVirtual().name("chat-$id-title").start {
                            runCatching {
                                send("titling", mapOf<String, Any>())
                                titles.nameFrom(id, said, "")?.let { why -> send("titleFailed", mapOf("reason" to why)) }
                                titles.titleOf(id)?.let { send("titled", mapOf("title" to it)) }
                            }.onFailure { log.warn("Could not name chat {}", id, it) }
                        }
                    }
                    start.compacted?.let { held ->
                        send(
                            "compacted",
                            mapOf(
                                "replaced" to held.replaced,
                                "kept" to held.kept,
                                "tokens" to held.tokens,
                                "summary" to held.summary,
                            ),
                        )
                    }

                    /*
                     * An agent's answer still arrives as one chunk, and its
                     * working does not.
                     *
                     * The tool loop cannot stream text: a round that asks for a
                     * lookup produces no answer worth showing, and what to say
                     * is only settled once the loop ends. What it *can* report
                     * is what it is doing - which lookup it just made, what came
                     * back, and what it thought on the way - and those are the
                     * things somebody watching a minute of silence wanted. So
                     * the answer lands whole and the working lands as it
                     * happens. A chat on a model answers through the same loop,
                     * as the bare agent it stands for (see [ModelChats]), so its
                     * answer lands the same way.
                     */
                    val answer = run {
                        /*
                         * The watcher is built once and lent twice: to the round
                         * itself, and to the tools, because the drawing tool has
                         * something to announce - a picture it wrote into the
                         * thread, which the open chat learns about no other way.
                         */
                        val watch = generation.watch(links)
                        // A voice turn is the one whose reader leaves on a lost stream, and the one with speakers to play to.
                        chats.ask(start, watch, chatTools.shed(session, watch, voice = voice), hangup)
                            .also { whole ->
                                if (whole is ChatCompletion.Answered) send("chunk", mapOf("text" to whole.content))
                            }
                    }

                    /*
                     * Given up on, so nothing is made of what came back.
                     *
                     * Not written to the history in particular. What the model
                     * had produced when it was hung up on is part of an answer
                     * that was stopped on purpose - Stop, or a voice reader
                     * walking away - and a chat reopened tomorrow ending in half
                     * a sentence attributed to the model is a worse record than
                     * one ending on the question.
                     */
                    if (hangup.hungUp) {
                        log.debug("Chat {} was given up on while it was being answered", id)
                        if (!kept) runCatching(giveUp).onFailure { log.warn("Chat {} could not be put back", id, it) }
                        return@start
                    }

                    /*
                     * Cut off by this server stopping rather than failed: the
                     * turn is left as it stands, its row in place, and the
                     * server that answers next answers it again - so nothing is
                     * put back and nothing is said to fail. See [ChatTurnLedger].
                     */
                    if (ledger.stopping && answer !is ChatCompletion.Answered) {
                        log.info("Chat {} was cut off by the server stopping; it will be answered again", id)
                        return@start
                    }

                    when (answer) {
                        is ChatCompletion.Failed -> {
                            giveUp()
                            send("error", mapOf("reason" to answer.reason))
                        }
                        // The loop runs tools to a conclusion, so nothing here
                        // is still asking for one.
                        is ChatCompletion.CalledTools -> {
                            giveUp()
                            send("error", mapOf("reason" to "The model asked for a tool that could not be run"))
                        }
                        is ChatCompletion.Answered -> {
                            chats.finishSend(
                                id,
                                answer.content,
                                answer.reasoning,
                                answer.reasoningMillis,
                                answer.inputTokens,
                                answer.outputTokens,
                                answer.cachedInputTokens,
                                take = generation.take,
                            )
                            kept = true
                            /*
                             * The answer is all there and in the history, and the frames left
                             * can be a model call away. Voice reads its last sentence on this
                             * rather than on `done`, which a naming holds back for seconds.
                             */
                            send("answered", mapOf<String, Any>())
                            // Naming it is not part of the answer, so a
                            // companion model that will not answer costs the
                            // chat nothing.
                            if (said != null) {
                                /*
                                 * Said before the model is asked: naming takes as long as a
                                 * short answer does, and the page showed nothing while it did.
                                 */
                                val naming = runCatching { titles.wouldName(id) }.getOrDefault(false)
                                if (naming) send("titling", mapOf<String, Any>())
                                // A naming that failed is said to the page for a moment: it was silent, and a bad key left every chat New chat.
                                val failed = runCatching { titles.nameFrom(id, said, answer.content) }
                                    .onFailure { log.warn("Could not name chat {}", id, it) }
                                    .getOrNull()
                                failed?.let { why -> send("titleFailed", mapOf("reason" to why)) }
                                if (naming) titles.titleOf(id)?.let { send("titled", mapOf("title" to it)) }
                            }
                            /*
                             * What the turn took and what it cost, in one frame.
                             *
                             * Costed here rather than on the screen because the
                             * prices are the model's and the model is the
                             * server's - a browser working it out would need
                             * them sent, and then two places would round money.
                             * Null where the model carries no prices, which the
                             * screen shows as nothing rather than as nought.
                             * The chat's own running total is deliberately not
                             * on this frame: it is on `ChatSession`, which the
                             * screen re-reads at the end of every turn anyway.
                             */
                            send(
                                "done",
                                mapOfNotNull(
                                    // What a local server measured on its last call; the screen's own estimate stands where none did.
                                    "generatedPerSecond" to answer.timings?.generatedPerSecond,
                                    // Only over a prompt it really read: a few new tokens after a long cached one say nothing about speed.
                                    "promptPerSecond" to answer.timings?.takeIf { it.promptTokens >= 8 }?.promptPerSecond,
                                    "millis" to answer.millis,
                                    "inputTokens" to answer.inputTokens,
                                    "outputTokens" to answer.outputTokens,
                                    "cachedInputTokens" to answer.cachedInputTokens,
                                    "cost" to models.costOf(start.modelId, answer.inputTokens, answer.outputTokens, answer.cachedInputTokens, answer.cacheWriteTokens),
                                ),
                            )
                        }
                    }
                } catch (failure: Throwable) {
                    // The provider, the store, a stack overflow in something the turn ran - an Error too, since one
                    // ended this thread without a word and the chat dropped the turn with nobody told why. Said in
                    // the session and to the page, not only in the log.
                    if (ledger.stopping && !kept) {
                        log.info("Chat {} was cut off by the server stopping; it will be answered again", id)
                        return@start
                    }
                    log.warn("Chat {} could not finish its answer", id, failure)
                    val why = "The answer stopped on an error in the server: ${failure.javaClass.simpleName}" +
                        (failure.message?.takeIf { it.isNotBlank() }?.let { ": ${it.take(300)}" } ?: "")
                    recordedIn?.let { session ->
                        runCatching { sessions.note(session, why) }.onFailure { log.warn("Chat {} could not record its error", id, it) }
                    }
                    if (!kept) runCatching(giveUp).onFailure { log.warn("Chat {} could not be put back", id, it) }
                    runCatching { send("error", mapOf("reason" to why)) }
                } finally {
                    generations.release(id, generation)
                    SecurityContextHolder.clearContext()
                }
            }

            /*
             * The relay, which reads this answer exactly as a page that comes
             * back to it does. A reader leaving stops nothing, a spoken turn's
             * included: leaving voice mode or switching chat while the model
             * thought threw the answer away, "Nobody was left to read the
             * answer" (#615). Interrupting a spoken turn is the panel's own call
             * to [interrupt], as Stop is for a typed one.
             */
            relay(stream, generation) {}
            // Left holding nothing: the response is the container's again the
            // moment this returns, and the worker was built to never touch it.
            if (!worker.isAlive) log.debug("Chat {} answered before its reader left", id)
        }
    }

    /**
     * Picks up the answer being written on this chat, for a page that has come
     * back to it.
     *
     * Issue #201. Somebody sent a message, left while the agent was thinking,
     * and came back: the answer was being written into the history all along
     * (#335), but the page that came back read the history once, found only the
     * question, and had no way to hear about the answer still being composed -
     * so from where they sat it was lost. This is that way. It reads the
     * [ChatGeneration] from its first frame, so the page draws the thinking and
     * the lookups it missed and then carries on live, in the same vocabulary as
     * [stream] - the page reads both with one reader.
     *
     * The first frame says which it is: `following` where an answer is being
     * written, `idle` where none is - and then the stream ends, because there is
     * nothing to wait for and the history the page already read is the whole of
     * the chat. Leaving this stream never stops the answer, whatever kind of
     * turn it is: following is looking, and Stop is [interrupt].
     */
    @Untimed
    @GetMapping("/api/chats/{id}/follow", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun follow(
        @PathVariable id: Long,
        response: HttpServletResponse,
        @RequestParam(defaultValue = "false") wait: Boolean = false,
        /** With `wait`: the `woken` of the turn this page followed last, so one woken since is not missed between two waits. */
        @RequestParam(required = false) after: Long? = null,
    ): StreamingResponseBody {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        requireOwn(session)
        response.setHeader("Cache-Control", "no-cache, no-transform")
        response.setHeader("X-Accel-Buffering", "no")

        val current = generations.current(id)
        ServerSentEvents.open(response)
        return StreamingResponseBody { _ ->
            val stream = ServerSentEvents(response, mapper)
            val generation = if (wait) awaitWoken(stream, id, after) ?: return@StreamingResponseBody else current
            if (generation == null) {
                runCatching { stream.send("idle", mapOf<String, Any>()) }
                return@StreamingResponseBody
            }
            // Which turn it is, so a page already drawing it over the send that joined it does not draw it twice (#141);
            // and a woken turn its number, for the page's next wait to start after.
            val announced: Map<String, Any> = mapOf("turn" to generation.turn) +
                if (generation.woken) mapOf("woken" to generation.wokenSeq) else emptyMap()
            if (runCatching { stream.send("following", announced) }.isFailure) return@StreamingResponseBody
            relay(stream, generation) {}
        }
    }

    /**
     * `wait`: a page open on an idle chat, waiting for the server to start a turn
     * on it by itself - a watcher firing, a reminder coming due. Without it such
     * an answer was written to the history and shown to nobody until a reload.
     * `waiting` says so at once, pings keep the connection and notice the page
     * leaving, and the turn is then followed exactly as an asked one.
     */
    private fun awaitWoken(stream: ServerSentEvents, id: Long, after: Long?): ChatGeneration? {
        if (runCatching { stream.send("waiting", mapOf<String, Any>()) }.isFailure) return null
        val gone = java.util.concurrent.atomic.AtomicBoolean(false)
        return try {
            readers.whileReading(stream, gone = { gone.set(true) }) { generations.awaitWoken(id, after) { gone.get() } }
        } catch (_: InterruptedException) {
            null
        }
    }

    /**
     * Frames to one reader until the answer is over or the reader is gone.
     *
     * [ReaderWatch] pings between frames, because between the question and the
     * first piece of the answer there is nothing else to write and the container
     * reports nothing on its own - see issue #299. A failed write, a failed ping
     * and the container's interrupt all mean the same person left, and [left]
     * says what that means for the turn: a voice turn is spoken and gone, so its
     * asker leaving hangs the model up; a text turn is a record, and the worker
     * goes on composing, unreached by any of this, for whoever comes back.
     *
     * A reader is only a position in the [ChatGeneration], so any number of them
     * can read one answer and none of them takes a frame from another.
     */
    private fun relay(stream: ServerSentEvents, generation: ChatGeneration, left: () -> Unit) {
        readers.whileReading(stream, gone = left) {
            var at = 0
            while (true) {
                val frame = try {
                    generation.frameAt(at++)
                } catch (_: InterruptedException) {
                    left()
                    break
                } ?: break
                if (runCatching { stream.send(frame.event, frame.payload) }.isFailure) {
                    left()
                    break
                }
            }
        }
    }

    /**
     * Starts exactly the page's send without tying its lifetime to an HTTP
     * response. MCP needs the same claimed turn, inbox, ledger and Claude Code
     * relay as the page, not a second implementation of the conversation.
     *
     * [stream] is called on the authenticated caller's thread. The relay below
     * discards frames and observes its own deadline; the turn's worker is owned
     * by [answering], so a reader timing out never stops the answer. The latch
     * is completed when the turn is claimed (before the model is asked), or
     * when a concurrent send was joined/refused. This prevents an immediate
     * poll from reporting an idle chat before the worker has started.
     */
    fun startForMcp(id: Long, text: String, waitMillis: Long): java.util.concurrent.CompletableFuture<String?> {
        val ready = java.util.concurrent.CompletableFuture<String?>()
        val person = SecurityContextHolder.getContext()
        val response = McpChatResponse(ready, waitMillis)
        val session = chats.session(id) ?: throw ChatSessionNotFoundException(id)
        // Claude Code's stream normally refuses a busy turn. Its page's
        // mid-turn send instead relays directly to that person's plugin.
        if (own.of(session) != null && generations.answering(id) && chatApiPostDuringTurn(id, text, session)) {
            ready.complete(null)
            return ready
        }
        val body = stream(id, ChatStreamRequest(text), response)
        Thread.ofVirtual().name("chat-$id-mcp-reader").start {
            SecurityContextHolder.setContext(person)
            try {
                body.writeTo(response.outputStream)
                if (!ready.isDone) ready.complete(null)
            } catch (failure: Throwable) {
                ready.complete(failure.message ?: "The chat could not be started")
            } finally {
                SecurityContextHolder.clearContext()
            }
        }
        return ready
    }

    private fun chatApiPostDuringTurn(id: Long, text: String, session: ChatSession): Boolean {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.CHATS)
        requireOwn(session)
        if (text.isBlank()) throw ChatMessageEmptyException()
        if (!generations.answering(id)) return false
        chats.postDuringTurn(id, SecurityContextHolder.getContext().authentication?.name ?: "system", text)
        return true
    }

    private fun requireOwn(session: ChatSession) = ownership.requireOwn(session)

    companion object {
        private val log = LoggerFactory.getLogger(ChatStreamAPI::class.java)

        /** The header an Orknux Shell sends with a message, naming the running Shell that writes it. */
        const val SHELL_HEADER = "X-Orknux-Shell"

        /** How long Stop waits for the turn it stopped to end before answering. */
        const val STOP_WAIT_MILLIS = 8_000L

        /**
         * How many times a send tries to claim an idle chat or join the turn
         * running on it. More than one only because a turn can end between the
         * two; a format of the race rather than anybody's setting.
         */
        private const val CLAIM_ATTEMPTS = 3
    }
}

/**
 * The agent's round, turned into frames for whoever is reading.
 *
 * A thin adapter and deliberately nothing more: [RoundWatch] is told these
 * things beside the [io.mszymanski.orknux.server.llm.LlmSessionRecorder]
 * calls that keep them, so nothing here decides what is recorded and
 * nothing here can lose a record by failing. What it does decide is the
 * vocabulary, which is the chat's own — a task's stream says `step` about
 * the same facts, because a task page is following a durable log and this
 * is following one answer being composed.
 *
 * `call` carries `at`, which is where the call came in the round. `called`
 * carries the same `at` and is how the browser finds the line to fill in.
 * See [RoundWatch] for why it is a counter rather than the provider's own
 * call id or the session line's.
 */
internal fun ChatGeneration.watch(links: ItemLinks): RoundWatch = object : RoundWatch {
    override fun thinking(text: String) = post("thinking", mapOf("text" to text))

    override fun thought(text: String, millis: Long) = post("thought", mapOf("text" to text, "millis" to millis))

    override fun drew(markdown: String) = post("drew", mapOf("markdown" to markdown))

    override fun filed(id: Long, filename: String, contentType: String, sizeBytes: Long) =
        post("filed", mapOf("id" to id.toString(), "filename" to filename, "contentType" to contentType, "sizeBytes" to sizeBytes))

    override fun played(url: String, filename: String, contentType: String) =
        post("play", mapOf("url" to url, "filename" to filename, "contentType" to contentType))

    override fun said(text: String) = post("said", mapOf("text" to text))

    override fun widgets(widgets: List<io.mszymanski.orknux.server.widget.WidgetView>) = post("widgets", mapOf("widgets" to widgets))

    override fun writing(tool: String?, chars: Int) = post("writing", mapOf("tool" to tool, "chars" to chars))

    override fun waiting(why: String, seconds: Long, attempt: Int, of: Int) =
        post("waiting", mapOf("why" to why, "seconds" to seconds, "attempt" to attempt, "of" to of))

    override fun reading(total: Long, cached: Long, processed: Long) =
        post("reading", mapOf("total" to total, "cached" to cached, "processed" to processed))

    override fun called(at: Int, tool: String, arguments: String) =
        post("call", mapOf("at" to at, "tool" to tool, "arguments" to arguments))

    // The page the call named, so its line links to it (#660); nothing where it failed or named none.
    override fun returned(at: Int, result: String, failed: Boolean) =
        post("called", mapOf("at" to at, "result" to result, "failed" to failed, "link" to links.of(result).takeIf { !failed }))
}

/** A frame's fields, leaving out what is not known rather than sending a null for it. */
private fun mapOfNotNull(vararg fields: Pair<String, Any?>): Map<String, Any> =
    fields.mapNotNull { (name, value) -> value?.let { name to it } }.toMap()
