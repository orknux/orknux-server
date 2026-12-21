package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.server.issue.IssueQuery
import io.mszymanski.orknux.server.issue.IssueQueryInvalidException

/** One row of the condition builder: field, operator, value(s). `currentUser()` and `EMPTY` are written as such. */
data class ConditionRow(val field: String, val op: String, val values: List<String>)

/** A group of the builder: matched on All (AND) or Any (OR) of its rows and groups; groups nest. */
data class ConditionGroup(
    val mode: Mode,
    val rows: List<ConditionRow> = emptyList(),
    val groups: List<ConditionGroup> = emptyList(),
) {
    enum class Mode { ALL, ANY }
}

/**
 * A rule's conditions, in two shapes that stay in step: the query text, which is
 * the one thing stored, and the builder's groups, which are read from it and
 * written back to it through the same parser a board's query goes through
 * ([IssueQuery]). A query the builder cannot show - a NOT, an ORDER BY, a
 * clause it has no row for - gives no groups, and the page opens it as text with
 * a note.
 *
 * `actor` is the one field a board does not have: who did it. It is decided here,
 * before the query reaches the database, because nobody's name is a column.
 */
object AutomationConditions {

    /** The fields the builder offers; the board's own, and who acted. */
    val FIELDS: List<String> = IssueQuery.fields + "actor"

    /** The operators a row may use. */
    val OPERATORS = listOf("=", "!=", "~", "!~", "<", "<=", ">", ">=", "in", "not in", "is", "is not")

    /** The query as the parser reads it; a refusal says where. Blank is no conditions. */
    fun parse(query: String): IssueQuery = IssueQuery.parse(query)

    /** The builder's groups for [query], or null where it is too complex to show as rows. */
    fun groups(query: String): ConditionGroup? {
        val parsed = parse(query)
        if (parsed.order.isNotEmpty()) return null
        val where = parsed.where ?: return ConditionGroup(ConditionGroup.Mode.ALL)
        return runCatching { group(where, ConditionGroup.Mode.ALL) }.getOrNull()
    }

    private class TooComplex : RuntimeException()

    private fun group(node: IssueQuery.Node, preferred: ConditionGroup.Mode): ConditionGroup = when (node) {
        is IssueQuery.Clause -> ConditionGroup(preferred, rows = listOf(row(node)))
        is IssueQuery.And -> collected(node, ConditionGroup.Mode.ALL)
        is IssueQuery.Or -> collected(node, ConditionGroup.Mode.ANY)
        is IssueQuery.Not, is IssueQuery.Const -> throw TooComplex()
    }

    /** One group of the same operator all the way down the left (and right) spine. */
    private fun collected(top: IssueQuery.Node, mode: ConditionGroup.Mode): ConditionGroup {
        val operands = mutableListOf<IssueQuery.Node>()
        fun walk(node: IssueQuery.Node) {
            when {
                node is IssueQuery.And && mode == ConditionGroup.Mode.ALL -> { walk(node.left); walk(node.right) }
                node is IssueQuery.Or && mode == ConditionGroup.Mode.ANY -> { walk(node.left); walk(node.right) }
                else -> operands += node
            }
        }
        walk(top)
        val rows = operands.filterIsInstance<IssueQuery.Clause>().map { row(it) }
        val groups = operands.filter { it !is IssueQuery.Clause }.map { group(it, if (mode == ConditionGroup.Mode.ALL) ConditionGroup.Mode.ANY else ConditionGroup.Mode.ALL) }
        return ConditionGroup(mode, rows, groups)
    }

    private fun row(clause: IssueQuery.Clause) = ConditionRow(
        field = clause.field,
        op = clause.op,
        values = clause.values.map {
            when (it) {
                is IssueQuery.Text -> it.text
                is IssueQuery.Call -> it.name + "()"
                IssueQuery.Empty -> "EMPTY"
            }
        },
    )

    /** The query text for the builder's groups: what the page saves. Empty groups say nothing. */
    fun query(group: ConditionGroup): String = render(group, top = true)

    private fun render(group: ConditionGroup, top: Boolean): String {
        val parts = group.rows.map { render(it) } + group.groups.map { render(it, top = false) }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val joined = parts.joinToString(if (group.mode == ConditionGroup.Mode.ALL) " AND " else " OR ")
        return if (top || parts.size == 1) joined else "($joined)"
    }

    private fun render(row: ConditionRow): String {
        val field = row.field.trim().lowercase()
        val op = row.op.trim().lowercase()
        if (op !in OPERATORS) throw IssueQueryInvalidException("There is no operator \"${row.op}\"; try ${OPERATORS.joinToString(" ")}", 0)
        val values = row.values.map { word(it) }
        return when (op) {
            "in", "not in" -> "$field $op (${values.joinToString(", ")})"
            "is", "is not" -> "$field $op EMPTY"
            else -> "$field $op ${values.singleOrNull() ?: throw IssueQueryInvalidException("$field $op takes one value", 0)}"
        }
    }

    /** A value as the query writes it: bare where the tokenizer keeps it whole, quoted where it would not. */
    private fun word(value: String): String {
        val text = value.trim()
        if (text.isEmpty()) throw IssueQueryInvalidException("A condition needs a value", 0)
        if (text.endsWith("()") && text.dropLast(2).all { it.isLetter() }) return text
        if (text.equals("EMPTY", true)) return text.uppercase()
        val plain = text.none { it.isWhitespace() || it in "()\",'=!<>~" }
        return when {
            plain -> text
            '"' !in text -> "\"$text\""
            '\'' !in text -> "'$text'"
            else -> throw IssueQueryInvalidException("A value cannot hold both kinds of quote", 0)
        }
    }

    /**
     * Whether [node]'s `actor` clauses hold for who acted, with the clauses
     * replaced by what they decided. The rest of the tree is left to the
     * database.
     */
    fun decideActor(node: IssueQuery.Node?, actor: String?, kind: ActorKind): IssueQuery.Node? = when (node) {
        null -> null
        is IssueQuery.And -> IssueQuery.And(decideActor(node.left, actor, kind)!!, decideActor(node.right, actor, kind)!!)
        is IssueQuery.Or -> IssueQuery.Or(decideActor(node.left, actor, kind)!!, decideActor(node.right, actor, kind)!!)
        is IssueQuery.Not -> IssueQuery.Not(decideActor(node.inner, actor, kind)!!)
        is IssueQuery.Const -> node
        is IssueQuery.Clause -> if (node.field != "actor") node else IssueQuery.Const(actorHolds(node, actor, kind))
    }

    private fun actorHolds(clause: IssueQuery.Clause, actor: String?, kind: ActorKind): Boolean {
        fun refuse(said: String): Nothing = throw IssueQueryInvalidException(said, clause.at)
        if (clause.values.singleOrNull() == IssueQuery.Empty) refuse("Every event has somebody who acted")
        val words = clause.values.map {
            when (it) {
                is IssueQuery.Text -> it.text.trim()
                is IssueQuery.Call -> refuse("${it.name}() is not somebody who acted; write a name, or person, agent or system")
                IssueQuery.Empty -> refuse("EMPTY goes with is or is not")
            }
        }
        val any = words.any { it.equals(actor, true) || it.equals(kind.name, true) }
        return when (clause.op) {
            "=", "in" -> any
            "!=", "not in" -> !any
            else -> refuse("actor takes =, !=, in or not in, not ${clause.op}")
        }
    }

    /** Whether the query names the actor at all: asking it of an issue with no event, as the dry run may, needs a stand-in. */
    fun mentionsActor(node: IssueQuery.Node?): Boolean = when (node) {
        null, is IssueQuery.Const -> false
        is IssueQuery.And -> mentionsActor(node.left) || mentionsActor(node.right)
        is IssueQuery.Or -> mentionsActor(node.left) || mentionsActor(node.right)
        is IssueQuery.Not -> mentionsActor(node.inner)
        is IssueQuery.Clause -> node.field == "actor"
    }
}
