package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.graphql.Refusal
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.ZipInputStream

/** Which Claude export format a file held. */
enum class ClaudeChatImportFormat {
    CLAUDE_AI,
    CLAUDE_CODE,
}

/** One message extracted from a Claude export, with reasoning kept separate from the thread. */
data class ParsedClaudeMessage(
    /** `"user"` or `"assistant"`. */
    val role: String,
    val content: String,
    val thinking: String? = null,
    val at: OffsetDateTime? = null,
)

/** One conversation extracted from a Claude export. */
data class ParsedClaudeChat(
    val id: String,
    val title: String,
    val format: ClaudeChatImportFormat,
    val createdAt: OffsetDateTime? = null,
    val updatedAt: OffsetDateTime? = null,
    val messages: List<ParsedClaudeMessage>,
)

/** Summary returned to the import dialog before anything is saved. */
data class ClaudeChatImportPreviewView(
    val id: String,
    val title: String,
    val format: ClaudeChatImportFormat,
    val messageCount: Int,
    val updatedAt: String?,
)

/** GraphQL input for [ChatAPI.importClaudeChats]. */
data class ImportClaudeChatInput(
    val workspaceId: Long,
    val content: String,
    val filename: String? = null,
    val conversationIds: List<String>? = null,
    val agentId: Long? = null,
    val modelId: Long? = null,
    val claudeCode: Boolean? = null,
)

/** Raised when an export cannot be parsed as a Claude.ai JSON/ZIP or Claude Code JSONL. */
class ChatImportUnreadableException(reason: String) :
    RuntimeException("Could not read the Claude export: $reason"),
    Refusal {
    override val arguments: Map<String, Any?> = mapOf("reason" to reason)
}

/** Raised when an export holds no conversations with importable messages. */
class ChatImportEmptyException :
    RuntimeException("No conversations with messages were found in this export.")

/** Raised when an export (or the extracted JSON inside a zip) exceeds the upload limit. */
class ChatImportTooLargeException(megabytes: Int, limit: Int) :
    RuntimeException("This export is $megabytes MB; the largest allowed is $limit MB."),
    Refusal {
    override val arguments: Map<String, Any?> = mapOf("megabytes" to megabytes, "limit" to limit)
}

/**
 * Reads exported conversations from either:
 *
 * - **claude.ai** (`conversations.json`, a single conversation `.json`, or a `.zip` export
 *   holding `conversations.json`).
 * - **Claude Code** session transcripts (`.jsonl` from `~/.claude/projects/...`).
 *
 * Thinking blocks are extracted separately so callers store them in `chat_message_thinking`
 * rather than in the model's conversation thread. Tool calls and tool results are left out:
 * keeping half a tool exchange in Spring AI's thread breaks later turns with models that
 * require every tool call to be paired with its result.
 */
object ClaudeChatImport {

    private const val MB = 1024L * 1024L
    private const val TITLE_LENGTH = 200
    private const val FALLBACK_TITLE_CHARS = 80

    private val CLAUDE_CODE_SKIPPED_TYPES = setOf(
        "progress",
        "file-history-snapshot",
        "queue-operation",
        "system",
        "summary",
        "custom-title",
        "ai-title",
        "last-prompt",
    )

    private val CLAUDE_CODE_LOCAL_COMMAND_PREFIXES = listOf(
        "<local-command-caveat>",
        "<local-command-stdout>",
        "<command-name>",
    )

    fun parse(
        mapper: ObjectMapper,
        content: String,
        filename: String? = null,
        maxBytes: Long = 25L * MB,
    ): List<ParsedClaudeChat> {
        val raw = content.trim()
        if (raw.isEmpty()) throw ChatImportUnreadableException("the file is empty")
        val limitMb = ((maxBytes + MB - 1) / MB).toInt().coerceAtLeast(1)
        val cleanName = filename?.trim()?.substringAfterLast('/')?.substringAfterLast('\\')

        val bytes = decodeContent(raw, cleanName, maxBytes, limitMb)
        val text = if (isZip(bytes, cleanName)) {
            extractFromZip(bytes, maxBytes, limitMb)
        } else {
            bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
        }
        if (text.isEmpty()) throw ChatImportUnreadableException("the file is empty")

        val isJsonlHint = cleanName?.lowercase()?.endsWith(".jsonl") == true
        if (!isJsonlHint) {
            val whole = runCatching { mapper.readTree(text) }.getOrNull()
            if (whole != null) {
                return parseWholeJson(whole, cleanName)
            }
        }
        return parseJsonl(mapper, text, cleanName)
    }

    private fun decodeContent(raw: String, filename: String?, maxBytes: Long, limitMb: Int): ByteArray {
        val dataUrl = raw.startsWith("data:") && raw.contains("base64,")
        val isZipName = filename?.lowercase()?.endsWith(".zip") == true
        if (dataUrl || isZipName) {
            val encoded = if (raw.contains("base64,")) raw.substringAfter("base64,").trim() else raw
            val estimated = (encoded.length.toLong() * 3L) / 4L
            if (estimated > maxBytes + MB) {
                throw ChatImportTooLargeException(((estimated + MB - 1) / MB).toInt(), limitMb)
            }
            val decoded = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
                ?: throw ChatImportUnreadableException("the uploaded file is not valid base64")
            checkSize(decoded.size.toLong(), maxBytes, limitMb)
            return decoded
        }
        val utf8 = raw.toByteArray(Charsets.UTF_8)
        checkSize(utf8.size.toLong(), maxBytes, limitMb)
        return utf8
    }

    private fun checkSize(size: Long, maxBytes: Long, limitMb: Int) {
        if (size > maxBytes) {
            throw ChatImportTooLargeException(((size + MB - 1) / MB).toInt(), limitMb)
        }
    }

    private fun isZip(bytes: ByteArray, filename: String?): Boolean {
        if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte() && bytes[2] == 0x03.toByte() && bytes[3] == 0x04.toByte()) {
            return true
        }
        return filename?.lowercase()?.endsWith(".zip") == true
    }

    private fun extractFromZip(bytes: ByteArray, maxBytes: Long, limitMb: Int): String {
        var fallbackName: String? = null
        var fallbackBytes: ByteArray? = null
        var totalExtracted = 0L

        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                if (name.startsWith("__MACOSX/") || name.contains("..")) continue
                val base = name.substringAfterLast('/').lowercase()
                val isConversations = base == "conversations.json"
                val isCandidate = isConversations || (fallbackBytes == null && (base.endsWith(".json") || base.endsWith(".jsonl")))
                if (!isCandidate) continue

                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val read = zip.read(buf)
                    if (read <= 0) break
                    totalExtracted += read
                    if (totalExtracted > maxBytes) {
                        throw ChatImportTooLargeException(((totalExtracted + MB - 1) / MB).toInt(), limitMb)
                    }
                    out.write(buf, 0, read)
                }
                val entryBytes = out.toByteArray()
                if (isConversations) {
                    return entryBytes.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
                }
                fallbackName = base
                fallbackBytes = entryBytes
            }
        }
        val picked = fallbackBytes
            ?: throw ChatImportUnreadableException("the zip archive contains no conversations.json or JSON transcript")
        return picked.toString(Charsets.UTF_8).removePrefix("\uFEFF").trim()
            .also { if (fallbackName == null) throw ChatImportUnreadableException("the zip archive is empty") }
    }

    private fun parseWholeJson(root: JsonNode, filename: String?): List<ParsedClaudeChat> {
        return when {
            root.isArray -> {
                root.values().mapIndexedNotNull { index, node ->
                    if (!node.isObject) null else parseClaudeAiConversation(node, index, filename)
                }
            }
            root.isObject && root.has("chat_messages") -> {
                listOfNotNull(parseClaudeAiConversation(root, 0, filename))
            }
            root.isObject && root.path("conversations").isArray -> {
                root.path("conversations").values().mapIndexedNotNull { index, node ->
                    if (!node.isObject) null else parseClaudeAiConversation(node, index, filename)
                }
            }
            root.isObject -> {
                // Single non-conversation JSON (e.g. settings.json inside a folder scan): ignore cleanly.
                if (root.has("message") || root.has("type")) {
                    parseClaudeCodeRecords(listOf(root), filename)
                } else {
                    emptyList()
                }
            }
            else -> throw ChatImportUnreadableException("expected a JSON object, array, or JSONL transcript")
        }
    }

    private fun parseClaudeAiConversation(node: JsonNode, index: Int, filename: String?): ParsedClaudeChat? {
        val rawMessages = node.path("chat_messages").takeIf { it.isArray } ?: return null
        val messages = mutableListOf<ParsedClaudeMessage>()

        for (msg in rawMessages.values()) {
            val sender = msg.path("sender").asString("").lowercase()
            val role = when (sender) {
                "human", "user" -> "user"
                "assistant" -> "assistant"
                else -> continue
            }
            val (text, thinking) = extractClaudeAiContent(msg)
            val attachments = extractClaudeAiAttachments(msg)
            val combined = buildString {
                if (text.isNotBlank()) append(text)
                if (attachments.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("[Attached: ")
                    append(attachments.joinToString(", "))
                    append(']')
                }
            }.trim()
            if (combined.isEmpty()) continue
            val at = parseTimestamp(msg.path("created_at").asString("").ifBlank { msg.path("updated_at").asString("") })
            messages += ParsedClaudeMessage(
                role = role,
                content = combined,
                thinking = if (role == "assistant") thinking?.ifBlank { null } else null,
                at = at,
            )
        }
        if (messages.isEmpty()) return null

        val id = node.path("uuid").asString("").trim().ifEmpty { "claude-$index" }
        val createdAt = parseTimestamp(node.path("created_at").asString("")) ?: messages.firstOrNull { it.at != null }?.at
        val updatedAt = parseTimestamp(node.path("updated_at").asString("")) ?: messages.lastOrNull { it.at != null }?.at ?: createdAt
        val explicitTitle = node.path("name").asString("").trim()
        val title = explicitTitle
            .ifEmpty { firstLineTitle(messages) }
            .ifEmpty { filenameStem(filename) }
            .ifEmpty { "Imported Claude chat" }
            .take(TITLE_LENGTH)

        return ParsedClaudeChat(
            id = id,
            title = title,
            format = ClaudeChatImportFormat.CLAUDE_AI,
            createdAt = createdAt,
            updatedAt = updatedAt,
            messages = messages,
        )
    }

    private fun extractClaudeAiContent(msg: JsonNode): Pair<String, String?> {
        val textParts = mutableListOf<String>()
        val thinkingParts = mutableListOf<String>()
        val contentNode = msg.path("content")
        if (contentNode.isArray) {
            for (block in contentNode.values()) {
                when (block.path("type").asString("")) {
                    "text" -> block.path("text").asString("").trim().takeIf { it.isNotEmpty() }?.let(textParts::add)
                    "thinking" -> block.path("thinking").asString("").trim().takeIf { it.isNotEmpty() }?.let(thinkingParts::add)
                }
            }
        } else if (contentNode.isString) {
            contentNode.asString("").trim().takeIf { it.isNotEmpty() }?.let(textParts::add)
        }
        if (textParts.isEmpty()) {
            msg.path("text").asString("").trim().takeIf { it.isNotEmpty() }?.let(textParts::add)
        }
        return textParts.joinToString("\n\n") to thinkingParts.joinToString("\n\n").ifEmpty { null }
    }

    private fun extractClaudeAiAttachments(msg: JsonNode): List<String> {
        val names = linkedSetOf<String>()
        for (field in listOf("attachments", "files")) {
            val arr = msg.path(field).takeIf { it.isArray } ?: continue
            for (item in arr.values()) {
                val name = item.path("file_name").asString("").trim()
                    .ifEmpty { item.path("name").asString("").trim() }
                if (name.isNotEmpty()) names += name
            }
        }
        return names.toList()
    }

    private fun parseJsonl(mapper: ObjectMapper, text: String, filename: String?): List<ParsedClaudeChat> {
        val records = mutableListOf<JsonNode>()
        var badLines = 0
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parsed = runCatching { mapper.readTree(trimmed) }.getOrNull()
            if (parsed != null && parsed.isObject) {
                records.add(parsed)
            } else {
                badLines++
            }
        }
        if (records.isEmpty()) {
            throw ChatImportUnreadableException(
                if (badLines > 0) "it is not valid JSON or JSONL" else "no records found",
            )
        }
        return parseClaudeCodeRecords(records, filename)
    }

    private fun parseClaudeCodeRecords(records: List<JsonNode>, filename: String?): List<ParsedClaudeChat> {
        var explicitTitle: String? = null
        var sessionId: String? = null
        val messages = mutableListOf<ParsedClaudeMessage>()
        var lastAssistantMessageId: String? = null
        val pendingThinking = StringBuilder()

        for (record in records) {
            val type = record.path("type").asString("").lowercase()
            if (type == "custom-title") {
                record.path("customTitle").asString("").trim()
                    .ifEmpty { record.path("title").asString("").trim() }
                    .takeIf { it.isNotEmpty() }
                    ?.let { explicitTitle = it }
                continue
            }
            if (type == "ai-title") {
                record.path("aiTitle").asString("").trim()
                    .ifEmpty { record.path("title").asString("").trim() }
                    .takeIf { it.isNotEmpty() }
                    ?.let { if (explicitTitle == null) explicitTitle = it }
                continue
            }
            if (type == "summary") {
                record.path("summary").asString("").trim()
                    .takeIf { it.isNotEmpty() }
                    ?.let { if (explicitTitle == null) explicitTitle = it }
                continue
            }
            if (type in CLAUDE_CODE_SKIPPED_TYPES) continue
            if (record.path("isMeta").let { it.isBoolean && it.asBoolean() }) continue
            if (record.path("isSidechain").let { it.isBoolean && it.asBoolean() }) continue

            if (sessionId == null) {
                record.path("sessionId").asString("").trim().takeIf { it.isNotEmpty() }?.let { sessionId = it }
            }

            val messageNode = record.path("message").takeIf { it.isObject } ?: continue
            val role = messageNode.path("role").asString("").lowercase().ifEmpty { type }
            if (role != "user" && role != "assistant") continue

            val (text, thinking) = extractClaudeCodeContent(role, messageNode.path("content"))
            val at = parseTimestamp(record.path("timestamp").asString(""))

            if (role == "assistant") {
                val messageId = messageNode.path("id").asString("").trim().ifEmpty { null }
                if (thinking != null && thinking.isNotBlank()) {
                    if (messageId != null && messageId == lastAssistantMessageId && messages.isNotEmpty() && messages.last().role == "assistant") {
                        val prev = messages.removeAt(messages.lastIndex)
                        val mergedThinking = listOfNotNull(prev.thinking, thinking).joinToString("\n\n")
                        messages += prev.copy(thinking = mergedThinking)
                    } else {
                        if (pendingThinking.isNotEmpty()) pendingThinking.append("\n\n")
                        pendingThinking.append(thinking)
                    }
                }
                if (text.isBlank()) {
                    if (messageId != null) lastAssistantMessageId = messageId
                    continue
                }
                val combinedThinking = if (pendingThinking.isNotEmpty()) {
                    pendingThinking.toString().also { pendingThinking.clear() }
                } else {
                    null
                }
                if (messageId != null && messageId == lastAssistantMessageId && messages.isNotEmpty() && messages.last().role == "assistant") {
                    val prev = messages.removeAt(messages.lastIndex)
                    val mergedText = if (prev.content.isBlank()) text else "${prev.content}\n\n$text"
                    val mergedThinking = listOfNotNull(prev.thinking, combinedThinking).joinToString("\n\n").ifEmpty { null }
                    messages += prev.copy(content = mergedText, thinking = mergedThinking, at = prev.at ?: at)
                } else {
                    messages += ParsedClaudeMessage(
                        role = "assistant",
                        content = text,
                        thinking = combinedThinking,
                        at = at,
                    )
                }
                lastAssistantMessageId = messageId
            } else {
                if (text.isBlank()) continue
                pendingThinking.clear()
                lastAssistantMessageId = null
                messages += ParsedClaudeMessage(role = "user", content = text, at = at)
            }
        }

        if (messages.isEmpty()) return emptyList()

        val createdAt = messages.firstOrNull { it.at != null }?.at
        val updatedAt = messages.lastOrNull { it.at != null }?.at ?: createdAt
        val title = explicitTitle?.trim().orEmpty()
            .ifEmpty { firstLineTitle(messages) }
            .ifEmpty { filenameStem(filename) }
            .ifEmpty { "Imported Claude Code chat" }
            .take(TITLE_LENGTH)

        return listOf(
            ParsedClaudeChat(
                id = sessionId ?: filenameStem(filename).ifEmpty { "claude-code-0" },
                title = title,
                format = ClaudeChatImportFormat.CLAUDE_CODE,
                createdAt = createdAt,
                updatedAt = updatedAt,
                messages = messages,
            ),
        )
    }

    private fun extractClaudeCodeContent(role: String, contentNode: JsonNode): Pair<String, String?> {
        if (contentNode.isString) {
            val raw = contentNode.asString("").trim()
            if (role == "user" && isLocalCommandWrapper(raw)) return "" to null
            return raw to null
        }
        if (!contentNode.isArray) return "" to null
        val textParts = mutableListOf<String>()
        val thinkingParts = mutableListOf<String>()
        for (block in contentNode.values()) {
            when (block.path("type").asString("")) {
                "text" -> {
                    val text = block.path("text").asString("").trim()
                    if (text.isNotEmpty() && !(role == "user" && isLocalCommandWrapper(text))) {
                        textParts += text
                    }
                }
                "thinking" -> {
                    val thought = block.path("thinking").asString("").trim()
                    if (thought.isNotEmpty()) thinkingParts += thought
                }
            }
        }
        return textParts.joinToString("\n\n") to thinkingParts.joinToString("\n\n").ifEmpty { null }
    }

    private fun isLocalCommandWrapper(text: String): Boolean {
        val trimmed = text.trim()
        return CLAUDE_CODE_LOCAL_COMMAND_PREFIXES.any { trimmed.startsWith(it) }
    }

    private fun firstLineTitle(messages: List<ParsedClaudeMessage>): String {
        val first = messages.firstOrNull { it.role == "user" }?.content
            ?: messages.firstOrNull()?.content
            ?: return ""
        val line = first.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        return if (line.length <= FALLBACK_TITLE_CHARS) line else line.take(FALLBACK_TITLE_CHARS - 1).trimEnd() + "…"
    }

    private fun filenameStem(filename: String?): String {
        if (filename.isNullOrBlank()) return ""
        val base = filename.trim().substringAfterLast('/').substringAfterLast('\\')
        return base.substringBeforeLast('.').trim()
    }

    private fun parseTimestamp(raw: String): OffsetDateTime? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(text) }.getOrNull()
            ?: runCatching { Instant.parse(text).atOffset(ZoneOffset.UTC) }.getOrNull()
    }
}
