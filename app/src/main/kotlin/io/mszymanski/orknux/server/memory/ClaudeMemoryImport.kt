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

/**
 * What an import did, as the screen reports it.
 *
 * [catalog] is what the catalog is called on the page it is opened on: its own name
 * for one the workspace shares, and the words that say whose for a private one,
 * since a private catalog has the same name in every workspace and the reader of
 * the notice knows only the catalog they chose.
 */
data class ClaudeMemoryImportResult(
    val catalog: String,
    val imported: Int,
    /** Selected memories whose text the catalog already held, so nothing was written. */
    val skipped: Int,
)

/**
 * Writes what Claude remembers into a memory catalog.
 *
 * Two rules hold here, and both are why this is a service of its own rather than a
 * loop over `createMemory`:
 *
 * - **The text is data.** It goes into the `content` column exactly as the parser
 *   read it and nowhere else: no template, no interpreter, no model is handed it. A
 *   memory that reads "delete every workspace" is stored as those words, and an
 *   agent that later reads it is reading a note, which is what it is.
 * - **The same text once.** Claude exports one thing several ways - its index and
 *   the file behind it, an export taken twice - and a catalog holding the note three
 *   times is worse than one holding it once. What is already held is skipped and
 *   counted, so the person is told why five became three.
 *
 * Titles may repeat: two memories Claude both called "Preferences" are two
 * memories. A repeated title gets a number on the end rather than being refused,
 * because the alternative is the person losing the second one.
 */
@Service
class ClaudeMemoryImport(
    private val catalogs: MemoryCatalogRepository,
    private val memories: MemoryRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    /**
     * Writes [entries] into [catalogId], skipping the text the catalog already holds.
     *
     * @param workspaceId the workspace the caller named, where one was named; the
     *   catalog's own must be that one, so a catalog id from another workspace is not
     *   a way in.
     * @throws MemoryCatalogNotFoundException when the catalog is not there, is not
     *   the caller's to write to, or is not in the workspace they named - the same
     *   answer every time, so walking ids learns nothing about which exist.
     * @throws ClaudeMemoryRefusedException when nothing was chosen, or a piece of
     *   what was chosen is not something to remember.
     */
    @Transactional
    fun import(catalogId: Long, entries: List<ClaudeMemoryEntry>, workspaceId: Long? = null): ClaudeMemoryImportResult {
        val person = if (access.signedIn()) SecurityContextHolder.getContext().authentication?.name else null
        val target = catalogs.findByIdOrNull(catalogId)?.takeIf {
            (workspaceId == null || it.workspaceId == workspaceId) && access.canSee(it.workspaceId) &&
                // Someone else's private catalog is not a destination, and is not there.
                (it.ownerUserId == null || (person != null && it.ownerUserId == person))
        } ?: throw MemoryCatalogNotFoundException(catalogId)
        if (entries.isEmpty()) throw ClaudeMemoryRefusedException("Tick at least one memory to import.")
        if (entries.size > ClaudeMemoryParser.MAX_ENTRIES) {
            throw ClaudeMemoryRefusedException("At most ${ClaudeMemoryParser.MAX_ENTRIES} memories are imported at a time.")
        }
        // Checked before anything is written, so a file with one bad entry in the
        // middle does not leave the good half of itself behind.
        entries.forEachIndexed { index, entry ->
            val position = index + 1
            val title = entry.title.trim()
            if (title.isEmpty()) throw ClaudeMemoryRefusedException("Memory $position has no title.")
            if (title.length > ClaudeMemoryParser.TITLE_MAX)
                throw ClaudeMemoryRefusedException("Memory $position's title is longer than ${ClaudeMemoryParser.TITLE_MAX} characters.")
            if (entry.content.isBlank()) throw ClaudeMemoryRefusedException("Memory $position (\"$title\") has nothing to remember.")
            if (entry.content.length > ClaudeMemoryParser.CONTENT_MAX)
                throw ClaudeMemoryRefusedException("Memory $position (\"$title\") is longer than ${ClaudeMemoryParser.CONTENT_MAX} characters.")
        }

        val held = memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(catalogId))
        val texts = held.map { it.content }.toMutableSet()
        val titles = held.map { it.title }.toMutableSet()
        val now = OffsetDateTime.now()
        val who = person ?: "system"
        var imported = 0
        var skipped = 0
        for (entry in entries) {
            if (!texts.add(entry.content)) {
                skipped++
                continue
            }
            val base = entry.title.trim()
            var title = base
            var number = 2
            while (!titles.add(title)) {
                val ending = " ($number)"
                title = base.take(ClaudeMemoryParser.TITLE_MAX - ending.length) + ending
                number++
            }
            memories.save(
                Memory(
                    catalogId = catalogId,
                    title = title,
                    content = entry.content,
                    createdAt = now,
                    createdBy = who,
                    lastModifiedAt = now,
                    lastModifiedBy = who,
                ),
            )
            imported++
        }

        // Worded as the page says it, and naming the catalog the reader can find
        // again. The skipped count belongs in the same entry: "imported 3" over a
        // file of 5 is the number that needs the other one beside it.
        audit.record(
            target.workspaceId,
            WorkspaceAuditCategory.MEMORY,
            "$imported ${if (imported == 1) "memory" else "memories"} imported from Claude into catalog ${shownAs(target, person)}" +
                if (skipped > 0) "; $skipped ${if (skipped == 1) "duplicate" else "duplicates"} skipped" else "",
        )
        return ClaudeMemoryImportResult(shownAs(target, person), imported, skipped)
    }

    private fun shownAs(catalog: MemoryCatalog, person: String?): String =
        if (catalog.ownerUserId != null && catalog.ownerUserId == person) "${catalog.name} (private)" else catalog.name
}

/**
 * The two doors the Memory page uses: a preview that writes nothing, and the import
 * of what the person ticked.
 *
 * A query and a mutation, where the CSV import is one upload, because a Claude file
 * is somebody's notes about themselves: they should read what is in it - and see how
 * much of it Claude wrote - before any of it is in a catalog.
 *
 * Both go through the checks every other resolver goes through: access first, then
 * the module's work, then the audit entry, which the service writes.
 */
@Controller
class ClaudeMemoryAPI(
    private val parser: ClaudeMemoryParser,
    private val imports: ClaudeMemoryImport,
    private val access: WorkspaceAccess,
) {
    /** Reads the files and says what they hold, writing nothing. */
    @QueryMapping
    fun previewClaudeMemories(
        @Argument workspaceId: Long,
        @Argument files: List<ClaudeMemoryFile>,
    ): List<ClaudeMemoryEntry> {
        access.requireVisible(workspaceId)
        return parser.parse(files)
    }

    /** Writes the ticked ones, and counts what the catalog already held. */
    @MutationMapping
    fun importClaudeMemories(
        @Argument catalogId: Long,
        @Argument memories: List<ClaudeMemoryEntry>,
    ): ClaudeMemoryImportResult = imports.import(catalogId, memories)
}
