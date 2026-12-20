package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.memory.MemoryImport
import org.apache.commons.csv.CSVFormat
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * Whose shape a file of skills is in.
 *
 * A dialect is a mapping onto [ImportedSkill] and nothing more: everything
 * past [SkillFiles.read] - which catalog, what is new, what is written - is
 * the same for all of them, so another tool's skills are another branch here
 * and not a second importer.
 */
enum class SkillDialect(val said: String) {
    /** What the Skills page exports: a folder per catalog and a .md per skill, one .md, or a .csv. */
    ORKNUX("Orknux"),

    /** Claude Agent Skills: a folder per skill holding SKILL.md, or one SKILL.md. */
    CLAUDE("Claude"),
}

/**
 * One skill read off a file, before anything is known about the workspace it
 * is going into.
 *
 * [refused] is why it cannot be a skill - no description, no body - and is
 * kept on the skill rather than thrown, so a preview can say every reason at
 * once instead of the first.
 */
data class ImportedSkill(
    /** Where in the file it was: a path in the archive, the file's own name, or a CSV row. */
    val file: String,
    /** The catalog the file puts it in, where it says one. */
    val catalog: String?,
    val name: String,
    /** The id the file names for it; null where it names none and one is derived. */
    val key: String?,
    val description: String,
    val content: String,
    /** Whether it is switched on, where the file says; null leaves a new one on. */
    val enabled: Boolean? = null,
    val warnings: List<String> = emptyList(),
    /** Header fields with nowhere to go in Orknux, written into the page and applied to nothing. */
    val recorded: List<String> = emptyList(),
    /** Files that sat beside it and stayed behind, by path from its folder; the first [SkillFiles.FILES_LISTED]. */
    val dropped: List<String> = emptyList(),
    /** How many stayed behind in all. */
    val droppedCount: Int = 0,
    val refused: String? = null,
)

/** Everything one file held. */
data class SkillFile(
    val dialect: SkillDialect,
    val skills: List<ImportedSkill>,
    /** What else is worth saying about the file as a whole: commands and subagents that are not skills, files outside any skill. */
    val notes: List<String>,
)

/** A file that holds no skills at all, or cannot be read: refused whole, in words. */
class SkillImportRefusedException(why: String) : RuntimeException(why)

/** A skill's `---` header, read. */
class SkillHeader(
    /** The fields in the order written; a value is text, a list or a map, as YAML has them. */
    val fields: Map<String, Any?>,
    /** Everything under the closing fence. */
    val body: String,
) {
    /** A field as one line of text, or null where it is absent or empty. */
    fun text(field: String): String? = fields[field]?.let(::said)?.takeIf { it.isNotEmpty() }

    companion object {
        private const val FENCE = "---"
        private val FIELD = Regex("^([A-Za-z0-9_.-]+):(.*)$")
        private val SPACE = Regex("\\s+")

        /**
         * The header [text] opens with, or null where it opens with none or
         * never closes it.
         *
         * YAML is read by the YAML parser. Where that refuses the block - an
         * unquoted `description: Use when: the user asks`, which Claude skills
         * are full of and which is not YAML - it is read a field at a time
         * instead: each field that is YAML by itself is read as YAML, and the
         * one that is not is `field: the rest of the line` with what is
         * indented under it, because a description somebody wrote is not
         * something to lose to a colon.
         */
        fun read(text: String): SkillHeader? {
            val lines = plain(text).split('\n')
            val first = lines.indexOfFirst { it.isNotBlank() }
            if (first == -1 || lines[first].trim() != FENCE) return null
            val closing = (first + 1 until lines.size).firstOrNull { lines[it].trim() == FENCE } ?: return null
            val front = lines.subList(first + 1, closing).joinToString("\n")
            val body = lines.drop(closing + 1).joinToString("\n").trim('\n')
            return SkillHeader(yaml(front) ?: lenient(front), body)
        }

        /** Text as every reader here takes it: no byte-order mark, and one kind of line ending. */
        fun plain(text: String): String = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

        private fun yaml(front: String): Map<String, Any?>? = runCatching {
            // SafeConstructor: scalars, lists and maps, and no type a tag could name.
            val read = Yaml(SafeConstructor(LoaderOptions())).load<Any?>(front)
            (read as? Map<*, *>)?.entries?.associateTo(LinkedHashMap()) { (key, value) -> key.toString() to value }
        }.getOrNull()

        private fun lenient(front: String): Map<String, Any?> {
            val found = LinkedHashMap<String, Any?>()
            var field: String? = null
            var opening = ""
            var written = ""
            val under = mutableListOf<String>()
            fun close() {
                val named = field ?: return
                val alone = yaml((listOf(written) + under).joinToString("\n"))
                found[named] = when {
                    alone != null && alone.size == 1 && alone.containsKey(named) -> alone[named]
                    opening.isEmpty() -> under.joinToString("\n").trimIndent().trim()
                    else -> unquoted((listOf(opening) + under.map { it.trim() }).filter { it.isNotEmpty() }.joinToString(" "))
                }
            }
            for (line in front.split('\n')) {
                val match = if (line.isNotEmpty() && !line[0].isWhitespace()) FIELD.matchEntire(line) else null
                if (match != null) {
                    close()
                    field = match.groupValues[1]
                    opening = match.groupValues[2].trim()
                    written = line
                    under.clear()
                } else if (field != null && !line.trimStart().startsWith("#")) {
                    under.add(line)
                }
            }
            close()
            return found
        }

        private fun unquoted(value: String): String =
            if (value.length >= 2 && (value.first() == '"' || value.first() == '\'') && value.last() == value.first()) {
                value.substring(1, value.length - 1)
            } else {
                value
            }

        /** A value on one line: text with its line breaks folded, a list with commas, a map as `key: value` pairs. */
        fun said(value: Any?): String = when (value) {
            null -> ""
            is Map<*, *> -> value.entries.joinToString(", ") { (key, inner) -> "$key: ${nested(inner)}" }
            is Iterable<*> -> value.joinToString(", ") { nested(it) }
            else -> SPACE.replace(value.toString(), " ").trim()
        }

        private fun nested(value: Any?): String = when (value) {
            is Map<*, *> -> "{${said(value)}}"
            is Iterable<*> -> "[${said(value)}]"
            else -> said(value)
        }
    }
}

/**
 * Reads the skills a file holds, whichever shape it is in.
 *
 * - **Orknux**: the .zip the Skills page exports - a folder per catalog, a .md
 *   per skill, the page verbatim - one such .md, or the .csv.
 * - **Claude**: a .zip holding folders with a `SKILL.md` in them, at any depth -
 *   one skill, a parent of skills, a whole `~/.claude/skills` or `.claude` -
 *   or a single `SKILL.md`.
 *
 * A Claude skill is a folder and an Orknux skill is one document, so that
 * mapping loses things, and the rule here is that nothing is lost quietly:
 * the files beside `SKILL.md` are named, on the skill and in its page; the
 * header fields Orknux has no place for are written into the page; and
 * `allowed-tools` is written there too and **applied to nothing** - tools are
 * granted per agent, and an import that honoured it would be a file changing
 * what an agent can do.
 */
object SkillFiles {

    /** How many left-behind files one skill names; past it they are counted. */
    const val FILES_LISTED = 40

    /** The `agent_skill.name` and `.description` columns' lengths. */
    const val NAME_MAX = 120
    const val DESCRIPTION_MAX = 500

    /** How much more than the import's limit an archive may unpack to in files that are only named, never kept. */
    private const val PASSED_OVER_TIMES = 20

    private const val SKILL_MD = "SKILL.md"

    /** Folders whose contents are somebody's tooling rather than part of anything. */
    private val JUNK_FOLDERS = setOf("__MACOSX", ".git")
    private val JUNK_FILES = setOf(".DS_Store", "Thumbs.db")

    /** Header fields a Claude subagent has and a skill has not: what tells `agents/x.md` from a catalog called agents. */
    private val SUBAGENT_FIELDS = setOf("tools", "model", "color")

    /** One file in an archive: its path, and its text where it is a Markdown file. */
    private class Entry(val path: String, val text: String?) {
        val folder: String get() = path.substringBeforeLast('/', "")
        val name: String get() = path.substringAfterLast('/')
        val segments: List<String> get() = path.split('/')
    }

    /**
     * @param fileName what the file was called, which is what names a skill or
     *   a catalog that does not name itself.
     * @param most the most the kept files of a .zip may unpack to, in bytes.
     */
    fun read(fileName: String?, bytes: ByteArray, most: Long = Long.MAX_VALUE): SkillFile {
        val named = fileName?.replace('\\', '/')?.substringAfterLast('/')?.trim().orEmpty()
        if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() && bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) {
            return zip(named, bytes, most)
        }
        val text = SkillHeader.plain(String(bytes, StandardCharsets.UTF_8))
        if (text.isBlank()) throw SkillImportRefusedException("the file is empty")
        if (named.equals(SKILL_MD, ignoreCase = true)) {
            return SkillFile(SkillDialect.CLAUDE, listOf(claude(named, null, text, emptyList())), emptyList())
        }
        val markdown = named.endsWith(".md", true) || named.endsWith(".markdown", true) || text.trimStart().startsWith("---")
        if (markdown) return SkillFile(SkillDialect.ORKNUX, listOf(orknux(named.ifEmpty { "the file" }, null, null, text)), emptyList())
        return SkillFile(SkillDialect.ORKNUX, csv(text), emptyList())
    }

    private fun zip(named: String, bytes: ByteArray, most: Long): SkillFile {
        val entries = unpacked(bytes, most)
        val skillFolders = entries.filter { it.name.equals(SKILL_MD, ignoreCase = true) }.map { it.folder }.toSet()
        return if (skillFolders.isNotEmpty()) claudeZip(named, entries, skillFolders) else orknuxZip(entries)
    }

    /** Every file in the archive: Markdown read, counted as it unpacks; anything else passed over, and counted too. */
    private fun unpacked(bytes: ByteArray, most: Long): List<Entry> {
        val entries = mutableListOf<Entry>()
        var kept = 0L
        var passed = 0L
        // An archive of unreadable names or a broken one says so as a refusal rather than as a stack trace.
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                val buffer = ByteArray(8192)
                generateSequence { zip.nextEntry }.forEach { entry ->
                    val path = entry.name.replace('\\', '/').trimStart('/').removePrefix("./")
                    val segments = path.split('/')
                    if (entry.isDirectory || segments.any { it in JUNK_FOLDERS } || segments.last() in JUNK_FILES || segments.last().startsWith("._")) return@forEach
                    val read = if (path.endsWith(".md", true)) ByteArrayOutputStream() else null
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        if (read != null) {
                            kept += count
                            read.write(buffer, 0, count)
                        } else {
                            passed += count
                        }
                        // Counted as it unpacks: a small zip can hold gigabytes.
                        if (kept > most || (most != Long.MAX_VALUE && passed > most * PASSED_OVER_TIMES)) {
                            throw SkillImportRefusedException("the zip unpacks to more than ${most / (1024 * 1024)} MB")
                        }
                    }
                    entries.add(Entry(path, read?.toString(StandardCharsets.UTF_8)?.let(SkillHeader::plain)))
                }
            }
        } catch (refused: SkillImportRefusedException) {
            throw refused
        } catch (broken: Exception) {
            throw SkillImportRefusedException("the zip cannot be read: ${broken.message ?: broken.javaClass.simpleName}")
        }
        if (entries.isEmpty()) throw SkillImportRefusedException("the zip is empty")
        return entries
    }

    /** A Claude archive: a skill per folder holding SKILL.md, and everything else in that folder named as left behind. */
    private fun claudeZip(named: String, entries: List<Entry>, skillFolders: Set<String>): SkillFile {
        /** The skill a file belongs to: the nearest folder above it that holds a SKILL.md. */
        fun owner(entry: Entry): String? {
            var folder = entry.folder
            while (true) {
                if (folder in skillFolders) return folder
                if (folder.isEmpty()) return null
                folder = folder.substringBeforeLast('/', "")
            }
        }
        val beside = LinkedHashMap<String, MutableList<String>>()
        val outside = mutableListOf<Entry>()
        for (entry in entries) {
            if (entry.name.equals(SKILL_MD, ignoreCase = true)) continue
            val folder = owner(entry)
            if (folder == null) outside.add(entry) else beside.getOrPut(folder) { mutableListOf() }.add(entry.path.removePrefix("$folder/"))
        }
        val skills = entries.filter { it.name.equals(SKILL_MD, ignoreCase = true) }.sortedBy { it.path.lowercase() }.map { entry ->
            // A skill at the top of the archive has no folder to be named after, so the file names it.
            val fallback = entry.folder.substringAfterLast('/').ifEmpty { named.substringBeforeLast('.') }
            claude(entry.path, fallback, entry.text.orEmpty(), beside[entry.folder].orEmpty().sorted())
        }
        // Under commands or agents at any depth: a command in a folder of commands is a namespaced command.
        val (notSkills, others) = outside.partition { it.text != null && kindOf(it) != null }
        val notes = mutableListOf<String>()
        notSkillsNote(notSkills)?.let { notes.add(if (notSkills.size == 1) "$it is not a skill, and was not imported" else "$it are not skills, and were not imported") }
        if (others.isNotEmpty()) notes.add("${counted(others.size, "file")} outside any skill's folder ${if (others.size == 1) "was" else "were"} not imported: ${listed(others.map { it.path })}")
        return SkillFile(SkillDialect.CLAUDE, refuseTwins(skills), notes)
    }

    /** The Skills page's own archive, or one written by hand in its shape: a folder is a catalog, a .md is a skill. */
    private fun orknuxZip(entries: List<Entry>): SkillFile {
        val pages = entries.filter { it.text != null }
        val (notSkills, kept) = pages.partition { claudeNotSkill(it) }
        if (kept.isEmpty()) {
            notSkillsNote(notSkills)?.let {
                throw SkillImportRefusedException("the file holds $it and no skills - a command or a subagent is not a skill, and neither is imported")
            }
            throw SkillImportRefusedException("the zip holds no skills: neither a SKILL.md nor any .md file")
        }
        val skills = kept.sortedBy { it.path.lowercase() }.map { entry ->
            val stem = entry.name.substringBeforeLast('.')
            orknux(entry.path, entry.folder.substringAfterLast('/').takeIf { it.isNotEmpty() }, stem.takeIf(SkillKeys::usable), entry.text.orEmpty())
        }
        val notes = mutableListOf<String>()
        notSkillsNote(notSkills)?.let { notes.add(if (notSkills.size == 1) "$it is not a skill, and was not imported" else "$it are not skills, and were not imported") }
        val others = entries.filter { it.text == null }
        if (others.isNotEmpty()) notes.add("${counted(others.size, "file")} that ${if (others.size == 1) "is" else "are"} not Markdown ${if (others.size == 1) "was" else "were"} not imported: ${listed(others.map { it.path })}")
        return SkillFile(SkillDialect.ORKNUX, refuseTwins(skills), notes)
    }

    /**
     * Whether a .md in an archive with no SKILL.md is a Claude slash command or
     * subagent rather than a skill in a catalog that happens to be called
     * commands or agents: it is under `.claude`, or it is shaped like one - a
     * command has no `name:`, a subagent names its `tools`, `model` or `color`.
     */
    private fun claudeNotSkill(entry: Entry): Boolean {
        val folders = entry.segments.dropLast(1)
        val parent = folders.lastOrNull() ?: return false
        if (parent != "commands" && parent != "agents") return false
        if (".claude" in folders) return true
        val header = SkillHeader.read(entry.text.orEmpty())
        return if (parent == "commands") header?.text("name") == null else header != null && header.fields.keys.any { it in SUBAGENT_FIELDS }
    }

    /** Which of Claude's other folders a file is under - `commands` or `agents`, the nearest - or null where it is under neither. */
    private fun kindOf(entry: Entry): String? = entry.segments.dropLast(1).lastOrNull { it == "commands" || it == "agents" }

    private fun notSkillsNote(found: List<Entry>): String? {
        val commands = found.count { kindOf(it) == "commands" }
        val agents = found.size - commands
        return listOfNotNull(
            counted(commands, "Claude slash command").takeIf { commands > 0 },
            counted(agents, if (commands > 0) "subagent" else "Claude subagent").takeIf { agents > 0 },
        ).takeIf { it.isNotEmpty() }?.joinToString(" and ")
    }

    private fun counted(count: Int, what: String) = "$count $what${if (count == 1) "" else "s"}"

    private fun listed(paths: List<String>): String =
        paths.take(FILES_LISTED).joinToString(", ") + if (paths.size > FILES_LISTED) " and ${paths.size - FILES_LISTED} more" else ""

    /** A name the file holds twice cannot be two skills: a name is one skill's in a workspace. */
    private fun refuseTwins(skills: List<ImportedSkill>): List<ImportedSkill> {
        val first = HashMap<String, String>()
        return skills.map { skill ->
            if (skill.refused != null || skill.name.isEmpty()) return@map skill
            val earlier = first.putIfAbsent(skill.name, skill.file)
            if (earlier == null) skill else skill.copy(refused = "the name ${skill.name} is in the file twice - here and in $earlier")
        }
    }

    /**
     * An Orknux skill's page, kept as it is written: the header says its name
     * and description, and nothing in it is rewritten, so what was exported is
     * what comes back.
     */
    fun orknux(file: String, catalog: String?, key: String?, text: String, namedBy: String? = null, describedBy: String? = null, enabled: Boolean? = null): ImportedSkill {
        val content = SkillHeader.plain(text).trim()
        val header = SkillHeader.read(content)
        val name = namedBy?.trim()?.takeIf { it.isNotEmpty() } ?: header?.text("name").orEmpty()
        val description = describedBy?.trim()?.takeIf { it.isNotEmpty() } ?: header?.text("description").orEmpty()
        val checked = SkillFormat.check(content)
        val refused = when {
            !checked.valid -> (checked.message ?: "It is not shaped like a skill").replaceFirstChar { it.lowercase() } + (checked.line?.let { " (line $it)" } ?: "")
            else -> unfit(name)
        }
        val (kept, warnings) = fitted(description)
        return ImportedSkill(file = file, catalog = catalog, name = name, key = key, description = kept, content = content, enabled = enabled, warnings = warnings, refused = refused)
    }

    /**
     * A Claude skill as an Orknux one: `name`, `description` and the body
     * straight across, and everything else said rather than dropped - see the
     * class comment for why `allowed-tools` is among what is only said.
     *
     * @param fallback what it is called where its header gives no name: its folder.
     * @param beside the files in its folder other than SKILL.md, by path from the folder.
     */
    fun claude(file: String, fallback: String?, text: String, beside: List<String>): ImportedSkill {
        val header = SkillHeader.read(text)
            ?: return ImportedSkill(file, null, fallback.orEmpty(), null, "", "", refused = "it does not open with a --- header naming and describing the skill")
        val warnings = mutableListOf<String>()
        val name = header.text("name") ?: fallback?.trim()?.takeIf { it.isNotEmpty() }?.also { warnings.add("its header has no name, so it is named after its folder") }.orEmpty()
        val description = header.text("description").orEmpty()
        val recorded = header.fields.filterKeys { it != "name" && it != "description" }.mapNotNull { (field, value) ->
            val said = SkillHeader.said(value)
            when {
                field == "allowed-tools" -> "allowed-tools: $said - not applied: Orknux grants tools per agent, not per skill"
                said.isEmpty() -> null
                else -> "$field: $said"
            }
        }
        val refused = when {
            name.isEmpty() -> "it has no name: neither in its header nor a folder to be named after"
            description.isEmpty() -> "it has no description - an agent decides whether to load a skill by its description, so one without is not imported"
            header.body.isBlank() -> "it has a header but no body"
            else -> unfit(name)
        }
        val (kept, fits) = fitted(description)
        val content = buildString {
            append("---\nname: ").append(name).append("\ndescription: ").append(description).append("\n---\n\n")
            append(header.body.trim('\n'))
            append('\n')
            if (recorded.isNotEmpty()) {
                append("\n## Imported from Claude\n\n")
                recorded.forEach { append("- ").append(it).append('\n') }
            }
            if (beside.isNotEmpty()) {
                append("\n## Files in the Claude folder that were not imported\n\n")
                append("An Orknux skill is one document; these sat beside SKILL.md and stayed behind.\n\n")
                beside.take(FILES_LISTED).forEach { append("- `").append(it).append("`\n") }
                if (beside.size > FILES_LISTED) append("- and ${beside.size - FILES_LISTED} more\n")
            }
        }.trim()
        return ImportedSkill(
            file = file, catalog = null, name = name, key = null, description = kept, content = content,
            warnings = warnings + fits, recorded = recorded, dropped = beside.take(FILES_LISTED), droppedCount = beside.size, refused = refused,
        )
    }

    private fun unfit(name: String): String? = when {
        name.isEmpty() -> "its header has no name"
        name.length > NAME_MAX -> "its name is longer than the $NAME_MAX characters a skill's may be"
        else -> null
    }

    /** The description the list keeps, which is shorter than the one Claude allows: the page's header keeps all of it. */
    private fun fitted(description: String): Pair<String, List<String>> =
        if (description.length <= DESCRIPTION_MAX) {
            description to emptyList()
        } else {
            (description.take(DESCRIPTION_MAX - 1).trimEnd() + "…") to
                listOf("its description is ${description.length} characters: the page's header keeps all of it, and the description agents are shown is its first $DESCRIPTION_MAX")
        }

    /** The export's sheet, or one written by hand: `content` holds each skill's page, and the other columns are optional. */
    private fun csv(text: String): List<ImportedSkill> {
        val read = runCatching {
            CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).setIgnoreEmptyLines(true).setTrim(false).get().parse(StringReader(text)).use { parser ->
                val columns = parser.headerNames.associateBy { it.trim().lowercase() }
                val content = columns["content"]
                    ?: throw SkillImportRefusedException("the file is neither a .zip, a skill's Markdown nor a CSV with a content column")
                parser.map { row ->
                    fun cell(column: String?) = if (column != null && row.isMapped(column) && row.isSet(column)) MemoryImport.plainCell(row.get(column)) else ""
                    val key = cell(columns["key"]).trim()
                    val skill = orknux(
                        file = "row ${row.recordNumber + 1}",
                        catalog = cell(columns["catalog"]).trim().takeIf { it.isNotEmpty() },
                        key = key.takeIf(SkillKeys::usable),
                        text = cell(content),
                        namedBy = cell(columns["name"]),
                        describedBy = cell(columns["description"]),
                        enabled = cell(columns["enabled"]).trim().lowercase().let { said -> if (said == "true" || said == "false") said == "true" else null },
                    )
                    if (key.isNotEmpty() && !SkillKeys.usable(key)) {
                        skill.copy(warnings = skill.warnings + "\"$key\" cannot be a skill's id - letters, underscores and hyphens only - so one is made from its name")
                    } else {
                        skill
                    }
                }
            }
        }.getOrElse {
            if (it is SkillImportRefusedException) throw it
            throw SkillImportRefusedException("the file is neither a .zip, a skill's Markdown nor a CSV that can be read: ${it.message}")
        }
        if (read.isEmpty()) throw SkillImportRefusedException("the CSV holds no skills")
        return refuseTwins(read)
    }
}
