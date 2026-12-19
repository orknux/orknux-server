package io.mszymanski.orknux.server.memory

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.apache.commons.csv.CSVFormat
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.Base64
import java.util.zip.ZipInputStream

/** One memory read off a file: what it is called and what it says. */
data class ImportedMemory(val title: String, val content: String)

/** What an import did to a catalog. */
data class MemoryImportResult(val catalog: String, val created: Int, val updated: Int, val unchanged: Int, val removed: Int)

/** An import refused before anything was written, said as the person or the run's log reads it. */
class MemoryImportRefusedException(why: String) : RuntimeException(why)

/**
 * A memory catalog filled from a file: the .zip or the .csv the Memory page
 * exports, or one written by hand in the same shape. One reader and one writer
 * for both doors - the Memory page's Import and the workflow action - so what
 * one accepts the other does too.
 *
 * Writing is a sync: a memory whose title is new is added, one whose text
 * changed is updated, one that says the same is left alone, and with `prune`
 * the memories the file does not hold are deleted. Every entry is checked
 * before anything is written, so a file with one bad entry changes nothing.
 */
@Service
class MemoryImport(
    private val catalogs: MemoryCatalogRepository,
    private val memories: MemoryRepository,
    private val audit: WorkspaceAuditRecorder,
    private val tuning: Tuning,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    /**
     * Reads [bytes] and writes them into the catalog named [catalog], made if
     * there is none. A file holding several catalogs - everything exported at
     * once - is narrowed to the one named; without a name, a file of one
     * catalog says its own.
     *
     * @param person who is importing, or null for a workflow. A person may
     *   import into their own private catalog; a workflow never reaches one.
     */
    fun import(workspaceId: Long, catalog: String?, bytes: ByteArray, prune: Boolean, person: String?): MemoryImportResult {
        val most = tuning[Tunable.MEMORY_IMPORT_MB] * 1024L * 1024L
        if (bytes.size > most) throw MemoryImportRefusedException("the file is larger than the ${tuning[Tunable.MEMORY_IMPORT_MB]} MB an import may be")
        val (name, entries) = pick(read(bytes, most), catalog?.trim()?.takeIf { it.isNotEmpty() })
        return transactions.execute { write(workspaceId, name, entries, prune, person) }!!
    }

    private fun write(workspaceId: Long, name: String, entries: List<ImportedMemory>, prune: Boolean, person: String?): MemoryImportResult {
        if (name.length > CATALOG_MAX) throw MemoryImportRefusedException("a catalog's name is at most $CATALOG_MAX characters")
        val wanted = LinkedHashMap<String, String>()
        entries.forEachIndexed { index, entry ->
            val title = entry.title.trim().takeIf { it.isNotEmpty() } ?: throw MemoryImportRefusedException("memory ${index + 1} has no title")
            if (title.length > TITLE_MAX) throw MemoryImportRefusedException("the title of memory ${index + 1} is longer than $TITLE_MAX characters")
            val content = entry.content.trim().takeIf { it.isNotEmpty() } ?: throw MemoryImportRefusedException("memory ${index + 1} ($title) says nothing")
            if (wanted.put(title, content) != null) throw MemoryImportRefusedException("the title $title is in the file twice")
        }
        val author = person ?: WORKFLOW

        val target = catalogs.findByWorkspaceIdAndName(workspaceId, name)
            ?: person?.let { catalogs.findFirstByWorkspaceIdAndOwnerUserId(workspaceId, it) }?.takeIf { it.name == name }
            ?: run {
                // Somebody else's private catalog: the name is taken, and nobody may write into it.
                if (catalogs.existsByWorkspaceIdAndName(workspaceId, name)) throw MemoryImportRefusedException("there is no catalog $name you may write to")
                catalogs.save(MemoryCatalog(workspaceId = workspaceId, name = name, createdBy = author))
            }
        val catalogId = requireNotNull(target.id)
        var created = 0
        var updated = 0
        var unchanged = 0
        val now = OffsetDateTime.now()
        wanted.forEach { (title, content) ->
            val held = memories.findByCatalogIdAndTitle(catalogId, title)
            when {
                held == null -> {
                    memories.save(Memory(catalogId = catalogId, title = title, content = content, createdAt = now, createdBy = author, lastModifiedAt = now, lastModifiedBy = author))
                    created++
                }
                held.content == content -> unchanged++
                else -> {
                    held.content = content
                    held.lastModifiedAt = now
                    held.lastModifiedBy = author
                    memories.save(held)
                    updated++
                }
            }
        }
        var removed = 0
        if (prune) {
            memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(catalogId))
                .filter { it.title !in wanted }
                .forEach { memories.delete(it); removed++ }
        }
        val shown = if (target.ownerUserId != null) "(private)" else target.name
        val message = "Memory catalog $shown imported${if (person == null) " by a workflow" else ""}: $created added, $updated updated, $removed deleted"
        if (person == null) audit.recordAutomated(workspaceId, WorkspaceAuditCategory.MEMORY, message, WORKFLOW)
        else audit.record(workspaceId, WorkspaceAuditCategory.MEMORY, message)
        return MemoryImportResult(target.name, created, updated, unchanged, removed)
    }

    companion object {
        /** Who a workflow's writes are by, on the Memory page and in the audit log. */
        const val WORKFLOW = "workflow"

        /** The `memory.title` and `memory_catalog.name` columns' lengths. */
        const val TITLE_MAX = 200
        const val CATALOG_MAX = 120

        private val CELL_GUARD = "=+-@\t\r"

        /**
         * What a workflow hands the action: CSV text as it is, or a .zip or a
         * .csv as base64 or a `data:` address - which is how bytes travel
         * between steps, since a step's output is JSON.
         */
        fun bytesOf(given: String): ByteArray {
            val text = given.trim()
            if (text.startsWith("data:")) {
                val comma = text.indexOf(',')
                if (comma < 0) throw MemoryImportRefusedException("the data: address holds no data")
                val head = text.substring(5, comma)
                val body = text.substring(comma + 1)
                return if (head.endsWith(";base64")) decoded(body)
                else java.net.URLDecoder.decode(body, StandardCharsets.UTF_8).toByteArray(StandardCharsets.UTF_8)
            }
            // A zip in base64 starts "UEsD", the letters "PK\u0003\u0004" become.
            if (text.startsWith("UEsD")) return decoded(text)
            // Base64 of CSV text, or the text itself: plain text holds a comma or a line break, base64 neither.
            if (!text.contains(',') && !text.contains('\n') && text.length % 4 == 0 && Regex("^[A-Za-z0-9+/=]+$").matches(text)) {
                runCatching { return Base64.getDecoder().decode(text) }
            }
            return given.toByteArray(StandardCharsets.UTF_8)
        }

        private fun decoded(base64: String): ByteArray = runCatching { Base64.getMimeDecoder().decode(base64) }
            .getOrElse { throw MemoryImportRefusedException("the file is not valid base64") }

        /** The memories a file holds, by the catalog it puts them in - null where it names none. */
        fun read(bytes: ByteArray, most: Long = Long.MAX_VALUE): Map<String?, List<ImportedMemory>> =
            if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() && bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) {
                zip(bytes, most)
            } else {
                csv(String(bytes, StandardCharsets.UTF_8).removePrefix("﻿"))
            }

        /** A folder per catalog and a Markdown file per memory, as the export writes; a file at the top belongs to no folder. */
        private fun zip(bytes: ByteArray, most: Long): Map<String?, List<ImportedMemory>> {
            val found = LinkedHashMap<String?, MutableList<ImportedMemory>>()
            var total = 0L
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                generateSequence { zip.nextEntry }.forEach { entry ->
                    val path = entry.name.replace('\\', '/')
                    val file = path.substringAfterLast('/')
                    if (entry.isDirectory || file.startsWith('.') || path.startsWith("__MACOSX/")) return@forEach
                    if (!file.endsWith(".md", true) && !file.endsWith(".txt", true)) return@forEach
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        total += read
                        // Counted as it unpacks: a small zip can hold gigabytes.
                        if (total > most) throw MemoryImportRefusedException("the zip unpacks to more than ${most / (1024 * 1024)} MB")
                        out.write(buffer, 0, read)
                    }
                    val folder = path.substringBeforeLast('/', "").substringAfterLast('/').takeIf { it.isNotEmpty() }
                    found.getOrPut(folder) { mutableListOf() }.add(markdown(file.substringBeforeLast('.'), out.toString(StandardCharsets.UTF_8)))
                }
            }
            if (found.isEmpty()) throw MemoryImportRefusedException("the zip holds no .md files")
            return found
        }

        /** A memory's file: its title from the front matter where there is one, and from the file's name where not. */
        fun markdown(fileTitle: String, text: String): ImportedMemory {
            val plain = text.replace("\r\n", "\n").removePrefix("﻿")
            if (!plain.startsWith("---\n")) return ImportedMemory(fileTitle, plain.trim())
            val end = plain.indexOf("\n---", 4).takeIf { it >= 0 } ?: return ImportedMemory(fileTitle, plain.trim())
            val front = plain.substring(4, end)
            val body = plain.substring(end + 4).removePrefix("\n")
            val title = front.lines().firstOrNull { it.startsWith("title:") }?.substringAfter("title:")?.trim()?.let(::unquoted)
            return ImportedMemory(title?.takeIf { it.isNotBlank() } ?: fileTitle, body.trim())
        }

        /** A YAML scalar as the export writes it: double-quoted with escapes, or bare. */
        private fun unquoted(value: String): String {
            if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) {
                val inner = value.substring(1, value.length - 1)
                val out = StringBuilder()
                var i = 0
                while (i < inner.length) {
                    val c = inner[i]
                    if (c == '\\' && i + 1 < inner.length) {
                        out.append(when (val next = inner[i + 1]) { 'n' -> '\n'; 't' -> '\t'; else -> next })
                        i += 2
                    } else {
                        out.append(c); i++
                    }
                }
                return out.toString()
            }
            if (value.length >= 2 && value.startsWith('\'') && value.endsWith('\'')) return value.substring(1, value.length - 1).replace("''", "'")
            return value
        }

        /** A sheet with `title` and `content` columns, and `catalog` where it holds several. */
        private fun csv(text: String): Map<String?, List<ImportedMemory>> {
            val parsed = runCatching {
                CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).setIgnoreEmptyLines(true).setTrim(false).get().parse(StringReader(text)).use { parser ->
                    val columns = parser.headerNames.associateBy { it.trim().lowercase() }
                    val title = columns["title"] ?: throw MemoryImportRefusedException("the CSV has no title column - it needs title and content")
                    val content = columns["content"] ?: throw MemoryImportRefusedException("the CSV has no content column - it needs title and content")
                    val catalog = columns["catalog"]
                    val found = LinkedHashMap<String?, MutableList<ImportedMemory>>()
                    parser.forEach { row ->
                        fun cell(column: String) = if (row.isMapped(column) && row.isSet(column)) plainCell(row.get(column)) else ""
                        val named = catalog?.let { cell(it).trim().takeIf { name -> name.isNotEmpty() } }
                        found.getOrPut(named) { mutableListOf() }.add(ImportedMemory(cell(title), cell(content)))
                    }
                    found
                }
            }.getOrElse { if (it is MemoryImportRefusedException) throw it else throw MemoryImportRefusedException("the file is neither a .zip nor a CSV that can be read: ${it.message}") }
            if (parsed.isEmpty()) throw MemoryImportRefusedException("the CSV holds no memories")
            return parsed
        }

        /** The export guards a cell a spreadsheet would run with a leading apostrophe; reading it back takes the apostrophe off. */
        private fun plainCell(value: String): String =
            if (value.length >= 2 && value[0] == '\'' && value[1] in CELL_GUARD) value.substring(1) else value

        /** The catalog an import writes, and what goes in it. */
        fun pick(found: Map<String?, List<ImportedMemory>>, named: String?): Pair<String, List<ImportedMemory>> {
            val names = found.keys.filterNotNull()
            if (found.size == 1) {
                val (only, entries) = found.entries.single()
                val name = named ?: only ?: throw MemoryImportRefusedException("name the catalog to import into")
                return name to entries
            }
            if (named != null) {
                found[named]?.let { return named to it }
                throw MemoryImportRefusedException("the file holds the catalogs ${names.joinToString(", ")} - name one of them")
            }
            throw MemoryImportRefusedException("the file holds the catalogs ${names.joinToString(", ")} - name the one to import")
        }
    }
}
