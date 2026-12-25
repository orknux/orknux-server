package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.TemporaryFileRepository
import io.mszymanski.orknux.server.llm.TemporaryFiles
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskFinished
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.nio.file.Path
import java.time.OffsetDateTime

/**
 * End-to-end verification for issue #107 against the embedded local box:
 * - remote SHA & fatal-output verification on `git push`
 * - recoverable handover patch persistence before box cleanup
 * - dead/restarted local box session reconciliation in `orkbox_sessions`
 * - structured verification metadata on `task_done`
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskWorkCheckpointTest(
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val taskBoxSessions: TaskBoxSessions,
    @Autowired val temporaryFiles: TemporaryFiles,
    @Autowired val temporaryFileRepo: TemporaryFileRepository,
    @Autowired val tasks: TaskRepository,
    @Autowired val taskTools: TaskTools,
    @Autowired val mapper: ObjectMapper,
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
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "checkpoint-107")).id)
        conversation = recorder.open(workspaceId, "task", "checkpoint-107")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Builder107", type = AgentType.LLM).apply { boxLabels = listOf("local") })
    }

    @AfterEach
    fun clean() {
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        sessions.deleteAll()
        temporaryFileRepo.deleteAll()
        tasks.deleteAll()
        agents.deleteAll()
        workspaces.deleteAll()
    }

    private fun call(name: String, args: Map<String, Any?> = emptyMap()): JsonNode {
        val raw = tools.run(agent, ToolCall(id = "c-${System.nanoTime()}", name = name, arguments = mapper.writeValueAsString(args)), conversation)
        return mapper.readTree(raw)
    }

    private fun openSession(): Long {
        val opened = call(BoxTools.OPEN, mapOf("box" to "local"))
        assertThat(opened.path("session").asLong()).isPositive()
        return opened.path("session").asLong()
    }

    @Test
    fun `git push verifies remote SHA and flags exit-0 auth failure`() {
        val sessionId = openSession()
        val bare = root.resolve("remote.git").toAbsolutePath().toString()
        // Set up a real bare remote and local clone inside the box session.
        val init = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "command" to """
                    git init --bare "$bare" &&
                    git init repo &&
                    cd repo &&
                    git config user.email "test@orknux.invalid" &&
                    git config user.name "Test" &&
                    git checkout -b main &&
                    echo "v1" > file.txt &&
                    git add file.txt &&
                    git commit -m "initial" &&
                    git remote add origin "$bare"
                """.trimIndent(),
            ),
        )
        assertThat(init.path("exitCode").asInt()).isEqualTo(0)

        // 1. Real git push succeeds and is verified against the remote SHA.
        val pushed = call(
            BoxTools.EXEC,
            mapOf("session" to sessionId, "cwd" to "repo", "command" to "git push -u origin main"),
        )
        assertThat(pushed.path("exitCode").asInt()).isEqualTo(0)
        assertThat(pushed.path("pushVerification").path("verified").asBoolean())
            .describedAs("pushed=%s", pushed.toString())
            .isTrue()
        assertThat(pushed.path("pushVerification").path("branch").stringValue()).isEqualTo("main")
        assertThat(pushed.path("pushVerification").path("commit").stringValue()).hasSize(40)
        assertThat(pushed.has("warning")).isFalse()

        // 2. Make a new local commit, then simulate a command containing `git push` that exits 0
        //    with fatal auth output — must NEVER be reported as verified.
        val commit2 = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """echo "v2" >> file.txt && git add file.txt && git commit -m "second"""",
            ),
        )
        assertThat(commit2.path("exitCode").asInt()).isEqualTo(0)

        val fakeAuthFail = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """echo "fatal: Authentication failed for '$bare'" >&2; true # git push origin main""",
            ),
        )
        assertThat(fakeAuthFail.path("exitCode").asInt()).isEqualTo(0)
        assertThat(fakeAuthFail.path("pushVerification").path("verified").asBoolean()).isFalse()
        assertThat(fakeAuthFail.path("warning").stringValue()).contains("Do not treat or report this push as succeeded")

        // 3. Exit 0 without fatal output, yet remote does NOT have local HEAD SHA -> verified=false.
        val silentNoPush = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """true && echo "ok" # git push origin main""",
            ),
        )
        assertThat(silentNoPush.path("exitCode").asInt()).isEqualTo(0)
        assertThat(silentNoPush.path("pushVerification").path("verified").asBoolean()).isFalse()
        assertThat(silentNoPush.path("pushVerification").path("reason").stringValue()).contains("expected commit")
    }

    @Test
    fun `task cleanup persists recoverable handover patch for unpushed and uncommitted work`() {
        val sessionId = openSession()
        val bare = root.resolve("handover-remote.git").toAbsolutePath().toString()
        val setup = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "command" to """
                    git init --bare "$bare" &&
                    git init work &&
                    cd work &&
                    git config user.email "test@orknux.invalid" &&
                    git config user.name "Test" &&
                    git checkout -b fix/demo &&
                    echo "base" > app.txt &&
                    git add app.txt &&
                    git commit -m "base" &&
                    git remote add origin "$bare" &&
                    git push -u origin fix/demo &&
                    echo "unpushed-commit-line" >> app.txt &&
                    git add app.txt &&
                    git commit -m "unpushed work" &&
                    echo "uncommitted-dirty-line" >> app.txt
                """.trimIndent(),
            ),
        )
        assertThat(setup.path("exitCode").asInt()).isEqualTo(0)

        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(agent.id),
                title = "Checkpoint handover test",
                prompt = "Test handover",
                createdBy = "alice",
                sessionId = conversation,
                turnsAllowed = 10,
                secondsAllowed = 60,
            ),
        )

        val note = taskBoxSessions.ended(task)
        assertThat(note).isNotNull()
        assertThat(note).contains("fix/demo@")
        assertThat(note).contains("handover artifact ${TemporaryFiles.KEY_PREFIX}")

        val kept = temporaryFileRepo.liveIn(conversation, OffsetDateTime.now().minusSeconds(1))
        assertThat(kept).hasSize(1)
        val file = kept.single()
        assertThat(file.filename).isEqualTo("task-${task.id}-box-$sessionId-handover.patch")
        val content = temporaryFiles.content(file).open().use { it.readBytes().toString(Charsets.UTF_8) }
        assertThat(content).contains("unpushed-commit-line")
        assertThat(content).contains("uncommitted-dirty-line")
        assertThat(content).contains("branch=fix/demo")
    }

    @Test
    fun `orkbox_sessions reconciles dead local box sessions from before restart`() {
        // Ensure local box is running so runningSince() is populated.
        val liveSessionId = openSession()

        // Insert a stale open local session created well before the current local box started.
        val stale = sessions.save(
            BoxSession(
                workspaceId = workspaceId,
                llmSessionId = conversation,
                agentId = requireNotNull(agent.id),
                agentName = agent.name,
                boxKind = BoxKind.LOCAL,
                boxName = "local",
                remoteSessionId = "gone-before-restart",
                status = "ready",
                createdAt = OffsetDateTime.now().minusHours(2),
                lastUsedAt = OffsetDateTime.now().minusHours(2),
            ),
        )

        val listed = call(BoxTools.SESSIONS, mapOf("include_closed" to false))
        val sessionsNode = listed.path("sessions")
        val ids = (0 until sessionsNode.size()).map { sessionsNode[it].path("session").asLong() }
        assertThat(ids).contains(liveSessionId)
        assertThat(ids).doesNotContain(requireNotNull(stale.id))

        val reloaded = sessions.findById(requireNotNull(stale.id)).orElseThrow()
        assertThat(reloaded.status).isEqualTo("stopped")
        assertThat(reloaded.closedAt).isNotNull()
    }

    @Test
    fun `task_done records structured verification metadata in summary`() {
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(agent.id),
                title = "Verify metadata",
                prompt = "Ship fix",
                createdBy = "alice",
                sessionId = conversation,
                turnsAllowed = 10,
                secondsAllowed = 60,
            ),
        )
        val shed = taskTools.shed(task)
        val args = mapper.writeValueAsString(
            mapOf(
                "summary" to "Fixed push verification.",
                "delivered" to mapOf("kind" to "pr", "urls" to listOf("https://github.com/orknux/orknux-server/pull/73")),
                "verification" to mapOf(
                    "branch" to "fix/task-work-checkpoint-107",
                    "commit" to "abc1234",
                    "pr" to "https://github.com/orknux/orknux-server/pull/73",
                    "target_release" to "next",
                    "ci_result" to "green",
                ),
            ),
        )
        assertThatThrownBy {
            shed.run(ToolCall(id = "done-1", name = TaskTools.DONE, arguments = args))
        }.isInstanceOf(TaskFinished::class.java)
            .satisfies({ thrown ->
                val finished = thrown as TaskFinished
                assertThat(finished.summary).contains("Fixed push verification.")
                assertThat(finished.summary).contains("Verification: branch=fix/task-work-checkpoint-107, commit=abc1234, pr=https://github.com/orknux/orknux-server/pull/73, target_release=next, ci_result=green")
            })
    }
}
