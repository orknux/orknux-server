package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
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
import java.util.concurrent.TimeUnit

/**
 * A channel says in its conversation what happened in it - started, somebody
 * added, removed or leaving, renamed, an agent told to reply differently -
 * to everybody in it, live and after a reload. A notice is not a message: it
 * makes nothing unread, wakes no agent and spends nothing of the allowance;
 * an agent reads it as context when something else has woken it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatNoticeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val hub: GroupChatHub,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val asked = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol").forEach { (name, shown) ->
            // As these tests expect - named so, and able to open the workspace - even where another test made the
            // account first, under another name or without its access.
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
    fun `starting, adding, renaming, removing and leaving are said in the channel, to everybody in it`() {
        val helper = agent("Helper", model(serve { "ok" }))
        val id = create("Planning", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        assertThat(texts(id)).containsExactly("Alice Admin started the channel", "Alice Admin added Bob Builder and the agent Helper")

        say(id, "hello")
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
        // Adding somebody already in it says nothing again.
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
        graphQlTester.document("""mutation { renameGroupChat(id: $id, title: "Roadmap") { title } }""").execute().path("renameGroupChat.title").hasValue()
        // Renamed to what it is already called is no rename.
        graphQlTester.document("""mutation { renameGroupChat(id: $id, title: "Roadmap") { title } }""").execute().path("renameGroupChat.title").hasValue()
        graphQlTester.document("""mutation { addGroupChatAgent(id: $id, agentId: $helper, replies: JUDGES) { id } }""").execute().path("addGroupChatAgent.id").hasValue()
        // Its setting unchanged, nothing to say.
        graphQlTester.document("""mutation { addGroupChatAgent(id: $id, agentId: $helper, replies: JUDGES) { id } }""").execute().path("addGroupChatAgent.id").hasValue()
        graphQlTester.document("""mutation { removeGroupChatMember(id: $id, memberId: ${memberId(id, "carol")}) { id } }""").execute().path("removeGroupChatMember.id").hasValue()
        graphQlTester.document("""mutation { removeGroupChatMember(id: $id, memberId: ${agentMemberId(id, helper)}) { id } }""").execute().path("removeGroupChatMember.id").hasValue()
        asPerson("bob") {
            graphQlTester.document("""mutation { leaveGroupChat(id: $id) }""").execute().path("leaveGroupChat").entity(Boolean::class.java).isEqualTo(true)
        }

        assertThat(texts(id)).containsExactly(
            "Alice Admin started the channel",
            "Alice Admin added Bob Builder and the agent Helper",
            "Alice Admin added Carol",
            "Alice Admin renamed the channel to Roadmap",
            "Alice Admin set the agent Helper to reply when it judges it should",
            "Alice Admin removed Carol",
            "Alice Admin removed the agent Helper",
            "Bob Builder left",
        )
        // Placed among the messages: the first two before "hello", the rest after it.
        graphQlTester.document("""{ groupChatNotices(id: $id) { index kind actorUsername people agents detail } }""").execute()
            .path("groupChatNotices[*].index").entityList(Int::class.java).containsExactly(0, 0, 1, 1, 1, 1, 1, 1)
            .path("groupChatNotices[*].kind").entityList(String::class.java)
            .containsExactly("STARTED", "ADDED", "ADDED", "RENAMED", "REPLIES", "REMOVED", "REMOVED", "LEFT")
            .path("groupChatNotices[1].people").entityList(String::class.java).containsExactly("Bob Builder")
            .path("groupChatNotices[1].agents").entityList(String::class.java).containsExactly("Helper")
            .path("groupChatNotices[3].detail").entity(String::class.java).isEqualTo("Roadmap")
            .path("groupChatNotices[7].actorUsername").entity(String::class.java).isEqualTo("bob")
        // Still only one message in the thread: a notice is not one.
        graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).containsExactly("hello")

        // Somebody added later reads what happened before them too; somebody not in it reads nothing.
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
        asPerson("carol") {
            assertThat(texts(id)).first().isEqualTo("Alice Admin started the channel")
        }
        asPerson("bob") {
            graphQlTester.document("""{ groupChatNotices(id: $id) { text } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }
    }

    @Test
    fun `a notice makes nothing unread, for whoever made the change or anybody else`() {
        val id = create("Planning", people = listOf("bob"))
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { unreadCount } }""").execute()
            .path("addGroupChatPerson.unreadCount").entity(Int::class.java).isEqualTo(0)
        graphQlTester.document("""mutation { renameGroupChat(id: $id, title: "Roadmap") { unreadCount } }""").execute()
            .path("renameGroupChat.unreadCount").entity(Int::class.java).isEqualTo(0)
        asPerson("bob") {
            graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { unreadCount } }""").execute()
                .path("groupChats[0].unreadCount").entity(Int::class.java).isEqualTo(0)
        }
        asPerson("carol") {
            graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { unreadCount } }""").execute()
                .path("groupChats[0].unreadCount").entity(Int::class.java).isEqualTo(0)
        }
    }

    @Test
    fun `a page following the channel hears a notice as it is made`() {
        val id = create("Planning")
        val frames = hub.follow(id)
        try {
            graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "bob") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
            val heard = generateSequence { frames.poll(500, TimeUnit.MILLISECONDS) }.toList()
            val notice = heard.first { it.event == "notice" }.payload as GroupChatNoticeView
            assertThat(notice.kind).isEqualTo(GroupChatNoticeKind.ADDED)
            assertThat(notice.people).containsExactly("Bob Builder")
            assertThat(notice.text).isEqualTo("Alice Admin added Bob Builder")
            // Told before the members frame that has the page read who is in it again.
            assertThat(heard.map { it.event }).containsSubsequence("notice", "members")
        } finally {
            hub.leave(id, frames)
        }
    }

    @Test
    fun `a notice wakes no agent and refills no allowance, and an agent reads it as context when woken`() {
        val endpoint = serve { body ->
            when {
                body.contains("Should Judge reply") -> "YES"
                body.contains("You are Ping,") -> "@Pong your turn"
                body.contains("You are Pong,") -> "@Ping your turn"
                body.contains("You are Judge,") -> "Judging."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val judge = agent("Judge", modelId)
        val id = create("Room", agents = listOf(judge to "JUDGES"))

        // An agent that judges every person's message is not asked about a notice.
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "bob") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
        graphQlTester.document("""mutation { renameGroupChat(id: $id, title: "Lobby") { id } }""").execute().path("renameGroupChat.id").hasValue()
        Thread.sleep(1000)
        assertThat(asked).isEmpty()

        // Woken by a message, it reads what happened, in brackets, where it happened.
        say(id, "@Judge who is here?")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).until { lines(id).size == 2 }
        val turn = asked.first { it.contains("You are Judge,") }
        assertThat(turn).contains("[Alice Admin added Bob Builder.]", "[Alice Admin renamed the channel to Lobby.]")
        assertThat(turn.indexOf("renamed the channel to Lobby")).isLessThan(turn.indexOf("who is here?"))

        // Two agents naming each other: the allowance runs out, and a notice after it neither wakes them nor fills it again.
        val ping = agent("Ping", modelId)
        val pong = agent("Pong", modelId)
        val loop = create("Loop", agents = listOf(ping to "MENTIONED", pong to "MENTIONED"))
        say(loop, "@Ping start")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).until { lines(loop).size == 5 }
        Thread.sleep(1000)
        val before = asked.size
        graphQlTester.document("""mutation { addGroupChatPerson(id: $loop, username: "carol") { id } }""").execute().path("addGroupChatPerson.id").hasValue()
        graphQlTester.document("""mutation { addGroupChatAgent(id: $loop, agentId: $ping, replies: JUDGES) { id } }""").execute().path("addGroupChatAgent.id").hasValue()
        Thread.sleep(1500)
        assertThat(lines(loop)).hasSize(5)
        assertThat(asked).hasSize(before)
    }

    @Test
    fun `a direct conversation says an agent was added, and nothing for being started or hidden`() {
        val helper = agent("Helper", model(serve { "ok" }))
        val id = graphQlTester.document("""mutation { startDirectChat(workspaceId: $workspaceId, username: "bob") { id } }""").execute()
            .path("startDirectChat.id").entity(Long::class.java).get()
        assertThat(texts(id)).isEmpty()
        graphQlTester.document("""mutation { addGroupChatAgent(id: $id, agentId: $helper, replies: MENTIONED) { id } }""").execute().path("addGroupChatAgent.id").hasValue()
        graphQlTester.document("""mutation { leaveGroupChat(id: $id) }""").execute().path("leaveGroupChat").entity(Boolean::class.java).isEqualTo(true)
        asPerson("bob") {
            assertThat(texts(id)).containsExactly("Alice Admin added the agent Helper")
        }
    }

    private fun texts(id: Long): List<String> =
        graphQlTester.document("""{ groupChatNotices(id: $id) { text } }""").execute()
            .path("groupChatNotices[*].text").entityList(String::class.java).get()

    private fun create(title: String, people: List<String> = emptyList(), agents: List<Pair<Long, String>> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList], agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun say(id: Long, text: String) {
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text") { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

    private fun lines(id: Long): List<String> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).get()

    private fun memberId(id: Long, username: String): Long =
        graphQlTester.document("""{ groupChat(id: $id) { members { id username } } }""").execute()
            .path("groupChat.members").entityList(Map::class.java).get()
            .first { it["username"] == username }["id"].toString().toLong()

    private fun agentMemberId(id: Long, agentId: Long): Long =
        graphQlTester.document("""{ groupChat(id: $id) { members { id agentId } } }""").execute()
            .path("groupChat.members").entityList(Map::class.java).get()
            .first { it["agentId"]?.toString() == agentId.toString() }["id"].toString().toLong()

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
