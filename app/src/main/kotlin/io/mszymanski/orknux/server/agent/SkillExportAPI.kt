package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.llm.SessionTranscriptCsvAPI
import io.mszymanski.orknux.server.memory.MemoryExportAPI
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A workspace's skills as a file, and a file as skills: Memory's export and
 * import, for the other catalogued thing.
 *
 * The export is a .zip with a folder per catalog and a Markdown file per skill,
 * called by the skill's id and holding its page exactly as it is written - the
 * header a skill opens with already says its name and description, so nothing
 * is added above it and the file is the skill. `?format=csv` gives one sheet
 * instead, a row per skill, with the columns the page does not hold. `?catalog=`
 * narrows either to one catalog.
 *
 * The import takes what the export writes, and Claude's skills; see
 * [SkillFiles] for the shapes and [SkillImport] for the rules. It is asked
 * twice on purpose: `/preview` answers what would happen and writes nothing,
 * and the import itself answers what did.
 */
@RestController
class SkillExportAPI(
    private val catalogs: SkillCatalogRepository,
    private val skills: AgentSkillRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val imports: SkillImport,
) {

    /** What importing the file would do, skill by skill. Nothing is written. */
    @PostMapping("/api/workspaces/{workspaceId}/skills/import/preview")
    fun preview(
        @PathVariable workspaceId: Long,
        @RequestParam("file") file: MultipartFile,
        @RequestParam(required = false) catalog: String?,
    ): ResponseEntity<Any> {
        access.requireVisible(workspaceId)
        person() ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("error" to "Sign in to import skills."))
        return try {
            ResponseEntity.ok(imports.plan(workspaceId, catalog, file.originalFilename, file.bytes))
        } catch (refused: SkillImportRefusedException) {
            ResponseEntity.badRequest().body(mapOf("error" to "Nothing can be imported: ${refused.message}."))
        }
    }

    /**
     * Imports the file: the same plan the preview answered, made again and
     * then written. One skill that cannot be imported means none is.
     */
    @PostMapping("/api/workspaces/{workspaceId}/skills/import")
    fun import(
        @PathVariable workspaceId: Long,
        @RequestParam("file") file: MultipartFile,
        @RequestParam(required = false) catalog: String?,
    ): ResponseEntity<Any> {
        access.requireVisible(workspaceId)
        val me = person() ?: return ResponseEntity.status(HttpStatus.FORBIDDEN).body(mapOf("error" to "Sign in to import skills."))
        return try {
            ResponseEntity.ok(imports.import(workspaceId, catalog, file.originalFilename, file.bytes, me))
        } catch (refused: SkillImportRefusedException) {
            ResponseEntity.badRequest().body(mapOf("error" to "Nothing was imported: ${refused.message}."))
        }
    }

    @GetMapping("/api/workspaces/{workspaceId}/skills/export")
    fun export(
        @PathVariable workspaceId: Long,
        @RequestParam(required = false) catalog: Long?,
        @RequestParam(required = false) format: String?,
    ): ResponseEntity<ByteArray> {
        val csv = when (format?.lowercase()) {
            null, "", "zip" -> false
            "csv" -> true
            else -> return ResponseEntity.status(HttpStatus.BAD_REQUEST).contentType(MediaType.TEXT_PLAIN)
                .body("Skills export as zip or csv, not $format.".toByteArray())
        }
        val workspace = access.requireVisible(workspaceId)
        val chosen = if (catalog != null) {
            val one = catalogs.findByIdOrNull(catalog)?.takeIf { it.workspaceId == workspaceId }
                ?: return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_PLAIN)
                    .body("No skill catalog $catalog in this workspace.".toByteArray())
            listOf(one)
        } else {
            catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId)
        }
        val held = chosen.associateWith { skills.findByCatalogId(requireNotNull(it.id)).sortedBy { skill -> skill.key.lowercase() } }
        val bytes = if (csv) csv(held) else zip(held)
        val count = held.values.sumOf { it.size }
        val counted = "$count ${if (count == 1) "skill" else "skills"}"
        audit.record(
            workspaceId,
            WorkspaceAuditCategory.AGENT,
            if (catalog != null) {
                "Skill catalog ${chosen.single().name} exported as ${if (csv) "CSV" else "a zip"}: $counted"
            } else {
                "Skills exported as ${if (csv) "CSV" else "a zip"}: $counted from ${chosen.size} ${if (chosen.size == 1) "catalog" else "catalogs"}"
            },
        )
        val name = if (catalog != null) chosen.single().name else "${workspace.name} skills"
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType(if (csv) "text/csv;charset=UTF-8" else "application/zip"))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(MemoryExportAPI.fileName(name) + if (csv) ".csv" else ".zip", StandardCharsets.UTF_8).build().toString(),
            )
            .header("X-Content-Type-Options", "nosniff")
            .body(bytes)
    }

    private fun person(): String? = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name else null

    companion object {
        private val STAMP: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

        /**
         * The archive: `Catalog/skill-id.md`, each file a skill's page as it is
         * written. Named by the id rather than the name because the id is what
         * an import finds the skill by again, and it is already a file name.
         */
        fun zip(held: Map<SkillCatalog, List<AgentSkill>>): ByteArray {
            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                val folders = mutableSetOf<String>()
                for ((catalog, inside) in held) {
                    val folder = MemoryExportAPI.unique(MemoryExportAPI.fileName(catalog.name).ifEmpty { "catalog" }, folders)
                    zip.putNextEntry(ZipEntry("$folder/"))
                    zip.closeEntry()
                    val files = mutableSetOf<String>()
                    for (skill in inside) {
                        val file = MemoryExportAPI.unique(MemoryExportAPI.fileName(skill.key).ifEmpty { "skill" }, files)
                        zip.putNextEntry(ZipEntry("$folder/$file.md").apply { time = skill.lastModifiedAt.toInstant().toEpochMilli() })
                        zip.write(skill.content.toByteArray(StandardCharsets.UTF_8))
                        if (!skill.content.endsWith('\n')) zip.write('\n'.code)
                        zip.closeEntry()
                    }
                }
            }
            return out.toByteArray()
        }

        val CSV_HEADER = listOf("catalog", "key", "name", "description", "enabled", "content", "modified", "modified_by")

        /** One sheet, a row per skill, quoted and guarded as the memory export's is. */
        fun csv(held: Map<SkillCatalog, List<AgentSkill>>): ByteArray {
            val out = StringBuilder("\uFEFF")
            SessionTranscriptCsvAPI.row(out, CSV_HEADER)
            for ((catalog, inside) in held) {
                for (skill in inside) {
                    SessionTranscriptCsvAPI.row(
                        out,
                        listOf(
                            catalog.name, skill.key, skill.name, skill.description.orEmpty(), skill.enabled.toString(),
                            skill.content, skill.lastModifiedAt.format(STAMP), skill.lastModifiedBy,
                        ),
                    )
                }
            }
            return out.toString().toByteArray(StandardCharsets.UTF_8)
        }
    }
}
