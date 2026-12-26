package io.mszymanski.orknux.server.automation

import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueProject
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueQuery
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.issue.IssueStatusCatalogue
import io.mszymanski.orknux.server.issue.IssueTypeRepository
import io.mszymanski.orknux.server.user.AppUserRepository
import jakarta.persistence.EntityManager
import org.springframework.data.jpa.domain.Specification
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.ZoneId
import org.springframework.data.domain.Pageable

/**
 * Whether an issue satisfies a rule's conditions. The conditions are a query in
 * the board's language and are answered by the same compiler a board's is, so
 * a rule and a board cannot disagree about what `type = bug` means: the query is
 * compiled to a filter, narrowed to the one issue, and asked of the database.
 *
 * Two differences, both about there being an event. `actor` - who did it - is
 * decided here and not by the database ([AutomationConditions.decideActor]); and
 * `currentUser()` is whoever acted, because nobody else is signed in.
 */
@Component
class AutomationMatcher(
    private val issues: IssueRepository,
    private val types: IssueTypeRepository,
    private val statuses: IssueStatusCatalogue,
    private val users: AppUserRepository,
    private val agents: AgentRepository,
    private val models: ModelService,
    private val projects: IssueProjects,
    private val sprints: io.mszymanski.orknux.server.issue.IssueSprints,
    private val installation: InstallationSettings,
    private val entities: EntityManager,
) {

    /** The query read, its words checked against the workspace, and nothing run: a refusal says where. */
    fun validate(project: IssueProject, query: String) {
        if (query.isBlank()) return
        val parsed = AutomationConditions.parse(query)
        val decided = parsed.withWhere(AutomationConditions.decideActor(parsed.where, "", ActorKind.SYSTEM))
        val (spec, _) = decided.compile(scope(project, null))
        val builder = entities.criteriaBuilder
        val dry = builder.createQuery(Issue::class.java)
        spec.toPredicate(dry.from(Issue::class.java), dry, builder)
    }

    /** Whether [issue] meets [query] for an event done by [actor] of [kind]. Blank is always. */
    fun holds(project: IssueProject, issue: Issue, query: String, actor: String?, kind: ActorKind): Boolean {
        if (query.isBlank()) return true
        val parsed = AutomationConditions.parse(query)
        val decided = parsed.withWhere(AutomationConditions.decideActor(parsed.where, actor, kind))
        val (spec, _) = decided.compile(scope(project, actor))
        val only = Specification<Issue> { root, _, builder -> builder.equal(root.get<Long>("id"), issue.id) }
        return issues.count(spec.and(only)) > 0
    }

    private fun scope(project: IssueProject, asking: String?): IssueQuery.Scope {
        val workspaceId = project.workspaceId
        val held = statuses.ensure(workspaceId)
        val typed = types.findByWorkspaceIdOrderByNameAsc(workspaceId)
        return object : IssueQuery.Scope {
            override val workspaceId = workspaceId
            override val projectId = project.id
            override fun project(word: String) = projects.find(workspaceId, word)?.id
            override fun sprints(word: String) = sprints.named(workspaceId, word)
            override fun activeSprints() = sprints.active(workspaceId)
            override val zone: ZoneId = installation.workingZone()
            override val now: OffsetDateTime = OffsetDateTime.now()
            override fun status(word: String) =
                held.firstOrNull { it.key.equals(word.trim(), true) || it.label.equals(word.trim(), true) || it.key.replace('_', ' ').equals(word.trim(), true) }?.key
            override fun type(word: String) = typed.firstOrNull { it.name.equals(word.trim(), true) }?.id
            override fun people(name: String): List<Pair<AssigneeKind, String>> {
                val wanted = name.trim()
                val everybody = users.findAll()
                val people = everybody.filter { it.username.equals(wanted, true) || it.displayName.equals(wanted, true) }
                    .ifEmpty { everybody.filter { it.displayName.contains(wanted, true) } }
                    .map { AssigneeKind.USER to requireNotNull(it.id).toString() }
                val workspaceAgents = agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content
                val theirAgents = workspaceAgents.filter { it.name.equals(wanted, true) }
                    .ifEmpty { workspaceAgents.filter { it.name.contains(wanted, true) } }
                    .map { AssigneeKind.AGENT to requireNotNull(it.id).toString() }
                val theirModels = models.models(workspaceId).filter { it.name.equals(wanted, true) }
                    .map { AssigneeKind.MODEL to it.id.toString() }
                return people + theirAgents + theirModels
            }
            override fun me(): Pair<Pair<AssigneeKind, String>?, String?> {
                val user = asking?.let { users.findByUsername(it) }
                val agent = if (user == null && asking != null) {
                    agents.findByWorkspaceId(workspaceId, Pageable.unpaged()).content.firstOrNull { it.name.equals(asking, true) }
                } else {
                    null
                }
                val who = user?.id?.let { AssigneeKind.USER to it.toString() } ?: agent?.id?.let { AssigneeKind.AGENT to it.toString() }
                return who to asking
            }
        }
    }
}
