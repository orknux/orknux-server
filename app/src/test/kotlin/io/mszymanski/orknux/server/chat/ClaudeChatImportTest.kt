package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ClaudeChatImportParserTest {

    private val mapper = JsonMapper.builder().build()

    @Test
    fun `parses claude ai conversations array with thinking and attachments`() {
        val json = """
            [
              {
                "uuid": "conv-1",
                "name": "API Design Review",
                "created_at": "2026-10-01T10:00:00Z",
                "updated_at": "2026-10-01T10:05:00Z",
                "chat_messages": [
                  {
                    "sender": "human",
                    "text": "Review this spec please.",
                    "attachments": [{"file_name": "spec.md"}],
                    "created_at": "2026-10-01T10:00:00Z"
                  },
                  {
                    "sender": "assistant",
                    "content": [
                      {"type": "thinking", "thinking": "Check pagination and auth."},
                      {"type": "tool_use", "name": "search", "input": {"q": "auth"}},
                      {"type": "text", "text": "The endpoints look clean."}
                    ],
                    "created_at": "2026-10-01T10:01:00Z"
                  }
                ]
              },
              {
                "uuid": "conv-empty",
                "name": "Empty",
                "chat_messages": []
              }
            ]
        """.trimIndent()

        val parsed = ClaudeChatImport.parse(mapper, json, "conversations.json")
        assertThat(parsed).hasSize(1)
        val conv = parsed.single()
        assertThat(conv.id).isEqualTo("conv-1")
        assertThat(conv.title).isEqualTo("API Design Review")
        assertThat(conv.format).isEqualTo(ClaudeChatImportFormat.CLAUDE_AI)
        assertThat(conv.messages).hasSize(2)
        assertThat(conv.messages[0].role).isEqualTo("user")
        assertThat(conv.messages[0].content).isEqualTo("Review this spec please.\n\n[Attached: spec.md]")
        assertThat(conv.messages[1].role).isEqualTo("assistant")
        assertThat(conv.messages[1].content).isEqualTo("The endpoints look clean.")
        assertThat(conv.messages[1].thinking).isEqualTo("Check pagination and auth.")
    }

    @Test
    fun `parses single claude ai conversation object`() {
        val json = """
            {
              "uuid": "single-1",
              "chat_messages": [
                {"sender": "human", "text": "How do I reverse a list in Kotlin?\nWith examples"},
                {"sender": "assistant", "text": "Use `list.reversed()`."}
              ]
            }
        """.trimIndent()

        val parsed = ClaudeChatImport.parse(mapper, json, "chat.json")
        assertThat(parsed).hasSize(1)
        assertThat(parsed[0].title).isEqualTo("How do I reverse a list in Kotlin?")
        assertThat(parsed[0].messages).hasSize(2)
    }

    @Test
    fun `extracts conversations json from zip data url and skips macos metadata`() {
        val payload = """
            [{"uuid": "zip-1", "name": "From Zip", "chat_messages": [{"sender": "human", "text": "Hi"}, {"sender": "assistant", "text": "Hello"}]}]
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val zipBytes = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("__MACOSX/._conversations.json"))
                zip.write("junk".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("export/conversations.json"))
                zip.write(payload)
                zip.closeEntry()
            }
            out.toByteArray()
        }
        val dataUrl = "data:application/zip;base64," + Base64.getEncoder().encodeToString(zipBytes)

        val parsed = ClaudeChatImport.parse(mapper, dataUrl, "claude-export.zip")
        assertThat(parsed).hasSize(1)
        assertThat(parsed[0].title).isEqualTo("From Zip")
        assertThat(parsed[0].messages).hasSize(2)
    }

    @Test
    fun `parses claude code jsonl merging streamed chunks and skipping noise`() {
        val jsonl = listOf(
            """{"type":"file-history-snapshot","messageId":"x"}""",
            """{"type":"summary","summary":"Fallback summary"}""",
            """{"type":"ai-title","aiTitle":"Auto title"}""",
            """{"type":"user","isMeta":true,"message":{"role":"user","content":"Internal system meta"}}""",
            """{"type":"user","sessionId":"sess-42","timestamp":"2026-11-01T12:00:00Z","message":{"role":"user","content":"<local-command-caveat>ignore</local-command-caveat>"}}""",
            """{"type":"user","sessionId":"sess-42","timestamp":"2026-11-01T12:01:00Z","message":{"role":"user","content":"Fix the login redirect"}}""",
            """{"type":"user","isSidechain":true,"sessionId":"sess-42","message":{"role":"user","content":"Subagent prompt"}}""",
            """{"type":"assistant","sessionId":"sess-42","timestamp":"2026-11-01T12:01:05Z","message":{"id":"msg_1","role":"assistant","content":[{"type":"thinking","thinking":"Inspect auth filter."}]}}""",
            """{"type":"assistant","sessionId":"sess-42","timestamp":"2026-11-01T12:01:06Z","message":{"id":"msg_1","role":"assistant","content":[{"type":"text","text":"I found the redirect bug."}]}}""",
            """{"type":"assistant","sessionId":"sess-42","timestamp":"2026-11-01T12:01:07Z","message":{"id":"msg_1","role":"assistant","content":[{"type":"tool_use","name":"Edit","input":{}}]}}""",
            """{"type":"user","sessionId":"sess-42","message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}""",
            """{"type":"assistant","sessionId":"sess-42","timestamp":"2026-11-01T12:01:08Z","message":{"id":"msg_1","role":"assistant","content":[{"type":"text","text":"It is fixed now."}]}}""",
            """{"type":"custom-title","customTitle":"Fix login redirect"}""",
        ).joinToString("\n")

        val parsed = ClaudeChatImport.parse(mapper, jsonl, "sess-42.jsonl")
        assertThat(parsed).hasSize(1)
        val conv = parsed.single()
        assertThat(conv.id).isEqualTo("sess-42")
        assertThat(conv.title).isEqualTo("Fix login redirect")
        assertThat(conv.format).isEqualTo(ClaudeChatImportFormat.CLAUDE_CODE)
        assertThat(conv.messages).hasSize(2)
        assertThat(conv.messages[0].role).isEqualTo("user")
        assertThat(conv.messages[0].content).isEqualTo("Fix the login redirect")
        assertThat(conv.messages[1].role).isEqualTo("assistant")
        assertThat(conv.messages[1].content).isEqualTo("I found the redirect bug.\n\nIt is fixed now.")
        assertThat(conv.messages[1].thinking).isEqualTo("Inspect auth filter.")
    }

    @Test
    fun `returns empty list for non-transcript jsonl such as history jsonl`() {
        val historyJsonl = """{"display":"hello","pastedContents":{},"timestamp":1700000000000,"project":"/tmp"}"""
        assertThat(ClaudeChatImport.parse(mapper, historyJsonl, "history.jsonl")).isEmpty()
    }

    @Test
    fun `rejects invalid content and oversized payloads`() {
        assertThatThrownBy { ClaudeChatImport.parse(mapper, "not json at all", "bad.json") }
            .isInstanceOf(ChatImportUnreadableException::class.java)
        assertThatThrownBy { ClaudeChatImport.parse(mapper, "x".repeat(200), "big.json", maxBytes = 100L) }
            .isInstanceOf(ChatImportTooLargeException::class.java)
    }
}

@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ClaudeChatImportAPITest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val sessions: ChatSessionRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val thoughts: ChatMessageThinkingRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var workspaceId: Long = 0
    private var agentId: Long = 0
    private var modelId: Long = 0

    @BeforeEach
    fun reset() {
        thoughts.deleteAll()
        sessions.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        sessions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "imports")).id)
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "http://models.invalid", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        modelId = graphQlTester.document(
            """mutation { createModel(input: {
                 providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT
               }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Helper", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $agentId, input: { name: "Helper", modelId: $modelId }) { id } }""",
        ).execute()
    }

    @Test
    fun `previews and imports selected claude conversations with thinking separate and zero unread`() {
        val exportJson = """
            [
              {
                "uuid": "c1",
                "name": "First Chat",
                "updated_at": "2026-10-05T09:00:00Z",
                "chat_messages": [
                  {"sender": "human", "text": "Hello Claude"},
                  {
                    "sender": "assistant",
                    "content": [
                      {"type": "thinking", "thinking": "Greet warmly."},
                      {"type": "text", "text": "Hello! How can I help?"}
                    ]
                  }
                ]
              },
              {
                "uuid": "c2",
                "name": "Second Chat",
                "chat_messages": [
                  {"sender": "human", "text": "Skip me"}
                ]
              }
            ]
        """.trimIndent()

        graphQlTester.document(
            """
            query Preview(${'$'}workspaceId: ID!, ${'$'}content: String!, ${'$'}filename: String) {
              claudeChatImportPreview(workspaceId: ${'$'}workspaceId, content: ${'$'}content, filename: ${'$'}filename) {
                id title format messageCount updatedAt
              }
            }
            """.trimIndent(),
        )
            .variable("workspaceId", workspaceId)
            .variable("content", exportJson)
            .variable("filename", "conversations.json")
            .execute()
            .path("claudeChatImportPreview[*].id").entityList(String::class.java).containsExactly("c1", "c2")
            .path("claudeChatImportPreview[0].format").entity(String::class.java).isEqualTo("CLAUDE_AI")
            .path("claudeChatImportPreview[0].messageCount").entity(Int::class.java).isEqualTo(2)

        assertThat(sessions.findAll()).isEmpty()

        val imported = graphQlTester.document(
            """
            mutation Import(${'$'}input: ImportClaudeChatInput!) {
              importClaudeChats(input: ${'$'}input) {
                id title unreadCount agentId modelId
              }
            }
            """.trimIndent(),
        )
            .variable(
                "input",
                mapOf(
                    "workspaceId" to workspaceId,
                    "content" to exportJson,
                    "filename" to "conversations.json",
                    "conversationIds" to listOf("c1"),
                    "agentId" to agentId,
                ),
            )
            .execute()
            .path("importClaudeChats").entityList(Map::class.java).hasSize(1).get()

        val id = imported.single()["id"].toString().toLong()
        assertThat(imported.single()["title"]).isEqualTo("First Chat")
        assertThat(imported.single()["unreadCount"]).isEqualTo(0)
        assertThat(imported.single()["agentId"].toString()).isEqualTo(agentId.toString())

        val stored = sessions.findById(id).orElseThrow()
        val thread = history.findByConversationId(stored.conversationId)
        assertThat(thread).hasSize(2)
        assertThat(thread[0].text).isEqualTo("Hello Claude")
        assertThat(thread[1].text).isEqualTo("Hello! How can I help?")

        val storedThoughts = thoughts.findByChatSessionId(id)
        assertThat(storedThoughts).hasSize(1)
        assertThat(storedThoughts[0].messageIndex).isEqualTo(1)
        assertThat(storedThoughts[0].content).isEqualTo("Greet warmly.")

        graphQlTester.document("""{ chatMessages(id: $id) { role content thinking } }""")
            .execute()
            .path("chatMessages[*].role").entityList(String::class.java).containsExactly("user", "assistant")
            .path("chatMessages[1].thinking").entity(String::class.java).isEqualTo("Greet warmly.")
    }

    /**
     * Each imported message keeps the time it was said. Spring AI's saveAll stamped
     * every message with the moment of the import, so two messages a minute apart
     * read as said together, at import time (#57).
     */
    @Test
    fun `imported messages keep the times they were said`() {
        val export = """
            [{"uuid":"t1","name":"Timed","created_at":"2026-12-18T17:02:00Z","updated_at":"2026-12-18T17:03:00Z",
              "chat_messages":[
                {"sender":"human","text":"First","created_at":"2026-12-18T17:02:00Z"},
                {"sender":"assistant","text":"Second","created_at":"2026-12-18T17:03:00Z"}
              ]}]
        """.trimIndent()
        val id = graphQlTester.document(
            """
            mutation Import(${'$'}input: ImportClaudeChatInput!) { importClaudeChats(input: ${'$'}input) { id } }
            """.trimIndent(),
        )
            .variable("input", mapOf("workspaceId" to workspaceId, "content" to export, "filename" to "conversations.json"))
            .execute()
            .path("importClaudeChats[0].id").entity(String::class.java).get()

        val at = graphQlTester.document("""{ chatMessages(id: $id) { content at } }""")
            .execute()
            .path("chatMessages[*].at").entityList(String::class.java).get()
            .map { java.time.OffsetDateTime.parse(it).toInstant() }
        assertThat(at).containsExactly(
            java.time.Instant.parse("2026-12-18T17:02:00Z"),
            java.time.Instant.parse("2026-12-18T17:03:00Z"),
        )
    }

    @Test
    fun `imports claude chat directly onto a model`() {
        val jsonl = listOf(
            """{"type":"user","sessionId":"s1","message":{"role":"user","content":"Ping"}}""",
            """{"type":"assistant","sessionId":"s1","message":{"id":"m1","role":"assistant","content":[{"type":"text","text":"Pong"}]}}""",
        ).joinToString("\n")

        val imported = graphQlTester.document(
            """
            mutation Import(${'$'}input: ImportClaudeChatInput!) {
              importClaudeChats(input: ${'$'}input) {
                id title agentId modelId answeredBy unreadCount
              }
            }
            """.trimIndent(),
        )
            .variable(
                "input",
                mapOf(
                    "workspaceId" to workspaceId,
                    "content" to jsonl,
                    "filename" to "s1.jsonl",
                    "modelId" to modelId,
                ),
            )
            .execute()
            .path("importClaudeChats").entityList(Map::class.java).hasSize(1).get()

        assertThat(imported.single()["agentId"]).isNull()
        assertThat(imported.single()["modelId"].toString()).isEqualTo(modelId.toString())
        assertThat(imported.single()["answeredBy"]).isNull()
        assertThat(imported.single()["unreadCount"]).isEqualTo(0)
    }
}
