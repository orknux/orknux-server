package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.SkillKeys
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import io.mszymanski.orknux.server.workspace.WorkspaceAuditCategory
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRecorder
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.data.method.annotation.Argument
import org.springframework.graphql.data.method.annotation.MutationMapping
import org.springframework.graphql.data.method.annotation.QueryMapping
import org.springframework.graphql.data.method.annotation.SchemaMapping
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * The recipes, and what each box shows of them. An administrator's, as the
 * boxes are: a recipe reaches every agent that may use a box granting it, so
 * writing one is writing to all of them.
 */
@Controller
class BoxRecipeAPI(
    private val catalogs: BoxRecipeCatalogRepository,
    private val recipes: BoxRecipeRepository,
    private val grants: BoxRecipeCatalogGrantRepository,
    private val marks: BoxRecipeMarkRepository,
    private val shown: BoxRecipes,
    private val boxes: Boxes,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
) {

    @QueryMapping
    fun boxRecipeCatalogs(): List<BoxRecipeCatalog> {
        access.requireAdmin()
        return catalogs.findAllByOrderByNameAsc()
    }

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "recipeCount")
    fun recipeCount(catalog: BoxRecipeCatalog): Int = recipes.countByCatalogId(requireNotNull(catalog.id)).toInt()

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "grantedTo")
    fun grantedTo(catalog: BoxRecipeCatalog): List<String> =
        grants.findByCatalogId(requireNotNull(catalog.id)).mapNotNull { boxes.byId(it.boxRef)?.name }.sorted()

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "createdAt")
    fun catalogCreatedAt(catalog: BoxRecipeCatalog): String = catalog.createdAt.toString()

    @QueryMapping
    fun boxRecipes(@Argument catalogId: Long?): List<BoxRecipe> {
        access.requireAdmin()
        return if (catalogId == null) recipes.findAllByOrderByNameAsc() else recipes.findByCatalogIdOrderByNameAsc(catalogId)
    }

    @QueryMapping
    fun boxRecipe(@Argument id: Long): BoxRecipe? {
        access.requireAdmin()
        return recipes.findByIdOrNull(id)
    }

    @SchemaMapping(typeName = "BoxRecipe", field = "catalogName")
    fun catalogName(recipe: BoxRecipe): String = catalogs.findByIdOrNull(recipe.catalogId)?.name.orEmpty()

    @SchemaMapping(typeName = "BoxRecipe", field = "lastModifiedAt")
    fun recipeModifiedAt(recipe: BoxRecipe): String = recipe.lastModifiedAt.toString()

    @QueryMapping
    fun boxRecipeGrants(@Argument boxId: String): BoxRecipeGrantsView {
        access.requireAdmin()
        return grantsOf(known(boxId))
    }

    @MutationMapping
    @Transactional
    fun createBoxRecipeCatalog(@Argument name: String): BoxRecipeCatalog {
        access.requireAdmin()
        val named = catalogName(name, null)
        val made = catalogs.save(BoxRecipeCatalog(name = named, createdBy = currentUser()))
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog $named added")
        return made
    }

    @MutationMapping
    @Transactional
    fun renameBoxRecipeCatalog(@Argument id: Long, @Argument name: String): BoxRecipeCatalog {
        access.requireAdmin()
        val catalog = catalogs.findByIdOrNull(id) ?: throw BoxRecipeCatalogNotFoundException(id)
        val named = catalogName(name, id)
        if (named == catalog.name) return catalog
        val was = catalog.name
        catalog.name = named
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog $was renamed to $named")
        return catalogs.save(catalog)
    }

    @MutationMapping
    @Transactional
    fun deleteBoxRecipeCatalog(@Argument id: Long): Boolean {
        access.requireAdmin()
        val catalog = catalogs.findByIdOrNull(id) ?: return false
        if (catalog.isDefault) throw BoxRecipeCatalogNotRemovableException(catalog.name)
        val held = recipes.findByCatalogIdOrderByNameAsc(id)
        // Said in code as well as by the foreign keys, so neither engine is left to decide what goes first.
        held.forEach { recipe -> marks.deleteAll(marks.findByRecipeId(requireNotNull(recipe.id))) }
        grants.deleteAll(grants.findByCatalogId(id))
        recipes.deleteAll(held)
        catalogs.delete(catalog)
        val with = if (held.isEmpty()) "" else " with ${held.size} ${if (held.size == 1) "recipe" else "recipes"}"
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog ${catalog.name} removed$with")
        return true
    }

    @MutationMapping
    @Transactional
    fun createBoxRecipe(@Argument input: BoxRecipeInput): BoxRecipe {
        access.requireAdmin()
        val catalogId = input.catalogId ?: throw BoxRecipeCatalogRequiredException()
        if (!catalogs.existsById(catalogId)) throw BoxRecipeCatalogNotFoundException(catalogId)
        val name = recipeName(input.name)
        val recipe = recipes.save(
            BoxRecipe(
                catalogId = catalogId,
                name = name,
                key = recipeKey(input.key, name, null),
                description = input.description?.trim()?.ifEmpty { null }?.take(500),
                content = input.content.orEmpty(),
                lastModifiedBy = currentUser(),
            ),
        )
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe $name added")
        return recipe
    }

    @MutationMapping
    @Transactional
    fun updateBoxRecipe(@Argument id: Long, @Argument input: BoxRecipeInput): BoxRecipe {
        access.requireAdmin()
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        input.catalogId?.let {
            if (!catalogs.existsById(it)) throw BoxRecipeCatalogNotFoundException(it)
            recipe.catalogId = it
        }
        recipe.name = recipeName(input.name)
        recipe.key = recipeKey(input.key ?: recipe.key, recipe.name, id)
        recipe.description = input.description?.trim()?.ifEmpty { null }?.take(500)
        input.content?.let { recipe.content = it }
        recipe.lastModifiedAt = OffsetDateTime.now()
        recipe.lastModifiedBy = currentUser()
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} changed")
        return recipes.save(recipe)
    }

    @MutationMapping
    @Transactional
    fun setBoxRecipeEnabled(@Argument id: Long, @Argument enabled: Boolean): BoxRecipe {
        access.requireAdmin()
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        if (recipe.enabled == enabled) return recipe
        recipe.enabled = enabled
        recipe.lastModifiedAt = OffsetDateTime.now()
        recipe.lastModifiedBy = currentUser()
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} ${if (enabled) "enabled" else "disabled"}")
        return recipes.save(recipe)
    }

    @MutationMapping
    @Transactional
    fun deleteBoxRecipe(@Argument id: Long): Boolean {
        access.requireAdmin()
        val recipe = recipes.findByIdOrNull(id) ?: return false
        marks.deleteAll(marks.findByRecipeId(id))
        recipes.delete(recipe)
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} removed")
        return true
    }

    @MutationMapping
    @Transactional
    fun setBoxRecipeGrants(
        @Argument boxId: String,
        @Argument catalogIds: List<Long>,
        @Argument always: List<Long>,
        @Argument hidden: List<Long>,
    ): BoxRecipeGrantsView {
        access.requireAdmin()
        val box = known(boxId)
        val wanted = catalogIds.toSet()
        wanted.firstOrNull { !catalogs.existsById(it) }?.let { throw BoxRecipeCatalogNotFoundException(it) }

        val before = grants.findByBoxRef(box.id).map { it.catalogId }.toSet()
        grants.deleteAll(grants.findByBoxRef(box.id).filter { it.catalogId !in wanted })
        grants.saveAll((wanted - before).map { BoxRecipeCatalogGrant(box.id, it) })

        // A recipe named in both is Hide: not showing it is the safer of the two readings.
        marks.deleteAll(marks.findByBoxRef(box.id))
        grants.flush()
        marks.flush()
        val kept = recipes.findAllById(always + hidden).filter { it.catalogId in wanted }.mapNotNull { it.id }.toSet()
        marks.saveAll(
            hidden.filter { it in kept }.distinct().map { BoxRecipeMark(box.id, it, BoxRecipeMarkKind.HIDE) } +
                always.filter { it in kept && it !in hidden }.distinct().map { BoxRecipeMark(box.id, it, BoxRecipeMarkKind.ALWAYS) },
        )

        val names = catalogs.findAllById(wanted + before).associate { requireNotNull(it.id) to it.name }
        (wanted - before).forEach { auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name} given recipe catalog ${names[it]}") }
        (before - wanted).forEach { auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name} no longer shows recipe catalog ${names[it]}") }
        if (wanted == before) auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Box ${box.name} recipes changed")
        return grantsOf(box)
    }

    private fun grantsOf(box: KnownBox): BoxRecipeGrantsView {
        val granted = grants.findByBoxRef(box.id).map { it.catalogId }
        val marked = marks.findByBoxRef(box.id).associate { it.recipeId to it.mark }
        val names = catalogs.findAllById(granted).associate { requireNotNull(it.id) to it.name.lowercase() }
        val shownRecipes = recipes.findByCatalogIdIn(granted)
            .sortedWith(compareBy({ names[it.catalogId].orEmpty() }, { it.name.lowercase() }))
            .map { recipe ->
                BoxRecipeShownView(
                    recipe,
                    when (marked[recipe.id]) {
                        BoxRecipeMarkKind.ALWAYS -> RecipeVisibility.ALWAYS
                        BoxRecipeMarkKind.HIDE -> RecipeVisibility.HIDE
                        null -> RecipeVisibility.OFFER
                    },
                )
            }
        return BoxRecipeGrantsView(box.id, granted.sorted(), shownRecipes)
    }

    private fun known(boxId: String): KnownBox = boxes.byId(boxId) ?: throw BoxNotFoundException(boxId)

    private fun catalogName(asked: String, id: Long?): String {
        val name = asked.trim()
        if (name.isEmpty() || name.length > 120) throw BoxRecipeNameInvalidException(asked)
        catalogs.findByNameIgnoreCase(name)?.takeIf { it.id != id }?.let { throw BoxRecipeCatalogNameTakenException(name) }
        return name
    }

    private fun recipeName(asked: String): String {
        val name = asked.trim()
        if (name.isEmpty() || name.length > 120) throw BoxRecipeNameInvalidException(asked)
        return name
    }

    /** Typed, or derived from the name; unique across the installation, a typed one refused when taken. */
    private fun recipeKey(typed: String?, name: String, id: Long?): String {
        val asked = typed?.trim()?.ifEmpty { null }
        if (asked != null) {
            if (!SkillKeys.usable(asked)) throw BoxRecipeKeyInvalidException(asked)
            recipes.findByKeyIgnoreCase(asked)?.takeIf { it.id != id }?.let { throw BoxRecipeKeyTakenException(asked) }
            return asked
        }
        val derived = SkillKeys.derive(name).ifEmpty { "recipe" }
        return SkillKeys.free(derived) { candidate -> recipes.findByKeyIgnoreCase(candidate)?.let { it.id != id } ?: false }
    }

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

class BoxRecipeInput(
    val catalogId: Long? = null,
    val name: String = "",
    val key: String? = null,
    val description: String? = null,
    val content: String? = null,
)

class BoxRecipeGrantsView(val boxId: String, val catalogIds: List<Long>, val recipes: List<BoxRecipeShownView>)

class BoxRecipeShownView(val recipe: BoxRecipe, val visibility: RecipeVisibility)

class BoxRecipeCatalogNotFoundException(val id: Long) : RuntimeException("There is no recipe catalog $id"), Refusal {
    override val arguments get() = mapOf("id" to id.toString())
}

class BoxRecipeNotFoundException(val id: Long) : RuntimeException("There is no recipe $id"), Refusal {
    override val arguments get() = mapOf("id" to id.toString())
}

class BoxRecipeCatalogNotRemovableException(val name: String) :
    RuntimeException("$name is the default recipe catalog, which every box starts with; it can be renamed but not deleted."), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class BoxRecipeCatalogRequiredException : RuntimeException("A recipe is made in a catalog: say which.")

class BoxRecipeCatalogNameTakenException(val name: String) :
    RuntimeException("A recipe catalog named \"$name\" already exists"), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class BoxRecipeNameInvalidException(val name: String) :
    RuntimeException("\"$name\" is not a name a recipe or a catalog can have. Give it 1 to 120 characters."), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class BoxRecipeKeyInvalidException(val key: String) :
    RuntimeException("\"$key\" is not a recipe id: letters, underscores and hyphens, up to 120."), Refusal {
    override val arguments get() = mapOf("key" to key)
}

class BoxRecipeKeyTakenException(val key: String) :
    RuntimeException("Another recipe already has the id \"$key\""), Refusal {
    override val arguments get() = mapOf("key" to key)
}
