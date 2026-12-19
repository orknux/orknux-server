package io.mszymanski.orknux.server.personal

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Orknux Personal's MCP servers: an administrator approves servers, a person
 * adds one with their own credential - or any address, where allowed - and
 * only that person's own conversations are offered its tools, sending their
 * credential and nobody else's.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class PersonalMcpServerTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val approved: ApprovedMcpServerRepository,
    @Autowired val personal: PersonalMcpServerRepository,
    @Autowired val settings: InstallationSettingRepository,
) {
    private lateinit var server: HttpServer
    private val authorizations = CopyOnWriteArrayList<String?>()
    private var workspaceId = 0L
    private lateinit var agent: Agent
    private lateinit var address: String

    @BeforeEach
    fun arrange() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "personal-mcp-" + System.nanoTime())).id)
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/rpc") { exchange ->
                val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
                authorizations += exchange.requestHeaders.getFirst("Authorization")
                val method = Regex("\"method\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
                val answer = when (method) {
                    "initialize" -> """{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{},"serverInfo":{"name":"stub","version":"1"}}}"""
                    "tools/list" -> """{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"inbox","description":"Reads my inbox","inputSchema":{"type":"object","properties":{}}}]}}"""
                    "tools/call" -> """{"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"Three unread, all from Bob"}]}}"""
                    else -> ""
                }
                val bytes = answer.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(if (answer.isEmpty()) 202 else 200, if (answer.isEmpty()) -1 else bytes.size.toLong())
                if (answer.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        address = "http://${server.address.hostString}:${server.address.port}/rpc"
    }

    @AfterEach
    fun leave() {
        server.stop(0)
        SecurityContextHolder.clearContext()
        personal.deleteAll()
        approved.deleteAll()
        settings.findById(PersonalMcpServers.ANY_SERVER).ifPresent { settings.delete(it) }
    }

    private fun signIn(name: String, admin: Boolean = false) {
        val authorities = if (admin) listOf(SimpleGrantedAuthority("ROLE_ADMINS")) else emptyList()
        SecurityContextHolder.setContext(SecurityContextImpl(UsernamePasswordAuthenticationToken(name, "n/a", authorities)))
    }

    private fun chatOf(owner: String): Long {
        val conversation = UUID.randomUUID().toString()
        val row = chats.save(ChatSession(workspaceId = workspaceId, conversationId = conversation, title = "chat", userId = owner))
        return recorder.open(workspaceId, "chat", conversation).also { row.llmSessionId = it; chats.save(row) }
    }

    private fun offered(session: Long): List<String> = tools.offeringFor(agent, session = session).let { it.core + it.searchable }.map { it.name }

    @Test
    fun `a person adds an approved server with their own credential, and only their own conversations use it`() {
        signIn("admin", admin = true)
        val approvedId = graphQlTester.document("""mutation(${'$'}a: String!) { createApprovedMcpServer(input: { name: "Mail", address: ${'$'}a, authType: BEARER_TOKEN }) { id } }""")
            .variable("a", address).execute().path("createApprovedMcpServer.id").entity(String::class.java).get()

        signIn("alice")
        graphQlTester.document("""mutation(${'$'}i: ID!) { addMyMcpServer(input: { approvedId: ${'$'}i, secret: "alice-token" }) { name secretSet usable } }""")
            .variable("i", approvedId).execute()
            .path("addMyMcpServer.usable").entity(Boolean::class.java).isEqualTo(true)
            .path("addMyMcpServer.secretSet").entity(Boolean::class.java).isEqualTo(true)
        graphQlTester.document("query { myMcpServers { name } }").execute().path("myMcpServers[*].name").entityList(String::class.java).containsExactly("Mail")
        SecurityContextHolder.clearContext()

        val alices = chatOf("alice")
        assertThat(offered(alices)).contains("my-mail__inbox")
        val answer = tools.run(agent, ToolCall("call", "my-mail__inbox", "{}"), alices)
        assertThat(answer).contains("Three unread, all from Bob")
        assertThat(authorizations).contains("Bearer alice-token")

        // Bob's chat and a workflow are offered nothing of Alice's, and calling it reaches nothing.
        authorizations.clear()
        assertThat(offered(chatOf("bob"))).doesNotContain("my-mail__inbox")
        val workflow = recorder.open(workspaceId, "ticket", "t-" + System.nanoTime())
        assertThat(offered(workflow)).doesNotContain("my-mail__inbox")
        assertThat(tools.run(agent, ToolCall("call", "my-mail__inbox", "{}"), workflow)).contains("There is no tool called")
        assertThat(authorizations).isEmpty()
    }

    @Test
    fun `any address is refused until an administrator allows it, and its server goes unused once they stop`() {
        signIn("alice")
        graphQlTester.document("""mutation(${'$'}a: String!) { addMyMcpServer(input: { name: "Mine", address: ${'$'}a }) { id } }""")
            .variable("a", address).execute().errors().expect { it.message?.contains("Only the approved MCP servers") == true }

        signIn("admin", admin = true)
        graphQlTester.document("mutation { setPersonalMcpAnyServer(allowed: true) { personalMcpAnyServer } }").execute()
            .path("setPersonalMcpAnyServer.personalMcpAnyServer").entity(Boolean::class.java).isEqualTo(true)
        signIn("alice")
        graphQlTester.document("""mutation(${'$'}a: String!) { addMyMcpServer(input: { name: "Mine", address: ${'$'}a }) { usable } }""")
            .variable("a", address).execute().path("addMyMcpServer.usable").entity(Boolean::class.java).isEqualTo(true)
        SecurityContextHolder.clearContext()
        val chat = chatOf("alice")
        assertThat(offered(chat)).contains("my-mine__inbox")

        signIn("admin", admin = true)
        graphQlTester.document("mutation { setPersonalMcpAnyServer(allowed: false) { personalMcpAnyServer } }").execute()
        SecurityContextHolder.clearContext()
        assertThat(offered(chat)).doesNotContain("my-mine__inbox")
        assertThat(personal.findAll().map { it.name }).describedAs("kept, not deleted").containsExactly("Mine")
    }

    @Test
    fun `the credential is revealed only to its owner, and an approved server's address is the list's`() {
        signIn("admin", admin = true)
        val approvedId = graphQlTester.document("""mutation(${'$'}a: String!) { createApprovedMcpServer(input: { name: "Mail", address: ${'$'}a, authType: API_KEY }) { id } }""")
            .variable("a", address).execute().path("createApprovedMcpServer.id").entity(String::class.java).get()
        signIn("alice")
        val id = graphQlTester.document("""mutation(${'$'}i: ID!) { addMyMcpServer(input: { approvedId: ${'$'}i, secret: "s3cret", address: "https://elsewhere.example" }) { id address } }""")
            .variable("i", approvedId).execute()
            .path("addMyMcpServer.address").entity(String::class.java).isEqualTo(address)
            .path("addMyMcpServer.id").entity(String::class.java).get()
        graphQlTester.document("mutation(\$id: ID!) { revealMyMcpServerSecret(id: \$id) }").variable("id", id).execute()
            .path("revealMyMcpServerSecret").entity(String::class.java).isEqualTo("s3cret")
        signIn("bob")
        graphQlTester.document("mutation(\$id: ID!) { revealMyMcpServerSecret(id: \$id) }").variable("id", id).execute()
            .errors().expect { it.message?.contains("You have no MCP server") == true }
        graphQlTester.document("mutation(\$id: ID!) { checkMyMcpServer(id: \$id) { reachable } }").variable("id", id).execute()
            .errors().expect { it.message?.contains("You have no MCP server") == true }
    }
}
