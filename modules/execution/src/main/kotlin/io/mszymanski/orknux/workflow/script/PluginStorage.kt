package io.mszymanski.orknux.workflow.script

/**
 * A plugin's own data, kept between calls: `orknux.store`, under
 * [PluginCapability.PLUGIN_STORE]. One space per plugin per workspace - the
 * owner is the plugin's key as the server loaded it, never what its code says
 * it is, and the workspace is the run's - so no plugin reads another's, and no
 * workspace another's. Implemented in the app, where the table is.
 *
 * [request] and the answer are JSON: `{ op: get|put|delete|list, key, value,
 * prefix, limit }` in, `{ value }`, `{ ok: true }`, `{ entries: [...] }` or
 * `{ error }` out.
 */
fun interface PluginStore {
    fun act(owner: String, workspaceId: Long, request: String): String
}

/**
 * Where the conversation a call is made in came from, for
 * `orknux.session.origin()`: a JSON object - for a Slack-started one
 * `{ source: "slack", connection, channel, threadTs, user, direct }` - or
 * null where it came from nowhere a plugin could answer back to. Read off the
 * session, which the runner takes from the call, never from the plugin.
 */
fun interface SessionOrigins {
    fun of(sessionId: Long): String?
}
