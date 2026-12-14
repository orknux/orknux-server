package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * Admin -> External Secrets: the rules that map the files an operator
 * mounted into workspaces' secrets, a preview of where each file would go, and
 * Sync now. The sync is [FileSecretSync]'s.
 *
 * Administrators only: a rule can place a secret into any workspace, which is
 * an installation's decision rather than a workspace's. A file's value never
 * comes back through here - a preview says where a file goes, not what it says.
 */
@Controller
class FileSecretsAPI(
    private val rules: FileSecretRuleRepository,
    private val sync: FileSecretSync,
    private val access: WorkspaceAccess,
    private val audit: WorkspaceAuditRecorder,
) {

    @QueryMapping
    fun fileSecrets(): FileSecretsView {
        access.requireAdmin()
        return describe()
    }

    /** Where every file would go under [rules], unsaved - so a rule is tried before anything moves. */
    @MutationMapping
    fun previewFileSecretRules(@Argument rules: List<FileSecretRuleInput>): List<FileSecretPlacementView> {
        access.requireAdmin()
        return sync.preview(validated(rules)).map(::describe)
    }

    /** The rules, replaced whole in the order given, then a sync at once. */
    @MutationMapping
    @Transactional
    fun saveFileSecretRules(@Argument rules: List<FileSecretRuleInput>): FileSecretsView {
        access.requireAdmin()
        val made = validated(rules)
        this.rules.deleteAllInBatch()
        this.rules.saveAll(made)
        this.rules.flush()
        audit.record(null, WorkspaceAuditCategory.WORKSPACE, "External Secrets: ${made.size} rule${if (made.size == 1) "" else "s"} saved")
        sync.sync()
        return describe()
    }

    @MutationMapping
    fun syncFileSecrets(): FileSecretsView {
        access.requireAdmin()
        sync.sync()
        return describe()
    }

    /** Each rule checked as it will run, and made into a row; a rule that could never place a file is refused, by number. */
    private fun validated(given: List<FileSecretRuleInput>): List<FileSecretRule> = given.mapIndexed { index, rule ->
        // Numbered within its own list, as the page numbers it: file rules and variable rules each from 1.
        val number = given.take(index + 1).count { it.source == rule.source }
        fun invalid(reason: String) = FileSecretRuleInvalidException(number, reason, rule.source)
        val description = rule.description?.trim()?.takeIf { it.isNotEmpty() }
        if (description != null && description.length > 500) throw invalid("its description is longer than 500 characters")
        when (rule.kind) {
            FileSecretRuleKind.REGEX -> {
                val pattern = rule.pattern?.takeIf { it.isNotBlank() } ?: throw invalid("it has no pattern")
                val compiled = try {
                    Pattern.compile(pattern)
                } catch (failure: PatternSyntaxException) {
                    throw invalid("its pattern does not compile: ${failure.description}")
                }
                listOf("workspace" to rule.workspace, "catalog" to rule.catalog, "name" to rule.name).forEach { (what, template) ->
                    if (template.isNullOrBlank()) throw invalid("it does not say which $what")
                    GROUP.findAll(template).forEach { group ->
                        val named = group.groupValues[1].ifEmpty { group.groupValues[2] }
                        val known = named.toIntOrNull()?.let { it <= compiled.matcher("").groupCount() }
                            ?: compiled.namedGroups().containsKey(named)
                        if (!known) throw invalid("its $what names a group the pattern does not have, ${group.value}")
                    }
                }
                FileSecretRule(
                    position = index + 1, source = rule.source, kind = rule.kind, description = description, pattern = pattern,
                    workspace = rule.workspace, catalog = rule.catalog, name = rule.name, createdBy = currentUser(),
                )
            }
            FileSecretRuleKind.SCRIPT -> {
                if (rule.script.isNullOrBlank()) throw invalid("it has no script")
                if (rule.scriptJs.isNullOrBlank()) throw invalid("its script was not compiled; save it from the page")
                FileSecretRule(position = index + 1, source = rule.source, kind = rule.kind, description = description, script = rule.script, scriptJs = rule.scriptJs, createdBy = currentUser())
            }
        }
    }

    private fun describe(): FileSecretsView {
        val last = sync.last.get()
        return FileSecretsView(
            directory = sync.directory()?.toString(),
            environmentNamed = sync.envNamed,
            environment = sync.envNames(),
            available = sync.available(),
            rules = rules.findAllByOrderByPositionAsc().map {
                FileSecretRuleView(it.source, it.kind, it.description, it.pattern, it.workspace, it.catalog, it.name, it.script)
            },
            lastSyncedAt = last?.at?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            files = last?.files ?: 0,
            added = last?.outcome?.added.orEmpty(),
            changed = last?.outcome?.changed.orEmpty(),
            removed = last?.outcome?.removed.orEmpty(),
            notes = last?.outcome?.notes.orEmpty(),
            failure = last?.outcome?.failure,
        )
    }

    private fun describe(placed: FileSecretSync.Placement) = FileSecretPlacementView(
        path = placed.path, source = placed.source, rule = placed.rule, workspaceId = placed.workspaceId, workspaceName = placed.workspaceName,
        catalog = placed.catalog, name = placed.name, skipped = placed.skipped,
    )

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"

    private companion object {
        /** `$1`, `${name}` in a replacement template. */
        val GROUP = Regex("""\$(?:(\d+)|\{([A-Za-z][A-Za-z0-9]*)\})""")
    }
}

data class FileSecretRuleInput(
    val kind: FileSecretRuleKind,
    /** Files or environment variables; a rule places only its own kind. */
    val source: ExternalSecretSource = ExternalSecretSource.FILES,
    /** What the rule is for, in the administrator's words. */
    val description: String? = null,
    val pattern: String? = null,
    val workspace: String? = null,
    val catalog: String? = null,
    val name: String? = null,
    /** The TypeScript as written. */
    val script: String? = null,
    /** The JavaScript the page compiled from it, which is what runs. */
    val scriptJs: String? = null,
)

data class FileSecretRuleView(
    val source: ExternalSecretSource,
    val kind: FileSecretRuleKind,
    val description: String?,
    val pattern: String?,
    val workspace: String?,
    val catalog: String?,
    val name: String?,
    val script: String?,
)

data class FileSecretPlacementView(
    val path: String,
    val source: ExternalSecretSource,
    val rule: Int?,
    val workspaceId: Long?,
    val workspaceName: String?,
    val catalog: String?,
    val name: String?,
    val skipped: String?,
)

data class FileSecretsView(
    /** The directory the operator named, or null where none is. */
    val directory: String?,
    /** What ORKNUX_ENV_SECRETS names, as written: names and patterns. */
    val environmentNamed: List<String>,
    /** The environment variables it names that are set, by name; never a value. */
    val environment: List<String>,
    /** Whether that directory is there to read now. */
    val available: Boolean,
    val rules: List<FileSecretRuleView>,
    val lastSyncedAt: String?,
    val files: Int,
    val added: List<String>,
    val changed: List<String>,
    val removed: List<String>,
    val notes: List<String>,
    val failure: String?,
)
