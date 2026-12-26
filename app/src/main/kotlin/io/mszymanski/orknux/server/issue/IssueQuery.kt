package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.criteria.CriteriaBuilder
import jakarta.persistence.criteria.CriteriaQuery
import jakarta.persistence.criteria.Expression
import jakarta.persistence.criteria.Predicate
import jakarta.persistence.criteria.Root
import org.springframework.data.domain.Sort
import org.springframework.data.jpa.domain.Specification
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * A query over a workspace's issues, written the way Jira's JQL is - what a
 * board is made of, and what somebody who has used Jira already knows how to
 * write:
 *
 *     status in (Open, "In progress") AND assignee = currentUser()
 *       AND labels = p1 AND updated >= -7d ORDER BY updated DESC
 *
 * Fields: `status`, `type`, `project` (by key, name or id: `project = ORK`,
 * `project in (ORK, WEB)`), `labels` (or `label`), `assignee`, `reporter`,
 * `text` (title, description and labels), `title`, `description`, `number`
 * (or `key`, `id`), `created`, `updated`, `commented`. Operators: `=`, `!=`,
 * `~` and `!~` (contains), `in (...)`, `not in (...)`, `is EMPTY`, `is not
 * EMPTY`, and `<`, `<=`, `>`, `>=` for numbers and dates. `AND`, `OR`, `NOT`
 * and brackets combine them; an optional leading `WHERE` may introduce them,
 * and `ORDER BY` sorts. A date is `2026-12-01`, a time
 * from now (`-7d`, `-2w`, `-3h`, `-30m`), `now()`, `startOfDay()`,
 * `startOfWeek()` or `startOfMonth()`. `currentUser()` is whoever is asking.
 *
 * Parsed here into a tree, and [compile]d against one workspace into a
 * [Specification] - the same thing the issue list filters with - so a board
 * and the list cannot disagree about what a query means. A word that names
 * nothing - a status, a type, a person the workspace does not have - is
 * refused with where it is, as the list refuses an unknown status: an empty
 * board somebody believes is worse than an error.
 */
class IssueQuery private constructor(val where: Node?, val order: List<Pair<String, Boolean>>) {

    sealed interface Node
    data class And(val left: Node, val right: Node) : Node
    data class Or(val left: Node, val right: Node) : Node
    data class Not(val inner: Node) : Node
    data class Clause(val field: String, val op: String, val values: List<Value>, val at: Int) : Node

    /** A condition already decided, which an automation makes of a clause about its event (`actor = ...`). */
    data class Const(val holds: Boolean) : Node

    sealed interface Value
    data class Text(val text: String) : Value
    data class Call(val name: String) : Value
    data object Empty : Value

    /** Who is asking, and how names become the things they name, for one workspace. */
    interface Scope {
        val workspaceId: Long

        /**
         * The project the query is confined to without saying so, or null for
         * the whole workspace. A board lives in one project and shows that
         * project's issues: `project = ORK` is implied there, not typed.
         */
        val projectId: Long? get() = null
        val zone: ZoneId
        val now: OffsetDateTime

        /** The status key a word names - its key or its label - or null. */
        fun status(word: String): String?

        /** The type id a word names, or null. */
        fun type(word: String): Long?

        /** The project id a word names - its key, its name or its id - or null. */
        fun project(word: String): Long? = null

        /** The ids of the sprints a word names: a name may be used in more than one project. Empty where it names none. */
        fun sprints(word: String): List<Long> = emptyList()

        /** The sprints under way, which `activeSprints()` means. */
        fun activeSprints(): List<Long> = emptyList()

        /** Who a name is, as the kind and id an assignee is stored as; empty where it matches nobody. */
        fun people(name: String): List<Pair<AssigneeKind, String>>

        /** Whoever is asking, as an assignee and as a reporter's name. */
        fun me(): Pair<Pair<AssigneeKind, String>?, String?>
    }

    /** The filter and the order this query asks for, in [scope]. */
    fun compile(scope: Scope): Pair<Specification<Issue>, Sort> {
        val spec = Specification<Issue> { root, query, builder ->
            val inWorkspace = scope.projectId?.let { project ->
                builder.and(builder.equal(root.get<Long>("workspaceId"), scope.workspaceId), builder.equal(root.get<Long>("projectId"), project))
            } ?: builder.equal(root.get<Long>("workspaceId"), scope.workspaceId)
            if (where == null) inWorkspace else builder.and(inWorkspace, predicate(where, scope, root, query!!, builder))
        }
        val sort = if (order.isEmpty()) {
            Sort.by(Sort.Order.desc("number"))
        } else {
            Sort.by(order.map { (field, ascending) -> sortOrder(field, ascending) })
        }
        return spec to sort
    }

    private fun predicate(node: Node, scope: Scope, root: Root<Issue>, query: CriteriaQuery<*>, builder: CriteriaBuilder): Predicate = when (node) {
        is And -> builder.and(predicate(node.left, scope, root, query, builder), predicate(node.right, scope, root, query, builder))
        is Or -> builder.or(predicate(node.left, scope, root, query, builder), predicate(node.right, scope, root, query, builder))
        is Not -> builder.not(predicate(node.inner, scope, root, query, builder))
        is Clause -> clause(node, scope, root, query, builder)
        is Const -> if (node.holds) builder.conjunction() else builder.disjunction()
    }

    /** The same query with its conditions replaced; an automation decides the clauses about its event before compiling. */
    fun withWhere(replaced: Node?): IssueQuery = IssueQuery(replaced, order)

    private fun clause(clause: Clause, scope: Scope, root: Root<Issue>, query: CriteriaQuery<*>, builder: CriteriaBuilder): Predicate {
        val op = clause.op
        fun refuse(said: String): Nothing = throw IssueQueryInvalidException(said, clause.at)
        fun words(): List<String> = clause.values.map { value ->
            when (value) {
                is Text -> value.text
                is Call -> refuse("${value.name}() is not a ${clause.field}")
                Empty -> refuse("EMPTY goes with is or is not")
            }
        }
        fun equality(expression: (String) -> Predicate): Predicate {
            val each = words().map(expression)
            val any = if (each.size == 1) each.single() else builder.or(*each.toTypedArray())
            return when (op) {
                "=", "in" -> any
                "!=", "not in" -> builder.not(any)
                else -> refuse("${clause.field} takes =, !=, in or not in, not $op")
            }
        }
        val emptiness = clause.values.singleOrNull() == Empty
        return when (clause.field) {
            "status" -> {
                if (emptiness) refuse("Every issue has a status")
                equality { word ->
                    val key = scope.status(word) ?: refuse("There is no status \"$word\" here")
                    builder.equal(root.get<String>("status"), key)
                }
            }
            "type" -> when {
                emptiness -> nullity(op, root.get<IssueType>("type"), builder, clause)
                else -> equality { word ->
                    val id = scope.type(word) ?: refuse("There is no type \"$word\" here")
                    builder.equal(root.get<IssueType>("type").get<Long>("id"), id)
                }
            }
            "project" -> {
                if (emptiness) refuse("Every issue has a project")
                equality { word ->
                    val id = scope.project(word) ?: refuse("There is no project \"$word\" here")
                    builder.equal(root.get<Long>("projectId"), id)
                }
            }
            "sprint" -> when {
                // In no sprint is the backlog, as a page calls it.
                emptiness -> nullity(op, root.get<Long>("sprintId"), builder, clause)
                else -> {
                    val ids = clause.values.flatMap { value ->
                        when (value) {
                            is Call -> if (value.name.equals("activeSprints", true)) scope.activeSprints() else refuse("${value.name}() is not a sprint")
                            is Text -> scope.sprints(value.text).ifEmpty { refuse("There is no sprint \"${value.text}\" here") }
                            Empty -> emptyList()
                        }
                    }
                    val sprint = root.get<Long>("sprintId")
                    val any = if (ids.isEmpty()) builder.disjunction() else sprint.`in`(ids)
                    when (op) {
                        "=", "in" -> any
                        // Not in that sprint includes in none.
                        "!=", "not in" -> builder.or(builder.not(any), builder.isNull(sprint))
                        else -> refuse("sprint takes =, !=, in, not in or is EMPTY, not $op")
                    }
                }
            }
            "labels" -> when {
                emptiness -> {
                    val sub = query.subquery(Int::class.java)
                    val held = sub.from(Issue::class.java)
                    held.join<Issue, String>("labels")
                    sub.select(builder.literal(1)).where(builder.equal(held, root))
                    if (op == "is") builder.not(builder.exists(sub)) else builder.exists(sub)
                }
                op == "~" || op == "!~" -> {
                    val each = words().map { word -> carrying(root, query, builder) { builder.like(it, "%${word.lowercase()}%") } }
                    val any = builder.or(*each.toTypedArray())
                    if (op == "~") any else builder.not(any)
                }
                else -> equality { word -> carrying(root, query, builder) { builder.equal(it, word.lowercase()) } }
            }
            "assignee" -> when {
                emptiness -> nullity(op, root.get<Any>("assignee").get<String>("id"), builder, clause)
                else -> {
                    val people = clause.values.flatMap { value ->
                        when (value) {
                            is Call -> if (value.name.equals("currentUser", true)) listOfNotNull(scope.me().first) else refuse("${value.name}() is not a person")
                            is Text -> scope.people(value.text).ifEmpty { refuse("Nobody here is called \"${value.text}\"") }
                            Empty -> emptyList()
                        }
                    }
                    val assignee = root.get<Any>("assignee")
                    val any = if (people.isEmpty()) {
                        builder.disjunction()
                    } else {
                        builder.or(*people.map { (kind, id) ->
                            builder.and(builder.equal(assignee.get<AssigneeKind>("kind"), kind), builder.equal(assignee.get<String>("id"), id))
                        }.toTypedArray())
                    }
                    when (op) {
                        "=", "in" -> any
                        // Not theirs includes nobody's, as Jira reads it the other way round and nobody means it.
                        "!=", "not in" -> builder.or(builder.not(any), builder.isNull(assignee.get<String>("id")))
                        else -> refuse("assignee takes =, !=, in, not in or is EMPTY, not $op")
                    }
                }
            }
            "reporter" -> {
                if (emptiness) refuse("Every issue has a reporter")
                val names = clause.values.map { value ->
                    when (value) {
                        is Call -> if (value.name.equals("currentUser", true)) scope.me().second ?: refuse("Nobody is signed in") else refuse("${value.name}() is not a person")
                        is Text -> value.text
                        Empty -> ""
                    }
                }
                val any = builder.or(*names.map { builder.equal(builder.lower(root.get("reporter")), it.lowercase()) }.toTypedArray())
                when (op) {
                    "=", "in" -> any
                    "!=", "not in" -> builder.not(any)
                    else -> refuse("reporter takes =, !=, in or not in, not $op")
                }
            }
            "text", "title", "description" -> {
                if (op != "~" && op != "!~") refuse("${clause.field} is searched with ~ (contains) or !~")
                val word = words().singleOrNull() ?: refuse("${clause.field} ~ takes one value")
                val pattern = "%${word.lowercase()}%"
                val title = builder.like(builder.lower(root.get("title")), pattern)
                val description = builder.like(builder.lower(builder.coalesce(root.get<String>("description"), "")), pattern)
                val found = when (clause.field) {
                    "title" -> title
                    "description" -> description
                    else -> builder.or(title, description, carrying(root, query, builder) { builder.like(it, pattern) })
                }
                if (op == "~") found else builder.not(found)
            }
            "number" -> {
                val numbers = words().map { it.removePrefix("#").toIntOrNull() ?: refuse("\"$it\" is not an issue number") }
                val number = root.get<Int>("number")
                when (op) {
                    "=", "in" -> number.`in`(numbers)
                    "!=", "not in" -> builder.not(number.`in`(numbers))
                    "<" -> builder.lessThan(number, numbers.single())
                    "<=" -> builder.lessThanOrEqualTo(number, numbers.single())
                    ">" -> builder.greaterThan(number, numbers.single())
                    ">=" -> builder.greaterThanOrEqualTo(number, numbers.single())
                    else -> refuse("number takes =, !=, in, <, <=, > or >=, not $op")
                }
            }
            "created", "updated", "commented" -> {
                val column = root.get<OffsetDateTime>(
                    when (clause.field) {
                        "created" -> "createdAt"
                        "updated" -> "lastModifiedAt"
                        else -> "lastCommentAt"
                    },
                )
                if (emptiness) return nullity(op, column, builder, clause)
                val at = clause.values.singleOrNull()?.let { instant(it, scope, clause) } ?: refuse("${clause.field} takes one date")
                when (op) {
                    "<" -> builder.lessThan(column, at)
                    "<=" -> builder.lessThanOrEqualTo(column, at)
                    ">" -> builder.greaterThan(column, at)
                    ">=" -> builder.greaterThanOrEqualTo(column, at)
                    "=" -> builder.and(builder.greaterThanOrEqualTo(column, at), builder.lessThan(column, at.plusDays(1)))
                    else -> refuse("${clause.field} takes <, <=, >, >= or =, not $op")
                }
            }
            // Who acted belongs to an automation rule's event; a board has no event to ask.
            "actor" -> refuse("actor is only for an automation's conditions: a board has no event, so nobody acted")
            else -> refuse("There is no field \"${clause.field}\"; try status, type, project, sprint, labels, assignee, reporter, text, number, created or updated")
        }
    }

    private fun nullity(op: String, expression: Expression<*>, builder: CriteriaBuilder, clause: Clause): Predicate = when (op) {
        "is" -> builder.isNull(expression)
        "is not" -> builder.isNotNull(expression)
        else -> throw IssueQueryInvalidException("EMPTY goes with is or is not", clause.at)
    }

    private fun carrying(root: Root<Issue>, query: CriteriaQuery<*>, builder: CriteriaBuilder, matching: (Expression<String>) -> Predicate): Predicate {
        val sub = query.subquery(Int::class.java)
        val held = sub.from(Issue::class.java)
        val label = held.join<Issue, String>("labels")
        sub.select(builder.literal(1))
        sub.where(builder.equal(held, root), matching(builder.lower(label)))
        return builder.exists(sub)
    }

    private fun instant(value: Value, scope: Scope, clause: Clause): OffsetDateTime {
        val today = scope.now.atZoneSameInstant(scope.zone).toLocalDate()
        fun startOf(day: LocalDate) = day.atStartOfDay(scope.zone).toOffsetDateTime()
        return when (value) {
            is Call -> when (value.name.lowercase()) {
                "now" -> scope.now
                "startofday" -> startOf(today)
                "startofweek" -> startOf(today.with(TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)))
                "startofmonth" -> startOf(today.withDayOfMonth(1))
                else -> throw IssueQueryInvalidException("${value.name}() is not a date", clause.at)
            }
            is Text -> {
                val relative = RELATIVE.matchEntire(value.text.trim())
                when {
                    relative != null -> {
                        val amount = relative.groupValues[2].toLong() * if (relative.groupValues[1] == "-") -1 else 1
                        when (relative.groupValues[3].lowercase()) {
                            "m" -> scope.now.plus(amount, ChronoUnit.MINUTES)
                            "h" -> scope.now.plus(amount, ChronoUnit.HOURS)
                            "d" -> scope.now.plus(amount, ChronoUnit.DAYS)
                            else -> scope.now.plus(amount * 7, ChronoUnit.DAYS)
                        }
                    }
                    else -> runCatching { startOf(LocalDate.parse(value.text.trim())) }.getOrElse {
                        throw IssueQueryInvalidException("\"${value.text}\" is not a date; write 2026-12-01, -7d or startOfWeek()", clause.at)
                    }
                }
            }
            Empty -> throw IssueQueryInvalidException("EMPTY goes with is or is not", clause.at)
        }
    }

    private fun sortOrder(field: String, ascending: Boolean): Sort.Order {
        val property = when (field) {
            "number" -> "number"
            "title" -> "title"
            "created" -> "createdAt"
            "updated" -> "lastModifiedAt"
            "commented" -> "lastCommentAt"
            "status" -> "status"
            "type" -> "type.name"
            else -> throw IssueQueryInvalidException("Issues cannot be ordered by \"$field\"; try number, title, created, updated, commented, status or type", 0)
        }
        val order = if (ascending) Sort.Order.asc(property) else Sort.Order.desc(property)
        return if (property == "lastCommentAt" || property == "type.name") order.nullsLast() else order
    }

    companion object {
        private val RELATIVE = Regex("([+-]?)(\\d+)([mhdwMHDW])")
        private val ALIASES = mapOf("label" to "labels", "priority" to "labels", "by" to "actor", "who" to "actor", "key" to "number", "id" to "number", "issue" to "number", "resolution" to "status")
        private val FIELDS = setOf("status", "type", "project", "sprint", "labels", "assignee", "reporter", "text", "title", "description", "number", "created", "updated", "commented", "actor")

        /** Parses [text]; blank is every issue, newest first. */
        fun parse(text: String): IssueQuery = Parser(text).query()

        /** The fields a query may name, for the editor's suggestions. */
        val fields: List<String> = FIELDS.toList()

        private class Parser(private val text: String) {
            private val tokens = tokenize(text)
            private var at = 0

            fun query(): IssueQuery {
                val hasWhere = peekWord("where")
                if (hasWhere) next()
                val where = if (!hasWhere && (peek() == null || peekWord("order"))) null else or()
                val order = mutableListOf<Pair<String, Boolean>>()
                if (peekWord("order")) {
                    next()
                    expectWord("by")
                    do {
                        val field = next()?.text?.lowercase() ?: fail("ORDER BY needs a field")
                        val canonical = ALIASES[field] ?: field
                        val ascending = when {
                            peekWord("asc") -> { next(); true }
                            peekWord("desc") -> { next(); false }
                            else -> canonical in setOf("title", "status", "type")
                        }
                        order += canonical to ascending
                    } while (peek()?.text == "," && next() != null)
                }
                peek()?.let { fail("Did not expect \"${it.text}\" here") }
                return IssueQuery(where, order)
            }

            private fun or(): Node {
                var left = and()
                while (peekWord("or")) { next(); left = Or(left, and()) }
                return left
            }

            private fun and(): Node {
                var left = not()
                while (peekWord("and")) { next(); left = And(left, not()) }
                return left
            }

            private fun not(): Node {
                if (peekWord("not")) { next(); return Not(not()) }
                if (peek()?.text == "(") {
                    next()
                    val inner = or()
                    if (next()?.text != ")") fail("A bracket is not closed")
                    return inner
                }
                return clause()
            }

            private fun clause(): Node {
                val field = next() ?: fail("Expected a field, like status or assignee")
                if (field.quoted) fail("Expected a field, like status or assignee, not \"${field.text}\"")
                val name = field.text.lowercase().let { ALIASES[it] ?: it }
                if (name !in FIELDS) fail("There is no field \"${field.text}\"; try status, type, project, sprint, labels, assignee, reporter, text, number, created or updated", field.at)
                val op = operator()
                // Where the value starts: what a word naming nothing is reported at.
                val valueAt = peek()?.let { if (it.text == "(") tokens.getOrNull(at + 1)?.at ?: it.at else it.at } ?: text.length
                val values = when (op) {
                    "in", "not in" -> list()
                    "is", "is not" -> {
                        val word = next() ?: fail("is needs EMPTY")
                        if (!word.text.equals("empty", true) && !word.text.equals("null", true)) fail("is takes EMPTY, as in assignee is EMPTY", word.at)
                        listOf(Empty)
                    }
                    else -> listOf(value())
                }
                return Clause(name, op, values, valueAt)
            }

            private fun operator(): String {
                val token = next() ?: fail("Expected an operator: =, !=, ~, in, is, <, >")
                return when (token.text.lowercase()) {
                    "=", "!=", "~", "!~", "<", "<=", ">", ">=", "in" -> token.text.lowercase()
                    "not" -> { expectWord("in"); "not in" }
                    "is" -> if (peekWord("not")) { next(); "is not" } else "is"
                    else -> fail("Expected an operator: =, !=, ~, in, is, <, >, not \"${token.text}\"", token.at)
                }
            }

            private fun list(): List<Value> {
                if (next()?.text != "(") fail("in takes a list in brackets: in (Open, Done)")
                val values = mutableListOf<Value>()
                while (true) {
                    values += value()
                    when (next()?.text) {
                        "," -> continue
                        ")" -> return values
                        else -> fail("A list is closed with )")
                    }
                }
            }

            private fun value(): Value {
                val token = next() ?: fail("Expected a value")
                if (!token.quoted && peek()?.text == "(" && tokens.getOrNull(at + 1)?.text == ")") {
                    next(); next()
                    return Call(token.text)
                }
                if (!token.quoted && (token.text.equals("empty", true) || token.text.equals("null", true))) return Empty
                return Text(token.text)
            }

            private fun peek(): Token? = tokens.getOrNull(at)
            private fun next(): Token? = tokens.getOrNull(at)?.also { at++ }
            private fun peekWord(word: String) = peek()?.let { !it.quoted && it.text.equals(word, ignoreCase = true) } == true
            private fun expectWord(word: String) {
                if (!peekWord(word)) fail("Expected $word")
                next()
            }

            private fun fail(said: String, where: Int = peek()?.at ?: text.length): Nothing = throw IssueQueryInvalidException(said, where)
        }

        private data class Token(val text: String, val quoted: Boolean, val at: Int)

        private fun tokenize(text: String): List<Token> {
            val tokens = mutableListOf<Token>()
            var i = 0
            while (i < text.length) {
                val c = text[i]
                when {
                    c.isWhitespace() -> i++
                    c == '"' || c == '\'' -> {
                        val end = text.indexOf(c, i + 1)
                        if (end < 0) throw IssueQueryInvalidException("A quote is not closed", i)
                        tokens += Token(text.substring(i + 1, end), true, i)
                        i = end + 1
                    }
                    c == '(' || c == ')' || c == ',' -> { tokens += Token(c.toString(), false, i); i++ }
                    c == '!' || c == '<' || c == '>' || c == '=' || c == '~' -> {
                        val two = text.substring(i, minOf(i + 2, text.length))
                        val op = if (two in setOf("!=", "!~", "<=", ">=")) two else c.toString()
                        tokens += Token(op, false, i)
                        i += op.length
                    }
                    else -> {
                        val start = i
                        while (i < text.length && !text[i].isWhitespace() && text[i] !in "()\",'=!<>~") i++
                        tokens += Token(text.substring(start, i), false, start)
                    }
                }
            }
            return tokens
        }
    }
}

/** A query that cannot be read, or names something the workspace does not have - said with where. */
class IssueQueryInvalidException(val said: String, val position: Int) :
    RuntimeException("$said (at character ${position + 1})"), Refusal {
    override val arguments get() = mapOf("said" to said, "position" to position + 1)
}
