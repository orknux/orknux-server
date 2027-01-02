package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ToolCall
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
 * The rest of a channel over the MCP tool surface, next to the reading and the sending the release
 * already has, with the Chat page's own services underneath all of it. What the page may do the tools may
 * do and no more: only a member may read or write, a writing scope is needed for anything that changes a
 * channel, the caller is the signed-in person rather than a name handed in, and a wait hears what a page
 * following the channel would hear.
 *
 * Reading a channel and sending to one - with a quote, attachments and a group mention - are tested by
 * the page's own tests ([io.mszymanski.orknux.server.groupchat.GroupChatQuoteTest],
 * [io.mszymanski.orknux.server.groupchat.GroupChatAttachmentTest],
 * [io.mszymanski.orknux.server.groupchat.GroupChatGroupMentionTest]) against these same tools, so they
 * are not said again here except where a new tool leans on them.
 */
@SpringBootTest(properties = ["orknux.web.base-url=https://orknux.example.com"])
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChannelMcpToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val agentTools: io.mszymanski.orknux.server.chat.AgentTools,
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
    @Autowired val hub: io.mszymanski.orknux.server.groupchat.GroupChatHub,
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

    /** A channel through the tool that makes one, so the answer's own shape is what the rest is built on. */
    private fun create(title: String = "Room", people: List<String> = emptyList(), agents: List<Map<String, Any?>> = emptyList()): Long {
        val made = rpc(ChannelMcpTools.CREATE, mapOf("title" to title, "people" to people, "agents" to agents))
        assertThat(made.has("error")).describedAs(made.toString()).isFalse()
        assertThat(made.path("url").stringValue()).startsWith("https://orknux.example.com/chat/group/")
        return made.path("id").asLong()
    }

    private fun read(id: Long, after: Long? = null): JsonNode =
        rpc(ChannelMcpTools.READ, if (after == null) mapOf("channel" to id) else mapOf("channel" to id, "after" to after))

    @Test
    fun `create a channel with a person and an agent, list it, say something and read it back`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo", "replies" to "mentioned")))
        val channel = rpc(ChannelMcpTools.CHANNELS, emptyMap()).path("channels").values().first { it.path("id").asLong() == id }
        assertThat(channel.path("name").stringValue()).isEqualTo("Design")
        assertThat(channel.path("members").values().map { it.path("name").stringValue() }).contains("Alice Admin", "Bob Builder", "Echo")
        assertThat(channel.path("members").values().first { it.path("agentId").isNumber }.path("mention").stringValue()).isEqualTo("Echo")
        assertThat(channel.path("url").stringValue()).isEqualTo("https://orknux.example.com/chat/group/$id")

        val said = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Where do we stand?"))
        assertThat(said.has("error")).describedAs(said.toString()).isFalse()
        assertThat(said.path("id").asInt()).isZero()

        // The release's read: the message, its author, and the cursor its id is.
        val page = read(id)
        assertThat(page.path("messages").values().map { it.path("text").stringValue() }).containsExactly("Where do we stand?")
        assertThat(page.path("messages").first().path("author").path("name").stringValue()).isEqualTo("Alice Admin")
        assertThat(page.path("next").asInt()).isZero()
        assertThat(read(id, 0).path("messages").size()).isZero()
        // A channel is found by its name as well as by its id, as it is on the page.
        assertThat(rpc(ChannelMcpTools.READ, mapOf("channel" to "Design")).path("messages").values()
            .map { it.path("text").stringValue() }).containsExactly("Where do we stand?")
    }

    /**
     * A quote-reply to a message in a thread stays in that thread: a client that knows nothing of threads answered
     * a thread's question in the channel (alice, rc.14). Naming a thread outright still wins, and a quote of a
     * channel message is still said in the channel.
     */
    @Test
    fun `a reply to a message in a thread stays in that thread`() {
        val id = create("Threads", people = listOf("bob"))
        // Something before it, so the thread's id is not 0 - which an absent field would also read as.
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Morning"))
        val root = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Opening")).path("id").asInt()
        val inThread = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Can you see this?", "thread" to root)).path("id").asInt()

        val answered = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Yes", "reply_to" to inThread))
        assertThat(answered.has("error")).describedAs(answered.toString()).isFalse()
        assertThat(root).isPositive()
        assertThat(answered.path("thread").isNumber && answered.path("thread").asInt() == root).describedAs(answered.toString()).isTrue()

        val inChannel = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "About the opening", "reply_to" to root))
        assertThat(inChannel.path("thread").isNull || inChannel.path("thread").isMissingNode).describedAs(inChannel.toString()).isTrue()
    }

    @Test
    fun `wait hears what arrives, including an agent answering when it was mentioned`() {
        replies.add { answered("Echo here.") }
        val id = create(agents = listOf(mapOf("agent" to "Echo")))
        val said = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "@Echo your turn"))
        assertThat(said.has("error")).describedAs(said.toString()).isFalse()

        // Chained on the cursor the send handed back, so the wait is asked for what came after what
        // the caller just said. From -1 the wait would be right to answer at once with the whole
        // thread - which is where the caller's own message is and the agent's answer is not yet.
        val waited = rpc(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to said.path("id").asLong(), "wait_seconds" to 30))
        assertThat(waited.path("messages").values().map { it.path("text").stringValue() })
            .describedAs(waited.toString()).contains("Echo here.")
        assertThat(waited.path("arrived").values().map { it.path("event").stringValue() }).contains("message")
        // The cursor a wait returns is the one the read takes back, unchanged in currency.
        assertThat(read(id, waited.path("next").asLong()).path("messages").size()).isZero()
        // Whoever was shown a line has read it: the agent's receipt moves under what it was shown, which is
        // how a channel says who is still catching up. Asked of the page's own query, not of a tool.
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(receipts(id).map { it.path("name").stringValue() }).contains("Echo")
        }
    }

    @Test
    fun `a wait with nothing to hear answers by itself with the same cursor`() {
        val id = create()
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Only this."))
        val began = System.nanoTime()
        val waited = rpc(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to 0, "wait_seconds" to 1))
        assertThat(Duration.ofNanos(System.nanoTime() - began)).isBetween(Duration.ofMillis(800), Duration.ofSeconds(20))
        assertThat(waited.has("error")).describedAs(waited.toString()).isFalse()
        assertThat(waited.path("messages").size()).isZero()
        // Nothing new, so the cursor has not moved, and nothing was heard.
        assertThat(waited.path("next").asInt()).isZero()
        assertThat(waited.path("arrived").size()).isZero()
        assertThat(waited.path("unread").asInt()).isZero()
        assertThat(call(ChannelMcpTools.WAIT, mapOf("channel" to id)).path("error").stringValue()).contains("after")
        assertThat(call(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to 0, "wait_seconds" to 9999)).path("error").stringValue()).contains("wait_seconds")
    }

    @Test
    fun `reading is opening it, and marking read spends the unread without the messages`() {
        val id = create(people = listOf("bob"))
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob first.")) }
        // Bob wrote it, so he is up to date; Alice has not opened it.
        assertThat(unreadFor(id, "alice")).isEqualTo(1)

        // The tool of the receipt alone: Alice stands at Bob's message and it is her own the page draws.
        val marked = asPerson("alice") { rpc(ChannelMcpTools.MARK_READ, mapOf("channel" to id)) }
        assertThat(marked.has("error")).describedAs(marked.toString()).isFalse()
        assertThat(marked.path("unread").asInt()).isZero()
        assertThat(marked.path("read").values().map { it.path("username").stringValue() to it.path("index").asInt() })
            .containsExactly("alice" to 0)
        assertThat(unreadFor(id, "alice")).isZero()

        // And the read does the same thing as it hands the messages over.
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Bob again.") ) }
        assertThat(unreadFor(id, "alice")).isEqualTo(1)
        val page = asPerson("alice") { read(id) }
        assertThat(page.path("messages").values().map { it.path("text").stringValue() })
            .containsExactly("Bob first.", "Bob again.")
        assertThat(page.path("next").asInt()).isEqualTo(1)
        assertThat(unreadFor(id, "alice")).isZero()
        // The read says how much was unread as it began and where the receipt came to rest. One, not
        // two: she had already marked Bob's first message read, and a plain read hands over the page
        // from a cursor of its own rather than from her receipt - which is what `unread_only` is for.
        assertThat(page.path("unreadBefore").asInt()).isEqualTo(1)
        assertThat(page.path("read").values().map { it.path("username").stringValue() to it.path("index").asInt() })
            .containsExactly("alice" to 1)

        /*
         * Only what was unread, from the receipt rather than from a cursor: Bob says one more thing
         * while Alice has nothing unread of her own, and she asks for just that. `after` cannot say
         * this without her remembering where she left off, which is the whole reason a channel keeps
         * a receipt.
         */
        asPerson("bob") { rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "And one more.") ) }
        assertThat(unreadFor(id, "alice")).isEqualTo(1)
        val only = asPerson("alice") { rpc(ChannelMcpTools.READ, mapOf("channel" to id, "unread_only" to true)) }
        assertThat(only.path("messages").values().map { it.path("text").stringValue() })
            .describedAs(only.toString()).containsExactly("And one more.")
        assertThat(only.path("unreadBefore").asInt()).isEqualTo(1)
        assertThat(only.path("next").asInt()).isEqualTo(2)
        assertThat(unreadFor(id, "alice")).isZero()
        // Nothing unread now, so the same call again answers with an empty page and the cursor unmoved.
        val again = asPerson("alice") { rpc(ChannelMcpTools.READ, mapOf("channel" to id, "unread_only" to true)) }
        assertThat(again.path("messages").size()).isZero()
        assertThat(again.path("unreadBefore").asInt()).isZero()
        assertThat(again.path("next").asInt()).isEqualTo(2)
    }

    @Test
    fun `a reaction goes on and comes back, as the page puts one on and takes it off`() {
        val id = create()
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "React to this."))
        val on = rpc(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d"))
        assertThat(on.has("error")).describedAs(on.toString()).isFalse()
        assertThat(on.path("reactions").values().map { it.path("emoji").stringValue() to it.path("name").stringValue() })
            .containsExactly("\ud83d\udc4d" to "Alice Admin")
        // Inline in the read, the same answer and no tool of its own.
        assertThat(read(id).path("messages").first().path("reactions").values().map { it.path("emoji").stringValue() })
            .containsExactly("\ud83d\udc4d")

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
            ChannelMcpTools.READ to mapOf("channel" to other.toString()),
            ChannelMcpTools.WAIT to mapOf("channel" to other, "after" to -1),
            ChannelMcpTools.SEND to mapOf("channel" to other.toString(), "message" to "hi"),
            ChannelMcpTools.MARK_READ to mapOf("channel" to other.toString()),
            ChannelMcpTools.REACT to mapOf("channel" to other.toString(), "message" to 0, "emoji" to "\ud83d\udc4d"),
            ChannelMcpTools.REMOVE_MEMBER to mapOf("channel" to other.toString(), "member" to 1),
            ChannelMcpTools.ADD_MEMBER to mapOf("channel" to other.toString(), "username" to "carol"),
        )) {
            assertThat(call(name, args).path("error").stringValue()).describedAs(name).contains("no channel")
        }
        // Which channels are listed is who the caller is in: Bob sees nothing of Alice's.
        assertThat(asPerson("bob") { call(ChannelMcpTools.CHANNELS) }.path("channels").values().map { it.path("id").asLong() }).doesNotContain(id)
        assertThat(mapper.readTree(tools.run(OrknuxScope(workspaceId, mayWrite = true, actor = "Echo"), ChannelMcpTools.CHANNELS, "{}"))
            .path("error").asString()).describedAs("an agent's actor must not borrow a person's channels").contains("signed-in person")
    }

    @Test
    fun `search finds matching messages by text or author without moving the read receipt`() {
        val id = create()
        call(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Deploying Release 1.7.1 today"))
        call(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Nothing to see here"))
        val hit = call(ChannelMcpTools.SEARCH, mapOf("channel" to id, "query" to "release 1.7.1"))
        assertThat(hit.path("count").asInt()).isEqualTo(1)
        assertThat(hit.path("messages")[0].path("text").stringValue()).contains("Release 1.7.1")

        val byAuthor = call(ChannelMcpTools.SEARCH, mapOf("channel" to id, "query" to "alice"))
        assertThat(byAuthor.path("count").asInt()).isEqualTo(2)

        val empty = call(ChannelMcpTools.SEARCH, mapOf("channel" to id, "query" to "no-such-phrase"))
        assertThat(empty.path("count").asInt()).isEqualTo(0)
        assertThat(empty.path("messages")).isEmpty()
    }

    fun `a reading scope leaves the writing tools out and refuses them, and Channels switched off refuses all of them`() {
        val id = create()
        val reads = listOf(ChannelMcpTools.CHANNELS, ChannelMcpTools.READ, ChannelMcpTools.SEARCH, ChannelMcpTools.WAIT)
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

    /** Who has read how far, straight off the page's own query. */
    private fun receipts(id: Long): List<JsonNode> =
        graph.document("""{ groupChatReads(id: $id) { name index username } }""")
            .execute().errors().verify().path("groupChatReads").entityList(JsonNode::class.java).get()

    private fun unreadFor(id: Long, who: String): Int =
        asPerson(who) { call(ChannelMcpTools.CHANNELS) }.path("channels").values()
            .first { it.path("id").asLong() == id }.path("unread").asInt()

    /** Through [AgentTools], as a round runs it: who the agent is comes from its own call and from nothing it says. */
    private fun asEcho(name: String, args: Map<String, Any?> = emptyMap()): JsonNode {
        val echo = agents.findById(echoId).orElseThrow()
        if (!echo.orknuxAccess) agents.save(echo.also { it.orknuxAccess = true })
        return mapper.readTree(agentTools.run(echo, ToolCall(id = "c1", name = name, arguments = mapper.writeValueAsString(args))))
    }

    @Test
    fun `a file sent in a channel is read - text in windows, a picture as a picture, the rest by key - and only there`() {
        val id = create("Files", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo")))
        val other = create("Elsewhere", people = listOf("bob"))
        val csv = "name,hours\n" + (1..3000).joinToString("\n") { "person$it,$it" }
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==")
        val sent = rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "the timesheet", "attachments" to listOf(
            mapOf("base64" to java.util.Base64.getEncoder().encodeToString(csv.toByteArray()), "filename" to "hours.csv", "contentType" to "text/csv"),
            mapOf("base64" to java.util.Base64.getEncoder().encodeToString(png), "filename" to "dot.png", "contentType" to "image/png"),
            mapOf("base64" to java.util.Base64.getEncoder().encodeToString(byteArrayOf(80, 75, 3, 4, 1, 2, 3)), "filename" to "book.xlsx", "contentType" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        )))
        assertThat(sent.has("error")).describedAs(sent.toString()).isFalse()
        val files = read(id).path("messages").values().single().path("attachments").values().associate { it.path("filename").stringValue() to it.path("id").asLong() }
        rpc(ChannelMcpTools.SEND, mapOf("channel" to other, "message" to "not here", "attachments" to listOf(
            mapOf("base64" to java.util.Base64.getEncoder().encodeToString("secret".toByteArray()), "filename" to "other.txt", "contentType" to "text/plain"),
        )))
        val elsewhere = read(other).path("messages").values().single().path("attachments").values().single().path("id").asLong()

        // The CSV whole, window after window, to the last byte.
        val first = rpc(ChannelMcpTools.ATTACHMENT, mapOf("channel" to id, "attachment" to files.getValue("hours.csv"), "max_chars" to 10_000))
        assertThat(first.path("attachment").path("contentType").stringValue()).isEqualTo("text/csv")
        assertThat(first.path("length").asInt()).isEqualTo(csv.length)
        var text = first.path("text").stringValue()
        var next = first.path("nextOffset")
        while (!next.isNull) {
            val more = rpc(ChannelMcpTools.ATTACHMENT, mapOf("channel" to id, "attachment" to files.getValue("hours.csv"), "offset" to next.asInt(), "max_chars" to 10_000))
            text += more.path("text").stringValue()
            next = more.path("nextOffset")
        }
        assertThat(text).isEqualTo(csv)

        // A picture comes back as MCP image content.
        val body = mapper.valueToTree<JsonNode>(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call",
            "params" to mapOf("name" to ChannelMcpTools.ATTACHMENT, "arguments" to mapOf("channel" to id, "attachment" to files.getValue("dot.png")))))
        val content = mapper.valueToTree<JsonNode>(mcp.rpc(workspaceId, body, MockHttpServletRequest()).get(30, TimeUnit.SECONDS).body).path("result").path("content")
        assertThat(content.values().map { it.path("type").stringValue() }).contains("image")
        assertThat(content.values().first { it.path("type").stringValue() == "image" }.path("data").stringValue())
            .isEqualTo(java.util.Base64.getEncoder().encodeToString(png))

        // A spreadsheet is kept by key, for a tool that reads one.
        val book = rpc(ChannelMcpTools.ATTACHMENT, mapOf("channel" to id, "attachment" to files.getValue("book.xlsx")))
        assertThat(book.path("key").stringValue()).isEqualTo("attachment.${files.getValue("book.xlsx")}")
        assertThat(book.has("text")).isFalse()

        // An agent in the channel reads the CSV as well; a file of a channel neither is reading is absent.
        val echoed = asEcho(ChannelMcpTools.ATTACHMENT, mapOf("channel" to "Files", "attachment" to files.getValue("hours.csv"), "max_chars" to 20))
        assertThat(echoed.path("text").stringValue()).isEqualTo(csv.take(20))
        assertThat(rpc(ChannelMcpTools.ATTACHMENT, mapOf("channel" to id, "attachment" to elsewhere)).path("error").stringValue())
            .contains("There is no attachment $elsewhere in Files")
        assertThat(asEcho(ChannelMcpTools.ATTACHMENT, mapOf("channel" to "Elsewhere", "attachment" to elsewhere)).path("error").stringValue())
            .contains("no channel Elsewhere you are a member of")

        // Deleted with its message, it is gone here too.
        graph.document("""mutation { deleteGroupChatMessage(id: $id, index: 0) { index } }""").execute().errors().verify()
        assertThat(rpc(ChannelMcpTools.ATTACHMENT, mapOf("channel" to id, "attachment" to files.getValue("hours.csv"))).path("error").stringValue())
            .contains("There is no attachment")
    }

    @Test
    fun `an agent lists, reads and posts in the channel it is in, as itself, from anywhere it works`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo")))
        val closed = create("Closed", people = listOf("bob"))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Morning all"))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to closed, "message" to "Not for Echo"))

        // Only its own, though the person it is talking to is in both.
        val listed = asEcho(ChannelMcpTools.CHANNELS).path("channels").values()
        assertThat(listed.map { it.path("name").stringValue() }).containsExactly("Design")
        assertThat(listed.single().path("unread").asInt()).isEqualTo(1)
        assertThat(asEcho(ChannelMcpTools.READ, mapOf("channel" to "Design")).path("messages").values().map { it.path("text").stringValue() })
            .containsExactly("Morning all")
        assertThat(asEcho(ChannelMcpTools.CHANNELS).path("channels").values().single().path("unread").asInt()).isZero()

        val sent = asEcho(ChannelMcpTools.SEND, mapOf("channel" to "design", "message" to "@bob #139 is filed", "reply_to" to 0))
        assertThat(sent.has("error")).describedAs(sent.toString()).isFalse()
        val posted = read(id, 0).path("messages").values().single()
        assertThat(posted.path("author").path("kind").stringValue()).isEqualTo("agent")
        assertThat(posted.path("author").path("name").stringValue()).isEqualTo("Echo")
        assertThat(posted.path("text").stringValue()).isEqualTo("@bob #139 is filed")
        assertThat(posted.path("quote").path("author").stringValue()).isEqualTo("Alice Admin")
        assertThat(asEcho(ChannelMcpTools.SEARCH, mapOf("channel" to id, "query" to "#139")).path("count").asInt()).isEqualTo(1)
        assertThat(asEcho(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d")).path("reactions").size()).isEqualTo(1)

        // A wait answers with what a person says next, and by itself where nobody does.
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Thanks"))
        assertThat(asEcho(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to 1, "wait_seconds" to 5)).path("messages").values()
            .map { it.path("text").stringValue() }).containsExactly("Thanks")
        assertThat(asEcho(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to 2, "wait_seconds" to 1)).path("messages").size()).isZero()
    }

    /** [asEcho] waiting on a thread of its own, begun by the time this returns. */
    private fun echoWaits(id: Long, after: Int, seconds: Int): java.util.concurrent.CompletableFuture<JsonNode> {
        val waiting = java.util.concurrent.CompletableFuture.supplyAsync {
            asEcho(ChannelMcpTools.WAIT, mapOf("channel" to id, "after" to after, "wait_seconds" to seconds))
        }
        val until = System.nanoTime() + 5_000_000_000
        while (hub.following(id) == 0 && System.nanoTime() < until) Thread.sleep(10)
        assertThat(hub.following(id)).describedAs("the wait has begun").isEqualTo(1)
        return waiting
    }

    @Test
    fun `an agent taken out of a channel while it waits is told so, hears nothing said since, and leaves no receipt`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo")))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Morning all"))
        asEcho(ChannelMcpTools.READ, mapOf("channel" to id))
        val waiting = echoWaits(id, after = 0, seconds = 10)
        val member = requireNotNull(members.findByGroupChatIdAndAgentId(id, echoId)?.id)
        call(ChannelMcpTools.REMOVE_MEMBER, mapOf("channel" to id, "member" to member))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Now it is gone"))

        val heard = waiting.get(15, java.util.concurrent.TimeUnit.SECONDS)
        assertThat(heard.path("error").stringValue()).contains("not a member of Design any more")
        assertThat(heard.toString()).doesNotContain("Now it is gone")
        assertThat(members.findByGroupChatIdAndAgentId(id, echoId)).isNull()
    }

    @Test
    fun `an agent taken out of a channel that is then deleted hears that it is gone and nothing else`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo")))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Morning all"))
        val waiting = echoWaits(id, after = 0, seconds = 10)
        val member = requireNotNull(members.findByGroupChatIdAndAgentId(id, echoId)?.id)
        call(ChannelMcpTools.REMOVE_MEMBER, mapOf("channel" to id, "member" to member))
        rpc(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d"))
        graph.document("""mutation { deleteGroupChat(id: $id) }""").execute().errors().verify()

        val heard = waiting.get(15, java.util.concurrent.TimeUnit.SECONDS)
        assertThat(heard.path("deleted").asBoolean()).isTrue()
        assertThat(heard.propertyNames()).containsExactlyInAnyOrder("channel", "deleted")
    }

    @Test
    fun `an agent's wait tells of a reaction with no message beside it`() {
        val id = create("Design", people = listOf("bob"), agents = listOf(mapOf("agent" to "Echo")))
        rpc(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Morning all"))
        val waiting = echoWaits(id, after = 0, seconds = 2)
        rpc(ChannelMcpTools.REACT, mapOf("channel" to id, "message" to 0, "emoji" to "\ud83d\udc4d"))

        val heard = waiting.get(15, java.util.concurrent.TimeUnit.SECONDS)
        assertThat(heard.path("arrived").values().map { it.path("event").stringValue() }).contains("reaction")
        assertThat(heard.path("messages").size()).isZero()
    }

    @Test
    fun `an agent has no channel it is not in, and cannot make one or put anybody in it`() {
        val closed = create("Closed", people = listOf("bob"))
        for ((name, args) in listOf(
            ChannelMcpTools.READ to mapOf("channel" to closed),
            ChannelMcpTools.SEARCH to mapOf("channel" to closed, "query" to "a"),
            ChannelMcpTools.SEND to mapOf("channel" to "Closed", "message" to "hi"),
            ChannelMcpTools.WAIT to mapOf("channel" to closed, "after" to -1, "wait_seconds" to 0),
            ChannelMcpTools.REACT to mapOf("channel" to closed, "message" to 0, "emoji" to "\ud83d\udc4d"),
            ChannelMcpTools.MARK_READ to mapOf("channel" to closed),
        )) {
            assertThat(asEcho(name, args).path("error").stringValue()).describedAs(name).contains("no channel").contains("member of")
        }
        for (name in listOf(ChannelMcpTools.CREATE, ChannelMcpTools.ADD_MEMBER, ChannelMcpTools.REMOVE_MEMBER)) {
            assertThat(asEcho(name, mapOf("channel" to closed, "title" to "Mine", "agent" to "Echo", "member" to 1)).path("error").stringValue())
                .describedAs(name).contains("Only a person")
        }
        assertThat(read(closed).path("messages").size()).isZero()

        // Taken out of a channel, it is out of it here too.
        val id = create("Design", agents = listOf(mapOf("agent" to "Echo")))
        assertThat(asEcho(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "In")).has("error")).isFalse()
        val member = requireNotNull(members.findByGroupChatIdAndAgentId(id, echoId)?.id)
        call(ChannelMcpTools.REMOVE_MEMBER, mapOf("channel" to id, "member" to member))
        assertThat(asEcho(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "Out")).path("error").stringValue()).contains("no channel")
    }

    @Test
    fun `an agent that may only read cannot post, and one that sends a file is told nothing was sent`() {
        val id = create("Design", agents = listOf(mapOf("agent" to "Echo")))
        val reading = OrknuxScope(workspaceId, mayWrite = false, actor = "Echo", agentId = echoId)
        assertThat(mapper.readTree(tools.run(reading, ChannelMcpTools.SEND, """{"channel":"$id","message":"hi"}""")).path("error").stringValue())
            .contains("not change it")
        assertThat(asEcho(ChannelMcpTools.SEND, mapOf("channel" to id, "message" to "See this", "attachments" to listOf(mapOf("key" to "a"))))
            .path("error").stringValue()).contains("nothing was sent")
        assertThat(read(id).path("messages").size()).isZero()
    }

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
