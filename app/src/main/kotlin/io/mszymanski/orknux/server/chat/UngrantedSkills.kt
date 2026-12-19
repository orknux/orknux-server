package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentSkillRepository
import io.mszymanski.orknux.server.agent.BuiltInSkills
import io.mszymanski.orknux.server.agent.PluginSkills
import io.mszymanski.orknux.server.agent.SkillCatalogRepository
import io.mszymanski.orknux.server.agent.SkillKeys
import io.mszymanski.orknux.server.agent.SkillTool
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.trigger.Commands
import io.mszymanski.orknux.server.trigger.ProgressCommands
import org.springframework.stereotype.Service

/**
 * A skill this agent's workspace has and the agent cannot see, said as it is.
 *
 * A person wrote `!boxes` to an agent whose workspace had a boxes skill, in a
 * catalog the agent had not been given. The agent could not see it, so it said
 * "there is no !boxes command here" - which was false - and, shown a
 * screenshot, that the catalog had to be added on its settings page and it
 * could not ask for it. Both were the agent reasoning from what it could see.
 * What it is told now is the truth: which skill that is, which catalog it is
 * in, that the catalog is not granted to it, how to ask for it
 * ([GrantRequestTools.SKILL_CATALOGS]) and where its settings page is.
 *
 * Said where a command arrives in a message ([inMessage]) and where
 * `skill_load` misses ([told]). Only this agent's own workspace's skills and
 * the installation's plugin and built-in catalogs are looked in - the ones it
 * could be given. Another workspace's skills are never named: they are not
 * the agent's to know of.
 */
@Service
class UngrantedSkills(
    private val skills: SkillTool,
    private val pages: AgentSkillRepository,
    private val catalogs: SkillCatalogRepository,
    private val plugins: PluginSkills,
    private val builtIn: BuiltInSkills,
    private val grants: GrantRequestTools,
    private val address: InstallationAddress,
    /** The workspace's command marker; a provider, since the briefing is built on far more than this. */
    private val briefing: org.springframework.beans.factory.ObjectProvider<AgentBriefing>,
) {

    /** Why the agent cannot see a skill its workspace has. */
    enum class Why {
        /** Its catalog is not one of the agent's skill catalogs. */
        CATALOG_NOT_GRANTED,

        /** Its catalog is granted, and the skill is switched off for this agent on its page. */
        HIDDEN,

        /** One of the server's own skills that comes with a box, and the agent has none. */
        NEEDS_BOX,
    }

    /** A skill the agent cannot see, and why. */
    data class Unseen(val name: String, val key: String, val catalog: String, val why: Why)

    /**
     * What [asked] names among the skills the agent could be given and cannot
     * see; null where the agent can load it, or where nothing here answers to it.
     * Matched as `skill_load` matches: the id or the name, any case, a catalog
     * in front of it, and the letters alone where only one skill answers.
     */
    fun find(agent: Agent, asked: String): Unseen? {
        val typed = asked.trim()
        if (typed.isEmpty() || skills.load(agent, typed) != null) return null
        val bare = typed.substringAfterLast(':').trim().ifEmpty { typed }
        val hidden = agent.hiddenSkills.map { it.lowercase() }.toSet()
        val held = agent.skillCatalogs.toSet()

        val named = catalogs.findByWorkspaceIdOrderByNameAsc(agent.workspaceId).associate { it.id to it.name }
        val own = pages.findByWorkspaceIdAndEnabledTrue(agent.workspaceId)
            .mapNotNull { page -> named[page.catalogId]?.let { Triple(page.name, page.key, it) } }
        val brought = plugins.catalogs().flatMap { catalog -> catalog.skills.map { Triple(it.name, it.key, catalog.name) } }
        // The workspace's first, as skill_load reads them.
        val pool = own + brought
        val match = pool.firstOrNull { (name, key, _) -> key.equals(bare, ignoreCase = true) || name.equals(bare, ignoreCase = true) }
            ?: pool.filter { (name, key, _) -> SkillKeys.same(key, bare) || SkillKeys.same(name, bare) }
                .distinctBy { it.second.lowercase() + "/" + it.third }.singleOrNull()
            ?: return null
        val (name, key, catalog) = match
        val why = when {
            catalog == BuiltInSkills.CATALOG ->
                if (key.lowercase() in hidden) Why.HIDDEN else if (agent.boxLabels.isEmpty()) Why.NEEDS_BOX else return null
            catalog !in held -> Why.CATALOG_NOT_GRANTED
            key.lowercase() in hidden -> Why.HIDDEN
            else -> return null
        }
        // A built-in box page checked against the rule that withholds it, so it is never said of one that is not.
        if (why == Why.NEEDS_BOX && builtIn.catalogs().flatMap { it.skills }.none { it.key == key && builtIn.needsBox(it) }) return null
        return Unseen(name, key, catalog, why)
    }

    /**
     * What the agent is told of [asked], or null where it is not a skill it
     * could be given and cannot see. [marker] is how its command is written.
     */
    fun told(agent: Agent, asked: String, session: Long?, marker: String = markerOf(agent)): String? {
        val unseen = find(agent, asked) ?: return null
        val page = settingsOf(agent)
        val command = marker + unseen.key
        val mayAsk = grants.offered(agent, session)
        return when (unseen.why) {
            Why.CATALOG_NOT_GRANTED -> buildString {
                append(command).append(" is the ").append(unseen.name).append(" skill in catalog ").append(unseen.catalog)
                append(" in this workspace; it isn't granted to you - ").append(unseen.catalog)
                append(" is not one of your skill catalogs, so you cannot load it yet. Do not say there is no such command. ")
                if (mayAsk) {
                    append("Ask the person for the catalog with ").append(GrantRequestTools.ASK).append(", giving ")
                    append(GrantRequestTools.SKILL_CATALOGS).append(" [\"").append(unseen.catalog).append("\"] and why: ")
                    append("they are shown the catalog and its skills and choose Accept or Refuse, and once they accept, ")
                    append("skill_load ").append(unseen.key).append(" works. ")
                    append("A person who may change your settings can also add it under Skills on your settings page: ")
                } else {
                    append("You cannot ask for it from here; a person who may change your settings adds the catalog ")
                    append(unseen.catalog).append(" under Skills on your settings page: ")
                }
                append(page)
            }
            Why.HIDDEN -> buildString {
                append(command).append(" is the ").append(unseen.name).append(" skill in catalog ").append(unseen.catalog)
                append(", which you hold, but it is switched off for you on your settings page, so you cannot load it. ")
                append("A person who may change your settings can switch it back on there: ").append(page)
            }
            Why.NEEDS_BOX -> buildString {
                append(command).append(" is the ").append(unseen.name).append(" skill, one of this server's own, and it ")
                append("comes with a box - a sandbox to run commands in - which you have not been given, so you cannot ")
                append("load it. ")
                if (mayAsk) {
                    append("Ask the person for a box with ").append(GrantRequestTools.ASK).append(" (")
                    append(GrantRequestTools.LIST).append(" names them as ").append(GrantRequestTools.BOX_PREFIX)
                    append("and a label), or a person who may change your settings grants one under Boxes on your settings page: ")
                } else {
                    append("A person who may change your settings grants one under Boxes on your settings page: ")
                }
                append(page)
            }
        }
    }

    /**
     * What a message's commands name that the agent cannot see, one sentence
     * each, for the message the model reads; null where there is nothing to
     * say. A progress command is a setting, not a skill, and is left alone.
     */
    fun inMessage(agent: Agent, message: String?, session: Long?, marker: String = markerOf(agent)): String? {
        val said = Commands.parse(message, marker)
            .filterNot { ProgressCommands.isOne(it) }
            .mapNotNull { told(agent, it, session, marker) }
        return said.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    private fun markerOf(agent: Agent): String =
        runCatching { briefing.getObject().markerOf(agent.workspaceId) }.getOrDefault(Commands.DEFAULT_MARKER)

    /** The agent's settings page, as an absolute link: copied into a chat, a path leads nowhere. */
    fun settingsOf(agent: Agent): String =
        address.base().ifEmpty { FALLBACK_BASE } + "/workspace/${agent.workspaceId}/agents/${agent.id}/settings"

    companion object {
        /** Where links point when no address is configured, as the briefing's do. */
        private const val FALLBACK_BASE = "http://localhost:5173"
    }
}
