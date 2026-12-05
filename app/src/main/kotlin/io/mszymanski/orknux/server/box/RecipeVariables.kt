package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRecipeVariable
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service

/**
 * A recipe's parameters, and what fills them for one agent.
 *
 * A recipe is written once for the installation - "log in as
 * `{{param:reddit_user}}` with `$REDDIT_PASSWORD`" - and what those are for a
 * given agent comes from, nearest first:
 *
 * 1. the agent's settings ([Agent.recipeVariables]), by parameter name;
 * 2. a recipe extending the one that declares it ([RecipeBinding]), the
 *    nearest such recipe to the one read;
 * 3. the parameter's own default.
 *
 * Each of those is a typed value or a workspace variable by catalog and name,
 * read in the agent's workspace. What the agent reads differs by kind, for the
 * reason secrets reach a box the way they do: a value is written into the
 * recipe as it is; a secret becomes `$NAME`, an environment variable set on
 * every command the agent runs in a box, masked wherever its output is shown -
 * so the model follows the recipe as written and never sees the secret. A
 * parameter nothing fills is left as written and said, so the agent asks
 * rather than guessing.
 *
 * `{{var:name}}`, the older spelling, is the same thing: a parameter written
 * in a text without being declared, so every recipe and binding made before
 * parameters existed reads exactly as it did. One namespace, by name, per
 * agent: the environment a box command gets has one `$REDDIT_PASSWORD`, so an
 * agent's binding of a name is the same for every recipe that uses it.
 */
@Service
class RecipeVariables(
    private val agents: AgentRepository,
    private val catalogs: VariableCatalogRepository,
    private val variables: WorkspaceVariableRepository,
    private val recipes: BoxRecipes,
    private val boxes: Boxes,
    private val chains: RecipeChain,
) {

    /** What one parameter holds for one agent: text to write in, or a secret to hand to its commands. */
    data class Filled(val text: String?, val secret: WorkspaceVariable?, val from: String)

    /** What [agent]'s own bindings read now - re-read, so a binding changed mid-turn is the one used - each to its variable, or null where it is gone. */
    fun resolved(agent: Agent): Map<String, WorkspaceVariable?> =
        bindingsNow(agent).filter { it.literal == null }.associate { it.parameter to variableOf(agent.workspaceId, it) }

    /** Every parameter of [recipe]'s chain, with what fills it for [agent], or null where nothing does. */
    fun filled(agent: Agent, recipe: BoxRecipe): List<Pair<ChainParameter, Filled?>> {
        val own = bindingsNow(agent).associateBy { it.parameter }
        return chains.parameters(recipe).map { one -> one to fill(agent.workspaceId, one, own[one.name]) }
    }

    private fun fill(workspaceId: Long, one: ChainParameter, own: AgentRecipeVariable?): Filled? {
        if (own != null) {
            own.literal?.let { return Filled(it, null, "agent") }
            variableOf(workspaceId, own)?.let { return filledBy(it, "agent") }
        }
        one.binding?.let { binding ->
            binding.value?.let { return Filled(it, null, "recipe") }
            val catalog = binding.catalog
            val variable = binding.variable
            if (catalog != null && variable != null) {
                variableOf(workspaceId, AgentRecipeVariable(one.name, catalog, variable))?.let { return filledBy(it, "recipe") }
            }
        }
        if (one.parameter.kind == RecipeParameterKind.TEXT) one.parameter.default?.let { return Filled(it, null, "default") }
        return null
    }

    private fun filledBy(variable: WorkspaceVariable, from: String): Filled? {
        if (variable.value == null) return null
        return if (variable.kind == VariableKind.SECRET) Filled(null, variable, from) else Filled(variable.value, null, from)
    }

    /** [recipe]'s whole text as [agent] reads it: its chain's, every filled parameter in place, a secret by its environment variable. */
    fun render(agent: Agent, recipe: BoxRecipe): String = render(chains.text(recipe), filled(agent, recipe))

    /** One piece of [recipe]'s text - a search's line - filled as [render] fills the whole. */
    fun render(agent: Agent, recipe: BoxRecipe, piece: String): String = render(piece, filled(agent, recipe))

    /** The parameters of [recipe]'s chain nothing fills for [agent], that it should ask for: required ones, and those only written in a text. */
    fun unfilled(agent: Agent, recipe: BoxRecipe): List<ChainParameter> =
        filled(agent, recipe).filter { (one, held) -> held == null && (one.parameter.required || one.implicit) }.map { it.first }

    /**
     * What every box command [agent] runs is given: each filled parameter of
     * the recipes its boxes show it as an environment variable, and the
     * secrets among them by id for [BoxSecrets] to mask. Its own bindings of a
     * name no recipe uses are given too, as they always were. Where two
     * recipes fill one name differently, the first by box and name holds; its
     * own binding of the name always does.
     */
    fun handed(agent: Agent): Pair<Map<String, String>, Map<Long, String>> {
        val env = linkedMapOf<String, String>()
        val secrets = linkedMapOf<Long, String>()
        fun give(name: String, held: Filled) {
            val key = envName(name)
            if (key in env) return
            val secret = held.secret
            if (secret != null) {
                env[key] = secret.value.orEmpty()
                secrets[requireNotNull(secret.id)] = secret.value.orEmpty()
            } else {
                env[key] = held.text.orEmpty()
            }
        }
        bindingsNow(agent).forEach { own ->
            own.literal?.let { give(own.parameter, Filled(it, null, "agent")) }
                ?: variableOf(agent.workspaceId, own)?.let { variable -> filledBy(variable, "agent")?.let { give(own.parameter, it) } }
        }
        runCatching { recipes.forAgent(agent) }.getOrDefault(emptyList())
            .flatMap { (_, shown) -> shown }
            .distinctBy { it.recipe.id }
            .forEach { shown -> filled(agent, shown.recipe).forEach { (one, held) -> if (held != null) give(one.name, held) } }
        return env to secrets
    }

    /**
     * The parameters the recipes on boxes carrying any of [labels] have, each
     * with the recipes using it, by name: what an agent's settings offer to
     * fill. By label, so the form can show a box ticked and not yet saved.
     */
    fun slotsOn(labels: Collection<String>): List<Slot> {
        val wanted = labels.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        val shown = boxes.all().filter { it.label != null && it.label in wanted }
            .flatMap { recipes.shownOn(it.id) }
            .distinctBy { it.recipe.id }
        val using = linkedMapOf<String, MutableList<String>>()
        val described = linkedMapOf<String, ChainParameter>()
        shown.forEach { one ->
            chains.parameters(one.recipe).forEach { parameter ->
                using.getOrPut(parameter.name) { mutableListOf() } += one.recipe.name
                // A declaration says more than a name written in a text, and a binding more than none.
                val held = described[parameter.name]
                if (held == null || (held.implicit && !parameter.implicit) || (held.binding == null && parameter.binding != null)) {
                    described[parameter.name] = parameter
                }
            }
        }
        return using.map { (name, names) ->
            val one = requireNotNull(described[name])
            Slot(
                name = name,
                environment = envName(name),
                recipes = names.distinct().sorted(),
                label = one.parameter.label,
                description = one.parameter.description,
                kind = if (one.implicit) null else one.parameter.kind.name,
                required = one.parameter.required || one.implicit,
                default = one.parameter.default,
                boundBy = one.boundBy,
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** The names any recipe declares as a secret: a typed value is refused for one, on an agent's settings and on a recipe. */
    fun secretNames(): Set<String> =
        recipes.allRecipes().flatMap { RecipeChain.parametersOf(it) }.filter { it.kind == RecipeParameterKind.SECRET }.map { it.name }.toSet()

    /** The variable [binding] names in [workspaceId], or null. */
    fun variableOf(workspaceId: Long, binding: AgentRecipeVariable): WorkspaceVariable? {
        if (binding.literal != null || binding.catalog.isBlank()) return null
        val catalog = catalogs.findByWorkspaceIdAndName(workspaceId, binding.catalog) ?: return null
        return variables.findByCatalogIdAndName(requireNotNull(catalog.id), binding.variable)
    }

    private fun bindingsNow(agent: Agent): List<AgentRecipeVariable> =
        agent.id?.let { agents.findByIdOrNull(it) }?.recipeVariables?.toList() ?: agent.recipeVariables

    /** A parameter as an agent's settings offer it: its name, the environment variable it is set as, the recipes it appears in, and what they say of it. */
    data class Slot(
        val name: String,
        val environment: String,
        val recipes: List<String>,
        val label: String? = null,
        val description: String? = null,
        /** TEXT or SECRET where a recipe declares it; null for one only written in a text. */
        val kind: String? = null,
        val required: Boolean = true,
        val default: String? = null,
        /** The recipe that already gives it a value, which the agent's own binding would win over. */
        val boundBy: String? = null,
    )

    companion object {
        /**
         * `{{param:name}}`, or the older `{{var:name}}`, spaces allowed inside
         * the braces. The prefix keeps them apart from Jinja, Helm and Actions
         * templates a recipe may quote.
         */
        val PLACEHOLDER = Regex("""\{\{\s*(?:var|param):\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}""")

        /** What a parameter name may be: what an environment variable may be called. */
        val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** The parameters [content] writes, each once, in the order they first appear. */
        fun parameters(content: String): List<String> = PLACEHOLDER.findAll(content).map { it.groupValues[1] }.distinct().toList()

        /** The environment variable a parameter is set as: its name upper-cased, as environment variables are by habit. */
        fun envName(parameter: String): String = parameter.uppercase()

        /** [content] with each parameter in [filled] that has something replaced; the rest left as written. */
        fun render(content: String, filled: List<Pair<ChainParameter, Filled?>>): String {
            val held = filled.associate { it.first.name to it }
            return PLACEHOLDER.replace(content) { match ->
                val name = match.groupValues[1]
                val (parameter, one) = held[name] ?: return@replace match.value
                one ?: return@replace match.value
                // A secret is never written into text, nor anything a recipe declares secret: the agent reads its environment variable.
                if (one.secret != null || parameter.parameter.kind == RecipeParameterKind.SECRET) "$" + envName(name) else one.text.orEmpty()
            }
        }
    }
}
