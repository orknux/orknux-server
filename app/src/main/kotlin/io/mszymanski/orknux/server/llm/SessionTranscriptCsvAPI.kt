package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A session's transcript as a CSV file: every line, oldest first, narrowed by
 * the same search and kinds the session page filters with.
 *
 * Whole rather than a page: the page shows twenty lines at a time, and a file
 * of the twenty on screen is not the session. Read in pages of [CHUNK] so a
 * fortnight's conversation is not one query's worth of entities at once.
 *
 * A session the caller may not see is answered as one that is not there.
 *
 * The same lines are also answered as readable text, for the export dialog's
 * Copy to clipboard (`transcript.txt`). Both read [lines], so what is narrowed,
 * ordered and concealed is decided once and the two cannot disagree.
 */
@RestController
class SessionTranscriptCsvAPI(
    private val events: LlmSessionEventRepository,
    private val visibility: SessionVisibility,
    private val access: WorkspaceAccess,
    private val mapper: tools.jackson.databind.ObjectMapper,
    private val tuning: Tuning,
) {

    @GetMapping("/api/sessions/{id}/transcript.csv")
    @Transactional(readOnly = true)
    fun download(
        @PathVariable id: Long,
        @RequestParam(required = false) search: String?,
        @RequestParam(required = false) kinds: List<LlmSessionEventKind>?,
    ): ResponseEntity<ByteArray> {
        // Somebody else's chat is a session that is not there, as one in an unseen workspace is.
        val session = visibility.readable(id)
            ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).build()
        val csv = csv(id, search, kinds)

        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(fileName(listOfNotNull(session.keyPrefix, session.sessionKey).joinToString(":")), StandardCharsets.UTF_8).build().toString(),
            )
            .header("X-Content-Type-Options", "nosniff")
            .body(csv.toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * The transcript as text to paste: one block per line, oldest first, as
     * the page reads it - `[21:15:12] Builder: Found it`, a call's arguments
     * and then what it gave back, thinking with how long it went on for.
     * Narrowed by the same [search] and [kinds] as the CSV, from the same
     * [lines], so the same lines are concealed.
     *
     * The clock is read in [zone] - the browser's, an IANA name - so the times
     * are the ones the page showed; an unknown zone is the server's. A day is
     * said on a line of its own where it starts.
     *
     * Every line is kept. What makes a transcript huge is a tool's answer - a
     * file dump, a listing of thousands of short names, which the recorder's
     * per-value trim does not shorten - so a tool's arguments or answer past
     * [Tunable.SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS] is shortened here,
     * saying how much was left out. Only past
     * [Tunable.SESSION_TRANSCRIPT_COPY_CHARACTERS], a last resort set far
     * above what that leaves, does the copy stop at a whole line, the last
     * line saying how many were left out and `X-Transcript-Lines-Left-Out`
     * saying it to the dialog, which warns rather than saying only "Copied".
     */
    @GetMapping("/api/sessions/{id}/transcript.txt")
    @Transactional(readOnly = true)
    fun text(
        @PathVariable id: Long,
        @RequestParam(required = false) search: String?,
        @RequestParam(required = false) kinds: List<LlmSessionEventKind>?,
        @RequestParam(required = false) zone: String? = null,
    ): ResponseEntity<String> {
        visibility.readable(id) ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).build()
        val clock = zone?.let { runCatching { ZoneId.of(it.trim()) }.getOrNull() } ?: ZoneId.systemDefault()
        val most = tuning[Tunable.SESSION_TRANSCRIPT_COPY_CHARACTERS]
        val field = tuning[Tunable.SESSION_TRANSCRIPT_COPY_FIELD_CHARACTERS]
        val out = StringBuilder()
        var day: String? = null
        var taken = 0
        var left = 0
        var shortenedFields = 0
        for (line in lines(id, search, kinds)) {
            if (left > 0) {
                left++
                continue
            }
            val local = line.at.atZoneSameInstant(clock)
            val today = local.format(DateTimeFormatter.ISO_LOCAL_DATE)
            val block = StringBuilder()
            if (today != day) block.append(if (day == null) "" else "\n").append("— ").append(today).append(" —\n")
            val cut = block(block, line, local.format(CLOCK), field)
            // The first line goes in whatever its size, cut; after it, a line that does not fit is where the copy stops.
            if (out.length + block.length > most) {
                if (taken == 0) {
                    out.append(block, 0, most).append("…\n")
                    taken++
                    day = today
                } else {
                    left++
                }
                continue
            }
            out.append(block)
            day = today
            taken++
            shortenedFields += cut
        }
        if (left > 0) out.append("\n[… ").append(left).append(if (left == 1) " more line" else " more lines").append(" not copied: download the transcript for all of it]\n")
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/plain;charset=UTF-8"))
            .header("X-Content-Type-Options", "nosniff")
            .header(LEFT_OUT, left.toString())
            .header(SHORTENED, shortenedFields.toString())
            .body(out.toString())
    }

    /**
     * The transcript's text, narrowed by [search] and [kinds] as the page is:
     * what this download answers, and what the session's .zip export puts in
     * as `transcript.csv`. The caller has checked the session may be read.
     */
    fun csv(id: Long, search: String?, kinds: List<LlmSessionEventKind>?): String {
        val csv = StringBuilder()
        // A byte-order mark, so a spreadsheet opens the file as UTF-8 rather than guessing a code page.
        csv.append('\uFEFF')
        row(csv, HEADER)
        lines(id, search, kinds).forEach { line ->
            row(
                csv,
                listOf(
                    line.at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                    line.kind.name,
                    line.actor,
                    line.content,
                    line.result.orEmpty(),
                    line.millis?.toString().orEmpty(),
                ),
            )
        }
        return csv.toString()
    }

    /**
     * Every line of the transcript a file of it holds, oldest first, narrowed
     * by [search] and [kinds] as the page is and concealed as the page
     * conceals: the flag calls, and the flag tools in an agent's setup, for
     * anybody who does not administer the installation. See ConcealedTools.
     * Read in pages of [CHUNK], lazily, so it is consumed inside the caller's
     * transaction.
     */
    fun lines(id: Long, search: String?, kinds: List<LlmSessionEventKind>?): Sequence<TranscriptLine> = sequence {
        val wanted = search?.trim().orEmpty()
        val reveal = access.isAdmin()
        val hidden = io.mszymanski.orknux.server.flag.ConcealedTools.hiddenFrom(reveal)
        val hiddenRows = io.mszymanski.orknux.server.flag.ConcealedTools.hiddenRows(reveal, id, events)
        val sorted = Sort.by(Sort.Order.asc("at"), Sort.Order.asc("id"))
        var page = 0
        do {
            val asked = PageRequest.of(page++, CHUNK, sorted)
            val found = if (kinds.isNullOrEmpty()) events.search(id, wanted, hidden, hiddenRows, asked) else events.searchByKinds(id, kinds, wanted, hidden, hiddenRows, asked)
            found.content.forEach { event ->
                yield(
                    TranscriptLine(
                        at = event.at,
                        kind = event.kind,
                        actor = event.actor,
                        // A snapshot of the agent's setup, less the flag tools for whoever may not see them.
                        content = event.content.orEmpty().let {
                            if (event.kind == LlmSessionEventKind.AGENT_DETAILS && !reveal) {
                                io.mszymanski.orknux.server.flag.ConcealedTools.scrubDetails(it, mapper)
                            } else {
                                it
                            }
                        },
                        result = event.result,
                        millis = event.millis,
                    ),
                )
            }
        } while (found.hasNext())
    }

    /** One line of the transcript as both files hold it: concealed already. */
    data class TranscriptLine(
        val at: OffsetDateTime,
        val kind: LlmSessionEventKind,
        val actor: String,
        val content: String,
        val result: String?,
        val millis: Long?,
    )

    /**
     * One line as text to read: its time and who, then what was said, a call's
     * answer under it. Answers how many of the call's two fields were shortened.
     */
    private fun block(into: StringBuilder, line: TranscriptLine, time: String, field: Int): Int {
        var cut = 0
        val label = when (line.kind) {
            LlmSessionEventKind.USER, LlmSessionEventKind.AGENT -> null
            LlmSessionEventKind.TOOL -> "tool"
            LlmSessionEventKind.THINKING -> if (line.millis == null) "still thinking" else "thought for ${seconds(line.millis)}"
            // A note, the system, an agent's setup, a summary: said by its kind's name, so a kind added later reads too.
            else -> line.kind.name.lowercase().replace('_', ' ')
        }
        into.append('[').append(time).append("] ").append(line.actor)
        if (label != null) into.append(" (").append(label).append(')')
        into.append(':')
        val said = if (line.kind == LlmSessionEventKind.TOOL) pretty(line.content).also { if (it.length > field) cut++ }.let { shortened(it, field) } else line.content
        indented(into, said)
        if (line.kind == LlmSessionEventKind.TOOL && !line.result.isNullOrBlank()) {
            if (line.result.length > field) cut++
            into.append("  → ")
            indented(into, shortened(line.result, field), first = false)
        }
        return cut
    }

    /** A call's arguments laid out as the page lays them out; what is not JSON as it is. */
    private fun pretty(raw: String): String {
        val trimmed = raw.trimStart()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return raw
        return runCatching { mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(raw)) }.getOrDefault(raw)
    }

    companion object {
        val HEADER = listOf("at", "kind", "actor", "content", "result", "millis")

        /** Lines read per query while the file is written. */
        const val CHUNK = 500

        /** How many lines the text left out at its cap, for the dialog to warn with. */
        const val LEFT_OUT = "X-Transcript-Lines-Left-Out"

        /** How many tool arguments and answers the text shortened, for the dialog to say. */
        const val SHORTENED = "X-Transcript-Fields-Shortened"

        private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

        /**
         * [text] after a block's head: on the same line where it is one line,
         * otherwise under it, each line indented so where a block ends is seen.
         */
        private fun indented(into: StringBuilder, text: String, first: Boolean = true) {
            val lines = text.trimEnd().lines()
            if (lines.size == 1 && first) {
                into.append(' ').append(lines[0]).append('\n')
                return
            }
            if (first) into.append('\n')
            lines.forEachIndexed { at, line ->
                if (at > 0 || first) into.append("    ")
                into.append(line).append('\n')
            }
        }

        /** [text] cut to [most] characters, saying how many more there were: a tool's answer in the copy. */
        fun shortened(text: String, most: Int): String =
            if (text.length <= most) text else text.take(most).trimEnd() + "… [${text.length - most} more characters]"

        /** "3.2 s", as long as the reasoning went on. */
        private fun seconds(millis: Long): String =
            if (millis < 10_000) "%.1f s".format(java.util.Locale.ROOT, millis / 1000.0) else "${millis / 1000} s"

        /** One record, every field quoted, so a comma or a line break inside a message stays inside its cell. */
        fun row(into: StringBuilder, fields: List<String>) {
            fields.joinTo(into, ",", postfix = "\r\n") { "\"" + guarded(it).replace("\"", "\"\"") + "\"" }
        }

        /*
         * What a model wrote is opened in a spreadsheet, which runs a cell that
         * starts like a formula. A leading apostrophe makes it text; the
         * transcript on the page is unchanged.
         */
        private fun guarded(value: String): String =
            if (value.isNotEmpty() && value[0] in "=+-@\t\r") "'$value" else value

        /** A name a file system takes: the session's key, with what it cannot hold made plain. */
        fun fileName(key: String): String {
            val plain = key.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "-").trim('-', ' ', '.').take(120)
            return "session-" + plain.ifEmpty { "transcript" } + ".csv"
        }
    }
}
