package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.ScriptResult
import io.mszymanski.orknux.workflow.script.ScriptRunner
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitOption
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicReference
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile

/**
 * Secrets an operator mounts as files - a Kubernetes Secret as a volume, a
 * Docker secret, a directory of files - kept in the workspaces' secrets.
 *
 * The directory is the operator's, named by `ORKNUX_FILE_SECRETS_DIR` and by
 * nothing in the interface: a path typed into a page is a page that reads
 * `/etc`. Each file under it is one secret, and where it goes is decided by
 * the [FileSecretRule]s an administrator writes, in order, the first that
 * places a file deciding it: a workspace, by id or name, a catalog in it,
 * made where it is missing, and a name. What is not placed is left out and
 * said. The catalog is then brought in line by [SyncedSecrets], the rule the
 * Vault sync keeps too, so a variable somebody made is never touched.
 *
 * Kubernetes writes a Secret volume as `..data` and a timestamped directory
 * beside links to them, so anything whose name starts with a dot is passed
 * over and links are followed: what is read is what a pod sees.
 *
 * A rule's script is the workspace kind of hostile input and runs where every
 * script does, [ScriptRunner]'s sandbox, handed the path and nothing else -
 * never the file, which it has no need of.
 *
 * **Environment variables** are the second source, for a secret handed to the
 * server's process rather than mounted: `ORKNUX_ENV_SECRETS` names which, by
 * name or with `*` (`GITHUB_*`), and each is placed by the variable rules -
 * a list of its own, matched against the variable's name, as the file rules
 * are matched against a file's path. Only what the operator named is read,
 * and never the server's own settings - `ORKNUX_*`, `SPRING_*` - which hold
 * its encryption key and its database password, whatever the list says.
 *
 * Run by [FileSecretSyncConfig] on a timer, and by `syncFileSecrets`. Never
 * throws; what happened is kept for Admin's page in [last].
 */
@Service
class FileSecretSync(
    private val rules: FileSecretRuleRepository,
    private val workspaces: WorkspaceRepository,
    private val catalogs: VariableCatalogRepository,
    private val variables: WorkspaceVariableRepository,
    private val synced: SyncedSecrets,
    private val scripts: ScriptRunner,
    private val audit: WorkspaceAuditRecorder,
    private val tuning: Tuning,
    private val mapper: ObjectMapper,
    private val sealing: SealedSecrets,
    @param:Value("\${orknux.file-secrets.dir:}") private val configured: String,
    @param:Value("\${orknux.env-secrets:}") envConfigured: String,
    private val processEnvironment: SecretEnvironment,
    transactionManager: PlatformTransactionManager,
) {

    /** What `ORKNUX_ENV_SECRETS` names, each a name or a pattern with `*`. */
    val envNamed: List<String> = envConfigured.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private val envPatterns: List<Regex> = envNamed.map { named ->
        Regex(named.split('*').joinToString("[A-Za-z0-9_]*") { Regex.escape(it) })
    }

    /** The environment variables the operator named and that are set, by name; never the server's own settings. */
    fun envNames(): List<String> = if (envPatterns.isEmpty()) {
        emptyList()
    } else {
        processEnvironment.all().keys
            .filter { name -> envPatterns.any { it.matches(name) } }
            .filter { name -> FORBIDDEN_ENV.none { name.startsWith(it) } }
            .sorted()
    }

    /** One thing a rule may place: a file under the directory, by its path, or a named environment variable, by its name. */
    private data class Entry(val path: String, val value: () -> String?, val source: ExternalSecretSource) {
        val fromEnv get() = source == ExternalSecretSource.ENVIRONMENT
    }

    /** Everything there is to place: the files, then the environment variables. */
    private fun entries(root: Path?): List<Entry> =
        root?.let { filesUnder(it).map { (path, file) -> Entry(path, { read(file) }, ExternalSecretSource.FILES) } }.orEmpty() +
            envNames().map { name -> Entry(name, { processEnvironment.all()[name]?.takeIf { it.length <= SyncedSecrets.LONGEST_VALUE } }, ExternalSecretSource.ENVIRONMENT) }

    private val writing = TransactionTemplate(transactionManager)

    /** Where one file goes, or why it does not. Never its value. */
    data class Placement(
        /** Its path under the directory, with `/` between the parts - or the variable's name. */
        val path: String,
        /** Which rule placed it, counted from 1; null where none did. */
        val rule: Int? = null,
        val workspaceId: Long? = null,
        val workspaceName: String? = null,
        val catalog: String? = null,
        val name: String? = null,
        /** Why it is left out; null for a file that is placed. */
        val skipped: String? = null,
        /** A file or an environment variable. */
        val source: ExternalSecretSource = ExternalSecretSource.FILES,
    )

    /** What the last sync found. */
    data class Status(
        val at: OffsetDateTime,
        val files: Int,
        val outcome: SyncedSecrets.Outcome,
    )

    /** The last sync, for the page; null until one has run since the server started. */
    val last = AtomicReference<Status?>(null)

    /** The directory, where the operator named one. */
    fun directory(): Path? = configured.trim().takeIf { it.isNotEmpty() }?.let { Path.of(it) }

    /** Whether there is anything to read now: the directory, or a named environment variable. */
    fun available(): Boolean = directory()?.isDirectory() == true || envNamed.isNotEmpty()

    /** Syncs when the setting's interval has passed since the last. */
    fun syncDue() {
        if (directory() == null && envNamed.isEmpty()) return
        val every = Duration.ofMinutes(tuning[Tunable.FILE_SECRETS_SYNC_MINUTES].toLong())
        val before = last.get()?.at
        if (before != null && before.plus(every).isAfter(OffsetDateTime.now())) return
        sync()
    }

    /** Where every file would go under [ruled] - the saved rules, or ones being written - read but not written. */
    fun preview(ruled: List<FileSecretRule> = rules.findAllByOrderByPositionAsc()): List<Placement> {
        return entries(directory()?.takeIf { it.isDirectory() }).map { place(it.path, ruled, it.source) }
    }

    /** Every file read and every catalog it places into brought in line. */
    fun sync(): Status {
        val outcome = try {
            run()
        } catch (failure: Exception) {
            log.warn("External secrets could not be synced", failure)
            Read(0, SyncedSecrets.Outcome(failure = "The files could not be read: ${failure.message ?: failure.javaClass.simpleName}"))
        }
        return Status(OffsetDateTime.now(), outcome.count, outcome.outcome).also { last.set(it) }
    }

    private data class Read(val count: Int, val outcome: SyncedSecrets.Outcome)

    private fun run(): Read {
        val root = directory()
        if (root == null && envNamed.isEmpty()) {
            return Read(0, SyncedSecrets.Outcome(failure = "Nothing is set to read: an operator sets ORKNUX_FILE_SECRETS_DIR and mounts the secrets there, or names environment variables in ORKNUX_ENV_SECRETS."))
        }
        // Missing is not empty: a volume that failed to mount must not read as every secret removed.
        if (root != null && !root.isDirectory()) return Read(0, SyncedSecrets.Outcome(failure = "$root is not there, or is not a directory, so nothing was changed."))
        val ruled = rules.findAllByOrderByPositionAsc()
        val found = entries(root)
        val notes = mutableListOf<String>()

        // Where each file goes, and what it holds, by workspace and catalog.
        val wanted = linkedMapOf<Pair<Long, String>, LinkedHashMap<String, String>>()
        val fromEnv = mutableMapOf<Pair<Long, String>, MutableSet<String>>()
        found.forEach { entry ->
            val path = entry.path
            val placed = place(path, ruled, entry.source)
            if (placed.skipped != null) {
                notes += "$path: ${placed.skipped}"
                return@forEach
            }
            val value = entry.value() ?: run {
                notes += "$path is not text, or is longer than the ${SyncedSecrets.LONGEST_VALUE} characters a secret here holds, so it was left out."
                return@forEach
            }
            val into = wanted.getOrPut(requireNotNull(placed.workspaceId) to requireNotNull(placed.catalog)) { linkedMapOf() }
            val name = requireNotNull(placed.name)
            if (name in into) {
                notes += "$path names ${placed.catalog}/$name, which another entry already did, so it was left out."
            } else {
                into[name] = value
                if (entry.fromEnv) fromEnv.getOrPut(placed.workspaceId to placed.catalog) { mutableSetOf() } += name
            }
        }

        val outcome = writing.execute {
            val touched = mutableSetOf<Long>()
            var total = SyncedSecrets.Outcome(notes = notes)
            wanted.forEach { (where, held) ->
                val (workspaceId, catalogName) = where
                val catalog = catalogs.findByWorkspaceIdAndName(workspaceId, catalogName)
                    ?: catalogs.save(VariableCatalog(workspaceId = workspaceId, name = catalogName, createdBy = ACTOR))
                val catalogId = requireNotNull(catalog.id)
                touched += catalogId
                val done = synced.apply(
                    SecretSource.FILES, workspaceId, catalogId, held,
                    described = { name -> if (fromEnv[workspaceId to catalogName]?.contains(name) == true) "From an environment variable of the server" else "From a secret file on the server" },
                    labelled = { "$catalogName/$it" },
                )
                recordFor(workspaceId, done)
                total += done
            }
            // A catalog no file places into any more keeps nothing of the files'.
            val orphaned = variables.findBySyncedFrom(SecretSource.FILES).filter { it.catalogId !in touched }
            orphaned.groupBy { it.workspaceId }.forEach { (workspaceId, gone) ->
                val done = synced.removing(gone) { name -> "${gone.first { it.name == name }.let { catalogs.findByIdOrNull(it.catalogId)?.name }}/$name" }
                recordFor(workspaceId, done)
                total += done
            }
            total
        }!!
        return Read(found.size, outcome)
    }

    /**
     * Where [path] goes by the first of [ruled] for its [source] that places it,
     * or why it goes nowhere. A file is tried against the file rules only and a
     * variable against the variable rules only, each list numbered from 1.
     */
    fun place(path: String, ruled: List<FileSecretRule>, source: ExternalSecretSource = ExternalSecretSource.FILES): Placement =
        placeIn(path, ruled.filter { it.source == source }).copy(source = source)

    private fun placeIn(path: String, ruled: List<FileSecretRule>): Placement {
        ruled.forEachIndexed { index, rule ->
            val number = index + 1
            val target = when (rule.kind) {
                FileSecretRuleKind.REGEX -> byPattern(path, rule, number) ?: return@forEachIndexed
                FileSecretRuleKind.SCRIPT -> byScript(path, rule, number) ?: return@forEachIndexed
            }
            target.skipped?.let { return Placement(path, rule = number, skipped = it) }
            return resolved(path, number, target)
        }
        return Placement(path, skipped = "no rule places it")
    }

    /** What a rule answered: three texts, or why it could not. */
    private data class Target(val workspace: String = "", val catalog: String = "", val name: String = "", val skipped: String? = null)

    private fun byPattern(path: String, rule: FileSecretRule, number: Int): Target? {
        val pattern = try {
            Pattern.compile(rule.pattern.orEmpty())
        } catch (failure: PatternSyntaxException) {
            return Target(skipped = "rule $number's pattern does not compile: ${failure.description}")
        }
        val matcher = pattern.matcher(path)
        if (!matcher.matches()) return null
        fun filled(template: String?): String {
            matcher.reset()
            matcher.matches()
            val out = StringBuilder()
            return try {
                matcher.appendReplacement(out, template.orEmpty())
                out.toString()
            } catch (failure: RuntimeException) {
                throw FileSecretRuleInvalidException(number, "a template names a group the pattern does not have: ${failure.message}")
            }
        }
        return try {
            Target(filled(rule.workspace), filled(rule.catalog), filled(rule.name))
        } catch (failure: FileSecretRuleInvalidException) {
            Target(skipped = failure.reason)
        }
    }

    private fun byScript(path: String, rule: FileSecretRule, number: Int): Target? {
        val source = rule.scriptJs?.takeIf { it.isNotBlank() } ?: return Target(skipped = "rule $number has no script to run")
        return when (val result = scripts.call(source, "file-secret-rule-$number", listOf(mapper.writeValueAsString(path)))) {
            is ScriptResult.Failed -> Target(skipped = "rule $number's script failed: ${result.reason}")
            is ScriptResult.Returned -> {
                val answer = result.json?.let { runCatching { mapper.readTree(it) }.getOrNull() }
                when {
                    answer == null || answer.isNull || answer.isMissingNode -> null
                    !answer.isObject -> Target(skipped = "rule $number's script answered something other than { workspace, catalog, name } or null")
                    else -> Target(
                        answer.path("workspace").let { if (it.isNumber) it.asLong().toString() else it.asString("") },
                        answer.path("catalog").asString(""),
                        answer.path("name").asString(""),
                    )
                }
            }
        }
    }

    /** The texts a rule gave, as a workspace that is there, a catalog name and a variable name. */
    private fun resolved(path: String, rule: Int, target: Target): Placement {
        val asked = target.workspace.trim()
        if (asked.isEmpty()) return Placement(path, rule, skipped = "rule $rule gave no workspace")
        val workspace = asked.toLongOrNull()?.let { workspaces.findByIdOrNull(it) }
            ?: workspaces.findAll().firstOrNull { it.name.equals(asked, ignoreCase = true) }
            ?: return Placement(path, rule, skipped = "there is no workspace \"$asked\"")
        val catalog = target.catalog.trim().take(CATALOG_LENGTH)
        if (catalog.isEmpty()) return Placement(path, rule, skipped = "rule $rule gave no catalog")
        val name = SyncedSecrets.nameFor(target.name) ?: return Placement(path, rule, skipped = "rule $rule gave no name with a letter or digit in it")
        // The mounted files are the server's own: with any workspace sealed, they reach sealed ones only.
        if (sealing.active && !sealing.sealedWorkspace(requireNotNull(workspace.id))) {
            return Placement(path, rule, skipped = "${workspace.name} is not sealed, and this server's secret files go only into sealed workspaces")
        }
        return Placement(path, rule, requireNotNull(workspace.id), workspace.name, catalog, name)
    }

    /** Every file under [root], by its path from there, links followed and dot-named entries passed over. */
    private fun filesUnder(root: Path): List<Pair<String, Path>> =
        Files.walk(root, DEEPEST, FileVisitOption.FOLLOW_LINKS).use { walked ->
            walked
                .filter { it != root }
                .filter { file -> root.relativize(file).none { it.toString().startsWith(".") } }
                .filter { it.isRegularFile() }
                .limit(MOST_FILES.toLong())
                .map { root.relativize(it).joinToString("/") to it }
                .toList()
        }.sortedBy { it.first }

    /** The file as text, or null where it is not UTF-8 or is too long to keep. */
    private fun read(file: Path): String? {
        if (Files.size(file) > SyncedSecrets.LONGEST_VALUE * 4L) return null
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(Files.readAllBytes(file)))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return text.takeIf { it.length <= SyncedSecrets.LONGEST_VALUE }
    }

    /** A line in each workspace's log where its secrets changed. */
    private fun recordFor(workspaceId: Long, outcome: SyncedSecrets.Outcome) {
        if (!outcome.changedAnything) return
        val message = "External secrets synced: " + listOfNotNull(
            outcome.added.takeIf { it.isNotEmpty() }?.let { "added ${it.joinToString(", ")}" },
            outcome.changed.takeIf { it.isNotEmpty() }?.let { "changed ${it.joinToString(", ")}" },
            outcome.removed.takeIf { it.isNotEmpty() }?.let { "removed ${it.joinToString(", ")}" },
        ).joinToString("; ")
        audit.recordAutomated(workspaceId, WorkspaceAuditCategory.WORKFLOW, message, ACTOR)
    }

    companion object {
        /** Who the log and the variables name as having done it. */
        const val ACTOR = "Files"

        /** The server's own settings, never handed to a workspace whatever ORKNUX_ENV_SECRETS says. */
        val FORBIDDEN_ENV = listOf("ORKNUX_", "SPRING_")

        /** How deep the directory is read: a Secret volume is flat, a projected one a level or two. */
        private const val DEEPEST = 8

        /** How many files one sync reads at most; a directory of more is not a directory of secrets. */
        private const val MOST_FILES = 5_000

        private const val CATALOG_LENGTH = 120

        private val log = LoggerFactory.getLogger(FileSecretSync::class.java)
    }
}

/** The server process's environment, behind an interface so a test can stand one in. */
fun interface SecretEnvironment {
    fun all(): Map<String, String>
}

@org.springframework.context.annotation.Configuration
class SecretEnvironmentConfig {
    @org.springframework.context.annotation.Bean
    fun secretEnvironment(): SecretEnvironment = SecretEnvironment { System.getenv() }
}
