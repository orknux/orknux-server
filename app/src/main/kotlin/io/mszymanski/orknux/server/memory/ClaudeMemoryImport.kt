package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

data class ClaudeMemoryImportResult(val catalog: String, val imported: Int, val skipped: Int)

/** Writes exactly the selected text as data; no model or interpreter is involved. */
@Service
class ClaudeMemoryImport(
    private val catalogs: MemoryCatalogRepository,
    private val memories: MemoryRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {
    @Transactional
    fun import(catalogId: Long, entries: List<ClaudeMemoryEntry>, workspaceId: Long? = null): ClaudeMemoryImportResult {
        val person = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name else null
        val target = catalogs.findByIdOrNull(catalogId)?.takeIf {
            (workspaceId == null || it.workspaceId == workspaceId) && access.canSee(it.workspaceId) &&
                (it.ownerUserId == null || (person != null && it.ownerUserId == person))
        } ?: throw MemoryCatalogNotFoundException(catalogId)
        if (entries.isEmpty()) throw ClaudeMemoryRefusedException("Select at least one memory to import.")
        if (entries.size > ClaudeMemoryParser.MAX_ENTRIES || entries.sumOf { it.content.length.toLong() } > ClaudeMemoryParser.MAX_TEXT)
            throw ClaudeMemoryRefusedException("The selected memories are too large to import.")
        entries.forEachIndexed { index, entry ->
            if (entry.title.isBlank() || entry.title.length > MemoryImport.TITLE_MAX || entry.content.isBlank())
                throw ClaudeMemoryRefusedException("Memory ${index + 1} needs a title of at most 200 characters and non-empty text.")
        }
        val existing = memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(catalogId))
        val texts = existing.map { it.content }.toMutableSet()
        val titles = existing.map { it.title }.toMutableSet()
        val now = OffsetDateTime.now()
        val who = person ?: "system"
        var imported = 0
        var skipped = 0
        entries.forEach { entry ->
            if (!texts.add(entry.content)) { skipped++; return@forEach }
            val base = entry.title.trim()
            var title = base
            var suffix = 2
            while (!titles.add(title)) {
                val ending = " (${suffix++})"
                title = base.take(MemoryImport.TITLE_MAX - ending.length) + ending
            }
            memories.save(Memory(catalogId = catalogId, title = title, content = entry.content, createdAt = now, createdBy = who, lastModifiedAt = now, lastModifiedBy = who))
            imported++
        }
        val shown = if (target.ownerUserId != null) "(private)" else target.name
        audit.record(target.workspaceId, WorkspaceAuditCategory.MEMORY, "$imported ${if (imported == 1) "memory" else "memories"} imported from Claude into catalog $shown; $skipped duplicates skipped")
        return ClaudeMemoryImportResult(target.name, imported, skipped)
    }
}

@Controller
class ClaudeMemoryAPI(
    private val parser: ClaudeMemoryParser,
    private val imports: ClaudeMemoryImport,
    private val access: WorkspaceAccess,
) {
    @QueryMapping
    fun previewClaudeMemories(@Argument workspaceId: Long, @Argument files: List<ClaudeMemoryFile>): List<ClaudeMemoryEntry> {
        access.requireVisible(workspaceId)
        return parser.parse(files)
    }

    @MutationMapping
    fun importClaudeMemories(@Argument catalogId: Long, @Argument memories: List<ClaudeMemoryEntry>): ClaudeMemoryImportResult =
        imports.import(catalogId, memories)
}
