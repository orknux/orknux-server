package io.mszymanski.orknux.server.memory

import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** A preview, not instructions. Orknux has one memory kind, so the Claude kind is kept as source metadata. */
data class ClaudeMemoryEntry(val title: String, val content: String, val sourceType: String, val kind: String = "MEMORY")
data class ClaudeMemoryFile(val name: String?, val text: String)
class ClaudeMemoryRefusedException(message: String) : RuntimeException(message)

@Component
class ClaudeMemoryParser(private val mapper: ObjectMapper) {
    fun parse(files: List<ClaudeMemoryFile>): List<ClaudeMemoryEntry> {
        if (files.isEmpty()) throw ClaudeMemoryRefusedException("Choose a Claude memory file or paste its text.")
        if (files.sumOf { it.text.length.toLong() } > MAX_TEXT) throw ClaudeMemoryRefusedException("The Claude memory files are too large (maximum 10 MB).")
        val result = mutableListOf<ClaudeMemoryEntry>()
        for (file in files) result += parseOne(file)
        if (result.isEmpty()) throw ClaudeMemoryRefusedException("No memories were found in the Claude files.")
        if (result.size > MAX_ENTRIES) throw ClaudeMemoryRefusedException("The Claude files contain too many memories (maximum 1000).")
        return result
    }

    private fun parseOne(file: ClaudeMemoryFile): List<ClaudeMemoryEntry> {
        val text = file.text.removePrefix("\uFEFF").replace("\r\n", "\n").trim()
        if (text.isBlank()) throw ClaudeMemoryRefusedException("A Claude memory file is empty.")
        val name = file.name?.substringAfterLast('/')?.substringAfterLast('\\')
        if (text.startsWith("{") || text.startsWith("[")) return json(text)
        if (text.startsWith("---\n")) return listOf(frontmatter(text))
        if (name.equals("MEMORY.md", true)) return index(text)
        if (name.equals("CLAUDE.md", true)) return sections(text, "Claude Code instructions")
        if (Regex("(?im)^#{1,3}\\s+(?:claude(?:'s)?\\s+)?(?:memory|memories)(?:\\s|$|:)").containsMatchIn(text)) return sections(text, "Claude memory")
        throw unknown()
    }

    private fun json(text: String): List<ClaudeMemoryEntry> {
        val root = try { mapper.readTree(text) } catch (_: Exception) { throw ClaudeMemoryRefusedException("The Claude memory JSON is not valid JSON.") }
        val found = mutableListOf<ClaudeMemoryEntry>()
        fun add(title: String, content: String, type: String) {
            if (content.isNotBlank()) found += ClaudeMemoryEntry(title.take(200), content.trim(), type)
        }
        fun read(node: JsonNode) {
            if (node.isArray) { node.forEach(::read); return }
            if (!node.isObject) return
            val conversations = node.path("conversations_memory")
            if (conversations.isTextual) add("Claude conversations memory", conversations.asString(), "conversations")
            val projects = node.path("project_memories")
            if (projects.isObject) projects.properties().forEach { (key, value) ->
                when {
                    value.isTextual -> add("Claude project: $key", value.asString(), "project")
                    value.isObject -> {
                        val body = value.path("content").asString(value.path("memory").asString(""))
                        val title = value.path("name").asString(value.path("title").asString(key))
                        add(title, body, "project")
                    }
                }
            }
            if (projects.isArray) projects.forEach { item ->
                if (item.isObject) add(item.path("name").asString(item.path("title").asString("Claude project")), item.path("content").asString(item.path("memory").asString("")), "project")
            }
            val memories = node.path("memories")
            if (memories.isArray) memories.forEach { item ->
                if (item.isObject) {
                    val content = item.path("content").asString(item.path("text").asString(""))
                    add(item.path("title").asString(item.path("name").asString("Claude memory")), content, item.path("type").asString("memory"))
                }
            }
            if (memories.isObject || memories.isArray) readNested(memories, ::read)
            val memory = node.path("memory")
            if (memory.isTextual) add("Claude memory", memory.asString(), "memory")
            else if (memory.isObject || memory.isArray) read(memory)
        }
        read(root)
        if (found.isEmpty()) throw unknown()
        return found
    }

    private fun readNested(node: JsonNode, read: (JsonNode) -> Unit) {
        if (node.isObject && (node.has("conversations_memory") || node.has("project_memories"))) read(node)
    }

    private fun frontmatter(text: String): ClaudeMemoryEntry {
        val end = text.indexOf("\n---", 4)
        if (end < 0 || (end + 4 < text.length && text[end + 4] != '\n')) throw unknown()
        val options = LoaderOptions().apply { isAllowDuplicateKeys = false; maxAliasesForCollections = 0; codePointLimit = 100_000 }
        val fields = try { Yaml(SafeConstructor(options)).load<Any>(text.substring(4, end)) as? Map<*, *> } catch (_: Exception) { null } ?: throw unknown()
        val name = (fields["name"] as? String)?.trim().orEmpty()
        val description = (fields["description"] as? String)?.trim().orEmpty()
        val type = (fields["type"] as? String)?.trim().orEmpty()
        val body = text.substring(end + 4).trim()
        if (name.isEmpty() || description.isEmpty() || type !in setOf("user", "feedback", "project", "reference") || body.isEmpty()) throw unknown()
        return ClaudeMemoryEntry(name.take(200), body, type)
    }

    /** Index links are pointers, not the memories themselves: import their descriptions only when no file is supplied. */
    private fun index(text: String): List<ClaudeMemoryEntry> {
        val link = Regex("^\\s*[-*]\\s+\\[([^]]+)]\\([^)]+\\)(?:\\s*[-–—:]\\s*(.*))?\\s*$")
        val entries = text.lines().mapNotNull { line ->
            val match = link.matchEntire(line) ?: return@mapNotNull null
            val body = match.groupValues[2].trim()
            if (body.isEmpty()) null else ClaudeMemoryEntry(match.groupValues[1].take(200), body, "index")
        }
        if (entries.isEmpty()) throw ClaudeMemoryRefusedException("MEMORY.md is an index; choose the referenced memory files too.")
        return entries
    }

    private fun sections(text: String, fallback: String): List<ClaudeMemoryEntry> {
        val headings = Regex("(?m)^#{1,3}\\s+(.+?)\\s*$").findAll(text).toList()
        if (headings.isEmpty()) return listOf(ClaudeMemoryEntry(fallback, text, "instructions"))
        val result = mutableListOf<ClaudeMemoryEntry>()
        val before = text.substring(0, headings.first().range.first).trim()
        if (before.isNotEmpty()) result += ClaudeMemoryEntry(fallback, before, "memory")
        headings.forEachIndexed { index, match ->
            val body = text.substring(match.range.last + 1, headings.getOrNull(index + 1)?.range?.first ?: text.length).trim()
            if (body.isNotEmpty()) result += ClaudeMemoryEntry(match.groupValues[1].trim().take(200), body, if (fallback == "Claude Code instructions") "instructions" else "memory")
        }
        if (result.isEmpty()) throw ClaudeMemoryRefusedException("No memories were found in the Claude file.")
        return result
    }

    private fun unknown() = ClaudeMemoryRefusedException("This is not a recognised Claude memory export, CLAUDE.md, MEMORY.md, or Claude Code memory file.")
    companion object { const val MAX_TEXT = 10L * 1024 * 1024; const val MAX_ENTRIES = 1000 }
}
