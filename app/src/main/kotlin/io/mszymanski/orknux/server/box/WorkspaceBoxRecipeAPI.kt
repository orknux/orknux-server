package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional

/**
 * The boxes as a workspace sees them, and what each shows its agents.
 *
 * The boxes themselves are the installation's - an administrator registers
 * them and sets them up - so a workspace sees only what it needs to work with
 * one: its name, kind and label, and how many of its own agents may use it.
 * What it decides is the recipes: which of its own catalogs each box shows,
 * with each recipe marked Always, Offer or Hide, and - where Admin Settings
 * allow it - which of the installation's, overriding the administrator's
 * assignment for that box. [BoxRecipes.inWorkspace] is where the two are read
 * back together.
 *
 * Reading is anybody's who can see the workspace; changing it is whoever
 * administers it, because it changes what every agent there is told.
 */
@Controller
class WorkspaceBoxRecipeAPI(
    private val boxes: Boxes,
    private val catalogs: BoxRecipeCatalogRepository,
    private val recipes: BoxRecipeRepository,
    private val overrides: WorkspaceBoxRecipeOverrideRepository,
    private val grants: WorkspaceBoxRecipeGrantRepository,
    private val marks: WorkspaceBoxRecipeMarkRepository,
    private val shown: BoxRecipes,
    private val settings: BoxSettings,
    private val agents: AgentRepository,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
) {

    @QueryMapping
    @Transactional(readOnly = true)
    fun workspaceBoxes(@Argument workspaceId: Long): List<WorkspaceBoxView> {
        access.requireVisible(workspaceId)
        val allowed = settings.recipeOverrideAllowed()
        val overridden = overrides.findByWorkspaceId(workspaceId).map { it.boxRef }.toSet()
        val labels = agents.findByWorkspaceId(workspaceId, org.springframework.data.domain.Sort.unsorted()).filter { !it.temporary }.map { it.boxLabels.toSet() }
        return boxes.all().map { box ->
            val seen = shown.inWorkspace(box.id, workspaceId)
            WorkspaceBoxView(
                id = box.id,
                name = box.name,
                kind = box.kind,
                label = box.label,
                recipesOverridden = allowed && box.id in overridden,
                shownRecipes = seen.count { it.visibility != RecipeVisibility.HIDE },
                ownRecipes = seen.count { it.recipe.workspaceId == workspaceId && it.visibility != RecipeVisibility.HIDE },
                agents = labels.count { box.label != null && box.label in it },
            )
        }
    }

    @QueryMapping
    @Transactional(readOnly = true)
    fun workspaceBoxRecipeGrants(@Argument workspaceId: Long, @Argument boxId: String): WorkspaceBoxRecipeGrantsView {
        access.requireVisible(workspaceId)
        return grantsOf(workspaceId, known(boxId))
    }

    /**
     * What [boxId] shows this workspace's agents: [catalogIds] the catalogs -
     * its own, and the installation's where [override] is true - and the
     * recipes in them it marks Always or Hide; every other one is Offer.
     * Replaces what the workspace held for the box. With [override] false the
     * installation's recipes follow the administrator's assignment again, and
     * what the workspace had chosen of them is let go.
     */
    @MutationMapping
    @Transactional
    fun setWorkspaceBoxRecipeGrants(
        @Argument workspaceId: Long,
        @Argument boxId: String,
        @Argument override: Boolean,
        @Argument catalogIds: List<Long>,
        @Argument always: List<Long>,
        @Argument hidden: List<Long>,
    ): WorkspaceBoxRecipeGrantsView {
        access.requireAdministers(workspaceId)
        val box = known(boxId)
        if (override && !settings.recipeOverrideAllowed()) throw WorkspaceBoxRecipeOverrideOffException(box.name)

        val asked = catalogs.findAllById(catalogIds.toSet())
        val missing = catalogIds.toSet() - asked.mapNotNull { it.id }.toSet()
        missing.firstOrNull()?.let { throw BoxRecipeCatalogNotFoundException(it) }
        // Another workspace's catalog is not this one's to give, and is answered as not there.
        asked.firstOrNull { it.workspaceId != null && it.workspaceId != workspaceId }?.let { throw BoxRecipeCatalogNotFoundException(requireNotNull(it.id)) }
        val wanted = asked.filter { it.workspaceId == workspaceId || override }.mapNotNull { it.id }.toSet()

        val wasOverridden = overrides.existsByWorkspaceIdAndBoxRef(workspaceId, box.id)
        val before = grants.findByWorkspaceIdAndBoxRef(workspaceId, box.id).map { it.catalogId }.toSet()
        grants.deleteAll(grants.findByWorkspaceIdAndBoxRef(workspaceId, box.id).filter { it.catalogId !in wanted })
        grants.saveAll((wanted - before).map { WorkspaceBoxRecipeGrant(workspaceId, box.id, it) })
        when {
            override && !wasOverridden -> overrides.save(WorkspaceBoxRecipeOverride(workspaceId, box.id))
            !override && wasOverridden -> overrides.deleteById(WorkspaceBoxRecipeOverride.Key(workspaceId, box.id))
        }

        // A recipe named in both is Hide, as on the administrator's page: not showing it is the safer reading.
        marks.deleteAll(marks.findByWorkspaceIdAndBoxRef(workspaceId, box.id))
        grants.flush()
        marks.flush()
        val kept = recipes.findAllById((always + hidden).toSet()).filter { it.catalogId in wanted }.mapNotNull { it.id }.toSet()
        marks.saveAll(
            hidden.filter { it in kept }.distinct().map { WorkspaceBoxRecipeMark(workspaceId, box.id, it, BoxRecipeMarkKind.HIDE) } +
                always.filter { it in kept && it !in hidden }.distinct().map { WorkspaceBoxRecipeMark(workspaceId, box.id, it, BoxRecipeMarkKind.ALWAYS) },
        )

        when {
            override && !wasOverridden -> auditRecorder.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name}: this workspace chooses its recipes")
            !override && wasOverridden -> auditRecorder.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name}: recipes follow the administrator's again")
            else -> auditRecorder.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name} recipes changed")
        }
        return grantsOf(workspaceId, box)
    }

    private fun grantsOf(workspaceId: Long, box: KnownBox): WorkspaceBoxRecipeGrantsView {
        val allowed = settings.recipeOverrideAllowed()
        val chosen = shown.assignment(box.id, workspaceId)
        val admin = shown.assignment(box.id, null)
        return WorkspaceBoxRecipeGrantsView(
            boxId = box.id,
            boxName = box.name,
            overrideAllowed = allowed,
            overridden = chosen.overridden,
            catalogIds = chosen.catalogIds.sorted(),
            recipes = listed(chosen),
            adminCatalogIds = admin.catalogIds.sorted(),
            adminRecipes = listed(admin),
        )
    }

    /** Every recipe in the assignment's catalogs, enabled or not, with its mark: what the page draws. */
    private fun listed(chosen: BoxRecipes.Assignment): List<BoxRecipeShownView> {
        val names = catalogs.findAllById(chosen.catalogIds).associate { requireNotNull(it.id) to it.name.lowercase() }
        return recipes.findByCatalogIdIn(chosen.catalogIds)
            .sortedWith(compareBy({ if (it.workspaceId == null) 0 else 1 }, { names[it.catalogId].orEmpty() }, { it.name.lowercase() }))
            .map { recipe ->
                BoxRecipeShownView(
                    recipe,
                    when (chosen.marks[recipe.id]) {
                        BoxRecipeMarkKind.ALWAYS -> RecipeVisibility.ALWAYS
                        BoxRecipeMarkKind.HIDE -> RecipeVisibility.HIDE
                        null -> RecipeVisibility.OFFER
                    },
                )
            }
    }

    private fun known(boxId: String): KnownBox = boxes.byId(boxId) ?: throw BoxNotFoundException(boxId)
}

/** A box as a workspace lists it: nothing of its address or token, which are the administrator's. */
data class WorkspaceBoxView(
    val id: String,
    val name: String,
    val kind: BoxKind,
    val label: String?,
    /** Whether this workspace chooses the installation's recipes on it, and may. */
    val recipesOverridden: Boolean,
    /** Recipes its agents meet here, Always or Offer. */
    val shownRecipes: Int,
    /** Of those, the workspace's own. */
    val ownRecipes: Int,
    /** This workspace's agents granted its label. */
    val agents: Int,
)

class WorkspaceBoxRecipeGrantsView(
    val boxId: String,
    val boxName: String,
    val overrideAllowed: Boolean,
    val overridden: Boolean,
    val catalogIds: List<Long>,
    val recipes: List<BoxRecipeShownView>,
    val adminCatalogIds: List<Long>,
    val adminRecipes: List<BoxRecipeShownView>,
)

class WorkspaceBoxRecipeOverrideOffException(val box: String) :
    RuntimeException(
        "Workspaces follow the administrator's recipes on every box: choosing the installation's recipes on $box " +
            "is switched off in Admin Settings. This workspace's own recipes can still be given to it.",
    ),
    Refusal {
    override val arguments get() = mapOf("box" to box)
}
