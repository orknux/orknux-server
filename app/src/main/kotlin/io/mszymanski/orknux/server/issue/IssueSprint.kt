package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.OffsetDateTime

/** Where a sprint is in its life. Only a person moves one along; its dates never do. */
enum class IssueSprintState { PLANNED, ACTIVE, CLOSED }

/**
 * A stretch of a project's work: the issues somebody means to finish together.
 *
 * An issue is in one sprint or in none, and none is the project's backlog. A
 * project may have several active at once. The dates are what somebody intends
 * and are only ever shown: nothing starts or closes a sprint by itself, because
 * a sprint that closed overnight is one whose unfinished work nobody decided
 * about.
 */
@Entity
@Table(name = "issue_sprint")
class IssueSprint(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long,

    @Column(name = "project_id", nullable = false)
    val projectId: Long,

    @Column(nullable = false, length = IssueSprints.NAME_MOST)
    var name: String,

    @Column(columnDefinition = "text")
    var goal: String? = null,

    @Column(name = "starts_on")
    var startsOn: LocalDate? = null,

    @Column(name = "ends_on")
    var endsOn: LocalDate? = null,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var state: IssueSprintState = IssueSprintState.PLANNED,

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "started_at")
    var startedAt: OffsetDateTime? = null,

    @Column(name = "closed_at")
    var closedAt: OffsetDateTime? = null,
)

/** How many of a sprint's issues are in one status. */
data class IssueSprintCount(val sprintId: Long, val status: String, val issues: Long)

interface IssueSprintRepository : JpaRepository<IssueSprint, Long> {

    fun findByProjectIdOrderByIdAsc(projectId: Long): List<IssueSprint>

    fun findByWorkspaceIdOrderByIdAsc(workspaceId: Long): List<IssueSprint>

    /** What each of a project's sprints holds, by status, counted by the database. */
    @Query(
        """
        select new io.mszymanski.orknux.server.issue.IssueSprintCount(i.sprintId, i.status, count(i))
        from Issue i
        where i.projectId = :projectId and i.sprintId is not null
        group by i.sprintId, i.status
        """,
    )
    fun counts(projectId: Long): List<IssueSprintCount>

    @Query("select i from Issue i where i.sprintId = :sprintId order by i.number")
    fun issuesIn(sprintId: Long): List<Issue>

    /** Every project that sends its new issues to [was] sends them to [now] instead; null is the backlog. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("update IssueProject p set p.newIssuesSprintId = :now where p.newIssuesSprintId = :was")
    fun redirectNew(was: Long, now: Long?)
}

/** What becomes of a closing sprint's unfinished issues. */
enum class UnfinishedIssues {
    /** Into another open sprint of the project. */
    MOVE,

    /** Into no sprint. */
    BACKLOG,

    /** Left in the closed one, as a record of what was not done. */
    KEEP,
}

/**
 * A project's sprints, and which one an issue is in.
 *
 * The rules are here once, for the page and for an agent's tools alike: a
 * sprint holds only its own project's issues, nothing is put into a closed one,
 * and a closed one's unfinished issues go where somebody said.
 */
@Service
class IssueSprints(
    private val sprints: IssueSprintRepository,
    private val issues: IssueRepository,
    private val statuses: IssueStatusCatalogue,
    private val history: IssueHistoryRecorder,
) {

    /** In the order a page lists them: active, then planned, then closed with the latest first. */
    fun of(projectId: Long): List<IssueSprint> = sprints.findByProjectIdOrderByIdAsc(projectId).sortedWith(
        compareBy<IssueSprint> { ORDER.indexOf(it.state) }
            .thenBy { if (it.state == IssueSprintState.CLOSED) -(it.closedAt ?: it.createdAt).toEpochSecond() else 0L }
            .thenBy { it.startsOn ?: LocalDate.MAX }
            .thenBy { requireNotNull(it.id) },
    )

    fun inWorkspace(workspaceId: Long, id: Long): IssueSprint? = sprints.findByIdOrNull(id)?.takeIf { it.workspaceId == workspaceId }

    /** The ids of the workspace's sprints called [word], or with that id; a name may be used by more than one project. */
    fun named(workspaceId: Long, word: String): List<Long> {
        val held = sprints.findByWorkspaceIdOrderByIdAsc(workspaceId)
        return held.filter { it.name.equals(word.trim(), ignoreCase = true) }
            .ifEmpty { held.filter { it.id == word.trim().toLongOrNull() } }
            .map { requireNotNull(it.id) }
    }

    fun active(workspaceId: Long): List<Long> =
        sprints.findByWorkspaceIdOrderByIdAsc(workspaceId).filter { it.state == IssueSprintState.ACTIVE }.map { requireNotNull(it.id) }

    /** The project's sprint a word names, or a refusal that lists the ones it has. */
    fun match(projectId: Long, word: String): IssueSprint {
        val held = of(projectId)
        // An open one first, where a name has been used again after the last one closed.
        return held.firstOrNull { it.name.equals(word.trim(), ignoreCase = true) }
            ?: held.firstOrNull { it.id == word.trim().toLongOrNull() }
            ?: throw IssueSprintUnknownException(word.trim(), held.filter { it.state != IssueSprintState.CLOSED }.map { it.name })
    }

    /** A sprint an issue of [project] may be put into: that project's own, and not closed. */
    fun forFiling(project: IssueProject, id: Long): IssueSprint {
        val held = sprints.findByIdOrNull(id)?.takeIf { it.projectId == project.id } ?: throw IssueSprintNotFoundException(id)
        if (held.state == IssueSprintState.CLOSED) throw IssueSprintClosedException(held.name)
        return held
    }

    /** Where an issue filed in [project] lands when nobody said: its chosen sprint while that is open, else the backlog. */
    fun landing(project: IssueProject): Long? =
        project.newIssuesSprintId?.let { sprints.findByIdOrNull(it) }?.takeIf { it.projectId == project.id && it.state != IssueSprintState.CLOSED }?.id

    fun counts(projectId: Long): Map<Long, List<IssueSprintCount>> = sprints.counts(projectId).groupBy { it.sprintId }

    fun create(project: IssueProject, name: String, goal: String?, startsOn: LocalDate?, endsOn: LocalDate?, actor: String, audited: (String) -> Unit): IssueSprint {
        val called = cleanName(requireNotNull(project.id), name, null)
        inOrder(startsOn, endsOn)
        val made = sprints.save(
            IssueSprint(
                workspaceId = project.workspaceId,
                projectId = requireNotNull(project.id),
                name = called,
                goal = goal?.trim()?.ifEmpty { null },
                startsOn = startsOn,
                endsOn = endsOn,
                createdBy = actor,
            ),
        )
        audited("Sprint $called of project ${project.key} created")
        return made
    }

    /** Changes its name, goal and dates; the caller says which were given. */
    fun change(held: IssueSprint, name: String, goal: String?, startsOn: LocalDate?, endsOn: LocalDate?, audited: (String) -> Unit) {
        val called = cleanName(held.projectId, name, held.id)
        inOrder(startsOn, endsOn)
        val was = held.name
        held.name = called
        held.goal = goal?.trim()?.ifEmpty { null }
        held.startsOn = startsOn
        held.endsOn = endsOn
        sprints.save(held)
        audited(if (was == called) "Sprint $called changed" else "Sprint $was renamed to $called")
    }

    /** Starts a planned one, or opens a closed one again. */
    fun start(held: IssueSprint, audited: (String) -> Unit) {
        if (held.state == IssueSprintState.ACTIVE) return
        val again = held.state == IssueSprintState.CLOSED
        if (again) cleanName(held.projectId, held.name, held.id)
        held.state = IssueSprintState.ACTIVE
        held.startedAt = held.startedAt ?: OffsetDateTime.now()
        held.closedAt = null
        sprints.save(held)
        audited(if (again) "Sprint ${held.name} reopened" else "Sprint ${held.name} started")
    }

    /**
     * Closes it, sending its unfinished issues where [unfinished] says. New issues
     * that were landing in it follow the unfinished ones, or go to the backlog.
     */
    @Transactional
    fun close(held: IssueSprint, unfinished: UnfinishedIssues, moveTo: IssueSprint?, actor: String, audited: (String) -> Unit) {
        val id = requireNotNull(held.id)
        if (held.state == IssueSprintState.CLOSED) throw IssueSprintClosedException(held.name)
        if (unfinished == UnfinishedIssues.MOVE) {
            if (moveTo == null || moveTo.id == id || moveTo.projectId != held.projectId) throw IssueSprintMoveToMissingException()
            if (moveTo.state == IssueSprintState.CLOSED) throw IssueSprintClosedException(moveTo.name)
        }
        val target = moveTo?.takeIf { unfinished == UnfinishedIssues.MOVE }
        var moved = 0
        if (unfinished != UnfinishedIssues.KEEP) {
            val closed = statuses.ensure(held.workspaceId).filter { it.closed }.map { it.key }.toSet()
            sprints.issuesIn(id).filterNot { it.status in closed }.forEach {
                it.sprintId = target?.id
                it.lastModifiedAt = OffsetDateTime.now()
                it.lastModifiedBy = actor
                issues.save(it)
                history.sprintChanged(it, held.name, target?.name, actor)
                moved += 1
            }
        }
        held.state = IssueSprintState.CLOSED
        held.closedAt = OffsetDateTime.now()
        sprints.save(held)
        audited(
            "Sprint ${held.name} closed" + when {
                moved == 0 -> ""
                target != null -> ", $moved unfinished moved to ${target.name}"
                else -> ", $moved unfinished moved to the backlog"
            },
        )
        sprints.redirectNew(id, target?.id)
    }

    /** Deletes it. Its issues are not touched beyond going to the backlog. */
    @Transactional
    fun remove(held: IssueSprint, actor: String, audited: (String) -> Unit) {
        val id = requireNotNull(held.id)
        sprints.issuesIn(id).forEach {
            it.sprintId = null
            issues.save(it)
            history.sprintChanged(it, held.name, null, actor)
        }
        audited("Sprint ${held.name} deleted")
        sprints.redirectNew(id, null)
        sprints.deleteById(id)
    }

    /** A name of its own among the project's open sprints; a closed one's may be used again. */
    private fun cleanName(projectId: Long, name: String, except: Long?): String {
        val called = name.trim()
        if (called.isEmpty() || called.length > NAME_MOST) throw IssueSprintNameInvalidException()
        val taken = sprints.findByProjectIdOrderByIdAsc(projectId)
            .any { it.id != except && it.state != IssueSprintState.CLOSED && it.name.equals(called, ignoreCase = true) }
        if (taken || called.equals(BACKLOG, ignoreCase = true)) throw IssueSprintNameTakenException(called)
        return called
    }

    private fun inOrder(startsOn: LocalDate?, endsOn: LocalDate?) {
        if (startsOn != null && endsOn != null && endsOn.isBefore(startsOn)) throw IssueSprintDatesException()
    }

    companion object {
        const val NAME_MOST = 120

        /** What an agent says for "no sprint", so no sprint may be called it. */
        const val BACKLOG = "backlog"
        private val ORDER = listOf(IssueSprintState.ACTIVE, IssueSprintState.PLANNED, IssueSprintState.CLOSED)
    }
}

class IssueSprintNotFoundException(val id: Long) : RuntimeException("This project has no sprint with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class IssueSprintUnknownException(val name: String, val known: List<String>) : RuntimeException(
    "There is no sprint called $name in this project; " +
        (if (known.isEmpty()) "it has none open" else "it has: ${known.joinToString(", ")}") + ". Say backlog for no sprint",
), Refusal {
    override val arguments get() = mapOf("name" to name, "known" to known)
}

class IssueSprintNameInvalidException :
    RuntimeException("A sprint needs a name, ${IssueSprints.NAME_MOST} characters at most")

class IssueSprintNameTakenException(val name: String) :
    RuntimeException("This project already has an open sprint called $name"), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class IssueSprintDatesException : RuntimeException("A sprint cannot end before it starts")

class IssueSprintDateInvalidException(val date: String) :
    RuntimeException("\"$date\" is not a date; write 2026-12-31"), Refusal {
    override val arguments get() = mapOf("date" to date)
}

class IssueSprintClosedException(val name: String) :
    RuntimeException("Sprint $name is closed, so nothing is put in it. Open it again first, or pick another"), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class IssueSprintMoveToMissingException :
    RuntimeException("Pick another open sprint of this project to move the unfinished issues to")
