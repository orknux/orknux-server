package io.mszymanski.orknux.server.variable

/**
 * How closely a query comes to a variable, for `variable_search`.
 *
 * Words against words. The query and each of the variable's name, description
 * and catalog are cut into words - at spaces and punctuation, at underscores,
 * and between a lower and an upper case letter, so `GH_PAT`, `ghPat` and
 * "gh pat" are the same two words - and each query word earns its best match
 * anywhere: the same word, one beginning the other, one inside the other, or
 * one a typo or two away. A query word that matches nothing earns nothing,
 * which is how a long query still finds the variable that answers most of it.
 *
 * The name counts most, being what the variable is called by; the description
 * next, being what it is for; the catalog least, being only where it is kept.
 * No index and no library: a workspace holds tens or hundreds of variables,
 * and every one is scored on each call.
 */
object VariableMatch {

    private const val NAME = 1.5
    private const val DESCRIPTION = 1.0
    private const val CATALOG = 0.5

    /** What share of the best score a match needs to be answered at all; see `VariableTools.search`. */
    const val KEPT_SHARE = 0.3

    /** How well [query] matches; 0.0 where no word of it matches anything. */
    fun score(query: String, name: String, description: String?, catalog: String): Double {
        val asked = words(query)
        if (asked.isEmpty()) return 0.0
        val fields = listOf(
            NAME to words(name),
            DESCRIPTION to words(description.orEmpty()),
            CATALOG to words(catalog),
        )
        val joinedName = words(name).joinToString("")
        val joinedQuery = asked.joinToString("")
        // "githubtoken" for GITHUB_TOKEN, and "github token" for GITHUBTOKEN: written together, or apart.
        val together = if (joinedQuery.length >= 4 && (joinedName.contains(joinedQuery) || joinedQuery.contains(joinedName) && joinedName.length >= 4)) 2.0 * NAME else 0.0
        val perWord = asked.sumOf { word ->
            fields.maxOf { (weight, said) -> weight * (said.maxOfOrNull { wordScore(word, it) } ?: 0.0) }
        }
        return perWord + together
    }

    /** One query word against one word of the variable's. */
    internal fun wordScore(asked: String, said: String): Double = when {
        asked == said -> 3.0
        asked.length >= 3 && said.length >= 3 && (said.startsWith(asked) || asked.startsWith(said)) -> 2.0
        asked.length >= 3 && said.contains(asked) -> 1.5
        asked.length >= 4 && said.length >= 4 && distance(asked, said) <= (if (asked.length >= 7) 2 else 1) -> 1.0
        else -> 0.0
    }

    /**
     * Lower-cased words, cut as the class says - each one also kept whole where
     * its case cut it, since "GitHub" in a sentence is one word as well as two.
     */
    internal fun words(text: String): List<String> =
        text.split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.isNotEmpty() }
            .flatMap { word ->
                val parts = word.split(Regex("(?<=[a-z0-9])(?=[A-Z])")).map { it.lowercase() }
                if (parts.size > 1) parts + word.lowercase() else parts
            }

    /** Edits from [a] to [b] - insert, delete, change, or swap two neighbours. */
    internal fun distance(a: String, b: String): Int {
        if (kotlin.math.abs(a.length - b.length) > 2) return 3
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
            }
        }
        return d[a.length][b.length]
    }
}
