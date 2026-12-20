package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.AttachmentAPI
import io.mszymanski.orknux.server.attachment.AttachmentNotFoundException
import io.mszymanski.orknux.server.attachment.AttachmentStore
import io.mszymanski.orknux.server.attachment.AttachmentTooLargeException
import io.mszymanski.orknux.server.attachment.ChatAttachment
import io.mszymanski.orknux.server.attachment.ChatAttachmentRepository
import io.mszymanski.orknux.server.attachment.ChatAttachmentView
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Pictures and files attached to a channel message (issue #44): filed through the one attachment store, listed on
 * the message, fetched by the channel's members and by nobody else, shown to an agent the message names, sent and
 * read over MCP, and removed with the message or the channel.
 */
@SpringBootTest(properties = ["orknux.attachments.location=target/test-group-chat-attachments"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatAttachmentTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val chats: GroupChats,
    @Autowired val uploads: GroupChatAttachmentAPI,
    @Autowired val serving: AttachmentAPI,
    @Autowired val attachments: ChatAttachmentRepository,
    @Autowired val store: AttachmentStore,
    @Autowired val settings: InstallationSettings,
    @Autowired val tools: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        attachments.deleteAll()
        groups.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol").forEach { (name, shown) ->
            val held = users.findByUsername(name)
            if (held == null) {
                users.save(AppUser(username = name, displayName = shown, type = UserType.INTERNAL).also { it.resolvedAdmin = true })
            } else if (held.displayName != shown || !held.resolvedAdmin) {
                users.save(held.also { it.displayName = shown; it.resolvedAdmin = true })
            }
        }
        settings.setAttachmentsEnabled(true, "test")
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `a picture is attached, sent with the message, listed on it and fetched by a member`() {
        val id = create("Planning", people = listOf("bob"))
        val uploaded = upload(id, "shot.png", "image/png", PNG)
        assertThat(uploaded.filename).isEqualTo("shot.png")
        assertThat(uploaded.contentType).isEqualTo("image/png")
        assertThat(uploaded.sizeBytes).isEqualTo(PNG.size.toLong())

        // The bytes are in the one attachment store, filed under the channel's workspace.
        val row = attachments.findById(uploaded.id).get()
        assertThat(row.groupChatId).isEqualTo(id)
        assertThat(row.chatSessionId).isNull()
        assertThat(row.workspaceId).isEqualTo(workspaceId)
        assertThat(store.exists(row.location)).isTrue()
        assertThat(row.location).startsWith("$workspaceId/")

        val sent = say(id, "look at this", listOf(uploaded.id))
        assertThat(sent.attachments.map { it.id }).containsExactly(uploaded.id)

        val thread = thread(id)
        assertThat(thread).hasSize(1)
        val listed = thread[0].attachments
        assertThat(listed).hasSize(1)
        assertThat(listed[0].filename).isEqualTo("shot.png")
        assertThat(listed[0].id).isEqualTo(uploaded.id)

        // The sender and every other member can fetch it, as a picture shown inline.
        listOf("alice", "bob").forEach { who ->
            asPerson(who) {
                val served = serving.download(uploaded.id)
                assertThat(served.headers.contentType.toString()).isEqualTo("image/png")
                assertThat(served.headers.getFirst("Content-Disposition")).startsWith("inline")
                assertThat(served.body!!.inputStream.use { it.readBytes() }).isEqualTo(PNG)
            }
        }
    }

    @Test
    fun `a message of a picture alone is a message, and an empty one still is not`() {
        val id = create("Planning")
        val picture = upload(id, "only.png", "image/png", PNG)
        val sent = say(id, "", listOf(picture.id))
        assertThat(sent.content).isEmpty()
        assertThat(sent.attachments).hasSize(1)

        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "") { index } }""").execute()
            .errors().satisfy { assertThat(it.single().extensions["code"]).isEqualTo("GroupChatMessageEmpty") }
        assertThat(thread(id)).hasSize(1)
    }

    @Test
    fun `a file that is not a picture is listed and downloads`() {
        val id = create("Planning")
        val pdf = "%PDF-1.4 not really".toByteArray()
        val file = upload(id, "notes.pdf", "application/pdf", pdf)
        say(id, "the notes", listOf(file.id))

        val served = serving.download(file.id)
        // A PDF is read from its own address, not shown inline from a message: it is offered as a download.
        assertThat(served.headers.getFirst("Content-Disposition")).startsWith("attachment")
        assertThat(served.body!!.inputStream.use { it.readBytes() }).isEqualTo(pdf)
    }

    @Test
    fun `somebody outside the channel can neither fetch a file of it nor upload to it`() {
        val id = create("Planning", people = listOf("bob"))
        val picture = upload(id, "secret.png", "image/png", PNG)
        say(id, "for us", listOf(picture.id))

        asPerson("carol") {
            assertThatThrownBy { serving.download(picture.id) }.isInstanceOf(AttachmentNotFoundException::class.java)
            assertThatThrownBy {
                uploads.upload(id, listOf(MockMultipartFile("files", "x.png", "image/png", PNG)))
            }.isInstanceOf(GroupChatNotFoundException::class.java)
            // And she is told nothing by a message that names it: it is not hers to send.
            assertThat(attachments.findById(picture.id).get().groupChatId).isEqualTo(id)
        }
        // Taken out of the channel, a member loses the file with it.
        val bob = chats.membersOf(id).first { it.userId == "bob" }
        graphQlTester.document("""mutation { removeGroupChatMember(id: $id, memberId: ${bob.id}) { id } }""").execute()
        asPerson("bob") {
            assertThatThrownBy { serving.download(picture.id) }.isInstanceOf(AttachmentNotFoundException::class.java)
        }
    }

    @Test
    fun `a file not yet sent is its uploader's alone, and cannot be put on another's message`() {
        val id = create("Planning", people = listOf("bob"))
        val waiting = upload(id, "draft.png", "image/png", PNG)
        // In the composer, a colleague in the same channel cannot open it.
        asPerson("bob") {
            assertThatThrownBy { serving.download(waiting.id) }.isInstanceOf(AttachmentNotFoundException::class.java)
            // Nor claim it with a message of his own: the id is dropped, and the message is the words alone.
            val said = say(id, "stolen?", listOf(waiting.id))
            assertThat(said.attachments).isEmpty()
        }
        assertThat(attachments.findById(waiting.id).get().messageIndex).isNull()

        // A file of another channel is dropped the same way.
        val other = create("Elsewhere")
        val foreign = upload(other, "other.png", "image/png", PNG)
        assertThat(say(id, "wrong place", listOf(foreign.id)).attachments).isEmpty()

        // And the uploader may take it back before it is sent: the row and the bytes both.
        val row = attachments.findById(waiting.id).get()
        uploads.discard(id, waiting.id)
        assertThat(attachments.findById(waiting.id)).isEmpty()
        assertThat(store.exists(row.location)).isFalse()
    }

    @Test
    fun `deleting the channel removes the files, in the store and in the table`() {
        val id = create("Planning")
        val sent = upload(id, "a.png", "image/png", PNG)
        val loose = upload(id, "b.png", "image/png", PNG)
        say(id, "one", listOf(sent.id))
        val locations = attachments.findByGroupChatIdOrderByUploadedAtAsc(id).map { it.location }
        assertThat(locations).hasSize(2)
        assertThat(locations).allSatisfy { assertThat(store.exists(it)).isTrue() }

        graphQlTester.document("""mutation { deleteGroupChat(id: $id) }""").execute().path("deleteGroupChat").entity(Boolean::class.java).isEqualTo(true)

        assertThat(attachments.findById(sent.id)).isEmpty()
        assertThat(attachments.findById(loose.id)).isEmpty()
        assertThat(locations).allSatisfy { assertThat(store.exists(it)).isFalse() }
    }

    @Test
    fun `deleting a message removes its files and no other's`() {
        val id = create("Planning")
        val first = upload(id, "one.png", "image/png", PNG)
        say(id, "one", listOf(first.id))
        val second = upload(id, "two.png", "image/png", PNG)
        say(id, "two", listOf(second.id))
        val gone = attachments.findById(first.id).get().location
        val kept = attachments.findById(second.id).get().location

        chats.markDeleted(id, 0)

        assertThat(attachments.findById(first.id)).isEmpty()
        assertThat(store.exists(gone)).isFalse()
        assertThat(attachments.findById(second.id)).isPresent()
        assertThat(store.exists(kept)).isTrue()
        assertThat(thread(id)[1].attachments.map { it.id }).containsExactly(second.id)
    }

    @Test
    fun `the installation's size limit and its switch hold for a channel as for a chat`() {
        val id = create("Planning")
        val limit = settings.maxFileSizeMb()
        try {
            settings.setMaxFileSizeMb(1, "test")
            val big = ByteArray(1024 * 1024 + 1)
            assertThatThrownBy {
                uploads.upload(id, listOf(MockMultipartFile("files", "big.bin", "application/octet-stream", big)))
            }.isInstanceOf(AttachmentTooLargeException::class.java)
            assertThat(attachments.findByGroupChatIdOrderByUploadedAtAsc(id)).isEmpty()

            settings.setAttachmentsEnabled(false, "test")
            assertThatThrownBy {
                uploads.upload(id, listOf(MockMultipartFile("files", "x.png", "image/png", PNG)))
            }.isInstanceOf(io.mszymanski.orknux.server.attachment.AttachmentsDisabledException::class.java)
        } finally {
            settings.setMaxFileSizeMb(limit.toInt(), "test")
            settings.setAttachmentsEnabled(true, "test")
        }
    }

    @Test
    fun `an agent named in a message is shown its pictures, and told of its other files`() {
        val asked = CopyOnWriteArrayList<String>()
        val endpoint = serve { body ->
            asked += body
            """{"role":"assistant","content":"It is a one pixel picture."}"""
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", agents = listOf(helper to "MENTIONED"))
        val picture = upload(id, "pixel.png", "image/png", PNG)
        val notes = upload(id, "notes.txt", "text/plain", "remember the milk".toByteArray())
        say(id, "@Helper what is this?", listOf(picture.id, notes.id))

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(2) }
        val body = asked.first()
        // The picture went to the model as part of the turn, as a chat's does.
        assertThat(body).contains("image_url").contains("data:image/png;base64,${Base64.getEncoder().encodeToString(PNG)}")
        // Both files are named in what the agent read, and the one that is not a picture has a key its tools read.
        assertThat(body).contains("pixel.png").contains("notes.txt").contains("attachment.${notes.id}")
        assertThat(thread(id)[1].agentId).isEqualTo(helper.toString())
    }

    @Test
    fun `over MCP a picture is sent by its key or as base64, and a read lists each message's files with a link`() {
        val id = create("Planning", people = listOf("bob"))
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        assertThat(tools.specs(scope).first { it.name == "orknux_channel_send" }.parameters.map { it.name }).contains("attachments")

        // By the key of a file the caller keeps.
        val keptFile = json(tools.run(scope, "orknux_keep_file", """{"filename":"chart.png","base64":"${Base64.getEncoder().encodeToString(PNG)}"}"""))
        val key = keptFile["contentKey"].asString()
        val byKey = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"the chart","attachments":[{"contentKey":"$key"}]}"""))
        assertThat(byKey["error"]).isNull()
        assertThat(byKey["attachments"].toList()).hasSize(1)
        assertThat(byKey["attachments"][0]["filename"].asString()).isEqualTo("chart.png")
        assertThat(byKey["attachments"][0]["contentType"].asString()).isEqualTo("image/png")

        // By base64 with a name and type, and with no words at all.
        val byBytes = json(
            tools.run(
                scope, "orknux_channel_send",
                """{"channel":"planning","attachments":[{"base64":"${Base64.getEncoder().encodeToString(PNG)}","filename":"inline.png","contentType":"image/png"}]}""",
            ),
        )
        assertThat(byBytes["error"]).isNull()
        assertThat(byBytes["attachments"][0]["filename"].asString()).isEqualTo("inline.png")

        // A refused attachment sends nothing, and leaves nothing behind it.
        val refused = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"x","attachments":[{"base64":"!!!","filename":"bad.png"}]}"""))
        assertThat(refused["error"].asString()).contains("not readable")
        val noName = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"x","attachments":[{"contentKey":"temp.999999"}]}"""))
        assertThat(noName["error"]).isNotNull()
        assertThat(thread(id)).hasSize(2)
        assertThat(attachments.findByGroupChatIdOrderByUploadedAtAsc(id)).hasSize(2)

        val read = json(tools.run(scope, "orknux_channel_read", """{"channel":"$id"}"""))
        val messages = read["messages"].toList()
        assertThat(messages).hasSize(2)
        val listed = messages[0]["attachments"].toList()
        assertThat(listed).hasSize(1)
        assertThat(listed[0]["filename"].asString()).isEqualTo("chart.png")
        assertThat(listed[0]["size"].asLong()).isEqualTo(PNG.size.toLong())
        val attachmentId = listed[0]["id"].asLong()
        assertThat(listed[0]["url"].asString()).endsWith("/api/attachments/$attachmentId")
        // The link is one a member can open.
        asPerson("bob") { assertThat(serving.download(attachmentId).body).isNotNull() }
        // A message of words alone lists none.
        say(id, "words only")
        val again = json(tools.run(scope, "orknux_channel_read", """{"channel":"$id","after":1}"""))
        assertThat(again["messages"][0]["attachments"].toList()).isEmpty()
    }

    private fun json(text: String): JsonNode = mapper.readTree(text)

    private fun upload(id: Long, name: String, type: String, bytes: ByteArray): ChatAttachmentView {
        @Suppress("UNCHECKED_CAST")
        val said = uploads.upload(id, listOf(MockMultipartFile("files", name, type, bytes))).body as Map<String, List<ChatAttachmentView>>
        return said.getValue("attachments").single()
    }

    private fun say(id: Long, text: String, files: List<Long> = emptyList()): GroupChatMessageView {
        val said = graphQlTester.document(
            """mutation { sendGroupChatMessage(id: $id, text: "$text", attachmentIds: [${files.joinToString(",") { "\"$it\"" }}]) { index content attachments { id filename contentType sizeBytes uploadedBy } } }""",
        ).execute().path("sendGroupChatMessage").entity(Map::class.java).get()
        val carried = (said["attachments"] as List<*>).map { it as Map<*, *> }
        return GroupChatMessageView(
            index = said["index"] as Int, content = said["content"] as String, username = null, agentId = null, authorName = "", at = null,
            attachments = carried.map {
                ChatAttachmentView(
                    (it["id"] as String).toLong(), it["filename"] as String, it["contentType"] as String,
                    (it["sizeBytes"] as Number).toLong(), it["uploadedBy"] as String,
                )
            },
        )
    }

    private fun thread(id: Long): List<GroupChatMessageView> {
        val group = chats.requireMember(id)
        return chats.thread(group).map { GroupChatMessageView.of(it) }
    }

    private fun create(title: String, people: List<String> = emptyList(), agents: List<Pair<Long, String>> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList], agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun <T> asPerson(name: String, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(name, "n/a", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    /** A model that answers each request with the assistant message [reply] gives, as JSON. */
    private fun serve(reply: (String) -> String): String {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val message = reply(body)
            val bytes = """{"choices":[{"message":$message,"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        stub.start()
        server = stub
        return "http://${stub.address.hostString}:${stub.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private fun agent(name: String, modelId: Long): Long {
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "$name", modelId: $modelId }) { id } }""").execute()
        return agentId
    }

    private companion object {
        /** A one-pixel PNG: real bytes, so what is served back can be compared with what went in. */
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==",
        )
    }
}
