package io.mszymanski.orknux.server.feed

import graphql.GraphQLError
import graphql.schema.DataFetchingEnvironment
import io.mszymanski.orknux.server.graphql.refused
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.stereotype.Controller

/**
 * Admin -> Settings -> Feed sources: the installation's block list or allow
 * list of where feeds may be read from ([FeedPolicy]).
 *
 * Administrators only, reading as well as writing: the list and its tester say
 * what this installation will not read, and the impact names sources in every
 * workspace. Audited as INTEGRATION, beside the proxy rules and the HTTP
 * tools, since all three are about what this server may reach.
 */
@Controller
class FeedPolicyAPI(
    private val policy: FeedPolicy,
    private val sources: FeedSourceRepository,
    private val workspaces: WorkspaceRepository,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    @QueryMapping
    fun feedPolicy(): FeedPolicyView {
        access.requireAdmin()
        return view(policy.current())
    }

    /**
     * What a source at [address] of [kind] would meet - allowed or refused,
     * and which rule decided - under the stored policy or, with [draft], the
     * one a screen holds before saving it, checked as a save would check it.
     */
    @QueryMapping
    fun feedPolicyCheck(@Argument address: String, @Argument kind: FeedSourceKind?, @Argument draft: FeedPolicyInput?): FeedPolicyCheckView {
        access.requireAdmin()
        val asked = kind ?: FeedSourceKind.RSS
        val subject = if (asked in FeedPolicy.FEDIVERSE) {
            // A server, or an account or community on one as `name@server`: the server it is read from is the one typed.
            val text = address.trim().removePrefix("@").removePrefix("!")
            if (text.contains('@') && !text.contains("://")) {
                FeedPolicySubject(asked, instance = text.substringAfterLast('@'), target = text)
            } else {
                FeedPolicySubject(asked, instance = text)
            }
        } else {
            FeedPolicySubject(asked, url = address.trim())
        }
        if (FeedPolicy.hostsOf(subject).isEmpty()) throw FeedPolicyAddressInvalidException(address.trim())
        val verdict = policy.verdict(subject, draft?.toDraft())
        return FeedPolicyCheckView(verdict.allowed, verdict.outcome, verdict.position, verdict.what, verdict.message)
    }

    /** Which sources there are now that [draft] - or the stored policy - stops being read. */
    @QueryMapping
    fun feedPolicyImpact(@Argument draft: FeedPolicyInput?): FeedPolicyImpactView {
        access.requireAdmin()
        return impact(draft?.toDraft()?.let(policy::checked) ?: policy.current())
    }

    /** The mode and its rules, replacing what was there; one audit entry for each thing that changed. */
    @MutationMapping
    fun saveFeedPolicy(@Argument input: FeedPolicyInput): FeedPolicyView {
        access.requireAdmin()
        val before = policy.current()
        val saved = policy.save(input.toDraft(), currentUser())
        said(before, saved).forEach { audit.record(null, WorkspaceAuditCategory.INTEGRATION, it) }
        return view(saved)
    }

    private fun view(held: FeedPolicyDraft) = FeedPolicyView(
        mode = held.mode,
        rules = held.rules.map { FeedPolicyRuleView(it.match, it.value, it.kind, it.note) },
        impact = impact(held),
    )

    private fun impact(held: FeedPolicyDraft): FeedPolicyImpactView {
        val judge = policy.judge(held)
        val blocked = FeedPolicy.GOVERNED.flatMap { sources.findByKind(it) }
            .mapNotNull { source -> judge(FeedPolicySubject.of(source)).takeIf { !it.allowed }?.let { source to it } }
        val names = workspaces.findAllById(blocked.map { it.first.workspaceId }.toSet()).associate { it.id to it.name }
        val rows = blocked.map { (source, verdict) ->
            FeedPolicyAffectedView(
                workspaceId = source.workspaceId,
                workspaceName = names[source.workspaceId].orEmpty(),
                kind = source.kind,
                // A private source's name is its adder's reading; the address is what the rule is about.
                name = source.name.takeIf { source.shared },
                address = source.url ?: listOfNotNull(source.fediverseInstance, source.fediverseTarget).joinToString(" "),
                rule = verdict.position,
            )
        }.sortedWith(compareBy({ it.workspaceName.lowercase() }, { it.address.lowercase() }))
        return FeedPolicyImpactView(rows.size, rows.map { it.workspaceId }.distinct().size, rows.take(MOST_LISTED))
    }

    /** What the audit log says of a save: the mode where it moved, and each rule added, removed or given a new note. */
    private fun said(before: FeedPolicyDraft, after: FeedPolicyDraft): List<String> {
        val lines = mutableListOf<String>()
        if (before.mode != after.mode) {
            lines += when (after.mode) {
                FeedPolicyMode.OFF -> "Feed policy switched off"
                FeedPolicyMode.BLOCK -> "Feed policy set to block list"
                FeedPolicyMode.ALLOW -> "Feed policy set to allow list"
            }
        }
        val effect = when (after.mode) {
            FeedPolicyMode.OFF -> "policy off"
            FeedPolicyMode.BLOCK -> "blocks"
            FeedPolicyMode.ALLOW -> "allows"
        }
        fun key(rule: FeedPolicyRule) = Triple(rule.match, rule.value, rule.kind)
        fun label(rule: FeedPolicyRule) = rule.value + (rule.kind?.let { " for " + FeedPolicy.kindName(it) } ?: "")
        val was = before.rules.associateBy(::key)
        val now = after.rules.associateBy(::key)
        after.rules.filter { key(it) !in was }.forEach { lines += "Feed source rule ${label(it)} added ($effect)" }
        after.rules.filter { key(it) in was && was.getValue(key(it)).note != it.note }.forEach { lines += "Feed source rule ${label(it)} changed" }
        before.rules.filter { key(it) !in now }.forEach { lines += "Feed source rule ${label(it)} removed" }
        return lines
    }

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"

    private companion object {
        /** The most affected sources listed by name; the counts cover them all. */
        const val MOST_LISTED = 100
    }
}

data class FeedPolicyInput(val mode: FeedPolicyMode, val rules: List<FeedPolicyRuleInput>) {
    fun toDraft() = FeedPolicyDraft(mode, rules.map { FeedPolicyRule(it.match, it.value, it.kind, it.note) })
}

data class FeedPolicyRuleInput(val match: FeedPolicyMatch, val value: String, val kind: FeedSourceKind? = null, val note: String? = null)

data class FeedPolicyRuleView(val match: FeedPolicyMatch, val value: String, val kind: FeedSourceKind?, val note: String?)

data class FeedPolicyView(val mode: FeedPolicyMode, val rules: List<FeedPolicyRuleView>, val impact: FeedPolicyImpactView)

data class FeedPolicyCheckView(
    val allowed: Boolean,
    val outcome: FeedPolicyOutcome,
    /** The rule that decided, by its place from 1; null where none matched. */
    val matchedRule: Int?,
    val what: String,
    /** What somebody adding it would be told, in English; null where it is allowed. */
    val message: String?,
)

data class FeedPolicyImpactView(val sources: Int, val workspaces: Int, val affected: List<FeedPolicyAffectedView>)

data class FeedPolicyAffectedView(
    val workspaceId: Long,
    val workspaceName: String,
    val kind: FeedSourceKind,
    /** Its name where the workspace shares it; null on a private one. */
    val name: String?,
    val address: String,
    /** The rule that blocks it, by place from 1; null where an allow list does not name it. */
    val rule: Int?,
)

class FeedPolicyAddressInvalidException(val address: String) :
    RuntimeException("\"$address\" is not an address or a server to check"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("address" to address)
}

@Component
class FeedPolicyExceptionResolver : DataFetcherExceptionResolverAdapter() {
    override fun resolveToSingleError(exception: Throwable, environment: DataFetchingEnvironment): GraphQLError? =
        when (exception) {
            is FeedPolicyRuleInvalidException,
            is FeedPolicyRuleTooLongException,
            is FeedPolicyNoteTooLongException,
            is FeedPolicyRuleKindException,
            is FeedPolicyAddressInvalidException,
            -> refused(exception, ErrorType.BAD_REQUEST, environment)
            is FeedSourceBlockedException,
            is FeedSourceBlockListedException,
            is FeedSourceNotAllowedException,
            -> refused(exception, ErrorType.FORBIDDEN, environment)
            else -> null
        }
}
