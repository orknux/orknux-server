package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.workspace.Workspace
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Who goes first in a group chat: an agent named with @ is never kept waiting
 * by one nobody named - reading the message or answering it - and the agents
 * nobody named wait for the named ones and read what they said.
 *
 * The stub model answers each request on a thread of its own, and can hold a
 * request - a judging call or a turn - until the test lets it go, which is
 * how "still reading" and "still answering" are made to last.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatPriorityTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val hub: GroupChatHub,
    @Autowired val answering: GroupChatAgents,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    /** What the stub model was asked, in order. */
    private val asked = CopyOnWriteArrayList<String>()

    /**
     * What the stub model has answered, in order - the request bodies it sent a reply to. "Still held" is
     * asserted on this rather than on what the page would show at one instant: a call the client gives up on
     * and asks again is still unanswered, while the lane's state moves under it.
     */
    private val answered = CopyOnWriteArrayList<String>()

    /** A request whose body contains the key waits here until the test counts it down. */
    private val holds = ConcurrentHashMap<String, CountDownLatch>()

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
    }

    @AfterEach
    fun stop() {
        // Nothing held outlives its test.
        holds.values.forEach { it.countDown() }
        server?.stop(0)
    }

    /** The user's own case: "@gemini any news?" waited behind an agent nobody named that was reading it. */
    @Test
    fun `an agent named with @ answers while one nobody named is still reading`() {
        hold("Should Reader reply")
        val endpoint = serve { body ->
            when {
                body.contains("Should Reader reply") -> "NO"
                body.contains("You are Named,") -> "News: none today."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val reader = agent("Reader", modelId)
        val named = agent("Named", modelId)
        val id = create("Room", agents = listOf(reader to "JUDGES", named to "MENTIONED"))

        say(id, "morning all")
        awaitAsked("Should Reader reply")
        await().atMost(Duration.ofSeconds(10)).untilAsserted { assertThat(answering.reading(id)?.name).isEqualTo("Reader") }

        say(id, "@Named any news for today?")
        // Named answered while Reader's question about the first message was still unanswered: it did not wait.
        awaitAgentLines(id, "News: none today.")
        assertThat(answered.none { it.contains("Should Reader reply") }).isTrue()
        release("Should Reader reply")
    }

    @Test
    fun `an agent named with @ answers while one nobody named is still answering, and both land`() {
        hold("You are Open,")
        val endpoint = serve { body ->
            when {
                // The second message is put to Open too, once its turn is over, and is Named's: a yes to that as well was
                // a second answer, which this test passed only by looking before it landed.
                body.contains("Should Open reply") -> if (body.contains("are you there?")) "NO" else "YES"
                body.contains("You are Open,") -> "Open adds this."
                body.contains("You are Named,") -> "Named answers."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val open = agent("Open", modelId)
        val named = agent("Named", modelId)
        val id = create("Room", agents = listOf(open to "JUDGES", named to "MENTIONED"))

        say(id, "ideas for the release?")
        awaitAsked("You are Open,")
        say(id, "@Named are you there?")
        awaitAgentLines(id, "Named answers.")
        // Named's line landed while Open's turn was still unanswered.
        assertThat(answered.none { it.contains("You are Open,") }).isTrue()

        release("You are Open,")
        // The open lane finished after the named one: its answer lands when it is done.
        awaitAgentLines(id, "Named answers.", "Open adds this.")
        Thread.sleep(500)
        awaitAgentLines(id, "Named answers.", "Open adds this.")
    }

    @Test
    fun `two named agents answer in turn, the second reading the first`() {
        hold("You are First,")
        val endpoint = serve { body ->
            when {
                body.contains("You are First,") -> "First: build is green."
                body.contains("You are Second,") -> if (body.contains("build is green")) "Second: then ship it." else "Second: nothing seen."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val first = agent("First", modelId)
        val second = agent("Second", modelId)
        val id = create("Room", agents = listOf(first to "MENTIONED", second to "MENTIONED"))

        say(id, "@First @Second status?")
        awaitAsked("You are First,")
        Thread.sleep(500)
        // One at a time inside the named lane: Second waits for First.
        assertThat(asked.none { it.contains("You are Second,") }).isTrue()
        assertThat(answering.queued(id).map { it["name"] }).containsExactly("Second")

        release("You are First,")
        awaitAgentLines(id, "First: build is green.", "Second: then ship it.")
    }

    @Test
    fun `one nobody named waits while a named one answers, and reads what it said`() {
        hold("You are Named,")
        val endpoint = serve { body ->
            when {
                body.contains("Should Judge reply") -> "YES"
                body.contains("You are Named,") -> "Named: the deploy is at noon."
                body.contains("You are Judge,") -> if (body.contains("deploy is at noon")) "Judge: noon works." else "Judge: when is it?"
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val judge = agent("Judge", modelId)
        val named = agent("Named", modelId)
        val id = create("Room", agents = listOf(judge to "JUDGES", named to "MENTIONED"))

        say(id, "@Named when do we deploy?")
        awaitAsked("You are Named,")
        Thread.sleep(500)
        // Judge has not even been asked whether the message is for it.
        assertThat(asked.none { it.contains("Should Judge reply") }).isTrue()
        assertThat(answering.queued(id).map { it["name"] }).containsExactly("Judge")

        release("You are Named,")
        awaitAgentLines(id, "Named: the deploy is at noon.", "Judge: noon works.")
    }

    @Test
    fun `Stop reaches whichever lane holds the agent`() {
        hold("You are Open,")
        hold("You are Named,")
        val endpoint = serve { body ->
            when {
                body.contains("Should Open reply") -> "YES"
                body.contains("You are Open,") -> "Open says."
                body.contains("You are Named,") -> "Named says."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val open = agent("Open", modelId)
        val named = agent("Named", modelId)
        val id = create("Room", agents = listOf(open to "JUDGES", named to "MENTIONED"))
        val frames = hub.follow(id)

        say(id, "thoughts?")
        awaitAsked("You are Open,")
        say(id, "@Named hello")
        awaitAsked("You are Named,")
        // Both at once, the named lane shown first.
        awaitWorking(id, "Named", "Open")

        assertThat(stopAgent(id, named)).isTrue()
        awaitWorking(id, "Open")
        assertThat(stopAgent(id, open)).isTrue()
        awaitWorking(id)

        release("You are Open,")
        release("You are Named,")
        Thread.sleep(500)
        assertThat(lines(id)).containsExactly("thoughts?", "@Named hello")
        val stopped = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.filter { it.event == "stopped" }.toList()
        assertThat(stopped).hasSize(2)
        hub.leave(id, frames)
    }

    /**
     * Stopped, an agent that judges for itself stays out of the conversation until it is named: the next
     * post - somebody answering the Stop, as on prod - queued it to judge the backlog again, and it was
     * working three seconds after it had been stopped.
     */
    @Test
    fun `a stopped agent judges nothing more until it is named`() {
        hold("You are Quiet,")
        val endpoint = serve { body ->
            when {
                body.contains("Should Quiet reply") -> "YES"
                body.contains("You are Quiet,") -> "Quiet says."
                else -> "?"
            }
        }
        val quiet = agent("Quiet", model(endpoint))
        val id = create("Room", agents = listOf(quiet to "JUDGES"))

        say(id, "thoughts?")
        awaitAsked("You are Quiet,")
        awaitWorking(id, "Quiet")
        assertThat(stopAgent(id, quiet)).isTrue()
        awaitWorking(id)
        release("You are Quiet,")

        say(id, "did it stop?")
        Thread.sleep(700)
        assertThat(answering.queued(id)).isEmpty()
        assertThat(lines(id)).containsExactly("thoughts?", "did it stop?")

        say(id, "@Quiet you may speak now")
        awaitAgentLines(id, "Quiet says.")
    }

    /**
     * An agent named by an agent while it answers in the open lane is queued
     * for the named lane, not dropped, and answers once that turn ends - the
     * mention its first turn never read, although that turn's answer is the
     * thread's last line by then.
     */
    @Test
    fun `an agent named while it answers in the open lane answers the mention after that turn`() {
        hold("You are Open,")
        val endpoint = serve { body ->
            when {
                body.contains("Should Open reply") -> "YES"
                body.contains("You are Open,") -> if (body.contains("please check the logs")) "Open: logs are clean." else "Open: first thoughts."
                body.contains("You are Caller,") -> "@Open please check the logs."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val open = agent("Open", modelId)
        val caller = agent("Caller", modelId)
        val id = create("Room", agents = listOf(open to "JUDGES", caller to "MENTIONED"))

        say(id, "thoughts?")
        awaitAsked("You are Open,")
        say(id, "@Caller get Open on it")
        awaitAgentLines(id, "@Open please check the logs.")
        await().atMost(Duration.ofSeconds(10)).untilAsserted { assertThat(answering.queued(id).map { it["name"] }).containsExactly("Open") }

        release("You are Open,")
        awaitAgentLines(id, "@Open please check the logs.", "Open: first thoughts.", "Open: logs are clean.")
    }

    /**
     * The agents nobody named judge each message in an order drawn for it, so
     * the one that joined first does not always lead; a named agent still goes
     * first. Seeded, so the orders are known.
     */
    @Test
    fun `the agents nobody named are queued in a fresh order each message, after the named ones`() {
        val endpoint = serve { body -> if (body.contains("You are Named,")) "Named here." else "NO" }
        val modelId = model(endpoint)
        val judges = listOf("Alpha", "Beta", "Gamma")
        val ids = judges.map { agent(it, modelId) }
        val named = agent("Named", modelId)
        val id = create("Room", agents = ids.map { it to "JUDGES" } + (named to "MENTIONED"))

        // A seed whose first two draws differ from each other and from the order they joined in.
        fun draws(seed: Long): List<List<String>> {
            val random = java.util.Random(seed)
            return List(2) { judges.toMutableList().also { it.shuffle(random) } }
        }
        val seed = (1L..1000L).first { draws(it).let { (one, two) -> one != two && one != judges } }
        val (first, second) = draws(seed)
        val target = org.springframework.test.util.AopTestUtils.getTargetObject<GroupChatAgents>(answering)
        val before = target.order
        target.order = java.util.Random(seed)
        try {
            // Distinct: a judging call asked again after a dropped connection is still one agent judging.
            fun judgedOrder(from: Int) = asked.drop(from).mapNotNull { body -> judges.firstOrNull { body.contains("Should $it reply") } }.distinct()

            say(id, "morning all")
            await().atMost(Duration.ofSeconds(15)).until { judgedOrder(0).size == 3 }
            assertThat(judgedOrder(0)).isEqualTo(first)
            await().atMost(Duration.ofSeconds(5)).until { answering.working(id).isEmpty() && answering.reading(id) == null && answering.queued(id).isEmpty() }

            val from = asked.size
            say(id, "@Named anything new?")
            await().atMost(Duration.ofSeconds(15)).until { judgedOrder(from).size == 3 }
            // Named answered before any of them was asked; they judged in the second draw's order.
            assertThat(asked.drop(from).first()).contains("You are Named,")
            assertThat(judgedOrder(from)).isEqualTo(second)
        } finally {
            target.order = before
        }
    }

    /**
     * "Is working" ends with the turn on every ending (#61): "idle" was posted before the agent left the
     * channel's working list, so a page that connected in between was told the agent was working - and,
     * having joined after the idle, never heard it stop. Stop then had nothing to stop. By the time the
     * idle is out, the list no longer holds the agent: an answer, a pass and a Stop alike.
     */
    @Test
    fun `an agent is off the working list before its idle goes out, however its turn ends`() {
        hold("You are Stopped,")
        val endpoint = serve { body ->
            when {
                body.contains("You are Answers,") -> "Answers: here it is."
                body.contains("You are Passes,") -> GroupChatAgents.PASS
                body.contains("You are Stopped,") -> "Stopped: never lands."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val answers = agent("Answers", modelId)
        val passes = agent("Passes", modelId)
        val stopped = agent("Stopped", modelId)
        val id = create("Room", agents = listOf(answers to "MENTIONED", passes to "MENTIONED", stopped to "MENTIONED"))
        // What the working list held at the instant each idle was said: the queue hears it on the agent's own
        // thread, inside the hub's post, so the check is the ordering itself and not a race against it.
        val atIdle = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val frames = hub.follow(
            id,
            object : java.util.concurrent.LinkedBlockingQueue<GroupChatEvent>() {
                override fun offer(e: GroupChatEvent): Boolean {
                    if (e.event == "idle") atIdle += (e.payload as Map<*, *>)["agentId"].toString() to answering.working(id).map { it.agentId.toString() }
                    return super.offer(e)
                }
            },
        )

        say(id, "@Answers @Passes @Stopped status?")
        await().atMost(Duration.ofSeconds(15)).until { atIdle.size >= 2 }
        awaitAsked("You are Stopped,")
        assertThat(stopAgent(id, stopped)).isTrue()
        await().atMost(Duration.ofSeconds(15)).until { atIdle.size >= 3 }
        release("You are Stopped,")

        assertThat(atIdle.map { it.first }).containsExactly(answers.toString(), passes.toString(), stopped.toString())
        atIdle.forEach { (agentId, working) -> assertThat(working).describedAs("working when $agentId's idle went out").doesNotContain(agentId) }
        awaitWorking(id)
        hub.leave(id, frames)
    }

    private fun awaitWorking(id: Long, vararg names: String) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted {
            assertThat(answering.working(id).map { it.name + (if (it.hangup.hungUp) " (hung up)" else "") }).containsExactly(*names)
        }
    }

    private fun stopAgent(id: Long, agentId: Long): Boolean =
        graphQlTester.document("""mutation { stopGroupChatAgent(id: $id, agentId: $agentId) }""").execute()
            .path("stopGroupChatAgent").entity(Boolean::class.java).get()

    private fun hold(key: String) {
        holds[key] = CountDownLatch(1)
    }

    private fun release(key: String) {
        holds[key]?.countDown()
    }

    private fun awaitAsked(key: String) {
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).until { asked.any { it.contains(key) } }
    }

    private fun create(title: String, agents: List<Pair<Long, String>>): Long {
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun say(id: Long, text: String) {
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text") { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

    private fun lines(id: Long): List<String> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).get()

    private fun awaitAgentLines(id: Long, vararg expected: String) {
        await().pollInSameThread().atMost(Duration.ofSeconds(10)).untilAsserted {
            val said = graphQlTester.document("""{ groupChatMessages(id: $id) { content agentId } }""").execute()
                .path("groupChatMessages").entityList(Map::class.java).get()
            assertThat(said.filter { it["agentId"] != null }.map { it["content"] }).containsExactly(*expected)
        }
    }

    /** A model that answers whatever [reply] says, each request on its own thread, held first where [holds] says. */
    private fun serve(reply: (String) -> String): String {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.executor = Executors.newCachedThreadPool()
        stub.createContext("/chat/completions") { exchange ->
            try {
                val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
                asked += body
                // Headers first, as a provider that has started answering does: what a Stop tears down is the body.
                exchange.responseHeaders.add("Content-Type", "application/json")
                /*
                 * A connection per call: a kept-alive one the server has since closed is what the client
                 * picks up next under load, and that call fails and is asked again.
                 */
                exchange.responseHeaders.add("Connection", "close")
                exchange.sendResponseHeaders(200, 0)
                /*
                 * And a blank line every so often while held, as a provider streaming its thinking sends
                 * something: the server holds back headers with nothing after them, and a read blocked on a
                 * silent stream notices a Stop only when the next bytes come.
                 */
                val held = holds.entries.firstOrNull { body.contains(it.key) }?.value
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
                do {
                    exchange.responseBody.write('\n'.code)
                    exchange.responseBody.flush()
                } while (held != null && !held.await(100, TimeUnit.MILLISECONDS) && System.nanoTime() < until)
                val answer = reply(body).replace("\"", "\\\"")
                val bytes = """{"choices":[{"message":{"role":"assistant","content":"$answer"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                    .toByteArray(StandardCharsets.UTF_8)
                exchange.responseBody.use { it.write(bytes) }
                answered += body
            } catch (_: java.io.IOException) {
                // The caller hung up - a Stop - while it was held.
            } finally {
                exchange.close()
            }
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
