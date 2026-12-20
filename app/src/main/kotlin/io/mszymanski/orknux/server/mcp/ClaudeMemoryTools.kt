package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.memory.ClaudeMemoryFile
import io.mszymanski.orknux.server.memory.ClaudeMemoryImport
import io.mszymanski.orknux.server.memory.ClaudeMemoryParser
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/** The same parser and writer as the Memory page, offered only to writing scopes. */
@Service
class ClaudeMemoryTools(private val parser: ClaudeMemoryParser, private val imports: ClaudeMemoryImport, private val mapper: ObjectMapper) {
    fun specs(scope: OrknuxScope): List<ToolSpec> = if (!scope.mayWrite) emptyList() else listOf(
        ToolSpec(
            name = NAME,
            description = "Import a Claude memory export or Claude Code memory file as data into a memory catalog. " +
                "The source is never executed. Existing identical text is skipped. A filename identifies CLAUDE.md and MEMORY.md.",
            summary = "Imports memories from Claude",
            parameters = listOf(
                ToolParameterSpec("catalogId", "The destination memory catalog id.", required = true),
                ToolParameterSpec("text", "The Claude JSON or Markdown file's text.", required = true),
                ToolParameterSpec("filename", "Its filename, e.g. CLAUDE.md or MEMORY.md.", required = false),
            ),
        ),
    )
    fun handles(name: String) = name == NAME
    fun run(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return mapper.writeValueAsString(mapOf("error" to "This conversation may read what is here, but not change it"))
        return try {
            val args = mapper.readTree(arguments)
            val id = args.path("catalogId").asString("").toLongOrNull()
                ?: throw IllegalArgumentException("Give a destination catalogId.")
            val text = args.path("text").asString("")
            val filename = args.path("filename").asString("").ifBlank { null }
            val parsed = parser.parse(listOf(ClaudeMemoryFile(filename, text)))
            mapper.writeValueAsString(imports.import(id, parsed, scope.workspaceId))
        } catch (failure: Exception) {
            mapper.writeValueAsString(mapOf("error" to (failure.message ?: "The memories could not be imported.")))
        }
    }
    companion object { const val NAME = "orknux_import_memories" }
}
