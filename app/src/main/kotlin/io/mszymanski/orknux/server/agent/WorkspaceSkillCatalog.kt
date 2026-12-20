package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * The skill catalog a workspace starts with: **Workspace skills**.
 *
 * A catalog is where a skill is written and what an agent is granted, so a
 * workspace with none had nowhere for either - its Skills page said "No catalogs
 * yet." until somebody pressed +, and only the plugins' catalogs were listed.
 * One arrives with every workspace, the way its first memory catalog does, and
 * behaves like any other: it can be renamed, and deleted once another of the
 * workspace's own catalogs exists.
 *
 * Which one it is is a flag rather than the name, so a rename does not lose it:
 * a skill made with no catalog named goes into the flagged catalog, and a new
 * agent is granted it. Where none is flagged - a workspace that already had
 * catalogs of its own before this existed, or one whose flagged catalog was
 * deleted - the first by name stands in, which is where such a skill went
 * before.
 */
@Service
class WorkspaceSkillCatalog(
    private val catalogs: SkillCatalogRepository,
    private val auditRecorder: WorkspaceAuditRecorder,
) {

    /**
     * The catalog the workspace flagged as its own, and nothing else - what a new agent is granted.
     * Never the first-by-name stand-in [of] falls back to: in a workspace whose catalogs predate the
     * flag, that is whichever catalog sorts first, and granting it to every new agent hands out a
     * catalog nobody chose to (UngrantedSkillsTest caught it).
     */
    fun flagged(workspaceId: Long): SkillCatalog? = catalogs.findDefaults(workspaceId).firstOrNull()

    /** The catalog a skill goes into when none is named, or null where the workspace has no catalog. */
    fun of(workspaceId: Long): SkillCatalog? =
        catalogs.findDefaults(workspaceId).firstOrNull() ?: catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).firstOrNull()

    /**
     * The catalog skills go into, made - by the system, and said so in the
     * workspace's audit - when the workspace has none at all.
     */
    @Transactional
    fun ensure(workspaceId: Long): SkillCatalog {
        of(workspaceId)?.let { return it }
        val made = catalogs.save(
            SkillCatalog(workspaceId = workspaceId, name = NAME, createdBy = SYSTEM, isDefault = true),
        )
        auditRecorder.recordAutomated(
            workspaceId,
            WorkspaceAuditCategory.AGENT,
            "Skill catalog $NAME added",
            SYSTEM,
        )
        return made
    }

    companion object {
        /** What it is called to begin with. Translated by the interface, in `pl.ts`. */
        const val NAME = "Workspace skills"

        private const val SYSTEM = "system"
    }
}
