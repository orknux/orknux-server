package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.browser.BrowserTools
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.InternalAuthentication
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Chrome extension's tools over the MCP endpoint: a client holding a
 * person's token drives that person's Chrome and nobody else's. Over the real
 * port, with a fake extension polling as the person, as the device tests do.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class McpBrowserToolsTest(
    @LocalServerPort val port: Int,
    @Autowired val users: AppUserRepository,
    @Autowired val roles: io.mszymanski.orknux.server.security.RoleRepository,
    @Autowired val internal: InternalAuthentication,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val links: DeviceLinks,
    @Autowired val mapper: ObjectMapper,
) {

    private val client = RestClient.builder().baseUrl("http://localhost:$port").defaultStatusHandler({ true }, { _, _ -> }).build()
    private var workspaceId = 0L
    private lateinit var owner: AppUser
    private lateinit var token: String
    private val running = AtomicBoolean(false)
    private val extensions = mutableListOf<Thread>()
    private val seen = CopyOnWriteArrayList<Map<String, Any?>>()

    /** A person who may open every workspace, as the token's owner has to be to reach this one's MCP address. */
    private fun admin(name: String): AppUser {
        val admins = roles.findByName(ADMINS)
            ?: roles.save(io.mszymanski.orknux.server.security.Role(name = ADMINS, scopes = mutableSetOf(io.mszymanski.orknux.server.security.RoleScope.ADMIN, io.mszymanski.orknux.server.security.RoleScope.USER)))
        return users.save(AppUser(username = name + "-" + System.nanoTime(), displayName = name, type = UserType.INTERNAL, roles = mutableSetOf(admins)))
    }

    @AfterEach
    fun leave() {
        workspaces.deleteById(workspaceId)
    }

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mcp-browser-" + System.nanoTime())).id)
        owner = admin("browser")
        token = internal.mint(owner, "extension").second
    }

    @AfterEach
    fun tearDown() {
        running.set(false)
        extensions.forEach { it.join(10_000) }
    }

    /** The extension, connected as [owner]: a snapshot answers a line of the page, a screenshot a picture. */
    private fun connect() {
        running.set(true)
        extensions += Thread {
            while (running.get()) {
                val asked = client.get().uri("/api/${DeviceKind.BROWSER.path}/next?wait=1&client=Test&version=1.0.8")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").retrieve().toEntity(String::class.java)
                if (asked.statusCode != HttpStatus.OK) continue
                @Suppress("UNCHECKED_CAST")
                val command = mapper.readValue(asked.body, Map::class.java) as Map<String, Any?>
                seen += command
                val result = if (command["action"] == "screenshot") {
                    mapOf("data" to "iVBORw0KGgo=", "mimeType" to "image/png", "tab" to 7)
                } else {
                    mapOf("text" to "[e1] heading \"Inbox\"")
                }
                client.post().uri("/api/${DeviceKind.BROWSER.path}/answers/${command["id"]}")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer $token").contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(mapOf("result" to result)))
                    .retrieve().toBodilessEntity()
            }
        }.apply { isDaemon = true; start() }
        val until = System.currentTimeMillis() + 5_000
        while (links.presence(owner.username, DeviceKind.BROWSER) == null) {
            check(System.currentTimeMillis() < until) { "The extension never connected" }
            Thread.sleep(20)
        }
    }

    private fun rpc(token: String, method: String, params: Map<String, Any> = emptyMap()): JsonNode = mapper.readTree(
        client.post().uri("/mcp/$workspaceId")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            .body(mapper.writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params)))
            .retrieve()
            .body(String::class.java),
    ).path("result")

    private fun listed(token: String): List<String> {
        val tools = rpc(token, "tools/list").path("tools")
        return (0 until tools.size()).map { tools[it].path("name").asString("") }
    }

    private fun call(token: String, tool: String, arguments: Map<String, Any> = emptyMap()) =
        rpc(token, "tools/call", mapOf("name" to tool, "arguments" to arguments))

    @Test
    fun `a person's token is offered the browser tools and drives their own Chrome`() {
        connect()
        assertThat(listed(token)).contains(BrowserTools.SNAPSHOT, BrowserTools.OPEN, BrowserTools.SCREENSHOT)

        val answer = call(token, BrowserTools.SNAPSHOT)

        assertThat(answer.path("isError").asBoolean(true)).isFalse()
        assertThat(answer.path("content")[0].path("text").asString("")).contains("Inbox")
        assertThat(seen.single()["action"]).isEqualTo("snapshot")
    }

    @Test
    fun `a screenshot comes back as a picture the client shows`() {
        connect()

        val content = call(token, BrowserTools.SCREENSHOT).path("content")

        assertThat(content[0].path("type").asString("")).isEqualTo("image")
        assertThat(content[0].path("data").asString("")).isEqualTo("iVBORw0KGgo=")
        assertThat(content[0].path("mimeType").asString("")).isEqualTo("image/png")
        assertThat(content[1].path("text").asString("")).contains("\"tab\":7").doesNotContain("iVBORw0KGgo=")
    }

    @Test
    fun `another person's token never reaches this person's Chrome`() {
        connect()
        val other = admin("other")
        val theirs = internal.mint(other, "theirs").second

        val answer = call(theirs, BrowserTools.SNAPSHOT)

        assertThat(answer.path("isError").asBoolean(false)).isTrue()
        assertThat(answer.path("content")[0].path("text").asString("")).contains("No browser is connected").contains("/preferences#clients")
        assertThat(seen).isEmpty()
    }

    @Test
    fun `a read-only token only reads the page`() {
        connect()
        val reader = internal.mint(owner, "reader", readOnly = true).second

        assertThat(listed(reader)).contains(BrowserTools.SNAPSHOT, BrowserTools.SCREENSHOT).doesNotContain(BrowserTools.OPEN, BrowserTools.CLICK)
        val refused = call(reader, BrowserTools.OPEN, mapOf("url" to "https://example.invalid"))

        assertThat(refused.path("isError").asBoolean(false)).isTrue()
        assertThat(seen).isEmpty()
    }

    @Test
    fun `a Custom token is offered only the browser tools it chose`() {
        val custom = internal.mint(owner, "custom", tools = """["${BrowserTools.SNAPSHOT}"]""").second

        assertThat(listed(custom)).contains(BrowserTools.SNAPSHOT).doesNotContain(BrowserTools.OPEN)
    }

    private companion object {
        const val ADMINS = "mcp-browser-admins"
    }
}
