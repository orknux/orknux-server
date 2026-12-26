package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.issue.IssueBoard
import io.mszymanski.orknux.server.issue.IssueBoardAPI
import io.mszymanski.orknux.server.issue.IssueBoardRepository
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjectAPI
import io.mszymanski.orknux.server.issue.IssueProjectInput
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatusAPI
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * The orknux_* tools for projects and boards: what the Issues > Projects page
 * and a project's Board tab do, for an agent or an MCP client.
 *
 * Every write goes through the page's own controllers and services -
 * [IssueProjects], [IssueBoardAPI], [IssueStatusAPI] - so the rules, the
 * refusals and the audit lines are the page's, and a board an agent made is
 * one the page opens. All but [PROJECTS], [BOARDS] and [BOARD] write, so
 * they are offered only where the scope may write.
 *
 * A board's columns are the workspace's issue statuses: adding, renaming,
 * reordering or removing a column is doing that to a status, which is what
 * moving a card between columns means too. Changing the statuses is something
 * the workspace's administrators do, and it is refused to anybody else in the
 * words the page uses.
 */
@Service
class ProjectBoardTools(
    private val projects: IssueProjects,
    private val sprints: io.mszymanski.orknux.server.issue.IssueSprints,
    private val boards: IssueBoardRepository,
    private val issues: IssueRepository,
    private val statuses: IssueStatusCatalogue,
    private val workspaces: WorkspaceRepository,
    private val mapper: ObjectMapper,
    @param:Lazy private val projectApi: IssueProjectAPI,
    @param:Lazy private val boardApi: IssueBoardAPI,
    @param:Lazy private val statusApi: IssueStatusAPI,
    @param:Lazy private val issueTools: IssueTools,
    private val audit: io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder,
) {

    fun handles(name: String): Boolean = name in ALL

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = PROJECTS,
                description = "The projects this workspace's issues and boards belong to: key, name, description, how many issues " +
                    "and boards each holds, whether it is archived, and its open sprints. A project's key is shown beside an issue's number (ORK #28).",
                parameters = listOf(ToolParameterSpec("include_archived", "true to list archived projects too; false by default.", required = false)),
            ),
        )
        add(
            ToolSpec(
                name = BOARDS,
                description = "The boards of one project, or of the whole workspace: name, project, query, the columns and how many " +
                    "issues each holds. A board lives in one project and shows that project's issues; its query narrows them further.",
                parameters = listOf(ToolParameterSpec(PROJECT, "Only this project's boards, by key, name or id.", required = false)),
            ),
        )
        add(
            ToolSpec(
                name = BOARD,
                description = "One board: its project, its query, and its columns with the cards in each (number, title, type, labels, assignee).",
                parameters = listOf(ToolParameterSpec(BOARD_ARG, "The board's name, or its id.", required = true)),
            ),
        )
        if (!scope.mayWrite) return@buildList
        add(
            ToolSpec(
                name = CREATE_PROJECT,
                description = "Makes a project in this workspace - a way of keeping issues apart, like \"Desktop\" and \"Website\". " +
                    "Its key is 2 to 10 capital letters, unique here.",
                parameters = listOf(
                    ToolParameterSpec("name", "What it is called.", required = true),
                    ToolParameterSpec("key", "Its key, capital letters only, like ORK. Made from the name when left out.", required = false),
                    ToolParameterSpec("description", "What the project is for.", required = false),
                    ToolParameterSpec("color", "A CSS colour such as #4f7fc4.", required = false),
                    ToolParameterSpec("icon", "The name of an icon, like folder.", required = false),
                ),
            ),
        )
        add(
            ToolSpec(
                name = CREATE_BOARD,
                description = "Makes a board in a project. It shows that project's issues; the query only narrows them, and " +
                    "`project = ...` is implied and never typed. Written like Jira's JQL: `status in (Open, \"In progress\") AND labels = p1`.",
                parameters = listOf(
                    ToolParameterSpec("name", "What it is called; unique in the workspace.", required = true),
                    ToolParameterSpec(PROJECT, "The project to make it in, by key, name or id. The default project when left out.", required = false),
                    ToolParameterSpec("query", "What narrows its issues; blank is every issue of the project.", required = false),
                ),
            ),
        )
        add(
            ToolSpec(
                name = UPDATE_BOARD,
                description = "Renames a board, moves it to another project, or changes its query. What is left out is left alone.",
                parameters = listOf(
                    ToolParameterSpec(BOARD_ARG, "The board's name, or its id.", required = true),
                    ToolParameterSpec("name", "A new name.", required = false),
                    ToolParameterSpec(PROJECT, "Moves it to this project, by key, name or id.", required = false),
                    ToolParameterSpec("query", "A new query; an empty string clears it.", required = false),
                ),
            ),
        )
        add(
            ToolSpec(
                name = DELETE_BOARD,
                description = "Removes a board. Its issues are not touched: a board only holds a query.",
                parameters = listOf(ToolParameterSpec(BOARD_ARG, "The board's name, or its id.", required = true)),
            ),
        )
        add(
            ToolSpec(
                name = BOARD_COLUMNS,
                description = "Manages the columns of the workspace's boards, which are its issue statuses: `add` one, `rename` one, " +
                    "`reorder` them all, or `remove` one that no issue holds. Reading them is what `orknux_board` does. " +
                    "Changing statuses is for a workspace administrator.",
                parameters = listOf(
                    ToolParameterSpec("action", "add, rename, reorder or remove.", required = true),
                    ToolParameterSpec("column", "The column, by its status key or its label - for rename and remove.", required = false),
                    ToolParameterSpec("key", "For add: the new status key, capital letters, digits and underscores, like WONTFIX.", required = false),
                    ToolParameterSpec("label", "For add and rename: what the column is called.", required = false),
                    ToolParameterSpec("color", "For add: a CSS colour.", required = false),
                    ToolParameterSpec("order", "For reorder: every column's key, comma separated, in the order wanted.", required = false),
                ),
            ),
        )
        add(
            ToolSpec(
                name = MOVE_ISSUE,
                description = "Moves an issue's card on a board to a column, which sets the issue's status to it. The issue has to be one " +
                    "the board shows. A position within the column is not kept yet.",
                parameters = listOf(
                    ToolParameterSpec(BOARD_ARG, "The board's name, or its id.", required = true),
                    ToolParameterSpec("issue", "The issue's number.", required = true),
                    ToolParameterSpec("column", "The column, by its status key or its label.", required = true),
                ),
            ),
        )
    }

    fun run(scope: OrknuxScope, name: String, arguments: String): String = try {
        when (name) {
            PROJECTS -> listProjects(scope, arguments)
            BOARDS -> listBoards(scope, arguments)
            BOARD -> oneBoard(scope, arguments)
            else -> if (!scope.mayWrite) refuse("This conversation may read what is here, but not change it") else when (name) {
                CREATE_PROJECT -> createProject(scope, arguments)
                CREATE_BOARD -> createBoard(scope, arguments)
                UPDATE_BOARD -> updateBoard(scope, arguments)
                DELETE_BOARD -> deleteBoard(scope, arguments)
                BOARD_COLUMNS -> columns(scope, arguments)
                MOVE_ISSUE -> moveIssue(scope, arguments)
                else -> refuse("There is no tool called $name")
            }
        }
    } catch (refused: RuntimeException) {
        // The page's own refusals, in the page's words; anything else is a fault and goes on up.
        if (refused is Refused || refused is io.mszymanski.orknux.server.graphql.Refusal ||
            refused is io.mszymanski.orknux.server.issue.IssueQueryInvalidException ||
            refused is io.mszymanski.orknux.server.issue.IssueProjectNameInvalidException ||
            refused is io.mszymanski.orknux.server.issue.IssueBoardNameInvalidException ||
            refused is io.mszymanski.orknux.server.issue.IssueStatusLabelInvalidException
        ) {
            refuse(refused.message.orEmpty())
        } else {
            throw refused
        }
    }

    private class Refused(said: String) : RuntimeException(said)

    private fun listProjects(scope: OrknuxScope, arguments: String): String {
        val all = flag(arguments, "include_archived") == true
        val workspace = workspaces.findById(scope.workspaceId).orElse(null)
        val held = projects.ensure(scope.workspaceId, workspace?.name ?: "Workspace").filter { all || !it.archived }
        val carried = projects.issueCounts(scope.workspaceId)
        return mapper.writeValueAsString(
            mapOf(
                "projects" to held.sortedBy { it.name.lowercase() }.map {
                    mapOf(
                        "key" to it.key,
                        "name" to it.name,
                        "description" to it.description,
                        "archived" to it.archived,
                        "issues" to (carried[it.id] ?: 0L),
                        "boards" to projects.boardCount(requireNotNull(it.id)),
                        "sprints" to sprints.of(requireNotNull(it.id)).filter { sprint -> sprint.state != io.mszymanski.orknux.server.issue.IssueSprintState.CLOSED }.map { sprint ->
                            mapOf(
                                "name" to sprint.name,
                                "state" to sprint.state.name,
                                "goal" to sprint.goal,
                                "starts_on" to sprint.startsOn?.toString(),
                                "ends_on" to sprint.endsOn?.toString(),
                            )
                        },
                        "new_issues_go_to" to (sprints.landing(it)?.let { id -> sprints.inWorkspace(scope.workspaceId, id)?.name } ?: "backlog"),
                    )
                },
            ),
        )
    }

    private fun createProject(scope: OrknuxScope, arguments: String): String {
        val name = text(arguments, "name") ?: return refuse("What is the project called?")
        val workspace = workspaces.findById(scope.workspaceId).orElseThrow()
        val made = projects.create(
            scope.workspaceId,
            workspace.name,
            name = name,
            key = text(arguments, "key"),
            description = text(arguments, "description"),
            color = text(arguments, "color"),
            icon = text(arguments, "icon"),
            actor = actor(scope),
            audited = { audited(scope, it) },
        )
        return mapper.writeValueAsString(mapOf("created" to made.key, "name" to made.name, "workspace" to workspace.name))
    }

    private fun listBoards(scope: OrknuxScope, arguments: String): String {
        val project = text(arguments, PROJECT)?.let { projects.match(scope.workspaceId, it) }
        val held = boards.findByWorkspaceIdOrderByNameAsc(scope.workspaceId).filter { project == null || it.projectId == project.id }
        val keys = projects.of(scope.workspaceId).associate { it.id to it.key }
        return mapper.writeValueAsString(
            mapOf(
                "boards" to held.map { board ->
                    val drawn = boardApi.issueBoard(requireNotNull(board.id))
                    mapOf(
                        "id" to board.id,
                        "name" to board.name,
                        "project" to keys[board.projectId],
                        "query" to board.query,
                        "total" to drawn.total,
                        "columns" to drawn.columns.map { mapOf("column" to it.status, "label" to it.label, "issues" to it.total) },
                    )
                },
            ),
        )
    }

    private fun oneBoard(scope: OrknuxScope, arguments: String): String {
        val board = boardAsked(scope, arguments)
        val drawn = boardApi.issueBoard(requireNotNull(board.id))
        return mapper.writeValueAsString(
            mapOf(
                "id" to board.id,
                "name" to board.name,
                "project" to drawn.board.project?.key,
                "query" to board.query,
                "total" to drawn.total,
                "cut" to drawn.cut,
                "columns" to drawn.columns.map { column ->
                    mapOf(
                        "column" to column.status,
                        "label" to column.label,
                        "closed" to column.closed,
                        "issues" to column.total,
                        "cards" to column.issues.map {
                            mapOf(
                                "number" to it.number,
                                "title" to it.title,
                                "type" to it.type,
                                "labels" to it.labels,
                                "assignee" to it.assignee,
                            )
                        },
                    )
                },
            ),
        )
    }

    private fun createBoard(scope: OrknuxScope, arguments: String): String {
        val name = text(arguments, "name") ?: return refuse("What is the board called?")
        val project = text(arguments, PROJECT)?.let { projects.match(scope.workspaceId, it) }
        val made = boardApi.createIssueBoard(scope.workspaceId, name, text(arguments, "query").orEmpty(), project?.id)
        return mapper.writeValueAsString(mapOf("created" to made.name, "id" to made.id, "project" to made.project?.key))
    }

    private fun updateBoard(scope: OrknuxScope, arguments: String): String {
        val board = boardAsked(scope, arguments)
        val project = text(arguments, PROJECT)?.let { projects.match(scope.workspaceId, it) }
        val node = mapper.readTree(arguments)
        val query = if (node.has("query") && node.get("query").isString) node.get("query").stringValue() else board.query
        val saved = boardApi.updateIssueBoard(requireNotNull(board.id), text(arguments, "name") ?: board.name, query, project?.id)
        return mapper.writeValueAsString(mapOf("updated" to saved.name, "id" to saved.id, "project" to saved.project?.key, "query" to saved.query))
    }

    private fun deleteBoard(scope: OrknuxScope, arguments: String): String {
        val board = boardAsked(scope, arguments)
        boardApi.deleteIssueBoard(requireNotNull(board.id))
        return mapper.writeValueAsString(mapOf("deleted" to board.name))
    }

    private fun columns(scope: OrknuxScope, arguments: String): String {
        val action = text(arguments, "action")?.lowercase() ?: return refuse("Which action? add, rename, reorder or remove.")
        val held = statuses.ensure(scope.workspaceId)
        fun column(): io.mszymanski.orknux.server.issue.IssueStatusDefinition {
            val asked = text(arguments, "column") ?: throw Refused("Which column? Give its status key or its label.")
            return held.firstOrNull { it.key.equals(asked, true) || it.label.equals(asked, true) }
                ?: throw Refused("There is no column \"$asked\"; the columns are ${held.joinToString(", ") { it.key }}")
        }
        when (action) {
            "add" -> {
                val key = text(arguments, "key") ?: throw Refused("What is the new status key? Capital letters, like WONTFIX.")
                statusApi.addIssueStatus(scope.workspaceId, key, text(arguments, "label") ?: key.trim(), text(arguments, "color"))
            }
            "rename" -> statusApi.updateIssueStatus(
                requireNotNull(column().id),
                text(arguments, "label") ?: throw Refused("What should the column be called?"),
                null,
                null,
            )
            "remove" -> statusApi.removeIssueStatus(requireNotNull(column().id))
            "reorder" -> {
                val wanted = text(arguments, "order")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
                    ?: throw Refused("In what order? Give every column's key, comma separated.")
                val ids = wanted.map { word ->
                    held.firstOrNull { it.key.equals(word, true) || it.label.equals(word, true) }?.id
                        ?: throw Refused("There is no column \"$word\"; the columns are ${held.joinToString(", ") { it.key }}")
                }
                statusApi.reorderIssueStatuses(scope.workspaceId, ids.map { requireNotNull(it) })
            }
            else -> throw Refused("The action is add, rename, reorder or remove, not $action")
        }
        return mapper.writeValueAsString(
            mapOf("columns" to statuses.of(scope.workspaceId).map { mapOf("column" to it.key, "label" to it.label, "closed" to it.closed) }),
        )
    }

    private fun moveIssue(scope: OrknuxScope, arguments: String): String {
        val board = boardAsked(scope, arguments)
        val number = text(arguments, "issue")?.removePrefix("#")?.toIntOrNull()
            ?: number(arguments, "issue")?.toInt()
            ?: return refuse("Which issue? Give its number.")
        val held = issues.findByWorkspaceIdAndNumber(scope.workspaceId, number) ?: return refuse("There is no issue #$number here")
        // Only a card on the board: the issue has to be in the board's project.
        if (held.projectId != board.projectId) {
            return refuse("Issue #$number is not in the project of board ${board.name}, so it is not a card on it")
        }
        val column = text(arguments, "column") ?: return refuse("Which column? Give its status key or its label.")
        val status = statuses.of(scope.workspaceId).firstOrNull { it.key.equals(column, true) || it.label.equals(column, true) }
            ?: return refuse("There is no column \"$column\"; the columns are ${statuses.of(scope.workspaceId).joinToString(", ") { it.key }}")
        // The same write, news and audit as every other change of status.
        val answered = issueTools.setStatus(scope, mapper.writeValueAsString(mapOf("issue" to number, "status" to status.key)))
        return if (answered.contains("\"error\"")) answered else mapper.writeValueAsString(mapOf("issue" to number, "board" to board.name, "column" to status.key))
    }

    private fun boardAsked(scope: OrknuxScope, arguments: String): IssueBoard {
        val asked = text(arguments, BOARD_ARG) ?: number(arguments, BOARD_ARG)?.toString() ?: throw Refused("Which board? Give its name or id.")
        val here = boards.findByWorkspaceIdOrderByNameAsc(scope.workspaceId)
        return here.firstOrNull { it.name.equals(asked.trim(), true) }
            ?: asked.trim().toLongOrNull()?.let { id -> here.firstOrNull { it.id == id } }
            ?: throw Refused("There is no board \"$asked\" here; it has: ${here.joinToString(", ") { it.name }}")
    }

    private fun audited(scope: OrknuxScope, message: String) {
        audit.recordAutomated(scope.workspaceId, io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory.WORKSPACE, message, actor(scope))
    }

    private fun actor(scope: OrknuxScope): String =
        scope.actor?.trim()?.takeIf { it.isNotEmpty() }
            ?: org.springframework.security.core.context.SecurityContextHolder.getContext().authentication?.name
            ?: "orknux"

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    private fun text(arguments: String, name: String): String? = runCatching {
        mapper.readTree(arguments).path(name).stringValue()?.takeIf { it.isNotBlank() }?.trim()
    }.getOrNull()

    private fun number(arguments: String, name: String): Long? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        if (node.isNumber) node.asLong() else node.stringValue()?.trim()?.toLongOrNull()
    }.getOrNull()

    private fun flag(arguments: String, name: String): Boolean? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        if (node.isBoolean) node.asBoolean() else node.stringValue()?.trim()?.lowercase()?.let { it == "true" }
    }.getOrNull()

    companion object {
        const val PROJECTS = "orknux_projects"
        const val CREATE_PROJECT = "orknux_create_project"
        const val BOARDS = "orknux_boards"
        const val BOARD = "orknux_board"
        const val CREATE_BOARD = "orknux_create_board"
        const val UPDATE_BOARD = "orknux_update_board"
        const val DELETE_BOARD = "orknux_delete_board"
        const val BOARD_COLUMNS = "orknux_board_columns"
        const val MOVE_ISSUE = "orknux_move_issue_on_board"

        private const val PROJECT = "project"
        private const val BOARD_ARG = "board"

        val ALL = setOf(PROJECTS, CREATE_PROJECT, BOARDS, BOARD, CREATE_BOARD, UPDATE_BOARD, DELETE_BOARD, BOARD_COLUMNS, MOVE_ISSUE)

        /** Off until an owner turns it on for an agent: a deleted board is its name and query, gone. */
        val STARTS_HIDDEN = setOf(DELETE_BOARD)
    }
}
