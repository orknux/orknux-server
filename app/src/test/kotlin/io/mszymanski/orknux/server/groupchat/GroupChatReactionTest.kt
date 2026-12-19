package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.BuiltInTools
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
 * Reactions in group chats: an emoji a member puts on a message, one of each
 * per member per message, told live, loaded with the thread, put on by an
 * agent through chat_react, and read by the agents beside the line.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatReactionTest(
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
    @Autowired val tools: io.mszymanski.orknux.server.chat.AgentTools,
    @Autowired val reactTools: GroupChatReactTools,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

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
    fun `a member reacts once per emoji, takes it back, and the thread carries who reacted`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "ship it?")

        assertThat(react(id, 0, "👍", true).map { it["name"] }).containsExactly("Alice Admin")
        // The same emoji twice is still one.
        assertThat(react(id, 0, "👍", true)).hasSize(1)
        asPerson("bob") { react(id, 0, "👍", true) }
        react(id, 0, "🎉", true)

        val reactions = thread(id).single()["reactions"] as List<*>
        assertThat(reactions.map { (it as Map<*, *>)["emoji"] to it["username"] })
            .containsExactly("👍" to "alice", "👍" to "bob", "🎉" to "alice")
        assertThat((reactions.first() as Map<*, *>)["kind"]).isEqualTo("PERSON")

        // Taking it back takes only one's own.
        assertThat(react(id, 0, "👍", false).map { it["emoji"] to it["username"] }).containsExactly("👍" to "bob", "🎉" to "alice")
        // And taking back what was never there changes nothing.
        assertThat(react(id, 0, "👍", false)).hasSize(2)
        // Not audited: a reaction is the conversation, as a message is.
        assertThat(audit.findAll().map { it.message }).noneMatch { it.contains("react", ignoreCase = true) }
    }

    @Test
    fun `somebody outside the channel, a word, and a message that is not there are refused`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "private")
        asPerson("carol") {
            reactRefused(id, 0, "👍").let { assertThat(it).isEqualTo("GroupChatNotFound") }
        }
        assertThat(reactRefused(id, 0, "ok")).isEqualTo("GroupChatReactionInvalid")
        assertThat(reactRefused(id, 0, "👍 👍")).isEqualTo("GroupChatReactionInvalid")
        assertThat(reactRefused(id, 7, "👍")).isEqualTo("GroupChatMessageNotFound")
        assertThat(thread(id).single()["reactions"] as List<*>).isEmpty()
    }

    @Test
    fun `every page following the channel is told of a reaction, on and off`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "lunch?")
        val frames = hub.follow(id)
        asPerson("bob") {
            react(id, 0, "❤️", true)
            react(id, 0, "❤️", false)
        }
        Thread.sleep(200)
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList().filter { it.event == "reaction" }
        hub.leave(id, frames)
        assertThat(heard.map { it.payload as GroupChatReactionFrame }.map { listOf(it.index, it.emoji, it.on, it.username, it.name) })
            .containsExactly(listOf(0, "❤️", true, "bob", "Bob Builder"), listOf(0, "❤️", false, "bob", "Bob Builder"))
    }

    @Test
    fun `an agent reacts with chat_react, and agents read reactions beside the line`() {
        assertThat(BuiltInTools.GRANTED).contains(GroupChatReactTools.REACT)
        assertThat(BuiltInTools.STARTS_OFFERED).contains(GroupChatReactTools.REACT)
        val asked = CopyOnWriteArrayList<String>()
        val endpoint = serve { body ->
            asked += body
            if (!body.contains("tool_call_id")) {
                """{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function","function":{"name":"chat_react","arguments":"{\"emoji\":\"👍\"}"}}]}"""
            } else {
                """{"role":"assistant","content":"PASS"}"""
            }
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        say(id, "first thing")
        react(id, 0, "❤️", true)
        say(id, "@Helper the deploy is done")

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val reactions = thread(id)[1]["reactions"] as List<*>
            assertThat(reactions.map { (it as Map<*, *>)["emoji"] to it["agentId"] }).containsExactly("👍" to helper.toString())
        }
        // It said nothing besides: the reaction was the acknowledgement.
        assertThat(thread(id)).hasSize(2)
        val turn = asked.first()
        // Offered in its group chat - at Offer, so under the agent's ceiling it is to be loaded - told when to use it,
        // and shown the numbers to name a message by.
        assertThat(turn).contains("chat_react (load it first)", "react to the message with chat_react instead", "#0 Alice Admin: first thing", "#1 Alice Admin: @Helper the deploy is done")
        // And reactions beside the line they are on (the request's JSON escapes the emoji itself).
        assertThat(turn).contains("first thing [", " by Alice Admin]\\n\\n#1 Alice Admin")
        assertThat(thread(id)[1]["reactions"].let { (it as List<*>).single() as Map<*, *> }["name"]).isEqualTo("Helper")
    }

    @Test
    fun `chat_react is not offered outside a group chat, and refuses there`() {
        val endpoint = serve { """{"role":"assistant","content":"hi"}""" }
        val helper = agents.findById(agent("Helper", model(endpoint))).orElseThrow()
        // Held, as every built-in nobody hid is - and still not offered, with no group chat to react in.
        assertThat(BuiltInTools.granted(helper, GroupChatReactTools.REACT)).isTrue()
        assertThat(tools.specsFor(helper).map { it.name }).doesNotContain(GroupChatReactTools.REACT)
        assertThat(reactTools.offered(helper, null)).isFalse()
        assertThat(tools.run(helper, io.mszymanski.orknux.connector.model.ToolCall("c1", GroupChatReactTools.REACT, "{\"emoji\":\"👍\"}")))
            .contains("only in a group chat")
    }

    /**
     * The composer's sentence completion, which a channel shares with a chat:
     * asked of the workspace's completion model with the channel's lines under
     * each speaker's name, and refused to somebody outside it.
     */
    @Test
    fun `a channel's composer is offered a completion from its lines, and only to a member`() {
        val asked = CopyOnWriteArrayList<String>()
        val modelId = model(serve { body -> asked += body; """{"role":"assistant","content":" for lunch?"}""" })
        graphQlTester.document("""mutation { setWorkspaceCompletionModel(workspaceId: $workspaceId, modelId: $modelId) { completionModelId } }""")
            .execute().errors().verify()
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "where shall we go") }

        graphQlTester.document("""{ groupChatCompletion(id: $id, text: "Shall we meet") }""").execute().errors().verify()
            .path("groupChatCompletion").entity(String::class.java).isEqualTo(" for lunch?")
        assertThat(asked.single()).contains("A group chat called \\\"Planning\\\"", "Bob Builder: where shall we go", "Alice Admin's next message", "Shall we meet")
        // Nothing was written: the thread is as it was.
        assertThat(thread(id)).hasSize(1)

        asPerson("carol") {
            graphQlTester.document("""{ groupChatCompletion(id: $id, text: "Shall we meet") }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }
        assertThat(asked).hasSize(1)
    }

    private fun react(id: Long, index: Int, emoji: String, on: Boolean): List<Map<*, *>> =
        graphQlTester.document(
            """mutation { reactToGroupChatMessage(groupChatId: $id, messageIndex: $index, emoji: "$emoji", on: $on) { emoji kind username agentId name at } }""",
        ).execute().path("reactToGroupChatMessage").entityList(Map::class.java).get()

    private fun reactRefused(id: Long, index: Int, emoji: String): Any? {
        var code: Any? = null
        graphQlTester.document(
            """mutation { reactToGroupChatMessage(groupChatId: $id, messageIndex: $index, emoji: "$emoji", on: true) { emoji } }""",
        ).execute().errors().satisfy { code = it.single().extensions["code"] }
        return code
    }

    private fun thread(id: Long): List<Map<*, *>> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { index content reactions { emoji kind username agentId name at } } }""").execute()
            .path("groupChatMessages").entityList(Map::class.java).get()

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
            val finish = if (message.contains("tool_calls")) "tool_calls" else "stop"
            val bytes = """{"choices":[{"message":$message,"finish_reason":"$finish"}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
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
