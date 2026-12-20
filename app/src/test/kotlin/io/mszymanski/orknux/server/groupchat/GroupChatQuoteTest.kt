package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueNewsKind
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
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Replying to a message by quoting it, as Teams does (issue #48): the reply stores the message it answers and a
 * snapshot of its words, reading returns it, an edited original does not rewrite it, a deleted one reads as
 * deleted, the original's author is notified as a mention notifies, and an agent answering sees what was quoted.
 * The same through the MCP tools, where `reply_to` quotes and a read shows the quote inline.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatQuoteTest(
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
    @Autowired val chats: GroupChats,
    @Autowired val news: IssueNewsRepository,
    @Autowired val tools: OrknuxTools,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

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
    fun `a reply stores the message it answers and a snapshot of its words, and reading returns it`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "Shall we ship on Friday?") }
        say(id, "Friday is fine", replyTo = 0)
        say(id, "no quote here")

        val thread = thread(id)
        assertThat(thread.map { it["quote"] }).hasSize(3)
        assertThat(thread[0]["quote"]).isNull()
        assertThat(thread[2]["quote"]).isNull()
        val quote = thread[1]["quote"] as Map<*, *>
        assertThat(quote["index"]).isEqualTo(0)
        assertThat(quote["username"]).isEqualTo("bob")
        assertThat(quote["agentId"]).isNull()
        assertThat(quote["authorName"]).isEqualTo("Bob Builder")
        assertThat(quote["text"]).isEqualTo("Shall we ship on Friday?")
        assertThat(quote["at"] as String).isEqualTo(thread[0]["at"])
        assertThat(quote["deleted"]).isEqualTo(false)
        // The message itself is its own words only: the quote is beside them, not written into them.
        assertThat(thread[1]["content"]).isEqualTo("Friday is fine")
    }

    @Test
    fun `an original that is edited afterwards does not rewrite what was answered`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "The deploy is at noon") }
        say(id, "Noted", replyTo = 0)

        // The original's words change in the store; the reply keeps what it answered.
        val group = groups.findAll().single()
        val held = history.findByConversationId(group.conversationId)
        history.saveAll(group.conversationId, listOf(UserMessage("The deploy is at midnight")) + held.drop(1))

        val thread = thread(id)
        assertThat(thread[0]["content"]).isEqualTo("The deploy is at midnight")
        assertThat((thread[1]["quote"] as Map<*, *>)["text"]).isEqualTo("The deploy is at noon")
    }

    @Test
    fun `a long original is cut to what a card shows, and a reply to a message that is not there is refused`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "word ".repeat(400).trim())
        say(id, "too long", replyTo = 0)
        val text = (thread(id)[1]["quote"] as Map<*, *>)["text"] as String
        assertThat(text).hasSize(GroupChats.QUOTE_LENGTH).endsWith("…")

        assertThat(sayRefused(id, "to nothing", replyTo = 9)).isEqualTo("GroupChatMessageNotFound")
        assertThat(sayRefused(id, "to nothing", replyTo = -1)).isEqualTo("GroupChatMessageNotFound")
        // Nothing was written by a refused one.
        assertThat(thread(id)).hasSize(2)
        // And somebody outside the channel can neither answer into it nor read it.
        asPerson("carol") { assertThat(sayRefused(id, "let me in", replyTo = 0)).isEqualTo("GroupChatNotFound") }
    }

    @Test
    fun `a deleted original reads as deleted, with none of its words`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "my password is hunter2") }
        say(id, "please remove that", replyTo = 0)
        assertThat((thread(id)[1]["quote"] as Map<*, *>)["deleted"]).isEqualTo(false)

        chats.markDeleted(id, 0)

        val quote = thread(id)[1]["quote"] as Map<*, *>
        assertThat(quote["deleted"]).isEqualTo(true)
        assertThat(quote["text"]).isNull()
        // Whose it was stays - the card says so - and where it was.
        assertThat(quote["authorName"]).isEqualTo("Bob Builder")
        assertThat(quote["index"]).isEqualTo(0)
        // A reply to a deleted message tells nobody: there is no author left to be told of it.
        news.deleteAll()
        say(id, "too late", replyTo = 0)
        assertThat(news.findAll()).isEmpty()
        assertThat((thread(id)[2]["quote"] as Map<*, *>)["deleted"]).isEqualTo(true)
    }

    @Test
    fun `the author of the original is told of a reply as a mention tells, and nobody is told of their own`() {
        val id = create("Planning", people = listOf("bob", "carol"))
        asPerson("bob") { say(id, "who has the keys?") }
        say(id, "I do", replyTo = 0)

        val told = news.latest(workspaceId, AssigneeKind.USER, "bob")
        assertThat(told).hasSize(1)
        assertThat(told.single().kind).isEqualTo(IssueNewsKind.NOTE)
        assertThat(told.single().actor).isEqualTo("Alice Admin")
        assertThat(told.single().says).contains("replied to your message", "Planning", "I do")
        assertThat(told.single().link).isEqualTo("/chat/group/$id?message=1")
        // Not the author of the reply, and not somebody who only read it.
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).isEmpty()

        // Quoting one's own message tells nobody; a message that quotes nothing tells nobody.
        say(id, "and I will bring them", replyTo = 1)
        say(id, "plain")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
    }

    @Test
    fun `every page following the channel hears the quote with the message`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "lunch?") }
        val frames = hub.follow(id)
        say(id, "yes", replyTo = 0)
        Thread.sleep(200)
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList().filter { it.event == "message" }
        hub.leave(id, frames)
        val quote = (heard.single().payload as GroupChatMessageView).quote
        assertThat(quote).isNotNull()
        assertThat(quote!!.index).isEqualTo(0)
        assertThat(quote.authorName).isEqualTo("Bob Builder")
        assertThat(quote.text).isEqualTo("lunch?")
    }

    @Test
    fun `an agent answering sees the message that was quoted, and quoting its message names it`() {
        val asked = CopyOnWriteArrayList<String>()
        val endpoint = serve { body ->
            asked += body
            """{"role":"assistant","content":"Deploys happen at noon."}"""
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        say(id, "@Helper when do we deploy?")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(2) }
        assertThat(thread(id)[1]["agentId"]).isEqualTo(helper.toString())

        // Nobody names the agent: quoting its message is what does, and a quoted line is not a line to judge.
        asPerson("bob") { say(id, "and on holidays?", replyTo = 1) }
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(4) }

        val turn = asked.last()
        assertThat(turn).contains("replying to Helper", "Deploys happen at noon.", "and on holidays?")
        assertThat(turn).contains("You were named in the latest message: answer it.")
        // The first turn had nothing quoted.
        assertThat(asked.first()).doesNotContain("replying to")
    }

    @Test
    fun `over MCP, reply_to quotes and a read shows each message's quote inline`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "Can somebody review the migration?") }
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)

        val sent = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"On it","reply_to":0}"""))
        assertThat(sent["error"]).isNull()
        assertThat(sent["id"].asInt()).isEqualTo(1)
        assertThat(sent["quote"]["id"].asInt()).isEqualTo(0)
        assertThat(sent["quote"]["author"].asString()).isEqualTo("Bob Builder")
        assertThat(sent["url"].asString()).endsWith("/chat/group/$id?message=1")
        // The channel by its name works as well, and a reply that quotes nothing says nothing of it.
        val plain = json(tools.run(scope, "orknux_channel_send", """{"channel":"planning","message":"plain"}"""))
        assertThat(plain["id"].asInt()).isEqualTo(2)
        assertThat(plain["quote"].isNull).isTrue()
        // The author of what was quoted was told, as from the page.
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)

        val read = json(tools.run(scope, "orknux_channel_read", """{"channel":"$id"}"""))
        val messages = read["messages"].toList()
        assertThat(messages.map { it["id"].asInt() }).containsExactly(0, 1, 2)
        assertThat(messages[0]["quote"].isNull).isTrue()
        val inline = messages[1]["quote"]
        assertThat(inline["id"].asInt()).isEqualTo(0)
        assertThat(inline["author"].asString()).isEqualTo("Bob Builder")
        assertThat(inline["snippet"].asString()).isEqualTo("Can somebody review the migration?")
        assertThat(inline["deleted"].asBoolean()).isFalse()
        assertThat(messages[1]["author"]["name"].asString()).isEqualTo("Alice Admin")

        // Only what is after `after`, and a deleted original is said to be.
        chats.markDeleted(id, 0)
        val after = json(tools.run(scope, "orknux_channel_read", """{"channel":"$id","after":0}"""))
        assertThat(after["messages"].toList().map { it["id"].asInt() }).containsExactly(1, 2)
        val gone = after["messages"].toList()[0]["quote"]
        assertThat(gone["deleted"].asBoolean()).isTrue()
        assertThat(gone["snippet"]).isNull()
        assertThat(gone["id"].asInt()).isEqualTo(0)
    }

    @Test
    fun `over MCP a reply to nothing, an unknown channel and a read-only scope are refused in words`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "hello")
        val writing = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        assertThat(json(tools.run(writing, "orknux_channel_send", """{"channel":"$id","message":"x","reply_to":7}"""))["error"].asString())
            .contains("There is no message 7")
        assertThat(json(tools.run(writing, "orknux_channel_send", """{"channel":"$id","message":"x","reply_to":"later"}"""))["error"].asString())
            .contains("reply_to is a message id")
        assertThat(json(tools.run(writing, "orknux_channel_read", """{"channel":"nowhere"}"""))["error"].asString())
            .contains("There is no channel nowhere")
        assertThat(thread(id)).hasSize(1)

        // Read-only: the read is offered, the send is neither offered nor run.
        val reading = OrknuxScope(workspaceId = workspaceId, mayWrite = false)
        assertThat(tools.specs(reading).map { it.name }).contains("orknux_channel_read").doesNotContain("orknux_channel_send")
        assertThat(tools.specs(writing).map { it.name }).contains("orknux_channel_read", "orknux_channel_send")
        assertThat(json(tools.run(reading, "orknux_channel_send", """{"channel":"$id","message":"x"}"""))["error"].asString())
            .contains("not change")
        // A channel somebody else is in alone is not there for the caller.
        asPerson("carol") {
            assertThat(json(tools.run(writing, "orknux_channel_read", """{"channel":"$id"}"""))["error"].asString()).contains("There is no channel")
        }
        // And an agent working a task, which has an actor and no person, has none.
        val unattended = OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Helper")
        assertThat(json(tools.run(unattended, "orknux_channel_read", """{"channel":"$id"}"""))["error"].asString()).contains("signed-in person")
    }

    private fun json(text: String): tools.jackson.databind.JsonNode = mapper.readTree(text)

    private fun thread(id: Long): List<Map<*, *>> =
        graphQlTester.document(
            """{ groupChatMessages(id: $id) { index content username agentId authorName at quote { index username agentId authorName text at deleted } } }""",
        ).execute().path("groupChatMessages").entityList(Map::class.java).get()

    private fun create(title: String, people: List<String> = emptyList(), agents: List<Pair<Long, String>> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList], agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun say(id: Long, text: String, replyTo: Int? = null) {
        val reply = replyTo?.let { ", replyTo: $it" }.orEmpty()
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text"$reply) { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

    private fun sayRefused(id: Long, text: String, replyTo: Int): Any? {
        var code: Any? = null
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text", replyTo: $replyTo) { index } }""").execute()
            .errors().satisfy { code = it.single().extensions["code"] }
        return code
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
}
