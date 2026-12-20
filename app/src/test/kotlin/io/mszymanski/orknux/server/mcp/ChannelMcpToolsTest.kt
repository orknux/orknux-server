package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.groupchat.GroupChat
import io.mszymanski.orknux.server.groupchat.GroupChatLineRepository
import io.mszymanski.orknux.server.groupchat.GroupChatMemberRepository
import io.mszymanski.orknux.server.groupchat.GroupChatRepository
import io.mszymanski.orknux.server.modules.ModuleSwitches
import io.mszymanski.orknux.server.modules.OrknuxModule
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
import org.springframework.mock.web.MockHttpServletRequest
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
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * Channels - group chats and direct conversations - over the MCP tool surface,
 * with the Chat page's own services underneath. What the page may do the tools
 * may do and no more: only a member may read or write, a writing scope is
 * needed for anything that changes a channel, the caller is the signed-in
 * person rather than a name handed in, and marking read is the page's own read
 * receipt rather than a flag of its own.
 */
@SpringBootTest(properties = ["orknux.web.base-url=https://orknux.example.com"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChannelMcpToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val mcp: McpAPI,
    @Autowired val graph: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val members: GroupChatMemberRepository,
    @Autowired val lines: GroupChatLineRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val switches: ModuleSwitches,
    @Autowired val mapper: ObjectMapper,
) {
    private var workspaceId = 0L
    private var modelId = 0L
    private var echoId = 0L
    private var server: HttpServer? = null
    private val replies = ConcurrentLinkedQueue<() -> String>()

    @BeforeEach
    fun setup() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        lines.deleteAll()
        members.deleteAll()
        groups.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mcp-channels-${System.nanoTime()}")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol").forEach { (name, shown) ->
            val held = users.findByUsername(name)
            if (held == null) {
                users.save(AppUser(username = name, displayName = shown, type = UserType.INTERNAL).also { it.resolvedAdmin = true })
            } else if (held.displayName != shown || !held.resolvedAdmin) {
                users.save(held.also { it.displayName = shown; it.resolvedAdmin = true })
            }
        }
        val endpoint = serve()
        val provider = graph.document("""mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""")
            .execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        modelId = graph.document("""mutation { createModel(input: { providerId: $provider, name: "Stub model", modelId: "stub", kind: CHAT }) { id } }""")
            .execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
        echoId = graph.document("""mutation { createAgent(input: { workspaceId: $workspaceId, name: "Echo", type: LLM }) { id } }""")
            .execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graph.document("""mutation { updateAgent(id: $echoId, input: { name: "Echo", modelId: $modelId }) { id } }""").execute().errors().verify()
    }

    @AfterEach
    fun stop() {
        switches.reset()
        server?.stop(0)
    }

    private fun scope(write: Boolean = true) = OrknuxScope(workspaceId, mayWrite = write)
    private fun call(name: String, args: Map<String, Any?> = emptyMap(), write: Boolean = true): JsonNode =
        mapper.readTree(tools.run(scope(write), name, mapper.writeValueAsString(args)))

    /** The real MCP endpoint's dispatch and envelope, not only the service. */
    private fun rpc(name: String, args: Map<String, Any?>): JsonNode {
        val body = mapper.valueToTree<JsonNode>(mapOf(
            "jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mapOf("name" to name, "arguments" to args),
        ))
        val result = mcp.rpc(workspaceId, body, MockHttpServletRequest()).get(30, TimeUnit.SECONDS)
        val text = mapper.valueToTree<JsonNode>(result.body).path("result").path("content").first().path("text").stringValue()
        return mapper.readTree(text)
    }

    private fun create(title: String = "Room", people: List<String> = emptyList(), agents: List<Map<String, Any?>> = emptyList()): Long {
        val made = rpc(ChannelMcpTools.CREATE, mapOf("title" to title, "people" to people, "agents" to agents))
        assertThat(made.has("error")).describedAs(made.toString()).isFalse()
        assertThat(made.path("url").stringValue()).startsWith("https://orknux.example.com/chat/group/")
        return made.path("id").asLong()
    }

    @Test
    fun `create a channel with a person and an agent, say something and read it back`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo", "replies" to "mentioned")))
        val listed = rpc(ChannelMcpTools.CHANNELS, emptyMap())
        val channel = listed.path("channels").values().first { it.path("id").asLong() == id }
        assertThat(channel.path("title").stringValue()).isEqualTo("Design")
        assertThat(channel.path("members").values().map { it.path("name").stringValue() }).contains("Alice Admin", "Bob Builder", "Echo")
        assertThat(channel.path("members").values().first { it.path("agentId").isNumber }.path("mention").stringValue()).isEqualTo("Echo")

        val said = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Where do we stand?"))
        assertThat(said.has("error")).describedAs(said.toString()).isFalse()
        assertThat(said.path("index").asInt()).isZero()

        val read = rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id))
        assertThat(read.path("messages").values().map { it.path("text").stringValue() }).containsExactly("Where do we stand?")
        assertThat(read.path("messages").first().path("who").stringValue()).isEqualTo("Alice Admin")
        // The notices the page draws between the messages: it was started, and said who went in.
        assertThat(read.path("notices").values().map { it.path("text").stringValue() })
            .contains("Alice Admin started the channel")
            .anyMatch { it.contains("added") && it.contains("Bob Builder") && it.contains("Echo") }
        assertThat(read.path("next").asInt()).isEqualTo(1)
        assertThat(rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id, "after" to 1)).path("messages").size()).isZero()
        assertThat(rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id, "notices" to false)).path("notices").size()).isZero()
    }

    @Test
    fun `wait hears what arrives, including an agent answering when it was mentioned`() {
        replies.add { answered("Echo here.") }
        val id = create(agents = listOf(mapOf("agent" to "Echo")))
        val said = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "@Echo your turn"))
        assertThat(said.has("error")).describedAs(said.toString()).isFalse()

        val waited = rpc(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to said.path("index").asInt() + 1, "wait_seconds" to 30))
        assertThat(waited.path("messages").values().map { it.path("text").stringValue() })
            .describedAs(waited.toString()).contains("Echo here.")
        assertThat(waited.path("arrived").values().map { it.path("event").stringValue() }).contains("message")
        // Whoever wrote a line has read it, and an agent has read what it was shown.
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted {
            val read = rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id))
            assertThat(read.path("read").values().map { it.path("name").stringValue() }).contains("Echo", "Alice Admin")
        }
    }

    @Test
    fun `a wait with nothing to hear answers by itself with the same cursor`() {
        val id = create()
        val said = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Only this."))
        val began = System.nanoTime()
        val waited = rpc(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to said.path("index").asInt() + 1, "wait_seconds" to 1))
        assertThat(Duration.ofNanos(System.nanoTime() - began)).isBetween(Duration.ofMillis(800), Duration.ofSeconds(20))
        assertThat(waited.has("error")).describedAs(waited.toString()).isFalse()
        assertThat(waited.path("messages").size()).isZero()
        assertThat(waited.path("next").asInt()).isEqualTo(1)
        assertThat(waited.path("arrived").size()).isZero()
        assertThat(call(ChannelMcpTools.WAIT, mapOf("channel" to id)).path("error").stringValue()).contains("after")
    }

    @Test
    fun `reading a channel is opening it - the unread is told, spent and then only what is new remains`() {
        val id = create(people = listOf("bob"))
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob first.") ) }
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Alice answers.") )
        asPerson("bob") { rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id)) }
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob again.") ) }

        // The first read says what was unread and spends it, the page's own way.
        val read = rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id))
        assertThat(read.path("unreadBefore").asInt()).describedAs(read.toString()).isEqualTo(1)
        assertThat(read.path("unread").asInt()).isZero()
        assertThat(read.path("messages").values().map { it.path("text").stringValue() })
            .containsExactly("Bob first.", "Alice answers.", "Bob again.")
        assertThat(read.path("read").values().map { it.path("username").stringValue() to it.path("index").asInt() })
            .contains("alice" to 2)

        // Read again with nothing new: the same page, nothing left unread.
        val again = rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id))
        assertThat(again.path("unreadBefore").asInt()).isZero()
        assertThat(again.path("next").asInt()).isEqualTo(3)

        // unread_only hands over just what was not read yet, and spends that too.
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob once more.") ) }
        val fresh = rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id, "unread_only" to true))
        assertThat(fresh.path("messages").values().map { it.path("text").stringValue() }).containsExactly("Bob once more.")
        assertThat(fresh.path("next").asInt()).isEqualTo(4)
        assertThat(rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id, "unread_only" to true)).path("messages").size()).isZero()
        assertThat(call(ChannelMcpTools.MESSAGES, mapOf("channel" to id, "unread_only" to "yes")).path("error").stringValue()).contains("unread_only")
    }

    @Test
    fun `marking a channel read is the page's read receipt, shown by the receipt and the unread count`() {
        val id = create(people = listOf("bob"))
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob speaks.")) }
        // Bob wrote it, so he is up to date; Alice has not opened it.
        assertThat(unreadFor(id)).isEqualTo(1)

        val marked = asPerson("alice") { rpc(ChannelMcpTools.MARK_READ, mapOf("channel" to id)) }
        assertThat(marked.has("error")).describedAs(marked.toString()).isFalse()
        assertThat(marked.path("unread").asInt()).isZero()
        // The receipt itself: Alice stands at Bob's message, and it is her own the page draws.
        assertThat(marked.path("read").values().map { it.path("username").stringValue() to it.path("index").asInt() })
            .containsExactly("alice" to 0)
        assertThat(unreadFor(id)).isZero()
        assertThat(call(ChannelMcpTools.MESSAGES, mapOf("channel" to id)).path("unread").asInt()).isZero()
    }

    @Test
    fun `a reaction goes on and comes back, as the page puts one on and takes it off`() {
        val id = create()
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "React to this."))
        val on = rpc(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d"))
        assertThat(on.has("error")).describedAs(on.toString()).isFalse()
        assertThat(on.path("reactions").values().map { it.path("emoji").stringValue() to it.path("name").stringValue() })
            .containsExactly("\ud83d\udc4d" to "Alice Admin")
        assertThat(rpc(ChannelMcpTools.MESSAGES, mapOf("channel" to id)).path("messages").first().path("reactions").values()
            .map { it.path("emoji").stringValue() }).containsExactly("\ud83d\udc4d")

        val off = rpc(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d", "off" to true))
        assertThat(off.path("reactions").size()).describedAs(off.toString()).isZero()
        // One emoji only, and a message there is.
        assertThat(call(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "great")).path("error").stringValue()).contains("emoji")
        assertThat(call(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 9, "emoji" to "\ud83d\udc4d")).path("error").stringValue()).contains("9")
    }

    @Test
    fun `members are added and removed by name and by id, and the last person stays`() {
        val id = create()
        val withBob = call(ChannelMcpTools.ADD_MEMBER, mapOf("channel" to id, "username" to "bob"))
        assertThat(withBob.has("error")).describedAs(withBob.toString()).isFalse()
        val withEcho = call(ChannelMcpTools.ADD_MEMBER, mapOf("channel" to id, "agent" to echoId, "replies" to "judges"))
        assertThat(withEcho.has("error")).describedAs(withEcho.toString()).isFalse()
        assertThat(withEcho.path("members").values().first { it.path("agentId").asLong() == echoId }.path("replies").stringValue()).isEqualTo("JUDGES")
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("bob added to group chat") }

        val bob = withEcho.path("members").values().first { it.path("username").stringValue() == "bob" }.path("id").asLong()
        val without = call(ChannelMcpTools.REMOVE_MEMBER, mapOf("channel" to id, "member" to bob))
        assertThat(without.has("error")).describedAs(without.toString()).isFalse()
        assertThat(without.path("members").values().map { it.path("username").stringValue() }).doesNotContain("bob")
        val alice = call(ChannelMcpTools.CHANNELS).path("channels").values().first { it.path("id").asLong() == id }.path("members").values()
            .first { it.path("username").stringValue() == "alice" }.path("id").asLong()
        assertThat(call(ChannelMcpTools.REMOVE_MEMBER, mapOf("channel" to id, "member" to alice)).path("error").stringValue()).contains("last person")
        // An agent answers when it is named unless the channel says otherwise.
        assertThat(call(ChannelMcpTools.ADD_MEMBER, mapOf("channel" to id, "agent" to "Echo")).path("members").values()
            .first { it.path("agentId").asLong() == echoId }.path("replies").stringValue()).isEqualTo("MENTIONED")
        assertThat(call(ChannelMcpTools.ADD_MEMBER, mapOf("channel" to id, "agent" to "Nobody")).path("error").stringValue()).contains("no agent")
        assertThat(call(ChannelMcpTools.ADD_MEMBER, mapOf("channel" to id)).path("error").stringValue()).contains("username or agent")
    }

    @Test
    fun `only a member may read or write, and nobody may act as a name they hand in`() {
        val id = create()
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        val other = requireNotNull(groups.save(GroupChat(
            workspaceId = elsewhere, conversationId = java.util.UUID.randomUUID().toString(), title = "Elsewhere", createdBy = "alice",
        )).id)
        for ((name, args) in listOf(
            ChannelMcpTools.MESSAGES to mapOf("channel" to other),
            ChannelMcpTools.WAIT to mapOf("channel" to other, "after" to 0),
            ChannelMcpTools.SEND to mapOf("channel" to other, "message" to "hi"),
            ChannelMcpTools.MARK_READ to mapOf("channel" to other),
            ChannelMcpTools.REACT to mapOf("channel" to other, "message" to 0, "emoji" to "\ud83d\udc4d"),
            ChannelMcpTools.REMOVE_MEMBER to mapOf("channel" to other, "member" to 1),
        )) {
            assertThat(call(name, args).path("error").stringValue()).describedAs(name).contains("No group chat")
        }
        // Which channels are listed is who the caller is in: Bob sees nothing of Alice's.
        assertThat(asPerson("bob") { call(ChannelMcpTools.CHANNELS) }.path("channels").values().map { it.path("id").asLong() }).doesNotContain(id)
        assertThat(mapper.readTree(tools.run(OrknuxScope(workspaceId, mayWrite = true, actor = "Echo"), ChannelMcpTools.CHANNELS, "{}"))
            .path("error").asString()).describedAs("an agent's actor must not borrow a person's channels").contains("signed-in person")
    }

    @Test
    fun `a reading scope leaves the writing tools out and refuses them, and Channels switched off refuses all of them`() {
        val id = create()
        val reads = listOf(ChannelMcpTools.CHANNELS, ChannelMcpTools.MESSAGES, ChannelMcpTools.WAIT)
        val writes = listOf(ChannelMcpTools.SEND, ChannelMcpTools.REACT, ChannelMcpTools.MARK_READ, ChannelMcpTools.CREATE,
            ChannelMcpTools.ADD_MEMBER, ChannelMcpTools.REMOVE_MEMBER)
        assertThat(tools.specs(scope(false)).map { it.name }).containsAll(reads).doesNotContainAnyElementsOf(writes)
        writes.forEach { assertThat(call(it, mapOf("channel" to id, "message" to "x", "title" to "t"), write = false).path("error").stringValue()).contains("not change") }
        (reads + writes).forEach { assertThat(tools.moduleOf(it)).describedAs(it).isEqualTo(OrknuxModule.GROUP_CHATS) }

        switches.set("chat.groups", false, "alice")
        assertThat(tools.specs(scope()).map { it.name }).doesNotContainAnyElementsOf(reads + writes)
        assertThat(call(ChannelMcpTools.CHANNELS).path("error").stringValue()).contains("switched off by the administrator")
        switches.set("chat.groups", true, "alice")
        assertThat(call(ChannelMcpTools.CHANNELS).has("error")).isFalse()
    }

    private fun unreadFor(id: Long): Int =
        call(ChannelMcpTools.CHANNELS).path("channels").values().first { it.path("id").asLong() == id }.path("unread").asInt()

    /** [name] signs in for the block, as the page would for the person at that keyboard. */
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

    private fun answered(text: String) = """{"choices":[{"message":{"role":"assistant","content":"$text"}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}"""

    /** Answers an agent's turn; anything else - a judgement, a completion - is told no. */
    private fun serve(): String {
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        made.createContext("/chat/completions") { exchange ->
            exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = (replies.poll()?.invoke() ?: answered("NO")).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        made.start()
        server = made
        return "http://${made.address.hostString}:${made.address.port}"
    }
}
