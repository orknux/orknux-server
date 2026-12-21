package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueNewsKind
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.live.WorkspacePresence
import io.mszymanski.orknux.server.mcp.McpClientSession
import io.mszymanski.orknux.server.mcp.McpClientSessionRepository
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
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * @all and @online in a channel (issue #46): two mentions that name a group of its members, to notify people.
 *
 * @all reaches everybody in the channel but the author; @online only those of them online now - a person with the
 * workspace open (the page's heartbeat, or a channel stream) or an MCP client connected, an agent that is enabled.
 * Each person reached is told as a direct mention tells them; the author never is. No agent answers by default; with
 * the channel's setting on, the agents reached do. The same through the MCP tools, where a message says who it reached.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatGroupMentionTest(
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
    @Autowired val presence: WorkspacePresence,
    @Autowired val mcpSessions: McpClientSessionRepository,
) {

    private var workspaceId: Long = 0
    private val stubs = CopyOnWriteArrayList<HttpServer>()
    private var made = 0

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        news.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        mcpSessions.deleteAll()
        presence.clear()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol", "dave" to "Dave").forEach { (name, shown) ->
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
        stubs.forEach { it.stop(0) }
        stubs.clear()
        presence.clear()
    }

    @Test
    fun `at all reaches every other member, people and agents, and the author is not notified`() {
        val helper = agent("Helper", model(serve { """{"role":"assistant","content":"hi"}""" }))
        val id = create("Planning", people = listOf("bob", "carol"), agents = listOf(helper to "MENTIONED"))

        say(id, "@all stand-up in five")

        val said = thread(id).single()
        assertThat(said["groupMention"]).isEqualTo("ALL")
        val reached = (said["reached"] as List<*>).map { it as Map<*, *> }
        assertThat(reached.map { it["name"] }).containsExactlyInAnyOrder("Bob Builder", "Carol", "Helper")
        assertThat(reached.filter { it["kind"] == "PERSON" }.map { it["username"] }).containsExactlyInAnyOrder("bob", "carol")
        assertThat(reached.single { it["kind"] == "AGENT" }["agentId"]).isEqualTo(helper.toString())

        // Each other person is told as a mention tells them: a note on the bell that opens the channel at the message.
        listOf("bob", "carol").forEach { who ->
            val told = news.latest(workspaceId, AssigneeKind.USER, who)
            assertThat(told).describedAs(who).hasSize(1)
            assertThat(told.single().kind).isEqualTo(IssueNewsKind.NOTE)
            assertThat(told.single().actor).isEqualTo("Alice Admin")
            assertThat(told.single().says).contains("@all", "Planning", "stand-up in five")
            assertThat(told.single().link).isEqualTo("/chat/group/$id?message=0")
        }
        // Not the author, not somebody outside the channel.
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "dave")).isEmpty()
    }

    /**
     * Named with @, a person is told, as @all and a quote-reply tell theirs - and only once when the same
     * message also says @all. Cross-testing 1.7.1 found the amber highlight on the page and nothing on the bell.
     */
    @Test
    fun `a person named with at is told once, and nobody else is`() {
        val id = create("Planning", people = listOf("bob", "carol"), agents = emptyList())

        say(id, "@bob can you look at the build?")

        val told = news.latest(workspaceId, AssigneeKind.USER, "bob")
        assertThat(told).hasSize(1)
        assertThat(told.single().says).contains("mentioned you", "Planning", "look at the build")
        assertThat(told.single().link).isEqualTo("/chat/group/$id?message=0")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()

        say(id, "@all and @carol especially")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).describedAs("@all and @carol in one message").hasSize(1)
    }

    @Test
    fun `at online reaches only the people online now and the agents that are enabled`() {
        val awake = agent("Awake", model(serve { """{"role":"assistant","content":"hi"}""" }))
        val asleep = agent("Asleep", model(serve { """{"role":"assistant","content":"hi"}""" }))
        val id = create("Planning", people = listOf("bob", "carol", "dave"), agents = listOf(awake to "MENTIONED", asleep to "MENTIONED"))
        agents.findById(asleep).get().let { agents.save(it.also { agent -> agent.enabled = false }) }

        // Bob has the workspace open; Dave has an MCP client connected to it; Carol is nowhere.
        presence.seen(workspaceId, "bob")
        mcpSessions.save(McpClientSession(workspaceId = workspaceId, sessionKey = "dave-1", username = "dave", ipAddress = "127.0.0.1"))

        say(id, "@online anybody for a review?")

        val said = thread(id).single()
        assertThat(said["groupMention"]).isEqualTo("ONLINE")
        assertThat((said["reached"] as List<*>).map { (it as Map<*, *>)["name"] }).containsExactlyInAnyOrder("Bob Builder", "Dave", "Awake")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "dave")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).isEmpty()
        // Online in another workspace is not online here.
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "elsewhere")).id)
        presence.seen(elsewhere, "carol")
        say(id, "@online again")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).isEmpty()
    }

    @Test
    fun `a person who was online a while ago is not online now`() {
        val id = create("Planning", people = listOf("bob"))
        // Heard from, but outside the window: an MCP session last seen an hour ago.
        mcpSessions.save(
            McpClientSession(workspaceId = workspaceId, sessionKey = "old", username = "bob", ipAddress = "127.0.0.1")
                .also { it.lastSeenAt = java.time.OffsetDateTime.now().minusHours(1) },
        )
        say(id, "@online hello")
        assertThat((thread(id).single()["reached"] as List<*>)).isEmpty()
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).isEmpty()
    }

    @Test
    fun `no agent is woken by default, whichever way it replies, and with the channel setting on the agents answer`() {
        val asked = CopyOnWriteArrayList<String>()
        val endpoint = serve { body ->
            asked += body
            """{"role":"assistant","content":"On it."}"""
        }
        val named = agent("Named", model(endpoint))
        val judging = agent("Judging", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(named to "MENTIONED", judging to "JUDGES"))

        say(id, "@all heads up")
        // Nothing to wait for: give a turn that was wrongly started the time it needs, then look.
        Thread.sleep(1500)
        assertThat(asked).isEmpty()
        assertThat(thread(id)).hasSize(1)
        // The person is told all the same.
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
        assertThat(groupView(id)["groupMentionsAskAgents"]).isEqualTo(false)

        // Switched on for this channel: the agents @all reaches answer, however they were set to reply.
        setAsking(id, true)
        assertThat(groupView(id)["groupMentionsAskAgents"]).isEqualTo(true)
        say(id, "@all and now?")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted {
            assertThat(thread(id).filter { it["agentId"] != null }.map { it["authorName"] }).containsExactlyInAnyOrder("Named", "Judging")
        }
        // Naming an agent in the usual way still answers when the setting is off.
        setAsking(id, false)
        val before = thread(id).size
        say(id, "@Named are you there?")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(thread(id)).hasSize(before + 2) }
        assertThat(thread(id).last()["authorName"]).isEqualTo("Named")
    }

    @Test
    fun `a reply to an agent's message wakes it unless the channel says only a mention does`() {
        val endpoint = serve { """{"role":"assistant","content":"Yes."}""" }
        val worker = agent("Worker", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(worker to "MENTIONED"))
        fun wakes() = graphQlTester.document("""{ groupChat(id: $id) { repliesWakeAgents } }""").execute()
            .path("groupChat.repliesWakeAgents").entity(Boolean::class.java).get()
        fun reply(text: String, to: Int) = graphQlTester
            .document("""mutation { sendGroupChatMessage(id: $id, text: "$text", replyTo: $to) { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
        fun answers() = thread(id).count { it["agentId"] != null }

        assertThat(wakes()).isTrue()
        say(id, "@Worker are you there?")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(answers()).isEqualTo(1) }
        reply("good", to = 1)
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(answers()).isEqualTo(2) }

        graphQlTester.document("""mutation { setGroupChatRepliesWakeAgents(id: $id, on: false) { repliesWakeAgents } }""").execute()
            .path("setGroupChatRepliesWakeAgents.repliesWakeAgents").entity(Boolean::class.java).isEqualTo(false)
        reply("noted", to = 1)
        // Nothing to wait for: give a turn that was wrongly started the time it needs, then look.
        Thread.sleep(1500)
        assertThat(answers()).isEqualTo(2)
        // An @ in the reply is a mention, and still does.
        reply("@Worker and now?", to = 1)
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(answers()).isEqualTo(3) }
    }

    @Test
    fun `at online with the setting on asks only the agents that are enabled`() {
        val asked = CopyOnWriteArrayList<String>()
        val endpoint = serve { body ->
            asked += body
            """{"role":"assistant","content":"Here."}"""
        }
        val awake = agent("Awake", model(endpoint))
        val asleep = agent("Asleep", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(awake to "MENTIONED", asleep to "MENTIONED"))
        agents.findById(asleep).get().let { agents.save(it.also { agent -> agent.enabled = false }) }
        setAsking(id, true)

        say(id, "@online roll call")

        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(thread(id)).hasSize(2) }
        Thread.sleep(500)
        assertThat(thread(id).map { it["authorName"] }).containsExactly("Alice Admin", "Awake")
    }

    @Test
    fun `what they reach is counted for the composer, and a word that merely starts with all is not a mention`() {
        val helper = agent("Helper", model(serve { """{"role":"assistant","content":"hi"}""" }))
        val id = create("Planning", people = listOf("bob", "carol"), agents = listOf(helper to "MENTIONED"))
        presence.seen(workspaceId, "bob")

        val counts = (groupView(id)["groupMentions"] as List<*>).associate { (it as Map<*, *>)["mention"] to it }
        assertThat((counts["ALL"] as Map<*, *>)["people"]).isEqualTo(2)
        assertThat((counts["ALL"] as Map<*, *>)["agents"]).isEqualTo(1)
        assertThat((counts["ONLINE"] as Map<*, *>)["people"]).isEqualTo(1)
        assertThat((counts["ONLINE"] as Map<*, *>)["agents"]).isEqualTo(1)

        say(id, "@alliance and mail me at x@all.example, @allow it, @online-ish")
        val said = thread(id).single()
        assertThat(said["groupMention"]).isNull()
        assertThat(said["reached"] as List<*>).isEmpty()
        assertThat(news.findAll()).isEmpty()
        // Upper case and a name after it are still the mention; with both, it is @all that is kept.
        say(id, "@ALL, and @online too")
        assertThat(thread(id)[1]["groupMention"]).isEqualTo("ALL")
    }

    @Test
    fun `the author is not told, a member who writes it from another seat is, and a person alone is reached by nothing`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") { say(id, "@all morning") }
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).isEmpty()

        val alone = create("Alone")
        say(alone, "@all anybody?")
        assertThat((thread(alone).single()["reached"] as List<*>)).isEmpty()
    }

    @Test
    fun `an agent that writes at all notifies the people it reaches, and nobody is told twice`() {
        val endpoint = serve { """{"role":"assistant","content":"@all the build is green"}""" }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))

        say(id, "@Helper tell everybody about the build")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).untilAsserted { assertThat(thread(id)).hasSize(2) }

        val said = thread(id)[1]
        assertThat((said["reached"] as List<*>).map { (it as Map<*, *>)["name"] }).containsExactlyInAnyOrder("Alice Admin", "Bob Builder")
        // Told just after the line is posted, on the turn's thread: looked for until it is there.
        await().pollInSameThread().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob").filter { it.says!!.contains("@all") }).hasSize(1)
            assertThat(news.latest(workspaceId, AssigneeKind.USER, "alice").filter { it.says!!.contains("@all") }).hasSize(1)
        }
    }

    @Test
    fun `over MCP at all and at online are sent, and a read says who the message reached`() {
        val helper = agent("Helper", model(serve { """{"role":"assistant","content":"hi"}""" }))
        val id = create("Planning", people = listOf("bob", "carol"), agents = listOf(helper to "MENTIONED"))
        presence.seen(workspaceId, "carol")
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)

        val everybody = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"@all ship it"}"""))
        assertThat(everybody["error"]).isNull()
        assertThat(everybody["reached"]["mention"].asString()).isEqualTo("@all")
        assertThat(everybody["reached"]["people"].toList().map { it.asString() }).containsExactlyInAnyOrder("Bob Builder", "Carol")
        assertThat(everybody["reached"]["agents"].toList().map { it.asString() }).containsExactly("Helper")

        val here = json(tools.run(scope, "orknux_channel_send", """{"channel":"planning","message":"@online who is about?"}"""))
        assertThat(here["reached"]["mention"].asString()).isEqualTo("@online")
        assertThat(here["reached"]["people"].toList().map { it.asString() }).containsExactly("Carol")
        val plain = json(tools.run(scope, "orknux_channel_send", """{"channel":"$id","message":"no mention"}"""))
        assertThat(plain["reached"].isNull).isTrue()

        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "carol")).hasSize(2)

        val read = json(tools.run(scope, "orknux_channel_read", """{"channel":"$id"}"""))
        val messages = read["messages"].toList()
        assertThat(messages.map { it["reached"]["mention"]?.asString() }).containsExactly("@all", "@online", null)
        assertThat(messages[0]["reached"]["people"].toList().map { it.asString() }).containsExactlyInAnyOrder("Bob Builder", "Carol")
        assertThat(messages[1]["reached"]["people"].toList().map { it.asString() }).containsExactly("Carol")
        // The tool says what it does, so a model that reads only its description knows.
        assertThat(tools.specs(scope).single { it.name == "orknux_channel_send" }.description).contains("@all", "@online")
    }

    @Test
    fun `the setting is the channel's own, said in the audit, and a stranger cannot change it`() {
        val id = create("Planning", people = listOf("bob"))
        assertThat(groupView(id)["groupMentionsAskAgents"]).isEqualTo(false)
        setAsking(id, true)
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("@all and @online") && it.contains("also ask the agents") }
        val other = create("Other")
        assertThat(groupView(other)["groupMentionsAskAgents"]).isEqualTo(false)
        asPerson("carol") {
            var code: Any? = null
            graphQlTester.document("""mutation { setGroupChatGroupMentionsAskAgents(id: $id, on: false) { id } }""").execute()
                .errors().satisfy { code = it.single().extensions["code"] }
            assertThat(code).isEqualTo("GroupChatNotFound")
        }
        assertThat(groupView(id)["groupMentionsAskAgents"]).isEqualTo(true)
    }

    @Test
    fun `the heartbeat makes a person online for the workspace`() {
        val id = create("Planning", people = listOf("bob"))
        asPerson("bob") {
            graphQlTester.document("""mutation { workspacePresent(workspaceId: $workspaceId) }""").execute().path("workspacePresent").entity(Boolean::class.java).isEqualTo(true)
        }
        say(id, "@online ping")
        assertThat(news.latest(workspaceId, AssigneeKind.USER, "bob")).hasSize(1)
    }

    private fun json(text: String): tools.jackson.databind.JsonNode = mapper.readTree(text)

    private fun thread(id: Long): List<Map<*, *>> =
        graphQlTester.document(
            """{ groupChatMessages(id: $id) { index content username agentId authorName groupMention reached { kind username agentId name } } }""",
        ).execute().path("groupChatMessages").entityList(Map::class.java).get()

    private fun groupView(id: Long): Map<*, *> =
        graphQlTester.document(
            """{ groupChat(id: $id) { id groupMentionsAskAgents groupMentions { mention people agents } } }""",
        ).execute().path("groupChat").entity(Map::class.java).get()

    private fun setAsking(id: Long, on: Boolean) {
        graphQlTester.document("""mutation { setGroupChatGroupMentionsAskAgents(id: $id, on: $on) { id } }""").execute()
            .path("setGroupChatGroupMentionsAskAgents.id").hasValue()
    }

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
            val bytes = """{"choices":[{"message":$message,"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        stub.start()
        stubs += stub
        return "http://${stub.address.hostString}:${stub.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub${++made}", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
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
