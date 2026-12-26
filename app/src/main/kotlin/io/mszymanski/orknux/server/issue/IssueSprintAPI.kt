package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * A project's sprints. Seeing the workspace is enough to read and to change
 * them, as it is for the project itself; the rules are in [IssueSprints].
 */
@Controller
class IssueSprintAPI(
    private val sprints: IssueSprintRepository,
    private val service: IssueSprints,
    private val projects: IssueProjectRepository,
    private val statuses: IssueStatusCatalogue,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    @QueryMapping
    @Transactional
    fun issueSprints(@Argument projectId: Long): List<IssueSprintView> {
        val project = visible(projectId)
        val counts = service.counts(projectId)
        val closed = closedStatuses(project.workspaceId)
        return service.of(projectId).map { describe(it, counts[it.id].orEmpty(), closed) }
    }

    @MutationMapping
    @Transactional
    fun createIssueSprint(@Argument projectId: Long, @Argument input: IssueSprintInput): IssueSprintView {
        val project = visible(projectId)
        if (project.archived) throw IssueProjectArchivedException(project.key)
        val made = service.create(
            project, input.name.orEmpty(), input.goal, date(input.startsOn), date(input.endsOn), me(), audited(project.workspaceId),
        )
        return describe(made)
    }

    /** Changes its name, goal or dates; absent leaves a field alone and an empty string clears it. */
    @MutationMapping
    @Transactional
    fun updateIssueSprint(@Argument id: Long, @Argument input: IssueSprintInput): IssueSprintView {
        val held = held(id)
        service.change(
            held,
            input.name ?: held.name,
            input.goal ?: held.goal,
            if (input.startsOn == null) held.startsOn else date(input.startsOn),
            if (input.endsOn == null) held.endsOn else date(input.endsOn),
            audited(held.workspaceId),
        )
        return describe(held)
    }

    /** Starts a planned sprint, or opens a closed one again. */
    @MutationMapping
    @Transactional
    fun startIssueSprint(@Argument id: Long): IssueSprintView {
        val held = held(id)
        service.start(held, audited(held.workspaceId))
        return describe(held)
    }

    @MutationMapping
    @Transactional
    fun closeIssueSprint(@Argument id: Long, @Argument unfinished: UnfinishedIssues, @Argument moveTo: Long?): IssueSprintView {
        val held = held(id)
        val target = moveTo?.let { service.inWorkspace(held.workspaceId, it) ?: throw IssueSprintNotFoundException(it) }
        service.close(held, unfinished, target, me(), audited(held.workspaceId))
        return describe(held(id))
    }

    @MutationMapping
    @Transactional
    fun deleteIssueSprint(@Argument id: Long): Boolean {
        val held = sprints.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        service.remove(held, me(), audited(held.workspaceId))
        return true
    }

    private fun visible(projectId: Long): IssueProject =
        projects.findByIdOrNull(projectId)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueProjectNotFoundException(projectId)

    private fun held(id: Long): IssueSprint =
        sprints.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueSprintNotFoundException(id)

    private fun date(given: String?): LocalDate? = given?.trim()?.ifEmpty { null }
        ?.let { runCatching { LocalDate.parse(it) }.getOrElse { _ -> throw IssueSprintDateInvalidException(it) } }

    private fun closedStatuses(workspaceId: Long): Set<String> =
        statuses.ensure(workspaceId).filter { it.closed }.map { it.key }.toSet()

    private fun describe(sprint: IssueSprint): IssueSprintView =
        describe(sprint, service.counts(sprint.projectId)[sprint.id].orEmpty(), closedStatuses(sprint.workspaceId))

    private fun describe(sprint: IssueSprint, counts: List<IssueSprintCount>, closed: Set<String>) = IssueSprintView(
        id = requireNotNull(sprint.id),
        projectId = sprint.projectId,
        name = sprint.name,
        goal = sprint.goal,
        startsOn = sprint.startsOn?.toString(),
        endsOn = sprint.endsOn?.toString(),
        state = sprint.state,
        issues = counts.sumOf { it.issues }.toInt(),
        closedIssues = counts.filter { it.status in closed }.sumOf { it.issues }.toInt(),
        createdBy = sprint.createdBy,
        createdAt = sprint.createdAt.toString(),
        startedAt = sprint.startedAt?.toString(),
        closedAt = sprint.closedAt?.toString(),
    )

    private fun audited(workspaceId: Long): (String) -> Unit = { audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }

    private fun me(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

data class IssueSprintView(
    val id: Long,
    val projectId: Long,
    val name: String,
    val goal: String?,
    val startsOn: String?,
    val endsOn: String?,
    val state: IssueSprintState,
    val issues: Int,
    val closedIssues: Int,
    val createdBy: String,
    val createdAt: String,
    val startedAt: String?,
    val closedAt: String?,
)

/** A sprint as an issue carries it. */
data class IssueSprintRef(val id: Long, val name: String, val state: IssueSprintState)

data class IssueSprintInput(
    val name: String?,
    val goal: String?,
    val startsOn: String?,
    val endsOn: String?,
)
