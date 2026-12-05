package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.plugin.Marketplace
import io.mszymanski.orknux.server.plugin.MarketplaceUnreachableException
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import java.security.MessageDigest

/** A recipe orknux.ai offers, in its own `MarketRecipe` shape; see `docs/orknux-ai/recipes.graphql`. */
data class MarketRecipeView(
    /** Lowercase kebab-case, kept by orknux.ai for ever. */
    val slug: String,
    val title: String,
    val summary: String,
    /** The markdown an agent reads; may hold `{{var:name}}` slots, as a recipe written here may. */
    val text: String,
    val version: Int,
    val updatedAt: String,
    val author: String,
    val tags: List<String>,
    val requires: List<RecipeRequirementView>,
    /** The slug of the recipe it extends, or null; from an orknux.ai that answers the newer shape. */
    val extends: String? = null,
    /** What it asks for; empty from an orknux.ai that answers only the first shape. */
    val parameters: List<RecipeParameter> = emptyList(),
)

/** What a box needs for a recipe to work: an image, the internet, a tool. A kind this server does not know is still passed on, for the interface to show as it came. */
data class RecipeRequirementView(val kind: String, val value: String, val note: String?)

/**
 * The box recipes orknux.ai offers, read through [Marketplace] and so through
 * the proxy rules and with the install key, like every question asked there.
 *
 * Nothing is kept. The dialog asks when it opens and when it is searched, an
 * install asks for the one recipe it copies, and a failure - no marketplace
 * configured, orknux.ai unreachable, a query or a field it has not heard of,
 * an answer that is not the shape - is refused with
 * [RecipeMarketUnavailableException] and asked again on Try again. Recipes
 * already installed are copies and do not notice.
 */
@Component
class RecipeMarket(private val marketplace: Marketplace) {

    private val log = LoggerFactory.getLogger(javaClass)

    fun list(query: String?, tag: String?): List<MarketRecipeView> {
        val node = asked { marketplace.marketRecipes(query?.trim()?.ifEmpty { null }, tag?.trim()?.ifEmpty { null }) }
        if (!node.isArray) throw unavailable("it answered something that is not a list of recipes")
        // A row that is not a recipe is dropped rather than failing the list: one bad entry should not hide the rest.
        return node.values().mapNotNull(::read).toList()
    }

    /** One recipe, or null where orknux.ai has none by that slug. */
    fun one(slug: String): MarketRecipeView? {
        val node = asked { marketplace.marketRecipe(slug) }
        if (node.isNull || node.isMissingNode) return null
        return read(node) ?: throw unavailable("it answered \"$slug\" with something that is not a recipe")
    }

    private fun asked(question: () -> JsonNode): JsonNode = try {
        question()
    } catch (unreachable: MarketplaceUnreachableException) {
        throw unavailable(unreachable.why)
    }

    private fun unavailable(why: String): RecipeMarketUnavailableException {
        log.info("Recipes could not be had from orknux.ai: {}", why)
        return RecipeMarketUnavailableException(why)
    }

    /** The recipe, or null where the node is not one: no usable slug, no title, or no text to install. */
    private fun read(node: JsonNode): MarketRecipeView? {
        if (!node.isObject) return null
        val slug = text(node, "slug")?.takeIf { SLUG.matches(it) } ?: return null
        val title = text(node, "title") ?: return null
        val body = node.path("text").stringValue(null)?.takeIf { it.isNotBlank() } ?: return null
        return MarketRecipeView(
            slug = slug,
            title = title,
            summary = text(node, "summary").orEmpty(),
            text = body,
            version = node.path("version").asInt(0),
            updatedAt = text(node, "updatedAt").orEmpty(),
            author = text(node, "author").orEmpty(),
            tags = node.path("tags").values().mapNotNull { it.stringValue(null)?.trim()?.ifEmpty { null } }.toList(),
            requires = node.path("requires").values().mapNotNull { one ->
                val kind = text(one, "kind") ?: return@mapNotNull null
                val value = text(one, "value") ?: return@mapNotNull null
                RecipeRequirementView(kind, value, text(one, "note"))
            }.toList(),
            extends = text(node, "extends")?.takeIf { SLUG.matches(it) && it != slug },
            parameters = node.path("parameters").values().mapNotNull { one ->
                val name = text(one, "name") ?: return@mapNotNull null
                RecipeParameter(
                    name = name,
                    label = text(one, "label"),
                    description = text(one, "description"),
                    kind = if (text(one, "kind").equals("secret", ignoreCase = true)) RecipeParameterKind.SECRET else RecipeParameterKind.TEXT,
                    default = one.path("default").stringValue(null),
                    required = one.path("required").asBoolean(false),
                )
            }.toList(),
        )
    }

    private fun text(node: JsonNode, field: String): String? = node.path(field).stringValue(null)?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        /** orknux.ai's slug rule, from the contract. */
        val SLUG = Regex("[a-z0-9]+(-[a-z0-9]+)*")

        /**
         * What an installed recipe's name, description and text hash to; held
         * as [BoxRecipe.marketDigest] when a version is copied, so a recipe
         * whose digest no longer matches has been edited here.
         */
        fun digest(name: String, description: String?, content: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest("$name\u0000${description.orEmpty()}\u0000$content".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        /**
         * The digest of what [recipe] holds now. Its parameters count once it
         * has some, and only then, so a recipe installed before recipes had
         * parameters is not taken to be edited because the formula grew.
         */
        fun digest(recipe: BoxRecipe): String {
            val base = digest(recipe.name, recipe.description, recipe.content)
            val parameters = recipe.parameters ?: return base
            return digest(base, null, parameters)
        }

        fun edited(recipe: BoxRecipe): Boolean = recipe.marketDigest != null && recipe.marketDigest != digest(recipe)
    }
}
