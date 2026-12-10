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
)

interface BoxRecipeCatalogRepository : JpaRepository<BoxRecipeCatalog, Long> {
    fun findAllByOrderByNameAsc(): List<BoxRecipeCatalog>
    fun findByNameIgnoreCase(name: String): BoxRecipeCatalog?
    fun findFirstByIsDefaultTrue(): BoxRecipeCatalog?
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
) {
    override fun toString(): String = "BoxRecipe(id=$id, key=$key, name=$name)"
}

interface BoxRecipeRepository : JpaRepository<BoxRecipe, Long> {
    fun findByCatalogIdOrderByNameAsc(catalogId: Long): List<BoxRecipe>
    fun findAllByOrderByNameAsc(): List<BoxRecipe>
    fun findByKeyIgnoreCase(key: String): BoxRecipe?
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

/** How a box shows one recipe: in front of an agent before it opens a session, found when looked for, or not at all. */
enum class RecipeVisibility { ALWAYS, OFFER, HIDE }

/** A recipe as one box shows it. */
data class BoxShownRecipe(val recipe: BoxRecipe, val catalog: String, val visibility: RecipeVisibility)

/** A recipe a search found, with the lines of it that say what was asked. */
data class BoxRecipeMatch(val shown: BoxShownRecipe, val lines: List<String>)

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
     * orkbox_recipes and orkbox_recipe cannot disagree about what it sees.
     */
    @Transactional(readOnly = true)
    fun ofBox(boxRef: String, agent: Agent? = null): List<BoxShownRecipe> {
        val own = agent?.recipeMarks.orEmpty().filter { it.boxRef == boxRef }.associate { it.recipeId to it.mark }
        val shown = ofBox(boxRef)
        if (own.isEmpty()) return shown
        return shown.map { one -> own[one.recipe.id]?.let { one.copy(visibility = it) } ?: one }
    }

    /** As the box itself marks them. */
    @Transactional(readOnly = true)
    fun ofBox(boxRef: String): List<BoxShownRecipe> {
        val granted = grants.findByBoxRef(boxRef).map { it.catalogId }.toSet()
        if (granted.isEmpty()) return emptyList()
        val names = catalogs.findAllById(granted).associate { requireNotNull(it.id) to it.name }
        val marked = marks.findByBoxRef(boxRef).associate { it.recipeId to it.mark }
        return recipes.findByCatalogIdIn(granted)
            .filter { it.enabled }
            .sortedWith(compareBy({ names[it.catalogId].orEmpty().lowercase() }, { it.name.lowercase() }))
            .map { recipe ->
                val visibility = when (marked[recipe.id]) {
                    BoxRecipeMarkKind.ALWAYS -> RecipeVisibility.ALWAYS
                    BoxRecipeMarkKind.HIDE -> RecipeVisibility.HIDE
                    null -> RecipeVisibility.OFFER
                }
                BoxShownRecipe(recipe, names[recipe.catalogId].orEmpty(), visibility)
            }
    }

    /** Every recipe there is, for what is asked of all of them at once: which names some recipe declares secret. */
    fun allRecipes(): List<BoxRecipe> = recipes.findAll()

    /** One recipe by its row id, or null. */
    fun recipe(id: Long): BoxRecipe? = recipes.findById(id).orElse(null)

    /** What an agent may meet on a box: everything but Hide. */
    fun shownOn(boxRef: String, agent: Agent? = null): List<BoxShownRecipe> =
        ofBox(boxRef, agent).filter { it.visibility != RecipeVisibility.HIDE }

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
        val default = catalogs.findFirstByIsDefaultTrue() ?: return
        grants.save(BoxRecipeCatalogGrant(boxRef, requireNotNull(default.id)))
    }

    /** A copy of a box shows what the original shows: the same catalogs, and the same marks on their recipes. */
    @Transactional
    fun copyBox(fromRef: String, toRef: String) {
        grants.saveAll(grants.findByBoxRef(fromRef).map { BoxRecipeCatalogGrant(toRef, it.catalogId) })
        marks.saveAll(marks.findByBoxRef(fromRef).map { BoxRecipeMark(toRef, it.recipeId, it.mark) })
    }

    /** A box that is gone takes its grants and marks with it, the agents' marks on it included. */
    @Transactional
    fun forgetBox(boxRef: String) {
        grants.deleteAll(grants.findByBoxRef(boxRef))
        marks.deleteAll(marks.findByBoxRef(boxRef))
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
