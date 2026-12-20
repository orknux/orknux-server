package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskLoop
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskService
import io.mszymanski.orknux.server.task.TaskStatus
import io.mszymanski.orknux.server.task.TaskTurn
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A box that is full, a box that restarted, and a task that ends. Issue #43.
 *
 * Fourteen tasks shared a box that takes twelve sessions: `orkbox_open`
 * answered `too_many_sessions`, and two agents asked a person to "free a
 * session or increase the limit" - which nobody can usefully answer. Then the
 * box server was restarted to raise the limit and every session went with it,
 * and the agents holding one were told "No session ses_..." about an id they
 * had never been shown.
 *
 * Against the real local box - the embedded one, on the `local` runtime under
 * a temporary directory - set to take one session at a time, so a session
 * running a command is a full box. Its commands need a POSIX shell and git, as
 * the box's other tests do.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxFullTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val boxes: BoxRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val tunables: Tunables,
    @Autowired val slots: BoxSlots,
    @Autowired val tasks: TaskRepository,
    @Autowired val taskService: TaskService,
    @Autowired val taskLoop: TaskLoop,
    @Autowired val news: IssueNewsRepository,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        // One at a time, so one session running a command is a full box.
        settings.setLocalMaxSessions(1, "alice")
        tunables.set(Tunable.BOX_OPEN_RETRY_SECONDS, 1, "alice")
        tunables.set(Tunable.BOX_OPEN_WAIT_SECONDS, 30, "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "boxes")).id)
        conversation = recorder.open(workspaceId, "task", "build")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Builder", type = AgentType.LLM).apply { boxLabels = listOf("local") })
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") || it.name.startsWith("box.") })
        local.refresh()
        sessions.deleteAll()
        boxes.deleteAll()
        tasks.deleteAll()
        news.deleteAll()
        lines.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap(), who: Agent = agent, into: Long? = conversation): JsonNode =
        mapper.readTree(tools.run(who, ToolCall("call", name, mapper.writeValueAsString(arguments)), into))

    private fun opened(into: Long = conversation, who: Agent = agent): Long {
        val answer = call("orkbox_open", who = who, into = into)
        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        return answer.path("session").asLong()
    }

    private fun run(session: Long, command: String): JsonNode {
        val ran = call("orkbox_exec", mapOf("session" to session, "command" to command))
        assertThat(ran.path("exitCode").asInt(-1)).describedAs(ran.toString()).isZero()
        return ran
    }

    /** Makes the box full for about [seconds]: a command left running in [session]. */
    private fun busy(session: Long, seconds: Int) {
        val started = call("orkbox_exec", mapOf("session" to session, "command" to "sleep $seconds", "wait" to false))
        assertThat(started.path("status").stringValue()).describedAs(started.toString()).isEqualTo("running")
    }

    private fun said(of: Long = conversation): List<String> =
        lines.findAll().filter { it.sessionId == of }.sortedBy { it.id }.mapNotNull { it.content }

    private fun task(status: TaskStatus = TaskStatus.RUNNING, turnsSpent: Int = 0): Task = tasks.save(
        Task(
            workspaceId = workspaceId,
            title = "Build it",
            prompt = "Build it",
            agentId = agent.id,
            status = status,
            sessionId = conversation,
            createdBy = "alice",
            turnsSpent = turnsSpent,
            turnsAllowed = 1,
            secondsAllowed = 3600,
        ),
    )

    /** The agent as a task's own turn holds it: the same grants, and the task it works on. */
    private fun workerOf(held: Task): Agent =
        Agent(id = agent.id, workspaceId = workspaceId, name = agent.name, type = AgentType.LLM, boxLabelsText = "local", workingOnTask = held.id)

    private fun <T> eventually(what: String, within: Duration = Duration.ofSeconds(20), look: () -> T?): T {
        val until = System.nanoTime() + within.toNanos()
        while (true) {
            look()?.let { return it }
            check(System.nanoTime() < until) { "Never happened: $what" }
            Thread.sleep(100)
        }
    }

    // ------------------------------------------------------------ a full box

    @Test
    fun `a full box makes orkbox_open wait, say so in the log, and succeed when a slot frees`() {
        busy(opened(), 3)

        val began = System.nanoTime()
        val second = call("orkbox_open")
        val waited = Duration.ofNanos(System.nanoTime() - began)

        assertThat(second.path("error").isMissingNode).describedAs(second.toString()).isTrue()
        assertThat(second.path("status").stringValue()).isEqualTo("ready")
        assertThat(waited).describedAs("it waited for the command to end rather than failing at once").isGreaterThan(Duration.ofMillis(1500))
        assertThat(said()).anyMatch { it.startsWith("Waiting for a box session on local: 1 of 1 in use, 1st in line.") }
        assertThat(said()).anyMatch { it.startsWith("A box session on local came free after") }
        assertThat(slots.waitingOn(LOCAL_BOX_ID)).isZero()
    }

    @Test
    fun `callers wait in the order they came`() {
        busy(opened(), 4)

        val first = CompletableFuture.supplyAsync { call("orkbox_open") }
        eventually("the first caller is in line") { slots.waitingOn(LOCAL_BOX_ID).takeIf { it == 1 } }
        val other = recorder.open(workspaceId, "task", "other")
        val second = CompletableFuture.supplyAsync { call("orkbox_open", into = other) }
        eventually("the second caller is in line") { slots.waitingOn(LOCAL_BOX_ID).takeIf { it == 2 } }

        assertThat(first.get(30, TimeUnit.SECONDS).path("status").stringValue()).isEqualTo("ready")
        assertThat(second.get(30, TimeUnit.SECONDS).path("status").stringValue()).isEqualTo("ready")
        assertThat(said()).anyMatch { it.contains("1st in line") }
        assertThat(said(other)).anyMatch { it.contains("2nd in line") }
        val firstOpened = sessions.findByLlmSessionIdOrderByCreatedAtDescIdDesc(conversation).maxOf { requireNotNull(it.id) }
        val secondOpened = sessions.findByLlmSessionIdOrderByCreatedAtDescIdDesc(other).single().id
        assertThat(firstOpened).describedAs("whoever waited first was served first").isLessThan(secondOpened)
    }

    @Test
    fun `giving up tells the agent to try later and not to ask a person`() {
        tunables.set(Tunable.BOX_OPEN_WAIT_SECONDS, 2, "alice")
        busy(opened(), 8)

        val refused = call("orkbox_open")

        assertThat(refused.path("code").stringValue()).describedAs(refused.toString()).isEqualTo("too_many_sessions")
        assertThat(refused.path("error").stringValue())
            .contains("Box local is full (1 of 1 in use)")
            .contains("no session came free in 2 s of waiting")
            .contains("Do not ask a person")
            .contains("call orkbox_open again")
        assertThat(said()).anyMatch { it.startsWith("No box session on local came free in 2 s") }
        assertThat(sessions.findAll()).describedAs("nothing was opened").hasSize(1)
    }

    @Test
    fun `with no wait allowed a full box is refused at once, in the same words`() {
        tunables.set(Tunable.BOX_OPEN_WAIT_SECONDS, 0, "alice")
        busy(opened(), 4)

        val began = System.nanoTime()
        val refused = call("orkbox_open")

        assertThat(Duration.ofNanos(System.nanoTime() - began)).isLessThan(Duration.ofSeconds(2))
        assertThat(refused.path("code").stringValue()).isEqualTo("too_many_sessions")
        assertThat(refused.path("error").stringValue()).contains("Do not ask a person").doesNotContain("of waiting")
    }

    /**
     * The dev box on 2026-12-20: twelve sessions open, three of them working, and an orkbox that counts every open
     * one. `orkbox_list` said nine places were free while every `orkbox_open` was refused.
     */
    @Test
    fun `a box that counts every open session is not said to have room once it has refused`() {
        StubOrkbox().use { stub ->
            stub.full = true
            boxes.save(Box(name = "builder", label = "remote", address = stub.address, token = "change-me"))
            agent.boxLabels = listOf("remote")
            agents.save(agent)
            tunables.set(Tunable.BOX_OPEN_WAIT_SECONDS, 0, "alice")
            // Two sessions open and one of them running a command, on a box that takes two.
            assertThat(call("orkbox_list").path("boxes")[0].path("freeSessions").asInt()).describedAs("counted as a newer box would").isEqualTo(1)

            val refused = call("orkbox_open")

            assertThat(refused.path("code").stringValue()).describedAs(refused.toString()).isEqualTo("too_many_sessions")
            assertThat(refused.path("error").stringValue()).contains("Box builder is full (2 of 2 in use)")
            val listed = call("orkbox_list").path("boxes")[0]
            assertThat(listed.path("freeSessions").asInt()).describedAs(listed.toString()).isZero()
            assertThat(listed.path("busySessions").asInt()).isEqualTo(2)
        }
    }

    @Test
    fun `a task stopped while it waits stops waiting, and its wait is not charged to it`() {
        val held = task()
        val worker = workerOf(held)
        busy(opened(), 8)

        val waiting = CompletableFuture.supplyAsync { call("orkbox_open", who = worker) }
        eventually("the task is in line") { slots.waitingOn(LOCAL_BOX_ID).takeIf { it == 1 } }
        taskService.stop(requireNotNull(held.id), "alice")

        val refused = waiting.get(10, TimeUnit.SECONDS)
        assertThat(refused.path("code").stringValue()).describedAs(refused.toString()).isEqualTo("wait_stopped")
        assertThat(refused.path("error").stringValue()).contains("The task was stopped while it waited")
        assertThat(slots.takeWaited(requireNotNull(held.id))).describedAs("what it stood in line for").isGreaterThan(Duration.ZERO)
        assertThat(slots.takeWaited(requireNotNull(held.id))).describedAs("taken once").isEqualTo(Duration.ZERO)
        // And a turn still in flight opens nothing more for a task that is over.
        assertThat(call("orkbox_open", who = worker).path("error").stringValue()).contains("This task has ended")
    }

    // -------------------------------------------------- a session that is gone

    @Test
    fun `a session its box no longer has is reported in words, and the record put right`() {
        val session = opened()
        // The box restarts: it keeps its sessions in memory, so the one just opened is gone.
        settings.setLocalMaxSessions(5, "alice")
        local.refresh()

        val told = call("orkbox_exec", mapOf("session" to session, "command" to "echo hello"))

        assertThat(told.path("code").stringValue()).describedAs(told.toString()).isEqualTo("session_not_found")
        assertThat(told.path("error").stringValue())
            .startsWith("Box session $session no longer exists - box local was restarted")
            .contains("Open a new one with orkbox_open")
        val row = sessions.findByIdOrNull(session)!!
        assertThat(row.status).isEqualTo("stopped")
        assertThat(row.closedAt).isNotNull()
        assertThat(call("orkbox_sessions").path("sessions").size()).describedAs("no longer listed as open").isZero()
        // Every tool that takes a session says the same, not only the one that runs commands.
        assertThat(call("orkbox_read", mapOf("session" to session, "path" to "a.txt")).path("code").stringValue()).isEqualTo("session_not_found")
    }

    @Test
    fun `a remote box that restarted is reported the same way, and its sessions no longer listed as open`() {
        StubOrkbox().use { stub ->
            val box = boxes.save(Box(name = "builder", label = "remote", address = stub.address, token = "change-me"))
            agent.boxLabels = listOf("remote")
            agents.save(agent)
            val row = sessions.save(
                BoxSession(
                    workspaceId = workspaceId, llmSessionId = conversation, agentId = agent.id, agentName = agent.name,
                    boxKind = BoxKind.REMOTE, boxId = box.id, boxName = "builder", remoteSessionId = "ses_gone", status = "ready",
                ),
            )

            assertThat(call("orkbox_sessions").path("sessions").size()).describedAs("asked, the box does not have it").isZero()
            assertThat(sessions.findByIdOrNull(row.id!!)!!.status).isEqualTo("stopped")
            val told = call("orkbox_files", mapOf("session" to row.id))
            assertThat(told.path("code").stringValue()).describedAs(told.toString()).isEqualTo("session_not_found")
            assertThat(told.path("error").stringValue()).startsWith("Box session ${row.id} no longer exists - box builder was restarted")
        }
    }

    // ------------------------------------------------------ a task that ends

    @Test
    fun `a task that ends closes its box sessions and says so in its last line`() {
        val held = task(turnsSpent = 1)
        val session = opened()

        // Out of turns: the loop ends it without asking a model anything.
        assertThat(taskLoop.advance(requireNotNull(held.id))).isEqualTo(TaskTurn.Over)

        val row = sessions.findByIdOrNull(session)!!
        assertThat(row.open).describedAs("closed with the task").isFalse()
        assertThat(row.closedAt).isNotNull()
        assertThat(said().last())
            .startsWith("The task stopped: out of turns after 1")
            .contains("Box session $session on local was closed: it held no git clone.")
        assertThat(audit.findAll().map { it.message }).anyMatch { it == "Box session $session on local closed when task #${held.id} ended" }
        // Its place is free again.
        assertThat(call("orkbox_exec", mapOf("session" to session, "command" to "echo hello")).path("error").isMissingNode).isFalse()
    }

    @Test
    fun `a stopped task's sessions are closed too, pushed work said to be pushed`() {
        val held = task()
        val session = opened()
        run(
            session,
            "git init -q --bare origin.git && git clone -q origin.git work 2>/dev/null && cd work && git checkout -q -b feature/built && " +
                "echo built > built.txt && git add built.txt && git -c user.name=a -c user.email=a@example.invalid commit -q -m built && " +
                "git push -q origin feature/built",
        )

        taskService.stop(requireNotNull(held.id), "alice")

        val last = eventually("the closing is said") { said().lastOrNull { it.startsWith("Box session $session") } }
        assertThat(last).isEqualTo("Box session $session on local was closed: its work was pushed (work on branch feature/built).")
        assertThat(said().last()).describedAs("and it is the task's last line").isEqualTo(last)
        assertThat(sessions.findByIdOrNull(session)!!.open).isFalse()
    }

    @Test
    fun `a session holding unpushed work is kept for a while rather than closed, and the line says what is in it`() {
        val held = task(turnsSpent = 1)
        val session = opened()
        run(
            session,
            "git init -q && git checkout -q -b feature/unpushed && echo one > one.txt && git add one.txt && " +
                "git -c user.name=a -c user.email=a@example.invalid commit -q -m one && echo two > two.txt",
        )
        tunables.set(Tunable.BOX_UNPUSHED_KEPT_SECONDS, 600, "alice")

        taskLoop.advance(requireNotNull(held.id))

        assertThat(said().last())
            .contains("Box session $session on local is kept until ")
            .contains("its work was not pushed (branch feature/unpushed: 1 commit on no remote, 1 file not committed)")
            .contains("Fetch or push that work before then.")
        val row = sessions.findByIdOrNull(session)!!
        assertThat(row.open).describedAs("still there to fetch the work from").isTrue()
        val live = local.client().session(row.remoteSessionId)
        assertThat(live.status).isEqualTo("ready")
        assertThat(Instant.parse(live.expiresAt))
            .describedAs("and set to end by itself")
            .isBetween(Instant.now().plusSeconds(500), Instant.now().plusSeconds(610))
    }

    @Test
    fun `with no time allowed unpushed work goes with the task, and the line says it is gone`() {
        val held = task(turnsSpent = 1)
        val session = opened()
        run(session, "git init -q && echo one > one.txt")
        tunables.set(Tunable.BOX_UNPUSHED_KEPT_SECONDS, 0, "alice")

        taskLoop.advance(requireNotNull(held.id))

        assertThat(said().last()).contains("Box session $session on local was closed and its work was not pushed (").contains("1 file not committed) - that work is gone.")
        assertThat(sessions.findByIdOrNull(session)!!.open).isFalse()
        assertThat(audit.findAll().map { it.message }).anyMatch { it.endsWith("ended, with work that was not pushed") }
    }

    @Test
    fun `a task that held no box session ends as it always did`() {
        val held = task(turnsSpent = 1)
        // Somebody else's session, in another conversation: not this task's to close.
        val other = recorder.open(workspaceId, "chat", "other")
        val theirs = opened(into = other)

        taskLoop.advance(requireNotNull(held.id))

        assertThat(said().last()).isEqualTo("The task stopped: out of turns after 1")
        assertThat(sessions.findByIdOrNull(theirs)!!.open).isTrue()
    }

    // ------------------------------------------------------- who holds a session

    @Test
    fun `the box's sessions say who holds each - task, agent, branch and last activity`() {
        val held = task()
        val worker = workerOf(held)
        val session = opened(who = worker)
        run(session, "git init -q && git checkout -q -b feature/43-holder")
        val chat = recorder.open(workspaceId, "chat", "a chat")
        opened(into = chat)

        val listed = graphQlTester.document(
            """{ boxSessions(id: "local") { id status active agentName taskId taskTitle taskStatus taskUrl branch lastActivityAt labels } }""",
        ).execute().path("boxSessions").entity(JsonNode::class.java).get()

        val rows = (0 until listed.size()).map { listed[it] }
        val ofTask = rows.single { it.path("id").stringValue() == sessions.findByIdOrNull(session)!!.remoteSessionId }
        assertThat(ofTask.path("taskId").asString()).describedAs(ofTask.toString()).isEqualTo(held.id.toString())
        assertThat(ofTask.path("taskTitle").stringValue()).isEqualTo("Build it")
        assertThat(ofTask.path("taskStatus").stringValue()).isEqualTo("RUNNING")
        assertThat(ofTask.path("taskUrl").stringValue()).isEqualTo("/workspace/$workspaceId/tasks/${held.id}")
        assertThat(ofTask.path("agentName").stringValue()).isEqualTo("Builder")
        assertThat(ofTask.path("branch").stringValue()).isEqualTo("feature/43-holder")
        assertThat(ofTask.path("lastActivityAt").stringValue()).isNotBlank()
        assertThat(mapper.readTree(ofTask.path("labels").stringValue()).path("orknux.task").stringValue()).isEqualTo(held.id.toString())
        val ofChat = rows.single { it.path("id").stringValue() != ofTask.path("id").stringValue() }
        assertThat(ofChat.path("taskId").isNull).describedAs("a chat's session is nobody's task").isTrue()
        assertThat(ofChat.path("branch").isNull).isTrue()
    }

    @Test
    fun `the branch follows the clone, wherever in the session it is`() {
        val session = opened()
        val remote = { local.client().session(sessions.findByIdOrNull(session)!!.remoteSessionId).labels["orknux.branch"] }
        assertThat(remote()).isNull()

        run(session, "mkdir repo && cd repo && git init -q && git checkout -q -b first")
        assertThat(remote()).describedAs("a clone one directory down, the command run from the root").isEqualTo("first")

        call("orkbox_exec", mapOf("session" to session, "command" to "git checkout -q -b second", "cwd" to "repo"))
        assertThat(remote()).describedAs("the command's own directory").isEqualTo("second")

        run(session, "mkdir other && cd other && git init -q && git checkout -q -b third")
        assertThat(remote()).describedAs("two clones are both named").isEqualTo("other: third, repo: second")
    }
}
