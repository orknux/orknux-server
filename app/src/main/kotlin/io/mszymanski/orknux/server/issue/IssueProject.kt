package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * What a workspace's issues and boards belong to, as a Jira project wraps a set
 * of issues: "Orknux server", "Desktop" and "Website" kept apart in one
 * workspace.
 *
 * **The key is shown beside the number and is not part of it.** `#28` is per
 * workspace and stays so - an issue is addressed by its number - so the key is
 * decoration (`ORK #28`), and moving an issue to another project changes the
 * key it is drawn with and nothing else.
 *
 * Archived rather than deleted while it holds issues: an archived project is
 * kept, listed apart, and no longer offered to file new issues in. One that
 * holds nothing can go.
 */
@Entity
@Table(name = "issue_project")
class IssueProject(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    /** Capital letters only, [IssueProjects.KEY_LEAST] to [IssueProjects.KEY_MOST] of them, unique in the workspace. */
    @Column(name = "key", nullable = false, length = IssueProjects.KEY_MOST)
    var key: String,

    @Column(nullable = false, length = IssueProjects.NAME_MOST)
    var name: String,

    @Column(columnDefinition = "text")
    var description: String? = null,

    /** A CSS colour, or null for the interface's own choice. */
    @Column(length = IssueProjects.COLOR_MOST)
    var color: String? = null,

    /** The name of an icon the interface knows, or null. */
    @Column(length = IssueProjects.ICON_MOST)
    var icon: String? = null,

    @Column(nullable = false)
    var archived: Boolean = false,

    /** Where an issue filed here without a sprint lands: that sprint, or the backlog when null. */
    @Column(name = "new_issues_sprint_id")
    var newIssuesSprintId: Long? = null,

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "updated_at", nullable = false)
    var updatedAt: OffsetDateTime = OffsetDateTime.now(),
)

/** One project and how many issues and boards it holds. */
data class IssueProjectCount(val projectId: Long, val issues: Long)

interface IssueProjectRepository : JpaRepository<IssueProject, Long> {

    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<IssueProject>

    @Query("select p from IssueProject p where p.workspaceId = :workspaceId and upper(p.key) = upper(:key)")
    fun withKey(workspaceId: Long, key: String): IssueProject?

    @Query("select p from IssueProject p where p.workspaceId = :workspaceId and lower(p.name) = lower(:name)")
    fun named(workspaceId: Long, name: String): List<IssueProject>

    /** How many issues each project holds, counted by the database. */
    @Query(
        """
        select new io.mszymanski.orknux.server.issue.IssueProjectCount(i.projectId, count(i))
        from Issue i
        where i.workspaceId = :workspaceId and i.projectId is not null
        group by i.projectId
        """,
    )
    fun issueCounts(workspaceId: Long): List<IssueProjectCount>
}

/**
 * The workspace's projects: finding one by what somebody typed, the one an
 * issue is filed in when nobody said, and the key a new one is given.
 *
 * Every write goes through here, from the page and from an agent's tools alike,
 * so the rules - a key is letters, a name is not used twice, the last project
 * cannot be archived, one that holds issues cannot be deleted - are said once.
 */
@Service
class IssueProjects(
    private val projects: IssueProjectRepository,
    private val issues: IssueRepository,
    private val boards: IssueBoardRepository,
) {

    fun of(workspaceId: Long): List<IssueProject> = projects.findByWorkspaceIdOrderByNameAsc(workspaceId)

    /**
     * The workspace's projects, made if it has none.
     *
     * The migration gave every workspace that existed one, named after it, and
     * a workspace made since gets its one from `createWorkspace`. This is for a
     * workspace written straight into the table, and for the first filing in
     * one whose projects were all removed some other way: an issue must belong
     * to exactly one project, so there has to be one to belong to.
     */
    @Transactional
    fun ensure(workspaceId: Long, workspaceName: String, actor: String = "system"): List<IssueProject> {
        val held = of(workspaceId)
        if (held.isNotEmpty()) return held
        return listOf(projects.save(named(workspaceId, workspaceName, actor)))
    }

    /** The project a workspace begins with: named after it, keyed from its name. */
    fun named(workspaceId: Long, workspaceName: String, actor: String): IssueProject = IssueProject(
        workspaceId = workspaceId,
        key = keyFor(workspaceName, projects.findByWorkspaceIdOrderByNameAsc(workspaceId).map { it.key }.toSet()),
        name = workspaceName.trim().ifEmpty { "Workspace" }.take(NAME_MOST),
        createdBy = actor,
    )

    /** One by id, only if it is in this workspace. */
    fun inWorkspace(workspaceId: Long, id: Long): IssueProject? =
        projects.findById(id).orElse(null)?.takeIf { it.workspaceId == workspaceId }

    /**
     * The project a word names: its id, its key or its name, in any case.
     * Null where it names nothing here.
     */
    fun find(workspaceId: Long, word: String): IssueProject? {
        val asked = word.trim().removePrefix("#")
        if (asked.isEmpty()) return null
        return projects.withKey(workspaceId, asked)
            ?: projects.named(workspaceId, asked).firstOrNull()
            ?: asked.toLongOrNull()?.let { inWorkspace(workspaceId, it) }
    }

    /** [find], or a refusal that lists what the workspace has. */
    fun match(workspaceId: Long, word: String): IssueProject =
        find(workspaceId, word) ?: throw IssueProjectUnknownException(word.trim(), of(workspaceId).map { it.key })

    /**
     * Where an issue goes when nobody said: the project of the workspace's
     * latest issue if that is still open to filing, and otherwise the first of
     * the ones that are - so a workspace with one project always files there.
     */
    fun forFiling(workspaceId: Long, workspaceName: String): IssueProject {
        val open = ensure(workspaceId, workspaceName).filterNot { it.archived }
        if (open.isEmpty()) throw IssueProjectNoneOpenException()
        val last = issues.latestProjectId(workspaceId)
        return open.firstOrNull { it.id == last } ?: open.minBy { requireNotNull(it.id) }
    }

    /**
     * The workspace's default project: the oldest one still open to filing. Where a
     * board goes when it is made from outside a project - which project an *issue*
     * goes to is [forFiling]'s question, and answers by what was used last.
     */
    fun default(workspaceId: Long, workspaceName: String): IssueProject =
        ensure(workspaceId, workspaceName).filterNot { it.archived }.minByOrNull { requireNotNull(it.id) } ?: throw IssueProjectNoneOpenException()

    /** A project named by id, to file into: it has to be here and not archived. */
    fun forFiling(workspaceId: Long, id: Long): IssueProject {
        val held = inWorkspace(workspaceId, id) ?: throw IssueProjectNotFoundException(id)
        if (held.archived) throw IssueProjectArchivedException(held.key)
        return held
    }

    fun cleanKey(key: String): String {
        val wanted = key.trim().uppercase()
        if (!KEY.matches(wanted)) throw IssueProjectKeyInvalidException(key.trim())
        return wanted
    }

    fun cleanName(name: String): String =
        name.trim().takeIf { it.isNotEmpty() && it.length <= NAME_MOST } ?: throw IssueProjectNameInvalidException()

    fun cleanColor(color: String?): String? {
        val wanted = color?.trim()?.ifEmpty { null } ?: return null
        if (wanted.length > COLOR_MOST || !IssueStatuses.COLOR.matches(wanted)) throw IssueStatusColorInvalidException(wanted)
        return wanted
    }

    fun cleanIcon(icon: String?): String? {
        val wanted = icon?.trim()?.ifEmpty { null } ?: return null
        if (wanted.length > ICON_MOST || !ICON.matches(wanted)) throw IssueProjectIconInvalidException(wanted)
        return wanted
    }

    /** Refuses a key or a name another project of the workspace already has. */
    fun refuseTaken(workspaceId: Long, key: String?, name: String?, except: Long?) {
        key?.let { wanted ->
            projects.withKey(workspaceId, wanted)?.takeIf { it.id != except }?.let { throw IssueProjectKeyTakenException(wanted) }
        }
        name?.let { wanted ->
            projects.named(workspaceId, wanted).firstOrNull { it.id != except }?.let { throw IssueProjectNameTakenException(wanted) }
        }
    }

    /** How many issues each of the workspace's projects holds, by project id. */
    fun issueCounts(workspaceId: Long): Map<Long, Long> = projects.issueCounts(workspaceId).associate { it.projectId to it.issues }

    fun boardCount(projectId: Long): Int = boards.countByProjectId(projectId).toInt()

    fun issueCount(projectId: Long): Long = issues.countByProjectId(projectId)

    /**
     * Letters for a key from a name: its first three, or the next free of its
     * longer prefixes, or two letters and a free third. `WS` where it has fewer
     * than two letters of its own.
     */
    fun keyFor(name: String, taken: Set<String>): String {
        val letters = name.filter { it in 'A'..'Z' || it in 'a'..'z' }.uppercase()
        val base = if (letters.length >= KEY_LEAST) letters else "WS"
        val candidates = sequence {
            for (length in 3..KEY_MOST) if (base.length >= length) yield(base.take(length))
            if (base.length < 3) yield(base)
            val stem = base.take(KEY_LEAST)
            for (first in 'A'..'Z') yield(stem + first)
            for (first in 'A'..'Z') for (second in 'A'..'Z') yield(stem + first + second)
        }
        return candidates.firstOrNull { it !in taken } ?: base.take(KEY_LEAST) + (taken.size % 1000)
    }

    /**
     * The writes, written once and called by the page and by an agent's tools
     * alike: the rules, the saving and the audit line travel together. The
     * caller says how a line is audited, because the page audits under whoever
     * is signed in and a tool under the name its caller acts as.
     */
    fun create(
        workspaceId: Long,
        workspaceName: String,
        name: String,
        key: String?,
        description: String?,
        color: String?,
        icon: String?,
        actor: String,
        audited: (String) -> Unit,
    ): IssueProject {
        // The workspace's own project first, so that a second one is never the only one - and so never the default.
        ensure(workspaceId, workspaceName, actor)
        val named = cleanName(name)
        val taken = of(workspaceId).map { it.key }.toSet()
        val keyed = key?.trim()?.ifEmpty { null }?.let { cleanKey(it) } ?: keyFor(named, taken)
        refuseTaken(workspaceId, keyed, named, null)
        val made = projects.save(
            IssueProject(
                workspaceId = workspaceId,
                key = keyed,
                name = named,
                description = description?.trim()?.ifEmpty { null },
                color = cleanColor(color),
                icon = cleanIcon(icon),
                createdBy = actor,
            ),
        )
        audited("Project ${made.key} created")
        return made
    }

    fun change(
        held: IssueProject,
        name: String?,
        key: String?,
        description: String?,
        color: String?,
        icon: String?,
        audited: (String) -> Unit,
    ) {
        val newName = name?.let { cleanName(it) }
        val newKey = key?.let { cleanKey(it) }
        refuseTaken(held.workspaceId, newKey?.takeIf { it != held.key }, newName?.takeIf { !it.equals(held.name, true) }, held.id)
        val keyWas = held.key
        val nameWas = held.name
        newKey?.let { held.key = it }
        newName?.let { held.name = it }
        description?.let { held.description = it.trim().ifEmpty { null } }
        color?.let { held.color = cleanColor(it) }
        icon?.let { held.icon = cleanIcon(it) }
        held.updatedAt = OffsetDateTime.now()
        projects.save(held)
        if (newName != null && newName != nameWas) {
            audited("Project $keyWas renamed to $newName")
        }
        if (newKey != null && newKey != keyWas) {
            audited("Project $keyWas is now keyed ${held.key}")
        }
        if ((newName == null || newName == nameWas) && (newKey == null || newKey == keyWas)) {
            audited("Project ${held.key} changed")
        }
    }

    fun archive(held: IssueProject, archived: Boolean, audited: (String) -> Unit) {
        if (held.archived == archived) return
        if (archived && of(held.workspaceId).none { !it.archived && it.id != held.id }) throw IssueProjectLastException(held.key)
        held.archived = archived
        held.updatedAt = OffsetDateTime.now()
        projects.save(held)
        audited(if (archived) "Project ${held.key} archived" else "Project ${held.key} unarchived")
    }

    fun remove(held: IssueProject, audited: (String) -> Unit) {
        val id = requireNotNull(held.id)
        val carried = issues.countByProjectId(id)
        val boardsHeld = boards.countByProjectId(id).toInt()
        if (carried > 0 || boardsHeld > 0) throw IssueProjectInUseException(held.key, carried, boardsHeld)
        if (!held.archived && of(held.workspaceId).none { !it.archived && it.id != held.id }) throw IssueProjectLastException(held.key)
        projects.delete(held)
        audited("Project ${held.key} deleted")
    }

    companion object {
        const val KEY_LEAST = 2
        const val KEY_MOST = 10
        const val NAME_MOST = 120
        const val COLOR_MOST = 32
        const val ICON_MOST = 40

        /** Capital letters only. */
        val KEY = Regex("[A-Z]{$KEY_LEAST,$KEY_MOST}")

        /** An icon is a name the interface knows: lower-case words joined by hyphens. */
        val ICON = Regex("[a-z0-9][a-z0-9-]*")
    }
}

class IssueProjectNotFoundException(val id: Long) : RuntimeException("No project with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class IssueProjectUnknownException(val name: String, val known: List<String>) : RuntimeException(
    "There is no project called $name in this workspace; it has: ${known.joinToString(", ")}",
), Refusal {
    override val arguments get() = mapOf("name" to name, "known" to known)
}

class IssueProjectKeyInvalidException(val key: String) : RuntimeException(
    "A project key is ${IssueProjects.KEY_LEAST} to ${IssueProjects.KEY_MOST} capital letters, like ORK",
), Refusal {
    override val arguments get() = mapOf("key" to key)
}

class IssueProjectKeyTakenException(val key: String) :
    RuntimeException("This workspace already has a project with the key $key"), Refusal {
    override val arguments get() = mapOf("key" to key)
}

class IssueProjectNameInvalidException :
    RuntimeException("A project needs a name, ${IssueProjects.NAME_MOST} characters at most")

class IssueProjectNameTakenException(val name: String) :
    RuntimeException("This workspace already has a project called $name"), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class IssueProjectIconInvalidException(val icon: String) :
    RuntimeException("A project icon is a name like folder or rocket-launch"), Refusal {
    override val arguments get() = mapOf("icon" to icon)
}

class IssueProjectArchivedException(val key: String) :
    RuntimeException("Project $key is archived, so nothing new is filed in it. Unarchive it first, or pick another project"), Refusal {
    override val arguments get() = mapOf("key" to key)
}

class IssueProjectNoneOpenException :
    RuntimeException("Every project in this workspace is archived, so there is nowhere to file an issue. Unarchive one first")

class IssueProjectLastException(val key: String) :
    RuntimeException("Project $key is the only one open to filing, and a workspace needs one. Make or unarchive another first"), Refusal {
    override val arguments get() = mapOf("key" to key)
}

class IssueProjectInUseException(val key: String, val issues: Long, val boards: Int) : RuntimeException(
    "Project $key holds ${if (issues == 1L) "1 issue" else "$issues issues"}" +
        (if (boards > 0) " and ${if (boards == 1) "1 board" else "$boards boards"}" else "") +
        ", so it cannot be deleted. Move them to another project or archive this one instead",
), Refusal {
    override val arguments get() = mapOf("key" to key, "issues" to issues, "boards" to boards)
}
