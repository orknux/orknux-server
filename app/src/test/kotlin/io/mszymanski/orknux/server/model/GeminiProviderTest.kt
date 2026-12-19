package io.mszymanski.orknux.server.model

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatParameters
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelChatClient
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.llm.SessionPrompt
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
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A GEMINI provider, end to end against a stub of Google's OpenAI-compatible
 * surface: created through the API (which is also the schema's CHECK taking
 * the new type, on whichever engine the suite runs), checked, listed, and
 * called - a call asked for, answered, and the answer heard.
 *
 * The stub sits under `/v1beta/openai/`, as Google's does, and answers what
 * Google answers where it differs from OpenAI: ids listed as `models/...`, and
 * a tool call carrying `extra_content.google.thought_signature`, which Gemini 3
 * refuses the next round without. No network: the stub is on the loopback.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GeminiProviderTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val chat: ModelChatClient,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val prompts: SessionPrompt,
) {

    private lateinit var server: HttpServer
    private var workspaceId: Long = 0

    /** Every request the stub took: its path, its Authorization header and its body. */
    private val seen = CopyOnWriteArrayList<Seen>()

    /** What a streamed request is answered with; a test may swap in another shape of Google's stream. */
    @Volatile private var streamed: String = STREAMED_CALL

    private data class Seen(val path: String, val authorization: String?, val body: String)

    @BeforeEach
    fun start() {
        seen.clear()
        streamed = STREAMED_CALL
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "gemini-${UUID.randomUUID()}")).id)

        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext(BASE_PATH) { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val path = exchange.requestURI.path
            seen += Seen(path, exchange.requestHeaders.getFirst("Authorization"), body)
            when {
                path == "${BASE_PATH}models" -> reply(exchange, "application/json", LISTING)
                path != "${BASE_PATH}chat/completions" -> reply(exchange, "application/json", """{"error":"no"}""", 404)
                // A round that carries the tool's answer is answered in words; the first asks for the tool.
                body.contains(""""role":"tool"""") -> reply(exchange, "application/json", WORDS)
                body.contains(""""stream":true""") -> reply(exchange, "text/event-stream", streamed)
                else -> reply(exchange, "application/json", CALL)
            }
        }
        // Google's native list, beside the OpenAI surface at the same version: what says each model's limits.
        server.createContext(NATIVE_MODELS) { exchange ->
            seen += Seen(exchange.requestURI.path, exchange.requestHeaders.getFirst("x-goog-api-key"), "")
            reply(exchange, "application/json", NATIVE_LISTING)
        }
        server.start()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        providers.findAll().filter { it.workspaceId == workspaceId }.forEach { provider ->
            models.findAll().filter { it.providerId == provider.id }.forEach(models::delete)
            providers.delete(provider)
        }
    }

    @Test
    fun `a Gemini provider is checked and lists its models without Google's models prefix`() {
        val id = provider()

        graphQlTester.document("""mutation { testModelProvider(id: $id) { status lastCheckMessage } }""")
            .execute()
            .path("testModelProvider.status").entity(String::class.java).isEqualTo("CONNECTED")
            .path("testModelProvider.lastCheckMessage").entity(String::class.java).isEqualTo("Connected; 4 models listed")

        graphQlTester.document("""{ discoveredModels(providerId: $id) { modelId } }""")
            .execute()
            .path("discoveredModels[*].modelId").entityList(String::class.java)
            .containsExactly("gemini-2.5-flash", "gemini-3-pro-preview", "gemini-3.1-flash-lite-001", "gemini-helium-latest")

        // The key went as a bearer token, which is what Google's OpenAI surface documents...
        assertThat(seen.filter { it.path == "${BASE_PATH}models" }).isNotEmpty.allSatisfy {
            assertThat(it.authorization).isEqualTo("Bearer $KEY")
        }
        // ...and in x-goog-api-key to the native list, which is what that one documents.
        assertThat(seen.filter { it.path == NATIVE_MODELS }).isNotEmpty.allSatisfy {
            assertThat(it.authorization).isEqualTo(KEY)
        }
        assertThat(providers.findByIdOrNull(id)?.type).isEqualTo(ProviderType.GEMINI)
    }

    @Test
    fun `Choose from carries Google's limits, and Test Connection fills them into a model that has none`() {
        val id = provider()

        // Sorted by id, so the fourth is gemini-helium-latest.
        graphQlTester.document(
            """{ discoveredModels(providerId: $id) { modelId contextWindow maxOutput kindGuess } }""",
        ).execute()
            .path("discoveredModels[3].modelId").entity(String::class.java).isEqualTo("gemini-helium-latest")
            .path("discoveredModels[3].contextWindow").entity(Int::class.java).isEqualTo(1_048_576)
            .path("discoveredModels[3].maxOutput").entity(Int::class.java).isEqualTo(65_536)
            // Nothing in the id says what it is.
            .path("discoveredModels[3].kindGuess").valueIsNull()

        // Added with nothing, then listed again by Test Connection: the limits from Google, and no price at all.
        val modelId = model(id, "gemini-helium-latest")
        graphQlTester.document("""mutation { testModelProvider(id: $id) { status } }""").execute()
        val model = models.findByIdOrNull(modelId)!!
        assertThat(model.contextWindow).isEqualTo(1_048_576)
        assertThat(model.maxOutput).isEqualTo(65_536)
        assertThat(model.inputCostPerMillion).isNull()
        assertThat(model.outputCostPerMillion).isNull()

        // A limit somebody typed is theirs: listing again does not write over it.
        models.save(model.apply { contextWindow = 200_000 })
        graphQlTester.document("""mutation { testModelProvider(id: $id) { status } }""").execute()
        assertThat(models.findByIdOrNull(modelId)!!.contextWindow).isEqualTo(200_000)
    }

    @Test
    fun `a tool call round-trips with its thought signature, and the answer is heard`() {
        val modelId = model(provider(), "gemini-3-pro-preview")
        models.findByIdOrNull(modelId)!!.apply { reasoningEffort = "high" }.let(models::save)
        val weather = listOf(ToolSpec("weather", "Look it up", listOf(ToolParameterSpec("city", "Which city", true))))
        val asked = listOf(ChatTurn("user", "Weather in Warsaw?"))

        val called = chat.complete(modelId, asked, weather)

        assertThat(called).describedAs(called.toString()).isInstanceOf(ChatCompletion.CalledTools::class.java)
        val call = (called as ChatCompletion.CalledTools).calls.single()
        assertThat(call.name).isEqualTo("weather")
        assertThat(call.arguments).isEqualTo("""{"city":"Warsaw"}""")
        assertThat(call.extra).contains(SIGNATURE)

        // Kept through the session's own record, which is where a later round reads the call from.
        val kept = prompts.decode(prompts.encode(called.turn))
        assertThat(kept.asked.single().extra).isEqualTo(call.extra)

        val answered = chat.complete(
            modelId,
            asked + kept + ChatTurn(role = "user", content = "Sunny, 21C", respondingTo = call.id),
            weather,
        )

        assertThat(answered).describedAs(answered.toString()).isInstanceOf(ChatCompletion.Answered::class.java)
        assertThat((answered as ChatCompletion.Answered).content).isEqualTo("It is sunny in Warsaw.")

        val rounds = seen.filter { it.path.endsWith("/chat/completions") }
        assertThat(rounds).hasSize(2).allSatisfy { assertThat(it.authorization).isEqualTo("Bearer $KEY") }
        assertThat(rounds[0].body)
            .contains(""""model":"gemini-3-pro-preview"""")
            .contains(""""reasoning_effort":"high"""")
            .contains(""""name":"weather"""")
        // The signature goes back on the call it came with, or Gemini 3 answers 400.
        assertThat(rounds[1].body)
            .contains(""""tool_call_id":"call_1"""")
            .contains(""""extra_content":{"google":{"thought_signature":"$SIGNATURE"}}""")
    }

    @Test
    fun `a streamed call keeps its thought signature too`() {
        val modelId = model(provider(), "gemini-3-pro-preview")

        val called = chat.stream(modelId, listOf(ChatTurn("user", "Weather?")), emptyList()) {}

        assertThat(called).describedAs(called.toString()).isInstanceOf(ChatCompletion.CalledTools::class.java)
        val call = (called as ChatCompletion.CalledTools).calls.single()
        assertThat(call.arguments).isEqualTo("""{"city":"Warsaw"}""")
        assertThat(call.extra).contains(SIGNATURE)
    }

    @Test
    fun `a streamed call without an index - as Google's stream sends them - is still heard, two calls as two`() {
        // The SDK's index() threw "`index` is not set" on these, and every call a Gemini agent made failed.
        streamed = STREAMED_CALLS_WITHOUT_INDEX
        val modelId = model(provider(), "gemini-3-flash")

        val called = chat.stream(modelId, listOf(ChatTurn("user", "Weather in two places?")), emptyList()) {}

        assertThat(called).describedAs(called.toString()).isInstanceOf(ChatCompletion.CalledTools::class.java)
        val calls = (called as ChatCompletion.CalledTools).calls
        assertThat(calls.map { it.arguments }).containsExactly("""{"city":"Warsaw"}""", """{"city":"Krakow"}""")
        assertThat(calls.map { it.id }).containsExactly("call_a", "call_b")
    }

    @Test
    fun `what Google's OpenAI surface does not serve is refused, in words, where the model is made`() {
        val id = provider()

        graphQlTester.document(
            """mutation { createModel(input: { providerId: $id, name: "Pictures", modelId: "gemini-2.5-flash-image", kind: IMAGE }) { id } }""",
        ).execute().errors().satisfy { errors ->
            assertThat(errors.single().extensions["code"]).isEqualTo("ModelKindNotOffered")
            assertThat(errors.single().message).contains("Gemini")
        }

        assertThat(ChatParameters.forProvider(ProviderType.GEMINI, null).map { it.name })
            .contains(ChatParameters.REASONING_EFFORT, ChatParameters.TEMPERATURE)
            .doesNotContain(ChatParameters.TOP_K, ChatParameters.MIN_P, ChatParameters.REPEAT_PENALTY)
    }

    private fun provider(): Long = graphQlTester.document(
        """mutation { createModelProvider(input: {
             workspaceId: $workspaceId, name: "Gemini", type: GEMINI,
             endpoint: "http://${server.address.hostString}:${server.address.port}$BASE_PATH", secret: "$KEY"
           }) { id type } }""",
    ).execute()
        .path("createModelProvider.type").entity(String::class.java).isEqualTo("GEMINI")
        .path("createModelProvider.id").entity(Long::class.java).get()

    private fun model(providerId: Long, modelId: String): Long = graphQlTester.document(
        """mutation { createModel(input: { providerId: $providerId, name: "$modelId", modelId: "$modelId", kind: CHAT }) { id } }""",
    ).execute().path("createModel.id").entity(Long::class.java).get()

    private fun reply(exchange: HttpExchange, type: String, body: String, status: Int = 200) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", type)
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    private companion object {
        const val BASE_PATH = "/v1beta/openai/"
        const val NATIVE_MODELS = "/v1beta/models"
        const val KEY = "gemini-test-key"
        const val SIGNATURE = "c2lnbmF0dXJl"

        /** As Google lists them: the native resource name, prefix and all. */
        val LISTING = """
            {"object":"list","data":[
              {"id":"models/gemini-2.5-flash","object":"model","owned_by":"google"},
              {"id":"models/gemini-3-pro-preview","object":"model","owned_by":"google"},
              {"id":"models/gemini-helium-latest","object":"model","owned_by":"google"},
              {"id":"models/gemini-3.1-flash-lite-001","object":"model","owned_by":"google"}
            ]}
        """.trimIndent()

        /** Google's native models list, in its shape: `name` with the prefix, and the two limits. */
        val NATIVE_LISTING = """
            {"models":[
              {"name":"models/gemini-helium-latest","version":"latest","displayName":"Gemini Helium",
               "inputTokenLimit":1048576,"outputTokenLimit":65536,"supportedGenerationMethods":["generateContent"]},
              {"name":"models/gemini-3.1-flash-lite-001","version":"001","inputTokenLimit":1048576,"outputTokenLimit":65536},
              {"name":"models/gemini-embedding-001","inputTokenLimit":2048,"outputTokenLimit":1}
            ]}
        """.trimIndent()

        val CALL = """
            {"id":"c","object":"chat.completion","created":1,"model":"gemini-3-pro-preview","choices":[{"index":0,"message":
            {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
             "extra_content":{"google":{"thought_signature":"$SIGNATURE"}},
             "function":{"name":"weather","arguments":"{\"city\":\"Warsaw\"}"}}]},"finish_reason":"tool_calls"}],
            "usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}
        """.trimIndent()

        val WORDS = """
            {"id":"c","object":"chat.completion","created":1,"model":"gemini-3-pro-preview","choices":[{"index":0,"message":
            {"role":"assistant","content":"It is sunny in Warsaw."},"finish_reason":"stop"}],
            "usage":{"prompt_tokens":9,"completion_tokens":6,"total_tokens":15}}
        """.trimIndent()

        val STREAMED_CALL = listOf(
            """data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","extra_content":{"google":{"thought_signature":"$SIGNATURE"}},"function":{"name":"weather","arguments":"{\"city\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"Warsaw\"}"}}]},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")

        /** Two calls in Google's shape: no index on either, the second's arguments finished in a fragment with no id. */
        val STREAMED_CALLS_WITHOUT_INDEX = listOf(
            """data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"id":"call_a","type":"function","function":{"name":"weather","arguments":"{\"city\":\"Warsaw\"}"}}]},"finish_reason":null}]}""",
            """data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"id":"call_b","type":"function","function":{"name":"weather","arguments":"{\"city\":"}}]},"finish_reason":null}]}""",
            """data: {"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"function":{"arguments":"\"Krakow\"}"}}]},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n\n", postfix = "\n\n")
    }
}
