package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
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
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * What a model writes beside its tool calls is in front of it on the next
 * round, and on the next turn.
 *
 * A chat agent on llama.cpp answered "I meant 'really'" with "Ah - you meant
 * 'really?'" and a tool_find, then wrote the same acknowledgement again beside
 * the next round's calls, and again after that, as if it had never seen its own
 * words. If the assistant message holding the calls went back with no
 * `content`, that is exactly what the model would do - so this drives a real
 * chat turn over a streaming llama.cpp-shaped stub and reads what the next
 * rounds were actually sent. They carry it; what they do not carry, unless the
 * provider's "send reasoning" is on, is the thinking that came before it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class RemarkBesideCallsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val streaming: ChatStreamAPI,
) {

    private val json = ObjectMapper()
    private var workspaceId: Long = 0
    private var agentId: Long = 0
    private lateinit var server: HttpServer

    /** Every request that offered tools, in order: the agent's rounds, and nothing else. */
    private val rounds = CopyOnWriteArrayList<JsonNode>()

    @BeforeEach
    fun make() {
        rounds.clear()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "remark-${System.nanoTime()}")).id)
        agentId = requireNotNull(agents.save(Agent(workspaceId = workspaceId, name = "Remarker", type = AgentType.LLM, modelId = model(serve()))).id)
    }

    @AfterEach
    fun stop() {
        if (::server.isInitialized) server.stop(0)
    }

    @Test
    fun `the words beside a call go back with the call, on every later round and the next turn`() {
        val chatId = graphQlTester.document("""mutation { startChat(input: { workspaceId: $workspaceId, title: "Probe" }) { id } }""")
            .execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { agentId } }""").execute().errors().verify()

        assertThat(say(chatId, ASKED)).contains(ANSWER)
        assertThat(rounds).hasSize(3)
        // Streamed, as a watched chat on llama.cpp is: the SDK's stream reader, not the blocking one.
        assertThat(rounds).allMatch { it.path("stream").asBoolean(false) }

        // Round two: the message that asked for call_1 carries what was written beside it.
        assertThat(asking(rounds[1], "call_1")?.path("content")?.asString()).isEqualTo(FIRST)
        // Round three: both earlier rounds' words, each in front of its own calls.
        assertThat(asking(rounds[2], "call_1")?.path("content")?.asString()).isEqualTo(FIRST)
        assertThat(asking(rounds[2], "call_2")?.path("content")?.asString()).isEqualTo(SECOND)

        // And the next turn, which is built from what this one kept.
        assertThat(say(chatId, THANKS)).contains(WELCOME)
        val next = rounds.last()
        assertThat(asking(next, "call_1")?.path("content")?.asString()).isEqualTo(FIRST)
        assertThat(asking(next, "call_2")?.path("content")?.asString()).isEqualTo(SECOND)
    }

    /** The assistant message in [body] that asked for the call [id], or null where none did. */
    private fun asking(body: JsonNode, id: String): JsonNode? =
        body.path("messages").values().firstOrNull { message ->
            message.path("role").asString() == "assistant" &&
                message.path("tool_calls").values().any { it.path("id").asString() == id }
        }

    private fun say(chatId: Long, text: String): String {
        val response = MockHttpServletResponse()
        streaming.stream(chatId, ChatStreamRequest(text), response).writeTo(response.outputStream)
        return response.contentAsString
    }

    /**
     * llama.cpp as the chat reaches it: streamed, the words first and the call
     * after them in the same message, as NemoChonk wrote "Ah - you meant
     * 'really?'" and then asked for tool_find.
     */
    private fun serve(): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange ->
            if (!exchange.requestURI.path.endsWith("/chat/completions")) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
                return@createContext
            }
            val body = json.readTree(exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() })
            val text = body.toString()
            if (!body.has("tools")) {
                answer(exchange, body, words("Probe"))
                return@createContext
            }
            rounds.add(body)
            val frames = when {
                text.contains(THANKS) -> words(WELCOME)
                text.contains("call_2") -> words(ANSWER)
                text.contains("call_1") -> remarked(SECOND, "call_2", """{\"timezone\":\"UTC\"}""")
                else -> remarked(FIRST, "call_1", "{}")
            }
            answer(exchange, body, frames)
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun answer(exchange: HttpExchange, body: JsonNode, frames: List<String>) {
        val streamed = body.path("stream").asBoolean(false)
        val reply = if (streamed) {
            frames.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"
        } else {
            // One whole message, put together from the same pieces.
            val said = frames.mapNotNull { json.readTree(it).path("choices").path(0).path("delta").path("content").asString(null) }.joinToString("")
            """{"choices":[{"message":{"role":"assistant","content":${json.writeValueAsString(said)}}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
        }.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", if (streamed) "text/event-stream" else "application/json")
        exchange.sendResponseHeaders(200, reply.size.toLong())
        exchange.responseBody.use { it.write(reply) }
        exchange.close()
    }

    private fun chunk(delta: String, finish: String? = null) =
        """{"id":"c","object":"chat.completion.chunk","created":1,"model":"stub",""" +
            """"choices":[{"index":0,"delta":$delta,"finish_reason":${finish?.let { "\"$it\"" } ?: "null"}}]}"""

    private fun usage() =
        """{"id":"c","object":"chat.completion.chunk","created":1,"model":"stub","choices":[],""" +
            """"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13}}"""

    /** Words in two frames, as a stream sends them. */
    private fun words(said: String): List<String> {
        val half = said.length / 2
        return listOf(
            chunk("""{"role":"assistant","content":${json.writeValueAsString(said.take(half))}}"""),
            chunk("""{"content":${json.writeValueAsString(said.drop(half))}}"""),
            chunk("{}", "stop"),
            usage(),
        )
    }

    /** Words, then a current_time call in the same message. */
    private fun remarked(said: String, id: String, arguments: String) = listOf(
        chunk("""{"role":"assistant","content":${json.writeValueAsString(said)}}"""),
        chunk("""{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"current_time","arguments":""}}]}"""),
        chunk("""{"tool_calls":[{"index":0,"function":{"arguments":"$arguments"}}]}"""),
        chunk("{}", "tool_calls"),
        usage(),
    )

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "llama ${System.nanoTime()}", type: LLAMA_CPP, endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "NemoChonk", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val ASKED = "I meant 'really'"
        const val FIRST = "Ah - you meant 'really?'. I'll check the search tools properly."
        const val SECOND = "Found them; now the time."
        const val ANSWER = "It is late, really."
        const val THANKS = "Thanks for that"
        const val WELCOME = "You are welcome."
    }
}
