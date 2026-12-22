package io.mszymanski.orknux.server.task

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.BulkheadValues
import io.mszymanski.orknux.server.agent.Bulkheads
import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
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
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A task that finds every place taken is Queued, not Failed. Issue #41.
 *
 * The server runs only so many agent turns at once (Admin, Settings,
 * Bulkheads). A task's turn used to wait inside that wall for a couple of
 * minutes and then fail with "the server was already running N agent turns at
 * once", the page saying Working all the while. Now the task is Queued - from
 * the moment it asked, in the order it asked - and takes its turn when a place
 * frees, after any person who is waiting for one.
 *
 * Driven a turn at a time through [TaskLoop], like [TaskLoopTest]: an engine
 * runs a task on a thread of its own, and what is pinned here is the decision,
 * not the thread. The restart test is the exception and uses an engine.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskQueueTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val loop: TaskLoop,
    @Autowired val tasks: TaskRepository,
    @Autowired val requests: TaskRequestRepository,
    @Autowired val grants: TaskGrantRepository,
    @Autowired val messages: TaskMessageRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val bulkheads: Bulkheads,
    @Autowired val settings: InstallationSettingRepository,
    @Autowired val views: TaskViews,
) {

    private var workspaceId: Long = 0
    private val servers = CopyOnWriteArrayList<HttpServer>()
    private val received = CopyOnWriteArrayList<String>()
    private val names = AtomicInteger()
    private val holders = CopyOnWriteArrayList<Pair<CountDownLatch, Thread>>()

    @BeforeEach
    fun reset() {
        clean()
        grants.deleteAll()
        messages.deleteAll()
        requests.deleteAll()
        tasks.deleteAll()
        news.deleteAll()
        events.deleteAll()
        sessions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "queue")).id)
        received.clear()
        // One place for the whole server, so one held turn is the whole of it.
        bulkheads.save(BulkheadValues.DEFAULT.copy(turnsAtOnce = 1, turnWaitSeconds = 1), "alice")
    }

    @AfterEach
    fun clean() {
        holders.forEach { (release, who) -> release.countDown(); who.join(10_000) }
        holders.clear()
        servers.forEach { it.stop(0) }
        servers.clear()
        settings.deleteAllById(Bulkheads.NAMES + Tunable.TASKS_AT_ONCE.key)
        bulkheads.queuedTasks().forEach(bulkheads::forget)
    }

    @Test
    fun `with every place taken a task's next turn makes it Queued, with the reason, and not Failed`() {
        val taskId = taskFor(serve { finishing("Done.") })
        hold()

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.QUEUED)
        assertThat(task.queuedAt).isNotNull()
        assertThat(task.turnsSpent).describedAs("waiting costs it no turn").isZero()
        assertThat(task.endedBecause).isNull()
        assertThat(received).describedAs("its model was not asked").isEmpty()

        val view = views.of(task)
        assertThat(view.queuedBecause).isEqualTo("waiting for a free place - 1 agent turn is running")
        assertThat(view.queuePosition).isEqualTo(1)

        // Asking again, and again, is still no failure, however long it goes on.
        repeat(3) { assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java) }
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.QUEUED)
    }

    @Test
    fun `when a place frees the queued task takes its turn and runs`() {
        val taskId = taskFor(serve { finishing("It ran.") })
        val release = hold()
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)

        release()

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.outcome).isEqualTo("It ran.")
        assertThat(task.queuedAt).describedAs("no longer waiting").isNull()
        assertThat(task.startedAt).isNotNull()
        assertThat(bulkheads.runningTurns()).isZero()
    }

    @Test
    fun `tasks take their places first in, first out`() {
        val endpoint = serve { finishing("Done.") }
        val first = taskFor(endpoint)
        val second = taskFor(endpoint)
        val third = taskFor(endpoint)
        val release = hold()

        // They ask in this order, and that is the order they are in the queue.
        listOf(first, second, third).forEach { assertThat(loop.advance(it)).isInstanceOf(TaskTurn.Queued::class.java) }
        assertThat(listOf(first, second, third).map { requireNotNull(tasks.findByIdOrNull(it)).queuePosition() })
            .containsExactly(1, 2, 3)
        release()

        // The last in asks first and is not let in past the two ahead of it.
        assertThat(loop.advance(third)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(loop.advance(second)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(loop.advance(first)).isEqualTo(TaskTurn.Over)
        assertThat(loop.advance(third)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(loop.advance(second)).isEqualTo(TaskTurn.Over)
        assertThat(loop.advance(third)).isEqualTo(TaskTurn.Over)
        assertThat(listOf(first, second, third).map { requireNotNull(tasks.findByIdOrNull(it)).status })
            .containsOnly(TaskStatus.DONE)
    }

    @Test
    fun `a chat turn is not held up behind queued tasks`() {
        val endpoint = serve { finishing("Done.") }
        val queued = listOf(taskFor(endpoint), taskFor(endpoint))
        val release = hold()
        queued.forEach { assertThat(loop.advance(it)).isInstanceOf(TaskTurn.Queued::class.java) }
        release()

        // A place is free and two tasks are waiting for one. A person arriving is let straight in.
        val began = System.nanoTime()
        val ran = bulkheads.turn({ "refused: $it" }) { "ran" }
        assertThat(ran).isEqualTo("ran")
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)).isLessThan(900)
        queued.forEach { assertThat(requireNotNull(tasks.findByIdOrNull(it)).status).isEqualTo(TaskStatus.QUEUED) }
    }

    @Test
    fun `a person waiting for a place goes before the tasks that are queued`() {
        val taskId = taskFor(serve { finishing("Done.") })
        val release = hold()
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)

        // A chat now waits for the place as well, and the server lets it have waited longer than 1 s.
        bulkheads.save(BulkheadValues.DEFAULT.copy(turnsAtOnce = 1, turnWaitSeconds = 30), "alice")
        val got = CountDownLatch(1)
        val inside = CountDownLatch(1)
        val person = thread {
            bulkheads.turn({ "refused" }) { inside.countDown(); got.await(10, TimeUnit.SECONDS); "ran" }
        }
        Thread.sleep(300)

        release()
        // The place is free for a moment, or already the person's. Either way the task does not have it.
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(inside.await(5, TimeUnit.SECONDS)).describedAs("the person took the place").isTrue()
        got.countDown()
        person.join(10_000)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
    }

    @Test
    fun `Tasks at once holds tasks to a number of their own below the turns limit`() {
        bulkheads.save(BulkheadValues.DEFAULT.copy(turnsAtOnce = 4, turnWaitSeconds = 1), "alice")
        settings.save(InstallationSetting(name = Tunable.TASKS_AT_ONCE.key, value = "1", lastModifiedBy = "alice"))
        val taskId = taskFor(serve { finishing("Done.") })

        // One task holds the one place tasks may have, and three of the four turns are still free.
        val release = holdTask()
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(views.of(requireNotNull(tasks.findByIdOrNull(taskId))).queuedBecause)
            .isEqualTo("waiting for a free place - 1 task is running, the most tasks may run at once (1)")
        // A chat has the room that is left.
        assertThat(bulkheads.turn({ "refused" }) { "ran" }).isEqualTo("ran")

        release()
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
    }

    @Test
    fun `a task is Queued by default only where there is no place, and runs straight away where there is`() {
        val taskId = taskFor(serve { finishing("Done.") })

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.DONE)
    }

    // Several times over: whether the newer one got in first was a race, lost about once in a full run.
    @org.junit.jupiter.api.RepeatedTest(10)
    fun `a queued task is picked up after a restart, in the order it queued in`() {
        /*
         * One place, so the order is something the queue decides: with places free both start at once on two
         * threads, and which stamps startedAt first is chance - in the full suite the newer won by 130 ms.
         */
        settings.save(InstallationSetting(name = Tunable.TASKS_AT_ONCE.key, value = "1", lastModifiedBy = "alice"))
        val endpoint = serve { finishing("Done.") }
        val older = taskFor(endpoint)
        val newer = taskFor(endpoint)
        val now = OffsetDateTime.now()
        // What a server that stopped left behind: both waiting, the older first.
        listOf(older to now.minusMinutes(5), newer to now.minusMinutes(1)).forEach { (id, since) ->
            val task = requireNotNull(tasks.findByIdOrNull(id))
            task.status = TaskStatus.QUEUED
            task.queuedAt = since
            tasks.save(task)
        }

        val started = InlineTaskEngine(loop, tasks, TaskProperties(), TaskShutdown(), bulkheads)
        try {
            started.start()
            val deadline = System.currentTimeMillis() + 60_000
            while (System.currentTimeMillis() < deadline &&
                listOf(older, newer).any { requireNotNull(tasks.findByIdOrNull(it)).status != TaskStatus.DONE }
            ) {
                Thread.sleep(200)
            }
        } finally {
            started.stop()
        }

        val finished = listOf(older, newer).map { requireNotNull(tasks.findByIdOrNull(it)) }
        assertThat(finished.map { it.status }).containsOnly(TaskStatus.DONE)
        assertThat(finished.map { it.queuedAt }).containsOnlyNulls()
        assertThat(finished[0].startedAt).isBeforeOrEqualTo(finished[1].startedAt)
    }

    @Test
    fun `a task that was stopped while it was queued stays stopped and leaves the queue`() {
        val taskId = taskFor(serve { finishing("Done.") })
        val release = hold()
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Queued::class.java)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        task.status = TaskStatus.STOPPED
        tasks.save(task)
        release()

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.STOPPED)
        assertThat(bulkheads.queuedTasks()).doesNotContain(taskId)
    }

    @Test
    fun `a queued task whose agent is switched off leaves the queue, and the task behind it takes the place`() {
        val first = taskFor(serve { finishing("Done.") })
        val second = taskFor(serve { finishing("Done.") })
        val release = hold()
        assertThat(loop.advance(first)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(loop.advance(second)).isInstanceOf(TaskTurn.Queued::class.java)
        assertThat(bulkheads.queuedTasks()).containsExactly(first, second)

        val agent = requireNotNull(agents.findByIdOrNull(requireNotNull(requireNotNull(tasks.findByIdOrNull(first)).agentId)))
        agent.enabled = false
        agents.save(agent)

        assertThat(loop.advance(first)).isInstanceOf(TaskTurn.Paused::class.java)
        assertThat(bulkheads.queuedTasks()).describedAs("a held task asks for no place").containsExactly(second)
        release()

        // Not behind the held one any longer: the place that came free is its to take.
        assertThat(loop.advance(second)).isNotInstanceOf(TaskTurn.Queued::class.java)
        assertThat(requireNotNull(tasks.findByIdOrNull(second)).status).isEqualTo(TaskStatus.DONE)
        assertThat(requireNotNull(tasks.findByIdOrNull(first)).status).isEqualTo(TaskStatus.QUEUED)
    }

    private fun Task.queuePosition(): Int = views.of(this).queuePosition!!

    /** Takes the one place by an agent turn on a thread of its own, until the returned function is called. */
    private fun hold(): () -> Unit = holding { held, release ->
        bulkheads.turn({ "refused" }) { held(); release.await(60, TimeUnit.SECONDS) }
    }

    /** The same, as a task's turn does. */
    private fun holdTask(): () -> Unit = holding { held, release ->
        bulkheads.taskTurn(Long.MAX_VALUE, OffsetDateTime.now(), { "queued" }) { held(); release.await(60, TimeUnit.SECONDS) }
    }

    /** [body] is told, through `held`, when it has the place; it keeps it until `release` is counted down. */
    private fun holding(body: (held: () -> Unit, release: CountDownLatch) -> Any): () -> Unit {
        val release = CountDownLatch(1)
        val begun = CountDownLatch(1)
        val who = thread { body({ begun.countDown() }, release) }
        holders += release to who
        assertThat(begun.await(10, TimeUnit.SECONDS)).describedAs("the place is held").isTrue()
        return {
            release.countDown()
            who.join(10_000)
        }
    }

    private fun taskFor(endpoint: String): Long {
        val modelId = model(endpoint)
        val agentId = agent("Worker ${names.incrementAndGet()}", modelId)
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = "Build the report",
                prompt = PROMPT,
                agentId = agentId,
                modelId = modelId,
                createdBy = "alice",
                turnsAllowed = 10,
                secondsAllowed = 600,
            ),
        )
        val id = requireNotNull(task.id)
        task.sessionId = recorder.open(workspaceId, "task", id.toString())
        recorder.userSaid(requireNotNull(task.sessionId), "alice", PROMPT)
        tasks.save(task)
        return id
    }

    private fun finishing(summary: String) = calling("task_done", """{\"summary\":\"$summary\"}""")

    private fun streamed(vararg frames: String) =
        frames.joinToString("\n\n", postfix = "\n\ndata: [DONE]\n\n") { "data: $it" }

    private fun calling(tool: String, arguments: String) = streamed(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"$tool","arguments":"$arguments"}}]}}]}""",
        """{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
    )

    private fun serve(answer: (String) -> String): String {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val bytes = answer(body).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        servers += server
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun agent(name: String, modelId: Long): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM, orknuxAccess: false }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "$name", modelId: $modelId }) { id } }""",
        ).execute()
        return id
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub ${names.incrementAndGet()}", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()

        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub ${names.incrementAndGet()}", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val PROMPT = "Write a report of last week's failed runs."
    }
}
