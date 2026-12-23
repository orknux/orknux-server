package io.mszymanski.orknux.server.task

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueNewsKind
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEvent
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A task's loop, driven a turn at a time.
 *
 * The loop is asked directly rather than through an engine, which is what makes
 * these deterministic: an engine runs a task on a thread of its own, and a test
 * that waits for one is a test that is either slow or flaky. What an engine adds
 * is when the next turn happens, and that is not what is worth pinning here.
 *
 * And the engine is told nothing, which is the other half of that. Approving a
 * request, answering a question and saying something to a task all end by
 * nudging the engine, and the engine takes a nudge as it should: it runs the
 * task's next turn on a worker of its own. Here that was a second turn beside
 * the one the test was about to take by hand - see [ByHand], which is what
 * these run on instead.
 *
 * The model is a stub that answers the way a real one would - a tool call, then
 * whatever the tool's result leads to - because everything interesting about a
 * task is what the loop does with a tool call it was not expecting.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskLoopTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val loop: TaskLoop,
    @Autowired val taskTools: TaskTools,
    @Autowired val tuning: Tunables,
    @Autowired val service: TaskService,
    @Autowired val hangups: TaskHangups,
    @Autowired val rows: TaskRowWrites,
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
    @Autowired val settings: InstallationSettings,
    @Autowired val issueRows: IssueRepository,
    @Autowired val shutdown: TaskShutdown,
    @Autowired val views: TaskViews,
) {

    private var workspaceId: Long = 0
    private lateinit var server: HttpServer

    /** Every request body the stub was sent, so what was offered can be read off it. */
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun reset() {
        grants.deleteAll()
        messages.deleteAll()
        requests.deleteAll()
        tasks.deleteAll()
        news.deleteAll()
        issueRows.deleteAll()
        events.deleteAll()
        sessions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        received.clear()
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        settings.setChatMaxRounds(settings.chatMaxRoundsConfigured(), "alice")
    }

    /**
     * The ordinary ending: the agent works, says it is done, and what it said is
     * the outcome.
     */
    @Test
    fun `an agent that calls task_done finishes the task and leaves its summary`() {
        val taskId = taskFor(serve { finishing("The report is in /tmp/report.md") })

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.outcome).isEqualTo("The report is in /tmp/report.md")
        assertThat(task.endedBecause).isEqualTo("finished")
        assertThat(task.progressPercent).isEqualTo(100)
        assertThat(task.turnsSpent).isEqualTo(1)

        // The whole account of it is one LLM session and not a second log: the
        // prompt, the call, and the note that it finished.
        val log = events.findAll().filter { it.sessionId == task.sessionId }
        assertThat(log.map { it.kind }).contains(LlmSessionEventKind.USER, LlmSessionEventKind.TOOL)
        assertThat(log.first { it.kind == LlmSessionEventKind.USER }.content).isEqualTo(PROMPT)
        assertThat(log.map { it.content.orEmpty() + it.result.orEmpty() })
            .anyMatch { it.contains("The report is in /tmp/report.md") }
    }

    @Test
    fun `progress stores replaces and refuses invalid reports and is visible through GraphQL`() {
        val taskId = taskFor(serve { saying("Working") })
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        task.status = TaskStatus.RUNNING
        tasks.save(task)
        val shed = taskTools.shed(task)
        assertThat(shed.specs().map { it.name }).contains("task_progress")
        fun publish(args: String) = shed.run(ToolCall("call", "task_progress", args))
        // The database keeps milliseconds on SQLite, so compare at that precision.
        val before = java.time.OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        assertThat(publish("""{"percent":10,"remaining":20,"note":"Planned"}""")).contains("published")
        val first = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(first.progressPercent).isEqualTo(10)
        assertThat(first.progressNote).isEqualTo("Planned")
        assertThat(first.progressAt).isAfterOrEqualTo(before)
        assertThat(first.expectedFinishAt).isEqualTo(first.progressAt!!.plusMinutes(20))
        assertThat(publish("""{"percent":40,"remaining":12}""")).contains("published")
        val second = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(second.progressPercent).isEqualTo(40)
        assertThat(second.progressNote).isNull()
        assertThat(second.expectedFinishAt).isEqualTo(second.progressAt!!.plusMinutes(12))
        assertThat(publish("""{"percent":101,"remaining":1}""")).contains("between 0 and 100")
        assertThat(publish("""{"percent":-1,"remaining":1}""")).contains("between 0 and 100")
        assertThat(publish("""{"percent":30,"remaining":1}""")).contains("backwards")
        assertThat(publish("""{"percent":45,"remaining":-1}""")).contains("non-negative")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).progressPercent).isEqualTo(40)
        graphQlTester.document("""query(${'$'}id: ID!) { task(id: ${'$'}id) { progressPercent progressNote progressAt expectedFinishAt } }""")
            .variable("id", taskId).execute()
            .path("task.progressPercent").entity(Int::class.java).isEqualTo(40)
            .path("task.progressAt").hasValue()
            .path("task.expectedFinishAt").hasValue()
        assertThat(publish("""{"percent":36,"remaining":10,"note":"Adjusted"}""")).contains("published")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).progressPercent).isEqualTo(36)
        // A real setback (e.g. 80% -> 45%) is accepted with a note explaining why, and refused without one (#70).
        assertThat(publish("""{"percent":80,"remaining":5}""")).contains("published")
        assertThat(publish("""{"percent":45,"remaining":15}""")).contains("backwards").contains("note")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).progressPercent).isEqualTo(80)
        assertThat(publish("""{"percent":45,"remaining":15,"note":"Box session lost on restart"}""")).contains("published")
        val setback = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(setback.progressPercent).isEqualTo(45)
        assertThat(setback.progressNote).isEqualTo("Box session lost on restart")
        graphQlTester.document("""query(${'$'}id: ID!) { task(id: ${'$'}id) { progressPercent progressNote } }""")
            .variable("id", taskId).execute()
            .path("task.progressPercent").entity(Int::class.java).isEqualTo(45)
            .path("task.progressNote").entity(String::class.java).isEqualTo("Box session lost on restart")
        val stopped = requireNotNull(tasks.findByIdOrNull(taskId))
        stopped.status = TaskStatus.STOPPED
        tasks.save(stopped)
        assertThat(publish("""{"percent":60,"remaining":2}""")).contains("no longer working")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.STOPPED)
    }

    @Test
    fun `instructions use the configured progress step`() {
        tuning.set(Tunable.TASK_PROGRESS_STEP, 17, "alice")
        try {
            val taskId = taskFor(serve { finishing("Done.") })
            loop.advance(taskId)
            assertThat(received.joinToString()).contains("task_progress", "17 percentage")
        } finally {
            tuning.set(Tunable.TASK_PROGRESS_STEP, null, "alice")
        }
    }

    /**
     * Stopping a task stops the turn it is taking, not only the next one. Tasks
     * 54 to 57 on 2026-12-20 read Stopped for an hour while their turns went on
     * calling the model: a task's turn was given no hang-up, and the turn's end
     * wrote RUNNING back over STOPPED. Here the task is stopped from inside its
     * first round, and the round it asked for after it must never be made.
     */
    @Test
    fun `stopping a task stops the turn it is taking, and it stays stopped`() {
        val stopping = java.util.concurrent.atomic.AtomicLong(0)
        val taskId = taskFor(serve {
            service.stop(stopping.get(), "alice")
            // A tool call, so the loop would ask for another round if nothing stopped it.
            calling("no_such_tool", "{}")
        })
        stopping.set(taskId)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        assertThat(received).describedAs("rounds asked of the model").hasSize(1)
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.STOPPED)
        assertThat(task.endedBecause).isEqualTo("stopped by alice")
        // And it is not taken up again.
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        assertThat(received).hasSize(1)
    }

    /**
     * A turn taken again beside one still running does not hide the first from
     * Stop. Task 88 on 2026-12-22: Temporal wrote a turn off at its timeout and
     * the workflow took it again while the first was still in a model call. The
     * second took the first's place among the hang-ups, Stop hung up only the
     * second, and the first went on - box commands six minutes later, then DONE
     * written over STOPPED. Issue #129.
     */
    @Test
    fun `a stop reaches the turn a second copy of it was started beside`() {
        val stopping = java.util.concurrent.atomic.AtomicLong(0)
        val taskId = taskFor(serve {
            // The copy Temporal starts beside this turn, on a worker thread of its own.
            val copy = Thread { hangups.open(stopping.get()) }
            copy.start()
            copy.join()
            service.stop(stopping.get(), "alice")
            // A tool call, so the loop would ask for another round if nothing stopped it.
            calling("no_such_tool", "{}")
        })
        stopping.set(taskId)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        assertThat(received).describedAs("rounds asked of the model").hasSize(1)
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.STOPPED)
        assertThat(task.endedBecause).isEqualTo("stopped by alice")
    }

    /**
     * A turn's copy of its task, loaded before a Stop, is not written over the
     * stopped row: the check and the save are one held write. Issue #129.
     */
    /** A turn taken again says why in the task's own log, and a lost worker is not called a timeout. #129. */
    @Test
    fun `a turn taken again notes why in the session`() {
        val taskId = taskFor(serve { finishing("Done.") })
        val session = requireNotNull(requireNotNull(tasks.findByIdOrNull(taskId)).sessionId)

        loop.retried(taskId, TaskWorkflowImpl.RETRIED_FAILURE)
        loop.retried(taskId, TaskWorkflowImpl.RETRIED_TIMEOUT)

        val notes = events.findAll().filter { it.sessionId == session && it.kind == LlmSessionEventKind.SYSTEM }
            .sortedBy { it.id }.map { it.content }
        assertThat(notes).containsSubsequence(TaskLoop.RETRIED_FAILURE, TaskLoop.RETRIED_TIMEOUT)
        assertThat(TaskLoop.RETRIED_FAILURE).doesNotContain("timeout")
    }

    @Test
    fun `a copy of a task loaded before it was stopped is not saved over it`() {
        val taskId = taskFor(serve { finishing("Done.") })
        // A task still going is saved as before.
        val going = requireNotNull(tasks.findByIdOrNull(taskId))
        going.modelRetries = 2
        assertThat(rows.saveIfGoing(going)).isTrue()
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).modelRetries).isEqualTo(2)

        val stale = requireNotNull(tasks.findByIdOrNull(taskId))
        service.stop(taskId, "alice")
        stale.modelRetries = 5

        assertThat(rows.saveIfGoing(stale)).isFalse()

        val row = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(row.status).isEqualTo(TaskStatus.STOPPED)
        assertThat(row.modelRetries).isEqualTo(2)
    }

    /**
     * Code is delivered where somebody can look at it: a task's standing instructions say to open a pull
     * request, or push a branch and give the diff, unless the task says otherwise - an agent once left its
     * work as commits on a box that was then cleaned away.
     */
    @Test
    fun `a task is told to deliver code as a pull request or a diff`() {
        val taskId = taskFor(serve { finishing("Done.") })

        loop.advance(taskId)

        val sent = received.first()
        assertThat(sent).contains("delivered as a pull request").contains("gh pr create").contains("git diff")
            .contains("Commits left only on a machine are not delivered")
    }

    /**
     * A task started from an issue hangs its pull request on that issue - with the tool, where the agent
     * holds it, and otherwise by saying it in the summary so a person can. Only a tool it holds is named.
     */
    @Test
    fun `a task on an issue is told to link its pull request to the issue`() {
        val issueId = requireNotNull(
            issueRows.save(Issue(workspaceId = workspaceId, number = 42, title = "Fix the webhook", reporter = "alice")).id,
        )
        val taskId = taskFor(serve { finishing("Done.") }, issueId = issueId)
        val agent = agents.findAll().single()
        agent.orknuxAccess = true
        agents.save(agent)

        loop.advance(taskId)

        assertThat(received).anyMatch {
            it.contains("This task works on issue #42") && it.contains("orknux_update_issue (issue 42, add_links)")
        }
    }

    @Test
    fun `a task on an issue without the orknux tools is told to put the link in its summary`() {
        val issueId = requireNotNull(
            issueRows.save(Issue(workspaceId = workspaceId, number = 43, title = "Fix the cron", reporter = "alice")).id,
        )
        val taskId = taskFor(serve { finishing("Done.") }, issueId = issueId)

        loop.advance(taskId)

        val sent = received.filter { it.contains("This task works on issue #43") }
        assertThat(sent).isNotEmpty().allMatch { it.contains("add it to the issue's Links") && !it.contains("add_links") }
    }

    /**
     * A round that said something *and* called a tool keeps both, streamed.
     *
     * The task loop is the one caller that always streams, so it is the path
     * this has to hold on: a provider is entitled to send text frames and tool
     * call frames in one reply, and the words used to be read by the model for
     * the rest of the round and by nobody afterwards. A task reporting its own
     * progress that way had the only copy of the report thrown away.
     */
    @Test
    fun `what an agent said in the round it called a tool in is written down first`() {
        val taskId = taskFor(
            serve {
                sayingWhileCalling(
                    "The report is written; filing it now.",
                    "task_done",
                    """{\"summary\":\"The report is in /tmp/report.md\"}""",
                )
            },
        )

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        val log = events.findAll().filter { it.sessionId == task.sessionId }.sortedBy { it.id }
        val said = log.single { it.kind == LlmSessionEventKind.AGENT }
        assertThat(said.actor).isEqualTo("Worker")
        assertThat(said.content).isEqualTo("The report is written; filing it now.")
        // Before the call, because the model wrote it before asking - and it is
        // in the agent's own memory, which is where it was lost from.
        assertThat(log.indexOf(said)).isLessThan(log.indexOfFirst { it.kind == LlmSessionEventKind.TOOL })
        assertThat(recorder.remembered(requireNotNull(task.sessionId)).map { it.content })
            .contains("The report is written; filing it now.")
    }

    /**
     * Progress is not an ending.
     *
     * A model that writes what it has done and stops has not finished, and the
     * loop says so rather than taking prose for a conclusion.
     */
    /**
     * A model that could not be reached - a rate limit - parks the task and
     * tries again, rather than ending it: task 5 ended at the first rate limit
     * Azure gave it. The turn it lost is given back, and the run of waits ends
     * at the next turn that reaches the model.
     */
    @Test
    fun `a rate-limited model parks the task and tries again, costing it no turn`() {
        var asked = 0
        val endpoint = serveStatus { _ ->
            asked += 1
            if (asked == 1) 429 to """{"error":{"message":"Rate limit is exceeded. Try again in 3600 seconds."}}"""
            else 200 to finishing("Done after the wait.")
        }
        val taskId = taskFor(endpoint)

        val first = loop.advance(taskId)
        assertThat(first).isInstanceOf(TaskTurn.Parked::class.java)
        assertThat((first as TaskTurn.Parked).after).isEqualTo(java.time.Duration.ofSeconds(30))
        val waiting = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(waiting.status).isEqualTo(TaskStatus.RUNNING)
        assertThat(waiting.modelRetries).isEqualTo(1)
        assertThat(waiting.turnsSpent).isEqualTo(0)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.modelRetries).isEqualTo(0)
    }

    @Test
    fun `text without task_done is progress and the task carries on`() {
        val taskId = taskFor(serve { saying("Started reading.") })

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.RUNNING)
        val said = events.findAll().filter { it.sessionId == task.sessionId }.map { it.content }
        assertThat(said).contains("Started reading.")
        // And the nudge is written down too, so the transcript alternates and
        // reads as a conversation rather than as a model talking to itself.
        assertThat(said).anyMatch { it?.contains("Call task_done") == true }
    }

    /**
     * The whole of the permission mechanism, end to end.
     *
     * It stops, it says what it wants and why, the person who asked for the task
     * is told, and approving hands it exactly that - for this task and not for
     * the agent.
     */
    @Test
    fun `a task stops for permission, rings a bell, and carries on with exactly what was granted`() {
        val taskId = taskFor(serveAsking())

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)

        val parked = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(parked.status).isEqualTo(TaskStatus.WAITING)
        assertThat(parked.waitingUntil).isNotNull()

        val asked = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId))
        assertThat(asked.kind).isEqualTo(TaskRequestKind.PERMISSION)
        assertThat(asked.capability).isEqualTo(TaskCapability.ORKNUX)
        assertThat(asked.asks).contains("start the build")

        // Whoever asked for the task hears about it. Nothing happens at all
        // until somebody looks, so this is the mechanism and not a courtesy.
        val told = news.findAll()
        assertThat(told).hasSize(1)
        assertThat(told[0].kind).isEqualTo(IssueNewsKind.TASK_WAITING)
        assertThat(told[0].taskId).isEqualTo(taskId)
        assertThat(told[0].audienceName).isEqualTo("alice")
        assertThat(told[0].issueId).isNull()

        // Asking again while it is parked does nothing but say so.
        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)

        service.approve(requireNotNull(asked.id), "alice")

        val granted = grants.findByTaskIdOrderByGrantedAtAscIdAsc(taskId)
        assertThat(granted).hasSize(1)
        assertThat(granted[0].capability).isEqualTo(TaskCapability.ORKNUX)
        assertThat(granted[0].grantedBy).isEqualTo("alice")
        // On the task, and not on the agent: an afternoon's approval must not
        // arm the agent in every chat for ever.
        assertThat(agents.findAll().single().orknuxAccess).isFalse()

        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.RUNNING)

        // And the next turn is actually offered the thing that was granted:
        // the turn's own request, found by the words it was resumed with
        // rather than by being the last one the stub was sent.
        received.clear()
        loop.advance(taskId)
        val resumed = received.filter { it.contains("has given you orknux") }
        assertThat(resumed)
            .describedAs("the turn after the approval asked the model once, with the approval in front of it")
            .hasSize(1)
        assertThat(resumed.single()).contains("orknux_workflows")
    }

    /**
     * What a person Blocked for the agent cannot be
     * asked for from a task either: refused as something that is not there,
     * with nothing parked and nobody told.
     */
    @Test
    fun `a task cannot ask for what is hidden from its agent`() {
        val taskId = taskFor(
            serve { body ->
                when {
                    body.contains("nothing called orknux") -> finishing("Did without it.")
                    else -> calling("task_request_permission", """{\"capability\":\"orknux\",\"why\":\"I need to start the build\"}""")
                }
            },
        )
        val agent = agents.findAll().single()
        agent.blockedTools = mutableListOf("orknux")
        agents.save(agent)

        assertThat(loop.advance(taskId)).isNotInstanceOf(TaskTurn.Parked::class.java)

        assertThat(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).isNull()
        assertThat(news.findAll().map { it.kind }).doesNotContain(IssueNewsKind.TASK_WAITING)
        assertThat(received.last()).contains("nothing called orknux that you could be given here")
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.DONE)
    }

    /** A question parks the same way, and the answer comes back as a turn. */
    @Test
    fun `a task stops to ask a question and resumes with the answer`() {
        val taskId = taskFor(serve { body ->
            if (body.contains("Email it to ops@example.com")) {
                finishing("Sent it to ops.")
            } else {
                calling("task_ask", """{\"question\":\"Where should I put the report?\"}""")
            }
        })

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)
        val asked = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId))
        assertThat(asked.kind).isEqualTo(TaskRequestKind.QUESTION)

        service.answer(requireNotNull(asked.id), "Email it to ops@example.com", "alice")

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.outcome).isEqualTo("Sent it to ops.")
    }

    /**
     * Who an answer is recorded as coming from. Issue #23.
     *
     * The loop signs its own lines `task`, and the answer used to be written
     * under that signature. The transcript then read as the task having asked
     * its own question, and its page - which names whoever spoke every line -
     * showed `task` where the person’s name belongs. A person’s words are
     * signed with the person, exactly as a message they sent unasked for has
     * always been.
     *
     * Whoever answers is deliberately not whoever started the task: the field
     * pinned here is the answer, not the ownership of the task.
     */
    @Test
    fun `an answer is recorded under the name of whoever gave it`() {
        val taskId = taskFor(serve { body ->
            if (body.contains("Email it to ops@example.com")) {
                finishing("Sent it to ops.")
            } else {
                calling("task_ask", """{\"question\":\"Where should I put the report?\"}""")
            }
        })

        assertThat(loop.advance(taskId)).isInstanceOf(TaskTurn.Parked::class.java)
        val asked = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId))
        assertThat(asked.kind).isEqualTo(TaskRequestKind.QUESTION)

        service.answer(requireNotNull(asked.id), "Email it to ops@example.com", "bob")

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)

        val lines = events.findAll()
            .filter { it.sessionId == task.sessionId && it.kind == LlmSessionEventKind.USER }
            .sortedBy { it.id }
        assertThat(lines.single { it.content == "Email it to ops@example.com" }.actor).isEqualTo("bob")
        // And the prompt still belongs to whoever started it: both of these are
        // a person’s line, and neither of them is the loop speaking.
        assertThat(lines.single { it.content == PROMPT }.actor).isEqualTo("alice")
        assertThat(lines.map { it.actor }).doesNotContain("task")
    }

    /**
     * The ceiling, which is the whole reason there is one.
     *
     * An agent that never says it is done is stopped and the reason is legible.
     * Left alone it is a bill nobody agreed to.
     */
    @Test
    fun `a task that never finishes runs out of turns and says so`() {
        val taskId = taskFor(
            serve { saying("Still going.") },
            turns = 2,
        )

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.FAILED)
        assertThat(task.endedBecause).isEqualTo("out of turns after 2")
    }

    /**
     * A turn that uses all its tool rounds is a turn, not the end of the task.
     *
     * Reported: a task with forty turns stopped after one turn's eight rounds,
     * halfway through making a PDF, as "the model could not answer".
     */
    @Test
    fun `a turn out of tool rounds is followed by the next turn`() {
        val taskId = taskFor(
            serve { body ->
                if (body.contains("used all its tool rounds")) finishing("Made it.") else calling("current_time", "{}")
            },
        )
        // A short allowance of its own, so the turn runs out of rounds rather
        // than into whatever else stops a model asking the same thing at length.
        settings.setChatMaxRounds(8, "alice")

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isNotEqualTo(TaskStatus.FAILED)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.turnsSpent).isEqualTo(2)
    }

    /**
     * What the model thought is written into the task's log, and settles.
     *
     * The complaint this answers was that a task's page does not move while the
     * model is working, and the reason it did not is here rather than in the
     * page: nothing was written between one turn and the next. So what is
     * asserted is the record - a line of its own kind, carrying the whole of the
     * reasoning, with a duration on it once the model stopped.
     *
     * The duration is the marker as well as the measurement: null means still
     * thinking, and a line left null is what a page draws as a model at work. A
     * turn that has ended and left one null would be a page claiming for ever
     * that a finished task is thinking.
     */
    @Test
    fun `what the model thought is recorded as its own line and settles when it stops`() {
        val taskId = taskFor(serve { thinkingThen("Started reading.") })

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        val thinking = events.findAll()
            .filter { it.sessionId == task.sessionId && it.kind == LlmSessionEventKind.THINKING }

        // One line for the round rather than one per frame: a model emits
        // hundreds of those and a transcript spread over them is unreadable.
        assertThat(thinking).hasSize(1)
        assertThat(thinking.single().content)
            .isEqualTo("Let me look at what failed. Last week had three runs.")
        assertThat(thinking.single().millis).isNotNull()
        assertThat(thinking.single().unfinished).isFalse()

        // And it is not something the agent said. What goes back in front of a
        // model is USER and AGENT, and reasoning replayed as an answer is the
        // lie the chat's own thinking was kept out of its thread to avoid.
        assertThat(recorder.remembered(requireNotNull(task.sessionId)).map { it.content })
            .noneMatch { it.contains("Last week had three runs") }
    }

    /**
     * The whole of #280, and the hard half of it: the message is sent while the
     * turn is *already running*.
     *
     * `service.say` is called from inside the stub's own handler, which is the
     * thread serving the model call the loop is at that moment blocked on. So
     * there is a real run in flight and no seam anywhere near it - nothing is
     * signalled, nothing is handed in, and the loop does not know the message
     * exists until it comes past and reads its task's rows at the top of the
     * next turn.
     *
     * What is asserted is that it reached the *model*, off the request body the
     * stub was actually sent, rather than that a row somewhere changed. A
     * message written into a session nobody puts in front of the agent would
     * pass every other check and be worth nothing.
     */
    @Test
    fun `a message sent while a turn is running is in front of the model on the next one`() {
        val running = AtomicLong()
        val taskId = taskFor(
            serve { body ->
                when {
                    body.contains(MESSAGE) -> finishing("Wrote it up as a table.")
                    // The turn the loop is on right now, being answered. This
                    // is what "while it is still working" means.
                    else -> {
                        said(running.get())
                        saying("Reading the runs.")
                    }
                }
            },
        )
        running.set(taskId)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)

        // Not read yet. The turn it arrived during was already composed without
        // it, and saying otherwise would be a page lying to whoever typed it.
        val sent = messages.findByTaskIdOrderBySentAtAscIdAsc(taskId).single()
        assertThat(sent.saidBy).isEqualTo("alice")
        assertThat(sent.read).isFalse()

        received.clear()
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        assertThat(received).isNotEmpty()
        assertThat(received.last()).contains(MESSAGE)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.outcome).isEqualTo("Wrote it up as a table.")

        // And it is in the account of the work, under the name of whoever said
        // it, rather than attributed to the machinery.
        val said = events.findAll().filter { it.sessionId == task.sessionId }
        assertThat(said.filter { it.kind == LlmSessionEventKind.USER })
            .anyMatch { it.actor == "alice" && it.content == MESSAGE }

        assertThat(messages.findByTaskIdOrderBySentAtAscIdAsc(taskId).single().read).isTrue()
    }

    /**
     * #312: a finished task, told to carry on.
     *
     * "Make the third stanza shorter" is not a new piece of work, it is this one
     * continued - and the only thing that knows how is the agent that did it.
     * Starting a fresh task loses all of that: a new session, an empty
     * conversation, and the whole job to be explained again by somebody who has
     * just watched it be done. So the message reopens this task instead.
     *
     * Same id and, crucially, the same session: what is asserted below is that
     * the model is sent the *original prompt* on the turn after the reopening,
     * which it can only be if the conversation was rebuilt from the session the
     * first run wrote. A build that started something new would send the
     * follow-up alone.
     *
     * The budget starts again because the developer asked for it that way, and
     * it is the only answer that works for both shapes: a task that finished at
     * 3 of 40 has room and does not need the arithmetic, while one that finished
     * *because* it ran out would refuse the follow-up on the turn it was handed.
     */
    @Test
    fun `a finished task is set going again by what is said to it, on the session it already had`() {
        val taskId = taskFor(
            serve { body ->
                if (body.contains(MESSAGE)) finishing("Made it a table.") else finishing("Wrote it as prose.")
            },
            turns = 2,
        )

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val finished = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(finished.status).isEqualTo(TaskStatus.DONE)
        assertThat(finished.outcome).isEqualTo("Wrote it as prose.")
        val session = finished.sessionId

        service.say(taskId, MESSAGE, "alice")

        val going = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(going.status)
            .describedAs("the task is working again rather than a second task existing")
            .isEqualTo(TaskStatus.RUNNING)
        assertThat(going.sessionId)
            .describedAs("and on the log it already had, which is where everything it knows is")
            .isEqualTo(session)
        assertThat(going.outcome)
            .describedAs("the summary went with the ending it described")
            .isNull()
        assertThat(going.finishedAt).isNull()
        assertThat(going.turnsSpent)
            .describedAs("the budget starts again")
            .isZero()
        assertThat(going.workedSeconds).isZero()
        assertThat(going.turnsAllowed)
            .describedAs("with the allowance a task started now would get, not the one it exhausted")
            .isGreaterThan(0)

        received.clear()
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val asked = requireNotNull(received.lastOrNull())
        assertThat(asked)
            .describedAs("the follow-up reached the model")
            .contains(MESSAGE)
        assertThat(asked)
            .describedAs("and so did the original prompt, which only the old session holds")
            .contains(PROMPT)

        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.outcome).isEqualTo("Made it a table.")
    }

    /**
     * And a task that ran out of turns can still be asked for more.
     *
     * The case a top-up would have had to reason about and a reset does not: the
     * counts are back to nothing, so the turn the follow-up is read on is one
     * the task has.
     */
    @Test
    fun `a task that ran out of turns takes more once it is asked to carry on`() {
        val taskId = taskFor(serve { body ->
            if (body.contains(MESSAGE)) finishing("Made it a table.") else saying("Still going.")
        }, turns = 1)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val spent = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(spent.status).isEqualTo(TaskStatus.FAILED)
        assertThat(spent.endedBecause).contains("out of turns")

        service.say(taskId, MESSAGE, "alice")

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.outcome).isEqualTo("Made it a table.")
    }

    /**
     * The reactive half, and what the feature was reported as missing.
     *
     * A turn is not one model call. An agent with tools spends a turn asking for
     * a lookup, being told what came back, asking for another - which for a task
     * drawing three pictures is minutes - and a correction sent thirteen seconds
     * in used to wait for the *turn* to end. On a task that does all its work
     * inside one turn, as most do, that boundary never arrives: the agent calls
     * task_done and the message is still sitting unread when the row goes to
     * DONE. That is task 30 and task 31 on the developer's own installation.
     *
     * So it is picked up between the rounds of a turn as well as at the top of
     * one, and this pins the difference. The stub says something to the task
     * from inside the first model call of the turn and then asks for a tool; the
     * assertion is that the *second call of that same turn* already carries it,
     * and that the whole thing happened in one turn rather than two.
     *
     * `task_ask` with no question is the tool used, because the shed refuses it
     * and a refusal is an ordinary tool result: the round carries on, which is
     * exactly the shape being tested. Any non-terminal call would do.
     */
    @Test
    fun `a message sent between tool calls reaches the model without waiting for the next turn`() {
        val running = AtomicLong()
        val taskId = taskFor(
            serve { body ->
                when {
                    // The second call of this turn, if the message got through.
                    body.contains(MESSAGE) -> finishing("Made it a table.")
                    // The first. Said from the thread the loop is blocked on,
                    // so there is a real turn in flight and no seam near it.
                    else -> {
                        said(running.get())
                        calling("task_ask", """{}""")
                    }
                }
            },
        )
        running.set(taskId)

        assertThat(loop.advance(taskId))
            .describedAs("one turn, start to finish")
            .isEqualTo(TaskTurn.Over)

        assertThat(received)
            .describedAs("two calls to the model, both inside that one turn")
            .hasSize(2)
        assertThat(received.last())
            .describedAs("and the second already carries what was said during the first")
            .contains(MESSAGE)

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.turnsSpent)
            .describedAs("no second turn was needed, which is what was wrong before")
            .isEqualTo(1)
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(messages.findByTaskIdOrderBySentAtAscIdAsc(taskId).single().read).isTrue()
    }

    /**
     * The backstop, for the message that lands after the last tool has run.
     *
     * Between-rounds pickup covers a turn that is still calling tools; it cannot
     * cover one where the agent has stopped calling them and the very next thing
     * it does is finish. So finishing is checked too: task_done with something
     * unread above it is not the end, it is another turn with the message in
     * front of the agent. The alternative is the box on the screen quietly
     * swallowing what somebody typed, which is the whole complaint.
     */
    @Test
    fun `a task does not finish while something said to it is still unread`() {
        val running = AtomicLong()
        val taskId = taskFor(
            serve { body ->
                when {
                    body.contains(MESSAGE) -> finishing("Made it a table.")
                    // Finishing on the first call, with the message written
                    // while that call is being answered - so no tool ran after
                    // it and there was no round to pick it up between.
                    else -> {
                        said(running.get())
                        finishing("Wrote it as prose.")
                    }
                }
            },
        )
        running.set(taskId)

        assertThat(loop.advance(taskId))
            .describedAs("the task_done is not honoured, and the task carries on")
            .isEqualTo(TaskTurn.Working)

        val part = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(part.status).isEqualTo(TaskStatus.RUNNING)
        assertThat(part.outcome)
            .describedAs("the summary written without knowing what was wanted is not the outcome")
            .isNull()
        assertThat(messages.findByTaskIdOrderBySentAtAscIdAsc(taskId).single().read)
            .describedAs("it was read on the way past, rather than left for a turn that may not come")
            .isTrue()

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.outcome).isEqualTo("Made it a table.")
    }

    /**
     * Two of them, in the order they were typed.
     *
     * Somebody who says one thing and then changes their mind means the second,
     * and the second only means what it means after the first - so both are
     * carried and neither is collapsed into the other.
     */
    @Test
    fun `messages are read oldest first and none is dropped`() {
        val taskId = taskFor(serve { body ->
            if (body.contains("leave January out")) finishing("Done.") else saying("Still going.")
        })

        service.say(taskId, "Make it a table.", "alice")
        service.say(taskId, "Actually, leave January out.", "bob")

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        val asked = requireNotNull(received.lastOrNull())
        assertThat(asked.indexOf("Make it a table.")).isGreaterThan(0)
        assertThat(asked.indexOf("Make it a table."))
            .isLessThan(asked.indexOf("Actually, leave January out."))
        assertThat(messages.findByTaskIdOrderBySentAtAscIdAsc(taskId)).allMatch { it.read }
    }

    /**
     * What is still refused, now that a finished task is not.
     *
     * This used to refuse a message to a task that was over: there was no next
     * turn to read it on, so the row would have sat unread for the life of the
     * installation. #312 gave it a next turn - the task is set going again -
     * and the refusal went with the reason for it. What has not changed is the
     * empty message, which is a mistyped Enter whatever state the task is in and
     * would otherwise reopen a finished task to tell it nothing.
     */
    @Test
    fun `an empty message is refused, on a task that is over as much as on one that is not`() {
        val taskId = taskFor(serve { finishing("Done.") })
        loop.advance(taskId)
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.DONE)

        assertThatThrownBy { service.say(taskId, "   ", "alice") }
            .isInstanceOf(TaskMessageMissingException::class.java)
        assertThat(messages.findByTaskIdOrderBySentAtAscIdAsc(taskId)).isEmpty()
        assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status)
            .describedAs("and nothing was set going on the strength of it")
            .isEqualTo(TaskStatus.DONE)
    }

    /**
     * And it settles when the model starts answering, not when the turn ends.
     *
     * Issue #290, and the whole of it is the word *when*. The test above asks
     * the question after the round is over, and every build this has ever had
     * passes it: [TaskThinking.settle] runs in the loop's `finally` and writes
     * the duration and whatever reasoning had not been flushed. What nobody
     * asked was what the line looks like *while the model is writing*, and for
     * a prompt whose answer is long - "write 1000 words, split it into
     * chapters" is the one that was reported - that is nearly the whole turn.
     *
     * It looked like this: the reasoning cut off wherever the last flush fell,
     * which is a sentence stopping in the middle, and no duration on the line -
     * so the page said *Thinking*, counted up on its own clock for two minutes,
     * and moved only when somebody reloaded it after the turn had ended. It was
     * read as the live view having stopped delivering; it was the record having
     * nothing more to deliver.
     *
     * So the stub holds the answer open. The assertion is made at a moment when
     * the round is provably still in flight - the model has written a piece of
     * its answer and nothing has released it - which is the only moment that
     * can tell a line closed by [TaskThinking.answering] from one closed by the
     * `finally` afterwards.
     */
    @Test
    fun `the thinking settles when the model starts answering rather than when the turn ends`() {
        val answering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val taskId = taskFor(serveHolding(answering, release))

        val turn = Thread({ loop.advance(taskId) }, "held-turn")
        turn.start()
        try {
            assertThat(answering.await(HELD_SECONDS, TimeUnit.SECONDS))
                .describedAs("the stub got as far as writing its answer")
                .isTrue()

            val sessionId = requireNotNull(requireNotNull(tasks.findByIdOrNull(taskId)).sessionId)
            val settled = thinkingSettledWithin(sessionId, WHILE_WRITING_MILLIS)

            assertThat(settled)
                .describedAs("the reasoning is closed while the model is still writing its answer")
                .isNotNull()
            // The whole of it, including the frames that arrived inside the last
            // flush window - which is the half of the line a reader could see
            // was missing, because it stops mid-sentence.
            assertThat(settled?.content)
                .isEqualTo("Let me look at what failed. Last week had three runs.")
            assertThat(settled?.unfinished).isFalse()
        } finally {
            release.countDown()
            turn.join(HELD_SECONDS * 1_000)
        }
    }

    /**
     * A task a restart cut off is told so, once. Issue #28.
     *
     * Its log was last written by a process that is gone, so what the model
     * reads next says the server restarted and its box sessions may be gone.
     */
    @Test
    fun `a task whose log was last written before this process started is told the server restarted`() {
        val taskId = taskFor(serve { finishing("Carried on.") })
        // Mid-turn when the last process stopped: RUNNING, which is what a restart leaves.
        tasks.findByIdOrNull(taskId)!!.let {
            it.status = TaskStatus.RUNNING
            tasks.save(it)
        }
        // The process that wrote the log is the one before.
        Thread.sleep(20)
        shutdown.cameUp()

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        assertThat(received.last()).contains("The server was restarted while you were working")
        assertThat(received.last()).contains("Box sessions you opened may be gone")
        val said = events.findAll().filter { it.sessionId == tasks.findByIdOrNull(taskId)?.sessionId }
        assertThat(said.filter { it.kind == LlmSessionEventKind.USER && it.content?.contains("server was restarted") == true })
            .describedAs("said once").hasSize(1)
    }

    /** And one that has been writing since this process started is not. */
    @Test
    fun `a task working in this process is not told anything about a restart`() {
        val taskId = taskFor(serve { saying("Still going.") })

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)

        assertThat(received).noneMatch { it.contains("server was restarted") }
    }

    /**
     * A turn cut short because the process is stopping is not the model failing.
     *
     * Stopping interrupts the call in flight, which reads as a model that could
     * not answer - and a task that was mid-turn during an upgrade was written
     * FAILED. It is left RUNNING, and the turn it was on is not counted.
     */
    @Test
    fun `a turn the server stopped is neither a failure nor a turn used`() {
        val taskId = taskFor(serveStatus { 400 to """{"error":{"message":"closing"}}""" })
        shutdown.down()
        try {
            assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        } finally {
            shutdown.cameUp()
        }

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.RUNNING)
        assertThat(task.turnsSpent).isZero()
    }

    /** A finished task is not started again by a second delivery of the same turn. */
    /**
     * A turn in progress says how far into it the task is. Issue #42.
     *
     * The turn count moves when a turn ends, and a turn can be an hour of
     * rounds, so fourteen tasks hard at work read "0/5000" - the reading a
     * stuck one has. What is read here is the task as the API describes it,
     * from inside each model call: the round being asked, a count of finished
     * turns that has not moved, and a last step that is the newest line of the
     * log rather than when the task started. Two turns, so the count is seen
     * to start again, and to be gone between them and at the end.
     */
    @Test
    fun `a turn in progress says the round it has reached and when its last step was, and nothing once it is over`() {
        val running = AtomicLong()
        val seen = CopyOnWriteArrayList<TaskView>()
        val taskId = taskFor(
            serve { _ ->
                seen += views.of(requireNotNull(tasks.findByIdOrNull(running.get())))
                when (seen.size) {
                    1 -> calling("current_time", "{}")
                    // Text and no task_done: the first turn ends, and the task carries on.
                    2 -> saying("Halfway.")
                    else -> finishing("Done.")
                }
            },
        )
        running.set(taskId)
        // Whole milliseconds, which is the least either database keeps of an instant.
        val begun = java.time.OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        val between = views.of(requireNotNull(tasks.findByIdOrNull(taskId)))
        assertThat(between.roundsThisTurn)
            .describedAs("no turn is in progress between two turns")
            .isNull()
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)

        assertThat(seen.map { it.roundsThisTurn })
            .describedAs("the round being asked, in each call, starting again with the second turn")
            .containsExactly(1, 2, 1)
        assertThat(seen.map { it.turnsSpent })
            .describedAs("beside a count of finished turns that does not move inside a turn")
            .containsExactly(0, 0, 1)
        assertThat(java.time.OffsetDateTime.parse(seen[1].lastStepAt).toInstant())
            .describedAs("the last step is what the round before wrote - its tool call - not the task's start")
            .isAfterOrEqualTo(begun.toInstant())
            .isAfter(java.time.OffsetDateTime.parse(seen[0].lastStepAt).toInstant())

        val task = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(task.status).isEqualTo(TaskStatus.DONE)
        assertThat(task.turnRounds).describedAs("and a finished task is in no turn").isNull()
        val newest = events.findAll().filter { it.sessionId == task.sessionId }.maxBy { requireNotNull(it.id) }
        assertThat(java.time.OffsetDateTime.parse(views.of(task).lastStepAt).toInstant())
            .describedAs("its last step is the newest line of its log")
            .isEqualTo(newest.at.toInstant())
    }

    /**
     * Issue #106: a scripted agent repeating the same plain-text sentence across
     * turns without calling tools pauses cleanly with a resumable question, and
     * resumes once a person answers.
     */
    @Test
    fun `repeating the same plain-text response without tool calls pauses the task and resumes after an answer`() {
        var calls = 0
        val taskId = taskFor(
            serve { body ->
                calls += 1
                when {
                    body.contains("Try another approach.") -> finishing("Fixed after guidance.")
                    calls == 3 -> saying("  i am still  thinking about this. ")
                    else -> saying("I am still thinking about this.")
                }
            },
            turns = 10,
        )

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        val third = loop.advance(taskId)
        assertThat(third).isInstanceOf(TaskTurn.Parked::class.java)

        val paused = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(paused.status).isEqualTo(TaskStatus.WAITING)
        assertThat(paused.turnsSpent).isEqualTo(3)
        val open = requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)
        assertThat(open).isNotNull()
        assertThat(open!!.kind).isEqualTo(TaskRequestKind.QUESTION)
        assertThat(open.asks).contains("3 turns").contains("without calling any tools")

        // Answering the question resets the streak and lets the task finish.
        service.answer(requireNotNull(open.id), "Try another approach.", "alice")
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.outcome).isEqualTo("Fixed after guidance.")
    }

    /**
     * Issue #106 control: an agent repeating the same status line while making
     * real tool calls each turn must not be stopped early.
     */
    @Test
    fun `repeating the same status text while calling a tool each turn does not pause early`() {
        var round = 0
        val taskId = taskFor(
            serve {
                round += 1
                when {
                    round >= 9 -> finishing("All checks done.")
                    round % 2 == 1 -> calling("current_time", "{}")
                    else -> saying("Still working.")
                }
            },
            turns = 10,
        )

        repeat(4) {
            assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
        }
        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        val done = requireNotNull(tasks.findByIdOrNull(taskId))
        assertThat(done.status).isEqualTo(TaskStatus.DONE)
        assertThat(done.turnsSpent).isEqualTo(5)
    }

    @Test
    fun `setting task repeat limit to zero disables the cross-turn repeat guard`() {
        tuning.set(Tunable.TASK_REPEAT_LIMIT, 0, "alice")
        try {
            val taskId = taskFor(serve { saying("Still going.") }, turns = 10)
            repeat(4) {
                assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Working)
            }
            assertThat(requireNotNull(tasks.findByIdOrNull(taskId)).status).isEqualTo(TaskStatus.RUNNING)
        } finally {
            tuning.set(Tunable.TASK_REPEAT_LIMIT, null, "alice")
        }
    }

    /**
     * Regression for PR #54 review (#1475): high repeat limits spanning multiple
     * event pages (>200 events) must still paginate and pause at the configured limit.
     */
    @Test
    fun `a high repeat limit paginates past 200 session events and pauses at the boundary`() {
        tuning.set(Tunable.TASK_REPEAT_LIMIT, 101, "alice")
        try {
            val taskId = taskFor(serve { saying("Still waiting.") }, turns = 200)
            val task = requireNotNull(tasks.findByIdOrNull(taskId))
            val session = requireNotNull(task.sessionId)
            repeat(100) {
                recorder.agentSaid(session, "Worker", "Still waiting.")
                recorder.userSaid(session, "task", "Carry on with the task. Call task_done when it is finished.")
            }

            val turn = loop.advance(taskId)
            assertThat(turn).isInstanceOf(TaskTurn.Parked::class.java)
            val paused = requireNotNull(tasks.findByIdOrNull(taskId))
            assertThat(paused.status).isEqualTo(TaskStatus.WAITING)
            val open = requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)
            assertThat(open?.asks).contains("101 turns")
        } finally {
            tuning.set(Tunable.TASK_REPEAT_LIMIT, null, "alice")
        }
    }

    @Test
    fun `advancing a task that is over does nothing`() {
        val taskId = taskFor(serve { finishing("Done.") })
        loop.advance(taskId)
        received.clear()

        assertThat(loop.advance(taskId)).isEqualTo(TaskTurn.Over)
        assertThat(received).isEmpty()
    }

    /**
     * A task with an agent, a stub model and its prompt already in the log.
     *
     * Built here rather than through [TaskService.start] on purpose: starting one
     * hands it to an engine, which would run it on a thread of its own while the
     * test was still setting up.
     */
    /**
     * Says something to a task from inside the turn that is running.
     *
     * The row and nothing else, which is the whole of the delivery -
     * [TaskService.say] writes the same row and then nudges the engine, and the
     * nudge is what cannot be used here. These tests drive [TaskLoop] by hand,
     * so the task is not in the engine's hands and the nudge is taken as an
     * invitation to run it a second time, in parallel, on a worker thread: two
     * turns against one row, an optimistic-lock failure in the log, and a
     * message delivered by whichever got there first. Nothing about that is
     * production - a real task is in hand for its whole life and the nudge finds
     * it there - and it made this file fail about one time in several.
     *
     * What is being pinned is what the loop does with a row that appeared while
     * it was mid-turn, and that is exactly what this leaves it.
     */
    private fun said(taskId: Long, body: String = MESSAGE, by: String = "alice") {
        messages.save(TaskMessage(taskId = taskId, saidBy = by, body = body))
    }

    /**
     * An engine that hears a nudge and does nothing about it.
     *
     * [TaskService.approve], `answer` and `say` each end by nudging the engine,
     * and the real one - [InlineTaskEngine], which is what the suite runs on -
     * picks the task up on a worker thread as soon as the decision is
     * committed. These tests then take the same turn by hand, so the task had
     * two turns running against one row and one session.
     *
     * That is what failed the permission test when this class ran alone on
     * SQLite. A grant is said to the agent once: the first turn after it is
     * told what it holds now, and the session's frame records that it was
     * told. The engine's turn got there first and took the telling, so the
     * request the test went on to read - its own turn's - carried the approval
     * and no `orknux_workflows`. Not the engine misbehaving: in production a
     * task is in the engine's hands for its whole life and nothing else turns
     * it.
     *
     * In the full suite it passed, and by luck. The context it shared with
     * other classes had been paused and restarted by Spring's context cache by
     * the time this class ran, and an [InlineTaskEngine] that has been stopped
     * has shut its workers down and refuses every nudge after. Alone, the
     * engine was alive.
     *
     * Primary rather than the only one, so the real engine is still built by
     * the context it stands in for. It costs this class a context of its own,
     * which is the point: nothing here depends on what ran before it.
     */
    @TestConfiguration
    class ByHand {

        @Bean
        @Primary
        fun taskEngineThatLeavesTheTurnsToTheTest(): TaskEngine = object : TaskEngine {
            override fun begin(taskId: Long) = Unit

            override fun nudge(taskId: Long) = Unit

            override fun recover(taskId: Long): Boolean = false
        }
    }

    private fun taskFor(endpoint: String, turns: Int = 10, issueId: Long? = null): Long {
        val modelId = model(endpoint)
        val agentId = agent("Worker", modelId)
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = "Build the report",
                prompt = PROMPT,
                agentId = agentId,
                modelId = modelId,
                createdBy = "alice",
                turnsAllowed = turns,
                secondsAllowed = 600,
                issueId = issueId,
            ),
        )
        val id = requireNotNull(task.id)
        task.sessionId = recorder.open(workspaceId, "task", id.toString())
        recorder.userSaid(requireNotNull(task.sessionId), "alice", PROMPT)
        tasks.save(task)
        return id
    }

    /** Asks for orknux first, and finishes once it has it. */
    private fun serveAsking(): String = serve { body ->
        when {
            body.contains("has given you orknux") -> finishing("Built it.")
            else -> calling(
                "task_request_permission",
                """{\"capability\":\"orknux\",\"why\":\"I need to start the build\"}""",
            )
        }
    }

    private fun finishing(summary: String) =
        calling("task_done", """{\"summary\":\"$summary\"}""")

    /** A round that says something and asks for a tool in the same reply. */
    private fun sayingWhileCalling(said: String, tool: String, arguments: String) = streamed(
        """{"choices":[{"delta":{"content":"$said"}}]}""",
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"$tool","arguments":"$arguments"}}]}}]}""",
        """{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
    )

    /**
     * A round the stub streams, because a task's rounds are streamed.
     *
     * They were not when this was written: the loop passed no `RoundWatch`, so
     * [io.mszymanski.orknux.server.chat.AgentConversation] took the blocking
     * path and the stub could answer with one JSON object. It passes one now,
     * which is what makes a turn visible while it is happening, and the price
     * is that the stub has to speak the shape a provider speaks when it is
     * asked to stream. Spelled once here rather than in every answer.
     */
    private fun streamed(vararg frames: String) =
        frames.joinToString("\n\n", postfix = "\n\ndata: [DONE]\n\n") { "data: $it" }

    private fun calling(tool: String, arguments: String) = streamed(
        """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function",""" +
            """"function":{"name":"$tool","arguments":"$arguments"}}]}}]}""",
        """{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
    )

    /** A round that says something and asks for nothing. */
    private fun saying(said: String) = streamed(
        """{"choices":[{"delta":{"content":"$said"}}]}""",
    )

    /**
     * A round that thinks out loud before it says anything.
     *
     * Two frames of reasoning rather than one, because what is pinned by the
     * test using it is that a *growing* block reaches the session. One frame
     * would pass just as well on a build that wrote the thinking down once the
     * round was over, which is the shape this feature replaced.
     */
    private fun thinkingThen(said: String) = streamed(
        """{"choices":[{"delta":{"reasoning_content":"Let me look at what failed. "}}]}""",
        """{"choices":[{"delta":{"reasoning_content":"Last week had three runs."}}]}""",
        """{"choices":[{"delta":{"content":"$said"}}]}""",
    )

    /** A stub that answers with a status of its choosing, for a provider that refuses. */
    private fun serveStatus(answer: (String) -> Pair<Int, String>): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val (status, said) = answer(body)
            val bytes = said.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", if (said.startsWith("data:")) "text/event-stream" else "application/json")
            if (status == 429) exchange.responseHeaders.add("Retry-After", "3600")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun serve(answer: (String) -> String): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            val said = answer(body)
            val bytes = said.toByteArray(StandardCharsets.UTF_8)
            // Labelled as what it is, as a provider labels it: since 5f4e1d5a the
            // client reads a body that is not an event stream as one whole answer.
            exchange.responseHeaders.add("Content-Type", if (said.startsWith("data:")) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    /**
     * A round that thinks, writes the first of its answer, and then stops there.
     *
     * Chunked rather than sent whole, because what is being watched is a round
     * *in flight*: a response with a length on it is one the client has already
     * finished reading by the time anything can be asserted about it. The two
     * reasoning frames go out back to back on purpose - that is what leaves the
     * second of them inside [TaskThinking.FLUSH_EVERY_MILLIS] and unwritten,
     * which is the state the reported line was found in.
     *
     * @param answering counted down once a piece of the answer is on the wire.
     * @param release awaited before the round is allowed to finish, so the
     *   caller decides how long the model is still writing for.
     */
    private fun serveHolding(answering: CountDownLatch, release: CountDownLatch): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            received += body
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            // Nought is chunked, which is what lets this write a piece and wait.
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                fun write(frame: String) {
                    out.write("data: $frame\n\n".toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
                write("""{"choices":[{"delta":{"reasoning_content":"Let me look at what failed. "}}]}""")
                write("""{"choices":[{"delta":{"reasoning_content":"Last week had three runs."}}]}""")
                write("""{"choices":[{"delta":{"content":"Three runs failed, "}}]}""")
                answering.countDown()
                release.await(HELD_SECONDS, TimeUnit.SECONDS)
                write("""{"choices":[{"delta":{"content":"all of them on the same step."}}]}""")
                write("""{"choices":[{"delta":{}}],"usage":{"prompt_tokens":7,"completion_tokens":2}}""")
                out.write("data: [DONE]\n\n".toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    /**
     * The session's one block of reasoning, once it has been closed, or null.
     *
     * Polled rather than read once: the assertion is being made from another
     * thread while the round runs, so "has it been closed yet" is a question
     * about a moment that arrives shortly after the answer starts. Bounded, and
     * the bound is what makes a failure a failure - the stub holds the round
     * open for far longer, so a line that is not closed inside this was not
     * closed by the answer beginning at all.
     */
    private fun thinkingSettledWithin(sessionId: Long, millis: Long): LlmSessionEvent? {
        val until = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < until) {
            val line = events.findAll()
                .singleOrNull { it.sessionId == sessionId && it.kind == LlmSessionEventKind.THINKING }
            if (line?.millis != null) return line
            Thread.sleep(POLL_MILLIS)
        }
        return null
    }

    private fun agent(name: String, modelId: Long): Long {
        val id = graphQlTester.document(
            // Without the Orknux access a new agent now starts with: these tests are about a task asking for it.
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
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()

        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        const val PROMPT = "Write a report of last week's failed runs."

        /** What somebody says to the task while it is already working. */
        const val MESSAGE = "Make it a table rather than prose."

        /**
         * How long the reasoning is given to close, once the answer has begun.
         *
         * Generous against the machine and tiny against the thing it is telling
         * apart: the stub holds the round open for thirty seconds, so a line
         * that is still open after this was not closed by the answer starting
         * and will not be closed until the turn ends.
         */
        const val WHILE_WRITING_MILLIS = 5_000L

        const val POLL_MILLIS = 100L

        /** How long the stub goes on writing if nothing releases it. */
        const val HELD_SECONDS = 30L
    }
}
