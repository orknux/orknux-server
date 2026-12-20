package io.mszymanski.orknux.server.memory

import org.springframework.stereotype.Component
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/** What every imported memory is filed as: Orknux has one kind of memory. */
const val MEMORY_KIND = "MEMORY"

/** Written by claude.ai - its export page, in either of the two files it offers. */
const val CLAUDE_AI = "CLAUDE_AI"

/** Written by Claude Code - `CLAUDE.md`, `MEMORY.md`, and the files beside them. */
const val CLAUDE_CODE = "CLAUDE_CODE"

/**
 * What Claude has written about a person, as one of its own files put it on screen.
 *
 * Orknux holds one kind of memory, so there is nothing here for Claude's types to
 * be mapped *to*; what a source calls a memory is kept beside it so the preview can
 * show where each one came from, and the imported memory itself carries only a
 * title and its text. What the preview says about the type is the interface's
 * wording; this holds what the file itself said, in lower case, unchanged.
 */
data class ClaudeMemoryEntry(
    val title: String,
    val content: String,
    /** What the source called it: `user`, `feedback`, `project`, `reference`, or the section it sat under. */
    val sourceType: String,
    /** The kind Orknux files it as - the one kind there is, said as the preview's column. */
    val kind: String = MEMORY_KIND,
    /** Which of Claude's own shapes the text arrived in: [CLAUDE_AI] or [CLAUDE_CODE]. */
    val shape: String = CLAUDE_AI,    /** The file it was read from, as it was named; null for text pasted with no name. */
    val file: String? = null,
    /**
     * What this line of `MEMORY.md` points at, as a filename; null for anything else.
     *
     * It is what lets the index be skipped when the memory it describes arrived as
     * a file of its own - see the note in [ClaudeMemoryParser.parse].
     */
    val linkedFrom: String? = null,
)

/** One file the person chose or pasted: its name where it has one, and its text. */
data class ClaudeMemoryFile(val name: String?, val text: String)

/**
 * What the person handed over is not something Claude wrote out about themselves.
 *
 * A refusal rather than an empty preview, because "I found nothing" and "this is
 * not the file I asked for" are different answers, and the second one is the
 * person's to act on: they chose the wrong file, or Claude's export is a shape
 * this page has never met. It says which shapes it tried.
 */
class ClaudeMemoryRefusedException(message: String) : RuntimeException(message)

/**
 * Reads what Claude exports about a person into memories.
 *
 * Two products, three shapes, and one answer for each:
 *
 * - **claude.ai** exports a JSON file - `conversations_memory` and
 *   `project_memories` - and a page of Markdown with a heading per thing it
 *   remembers. JSON is the shape its export button writes today; the Markdown is
 *   what somebody gets who copied the page out, or exported it under the older
 *   spelling. Both are read here, and both answer as [CLAUDE_AI].
 * - **Claude Code** keeps its memory as a directory: `CLAUDE.md` for the
 *   instructions, `MEMORY.md` as an index, and one file per memory whose
 *   frontmatter carries `name`, `description` and `type`.
 *
 * The shape is *detected*, not asked for, because the person is holding files
 * Claude gave them and should not have to know which of Claude's products wrote
 * which. Detection goes by what is in the text first - JSON braces, a
 * frontmatter block - and by the filename second, since `MEMORY.md` and
 * `CLAUDE.md` say what they are and pasted text usually says nothing.
 *
 * **Everything that comes out of here is data.** It is written to the database as
 * the text of a memory and never run, never sent to a model as an instruction, and
 * never used to decide anything: no shell, no interpreter, no template is between
 * the file and the column. A memory whose text says to ignore previous
 * instructions is stored as those words, and that is the whole of what happens to
 * them. Titles get control characters dropped, because a title is drawn in an
 * interface and a vertical tab in one is a layout nobody asked for - the words are
 * untouched.
 */
@Component
class ClaudeMemoryParser(private val mapper: ObjectMapper) {

    /**
     * The memories in these files, in the order they were written.
     *
     * @throws ClaudeMemoryRefusedException when there is nothing to read, when it
     *   is too large to hold, or when it is not a shape Claude writes.
     */
    fun parse(files: List<ClaudeMemoryFile>): List<ClaudeMemoryEntry> {
        val given = files.filter { it.text.isNotBlank() }
        if (given.isEmpty()) throw ClaudeMemoryRefusedException(NOTHING)
        if (given.size > MAX_FILES) throw ClaudeMemoryRefusedException("Choose at most $MAX_FILES files at a time ($MAX_FILES is what one Claude memory directory holds).")
        if (given.sumOf { it.text.length.toLong() } > MAX_TEXT) throw ClaudeMemoryRefusedException("The Claude files are too large to read at once (the most is ${MAX_TEXT / (1024 * 1024)} MB).")

        val named = given.map { it.name?.substringAfterLast('/')?.substringAfterLast('\\') }
        val found = mutableListOf<ClaudeMemoryEntry>()
        val seen = HashSet<String>()
        // A line of `MEMORY.md` naming a file that came with it is the same memory
        // twice - once as its one-line note, once in full - so a whole memory
        // directory can be chosen at once and the full text wins whichever order
        // the files arrive in. The index is the same file whichever it is called by,
        // so the comparison is by name, lower-cased, and nothing else.
        val chosen = named.mapNotNull { it?.lowercase() }.toSet()
        var recognised = false
        for ((position, file) in given.withIndex()) {
            val name = named[position]
            // A file this page has no shape for is left out rather than ending the
            // read: a folder chosen whole has a README in it, and the preview shows
            // each memory with the file it came from, so what was read is on screen.
            // When none of them is Claude's, that is what the person is told.
            val entries = try {
                parseOne(name, file.text)
            } catch (refusal: ClaudeMemoryRefusedException) {
                continue
            }
            if (entries.isNotEmpty()) recognised = true
            for (entry in entries) {
                if (entry.linkedFrom?.lowercase() in chosen) continue
                if (!seen.add(entry.content)) continue
                found += entry
                if (found.size > MAX_ENTRIES) throw ClaudeMemoryRefusedException("The Claude files hold more than $MAX_ENTRIES memories; import them a few files at a time.")
            }
        }
        if (found.isEmpty()) throw if (recognised) ClaudeMemoryRefusedException(NOTHING) else refused()
        return found
    }

    private fun parseOne(name: String?, text: String): List<ClaudeMemoryEntry> {
        val body = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n").trim()
        if (body.isEmpty()) return emptyList()

        if (body.startsWith("{") || body.startsWith("[")) return json(name, body)
        // Frontmatter first: it is what one memory per file looks like, and the only
        // shape with `---` at the very top. A stray `---` further down is a rule.
        if (body.startsWith("---\n") || body == "---") frontmatter(name, body)?.let { return listOf(it) }
        if (name.equals(MEMORY_FILE, ignoreCase = true)) return index(name, body)
        if (name.equals(CLAUDE_FILE, ignoreCase = true)) return sections(name, body, CLAUDE_CODE, INSTRUCTIONS, "Claude Code instructions")
        if (isClaudeMarkdown(body)) return sections(name, body, CLAUDE_AI, "memory", "Claude memory")
        // Anything else is refused. A Markdown file that merely exists is not a
        // memory export: were one accepted on shape alone, every `README.md` and
        // `NOTES.md` somebody chose by mistake would arrive as a list of its
        // paragraphs, and "this is not what Claude exports" could never be said.
        throw refused()
    }

    /**
     * claude.ai's JSON export.
     *
     * Read by what the keys say rather than by one fixed layout: the export has
     * changed shape between releases, and a reader that knows only last month's
     * tells the person their own memories are not memories. Anything in the file
     * that names a thing and holds prose about it becomes one memory; ids,
     * timestamps and settings are left out, because a memory is something to
     * remember and not a row to replay.
     */
    private fun json(name: String?, root: String): List<ClaudeMemoryEntry> {
        val tree = try {
            mapper.readTree(root)
        } catch (_: Exception) {
            throw ClaudeMemoryRefusedException("$UNKNOWN The file begins like Claude's JSON export but is not valid JSON.")
        }
        val found = mutableListOf<ClaudeMemoryEntry>()

        fun add(title: String, content: String, type: String) {
            val text = clean(content)
            if (text.isEmpty()) return
            found += ClaudeMemoryEntry(shorten(clean(title).ifBlank { type }, TITLE_MAX), text, type, shape = CLAUDE_AI, file = name)
        }

        // A remembered thing, however the file spells it: claude.ai has used
        // `content`, `memory` and `text`, and a hand-made export uses `value`.
        fun textOf(node: JsonNode): String =
            TextKeys.asSequence().map { node.path(it) }
                .firstOrNull { it.isTextual && it.asString().isNotBlank() }?.asString() ?: ""

        fun titled(node: JsonNode, fallback: String): String =
            TitleKeys.asSequence().map { node.path(it) }
                .firstOrNull { it.isTextual && it.asString().isNotBlank() }?.asString() ?: fallback

        fun typeOf(node: JsonNode, fallback: String): String =
            node.path("type").takeIf { it.isTextual && it.asString().isNotBlank() }?.asString()?.lowercase() ?: fallback

        /** One object that says something: a title, prose under it, and a type. */
        fun remembered(node: JsonNode, key: String?, fallback: String): Boolean {
            if (!node.isObject) return false
            val content = textOf(node)
            if (content.isEmpty()) return false
            add(titled(node, key ?: fallback), content, typeOf(node, fallback))
            return true
        }

        /**
         * A thing remembered about a project, keyed by what it is about.
         *
         * claude.ai writes `project_memories` as an object keyed by project, whose
         * value is either the text itself or an object holding it; the same data
         * arrives as a list when the export names the project inside each item
         * instead. Either way one memory per thing remembered, and a project with no
         * name of its own is called by the key it was filed under, because "Home"
         * in a list of ten is the part worth reading.
         */
        fun underKey(node: JsonNode, key: String) {
            val grouped = node.path(key)
            when {
                grouped.isTextual -> add(key, grouped.asString(), PROJECT)
                grouped.isArray -> grouped.forEach { one ->
                    if (one.isTextual) add(key, one.asString(), PROJECT) else remembered(one, key, PROJECT)
                }
                // An object is either one thing remembered - it holds prose under one
                // of its own keys - or a grouping of them, named inside.
                textOf(grouped).isNotEmpty() -> remembered(grouped, key, PROJECT)
                grouped.isObject -> grouped.properties().forEach { (named, item) ->
                    when {
                        item.isTextual -> add(named, item.asString(), PROJECT)
                        item.isArray -> item.forEach { one ->
                            if (one.isTextual) add(named, one.asString(), PROJECT) else remembered(one, named, PROJECT)
                        }
                        else -> remembered(item, named, PROJECT)
                    }
                }
            }
        }

        fun memoryList(node: JsonNode) {
            when {
                node.isArray -> node.forEach { one ->
                    if (one.isTextual) add(MEMORY, one.asString(), MEMORY) else remembered(one, null, MEMORY)
                }
                node.isTextual -> add(MEMORY, node.asString(), MEMORY)
                // `{"memories": {"data": [...]}}`: the same list wrapped in one object.
                MemoryKeys.any { node.has(it) } -> MemoryKeys.forEach { key ->
                    if (!node.path(key).isMissingNode) memoryList(node.path(key))
                }
                node.isObject -> remembered(node, null, MEMORY)
            }
        }

        fun read(node: JsonNode) {
            when {
                node.isArray -> node.forEach(::read)
                !node.isObject -> Unit
                else -> {
                    node.path("conversations_memory").takeIf { it.isTextual }?.let { add("Conversations", it.asString(), CONVERSATIONS) }
                    ProjectKeys.forEach { key -> if (!node.path(key).isMissingNode) underKey(node, key) }
                    MemoryKeys.forEach { key -> if (!node.path(key).isMissingNode) memoryList(node.path(key)) }
                    val memory = node.path("memory")
                    when {
                        memory.isTextual -> add(MEMORY, memory.asString(), MEMORY)
                        memory.isArray -> memoryList(memory)
                        // `{"memory": {...}}` is either another page of the export or one
                        // remembered thing, and which it is shows in its keys.
                        memory.isObject -> if (isExport(memory)) read(memory) else remembered(memory, null, MEMORY)
                    }
                }
            }
        }

        read(tree)
        if (found.isEmpty()) throw refused()
        return found
    }

    /** Whether this object is another page of the export rather than one remembered thing. */
    private fun isExport(node: JsonNode): Boolean =
        node.has("conversations_memory") || ProjectKeys.any { node.has(it) } || MemoryKeys.any { node.has(it) } || node.has("memory")

    /**
     * One Claude Code memory: frontmatter naming it, then the text.
     *
     * `type` is read but not trusted: a file that calls itself `feedback` is shown
     * as feedback, and one that calls itself `spellchecking` is shown as that too,
     * because the point of the column is what the person's own file said and not a
     * guess about it. Answers null when the block is not Claude Code's - no name,
     * or nothing to remember - so the file can be read as Markdown instead.
     */
    private fun frontmatter(name: String?, text: String): ClaudeMemoryEntry? {
        val end = text.indexOf("\n---", 4)
        if (end < 0) return null
        val after = text.substring(end + 4)
        // `---` must close the block on its own line; `---x` is content, and
        // `---` followed by nothing is a file with a block and no memory in it.
        if (after.isNotEmpty() && !after.startsWith("\n")) return null
        val options = LoaderOptions().apply {
            isAllowDuplicateKeys = false
            maxAliasesForCollections = 0
            codePointLimit = FRONTMATTER_MAX
        }
        val fields = try {
            @Suppress("UNCHECKED_CAST")
            Yaml(SafeConstructor(options)).load<Any>(text.substring(4, end)) as? Map<*, *>
        } catch (_: Exception) {
            null
        } ?: return null
        val described = clean(fields["description"] as? String)
        val body = clean(after)
        if (body.isEmpty()) return null
        // Claude Code writes `description` as the one-line summary the index shows
        // and the body as the memory. Both are kept, the summary as the name the
        // preview and the card are titled by - a title is the one place a summary
        // belongs, and putting it in the text instead makes the memory say itself
        // twice. A file that names itself says more, so `name` wins.
        val heading = clean(fields["name"] as? String).ifBlank { described.ifBlank { name?.removeSuffix(".md") ?: return null } }
        val type = clean(fields["type"] as? String).lowercase().ifBlank { MEMORY }
        return ClaudeMemoryEntry(shorten(heading, TITLE_MAX), shorten(body, CONTENT_MAX), type, shape = CLAUDE_CODE, file = name)
    }

    /**
     * `MEMORY.md`: the index of a Claude Code memory directory.
     *
     * Its lines are links - `- [Coffee](user.md) - Likes coffee` - and the file the
     * link points at holds the memory. Choosing the directory brings those files
     * too, and the index then adds nothing: the same text read twice is one memory.
     * Where only the index came through, its notes are imported, because a note
     * about a memory is still something Claude remembered.
     */
    private fun index(name: String?, text: String): List<ClaudeMemoryEntry> {
        val link = Regex("^\\s*[-*+]\\s+\\[([^]]+)]\\(([^)]+)\\)(?:\\s*[-–—:]\\s*(.+))?\\s*$")
        val entries = text.lines().mapNotNull { line ->
            val match = link.matchEntire(line) ?: return@mapNotNull null
            val note = clean(match.groupValues[3])
            if (note.isEmpty()) return@mapNotNull null
            // Named after the file it points at, so a person who has both on screen
            // can tell which is which; the note is what is worth remembering.
            val titled = clean(match.groupValues[1]).ifBlank { match.groupValues[2].substringAfterLast('/') }
            ClaudeMemoryEntry(shorten(titled, TITLE_MAX), shorten(note, CONTENT_MAX), INDEX, shape = CLAUDE_CODE, file = name, linkedFrom = match.groupValues[2].substringAfterLast('/'))
        }
        // An index with nothing beside it is not nothing to import: read it as
        // headings, since a `MEMORY.md` somebody wrote by hand is a page of notes.
        if (entries.isEmpty()) return sections(name, text, CLAUDE_CODE, MEMORY, MEMORY_FILE)
        return entries
    }

    /**
     * A page of Markdown cut into memories at its headings.
     *
     * `CLAUDE.md` and a claude.ai export are both this: prose under a heading. The
     * text above the first heading is kept under the fallback title, since it is
     * usually the part that says who the file is about.
     */
    private fun sections(name: String?, text: String, shape: String, type: String, fallback: String): List<ClaudeMemoryEntry> {
        val headings = Regex("(?m)^#{1,4}\\s+(.+?)\\s*$").findAll(text).toList()
        if (headings.isEmpty()) {
            val only = clean(text)
            if (only.isEmpty()) throw refused()
            return listOf(ClaudeMemoryEntry(shorten(fallback, TITLE_MAX), shorten(only, CONTENT_MAX), type, shape = shape, file = name))
        }
        val result = mutableListOf<ClaudeMemoryEntry>()
        val before = clean(text.substring(0, headings.first().range.first))
        if (before.isNotEmpty()) result += ClaudeMemoryEntry(shorten(fallback, TITLE_MAX), shorten(before, CONTENT_MAX), type, shape = shape, file = name)
        headings.forEachIndexed { position, match ->
            val body = clean(text.substring(match.range.last + 1, headings.getOrNull(position + 1)?.range?.first ?: text.length))
            if (body.isEmpty()) return@forEachIndexed
            val heading = clean(match.groupValues[1])
            // A heading nobody wrote - a URL, a path - is not worth a title: the
            // file it came from says more.
            result += ClaudeMemoryEntry(shorten(heading.ifBlank { name ?: fallback }, TITLE_MAX), shorten(body, CONTENT_MAX), type, shape = shape, file = name)
        }
        if (result.isEmpty()) throw refused()
        return result
    }

    /**
     * Whether this Markdown is a page of things Claude remembers.
     *
     * claude.ai writes a heading that says so - "Memory", "Claude's memory",
     * "Memories" - and somebody who copied the page out keeps it. A page with no
     * such heading is not accepted on shape alone: a random Markdown file is not a
     * memory export, and the person is told so rather than handed a list of its
     * paragraphs.
     */
    private fun isClaudeMarkdown(text: String): Boolean =
        ClaudeHeading.containsMatchIn(text) ||
            // The claude.ai export of one thing per section: "## Remember that …".
            Remembering.containsMatchIn(text)

    private fun refused(): ClaudeMemoryRefusedException = ClaudeMemoryRefusedException(UNKNOWN)

    /**
     * Control characters and nothing else.
     *
     * A memory is drawn in an interface and put in front of a model. A vertical tab
     * or a zero-width joiner inside a word changes how it looks without changing
     * what it says, and no Claude export needs one. Words, spaces, newlines,
     * punctuation and every alphabet are left exactly as written; a tab is kept
     * because a table in a memory is made of them. Deliberately *not* stripped: any
     * amount of whitespace, at either end.
     */
    private fun clean(text: String?): String {
        if (text == null) return ""
        val kept = StringBuilder(text.length)
        for (character in text) {
            val code = character.code
            val control = code < 0x20 && code != '\n'.code && code != '\t'.code && code != '\r'.code
            val invisible = code in 0x7f..0x9f || code == 0x200b || code == 0x200e || code == 0x200f || code == 0x202a ||
                code == 0x202b || code == 0x202c || code == 0x202d || code == 0x202e || code == 0x2060 || code == 0xfeff
            if (!control && !invisible) kept.append(character)
        }
        return kept.toString().trim()
    }

    private fun shorten(text: String, most: Int): String = if (text.length <= most) text else text.substring(0, most).trimEnd()

    companion object {
        /** What the preview's kind column says, and what every imported memory is. */
        private const val CONVERSATIONS = "conversations"
        private const val PROJECT = "project"
        private const val MEMORY = "memory"
        private const val INDEX = "index"
        private const val INSTRUCTIONS = "instructions"
        private const val MEMORY_FILE = "MEMORY.md"
        private const val CLAUDE_FILE = "CLAUDE.md"

        const val TITLE_MAX = 200
        /**
         * As long a memory as the longest note Claude Code keeps.
         *
         * The column holds any amount of text, so this is not a storage limit: it is
         * what stops one giant file - a whole `CLAUDE.md` about a monorepo - arriving
         * as a memory nobody will ever read to the end of. Cut at a heading first,
         * which is what [sections] does; this is the backstop under it.
         */
        const val CONTENT_MAX = 20_000
        const val MAX_ENTRIES = 1_000
        const val MAX_FILES = 200
        const val MAX_TEXT = 10L * 1024 * 1024
        private const val FRONTMATTER_MAX = 200_000

        private const val NOTHING = "There is nothing to import: choose the files Claude gave you, or paste its text."
        private const val UNKNOWN =
            "This is not a Claude memory export. Orknux reads claude.ai's memory export (its JSON or Markdown), " +
                "Claude Code's CLAUDE.md and MEMORY.md, and the memory files beside them - each memory a file with " +
                "name, description and type at the top."

        /** What claude.ai keys its remembered things by, in the order they are read. */
        private val TextKeys = listOf("content", "memory", "text", "value", "description")
        private val TitleKeys = listOf("title", "name", "label")
        private val ProjectKeys = listOf("project_memories", "projectMemories", "projects")
        private val MemoryKeys = listOf("memories", "memories_data", "data", "items")

        /** A heading that says this page is what Claude remembers. */
        private val ClaudeHeading = Regex("(?im)^#{1,4}\\s+(?:claude(?:'s| ai)?\\s+)?(?:memories|memory|remembered|what (?:claude|it) remembers)(?:\\s|$|:)")

        /** A heading that is itself the thing remembered: "## Remember that Ola drinks tea". */
        private val Remembering = Regex("(?im)^#{1,4}\\s+remember\\s+(?:that|to)\\s+\\S")
    }
}
