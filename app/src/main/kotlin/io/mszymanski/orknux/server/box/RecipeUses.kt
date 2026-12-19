package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional

enum class RecipeUseKind { RECIPE, BOX, AGENT }

/**
 * One thing a recipe reaches: a recipe extending it, a box offering it, or an
 * agent that meets it on one of its boxes. [visibility] is how that box or
 * agent shows it, and null for a recipe.
 */
data class RecipeUse(
    val kind: RecipeUseKind,
    val id: String,
    val name: String,
    val workspaceId: Long? = null,
    val workspaceName: String? = null,
    val visibility: RecipeVisibility? = null,
)

/**
 * What a recipe is used by, for its page: who would read different words if it
 * were edited, and who would lose it if it were deleted.
 *
 * Derived on every ask from the same grants and marks [BoxRecipes.ofBox] reads,
 * never stored. A box is listed with its own mark, Hide included, because the
 * box still holds the recipe and an administrator may want to show it; an
 * agent is listed only where it meets the recipe - Always or Offer, its own
 * mark over the box's - because one that hides it on every box does not use it.
 * A recipe switched off reaches no agent, so none is listed.
 */
@Controller
class RecipeUses(
    private val boxes: Boxes,
    private val shown: BoxRecipes,
    private val agents: AgentRepository,
    private val workspaces: WorkspaceRepository,
    private val chains: RecipeChain,
    private val access: WorkspaceAccess,
) {

    @SchemaMapping(typeName = "BoxRecipe", field = "usedBy")
    @Transactional(readOnly = true)
    fun usedBy(recipe: BoxRecipe): List<RecipeUse> {
        if (recipe.workspaceId == null) access.requireAdmin() else access.requireVisible(recipe.workspaceId!!)
        return of(recipe)
    }

    /**
     * A workspace's recipe is used only inside that workspace: on the boxes it
     * gave the catalog to, by its own agents. The installation's is listed on
     * the boxes as the administrator assigned it, and by every agent that
     * meets it - which, where a workspace chose the installation's recipes on
     * a box itself, is that workspace's choice and not the administrator's.
     */
    @Transactional(readOnly = true)
    fun of(recipe: BoxRecipe): List<RecipeUse> {
        val recipeId = requireNotNull(recipe.id)
        val extending = chains.children(recipe).map { RecipeUse(RecipeUseKind.RECIPE, it.id.toString(), it.name) }

        val all = boxes.all()
        val onBoxes = all.mapNotNull { box ->
            shown.inWorkspace(box.id, recipe.workspaceId, includeDisabled = true).firstOrNull { it.recipe.id == recipeId }
                ?.let { RecipeUse(RecipeUseKind.BOX, box.id, box.name, visibility = it.visibility) }
        }

        if (!recipe.enabled) return extending + onBoxes
        val names = workspaces.findAll().associate { requireNotNull(it.id) to it.name }
        val meeting = agents.findAll()
            .filter { !it.temporary && (recipe.workspaceId == null || it.workspaceId == recipe.workspaceId) }
            .mapNotNull { agent ->
                val labels = agent.boxLabels.toSet()
                val seen = all.filter { it.label != null && it.label in labels }.mapNotNull { box ->
                    shown.ofBox(box.id, agent).firstOrNull { it.recipe.id == recipeId }?.visibility
                }
                // The plainest way it meets it: Always on one box beats Offer on another.
                val best = seen.filter { it != RecipeVisibility.HIDE }.minByOrNull { it.ordinal } ?: return@mapNotNull null
                RecipeUse(RecipeUseKind.AGENT, agent.id.toString(), agent.name, agent.workspaceId, names[agent.workspaceId], best)
            }.sortedWith(compareBy({ it.workspaceName.orEmpty().lowercase() }, { it.name.lowercase() }))
        return extending + onBoxes + meeting
    }
}
