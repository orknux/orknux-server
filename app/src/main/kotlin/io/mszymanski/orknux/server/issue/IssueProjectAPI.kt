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

/**
 * Issues -> Projects: what a workspace's issues and boards belong to.
 *
 * Seeing the workspace is enough to read and to change them, as it is for a
 * board - a project is a way of keeping issues apart, not a setting of the
 * installation. Every rule is in [IssueProjects], which an agent's tools go
 * through as well, so the page and the tools cannot disagree about one.
 */
@Controller
class IssueProjectAPI(
    private val projects: IssueProjectRepository,
    private val service: IssueProjects,
    private val boards: IssueBoardRepository,
    private val issues: IssueRepository,
    private val sprints: IssueSprints,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    /** The workspace's projects, by name, with what each holds. Archived ones too unless asked not to. */
    @QueryMapping
    @Transactional
    fun issueProjects(@Argument workspaceId: Long, @Argument includeArchived: Boolean?): List<IssueProjectView> {
        val workspace = access.requireVisible(workspaceId)
        val held = service.ensure(workspaceId, workspace.name, me() ?: "system")
            .filter { includeArchived != false || !it.archived }
        val carried = service.issueCounts(workspaceId)
        return held.map { describe(it, carried[it.id] ?: 0L) }
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun issueProject(@Argument id: Long): IssueProjectView? {
        val held = projects.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return null
        return describe(held, issues.countByProjectId(id))
    }

    @MutationMapping
    @Transactional
    fun createIssueProject(@Argument workspaceId: Long, @Argument input: IssueProjectInput): IssueProjectView {
        val workspace = access.requireVisible(workspaceId)
        val made = service.create(
            workspace.id!!,
            workspace.name,
            name = input.name.orEmpty(),
            key = input.key,
            description = input.description,
            color = input.color,
            icon = input.icon,
            actor = me() ?: "system",
            audited = { audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, it) },
        )
        return describe(made, 0)
    }

    /** Renames it, or changes its key, description, colour or icon; what is absent is left alone. */
    @MutationMapping
    @Transactional
    fun updateIssueProject(@Argument id: Long, @Argument input: IssueProjectInput): IssueProjectView {
        val held = projects.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueProjectNotFoundException(id)
        val said: (String) -> Unit = { audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }
        input.newIssuesSprintId?.let { asked ->
            val sprint = asked.trim().ifEmpty { null }?.let { sprints.forFiling(held, it.toLongOrNull() ?: throw IssueSprintNotFoundException(0)) }
            if (sprint?.id != held.newIssuesSprintId) {
                held.newIssuesSprintId = sprint?.id
                said("New issues of project ${held.key} go to ${sprint?.let { "sprint ${it.name}" } ?: "the backlog"}")
            }
        }
        service.change(held, input.name, input.key, input.description, input.color, input.icon, said)
        return describe(held, issues.countByProjectId(id))
    }

    /** Archives it or brings it back. Never the last one open to filing. */
    @MutationMapping
    @Transactional
    fun archiveIssueProject(@Argument id: Long, @Argument archived: Boolean): IssueProjectView {
        val held = projects.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueProjectNotFoundException(id)
        service.archive(held, archived) { audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }
        return describe(held, issues.countByProjectId(id))
    }

    /** Deletes one that holds no issue; one that does is archived instead. */
    @MutationMapping
    @Transactional
    fun deleteIssueProject(@Argument id: Long): Boolean {
        val held = projects.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        service.remove(held) { audit.record(held.workspaceId, WorkspaceAuditCategory.WORKSPACE, it) }
        return true
    }

    private fun describe(project: IssueProject, carried: Long) = IssueProjectView(
        id = requireNotNull(project.id),
        workspaceId = project.workspaceId,
        key = project.key,
        name = project.name,
        description = project.description,
        color = project.color,
        icon = project.icon,
        archived = project.archived,
        issues = carried.toInt(),
        boards = boards.countByProjectId(requireNotNull(project.id)).toInt(),
        newIssuesSprintId = sprints.landing(project),
        createdBy = project.createdBy,
        createdAt = project.createdAt.toString(),
    )

    private fun me(): String? = SecurityContextHolder.getContext().authentication?.name
}

data class IssueProjectView(
    val id: Long,
    val workspaceId: Long,
    val key: String,
    val name: String,
    val description: String?,
    val color: String?,
    val icon: String?,
    val archived: Boolean,
    val issues: Int,
    val boards: Int,
    val newIssuesSprintId: Long?,
    val createdBy: String,
    val createdAt: String,
)

/** A project as an issue carries it: enough to draw `ORK #28` and the project's chip. */
data class IssueProjectRef(
    val id: Long,
    val key: String,
    val name: String,
    val color: String?,
    val icon: String?,
    val archived: Boolean,
)

data class IssueProjectInput(
    val name: String?,
    val key: String?,
    val description: String?,
    val color: String?,
    val icon: String?,
    /** The sprint new issues land in; empty is the backlog, absent leaves it alone. */
    val newIssuesSprintId: String? = null,
)
