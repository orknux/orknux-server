package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.SkillKeys
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.IdClass
import jakarta.persistence.Table
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.io.Serializable
import java.time.OffsetDateTime

/*
 * Recipes: skills bound to boxes rather than agents.
 *
 * A skill says how a workspace goes about something, so it is the agent's. A
 * recipe says how a *box* is to be worked in - which JDK is where, how its
 * Docker is started, the one build command that works there - so it belongs
 * to the box, and an agent meets it by being able to use the box rather than
 * by being granted it. Installation-wide, as boxes are, and administered with
 * them; kept in catalogs as skills and memories are.
 *
 * A box grants catalogs, and marks a recipe in one Always or Hide; every other
 * recipe in a granted catalog is Offer. The exception is stored rather than
 * the rule, as an agent's skill marks are, so a recipe added to a granted
 * catalog later arrives at Offer without anybody revisiting the box.
 */

@Entity
@Table(name = "box_recipe_catalog")
class BoxRecipeCatalog(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(nullable = false, length = 120)
    var name: String = "",

    @Column(name = "created_at", nullable = false)
    val createdAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "created_by", nullable = false, length = 255)
    val createdBy: String = "",

    /**
     * The one catalog that is always there, so a recipe can be written before
     * anybody has set anything up, and every box is given it when it is made.
     * A flag rather than a name: it can be renamed, and stays the default.
     * It cannot be deleted.
     */
    @Column(name = "is_default", nullable = false)
    val isDefault: Boolean = false,

    /**
     * The workspace this catalog belongs to, or null for the installation's.
     * A workspace's catalog is written by whoever administers that workspace,
     * and reaches only that workspace's agents, on the boxes the workspace
     * gives it to; see [WorkspaceBoxRecipeGrant].
     */
    @Column(name = "workspace_id")
    val workspaceId: Long? = null,
)

interface BoxRecipeCatalogRepository : JpaRepository<BoxRecipeCatalog, Long> {
    /** The installation's catalogs. */
    fun findByWorkspaceIdIsNullOrderByNameAsc(): List<BoxRecipeCatalog>
    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<BoxRecipeCatalog>
    fun findByNameIgnoreCaseAndWorkspaceIdIsNull(name: String): BoxRecipeCatalog?
    fun findByNameIgnoreCaseAndWorkspaceId(name: String, workspaceId: Long): BoxRecipeCatalog?
    /** The installation's default catalog; each workspace has one of its own as well, see [BoxRecipes.workspaceDefault]. */
    fun findFirstByIsDefaultTrueAndWorkspaceIdIsNull(): BoxRecipeCatalog?
    fun findFirstByWorkspaceIdAndIsDefaultTrue(workspaceId: Long): BoxRecipeCatalog?
    fun findByIsDefaultTrueAndWorkspaceIdIsNotNull(): List<BoxRecipeCatalog>

    /** The catalogs of one scope: the installation's where [workspaceId] is null. */
    fun ofScope(workspaceId: Long?): List<BoxRecipeCatalog> =
        if (workspaceId == null) findByWorkspaceIdIsNullOrderByNameAsc() else findByWorkspaceIdOrderByNameAsc(workspaceId)

    fun namedIn(name: String, workspaceId: Long?): BoxRecipeCatalog? =
        if (workspaceId == null) findByNameIgnoreCaseAndWorkspaceIdIsNull(name) else findByNameIgnoreCaseAndWorkspaceId(name, workspaceId)
}

@Entity
@Table(name = "box_recipe")
class BoxRecipe(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long? = null,

    @Column(name = "catalog_id", nullable = false)
    var catalogId: Long = 0,

    @Column(nullable = false, length = 120)
    var name: String = "",

    /** What a tool call names it by; the skill rule, unique across the installation. */
    @Column(name = "recipe_key", nullable = false, length = 120)
    var key: String = "",

    @Column(length = 500)
    var description: String? = null,

    /** Markdown: what an agent reads. */
    @Column(nullable = false, columnDefinition = "TEXT")
    var content: String = "",

    @Column(nullable = false)
    var enabled: Boolean = true,

    @Column(name = "last_modified_at", nullable = false)
    var lastModifiedAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "last_modified_by", nullable = false, length = 255)
    var lastModifiedBy: String = "",

    /**
     * The orknux.ai recipe this is a copy of, by its slug, which orknux.ai
     * keeps for ever; null for a recipe written here. What an update finds it
     * again by, and what stops the same one being installed twice.
     */
    @Column(name = "market_slug", length = 120)
    var marketSlug: String? = null,

    /** The orknux.ai version copied, so a higher one can be offered as an update. */
    @Column(name = "market_version")
    var marketVersion: Int? = null,

    /**
     * A digest of the name, description and text as orknux.ai's version left
     * them. An installed recipe stays editable, and comparing this with what
     * it holds now is how an update knows it would overwrite somebody's edits -
     * a digest rather than a flag, so an edit taken back again is no edit.
     */
    @Column(name = "market_digest", length = 64)
    var marketDigest: String? = null,

    /**
     * The recipe this one extends, by id: what an agent reads is that one's
     * text, whole and as it is now, followed by this one's under its name. A
     * parent changed later - edited, or updated from orknux.ai - changes every
     * child without touching it. See [RecipeChain].
     */
    @Column(name = "extends_id")
    var extendsId: Long? = null,

    /**
     * What this recipe asks for, as JSON: a list of [RecipeParameter]. Its
     * text reads one as `{{param:name}}`; null and an empty list are none.
     * JSON rather than a table because it is the recipe's own shape, read and
     * written whole with it, and never asked about on its own.
     */
    @Column(name = "parameters", columnDefinition = "TEXT")
    var parameters: String? = null,

    /** Values this recipe gives the parameters of the recipes it extends, as JSON: a list of [RecipeBinding]. */
    @Column(name = "bindings", columnDefinition = "TEXT")
    var bindings: String? = null,

    /**
     * The secrets this recipe gives its own secret parameters, typed in place:
     * a JSON object of parameter name to value, encrypted whole as every
     * credential is. Kept apart from [parameters] because those are the
     * recipe's shape - sent to every browser, written into every export and
     * every version - and a secret is none of that. What reads it is
     * [RecipeChain.secretsOf]; a browser is told only that one is set.
     */
    @jakarta.persistence.Convert(converter = io.mszymanski.orknux.connector.security.SecretConverter::class)
    @Column(name = "parameter_secrets", columnDefinition = "TEXT")
    var parameterSecrets: String? = null,

    /**
     * Its catalog's workspace, or null for the installation's: kept on the
     * recipe as well, so its key is unique within its own scope. Set from the
     * catalog and never moved across scopes.
     */
    @Column(name = "workspace_id")
    var workspaceId: Long? = null,
) {
    override fun toString(): String = "BoxRecipe(id=$id, key=$key, name=$name)"
}

interface BoxRecipeRepository : JpaRepository<BoxRecipe, Long> {
    fun findByCatalogIdOrderByNameAsc(catalogId: Long): List<BoxRecipe>
    fun findByWorkspaceIdIsNullOrderByNameAsc(): List<BoxRecipe>
    fun findByWorkspaceIdOrderByNameAsc(workspaceId: Long): List<BoxRecipe>
    fun findByKeyIgnoreCaseAndWorkspaceIdIsNull(key: String): BoxRecipe?
    fun findByKeyIgnoreCaseAndWorkspaceId(key: String, workspaceId: Long): BoxRecipe?
    fun existsByKeyIgnoreCaseAndWorkspaceIdIsNotNull(key: String): Boolean

    /** One scope's recipes: the installation's where [workspaceId] is null. */
    fun ofScope(workspaceId: Long?): List<BoxRecipe> =
        if (workspaceId == null) findByWorkspaceIdIsNullOrderByNameAsc() else findByWorkspaceIdOrderByNameAsc(workspaceId)

    /** The recipe of one scope with [key]. */
    fun keyedIn(key: String, workspaceId: Long?): BoxRecipe? =
        if (workspaceId == null) findByKeyIgnoreCaseAndWorkspaceIdIsNull(key) else findByKeyIgnoreCaseAndWorkspaceId(key, workspaceId)

    /**
     * What [key] names as seen from [workspaceId]: the workspace's own recipe
     * first, then the installation's - the two a workspace's recipe may extend,
     * and the two an agent of it meets.
     */
    fun keyedFor(key: String, workspaceId: Long?): BoxRecipe? =
        workspaceId?.let { findByKeyIgnoreCaseAndWorkspaceId(key, it) } ?: findByKeyIgnoreCaseAndWorkspaceIdIsNull(key)
    fun countByCatalogId(catalogId: Long): Long
    fun findByCatalogIdIn(catalogIds: Collection<Long>): List<BoxRecipe>
    fun findByMarketSlug(marketSlug: String): BoxRecipe?
    fun findByExtendsId(extendsId: Long): List<BoxRecipe>
}

/** One box's grant of one catalog. `boxRef` is the box's id, or `local`. */
@Entity
@Table(name = "box_recipe_catalog_grant")
@IdClass(BoxRecipeCatalogGrant.Key::class)
class BoxRecipeCatalogGrant(
    @Id
    @Column(name = "box_ref", nullable = false, length = 40)
    val boxRef: String = "",

    @Id
    @Column(name = "catalog_id", nullable = false)
    val catalogId: Long = 0,
) {
    data class Key(val boxRef: String = "", val catalogId: Long = 0) : Serializable
}

interface BoxRecipeCatalogGrantRepository : JpaRepository<BoxRecipeCatalogGrant, BoxRecipeCatalogGrant.Key> {
    fun findByBoxRef(boxRef: String): List<BoxRecipeCatalogGrant>
    fun findByCatalogId(catalogId: Long): List<BoxRecipeCatalogGrant>
}

/** How a box shows a recipe it was not left to the default for. */
enum class BoxRecipeMarkKind { ALWAYS, HIDE }

@Entity
@Table(name = "box_recipe_mark")
@IdClass(BoxRecipeMark.Key::class)
class BoxRecipeMark(
    @Id
    @Column(name = "box_ref", nullable = false, length = 40)
    val boxRef: String = "",

    @Id
    @Column(name = "recipe_id", nullable = false)
    val recipeId: Long = 0,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var mark: BoxRecipeMarkKind = BoxRecipeMarkKind.ALWAYS,
) {
    data class Key(val boxRef: String = "", val recipeId: Long = 0) : Serializable
}

interface BoxRecipeMarkRepository : JpaRepository<BoxRecipeMark, BoxRecipeMark.Key> {
    fun findByBoxRef(boxRef: String): List<BoxRecipeMark>
    fun findByRecipeId(recipeId: Long): List<BoxRecipeMark>
}

/**
 * A workspace's word on one box: that it chooses which of the installation's
 * catalogs and recipes the box shows its agents, instead of following the
 * administrator's assignment. Only heard while Admin Settings allow it
 * ([BoxSettings.recipeOverrideAllowed]); what it chose is kept either way, so
 * switching that back on restores it.
 */
@Entity
@Table(name = "workspace_box_recipe_override")
@IdClass(WorkspaceBoxRecipeOverride.Key::class)
class WorkspaceBoxRecipeOverride(
    @Id
    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long = 0,

    @Id
    @Column(name = "box_ref", nullable = false, length = 40)
    val boxRef: String = "",
) {
    data class Key(val workspaceId: Long = 0, val boxRef: String = "") : Serializable
}

interface WorkspaceBoxRecipeOverrideRepository : JpaRepository<WorkspaceBoxRecipeOverride, WorkspaceBoxRecipeOverride.Key> {
    fun findByWorkspaceId(workspaceId: Long): List<WorkspaceBoxRecipeOverride>
    fun existsByWorkspaceIdAndBoxRef(workspaceId: Long, boxRef: String): Boolean
    fun findByBoxRef(boxRef: String): List<WorkspaceBoxRecipeOverride>
}

/**
 * A workspace's grant of one catalog on one box: always one of its own
 * catalogs, or one of the installation's where it overrides that box.
 */
@Entity
@Table(name = "workspace_box_recipe_grant")
@IdClass(WorkspaceBoxRecipeGrant.Key::class)
class WorkspaceBoxRecipeGrant(
    @Id
    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long = 0,

    @Id
    @Column(name = "box_ref", nullable = false, length = 40)
    val boxRef: String = "",

    @Id
    @Column(name = "catalog_id", nullable = false)
    val catalogId: Long = 0,
) {
    data class Key(val workspaceId: Long = 0, val boxRef: String = "", val catalogId: Long = 0) : Serializable
}

interface WorkspaceBoxRecipeGrantRepository : JpaRepository<WorkspaceBoxRecipeGrant, WorkspaceBoxRecipeGrant.Key> {
    fun findByWorkspaceIdAndBoxRef(workspaceId: Long, boxRef: String): List<WorkspaceBoxRecipeGrant>
    fun findByWorkspaceId(workspaceId: Long): List<WorkspaceBoxRecipeGrant>
    fun findByCatalogId(catalogId: Long): List<WorkspaceBoxRecipeGrant>
    fun findByBoxRef(boxRef: String): List<WorkspaceBoxRecipeGrant>
}

/** A workspace's Always or Hide on one recipe on one box, as [BoxRecipeMark] is a box's own. */
@Entity
@Table(name = "workspace_box_recipe_mark")
@IdClass(WorkspaceBoxRecipeMark.Key::class)
class WorkspaceBoxRecipeMark(
    @Id
    @Column(name = "workspace_id", nullable = false)
    val workspaceId: Long = 0,

    @Id
    @Column(name = "box_ref", nullable = false, length = 40)
    val boxRef: String = "",

    @Id
    @Column(name = "recipe_id", nullable = false)
    val recipeId: Long = 0,

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    var mark: BoxRecipeMarkKind = BoxRecipeMarkKind.ALWAYS,
) {
    data class Key(val workspaceId: Long = 0, val boxRef: String = "", val recipeId: Long = 0) : Serializable
}

interface WorkspaceBoxRecipeMarkRepository : JpaRepository<WorkspaceBoxRecipeMark, WorkspaceBoxRecipeMark.Key> {
    fun findByWorkspaceIdAndBoxRef(workspaceId: Long, boxRef: String): List<WorkspaceBoxRecipeMark>
    fun findByRecipeId(recipeId: Long): List<WorkspaceBoxRecipeMark>
    fun findByBoxRef(boxRef: String): List<WorkspaceBoxRecipeMark>
}

/** How a box shows one recipe: in front of an agent before it opens a session, found when looked for, or not at all. */
enum class RecipeVisibility { ALWAYS, OFFER, HIDE }

/** A recipe as one box shows it. */
data class BoxShownRecipe(val recipe: BoxRecipe, val catalog: String, val visibility: RecipeVisibility)

/** A recipe a search found, with the lines of it that say what was asked. */
data class BoxRecipeMatch(val shown: BoxShownRecipe, val lines: List<String>)

/** What a default recipe catalog is called when it is made, the installation's and each workspace's. */
const val DEFAULT_CATALOG = "General"

/**
 * What each box shows of the recipes, and the search an agent makes in them.
 * The one place that turns a box's grants and marks into what an agent meets,
 * so the briefing, orkbox_open and orkbox_recipes cannot disagree.
 */
@Service
class BoxRecipes(
    private val catalogs: BoxRecipeCatalogRepository,
    private val recipes: BoxRecipeRepository,
    private val grants: BoxRecipeCatalogGrantRepository,
    private val marks: BoxRecipeMarkRepository,
    private val workspaceOverrides: WorkspaceBoxRecipeOverrideRepository,
    private val workspaceGrants: WorkspaceBoxRecipeGrantRepository,
    private val workspaceMarks: WorkspaceBoxRecipeMarkRepository,
    private val settings: BoxSettings,
    private val boxes: Boxes,
    private val agents: AgentRepository,
    private val chains: RecipeChain,
) {

    /**
     * Every enabled recipe in a catalog the box grants, with how it shows it to
     * [agent] - the agent's own mark where it set one, the box's otherwise - or
     * as the box marks it where no agent is asked. Hide included, for the pages.
     *
     * The one place an agent's marks are applied, so the briefing, orkbox_open,
     * orkbox_recipes and orkbox_recipe cannot disagree about what it sees. What
     * "the box's" mark is depends on the agent's workspace: see [inWorkspace].
     */
    @Transactional(readOnly = true)
    fun ofBox(boxRef: String, agent: Agent?): List<BoxShownRecipe> {
        val shown = inWorkspace(boxRef, agent?.workspaceId)
        val own = agent?.recipeMarks.orEmpty().filter { it.boxRef == boxRef }.associate { it.recipeId to it.mark }
        if (own.isEmpty()) return shown
        return shown.map { one -> own[one.recipe.id]?.let { one.copy(visibility = it) } ?: one }
    }

    /** As the administrator assigned them: the box's own catalogs and marks, the installation's recipes only. */
    @Transactional(readOnly = true)
    fun ofBox(boxRef: String): List<BoxShownRecipe> = inWorkspace(boxRef, null)

    /**
     * What the box shows the agents of [workspaceId], before any agent's own
     * marks: the installation's recipes as the administrator assigned them -
     * or as the workspace did, where it overrides this box and Admin Settings
     * allow that - followed by the workspace's own recipes in the catalogs it
     * gave the box. Null is the administrator's assignment alone.
     */
    @Transactional(readOnly = true)
    fun inWorkspace(boxRef: String, workspaceId: Long?, includeDisabled: Boolean = false): List<BoxShownRecipe> {
        val chosen = assignment(boxRef, workspaceId)
        if (chosen.catalogIds.isEmpty()) return emptyList()
        val named = catalogs.findAllById(chosen.catalogIds)
            .filter { it.workspaceId == null || it.workspaceId == workspaceId }
            .associateBy { requireNotNull(it.id) }
        return recipes.findByCatalogIdIn(named.keys)
            .filter { includeDisabled || it.enabled }
            .sortedWith(
                compareBy<BoxRecipe>(
                    // The installation's first, then the workspace's own, each by catalog and name.
                    { if (named[it.catalogId]?.workspaceId == null) 0 else 1 },
                    { named[it.catalogId]?.name.orEmpty().lowercase() },
                    { it.name.lowercase() },
                ),
            )
            .map { recipe -> BoxShownRecipe(recipe, named[recipe.catalogId]?.name.orEmpty(), visibilityOf(chosen.marks[recipe.id])) }
    }

    /** Which catalogs a box grants, and its marks, as one workspace has them; see [inWorkspace]. */
    data class Assignment(val catalogIds: Set<Long>, val marks: Map<Long, BoxRecipeMarkKind>, val overridden: Boolean)

    @Transactional(readOnly = true)
    fun assignment(boxRef: String, workspaceId: Long?): Assignment {
        val adminCatalogs = grants.findByBoxRef(boxRef).map { it.catalogId }.toSet()
        val adminMarks = marks.findByBoxRef(boxRef).associate { it.recipeId to it.mark }
        if (workspaceId == null) return Assignment(adminCatalogs, adminMarks, false)
        val wsGrants = workspaceGrants.findByWorkspaceIdAndBoxRef(workspaceId, boxRef).map { it.catalogId }.toSet()
        val wsMarks = workspaceMarks.findByWorkspaceIdAndBoxRef(workspaceId, boxRef).associate { it.recipeId to it.mark }
        val overridden = overrides(workspaceId, boxRef)
        val scopes = catalogs.findAllById(wsGrants + adminCatalogs).associate { requireNotNull(it.id) to it.workspaceId }
        // Of what the workspace holds, its own catalogs always count, and the installation's only while it overrides.
        val ownCatalogs = wsGrants.filter { scopes[it] == workspaceId }.toSet()
        val installationCatalogs = if (overridden) wsGrants.filter { it in scopes && scopes[it] == null }.toSet() else adminCatalogs
        val ownRecipes = if (ownCatalogs.isEmpty()) emptySet() else recipes.findByCatalogIdIn(ownCatalogs).mapNotNull { it.id }.toSet()
        val installationMarks = if (overridden) wsMarks.filterKeys { it !in ownRecipes } else adminMarks
        return Assignment(installationCatalogs + ownCatalogs, installationMarks + wsMarks.filterKeys { it in ownRecipes }, overridden)
    }

    /** Whether [workspaceId] decides the installation's recipes on [boxRef] itself: it said so, and Admin Settings let it. */
    fun overrides(workspaceId: Long, boxRef: String): Boolean =
        settings.recipeOverrideAllowed() && workspaceOverrides.existsByWorkspaceIdAndBoxRef(workspaceId, boxRef)

    private fun visibilityOf(mark: BoxRecipeMarkKind?) = when (mark) {
        BoxRecipeMarkKind.ALWAYS -> RecipeVisibility.ALWAYS
        BoxRecipeMarkKind.HIDE -> RecipeVisibility.HIDE
        null -> RecipeVisibility.OFFER
    }

    /** Every recipe there is, for what is asked of all of them at once: which names some recipe declares secret. */
    fun allRecipes(): List<BoxRecipe> = recipes.findAll()

    /** One recipe by its row id, or null. */
    fun recipe(id: Long): BoxRecipe? = recipes.findById(id).orElse(null)

    /** What an agent may meet on a box: everything but Hide. */
    fun shownOn(boxRef: String, agent: Agent? = null): List<BoxShownRecipe> =
        ofBox(boxRef, agent).filter { it.visibility != RecipeVisibility.HIDE }

    /** What the box shows any agent of [workspaceId], before its own marks: what an agent's settings offer to fill. */
    fun shownInWorkspace(boxRef: String, workspaceId: Long?): List<BoxShownRecipe> =
        inWorkspace(boxRef, workspaceId).filter { it.visibility != RecipeVisibility.HIDE }

    fun alwaysOn(boxRef: String, agent: Agent? = null): List<BoxShownRecipe> =
        ofBox(boxRef, agent).filter { it.visibility == RecipeVisibility.ALWAYS }

    /** Each box the agent may use, with what it shows the agent; boxes showing it nothing are left out. */
    fun forAgent(agent: Agent): List<Pair<KnownBox, List<BoxShownRecipe>>> =
        boxes.usableBy(agent).map { it to shownOn(it.id, agent) }.filter { it.second.isNotEmpty() }

    /**
     * Every recipe holding every word of [query] in what an agent would read
     * of it - its name, key, description and text, and the names and texts of
     * every recipe it extends - most lines matching first, each with the lines
     * that hold a word, so an agent can tell which one it needs without
     * reading them all. A line from a recipe it extends says which one, since
     * that is where it is written; an agent would otherwise go looking for it
     * in the recipe's own text and not find it.
     *
     * Only over [shown]: what is hidden from an agent stays unfound, the
     * recipe's own mark deciding, whatever it extends.
     */
    fun search(shown: List<BoxShownRecipe>, query: String): List<BoxRecipeMatch> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return shown.map { BoxRecipeMatch(it, emptyList()) }
        return shown.mapNotNull { one ->
            val recipe = one.recipe
            val chain = chains.of(recipe)
            val whole = (listOf(recipe.key, recipe.description.orEmpty()) + chain.flatMap { listOf(it.name, it.content) })
                .joinToString("\n").lowercase()
            if (words.any { it !in whole }) return@mapNotNull null
            // Its own lines first, then each parent's nearest first: what it says itself is the better answer.
            val lines = chain.reversed().flatMap { from ->
                from.content.lines().map { it.trim() }
                    .filter { line -> line.isNotEmpty() && words.any { it in line.lowercase() } }
                    .map { line -> if (from.id == recipe.id) line else "(from ${from.name}) $line" }
            }
                .take(MOST_LINES)
                .map { if (it.length > MOST_LINE) it.take(MOST_LINE - 1) + "…" else it }
            BoxRecipeMatch(one, lines)
        }.sortedByDescending { it.lines.size }
    }

    /** By key or name, ignoring case; then by its letters alone where only one recipe answers. */
    fun find(shown: List<BoxShownRecipe>, asked: String): BoxShownRecipe? {
        val wanted = asked.trim()
        shown.firstOrNull { it.recipe.key.equals(wanted, ignoreCase = true) || it.recipe.name.equals(wanted, ignoreCase = true) }
            ?.let { return it }
        return shown.filter { SkillKeys.same(it.recipe.key, wanted) }.singleOrNull()
    }

    /** A new box starts with the default catalog, as every box had when the default was made. */
    @Transactional
    fun welcomeBox(boxRef: String) {
        catalogs.findFirstByIsDefaultTrueAndWorkspaceIdIsNull()?.let { grants.save(BoxRecipeCatalogGrant(boxRef, requireNotNull(it.id))) }
        // And every workspace's own default, as each workspace gave it to every box there was when it was made.
        workspaceGrants.saveAll(
            catalogs.findByIsDefaultTrueAndWorkspaceIdIsNotNull().map { WorkspaceBoxRecipeGrant(requireNotNull(it.workspaceId), boxRef, requireNotNull(it.id)) },
        )
    }

    /**
     * A workspace's own default recipe catalog, made the first time the
     * workspace's recipes are looked at, and given to every box: without it
     * the page opened on "No catalogs yet" and the first recipe waited on a
     * catalog and a grant. Like the installation's it can be renamed and not
     * deleted. Made under a lock, so two first looks make one; a catalog
     * somebody already called General keeps its name and the default takes
     * another.
     */
    @Transactional
    fun workspaceDefault(workspaceId: Long): BoxRecipeCatalog {
        catalogs.findFirstByWorkspaceIdAndIsDefaultTrue(workspaceId)?.let { return it }
        synchronized(this) {
            catalogs.findFirstByWorkspaceIdAndIsDefaultTrue(workspaceId)?.let { return it }
            val name = generateSequence(1) { it + 1 }
                .map { if (it == 1) DEFAULT_CATALOG else "$DEFAULT_CATALOG $it" }
                .first { catalogs.findByNameIgnoreCaseAndWorkspaceId(it, workspaceId) == null }
            val made = catalogs.save(BoxRecipeCatalog(name = name, createdBy = "system", isDefault = true, workspaceId = workspaceId))
            workspaceGrants.saveAll(boxes.all().map { WorkspaceBoxRecipeGrant(workspaceId, it.id, requireNotNull(made.id)) })
            return made
        }
    }

    /** A copy of a box shows what the original shows: the same catalogs, and the same marks on their recipes. */
    @Transactional
    fun copyBox(fromRef: String, toRef: String) {
        grants.saveAll(grants.findByBoxRef(fromRef).map { BoxRecipeCatalogGrant(toRef, it.catalogId) })
        marks.saveAll(marks.findByBoxRef(fromRef).map { BoxRecipeMark(toRef, it.recipeId, it.mark) })
        // And what each workspace said of it, so a copy reads alike in every workspace too.
        workspaceOverrides.saveAll(workspaceOverrides.findByBoxRef(fromRef).map { WorkspaceBoxRecipeOverride(it.workspaceId, toRef) })
        workspaceGrants.saveAll(workspaceGrants.findByBoxRef(fromRef).map { WorkspaceBoxRecipeGrant(it.workspaceId, toRef, it.catalogId) })
        workspaceMarks.saveAll(workspaceMarks.findByBoxRef(fromRef).map { WorkspaceBoxRecipeMark(it.workspaceId, toRef, it.recipeId, it.mark) })
    }

    /** A box that is gone takes its grants and marks with it, the agents' marks on it included. */
    @Transactional
    fun forgetBox(boxRef: String) {
        grants.deleteAll(grants.findByBoxRef(boxRef))
        marks.deleteAll(marks.findByBoxRef(boxRef))
        workspaceOverrides.deleteAll(workspaceOverrides.findByBoxRef(boxRef))
        workspaceGrants.deleteAll(workspaceGrants.findByBoxRef(boxRef))
        workspaceMarks.deleteAll(workspaceMarks.findByBoxRef(boxRef))
        agents.findByRecipeMarkOnBox(boxRef).forEach { agent ->
            agent.recipeMarks.removeIf { it.boxRef == boxRef }
            agents.save(agent)
        }
    }

    /**
     * Recipes that are gone take the agents' marks on them along.
     *
     * Cleaned up rather than left to be ignored, although a mark on a recipe
     * that is gone matches nothing - ids are never handed out twice. Left, it
     * would still be exported with the agent, kept in its history and copied
     * with its workspace: a mark on nothing that every one of those carries and
     * nobody can see to remove. A mark on a recipe whose catalog the box no
     * longer grants is kept, as the box's own is not: the recipe still exists,
     * and given back, the agent sees it as it said.
     */
    @Transactional
    fun forgetRecipes(recipeIds: Collection<Long>) {
        if (recipeIds.isEmpty()) return
        val gone = recipeIds.toSet()
        agents.findByRecipeMarkOn(gone).forEach { agent ->
            agent.recipeMarks.removeIf { it.recipeId in gone }
            agents.save(agent)
        }
    }

    companion object {
        const val MOST_LINES = 6
        const val MOST_LINE = 200
    }
}
