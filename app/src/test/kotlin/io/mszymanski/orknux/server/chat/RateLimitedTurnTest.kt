package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * A turn the provider rate limits waits it out and asks the same round again,
 * whoever's turn it is.
 *
 * Only a workflow step's failure used to be retried - by its node's policy,
 * the whole step over - so a main agent on a node came back from an Azure token
 * limit while an agent it asked ended "could not answer" mid-work, and in a
 * chat nothing was retried at all. The turn is what every one of them shares,
 * so the wait is there. Driven against a stub that answers 429 with no
 * Retry-After - which the client hands straight back - and then answers.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RateLimitedTurnTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val conversation: AgentConversation,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val tunables: Tunables,
    @Autowired val chats: ChatService,
    @Autowired val chatRows: ChatSessionRepository,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val calls = AtomicInteger(0)

    @BeforeEach
    fun reset() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "rate-limited-${System.nanoTime()}")).id)
        calls.set(0)
        // The shortest wait there is, so the test waits seconds rather than a minute; and the
        // installation's number of waits, which the suite otherwise turns off.
        tunables.set(Tunable.RATE_LIMIT_LONGEST_SECONDS, 5, "test")
        tunables.set(Tunable.RATE_LIMIT_RETRIES, 5, "test")
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        tunables.set(Tunable.RATE_LIMIT_LONGEST_SECONDS, null, "test")
        tunables.set(Tunable.RATE_LIMIT_RETRIES, null, "test")
    }

    @Test
    fun `a rate-limited round is waited out and asked again, and the session says so`() {
        val (modelId, agentId) = agent(limitedTimes = 1)
        val session = recorder.open(workspaceId, "chat", "rate-${System.nanoTime()}")

        val started = System.nanoTime()
        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Two and two?")), into = session)

        assertThat(answer).describedAs(answer.toString()).isInstanceOf(ChatCompletion.Answered::class.java)
        assertThat((answer as ChatCompletion.Answered).content).isEqualTo("Four.")
        assertThat(calls.get()).isEqualTo(2)
        assertThat((System.nanoTime() - started) / 1_000_000).isGreaterThanOrEqualTo(4_500)
        assertThat(lines.findAll().filter { it.sessionId == session }.mapNotNull { it.content })
            .anyMatch { "rate limited" in it && "(1 of 5)" in it }
    }

    /**
     * And the page watching is told, at the start of each wait: a chat sat on
     * the question for minutes with nothing on screen while this went on.
     */
    @Test
    fun `the page watching the turn is told it is waiting, how long and which attempt`() {
        val (modelId, agentId) = agent(limitedTimes = 1)
        val told = mutableListOf<String>()
        val watch = object : RoundWatch {
            override fun waiting(why: String, seconds: Long, attempt: Int, of: Int) {
                told += "$seconds s, $attempt of $of: $why"
            }
        }

        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Two and two?")), watch = watch)

        assertThat(answer).isInstanceOf(ChatCompletion.Answered::class.java)
        assertThat(told).hasSize(1)
        assertThat(told.single()).startsWith("5 s, 1 of 5: ").contains("exceeded token rate limit")
    }

    /**
     * A chat whose turn failed says why under the question, on any page that
     * opens it - read back from what the failure left - and stops saying so
     * once the question has an answer.
     */
    @Test
    fun `a chat whose last question failed says why, and an answered one says nothing`() {
        tunables.set(Tunable.RATE_LIMIT_RETRIES, 0, "test")
        val (modelId, agentId) = agent(limitedTimes = 5)
        val chat = chats.start(workspaceId, "alice", "Limited chat", agentId)
        val id = requireNotNull(chat.id)
        chats.beginSend(id, "Two and two?")
        val session = chatRows.findByIdOrNull(id)?.llmSessionId
            ?: recorder.open(workspaceId, "chat", "limited-${System.nanoTime()}").also { opened ->
                chatRows.save(requireNotNull(chatRows.findByIdOrNull(id)).apply { llmSessionId = opened })
            }

        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Two and two?")), into = session)
        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)

        val reason = graphQlTester.document("""{ chatFailure(id: $id) { reason at } }""")
            .execute().errors().verify().path("chatFailure.reason").entity(String::class.java).get()
        assertThat(reason).contains("exceeded token rate limit")

        val other = chats.start(workspaceId, "alice", "Never asked", agentId)
        graphQlTester.document("""{ chatFailure(id: ${other.id}) { reason } }""")
            .execute().errors().verify().path("chatFailure").valueIsNull()
    }

    @Test
    fun `it gives up after the setting's number of waits`() {
        tunables.set(Tunable.RATE_LIMIT_RETRIES, 1, "test")
        val (modelId, agentId) = agent(limitedTimes = 5)

        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Two and two?")))

        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)
        assertThat(calls.get()).isEqualTo(2)
    }

    @Test
    fun `an answered round starts the count over, so a later stretch of refusals gets the whole allowance`() {
        // One wait allowed. Refused, then a round that asks for a tool, then refused again, then the answer:
        // the second refusal is the first of its own stretch, not the second of the turn - which gave up there.
        tunables.set(Tunable.RATE_LIMIT_RETRIES, 1, "test")
        val call = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function",""" +
            """"function":{"name":"${DateTools.NOW}","arguments":"{}"}}]},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":3,"completion_tokens":1}}"""
        val (modelId, agentId) = agent(limitedTimes = 0, script = listOf(429 to LIMITED, 200 to call, 429 to LIMITED))

        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "What time is it, then two and two?")))

        assertThat(answer).describedAs(answer.toString()).isInstanceOf(ChatCompletion.Answered::class.java)
        assertThat(calls.get()).isEqualTo(4)
    }

    @Test
    fun `Stop ends the wait at once`() {
        val (modelId, agentId) = agent(limitedTimes = 5)
        val hangup = Hangup()
        Thread { Thread.sleep(500); hangup.hangUp() }.start()

        val started = System.nanoTime()
        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Two and two?")), hangup = hangup)

        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(4_000)
        assertThat(calls.get()).isEqualTo(1)
    }

    /** An agent on a stub that answers 429, with no Retry-After, [limitedTimes] times and then "Four.". */
    private fun agent(limitedTimes: Int, script: List<Pair<Int, String>> = emptyList()): Pair<Long, Long> {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.createContext("/chat/completions") { exchange ->
            exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val at = calls.getAndIncrement()
            val (status, body) = if (at < script.size) {
                script[at]
            } else if (at < limitedTimes) {
                429 to LIMITED
            } else {
                200 to """{"choices":[{"message":{"role":"assistant","content":"Four."},"finish_reason":"stop"}],""" +
                    """"usage":{"prompt_tokens":3,"completion_tokens":1}}"""
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        stub.start()
        server = stub
        val endpoint = "http://${stub.address.hostString}:${stub.address.port}"
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", type: OPENAI, secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        // The client's own Retry-After wait is not what is under test.
        requireNotNull(providers.findByIdOrNull(providerId)).let { it.acceptRetryAfter = false; providers.save(it) }
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Limited", type: LLM }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Limited", modelId: $modelId }) { id } }""")
            .execute().errors().verify()
        return modelId to agentId
    }

    private companion object {
        const val LIMITED = """{"error":{"code":"429","message":"Your requests to stub have exceeded token rate limit."}}"""
    }
}
