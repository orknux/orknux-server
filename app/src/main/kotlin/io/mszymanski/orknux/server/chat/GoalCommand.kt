package io.mszymanski.orknux.server.chat

/**
 * `/goal`, read out of a message that did not come through the chat's composer
 * - a Slack mention - with the grammar the chat uses: `/goal` shows the goal,
 * `/goal stop` stops it, `/goal <what> [until <condition>] [max <n>] [reviewer
 * <model>]` sets one; without `until` the goal is its own condition. The workspace's command marker works too (`!goal`), since
 * Slack takes a message that starts with `/` for a slash command of its own.
 */
sealed interface GoalCommand {
    /** `/goal` alone: say how the goal stands. */
    data object Show : GoalCommand

    /** `/goal stop`. */
    data object Stop : GoalCommand

    /** A goal to set; [reviewer] is a model's name, as a person writes it. */
    data class Set(val goal: String, val condition: String, val max: Int?, val reviewer: String?) : GoalCommand

    /** Something that started like one and could not be read, and what to say about it. */
    data class Unclear(val why: String) : GoalCommand

    companion object {
        private val UNTIL = Regex("\\s+until\\s+", RegexOption.IGNORE_CASE)
        private val MAX = Regex("\\s+max\\s+(\\d+)\\s*$", RegexOption.IGNORE_CASE)
        private val REVIEWER = Regex("\\s+reviewer\\s+(.+)$", RegexOption.IGNORE_CASE)
        private const val SAY_UNTIL = "Say when the goal is met after until: /goal <what> until <condition>, or leave until out and the goal is its own condition."

        /** The goal command in [text], or null where it holds none. */
        fun parse(text: String?, marker: String?): GoalCommand? {
            if (text.isNullOrBlank()) return null
            val starts = listOfNotNull("/", marker?.takeIf { it.isNotBlank() && it != "/" })
            val found = starts.asSequence().mapNotNull { mark ->
                Regex("(^|\\s)" + Regex.escape(mark) + "goal(?=\\s|$)", RegexOption.IGNORE_CASE).find(text)
            }.minByOrNull { it.range.first } ?: return null
            val argument = text.substring(found.range.last + 1).trim()
            if (argument.isEmpty()) return Show
            if (argument.equals("stop", ignoreCase = true)) return Stop
            // Without `until` the goal is its own condition: "/goal news for today presented" is met
            // when news for today has been presented, and asking for the obvious again was a refusal.
            val padded = " $argument"
            val until = UNTIL.find(padded)
            var rest = if (until == null) padded else padded.substring(until.range.last + 1)
            var max: Int? = null
            var reviewer: String? = null
            repeat(2) {
                if (max == null) MAX.find(rest)?.let { max = it.groupValues[1].toIntOrNull(); rest = rest.substring(0, it.range.first) }
                if (reviewer == null) REVIEWER.find(rest)?.let { reviewer = it.groupValues[1].trim(); rest = rest.substring(0, it.range.first) }
            }
            val goal = if (until == null) rest.trim() else padded.substring(0, until.range.first).trim()
            val condition = if (until == null) goal else rest.trim()
            if (goal.isEmpty()) return Unclear("Say what the goal is: /goal <what> [until <condition>].")
            if (condition.isEmpty()) return Unclear(SAY_UNTIL)
            return Set(goal, condition, max, reviewer)
        }
    }
}
