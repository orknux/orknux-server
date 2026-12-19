package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.llm.SessionTranscriptCsvAPI
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A workspace's memories as a .zip: a folder per catalog and a Markdown file
 * per memory, its title, authors and dates in a front matter block above what
 * it says. Plain files, so the archive is read by anything that opens a zip
 * and a text file, and nothing of Orknux is needed to use it. `?format=csv`
 * gives one spreadsheet instead, a row per memory with its catalog in a column.
 *
 * `?catalog=` narrows it to one catalog. Without it, every catalog the caller
 * opens: the workspace's, and their own private one (Orknux Personal) - never
 * anybody else's, which the repository's workspace list leaves out.
 */
@RestController
class MemoryExportAPI(
    private val catalogs: MemoryCatalogRepository,
    private val memories: MemoryRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val imports: MemoryImport,
) {

    /**
     * The other way: a .zip or .csv in the export's shape brought into one
     * catalog, made if there is none. `prune` deletes what the file does not
     * hold. Answers the counts, or why nothing was written.
     */
    @PostMapping("/api/workspaces/{workspaceId}/memories/import")
    fun import(
        @PathVariable workspaceId: Long,
        @RequestParam("file") file: MultipartFile,
        @RequestParam(required = false) catalog: String?,
        @RequestParam(required = false, defaultValue = "false") prune: Boolean,
    ): ResponseEntity<Map<String, Any>> {
        access.requireVisible(workspaceId)
        val me = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name else null
        me ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("error" to "Sign in to import memories."))
        val named = catalog?.trim()?.takeIf { it.isNotEmpty() }
            // A file of one catalog with no name of its own inside - a hand-written CSV - is named after the file.
            ?: file.originalFilename?.substringAfterLast('/')?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() }?.let { fallback ->
                runCatching { MemoryImport.read(file.bytes) }.getOrNull()?.keys?.singleOrNull()?.let { it ?: fallback }
            }
        return try {
            val done = imports.import(workspaceId, named, file.bytes, prune, me)
            ResponseEntity.ok(mapOf("catalog" to done.catalog, "created" to done.created, "updated" to done.updated, "unchanged" to done.unchanged, "removed" to done.removed))
        } catch (refused: MemoryImportRefusedException) {
            ResponseEntity.badRequest().body(mapOf("error" to "Nothing was imported: ${refused.message}."))
        }
    }

    @GetMapping("/api/workspaces/{workspaceId}/memories/export")
    fun export(
        @PathVariable workspaceId: Long,
        @RequestParam(required = false) catalog: Long?,
        @RequestParam(required = false) format: String?,
    ): ResponseEntity<ByteArray> {
        val csv = when (format?.lowercase()) {
            null, "", "zip" -> false
            "csv" -> true
            else -> return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN)
                .body("Memories export as zip or csv, not $format.".toByteArray())
        }
        val workspace = access.requireVisible(workspaceId)
        val me = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name else null
        val chosen = if (catalog != null) {
            val one = catalogs.findByIdOrNull(catalog)
                ?.takeIf { it.workspaceId == workspaceId && (it.ownerUserId == null || it.ownerUserId == me) }
                ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_PLAIN)
                    .body("No memory catalog $catalog in this workspace.".toByteArray())
            listOf(one)
        } else {
            catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId) +
                listOfNotNull(me?.let { catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, it) })
        }
        val held = chosen.associateWith { memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(requireNotNull(it.id))).sortedBy { m -> m.title.lowercase() } }
        val bytes = if (csv) csv(held) else zip(held)
        val count = held.values.sumOf { it.size }
        audit.record(
            workspaceId,
            WorkspaceAuditCategory.MEMORY,
            if (catalog != null) {
                val one = chosen.single()
                // A private catalog's name says whose it is and nothing more, but its memories are nobody else's business.
                "Memory catalog ${if (one.ownerUserId != null) "(private)" else one.name} exported as ${if (csv) "CSV" else "a zip"}: $count ${plural(count)}"
            } else {
                "Memories exported as ${if (csv) "CSV" else "a zip"}: $count ${plural(count)} from ${chosen.size} ${if (chosen.size == 1) "catalog" else "catalogs"}"
            },
        )
        val name = if (catalog != null) chosen.single().name else "${workspace.name} memories"
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(if (csv) "text/csv;charset=UTF-8" else "application/zip"))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(fileName(name) + if (csv) ".csv" else ".zip", StandardCharsets.UTF_8).build().toString(),
            )
            .header("X-Content-Type-Options", "nosniff")
            .body(bytes)
    }

    private fun plural(count: Int) = if (count == 1) "memory" else "memories"

    companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

        /** The archive: `Catalog/Title.md`, a name met twice in one folder numbered rather than overwritten. */
        fun zip(held: Map<MemoryCatalog, List<Memory>>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                val folders = mutableSetOf<String>()
                for ((catalog, inside) in held) {
                    val folder = unique(fileName(catalog.name).ifEmpty { "catalog" }, folders)
                    zip.putNextEntry(ZipEntry("$folder/"))
                    zip.closeEntry()
                    val files = mutableSetOf<String>()
                    for (memory in inside) {
                        val file = unique(fileName(memory.title).ifEmpty { "memory" }, files)
                        zip.putNextEntry(ZipEntry("$folder/$file.md").apply { time = memory.lastModifiedAt.toInstant().toEpochMilli() })
                        zip.write(markdown(catalog, memory).toByteArray(StandardCharsets.UTF_8))
                        zip.closeEntry()
                    }
                }
            }
            return out.toByteArray()
        }

        val CSV_HEADER = listOf("catalog", "title", "content", "created", "created_by", "modified", "modified_by")

        /**
         * One sheet, a row per memory: the transcript export's quoting and its
         * guard against a cell a spreadsheet would run as a formula, and a
         * byte-order mark so it opens as UTF-8.
         */
        fun csv(held: Map<MemoryCatalog, List<Memory>>): ByteArray {
            val out = StringBuilder("\uFEFF")
            SessionTranscriptCsvAPI.row(out, CSV_HEADER)
            for ((catalog, inside) in held) {
                for (memory in inside) {
                    SessionTranscriptCsvAPI.row(
                        out,
                        listOf(
                            catalog.name, memory.title, memory.content,
                            memory.createdAt.format(STAMP), memory.createdBy,
                            memory.lastModifiedAt.format(STAMP), memory.lastModifiedBy,
                        ),
                    )
                }
            }
            return out.toString().toByteArray(StandardCharsets.UTF_8)
        }

        /** A memory as a file: front matter, then its content as it was written. */
        fun markdown(catalog: MemoryCatalog, memory: Memory): String = buildString {
            append("---\n")
            append("title: ").append(quoted(memory.title)).append('\n')
            append("catalog: ").append(quoted(catalog.name)).append('\n')
            append("created: ").append(memory.createdAt.format(STAMP)).append('\n')
            append("created_by: ").append(quoted(memory.createdBy)).append('\n')
            append("modified: ").append(memory.lastModifiedAt.format(STAMP)).append('\n')
            append("modified_by: ").append(quoted(memory.lastModifiedBy)).append('\n')
            append("---\n\n")
            append(memory.content)
            if (!memory.content.endsWith('\n')) append('\n')
        }

        /** A YAML double-quoted string: what a title holds - a colon, a quote - cannot end it early. */
        private fun quoted(text: String): String =
            "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "") + "\""

        /** A name a file system takes, with what it cannot hold made plain. */
        fun fileName(name: String): String =
            name.trim().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "-").trim('-', ' ', '.').take(120)

        /** [base], or "base (2)", "base (3)" where a name met before in [taken] - compared without case, as a file system on Windows or macOS would. */
        fun unique(base: String, taken: MutableSet<String>): String {
            var name = base
            var n = 2
            while (!taken.add(name.lowercase())) name = "$base ($n)".also { n++ }
            return name
        }
    }
}
