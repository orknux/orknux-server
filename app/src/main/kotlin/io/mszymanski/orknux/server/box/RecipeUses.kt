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
    private val grants: BoxRecipeCatalogGrantRepository,
    private val marks: BoxRecipeMarkRepository,
    private val boxes: Boxes,
    private val agents: AgentRepository,
    private val workspaces: WorkspaceRepository,
    private val chains: RecipeChain,
    private val access: WorkspaceAccess,
) {

    @SchemaMapping(typeName = "BoxRecipe", field = "usedBy")
    @Transactional(readOnly = true)
    fun usedBy(recipe: BoxRecipe): List<RecipeUse> {
        access.requireAdmin()
        return of(recipe)
    }

    @Transactional(readOnly = true)
    fun of(recipe: BoxRecipe): List<RecipeUse> {
        val recipeId = requireNotNull(recipe.id)
        val extending = chains.children(recipe).map { RecipeUse(RecipeUseKind.RECIPE, it.id.toString(), it.name) }

        val granting = grants.findByCatalogId(recipe.catalogId).map { it.boxRef }.toSet()
        val boxMarks = marks.findByRecipeId(recipeId).associate { it.boxRef to it.mark }
        fun onBox(boxRef: String) = when (boxMarks[boxRef]) {
            BoxRecipeMarkKind.ALWAYS -> RecipeVisibility.ALWAYS
            BoxRecipeMarkKind.HIDE -> RecipeVisibility.HIDE
            null -> RecipeVisibility.OFFER
        }
        val offering = boxes.all().filter { it.id in granting }
        val onBoxes = offering.map { RecipeUse(RecipeUseKind.BOX, it.id, it.name, visibility = onBox(it.id)) }

        if (!recipe.enabled || offering.isEmpty()) return extending + onBoxes
        val names = workspaces.findAll().associate { requireNotNull(it.id) to it.name }
        val meeting = agents.findAll().mapNotNull { agent ->
            val labels = agent.boxLabels.toSet()
            val seen = offering.filter { it.label != null && it.label in labels }.map { box ->
                agent.recipeMarks.firstOrNull { it.boxRef == box.id && it.recipeId == recipeId }?.mark ?: onBox(box.id)
            }
            // The plainest way it meets it: Always on one box beats Offer on another.
            val best = seen.filter { it != RecipeVisibility.HIDE }.minByOrNull { it.ordinal } ?: return@mapNotNull null
            RecipeUse(RecipeUseKind.AGENT, agent.id.toString(), agent.name, agent.workspaceId, names[agent.workspaceId], best)
        }.sortedWith(compareBy({ it.workspaceName.orEmpty().lowercase() }, { it.name.lowercase() }))
        return extending + onBoxes + meeting
    }
}
