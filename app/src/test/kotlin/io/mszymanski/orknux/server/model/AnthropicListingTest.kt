package io.mszymanski.orknux.server.model

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.ConnectionProbe
import io.mszymanski.orknux.connector.connection.ConnectionProperties
import io.mszymanski.orknux.connector.model.ModelClients
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderProbe
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.ProxyRuleSource
import io.mszymanski.orknux.connector.security.SecretCipher
import io.mszymanski.orknux.connector.security.SecretReferences
import io.mszymanski.orknux.connector.security.SecretVariables
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress

/**
 * Anthropic's model list, as Anthropic sends it: no `owned_by`, which only the
 * OpenAI shape carries. Reading that absent field threw - Jackson 3's
 * `stringValue()` on a missing node - so Test Connection on every Anthropic
 * provider with a good key answered "'MissingNode' method `stringValue()`
 * cannot convert value <missing> to java.lang.String".
 */
class AnthropicListingTest {

    @Test
    fun `an Anthropic key that works lists Anthropic's models`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { exchange ->
            val body = """
                {"data":[
                  {"type":"model","id":"claude-sonnet-5-5","display_name":"Claude Sonnet 5.5","created_at":"2026-09-01T00:00:00Z","max_input_tokens":1000000,"max_tokens":128000},
                  {"type":"model","id":"claude-haiku-5-5","display_name":"Claude Haiku 5.5","created_at":"2026-09-01T00:00:00Z"}
                ],"has_more":false,"first_id":"claude-sonnet-5-5","last_id":"claude-haiku-5-5"}
            """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val listed = probe().list(
                ModelProvider(
                    workspaceId = 1,
                    name = "Anthropic",
                    type = ProviderType.ANTHROPIC,
                    endpoint = "http://127.0.0.1:${server.address.port}/v1",
                    secret = "sk-ant-not-a-real-key",
                ),
            )

            assertThat(listed).describedAs(listed.toString()).isInstanceOf(ModelProviderProbe.Listing.Models::class.java)
            assertThat((listed as ModelProviderProbe.Listing.Models).ids).containsExactly("claude-sonnet-5-5", "claude-haiku-5-5")
            // The limits Anthropic's Models API says per model, which Add Model and Test Connection fill in.
            assertThat(listed.details["claude-sonnet-5-5"]?.contextWindow).isEqualTo(1_000_000)
            assertThat(listed.details["claude-sonnet-5-5"]?.maxOutput).isEqualTo(128_000)
            assertThat(listed.details["claude-haiku-5-5"]).isNull()
        } finally {
            server.stop(0)
        }
    }

    private fun probe(): ModelProviderProbe {
        val properties = ConnectionProperties()
        val router = ProxyRouter(ProxyRuleSource { emptyList() })
        val cipher = SecretCipher(TEST_KEY)
        return ModelProviderProbe(
            ConnectionProbe(properties, router, cipher),
            properties,
            ObjectMapper(),
            SecretReferences(SecretVariables { _, _ -> null }, cipher),
            router,
            ModelClients(router),
        )
    }

    private companion object {
        const val TEST_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    }
}
