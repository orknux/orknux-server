package io.mszymanski.orknux.server.box

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.integration.StubGithubApi
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A box session pushes to GitHub with a connection its agent holds, and the
 * token never reaches the box: the session is given an address on this server
 * (git's `pushInsteadOf`), and the server adds the credential on the way to the
 * host - a stub here, standing where github.com does.
 *
 * Driven by a real `git push` in a real local-runtime session against the
 * running server, and by direct requests to the proxy for what git would not
 * send: a closed session's nonce, a grant taken back, a push of `main`.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxGitProxyTest(
    @LocalServerPort val port: Int,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val events: BoxSessionEventRepository,
    @Autowired val outputs: BoxSessionOutputRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val address: InstallationAddress,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private var connectionId = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        upstream.clear()
        address.set("http://localhost:$port", "alice")
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "git-${System.nanoTime()}")).id)
        conversation = recorder.open(workspaceId, "chat", "push")
        connectionId = graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { createWorkspaceConnection(input: ${'$'}input) { id } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "Orknux GitHub", "type" to "HTTP",
                "url" to "https://api.github.com", "authType" to "BEARER_TOKEN", "secret" to SECRET,
            ),
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        agent = agents.save(
            Agent(workspaceId = workspaceId, name = "Pusher", type = AgentType.LLM).apply {
                boxLabels = listOf("local")
                connections = mutableListOf(connectionId)
            },
        )
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") || it.name == InstallationAddress.NAME })
        local.refresh()
        events.deleteAll()
        outputs.deleteAll()
        sessions.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        connections.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap(), who: Agent = agent): JsonNode =
        mapper.readTree(tools.run(who, ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun opened(who: Agent = agent): Long {
        val answer = call("orkbox_open", who = who)
        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        return answer.path("session").asLong()
    }

    private fun run(session: Long, command: String, who: Agent = agent): JsonNode =
        call("orkbox_exec", mapOf("session" to session, "command" to command), who)

    /** A repository in the session with one commit on [branch] and a github.com remote. */
    private fun repository(session: Long, branch: String) {
        val ran = run(
            session,
            "git init -q -b $branch repo && cd repo && git config user.email t@example.com && git config user.name t && " +
                "git remote add origin https://github.com/owner/repo.git && echo hi > a.txt && git add a.txt && git commit -q -m one",
        )
        assertThat(ran.path("exitCode").asInt()).describedAs(ran.toString()).isZero()
    }

    private fun nonceOf(session: Long, who: Agent = agent): String {
        val key = run(session, "printenv GIT_CONFIG_KEY_0", who).path("stdout").stringValue().trim()
        return key.substringAfter("/api/box-git/").substringBefore("/")
    }

    private fun proxy(nonce: String, path: String, method: String = "GET", body: ByteArray = ByteArray(0)): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:$port/api/box-git/$nonce/$path"))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private val authorization get() = "Basic " + Base64.getEncoder().encodeToString("x-access-token:$SECRET".toByteArray())

    @Test
    fun `a granted agent's git push reaches the host with the connection's token`() {
        val session = opened()
        repository(session, "feature-x")
        val pushed = run(session, "cd repo && git push origin feature-x 2>&1")
        assertThat(pushed.path("exitCode").asInt()).describedAs(pushed.toString()).isZero()
        // The stub saw the push, and the token on it - added by the server.
        assertThat(upstream.map { it.path }).contains("/owner/repo.git/info/refs", "/owner/repo.git/git-receive-pack")
        assertThat(upstream.map { it.authorization }.toSet()).containsExactly(authorization)
        assertThat(upstream.last().body).contains("refs/heads/feature-x")
        // And it is on the record, in the agent's name.
        assertThat(audit.findAll().map { it.message }).anyMatch { it == "Box session $session pushed to owner/repo branch feature-x" }
    }

    @Test
    fun `the token is nowhere in the session - not its environment, its files, its log or its lines`() {
        val session = opened()
        repository(session, "feature-x")
        run(session, "cd repo && git push origin feature-x")
        val everything = run(session, "env; cat ~/.gitconfig .git/config repo/.git/config 2>/dev/null; git config --global --list; git config --list; grep -rl 'gh-T0ken-value-2[7]' . ~/.gitconfig ~/.git-credentials ~/.config/git 2>/dev/null | head")
        assertThat(everything.path("stdout").stringValue()).contains("pushinsteadof").doesNotContain(SECRET)
        assertThat(everything.toString()).doesNotContain(SECRET)
        val execution = everything.path("execution").stringValue()
        assertThat(call("orkbox_output", mapOf("session" to session, "execution" to execution)).toString()).doesNotContain(SECRET)
        assertThat(events.findAll().map { it.data }).noneMatch { it.contains(SECRET) }
        assertThat(outputs.findAll().map { it.text }).noneMatch { it.contains(SECRET) }
        assertThat(lines.findAll().map { it.content.orEmpty() + it.result.orEmpty() }).noneMatch { it.contains(SECRET) }
        val row = sessions.findById(session).get()
        assertThat(listOf(row.secretVariableIds, row.gitNonceHash, row.gitConnectionId?.toString())).noneMatch { it.orEmpty().contains(SECRET) }
        assertThat(audit.findAll().map { it.message }).noneMatch { it.contains(SECRET) }
        // The nonce is kept only as its hash.
        assertThat(row.gitNonceHash).isEqualTo(BoxGitProxy.hashOf(nonceOf(session)))
    }

    @Test
    fun `a shallow clone pushes - its shallow lines are let through to the host`() {
        val session = opened()
        // What `orkbox_open` with `git_depth` makes: a clone cut off at a commit whose parent it does not hold.
        val ran = run(
            session,
            "git init -q -b base full && cd full && git config user.email t@example.com && git config user.name t && " +
                "echo one > a.txt && git add a.txt && git commit -q -m one && echo two > a.txt && git commit -q -am two && cd .. && " +
                "git clone -q --depth 1 file://\$PWD/full repo && cd repo && git config user.email t@example.com && git config user.name t && " +
                "test -f .git/shallow && git checkout -q -b fix-shallow && echo three > a.txt && git commit -q -am three && " +
                "git remote set-url origin https://github.com/owner/repo.git",
        )
        assertThat(ran.path("exitCode").asInt()).describedAs(ran.toString()).isZero()
        val pushed = run(session, "cd repo && git push origin fix-shallow 2>&1")
        assertThat(pushed.path("exitCode").asInt()).describedAs(pushed.toString()).isZero()
        val body = upstream.last { it.path.endsWith("/git-receive-pack") }.body
        assertThat(body).contains("shallow ").contains("refs/heads/fix-shallow")
    }

    @Test
    fun `a shallow line after a ref update is not let through`() {
        val sha = "1".repeat(40)
        fun pkt(text: String) = "%04x".format(text.length + 4) + text
        val before = (pkt("shallow $sha") + pkt("${"0".repeat(40)} $sha refs/heads/x\u0000report-status") + "0000").toByteArray(StandardCharsets.ISO_8859_1)
        val after = (pkt("${"0".repeat(40)} $sha refs/heads/x\u0000report-status") + pkt("shallow $sha") + "0000").toByteArray(StandardCharsets.ISO_8859_1)
        assertThat(BoxGitProxy.commandsOf(before, false)?.map { it.ref }).containsExactly("refs/heads/x")
        assertThat(BoxGitProxy.commandsOf(after, false)).isNull()
        assertThat(BoxGitProxy.commandsOf((pkt("shallow $sha") + "0000").toByteArray(StandardCharsets.ISO_8859_1), false)).isNull()
    }

    @Test
    fun `an agent without the connection is given no way to push and cannot reach the proxy`() {
        val plain = agents.save(Agent(workspaceId = workspaceId, name = "Plain", type = AgentType.LLM).apply { boxLabels = listOf("local") })
        val session = opened(plain)
        assertThat(run(session, "printenv | grep -c GIT_CONFIG; echo", plain).path("stdout").stringValue()).startsWith("0")
        assertThat(sessions.findById(session).get().gitNonceHash).isNull()
        // Nor can it borrow another session's address by guessing.
        assertThat(proxy("not-a-nonce", "owner/repo.git/info/refs?service=git-receive-pack").statusCode()).isEqualTo(404)
        assertThat(upstream).isEmpty()
    }

    @Test
    fun `a closed session's address is refused`() {
        val session = opened()
        val nonce = nonceOf(session)
        val refs = "owner/repo.git/info/refs?service=git-receive-pack"
        assertThat(proxy(nonce, refs).statusCode()).isEqualTo(200)
        call("orkbox_close", mapOf("session" to session))
        assertThat(proxy(nonce, refs).statusCode()).isEqualTo(403)
        assertThat(upstream).hasSize(1)
    }

    @Test
    fun `a grant taken back stops the next push of a session already open`() {
        val session = opened()
        val nonce = nonceOf(session)
        val refs = "owner/repo.git/info/refs?service=git-receive-pack"
        assertThat(proxy(nonce, refs).statusCode()).isEqualTo(200)
        agents.save(agents.findById(agent.id!!).get().apply { connections = mutableListOf() })
        assertThat(proxy(nonce, refs).statusCode()).isEqualTo(403)
        assertThat(upstream).hasSize(1)
    }

    @Test
    fun `only a push is served - no clone, no listing, no other repository path`() {
        val session = opened()
        val nonce = nonceOf(session)
        assertThat(proxy(nonce, "owner/repo.git/info/refs?service=git-upload-pack").statusCode()).isEqualTo(404)
        assertThat(proxy(nonce, "owner/repo.git/git-upload-pack", "POST").statusCode()).isEqualTo(404)
        assertThat(proxy(nonce, "owner/repo.git/HEAD").statusCode()).isEqualTo(404)
        // Tomcat itself refuses a path that climbs, before the proxy sees it.
        assertThat(proxy(nonce, "owner/../other/repo.git/info/refs?service=git-receive-pack").statusCode()).isIn(400, 404)
        assertThat(upstream).isEmpty()
    }

    @Test
    fun `main and master are not pushed to, and a ref is not deleted`() {
        val session = opened()
        val nonce = nonceOf(session)
        val sha = "1".repeat(40)
        val zero = "0".repeat(40)
        fun body(old: String, new: String, ref: String): ByteArray {
            val line = "$old $new $ref\u0000report-status"
            return ("%04x".format(line.length + 4) + line + "0000").toByteArray(StandardCharsets.ISO_8859_1)
        }
        assertThat(proxy(nonce, "owner/repo.git/git-receive-pack", "POST", body(zero, sha, "refs/heads/main")).statusCode()).isEqualTo(403)
        assertThat(proxy(nonce, "owner/repo.git/git-receive-pack", "POST", body(zero, sha, "refs/heads/master")).statusCode()).isEqualTo(403)
        assertThat(proxy(nonce, "owner/repo.git/git-receive-pack", "POST", body(sha, zero, "refs/heads/feature")).statusCode()).isEqualTo(403)
        assertThat(proxy(nonce, "owner/repo.git/git-receive-pack", "POST", "garbage".toByteArray()).statusCode()).isEqualTo(403)
        assertThat(upstream).isEmpty()
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("refused a push to owner/repo") }
        assertThat(proxy(nonce, "owner/repo.git/git-receive-pack", "POST", body(zero, sha, "refs/heads/feature")).statusCode()).isEqualTo(200)
    }

    @Test
    fun `an agent holding a GitHub App connection pushes with a minted installation token, which stays out of the box`() {
        val appConnection = graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { createWorkspaceConnection(input: ${'$'}input) { id } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "GitHub App", "type" to "HTTP", "url" to "https://api.github.com",
                "authType" to "GITHUB_APP", "clientId" to StubGithubApi.APP_ID, "installationId" to StubGithubApi.INSTALLATION,
                "secret" to github.privateKeyPem(),
            ),
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        val appAgent = agents.save(
            Agent(workspaceId = workspaceId, name = "App pusher", type = AgentType.LLM).apply {
                boxLabels = listOf("local")
                connections = mutableListOf(appConnection)
            },
        )
        val mintedBefore = github.minted.get()
        val session = opened(appAgent)
        // Nothing is minted for a session that may never push.
        assertThat(github.minted.get()).isEqualTo(mintedBefore)
        repository(session, "feature-app")
        val pushed = run(session, "cd repo && git push origin feature-app 2>&1", appAgent)
        assertThat(pushed.path("exitCode").asInt()).describedAs(pushed.toString()).isZero()

        // The host saw an installation token the server minted - one mint for the whole push - and never the key.
        assertThat(github.minted.get() - mintedBefore).isEqualTo(1)
        val token = "${StubGithubApi.TOKEN_PREFIX}${github.minted.get()}"
        val expected = "Basic " + Base64.getEncoder().encodeToString("x-access-token:$token".toByteArray())
        assertThat(upstream.map { it.authorization }.toSet()).containsExactly(expected)
        assertThat(upstream.last().body).contains("refs/heads/feature-app")

        // Neither the token nor the key is anywhere the box can read.
        val everything = run(session, "env; cat repo/.git/config ~/.gitconfig 2>/dev/null; git config --list", appAgent)
        assertThat(everything.toString()).doesNotContain(token).doesNotContain("PRIVATE KEY")
        assertThat(lines.findAll().map { it.content.orEmpty() + it.result.orEmpty() }).noneMatch { it.contains(token) }
        assertThat(audit.findAll().map { it.message }).anyMatch { it == "Box session $session pushed to owner/repo branch feature-app" }
    }

    @Test
    fun `an App GitHub no longer accepts refuses the push in words`() {
        val other = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val appConnection = graphQlTester.document(
            """mutation(${'$'}input: CreateWorkspaceConnectionInput!) { createWorkspaceConnection(input: ${'$'}input) { id } }""",
        ).variable(
            "input",
            mapOf(
                "workspaceId" to workspaceId, "name" to "Wrong App", "type" to "HTTP", "url" to "https://api.github.com",
                "authType" to "GITHUB_APP", "clientId" to StubGithubApi.APP_ID, "installationId" to StubGithubApi.INSTALLATION,
                "secret" to github.privateKeyPem(other),
            ),
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        val appAgent = agents.save(
            Agent(workspaceId = workspaceId, name = "Refused", type = AgentType.LLM).apply {
                boxLabels = listOf("local")
                connections = mutableListOf(appConnection)
            },
        )
        val session = opened(appAgent)
        val refused = proxy(nonceOf(session, appAgent).also { assertThat(it).isNotBlank() }, "owner/repo.git/info/refs?service=git-receive-pack")
        assertThat(refused.statusCode()).isEqualTo(403)
        assertThat(refused.body()).contains("did not accept the App's JWT (401)")
        assertThat(upstream).isEmpty()
    }

    @Test
    fun `only an https github api address names a git host`() {
        assertThat(BoxGitProxy.gitHostOf("https://api.github.com")).isEqualTo("github.com")
        assertThat(BoxGitProxy.gitHostOf("https://api.github.com/v3")).isEqualTo("github.com")
        assertThat(BoxGitProxy.gitHostOf("http://api.github.com")).isNull()
        assertThat(BoxGitProxy.gitHostOf("https://api.example.com")).isNull()
        assertThat(BoxGitProxy.gitHostOf("https://github.com")).isNull()
    }

    class Seen(val path: String, val authorization: String?, val body: String)

    companion object {
        const val SECRET = "gh-T0ken-value-27"

        /** Where api.github.com's App endpoints are, for the App connection's token. */
        val github = StubGithubApi()

        /** What the stub standing where github.com does was asked, in order. */
        val upstream = CopyOnWriteArrayList<Seen>()

        private fun pkt(text: String) = "%04x".format(text.length + 4) + text

        private val stub: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange: HttpExchange ->
                val body = exchange.requestBody.readAllBytes().toString(StandardCharsets.ISO_8859_1)
                upstream += Seen(exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"), body)
                val (type, answer) = if (exchange.requestMethod == "GET") {
                    "application/x-git-receive-pack-advertisement" to
                        pkt("# service=git-receive-pack\n") + "0000" +
                        pkt("${"0".repeat(40)} capabilities^{}\u0000report-status delete-refs ofs-delta\n") + "0000"
                } else {
                    val ref = Regex("refs/[A-Za-z0-9/._-]+").find(body)?.value ?: "refs/heads/none"
                    "application/x-git-receive-pack-result" to pkt("unpack ok\n") + pkt("ok $ref\n") + "0000"
                }
                exchange.responseHeaders.add("Content-Type", type)
                val bytes = answer.toByteArray(StandardCharsets.ISO_8859_1)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun upstream(registry: DynamicPropertyRegistry) {
            registry.add("orknux.box-git.upstream") { "http://127.0.0.1:${stub.address.port}" }
            registry.add("orknux.github-app.api-url") { github.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            stub.stop(0)
            github.stop()
        }
    }
}
