package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.user.AppUserRepository
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

/**
 * Something that happened to an issue, as a rule sees it.
 *
 * [chain] is the event's origin: the rules whose own runs, directly or
 * through others, caused it. Empty for what a person or an agent did; the
 * dispatcher never fires a rule that is already in it, and stops at
 * `automation.chain.most` of them.
 */
data class AutomationEvent(
    val kind: AutomationTrigger,
    val workspaceId: Long,
    val issueId: Long,
    val from: String? = null,
    val to: String? = null,
    val comment: String? = null,
    val by: String,
    val byKind: ActorKind,
    val chain: List<Long> = emptyList(),
)

/**
 * Where the issue tracker's doors say what happened. Published as a Spring
 * event and heard after the change has been committed, so a rule never sees an
 * issue that is about to roll back, and never runs inside the writer's
 * transaction: see [AutomationDispatcher].
 *
 * One service for every door - the page, the `orknux_*` tools, a task starting
 * - for the reason the news desk and the history are: a rule that only heard
 * about the page would be silent exactly where the agents work.
 */
@Service
class AutomationEvents(
    private val publisher: ApplicationEventPublisher,
    private val agents: AgentRepository,
    private val users: AppUserRepository,
) {

    fun created(issue: Issue, by: String) = publish(AutomationTrigger.ISSUE_CREATED, issue, by)

    fun statusChanged(issue: Issue, from: String, to: String, by: String) {
        if (from != to) publish(AutomationTrigger.STATUS_CHANGED, issue, by, from = from, to = to)
    }

    fun commented(issue: Issue, comment: String, by: String) = publish(AutomationTrigger.COMMENT_ADDED, issue, by, comment = comment)

    private fun publish(kind: AutomationTrigger, issue: Issue, by: String, from: String? = null, to: String? = null, comment: String? = null) {
        val id = issue.id ?: return
        publisher.publishEvent(
            AutomationEvent(
                kind = kind,
                workspaceId = issue.workspaceId,
                issueId = id,
                from = from,
                to = to,
                comment = comment,
                by = by,
                byKind = actorKind(issue.workspaceId, by),
                chain = AutomationOrigin.current(),
            ),
        )
    }

    /** An agent by its name in the workspace; the product's own name is the system; anybody else is a person. */
    fun actorKind(workspaceId: Long, by: String): ActorKind = when {
        by.equals("system", true) || by.equals("orknux", true) || by.startsWith("automation:") -> ActorKind.SYSTEM
        agents.findByWorkspaceIdAndName(workspaceId, by) != null && users.findByUsername(by) == null -> ActorKind.AGENT
        else -> ActorKind.PERSON
    }
}

/**
 * The rules whose actions are running on this thread: what makes an event raised
 * by an automation's own run know where it came from.
 *
 * A thread-local because the inline engine walks a run on the calling thread, so
 * a change a workflow makes through the tools is made on this one. A run that
 * changes the issue from somewhere else - a webhook the receiver calls back -
 * cannot be marked, which is what the per-minute cap on one rule firing for one
 * issue is for.
 */
object AutomationOrigin {
    private val held = ThreadLocal<List<Long>?>()

    fun current(): List<Long> = held.get().orEmpty()

    fun <T> within(chain: List<Long>, block: () -> T): T {
        val before = held.get()
        held.set(chain)
        try {
            return block()
        } finally {
            if (before == null) held.remove() else held.set(before)
        }
    }
}

/**
 * What a rule's actions are handed: the issue and the event, as values for a
 * `{{issue.title}}` placeholder and as the object a workflow runs with.
 */
@Service
class AutomationContext(
    private val projects: IssueProjects,
    private val statuses: IssueStatusCatalogue,
    private val users: AppUserRepository,
    private val agents: AgentRepository,
    private val address: InstallationAddress,
    private val web: WebProperties,
    private val mapper: ObjectMapper,
) {

    /** `{ issue: {...}, event: {...}, project: {...}, rule: {...} }`. */
    fun input(rule: IssueAutomation, project: IssueProject, issue: Issue, event: AutomationEvent): ObjectNode {
        val root = mapper.createObjectNode()
        val node = root.putObject("issue")
        node.put("id", issue.id)
        node.put("number", issue.number)
        node.put("title", issue.title)
        node.put("description", issue.description.orEmpty())
        node.put("status", issue.status)
        node.put("statusLabel", statuses.labelOf(issue.workspaceId, issue.status))
        node.put("type", issue.type?.name)
        val labels = node.putArray("labels")
        issue.labels.sorted().forEach { labels.add(it) }
        node.put("assignee", assigneeName(issue))
        node.put("reporter", issue.reporter)
        node.put("project", project.key)
        node.put("url", url(issue))
        node.put("createdAt", issue.createdAt.toString())
        node.put("updatedAt", issue.lastModifiedAt.toString())
        val happened = root.putObject("event")
        happened.put("kind", event.kind.name.lowercase())
        happened.put("from", event.from)
        happened.put("to", event.to)
        happened.put("comment", event.comment)
        happened.put("by", event.by)
        happened.put("byKind", event.byKind.name.lowercase())
        root.putObject("project").put("key", project.key).put("name", project.name)
        root.putObject("rule").put("name", rule.name)
        return root
    }

    /** The values a placeholder names, by dotted name. */
    fun values(input: ObjectNode): Map<String, String> {
        val out = linkedMapOf<String, String>()
        fun walk(prefix: String, node: tools.jackson.databind.JsonNode) {
            when {
                node.isObject -> node.properties().forEach { (name, value) -> walk(if (prefix.isEmpty()) name else "$prefix.$name", value) }
                node.isArray -> out[prefix] = node.values().map { it.asString() }.joinToString(", ")
                node.isNull -> out[prefix] = ""
                else -> out[prefix] = node.asString()
            }
        }
        walk("", input)
        return out
    }

    private fun assigneeName(issue: Issue): String? {
        val held = issue.assignee ?: return null
        val kind = held.kind ?: return null
        val id = held.id?.toLongOrNull() ?: return null
        return when (kind) {
            AssigneeKind.USER -> users.findById(id).orElse(null)?.displayName
            AssigneeKind.AGENT -> agents.findById(id).orElse(null)?.name
            AssigneeKind.MODEL -> null
        }
    }

    fun url(issue: Issue): String {
        val base = address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() }
        return "$base/workspace/${issue.workspaceId}/issues/${issue.number}"
    }

    companion object {
        /** What a placeholder in a rule may name; a name outside this is refused where it is typed. */
        val FIELDS: List<String> = listOf(
            "issue.id", "issue.number", "issue.title", "issue.description", "issue.status", "issue.statusLabel", "issue.type",
            "issue.labels", "issue.assignee", "issue.reporter", "issue.project", "issue.url", "issue.createdAt", "issue.updatedAt",
            "event.kind", "event.from", "event.to", "event.comment", "event.by", "event.byKind",
            "project.key", "project.name", "rule.name",
        )
    }
}
