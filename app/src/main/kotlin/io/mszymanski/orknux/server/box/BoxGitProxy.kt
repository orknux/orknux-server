package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.GithubAppException
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ConnectionTools
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.zip.GZIPInputStream

/**
 * Lets a box session push to a git host with a connection its agent holds,
 * **without the connection's token ever leaving this server**.
 *
 * What the box gets is an address, not a credential. A session opened for an
 * agent that holds a connection whose address is GitHub's API is given, in its
 * environment, one git setting - `url.<this server>/api/box-git/<nonce>/.pushInsteadOf
 * = https://github.com/` - so that a `git push` to a github.com remote goes to
 * [BoxGitAPI] instead. The nonce is random, made when the session opens, and
 * names that one session: only its SHA-256 is kept (on the session's row), and
 * it stops working the moment the session closes. Everything the box could
 * print, copy out or send on is therefore worthless outside the session.
 *
 * What this side does with a request, every time:
 * - finds the session by the nonce and refuses it once it is closed or the box
 *   no longer has it open;
 * - asks again whether the agent that opened it still holds the connection, so
 *   a grant taken back stops the next push, not the next session;
 * - reads the token from the connection *now* and adds it to the request it
 *   makes to the git host. It never goes into a response, a log or an audit
 *   line;
 * - lets through only what a push needs - `info/refs?service=git-receive-pack`
 *   and `git-receive-pack` on `owner/repo` - and nothing that reads or lists
 *   anything, so the token cannot be used to fetch a private repository
 *   through the box;
 * - reads the ref updates at the head of a push and refuses deleting a ref and
 *   updating `main` or `master`, which a pull request is how to change;
 * - writes "Box session N pushed to owner/repo branch X" to the audit log.
 *
 * `pushInsteadOf` and not `insteadOf`, so cloning and fetching are untouched:
 * they go straight to the host as they always did, and a server the box cannot
 * reach breaks nothing but pushing.
 *
 * Only a connection the agent is granted is used, only one with a bearer token
 * or one that signs in as a GitHub App, and only on `api.github.com`'s own git
 * host. An App's token is an installation access token minted for the push
 * (#79): it lasts an hour, reaches only the repositories the App was installed
 * on, and - like a stored token - is added here and never enters the box. A session is shared within its
 * conversation, so a subagent working in the session pushes with the grant of
 * the agent that opened it - as it works in that agent's box on its grant.
 */
@Service
class BoxGitProxy(
    private val grants: ConnectionTools,
    private val rows: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    private val sessions: BoxSessionRepository,
    private val agents: AgentRepository,
    private val boxes: Boxes,
    private val address: InstallationAddress,
    private val audit: WorkspaceAuditRecorder,
    router: ProxyRouter,
    /**
     * Where the git host is actually reached, instead of `https://github.com` -
     * a mirror, or the stub a test stands up. Empty, the connection's own host.
     */
    @param:Value("\${orknux.box-git.upstream:}") private val upstreamOverride: String,
) {

    /**
     * Built from the router like every other outbound client, so an administrator's proxy rules reach
     * the git host too; redirects are still never followed - a push goes where it was addressed or nowhere.
     */
    private val client: HttpClient = router.builder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    /** What a session opened for an agent is given for pushing: the environment, and what the row remembers. */
    class Provision(val env: Map<String, String>, val nonceHash: String, val connectionId: Long)

    /** The push setup for a session [agent] opens, or null where it holds no connection to push with or the box cannot reach this server. */
    fun provision(agent: Agent, network: String?): Provision? {
        if (network == "none") return null
        val base = address.base().ifEmpty { return null }
        val picked = grants.granted(agent).firstNotNullOfOrNull { view ->
            val host = gitHostOf(view.effectiveUrl) ?: return@firstNotNullOfOrNull null
            if (view.authType !in PUSHING_AUTH || !canPushWith(view.id)) return@firstNotNullOfOrNull null
            view to host
        } ?: return null
        val (view, host) = picked
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        return Provision(
            env = mapOf(
                "GIT_CONFIG_COUNT" to "1",
                "GIT_CONFIG_KEY_0" to "url.$base$PATH/$nonce/.pushInsteadOf",
                "GIT_CONFIG_VALUE_0" to "https://$host/",
            ),
            nonceHash = hashOf(nonce),
            connectionId = view.id,
        )
    }

    /** Why a request was not served. */
    class Denied(val status: Int, override val message: String) : RuntimeException(message)

    private class Resolved(val session: BoxSession, val agent: Agent, val token: String, val host: String)

    /** The session a nonce names and the credential it may use, or [Denied]; asked afresh on every request. */
    private fun resolve(nonce: String): Resolved {
        val session = sessions.findFirstByGitNonceHash(hashOf(nonce)) ?: throw Denied(404, "Not found")
        if (session.closedAt != null || !session.open) throw Denied(403, "This box session has closed")
        val agent = session.agentId?.let { agents.findByIdOrNull(it) }?.takeIf { it.enabled }
            ?: throw Denied(403, "The agent that opened this session is not available")
        val connectionId = session.gitConnectionId ?: throw Denied(404, "Not found")
        val view = grants.granted(agent).firstOrNull { it.id == connectionId }
            ?: throw Denied(403, "${agent.name} no longer holds the connection this session pushes with")
        val host = gitHostOf(view.effectiveUrl) ?: throw Denied(403, "The connection no longer names a git host")
        if (view.authType !in PUSHING_AUTH) throw Denied(403, "The connection no longer uses a bearer token or a GitHub App")
        val token = tokenOf(connectionId) ?: throw Denied(403, "The connection holds no token")
        // The session's sandbox may have been stopped by its box (expiry, idle) without anybody closing it here.
        val live = runCatching {
            boxes.byId(session.boxRef)?.let { boxes.client(it).session(session.remoteSessionId).status }
        }.getOrNull()
        if (live == null || live !in OPEN_STATUSES) throw Denied(403, "This box session is no longer running")
        return Resolved(session, agent, token, host)
    }

    /**
     * The token a push is sent with, read now: the stored one, or for a GitHub
     * App an installation token minted or reused until near its expiry. An App
     * GitHub refuses is a push refused in GitHub's words, not retried.
     */
    private fun tokenOf(connectionId: Long): String? {
        val row = rows.findByIdOrNull(connectionId) ?: return null
        return try {
            credentials.bearerTokenOf(row)
        } catch (refused: GithubAppException) {
            throw Denied(403, refused.message ?: "GitHub gave the App no token")
        }
    }

    /**
     * Whether a session may be set up to push with this connection: a stored
     * token is there, or an App has all it needs to mint one. Nothing is minted
     * for a session that may never push; the first push does that.
     */
    private fun canPushWith(connectionId: Long): Boolean {
        val row = rows.findByIdOrNull(connectionId) ?: return false
        return when (row.authType) {
            AuthType.GITHUB_APP -> row.configured
            else -> !credentials.secretOf(row).credential.isNullOrBlank()
        }
    }

    /** Answers one request a box's git made to `/api/box-git/{nonce}/...`. */
    fun serve(nonce: String, request: HttpServletRequest, response: HttpServletResponse) {
        try {
            val resolved = resolve(nonce)
            val rest = request.requestURI.removePrefix(request.contextPath).removePrefix("$PATH/$nonce/")
            val match = TARGET.matchEntire(rest)?.takeIf { !it.groupValues[1].contains("..") && !it.groupValues[2].contains("..") } ?: throw Denied(404, "Not found")
            val (owner, repo, operation) = match.destructured
            val push = operation == "git-receive-pack"
            when {
                push && request.method == "POST" -> Unit
                !push && request.method == "GET" && request.queryString == "service=git-receive-pack" -> Unit
                else -> throw Denied(404, "Only pushing is served here")
            }
            val name = "$owner/$repo"
            val upstream = (upstreamOverride.trim().trimEnd('/').ifEmpty { "https://${resolved.host}" }) +
                "/$owner/$repo.git/$operation" + (request.queryString?.let { "?$it" } ?: "")
            if (!push) {
                forward(resolved, request, response, upstream, request.inputStream, name, emptyList())
                return
            }
            val head = request.inputStream.readNBytes(HEAD_BYTES)
            // The probe git sends before a body it cannot size: no ref updates, nothing to check, nothing it can change.
            if (head.contentEquals(FLUSH)) {
                forward(resolved, request, response, upstream, ByteArrayInputStream(head), name, emptyList())
                return
            }
            val gzip = request.getHeader("Content-Encoding")?.equals("gzip", ignoreCase = true) == true
            val commands = commandsOf(head, gzip) ?: throw refused(resolved, name, "the ref updates could not be read")
            commands.forEach { command ->
                val why = refusal(command)
                if (why != null) throw refused(resolved, name, why)
            }
            val body = SequenceInputStream(ByteArrayInputStream(head), request.inputStream)
            forward(resolved, request, response, upstream, body, name, commands)
        } catch (denied: Denied) {
            response.status = denied.status
            response.contentType = "text/plain;charset=UTF-8"
            response.writer.write(denied.message + "\n")
        }
    }

    private fun refused(resolved: Resolved, repository: String, why: String): Denied {
        audit.recordAutomated(
            resolved.session.workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Box session ${resolved.session.id} was refused a push to $repository: $why",
            resolved.agent.name,
        )
        return Denied(403, "Refused: $why. Push a branch of your own and open a pull request.")
    }

    private fun forward(
        resolved: Resolved,
        request: HttpServletRequest,
        response: HttpServletResponse,
        upstream: String,
        body: InputStream,
        repository: String,
        commands: List<Command>,
    ) {
        val publisher = HttpRequest.BodyPublishers.ofInputStream { body }
        val builder = HttpRequest.newBuilder(URI.create(upstream)).timeout(Duration.ofMinutes(PUSH_MINUTES))
        if (request.method == "POST") {
            val length = request.contentLengthLong
            builder.POST(if (length >= 0) HttpRequest.BodyPublishers.fromPublisher(publisher, length) else publisher)
        } else {
            builder.GET()
        }
        PASSED.forEach { name -> request.getHeader(name)?.let { builder.header(name, it) } }
        // The credential, added here and nowhere it could be read back from.
        val basic = Base64.getEncoder().encodeToString("x-access-token:${resolved.token}".toByteArray(StandardCharsets.UTF_8))
        builder.header("Authorization", "Basic $basic")
        val answer = try {
            client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        } catch (failure: Exception) {
            log.warn("Box session {} could not reach the git host: {}", resolved.session.id, failure.javaClass.simpleName)
            throw Denied(502, "The git host could not be reached")
        }
        answer.body().use { stream ->
            if (answer.statusCode() in 300..399) throw Denied(502, "The git host answered with a redirect, which is not followed")
            response.status = answer.statusCode()
            ECHOED.forEach { name -> answer.headers().firstValue(name).ifPresent { response.setHeader(name, it) } }
            stream.transferTo(response.outputStream)
        }
        if (commands.isNotEmpty() && answer.statusCode() in 200..299) {
            commands.take(MOST_AUDITED).forEach { command ->
                audit.recordAutomated(
                    resolved.session.workspaceId,
                    WorkspaceAuditCategory.AGENT,
                    "Box session ${resolved.session.id} pushed to $repository ${command.describe()}",
                    resolved.agent.name,
                )
            }
        }
    }

    /** One ref update at the head of a push. */
    internal data class Command(val old: String, val new: String, val ref: String) {
        fun describe(): String = when {
            ref.startsWith("refs/heads/") -> "branch ${ref.removePrefix("refs/heads/")}"
            ref.startsWith("refs/tags/") -> "tag ${ref.removePrefix("refs/tags/")}"
            else -> ref
        }
    }

    companion object {
        /** Where a box's git is sent; open to the network and proven by the nonce in the path - see [BoxGitAPI]. */
        const val PATH = "/api/box-git"

        /** How a connection may sign the pushes it carries: a stored bearer token, or a GitHub App's installation token. */
        private val PUSHING_AUTH = setOf(AuthType.BEARER_TOKEN, AuthType.GITHUB_APP)

        private const val NONCE_BYTES = 32
        private const val HEAD_BYTES = 65536
        private const val MAX_INFLATED_HEAD_BYTES = 262144
        private const val PUSH_MINUTES = 60L
        private const val MOST_AUDITED = 20
        private val log = LoggerFactory.getLogger(BoxGitProxy::class.java)
        private val random = SecureRandom()
        /** `owner/repo[.git]/info/refs` or `/git-receive-pack`: the only two things a push asks for. */
        private val TARGET = Regex("([A-Za-z0-9][A-Za-z0-9._-]*)/([A-Za-z0-9_.-]+?)(?:\\.git)?/(info/refs|git-receive-pack)")

        /** Headers of the box's git that the host needs; Authorization is never one of them. */
        private val PASSED = listOf("Content-Type", "Accept", "Content-Encoding", "Git-Protocol", "User-Agent")
        private val ECHOED = listOf("Content-Type", "Cache-Control", "Expires", "Pragma")

        private val FLUSH = "0000".toByteArray(StandardCharsets.ISO_8859_1)
        private val ZEROS = Regex("0+")
        private val OBJECT_NAME = Regex("[0-9a-f]{40}|[0-9a-f]{64}")

        fun hashOf(nonce: String): String =
            MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /**
         * The git host an API address stands for, or null where it is not
         * GitHub's API: `api.github.com` is `github.com`, and nothing else
         * qualifies, so no other host is ever pushed to with a token.
         */
        internal fun gitHostOf(url: String): String? {
            val host = runCatching { URI.create(url.trim()) }.getOrNull()
                ?.takeIf { it.scheme.equals("https", ignoreCase = true) }
                ?.host?.lowercase() ?: return null
            return if (host == "api.github.com") "github.com" else null
        }

        /** Why a ref update is not let through, or null. */
        internal fun refusal(command: Command): String? = when {
            ZEROS.matches(command.new) -> "deleting ${command.ref} is not allowed"
            command.ref == "refs/heads/main" || command.ref == "refs/heads/master" -> "${command.ref} is not pushed to from a box"
            !command.ref.startsWith("refs/heads/") && !command.ref.startsWith("refs/tags/") -> "${command.ref} is not a branch or a tag"
            else -> null
        }

        /**
         * The ref updates a push opens with - pkt-lines `old new ref` up to the
         * flush that ends them, before the pack, after the `shallow` lines a
         * shallow clone sends first - read from the first bytes of
         * the body, which git may have gzipped. Null where they cannot be read
         * whole, which is refused: what cannot be read cannot be checked.
         */
        internal fun commandsOf(head: ByteArray, gzip: Boolean): List<Command>? {
            val bytes = if (gzip) inflated(head) ?: return null else head
            val commands = mutableListOf<Command>()
            var at = 0
            while (true) {
                if (at + 4 > bytes.size) return null
                val length = String(bytes, at, 4, StandardCharsets.ISO_8859_1).toIntOrNull(16) ?: return null
                if (length == 0) return commands.takeIf { it.isNotEmpty() }
                if (length < 4 || at + length > bytes.size) return null
                val line = String(bytes, at + 4, length - 4, StandardCharsets.ISO_8859_1).substringBefore('\u0000').trim()
                val parts = line.split(' ', limit = 3)
                // A shallow clone opens its push with one `shallow <id>` per boundary commit, before any ref update. They
                // name no ref and change none, so they are let through; one after a ref update is out of place and is not.
                if (commands.isEmpty() && parts.size == 2 && parts[0] == "shallow" && OBJECT_NAME.matches(parts[1])) {
                    at += length
                    continue
                }
                // A signed push certificate or anything else this does not know is not let through unread.
                if (parts.size != 3 || !OBJECT_NAME.matches(parts[0]) || !OBJECT_NAME.matches(parts[1])) return null
                commands += Command(parts[0], parts[1], parts[2])
                at += length
            }
        }

        /** What a gzip stream cut short yields before it ends; null if it inflates past [MAX_INFLATED_HEAD_BYTES]. */
        private fun inflated(head: ByteArray): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            var overflow = false
            runCatching {
                GZIPInputStream(ByteArrayInputStream(head)).use { gz ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = gz.read(buffer)
                        if (n < 0) break
                        if (out.size() + n > MAX_INFLATED_HEAD_BYTES) {
                            overflow = true
                            break
                        }
                        out.write(buffer, 0, n)
                    }
                }
            }
            return if (overflow) null else out.toByteArray()
        }
    }
}
