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
) {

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
            // The box is gone, was restarted, or had stopped it itself: only the record is left to put right.
            closed(row, live?.status ?: "stopped")
            return null
        }
        val work = look(client, row)
        val handover = if (!work.pushed && work.behind.isNotEmpty()) captureHandover(task, client, row, work.behind) else null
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
                handover != null -> "$name was closed and ${work.said}; saved recoverable $handover."
                else -> "$name was closed and ${work.said} - no handover artifact could be saved, so that work is gone."
            }
        }
        val savedNote = handover?.let { " Saved recoverable $it." } ?: " Warning: no handover artifact could be saved."
        return "$name ${kept(client, row, live, grace)}: ${work.said}.$savedNote Fetch or push that work before then."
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
        if (clones.isEmpty()) return Work(true, "it held no git clone", emptyList())
        val behind = clones.filter { it.changed > 0 || it.ahead > 0 }
        if (behind.isEmpty()) {
            return Work(true, "its work was pushed (" + clones.joinToString(", ") { it.named } + ")", emptyList())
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
        )
    }

    /**
     * Captures unpushed commits and uncommitted diffs from [behind] into a
     * recoverable patch artifact stored on the task's session before box cleanup
     * (issue #107). Returns a human-readable descriptor with the kept file key,
     * or null when nothing could be persisted.
     */
    private fun captureHandover(task: Task, client: BoxClient, row: BoxSession, behind: List<Clone>): String? {
        val conversation = task.sessionId ?: return null
        val ran = try {
            client.execute(
                row.remoteSessionId,
                ExecuteRequest(
                    argv = listOf("sh", "-c", HANDOVER_SCRIPT),
                    timeoutSeconds = LOOK_SECONDS,
                    wait = true,
                    waitSeconds = LOOK_SECONDS,
                    maxOutputBytes = HANDOVER_BYTES,
                ),
            )
        } catch (failed: BoxCallException) {
            log.warn("Could not capture handover patch from box session {} of task {}", row.id, task.id, failed)
            return null
        }
        val body = ran.stdout.orEmpty().trim()
        if (body.isEmpty()) return null
        val header = buildString {
            append("# Orknux task #${task.id} handover checkpoint (box session ${row.id} on ${row.boxName})\n")
            behind.forEach { clone ->
                append("# clone=${clone.dir} branch=${clone.branch} head=${clone.head.ifEmpty { "none" }} ahead=${clone.ahead} changed=${clone.changed}\n")
            }
            append('\n')
            append(body)
            append('\n')
        }
        val bytes = header.toByteArray(Charsets.UTF_8)
        return try {
            val kept = temporaryFiles.keep(
                sessionId = conversation,
                workspaceId = task.workspaceId,
                filename = "task-${task.id}-box-${row.id}-handover.patch",
                declared = "text/plain",
                input = bytes.inputStream(),
                size = bytes.size.toLong(),
                seconds = null,
                by = TASK,
            )
            "handover artifact ${kept.key} (${kept.file.filename}, ${kept.file.size} bytes)"
        } catch (failed: Exception) {
            log.warn("Could not persist handover artifact for task {} box session {}", task.id, row.id, failed)
            null
        }
    }

    private class Work(val pushed: Boolean, val said: String, val behind: List<Clone> = emptyList())

    private class Clone(val dir: String, val branch: String, val changed: Int, val ahead: Int, val head: String = "") {
        val named: String
            get() {
                val sha = head.takeIf { it.isNotEmpty() && it != "none" }?.let { "@${it.take(8)}" }.orEmpty()
                return if (dir == ".") "branch $branch$sha" else "$dir on branch $branch$sha"
            }
    }

    companion object {
        private val log = LoggerFactory.getLogger(TaskBoxSessions::class.java)

        /** Who the audit log says closed it: the machinery, as in a task's transcript. */
        private const val TASK = "task"
        private const val MARK = "orknux-work"
        private const val END = "orknux-work-end"
        private const val LOOK_SECONDS = 30L
        private const val LOOK_BYTES = 65_536
        private const val HANDOVER_BYTES = 512 * 1024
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

        /** Emits unpushed commits (git format-patch) and uncommitted diffs (git diff HEAD) for recovery. */
        private val HANDOVER_SCRIPT = """
            for d in . */; do
              d="${'$'}{d%/}"
              [ -e "${'$'}d/.git" ] || continue
              (
                cd "${'$'}d" 2>/dev/null || exit 0
                c=${'$'}(git status --porcelain 2>/dev/null | wc -l)
                a=${'$'}(git log --branches --not --remotes --oneline 2>/dev/null | wc -l)
                [ "${'$'}c" -gt 0 ] || [ "${'$'}a" -gt 0 ] || exit 0
                b=${'$'}(git symbolic-ref --short -q HEAD 2>/dev/null) || b=detached
                h=${'$'}(git rev-parse HEAD 2>/dev/null || echo none)
                printf '=== %s (branch %s, HEAD %s) ===\n' "${'$'}d" "${'$'}b" "${'$'}h"
                if [ "${'$'}a" -gt 0 ]; then
                  git format-patch --stdout --branches --not --remotes 2>/dev/null || git log --branches --not --remotes -p 2>/dev/null || true
                fi
                if [ "${'$'}c" -gt 0 ]; then
                  printf '--- uncommitted changes ---\n'
                  git status --short 2>/dev/null || true
                  git diff HEAD 2>/dev/null || git diff 2>/dev/null || true
                fi
              )
            done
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
