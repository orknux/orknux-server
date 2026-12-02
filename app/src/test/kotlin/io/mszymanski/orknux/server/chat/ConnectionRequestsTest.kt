package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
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
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An agent calling an API through a connection it holds, at a path it chose:
 * the connection's address and credential are used, the credential never
 * reaches the model, and nothing leaves the connection's address.
 *
 * Every request goes to a server this test runs on loopback, which records what
 * arrived - so a refusal is asserted by the request never having been made.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ConnectionRequestsTest(
    @Autowired val tools: AgentTools,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val mapper: ObjectMapper,
) {
    private lateinit var server: HttpServer
    private val arrived = CopyOnWriteArrayList<String>()
    private lateinit var base: String
    private var workspaceId = 0L

    @BeforeEach
    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readAllBytes().toString(Charsets.UTF_8)
            arrived += listOf(
                exchange.requestMethod,
                exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""),
                exchange.requestHeaders.getFirst("Authorization") ?: "-",
                exchange.requestHeaders.getFirst("X-Tenant") ?: "-",
                body,
            ).joinToString(" ").trim()
            val answer = """{"seen":"${exchange.requestURI.path}"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
            exchange.close()
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "through-${System.nanoTime()}")).id)
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        connections.deleteAll(connections.findAll().filter { it.workspaceId == workspaceId })
    }

    private fun connection(name: String, url: String, paths: Boolean = true, methods: List<String>? = null): Long =
        graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { createWorkspaceConnection(input: ${'$'}input) { id } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to name, "type" to "HTTP", "url" to url,
                "authType" to "BEARER_TOKEN", "secret" to "tok-secret",
                "headers" to listOf(mapOf("name" to "X-Tenant", "value" to "acme")),
                "agentHttpPaths" to paths,
                "agentHttpMethods" to methods,
            ),
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()

    private fun agent(vararg granted: Long) = Agent(workspaceId = workspaceId, name = "caller", type = AgentType.LLM).apply {
        tools = mutableListOf("http_get", "http_request", "http_download")
        connections = granted.toMutableList()
    }

    private fun call(agent: Agent, name: String, arguments: Map<String, Any?>): String =
        tools.run(agent, ToolCall("c", name, mapper.writeValueAsString(arguments)))

    @Test
    fun `a path is called under the connection's address with its credential, which the answer never carries`() {
        val billing = connection("Billing API", "$base/v2", methods = listOf("GET", "POST"))
        val caller = agent(billing)

        val answered = call(caller, "http_get", mapOf("connection" to billing.toString(), "path" to "/orders?status=open"))
        assertThat(mapper.readTree(answered).path("status").asInt()).isEqualTo(200)
        assertThat(answered).doesNotContain("tok-secret")

        // A number for the id, the base's own path not doubled, and a path without its slash.
        call(caller, "http_get", mapOf("connection" to billing, "path" to "/v2/invoices"))
        call(caller, "http_get", mapOf("connection" to "Billing API", "path" to "customers/7"))
        // Left out, the address itself; and a POST with a body.
        call(caller, "http_get", mapOf("connection" to billing))
        call(caller, "http_request", mapOf("connection" to billing, "path" to "/orders", "method" to "POST", "body" to mapOf("sku" to "A1")))

        assertThat(arrived).containsExactly(
            "GET /v2/orders?status=open Bearer tok-secret acme",
            "GET /v2/invoices Bearer tok-secret acme",
            "GET /v2/customers/7 Bearer tok-secret acme",
            "GET /v2 Bearer tok-secret acme",
            """POST /v2/orders Bearer tok-secret acme {"sku":"A1"}""",
        )
    }

    @Test
    fun `the connection's credential is the one sent, whatever header the model wrote`() {
        val billing = connection("Billing API", "$base/v2")
        call(agent(billing), "http_get", mapOf("connection" to billing, "path" to "/orders", "headers" to mapOf("authorization" to "Bearer mine")))
        assertThat(arrived).containsExactly("GET /v2/orders Bearer tok-secret acme")
    }

    @Test
    fun `nothing leaves the connection's address, and an ungranted connection is refused unsent`() {
        val billing = connection("Billing API", "$base/v2")
        val other = connection("Other", "$base/other")
        val caller = agent(billing)

        for (path in listOf("../admin", "/v2/../admin", "http://example.invalid/steal", "$base/other/x", "$base/v20/x")) {
            val said = mapper.readTree(call(caller, "http_get", mapOf("connection" to billing, "path" to path)))
            assertThat(said.path("error").asString()).describedAs(path).contains("is not a path under Billing API's address")
        }
        val ungranted = mapper.readTree(call(caller, "http_get", mapOf("connection" to other, "path" to "/x")))
        assertThat(ungranted.path("error").asString()).contains("You hold no connection", "Billing API")
        val none = mapper.readTree(call(agent(), "http_get", mapOf("connection" to billing, "path" to "/x")))
        assertThat(none.path("error").asString()).contains("You hold no connection, so there is none to call through")

        assertThat(arrived).isEmpty()
    }

    @Test
    fun `only a connection ticked for it is called at a path, and the tick is read now`() {
        val closed = connection("Closed API", "$base/v2", paths = false)
        val caller = agent(closed)
        val said = mapper.readTree(call(caller, "http_get", mapOf("connection" to closed, "path" to "/orders")))
        assertThat(said.path("error").asString()).contains("Closed API is not open to calls at a path", "Agents may call it at a path")
        assertThat(arrived).isEmpty()

        graphQlTester.document("mutation { updateWorkspaceConnection(id: $closed, input: { agentHttpPaths: true }) { agentHttpPaths } }")
            .execute().path("updateWorkspaceConnection.agentHttpPaths").entity(Boolean::class.java).isEqualTo(true)
        call(caller, "http_get", mapOf("connection" to closed, "path" to "/orders"))
        assertThat(arrived).containsExactly("GET /v2/orders Bearer tok-secret acme")

        graphQlTester.document("mutation { updateWorkspaceConnection(id: $closed, input: { agentHttpPaths: false }) { agentHttpPaths } }")
            .execute().path("updateWorkspaceConnection.agentHttpPaths").entity(Boolean::class.java).isEqualTo(false)
        assertThat(mapper.readTree(call(caller, "http_get", mapOf("connection" to closed, "path" to "/orders"))).path("error").asString())
            .contains("not open to calls at a path")
        assertThat(arrived).hasSize(1)
    }

    @Test
    fun `only the methods the connection allows, reading unless somebody added more`() {
        val billing = connection("Billing API", "$base/v2")
        val caller = agent(billing)
        graphQlTester.document("query { workspaceConnection(id: $billing) { agentHttpMethods } }")
            .execute().path("workspaceConnection.agentHttpMethods").entityList(String::class.java).containsExactly("GET", "HEAD")

        val posted = mapper.readTree(call(caller, "http_request", mapOf("connection" to billing, "path" to "/orders", "method" to "POST", "body" to "{}")))
        assertThat(posted.path("error").asString()).contains("does not allow POST", "GET, HEAD")
        val deleted = mapper.readTree(call(caller, "http_request", mapOf("connection" to billing, "path" to "/orders/1", "method" to "delete")))
        assertThat(deleted.path("error").asString()).contains("does not allow DELETE")
        assertThat(arrived).isEmpty()

        graphQlTester.document("mutation { updateWorkspaceConnection(id: $billing, input: { agentHttpMethods: [\"post\", \"GET\"] }) { agentHttpMethods } }")
            .execute().path("updateWorkspaceConnection.agentHttpMethods").entityList(String::class.java).containsExactly("GET", "POST")
        call(caller, "http_request", mapOf("connection" to billing, "path" to "/orders", "method" to "POST", "body" to "{}"))
        assertThat(arrived).containsExactly("POST /v2/orders Bearer tok-secret acme {}")
        // HEAD was taken off with that list, so it is refused now.
        assertThat(mapper.readTree(call(caller, "http_request", mapOf("connection" to billing, "path" to "/orders", "method" to "HEAD"))).path("error").asString())
            .contains("does not allow HEAD")

        graphQlTester.document("mutation { updateWorkspaceConnection(id: $billing, input: { agentHttpMethods: [\"GET\", \"TRACE\"] }) { id } }")
            .execute().errors().expect { it.message.orEmpty().contains("choose from GET, HEAD, POST, PUT, PATCH, DELETE") }
    }

    @Test
    fun `a connection starts closed to calls at a path`() {
        val made = graphQlTester.document(
            "mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: \"Plain\", type: HTTP, url: \"$base\" }) { agentHttpPaths } }",
        ).execute().path("createWorkspaceConnection.agentHttpPaths").entity(Boolean::class.java).get()
        assertThat(made).isFalse()
    }

    @Test
    fun `a full URL still works as before, with no connection`() {
        call(agent(), "http_get", mapOf("url" to "$base/plain"))
        assertThat(arrived).containsExactly("GET /plain - -")
    }
}
