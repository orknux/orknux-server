package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.llm.SessionFrames
import io.mszymanski.orknux.server.revision.ComponentRevisionKind
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
import io.mszymanski.orknux.server.revision.ComponentSnapshot
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * What an agent was given or lost since a conversation's frame was made, said
 * as one notice.
 *
 * "You can use haiku now", written to an agent whose models for subagents had
 * just been set on its page, was answered "this workspace has no Haiku agent":
 * the save made the conversation's frame again, a whole system turn the model
 * had already read past, and nothing in the conversation said anything had
 * changed. So a save that changes only what the agent holds - its tools, its
 * built-ins, servers, connections, boxes, catalogs, skills, Orknux access,
 * the models it may create agents with, the agents it may ask, whether it may
 * ask for more - keeps the frame, from every door, and the next turn is told
 * in one appended message what was added and what was removed. Anything else
 * changed with it - the prompt, the model, a limit - and the frame is made
 * again, as it always was.
 *
 * Read off the agent's own history rather than kept anywhere new: the revision
 * saved away at the frame's stamp is the agent as the conversation was framed
 * on it, and the live row is the agent now. Where that revision is gone -
 * pruned, or a temporary agent, which keeps none - there is nothing to compare
 * and the frame is made again.
 */
@Service
class PermissionChanges(
    private val revisions: ComponentRevisionRepository,
    private val agents: io.mszymanski.orknux.server.agent.AgentRepository,
    private val skills: io.mszymanski.orknux.server.agent.AgentSkillRepository,
    private val models: io.mszymanski.orknux.connector.model.ModelService,
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionService,
    private val mapper: ObjectMapper,
) {

    /** A frame kept across a change in grants: what to say, or null where nothing a person would name moved. */
    data class Kept(val notice: String?)

    /** Highest recorded revision id for [agentId] right now, or 0 when none exists yet (#118). */
    fun currentRevisionId(agentId: Long?): Long =
        if (agentId == null) 0L else revisions.latestId(ComponentRevisionKind.AGENT, agentId) ?: 0L

    /**
     * Whether a frame made on [agent] as it stood at [stamp] / [revisionId]
     * may be kept, and what to tell it: null where it may not (#118).
     *
     * Uses the first displaced revision strictly after [revisionId] so multiple
     * saves within the same epoch second (either before or after framing) always
     * compare against the exact snapshot the conversation was framed on.
     */
    fun since(agent: Agent, stamp: Long, revisionId: Long?): Kept? = runCatching {
        val id = agent.id ?: return null
        if (agent.temporary || revisionId == null) return null
        val then = revisions.findFirstByKindAndComponentIdAndIdGreaterThanOrderByIdAsc(
            ComponentRevisionKind.AGENT, id, revisionId,
        ) ?: return null
        // Guard against a pruned revision gap: the displaced state must still belong to the framed stamp.
        if (SessionFrames.stampOf(then.savedAt) != stamp) return null
        between(mapper.readTree(then.snapshot), mapper.readTree(ComponentSnapshot.of(agent, mapper)))
    }.getOrNull()

    /** [before] and [after] as [ComponentSnapshot] writes an agent: null where more than what it holds differs. */
    internal fun between(before: JsonNode, after: JsonNode): Kept? {
        val names = (before.propertyNames() + after.propertyNames()).toSet()
        if (names.filter { it !in HELD && it !in UNSAID }.any { before.path(it) != after.path(it) }) return null
        val added = linkedMapOf<String, List<String>>()
        val removed = linkedMapOf<String, List<String>>()
        fun said(kind: String, gained: List<String>, lost: List<String>) {
            if (gained.isNotEmpty()) added[kind] = gained
            if (lost.isNotEmpty()) removed[kind] = lost
        }
        fun list(node: JsonNode): List<String> = if (node.isArray) node.values().map { it.asString() } else emptyList()
        fun diff(key: String): Pair<List<String>, List<String>> {
            val was = list(before.path(key))
            val now = list(after.path(key))
            return (now - was.toSet()) to (was - now.toSet())
        }
        fun named(key: String, kind: String, name: (String) -> String = { it }) {
            val (gained, lost) = diff(key)
            said(kind, gained.map(name), lost.map(name))
        }
        // A list of what it may not have: something put on it is something taken away.
        fun inverted(key: String, kind: String, name: (String) -> String = { it }) {
            val (hidden, shown) = diff(key)
            said(kind, shown.map(name), hidden.map(name))
        }
        fun switch(key: String, kind: String) {
            val was = before.path(key).asBoolean(false)
            val now = after.path(key).asBoolean(false)
            if (now && !was) added[kind] = emptyList()
            if (was && !now) removed[kind] = emptyList()
        }
        val skill = { id: String -> id.toLongOrNull()?.let { skills.findByIdOrNull(it)?.name } ?: id }

        named("tools", "tools")
        inverted("hiddenTools", "built-in tools")
        inverted("blockedTools", "tools (blocked)")
        named("requiredTools", "tools always in hand")
        named("delegatedTools", "tools to hand on")
        named("mcpServers", "MCP servers")
        named("connectionIds", "connections") { id -> id.toLongOrNull()?.let { connections.workspaceConnection(it)?.name } ?: id }
        named("boxLabels", "boxes")
        named("skillCatalogs", "skill catalogs")
        inverted("hiddenSkills", "skills", skill)
        named("requiredSkills", "skills always loaded", skill)
        named("embeddedSkills", "skills in your instructions", skill)
        named("memoryCatalogs", "memory catalogs")
        named("secretCatalogs", "secret catalogs")
        named("variableCatalogs", "variable catalogs")
        switch("orknuxAccess", "Orknux access (the orknux_* tools)")
        switch("mayAskForTools", "asking for more with ${GrantRequestTools.ASK}")
        named("creatableModelIds", "models to create agents with (${TemporaryAgentTools.CREATE})") { id ->
            id.toLongOrNull()?.let { models.model(it)?.let { model -> "${model.name} (modelId $id)" } } ?: id
        }
        // By who they are: a change to when one is asked is read from the briefing of the next conversation.
        val advisors = { from: JsonNode -> from.path("advisors").values().mapNotNull { it.path("agentId").takeIf { id -> id.isNumber }?.asLong() }.toSet() }
        val (had, has) = advisors(before) to advisors(after)
        val advisor = { id: Long -> agents.findByIdOrNull(id)?.name ?: "#$id" }
        said("advisors (${AdvisorTools.ASK})", (has - had).map(advisor), (had - has).map(advisor))
        named("agentIds", "agents to ask (${AgentRunTools.ASK})") { id -> id.toLongOrNull()?.let { agents.findByIdOrNull(it)?.name } ?: id }

        if (added.isEmpty() && removed.isEmpty()) return Kept(null)
        fun line(of: Map<String, List<String>>) =
            of.entries.joinToString("; ") { (kind, items) -> if (items.isEmpty()) kind else "$kind: ${items.joinToString(", ")}" }
        val notice = buildString {
            append("Your permissions changed during this conversation, on your settings page.")
            if (added.isNotEmpty()) append(" Added - ").append(line(added)).append(".")
            if (removed.isNotEmpty()) append(" Removed - ").append(line(removed)).append(".")
            if (added.isNotEmpty()) append(" What was added is yours from now; how a new tool is called follows.")
            if (removed.isNotEmpty()) {
                append(" What was removed is no longer yours, whatever was said earlier in this conversation: a call ")
                append("that needs it is refused. If you were using it, stop, and tell the person what you can no ")
                append("longer do - or ask for it again with ${GrantRequestTools.ASK} if the work needs it.")
            }
        }
        return Kept(notice)
    }

    companion object {
        /** What the model is never shown, so a change to it alone moves nothing in a conversation: the agent's picture. */
        val UNSAID = setOf("icon")

        /**
         * What [ComponentSnapshot] says an agent holds, as against what it is:
         * a change to only these keeps a conversation's frame. Recipe marks and
         * variables are among them because their own door already keeps it; see
         * [io.mszymanski.orknux.server.llm.SessionFrames.absorbEverywhere].
         */
        val HELD = setOf(
            "tools", "hiddenTools", "blockedTools", "requiredTools", "delegatedTools",
            "mcpServers", "connectionIds", "boxLabels",
            "skillCatalogs", "hiddenSkills", "requiredSkills", "embeddedSkills",
            "memoryCatalogs", "secretCatalogs", "variableCatalogs", "recipeVariables", "recipeMarks",
            "orknuxAccess", "mayAskForTools", "creatableModelIds", "agentIds",
        )
    }
}
