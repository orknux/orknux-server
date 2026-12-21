package io.mszymanski.orknux.server.agent

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.llm.SessionEventKind
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.workflow.WorkflowEdgeRepository
import io.mszymanski.orknux.server.workflow.WorkflowNodeRepository
import io.mszymanski.orknux.server.workflow.WorkflowRepository
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.execution.ExecutionLogRepository
import io.mszymanski.orknux.workflow.execution.ExecutionStepRepository
import io.mszymanski.orknux.workflow.execution.StepStatus
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Two runs of one agent in one session: the second joins the first's turn.
 *
 * Two Slack mentions in one thread a minute apart were two turns at once, each
 * blind to the other, and each made the task it was asked for - two tasks for
 * one request. Here the first turn is held at its first request until the
 * second run has arrived, which is exactly that overlap.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SessionTurnsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val executions: WorkflowExecutionRepository,
    @Autowired val steps: ExecutionStepRepository,
    @Autowired val logs: ExecutionLogRepository,
    @Autowired val workflows: WorkflowRepository,
    @Autowired val assignments: WorkspaceWorkflowRepository,
    @Autowired val nodes: WorkflowNodeRepository,
    @Autowired val edges: WorkflowEdgeRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val sessionEvents: LlmSessionEventRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val turns: SessionTurns,
    @Autowired val sessionInbox: io.mszymanski.orknux.server.llm.SessionInbox,
    @Autowired val recorder: io.mszymanski.orknux.server.llm.LlmSessionRecorder,
) {

    private var workspaceId: Long = 0
    private var workflowId: Long = 0
    private lateinit var server: HttpServer
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        logs.deleteAll()
        steps.deleteAll()
        executions.deleteAll()
        nodes.deleteAll()
        edges.deleteAll()
        assignments.deleteAll()
        workflows.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        inbox.deleteAll()
        sessionEvents.deleteAll()
        sessions.deleteAll()
        workspaces.deleteAll()
        received.clear()

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        workflowId = graphQlTester.document(
            """mutation { createWorkflow(input: { workspaceId: $workspaceId, name: "Slack desk" }) { workflowId } }""",
        ).execute().path("createWorkflow.workflowId").entity(Long::class.java).get()
    }

    @AfterEach
    fun stop() { if (::server.isInitialized) server.stop(0) }

    /**
     * Read in time: the second message reaches the model in the first turn's
     * next round, the model is asked twice in all, and the second run hands
     * nothing on of its own.
     */
    @Test
    fun `a second run in a session whose turn is going joins that turn`() {
        val arrived = CompletableFuture<Unit>()
        graph(agent(model(serve(firstWaitsFor = arrived, firstCallsATool = true))))

        val first = startAside("""{"summary":"make a task of this"}""")
        awaitRequests(1)
        val second = startAside("""{"summary":"in OKO (Jira)"}""")
        awaitArrived()
        arrived.complete(Unit)
        first.get(30, TimeUnit.SECONDS)
        second.get(30, TimeUnit.SECONDS)

        assertThat(received).describedAs("one turn, two rounds: never a second turn beside it").hasSize(2)
        assertThat(received[1]).contains("in OKO (Jira)").contains("Another message arrived in this conversation")
        val joined = steps.findAll().single { it.executionId == second.get() }
        assertThat(joined.status).isEqualTo(StepStatus.COMPLETED)
        assertThat(joined.output.orEmpty()).isEmpty()
        assertThat(logs.findAll().filter { it.executionId == second.get() }.map { it.message })
            .anyMatch { it.contains("was still answering in this session") }
    }

    /**
     * Arrived after the model's last answer: the turn reads its inbox before it
     * ends, so it goes another round for it rather than leaving it unanswered -
     * still one turn, and still nothing handed on by the second run.
     */
    @Test
    fun `a message arriving as the going turn answers is still answered in that turn`() {
        val arrived = CompletableFuture<Unit>()
        graph(agent(model(serve(firstWaitsFor = arrived, firstCallsATool = false))))

        val first = startAside("""{"summary":"make a task of this"}""")
        awaitRequests(1)
        val second = startAside("""{"summary":"in OKO (Jira)"}""")
        awaitArrived()
        arrived.complete(Unit)
        first.get(30, TimeUnit.SECONDS)
        second.get(30, TimeUnit.SECONDS)

        assertThat(received).hasSize(2)
        assertThat(received[1]).contains("in OKO (Jira)").contains("Created OKO-1.")
        assertThat(steps.findAll().single { it.executionId == second.get() }.output.orEmpty()).isEmpty()
    }

    /**
     * Never read at all - the going turn ended without looking - and the run
     * that left it takes it back and answers it itself, after that turn and
     * never beside it. Driven directly, because a real turn always looks.
     */
    @Test
    fun `a message the going turn never read is taken back and answered after it`() {
        val session = recorder.open(workspaceId, "slack", "C42-1793018325.828889")
        val going = CompletableFuture<Unit>()
        val order = CopyOnWriteArrayList<String>()

        val first = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 1L, { "make a task of this" }) {
                order += "first starts"
                going.get(30, TimeUnit.SECONDS)
                order += "first ends"
                "first"
            }
        }
        while (order.isEmpty()) Thread.sleep(10)
        val second = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 2L, { "in OKO (Jira)" }) {
                order += "second runs"
                "second"
            }
        }
        awaitArrived()
        going.complete(Unit)

        assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("first"))
        assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("second"))
        assertThat(order).containsExactly("first starts", "first ends", "second runs")
        assertThat(inbox.findAll()).describedAs("taken back, so nothing is left to be read twice").isEmpty()
    }

    /**
     * A message the going turn read cannot also be taken back.
     *
     * Read then saved, a turn's read and the run's take-back could both win:
     * the turn answered "od razu lepiej" in a Slack thread, and the run that
     * brought it found it unread and answered it again. Driven as that race
     * ends: the turn reads it, and the take-back comes after and finds it read.
     */
    @Test
    fun `a message a turn has read is not taken back and answered again`() {
        val session = recorder.open(workspaceId, "slack", "C42-1793718192.369139")
        val going = CompletableFuture<Unit>()
        val order = CopyOnWriteArrayList<String>()
        val read = CopyOnWriteArrayList<String>()

        val first = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 1L, { "to weź też" }) {
                order += "first starts"
                going.get(30, TimeUnit.SECONDS)
                read += sessionInbox.take(session)
                "first"
            }
        }
        while (order.isEmpty()) Thread.sleep(10)
        val second = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 2L, { "od razu lepiej" }) {
                order += "second runs"
                "second"
            }
        }
        awaitArrived()
        going.complete(Unit)

        assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("first"))
        assertThat(second.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Joined<String>(1L))
        assertThat(read.single()).endsWith("od razu lepiej")
        assertThat(order).doesNotContain("second runs")
        // And the inbox never hands one message to two takers.
        assertThat(sessionInbox.take(session)).isEmpty()
    }

    /**
     * A retry does not hand its question over a second time.
     *
     * A step whose first attempt got its message into the session - and then
     * failed, on a rate limit - came round again while another run was
     * answering, and left the message in that turn's inbox again: an hour-old
     * Slack message, read as though the person had just written it.
     */
    @Test
    fun `a retried run whose question the session already holds joins without leaving it again`() {
        val session = recorder.open(workspaceId, "slack", "C42-1793714957.412199")
        val going = CompletableFuture<Unit>()
        val order = CopyOnWriteArrayList<String>()

        val first = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 1L, { "something else" }) {
                order += "first starts"
                going.get(30, TimeUnit.SECONDS)
                "first"
            }
        }
        while (order.isEmpty()) Thread.sleep(10)
        val retried = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 2L, { "datem dostęp" }, delivered = { true }) {
                order += "retry runs"
                "retry"
            }
        }
        Thread.sleep(300)
        assertThat(inbox.findAll()).describedAs("nothing left in the inbox for the going turn").isEmpty()
        going.complete(Unit)

        assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("first"))
        assertThat(retried.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Joined<String>(1L))
        assertThat(order).doesNotContain("retry runs")
    }

    /**
     * A step asked again while its own first attempt is still answering takes
     * that attempt's answer.
     *
     * On Temporal a step is given five minutes, and an agent turn past them is
     * written off and the step asked again while the turn carries on. The retry
     * joined that turn and completed with nothing; the turn's answer, a minute
     * later, went to an attempt nobody was listening to, and a Slack thread
     * never got the reply the transcript showed.
     */
    @Test
    fun `a retry that finds its own step's turn still going answers with that turn's answer`() {
        val session = recorder.open(workspaceId, "slack", "C42-1793973087.053429")
        val going = CompletableFuture<Unit>()
        val order = CopyOnWriteArrayList<String>()

        val first = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 7L, { "zerkniesz?" }, step = "agent-1") {
                order += "first starts"
                going.get(30, TimeUnit.SECONDS)
                "Tak, zgodnie z doprecyzowaniem Eryka"
            }
        }
        while (order.isEmpty()) Thread.sleep(10)
        val retried = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 7L, { "zerkniesz?" }, delivered = { true }, step = "agent-1") {
                order += "retry runs"
                "a second turn"
            }
        }
        Thread.sleep(300)
        going.complete(Unit)

        assertThat(retried.get(30, TimeUnit.SECONDS))
            .isEqualTo(SessionTurns.Outcome.Ran("Tak, zgodnie z doprecyzowaniem Eryka"))
        assertThat(first.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("Tak, zgodnie z doprecyzowaniem Eryka"))
        assertThat(order).doesNotContain("retry runs")
        assertThat(inbox.findAll()).isEmpty()

        // Another node of the same run is somebody else's turn, and joins it as before.
        val other = CompletableFuture<Unit>()
        val holding = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 7L, { "a" }, step = "agent-1") { other.get(30, TimeUnit.SECONDS); "one" }
        }
        Thread.sleep(200)
        val sibling = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 7L, { "b" }, delivered = { true }, step = "agent-2") { "two" }
        }
        Thread.sleep(200)
        other.complete(Unit)
        assertThat(holding.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("one"))
        assertThat(sibling.get(30, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Joined<String>(7L))
    }

    @Test
    fun `an interrupted waiter withdraws its inbox message and never runs after the owner finishes`() {
        val session = recorder.open(workspaceId, "slack", "C42-interrupt-${System.nanoTime()}")
        val releaseOwner = CompletableFuture<Unit>()
        val ownerStarted = CompletableFuture<Unit>()
        val waiterRan = CompletableFuture<Boolean>()
        val waiterError = CompletableFuture<Throwable>()

        val owner = CompletableFuture.supplyAsync {
            turns.oneAtATime(session, 10L, { "first question" }, step = "agent-1") {
                ownerStarted.complete(Unit)
                releaseOwner.get(30, TimeUnit.SECONDS)
                "owner done"
            }
        }
        ownerStarted.get(10, TimeUnit.SECONDS)

        val waiterThread = Thread {
            try {
                turns.oneAtATime(session, 11L, { "queued question" }, step = "agent-1") {
                    waiterRan.complete(true)
                    "waiter ran"
                }
            } catch (failure: Throwable) {
                waiterError.complete(failure)
            }
        }
        waiterThread.start()

        val postedAt = System.currentTimeMillis()
        while (inbox.findAll().isEmpty() && System.currentTimeMillis() - postedAt < 5_000) Thread.sleep(10)
        assertThat(inbox.findAll()).hasSize(1)

        waiterThread.interrupt()
        val thrown = waiterError.get(5, TimeUnit.SECONDS)
        assertThat(thrown).isInstanceOf(InterruptedException::class.java)
        assertThat(inbox.findAll()).isEmpty()

        releaseOwner.complete(Unit)
        assertThat(owner.get(10, TimeUnit.SECONDS)).isEqualTo(SessionTurns.Outcome.Ran("owner done"))
        waiterThread.join(5_000)
        assertThat(waiterRan.isDone).isFalse()
    }

    /** Started on a thread of its own, as a second Slack event is, with the test's user on it. */
    private fun startAside(input: String): CompletableFuture<Long> {
        val context = SecurityContextHolder.getContext()
        return CompletableFuture.supplyAsync {
            SecurityContextHolder.setContext(context)
            try {
                graphQlTester.document(
                    """
                    mutation(${'$'}input: String) {
                      startExecution(workspaceId: $workspaceId, workflowId: $workflowId, input: ${'$'}input) { id }
                    }
                    """,
                ).variable("input", input).execute().path("startExecution.id").entity(Long::class.java).get()
            } finally {
                SecurityContextHolder.clearContext()
            }
        }
    }

    private fun awaitRequests(count: Int) {
        val until = System.currentTimeMillis() + 20_000
        while (received.size < count && System.currentTimeMillis() < until) Thread.sleep(20)
        assertThat(received).hasSizeGreaterThanOrEqualTo(count)
    }

    /** Until the second run has left its message for the first turn. */
    private fun awaitArrived() {
        val until = System.currentTimeMillis() + 20_000
        while (inbox.findAll().none { it.kind == SessionEventKind.PERSON } && System.currentTimeMillis() < until) Thread.sleep(20)
        assertThat(inbox.findAll().map { it.kind }).contains(SessionEventKind.PERSON)
    }

    /**
     * A model whose first answer waits for [firstWaitsFor]: a call to the clock
     * where [firstCallsATool], so the turn has a next round to read the inbox in,
     * or a final answer where not. Every later request is answered "Created OKO-1."
     */
    private fun serve(firstWaitsFor: CompletableFuture<Unit>, firstCallsATool: Boolean): String {
        val calls = AtomicInteger()
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val body = if (calls.incrementAndGet() == 1) {
                firstWaitsFor.get(30, TimeUnit.SECONDS)
                if (firstCallsATool) {
                    """
                    {"choices":[{"message":{"role":"assistant","content":null,
                      "tool_calls":[{"id":"call_1","type":"function","function":{"name":"current_time","arguments":"{}"}}]}}],
                     "usage":{"prompt_tokens":9,"completion_tokens":4}}
                    """.trimIndent()
                } else {
                    """{"choices":[{"message":{"role":"assistant","content":"Created OKO-1."}}]}"""
                }
            } else {
                """{"choices":[{"message":{"role":"assistant","content":"Created OKO-1."}}]}"""
            }.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    /** A session node keyed the same for every run, as a Slack thread's is, and the agent after it. */
    private fun graph(agentId: Long) {
        graphQlTester.document(
            """
            mutation {
              saveWorkflowGraph(workspaceId: $workspaceId, workflowId: $workflowId, input: {
                nodes: [
                  { key: "talk", kind: SESSION, name: "the thread", x: 0, y: 0,
                    mappings: [
                      { name: "sessionKeyPrefix", expression: "slack", mode: VALUE },
                      { name: "sessionKey", expression: "C42-1793018325.828889", mode: VALUE }
                    ] },
                  { key: "think", kind: AGENT, name: "OKO Agent", agentId: $agentId, x: 200, y: 0 }
                ],
                edges: [{ source: "talk", target: "think" }]
              }) { nodes { key } problems { message } }
            }
            """,
        ).execute()
    }

    private fun agent(modelId: Long): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "OKO Agent", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "OKO Agent", modelId: $modelId, requiredSkills: [] }) { id } }""",
        ).execute()
        return id
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }
}
