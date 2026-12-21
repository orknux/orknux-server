package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import tools.jackson.databind.ObjectMapper

/**
 * Threads in channels: a message of a channel may be a reply under another,
 * and an agent asked in a thread answers in it, reading only it. A direct
 * conversation has none.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatThreadTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    /** What the stub model was asked, in order. */
    private val asked = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        news.deleteAll()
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
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `a reply is stored under the message it answers, counted there, and a reply to a reply joins the same thread`() {
        val id = create("Planning", people = listOf("bob"))
        val root = say(id, "what do we ship?")
        val elsewhere = say(id, "unrelated")
        val reply = say(id, "the parser", parent = root)
        val deeper = say(id, "and the docs", parent = reply)

        val thread = messages(id)
        assertThat(thread.map { it["parentIndex"] }).containsExactly(null, null, root, root)
        // Counted on the message that opened it, and nowhere else.
        assertThat(thread.map { it["replyCount"] }).containsExactly(2, 0, 0, 0)
        assertThat(listOf(root, elsewhere, reply, deeper)).containsExactly(0, 1, 2, 3)

        // A message sent without a parent, as every client before this one sends it, is the channel's own.
        assertThat(thread[1]["parentIndex"]).isNull()
    }

    @Test
    fun `a reply to a place nothing was said at is refused, and writes nothing`() {
        val id = create("Planning")
        say(id, "hello")
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "lost", parentIndex: 7) { index } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatMessageNotFound")
        }
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "lost", parentIndex: -1) { index } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatMessageNotFound")
        }
        assertThat(messages(id)).hasSize(1)
    }

    @Test
    fun `somebody who is not in the channel cannot reply in it`() {
        val id = create("Planning", people = listOf("bob"))
        val root = say(id, "hi")
        asPerson("carol") {
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "let me in", parentIndex: $root) { index } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }
        asPerson("bob") {
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "yes", parentIndex: $root) { parentIndex } }""").execute()
                .path("sendGroupChatMessage.parentIndex").entity(Int::class.java).isEqualTo(root)
        }
    }

    @Test
    fun `a direct conversation has no threads, and refuses a reply rather than storing it as a message`() {
        val id = graphQlTester.document("""mutation { startDirectChat(workspaceId: $workspaceId, username: "bob") { id } }""").execute()
            .path("startDirectChat.id").entity(Long::class.java).get()
        val first = say(id, "hello Bob")

        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "a reply", parentIndex: $first) { index } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatNoThreads")
        }
        // Written nowhere: the conversation still holds the one line.
        assertThat(messages(id).map { it["content"] }).containsExactly("hello Bob")
        // And it speaks as before without a parent.
        say(id, "still talking")
        assertThat(messages(id).map { it["parentIndex"] }).containsExactly(null, null)
    }

    @Test
    fun `an agent named in a thread answers in that thread and reads only it`() {
        val endpoint = serve { body ->
            when {
                body.contains("You are Named,") -> "Answered in the thread."
                else -> "?"
            }
        }
        val named = agent("Named", model(endpoint))
        val id = create("Room", agents = listOf(named to "MENTIONED"))

        val root = say(id, "topic: the release plan")
        say(id, "elsewhere chatter nobody asked about")
        say(id, "@Named thoughts on the plan?", parent = root)

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val agentLines = messages(id).filter { it["agentId"] != null }
            assertThat(agentLines).hasSize(1)
            assertThat(agentLines.single()["content"]).isEqualTo("Answered in the thread.")
            // Under the message that opened the thread, not at the end of the channel.
            assertThat(agentLines.single()["parentIndex"]).isEqualTo(root)
        }
        val turn = asked.first { it.contains("You are Named,") }
        assertThat(turn).contains("topic: the release plan").contains("thoughts on the plan")
        assertThat(turn).doesNotContain("elsewhere chatter")
        assertThat(turn).contains("in a thread under #$root")
        assertThat(messages(id).first { it["index"] == root }["replyCount"]).isEqualTo(2)
    }

    /** Under what it was asked, as a thread: a quote beside it in the channel read as a thread and was not one (alice, rc.14). */
    @Test
    fun `an agent named in the channel answers in the thread of the message that named it`() {
        val endpoint = serve { body -> if (body.contains("You are Named,")) "Here." else "?" }
        val named = agent("Named", model(endpoint))
        val id = create("Room", agents = listOf(named to "MENTIONED"))

        val asking = say(id, "@Named are you there?")

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val agentLines = messages(id).filter { it["agentId"] != null }
            assertThat(agentLines.map { it["content"] }).containsExactly("Here.")
            assertThat(agentLines.single()["parentIndex"]).isEqualTo(asking)
        }
        assertThat(messages(id).first { it["index"] == asking }["replyCount"]).isEqualTo(1)
    }

    @Test
    fun `a reply that quotes is a line of the channel, and a reply in a thread may quote too`() {
        val id = create("Planning", people = listOf("bob"))
        val root = say(id, "what do we ship?")
        val quoting = say(id, "the parser, I think", quote = root)
        val inThread = say(id, "agreed on the parser", parent = root, quote = quoting)

        val thread = graphQlTester.document("""{ groupChatMessages(id: $id) { index parentIndex replyCount quote { index } } }""").execute()
            .path("groupChatMessages").entityList(Map::class.java).get()
        // The quote-reply stays in the channel, its card pointing at what it answers; only the thread reply is under root.
        assertThat(thread.map { it["parentIndex"] }).containsExactly(null, null, root)
        assertThat(thread.map { (it["quote"] as Map<*, *>?)?.get("index") }).containsExactly(null, root, quoting)
        assertThat(thread.map { it["replyCount"] }).containsExactly(1, 0, 0)
        assertThat(inThread).isEqualTo(2)
    }

    @Test
    fun `an agent named in the channel reads the channel, not the other threads under it`() {
        val endpoint = serve { body -> if (body.contains("You are Named,")) "Channel answer." else "?" }
        val named = agent("Named", model(endpoint))
        val id = create("Room", agents = listOf(named to "MENTIONED"))

        val root = say(id, "topic: the release plan")
        say(id, "a side remark kept in its thread", parent = root)
        val asking = say(id, "@Named what is the plan?")

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val agentLines = messages(id).filter { it["agentId"] != null }
            assertThat(agentLines.map { it["content"] }).containsExactly("Channel answer.")
            assertThat(agentLines.single()["parentIndex"]).isEqualTo(asking)
        }
        val turn = asked.first { it.contains("You are Named,") }
        assertThat(turn).contains("topic: the release plan").contains("what is the plan")
        assertThat(turn).doesNotContain("a side remark")
    }

    @Test
    fun `a reply in a thread tells those who wrote in it, once each, and nobody for a message of the channel`() {
        val id = create("Planning", people = listOf("bob", "carol"))
        val root = asPerson("bob") { say(id, "who takes the parser?") }
        asPerson("carol") { say(id, "I can", parent = root) }
        // Bob opened the thread: told of Carol's reply. Alice has not written in it and is not.
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).isEmpty()

        // Alice replies naming Carol: Carol is told by the mention, once, and Bob by the thread.
        say(id, "thanks @carol", parent = root)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(2)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob").first().link).endsWith("/chat/group/$id?message=2")

        // A message of the channel itself tells nobody in the thread.
        news.deleteAll()
        say(id, "unrelated")
        assertThat(news.findAll()).isEmpty()
    }

    @Test
    fun `over MCP, thread replies in a thread and a read says which thread each message is in`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "what do we ship?")
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)

        val sent = mapper.readTree(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"the parser","thread":0}"""))
        assertThat(sent["error"]).isNull()
        assertThat(sent["thread"].asInt()).isEqualTo(0)
        assertThat(mapper.readTree(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"x","thread":"later"}"""))["error"].asString())
            .contains("thread is a message id")

        val read = mapper.readTree(tools.run(scope, "orknux_channel_read", """{"channel":"$id"}"""))["messages"].toList()
        assertThat(read.map { it["id"].asInt() }).containsExactly(0, 1)
        assertThat(read[0]["replies"].asInt()).isEqualTo(1)
        assertThat(read[0]["thread"].isNull).isTrue()
        assertThat(read[1]["thread"].asInt()).isEqualTo(0)
    }

    private fun create(title: String, people: List<String> = emptyList(), agents: List<Pair<Long, String>> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList], agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    /** Says [text], as a reply under [parent] and quoting [quote] where those are given; the place it took. */
    private fun say(id: Long, text: String, parent: Int? = null, quote: Int? = null): Int {
        val under = parent?.let { ", parentIndex: $it" }.orEmpty() + quote?.let { ", replyTo: $it" }.orEmpty()
        return graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text"$under) { index } }""").execute()
            .path("sendGroupChatMessage.index").entity(Int::class.java).get()
    }

    private fun messages(id: Long): List<Map<*, *>> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { index content agentId parentIndex replyCount } }""").execute()
            .path("groupChatMessages").entityList(Map::class.java).get()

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

    /** A model that answers whatever [reply] says to the request it was sent. */
    private fun serve(reply: (String) -> String): String {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            asked += body
            val answer = reply(body).replace("\"", "\\\"")
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"$answer"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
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
}
