package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.chat.ChatTurnSweeper
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.http.HttpStatus
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger

/**
 * The quick chat's questions are kept and answered on the server.
 *
 * The panel used to hold its conversation in the browser and wait on one
 * request for the answer, so a reload, a closed tab or a restart lost both.
 * Asserted: a question is answered with nobody holding a request open, the
 * conversation is there to draw again, New conversation puts it away, Stop
 * keeps no answer, and a question cut off by a restart is asked again.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class QuickChatAsksTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val api: QuickChatAPI,
    @Autowired val asks: QuickChatAskRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val sweeper: ChatTurnSweeper,
    @Autowired val agents: io.mszymanski.orknux.server.agent.AgentRepository,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private val asked = AtomicInteger()

    /** What each request to the stub model carried, in order. */
    private val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        asks.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "quick-${System.nanoTime()}")).id)
        asked.set(0)
        bodies.clear()
    }

    @AfterEach
    fun stop() {
        if (::server.isInitialized) server.stop(0)
        asks.deleteAll()
    }

    @Test
    fun `a question is answered on the server and kept as the conversation`() {
        model(serveSaying("It ran at six."))

        val id = idOf(api.begin(workspaceId, request("Did the sync run?")).body)
        val answered = body(api.asked(workspaceId, id, 10).body)

        assertThat(answered["status"]).isEqualTo("ANSWERED")
        assertThat(answered["answer"]).isEqualTo("It ran at six.")

        val thread = body(api.thread(workspaceId).body)
        assertThat((thread["messages"] as List<*>).map { (it as Map<*, *>)["content"] })
            .containsExactly("Did the sync run?", "It ran at six.")
        assertThat(thread["pending"]).isNull()

        api.clear(workspaceId)
        assertThat(body(api.thread(workspaceId).body)["messages"] as List<*>).isEmpty()
    }

    @Test
    fun `a question stopped keeps no answer`() {
        model(serveSaying("Too late.", delayMillis = 1_500))

        val id = idOf(api.begin(workspaceId, request("Slow one?")).body)
        assertThat(body(api.thread(workspaceId).body)["pending"]).isEqualTo(id.toString())
        api.stop(workspaceId, id)
        Thread.sleep(2_500)

        val after = body(api.asked(workspaceId, id, 0).body)
        assertThat(after["status"]).isEqualTo("STOPPED")
        assertThat(after["answer"]).isNull()
    }

    @Test
    fun `a question cut off by a restart is asked again`() {
        model(serveSaying("Answered by the next server."))
        val cut = asks.save(
            QuickChatAsk(
                workspaceId = workspaceId,
                userId = "alice",
                messages = """[{"role":"user","content":"Still there?"}]""",
                beatAt = OffsetDateTime.now().minusMinutes(10),
            ),
        )

        assertThat(sweeper.sweep()).isEqualTo(1)

        val answered = body(api.asked(workspaceId, requireNotNull(cut.id), 10).body)
        assertThat(answered["status"]).isEqualTo("ANSWERED")
        assertThat(answered["answer"]).isEqualTo("Answered by the next server.")
        assertThat(asked.get()).isEqualTo(1)
    }

    /** A person's Claude Code is never asked the same thing twice by the server: it may have done it already. */
    @Test
    fun `a question to My Claude Code cut off by a restart is not asked again`() {
        model(serveSaying("Not this."))
        val cut = asks.save(
            QuickChatAsk(
                workspaceId = workspaceId,
                userId = "alice",
                messages = """[{"role":"user","content":"Rename the workflow"}]""",
                answeredBy = io.mszymanski.orknux.server.chat.ANSWERED_BY_CLAUDE_CODE,
                beatAt = OffsetDateTime.now().minusMinutes(10),
            ),
        )

        assertThat(sweeper.sweep()).isEqualTo(0)

        val after = body(api.asked(workspaceId, requireNotNull(cut.id), 0).body)
        assertThat(after["status"]).isEqualTo("FAILED")
        assertThat(after["error"] as String).contains("Claude Code", "not asked again")
        assertThat(asked.get()).isEqualTo(0)
    }

    @Test
    fun `a workspace with no quick chat model is refused before anything is kept`() {
        val refused = api.begin(workspaceId, request("Anyone?"))

        assertThat(refused.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(asks.findAll()).isEmpty()
    }

    @Test
    fun `nobody reads another person's question`() {
        model(serveSaying("Mine."))
        val theirs = asks.save(QuickChatAsk(workspaceId = workspaceId, userId = "bob", messages = "[]"))

        assertThat(api.asked(workspaceId, requireNotNull(theirs.id), 0).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    /**
     * Any chat model or agent of the workspace can answer, not only the
     * workspace's quick chat model - the choice the panel's Answered by makes.
     */
    @Test
    fun `another chat model of the workspace answers where the panel chose it`() {
        val endpoint = serveSaying("From the second.")
        model(endpoint, name = "first")
        val second = model(endpoint, name = "second")

        val id = idOf(api.begin(workspaceId, request("Who are you?", "model:$second")).body)
        val answered = body(api.asked(workspaceId, id, 10).body)

        assertThat(answered["status"]).isEqualTo("ANSWERED")
        assertThat(answered["answer"]).isEqualTo("From the second.")
        assertThat(bodies.single()).containsPattern(""""model"\s*:\s*"second"""")
        assertThat(asks.findById(id).get().answeredBy).isEqualTo("model:$second")
    }

    @Test
    fun `left out, the workspace's quick chat model answers as before`() {
        val endpoint = serveSaying("From the first.")
        model(endpoint, name = "first")
        model(endpoint, name = "second")

        val id = idOf(api.begin(workspaceId, request("Who are you?")).body)
        assertThat(body(api.asked(workspaceId, id, 10).body)["answer"]).isEqualTo("From the first.")
        assertThat(bodies.single()).containsPattern(""""model"\s*:\s*"first"""")
        assertThat(asks.findById(id).get().answeredBy).isNull()
    }

    @Test
    fun `an agent of the workspace answers as itself, with where the person is`() {
        val endpoint = serveSaying("As the agent.")
        model(endpoint, name = "first")
        val its = model(endpoint, name = "agents-own")
        val agent = agent("Zed", its, prompt = "You are Zed, who keeps the nightly sync.")

        val id = idOf(api.begin(workspaceId, request("Did the sync run?", "agent:$agent")).body)
        val answered = body(api.asked(workspaceId, id, 10).body)

        assertThat(answered["status"]).isEqualTo("ANSWERED")
        assertThat(answered["answer"]).isEqualTo("As the agent.")
        val sent = bodies.last()
        assertThat(sent).containsPattern(""""model"\s*:\s*"agents-own"""")
        assertThat(sent).contains("You are Zed, who keeps the nightly sync.", "/workspace/$workspaceId/executions")
    }

    @Test
    fun `a model or an agent of another workspace is refused in words, with a code, and nothing is kept`() {
        val endpoint = serveSaying("Never.")
        model(endpoint, name = "first")
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        val theirModel = model(endpoint, name = "theirs", workspace = elsewhere)
        val theirAgent = agent("Theirs", theirModel, workspace = elsewhere)
        val switchedOff = agent("Off", model(endpoint, name = "mine"), enabled = false)

        for (named in listOf("model:$theirModel", "agent:$theirAgent", "agent:$switchedOff", "somebody")) {
            val refused = api.begin(workspaceId, request("Anyone?", named))
            assertThat(refused.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
            val said = body(refused.body)
            assertThat(said["code"]).isEqualTo("QuickChatAnswererInvalid")
            assertThat(said["error"] as String).contains("Choose a chat model or an agent of this workspace", named)
            assertThat(said["arguments"]).isEqualTo(mapOf("answeredBy" to named))
        }
        assertThat(api.ask(workspaceId, request("Anyone?", "model:$theirModel")).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(asks.findAll()).isEmpty()
        assertThat(asked.get()).isEqualTo(0)
    }

    private fun agent(name: String, modelId: Long, prompt: String? = null, workspace: Long = workspaceId, enabled: Boolean = true): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspace, name: "$name", type: LLM }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        val held = agents.findById(id).get()
        held.modelId = modelId
        held.systemPrompt = prompt
        held.enabled = enabled
        agents.save(held)
        return id
    }

    private fun request(question: String, answeredBy: String? = null) =
        QuickChatRequest(
            messages = listOf(QuickChatMessage("user", question)),
            page = PageContext("Executions", "/workspace/$workspaceId/executions"),
            answeredBy = answeredBy,
        )

    @Suppress("UNCHECKED_CAST")
    private fun body(said: Any?): Map<String, Any?> = said as Map<String, Any?>

    private fun idOf(said: Any?): Long = (body(said)["id"] as String).toLong()

    private fun model(endpoint: String, name: String = "stub", workspace: Long = workspaceId): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspace, name: "Stub $name", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()

        return graphQlTester.document(
            """mutation { createModel(input: {
                 providerId: $providerId, name: "Stub $name", modelId: "$name", kind: CHAT
               }) { id } }""",
        ).execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
    }

    private fun serveSaying(said: String, delayMillis: Long = 0): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/chat/completions") { exchange ->
            bodies += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            asked.incrementAndGet()
            if (delayMillis > 0) Thread.sleep(delayMillis)
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"$said"}}]}""".toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }
}
