package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.graphql.Refusal
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import java.time.OffsetDateTime

/** What a rule places: a file under the mounted directory, by its path, or a named environment variable, by its name. */
enum class ExternalSecretSource { FILES, ENVIRONMENT }

/** How a rule says where a file goes. */
enum class FileSecretRuleKind {
    /**
     * A regular expression the whole path must match, and three replacement
     * templates - `$1`, `${team}` - for the workspace, the catalog and the name.
     */
    REGEX,

    /**
     * A TypeScript function, compiled in the browser, whose default export is
     * handed the path and answers `{ workspace, catalog, name }`, or null to
     * leave the file out.
     */
    SCRIPT,
}

/**
 * One rule of where a mounted secret file goes: installation-wide, tried in
 * [position] order, the first that places a file deciding it.
 *
 * A workspace is named by its id or its name - whichever the rule gives - and
 * a catalog by its name, made where the workspace has none of it yet. The name
 * becomes an identifier the way a Vault key does ([SyncedSecrets.nameFor]).
 */
@Entity
@Table(name = "file_secret_rule")
class FileSecretRule(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false)
    var position: Int,

    /** Whether this rule places files or environment variables; each list is tried on its own kind only. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var source: ExternalSecretSource = ExternalSecretSource.FILES,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    var kind: FileSecretRuleKind,

    /** What the rule is for, in the words of whoever wrote it; never read by the sync. */
    @Column(length = 500)
    var description: String? = null,

    /** The path's pattern, for a REGEX rule. */
    @Column(length = 1000)
    var pattern: String? = null,

    /** The replacement giving the workspace's id or name, for a REGEX rule. */
    @Column(length = 300)
    var workspace: String? = null,

    /** The replacement giving the catalog's name, for a REGEX rule. */
    @Column(length = 300)
    var catalog: String? = null,

    /** The replacement giving the variable's name, for a REGEX rule. */
    @Column(length = 300)
    var name: String? = null,

    /** The TypeScript as written, for a SCRIPT rule. */
    @Column(columnDefinition = "text")
    var script: String? = null,

    /** The JavaScript the browser compiled from it, which is what runs. */
    @Column(name = "script_js", columnDefinition = "text")
    var scriptJs: String? = null,

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "created_by", nullable = false, length = 120)
    val createdBy: String = "",
)

interface FileSecretRuleRepository : JpaRepository<FileSecretRule, Long> {
    fun findAllByOrderByPositionAsc(): List<FileSecretRule>
}

/** A rule that could never place a file: a pattern that does not compile, a template or a script missing. */
class FileSecretRuleInvalidException(val rule: Int, val reason: String, val source: ExternalSecretSource = ExternalSecretSource.FILES) :
    RuntimeException("${if (source == ExternalSecretSource.ENVIRONMENT) "Variable" else "File"} rule $rule cannot be used: $reason"),
    Refusal {
    override val arguments get() = mapOf("rule" to rule, "reason" to reason, "source" to source.name)
}
