package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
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
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An agent asked for work in a channel answers in a thread on the message it was asked (#59): what it says on
 * the way - one line through chat_say, or the server's own "on it" for an agent that says nothing - and its final
 * answer are replies quoting that message, posted while the work goes on and kept after a reload, and the "is
 * working" row is cleared when the turn ends however it ends.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatAckThreadTest(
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
    @Autowired val sayTools: GroupChatSayTools,
    @Autowired val tuning: Tunables,
    @Autowired val news: io.mszymanski.orknux.server.issue.IssueNewsRepository,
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
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder").forEach { (name, shown) ->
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
        tuning.set(Tunable.GROUP_CHAT_ACK_SECONDS, null, "alice")
    }

    @Test
    fun `an agent acknowledges with chat_say first, and its progress and answer are one thread on the message`() {
        assertThat(io.mszymanski.orknux.server.chat.BuiltInTools.GRANTED).contains(GroupChatSayTools.SAY)
        assertThat(io.mszymanski.orknux.server.chat.BuiltInTools.STARTS_OFFERED).contains(GroupChatSayTools.SAY)
        val asked = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        val endpoint = serve { body ->
            asked += body
            when {
                !body.contains("tool_call_id") ->
                    """{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function","function":{"name":"chat_say","arguments":"{\"message\":\"On it: doing the rebase myself in this turn.\"}"}}]}"""
                else -> {
                    // The work: held open until the test has looked at the channel while it is still running.
                    release.await(20, TimeUnit.SECONDS)
                    """{"role":"assistant","content":"Rebased and pushed."}"""
                }
            }
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        val frames = hub.follow(id)
        say(id, "@Helper rebase the branch")

        // While the turn is still running: the acknowledgement is there, quoting the request - and the row is up.
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val now = thread(id)
            assertThat(now.map { it["content"] }).containsExactly("@Helper rebase the branch", "On it: doing the rebase myself in this turn.")
            assertThat((now[1]["quote"] as? Map<*, *>)?.get("index")).isEqualTo(0)
            assertThat(now[1]["agentId"]).isEqualTo(helper.toString())
        }
        assertThat(working(id)).isNotEmpty()

        release.countDown()
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(3) }
        val done = thread(id)
        assertThat(done[2]["content"]).isEqualTo("Rebased and pushed.")
        // The answer is in the same thread: it quotes the request, not the acknowledgement.
        assertThat((done[2]["quote"] as Map<*, *>)["index"]).isEqualTo(0)
        assertThat((done[2]["quote"] as Map<*, *>)["text"]).isEqualTo("@Helper rebase the branch")
        // And replying as a quote does not name the person back: nobody is woken by it, so nothing else was said.
        Thread.sleep(500)
        assertThat(thread(id)).hasSize(3)
        // The row goes when the turn does.
        await().pollInSameThread().atMost(Duration.ofSeconds(5)).untilAsserted { assertThat(working(id)).isEmpty() }
        val events = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList().map { it.event }
        hub.leave(id, frames)
        assertThat(events).contains("working", "idle")
        assertThat(events.indexOf("idle")).isGreaterThan(events.indexOf("working"))
        // It was told when and how to use it, and it was offered it to load in its group chat.
        assertThat(asked.first()).contains("chat_say (load it first)", "first call chat_say with one line")
    }

    /** A model that says its answer with chat_say and then answers in the same words: alice saw it twice (#156). */
    @Test
    fun `an answer already said with chat_say in the same turn is not posted again, and still told to whoever asked`() {
        news.deleteAll()
        val answers = java.util.concurrent.atomic.AtomicReference("@alice Doing well,  thanks!\\n")
        val endpoint = serve { body ->
            if (!body.contains("tool_call_id")) {
                """{"role":"assistant","content":"","tool_calls":[{"id":"call_1","type":"function","function":{"name":"chat_say","arguments":"{\"message\":\"@alice Doing well, thanks!\"}"}}]}"""
            } else {
                """{"role":"assistant","content":"${answers.get()}"}"""
            }
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        val frames = hub.follow(id)
        say(id, "@Helper how are you?")
        val events = mutableListOf<String>()
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            generateSequence { frames.poll(50, TimeUnit.MILLISECONDS) }.forEach { events += it.event }
            assertThat(events).contains("idle")
        }
        hub.leave(id, frames)
        await().pollInSameThread().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(news.findAll().filter { it.audienceName.equals("alice", ignoreCase = true) }).hasSize(1)
        }
        Thread.sleep(500)
        assertThat(thread(id).map { it["content"] }).containsExactly("@Helper how are you?", "@alice Doing well, thanks!")
    }

    /** "On it - I am working on this", quoting every request, was clutter beside "is working" (alice, #120). */
    @Test
    fun `unless somebody turns it on, the server says nothing for an agent at work`() {
        assertThat(tuning[Tunable.GROUP_CHAT_ACK_SECONDS]).isEqualTo(0)
        val slow = serve {
            Thread.sleep(2_000)
            """{"role":"assistant","content":"Done."}"""
        }
        val worker = agent("Worker", model(slow))
        val id = create("Room", people = listOf("bob"), agents = listOf(worker to "MENTIONED"))
        say(id, "@Worker slow job please")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(2) }
        assertThat(thread(id)[1]["content"]).isEqualTo("Done.")
    }

    @Test
    fun `an agent that says nothing is acknowledged by the server once, in the thread, and a quick one is not`() {
        tuning.set(Tunable.GROUP_CHAT_ACK_SECONDS, 1, "alice")
        val delay = java.util.concurrent.atomic.AtomicLong(3_000)
        val slow = serve {
            Thread.sleep(delay.get())
            """{"role":"assistant","content":"Done."}"""
        }
        val worker = agent("Worker", model(slow))
        val id = create("Room", people = listOf("bob"), agents = listOf(worker to "MENTIONED"))
        say(id, "@Worker slow job please")

        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val now = thread(id)
            assertThat(now).hasSize(2)
            assertThat(now[1]["content"].toString()).startsWith("On it")
            assertThat((now[1]["quote"] as? Map<*, *>)?.get("index")).isEqualTo(0)
        }
        assertThat(working(id)).isNotEmpty()
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(3) }
        assertThat(thread(id)[2]["content"]).isEqualTo("Done.")
        assertThat((thread(id)[2]["quote"] as Map<*, *>)["index"]).isEqualTo(0)
        Thread.sleep(1_500)
        // Exactly one acknowledgement, not one per reload or per turn.
        assertThat(thread(id).count { it["content"].toString().startsWith("On it") }).isEqualTo(1)

        // A turn that ends before the wait says nothing extra.
        delay.set(0)
        say(id, "@Worker quick one")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(5) }
        assertThat(thread(id)[4]["content"]).isEqualTo("Done.")
        Thread.sleep(1_500)
        assertThat(thread(id)).hasSize(5)
    }

    @Test
    fun `a turn that fails clears the working row and posts nothing, and Stop does the same`() {
        val dead = serve { throw IllegalStateException("the model is down") }
        val helper = agent("Helper", model(dead))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        val frames = hub.follow(id)
        say(id, "@Helper do it")
        await().pollInSameThread().atMost(Duration.ofSeconds(30)).untilAsserted {
            assertThat(working(id)).isEmpty()
            val events = frames.toList().map { it.event }
            assertThat(events).contains("failed", "idle")
        }
        hub.leave(id, frames)
        assertThat(thread(id)).hasSize(1)
    }

    @Test
    fun `chat_say is not offered outside a group chat, refuses there, and refuses after the turn is over`() {
        val endpoint = serve { """{"role":"assistant","content":"hi"}""" }
        val helper = agents.findById(agent("Helper", model(endpoint))).orElseThrow()
        assertThat(io.mszymanski.orknux.server.chat.BuiltInTools.granted(helper, GroupChatSayTools.SAY)).isTrue()
        assertThat(tools.specsFor(helper).map { it.name }).doesNotContain(GroupChatSayTools.SAY)
        assertThat(sayTools.offered(helper, null)).isFalse()
        assertThat(tools.run(helper, io.mszymanski.orknux.connector.model.ToolCall("c1", GroupChatSayTools.SAY, "{\"message\":\"hi\"}")))
            .contains("only in a group chat")
    }

    /**
     * What a model says beside a tool call stays in "is working": posted to the channel, a long task filled it with a
     * line per step (alice, rc.16: "stop spamming here"). The channel gets the acknowledgement and the answer.
     */
    @Test
    fun `text beside a tool call stays in the working view, and the channel gets the acknowledgement and the answer`() {
        tuning.set(Tunable.GROUP_CHAT_ACK_SECONDS, 1, "alice")
        val release = CountDownLatch(1)
        val endpoint = serve { body ->
            when {
                !body.contains("tool_call_id") ->
                    """{"role":"assistant","content":"Checking the logs first.","reasoning_content":"private reasoning step","tool_calls":[{"id":"call_1","type":"function","function":{"name":"chat_say","arguments":"{\"message\":\"\"}"}}]}"""
                else -> {
                    release.await(20, TimeUnit.SECONDS)
                    """{"role":"assistant","content":"All clear."}"""
                }
            }
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", people = listOf("bob"), agents = listOf(helper to "MENTIONED"))
        say(id, "@Helper check the logs")

        // Nothing said by the agent itself, so the server's acknowledgement goes out - and the step's text does not.
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(thread(id).map { it["content"].toString() }).hasSize(2).last().asString().startsWith("On it")
        }
        assertThat(working(id)).isNotEmpty()

        release.countDown()
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(thread(id)).hasSize(3) }
        val all = thread(id).map { it["content"].toString() }
        assertThat(all.last()).isEqualTo("All clear.")
        assertThat(all.joinToString("\n")).doesNotContain("Checking the logs first.", "private reasoning step", "chat_say")
    }

    @Autowired lateinit var answering: GroupChatAgents

    private fun working(id: Long): List<Any> = answering.working(id)

    private fun thread(id: Long): List<Map<*, *>> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { index content agentId username quote { index text authorName } } }""").execute()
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

    /** A model that answers each request with the assistant message [reply] gives, as JSON; one that throws answers 500. */
    private fun serve(reply: (String) -> String): String {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.executor = java.util.concurrent.Executors.newCachedThreadPool()
        stub.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val message = runCatching { reply(body) }.getOrElse {
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
                return@createContext
            }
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
