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
    private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
) {

    /**
     * A secret handed to box commands: its value, and the key [BoxSecrets]
     * keeps to mask it after a restart - a workspace secret's id, or
     * [recipeKey] for one a recipe holds typed in place.
     */
    data class HeldSecret(val key: String, val value: String)

    /** What one parameter holds for one agent: text to write in, or a secret to hand to its commands. */
    data class Filled(val text: String?, val secret: HeldSecret?, val from: String)

    /**
     * [agent]'s own bindings as they hold on [boxRef] - `local` or a box's row
     * id - by parameter: the box's own where it has one, else the one for every
     * box. Null [boxRef] reads only those for every box. Re-read, so a binding
     * changed mid-turn is the one used.
     */
    fun bindingsOn(agent: Agent, boxRef: String?): Map<String, AgentRecipeVariable> {
        val all = bindingsNow(agent)
        val everywhere = all.filter { it.boxRef == null }.associateBy { it.parameter }
        val here = if (boxRef == null) emptyMap() else all.filter { it.boxRef == boxRef }.associateBy { it.parameter }
        return everywhere + here
    }

    /** Every parameter of [recipe]'s chain, with what fills it for [agent] on [boxRef], or null where nothing does. */
    fun filled(agent: Agent, recipe: BoxRecipe, boxRef: String? = null): List<Pair<ChainParameter, Filled?>> {
        val own = bindingsOn(agent, boxRef)
        val typed = typedIn(recipe)
        return chains.parameters(recipe).map { one -> one to fill(agent, one, own[one.name], typed[one.name]) }
    }

    /**
     * The secrets typed in place on [recipe]'s chain, by parameter: each on
     * the recipe that declares it, so the nearest declaration's is the one.
     */
    private fun typedIn(recipe: BoxRecipe): Map<String, HeldSecret> {
        val held = linkedMapOf<String, HeldSecret>()
        chains.of(recipe).forEach { one ->
            RecipeChain.secretsOf(one).forEach { (name, value) -> held[name] = HeldSecret(recipeKey(requireNotNull(one.id), name), value) }
        }
        return held
    }

    /** What [agent]'s own binding [own] holds: typed text, or a workspace variable's. */
    private fun ownFill(agent: Agent, own: AgentRecipeVariable): Filled? {
        own.literal?.let { return Filled(it, null, "agent") }
        return variableOf(agent.workspaceId, own)?.let { filledBy(it, "agent") }
    }

    /**
     * What fills [one]: the agent's own binding, then what a recipe down the
     * chain binds it to, then the recipe's own - a text's default, or a secret
     * typed in place on the recipe that declares it. Nearest to the agent first.
     */
    private fun fill(agent: Agent, one: ChainParameter, own: AgentRecipeVariable?, typed: HeldSecret?): Filled? {
        val workspaceId = agent.workspaceId
        if (own != null) ownFill(agent, own)?.let { return it }
        one.binding?.let { binding ->
            binding.value?.let { return Filled(it, null, "recipe") }
            val catalog = binding.catalog
            val variable = binding.variable
            if (catalog != null && variable != null) {
                variableOf(workspaceId, AgentRecipeVariable(one.name, catalog, variable))?.let { return filledBy(it, "recipe") }
            }
        }
        if (one.parameter.kind == RecipeParameterKind.TEXT) one.parameter.default?.let { return Filled(it, null, "default") }
        if (one.parameter.kind == RecipeParameterKind.SECRET) typed?.let { return Filled(null, it, "recipe") }
        return null
    }

    private fun filledBy(variable: WorkspaceVariable, from: String): Filled? {
        val value = variable.value ?: return null
        return if (variable.kind == VariableKind.SECRET) {
            Filled(null, HeldSecret(requireNotNull(variable.id).toString(), value), from)
        } else {
            Filled(value, null, from)
        }
    }

    /** [recipe]'s whole text as [agent] reads it on [boxRef]: its chain's, every filled parameter in place, a secret by its environment variable. */
    fun render(agent: Agent, recipe: BoxRecipe, boxRef: String? = null): String = render(chains.text(recipe), filled(agent, recipe, boxRef))

    /** One piece of [recipe]'s text - a search's line - filled as [render] fills the whole. */
    fun renderPiece(agent: Agent, recipe: BoxRecipe, piece: String, boxRef: String?): String = render(piece, filled(agent, recipe, boxRef))

    /** The parameters of [recipe]'s chain nothing fills for [agent] on [boxRef], that it should ask for: required ones, and those only written in a text. */
    fun unfilled(agent: Agent, recipe: BoxRecipe, boxRef: String? = null): List<ChainParameter> =
        filled(agent, recipe, boxRef).filter { (one, held) -> held == null && (one.parameter.required || one.implicit) }.map { it.first }

    /**
     * What every box command [agent] runs is given: each filled parameter of
     * the recipes its boxes show it as an environment variable, and the
     * secrets among them by id for [BoxSecrets] to mask. Its own bindings of a
     * name no recipe uses are given too, as they always were. Where two
     * recipes fill one name differently, the first by box and name holds; its
     * own binding of the name always does.
     */
    fun handed(agent: Agent, boxRef: String? = null): Pair<Map<String, String>, Map<String, String>> {
        val env = linkedMapOf<String, String>()
        val secrets = linkedMapOf<String, String>()
        fun give(name: String, held: Filled) {
            val key = envName(name)
            if (key in env) return
            val secret = held.secret
            if (secret != null) {
                env[key] = secret.value
                secrets[secret.key] = secret.value
            } else {
                env[key] = held.text.orEmpty()
            }
        }
        bindingsOn(agent, boxRef).values.forEach { own -> ownFill(agent, own)?.let { give(own.parameter, it) } }
        runCatching { recipes.forAgent(agent) }.getOrDefault(emptyList())
            .filter { (box, _) -> boxRef == null || box.id == boxRef }
            .flatMap { (_, shown) -> shown }
            .distinctBy { it.recipe.id }
            .forEach { shown -> filled(agent, shown.recipe, boxRef).forEach { (one, held) -> if (held != null) give(one.name, held) } }
        return env to secrets
    }

    /** The masking key of the secret [recipeId] holds for its parameter [name]; see [typedSecret]. */
    fun recipeKey(recipeId: Long, name: String): String = "$TYPED_PREFIX$recipeId:$name"

    /** The value a [recipeKey] names now, or null where it is gone - read back to mask it after a restart. */
    fun typedSecret(key: String): String? {
        if (!key.startsWith(TYPED_PREFIX)) return null
        val (recipeId, name) = key.removePrefix(TYPED_PREFIX).split(':', limit = 2).takeIf { it.size == 2 } ?: return null
        val recipe = recipeId.toLongOrNull()?.let { recipes.recipe(it) } ?: return null
        return RecipeChain.secretsOf(recipe)[name]
    }

    /**
     * The parameters the recipes on boxes carrying any of [labels] have, each
     * with the recipes using it, by name: what an agent's settings offer to
     * fill. By label, so the form can show a box ticked and not yet saved.
     */
    fun slotsOn(labels: Collection<String>, workspaceId: Long? = null): List<Slot> {
        val wanted = labels.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        val shown = boxes.all().filter { it.label != null && it.label in wanted }
            .flatMap { recipes.shownInWorkspace(it.id, workspaceId) }
            .distinctBy { it.recipe.id }
        val using = linkedMapOf<String, MutableList<String>>()
        val inRecipe = mutableSetOf<String>()
        val described = linkedMapOf<String, ChainParameter>()
        shown.forEach { one ->
            chains.parameters(one.recipe).forEach { parameter ->
                using.getOrPut(parameter.name) { mutableListOf() } += one.recipe.name
                if (parameter.parameter.secretSet) inRecipe += parameter.name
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
                secretInRecipe = name in inRecipe,
            )
        }.sortedBy { it.name.lowercase() }
    }

    /** The names any recipe declares as a secret: a typed value is refused for one, on an agent's settings and on a recipe. */
    fun secretNames(): Set<String> =
        recipes.allRecipes().flatMap { RecipeChain.parametersOf(it) }.filter { it.kind == RecipeParameterKind.SECRET }.map { it.name }.toSet()

    /**
     * The variable [binding] names in [workspaceId], or null: in a catalog of
     * its own by name, or in one another workspace lends it, written
     * `share:<catalog id>` as every grant of a lent catalog is - a name says
     * nothing across workspaces, and can be one of the borrower's own. Only
     * while the share stands: taken back, the binding names nothing.
     */
    fun variableOf(workspaceId: Long, binding: AgentRecipeVariable): WorkspaceVariable? {
        if (binding.literal != null || binding.catalog.isBlank()) return null
        if (binding.catalog.startsWith(io.mszymanski.orknux.server.sharing.WorkspaceSharing.GRANT_PREFIX)) {
            val lent = sharing.catalogsLentTo(workspaceId).firstOrNull { (share, _) -> sharing.grantOf(share) == binding.catalog }?.second
                ?: return null
            return variables.findByCatalogIdAndName(requireNotNull(lent.id), binding.variable)
        }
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
        /** A secret a recipe holds typed in place, which fills it where the agent gives nothing. */
        val secretInRecipe: Boolean = false,
    )

    companion object {
        /**
         * `{{param:name}}`, or the older `{{var:name}}`, spaces allowed inside
         * the braces. The prefix keeps them apart from Jinja, Helm and Actions
         * templates a recipe may quote.
         */
        val PLACEHOLDER = Regex("""\{\{\s*(?:var|param):\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}""")

        /** How the masking key of a secret a recipe holds begins; a workspace secret's is its id. */
        const val TYPED_PREFIX = "recipe:"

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
