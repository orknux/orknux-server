package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.usage.ReportWorkbook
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
import java.time.temporal.ChronoUnit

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
    private val address: InstallationAddress,
    private val web: WebProperties,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
    private val ranks: IssueBoardRankRepository,
    private val issueAPI: IssueAPI,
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
        return drawn(board)
    }

    /**
     * A card put at a place on a board: before or after another card of the
     * column it is going to, or at that column's end when neither is named. In
     * another column than its own it changes the issue's status as well - the
     * way `updateIssue` does, history and news included - so one drop is one
     * call and cannot half happen. Answers with the board as it is drawn now.
     */
    @MutationMapping
    @Transactional
    fun moveIssueOnBoard(
        @Argument boardId: Long,
        @Argument issueId: Long,
        @Argument status: String?,
        @Argument beforeIssueId: Long?,
        @Argument afterIssueId: Long?,
    ): IssueBoardDrawn {
        val board = boards.findByIdOrNull(boardId)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueBoardNotFoundException(boardId)
        val issue = issues.findByIdOrNull(issueId)?.takeIf { it.workspaceId == board.workspaceId } ?: throw IssueNotFoundException(issueId)
        if (beforeIssueId != null && afterIssueId != null) throw IssueBoardPositionInvalidException("Give the card to go before or the card to go after, not both")
        val anchor = beforeIssueId ?: afterIssueId
        if (anchor == issueId) throw IssueBoardPositionInvalidException("A card cannot be put next to itself")
        val wanted = status?.let { statuses.resolve(board.workspaceId, it).key } ?: issue.status

        val held = ranks.findByBoardId(requireNotNull(board.id))
        val byIssue = held.associateBy { it.issueId }
        val (spec, sort) = compiled(board.workspaceId, board.projectId, board.query)
        val found = issues.findAll(spec, PageRequest.of(0, MOST_CARDS, sort)).content
        val column = IssueRanks.inBoardOrder(found.filter { it.status == wanted && it.id != issueId }, { requireNotNull(it.id) }, held.associate { it.issueId to it.rankKey })
            .map { requireNotNull(it.id) }
        if (anchor != null && anchor !in column) throw IssueBoardCardNotHereException(anchor, wanted)
        val at = when {
            beforeIssueId != null -> column.indexOf(beforeIssueId)
            afterIssueId != null -> column.indexOf(afterIssueId) + 1
            else -> column.size
        }

        // Every card of the column has a rank before one is put between two of them: a column nobody has reordered holds none, and the first move writes them, in the order drawn, so nothing else shifts.
        val current = column.map { byIssue[it]?.rankKey }.toMutableList()
        if (current.any { it == null }) {
            var last: String? = null
            for (i in current.indices) {
                val had = current[i]
                val kept = had != null && (last == null || had > last)
                val rank = if (kept) had!! else IssueRanks.between(last, null).also { save(board, column[i], byIssue, it) }
                current[i] = rank
                last = rank
            }
        }
        val before = current.getOrNull(at - 1)
        val after = current.getOrNull(at)
        val placed = if (before != null && after != null && before >= after) {
            // Two cards sharing a rank, or out of order: the column is dealt out afresh, the card in its place.
            val order = column.toMutableList().also { it.add(at, issueId) }
            IssueRanks.spread(order.size).forEachIndexed { i, rank -> save(board, order[i], byIssue, rank) }
            null
        } else IssueRanks.between(before, after)
        if (placed != null) save(board, issueId, byIssue, placed)

        if (wanted != issue.status) issueAPI.updateIssue(issueId, IssueInput(null, null, null, wanted, null, null, null, null))
        audit.record(board.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Issue #${issue.number} moved on board ${board.name}")
        return drawn(board)
    }

    private fun save(board: IssueBoard, issueId: Long, byIssue: Map<Long, IssueBoardRank>, rank: String) {
        val row = byIssue[issueId]
        if (row != null) { row.rankKey = rank; ranks.save(row) } else ranks.save(IssueBoardRank(boardId = requireNotNull(board.id), issueId = issueId, rankKey = rank))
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

    /**
     * A board as a table: a row per issue its query finds - every one, not the
     * [MOST_CARDS] a board draws - in the board's order, which is by column and
     * then as the query sorts. Whoever may open the board may export it, and
     * the rows are what its query finds for them and nothing else. The
     * headings are the caller's, so a file reads in the language of the page
     * that asked for it; the English ones stand where none are sent.
     */
    @QueryMapping
    fun issueBoardExport(@Argument id: Long, @Argument columns: List<String>?): IssueBoardExport {
        val board = boards.findByIdOrNull(id)?.takeIf { access.canSee(it.workspaceId) } ?: throw IssueBoardNotFoundException(id)
        if (columns != null && columns.size != EXPORT_COLUMNS.size) {
            throw IllegalArgumentException("A board exports ${EXPORT_COLUMNS.size} columns: ${EXPORT_COLUMNS.joinToString(", ")}")
        }
        val (spec, sort) = compiled(board.workspaceId, board.projectId, board.query)
        if (issues.count(spec) > ReportWorkbook.MOST_ROWS) {
            throw IllegalArgumentException("A board exports at most ${ReportWorkbook.MOST_ROWS} issues - narrow its query")
        }
        val found = issues.findAll(spec, sort)
        val names = assigneeNames(board.workspaceId, found.mapNotNull { it.assignee })
        val byStatus = found.groupBy { it.status }
        val base = address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() }
        val rows = statuses.ensure(board.workspaceId).sortedBy { it.position }.flatMap { status ->
            byStatus[status.key].orEmpty().map { issue ->
                listOf(
                    issue.number.toString(),
                    issue.title,
                    issue.type?.name,
                    status.label,
                    issue.assignee?.let { held -> held.kind?.let { kind -> held.id?.let { id -> names[kind to id] } } },
                    issue.reporter,
                    issue.labels.sorted().joinToString(", "),
                    issue.createdAt.truncatedTo(ChronoUnit.SECONDS).toString(),
                    issue.lastModifiedAt.truncatedTo(ChronoUnit.SECONDS).toString(),
                    "$base/workspace/${board.workspaceId}/issues/${issue.number}",
                )
            }
        }
        audit.record(board.workspaceId, WorkspaceAuditCategory.WORKSPACE, "Board ${board.name} exported: ${rows.size} ${if (rows.size == 1) "issue" else "issues"}")
        return IssueBoardExport(board.name, columns ?: EXPORT_COLUMNS, rows)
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

    private fun drawn(saved: IssueBoard): IssueBoardDrawn {
        val workspaceId = saved.workspaceId
        val board = view(saved)
        val (spec, sort) = compiled(workspaceId, saved.projectId, saved.query)
        val found = issues.findAll(spec, PageRequest.of(0, MOST_CARDS, sort))
        val rankOf = ranks.findByBoardId(requireNotNull(saved.id)).associate { it.issueId to it.rankKey }
        val names = assigneeNames(workspaceId, found.content.mapNotNull { it.assignee })
        val byStatus = found.content.groupBy { it.status }
        val columns = statuses.ensure(workspaceId).sortedBy { it.position }.map { status ->
            val held = IssueRanks.inBoardOrder(byStatus[status.key].orEmpty(), { requireNotNull(it.id) }, rankOf)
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

        /** What an exported board's columns are called where the caller sends no headings of its own, and their order. */
        val EXPORT_COLUMNS = listOf("Number", "Title", "Type", "Status", "Assignee", "Reporter", "Labels", "Created", "Updated", "URL")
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

/**
 * A board exported: [rows] of text under [columns]. [workbook] is the same
 * table as .xlsx, written by the reports' writer and only when it is asked
 * for - a CSV is made from the rows and never pays for a workbook.
 */
class IssueBoardExport(val name: String, val columns: List<String>, val rows: List<List<String?>>) {
    val workbook: String get() = ReportWorkbook.encoded(name, columns, rows)
}

data class IssueQueryCheck(val valid: Boolean, val message: String?, val position: Int?, val count: Int?)

class IssueBoardNotFoundException(val id: Long) : RuntimeException("No board with id $id"), Refusal {
    override val arguments get() = mapOf("id" to id)
}

class IssueBoardNameInvalidException : RuntimeException("A board needs a name")

class IssueBoardPositionInvalidException(said: String) : RuntimeException(said)

class IssueBoardCardNotHereException(val issueId: Long, val status: String) :
    RuntimeException("Issue $issueId is not a card in the $status column of this board"), Refusal {
    override val arguments get() = mapOf("id" to issueId, "status" to status)
}

class IssueBoardNameTakenException(val name: String) : RuntimeException("There is already a board called $name"), Refusal {
    override val arguments get() = mapOf("name" to name)
}
