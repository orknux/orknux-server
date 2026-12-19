package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.regex.AuthoredRegex
import io.mszymanski.orknux.server.regex.RegexTooSlowException
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component
import java.util.regex.PatternSyntaxException

/**
 * The reports' model filter: a regular expression an administrator typed,
 * found case-insensitively in a model's name or in the id its provider is
 * given, and turned into the set of model rows it matches.
 *
 * Matched here rather than in the database. Postgres spells a regex `~*` and
 * SQLite has none at all without an extension, and the models of an
 * installation are few enough to hold; what reaches the query is a list of
 * ids, which both engines read alike.
 *
 * The pattern is somebody's, so it goes through [AuthoredRegex] under one
 * deadline for the whole set - [Tunable.REGEX_MATCH_SECONDS] for every model
 * together, not per model, so a pattern that has gone exponential is stopped
 * once rather than once for each of a hundred models. A model that is gone has
 * neither a name nor an id to match, so a pattern leaves its calls out.
 */
@Component
class ModelPattern(
    private val models: LlmModelRepository,
    private val tuning: Tuning,
) {

    /** The ids of the models [pattern] matches, or null where there is no pattern to apply. */
    fun matching(pattern: String?): Set<Long>? {
        val regex = compiled(pattern) ?: return null
        return matchingIn(regex, models.findAll())
    }

    /** Which of [candidates] answer to [regex], under one deadline for all of them. */
    fun matchingIn(regex: Regex, candidates: Iterable<LlmModel>): Set<Long> {
        val seconds = tuning[Tunable.REGEX_MATCH_SECONDS]
        val deadline = AuthoredRegex.deadlineIn(seconds)
        try {
            return candidates.filter { model ->
                listOf(model.name, model.modelId).any { regex.containsMatchIn(AuthoredRegex.bounded(it, deadline, seconds)) }
            }.mapNotNull { it.id }.toSet()
        } catch (slow: RegexTooSlowException) {
            throw ModelPatternTooSlowException(seconds)
        }
    }

    /** [pattern] as a case-insensitive [Regex], null for a blank one; refused, in words, where it is not one. */
    fun compiled(pattern: String?): Regex? {
        val typed = pattern?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        AuthoredRegex.tooLong(typed)?.let { throw ModelPatternInvalidException(typed, it) }
        return try {
            Regex(typed, RegexOption.IGNORE_CASE)
        } catch (wrong: PatternSyntaxException) {
            // The description without the JDK's caret drawing, which is meaningless away from a fixed-width line.
            val near = if (wrong.index >= 0) " near character ${wrong.index + 1}" else ""
            throw ModelPatternInvalidException(typed, "${wrong.description}$near.")
        }
    }
}

/** The model filter is not a regular expression, or is too long to be run. */
class ModelPatternInvalidException(val pattern: String, val reason: String) :
    RuntimeException("The model filter is not a regular expression this server can use: $reason"),
    Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("pattern" to pattern, "reason" to reason)
}

/** The model filter was still matching when its time ran out. */
class ModelPatternTooSlowException(val seconds: Int) :
    RuntimeException(
        "The model filter was still matching after $seconds ${if (seconds == 1) "second" else "seconds"}, so it was stopped. " +
            "A group that can match nothing, repeated - such as (a|a?){60} - makes it try every way of splitting the text; " +
            "write it without the empty alternative.",
    ),
    Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("seconds" to seconds)
}
