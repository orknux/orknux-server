package io.mszymanski.orknux.server.box

import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.JsonNodeFactory

/** Whether a parameter's value may be written into text an agent reads (TEXT) or only ever reaches its commands (SECRET). */
enum class RecipeParameterKind { TEXT, SECRET }

/**
 * Something a recipe asks for: written `{{param:name}}` in its text, and given
 * a value by an agent's settings, by a recipe that extends it, or by its
 * [default] - the nearest of the three. See [RecipeVariables] for the rest.
 */
data class RecipeParameter(
    /** snake_case; also the environment variable it is set as, upper-cased. */
    val name: String,
    val label: String? = null,
    val description: String? = null,
    val kind: RecipeParameterKind = RecipeParameterKind.TEXT,
    /** Text only: a secret has no default, since a default is written into the recipe for anybody to read. */
    val default: String? = null,
    /** Said to the agent when nothing gives it a value - "ask for it" - rather than left as written without a word. */
    val required: Boolean = false,
    /** Secret only: whether the recipe holds a value for it, typed in place - never the value. Not part of the stored shape. */
    val secretSet: Boolean = false,
)

/**
 * A value a recipe gives a parameter of a recipe it extends: [value], typed,
 * or a workspace variable by [catalog] and [variable] - read in the workspace
 * of whichever agent reads the recipe, as an agent's own binding is, because
 * a recipe is the installation's and has no workspace of its own.
 */
data class RecipeBinding(val name: String, val value: String? = null, val catalog: String? = null, val variable: String? = null) {
    val literal: Boolean get() = value != null
}

/** One parameter as a recipe's whole chain has it: where it was declared, and the nearest recipe binding of it. */
data class ChainParameter(
    val parameter: RecipeParameter,
    /** The recipe that declares it, or null for one only written in a text: `{{var:x}}`, or `{{param:x}}` nobody declared. */
    val declaredIn: String?,
    /** The binding the recipe nearest to the one being read gives it, or null. */
    val binding: RecipeBinding?,
    /** Which recipe that binding is on. */
    val boundBy: String?,
) {
    val name: String get() = parameter.name

    /** Written in a text and never declared: what `{{var:name}}` always was, and so asked for as before. */
    val implicit: Boolean get() = declaredIn == null
}

/**
 * A recipe and the ones it extends, read as one: their texts in order, their
 * parameters together, and which of them gives each a value.
 *
 * A recipe extends at most one other, which may extend another, as deep as
 * [MOST_DEPTH]. What an agent reads of one is the root's text, then each
 * descendant's under a heading of its name, down to the one read - so a
 * parent changed later, edited here or updated from orknux.ai, changes every
 * child at once, and a child says only what it adds. Its marks on a box are
 * its own: extending a recipe does not show the parent.
 */
@Service
class RecipeChain(private val recipes: BoxRecipeRepository) {

    /** From the root down to [recipe]. A chain that loops or goes on too long - the database edited by hand - stops where it would. */
    fun of(recipe: BoxRecipe): List<BoxRecipe> {
        val chain = mutableListOf(recipe)
        val seen = mutableSetOf(recipe.id)
        var next = recipe.extendsId
        while (next != null && chain.size < MOST_DEPTH) {
            if (next in seen) break
            val parent = recipes.findByIdOrNull(next) ?: break
            chain += parent
            seen += parent.id
            next = parent.extendsId
        }
        return chain.reversed()
    }

    /** What an agent reads, before its parameters are filled: every text of the chain, each below the first under its recipe's name. */
    fun text(recipe: BoxRecipe): String = joined(of(recipe))

    /** What [recipe] inherits: its parent's whole text, or null where it extends nothing. For the editor to show above its own. */
    fun inherited(recipe: BoxRecipe): String? {
        val chain = of(recipe)
        return if (chain.size < 2) null else joined(chain.dropLast(1))
    }

    private fun joined(chain: List<BoxRecipe>): String = chain.mapIndexed { index, one ->
        if (index == 0) one.content.trimEnd() else "## ${one.name}\n\n${one.content.trim()}"
    }.filter { it.isNotBlank() }.joinToString("\n\n")

    /**
     * Every parameter of the chain: declared ones in the order they were,
     * the root's first, then any written in a text without being declared. A
     * name declared twice is the nearest declaration's. Each with the binding
     * the nearest recipe below its declaration gives it.
     */
    fun parameters(recipe: BoxRecipe): List<ChainParameter> {
        val chain = of(recipe)
        val declared = linkedMapOf<String, Pair<RecipeParameter, String>>()
        chain.forEach { one -> parametersOf(one).forEach { declared[it.name] = it to one.name } }
        val written = chain.flatMap { RecipeVariables.parameters(it.content) }.distinct().filter { it !in declared }
        // Nearest first: the recipe being read, then its parent, and so on.
        val bindings = chain.reversed().flatMap { one -> bindingsOf(one).map { it to one.name } }
        fun bound(name: String) = bindings.firstOrNull { it.first.name == name }
        return declared.map { (name, held) ->
            val binding = bound(name)
            ChainParameter(held.first, held.second, binding?.first, binding?.second)
        } + written.map { name ->
            val binding = bound(name)
            ChainParameter(RecipeParameter(name, required = true), null, binding?.first, binding?.second)
        }
    }

    /** The recipes extending [recipe] directly, by name. */
    fun children(recipe: BoxRecipe): List<BoxRecipe> = recipe.id?.let { recipes.findByExtendsId(it) }.orEmpty().sortedBy { it.name.lowercase() }

    /**
     * Whether [recipeId] may extend [parentId]: the parent exists, and is not
     * the recipe itself or one of its descendants. Every recipe is the
     * installation's, so there is nothing else a parent has to be.
     */
    fun checkParent(recipeId: Long?, parentId: Long, name: String) {
        val parent = recipes.findByIdOrNull(parentId) ?: throw BoxRecipeParentNotFoundException(parentId.toString())
        if (recipeId == null) return
        var at: BoxRecipe? = parent
        var depth = 0
        while (at != null) {
            if (at.id == recipeId) throw BoxRecipeExtendsCycleException(name, parent.name)
            if (++depth >= MOST_DEPTH) throw BoxRecipeExtendsTooDeepException(name, MOST_DEPTH)
            at = at.extendsId?.let { recipes.findByIdOrNull(it) }
        }
    }

    companion object {
        /** How many recipes a chain may hold, the one read included. */
        const val MOST_DEPTH = 8

        private val json = ObjectMapper()

        fun parametersOf(recipe: BoxRecipe): List<RecipeParameter> {
            val held = secretsOf(recipe).keys
            return readParameters(recipe.parameters).map { if (it.kind == RecipeParameterKind.SECRET && it.name in held) it.copy(secretSet = true) else it }
        }

        /**
         * The secrets [recipe] gives its own secret parameters, by name: only
         * those it still declares as secrets, so one left behind by a renamed
         * or retyped parameter is never handed out.
         */
        fun secretsOf(recipe: BoxRecipe): Map<String, String> {
            val text = recipe.parameterSecrets
            if (text.isNullOrBlank()) return emptyMap()
            val secret = readParameters(recipe.parameters).filter { it.kind == RecipeParameterKind.SECRET }.map { it.name }.toSet()
            return runCatching { json.readTree(text).properties().associate { (name, value) -> name to value.asString("") } }
                .getOrDefault(emptyMap())
                .filter { (name, value) -> name in secret && value.isNotEmpty() }
        }

        fun writeSecrets(secrets: Map<String, String>): String? {
            if (secrets.isEmpty()) return null
            val node = JsonNodeFactory.instance.objectNode()
            secrets.forEach { (name, value) -> node.put(name, value) }
            return json.writeValueAsString(node)
        }

        fun bindingsOf(recipe: BoxRecipe): List<RecipeBinding> = readBindings(recipe.bindings)

        fun readParameters(text: String?): List<RecipeParameter> {
            if (text.isNullOrBlank()) return emptyList()
            return runCatching { json.readTree(text).values() }.getOrNull()?.mapNotNull { one ->
                val name = one.path("name").asString("").trim()
                if (name.isEmpty()) return@mapNotNull null
                RecipeParameter(
                    name = name,
                    label = one.path("label").stringValue(null),
                    description = one.path("description").stringValue(null),
                    kind = runCatching { RecipeParameterKind.valueOf(one.path("kind").asString("TEXT").uppercase()) }.getOrDefault(RecipeParameterKind.TEXT),
                    default = one.path("default").stringValue(null),
                    required = one.path("required").asBoolean(false),
                )
            }?.toList().orEmpty()
        }

        fun readBindings(text: String?): List<RecipeBinding> {
            if (text.isNullOrBlank()) return emptyList()
            return runCatching { json.readTree(text).values() }.getOrNull()?.mapNotNull { one ->
                val name = one.path("name").asString("").trim()
                if (name.isEmpty()) return@mapNotNull null
                RecipeBinding(name, one.path("value").stringValue(null), one.path("catalog").stringValue(null), one.path("variable").stringValue(null))
            }?.toList().orEmpty()
        }

        fun writeParameters(parameters: List<RecipeParameter>): String? {
            if (parameters.isEmpty()) return null
            val array = JsonNodeFactory.instance.arrayNode()
            parameters.forEach { one ->
                array.addObject().apply {
                    put("name", one.name)
                    one.label?.let { put("label", it) }
                    one.description?.let { put("description", it) }
                    put("kind", one.kind.name)
                    one.default?.let { put("default", it) }
                    put("required", one.required)
                }
            }
            return json.writeValueAsString(array)
        }

        fun writeBindings(bindings: List<RecipeBinding>): String? {
            if (bindings.isEmpty()) return null
            val array = JsonNodeFactory.instance.arrayNode()
            bindings.forEach { one ->
                array.addObject().apply {
                    put("name", one.name)
                    one.value?.let { put("value", it) }
                    one.catalog?.let { put("catalog", it) }
                    one.variable?.let { put("variable", it) }
                }
            }
            return json.writeValueAsString(array)
        }
    }
}

class BoxRecipeParentNotFoundException(val parent: String) :
    RuntimeException("There is no recipe $parent to extend"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("parent" to parent)
}

class BoxRecipeExtendsCycleException(val name: String, val parent: String) :
    RuntimeException("$name cannot extend $parent: $parent already extends $name, so each would be read inside the other"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name, "parent" to parent)
}

class BoxRecipeExtendsTooDeepException(val name: String, val most: Int) :
    RuntimeException("$name would be the end of a chain of more than $most recipes extending each other; extend one nearer the top"),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name, "most" to most)
}

class BoxRecipeHasChildrenException(val name: String, val children: String) :
    RuntimeException("$name cannot be deleted while other recipes extend it: $children. Delete them or base them on another first."),
    io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name, "children" to children)
}

class BoxRecipeParameterInvalidException(val name: String, val why: String) :
    RuntimeException("Parameter \"$name\": $why"), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("name" to name, "why" to why)
}
