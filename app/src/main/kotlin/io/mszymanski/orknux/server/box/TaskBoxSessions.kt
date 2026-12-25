package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.orkbox.model.ExecuteRequest
import io.mszymanski.orknux.orkbox.model.SessionDto
import io.mszymanski.orknux.orkbox.model.UpdateSessionRequest
import io.mszymanski.orknux.server.llm.SessionFamily
import io.mszymanski.orknux.server.llm.TemporaryFiles
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Closes the box sessions a task leaves behind when it ends. Issue #43.
 *
 * A session stayed open until its agent closed it or the box idled it out, and
 * an agent that has called `task_done`, run out of turns or been stopped closes
 * nothing. On a box that counts every open session those were places held by
 * work that was over, and the next task was told the box was full. So the end
 * of a task is the end of its sessions - its own and those the agents it asked
 * opened for it, which is the conversation's family.
 *
 * **Whether the work was pushed is looked at first, and said.** One command in
 * the session asks git, for the workspace root and each clone a directory
 * down, how many files are changed and how many commits no remote has. The
 * answer goes into the task's last line, which is where a person reading a
 * finished task finds out whether what it built is anywhere but the box.
 *
 * **Work that was not pushed is given time, not thrown away.** A session
 * holding any - or one that could not be looked at, which is not the same as
 * clean - is not stopped on the spot: its lifetime is cut to
 * [Tunable.BOX_UNPUSHED_KEPT_SECONDS] from now and the box stops it then, so
 * somebody told "the commit is in box session 43" can still fetch it. A
 * session that already ends sooner is left as it is - this never extends one.
 * At 0 it is closed with the task and the line says the work went with it.
 *
 * Never throws and holds no transaction: it talks to a box, which can take
 * seconds, and a task that has ended has ended whatever its box says.
 */
@Service
class TaskBoxSessions(
    private val sessions: BoxSessionRepository,
    private val boxes: Boxes,
    private val family: SessionFamily,
    private val sessionLog: BoxSessionLog,
    private val exposed: ExposedPorts,
    private val history: BoxEditHistory,
    private val holders: BoxHolders,
    private val tuning: Tuning,
    private val audit: WorkspaceAuditRecorder,
    private val temporaryFiles: TemporaryFiles,
    private val local: LocalBox,
) {

    /** Tracks checkpoints already automatically restored into a resumed conversation so recovery happens once. */
    private val restoredOnce = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Closes, or sets to expire, every session [task]'s conversation still
     * holds, and answers what to say about it in the task's log - null where
     * it held none.
     */
    fun ended(task: Task): String? {
        val conversation = task.sessionId ?: return null
        return try {
            val held = sessions.findByLlmSessionIdInOrderByCreatedAtDescIdDesc(family.of(conversation))
                .filter { it.closedAt == null && it.open }
                .sortedBy { it.id }
            val said = held.mapNotNull { row ->
                try {
                    settle(task, row)
                } catch (failed: Exception) {
                    log.warn("Box session {} of task {} could not be closed", row.id, task.id, failed)
                    "Box session ${row.id} on ${row.boxName} could not be closed (${failed.message ?: failed.javaClass.simpleName}); " +
                        "its box stops it when it expires or sits idle."
                }
            }
            said.joinToString(" ").ifEmpty { null }
        } catch (failed: Exception) {
            log.warn("The box sessions of task {} could not be looked for", task.id, failed)
            null
        }
    }

    /** One session: gone already, closed, or left to expire. Null where there is nothing worth a sentence. */
    private fun settle(task: Task, row: BoxSession): String? {
        val name = "Box session ${row.id} on ${row.boxName}"
        val client = boxes.byId(row.boxRef)?.let(boxes::clientIfRunning)
        val live = client?.let {
            try {
                it.session(row.remoteSessionId)
            } catch (failed: BoxCallException) {
                if (failed.code != BoxSessionGone.NOT_FOUND) throw failed
                null
            }
        }
        if (client == null || live == null || live.status !in OPEN_STATUSES) {
            // The box is gone, was restarted, or had stopped it itself: put the record right,
            // and surface any live checkpoint already persisted on the task's session.
            closed(row, live?.status ?: "stopped")
            val existing = existingCheckpoint(task.sessionId, row.id)
            return existing?.let {
                "$name was already stopped before task end; last live handover checkpoint is preserved as ${it.key} (${it.filename}, ${it.size} bytes)."
            }
        }
        val work = look(client, row)
        val handover = if (!work.pushed && work.behind.isNotEmpty()) {
            captureHandover(task.id, task.workspaceId, task.sessionId, client, row, work.behind, replaceExisting = true)
        } else {
            null
        }
        val grace = Duration.ofSeconds(tuning[Tunable.BOX_UNPUSHED_KEPT_SECONDS].toLong())
        if (work.pushed || grace.isZero) {
            sessionLog.recordQuietly(row, client)
            val stopped = client.stop(row.remoteSessionId)
            closed(row, stopped.status)
            sessionLog.recordQuietly(row, client)
            audit.recordAutomated(
                task.workspaceId,
                WorkspaceAuditCategory.AGENT,
                "Box session ${row.id} on ${row.boxName} closed when task #${task.id} ended" +
                    (if (work.pushed) "" else ", with work that was not pushed"),
                TASK,
            )
            return when {
                work.pushed -> "$name was closed: ${work.said}."
                handover != null -> "$name was closed and ${work.said}; saved recoverable ${handover.described}."
                else -> "$name was closed and ${work.said} - that work is gone. No complete handover artifact could be saved."
            }
        }
        val savedNote = handover?.let { " Saved recoverable ${it.described}." } ?: " Warning: no complete handover artifact could be saved."
        return "$name ${kept(client, row, live, grace)}: ${work.said}.$savedNote Fetch or push that work before then."
    }

    /**
     * Persists a validated handover bundle while [row] is still live (e.g. after
     * `git commit` or a failed `git push`), so a mid-task server/box restart can
     * recover the exact commit and working tree (issue #107).
     */
    fun checkpointLive(row: BoxSession, client: BoxClient): HandoverCheckpoint? {
        val work = look(client, row)
        if (work.clones.isEmpty()) return null
        val targets = work.behind.ifEmpty { work.clones }
        return captureHandover(null, row.workspaceId, row.llmSessionId, client, row, targets, replaceExisting = true)
    }

    /**
     * Imports a previously persisted handover checkpoint archive ([key]) into
     * [targetDir] inside [row] so a resumed task can recover the exact commit
     * and working tree from its git bundle.
     */
    fun restoreCheckpoint(conversation: Long, key: String, client: BoxClient, row: BoxSession, targetDir: String = ".orknux-restored"): Boolean {
        val id = TemporaryFiles.idOf(key) ?: return false
        val file = temporaryFiles.live(id)?.takeIf { it.sessionId == conversation } ?: return false
        val bytes = temporaryFiles.content(file).open().use { it.readBytes() }
        if (bytes.isEmpty()) return false
        client.importArchive(row.remoteSessionId, targetDir, bytes)
        return true
    }

    /**
     * Reconciles any open local box sessions belonging to [conversation] that were
     * created before the current [LocalBox] process started (server restart).
     */
    fun reconcileDeadLocal(conversation: Long): Int {
        val since = local.runningSince()?.truncatedTo(java.time.temporal.ChronoUnit.SECONDS) ?: return 0
        val stale = sessions.findByLlmSessionIdInOrderByCreatedAtDescIdDesc(family.of(conversation))
            .filter { it.open && it.boxKind == BoxKind.LOCAL && since.isAfter(it.createdAt) }
        stale.forEach { closed(it, "stopped") }
        return stale.size
    }

    /** Returns the most recent live handover checkpoint persisted on [conversation], if any. */
    fun latestCheckpoint(conversation: Long?): HandoverCheckpoint? {
        if (conversation == null) return null
        val file = temporaryFiles.held(conversation)
            .filter { it.filename.endsWith("-handover.tar.gz") }
            .maxByOrNull { it.createdAt }
            ?: return null
        val id = file.id ?: return null
        return HandoverCheckpoint(
            key = "${TemporaryFiles.KEY_PREFIX}$id",
            filename = file.filename,
            size = file.size,
            commits = emptyMap(),
        )
    }

    /**
     * Production restart-recovery hook called by `orkbox_open`: when [conversation]
     * has a stopped prior box session and a live handover checkpoint that has not yet
     * been restored for this conversation, imports the archive into [row], clones
     * each bundle into its original directory, and records the checkpoint as restored
     * so repeated opens/resumes do not duplicate recovery.
     */
    fun restoreLatestCheckpointOnRestart(conversation: Long, client: BoxClient, row: BoxSession): RestoredCheckpoint? {
        reconcileDeadLocal(conversation)
        val stoppedIds = sessions.findByLlmSessionIdInOrderByCreatedAtDescIdDesc(family.of(conversation))
            .filter { it.id != row.id && !it.open }
            .mapNotNull { it.id }
            .toSet()
        if (stoppedIds.isEmpty()) return null
        val checkpoint = temporaryFiles.held(conversation)
            .filter { file ->
                val sourceBoxId = CHECKPOINT_BOX_ID.find(file.filename)?.groupValues?.get(1)?.toLongOrNull()
                sourceBoxId != null && sourceBoxId in stoppedIds
            }
            .maxByOrNull { it.createdAt }
            ?.let { file ->
                val id = file.id ?: return@let null
                HandoverCheckpoint(
                    key = "${TemporaryFiles.KEY_PREFIX}$id",
                    filename = file.filename,
                    size = file.size,
                    commits = emptyMap(),
                )
            }
            ?: return null
        val dedupKey = "$conversation:${checkpoint.key}"
        val rowId = row.id ?: 0L
        if (restoredOnce.putIfAbsent(dedupKey, rowId) != null) return null
        val ok = try {
            if (!restoreCheckpoint(conversation, checkpoint.key, client, row, ".orknux-restored")) {
                restoredOnce.remove(dedupKey, rowId)
                return null
            }
            val unpack = client.execute(
                row.remoteSessionId,
                ExecuteRequest(
                    argv = listOf("sh", "-c", RESTORE_BUNDLE_SCRIPT),
                    timeoutSeconds = LOOK_SECONDS,
                    wait = true,
                    waitSeconds = LOOK_SECONDS,
                    maxOutputBytes = LOOK_BYTES,
                ),
            )
            val lines = unpack.stdout.orEmpty().lines().map { it.trim() }
            if (unpack.exitCode != 0 || RESTORE_END !in lines) {
                log.warn("Automatic checkpoint restore failed in box session {} (exit={}): {}", row.id, unpack.exitCode, unpack.stderr.orEmpty().take(300))
                restoredOnce.remove(dedupKey, rowId)
                return null
            }
            val restoredCommits = lines.filter { it.startsWith("$RESTORE_MARK\t") }
                .map { it.split('\t') }
                .filter { it.size >= 3 }
                .associate { it[1] to it[2] }
            RestoredCheckpoint(
                key = checkpoint.key,
                filename = checkpoint.filename,
                commits = restoredCommits,
            )
        } catch (failed: Exception) {
            restoredOnce.remove(dedupKey, rowId)
            log.warn("Could not restore checkpoint {} into box session {}", checkpoint.key, row.id, failed)
            null
        }
        return ok
    }

    /** Returns the most recent live checkpoint persisted for [boxSessionId] on [conversation], if any. */
    fun existingCheckpoint(conversation: Long?, boxSessionId: Long?): HandoverCheckpoint? {
        if (conversation == null || boxSessionId == null) return null
        val suffix = "-box-$boxSessionId-handover.tar.gz"
        val file = temporaryFiles.held(conversation)
            .filter { it.filename.endsWith(suffix) }
            .maxByOrNull { it.createdAt }
            ?: return null
        val id = file.id ?: return null
        return HandoverCheckpoint(
            key = "${TemporaryFiles.KEY_PREFIX}$id",
            filename = file.filename,
            size = file.size,
            commits = emptyMap(),
        )
    }

    /**
     * Cuts the session's lifetime to [grace] where it would otherwise last
     * longer, and answers until when it is kept. A box that would not take the
     * change leaves the session as it was, and the sentence says its own end.
     */
    private fun kept(client: BoxClient, row: BoxSession, live: SessionDto, grace: Duration): String {
        val until = Instant.now().plus(grace)
        val expires = runCatching { Instant.parse(live.expiresAt) }.getOrNull()
        val ends = if (expires == null || expires.isAfter(until)) {
            try {
                client.update(row.remoteSessionId, UpdateSessionRequest(ttlSeconds = grace.toSeconds()))
                until
            } catch (failed: BoxCallException) {
                log.debug("Box session {} could not be set to expire: {} {}", row.id, failed.code, failed.message)
                expires
            }
        } else {
            expires
        }
        return "is kept until " + (ends?.let { CLOCK.format(it.atOffset(ZoneOffset.UTC)) + " UTC" } ?: "its box stops it") +
            " at the latest, sooner if it sits idle"
    }

    private fun closed(row: BoxSession, status: String) {
        row.status = status
        if (row.closedAt == null) row.closedAt = OffsetDateTime.now()
        sessions.save(row)
        exposed.closed(row)
        history.forget(row)
        holders.forget(row)
    }

    /** What git says of the session's clones; anything but a clear answer is work that may not be pushed. */
    private fun look(client: BoxClient, row: BoxSession): Work {
        val ran = try {
            client.execute(
                row.remoteSessionId,
                ExecuteRequest(argv = listOf("sh", "-c", SCRIPT), timeoutSeconds = LOOK_SECONDS, wait = true, waitSeconds = LOOK_SECONDS, maxOutputBytes = LOOK_BYTES),
            )
        } catch (failed: BoxCallException) {
            return Work(false, "whether its work was pushed could not be looked at (${failed.message})")
        }
        val lines = ran.stdout.orEmpty().lines().map { it.trim() }
        if (ran.exitCode != 0 || END !in lines) {
            return Work(false, "whether its work was pushed could not be looked at (the look ${ran.exitCode?.let { "exited $it" } ?: "did not finish"})")
        }
        val clones = lines.filter { it.startsWith("$MARK\t") }.map { it.split('\t') }.filter { it.size >= 5 }.map {
            Clone(
                dir = it[1],
                branch = it[2],
                changed = it[3].trim().toIntOrNull() ?: 0,
                ahead = it[4].trim().toIntOrNull() ?: 0,
                head = it.getOrNull(5)?.trim().orEmpty(),
            )
        }
        if (clones.isEmpty()) return Work(true, "it held no git clone", emptyList(), emptyList())
        val behind = clones.filter { it.changed > 0 || it.ahead > 0 }
        if (behind.isEmpty()) {
            return Work(true, "its work was pushed (" + clones.joinToString(", ") { it.named } + ")", emptyList(), clones)
        }
        return Work(
            false,
            "its work was not pushed (" + behind.joinToString("; ") { clone ->
                clone.named + ": " + listOfNotNull(
                    clone.ahead.takeIf { it > 0 }?.let { "$it commit${if (it == 1) "" else "s"} on no remote" },
                    clone.changed.takeIf { it > 0 }?.let { "$it file${if (it == 1) "" else "s"} not committed" },
                ).joinToString(", ")
            } + ")",
            behind,
            clones,
        )
    }

    /**
     * Captures complete, lossless git bundles (including all commits, binary files,
     * and untracked files via a temporary index snapshot commit) into a `.tar.gz`
     * archive exported via [BoxClient.exportArchive], validates completion and size
     * against [TemporaryFiles.mostBytes], and persists it on [conversation] (issue #107).
     *
     * Never reports an incomplete, failed, or oversized capture as recoverable.
     */
    internal fun captureHandover(
        taskId: Long?,
        workspaceId: Long,
        conversation: Long?,
        client: BoxClient,
        row: BoxSession,
        targets: List<Clone>,
        replaceExisting: Boolean = false,
        maxBytesOverride: Long? = null,
    ): HandoverCheckpoint? {
        if (conversation == null || targets.isEmpty()) return null
        val maxBytes = (maxBytesOverride ?: temporaryFiles.mostBytes()).coerceAtLeast(1L)
        val nonce = java.util.UUID.randomUUID().toString().take(8)
        val outDir = ".orknux-handover-$nonce"
        try {
            val ran = try {
                client.execute(
                    row.remoteSessionId,
                    ExecuteRequest(
                        argv = listOf("sh", "-c", HANDOVER_BUNDLE_SCRIPT),
                        env = mapOf("ORKNUX_HANDOVER_DIR" to outDir),
                        timeoutSeconds = LOOK_SECONDS,
                        wait = true,
                        waitSeconds = LOOK_SECONDS,
                        maxOutputBytes = LOOK_BYTES,
                    ),
                )
            } catch (failed: BoxCallException) {
                log.warn("Could not build handover bundle in box session {} of task {}", row.id, taskId, failed)
                return null
            }
            val lines = ran.stdout.orEmpty().lines().map { it.trim() }
            if (ran.exitCode != 0 || HANDOVER_END !in lines) {
                log.warn(
                    "Handover bundle capture did not complete cleanly in box session {} (exit={}, stderr={})",
                    row.id,
                    ran.exitCode,
                    ran.stderr.orEmpty().take(300),
                )
                return null
            }
            val archive = try {
                client.exportArchive(row.remoteSessionId, outDir, maxBytes)
            } catch (failed: Exception) {
                log.warn("Handover archive export failed or exceeded {} bytes in box session {}: {}", maxBytes, row.id, failed.message)
                return null
            }
            if (archive.isEmpty() || archive.size.toLong() > maxBytes) {
                log.warn("Handover archive empty or oversized ({} > {}) in box session {}", archive.size, maxBytes, row.id)
                return null
            }
            val filename = if (taskId != null) {
                "task-$taskId-box-${row.id}-handover.tar.gz"
            } else {
                "checkpoint-box-${row.id}-handover.tar.gz"
            }
            val previousIds = if (replaceExisting && row.id != null) {
                val suffix = "-box-${row.id}-handover.tar.gz"
                temporaryFiles.held(conversation)
                    .filter { it.filename.endsWith(suffix) }
                    .mapNotNull { it.id }
            } else {
                emptyList()
            }
            return try {
                // Persist the replacement FIRST so a failed keep never destroys the last recoverable copy.
                val kept = temporaryFiles.keep(
                    sessionId = conversation,
                    workspaceId = workspaceId,
                    filename = filename,
                    declared = "application/gzip",
                    input = archive.inputStream(),
                    size = archive.size.toLong(),
                    seconds = null,
                    by = TASK,
                )
                previousIds.forEach { oldId ->
                    runCatching { temporaryFiles.forget(conversation, "${TemporaryFiles.KEY_PREFIX}$oldId") }
                }
                HandoverCheckpoint(
                    key = kept.key,
                    filename = kept.file.filename,
                    size = kept.file.size,
                    commits = targets.associate { it.dir to it.head },
                )
            } catch (failed: Exception) {
                log.warn("Could not persist handover archive for task {} box session {}", taskId, row.id, failed)
                null
            }
        } finally {
            runCatching { client.delete(row.remoteSessionId, outDir, recursive = true) }
        }
    }

    data class HandoverCheckpoint(
        val key: String,
        val filename: String,
        val size: Long,
        val commits: Map<String, String>,
    ) {
        val described: String
            get() {
                val sha = commits.values.firstOrNull { it.length == 40 }?.let { ", commit ${it.take(8)}" }.orEmpty()
                return "handover artifact $key ($filename, $size bytes$sha)"
            }
    }

    data class RestoredCheckpoint(
        val key: String,
        val filename: String,
        val commits: Map<String, String>,
    )

    internal class Work(
        val pushed: Boolean,
        val said: String,
        val behind: List<Clone> = emptyList(),
        val clones: List<Clone> = emptyList(),
    )

    internal class Clone(val dir: String, val branch: String, val changed: Int, val ahead: Int, val head: String = "") {
        val named: String get() = if (dir == ".") "branch $branch" else "$dir on branch $branch"
        val headSuffix: String get() = head.takeIf { it.isNotEmpty() && it != "none" }?.let { " [commit ${it.take(8)}]" }.orEmpty()
    }

    companion object {
        private val log = LoggerFactory.getLogger(TaskBoxSessions::class.java)

        /** Who the audit log says closed it: the machinery, as in a task's transcript. */
        private const val TASK = "task"
        private const val MARK = "orknux-work"
        private const val END = "orknux-work-end"
        private const val HANDOVER_END = "orknux-handover-end"
        private const val RESTORE_MARK = "orknux-restored"
        private const val RESTORE_END = "orknux-restored-end"
        private val CHECKPOINT_BOX_ID = Regex("""-box-(\d+)-handover\.tar\.gz$""")
        private const val LOOK_SECONDS = 30L
        private const val LOOK_BYTES = 65_536
        private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

        /**
         * One line per clone - the workspace root and each directory under it:
         * where, its branch, files changed, commits on a branch no remote has,
         * and HEAD SHA. The last line says the look ran to its end, so a shell
         * that stopped half way is not read as "nothing to push".
         */
        private val SCRIPT = """
            for d in . */; do
              d="${'$'}{d%/}"
              case "${'$'}d" in .orknux-handover-*|.orknux-restored*) continue ;; esac
              [ -e "${'$'}d/.git" ] || continue
              (
                cd "${'$'}d" 2>/dev/null || exit 0
                b=${'$'}(git symbolic-ref --short -q HEAD 2>/dev/null) || b=detached
                c=${'$'}(git status --porcelain 2>/dev/null | wc -l)
                a=${'$'}(git log --branches --not --remotes --oneline 2>/dev/null | wc -l)
                h=${'$'}(git rev-parse HEAD 2>/dev/null || echo none)
                printf '$MARK\t%s\t%s\t%s\t%s\t%s\n' "${'$'}d" "${'$'}b" "${'$'}c" "${'$'}a" "${'$'}h"
              )
            done
            printf '$END\n'
        """.trimIndent()

        /**
         * Builds a complete, verified git bundle for each clone (preserving all
         * commits, binary files, and untracked files via a temporary index and
         * snapshot commit without touching the user's real index or worktree).
         * Prints HANDOVER_END only when every clone's bundle succeeds and passes
         * `git bundle verify`.
         */
        private val HANDOVER_BUNDLE_SCRIPT = """
            set -eu
            root=${'$'}(pwd)
            out="${'$'}root/${'$'}ORKNUX_HANDOVER_DIR"
            mkdir -p "${'$'}out"
            manifest="${'$'}out/manifest.txt"
            : > "${'$'}manifest"
            idx=0
            for d in . */; do
              d="${'$'}{d%/}"
              case "${'$'}d" in .orknux-handover-*|.orknux-restored*) continue ;; esac
              [ -e "${'$'}d/.git" ] || continue
              idx=${'$'}((idx + 1))
              (
                cd "${'$'}d"
                b=${'$'}(git symbolic-ref --short -q HEAD 2>/dev/null || echo detached)
                h=${'$'}(git rev-parse HEAD 2>/dev/null || echo none)
                c=${'$'}(git status --porcelain 2>/dev/null | wc -l)
                a=${'$'}(git log --branches --not --remotes --oneline 2>/dev/null | wc -l)
                snap="none"
                tmp_ref="refs/orknux-handover/worktree"
                tmp_idx="${'$'}out/.tmp-idx-${'$'}idx"
                cleanup_ref() {
                  git update-ref -d "${'$'}tmp_ref" 2>/dev/null || true
                  rm -f "${'$'}tmp_idx"
                }
                trap cleanup_ref EXIT
                if [ "${'$'}c" -gt 0 ]; then
                  [ -f .git/index ] && cp .git/index "${'$'}tmp_idx" || rm -f "${'$'}tmp_idx"
                  GIT_INDEX_FILE="${'$'}tmp_idx" git add -A
                  tree=${'$'}(GIT_INDEX_FILE="${'$'}tmp_idx" git write-tree)
                  if [ "${'$'}h" != "none" ]; then
                    snap=${'$'}(GIT_AUTHOR_NAME="Orknux Handover" GIT_AUTHOR_EMAIL="handover@orknux.invalid" GIT_COMMITTER_NAME="Orknux Handover" GIT_COMMITTER_EMAIL="handover@orknux.invalid" git commit-tree "${'$'}tree" -p "${'$'}h" -m "orknux-handover-worktree")
                  else
                    snap=${'$'}(GIT_AUTHOR_NAME="Orknux Handover" GIT_AUTHOR_EMAIL="handover@orknux.invalid" GIT_COMMITTER_NAME="Orknux Handover" GIT_COMMITTER_EMAIL="handover@orknux.invalid" git commit-tree "${'$'}tree" -m "orknux-handover-worktree")
                  fi
                  git update-ref "${'$'}tmp_ref" "${'$'}snap"
                fi
                safe=${'$'}(printf '%s' "${'$'}d" | tr -c 'A-Za-z0-9._-' '_')
                [ "${'$'}safe" = "." ] && safe="root"
                bundle="${'$'}out/${'$'}idx-${'$'}safe.bundle"
                git bundle create "${'$'}bundle" --all >/dev/null 2>&1
                git bundle verify "${'$'}bundle" >/dev/null 2>&1
                printf 'clone=%s\tbranch=%s\thead=%s\tworktree=%s\tahead=%s\tchanged=%s\tbundle=%s\n' \
                  "${'$'}d" "${'$'}b" "${'$'}h" "${'$'}snap" "${'$'}a" "${'$'}c" "${'$'}idx-${'$'}safe.bundle" >> "${'$'}manifest"
              )
            done
            [ -s "${'$'}manifest" ]
            printf '$HANDOVER_END\n'
        """.trimIndent()

        /**
         * Restores each bundle listed in `.orknux-restored/manifest.txt` into its
         * original clone directory, verifies every clone's HEAD matches the
         * manifest SHA, and reapplies any uncommitted worktree snapshot (modified,
         * untracked, and binary files) while preserving HEAD. Fails non-zero on
         * any target collision, checkout error, or SHA mismatch so the checkpoint
         * remains retryable.
         */
        private val RESTORE_BUNDLE_SCRIPT = """
            set -eu
            root=${'$'}(pwd)
            manifest="${'$'}root/.orknux-restored/manifest.txt"
            [ -s "${'$'}manifest" ]
            restored_count=0
            while IFS=${'$'}(printf '\t') read -r c_f b_f h_f w_f a_f ch_f bn_f; do
              [ -n "${'$'}c_f" ] || continue
              clone="${'$'}{c_f#clone=}"
              branch="${'$'}{b_f#branch=}"
              head="${'$'}{h_f#head=}"
              worktree="${'$'}{w_f#worktree=}"
              bundle="${'$'}root/.orknux-restored/${'$'}{bn_f#bundle=}"
              target="${'$'}clone"
              [ "${'$'}target" = "." ] && target="restored-repo"
              if [ -e "${'$'}target" ]; then
                echo "restore target already exists: ${'$'}target" >&2
                exit 1
              fi
              git clone "${'$'}bundle" "${'$'}target" >/dev/null 2>&1
              if [ -n "${'$'}head" ] && [ "${'$'}head" != "none" ]; then
                if [ -n "${'$'}branch" ] && [ "${'$'}branch" != "detached" ]; then
                  git -C "${'$'}target" checkout -B "${'$'}branch" "${'$'}head" >/dev/null 2>&1
                else
                  git -C "${'$'}target" checkout --detach "${'$'}head" >/dev/null 2>&1
                fi
                actual=${'$'}(git -C "${'$'}target" rev-parse HEAD)
                if [ "${'$'}actual" != "${'$'}head" ]; then
                  echo "HEAD mismatch for ${'$'}target: expected ${'$'}head, got ${'$'}actual" >&2
                  exit 1
                fi
              else
                actual="none"
              fi
              if [ -n "${'$'}worktree" ] && [ "${'$'}worktree" != "none" ]; then
                git -C "${'$'}target" fetch "${'$'}bundle" "refs/orknux-handover/worktree:refs/orknux-handover/worktree" >/dev/null 2>&1
                git -C "${'$'}target" checkout --no-overlay "${'$'}worktree" -- . >/dev/null 2>&1
                if [ -n "${'$'}head" ] && [ "${'$'}head" != "none" ]; then
                  git -C "${'$'}target" reset --mixed HEAD >/dev/null 2>&1
                fi
                git -C "${'$'}target" update-ref -d refs/orknux-handover/worktree >/dev/null 2>&1 || true
              fi
              restored_count=${'$'}((restored_count + 1))
              printf '$RESTORE_MARK\t%s\t%s\n' "${'$'}target" "${'$'}actual"
            done < "${'$'}manifest"
            [ "${'$'}restored_count" -gt 0 ]
            printf '$RESTORE_END\n'
        """.trimIndent()
    }
}

/** What a box says of a session it no longer has, in one place the tools and the task's end both read. */
object BoxSessionGone {
    /**
     * orkbox's code for a session id it does not hold - and the code a tool
     * answers with, beside words of its own: the boxes skill already tells an
     * agent what this code means, and a second name for it would be a second
     * thing to teach.
     */
    const val NOT_FOUND = "session_not_found"
}
