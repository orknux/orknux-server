package io.mszymanski.orknux.server.task

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * The door onto tasks: starting one, reading it, and deciding what a parked one
 * asked for.
 *
 * The model here never answers - the provider is pointed at a host that cannot
 * resolve, the way every probe test in this suite is - so a task started through
 * the API fails on its first turn and does so on a thread of its own. That is
 * deliberate: what this pins is the surface, and the turn is pinned a turn at a
 * time in [TaskLoopTest] where nothing races.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskAPITest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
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
    @Autowired val orknuxTools: io.mszymanski.orknux.server.mcp.OrknuxTools,
    @Autowired val issues: io.mszymanski.orknux.server.issue.IssueRepository,
    @Autowired val worker: TaskWorker,
) {

    private var workspaceId: Long = 0
    private var modelId: Long = 0
    private var agentId: Long = 0

    @BeforeEach
    fun reset() {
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
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        modelId = model()
        agentId = agent()
    }

    @Test
    fun `starting a task records what was asked and opens its log`() {
        val id = graphQlTester.document(
            """mutation { startTask(input: {
                 workspaceId: $workspaceId, agentId: $agentId,
                 prompt: "Tidy the failed runs.\nThen write it up."
               }) { id title prompt createdBy sessionId turnsAllowed requests { id } } }""",
        ).execute()
            .path("startTask.title").entity(String::class.java).isEqualTo("Tidy the failed runs.")
            .path("startTask.createdBy").entity(String::class.java).isEqualTo("alice")
            .path("startTask.turnsAllowed").entity(Int::class.java).matches { it > 0 }
            .path("startTask.requests").entityList(Any::class.java).hasSize(0)
            .path("startTask.sessionId").entity(Long::class.java).matches { it > 0 }
            .path("startTask.id").entity(Long::class.java).get()

        // The prompt is in the log before a single turn has been taken. A page
        // that draws an empty transcript for the first minute is one nobody can
        // tell from a broken one.
        val sessionId = requireNotNull(tasks.findById(id).orElseThrow().sessionId)
        assertThat(events.findAll().filter { it.sessionId == sessionId }.map { it.content })
            .contains("Tidy the failed runs.\nThen write it up.")

        assertThat(audit.findAll().map { it.category }).contains(WorkspaceAuditCategory.TASK)
    }

    /**
     * An agent starting a task, through orknux_start_task: the same door the
     * Tasks page uses, so the same record and the same audit line - and only
     * where the conversation may change things.
     */
    @Test
    fun `an agent can start a task through its orknux tool, and a read-only one cannot`() {
        val agentName = agents.findById(agentId).orElseThrow().name
        val scope = io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        assertThat(orknuxTools.specs(scope).map { it.name }).contains("orknux_start_task")
        assertThat(orknuxTools.specs(scope.copy(mayWrite = false)).map { it.name }).doesNotContain("orknux_start_task")

        val answer = orknuxTools.run(
            scope,
            "orknux_start_task",
            """{ "agent": "$agentName", "prompt": "Write up the outage. Keep it short.", "title": "Outage write-up", "thinking": "default" }""",
        )

        val started = tasks.findAll().single()
        assertThat(started.title).isEqualTo("Outage write-up")
        assertThat(started.prompt).isEqualTo("Write up the outage. Keep it short.")
        assertThat(started.agentId).isEqualTo(agentId)
        assertThat(answer).contains(""""started":${started.id}""").contains("/workspace/$workspaceId/tasks/${started.id}")
        assertThat(audit.findAll().map { it.message }).contains("Task Outage write-up started")

        assertThat(orknuxTools.run(scope.copy(mayWrite = false), "orknux_start_task", """{ "agent": "$agentName", "prompt": "x" }"""))
            .contains("may read")
        assertThat(orknuxTools.run(scope, "orknux_start_task", """{ "agent": "Nobody", "prompt": "x" }"""))
            .contains("no agent called Nobody")
        assertThat(tasks.findAll()).hasSize(1)
    }

    /**
     * How hard a task's model thinks is chosen when it is started, kept to its
     * end, and not to be left out by an agent that starts one. Issue #149.
     */
    @Test
    fun `a task runs at the level it was started at, and an agent has to say which`() {
        val listed = models.findById(modelId).orElseThrow().also { it.reasoningLevelsText = "low,high,max" }
        models.save(listed)
        val worker = agents.findById(agentId).orElseThrow()
        val scope = io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        fun start(thinking: String) = orknuxTools.run(
            scope, "orknux_start_task", """{ "agent": "${worker.name}", "prompt": "Rebase it" $thinking }""",
        )

        // The levels are where an agent looks before it starts one, and in the refusal of one that did not.
        assertThat(orknuxTools.run(scope, "orknux_agents", "{}")).contains(""""thinkingLevels":["low","high","max"]""")
        assertThat(orknuxTools.run(scope, "orknux_models", "{}")).contains(""""thinkingLevels":["low","high","max"]""")
        assertThat(start("")).contains("How hard should ${worker.name} think?").contains("low, high, max, or default")
        assertThat(start(""", "thinking": "medium" """)).contains("medium is not a thinking level of Stub").contains("low, high, max or default")
        assertThat(tasks.findAll()).isEmpty()

        assertThat(start(""", "thinking": "Max" """)).contains(""""thinking":"max"""")
        val hard = tasks.findAll().single()
        assertThat(hard.reasoningEffort).isEqualTo("max")
        assertThat(this.worker.of(hard).agent.reasoningEffort).isEqualTo("max")

        // Default is the agent's own level as it is now, and a change to the agent afterwards is not the task's.
        worker.reasoningEffort = "low"
        agents.save(worker)
        start(""", "thinking": "default" """)
        val routine = tasks.findAll().single { it.id != hard.id }
        assertThat(routine.reasoningEffort).isEqualTo("low")
        worker.reasoningEffort = "high"
        agents.save(worker)
        assertThat(this.worker.of(routine).agent.reasoningEffort).isEqualTo("low")

        // A person may leave it out, and nobody having chosen one is `default`: the model's own.
        worker.reasoningEffort = null
        agents.save(worker)
        graphQlTester.document(
            """mutation { startTask(input: { workspaceId: $workspaceId, agentId: $agentId, prompt: "Go" }) { reasoningEffort } }""",
        ).execute().errors().verify().path("startTask.reasoningEffort").entity(String::class.java).isEqualTo("default")
        graphQlTester.document(
            """mutation { startTask(input: { workspaceId: $workspaceId, agentId: $agentId, prompt: "Go", reasoningEffort: "medium" }) { id } }""",
        ).execute().errors().expect { it.message?.contains("not a thinking level") == true }.verify()
    }

    /**
     * Handed the same issue twice - by another agent in a channel, a second window, a turn that did not see the
     * first - orknux_start_task starts one task and answers the second time with the one that is running, so the
     * caller can acknowledge it by its link rather than begin a second copy. An ended task does not count.
     */
    @Test
    fun `a second start for an issue that has a task running answers with that task`() {
        val agentName = agents.findById(agentId).orElseThrow().name
        val issueId = requireNotNull(
            issues.save(
                io.mszymanski.orknux.server.issue.Issue(
                    workspaceId = workspaceId, number = 20, title = "Rebase it", description = "Rebase.", reporter = "alice",
                ),
            ).id,
        )
        val scope = io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        val start = """{ "agent": "$agentName", "prompt": "Rebase #20", "issue": "20", "thinking": "default" }"""

        // Held as running directly: a started one would be picked up by a worker and may end before this looks.
        val running = tasks.save(
            Task(
                workspaceId = workspaceId, title = "#20 Rebase it", prompt = "Rebase", agentId = agentId,
                status = TaskStatus.RUNNING, createdBy = "alice", issueId = issueId, turnsAllowed = 10, secondsAllowed = 600,
            ),
        )

        val again = orknuxTools.run(scope, "orknux_start_task", start)
        assertThat(tasks.findAll().filter { it.issueId == issueId }).hasSize(1)
        assertThat(again).contains(""""alreadyRunning":true""").contains(""""task":${running.id}""").contains("/workspace/$workspaceId/tasks/${running.id}")
        assertThat(again).doesNotContain(""""started":${running.id}""")

        // Once it is over, asking again is a new task: the guard is for what is running, not for the issue for good.
        tasks.save(running.also { it.status = TaskStatus.DONE })
        orknuxTools.run(scope, "orknux_start_task", start)
        assertThat(tasks.findAll().filter { it.issueId == issueId }).hasSize(2)
    }

    /**
     * A prompt with nothing in it, and no agent at all.
     *
     * The second used to mean a bare model - an agent with no tools, no skills,
     * no grants and no instructions, set to a job that is defined by doing - and
     * the refusal it now gets is the schema's rather than the service's, because
     * `agentId` is `ID!` since issue #295. That is where the removal is: a
     * refusal thrown at runtime would still be a task somebody could ask for.
     */
    @Test
    fun `a task needs something to work on and an agent to work on it`() {
        graphQlTester.document(
            """mutation { startTask(input: { workspaceId: $workspaceId, agentId: $agentId, prompt: "   " })
               { id } }""",
        ).execute().errors().expect { it.message?.contains("something to work on") == true }.verify()

        graphQlTester.document(
            """mutation { startTask(input: { workspaceId: $workspaceId, prompt: "Do it" }) { id } }""",
        ).execute().errors().expect { it.message?.contains("agentId") == true }.verify()
    }

    /** The list, and the filter on it. */
    @Test
    fun `tasks are listed newest first and can be narrowed to one state`() {
        val first = parked("One")
        val second = parked("Two")

        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId) { totalElements content { id } } }""",
        ).execute()
            .path("workspaceTasks.totalElements").entity(Int::class.java).isEqualTo(2)
            .path("workspaceTasks.content[*].id").entityList(Long::class.java).containsExactly(second, first)

        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId, status: DONE) { totalElements } }""",
        ).execute().path("workspaceTasks.totalElements").entity(Int::class.java).isEqualTo(0)
    }

    /** Who is doing it: the list narrowed to one agent's tasks, alone and with the state filter. */
    @Test
    fun `tasks can be narrowed to the agent doing them`() {
        val mine = parked("Mine")
        tasks.save(requireNotNull(tasks.findById(mine).orElse(null)).also { it.agentId = agentId })
        val other = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Other worker", type = AgentType.LLM, modelId = modelId)).id,
        )
        val theirs = parked("Theirs")
        tasks.save(requireNotNull(tasks.findById(theirs).orElse(null)).also { it.agentId = other })

        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId, agentId: $agentId) { totalElements content { id } } }""",
        ).execute()
            .path("workspaceTasks.totalElements").entity(Int::class.java).isEqualTo(1)
            .path("workspaceTasks.content[*].id").entityList(Long::class.java).containsExactly(mine)
        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId, agentId: $other, status: WAITING, search: "the") { totalElements } }""",
        ).execute().path("workspaceTasks.totalElements").entity(Int::class.java).isEqualTo(1)
        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId, agentId: $other, status: DONE) { totalElements } }""",
        ).execute().path("workspaceTasks.totalElements").entity(Int::class.java).isEqualTo(0)
    }

    /**
     * What a task has spent, for its page's header: its session's tokens, the
     * cached share and the price - one task and a list of them alike, the list
     * reading every row's session in one go. A session with no priced call
     * says no cost rather than nought.
     */
    @Test
    fun `a task says what its session has spent, alone and in a list`() {
        val priced = parked("Priced")
        val unpriced = parked("Unpriced")
        val session = sessions.findById(requireNotNull(tasks.findById(priced).orElseThrow().sessionId)).orElseThrow()
        session.spentInputTokens = 19_000_000
        session.spentOutputTokens = 383_678
        session.spentCachedInputTokens = 16_299_530
        session.spentCost = java.math.BigDecimal("0.830000")
        sessions.save(session)

        graphQlTester.document(
            """query { task(id: $priced) { sessionId spent { inputTokens outputTokens cachedInputTokens cost partlyUnpriced } } }""",
        ).execute()
            .path("task.sessionId").entity(Long::class.java).isEqualTo(requireNotNull(session.id))
            .path("task.spent.inputTokens").entity(Double::class.java).isEqualTo(19_000_000.0)
            .path("task.spent.outputTokens").entity(Double::class.java).isEqualTo(383_678.0)
            .path("task.spent.cachedInputTokens").entity(Double::class.java).isEqualTo(16_299_530.0)
            .path("task.spent.cost").entity(String::class.java).isEqualTo("0.83")
            .path("task.spent.partlyUnpriced").entity(Boolean::class.java).isEqualTo(false)

        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId) { content { id spent { inputTokens cost } } } }""",
        ).execute()
            .path("workspaceTasks.content[*].id").entityList(Long::class.java).containsExactly(unpriced, priced)
            .path("workspaceTasks.content[0].spent.inputTokens").entity(Double::class.java).isEqualTo(0.0)
            .path("workspaceTasks.content[0].spent.cost").valueIsNull()
            .path("workspaceTasks.content[1].spent.cost").entity(String::class.java).isEqualTo("0.83")
    }

    /**
     * A task mid-turn says so through the API. Issue #42.
     *
     * `turnsSpent` is finished turns, so the list read 0 of 5000 for a task an
     * hour into its first. Beside it now: the rounds of the turn in progress,
     * and when the newest line of its log was written - and neither for a task
     * that is in no turn and has written nothing.
     */
    @Test
    fun `a task mid-turn says its rounds and when its last step was recorded, alone and in a list`() {
        val busy = parked("Busy")
        val idle = parked("Idle")
        val row = tasks.findById(busy).orElseThrow()
        row.status = TaskStatus.RUNNING
        row.waitingUntil = null
        row.turnRounds = 37
        tasks.save(row)
        val sessionId = requireNotNull(row.sessionId)
        recorder.userSaid(sessionId, "alice", "Do the thing")
        recorder.note(sessionId, "A step.")
        val last = requireNotNull(sessions.findById(sessionId).orElseThrow().lastEventAt)
        val newest = events.findAll().filter { it.sessionId == sessionId }.maxBy { requireNotNull(it.id) }
        assertThat(last.toInstant()).isEqualTo(newest.at.toInstant())

        graphQlTester.document(
            """query { task(id: $busy) { turnsSpent turnsAllowed roundsThisTurn lastStepAt } }""",
        ).execute()
            .path("task.turnsSpent").entity(Int::class.java).isEqualTo(0)
            .path("task.turnsAllowed").entity(Int::class.java).isEqualTo(10)
            .path("task.roundsThisTurn").entity(Int::class.java).isEqualTo(37)
            .path("task.lastStepAt").entity(String::class.java)
            .satisfies { assertThat(java.time.OffsetDateTime.parse(it).toInstant()).isEqualTo(last.toInstant()) }

        graphQlTester.document(
            """query { workspaceTasks(workspaceId: $workspaceId) { content { id roundsThisTurn lastStepAt } } }""",
        ).execute()
            .path("workspaceTasks.content[*].id").entityList(Long::class.java).containsExactly(idle, busy)
            .path("workspaceTasks.content[0].roundsThisTurn").valueIsNull()
            .path("workspaceTasks.content[0].lastStepAt").valueIsNull()
            .path("workspaceTasks.content[1].roundsThisTurn").entity(Int::class.java).isEqualTo(37)
            .path("workspaceTasks.content[1].lastStepAt").entity(String::class.java)
            .satisfies { assertThat(java.time.OffsetDateTime.parse(it).toInstant()).isEqualTo(last.toInstant()) }
    }

    /**
     * Approving grants the one thing that was asked for, and says who said yes.
     *
     * The absence of an "approve everything" is the point of the feature, so
     * what is checked is that one grant appeared naming exactly what the request
     * named.
     */
    @Test
    fun `approving grants exactly what was asked and records who granted it`() {
        val taskId = parked("Needs access")
        val requestId = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).id

        graphQlTester.document(
            """mutation { approveTaskRequest(id: $requestId) {
                 status requests { decision decidedBy } grants { capability subject grantedBy } } }""",
        ).execute()
            .path("approveTaskRequest.status").entity(TaskStatus::class.java).isEqualTo(TaskStatus.RUNNING)
            .path("approveTaskRequest.requests[0].decision").entity(String::class.java).isEqualTo("GRANTED")
            .path("approveTaskRequest.requests[0].decidedBy").entity(String::class.java).isEqualTo("alice")
            .path("approveTaskRequest.grants").entityList(Any::class.java).hasSize(1)
            .path("approveTaskRequest.grants[0].capability").entity(String::class.java).isEqualTo("ORKNUX")
            .path("approveTaskRequest.grants[0].grantedBy").entity(String::class.java).isEqualTo("alice")

        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("granted orknux") }
    }

    /**
     * A task that asked for shells before they were removed still reads.
     *
     * The capability is kept as a retired constant for exactly this: a stored
     * value with no constant behind it fails to load, and takes the task page
     * with it.
     */
    @Test
    fun `a request for shells recorded before their removal still reads`() {
        val taskId = parked("Asked for a shell", TaskCapability.SHELLS)

        graphQlTester.document("""query { task(id: $taskId) { requests { capability } } }""")
            .execute()
            .path("task.requests[0].capability").entity(String::class.java).isEqualTo("SHELLS")
    }

    /** Two people pressing the same button: the second is told it has moved on. */
    @Test
    fun `a request that has been decided cannot be decided again`() {
        val taskId = parked("Needs access")
        val requestId = requireNotNull(requests.findFirstByTaskIdAndDecisionIsNullOrderByAskedAtAscIdAsc(taskId)).id

        graphQlTester.document("""mutation { refuseTaskRequest(id: $requestId) { status } }""").execute()
        graphQlTester.document("""mutation { approveTaskRequest(id: $requestId) { status } }""")
            .execute().errors().expect { it.message?.contains("already been decided") == true }.verify()
    }

    /**
     * The door onto #280: saying something to a task nobody stopped.
     *
     * What the surface has to get right is that it is honest about *when* the
     * agent hears it. The message is read at the top of the next turn, so
     * `readAt` is null the moment it is sent - a page drawing it as delivered
     * would be telling somebody their correction had landed when it had not.
     */
    @Test
    fun `a working task can be told something and the page can see it has not been read`() {
        val taskId = parked("Needs access")

        graphQlTester.document(
            """mutation { sendTaskMessage(id: $taskId, said: "  Make it a table.  ")
               { status messages { saidBy body readAt } } }""",
        ).execute()
            .path("sendTaskMessage.status").entity(TaskStatus::class.java).isEqualTo(TaskStatus.WAITING)
            .path("sendTaskMessage.messages[0].saidBy").entity(String::class.java).isEqualTo("alice")
            // Trimmed, so a stray newline from a textarea is not a different message.
            .path("sendTaskMessage.messages[0].body").entity(String::class.java).isEqualTo("Make it a table.")
            .path("sendTaskMessage.messages[0].readAt").valueIsNull()

        // The audit line says a message was given, and not what was in it: the
        // words are in the task's transcript, where somebody reading the account
        // of the work will look for them.
        assertThat(audit.findAll().map { it.message })
            .anyMatch { it.contains("Needs access") && it.contains("given a message") }
    }

    /**
     * An empty message is refused whatever state the task is in, and a task that
     * has ended is set going again rather than refused.
     *
     * The second half used to be the opposite. There was no next turn to read a
     * message on, so writing the row would have been a promise nothing could
     * keep; #312 gave it one - the same task, on the same session, working again
     * - so the refusal went with the reason for it. The empty message did not
     * change: it is a mistyped Enter either way, and accepting it on a task that
     * has ended would reopen the work to say nothing.
     */
    @Test
    fun `an empty message is refused, and one to a task that has ended sets it going again`() {
        val taskId = parked("Needs access")

        graphQlTester.document("""mutation { sendTaskMessage(id: $taskId, said: "   ") { id } }""")
            .execute().errors().expect { it.message?.contains("needs something in it") == true }.verify()

        graphQlTester.document("""mutation { stopTask(id: $taskId) { status } }""")
            .execute().path("stopTask.status").entity(TaskStatus::class.java).isEqualTo(TaskStatus.STOPPED)

        graphQlTester.document("""mutation { sendTaskMessage(id: $taskId, said: "   ") { id } }""")
            .execute().errors().expect { it.message?.contains("needs something in it") == true }.verify()

        graphQlTester.document(
            """mutation { sendTaskMessage(id: $taskId, said: "One more thing.") {
                 status turnsSpent outcome messages { body readAt }
               } }""",
        ).execute()
            .path("sendTaskMessage.status").entity(TaskStatus::class.java).isEqualTo(TaskStatus.RUNNING)
            .path("sendTaskMessage.turnsSpent").entity(Int::class.java).isEqualTo(0)
            .path("sendTaskMessage.outcome").valueIsNull()
            .path("sendTaskMessage.messages[0].body").entity(String::class.java).isEqualTo("One more thing.")
            .path("sendTaskMessage.messages[0].readAt").valueIsNull()
    }

    /**
     * Carried on, a task's clock starts again - its limit is measured with it -
     * and what it had worked is kept beside it: from its first start to its last
     * end is no answer, as the days it lay finished are in there. Issue #147.
     */
    @Test
    fun `a task carried on says how long it worked in all, and how often it was`() {
        val taskId = parked("Needs access").toLong()
        fun end(worked: Long) = tasks.save(tasks.findById(taskId).orElseThrow().also { it.status = TaskStatus.DONE; it.workedSeconds = worked })
        fun carryOn() = graphQlTester.document(
            """mutation { sendTaskMessage(id: $taskId, said: "One more thing.") { workedSeconds workedSecondsInAll timesCarriedOn } }""",
        ).execute().path("sendTaskMessage").entity(Map::class.java).get()

        end(600)
        assertThat(carryOn()).isEqualTo(mapOf("workedSeconds" to 0, "workedSecondsInAll" to 600, "timesCarriedOn" to 1))
        end(120)
        assertThat(carryOn()).isEqualTo(mapOf("workedSeconds" to 0, "workedSecondsInAll" to 720, "timesCarriedOn" to 2))

        // Carried on before this was kept: not known, and not made up from what is left of it.
        end(60).also { it.workedBeforeSeconds = null; tasks.save(it) }
        assertThat(carryOn()).isEqualTo(mapOf("workedSeconds" to 0, "workedSecondsInAll" to null, "timesCarriedOn" to 3))
    }

    /** A running task is stopped deliberately, not as a side effect of tidying up. */
    @Test
    fun `a task is stopped before it can be removed`() {
        val taskId = parked("Needs access")

        graphQlTester.document("""mutation { deleteTask(id: $taskId) }""")
            .execute().errors().expect { it.message?.contains("stop it before deleting") == true }.verify()

        graphQlTester.document("""mutation { stopTask(id: $taskId) { status endedBecause } }""").execute()
            .path("stopTask.status").entity(TaskStatus::class.java).isEqualTo(TaskStatus.STOPPED)
            .path("stopTask.endedBecause").entity(String::class.java).isEqualTo("stopped by alice")

        graphQlTester.document("""mutation { deleteTask(id: $taskId) }""").execute()
            .path("deleteTask").entity(Boolean::class.java).isEqualTo(true)

        // The log goes with it: it is the task's contents rather than something
        // in its own right.
        assertThat(sessions.findAll()).isEmpty()
        assertThat(events.findAll()).isEmpty()
        assertThat(audit.findAll().map { it.message }).contains("Task #$taskId deleted")
    }

    /**
     * The task an issue started is removed, and the issue keeps what it had: its
     * comments, and the comment that linked the task. The link is a path the
     * page answers as removed, not one that fails. Issue #25.
     */
    @Test
    fun `deleting an issue's task leaves the issue and its comments`() {
        val issueId = requireNotNull(
            issues.save(
                io.mszymanski.orknux.server.issue.Issue(
                    workspaceId = workspaceId,
                    number = 7,
                    title = "Crash on save",
                    description = "It crashes.",
                    reporter = "alice",
                ),
            ).id,
        )
        val taskId = requireNotNull(
            tasks.save(
                Task(
                    workspaceId = workspaceId,
                    title = "#7 Crash on save",
                    prompt = "Fix it",
                    agentId = agentId,
                    status = TaskStatus.FAILED,
                    createdBy = "alice",
                    issueId = issueId,
                    turnsAllowed = 10,
                    secondsAllowed = 600,
                ),
            ).id,
        )

        graphQlTester.document("""mutation { deleteTask(id: $taskId) }""").execute()
            .path("deleteTask").entity(Boolean::class.java).isEqualTo(true)

        assertThat(tasks.findById(taskId)).isEmpty()
        val kept = issues.findById(issueId).orElseThrow()
        assertThat(kept.title).isEqualTo("Crash on save")
        assertThat(kept.description).isEqualTo("It crashes.")
        graphQlTester.document("""query { task(id: $taskId) { id } }""").execute()
            .path("task").valueIsNull()
        graphQlTester.document("""query { issueTasks(issueId: $issueId) { id } }""").execute()
            .path("issueTasks").entityList(Long::class.java).hasSize(0)
    }

    /**
     * An agent deletes an ended task through orknux_delete_task - the same
     * service and audit line as the page - and a read-only conversation cannot.
     */
    @Test
    fun `an agent can delete an ended task through its orknux tool, and a read-only one cannot`() {
        val taskId = parked("Gone")
        tasks.findById(taskId).orElseThrow().let {
            it.status = TaskStatus.FAILED
            tasks.save(it)
        }
        val scope = io.mszymanski.orknux.server.mcp.OrknuxScope(workspaceId = workspaceId, mayWrite = true)
        assertThat(orknuxTools.specs(scope).map { it.name }).contains("orknux_delete_task")
        assertThat(orknuxTools.specs(scope.copy(mayWrite = false)).map { it.name }).doesNotContain("orknux_delete_task")

        assertThat(orknuxTools.run(scope.copy(mayWrite = false), "orknux_delete_task", """{ "id": $taskId }"""))
            .contains("may read")
        assertThat(orknuxTools.run(scope, "orknux_delete_task", """{ "id": $taskId }""")).contains("\"deleted\":$taskId")
        assertThat(tasks.findById(taskId)).isEmpty()
        assertThat(audit.findAll().map { it.message }).contains("Task #$taskId deleted")
    }

    /**
     * A task somebody cannot see reads as one that is not there.
     *
     * The same answer `workspace(id)` gives, and for the same reason: "that is
     * not yours" confirms it is somebody's.
     */
    @Test
    @WithMockUser(username = "mallory", roles = ["USERS"])
    fun `a task in a workspace you cannot see is not there`() {
        val taskId = parked("Hidden")
        graphQlTester.document("""query { task(id: $taskId) { id } }""")
            .execute().path("task").valueIsNull()
    }

    /**
     * A task sitting at WAITING with one open request, written straight into the
     * database.
     *
     * Not started through the API, because a started task runs on a thread of
     * its own and would be racing these assertions.
     */
    private fun parked(title: String, capability: TaskCapability = TaskCapability.ORKNUX): Long {
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                title = title,
                prompt = "Do the thing",
                modelId = modelId,
                status = TaskStatus.WAITING,
                createdBy = "alice",
                turnsAllowed = 10,
                secondsAllowed = 600,
                waitingUntil = java.time.OffsetDateTime.now().plusDays(1),
            ),
        )
        val id = requireNotNull(task.id)
        task.sessionId = recorder.open(workspaceId, "task", id.toString())
        tasks.save(task)
        requests.save(
            TaskRequest(
                taskId = id,
                kind = TaskRequestKind.PERMISSION,
                capability = capability,
                asks = "I need to start the build",
            ),
        )
        return id
    }

    /**
     * A provider that can never answer.
     *
     * `.invalid` cannot resolve, by definition, so nothing here reaches the
     * network - the rule every probe test in this suite follows.
     *
     * Written through the repositories rather than the API because the fixture
     * is built under whichever account the test names, and one of them is a
     * person who may not see this workspace at all.
     */
    /**
     * An agent to do the work, since a task can no longer be started without one
     * (issue #295).
     *
     * Written through the repository rather than through `createAgent`, the same
     * way [model] is written. The fixture runs under whichever user the test
     * declares, and one of them is mallory, who cannot see this workspace - so a
     * fixture that went through an access-checked mutation would fail in
     * `reset` before the test it is for had begun.
     */
    private fun agent(): Long = requireNotNull(
        agents.save(
            Agent(workspaceId = workspaceId, name = "Worker", type = AgentType.LLM, modelId = modelId),
        ).id,
    )

    private fun model(): Long {
        val provider = providers.save(
            ModelProvider(workspaceId = workspaceId, name = "Nowhere", endpoint = "http://nowhere.invalid"),
        )
        return requireNotNull(
            models.save(
                LlmModel(providerId = requireNotNull(provider.id), name = "Stub", modelId = "stub"),
            ).id,
        )
    }
}
