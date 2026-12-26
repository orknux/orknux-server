package io.mszymanski.orknux.server.llm

import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.OffsetDateTime
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.server.workspace.AuditRedaction
import org.springframework.data.domain.PageRequest

/**
 * Writes what happened into a session.
 *
 * The one door in. Nothing else saves an event, which is what keeps a session's
 * lines consistent with each other: the same rule about who the actor is, the
 * same moment written on the event and on the session, and the same refusal to
 * let a failed insert take a run down with it.
 *
 * It is called from the agent runtime rather than from a workflow, on purpose.
 * A transcript that a workflow author has to remember to write is a transcript
 * with holes exactly where somebody was busy, and the holes are invisible: a
 * session that recorded half a conversation looks like a session that had half
 * a conversation.
 *
 * No transaction is held across a turn. Each write is its own, because the
 * caller is in the middle of talking to a model and may be there for minutes -
 * a connection held for that long is one nobody else has.
 *
 * Being the one door in is also what makes the credential stripping in
 * [toolCalled] and [toolReturned] worth anything: there is no second way for a
 * tool call to reach `llm_session_event`, so there is no path around them. What
 * they take out, and the two different amounts they take, is written on each of
 * them - and neither claims to be complete.
 *
 * The same argument put [SessionValueTrim] here rather than at a call site. A
 * payload that bloats a row is a property of the row, not of the tool that
 * happened to send it, and a rule applied by whoever remembered to apply it
 * would be a rule the next tool to carry an image quietly escapes.
 */
@Service
class LlmSessionRecorder(
    private val sessions: LlmSessionRepository,
    private val events: LlmSessionEventRepository,
    /**
     * Whoever is watching this conversation happen, told that it did.
     *
     * Here rather than at the call sites for the reason the rest of this class
     * is here: a transcript somebody has to remember to announce is a live view
     * with holes exactly where somebody was busy. Every line goes through
     * [write], so every line is announced, and nothing that records has to know
     * that watching is a thing that exists.
     */
    private val tail: SessionTail,
    /** What an agent wrote down for itself; see [noteTaken]. Issue #371. */
    private val notes: LlmSessionNoteRepository,
    /** For reading the agent's name out of its setup snapshot; see [describeAgent]. Issue #441. */
    private val mapper: tools.jackson.databind.ObjectMapper,
    /** How long a stored value may be before it is cut; see [SessionValueTrim]. Issue #519. */
    private val installation: io.mszymanski.orknux.server.attachment.InstallationSettings,
) {

    /**
     * Writes one down, and answers with how many the session now holds.
     *
     * Bounded, because a note is handed back whole on every turn: an agent that
     * writes one per round would quietly turn its own context window into a
     * diary. The bound is a refusal rather than a silent drop - an agent told it
     * is full can decide what matters, where one whose notes vanished would go
     * on believing they were kept.
     */
    @org.springframework.transaction.annotation.Transactional
    fun noteTaken(session: Long, writtenBy: String, note: String): Int {
        notes.save(LlmSessionNote(sessionId = session, note = note, writtenBy = writtenBy))
        // Also a line in the log, where it was written, so a reader following
        // the transcript sees the note in time order rather than in a header.
        // The note table above is the copy handed back to the agent whole; this
        // is the copy a person reads. Issue #409.
        write(session, LlmSessionEventKind.NOTE, writtenBy, note)
        return notes.countBySessionId(session).toInt()
    }

    /** How many this session holds, for the bound the tool states. */
    fun noteCount(session: Long?): Int =
        session?.let { notes.countBySessionId(it).toInt() } ?: 0

    /**
     * Records the setup of the agent about to answer, where it changed. Issues
     * #391, #441.
     *
     * Called every time an agent starts responding into a session, with the
     * setup it is about to answer with. Compared against the last one logged
     * here, held on the session row: the same setup again writes nothing, and a
     * different one - another agent taking the thread, or the same agent
     * edited between turns - is written into the log as an
     * [LlmSessionEventKind.AGENT_DETAILS] line at that point, signed with the
     * agent's name, and becomes the latest. The first turn in a session is the
     * degenerate case of "different from nothing".
     *
     * #391 kept the first setup once and never rewrote it, on the reading that
     * the earliest lines were what a reader needed context for. A Slack
     * thread's session is written into by whichever agent node a run points at
     * it, so the one account was wrong for every turn but the first. A line
     * per change is what lets a reader see which setup each stretch of the log
     * was answered under.
     *
     * The comparison is on the text, so what produces it has to be stable for
     * the same setup - `AgentDetails` sorts its lists for exactly this reason.
     * A no-op where there is no session at all.
     */
    @org.springframework.transaction.annotation.Transactional
    fun describeAgent(session: Long?, details: String) {
        val id = session ?: return
        val row = sessions.findByIdOrNull(id) ?: return
        if (row.agentDetails == details) return
        // The latest moves only once its line is there: a line that could not
        // be written is tried again on the next turn rather than lost.
        write(id, LlmSessionEventKind.AGENT_DETAILS, agentNamed(details), details) ?: return
        row.agentDetails = details
        sessions.save(row)
    }

    /**
     * Whose setup this is, read back out of the snapshot for the line's actor.
     *
     * The recorder is handed the JSON rather than the agent, so the name is
     * taken from inside it; a snapshot that cannot be read - which nothing
     * this application writes produces - is signed by the machinery rather
     * than left unsigned.
     */
    /**
     * The agent that last spoke in [session], by the id its setup line carries,
     * or null where no agent has spoken there yet.
     */
    fun agentOf(session: Long): Long? {
        val details = sessions.findByIdOrNull(session)?.agentDetails ?: return null
        return runCatching { mapper.readTree(details).path("agentId").takeIf { it.isNumber }?.longValue() }.getOrNull()
    }

    private fun agentNamed(details: String): String =
        runCatching { mapper.readTree(details).path("agent").stringValue() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: SYSTEM

    /**
     * What has been written down here, oldest first.
     *
     * Whole rather than trimmed, which is the whole point: the transcript is cut
     * to a share of the window and a note is what must survive that.
     */
    fun notesOf(session: Long?): List<LlmSessionNote> =
        session?.let { notes.findBySessionIdOrderByWrittenAtAscIdAsc(it) }.orEmpty()

    /**
     * The session this key names here, made if it is not there yet.
     *
     * Found rather than created is the ordinary case and the point of the
     * feature: the second workflow to compute this key joins the conversation
     * the first one started.
     *
     * @throws LlmSessionKeyMissingException when [key] is blank.
     * @throws LlmSessionKeyTooLongException when the composed key will not fit.
     */
    /**
     * A session started from another, for an agent asked by the one in it.
     * Issue #379.
     *
     * Its own session every time rather than one shared across asks, because
     * two questions to the same agent are two conversations: the second
     * should not start with the first still in its memory. Keyed under the
     * parent's key so the list reads as a family, and titled with what the
     * asking agent called the task, which is what a person reads.
     */
    fun openUnder(parent: Long, title: String): Long {
        val above = sessions.findByIdOrNull(parent)
            ?: throw IllegalArgumentException("Session $parent is not there to start one under")
        val called = title.trim().take(TITLE_LENGTH).ifEmpty { "Asked" }
        val key = LlmSessionKey.of(above.sessionKey, "ask-${System.nanoTime()}")
        return requireNotNull(
            sessions.save(
                LlmSession(
                    workspaceId = above.workspaceId,
                    sessionKey = key,
                    keyPrefix = above.sessionKey,
                    parentSessionId = parent,
                    title = called,
                ),
            ).id,
        )
    }

    fun open(workspaceId: Long, prefix: String?, key: String): Long {
        val composed = LlmSessionKey.of(prefix, key)
        sessions.findByWorkspaceIdAndSessionKey(workspaceId, composed)?.id?.let { return it }

        val front = prefix?.trim()?.ifEmpty { null }
        return try {
            requireNotNull(
                sessions.save(
                    LlmSession(workspaceId = workspaceId, sessionKey = composed, keyPrefix = front),
                ).id,
            )
        } catch (clash: DataIntegrityViolationException) {
            /*
             * Two runs reached the same session in the same instant, which is
             * a thing this feature invites rather than an accident. The unique
             * index picked a winner; the loser reads its row and carries on
             * into the conversation it meant to join.
             */
            log.debug("Session {} was opened by something else first", composed, clash)
            requireNotNull(sessions.findByWorkspaceIdAndSessionKey(workspaceId, composed)?.id) {
                "Session $composed collided on insert and is not there afterwards"
            }
        }
    }

    /**
     * Whether [said] already reached the agent in [session]: recorded as the
     * question of a turn, or read out of the inbox by one. A step tried again
     * asks this before handing its question over a second time.
     *
     * [since] is the run's start. A session a schedule posts the same prompt
     * into every hour holds that prompt many times, and a retry whose first
     * attempt failed before writing its question found the last run's instead
     * - and either joined a turn with nothing to say, or told the model the
     * question was answered already. Only this run's saying of it counts.
     */
    fun heard(session: Long, said: String, since: java.time.OffsetDateTime? = null): Boolean = runCatching {
        if (since == null) {
            events.existsBySessionIdAndKindAndContent(session, LlmSessionEventKind.USER, said)
        } else {
            events.existsBySessionIdAndKindAndContentAndAtGreaterThanEqual(session, LlmSessionEventKind.USER, said, since)
        }
    }.getOrDefault(false)

    /** What was put to the agent: a person's question, or a node's prompt. */
    fun userSaid(session: Long, actor: String, said: String) =
        write(session, LlmSessionEventKind.USER, actor, said)

    /** What the agent finally answered, under the agent's own name. */
    fun agentSaid(session: Long, agent: String, said: String) =
        write(session, LlmSessionEventKind.AGENT, agent, said)

    /**
     * A tool the agent called, under the tool's name, with what it was passed.
     *
     * The arguments as the model sent them - unparsed and unprettied, with the
     * credentials taken out. What is being recorded is what the agent asked
     * for, and reformatting it would be this deciding what the model meant.
     *
     * **Why anything is taken out.** A tool's arguments are much like a command
     * line - flags and values, and sometimes a command itself. So
     * `git push https://alice:s3cr3t@github.com/acme/repo.git` used to be
     * written into this transcript verbatim, where the chat and task pages
     * display it, everyone who can reach the database can read it, and every
     * backup of the table keeps it. A secret that has been in a backup has to
     * be treated as disclosed, so it cannot be fixed on the way out: it is
     * fixed here, before the row is saved, with the same
     * [io.mszymanski.orknux.server.workspace.AuditRedaction] the audit log uses
     * and under exactly the trade-offs written there - including that it
     * over-redacts on purpose, and including the list of what it does not find.
     *
     * **The model is shown the redacted form of its own history.** [recalled]
     * puts past calls and their results back in front of the model, so an agent
     * that ran that push is later recalled `https://alice:***@…`. That is the
     * intended reading: the marker says a value was removed rather than
     * pretending a different command was run, and a model that needs the
     * credential again gets it the way it got it the first time - out of the
     * variable or the task that held it. Nothing re-executes a stored call, so
     * nothing is broken by the substitution.
     *
     * **Rows written before this are untouched.** What is already in
     * `llm_session_event` still holds whatever it held; a credential sitting in
     * there should be treated as disclosed and rotated.
     *
     * **And the payloads are cut out**, by [SessionValueTrim], after the
     * redaction and before the row is saved. An argument carrying a base64
     * image or a rendered SVG is kilobytes of one field, and the arguments
     * beside it - the ones that say what the call actually was - are then
     * unreadable inside it. Only values over
     * [SessionValueTrim.LONGEST_VALUE] are shortened, so an ordinary call is
     * stored exactly as it arrived; the reasoning, and what it costs, is on
     * [SessionValueTrim].
     *
     * @return the line it was written on, to hand back to [toolReturned] when
     *   the tool answers, or null if it could not be written. Null rather than
     *   an exception for the reason [write] gives: a lost line of transcript is
     *   not a reason to fail the work that was being transcribed.
     */
    fun toolCalled(session: Long, tool: String, arguments: String): Long? =
        write(
            session,
            LlmSessionEventKind.TOOL,
            tool,
            SessionValueTrim.trim(AuditRedaction.redact(arguments), installation.longestStoredValue()),
        )

    /**
     * And what that call gave back, onto the line the call was written on.
     *
     * Two writes rather than one because the call is deliberately recorded
     * before the tool runs: a tool that hangs still leaves the transcript
     * saying what was asked of it, and a line written only once the answer
     * existed would say nothing at all.
     *
     * Kept whole apart from two things: what is a credential on sight, and what
     * is a payload rather than an answer. What a model may be shown of it again
     * is bounded a third time, in [recalled], and that bound is a different
     * kind - it is about how much of a prompt a lookup may take, and it changes
     * nothing about the row.
     *
     * **The payloads go the same way they do in [toolCalled]**, through
     * [SessionValueTrim] and on the same rule. A tool answering
     * `{"image":"…6000 characters of base64…","id":"C123"}` was writing all six
     * thousand of them into this column, every time it was called. Field by
     * field rather than whole, so a listing of short fields - which is what
     * most tools answer with - is stored exactly as it came back and can still
     * be recalled in full. A result that is not JSON is shortened whole, which
     * is the part with a cost on it: [SessionValueTrim] says what that cost is
     * and why it is worth paying.
     *
     * **A narrow pass rather than the one [toolCalled] takes**, and the
     * difference is the whole of the decision. Arguments are a command line and
     * get the full rule set. This is arbitrary output - a build log, a
     * `--help`, a config dump - and the full rule set would replace every
     * `key=`, `--token` and `password` in it, which is the very text the model
     * has to read to do its work. So only
     * [io.mszymanski.orknux.server.workspace.AuditRedaction.redactObvious]
     * runs: the known token shapes and a PEM private key block, which is what
     * `cat ~/.ssh/id_rsa` and `env | grep TOKEN` put in a transcript.
     *
     * **A secret in output that does not match a known shape stays in the
     * transcript**, in full and unmarked - a password a script echoed, a
     * credential inside a JSON blob, a base64 value, a connection URL. That is
     * not an oversight to be closed later; it is the price of output the model
     * can still use, and anyone deciding what a tool may be pointed at should
     * read it as: a command that prints a secret has stored that secret.
     *
     * **Rows written before this are untouched**, as with [toolCalled].
     *
     * @param event the line [toolCalled] returned. Null is accepted and does
     *   nothing, so a caller that could not record the call does not have to
     *   ask twice whether it can record the answer.
     */
    fun toolReturned(event: Long?, result: String) {
        val line = event ?: return
        try {
            events.findByIdOrNull(line)?.let {
                val redacted = AuditRedaction.redactObvious(result)
                /*
                 * What the tool search answers is how to call the tools it
                 * loaded, and a later turn rebuilds the conversation from this
                 * row. Cut at the stored-value limit, a model in session 900
                 * read half of tool_load's answer and never learnt it had to
                 * call scratchpad_write through tool_run. It is instructions,
                 * not a payload, and short.
                 */
                it.result = if (it.actor in UNTRIMMED_ANSWERS) redacted else SessionValueTrim.trim(redacted, installation.longestStoredValue())
                events.save(it)
                // The line was already handed to anybody watching, with nothing
                // on it. This is what turns a lookup that is running into one
                // that answered, on a page nobody reloaded.
                announce(it.sessionId)
            }
        } catch (failure: Exception) {
            log.warn("What {} returned could not be recorded", line, failure)
        }
    }

    /** Something that happened to the conversation rather than in it. */
    fun note(session: Long, said: String) =
        write(session, LlmSessionEventKind.SYSTEM, SYSTEM, said)

    /**
     * The tools an agent has found in this conversation so far.
     *
     * Empty for a session with none, and for no session at all - an agent
     * answering outside one searches afresh every turn, which is the price of
     * having nowhere to keep the answer rather than a decision.
     */
    fun toolsFound(session: Long?): Set<String> {
        val held = session?.let { sessions.findByIdOrNull(it) }?.foundTools ?: return emptySet()
        return held.split(SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    /** One name per entry; a tool name never contains one. */
    private val SEPARATOR = ","

    /**
     * Writes down what it has found, so the next turn declares it without
     * searching again.
     *
     * The whole set rather than what was added, because that is what is stored
     * and what the next turn reads. Nothing happens where there is no session
     * to write into.
     */
    @org.springframework.transaction.annotation.Transactional
    fun toolsFound(session: Long?, names: Set<String>) {
        val row = session?.let { sessions.findByIdOrNull(it) } ?: return
        row.foundTools = names.joinToString(SEPARATOR).takeIf { it.isNotEmpty() }
        sessions.save(row)
    }

    /**
     * What each session's model is writing at this moment, by session.
     *
     * Kept in memory and nowhere else, on purpose. It is a fact about the next
     * second - a call being spelled out, an answer half written - that is over
     * the moment the call is made or the answer lands, and both of those are
     * written into the transcript as lines of their own. Written down, it would
     * be a row per second per running agent that nobody reads after the second
     * has passed; held here, the session page asks what is happening now and a
     * server that restarts has, correctly, nothing being written.
     */
    private val writingNow = java.util.concurrent.ConcurrentHashMap<Long, SessionWriting>()

    /** The model in [session] has got [chars] into [tool], or into its answer where that is null. */
    fun writing(session: Long, agent: String, tool: String?, chars: Int) {
        val now = java.time.Instant.now()
        writingNow.compute(session) { _, was ->
            val since = was?.takeIf { it.tool == tool && it.reading == null }?.since ?: OffsetDateTime.now()
            SessionWriting(agent, tool, chars, since, now)
        }
    }

    /**
     * The server behind [session]'s model has read [processed] of [total] tokens
     * of the prompt, [cached] of them from its cache. Held in the same place as
     * [writing] and replaced by it the moment the model writes, so the page
     * shows one thing at a time: reading, then writing.
     */
    fun reading(session: Long, agent: String, total: Long, cached: Long, processed: Long) {
        val now = java.time.Instant.now()
        writingNow.compute(session) { _, was ->
            val since = was?.takeIf { it.reading != null }?.since ?: OffsetDateTime.now()
            SessionWriting(agent, null, 0, since, now, SessionReading(total, cached, processed))
        }
    }

    /** The prompt has been read and the model has begun on it: a report of reading is put away, one of writing kept. */
    fun readingDone(session: Long) {
        writingNow.computeIfPresent(session) { _, was -> was.takeIf { it.reading == null } }
    }

    /** Nothing is being written in [session] any more: the call was made, or the turn ended. */
    fun quiet(session: Long) {
        writingNow.remove(session)
    }

    /**
     * What [session]'s model is writing now, or null. A report older than the
     * Admin setting Writing Progress Forgotten After is forgotten, so a turn
     * that died without settling does not say it is writing for ever.
     */
    fun writingNow(session: Long): SessionWriting? {
        val held = writingNow[session] ?: return null
        val forgottenAfter = java.time.Duration.ofSeconds(installation.writingForgottenSeconds().toLong())
        if (held.at.isBefore(java.time.Instant.now().minus(forgottenAfter))) {
            writingNow.remove(session, held)
            return null
        }
        return held
    }

    /**
     * Opens a line for what the model is thinking, with the first of it on.
     *
     * The three methods below are one line of transcript in three moments, and
     * they are three rather than one for the same reason [toolCalled] and
     * [toolReturned] are: the line has to exist *while* the thing it records is
     * still happening. A turn of a task is minutes long and most of that is a
     * reasoning model thinking; written down only at the end, the page showing
     * the task read as dead for exactly the stretch there was most to watch.
     *
     * @return the line to hand back to [thinkingGrew] and [thoughtFor], or null
     *   where it could not be written - the same bargain [toolCalled] makes.
     */
    fun thinking(session: Long, agent: String, thought: String): Long? =
        write(session, LlmSessionEventKind.THINKING, agent, thought)

    /**
     * More of it arrived, so the line says more.
     *
     * The whole of the thinking so far rather than the piece that just came,
     * because the line is one block and a reader merges it by id. A frame per
     * row would be hundreds of rows for one turn, and a transcript in which the
     * reasoning is spread over three hundred lines is not one anybody reads.
     *
     * How often this is called is the caller's to decide, and it should not be
     * on every frame - see `TaskLoop`, which flushes on a clock.
     */
    fun thinkingGrew(event: Long?, thought: String) {
        val line = event ?: return
        try {
            events.findByIdOrNull(line)?.let {
                // Nothing shortens a line in place, and a follower notices a
                // change by the length - so a write that made it shorter would
                // be one nobody was told about.
                if ((it.content?.length ?: 0) >= thought.length) return
                it.content = thought
                events.save(it)
                announce(it.sessionId)
            }
        } catch (failure: Exception) {
            log.warn("What {} was thinking could not be added to", line, failure)
        }
    }

    /**
     * The model stopped thinking, and this is how long it went on for.
     *
     * What settles the line: until this is written the duration is null, which
     * is what a page reads as "still thinking". So it is written whatever
     * happened - a turn that failed still stops thinking - and a line left
     * unsettled by a process that died is the one case a reader falls back to
     * the task's own state for.
     */
    fun thoughtFor(event: Long?, thought: String, millis: Long) {
        val line = event ?: return
        try {
            events.findByIdOrNull(line)?.let {
                if (thought.length > (it.content?.length ?: 0)) it.content = thought
                it.millis = millis.coerceAtLeast(0)
                events.save(it)
                announce(it.sessionId)
            }
        } catch (failure: Exception) {
            log.warn("How long {} thought for could not be recorded", line, failure)
        }
    }

    /**
     * What was said before, as turns to put in front of the model.
     *
     * This is the half that makes a session memory rather than a log. Without
     * it an agent writes everything down and reads none of it back, so the
     * second run asks its question of a model that has never heard of the
     * first - which is a transcript, not a conversation.
     *
     * Only what was *said* comes back. Replaying a tool call as a call would
     * hand the model one it never made in this exchange, and a system note is
     * this application talking about the conversation rather than in it. What a
     * tool *returned* does belong in front of the model and comes back from
     * [recalled] instead - as data rather than as a call, and on a budget of
     * its own.
     *
     * Bounded twice, because a session is designed to outlive things and will
     * eventually be longer than any context window. The most recent turns are
     * the ones kept: [SessionMemoryBudget.turns] of them at most, and only
     * while they fit in [SessionMemoryBudget.memoryChars] - counted from the
     * newest backwards, so the cut falls at the oldest turn rather than in the
     * middle of the newest.
     *
     * @param budget how much this agent's model may be given back. Defaulted
     *   rather than required, and the default is the one an agent that has been
     *   given no share gets - so a caller with no agent in hand, and every
     *   caller written before budgets existed, asks for exactly what it always
     *   asked for.
     */
    fun remembered(session: Long, budget: SessionMemoryBudget = SessionMemoryBudget.DEFAULT): List<ChatTurn> =
        tail(session, budget) { events.latest(session, SAID, PageRequest.of(0, budget.turns)) }
            .map(::turn)
            .map { said -> ChatTurn(said.role, said.content) }

    /**
     * What was said here after [after], oldest first, as turns - for a
     * conversation that already holds everything up to that line. See
     * [SessionPrompt]: a person's message to a task, the "carry on" a task is
     * given between turns, a bare model's answer in a chat continuing a
     * session. Unbounded, because it is only ever what one turn missed.
     */
    fun saidAfter(session: Long, after: Long): List<ChatTurn> =
        runCatching { events.after(session, SAID, after) }
            .onFailure { log.warn("What was said in session {} since line {} could not be read", session, after, it) }
            .getOrDefault(emptyList())
            .filter { !it.content.isNullOrBlank() }
            .map(::turn)
            .map { said -> ChatTurn(said.role, said.content) }

    /** The newest line in the session, or null for one with none. */
    fun lastEventId(session: Long): Long? = runCatching { events.lastId(session) }.getOrNull()

    /**
     * The same tail as it stood before a moment, read the way a person reads
     * it: who said each line, and the calls made in between them - with each
     * round's thinking among them, where the round thought it.
     *
     * The other half of the split [remembered] is one side of. A model is given
     * what was said and nothing else, for the reason written there. A person
     * looking at the same stretch is asking how the answer was arrived at, and
     * that stretch with the lookup taken out of it reads as the agent having
     * simply known - which is the one thing somebody opened it to find out. So
     * the two readings are two methods rather than one with a flag, and only
     * this one puts the calls back.
     *
     * Nothing from here is ever put in front of a model as turns - an advisor
     * is given it as text to read, see [io.mszymanski.orknux.server.chat.AdvisorTools]. A [RememberedTurn]
     * that is [RememberedTurn.called] has no result threaded to it and never
     * had one; it is a line to read.
     *
     * Bounded by when the copy was taken, because a chat continuing a session
     * writes back into it: asked without the bound, a session would hand back
     * the chat's own turns as though they had been there to be copied.
     *
     * What was *said* is shaped by exactly the same rules as [remembered] -
     * same kinds, same counts, same order - so the turns that come back are the
     * tail that was copied rather than something merely like it, and the calls
     * are threaded through it without ever counting as part of it.
     *
     * @param budget the same one the copy was taken under, for that reason. A
     *   page shaped by a different allowance from the prompt it is a reading of
     *   would show turns that were never carried, or hide ones that were.
     */
    fun readBefore(
        session: Long,
        before: OffsetDateTime,
        budget: SessionMemoryBudget = SessionMemoryBudget.DEFAULT,
        /**
         * Whether the calls after the last thing said are read too, up to [before]: a chat whose last turn ended
         * on no answer - stopped, or failed - and whose lookups on the way would otherwise be read back by nothing.
         */
        trailing: Boolean = false,
    ): List<RememberedTurn> =
        withCalls(
            session,
            tail(session, budget) { events.latestBefore(session, SAID, before, PageRequest.of(0, budget.turns)) },
            before.takeIf { trailing },
        ).map(::turn)

    /**
     * What tools returned lately, as a turn to put back in front of the model.
     *
     * The half of a session's memory that [remembered] is not. What was said
     * comes back as turns; this is the data those turns were about, and it is
     * here because a model holding only its own words about a lookup answers
     * the next question out of them. Two models on one conversation both
     * reported issues as unlabelled that carried a label, and each corrected
     * itself the moment it called the tool again - the tool was never wrong,
     * and neither was anything either of them had said. What was gone was the
     * data.
     *
     * One turn rather than one per result, because it is one thing being handed
     * over: a header saying what it is, and the lookups under it oldest first.
     * It is offered as [ASKED] for the reason a live tool result is - that is
     * the role a result already arrives under inside a round, and it is the one
     * role every provider takes. Not as a tool message, because a tool message
     * answers a call made in the same request and there is no such call here.
     *
     * A budget of its own, and that is the whole of the design. A single
     * listing of one workspace's issues measured forty thousand characters
     * against a memory of twenty-four thousand for everything anybody ever
     * said, so a result sharing that allowance either takes all of it or is the
     * first thing dropped. So: [SessionMemoryBudget.results] lookups at most,
     * [SessionMemoryBudget.longestResult] characters of any one of them,
     * [SessionMemoryBudget.recallChars] across all of them, and newest first -
     * the answer to "check that again" is in the last lookup rather than the
     * first.
     *
     * Cut rather than dropped where one is too long, and the cut says so and
     * names the tool to call for the rest. A model told it is holding part of
     * an answer can go and get the whole of it; one handed a silently shortened
     * list cannot tell that it is short, which is the failure this exists to
     * stop rather than a new spelling of it.
     */
    fun recalled(session: Long, budget: SessionMemoryBudget = SessionMemoryBudget.DEFAULT): List<ChatTurn> {
        val kept = results(session, budget)
        if (kept.isEmpty()) return emptyList()
        return listOf(ChatTurn(ASKED, RECALL_HEADER + kept.joinToString("\n\n")))
    }

    /**
     * The lookups that survive the budget, written out, oldest first.
     *
     * Read newest first and reversed at the end, so what is dropped is the
     * oldest lookup rather than the most recent - and so the block reads
     * forwards, which is how the turns beside it read.
     *
     * The same call made twice is one answer, and the newer one is it. Without
     * that, an agent that asked the same question in five rounds spends the
     * whole allowance on five copies of one list and nothing else fits.
     *
     * Failing costs the data and not the turn, which is the bargain the rest of
     * this class makes: the model is asked with what was said, and that is
     * exactly what it was asked with before any of this existed.
     */
    private fun results(session: Long, budget: SessionMemoryBudget): List<String> {
        val recent = try {
            events.latestResults(session, LlmSessionEventKind.TOOL, PageRequest.of(0, budget.results))
        } catch (failure: Exception) {
            log.warn("What the tools in session {} returned could not be read back", session, failure)
            return emptyList()
        }

        val seen = mutableSetOf<String>()
        var room = budget.recallChars
        return recent
            .asSequence()
            .mapNotNull { event -> event.result?.takeIf { it.isNotBlank() }?.let { event to it } }
            .filter { (event, _) -> seen.add(event.actor + " " + event.content.orEmpty()) }
            .map { (event, got) -> lookup(event, got, budget.longestResult) }
            .takeWhile { written ->
                room -= written.length
                room >= 0
            }
            .toList()
            .asReversed()
    }

    /**
     * One lookup: what was called, what it was passed, and what came back.
     *
     * The arguments are in it because a result on its own does not say which
     * question it answers - two calls to one tool with different arguments are
     * two different answers, and a model reading a block of them has to be able
     * to tell which is which.
     */
    private fun lookup(event: LlmSessionEvent, got: String, longest: Int): String {
        val asked = event.content?.takeIf { it.isNotBlank() } ?: "{}"
        val body = if (got.length <= longest || event.actor in UNTRIMMED_ANSWERS) {
            got
        } else {
            got.take(longest) +
                "\n[${got.length - longest} more characters of this answer were not kept here. " +
                "Calling ${event.actor} again returns the same answer and it is kept the same " +
                "way, so it will not bring them back - work from what is above.]"
        }
        return "${event.actor} $asked\n$body"
    }

    /**
     * The bounding and the ordering, in one place.
     *
     * Both readers want the same tail and differ only in where they stop, so
     * the rules that decide how much of a session is memory are written once.
     * Two copies of them would be two answers to "what was said", and the
     * second one to drift would be a chat labelling turns it did not carry.
     */
    private fun tail(
        session: Long,
        budget: SessionMemoryBudget,
        read: () -> List<LlmSessionEvent>,
    ): List<LlmSessionEvent> {
        val recent = try {
            read()
        } catch (failure: Exception) {
            // Same bargain as writing: an unreadable memory is a worse answer,
            // not a failed run.
            log.warn("Session {} could not be read back", session, failure)
            return emptyList()
        }

        var room = budget.memoryChars
        var first = true
        return recent
            .asSequence()
            .mapNotNull { event -> event.content?.takeIf { it.isNotBlank() }?.let { event to it } }
            /*
             * The newest line is kept whatever its length. Filling newest first
             * until the room runs out let one long last answer run it out on its
             * own, and the tail came back empty - a chat continuing the session
             * opened with nothing in it, on exactly the long conversations worth
             * continuing. Over the allowance by one line beats remembering none.
             */
            .takeWhile { (_, said) ->
                room -= said.length
                (room >= 0 || first).also { first = false }
            }
            .map { (event, _) -> event }
            .toList()
            .asReversed()
    }

    /**
     * The calls made between the ends of a tail, put back where they happened.
     *
     * Only between them. A call older than the oldest turn kept was not part of
     * the stretch this tail covers, and one newer than the newest happened
     * after it - so the two turns are the bounds, and a tail of fewer than two
     * turns has no inside for anything to have happened in.
     *
     * The bound is a moment and an id together, because a turn writes its
     * question, its calls and its answer inside the same millisecond: on the
     * clock alone the first call of an exchange and the question that caused it
     * are indistinguishable, and one of them would fall on the wrong side of
     * the other.
     *
     * Failing costs the calls and not the reading. A stretch that could not be
     * filled in is the conversation without its working, which is exactly what
     * was shown before there was any of this.
     */
    private fun withCalls(session: Long, said: List<LlmSessionEvent>, through: OffsetDateTime? = null): List<LlmSessionEvent> {
        if (said.size < (if (through == null) 2 else 1)) return said
        val first = said.first()
        val last = said.last()

        val calls = try {
            events.calledBetween(
                session,
                WORKING,
                first.at,
                through ?: last.at,
                PageRequest.of(0, MEMORY_CALLS),
            )
        } catch (failure: Exception) {
            log.warn("The calls in session {} could not be read back", session, failure)
            return said
        }

        val inside = calls.filter { ORDER.compare(first, it) < 0 && (through != null || ORDER.compare(it, last) < 0) }
        if (inside.isEmpty()) return said
        return (said + inside).sortedWith(ORDER)
    }

    /**
     * One recorded line, in the terms whoever reads it back needs.
     *
     * A call keeps a role of its own rather than being folded into the turn it
     * was made for, because the whole point of putting it back is that a reader
     * can tell the two apart.
     */
    private fun turn(event: LlmSessionEvent) = RememberedTurn(
        role = when (event.kind) {
            LlmSessionEventKind.USER -> "user"
            LlmSessionEventKind.TOOL -> RememberedTurn.CALL
            LlmSessionEventKind.THINKING -> RememberedTurn.THOUGHT
            else -> "assistant"
        },
        /*
         * A summary says what it is. Issue #523: carried as an assistant turn
         * like any other, a paragraph describing a conversation reads to a model
         * as something it said, and an agent that believes it said all of that
         * a moment ago answers as though the summary were its own last message.
         * The line in front of it is what makes it a record instead.
         */
        content = if (event.kind == LlmSessionEventKind.SUMMARY) {
            SUMMARY_HEADER + event.content.orEmpty()
        } else {
            event.content.orEmpty()
        },
        actor = event.actor,
        at = event.at,
        millis = event.millis.takeIf { event.kind == LlmSessionEventKind.THINKING },
        result = event.result.takeIf { event.kind == LlmSessionEventKind.TOOL },
    )

    /**
     * Saves the line, and moves the session's clock with it.
     *
     * It never throws. Recording is a side effect of a conversation somebody is
     * having, and losing a line of the transcript is not a reason to fail the
     * run that was having it - the answer still reaches whoever asked, and the
     * gap is in the log rather than in the work.
     *
     * @return the line's id, or null where it could not be written. Only a call
     *   has anything to come back to it later, so only [toolCalled] passes it
     *   on; the rest is written and forgotten.
     */
    private fun write(session: Long, kind: LlmSessionEventKind, actor: String, content: String?): Long? {
        try {
            val at = OffsetDateTime.now()
            val written = events.save(
                LlmSessionEvent(
                    sessionId = session,
                    kind = kind,
                    actor = actor.trim().ifEmpty { SYSTEM }.take(ACTOR_LENGTH),
                    content = content,
                    at = at,
                ),
            )
            sessions.findByIdOrNull(session)?.let {
                it.lastEventAt = at
                sessions.save(it)
            }
            announce(session)
            return written.id
        } catch (failure: Exception) {
            log.warn("A {} line could not be recorded in session {}", kind, session, failure)
            return null
        }
    }

    /**
     * Tells whoever is watching, once the line is actually there to be read.
     *
     * The wait for the commit is the whole of this method. Most of what records
     * here is outside a transaction - a turn calls a model for minutes and holds
     * no connection while it does - and for those this fires at once. But a task
     * writes its prompt inside `TaskService.start`, and a reader told to go and
     * look during that transaction reads on its own connection and finds
     * nothing: the page would then draw an empty log for two seconds at exactly
     * the moment somebody pressed Start and was watching to see whether anything
     * happened.
     *
     * Announcing is never allowed to cost the recording. A failure here means a
     * step arrives on the next pass instead of in the moment, which is the same
     * bargain the rest of this class makes about a lost line.
     */
    private fun announce(session: Long) {
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() = tail.stirred(session)
                    },
                )
            } else {
                tail.stirred(session)
            }
        } catch (failure: Exception) {
            log.debug("Session {} could not be announced", session, failure)
        }
    }

    private companion object {
        /** As long as a title may be; the column's width. Issue #379. */
        const val TITLE_LENGTH = 200

        /** What a note is signed with; nothing said it. */
        const val SYSTEM = "system"

        /*
         * The five numbers that used to be here are [SessionMemoryBudget]'s.
         *
         * They were sized against one installation's models and one set of
         * tools, and could not be changed without a rebuild - which is #226.
         * They are still exactly these numbers for an agent that has been given
         * no share; what moved is who gets to say otherwise, and the reasoning
         * for where that setting lives is on [SessionMemoryBudget] rather than
         * repeated here.
         */

        /**
         * What the block of recalled lookups opens with.
         *
         * It says what it is, because unlabelled it reads as something somebody
         * typed. And it says to prefer it to anything the model said about it,
         * because that is the failure being fixed: the model's own summary of a
         * lookup is in the turns above and is what it would otherwise answer
         * from. The last sentence is the way out of a result that was cut.
         */
        const val RECALL_HEADER =
            "What your tools returned earlier in this conversation, oldest first. " +
                "This is the data itself rather than a summary of it: answer from it, " +
                "not from anything said about it above. Where an answer says it was " +
                "trimmed, calling that tool again gives the same answer and it is kept " +
                "the same way, so repeat a call only to see something that may have " +
                "changed - never to recover text that was cut.\n\n"

        /**
         * The role a recalled lookup is offered under.
         *
         * The same one a live tool result arrives under inside a round, so
         * there is one answer to what a result looks like to a model and
         * nothing to drift from it.
         */
        const val ASKED = "user"

        /**
         * And how many calls may be threaded back through them.
         *
         * A ceiling rather than a budget. The stretch is already bounded at
         * both ends by turns somebody said, so this only bites on the agent
         * that made hundreds of lookups inside one exchange - and a page nobody
         * can scroll is not a better reading of that than a page that stops.
         */
        const val MEMORY_CALLS = 200

        /**
         * The kinds that were said by somebody, and so can be said again.
         *
         * A summary is in here because it stands in for turns that were said.
         * Leaving it out would compact a session and then carry nothing of what
         * the compaction kept, which is the forgetting this was built to stop.
         * Issue #523.
         */
        val SAID = listOf(
            LlmSessionEventKind.USER,
            LlmSessionEventKind.AGENT,
            LlmSessionEventKind.SUMMARY,
        )

        /**
         * What is put back between the turns of a tail for a person to read:
         * the calls, and each round's thinking, which is a line of its own
         * because a round stops thinking when it asks for a tool.
         */
        val WORKING = listOf(LlmSessionEventKind.TOOL, LlmSessionEventKind.THINKING)

        /** What marks a compacted stretch where it is put back to a model. Issue #523. */
        val SUMMARY_HEADER =
            "[Earlier in this conversation, summarised because it grew too long to carry in full. " +
                "This is a record of what happened, not something you said just now.]" +
                10.toChar().toString() + 10.toChar().toString()

        /**
         * The order a session reads in: when a line was written, and then which
         * of the lines written in that same instant came first.
         */
        val ORDER = compareBy<LlmSessionEvent>({ it.at }, { it.id ?: 0L })

        val log = LoggerFactory.getLogger(LlmSessionRecorder::class.java)
    }
}

/**
 * One line of a session's memory, with the name on it.
 *
 * The name is the whole reason this exists beside [ChatTurn]: a turn put to a
 * model is a role and some words, because that is all a provider takes, while
 * anybody reading a transcript needs to know which agent, tool or person the
 * words belong to.
 */
data class RememberedTurn(
    val role: String,
    val content: String,
    val actor: String,
    /** When the line was written; null where it was made up rather than read. */
    val at: OffsetDateTime? = null,
    /** How long a [THOUGHT] went on for, or null where it is not one or was never settled. */
    val millis: Long? = null,
    /** What a [CALL] got back, as it was recorded; null for every other line. */
    val result: String? = null,
) {

    /**
     * True for a line that was a call rather than something anybody said.
     *
     * Asked rather than compared against a string wherever it matters, so there
     * is one spelling of what a call reads as and nothing can drift from it.
     */
    val called: Boolean get() = role == CALL

    /** True for a round's thinking, which nobody said either. */
    val thought: Boolean get() = role == THOUGHT

    /** True for any line that is working rather than a turn: a call, or a round's thinking. */
    val working: Boolean get() = called || thought

    companion object {
        /**
         * The role a call reads under.
         *
         * The word a provider uses for the same thing, so a reader that already
         * knows the roles a message can have does not have to learn another
         * one. It never reaches a provider: nothing built for a prompt is built
         * out of these.
         */
        const val CALL = "tool"

        /**
         * The role one round's thinking reads under. No provider has one,
         * which is right: a thought is never sent anywhere, only drawn.
         */
        const val THOUGHT = "thought"
    }
}

/**
 * What a session's model is writing now: the call it is spelling out, or null
 * for its answer, how much has arrived, since when, and when it last said so.
 */
data class SessionWriting(
    val agent: String,
    val tool: String?,
    val chars: Int,
    val since: OffsetDateTime,
    val at: java.time.Instant,
    /** Set while the server is still reading the prompt and nothing is being written yet. */
    val reading: SessionReading? = null,
)

/** How far a server has read a prompt: [processed] of [total] tokens, [cached] of them from its cache. */
data class SessionReading(val total: Long, val cached: Long, val processed: Long)

/**
 * The answers kept whole when recorded and when read back: instructions, not
 * payloads, which a later turn - the next mention in a Slack thread - rebuilds
 * the conversation from. How to call what the tool search loaded (session 900),
 * and a box recipe the agent is to follow: cut to its first thousand
 * characters, an agent told in the next message that it had skipped a step
 * could read only the start of the recipe, and the cut's own note said calling
 * again would not help.
 */
private val UNTRIMMED_ANSWERS: Set<String> = setOf(
    io.mszymanski.orknux.server.chat.ToolSearchTools.FIND,
    io.mszymanski.orknux.server.chat.ToolSearchTools.DESCRIBE,
    io.mszymanski.orknux.server.box.BoxTools.RECIPE,
)
