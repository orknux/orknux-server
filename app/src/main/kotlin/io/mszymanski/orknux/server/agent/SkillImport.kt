package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime

/** What an import does, or did, with one skill. */
enum class SkillImportStatus {
    /** No skill of that id or name is here: it is added. */
    NEW,

    /** One is here and says something else: its page is replaced, and what it said is kept as a version. */
    UPDATE,

    /** One is here and says the same: left alone. */
    UNCHANGED,

    /** It cannot be imported, and so nothing in the file is. */
    REFUSED,
}

/** One skill of a plan. */
data class PlannedSkill(
    /** Where in the file it was. */
    val file: String,
    val name: String,
    /** The id it has here, or will be given. */
    val key: String,
    val status: SkillImportStatus,
    /** Why it is refused. */
    val reason: String?,
    val warnings: List<String>,
    /** Header fields written into its page and applied to nothing. */
    val recorded: List<String>,
    /** Files that sat beside it and were not imported: the first of them by name. */
    val dropped: List<String>,
    /** How many were not imported in all. */
    val droppedCount: Int,
)

/** One catalog of a plan, and what goes into it. */
data class PlannedCatalog(
    val name: String,
    /** Whether the workspace has it already; one it lacks is made. */
    val exists: Boolean,
    val skills: List<PlannedSkill>,
)

/**
 * What importing a file would do, skill by skill - and, answered by the import
 * itself, what it did.
 */
data class SkillImportPlan(
    /** Whose shape the file is in: Orknux or Claude. */
    val dialect: String,
    val catalogs: List<PlannedCatalog>,
    /** What is worth saying about the file as a whole. */
    val notes: List<String>,
    val found: Int,
    val created: Int,
    val updated: Int,
    val unchanged: Int,
    val refused: Int,
    /** Whether the import would write: nothing in the file is refused. */
    val importable: Boolean,
)

/**
 * Skill catalogs filled from a file: the Skills page's Import, and the preview
 * that comes before it.
 *
 * **One plan, two uses.** [plan] reads the file and decides, for every skill in
 * it, whether it is new, would be updated, is unchanged or is refused; [import]
 * makes the same plan inside its transaction and then writes exactly it. So
 * what somebody was shown is what happens, short of the workspace changing in
 * between - and that is planned again rather than trusted.
 *
 * The rules are Memory's: a skill that is here and says something else is
 * updated, one that says the same is left alone, and one refused skill means
 * nothing is written - an agent should not wake up to half a catalog.
 *
 * A skill is the one already here when the file names an id that is held, or
 * failing that when its name is - both are unique in a workspace. It is updated
 * only in the catalog being imported into: a skill of that name in another
 * catalog is somebody else's page, and is refused rather than moved or
 * overwritten.
 */
@Service
class SkillImport(
    private val skills: AgentSkillRepository,
    private val catalogs: SkillCatalogRepository,
    private val audit: WorkspaceAuditRecorder,
    private val revisions: ComponentRevisionRecorder,
    private val tuning: Tuning,
    transactionManager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(transactionManager)

    /** A skill about to be written, beside what is said about it. */
    private class Decided(val catalog: String, val read: ImportedSkill, val held: AgentSkill?, val planned: PlannedSkill)

    /**
     * What importing [bytes] would do. Writes nothing.
     *
     * @param catalog the catalog to import into. Left out, a file that names
     *   its catalogs goes into those, each under its own name, and one that
     *   names none - a Claude folder - into a catalog named after the file.
     * @throws SkillImportRefusedException where the file holds no skills at all, or cannot be read.
     */
    fun plan(workspaceId: Long, catalog: String?, fileName: String?, bytes: ByteArray): SkillImportPlan =
        described(decide(workspaceId, catalog, fileName, bytes))

    /**
     * Imports [bytes], or refuses and writes nothing.
     *
     * @param person who is importing: who the new skills and versions are by.
     * @throws SkillImportRefusedException naming the first skill that cannot be imported.
     */
    fun import(workspaceId: Long, catalog: String?, fileName: String?, bytes: ByteArray, person: String): SkillImportPlan =
        transactions.execute { write(workspaceId, decide(workspaceId, catalog, fileName, bytes), person) }!!

    /** One catalog of a decision: whether it is here already, and what goes into it. */
    private class DecidedCatalog(val name: String, val exists: Boolean, val skills: List<Decided>)

    private class Decision(val file: SkillFile, val catalogs: List<DecidedCatalog>, val notes: List<String>) {
        val skills: List<Decided> get() = catalogs.flatMap { it.skills }
    }

    private fun decide(workspaceId: Long, catalog: String?, fileName: String?, bytes: ByteArray): Decision {
        val megabytes = tuning[Tunable.SKILL_IMPORT_MB]
        val most = megabytes * 1024L * 1024L
        if (bytes.size > most) throw SkillImportRefusedException("the file is larger than the $megabytes MB an import may be")
        val file = SkillFiles.read(fileName, bytes, most)
        val notes = file.notes.toMutableList()
        val groups = grouped(file, catalog?.trim()?.takeIf { it.isNotEmpty() }, fileName, notes)

        /** Ids and names this plan has given out, so two new skills of one file cannot be handed the same one. */
        val keys = HashSet<String>()
        val decided = groups.map { (name, inside) ->
            if (name.length > CATALOG_MAX) throw SkillImportRefusedException("a catalog's name is at most $CATALOG_MAX characters")
            val target = catalogs.findByWorkspaceIdAndName(workspaceId, name)
            DecidedCatalog(name, target != null, inside.map { read -> decideOne(workspaceId, name, target, read, keys) })
        }
        return Decision(file, decided, notes)
    }

    /** Which catalog each skill goes into. */
    private fun grouped(file: SkillFile, named: String?, fileName: String?, notes: MutableList<String>): Map<String, List<ImportedSkill>> {
        val own = file.skills.groupByTo(LinkedHashMap()) { it.catalog }
        val several = own.keys.filterNotNull()
        if (named != null) {
            if (own.size <= 1) return mapOf(named to file.skills)
            // Everything exported at once, imported beside one catalog's name: that catalog's part of it, as Memory does.
            val part = own[named] ?: throw SkillImportRefusedException(
                "the file holds the catalogs ${several.joinToString(", ")} - name one of them, or none to import each into its own",
            )
            notes.add("The file holds the catalogs ${several.joinToString(", ")}; only $named is imported")
            return mapOf(named to part)
        }
        /** What a catalog is called when the file does not say: after the file, and after the skill for a lone SKILL.md. */
        val after = fileName?.replace('\\', '/')?.substringAfterLast('/')?.substringBeforeLast('.')?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("SKILL", ignoreCase = true) }
            ?: file.skills.singleOrNull()?.name?.takeIf { it.isNotEmpty() }
            ?: "Imported skills"
        val groups = LinkedHashMap<String, MutableList<ImportedSkill>>()
        own.forEach { (catalog, inside) -> groups.getOrPut(catalog ?: after) { mutableListOf() }.addAll(inside) }
        return groups
    }

    private fun decideOne(workspaceId: Long, catalog: String, target: SkillCatalog?, read: ImportedSkill, keys: MutableSet<String>): Decided {
        fun planned(key: String, status: SkillImportStatus, reason: String? = null, more: List<String> = emptyList()) = PlannedSkill(
            file = read.file, name = read.name, key = key, status = status, reason = reason,
            warnings = read.warnings + more, recorded = read.recorded, dropped = read.dropped, droppedCount = read.droppedCount,
        )
        read.refused?.let { return Decided(catalog, read, null, planned(read.key.orEmpty(), SkillImportStatus.REFUSED, it)) }

        val held = read.key?.let { skills.findByWorkspaceIdAndKeyIgnoreCase(workspaceId, it) }
            ?: skills.findByWorkspaceIdAndName(workspaceId, read.name)
        if (held != null) {
            if (target == null || held.catalogId != target.id) {
                val where = catalogs.findByIdOrNull(held.catalogId)?.name ?: "another catalog"
                val which = if (held.name == read.name) "a skill named ${held.name}" else "the skill ${held.name}, which has the id ${held.key},"
                return Decided(catalog, read, null, planned(held.key, SkillImportStatus.REFUSED, "$which is already in the catalog $where - import into that catalog to update it"))
            }
            // Two skills of the file landing on one row would be the second overwriting the first.
            if (!keys.add(held.key.lowercase())) {
                return Decided(catalog, read, null, planned(held.key, SkillImportStatus.REFUSED, "the file holds the skill ${held.name} twice"))
            }
            val same = said(held.content) == said(read.content)
            return Decided(catalog, read, held, planned(held.key, if (same) SkillImportStatus.UNCHANGED else SkillImportStatus.UPDATE))
        }

        val wanted = read.key ?: SkillKeys.derive(read.name)
        val key = try {
            SkillKeys.free(wanted) { candidate -> candidate.lowercase() in keys || skills.findByWorkspaceIdAndKeyIgnoreCase(workspaceId, candidate) != null }
        } catch (taken: SkillKeyTakenException) {
            return Decided(catalog, read, null, planned(wanted, SkillImportStatus.REFUSED, "no id is free for it: $wanted and its variants are all held"))
        }
        keys.add(key.lowercase())
        val more = when {
            key != wanted -> listOf("the id $wanted is held by another skill, so its id here is $key")
            // A name that is itself an id elsewhere - pdf2 - and is not one here, where an id holds no digits.
            read.key == null && ID_ELSEWHERE.matches(read.name) && read.name != key -> listOf("its id here is $key: an Orknux id holds letters, underscores and hyphens only")
            else -> emptyList()
        }
        return Decided(catalog, read, null, planned(key, SkillImportStatus.NEW, more = more))
    }

    private fun described(decision: Decision): SkillImportPlan {
        val all = decision.skills.map { it.planned }
        val refused = all.count { it.status == SkillImportStatus.REFUSED }
        return SkillImportPlan(
            dialect = decision.file.dialect.said,
            catalogs = decision.catalogs.map { PlannedCatalog(it.name, it.exists, it.skills.map { one -> one.planned }) },
            notes = decision.notes,
            found = all.size,
            created = all.count { it.status == SkillImportStatus.NEW },
            updated = all.count { it.status == SkillImportStatus.UPDATE },
            unchanged = all.count { it.status == SkillImportStatus.UNCHANGED },
            refused = refused,
            importable = refused == 0,
        )
    }

    private fun write(workspaceId: Long, decision: Decision, person: String): SkillImportPlan {
        val plan = described(decision)
        if (!plan.importable) {
            val bad = decision.skills.map { it.planned }.filter { it.status == SkillImportStatus.REFUSED }
            val first = bad.first()
            throw SkillImportRefusedException("${first.file}: ${first.reason}" + if (bad.size > 1) " - and ${bad.size - 1} more that cannot be imported" else "")
        }
        val now = OffsetDateTime.now()
        for (group in decision.catalogs) {
            val name = group.name
            val inside = group.skills
            val target = catalogs.findByWorkspaceIdAndName(workspaceId, name)
                ?: catalogs.save(SkillCatalog(workspaceId = workspaceId, name = name, createdBy = person))
            val catalogId = requireNotNull(target.id)
            for (one in inside) {
                when (one.planned.status) {
                    SkillImportStatus.NEW -> skills.save(
                        AgentSkill(
                            workspaceId = workspaceId, catalogId = catalogId, name = one.read.name, key = one.planned.key,
                            description = one.read.description.ifEmpty { null }, content = one.read.content,
                            enabled = one.read.enabled ?: true, lastModifiedAt = now, lastModifiedBy = person,
                        ),
                    )
                    SkillImportStatus.UPDATE -> {
                        val held = requireNotNull(one.held)
                        // What it is about to stop being: an import is a save, from another door.
                        revisions.saved(held)
                        held.content = one.read.content
                        held.description = one.read.description.ifEmpty { null }
                        held.lastModifiedAt = now
                        held.lastModifiedBy = person
                        skills.save(held)
                    }
                    SkillImportStatus.UNCHANGED, SkillImportStatus.REFUSED -> Unit
                }
            }
            val added = inside.count { it.planned.status == SkillImportStatus.NEW }
            val updated = inside.count { it.planned.status == SkillImportStatus.UPDATE }
            val from = if (decision.file.dialect == SkillDialect.ORKNUX) "" else " from ${decision.file.dialect.said}"
            audit.record(workspaceId, WorkspaceAuditCategory.AGENT, "Skill catalog $name imported$from: $added added, $updated updated")
        }
        return plan
    }

    companion object {
        /** The `skill_catalog.name` column's length. */
        const val CATALOG_MAX = 120

        private val ID_ELSEWHERE = Regex("[a-z0-9_-]+")

        /** A page as it is compared: line endings and the blank space at its ends are not what it says. */
        fun said(content: String): String = SkillHeader.plain(content).trim()
    }
}
