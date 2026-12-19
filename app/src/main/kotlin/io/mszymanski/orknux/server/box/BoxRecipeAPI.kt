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
 * The recipes, and what each box shows of them.
 *
 * Two scopes. The installation's catalogs are an administrator's, as the boxes
 * are: a recipe there reaches every agent that may use a box granting it, so
 * writing one is writing to all of them. A workspace's catalogs are whoever
 * administers that workspace's, and reach only its agents, on the boxes the
 * workspace gives them to ([WorkspaceBoxRecipeAPI]). A catalog's scope is its
 * `workspaceId`, and everything in it - recipes, their keys, who may write
 * them, which audit log hears of it - follows from the catalog.
 */
@Controller
class BoxRecipeAPI(
    private val catalogs: BoxRecipeCatalogRepository,
    private val recipes: BoxRecipeRepository,
    private val grants: BoxRecipeCatalogGrantRepository,
    private val marks: BoxRecipeMarkRepository,
    private val workspaceGrants: WorkspaceBoxRecipeGrantRepository,
    private val workspaceMarks: WorkspaceBoxRecipeMarkRepository,
    private val shown: BoxRecipes,
    private val boxes: Boxes,
    private val access: WorkspaceAccess,
    private val auditRecorder: WorkspaceAuditRecorder,
    private val market: RecipeMarket,
    private val chains: RecipeChain,
    @param:org.springframework.context.annotation.Lazy
    private val variables: RecipeVariables,
) {

    /**
     * The installation's catalogs, or with [workspaceId] that workspace's -
     * and the installation's before them where [withInstallation] says so,
     * which a workspace reads to choose what its boxes show and what its own
     * recipes extend. Reading is anybody's who can see the workspace: its
     * agents read these recipes anyway.
     */
    @QueryMapping
    fun boxRecipeCatalogs(@Argument workspaceId: Long?, @Argument withInstallation: Boolean?): List<BoxRecipeCatalog> {
        if (workspaceId == null) {
            access.requireAdmin()
            return catalogs.ofScope(null)
        }
        access.requireVisible(workspaceId)
        shown.workspaceDefault(workspaceId)
        return (if (withInstallation == true) catalogs.ofScope(null) else emptyList()) + catalogs.ofScope(workspaceId)
    }

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "recipeCount")
    fun recipeCount(catalog: BoxRecipeCatalog): Int = recipes.countByCatalogId(requireNotNull(catalog.id)).toInt()

    /** The boxes granting it: the administrator's, or for a workspace's catalog, the boxes that workspace gives it to. */
    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "grantedTo")
    fun grantedTo(catalog: BoxRecipeCatalog): List<String> {
        val id = requireNotNull(catalog.id)
        val refs = if (catalog.workspaceId == null) grants.findByCatalogId(id).map { it.boxRef } else workspaceGrants.findByCatalogId(id).map { it.boxRef }
        return refs.distinct().mapNotNull { boxes.byId(it)?.name }.sorted()
    }

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "createdAt")
    fun catalogCreatedAt(catalog: BoxRecipeCatalog): String = catalog.createdAt.toString()

    /** As [boxRecipeCatalogs]: one catalog's, or every recipe of the scope asked for. */
    @QueryMapping
    fun boxRecipes(@Argument catalogId: Long?, @Argument workspaceId: Long?, @Argument withInstallation: Boolean?): List<BoxRecipe> {
        if (catalogId != null) {
            val catalog = catalogs.findByIdOrNull(catalogId) ?: return emptyList()
            requireReader(catalog.workspaceId, workspaceId)
            return recipes.findByCatalogIdOrderByNameAsc(catalogId)
        }
        if (workspaceId == null) {
            access.requireAdmin()
            return recipes.ofScope(null)
        }
        access.requireVisible(workspaceId)
        return (if (withInstallation == true) recipes.ofScope(null) else emptyList()) + recipes.ofScope(workspaceId)
    }

    @QueryMapping
    fun boxRecipe(@Argument id: Long): BoxRecipe? {
        val recipe = recipes.findByIdOrNull(id) ?: return null
        if (recipe.workspaceId == null) access.requireAdmin() else access.requireVisible(recipe.workspaceId!!)
        return recipe
    }

    @SchemaMapping(typeName = "BoxRecipeCatalog", field = "workspaceId")
    fun catalogWorkspaceId(catalog: BoxRecipeCatalog): Long? = catalog.workspaceId

    @SchemaMapping(typeName = "BoxRecipe", field = "workspaceId")
    fun recipeWorkspaceId(recipe: BoxRecipe): Long? = recipe.workspaceId

    @SchemaMapping(typeName = "BoxRecipe", field = "catalogName")
    fun catalogName(recipe: BoxRecipe): String = catalogs.findByIdOrNull(recipe.catalogId)?.name.orEmpty()

    @SchemaMapping(typeName = "BoxRecipe", field = "lastModifiedAt")
    fun recipeModifiedAt(recipe: BoxRecipe): String = recipe.lastModifiedAt.toString()

    @SchemaMapping(typeName = "BoxRecipe", field = "extendsKey")
    fun extendsKey(recipe: BoxRecipe): String? = recipe.extendsId?.let { recipes.findByIdOrNull(it) }?.key

    @SchemaMapping(typeName = "BoxRecipe", field = "extendsName")
    fun extendsName(recipe: BoxRecipe): String? = recipe.extendsId?.let { recipes.findByIdOrNull(it) }?.name

    @SchemaMapping(typeName = "BoxRecipe", field = "parameters")
    fun ownParameters(recipe: BoxRecipe): List<RecipeParameter> = RecipeChain.parametersOf(recipe)

    @SchemaMapping(typeName = "BoxRecipe", field = "bindings")
    fun ownBindings(recipe: BoxRecipe): List<RecipeBinding> = RecipeChain.bindingsOf(recipe)

    /** What it inherits, as an agent reads it above its own text; null where it extends nothing. */
    @SchemaMapping(typeName = "BoxRecipe", field = "inheritedText")
    fun inheritedText(recipe: BoxRecipe): String? = chains.inherited(recipe)

    /** Its whole text, before anything is filled. */
    @SchemaMapping(typeName = "BoxRecipe", field = "fullText")
    fun fullText(recipe: BoxRecipe): String = chains.text(recipe)

    @SchemaMapping(typeName = "BoxRecipe", field = "chainParameters")
    fun chainParameters(recipe: BoxRecipe): List<ChainParameter> = chains.parameters(recipe)

    @SchemaMapping(typeName = "BoxRecipe", field = "children")
    fun children(recipe: BoxRecipe): List<String> = chains.children(recipe).map { it.name }

    @SchemaMapping(typeName = "BoxRecipe", field = "marketEdited")
    fun marketEdited(recipe: BoxRecipe): Boolean = RecipeMarket.edited(recipe)

    /** What orknux.ai offers; asked afresh each time, and refused in words where it cannot be had. */
    @QueryMapping
    fun marketRecipes(@Argument query: String?, @Argument tag: String?): List<MarketRecipeView> {
        access.requireAdmin()
        return market.list(query, tag)
    }

    @SchemaMapping(typeName = "MarketRecipe", field = "installed")
    fun marketInstalled(offered: MarketRecipeView): BoxRecipe? = recipes.findByMarketSlug(offered.slug)

    /**
     * Copies an orknux.ai recipe into a catalog, the default one where none is
     * named. A copy and not a link: it is an ordinary recipe from here on,
     * editable and granted like any other, that remembers which slug and
     * version it was so [updateMarketRecipe] can find a newer one.
     */
    // Not @Transactional: orknux.ai is asked in here, and a database connection
    // held across a call that may take thirty seconds is one the pool goes without.
    @MutationMapping
    fun installMarketRecipe(@Argument slug: String, @Argument catalogId: Long?): BoxRecipe {
        access.requireAdmin()
        val catalog = if (catalogId == null) {
            catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull() ?: throw BoxRecipeCatalogRequiredException()
        } else {
            catalogs.findByIdOrNull(catalogId)?.takeIf { it.workspaceId == null } ?: throw BoxRecipeCatalogNotFoundException(catalogId)
        }
        val wanted = slug.trim()
        recipes.findByMarketSlug(wanted)?.let { throw MarketRecipeAlreadyInstalledException(wanted, it.name) }
        val offered = market.one(wanted) ?: throw MarketRecipeNotFoundException(wanted)
        // What it extends comes first, installed into the same catalog where it is not here yet, so the child has a parent to read.
        val parentId = offered.extends?.let { parentFor(it, requireNotNull(catalog.id), setOf(offered.slug)) }
        val recipe = BoxRecipe(catalogId = requireNotNull(catalog.id), lastModifiedBy = currentUser(), marketSlug = offered.slug)
        copy(offered, recipe)
        recipe.extendsId = parentId
        // The slug is the id where it is free, so a recipe reads the same on every installation that has it.
        recipe.key = if (SkillKeys.usable(offered.slug) && recipes.keyedIn(offered.slug, null) == null && !recipes.existsByKeyIgnoreCaseAndWorkspaceIdIsNotNull(offered.slug)) {
            offered.slug
        } else {
            recipeKey(null, recipe.name, null, null)
        }
        val saved = recipes.save(recipe)
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${saved.name} installed from orknux.ai")
        return saved
    }

    /**
     * Replaces an installed recipe's name, description and text with orknux.ai's
     * current version. A recipe edited here since it was copied is refused
     * unless [overwrite] says the edits may go - an update that silently threw
     * away somebody's changes would teach them never to edit, or never to update.
     */
    // Not @Transactional: orknux.ai is asked in here, and a database connection
    // held across a call that may take thirty seconds is one the pool goes without.
    @MutationMapping
    fun updateMarketRecipe(@Argument id: Long, @Argument overwrite: Boolean?): BoxRecipe {
        access.requireAdmin()
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        val slug = recipe.marketSlug ?: throw BoxRecipeNotFromMarketException(recipe.name)
        val offered = market.one(slug) ?: throw MarketRecipeNotFoundException(slug)
        val edited = RecipeMarket.edited(recipe)
        if (!edited && offered.version <= (recipe.marketVersion ?: 0)) return recipe
        if (edited && overwrite != true) throw MarketRecipeEditedException(recipe.name)
        copy(offered, recipe)
        offered.extends?.let { slug -> recipe.extendsId = parentFor(slug, recipe.catalogId, setOf(slug)) ?: recipe.extendsId }
        recipe.lastModifiedAt = OffsetDateTime.now()
        recipe.lastModifiedBy = currentUser()
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} updated from orknux.ai")
        return recipes.save(recipe)
    }

    /** orknux.ai's words into the recipe, and the digest of them that tells a later edit apart. */
    private fun copy(offered: MarketRecipeView, recipe: BoxRecipe) {
        recipe.name = offered.title.take(120)
        recipe.description = offered.summary.ifEmpty { null }?.take(500)
        recipe.content = offered.text
        // Taken as orknux.ai declares them; one it declares wrongly is left out rather than refusing the recipe.
        recipe.parameters = RecipeChain.writeParameters(offered.parameters.filter { runCatching { checkParameter(it) }.isSuccess }.distinctBy { it.name })
        recipe.marketVersion = offered.version
        recipe.marketDigest = RecipeMarket.digest(recipe)
    }

    /**
     * The recipe a market recipe extending [slug] is to extend here: the copy
     * already installed, or one installed now into [catalogId], with what it
     * extends in turn. [seen] stops a loop orknux.ai might answer.
     */
    private fun parentFor(slug: String, catalogId: Long, seen: Set<String>): Long? {
        recipes.findByMarketSlug(slug)?.let { return it.id }
        if (seen.size >= RecipeChain.MOST_DEPTH) return null
        val offered = market.one(slug) ?: throw MarketRecipeNotFoundException(slug)
        val grand = offered.extends?.takeIf { it !in seen }?.let { parentFor(it, catalogId, seen + it) }
        val parent = BoxRecipe(catalogId = catalogId, lastModifiedBy = currentUser(), marketSlug = offered.slug)
        copy(offered, parent)
        parent.extendsId = grand
        parent.key = if (SkillKeys.usable(offered.slug) && recipes.keyedIn(offered.slug, null) == null && !recipes.existsByKeyIgnoreCaseAndWorkspaceIdIsNotNull(offered.slug)) offered.slug else recipeKey(null, parent.name, null, null)
        val saved = recipes.save(parent)
        auditRecorder.record(null, WorkspaceAuditCategory.INTEGRATION, "Recipe ${saved.name} installed from orknux.ai, as what another extends")
        return saved.id
    }

    @QueryMapping
    fun boxRecipeGrants(@Argument boxId: String): BoxRecipeGrantsView {
        access.requireAdmin()
        return grantsOf(known(boxId))
    }

    /**
     * A catalog of the installation's, or with [workspaceId] one of that
     * workspace's - given to every box the workspace can use, so a recipe
     * written in it reaches the workspace's agents at Offer with nothing else
     * done, as the installation's default catalog does.
     */
    @MutationMapping
    @Transactional
    fun createBoxRecipeCatalog(@Argument name: String, @Argument workspaceId: Long?): BoxRecipeCatalog {
        requireWriter(workspaceId)
        val named = catalogName(name, null, workspaceId)
        val made = catalogs.save(BoxRecipeCatalog(name = named, createdBy = currentUser(), workspaceId = workspaceId))
        if (workspaceId != null) {
            workspaceGrants.saveAll(boxes.all().map { WorkspaceBoxRecipeGrant(workspaceId, it.id, requireNotNull(made.id)) })
        }
        auditRecorder.record(workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog $named added")
        return made
    }

    @MutationMapping
    @Transactional
    fun renameBoxRecipeCatalog(@Argument id: Long, @Argument name: String): BoxRecipeCatalog {
        val catalog = catalogs.findByIdOrNull(id) ?: throw BoxRecipeCatalogNotFoundException(id)
        requireWriter(catalog.workspaceId)
        val named = catalogName(name, id, catalog.workspaceId)
        if (named == catalog.name) return catalog
        val was = catalog.name
        catalog.name = named
        auditRecorder.record(catalog.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog $was renamed to $named")
        return catalogs.save(catalog)
    }

    @MutationMapping
    @Transactional
    fun deleteBoxRecipeCatalog(@Argument id: Long): Boolean {
        val catalog = catalogs.findByIdOrNull(id) ?: return false
        requireWriter(catalog.workspaceId)
        if (catalog.isDefault) throw BoxRecipeCatalogNotRemovableException(catalog.name)
        val held = recipes.findByCatalogIdOrderByNameAsc(id)
        // A recipe here that one elsewhere extends keeps the catalog; ones extending each other inside it go together.
        val going = held.map { it.id }.toSet()
        held.forEach { refuseWithChildren(it, going) }
        // Said in code as well as by the foreign keys, so neither engine is left to decide what goes first.
        held.forEach { recipe ->
            marks.deleteAll(marks.findByRecipeId(requireNotNull(recipe.id)))
            workspaceMarks.deleteAll(workspaceMarks.findByRecipeId(requireNotNull(recipe.id)))
        }
        grants.deleteAll(grants.findByCatalogId(id))
        workspaceGrants.deleteAll(workspaceGrants.findByCatalogId(id))
        recipes.deleteAll(held)
        shown.forgetRecipes(held.mapNotNull { it.id })
        catalogs.delete(catalog)
        val with = if (held.isEmpty()) "" else " with ${held.size} ${if (held.size == 1) "recipe" else "recipes"}"
        auditRecorder.record(catalog.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe catalog ${catalog.name} removed$with")
        return true
    }

    @MutationMapping
    @Transactional
    fun createBoxRecipe(@Argument input: BoxRecipeInput): BoxRecipe {
        val catalogId = input.catalogId ?: throw BoxRecipeCatalogRequiredException()
        val catalog = catalogs.findByIdOrNull(catalogId) ?: throw BoxRecipeCatalogNotFoundException(catalogId)
        requireWriter(catalog.workspaceId)
        val name = recipeName(input.name)
        val recipe = recipes.save(
            BoxRecipe(
                catalogId = catalogId,
                workspaceId = catalog.workspaceId,
                name = name,
                key = recipeKey(input.key, name, null, catalog.workspaceId),
                description = input.description?.trim()?.ifEmpty { null }?.take(500),
                content = input.content.orEmpty(),
                lastModifiedBy = currentUser(),
            ),
        )
        shape(recipe, input)
        auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe $name added")
        parentSaid(recipe, null)
        return recipes.save(recipe)
    }

    @MutationMapping
    @Transactional
    fun updateBoxRecipe(@Argument id: Long, @Argument input: BoxRecipeInput): BoxRecipe {
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        requireWriter(recipe.workspaceId)
        input.catalogId?.let {
            // Moved only within its scope: a workspace's recipe never becomes the installation's, nor another workspace's.
            val catalog = catalogs.findByIdOrNull(it)?.takeIf { one -> one.workspaceId == recipe.workspaceId }
                ?: throw BoxRecipeCatalogNotFoundException(it)
            recipe.catalogId = requireNotNull(catalog.id)
        }
        recipe.name = recipeName(input.name)
        recipe.key = recipeKey(input.key ?: recipe.key, recipe.name, id, recipe.workspaceId)
        recipe.description = input.description?.trim()?.ifEmpty { null }?.take(500)
        input.content?.let { recipe.content = it }
        val parentBefore = recipe.extendsId
        shape(recipe, input)
        recipe.lastModifiedAt = OffsetDateTime.now()
        recipe.lastModifiedBy = currentUser()
        auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} changed")
        parentSaid(recipe, parentBefore)
        return recipes.save(recipe)
    }

    /**
     * What a recipe extends, asks for and gives its parents, from [input]: each
     * left as it was where the input says nothing of it. Checked as a whole -
     * the parent first, since what may be bound depends on it.
     */
    private fun shape(recipe: BoxRecipe, input: BoxRecipeInput) {
        input.extendsKey?.let { asked ->
            val key = asked.trim()
            recipe.extendsId = if (key.isEmpty()) null else {
                // A workspace's recipe extends its own or the installation's; the installation's only its own.
                val parent = recipes.keyedFor(key, recipe.workspaceId) ?: throw BoxRecipeParentNotFoundException(key)
                chains.checkParent(recipe.id, requireNotNull(parent.id), recipe.name)
                parent.id
            }
        }
        input.parameters?.let { given ->
            val made = given.map { it.toParameter() }
            made.forEach(::checkParameter)
            made.groupBy { it.name }.entries.firstOrNull { it.value.size > 1 }
                ?.let { throw BoxRecipeParameterInvalidException(it.key, "it is declared twice") }
            val before = RecipeChain.secretsOf(recipe)
            recipe.parameters = RecipeChain.writeParameters(made)
            recipe.parameterSecrets = RecipeChain.writeSecrets(secretsGiven(made, given, before))
            val after = RecipeChain.secretsOf(recipe)
            (after.keys - before.keys).forEach { auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name}: secret $it set") }
            (before.keys - after.keys).forEach { auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name}: secret $it removed") }
            (after.keys intersect before.keys).filter { after[it] != before[it] }
                .forEach { auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name}: secret $it replaced") }
        }
        input.bindings?.let { given ->
            val inherited = recipe.extendsId?.let { recipes.findByIdOrNull(it) }?.let { chains.parameters(it) }.orEmpty().associateBy { it.name }
            val made = given.map { it.toBinding() }.filter { it.value != null || (it.catalog != null && it.variable != null) }
            made.forEach { binding ->
                val parameter = inherited[binding.name]
                    ?: throw BoxRecipeParameterInvalidException(binding.name, "the recipe it extends has no such parameter to give a value")
                if (binding.literal && parameter.parameter.kind == RecipeParameterKind.SECRET) {
                    throw BoxRecipeParameterInvalidException(binding.name, "it is a secret, so it takes a workspace secret rather than a typed value")
                }
            }
            made.groupBy { it.name }.entries.firstOrNull { it.value.size > 1 }
                ?.let { throw BoxRecipeParameterInvalidException(it.key, "it is given a value twice") }
            recipe.bindings = RecipeChain.writeBindings(made)
        }
    }

    /**
     * The secrets the recipe holds after a save: each secret parameter's typed
     * one where the input gives one, none where it says to clear it, and the
     * one held before otherwise - a browser is never sent a secret, so it
     * cannot send it back. A parameter no longer a secret keeps none.
     */
    private fun secretsGiven(made: List<RecipeParameter>, given: List<RecipeParameterInput>, before: Map<String, String>): Map<String, String> {
        val asked = given.associateBy { it.name.trim() }
        asked.values.firstOrNull { (it.secret?.length ?: 0) > 8000 }
            ?.let { throw BoxRecipeParameterInvalidException(it.name.trim(), "its secret is longer than 8000 characters") }
        return made.filter { it.kind == RecipeParameterKind.SECRET }.mapNotNull { one ->
            val input = asked[one.name]
            val value = when {
                !input?.secret.isNullOrEmpty() -> input?.secret
                input?.clearSecret == true -> null
                else -> before[one.name]
            }
            value?.let { one.name to it }
        }.toMap()
    }

    /**
     * The secret [id] holds for its parameter [parameter], for showing it on
     * the recipe's page - as a box's stored token is shown on its own. Audited;
     * null where none is held. Administrators only, as every recipe page is.
     */
    @org.springframework.graphql.data.method.annotation.MutationMapping
    fun revealBoxRecipeSecret(@Argument id: Long, @Argument parameter: String): String? {
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        requireWriter(recipe.workspaceId)
        val held = RecipeChain.secretsOf(recipe)[parameter] ?: return null
        auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name}: secret $parameter revealed")
        return held
    }

    private fun checkParameter(parameter: RecipeParameter) {
        if (!PARAMETER_NAME.matches(parameter.name)) {
            throw BoxRecipeParameterInvalidException(parameter.name, "a name is snake_case - lowercase letters, digits and underscores, starting with a letter - up to 60")
        }
        if ((parameter.label?.length ?: 0) > 120) throw BoxRecipeParameterInvalidException(parameter.name, "its label is longer than 120 characters")
        if ((parameter.description?.length ?: 0) > 500) throw BoxRecipeParameterInvalidException(parameter.name, "its description is longer than 500 characters")
        if ((parameter.default?.length ?: 0) > 2000) throw BoxRecipeParameterInvalidException(parameter.name, "its default is longer than 2000 characters")
        if (parameter.kind == RecipeParameterKind.SECRET && parameter.default != null) {
            throw BoxRecipeParameterInvalidException(parameter.name, "a secret has no default, since a default is written into the recipe for anybody to read")
        }
    }

    /** The audit's word when what a recipe extends changed. */
    private fun parentSaid(recipe: BoxRecipe, before: Long?) {
        if (recipe.extendsId == before) return
        val parent = recipe.extendsId?.let { recipes.findByIdOrNull(it) }
        auditRecorder.record(
            recipe.workspaceId,
            WorkspaceAuditCategory.INTEGRATION,
            if (parent == null) "Recipe ${recipe.name} no longer extends another" else "Recipe ${recipe.name} now extends ${parent.name}",
        )
    }

    /** Refused while other recipes extend [recipe], naming them, as a variable in use is refused. */
    private fun refuseWithChildren(recipe: BoxRecipe, going: Set<Long?> = setOf(recipe.id)) {
        val staying = chains.children(recipe).filter { it.id !in going }
        if (staying.isNotEmpty()) throw BoxRecipeHasChildrenException(recipe.name, staying.joinToString(", ") { it.name })
    }

    @MutationMapping
    @Transactional
    fun setBoxRecipeEnabled(@Argument id: Long, @Argument enabled: Boolean): BoxRecipe {
        val recipe = recipes.findByIdOrNull(id) ?: throw BoxRecipeNotFoundException(id)
        requireWriter(recipe.workspaceId)
        if (recipe.enabled == enabled) return recipe
        recipe.enabled = enabled
        recipe.lastModifiedAt = OffsetDateTime.now()
        recipe.lastModifiedBy = currentUser()
        auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} ${if (enabled) "enabled" else "disabled"}")
        return recipes.save(recipe)
    }

    @MutationMapping
    @Transactional
    fun deleteBoxRecipe(@Argument id: Long): Boolean {
        val recipe = recipes.findByIdOrNull(id) ?: return false
        requireWriter(recipe.workspaceId)
        refuseWithChildren(recipe)
        marks.deleteAll(marks.findByRecipeId(id))
        workspaceMarks.deleteAll(workspaceMarks.findByRecipeId(id))
        recipes.delete(recipe)
        shown.forgetRecipes(listOf(id))
        auditRecorder.record(recipe.workspaceId, WorkspaceAuditCategory.INTEGRATION, "Recipe ${recipe.name} removed")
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
        // The administrator's assignment names the installation's catalogs only; a workspace's are its own to give.
        val installation = catalogs.findAllById(wanted).filter { it.workspaceId == null }.mapNotNull { it.id }.toSet()
        wanted.firstOrNull { it !in installation }?.let { throw BoxRecipeCatalogNotFoundException(it) }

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

    private fun catalogName(asked: String, id: Long?, workspaceId: Long?): String {
        val name = asked.trim()
        if (name.isEmpty() || name.length > 120) throw BoxRecipeNameInvalidException(asked)
        catalogs.namedIn(name, workspaceId)?.takeIf { it.id != id }?.let { throw BoxRecipeCatalogNameTakenException(name) }
        return name
    }

    /** Who may read a catalog of [scope], asked from [workspaceId]: an administrator, or for a workspace's, anybody who can see it. */
    private fun requireReader(scope: Long?, workspaceId: Long?) {
        when {
            scope != null -> access.requireVisible(scope)
            // The installation's, read from a workspace choosing what its boxes show.
            workspaceId != null -> access.requireVisible(workspaceId)
            else -> access.requireAdmin()
        }
    }

    /** Who may write in a scope: an administrator for the installation's, whoever administers the workspace for its own. */
    private fun requireWriter(workspaceId: Long?) {
        if (workspaceId == null) access.requireAdmin() else access.requireAdministers(workspaceId)
    }

    private fun recipeName(asked: String): String {
        val name = asked.trim()
        if (name.isEmpty() || name.length > 120) throw BoxRecipeNameInvalidException(asked)
        return name
    }

    /**
     * Typed, or derived from the name; a typed one refused when taken.
     *
     * Unique within its scope, and never the same as one an agent of that
     * scope could also meet from the other: a workspace's key is not one of
     * the installation's, and the installation's is not one any workspace
     * already uses - otherwise `orkbox_recipe` would be handed one name for two
     * recipes on the same box.
     */
    private fun recipeKey(typed: String?, name: String, id: Long?, workspaceId: Long?): String {
        fun taken(candidate: String): Boolean {
            if (recipes.keyedIn(candidate, workspaceId)?.let { it.id != id } == true) return true
            return if (workspaceId == null) {
                recipes.existsByKeyIgnoreCaseAndWorkspaceIdIsNotNull(candidate)
            } else {
                recipes.keyedIn(candidate, null) != null
            }
        }
        val asked = typed?.trim()?.ifEmpty { null }
        if (asked != null) {
            if (!SkillKeys.usable(asked)) throw BoxRecipeKeyInvalidException(asked)
            if (taken(asked)) throw BoxRecipeKeyTakenException(asked)
            return asked
        }
        val derived = SkillKeys.derive(name).ifEmpty { "recipe" }
        return SkillKeys.free(derived) { candidate -> taken(candidate) }
    }

    private fun currentUser(): String = SecurityContextHolder.getContext().authentication?.name ?: "system"
}

class BoxRecipeInput(
    val catalogId: Long? = null,
    val name: String = "",
    val key: String? = null,
    val description: String? = null,
    val content: String? = null,
    /** The id (key) of the recipe it extends; empty for none, left out to keep what it has. */
    val extendsKey: String? = null,
    /** What it asks for; left out to keep what it has. */
    val parameters: List<RecipeParameterInput>? = null,
    /** Values it gives the parameters of what it extends; left out to keep what it has. */
    val bindings: List<RecipeBindingInput>? = null,
)

class RecipeParameterInput(
    val name: String = "",
    val label: String? = null,
    val description: String? = null,
    val kind: RecipeParameterKind = RecipeParameterKind.TEXT,
    val default: String? = null,
    val required: Boolean? = null,
    /** Secret only: a value typed in place, stored encrypted and never sent back. Left out to keep the one held. */
    val secret: String? = null,
    /** Secret only: drop the value held, so the parameter is filled only by what an agent or a recipe gives it. */
    val clearSecret: Boolean? = null,
) {
    fun toParameter() = RecipeParameter(
        name = name.trim(),
        label = label?.trim()?.ifEmpty { null },
        description = description?.trim()?.ifEmpty { null },
        kind = kind,
        default = default?.ifEmpty { null },
        required = required ?: false,
    )
}

class RecipeBindingInput(val name: String = "", val value: String? = null, val catalog: String? = null, val variable: String? = null) {
    fun toBinding() = RecipeBinding(
        name.trim(),
        value?.ifEmpty { null },
        catalog?.trim()?.ifEmpty { null },
        variable?.trim()?.ifEmpty { null },
    ).let { if (it.value != null) it.copy(catalog = null, variable = null) else it }
}

/** A parameter name: snake_case, up to 60 - what it is set as in a command, upper-cased, has to be an environment variable's name too. */
private val PARAMETER_NAME = Regex("[a-z][a-z0-9_]{0,59}")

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

/** orknux.ai's recipes could not be had: not configured, not reachable, or a question it does not know yet. */
class RecipeMarketUnavailableException(val why: String) :
    RuntimeException("Recipes on orknux.ai can't be reached right now: $why."), Refusal {
    override val arguments get() = mapOf("why" to why)
}

class MarketRecipeNotFoundException(val slug: String) :
    RuntimeException("orknux.ai has no recipe \"$slug\""), Refusal {
    override val arguments get() = mapOf("slug" to slug)
}

class MarketRecipeAlreadyInstalledException(val slug: String, val name: String) :
    RuntimeException("\"$slug\" from orknux.ai is already installed as $name; update that one instead."), Refusal {
    override val arguments get() = mapOf("slug" to slug, "name" to name)
}

class BoxRecipeNotFromMarketException(val name: String) :
    RuntimeException("$name was written here rather than installed from orknux.ai, so there is nothing to update it from."), Refusal {
    override val arguments get() = mapOf("name" to name)
}

class MarketRecipeEditedException(val name: String) :
    RuntimeException("$name has been edited here since it was installed. Updating it from orknux.ai overwrites those edits."), Refusal {
    override val arguments get() = mapOf("name" to name)
}
