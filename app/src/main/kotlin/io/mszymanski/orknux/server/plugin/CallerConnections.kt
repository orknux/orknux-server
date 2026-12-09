package io.mszymanski.orknux.server.plugin

/**
 * The connections a plugin may reach through a server door during one call,
 * when an agent is the caller - for the length of that call, on this thread.
 *
 * A plugin's argument typed `connection` is held to the agent's grants before
 * the plugin sees it ([PluginParameters.connectionArguments]); but a plugin may
 * also take a connection as plain text and hand it to a door itself -
 * `orknux.slack.post("Slack", …)` - and a door that resolved any of the
 * workspace's connections would let a model reach one it was never granted,
 * by id or by name. So the door asks here: an agent's call may reach what it
 * was granted, plus the connection the plugin is itself set up with, which is
 * what "leave it out to use the plugin's own" means.
 *
 * Null outside an agent's call: a workflow node and the editor's Run act as the
 * workspace, which may reach any of its connections.
 */
object CallerConnections {

    private val held = ThreadLocal<Set<Long>?>()

    fun <T> within(allowed: Set<Long>?, block: () -> T): T {
        if (allowed == null) return block()
        val before = held.get()
        held.set(allowed)
        try {
            return block()
        } finally {
            if (before == null) held.remove() else held.set(before)
        }
    }

    /** What this call may reach, or null where no agent is calling and the workspace's rule is the whole rule. */
    fun allowed(): Set<Long>? = held.get()

    /** Whether this call may reach [connectionId]. */
    fun mayReach(connectionId: Long): Boolean = held.get()?.contains(connectionId) ?: true
}
