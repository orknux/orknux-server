package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.chat.ToolShed
import io.mszymanski.orknux.server.chat.briefedWith
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

/**
 * The agent's setup, snapshotted for a session's log. Issues #391, #441, #446.
 *
 * A transcript opens with the first message, so a reader cannot tell what the
 * agent was configured with when it answered. This builds the account that is
 * written into the log where an agent starts responding: the model, the system
 * prompt, and the grants - tools, skills, connections, memory - as they stood.
 * Names rather than ids, because it is read by a person; resolved at the turn,
 * so a later edit to the agent does not rewrite the record of what answered.
 *
 * **The tools are what the model was declared, not what the row lists.** Issue
 * #446: the block used to print `agent.tools`, which was `slack_*` and
 * `draw_picture`, while the model had also been handed `finish_answer`, the
 * skill tools, the memories, a note, a to-do list, the clock and a scratchpad -
 * so a reader trying to work out why an agent called `skill_load` found no such
 * tool in its setup. What is written now is what [AgentTools.offeringFor] says
 * the agent holds plus what the caller lent it for the turn, held to the
 * agent's grants the way the round holds it; and it is written in two lists
 * where the agent carries a ceiling, because under one "held" is two different
 * things - carried on every turn, or found when a job needs it.
 *
 * **The system prompt is the text that was sent, not the agent's own field.**
 * Issue #454: this wrote `agent.systemPrompt`, which is one paragraph of what
 * the model read and is null on every agent whose instructions are its grants -
 * so the block said "no system prompt" about agents that had been told a page of
 * things. The caller composes the system text for the round and hands the same
 * string here, and a lent shed's paragraph goes on the end by the same rule the
 * round uses ([briefedWith]).
 *
 * What is deliberately left out of it is the agent's own working state - the note
 * it wrote itself, the to-do list it is working down - which the caller puts in
 * the same turn. Those change every turn and are lines of the log in their own
 * right, and folding them in would write a fresh page of prompt into the
 * transcript between every pair of turns, which is what the comparison below
 * exists to prevent.
 *
 * The same setup has to come out as the same text every time, because the
 * recorder decides whether a new line is due by comparing this against the
 * last one it logged (#441). So every list is sorted rather than left in the
 * order the row or the offering holds them - a list built in another order
 * would otherwise read as a change of setup, and a session would fill with
 * lines saying nothing had changed.
 */
@Service
class AgentDetails(
    @param:org.springframework.context.annotation.Lazy private val sharing: io.mszymanski.orknux.server.sharing.WorkspaceSharing,
    private val models: LlmModelRepository,
    private val connections: WorkspaceConnectionService,
    /** What the agent holds of its own, split as the round splits it. Issue #446. */
    private val tools: AgentTools,
    private val mapper: ObjectMapper,
    /** The ceiling as the round reads it, so the record splits the tools the way they were sent. */
    private val ceilings: io.mszymanski.orknux.server.chat.ToolCeilings,
) {

    /**
     * The snapshot, as JSON, for [io.mszymanski.orknux.server.llm.LlmSessionRecorder.describeAgent].
     *
     * @param lent what the caller is lending the agent for this turn - the same
     *   shed it hands the round - or null where it lends nothing. Asked here so
     *   the account names the tools the model actually saw, and held to the
     *   agent's grants by the same rule the round applies, so a built-in hidden
     *   on the agent's page is absent from both.
     * @param prompt the standing instructions this turn is answered under, as
     *   the caller composed them for the round - not `agent.systemPrompt`, which
     *   is only the first paragraph of it and is null for most agents. Issue
     *   #454: what the record said and what the model read had drifted apart, so
     *   a node that replaced the prompt, an agent whose whole instruction is its
     *   grants briefing, and every paragraph a lent shed adds all read as "no
     *   system prompt at all". The caller composes it once and hands the same
     *   string to the round and to this, and [briefedWith] puts the lent shed's
     *   paragraph on the end here exactly as the round puts it there.
     */
    fun snapshot(agent: Agent, lent: ToolShed?, prompt: String?, session: Long? = null, modelId: Long? = agent.modelId): String {
        // The model this turn is answered by: a workflow node may name one other than the agent's.
        val modelName = modelId?.let { models.findByIdOrNull(it)?.name }
        val connectionNames = agent.connections
            .mapNotNull { connections.workspaceConnection(it)?.takeIf { held -> sharing.connectionUsable(agent.workspaceId, held.id, held.workspaceId) }?.name }

        val ceiling = ceilings.of(agent, modelId)
        // As this conversation is offered them: a task, for one, is not offered tools_request.
        val offering = tools.offeringFor(agent, ceiling, session)
        val lentSpecs = BuiltInTools.lentTo(agent, lent)?.specs().orEmpty()
        // Split as the round splits it, by the one rule. See [io.mszymanski.orknux.server.chat.ToolCeilings.split].
        val start = ceilings.split(agent, modelId, offering, lentSpecs) { tools.offeringFor(agent, it, session) }

        /*
         * Two lists only where something is left to be found. Without that
         * everything goes out, and a reader shown "findable" beside an agent
         * whose every tool was sent would go looking for a setting that is
         * not there.
         */
        val held = (start.core + start.lent).map { it.name }
        val found = start.findable.map { it.name }

        return mapper.writeValueAsString(
            linkedMapOf(
                "agent" to agent.name,
                /*
                 * And which agent that is, so the log can lead to it. Issue
                 * #454: the name was the only thing kept, and two agents in a
                 * workspace may be called nearly the same thing - a reader
                 * wanting to see the setup behind a name had to go and find it
                 * on the Agents list. Null only where the row was never saved,
                 * which nothing that answers a turn is; old lines carry none,
                 * which is why the field is nullable everywhere above the JSON.
                 */
                "agentId" to agent.id,
                "model" to modelName,
                // With what it lends in the list of tools, as the round sends it. Issue #546.
                "systemPrompt" to briefedWith(
                    BuiltInTools.listed(prompt, lentSpecs, start.carried, start.hunting, ceilings.loading(modelId)),
                    lent?.briefing(),
                ),
                "tools" to held.sorted(),
                "findable" to found.sorted(),
                "skills" to agent.skillCatalogs.sorted(),
                "memory" to agent.memoryCatalogs.sorted(),
                "secrets" to agent.secretCatalogs.sorted(),
                "variables" to agent.variableCatalogs.sorted(),
                "connections" to connectionNames.sorted(),
            ),
        )
    }
}
