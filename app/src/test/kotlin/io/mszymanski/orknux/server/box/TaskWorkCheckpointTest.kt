package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.TemporaryFileRepository
import io.mszymanski.orknux.server.llm.TemporaryFiles
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskFinished
import io.mszymanski.orknux.server.task.TaskLoop
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskShutdown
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
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end verification for issue #107 against the embedded local box:
 * - remote SHA & fatal-output verification on `git push` (including two-remote refspecs)
 * - complete lossless git-bundle handover persistence (commits, untracked, binary, oversized guard)
 * - live mid-task checkpointing and post-restart recovery without duplicate side effects
 * - dead/restarted local box session reconciliation in `orkbox_sessions`
 * - structured verification metadata on `task_done`
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TaskWorkCheckpointTest(
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val boxes: Boxes,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessionRows: LlmSessionRepository,
    @Autowired val sessionEvents: LlmSessionEventRepository,
    @Autowired val taskBoxSessions: TaskBoxSessions,
    @Autowired val taskLoop: TaskLoop,
    @Autowired val taskShutdown: TaskShutdown,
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
    fun `git push verifies explicit remote and refspec and flags exit-0 auth failure`() {
        val sessionId = openSession()
        val originBare = root.resolve("origin.git").toAbsolutePath().toString()
        val forkBare = root.resolve("fork.git").toAbsolutePath().toString()
        val init = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "command" to """
                    git init --bare "$originBare" &&
                    git init --bare "$forkBare" &&
                    git init repo &&
                    cd repo &&
                    git config user.email "test@orknux.invalid" &&
                    git config user.name "Test" &&
                    git checkout -b main &&
                    echo "v1" > file.txt &&
                    git add file.txt &&
                    git commit -m "initial" &&
                    git remote add origin "$originBare" &&
                    git remote add fork "$forkBare"
                """.trimIndent(),
            ),
        )
        assertThat(init.path("exitCode").asInt()).isEqualTo(0)

        // 1. Real git push to origin/main succeeds and is verified against origin's SHA.
        val pushed = call(
            BoxTools.EXEC,
            mapOf("session" to sessionId, "cwd" to "repo", "command" to "git push -u origin main"),
        )
        assertThat(pushed.path("exitCode").asInt()).isEqualTo(0)
        assertThat(pushed.path("pushVerification").path("verified").asBoolean())
            .describedAs("pushed=%s", pushed.toString())
            .isTrue()
        assertThat(pushed.path("pushVerification").path("remote").stringValue()).isEqualTo("origin")
        assertThat(pushed.path("pushVerification").path("ref").stringValue()).isEqualTo("refs/heads/main")
        assertThat(pushed.path("pushVerification").path("commit").stringValue()).hasSize(40)
        assertThat(pushed.has("warning")).isFalse()

        // 2. Two-remote regression: origin/main already matches HEAD, but fork/review does NOT.
        //    A silent failed `git push fork HEAD:review` (exiting 0) must NOT falsely confirm against origin/main.
        val silentForkFail = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """true # git push fork HEAD:review""",
            ),
        )
        assertThat(silentForkFail.path("exitCode").asInt()).isEqualTo(0)
        assertThat(silentForkFail.path("pushVerification").path("verified").asBoolean()).isFalse()
        assertThat(silentForkFail.path("pushVerification").path("remote").stringValue()).isEqualTo("fork")
        assertThat(silentForkFail.path("pushVerification").path("ref").stringValue()).isEqualTo("refs/heads/review")
        assertThat(silentForkFail.path("warning").stringValue()).contains("Do not treat or report this push as succeeded")

        // 3. Real `git push fork HEAD:review` verifies against fork refs/heads/review.
        val realForkPush = call(
            BoxTools.EXEC,
            mapOf("session" to sessionId, "cwd" to "repo", "command" to "git push fork HEAD:review"),
        )
        assertThat(realForkPush.path("exitCode").asInt()).isEqualTo(0)
        assertThat(realForkPush.path("pushVerification").path("verified").asBoolean())
            .describedAs("realForkPush=%s", realForkPush.toString())
            .isTrue()
        assertThat(realForkPush.path("pushVerification").path("remote").stringValue()).isEqualTo("fork")
        assertThat(realForkPush.path("pushVerification").path("ref").stringValue()).isEqualTo("refs/heads/review")

        // 4. Separate push URL regression: origin fetch URL already has HEAD, but origin push URL does NOT.
        val pushOnlyBare = root.resolve("origin-push-only.git").toAbsolutePath().toString()
        val setPushUrl = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """git init --bare "$pushOnlyBare" && git remote set-url --push origin "$pushOnlyBare"""",
            ),
        )
        assertThat(setPushUrl.path("exitCode").asInt()).isEqualTo(0)

        val silentPushUrlFail = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """true # git push origin main""",
            ),
        )
        assertThat(silentPushUrlFail.path("exitCode").asInt()).isEqualTo(0)
        assertThat(silentPushUrlFail.path("pushVerification").path("verified").asBoolean())
            .describedAs("silentPushUrlFail=%s", silentPushUrlFail.toString())
            .isFalse()

        val realPushUrlOk = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to "git push origin main",
            ),
        )
        assertThat(realPushUrlOk.path("exitCode").asInt()).isEqualTo(0)
        assertThat(realPushUrlOk.path("pushVerification").path("verified").asBoolean())
            .describedAs("realPushUrlOk=%s", realPushUrlOk.toString())
            .isTrue()

        // 5. Simulated exit-0 command with fatal auth output is never verified.
        val fakeAuthFail = call(
            BoxTools.EXEC,
            mapOf(
                "session" to sessionId,
                "cwd" to "repo",
                "command" to """echo "fatal: Authentication failed for '$originBare'" >&2; true # git push origin main""",
            ),
        )
        assertThat(fakeAuthFail.path("exitCode").asInt()).isEqualTo(0)
        assertThat(fakeAuthFail.path("pushVerification").path("verified").asBoolean()).isFalse()
        assertThat(fakeAuthFail.path("warning").stringValue()).contains("Do not treat or report this push as succeeded")
    }

    @Test
    fun `handover bundle restores commits, untracked and binary files into fresh clone, and rejects oversized archives`() {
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
                    printf 'untracked-secret-payload\n' > untracked.txt &&
                    printf '\211PNG\r\n\032\n\000\001\002\377binary' > blob.bin &&
                    git rev-parse HEAD
                """.trimIndent(),
            ),
        )
        assertThat(setup.path("exitCode").asInt()).isEqualTo(0)
        val expectedCommit = setup.path("stdout").stringValue().trim().lines().last().trim()
        assertThat(expectedCommit).hasSize(40)

        // Verify oversized guard: when archive exceeds limit, captureHandover returns null (never claims recoverable).
        val row = sessions.findById(sessionId).orElseThrow()
        val client = boxes.client(requireNotNull(boxes.byId(row.boxRef)))
        val oversized = taskBoxSessions.captureHandover(
            taskId = 999L,
            workspaceId = workspaceId,
            conversation = conversation,
            client = client,
            row = row,
            targets = listOf(TaskBoxSessions.Clone("work", "fix/demo", 2, 1, expectedCommit)),
            replaceExisting = false,
            maxBytesOverride = 32L,
        )
        assertThat(oversized).isNull()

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
        assertThat(note).contains("work on branch fix/demo:")
        assertThat(note).contains("commit ${expectedCommit.take(8)}")
        assertThat(note).contains("handover artifact ${TemporaryFiles.KEY_PREFIX}")

        val kept = temporaryFileRepo.liveIn(conversation, OffsetDateTime.now().minusSeconds(1))
        assertThat(kept).hasSize(1)
        val file = kept.single()
        assertThat(file.filename).isEqualTo("task-${task.id}-box-$sessionId-handover.tar.gz")

        // Failed replacement must NOT destroy the existing recoverable checkpoint.
        val failedReplacement = taskBoxSessions.captureHandover(
            taskId = task.id,
            workspaceId = workspaceId,
            conversation = conversation,
            client = client,
            row = row,
            targets = listOf(TaskBoxSessions.Clone("work", "fix/demo", 2, 1, expectedCommit)),
            replaceExisting = true,
            maxBytesOverride = 32L,
        )
        assertThat(failedReplacement).isNull()
        val stillKept = temporaryFileRepo.liveIn(conversation, OffsetDateTime.now().minusSeconds(1))
        assertThat(stillKept).hasSize(1)
        assertThat(stillKept.single().id).isEqualTo(file.id)

        val archiveBytes = temporaryFiles.content(file).open().use { it.readBytes() }

        // Unpack the archive and restore into a brand-new clone, verifying commit SHA, untracked file, and binary bytes.
        val unpackDir = Files.createTempDirectory(root, "unpacked-")
        val tarFile = unpackDir.resolve("handover.tar.gz")
        Files.write(tarFile, archiveBytes)
        val tarProc = ProcessBuilder("tar", "-xzf", tarFile.toString(), "-C", unpackDir.toString()).redirectErrorStream(true).start()
        assertThat(tarProc.waitFor()).isEqualTo(0)

        val manifest = Files.readString(unpackDir.resolve("manifest.txt"))
        assertThat(manifest).contains("clone=work")
        assertThat(manifest).contains("head=$expectedCommit")

        val bundleFile = unpackDir.resolve("1-work.bundle")
        assertThat(Files.exists(bundleFile)).isTrue()

        val restoredRepo = unpackDir.resolve("fresh-clone")
        val cloneProc = ProcessBuilder("git", "clone", bundleFile.toString(), restoredRepo.toString()).redirectErrorStream(true).start()
        assertThat(cloneProc.waitFor()).isEqualTo(0)

        val headProc = ProcessBuilder("git", "-C", restoredRepo.toString(), "rev-parse", "HEAD").redirectErrorStream(true).start()
        assertThat(headProc.waitFor()).isEqualTo(0)
        assertThat(headProc.inputStream.bufferedReader().readText().trim()).isEqualTo(expectedCommit)

        // Fetch and checkout the worktree snapshot ref to recover untracked + binary files byte-for-byte.
        val fetchProc = ProcessBuilder("git", "-C", restoredRepo.toString(), "fetch", bundleFile.toString(), "refs/orknux-handover/worktree:refs/heads/recovered-worktree")
            .redirectErrorStream(true).start()
        assertThat(fetchProc.waitFor()).isEqualTo(0)
        val coProc = ProcessBuilder("git", "-C", restoredRepo.toString(), "checkout", "recovered-worktree").redirectErrorStream(true).start()
        assertThat(coProc.waitFor()).isEqualTo(0)

        assertThat(Files.readString(restoredRepo.resolve("untracked.txt"))).isEqualTo("untracked-secret-payload\n")
        val expectedBinary = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte(), 0x1a, '\n'.code.toByte(), 0x00, 0x01, 0x02, 0xff.toByte()) + "binary".toByteArray()
        assertThat(Files.readAllBytes(restoredRepo.resolve("blob.bin"))).isEqualTo(expectedBinary)
    }

    @Test
    fun `mid-task restart reconciles dead session, recovers same commit from live checkpoint, and resumes once without duplicate side effects`() {
        val oldSessionId = openSession()
        val bare = root.resolve("restart-remote.git").toAbsolutePath().toString()
        // 1. Live task commits work AND leaves modified, untracked, and binary files in the working tree
        //    -> live checkpoint captures both commit SHA and worktree snapshot.
        val committed = call(
            BoxTools.EXEC,
            mapOf(
                "session" to oldSessionId,
                "command" to """
                    git init --bare "$bare" &&
                    git init app &&
                    cd app &&
                    git config user.email "test@orknux.invalid" &&
                    git config user.name "Test" &&
                    git checkout -b fix/restart &&
                    echo "checkpointed-work" > work.txt &&
                    echo "remove-me" > obsolete.txt &&
                    git add work.txt obsolete.txt &&
                    git commit -m "mid-task commit" &&
                    git remote add origin "$bare" &&
                    rm obsolete.txt &&
                    echo "uncommitted-edit" >> work.txt &&
                    printf 'untracked-note\n' > extra.txt &&
                    printf '\211PNG\r\n\032\n\000\001\002\377bin' > pic.bin &&
                    git rev-parse HEAD
                """.trimIndent(),
            ),
        )
        assertThat(committed.path("exitCode").asInt()).isEqualTo(0)
        val expectedSha = committed.path("stdout").stringValue().trim().lines().last().trim()
        assertThat(expectedSha).hasSize(40)
        val checkpointKey = committed.path("checkpoint").path("key").stringValue()
        assertThat(checkpointKey).startsWith(TemporaryFiles.KEY_PREFIX)

        // 2. Simulate server/box restart: restart LocalBox, age old session row and llm_session.lastEventAt
        //    before shutdown.startedAt, then invoke production TaskLoop.restarted(task) twice.
        val task = tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(agent.id),
                title = "Restart recovery test",
                prompt = "Recover cleanly",
                createdBy = "alice",
                sessionId = conversation,
                turnsAllowed = 10,
                secondsAllowed = 60,
            ),
        )
        local.refresh()
        val oldRow = sessions.findById(oldSessionId).orElseThrow()
        val dead = sessions.save(
            BoxSession(
                id = oldRow.id,
                workspaceId = oldRow.workspaceId,
                llmSessionId = oldRow.llmSessionId,
                agentId = oldRow.agentId,
                agentName = oldRow.agentName,
                boxKind = BoxKind.LOCAL,
                boxName = oldRow.boxName,
                remoteSessionId = oldRow.remoteSessionId,
                status = "ready",
                createdAt = OffsetDateTime.now().minusHours(2),
                lastUsedAt = OffsetDateTime.now().minusHours(2),
            ),
        )
        val llmRow = sessionRows.findById(conversation).orElseThrow()
        llmRow.lastEventAt = taskShutdown.startedAt.minusMinutes(5)
        sessionRows.save(llmRow)

        // Production restart hook runs twice (simulating duplicate delivery/resume) -> must record once and reconcile dead box.
        taskLoop.restarted(task)
        taskLoop.restarted(task)
        val restartNotices = sessionEvents.findAll()
            .filter { it.sessionId == conversation && it.content.orEmpty().contains(checkpointKey) }
        assertThat(restartNotices).hasSize(1)
        val reloadedDead = sessions.findById(requireNotNull(dead.id)).orElseThrow()
        assertThat(reloadedDead.status).isEqualTo("stopped")
        assertThat(reloadedDead.closedAt).isNotNull()

        // 3a. Verify a failed restore (target directory `app` already exists) returns null and leaves the
        //     checkpoint retryable for the next production orkbox_open.
        val localBox = requireNotNull(boxes.byId(dead.boxRef))
        val rawClient = boxes.client(localBox)
        val collidingRemote = rawClient.create(io.mszymanski.orknux.orkbox.model.CreateSessionRequest())
        val collidingRow = sessions.save(
            BoxSession(
                workspaceId = workspaceId,
                llmSessionId = conversation,
                agentId = requireNotNull(agent.id),
                agentName = agent.name,
                boxKind = BoxKind.LOCAL,
                boxName = "local",
                remoteSessionId = collidingRemote.id,
                status = collidingRemote.status,
            ),
        )
        rawClient.write(collidingRemote.id, "app/blocker.txt", "collision".toByteArray(), null)
        val failedRestore = taskBoxSessions.restoreLatestCheckpointOnRestart(conversation, rawClient, collidingRow)
        assertThat(failedRestore).isNull()

        // 3b. Production orkbox_open retries and automatically restores the checkpoint ONCE, preserving
        //     both HEAD and all modified, untracked, and binary working-tree files.
        val reopened = call(BoxTools.OPEN, mapOf("box" to "local"))
        val resumedSessionId = reopened.path("session").asLong()
        assertThat(resumedSessionId).isPositive()
        assertThat(reopened.path("restoredCheckpoint").path("key").stringValue()).isEqualTo(checkpointKey)
        assertThat(reopened.path("restoredCheckpoint").path("commits").path("app").stringValue()).isEqualTo(expectedSha)

        val verifyRestored = call(
            BoxTools.EXEC,
            mapOf(
                "session" to resumedSessionId,
                "cwd" to "app",
                "command" to """
                    printf 'HEAD=%s\n' "$(git rev-parse HEAD)"
                    printf 'WORK=%s\n' "$(tr '\n' '|' < work.txt)"
                    printf 'EXTRA=%s\n' "$(cat extra.txt)"
                    printf 'OBSOLETE_EXISTS=%s\n' "$([ -e obsolete.txt ] && echo yes || echo no)"
                    printf 'BIN_HEX=%s\n' "$(od -An -tx1 -v pic.bin | tr -d ' \n')"
                """.trimIndent(),
            ),
        )
        assertThat(verifyRestored.path("exitCode").asInt()).isEqualTo(0)
        val out = verifyRestored.path("stdout").stringValue()
        assertThat(out).contains("HEAD=$expectedSha")
        assertThat(out).contains("WORK=checkpointed-work|uncommitted-edit|")
        assertThat(out).contains("EXTRA=untracked-note")
        assertThat(out).contains("OBSOLETE_EXISTS=no")
        assertThat(out).contains("BIN_HEX=89504e470d0a1a0a000102ff62696e")

        // Committing in the still-live resumed box creates a new live checkpoint whose source session is open;
        // opening a second box must NOT restore that live session's checkpoint (nor re-restore the dead one).
        val liveCommit = call(
            BoxTools.EXEC,
            mapOf(
                "session" to resumedSessionId,
                "cwd" to "app",
                "command" to """echo "after-resume" >> work.txt && git add work.txt && git -c user.name=Test -c user.email=test@orknux.invalid commit -m "post-resume"""",
            ),
        )
        assertThat(liveCommit.path("exitCode").asInt()).isEqualTo(0)
        assertThat(liveCommit.path("checkpoint").path("key").stringValue()).startsWith(TemporaryFiles.KEY_PREFIX)

        val secondOpen = call(BoxTools.OPEN, mapOf("box" to "local"))
        assertThat(secondOpen.has("restoredCheckpoint")).isFalse()

        // orkbox_sessions must not list the reconciled dead session.
        val listed = call(BoxTools.SESSIONS, mapOf("include_closed" to false))
        val sessionsNode = listed.path("sessions")
        val activeIds = (0 until sessionsNode.size()).map { sessionsNode[it].path("session").asLong() }
        assertThat(activeIds).contains(resumedSessionId)
        assertThat(activeIds).doesNotContain(requireNotNull(dead.id))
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
