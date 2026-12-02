package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.connection.agentHttpMethodList
import io.mszymanski.orknux.server.agent.Agent
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI

/**
 * An agent's HTTP call made through one of its connections, at a path it chose.
 *
 * A connection holds an address and a credential, and until this the only
 * thing that could use one was a plugin tool written for its kind: an agent
 * granted "Billing API" could name it and call nothing with it, since the HTTP
 * tools take a URL and no credential. So the HTTP tools take a `connection` and
 * a `path` too, and this turns them into the request the tools already make -
 * the connection's address with the path on it, and the connection's headers
 * and credential added here, on the server.
 *
 * Four things hold it in:
 *
 * - **Only a connection that allows it, and only its methods.** Its settings
 *   page has a tick for it, off unless somebody turns it on: a grant otherwise
 *   means the plugin tools written for the connection's kind, and any path
 *   with its credential is a wider promise than that. And the methods it
 *   allows, GET and HEAD unless somebody added more: looking at an API is not
 *   changing it.
 * - **Only a granted connection.** Read through [ConnectionTools.granted], the
 *   one reading of the grant, so what an agent is told it holds and what it may
 *   call through are the same list.
 * - **Only under the connection's address.** The path is joined to it and the
 *   result must keep its scheme, host and port and stay beneath its path, so a
 *   credential meant for one API is never sent to another - not by an absolute
 *   URL given as the path, nor by `..`. Redirects are not followed by the tools,
 *   so an answer cannot carry it elsewhere either.
 * - **The credential never reaches the model.** It is added to the request
 *   after the model's arguments are read and is not in what comes back; the
 *   call the conversation records is the one the model wrote.
 *
 * Everything else is the HTTP tools' own: Admin Settings -> HTTP tools decides
 * whether the address may be called, and the proxy rules where it may go.
 */
@Service
class ConnectionRequests(
    private val grants: ConnectionTools,
    private val rows: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    private val mapper: ObjectMapper,
) {

    /** Whether a call to [name] names a connection, and so is this one's to prepare. */
    fun names(name: String, arguments: String): Boolean {
        if (name !in BuiltInTools.HTTP) return false
        val asked = runCatching { mapper.readTree(arguments) }.getOrNull() ?: return false
        val given = asked.path(CONNECTION)
        return !(given.isMissingNode || given.isNull || (given.isTextual && given.stringValue().isBlank()))
    }

    /** What [prepare] answers: the arguments to call the tool with, or the sentence the model is told. */
    sealed interface Prepared {
        class Ready(val arguments: String) : Prepared

        class Refused(val why: String) : Prepared
    }

    /** The tool's arguments with the connection turned into an address and its headers, or why not. */
    fun prepare(agent: Agent, name: String, arguments: String): Prepared {
        val asked = runCatching { mapper.readTree(arguments) as? ObjectNode }.getOrNull()
            ?: return Prepared.Refused("That is not valid JSON.")
        val granted = grants.granted(agent)
        val named = asked.path(CONNECTION).let { if (it.isNumber) it.asLong().toString() else it.asString("").trim() }
        val connection = chosen(granted, named) ?: return Prepared.Refused(
            if (granted.isEmpty()) {
                "You hold no connection, so there is none to call through. Connections are granted to an agent under its Connections setting."
            } else {
                "You hold no connection \"$named\". Pass the id of one you hold: " +
                    granted.joinToString(", ") { "${it.id} (${it.name})" } + "."
            },
        )

        val row = rows.findByIdOrNull(connection.id) ?: return Prepared.Refused("The connection ${connection.name} is gone.")
        // Read off the row now, like the grant: a tick taken off part way through a turn holds.
        if (!row.agentHttpPaths) {
            return Prepared.Refused(
                "The connection ${connection.name} is not open to calls at a path: it is used through the tools " +
                    "written for it. Whoever looks after it can allow this on its settings page, under " +
                    "\"Agents may call it at a path\".",
            )
        }
        // The method the tool will send - http_get and http_download only ever GET - against what the connection allows.
        val method = if (name == REQUEST) asked.path(METHOD).asString("").trim().uppercase().ifEmpty { "GET" } else "GET"
        val allowed = agentHttpMethodList(row.agentHttpMethods)
        if (method !in allowed) {
            return Prepared.Refused(
                "The connection ${connection.name} does not allow $method from an agent; it allows " +
                    (if (allowed.isEmpty()) "no method at all" else allowed.joinToString(", ")) +
                    ". Whoever looks after it chooses the methods on its settings page.",
            )
        }
        val target = credentials.target(row)
        val base = runCatching { URI.create(target.url.trim()) }.getOrNull()
            ?.takeIf { it.scheme?.lowercase() in setOf("http", "https") && it.host != null }
            ?: return Prepared.Refused(
                "The connection ${connection.name} is not reached over HTTP (its address is \"${target.url}\"), " +
                    "so the HTTP tools cannot call through it.",
            )

        val path = asked.path(PATH).asString("").trim().ifEmpty { asked.path(URL).asString("").trim() }
        val url = joined(base, path) ?: return Prepared.Refused(
            "\"$path\" is not a path under ${connection.name}'s address $base - give a path such as /v1/orders, " +
                "which is put after the address, and nothing that leaves it.",
        )

        // The model's own headers first, the connection's after, so the credential is the connection's.
        val headers = mapper.createObjectNode()
        asked.path(HEADERS).takeIf { it.isObject }?.properties()?.forEach { (key, value) -> headers.set(key, value) }
        target.requestHeaders().forEach { (key, value) ->
            headers.properties().map { it.key }.filter { it.equals(key, ignoreCase = true) }.forEach { headers.remove(it) }
            headers.put(key, value)
        }

        asked.remove(listOf(CONNECTION, PATH))
        asked.put(URL, url)
        asked.set(HEADERS, headers)
        return Prepared.Ready(mapper.writeValueAsString(asked))
    }

    /** The granted connection [named] means: by id, or by its exact name. */
    private fun chosen(granted: List<WorkspaceConnectionView>, named: String): WorkspaceConnectionView? =
        named.toLongOrNull()?.let { id -> granted.firstOrNull { it.id == id } }
            ?: granted.firstOrNull { it.name.equals(named, ignoreCase = true) }

    /**
     * [path] put after [base], or null where the result would leave it.
     *
     * The base's own path is kept - a connection to `https://api.example.com/v2`
     * called with `/orders` reaches `/v2/orders` - and a path that already starts
     * with it is not doubled. Resolved and normalised before it is compared, so a
     * `..` that climbs out of the base is caught rather than sent.
     */
    internal fun joined(base: URI, path: String): String? {
        val root = base.toString().trimEnd('/')
        val written = path.trim()
        val whole = when {
            written.isEmpty() -> root
            written.contains("://") -> written
            written.startsWith("?") -> root + written
            else -> {
                val basePath = base.rawPath.orEmpty().trimEnd('/')
                val rest = if (basePath.isNotEmpty() && (written == basePath || written.startsWith("$basePath/") || written.startsWith("$basePath?"))) {
                    written.removePrefix(basePath)
                } else {
                    written
                }
                root + (if (rest.startsWith("/") || rest.startsWith("?") || rest.isEmpty()) rest else "/$rest")
            }
        }
        val uri = runCatching { URI.create(whole).normalize() }.getOrNull() ?: return null
        if (!uri.scheme.equals(base.scheme, ignoreCase = true)) return null
        if (!uri.host.equals(base.host, ignoreCase = true) || uri.port != base.port) return null
        if (uri.rawUserInfo != null) return null
        val under = base.rawPath.orEmpty().trimEnd('/')
        val reached = uri.rawPath.orEmpty()
        if (under.isNotEmpty() && reached != under && !reached.startsWith("$under/")) return null
        if (reached.split('/').any { it == ".." }) return null
        return uri.toString()
    }

    companion object {
        const val CONNECTION = "connection"
        const val PATH = "path"
        const val URL = "url"
        const val HEADERS = "headers"
        const val METHOD = "method"
        const val REQUEST = "http_request"
    }
}
