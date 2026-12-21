package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.HttpAnswer
import io.mszymanski.orknux.connector.connection.OutgoingHttp
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.chat.ConnectionTools
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/** A pull request on github.com, named the way its address names it. */
data class PullRequestRef(val owner: String, val repo: String, val number: Int) {

    /** How a comment names it: `orknux-server #24`. */
    val named: String get() = "$repo #$number"

    companion object {

        private val ADDRESS = Regex("""https?://(?:www\.)?github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)/pull/(\d+)""", RegexOption.IGNORE_CASE)

        /** Every pull request address in [text], once each and in the order met. Issues' own `/issues/N` links are not read: GitHub does not say which kind they are. */
        fun of(text: String): List<PullRequestRef> = ADDRESS.findAll(text).mapNotNull { match ->
            match.groupValues[3].toIntOrNull()?.let { PullRequestRef(match.groupValues[1], match.groupValues[2], it) }
        }.distinctBy { Triple(it.owner.lowercase(), it.repo.lowercase(), it.number) }.toList()
    }
}

/** What GitHub says about one pull request, or that it could not be asked. */
sealed interface PullRequestState {
    data object Merged : PullRequestState
    data object Open : PullRequestState
    data object ClosedUnmerged : PullRequestState

    /** The answer was not read: no connection that reaches it, a refusal, a failure. Never a reason to act. */
    data class Unreadable(val why: String) : PullRequestState
}

/**
 * Where [IssueMergeWatch] learns a pull request's state. An interface so the suite
 * stands a GitHub in for it; the product has one, [GitHubPullRequests].
 */
fun interface PullRequestReader {

    /** The state of [ref] as read for [workspaceId], through [agentId]'s connection first where it holds one. */
    fun read(workspaceId: Long, agentId: Long?, ref: PullRequestRef): PullRequestState
}

/**
 * Reads a pull request through the GitHub plugin's connection (#54).
 *
 * The connection is the agent's own where the issue's agent holds one of the plugin's
 * kind, then the workspace's. Every candidate is tried in turn until one gets an answer
 * about the pull request, because a token that cannot see a private repository is told
 * 404 and another may be able to. Nothing here changes anything on GitHub: it is a GET.
 *
 * Anything but a clear answer is [PullRequestState.Unreadable], and the caller leaves
 * the issue alone.
 */
@Service
class GitHubPullRequests(
    private val agents: AgentRepository,
    private val grants: ConnectionTools,
    private val connections: WorkspaceConnectionService,
    private val rows: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    private val http: OutgoingHttp,
    private val mapper: ObjectMapper,
) : PullRequestReader {

    override fun read(workspaceId: Long, agentId: Long?, ref: PullRequestRef): PullRequestState {
        val candidates = candidates(workspaceId, agentId)
        if (candidates.isEmpty()) return PullRequestState.Unreadable("No GitHub connection to read it through")
        var last: PullRequestState = PullRequestState.Unreadable("No GitHub connection answered")
        for (id in candidates) {
            val state = readThrough(id, ref)
            if (state !is PullRequestState.Unreadable) return state
            last = state
        }
        return last
    }

    /** The plugin's connections the agent was granted, then the workspace's, each once. */
    private fun candidates(workspaceId: Long, agentId: Long?): List<Long> {
        val own = agentId?.let { agents.findByIdOrNull(it) }
            ?.takeIf { it.workspaceId == workspaceId }
            ?.let { grants.granted(it) }
            .orEmpty()
            .filter { it.pluginType == GITHUB_KIND }
            .map { it.id }
        val workspaces = connections.workspaceConnections(workspaceId).filter { it.pluginType == GITHUB_KIND }.map { it.id }
        return (own + workspaces).distinct()
    }

    private fun readThrough(connectionId: Long, ref: PullRequestRef): PullRequestState {
        val row = rows.findByIdOrNull(connectionId) ?: return PullRequestState.Unreadable("The connection is gone")
        val target = credentials.target(row)
        val url = target.url.trim().trimEnd('/') + "/repos/${ref.owner}/${ref.repo}/pulls/${ref.number}"
        val headers = target.requestHeaders().toMap() + mapOf("Accept" to "application/vnd.github+json")
        return when (val answer = http.call(url, "GET", headers, null)) {
            is HttpAnswer.Answered -> parse(ref, answer)
            is HttpAnswer.Refused -> PullRequestState.Unreadable(answer.reason)
            is HttpAnswer.Unreachable -> PullRequestState.Unreadable(answer.reason)
        }
    }

    private fun parse(ref: PullRequestRef, answer: HttpAnswer.Answered): PullRequestState {
        if (answer.status != 200) return PullRequestState.Unreadable("GitHub answered ${answer.status} for ${ref.named}")
        val node = runCatching { mapper.readTree(answer.body) }.getOrNull()
            ?: return PullRequestState.Unreadable("GitHub's answer for ${ref.named} was not JSON")
        val merged = node.path("merged").asBoolean(false) || !node.path("merged_at").isMissingNode && !node.path("merged_at").isNull
        return when {
            merged -> PullRequestState.Merged
            node.path("state").asString("") == "open" -> PullRequestState.Open
            node.path("state").asString("") == "closed" -> PullRequestState.ClosedUnmerged
            else -> PullRequestState.Unreadable("GitHub's answer for ${ref.named} named no state").also {
                log.debug("No state in the answer for {}", ref)
            }
        }
    }

    private companion object {
        /** What the GitHub plugin's own kind of connection is stored as: the plugin's key and its type. */
        const val GITHUB_KIND = "github/github"
        val log = LoggerFactory.getLogger(GitHubPullRequests::class.java)
    }
}
