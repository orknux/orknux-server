package io.mszymanski.orknux.server.agent

/**
 * How far an agent goes on its own before it hands back to the person.
 *
 * Set on the agent; a workflow node may override it with its `initiative`
 * parameter. What each level tells the model is in
 * [io.mszymanski.orknux.server.chat.AgentBriefing].
 *
 * Models differ here more than anywhere: one does a step and ends with "next I
 * would check X", or gives up after the first thing that fails, where another
 * goes on tidying what nobody asked about. The setting says which way to lean.
 */
enum class Initiative {
    /** Nothing said about it: the model's own habit, and what every agent did before this existed. */
    DEFAULT,

    /** Does what was asked and stops; offers more rather than doing it. */
    PASSIVE,

    /** Does the next step itself, and keeps trying until the goal is reached; asks only before what is risky. */
    ACTIVE,
    ;

    companion object {
        /** A level named on a node, whatever the capitals; null for blank or anything else. */
        fun of(said: String?): Initiative? =
            said?.trim()?.takeIf { it.isNotEmpty() }?.let { wanted -> entries.firstOrNull { it.name.equals(wanted, ignoreCase = true) } }
    }
}
