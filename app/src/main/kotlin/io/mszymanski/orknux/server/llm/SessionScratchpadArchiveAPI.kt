package io.mszymanski.orknux.server.llm

import io.mszymanski.orknux.server.memory.MemoryExportAPI
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A session's scratchpads as one .zip, beside the transcript's CSV: the
 * working files its agents kept, as files anybody can open.
 *
 * The pads the session page lists, which are the ones its agents see - its own
 * and those of the sessions in its family (see [SessionScratchpadService.list]),
 * a name of its own shadowing a relative's. A pad's folders stay folders
 * ("BOS/session-1719.md"); a picture or a PDF goes in as its bytes, not as the
 * base64 it is kept in. Built in memory: what a session may hold is already
 * bounded by the scratchpad budgets on Admin -> Settings, so the archive is too.
 *
 * Who may download it is who may read the session, as for the transcript.
 *
 * What goes in can be chosen, as the page's dialog does: `name` (repeated)
 * keeps only those pads, `own=true` only the session's own and none of its
 * relatives', and `flat=true` drops the folders, a name met twice numbered.
 * None of them given is every pad, folders kept, as it always was. A POST
 * takes the same as form fields, for a choice too long for an address.
 *
 * The session page's one Export: `transcript=true` puts the transcript in
 * too, as `transcript.csv` at the top, narrowed by the same `search` and
 * `kinds` the CSV download takes - and the pads then go under `scratchpads/`,
 * so the two never share a folder. `pads=false` leaves the pads out, for a
 * transcript alone in a zip. At `/api/sessions/{id}/export.zip` as well.
 */
@RestController
class SessionScratchpadArchiveAPI(
    private val scratchpads: SessionScratchpadService,
    private val visibility: SessionVisibility,
    private val transcripts: SessionTranscriptCsvAPI,
) {

    @RequestMapping(value = ["/api/sessions/{id}/scratchpads.zip", "/api/sessions/{id}/export.zip"], method = [RequestMethod.GET, RequestMethod.POST])
    @Transactional(readOnly = true)
    fun download(
        @PathVariable id: Long,
        @RequestParam(name = "name", required = false) names: List<String>? = null,
        @RequestParam(required = false, defaultValue = "false") flat: Boolean = false,
        @RequestParam(required = false, defaultValue = "false") own: Boolean = false,
        @RequestParam(required = false, defaultValue = "false") transcript: Boolean = false,
        @RequestParam(required = false, defaultValue = "true") pads: Boolean = true,
        @RequestParam(required = false) search: String? = null,
        @RequestParam(required = false) kinds: List<LlmSessionEventKind>? = null,
    ): ResponseEntity<ByteArray> {
        // Somebody else's chat is a session that is not there, as one in an unseen workspace is.
        val session = visibility.readable(id)
            ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_PLAIN)
                .body("No session $id.".toByteArray(StandardCharsets.UTF_8))
        val all = if (pads) scratchpads.list(id) else emptyList()
        if (all.isEmpty() && pads && !transcript) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_PLAIN)
                .body("This session has no scratchpads.".toByteArray(StandardCharsets.UTF_8))
        }
        val asked = names?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()?.takeIf { it.isNotEmpty() }
        // A name asked for that is not there is passed over; only asking for nothing that is there is refused.
        val held = all
            .filter { !own || it.sessionId == id }
            .filter { asked == null || it.name in asked }
        if (held.isEmpty() && !transcript) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_PLAIN)
                .body("None of the scratchpads asked for are in this session.".toByteArray(StandardCharsets.UTF_8))
        }
        val name = SessionTranscriptCsvAPI.fileName(listOfNotNull(session.keyPrefix, session.sessionKey).joinToString(":"))
            .removeSuffix(".csv") + if (transcript) "-export.zip" else "-scratchpads.zip"
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("application/zip"))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
            .header("X-Content-Type-Options", "nosniff")
            .body(zip(held, flat, transcript = if (transcript) transcripts.csv(id, search, kinds) else null))
    }

    companion object {
        /** Where the transcript sits in a session's export. */
        const val TRANSCRIPT = "transcript.csv"

        /** The archive: each pad at its own path, made safe, a path met twice numbered rather than overwritten. */
        fun zip(held: List<SessionScratchpad>, flat: Boolean = false, transcript: String? = null): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                val taken = mutableSetOf<String>()
                // With the transcript beside them, the pads go under a folder of their own so neither shadows the other.
                val under = if (transcript != null) "scratchpads/" else ""
                if (transcript != null) {
                    taken += TRANSCRIPT.lowercase()
                    zip.putNextEntry(ZipEntry(TRANSCRIPT))
                    zip.write(transcript.toByteArray(StandardCharsets.UTF_8))
                    zip.closeEntry()
                }
                for (pad in held) {
                    val path = numbered(under + pathOf(pad.name).let { if (flat) flatOf(it) else it }, taken)
                    zip.putNextEntry(ZipEntry(path).apply { time = pad.updatedAt.toInstant().toEpochMilli() })
                    zip.write(bytesOf(pad))
                    zip.closeEntry()
                }
            }
            return out.toByteArray()
        }

        /** [path], or where it is taken already "name (2).ext" - numbered before the extension, so the file still opens as what it is. */
        fun numbered(path: String, taken: MutableSet<String>): String {
            val folder = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            val file = path.substringAfterLast('/')
            val dot = file.lastIndexOf('.').takeIf { it > 0 }
            val stem = if (dot == null) file else file.substring(0, dot)
            val ext = if (dot == null) "" else file.substring(dot)
            var name = path
            var n = 2
            while (!taken.add(name.lowercase())) name = "$folder$stem ($n)$ext".also { n++ }
            return name
        }

        /** A path's last part alone: what is left of a name when its folders are dropped. */
        fun flatOf(path: String): String = path.substringAfterLast('/')

        /** A binary pad's bytes, decoded from the base64 it is kept in; a text pad's UTF-8. */
        fun bytesOf(pad: SessionScratchpad): ByteArray =
            if (pad.contentType != null) {
                runCatching { Base64.getMimeDecoder().decode(pad.content) }.getOrElse { pad.content.toByteArray(StandardCharsets.UTF_8) }
            } else {
                pad.content.toByteArray(StandardCharsets.UTF_8)
            }

        /**
         * A pad's name as a path inside the archive: its folders kept, each part
         * a name a file system takes, and nothing that climbs out of the archive
         * - no "..", no leading slash, no drive.
         */
        fun pathOf(name: String): String {
            val parts = name.replace('\\', '/').split('/')
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != "." && it != ".." }
                .map { MemoryExportAPI.fileName(it) }
                .filter { it.isNotEmpty() }
            return parts.joinToString("/").ifEmpty { "scratchpad" }
        }
    }
}
