package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.ChatAttachmentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A production chat built a ZIP and could not hand it over: code_run's
 * `orknux.tools.call("zip_files")` answered that there was no such tool, though
 * tool_run ran it, and with attachments switched off chat_attach_file was not
 * found by any search, so the agent concluded there was no way and gave up.
 *
 * A program now reaches every tool its round could call - the chat's own
 * file tools included - with the round's refusals; and a search finds what is
 * switched off, with who turns it on.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChatToolReachTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val attachments: ChatAttachmentRepository,
    @Autowired val settings: InstallationSettings,
    @Autowired val searching: ToolSearchTools,
    @Autowired val chatTools: ChatTools,
) {
    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val received = CopyOnWriteArrayList<String>()
    private val mapper = ObjectMapper()

    @BeforeEach
    fun make() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "reach-${UUID.randomUUID()}")).id)
        settings.setAttachmentsEnabled(true, "test")
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        settings.setAttachmentsEnabled(true, "test")
    }

    @Test
    fun `a program reaches the chat's own file tools, and is refused what the round refuses`() {
        val program = """
            def main():
                orknux.scratchpad.write('a.txt', 'alpha')
                orknux.scratchpad.write('b.txt', 'beta')
                z = orknux.tools.call('zip_files', {'files': [{'name': 'a.txt', 'scratchpad': 'a.txt'}, {'name': 'b.txt', 'scratchpad': 'b.txt'}], 'name': 'both.zip'})
                key = z.get('contentKey') if isinstance(z, dict) else None
                attached = orknux.tools.call('chat_attach_file', {'contentKey': key}) if key else None
                me = orknux.tools.call('code_run', {'code': 'def main():\n    return 1'})
                hidden = orknux.tools.call('current_time', {})
                return {'zip': z, 'attached': attached, 'me': me, 'hidden': hidden}
        """.trimIndent()
        val agentId = agent(model(serve(mapper.writeValueAsString(mapOf("code" to program)))))
        val agent = requireNotNull(agents.findByIdOrNull(agentId))
        agent.hiddenTools = mutableListOf(DateTools.NOW)
        agents.save(agent)
        val chatId = chatWith(agentId)

        send(chatId, "Zip it")

        val answered = received.last()
        val toolMessage = mapper.readTree(answered).path("messages").last { it.path("role").asString() == "tool" }
        val result = mapper.readTree(toolMessage.path("content").asString()).path("returned")
        assertThat(result.path("zip").path("contentKey").asString()).isEqualTo("both.zip")
        assertThat(result.path("zip").path("zipped").asInt()).isEqualTo(2)
        assertThat(result.path("attached").toString()).doesNotContain("error")
        assertThat(attachments.findByChatSessionIdOrderByUploadedAtAsc(chatId).map { it.filename }).contains("both.zip")
        assertThat(result.path("me").path("error").asString()).contains("cannot be called from a program")
        assertThat(result.path("hidden").toString()).contains("error")
    }

    @Test
    fun `a program's spreadsheet reaches the chat as its bytes, once, and base64 text under its name is refused`() {
        val xlsx = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        val program = """
            import base64
            def main():
                first = base64.b64encode(b'PK\x03\x04' + b'a' * 40).decode()
                second = base64.b64encode(b'PK\x03\x04' + b'b' * 60).decode()
                orknux.session.store.put('as_text', first, {'contentType': 'text/plain'})
                refused = orknux.tools.call('chat_attach_file', {'contentKey': 'as_text', 'name': 'Timesheet.xlsx'})
                orknux.scratchpad.write('Timesheet.xlsx', first, contentType='$xlsx')
                kept = orknux.tools.call('scratchpad_keep', {'name': 'Timesheet.xlsx', 'key': 'from_pad'})
                one = orknux.tools.call('chat_attach_file', {'contentKey': 'from_pad', 'name': 'Timesheet.xlsx'})
                orknux.session.store.put('as_bytes', second, {'contentType': '$xlsx', 'binary': True})
                two = orknux.tools.call('chat_attach_file', {'contentKey': 'as_bytes', 'name': 'Timesheet.xlsx'})
                return {'refused': refused, 'kept': kept, 'one': one, 'two': two}
        """.trimIndent()
        val chatId = chatWith(agent(model(serve(mapper.writeValueAsString(mapOf("code" to program))))))

        send(chatId, "Make the timesheet")

        val toolMessage = mapper.readTree(received.last()).path("messages").last { it.path("role").asString() == "tool" }
        val result = mapper.readTree(toolMessage.path("content").asString()).path("returned")
        assertThat(result.path("refused").path("error").asString()).contains("holds base64 text").contains("binary")
        assertThat(result.path("one").path("contentType").asString()).isEqualTo(xlsx)
        assertThat(result.path("one").path("bytes").asLong()).isEqualTo(44)
        assertThat(result.path("two").path("note").asString()).contains("replaced")
        val filed = attachments.findByChatSessionIdOrderByUploadedAtAsc(chatId).filter { it.filename == "Timesheet.xlsx" }
        assertThat(filed).hasSize(1)
        assertThat(filed.single().sizeBytes).isEqualTo(64)
        assertThat(filed.single().contentType).isEqualTo(xlsx)
    }

    @Test
    fun `with attachments off, a search finds chat_attach_file and says who turns it on, and it does not run`() {
        settings.setAttachmentsEnabled(false, "test")
        val chat = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Off", userId = "alice"))
        val lent = chatTools.shed(chat)
        assertThat(lent.specs().map { it.name }).doesNotContain(ChatFileTools.ATTACH)
        assertThat(lent.withheld()).containsKey(ChatFileTools.ATTACH)

        val search = searching.shed(emptyList(), mutableSetOf(), room = { 10 }, withheld = { lent.withheld() })
        fun ask(name: String, args: Map<String, Any>) = search.run(ToolCall("c", name, mapper.writeValueAsString(args)))

        val found = ask(ToolSearchTools.SEARCH, mapOf(ToolSearchTools.QUERIES to listOf("attach file download")))
        assertThat(found).contains(ChatFileTools.ATTACH, "Admin → Settings → Attachments")
        val described = ask(ToolSearchTools.DESCRIBE, mapOf(ToolSearchTools.NAMES to listOf(ChatFileTools.ATTACH)))
        assertThat(described).contains("Attaches a file", "switched off on this server")
        val loaded = ask(ToolSearchTools.FIND, mapOf(ToolSearchTools.NAMES to listOf(ChatFileTools.ATTACH)))
        assertThat(loaded).contains("switched off on this server").doesNotContain("Loaded 1")

        val ran = lent.run(ToolCall("c", ChatFileTools.ATTACH, """{"contentKey":"x"}"""))
        assertThat(ran).contains("error", "switched off on this server", "Admin → Settings → Attachments")

        // On, nothing is withheld and the tool is lent.
        settings.setAttachmentsEnabled(true, "test")
        assertThat(chatTools.shed(chat).withheld()).isEmpty()
        assertThat(chatTools.shed(chat).specs().map { it.name }).contains(ChatFileTools.ATTACH)
    }

    /** Calls code_run with [arguments] once, then answers. */
    private fun serve(arguments: String): String {
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server = made
        made.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val said = mapper.readTree(body).path("messages").toString()
            val reply = if (!said.contains("\"tool_call_id\"")) {
                mapper.writeValueAsString(
                    mapOf(
                        "choices" to listOf(mapOf("message" to mapOf("role" to "assistant", "content" to null, "tool_calls" to listOf(
                            mapOf("id" to "call_1", "type" to "function", "function" to mapOf("name" to CodeRunTools.RUN, "arguments" to arguments)),
                        )))),
                        "usage" to mapOf("prompt_tokens" to 9, "completion_tokens" to 4),
                    ),
                )
            } else {
                """{"choices":[{"message":{"role":"assistant","content":"Done."}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
            }.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
            exchange.close()
        }
        made.start()
        return "http://${made.address.hostString}:${made.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private fun agent(modelId: Long): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { carryAllTools: true, workspaceId: $workspaceId, name: "Zipper", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $id, input: { name: "Zipper", modelId: $modelId }) { id } }""").execute()
        return id
    }

    private fun chatWith(agentId: Long): Long {
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "Zip" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { id } }""").execute()
        return chatId
    }

    private fun send(chatId: Long, text: String) {
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "$text") { millis } }""")
            .execute().path("sendChatMessage.millis").hasValue()
    }
}
