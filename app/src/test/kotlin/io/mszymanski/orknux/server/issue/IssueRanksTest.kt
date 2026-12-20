package io.mszymanski.orknux.server.issue

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class IssueRanksTest {

    @Test
    fun `a rank between two is strictly between them`() {
        var low: String? = null
        var high: String? = null
        val made = mutableListOf<String>()
        repeat(60) { n ->
            val next = IssueRanks.between(low, high)
            if (low != null) assertThat(next).isGreaterThan(low)
            if (high != null) assertThat(next).isLessThan(high)
            assertThat(next).doesNotEndWith("0")
            made += next
            // Squeeze towards the front, then towards the back, to use the gaps up.
            if (n % 2 == 0) high = next else low = next
        }
        assertThat(made).doesNotHaveDuplicates()
    }

    @Test
    fun `ranks open at either end and between neighbours`() {
        val first = IssueRanks.between(null, null)
        val last = IssueRanks.between(first, null)
        val ahead = IssueRanks.between(null, first)
        val middle = IssueRanks.between(first, last)
        assertThat(listOf(ahead, first, middle, last)).isSorted()
        assertThat(listOf(ahead, first, middle, last)).doesNotHaveDuplicates()
        // Adjacent spellings still leave room: "1" and "11" have "101" between... or something longer.
        val tight = IssueRanks.between("1", "11")
        assertThat(tight).isGreaterThan("1").isLessThan("11")
    }

    @Test
    fun `a spread is sorted, distinct and leaves room between each pair`() {
        for (count in listOf(1, 2, 7, 61, 62, 63, 500)) {
            val spread = IssueRanks.spread(count)
            assertThat(spread).hasSize(count)
            assertThat(spread).isSorted()
            assertThat(spread).doesNotHaveDuplicates()
            spread.zipWithNext().forEach { (a, b) -> assertThat(IssueRanks.between(a, b)).isGreaterThan(a).isLessThan(b) }
            assertThat(IssueRanks.between(null, spread.first())).isLessThan(spread.first())
            assertThat(IssueRanks.between(spread.last(), null)).isGreaterThan(spread.last())
        }
    }

    @Test
    fun `unranked cards follow the ranked ones in the order they came`() {
        val cards = listOf(1L, 2L, 3L, 4L, 5L)
        val ranked = IssueRanks.inBoardOrder(cards, { it }, mapOf(4L to "a", 2L to "b"))
        assertThat(ranked).containsExactly(4L, 2L, 1L, 3L, 5L)
        assertThat(IssueRanks.inBoardOrder(cards, { it }, emptyMap())).containsExactlyElementsOf(cards)
    }
}
