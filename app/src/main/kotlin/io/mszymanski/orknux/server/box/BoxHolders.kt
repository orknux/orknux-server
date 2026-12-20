package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.orkbox.model.UpdateSessionRequest
import io.mszymanski.orknux.server.llm.SessionFamily
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.util.concurrent.ConcurrentHashMap

/**
 * Who holds a box session, for a person deciding which one may go. Issue #43.
 *
 * A full box was a list of session ids and agent names, and "free a session"
 * meant guessing whose work was safe to throw away. A holder is the task the
 * session works for, the agent that opened it, the branch its clone is on and
 * when it was last used - enough to tell a task still building from one that
 * finished an hour ago.
 *
 * **Nothing new is stored here.** The task is found from the conversation the
 * session was opened in, the way a task's page finds its log; the branch is
 * kept with the session on the box, as a label, so it is where the session is
 * and goes when the session does.
 */
@Service
class BoxHolders(
    private val family: SessionFamily,
    private val tasks: TaskRepository,
) {

    /** What each session's branch label was last set to, so an unchanged branch costs the box no call. */
    private val labelled = ConcurrentHashMap<Long, String>()

    /**
     * The task [conversation] works for: its own, or the one an agent in its
     * family is working on - a subagent asked by a task's agent opens sessions
     * for that task. Null for a chat or a workflow step.
     */
    fun taskOf(conversation: Long): Task? =
        tasks.findFirstBySessionId(conversation)
            ?: family.ancestorsOf(conversation).firstNotNullOfOrNull { tasks.findFirstBySessionId(it) }

    /**
     * Looks at which branch the session's clone is on after [command] ran in
     * [cwd], where the command had anything to do with git, and writes it on
     * the session as the [BRANCH] label when it changed.
     *
     * Read from `.git/HEAD` rather than asked of git: a read is not a command,
     * so nothing is added to the list of what the agent ran. Quiet throughout -
     * the command is the agent's answer, and a branch nobody could read is a
     * column left empty.
     */
    fun branchSeen(row: BoxSession, client: BoxClient, command: String?, cwd: String?) {
        if (command == null || !GIT.containsMatchIn(command)) return
        val id = row.id ?: return
        try {
            val branch = branchOf(client, row.remoteSessionId, cwd)?.take(MOST_LABEL) ?: return
            if (labelled[id] == branch) return
            client.update(row.remoteSessionId, UpdateSessionRequest(labels = mapOf(BRANCH to branch)))
            labelled[id] = branch
        } catch (failed: Exception) {
            log.debug("The branch of box session {} could not be noted: {}", id, failed.message)
        }
    }

    /** The session closed: nothing is remembered of it. */
    fun forget(row: BoxSession) {
        row.id?.let(labelled::remove)
    }

    /**
     * The branch of the clone [cwd] is in, or of the workspace root, or - where
     * neither is a clone - of each clone one directory down, named.
     */
    private fun branchOf(client: BoxClient, session: String, cwd: String?): String? {
        val above = generateSequence(cwd?.trim('/')?.ifEmpty { null }) { it.substringBeforeLast('/', "").ifEmpty { null } }
            .take(MOST_DEPTH).toList()
        (above.map { "$it/" } + "").forEach { dir -> head(client, session, dir)?.let { return it } }
        val below = runCatching { client.files(session, null, 1, null, false, MOST_LISTED).entries }.getOrNull().orEmpty()
            .filter { it.type == "directory" }.map { it.path.trim('/') }.sorted().take(MOST_CLONES)
            .mapNotNull { dir -> head(client, session, "$dir/")?.let { dir to it } }
        return when (below.size) {
            0 -> null
            1 -> below.single().second
            else -> below.joinToString(", ") { (dir, branch) -> "$dir: $branch" }
        }
    }

    /** What `.git/HEAD` under [dir] says: a branch's name, or the commit a detached checkout is at. */
    private fun head(client: BoxClient, session: String, dir: String): String? {
        val text = runCatching { String(client.read(session, "$dir.git/HEAD", null, null).bytes, Charsets.UTF_8).trim() }.getOrNull()
            ?: return null
        return when {
            text.startsWith(REF) -> text.removePrefix(REF).trim().ifEmpty { null }
            SHA.matches(text) -> "detached at ${text.take(SHORT_SHA)}"
            else -> null
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(BoxHolders::class.java)

        /** The label a session's task is written under when it is opened: the task's id. */
        const val TASK = "orknux.task"

        /** The label a session's branch is kept under. */
        const val BRANCH = "orknux.branch"

        private val GIT = Regex("\\bgit\\b")
        private const val REF = "ref: refs/heads/"
        private val SHA = Regex("[0-9a-f]{40,64}")
        private const val SHORT_SHA = 7
        private const val MOST_LABEL = 200
        private const val MOST_DEPTH = 6
        private const val MOST_LISTED = 200
        private const val MOST_CLONES = 6
    }
}
