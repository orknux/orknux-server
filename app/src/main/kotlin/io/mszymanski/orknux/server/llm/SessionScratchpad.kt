package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.regex.AuthoredRegex
import io.mszymanski.orknux.server.regex.RegexTooSlowException
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * A working file an agent keeps within one session. Issue #411.
 *
 * ### What it is, and what it is not
 *
 * A scratchpad is a mutable document scoped to a conversation: an agent creates
 * one, writes to it a piece at a time over many turns, reads back a fragment or
 * the whole, and deletes it when done. It is the place an agent assembles
 * something too big to hold in its head across a long job - an HTML page it is
 * drafting, a file of code, a set of notes it is organising.
 *
 * It is neither of the two things next to it. A note ([LlmSessionNote]) is a
 * short fixed line handed back whole on every turn - memory that must not fall
 * out. A scratchpad is a file the agent chooses when to read: it is not put in
 * front of the model unless the model asks for it, so it can be a document
 * rather than a sentence. The session store ([LlmSessionStore]) is a key-value
 * map for tools to pass values between themselves; a scratchpad is text an
 * agent reads and edits by hand.
 *
 * ### Sharing with subagents
 *
 * A scratchpad marked shared is readable and writable by the sessions started
 * under the one that owns it - an agent that asks another agent can hand it a
 * document to add to. Bytes are counted against the owner either way, so a
 * subagent cannot grow a pad past the budget of the conversation it belongs to.
 */
@Entity
@Table(name = "session_scratchpad")
class SessionScratchpad(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    /** The session that owns it; it goes when the session does, by foreign key. */
    @Column(name = "session_id", nullable = false)
    val sessionId: Long,

    /** Its name within the session, which is how the agent addresses it - like a filename. Unique per session. */
    @Column(name = "name", nullable = false, length = NAME_LENGTH)
    val name: String,

    /** What it is for, in a line, so a list of them reads without opening each. */
    @Column(name = "description", length = DESCRIPTION_LENGTH)
    var description: String? = null,

    /** The document itself. */
    @Column(name = "content", nullable = false, columnDefinition = "text")
    var content: String = "",

    /** Whether the sessions started under this one may read and add to it. Issue #411. */
    @Column(name = "shared", nullable = false)
    var shared: Boolean = false,

    /**
     * What this pad holds, where it is not text: `image/png`, `application/pdf`.
     * Issue #490.
     *
     * Null is a text file, which is every pad there was before this. Where it is
     * set, [content] is base64 and three things follow: the read tool answers
     * with the type, the size and a key rather than the bytes, because handing a
     * model a megabyte of base64 spends the turn and teaches it nothing; the
     * editing tools refuse it, since there is no replacing a paragraph of a PNG;
     * and the session page draws it as a picture.
     *
     * The type rather than a boolean, because everything downstream wants it -
     * the archive names the file, the page picks the tag, an upload sets a
     * header - and a boolean would have each of them guessing from the name.
     */
    @Column(name = "content_type", length = 120)
    var contentType: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
) {
    /** Its size in bytes, which is what the budget is spent in. */
    val bytes: Int get() = content.toByteArray(Charsets.UTF_8).size

    companion object {
        const val NAME_LENGTH = 200
        const val DESCRIPTION_LENGTH = 500
    }
}

interface SessionScratchpadRepository : JpaRepository<SessionScratchpad, Long> {

    fun findBySessionIdOrderByNameAsc(sessionId: Long): List<SessionScratchpad>

    fun findBySessionIdAndName(sessionId: Long, name: String): SessionScratchpad?

    fun findBySessionIdInAndSharedTrueOrderByNameAsc(sessionIds: Collection<Long>): List<SessionScratchpad>

    /** Every pad these sessions hold, for the family's list. Issue #498. */
    fun findBySessionIdInOrderByNameAsc(sessionIds: Collection<Long>): List<SessionScratchpad>

    fun countBySessionId(sessionId: Long): Long

    /**
     * Removes everything nobody has touched since then, for the sweeper, and
     * answers how many. Issue #492.
     *
     * One statement rather than a read and a delete per row: the pads this
     * finds are the old ones, and the old ones are where the pictures are -
     * reading them in to delete them held every expired megabyte in memory at
     * once, for no better reason than to throw it away. Issue #616. Nothing
     * hangs off a pad for a cascade to miss.
     *
     * Its own transaction, because the timer's pass reaches the sweeper from
     * inside the same bean and so past its `@Transactional`.
     */
    @Modifying
    @Transactional
    @Query("delete from SessionScratchpad p where p.updatedAt < :cutoff")
    fun deleteUpdatedBefore(cutoff: OffsetDateTime): Int

    /**
     * The characters this session's own text pads already occupy, for the text
     * budget. Files are held to theirs instead - see [SessionScratchpadService.sweepFiles].
     * Issue #569: counting them here held a picture to the 1 MB meant for text.
     */
    @Query(
        """
        select coalesce(sum(length(p.content)), 0) from SessionScratchpad p
        where p.sessionId = :sessionId and p.contentType is null
        """,
    )
    fun charsHeldBy(sessionId: Long): Long
}

/** What an operation on a scratchpad answered: the pad, or why it could not. */
sealed interface ScratchpadResult {
    data class Ok(val pad: SessionScratchpad, val ownedHere: Boolean) : ScratchpadResult
    data class No(val why: String) : ScratchpadResult
}

/**
 * The scratchpads of one session, and the rules that bound them. Issue #411.
 *
 * The bounds live here rather than in the tool or the API because this is the
 * side that pays for them: a table read whole, a budget spent in bytes, a name
 * that has to stay a name. Both the model's tools and the orknux API go through
 * this, so the two cannot disagree about what a scratchpad may hold.
 */
@Service
class SessionScratchpadService(
    private val pads: SessionScratchpadRepository,
    private val family: SessionFamily,
    private val settings: InstallationSettings,
    /** The numbers this reads from Admin -> Settings. Issue #453. */
    private val tuning: Tuning = Tuning.DEFAULTS,
) {

    /**
     * Every pad in this conversation: its own and every other session's in the
     * family. Issue #498.
     *
     * The family and not a sharing flag. A subagent is not a separate piece of
     * work, it is this conversation asking somebody to do part of it, so the
     * files are the conversation's - and a flag meant an agent had to remember
     * to set it, a subagent's work landed where nobody looked, and the question
     * "did it save?" had two answers.
     *
     * Both directions: what the conversation made is there for the agents it
     * asks, and what they make is there for the conversation. A name this
     * session has of its own still wins, the way a local file shadows one
     * further up, so a subagent may keep a working copy under a name the
     * conversation is also using without either overwriting the other by
     * accident.
     */
    @Transactional(readOnly = true)
    fun list(sessionId: Long): List<SessionScratchpad> {
        val own = pads.findBySessionIdOrderByNameAsc(sessionId)
        val relatives = family.relativesOf(sessionId)
        val theirs = if (relatives.isEmpty()) emptyList() else
            pads.findBySessionIdInOrderByNameAsc(relatives)
                .filter { other -> own.none { it.name == other.name } }
        return (own + theirs).sortedBy { it.name }
    }

    /** The pad this name resolves to for this session, or null if there is none. */
    @Transactional(readOnly = true)
    fun find(sessionId: Long, name: String): SessionScratchpad? = resolve(sessionId, name)?.first

    /**
     * Makes a new pad. Refused if the name is taken here, malformed, or the
     * content would put the owner over the byte budget.
     */
    @Transactional
    fun create(
        sessionId: Long,
        name: String,
        description: String?,
        content: String,
        /** What it holds where it is not text; the content is then base64. Issue #490. */
        contentType: String? = null,
    ): ScratchpadResult {
        val clean = name.trim()
        nameProblem(clean)?.let { return ScratchpadResult.No(it) }
        if (pads.findBySessionIdAndName(sessionId, clean) != null) {
            return ScratchpadResult.No("This session already has a scratchpad named \"$clean\".")
        }
        val mostPads = tuning[Tunable.SCRATCHPADS_MOST]
        if (pads.countBySessionId(sessionId) >= mostPads) {
            return ScratchpadResult.No("This session already holds $mostPads scratchpads, which is as many as are kept.")
        }
        // Text against the text budget; a file answers to the file budget, by the sweep. Issue #569.
        if (contentType.isNullOrBlank()) {
            overBudget(sessionId, added = content.toByteArray(Charsets.UTF_8).size, replacing = 0)?.let {
                return ScratchpadResult.No(it)
            }
        }
        descriptionProblem(description)?.let { return ScratchpadResult.No(it) }
        val saved = pads.save(
            SessionScratchpad(
                sessionId = sessionId,
                name = clean,
                description = description?.trim(),
                content = content,
                contentType = contentType?.trim()?.ifEmpty { null },
            ),
        )
        return ScratchpadResult.Ok(saved, ownedHere = true)
    }

    /**
     * Replaces a pad's whole content - and, where [contentType] is given, what it
     * holds: a file of that type, the content its base64. A pad written as text
     * and written again as a file is the file from then on, or the type said the
     * second time was lost and the bytes were read as text.
     */
    @Transactional
    fun write(sessionId: Long, name: String, content: String, contentType: String? = null): ScratchpadResult =
        edit(sessionId, name, contentType?.trim()?.ifEmpty { null }) { content }

    /**
     * Adds to the end of a pad.
     *
     * Refused on a pad holding bytes: appending to base64 makes it neither the
     * old picture nor a new one, and the failure would be silent. Issue #490.
     */
    @Transactional
    fun append(sessionId: Long, name: String, text: String): ScratchpadResult {
        binaryProblem(sessionId, name, "added to")?.let { return it }
        // Appending to a pad not yet started starts it: a model that appends first, as models do, was refused.
        if (find(sessionId, name) == null) return create(sessionId, name, null, text)
        return edit(sessionId, name) { it + text }
    }

    /**
     * The files this session holds, oldest first, once they pass the budget.
     * Issue #491.
     *
     * Removed rather than refused. A picture is not a document an agent could
     * have written more briefly: it is what somebody asked for, and refusing to
     * keep it would leave the agent with nothing to send. What is safe to drop
     * is the oldest, which has already been sent, packed or forgotten, while the
     * one just written is the one in use.
     *
     * Text pads are never touched. They are small, they are the work itself,
     * and the character budget already holds them.
     *
     * Answers with the names it removed, so the tool that just wrote one can say
     * so - an agent that finds out later is one that packed an archive around a
     * file that is gone.
     */
    /** How much a session may keep in files, for a caller that must check before writing. */
    fun fileBudgetBytes(): Long = settings.scratchpadFileBudgetBytes()

    /** How much a session may keep in text pads. */
    fun textBudgetBytes(): Long = settings.scratchpadBudgetBytes().toLong()

    @Transactional
    fun sweepFiles(sessionId: Long): List<String> {
        val budget = settings.scratchpadFileBudgetBytes()
        val files = pads.findBySessionIdOrderByNameAsc(sessionId)
            .filter { it.contentType != null }
            .sortedBy { it.updatedAt }
        var held = files.sumOf { it.content.length.toLong() }
        if (held <= budget) return emptyList()

        val swept = mutableListOf<String>()
        for (pad in files) {
            if (held <= budget) break
            // Never the last one standing: a budget that removes the file just
            // written is a budget that makes the feature useless.
            if (pad === files.last()) break
            held -= pad.content.length.toLong()
            pads.delete(pad)
            swept += pad.name
        }
        return swept
    }

    /** Null where this pad is text, or a refusal naming what it holds. Issue #490. */
    private fun binaryProblem(sessionId: Long, name: String, doing: String): ScratchpadResult.No? {
        val held = find(sessionId, name) ?: return null
        val type = held.contentType ?: return null
        return ScratchpadResult.No(
            "\"${held.name}\" holds a $type, so it cannot be $doing. " +
                "Write the whole file again to replace it.",
        )
    }

    /**
     * Replaces one occurrence of a piece of text in a pad, the cheap way to
     * change a large document without resending it.
     */
    @Transactional
    fun replace(sessionId: Long, name: String, old: String, new: String): ScratchpadResult {
        if (old.isEmpty()) return ScratchpadResult.No("Say what text to replace.")
        // No such thing as replacing a paragraph of a PNG. Issue #490.
        binaryProblem(sessionId, name, "edited")?.let { return it }
        val found = resolve(sessionId, name) ?: return missing(name)
        val pad = found.first
        val at = pad.content.indexOf(old)
        if (at < 0) return ScratchpadResult.No("That text is not in \"$name\", so there is nothing to replace.")
        if (pad.content.indexOf(old, at + 1) >= 0) {
            return ScratchpadResult.No("That text is in \"$name\" more than once; give a longer piece that appears exactly once.")
        }
        return edit(sessionId, name) { it.replaceRange(at, at + old.length, new) }
    }

    /** Sets what a pad is for. */
    @Transactional
    fun describe(sessionId: Long, name: String, description: String?): ScratchpadResult {
        descriptionProblem(description)?.let { return ScratchpadResult.No(it) }
        val found = resolve(sessionId, name) ?: return missing(name)
        found.first.description = description?.trim()
        found.first.updatedAt = OffsetDateTime.now()
        return ScratchpadResult.Ok(pads.save(found.first), found.second)
    }

    /** Whether the sessions under the owner may read and add to this pad. */
    @Transactional
    fun share(sessionId: Long, name: String, shared: Boolean): ScratchpadResult {
        // Only the owner decides sharing - a session cannot re-share a pad it
        // only inherited.
        val own = pads.findBySessionIdAndName(sessionId, name)
            ?: return ScratchpadResult.No("This session has no scratchpad named \"$name\" of its own to share.")
        own.shared = shared
        own.updatedAt = OffsetDateTime.now()
        return ScratchpadResult.Ok(pads.save(own), ownedHere = true)
    }

    /** Removes a pad. Only the owner may. */
    @Transactional
    fun delete(sessionId: Long, name: String): ScratchpadResult {
        val own = pads.findBySessionIdAndName(sessionId, name)
            ?: return ScratchpadResult.No("This session has no scratchpad named \"$name\" of its own to delete.")
        pads.delete(own)
        return ScratchpadResult.Ok(own, ownedHere = true)
    }

    /**
     * Where a piece of text appears across this session's scratchpads: which
     * pad, and the line it is on, so an agent with several large pads finds a
     * fragment without reading each whole. Case-insensitive.
     */
    @Transactional(readOnly = true)
    fun search(sessionId: Long, query: String): List<ScratchpadHit> {
        val needle = query.trim()
        if (needle.isEmpty()) return emptyList()
        val hits = mutableListOf<ScratchpadHit>()
        list(sessionId).forEach { pad ->
            pad.content.lineSequence().forEachIndexed { index, line ->
                if (line.contains(needle, ignoreCase = true)) {
                    hits += ScratchpadHit(pad.name, index + 1, line.trim().take(HIT_LENGTH))
                    if (hits.size >= MOST_HITS) return hits
                }
            }
        }
        return hits
    }

    /**
     * Grep: a regular expression, one pad or all of them, with lines of context.
     * Issue #560 - what scratchpad_search runs, a phrase being a pattern escaped.
     *
     * A phrase was all it found; a model editing a page of HTML needs a pattern -
     * every `<img` with a src, every heading - and the lines around a hit, to
     * give scratchpad_replace an old text that is exactly once in the file.
     * Pads holding bytes are skipped: there are no lines in a PNG. Matched line
     * by line, so a pattern cannot run away across a whole document - but forty
     * characters of one line are enough for `(a|a?){60}b` never to finish, so
     * the whole search also runs against one clock (see [AuthoredRegex]) and
     * answers why it stopped when that runs out.
     *
     * @return the hits, or a sentence saying why the pattern cannot be read
     */
    fun grep(
        sessionId: Long,
        pattern: String,
        name: String?,
        ignoreCase: Boolean,
        context: Int,
    ): Result<List<ScratchpadGrepHit>> {
        val regex = runCatching {
            if (ignoreCase) Regex(pattern, RegexOption.IGNORE_CASE) else Regex(pattern)
        }.getOrElse { return Result.failure(IllegalArgumentException("that pattern is not a regular expression: ${it.message?.lineSequence()?.firstOrNull()}")) }
        val within = if (name.isNullOrBlank()) {
            list(sessionId)
        } else {
            listOf(find(sessionId, name) ?: return Result.failure(IllegalArgumentException("you have no scratchpad called \"$name\"")))
        }
        val around = context.coerceAtLeast(0)
        val hits = mutableListOf<ScratchpadGrepHit>()
        val seconds = tuning[Tunable.REGEX_MATCH_SECONDS]
        val deadline = AuthoredRegex.deadlineIn(seconds)
        within.filter { it.contentType == null }.forEach { pad ->
            val lines = pad.content.lines()
            var start = 0
            lines.forEachIndexed { index, line ->
                fun cut(from: Int, to: Int) = (from until to).map { lines[it].take(HIT_LENGTH) }
                fun hit(text: String, at: Int) = ScratchpadGrepHit(
                    name = pad.name,
                    line = index + 1,
                    text = text,
                    before = cut((index - around).coerceAtLeast(0), index),
                    after = cut(index + 1, (index + 1 + around).coerceAtMost(lines.size)),
                    at = at,
                )
                try {
                    val bounded = AuthoredRegex.bounded(line, deadline, seconds)
                    if (line.length <= HIT_LENGTH) {
                        regex.find(bounded)?.let { hits += hit(line, start + it.range.first) }
                    } else {
                        /*
                         * A long line is a hit per match, each with the text around
                         * it and where it is. A page fetched into a pad is one line of
                         * JSON, 160,000 characters long, and a hit carrying that
                         * line's first 200 characters, every time, told the model only
                         * that the word was somewhere in it - so it went to fetch the
                         * page again some other way. The offset is what
                         * scratchpad_read's from takes.
                         */
                        for (match in regex.findAll(bounded)) {
                            hits += hit(windowOf(line, match.range), start + match.range.first)
                            if (hits.size >= MOST_HITS) return Result.success(hits)
                        }
                    }
                } catch (slow: RegexTooSlowException) {
                    return Result.failure(IllegalArgumentException(slow.message))
                }
                if (hits.size >= MOST_HITS) return Result.success(hits)
                start += line.length
                // Past the line's own separator, whichever of the three ended it.
                if (pad.content.startsWith("\r\n", start)) start += 2 else if (start < pad.content.length) start += 1
            }
        }
        return Result.success(hits)
    }

    /** The text around a match on a long line, marked where it was cut. */
    private fun windowOf(line: String, match: IntRange): String {
        val from = (match.first - HIT_LEAD).coerceAtLeast(0)
        val to = (from + HIT_LENGTH).coerceAtLeast(match.last + 1).coerceAtMost(line.length)
        return (if (from > 0) "…" else "") + line.substring(from, to) + (if (to < line.length) "…" else "")
    }

    private fun edit(sessionId: Long, name: String, retype: String? = null, change: (String) -> String): ScratchpadResult {
        val found = resolve(sessionId, name) ?: return missing(name)
        val pad = found.first
        val next = change(pad.content)
        val added = next.toByteArray(Charsets.UTF_8).size
        val was = pad.content.toByteArray(Charsets.UTF_8).size
        if ((retype ?: pad.contentType) == null) {
            overBudget(pad.sessionId, added = added, replacing = was)?.let { return ScratchpadResult.No(it) }
        }
        retype?.let { pad.contentType = it }
        pad.content = next
        pad.updatedAt = OffsetDateTime.now()
        return ScratchpadResult.Ok(pads.save(pad), found.second)
    }

    /** The pad and whether this session owns it: its own first, then the family's. Issue #498. */
    private fun resolve(sessionId: Long, name: String): Pair<SessionScratchpad, Boolean>? {
        pads.findBySessionIdAndName(sessionId, name)?.let { return it to true }
        val relatives = family.relativesOf(sessionId)
        if (relatives.isEmpty()) return null
        return pads.findBySessionIdInOrderByNameAsc(relatives)
            .firstOrNull { it.name == name }
            ?.let { it to false }
    }

    /** Null if the added bytes fit the owner's budget, else why not. */
    private fun overBudget(ownerSession: Long, added: Int, replacing: Int): String? {
        val budget = settings.scratchpadBudgetBytes()
        val heldElsewhere = pads.charsHeldBy(ownerSession).toInt() - replacing
        val total = heldElsewhere + added
        return if (total > budget) {
            "That would put this session's scratchpads at ${total / 1024} KB, over the ${budget / 1024} KB a " +
                "session may keep. Shorten it, or delete a scratchpad you no longer need."
        } else {
            null
        }
    }

    private fun nameProblem(name: String): String? = when {
        name.isEmpty() -> "A scratchpad needs a name."
        name.length > SessionScratchpad.NAME_LENGTH -> "That name is too long; keep it under ${SessionScratchpad.NAME_LENGTH} characters."
        else -> null
    }

    private fun descriptionProblem(description: String?): String? =
        if ((description?.length ?: 0) > SessionScratchpad.DESCRIPTION_LENGTH) {
            "That description is too long; keep it under ${SessionScratchpad.DESCRIPTION_LENGTH} characters."
        } else {
            null
        }

    private fun missing(name: String): ScratchpadResult.No =
        ScratchpadResult.No("There is no scratchpad named \"$name\" in this session.")

    companion object {
        // How many one session keeps, so a table read whole stays a handful of
        // rows, is Tunable.SCRATCHPADS_MOST. Issue #453.

        /** The most hits a search answers with, so a common word does not return a book. */
        const val MOST_HITS = 50

        /** As much of a matching line as a hit carries. */
        const val HIT_LENGTH = 200

        /** How much of a long line before its match a hit shows. */
        const val HIT_LEAD = 80
    }
}

/** Where a search found its text: which pad, which line, and the line itself. */
data class ScratchpadHit(val name: String, val line: Int, val text: String)

/** One line a grep matched, with the lines around it. Issue #560. */
data class ScratchpadGrepHit(
    val name: String,
    val line: Int,
    val text: String,
    val before: List<String>,
    val after: List<String>,
    /** The character offset of the match in the whole pad, for scratchpad_read's from. */
    val at: Int = 0,
)
