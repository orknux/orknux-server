package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.connector.model.ChatTurn
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelChatClient
import io.mszymanski.orknux.connector.model.ModelProviderRepository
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
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * A provider that has run out of credit is not rate limiting. Issue #22.
 *
 * OpenAI answers 429 `insufficient_quota` ("You have no credits remaining"),
 * Anthropic answers 400 "credit balance is too low", Gemini answers 429
 * `RESOURCE_EXHAUSTED` with billing wording. None of them gets better by
 * waiting: the call is made once, comes back permanent and not rate limited,
 * and says in words that credit has to be added. An ordinary 429 is still the
 * rate limit it always was.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class OutOfCreditTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val chat: ModelChatClient,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer
    private val calls = AtomicInteger(0)
    private val asked = listOf(ChatTurn(role = "user", content = "Two and two?"))

    @BeforeEach
    fun reset() {
        models.deleteAll()
        providers.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        calls.set(0)
    }

    @AfterEach
    fun stop() {
        if (::server.isInitialized) server.stop(0)
    }

    @Test
    fun `OpenAI's insufficient_quota is permanent, not a rate limit, and asked once`() {
        val modelId = model("OPENAI", "/chat/completions", 429, OPENAI_NO_CREDITS)

        val answer = chat.complete(modelId, asked)

        assertSpent(answer)
        assertThat((answer as ChatCompletion.Failed).reason)
            .contains("add credits")
            .contains("https://platform.openai.com/settings/organization/billing/")
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `OpenAI's insufficient_quota on a streamed call is permanent too`() {
        val modelId = model("OPENAI", "/chat/completions", 429, OPENAI_NO_CREDITS)

        val answer = chat.stream(modelId, asked) { }

        assertSpent(answer)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `Anthropic's credit balance is too low is permanent and asked once`() {
        val modelId = model("ANTHROPIC", "/messages", 400, ANTHROPIC_NO_CREDITS)

        val answer = chat.complete(modelId, asked)

        assertSpent(answer)
        assertThat((answer as ChatCompletion.Failed).reason).contains("add credits")
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `Anthropic's credit balance is too low is permanent on a streamed call`() {
        val modelId = model("ANTHROPIC", "/messages", 400, ANTHROPIC_NO_CREDITS)

        val answer = chat.stream(modelId, asked) { }

        assertSpent(answer)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `Gemini's RESOURCE_EXHAUSTED with billing wording is permanent and asked once`() {
        val modelId = model("OPENAI", "/chat/completions", 429, GEMINI_NO_BILLING)

        val answer = chat.complete(modelId, asked)

        assertSpent(answer)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `an ordinary 429 is still a rate limit`() {
        val modelId = model("OPENAI", "/chat/completions", 429, ORDINARY_429)

        val answer = chat.complete(modelId, asked)

        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)
        val failed = answer as ChatCompletion.Failed
        assertThat(failed.rateLimited).isTrue()
        assertThat(failed.permanent).isFalse()
        assertThat(failed.reason).doesNotContain("no credits left")
    }

    @Test
    fun `Gemini's RESOURCE_EXHAUSTED without billing wording is still a rate limit`() {
        val modelId = model("OPENAI", "/chat/completions", 429, GEMINI_RATE_LIMIT)

        val answer = chat.complete(modelId, asked)

        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)
        assertThat((answer as ChatCompletion.Failed).rateLimited).isTrue()
        assertThat(answer.permanent).isFalse()
    }

    private fun assertSpent(answer: ChatCompletion) {
        assertThat(answer).isInstanceOf(ChatCompletion.Failed::class.java)
        val failed = answer as ChatCompletion.Failed
        assertThat(failed.rateLimited).isFalse()
        assertThat(failed.permanent).isTrue()
        assertThat(failed.reason).contains("no credits left")
    }

    /** A provider of [type] whose [path] always answers [status] with [body]; returns the model's id. */
    private fun model(type: String, path: String, status: Int, body: String): Long {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext(path) { exchange ->
            exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            calls.incrementAndGet()
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        val endpoint = "http://${server.address.hostString}:${server.address.port}"
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint",
                 type: $type, secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: {
                 providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT
               }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val OPENAI_NO_CREDITS =
            """{"error":{"message":"You have no credits remaining. Add credits to continue using the API at """ +
                """https://platform.openai.com/settings/organization/billing/.","type":"insufficient_quota",""" +
                """"param":null,"code":"insufficient_quota"}}"""

        const val ANTHROPIC_NO_CREDITS =
            """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low """ +
                """to access the Anthropic API. Please go to Plans & Billing to upgrade or purchase credits."}}"""

        const val GEMINI_NO_BILLING =
            """{"error":{"code":429,"message":"You exceeded your current quota, please check your plan and """ +
                """billing details.","status":"RESOURCE_EXHAUSTED"}}"""

        const val GEMINI_RATE_LIMIT =
            """{"error":{"code":429,"message":"Resource has been exhausted (e.g. check quota per minute).",""" +
                """"status":"RESOURCE_EXHAUSTED"}}"""

        const val ORDINARY_429 = """{"error":{"message":"Rate limit reached for requests","type":"requests"}}"""
    }
}
