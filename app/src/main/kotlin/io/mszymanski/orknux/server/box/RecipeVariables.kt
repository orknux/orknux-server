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
 * A recipe's `{{var:name}}` slots, and what fills them for one agent.
 *
 * A recipe is written once for the installation - "push with
 * `https://x-access-token:{{var:git_token}}@github.com/...`" - and the
 * workspace that uses the box decides which of its variables is `git_token`,
 * on the agent's settings ([Agent.recipeVariables]). Generic on purpose: a
 * slot is any name, and what reads it is any variable, a secret or a value.
 *
 * What the agent reads differs by kind, for the reason secrets reach a box the
 * way they do. A value is written into the recipe as it is. A secret becomes
 * `$GIT_TOKEN`, an environment variable set on every command the agent runs in
 * a box, masked wherever its output is shown - so the model follows the
 * recipe as written, never sees the token, and has nothing to name in a call.
 * A slot nobody filled is left as it was written and said, so the agent tells
 * the person rather than guessing a token.
 */
@Service
class RecipeVariables(
    private val agents: AgentRepository,
    private val catalogs: VariableCatalogRepository,
    private val variables: WorkspaceVariableRepository,
    private val recipes: BoxRecipes,
    private val boxes: Boxes,
) {

    /** What [agent]'s slots read now - re-read, so a binding changed mid-turn is the one used - each to its variable, or null where it is gone. */
    fun resolved(agent: Agent): Map<String, WorkspaceVariable?> =
        bindingsNow(agent).associate { it.parameter to variableOf(agent.workspaceId, it) }

    /** [content] as [agent] reads it: each filled slot replaced, a secret by its environment variable. */
    fun render(agent: Agent, content: String): String = render(content, resolved(agent))

    /** The slots of [content] this agent has nothing for: not bound, bound to a variable that is gone, or to one with no value. */
    fun unfilled(agent: Agent, content: String): List<String> {
        val held = resolved(agent)
        return parameters(content).filter { held[it]?.value == null }
    }

    /**
     * What every box command [agent] runs is given: each filled slot as an
     * environment variable, and the secrets among them by id for
     * [BoxSecrets] to mask.
     */
    fun handed(agent: Agent): Pair<Map<String, String>, Map<Long, String>> {
        val held = resolved(agent).mapNotNull { (parameter, variable) -> variable?.takeIf { it.value != null }?.let { parameter to it } }
        val env = held.associate { (parameter, variable) -> envName(parameter) to variable.value.orEmpty() }
        val secrets = held.filter { it.second.kind == VariableKind.SECRET }.associate { requireNotNull(it.second.id) to it.second.value.orEmpty() }
        return env to secrets
    }

    /** The slots the recipes on boxes carrying any of [labels] have, each with the recipes using it, by name. For the agent's settings. */
    fun slotsOn(labels: Collection<String>): List<Slot> {
        val wanted = labels.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (wanted.isEmpty()) return emptyList()
        val shown = boxes.all().filter { it.label != null && it.label in wanted }
            .flatMap { recipes.shownOn(it.id) }
            .distinctBy { it.recipe.id }
        val using = linkedMapOf<String, MutableList<String>>()
        shown.forEach { one -> parameters(one.recipe.content).forEach { using.getOrPut(it) { mutableListOf() } += one.recipe.name } }
        return using.map { (name, names) -> Slot(name, envName(name), names.distinct().sorted()) }.sortedBy { it.name.lowercase() }
    }

    /** The variable [binding] names in [workspaceId], or null. */
    fun variableOf(workspaceId: Long, binding: AgentRecipeVariable): WorkspaceVariable? {
        val catalog = catalogs.findByWorkspaceIdAndName(workspaceId, binding.catalog) ?: return null
        return variables.findByCatalogIdAndName(requireNotNull(catalog.id), binding.variable)
    }

    private fun bindingsNow(agent: Agent): List<AgentRecipeVariable> =
        agent.id?.let { agents.findByIdOrNull(it) }?.recipeVariables?.toList() ?: agent.recipeVariables

    /** A slot, the environment variable a secret in it is set as, and the recipes it appears in. */
    data class Slot(val name: String, val environment: String, val recipes: List<String>)

    companion object {
        /** `{{var:name}}`, spaces allowed inside the braces. `var:` keeps it apart from Jinja, Helm and Actions templates a recipe may quote. */
        val PLACEHOLDER = Regex("""\{\{\s*var:\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}""")

        /** What a slot name may be: what an environment variable may be called. */
        val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")

        /** The slots [content] has, each once, in the order they first appear. */
        fun parameters(content: String): List<String> = PLACEHOLDER.findAll(content).map { it.groupValues[1] }.distinct().toList()

        /** The environment variable a slot is set as: its name upper-cased, as environment variables are by habit. */
        fun envName(parameter: String): String = parameter.uppercase()

        /** [content] with each slot in [held] that has a value replaced; the rest left as written. */
        fun render(content: String, held: Map<String, WorkspaceVariable?>): String = PLACEHOLDER.replace(content) { match ->
            val variable = held[match.groupValues[1]]?.takeIf { it.value != null } ?: return@replace match.value
            if (variable.kind == VariableKind.SECRET) "$" + envName(match.groupValues[1]) else variable.value.orEmpty()
        }
    }
}
