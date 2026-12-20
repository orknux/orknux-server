package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Pageable
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * Issues -> Boards: a board's columns and cards, a query checked as it is
 * typed, and the boards themselves. Moving a card is `updateIssue` with a
 * status, so a board writes nothing of its own but its name and query.
 */
@Controller
class IssueBoardAPI(
    private val boards: IssueBoardRepository,
    private val projects: IssueProjects,
    private val issues: IssueRepository,
    private val types: IssueTypeRepository,
    private val statuses: IssueStatusCatalogue,
    private val users: AppUserRepository,
    private val agents: AgentRepository,
    private val models: ModelService,
    private val installation: InstallationSettings,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    /** For building a query's filter once without running it, so a word that names nothing is refused before anything is read. */
    private val entities: jakarta.persistence.EntityManager,
) {

    @QueryMapping
    @Transactional(readOnly = true)
    fun issueBoards(@Argument workspaceId: Long, @Argument projectId: Long?): List<IssueBoardView> {
        access.requireVisible(workspaceId)
        val held = boards.findByWorkspaceIdOrderByNameAsc(workspaceId).filter { projectId == null || it.projectId == projectId }
        return held.map(::view)
    }

    /** One board, drawn: a column per status, each with the cards the query finds in it. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun issueBoard(@Argument id: Long): IssueBoardDrawn {
        val board = boards.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueBoardNotFoundException(id)
        return drawn(board.workspaceId, board.projectId, board.query, view(board))
    }

    /** A query as typed: whether it reads, and how many issues it finds - for the editor, before anything is saved. */
    @QueryMapping
    @Transactional(readOnly = true)
    fun checkIssueQuery(@Argument workspaceId: Long, @Argument query: String, @Argument projectId: Long?): IssueQueryCheck {
        access.requireVisible(workspaceId)
        return try {
            val (spec, _) = compiled(workspaceId, projectId?.let { projects.inWorkspace(workspaceId, it)?.id ?: throw IssueProjectNotFoundException(it) }, query)
            IssueQueryCheck(valid = true, message = null, position = null, count = issues.count(spec).toInt())
        } catch (refused: IssueQueryInvalidException) {
            IssueQueryCheck(valid = false, message = refused.said, position = refused.position + 1, count = null)
        }
    }

    @MutationMapping
    @Transactional
    fun createIssueBoard(@Argument workspaceId: Long, @Argument name: String, @Argument query: String, @Argument projectId: Long?): IssueBoardView {
        val workspace = access.requireVisible(workspaceId)
        // Made from inside a project it asks for nothing more; from outside, it goes to the default one.
        val project = projectId?.let { projects.inWorkspace(workspaceId, it) ?: throw IssueProjectNotFoundException(it) }
            ?: projects.default(workspaceId, workspace.name)
        val named = name.trim().ifEmpty { throw IssueBoardNameInvalidException() }.take(NAME_MOST)
        if (boards.findByWorkspaceIdAndNameIgnoreCase(workspaceId, named) != null) throw IssueBoardNameTakenException(named)
        compiled(workspaceId, project.id, query)
        val saved = boards.save(IssueBoard(workspaceId = workspaceId, name = named, query = query.trim(), projectId = project.id, createdBy = me() ?: "system"))
        audit.record(workspaceId, WorkspaceAuditCategory.WORKSPACE, "Board $named added to project ${project.key}")
        return view(saved)
    }

    @MutationMapping
    @Transactional
    fun updateIssueBoard(@Argument id: Long, @Argument name: String, @Argument query: String, @Argument projectId: Long?): IssueBoardView {
        val board = boards.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueBoardNotFoundException(id)
        val named = name.trim().ifEmpty { throw IssueBoardNameInvalidException() }.take(NAME_MOST)
        boards.findByWorkspaceIdAndNameIgnoreCase(board.workspaceId, named)?.takeIf { it.id != board.id }?.let { throw IssueBoardNameTakenException(named) }
        val projectWas = board.projectId
        val project = projectId?.let { projects.inWorkspace(board.workspaceId, it) ?: throw IssueProjectNotFoundException(it) }
        compiled(board.workspaceId, project?.id ?: board.projectId, query)
        board.name = named
        board.query = query.trim()
        project?.let { board.projectId = it.id }
        board.updatedAt = OffsetDateTime.now()
        val saved = boards.save(board)
        audit.record(board.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Board $named changed")
        if (project != null && project.id != projectWas) {
            audit.record(board.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Board $named moved to project ${project.key}")
        }
        return view(saved)
    }

    @MutationMapping
    fun deleteIssueBoard(@Argument id: Long): Boolean {
        val board = boards.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: return false
        boards.delete(board)
        audit.record(board.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Board ${board.name} removed")
        return true
    }

    private fun view(board: IssueBoard) = IssueBoardView(
        board,
        board.projectId?.let { projects.inWorkspace(board.workspaceId, it) }?.let {
            IssueProjectRef(requireNotNull(it.id), it.key, it.name, it.color, it.icon, it.archived)
        },
    )

    private fun drawn(workspaceId: Long, projectId: Long?, query: String, board: IssueBoardView): IssueBoardDrawn {
        val (spec, sort) = compiled(workspaceId, projectId, query)
        val found = issues.findAll(spec, PageRequest.of(0, MOST_CARDS, sort))
        val names = assigneeNames(workspaceId, found.content.mapNotNull { it.assignee })
        val byStatus = found.content.groupBy { it.status }
        val columns = statuses.ensure(workspaceId).sortedBy { it.position }.map { status ->
            val held = byStatus[status.key].orEmpty()
            IssueBoardColumn(status.key, status.label, status.color, status.closed, held.size, held.map { card(it, names) })
        }
        return IssueBoardDrawn(board, columns, found.totalElements.toInt(), found.totalElements > MOST_CARDS)
    }

    /**
     * The query read and its words checked: the filter is built once against
     * a query that is never run, because a word naming nothing - a status the
     * workspace has not got - is only found while it is built, and found
     * inside the database call it said nothing a person could read.
     */
    private fun compiled(workspaceId: Long, projectId: Long?, query: String): Pair<org.springframework.data.jpa.domain.Specification<Issue>, org.springframework.data.domain.Sort> {
        val compiled = IssueQuery.parse(query).compile(scope(workspaceId, projectId))
        val builder = entities.criteriaBuilder
        val dry = builder.createQuery(Issue::class.java)
        compiled.first.toPredicate(dry.from(Issue::class.java), dry, builder)
        return compiled
    }

    private fun card(issue: Issue, names: Map<Pair<AssigneeKind, String>, String>) = IssueCard(
        id = requireNotNull(issue.id),
        number = issue.number,
        title = issue.title,
        status = issue.status,
        type = issue.type?.name,
        labels = issue.labels.sorted(),
        assignee = issue.assignee?.let { held -> held.kind?.let { kind -> held.id?.let { id -> names[kind to id] } } },
        assigneeKind = issue.assignee?.kind,
        updatedAt = issue.lastModifiedAt.toString(),
    )

    private fun assigneeNames(workspaceId: Long, held: List<Assignee>): Map<Pair<AssigneeKind, String>, String> {
        val wanted = held.mapNotNull { one -> one.kind?.let { kind -> one.id?.let { id -> kind to id } } }.toSet()
        val people = users.findAllById(wanted.filter { it.first == AssigneeKind.USER }.mapNotNull { it.second.toLongOrNull() })
            .associate { (AssigneeKind.USER to requireNotNull(it.id).toString()) to it.displayName }
        val theirAgents = agents.findAllById(wanted.filter { it.first == AssigneeKind.AGENT }.mapNotNull { it.second.toLongOrNull() })
            .associate { (AssigneeKind.AGENT to requireNotNull(it.id).toString()) to it.name }
        val theirModels = wanted.filter { it.first == AssigneeKind.MODEL }
            .mapNotNull { key -> key.second.toLongOrNull()?.let { models.model(it) }?.let { key to it.name } }.toMap()
        return people + theirAgents + theirModels
    }

    /** How the query's words become this workspace's statuses, types and people. */
    private fun scope(workspaceId: Long, boardProject: Long?): IssueQuery.Scope {
        val held = statuses.ensure(workspaceId)
        val typed = types.findByWorkspaceIdOrderByNameAsc(workspaceId)
        val asking = me()
        return object : IssueQuery.Scope {
            override val workspaceId = workspaceId
            override val projectId = boardProject
            override fun project(word: String) = projects.find(workspaceId, word)?.id
            override val zone = installation.workingZone()
            override val now: OffsetDateTime = OffsetDateTime.now()
            override fun status(word: String) =
                held.firstOrNull { it.key.equals(word.trim(), true) || it.label.equals(word.trim(), true) || it.key.replace('_', ' ').equals(word.trim(), true) }?.key
            override fun type(word: String) = typed.firstOrNull { it.name.equals(word.trim(), true) }?.id
            override fun people(name: String): List<Pair<AssigneeKind, String>> {
                val wanted = name.trim()
                val everybody = users.findAll()
                val people = everybody.filter { it.username.equals(wanted, true) || it.displayName.equals(wanted, true) }
                    .ifEmpty { everybody.filter { it.displayName.contains(wanted, true) } }
                    .map { AssigneeKind.USER to requireNotNull(it.id).toString() }
                val workspaceAgents = agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content
                val theirAgents = workspaceAgents.filter { it.name.equals(wanted, true) }
                    .ifEmpty { workspaceAgents.filter { it.name.contains(wanted, true) } }
                    .map { AssigneeKind.AGENT to requireNotNull(it.id).toString() }
                val theirModels = models.models(workspaceId).filter { it.name.equals(wanted, true) }
                    .map { AssigneeKind.MODEL to it.id.toString() }
                return people + theirAgents + theirModels
            }
            override fun me(): Pair<Pair<AssigneeKind, String>?, String?> {
                val user = asking?.let { users.findByUsername(it) }
                return user?.id?.let { AssigneeKind.USER to it.toString() } to asking
            }
        }
    }

    private fun me(): String? = SecurityContextHolder.getContext().authentication?.name

    private companion object {
        const val NAME_MOST = 120

        /** A board draws this many cards at most; past it, it says so and the query should narrow. */
        const val MOST_CARDS = 500
    }
}

class IssueBoardView(board: IssueBoard, val project: IssueProjectRef? = null) {
    val id: Long = requireNotNull(board.id)
    val workspaceId: Long = board.workspaceId
    val projectId: Long? = board.projectId
    val name: String = board.name
    val query: String = board.query
    val createdBy: String = board.createdBy
}

data class IssueBoardDrawn(val board: IssueBoardView, val columns: List<IssueBoardColumn>, val total: Int, val cut: Boolean)

data class IssueBoardColumn(val status: String, val label: String, val color: String?, val closed: Boolean, val total: Int, val issues: List<IssueCard>)

data class IssueCard(
    val id: Long,
    val number: Int,
    val title: String,
    val status: String,
    val type: String?,
    val labels: List<String>,
    val assignee: String?,
    val assigneeKind: AssigneeKind?,
    val updatedAt: String,
)

data class IssueQueryCheck(val valid: Boolean, val message: String?, val position: Int?, val count: Int?)

class IssueBoardNotFoundException(val id: Long) : RuntimeException("No board with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class IssueBoardNameInvalidException : RuntimeException("A board needs a name")

class IssueBoardNameTakenException(val name: String) : RuntimeException("There is already a board called $name"), Refusal {
    override val arguments get() = mapOf("name" to name)
}
