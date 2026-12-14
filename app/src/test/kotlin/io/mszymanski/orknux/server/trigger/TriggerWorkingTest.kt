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
 * Where this test's made-up run ids start: far past any run the suite really
 * makes. The marks are kept by run id, and a real run of id 81 ending in the
 * background - which the Postgres leg's ids reached - took this test's mark off
 * under it.
 */
private const val RUN = 9_000_000_000L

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
    @Autowired val slackWorking: io.mszymanski.orknux.connector.connection.SlackWorking,
    @Autowired val mapper: tools.jackson.databind.ObjectMapper,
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
        working.around(trigger(), payload(thread = "1699999999.000001"), start = { (RUN + 41L) }, runOf = { it to false })

        assertThat(called).singleElement().satisfies({ (method, form) ->
            assertThat(method).isEqualTo("assistant.threads.setStatus")
            assertThat(form).containsEntry("channel_id", "C1").containsEntry("thread_ts", "1699999999.000001").containsEntry("status", "is typing…")
        })

        working.ended(RunEnded((RUN + 41L)))
        assertThat(called.last().first).isEqualTo("assistant.threads.setStatus")
        assertThat(called.last().second).containsEntry("status", "")
    }

    @Test
    fun `the bot posting in the thread mid-run puts the typing back, until the run ends`() {
        working.around(trigger(), payload(thread = "1699999999.000002"), start = { (RUN + 45L) }, runOf = { it to false })
        called.clear()

        // Slack took it off with the post; it goes back on.
        working.posted(io.mszymanski.orknux.connector.connection.SlackPosted(connectionId, "C1", "1699999999.000002"))
        assertThat(called).singleElement().satisfies({ (method, form) ->
            assertThat(method).isEqualTo("assistant.threads.setStatus")
            assertThat(form).containsEntry("thread_ts", "1699999999.000002").containsEntry("status", "is typing…")
        })
        // A post in another thread is somebody else's.
        working.posted(io.mszymanski.orknux.connector.connection.SlackPosted(connectionId, "C1", "1699999999.000099"))
        assertThat(called).hasSize(1)

        working.ended(RunEnded((RUN + 45L)))
        called.clear()
        // Ended, a post leaves it off.
        working.posted(io.mszymanski.orknux.connector.connection.SlackPosted(connectionId, "C1", "1699999999.000002"))
        assertThat(called).isEmpty()
    }

    /*
     * Somebody added a line in the thread without naming the bot, while it
     * worked: Slack took "is typing…" off with that message, as it does for
     * any post, and nothing new started to put it back - so the agent looked
     * finished while it was still at it.
     */
    @Test
    fun `a person writing in the thread mid-run puts the typing back, until the run ends`() {
        working.around(trigger(), payload(thread = "1699999999.000012"), start = { (RUN + 46L) }, runOf = { it to false })
        called.clear()

        working.spoken(io.mszymanski.orknux.connector.connection.SlackThreadSpoken(connectionId, "C1", "1699999999.000012"))
        assertThat(called).singleElement().satisfies({ (method, form) ->
            assertThat(method).isEqualTo("assistant.threads.setStatus")
            assertThat(form).containsEntry("thread_ts", "1699999999.000012").containsEntry("status", "is typing…")
        })
        working.spoken(io.mszymanski.orknux.connector.connection.SlackThreadSpoken(connectionId, "C1", "1699999999.000098"))
        assertThat(called).describedAs("another thread is somebody else's").hasSize(1)

        working.ended(RunEnded((RUN + 46L)))
        called.clear()
        working.spoken(io.mszymanski.orknux.connector.connection.SlackThreadSpoken(connectionId, "C1", "1699999999.000012"))
        assertThat(called).describedAs("the work is over: a line after it is just a line").isEmpty()
    }

    @Test
    fun `an agent gone to sleep or finished takes the typing off, and one woken puts it back`() {
        working.around(trigger(), payload(thread = "1699999999.000003"), start = { (RUN + 81L) }, runOf = { it to false })
        called.clear()

        working.parked(io.mszymanski.orknux.workflow.execution.StepParked((RUN + 81L), "agent", 5L))
        assertThat(called.map { it.second["status"] }).containsExactly("")
        // Asleep, a post is not the agent working.
        working.posted(io.mszymanski.orknux.connector.connection.SlackPosted(connectionId, "C1", "1699999999.000003"))
        // A wait looking again is not an agent waking.
        working.resumed(io.mszymanski.orknux.workflow.execution.StepResumed((RUN + 81L), "wait", null))
        assertThat(called).hasSize(1)

        working.resumed(io.mszymanski.orknux.workflow.execution.StepResumed((RUN + 81L), "agent", 5L))
        assertThat(called.map { it.second["status"] }).containsExactly("", "is typing…")

        working.finished(io.mszymanski.orknux.workflow.execution.StepFinished((RUN + 81L), "agent", 5L))
        assertThat(called.map { it.second["status"] }).containsExactly("", "is typing…", "")
        // The run ending after that has nothing left to take off.
        working.ended(RunEnded((RUN + 81L)))
        assertThat(called).hasSize(3)
    }

    @Test
    fun `a run the inline engine walks inside its start is known by its message as it starts`() {
        working.around(trigger(), payload(ts = "1.3"), start = {
            working.started(io.mszymanski.orknux.workflow.execution.RunStarted((RUN + 91L)))
            // A Workflow node's run, started from inside it, is not the message's.
            working.started(io.mszymanski.orknux.workflow.execution.RunStarted((RUN + 92L)))
            working.finished(io.mszymanski.orknux.workflow.execution.StepFinished((RUN + 92L), "agent", 6L))
            assertThat(called.map { it.second["status"] }).containsExactly("is typing…")
            working.finished(io.mszymanski.orknux.workflow.execution.StepFinished((RUN + 91L), "agent", 5L))
            working.ended(RunEnded((RUN + 91L)))
            (RUN + 91L)
        }, runOf = { it to true })
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")
    }

    @Test
    fun `where Slack will not show a status, an hourglass goes on the message and comes off with the last run`() {
        answers["assistant.threads.setStatus"] = """{"ok":false,"error":"missing_scope"}"""
        val message = payload(ts = "1700000000.000200")

        // One message, two workflows: one mark, off only once both have ended.
        working.around(trigger(), message, start = { (RUN + 51L) }, runOf = { it to false })
        working.around(trigger(), message, start = { (RUN + 52L) }, runOf = { it to false })
        assertThat(called.map { it.first }).containsExactly("assistant.threads.setStatus", "reactions.add")
        assertThat(called.last().second).containsEntry("name", "hourglass_flowing_sand").containsEntry("timestamp", "1700000000.000200")

        working.ended(RunEnded((RUN + 51L)))
        assertThat(called.map { it.first }).doesNotContain("reactions.remove")
        working.ended(RunEnded((RUN + 52L)))
        assertThat(called.last().first).isEqualTo("reactions.remove")
    }

    @Test
    fun `a run that is over when it returns takes the mark off at once, and one that ended before it was counted too`() {
        working.around(trigger(), payload(ts = "1.1"), start = { (RUN + 61L) }, runOf = { it to true })
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")

        called.clear()
        working.ended(RunEnded((RUN + 62L)))
        working.around(trigger(), payload(ts = "1.2"), start = { (RUN + 62L) }, runOf = { it to false })
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")
    }

    @Test
    fun `an agent parked while agents it asked are still answering keeps the typing, and its own end takes it off`() {
        // Session 7 has an ask out; session 8 has none.
        val asks = org.mockito.Mockito.mock(io.mszymanski.orknux.server.chat.AgentRunTools::class.java)
        org.mockito.Mockito.`when`(asks.stillWorking(7L)).thenReturn(1)
        val provider = org.springframework.beans.factory.support.StaticListableBeanFactory(mapOf("asks" to asks))
            .getBeanProvider(io.mszymanski.orknux.server.chat.AgentRunTools::class.java)
        val withAsks = TriggerWorking(slackWorking, mapper, provider)

        withAsks.around(trigger(), payload(thread = "1699999999.000007"), start = { (RUN + 91L) }, runOf = { it to false })
        called.clear()

        // Its subagents are working: the person is still waiting.
        withAsks.parked(io.mszymanski.orknux.workflow.execution.StepParked((RUN + 91L), "agent", 7L))
        withAsks.finished(io.mszymanski.orknux.workflow.execution.StepFinished((RUN + 91L), "agent", 7L))
        assertThat(called).isEmpty()
        // A subagent posting in the thread is the work going on, so the typing goes back.
        withAsks.posted(io.mszymanski.orknux.connector.connection.SlackPosted(connectionId, "C1", "1699999999.000007"))
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…")

        // The answer woke it, and it finished with nothing out.
        withAsks.resumed(io.mszymanski.orknux.workflow.execution.StepResumed((RUN + 91L), "agent", 8L))
        withAsks.finished(io.mszymanski.orknux.workflow.execution.StepFinished((RUN + 91L), "agent", 8L))
        assertThat(called.map { it.second["status"] }).containsExactly("is typing…", "")
        withAsks.ended(RunEnded((RUN + 91L)))
    }

    @Test
    fun `a trigger that does not ask, or an event that is no message, marks nothing`() {
        working.around(trigger(show = false), payload(), start = { (RUN + 71L) }, runOf = { it to false })
        working.around(trigger(), """{"text":"no message"}""", start = { (RUN + 72L) }, runOf = { it to false })
        assertThat(called).isEmpty()
    }

    /*
     * A goal's next iteration, a watcher firing, a reminder: a turn after the
     * step finished, which the person waits on as much as the first. It ran
     * with no mark at all, so a goal in a thread looked like a bot that had
     * stopped after its first answer.
     */
    @Test
    fun `a turn after the run marks the message the run did, and only one a trigger marked`() {
        val thread = "1699999999.000010"
        working.around(trigger(), payload(thread = thread), start = { (RUN + 91L) }, runOf = { it to true })
        called.clear()

        var during: List<Pair<String, Map<String, String>>> = emptyList()
        working.following(payload(thread = thread), workspaceId) { during = called.toList() }
        assertThat(during).singleElement().satisfies({ (method, form) ->
            assertThat(method).isEqualTo("assistant.threads.setStatus")
            assertThat(form).containsEntry("thread_ts", thread).containsEntry("status", "is typing…")
        })
        assertThat(called.last().second).containsEntry("status", "")

        // A message no trigger marked - one whose trigger does not show working - stays unmarked.
        called.clear()
        working.around(trigger(show = false), payload(ts = "1700000000.000200", thread = "1699999999.000011"), start = { (RUN + 92L) }, runOf = { it to true })
        working.following(payload(ts = "1700000000.000200", thread = "1699999999.000011"), workspaceId) { }
        assertThat(called).isEmpty()
    }
}
