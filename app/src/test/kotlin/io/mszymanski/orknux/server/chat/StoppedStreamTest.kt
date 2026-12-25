package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stop pressed while the model is streaming its answer ends the turn as stopped - not as a provider that could
 * not be reached, asked again.
 *
 * Stop closes the stream the answer is being read from, and the client saw that as a dropped connection: the
 * session said "The provider could not be reached (Stream closed), so the same round was asked again (1 of 5)"
 * and the log carried a stack trace, for a turn somebody had simply stopped (alice, rc.11, #61). Nothing was
 * asked again in the end, because the retry found the hang-up first, but what the session said was untrue.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class StoppedStreamTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val conversation: AgentConversation,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
) {

    private var server: HttpServer? = null
    private val calls = AtomicInteger(0)
    private var streamOpened = CountDownLatch(1)

    /** Whether the stub says nothing at all after its headers, as a local server does while it reads a long prompt. */
    @Volatile
    private var silent = false

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `Stop during a streamed answer ends the turn as stopped, and nothing is asked again`() = stopsCleanly()

    /**
     * What alice's Stop met: Qwen's server was still reading a long prompt, so the stream had its headers and no
     * word yet. That close read as a dropped connection.
     */
    @Test
    fun `Stop before the first word, while the prompt is still being read, ends the turn as stopped too`() {
        silent = true
        stopsCleanly()
    }

    private fun stopsCleanly() {
        streamOpened = CountDownLatch(1)
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "stopped-stream-${System.nanoTime()}")).id)
        val (modelId, agentId) = agent(workspaceId)
        val session = recorder.open(workspaceId, "chat", "stopped-${System.nanoTime()}")
        val hangup = Hangup()
        val stopper = Thread {
            if (streamOpened.await(10, TimeUnit.SECONDS)) {
                hangup.hangUp()
            }
        }
        stopper.isDaemon = true
        stopper.start()

        val started = System.nanoTime()
        val answer = conversation.answer(modelId, agentId, listOf(ChatTurn("user", "Count to a thousand.")), into = session, hangup = hangup, watch = object : RoundWatch {})
        stopper.join(5_000)

        assertThat(streamOpened.count).describedAs("stream opened before Stop fired").isZero()
        assertThat(answer).describedAs(answer.toString()).isInstanceOf(ChatCompletion.Failed::class.java)
        assertThat((answer as ChatCompletion.Failed).reason).isEqualTo("Nobody was left to read the answer")
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(8_000)
        assertThat(calls.get()).describedAs("the round is not asked again").isEqualTo(1)
        val recorded = lines.findAll().filter { it.sessionId == session }.mapNotNull { it.content }
        assertThat(recorded)
            .describedAs("visible stopped notice is recorded in the session")
            .anyMatch { "Nobody was left to read the answer" in it }
        assertThat(recorded)
            .noneMatch { "could not be reached" in it || "asked again" in it }
    }

    // A page watching is what makes the turn stream, as a channel's and a chat's turns do.
    /** An agent on a stub that streams one word of its answer and then holds the stream open, as a long answer does. */
    private fun agent(workspaceId: Long): Pair<Long, Long> {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.executor = java.util.concurrent.Executors.newCachedThreadPool()
        stub.createContext("/chat/completions") { exchange ->
            exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            calls.incrementAndGet()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            if (silent) {
                // llama.cpp's first frame names the role and says no word; then nothing while it reads the prompt.
                val opening = """{"id":"c","object":"chat.completion.chunk","created":1,"model":"stub",""" +
                    """"choices":[{"index":0,"delta":{"role":"assistant","content":null},"finish_reason":null}]}"""
                exchange.responseBody.write("data: $opening\n\n".toByteArray(StandardCharsets.UTF_8))
                exchange.responseBody.flush()
                streamOpened.countDown()
                // The Stop's close of the answer comes back to the reader as a broken read, as it did on prod
                // ("Stream closed"); a connection dropped mid-stream is the same read breaking, and is what this
                // server can do. Thrown rather than closed, so no end of the stream is written.
                Thread.sleep(2_000)
                throw IllegalStateException("the connection drops")
            }
            try {
                exchange.responseBody.use { out ->
                    val chunk = """{"id":"c","object":"chat.completion.chunk","created":1,"model":"stub",""" +
                        """"choices":[{"index":0,"delta":{"role":"assistant","content":"One"},"finish_reason":null}]}"""
                    out.write("data: $chunk\n\n".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    streamOpened.countDown()
                    // Held open far past the test, unless the reader goes away first.
                    repeat(150) {
                        Thread.sleep(100)
                        out.write("data: ${chunk.replace("\"One\"", "\" and one\"")}\n\n".toByteArray(StandardCharsets.UTF_8))
                        out.flush()
                    }
                }
            } catch (_: java.io.IOException) {
                // The reader hung up: that is the point.
            } finally {
                exchange.close()
            }
        }
        stub.start()
        server = stub
        val endpoint = "http://${stub.address.hostString}:${stub.address.port}"
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", type: OPENAI, secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Streamer", type: LLM }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "Streamer", modelId: $modelId }) { id } }""")
            .execute().errors().verify()
        return modelId to agentId
    }
}
