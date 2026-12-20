package io.mszymanski.orknux.server.issue

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository

/**
 * Where an issue stands among the cards of one board: a string that sorts, so
 * that a card moved between two others is one new value between theirs and no
 * other row is touched ([IssueRanks]).
 *
 * Per board and not per issue, because the same issue sits on several boards
 * and each is ordered by whoever keeps it. Compared within a column only - a
 * card that changes column keeps its row until it is placed again, and where
 * the old value falls among its new neighbours is not a promise anybody made.
 */
@Entity
@Table(name = "issue_board_rank")
class IssueBoardRank(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "board_id", nullable = false)
    val boardId: Long,

    @Column(name = "issue_id", nullable = false)
    val issueId: Long,

    @Column(name = "rank_key", nullable = false, length = 255)
    var rankKey: String,
)

interface IssueBoardRankRepository : JpaRepository<IssueBoardRank, Long> {
    fun findByBoardId(boardId: Long): List<IssueBoardRank>
}

/**
 * Ranks: fractional strings over a 62-character alphabet in ASCII order,
 * read as the digits of a number between 0 and 1. Two ranks always have one
 * between them, so a move never renumbers a neighbour; the string only grows
 * where a gap is used up, and [spread] starts a column over when it has.
 *
 * Compared as strings by the program (`String.compareTo`, code unit order) and
 * never by the database, whose collation is not this order on Postgres.
 *
 * A rank never ends in the lowest digit: "1" and "10" are the same number
 * spelled two ways, and with both about there would be no telling which is first.
 */
object IssueRanks {
    private const val DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
    private const val BASE = 62
    private const val LONGEST = 240

    /** A rank strictly after [after] and strictly before [before]; either end may be open. */
    fun between(after: String?, before: String?): String {
        val low = after.orEmpty()
        require(before == null || low < before) { "A rank before $before cannot follow $low" }
        val made = StringBuilder()
        var tight = before != null
        var at = 0
        while (at < LONGEST) {
            val lowDigit = if (at < low.length) digit(low[at]) else 0
            val highDigit = if (tight) (if (at < before!!.length) digit(before[at]) else 0) else BASE
            if (highDigit - lowDigit > 1) {
                made.append(DIGITS[(lowDigit + highDigit) / 2])
                return made.toString()
            }
            made.append(DIGITS[lowDigit])
            if (highDigit != lowDigit) tight = false
            at += 1
        }
        error("No rank fits between $after and $before")
    }

    /** [count] ranks in order, evenly apart, with room on both sides and between each pair. */
    fun spread(count: Int): List<String> {
        if (count <= 0) return emptyList()
        var width = 1
        var room = BASE.toLong()
        while (room < (count + 1) * 4L) { width += 1; room *= BASE }
        val step = room / (count + 1)
        return (1..count).map { k ->
            var value = k * step
            val digits = CharArray(width)
            for (place in width - 1 downTo 0) {
                digits[place] = DIGITS[(value % BASE).toInt()]
                value /= BASE
            }
            String(digits).trimEnd('0')
        }
    }

    /**
     * The board's cards in the board's order: the ranked ones by rank, then
     * the others in the order they came - the query's. A sort that keeps the
     * order of equals, so two cards that somehow share a rank stay as the
     * query had them.
     */
    fun <T> inBoardOrder(items: List<T>, idOf: (T) -> Long, ranks: Map<Long, String>): List<T> {
        val (ranked, loose) = items.partition { idOf(it) in ranks }
        return ranked.sortedWith { a, b -> requireNotNull(ranks[idOf(a)]).compareTo(requireNotNull(ranks[idOf(b)])) } + loose
    }

    private fun digit(char: Char): Int = DIGITS.indexOf(char).also { require(it >= 0) { "$char is not in a rank" } }
}
