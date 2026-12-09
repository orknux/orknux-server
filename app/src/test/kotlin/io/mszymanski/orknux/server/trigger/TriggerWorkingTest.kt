package io.mszymanski.orknux.server.trigger

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.SlackClients
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.execution.RunEnded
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
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The "working on it" mark a Slack trigger puts on the message it fired on:
 * the thread status first, an hourglass where Slack refuses one, and off when
 * the last run the message started has ended. Slack is a stand-in on the
 * loopback address.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TriggerWorkingTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val slackClients: SlackClients,
    @Autowired val working: TriggerWorking,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private lateinit var api: HttpServer
    private lateinit var realEndpoint: String
    private val called = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    private val answers = ConcurrentHashMap<String, String>()
    private var workspaceId = 0L
    private var connectionId = 0L

    @BeforeEach
    fun start() {
        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/api/") { exchange ->
            val method = exchange.requestURI.path.substringAfterLast('/')
            val form = exchange.requestBody.readBytes().toString(StandardCharsets.UTF_8).split('&').filter { it.contains('=') }
                .associate { URLDecoder.decode(it.substringBefore('='), StandardCharsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), StandardCharsets.UTF_8) }
            called += method to form
            val body = (answers[method] ?: """{"ok":true}""").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        api.start()
        realEndpoint = slackClients.webApi.config.methodsEndpointUrlPrefix
        slackClients.webApi.config.methodsEndpointUrlPrefix = "http://${api.address.hostString}:${api.address.port}/api/"

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "working-${System.nanoTime()}")).id)
        connectionId = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Bot", type: SLACK, secret: "xoxb-bot" }) { id } }""",
        ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()
        called.clear()
    }

    @AfterEach
    fun stop() {
        slackClients.webApi.config.methodsEndpointUrlPrefix = realEndpoint
        api.stop(0)
    }

    private fun trigger(show: Boolean = true) = WorkflowTrigger(
        workspaceId = workspaceId, name = "mention", type = TriggerType.INCOMING_CONNECTION,
        connectionId = connectionId, action = TriggerAction.MENTION, showWorking = show,
    )

    private fun payload(ts: String = "1700000000.000100", thread: String? = null) =
        """{"connection":"$connectionId","channel":"C1","ts":"$ts"${thread?.let { ",\"threadTs\":\"$it\"" } ?: ""}}"""

    @Test
    fun `the thread says the bot is typing while the run works, and stops when it ends`() {
        working.around(trigger(), payload(thread = "1699999999.000001"), start = { 41L }, runOf = { it to false })

        assertThat(called).singleElement().satisfies({ (method, form) ->
            assertThat(method).isEqualTo("assistant.threads.setStatus")
            assertThat(form).containsEntry("channel_id", "C1").containsEntry("thread_ts", "1699999999.000001").containsEntry("status", "is typing…")
        })

        working.ended(RunEnded(41L))
        assertThat(called.last().first).isEqualTo("assistant.threads.setStatus")
        assertThat(called.last().second).containsEntry("status", "")
    }

    @Test
    fun `where Slack will not show a status, an hourglass goes on the message and comes off with the last run`() {
        answers["assistant.threads.setStatus"] = """{"ok":false,"error":"missing_scope"}"""
        val message = payload(ts = "1700000000.000200")

        // One message, two workflows: one mark, off only once both have ended.
        working.around(trigger(), message, start = { 51L }, runOf = { it to false })
        working.around(trigger(), message, start = { 52L }, runOf = { it to false })
        assertThat(called.map { it.first }).containsExactly("assistant.threads.setStatus", "reactions.add")
        assertThat(called.last().second).containsEntry("name", "hourglass_flowing_sand").containsEntry("timestamp", "1700000000.000200")

        working.ended(RunEnded(51L))
        assertThat(called.map { it.first }).doesNotContain("reactions.remove")
        working.ended(RunEnded(52L))
        assertThat(called.last().first).isEqualTo("reactions.remove")
    }

    @Test
    fun `a run that is over when it returns takes the mark off at once, and one that ended before it was counted too`() {
        working.around(trigger(), payload(ts = "1.1"), start = { 61L }, runOf = { it to true })
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")

        called.clear()
        working.ended(RunEnded(62L))
        working.around(trigger(), payload(ts = "1.2"), start = { 62L }, runOf = { it to false })
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")
    }

    @Test
    fun `a trigger that does not ask, or an event that is no message, marks nothing`() {
        working.around(trigger(show = false), payload(), start = { 71L }, runOf = { it to false })
        working.around(trigger(), """{"text":"no message"}""", start = { 72L }, runOf = { it to false })
        assertThat(called).isEmpty()
    }
}
