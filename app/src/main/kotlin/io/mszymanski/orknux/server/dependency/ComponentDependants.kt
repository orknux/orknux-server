package io.mszymanski.orknux.server.dependency

import io.mszymanski.orknux.server.obj.references
import io.mszymanski.orknux.connector.connection.McpServerService
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.server.action.ActionHeaders
import io.mszymanski.orknux.server.action.WorkflowActionRepository
import io.mszymanski.orknux.server.action.WorkflowFunctionRepository
import io.mszymanski.orknux.server.agent.AgentGrants
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.server.agent.SkillCatalogRepository
import io.mszymanski.orknux.server.condition.WorkflowConditionRepository
import io.mszymanski.orknux.server.library.ScriptLibraryRepository
import io.mszymanski.orknux.server.memory.MemoryCatalogRepository
import io.mszymanski.orknux.server.obj.WorkflowObjectRepository
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workflow.WorkflowReferences
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/**
 * Where a component is used — the one place that answers it.
 *
 * Every delete guard in this application had grown its own answer to the same
 * question, and each of them threw the answer away: it was joined into a
 * sentence, the sentence was thrown, and the reader was told *"That library is
 * imported by slugify in Backend"* with nothing to click. Two issues came out of
 * that — #258 asking for the list on the component's own page, #268 asking for a
 * link in the refusal — and they are one question with two audiences.
 *
 * So the set is computed here and formatted twice. A delete guard asks for it and
 * joins [Dependant.phrase]; a screen asks for it and draws a link per row. The
 * guard's wording does not change, because it is the same words assembled from
 * the same rows — what changes is that the rows survive.
 *
 * **What counts as a dependant is what would break.** That is deliberately the
 * delete guard's definition and not a wider one: a workflow node holding an id, a
 * function importing another by id, an agent holding a grant by name, a
 * connection reading a variable for its credential. A workflow that merely *ran*
 * something last Tuesday is history and is not here.
 *
 * **Only one half is asked twice.** A workflow names a definition in its draft
 * and in its published copy; [WorkflowReferences] reports the published one in
 * preference, because that is the harder of the two to be rid of, and
 * [Dependant.published] carries which so a screen can say so.
 *
 * Nothing here checks access. That is the caller's, and the two callers want
 * different things: a delete guard must count every dependant, including one in a
 * workspace the deleter cannot see, or it would let a library be removed out from
 * under a workspace merely because the administrator removing it was looking the
 * other way. A screen must not *name* those. [DependencyAPI] is where that line
 * is drawn.
 */
@Component
class ComponentDependants(
    private val workspaces: WorkspaceRepository,
    private val actions: WorkflowActionRepository,
    private val functions: WorkflowFunctionRepository,
    private val conditions: WorkflowConditionRepository,
    private val triggers: WorkflowTriggerRepository,
    private val objects: WorkflowObjectRepository,
    private val tools: AgentToolRepository,
    private val agents: AgentRepository,
    private val skillCatalogs: SkillCatalogRepository,
    private val memoryCatalogs: MemoryCatalogRepository,
    private val variables: WorkspaceVariableRepository,
    private val libraries: ScriptLibraryRepository,
    private val headers: ActionHeaders,
    private val references: WorkflowReferences,
    private val grants: AgentGrants,
    private val models: ModelService,
    private val connections: WorkspaceConnectionService,
    private val mcpServers: McpServerService,
    private val workflows: io.mszymanski.orknux.server.workflow.WorkflowRepository,
    private val assignments: io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository,
    private val search: io.mszymanski.orknux.server.embedded.SearchSettings,
) {

    /**
     * Everything that would break if this component went away.
     *
     * @throws DependencyKindNotAskableException for a kind nothing points at.
     */
    fun of(kind: DependencyKind, id: Long): List<Dependant> = when (kind) {
        DependencyKind.FUNCTION -> ofFunction(id)
        DependencyKind.TOOL -> ofTool(id)
        DependencyKind.SKILL_CATALOG -> ofSkillCatalog(id)
        DependencyKind.MEMORY_CATALOG -> ofMemoryCatalog(id)
        DependencyKind.AGENT -> ofAgent(id)
        DependencyKind.ACTION -> ofAction(id)
        DependencyKind.CONDITION -> ofCondition(id)
        DependencyKind.TRIGGER -> ofTrigger(id)
        DependencyKind.OBJECT -> ofObject(id)
        DependencyKind.VARIABLE -> ofVariable(id)
        DependencyKind.LIBRARY -> ofLibrary(id)
        DependencyKind.MCP_SERVER -> ofMcpServer(id)
        DependencyKind.MODEL -> ofModel(id)
        DependencyKind.MODEL_PROVIDER -> ofModelProvider(id)
        DependencyKind.WORKFLOW -> ofWorkflow(id)
        DependencyKind.CONNECTION,
        DependencyKind.WORKSPACE,
        -> throw DependencyKindNotAskableException(kind)
    }

    /**
     * The workspace this component belongs to, or null where it belongs to none.
     *
     * What a resolver checks access against before it will admit the id exists. A
     * library belongs to the installation and an organisation function to nobody,
     * so both answer null and the caller decides what that means.
     */
    fun workspaceOf(kind: DependencyKind, id: Long): Long? = when (kind) {
        DependencyKind.FUNCTION -> functions.findByIdOrNull(id)?.workspaceId
        DependencyKind.TOOL -> tools.findByIdOrNull(id)?.workspaceId
        DependencyKind.SKILL_CATALOG -> skillCatalogs.findByIdOrNull(id)?.workspaceId
        DependencyKind.MEMORY_CATALOG -> memoryCatalogs.findByIdOrNull(id)?.workspaceId
        DependencyKind.AGENT -> agents.workspaceIdOf(id)
        DependencyKind.ACTION -> actions.findByIdOrNull(id)?.workspaceId
        DependencyKind.CONDITION -> conditions.findByIdOrNull(id)?.workspaceId
        DependencyKind.TRIGGER -> triggers.findByIdOrNull(id)?.workspaceId
        DependencyKind.OBJECT -> objects.findByIdOrNull(id)?.workspaceId
        DependencyKind.VARIABLE -> variables.findByIdOrNull(id)?.workspaceId
        DependencyKind.LIBRARY -> null
        DependencyKind.MCP_SERVER -> mcpServers.mcpServer(id)?.workspaceId
        DependencyKind.MODEL -> models.model(id)?.workspaceId
        DependencyKind.MODEL_PROVIDER -> models.provider(id)?.workspaceId
        else -> null
    }

    /** Whether the component is there at all, so a resolver can answer not-found. */
    fun exists(kind: DependencyKind, id: Long): Boolean = when (kind) {
        DependencyKind.FUNCTION -> functions.existsById(id)
        DependencyKind.TOOL -> tools.existsById(id)
        DependencyKind.SKILL_CATALOG -> skillCatalogs.existsById(id)
        DependencyKind.MEMORY_CATALOG -> memoryCatalogs.existsById(id)
        DependencyKind.AGENT -> agents.existsById(id)
        DependencyKind.ACTION -> actions.existsById(id)
        DependencyKind.CONDITION -> conditions.existsById(id)
        DependencyKind.TRIGGER -> triggers.existsById(id)
        DependencyKind.OBJECT -> objects.existsById(id)
        DependencyKind.VARIABLE -> variables.existsById(id)
        DependencyKind.LIBRARY -> libraries.existsById(id)
        DependencyKind.MCP_SERVER -> mcpServers.mcpServer(id) != null
        DependencyKind.MODEL -> models.model(id) != null
        DependencyKind.MODEL_PROVIDER -> models.provider(id) != null
        DependencyKind.WORKFLOW -> workflows.existsById(id)
        else -> false
    }

    /**
     * What calls a function, and what imports it.
     *
     * Two sets in one list, and the wording keeps them apart because the way out
     * differs: a caller is a node somebody repoints, an importer is code somebody
     * has to open and edit. The delete guard still throws them as two exceptions
     * for exactly that reason — see [callersOfFunction] and [importersOfFunction],
     * which are what it asks — while a reader of the list wants the whole answer.
     */
    private fun ofFunction(id: Long): List<Dependant> = callersOfFunction(id) + importersOfFunction(id)

    /**
     * Actions, conditions and the webhooks that authenticate with it.
     *
     * A webhook is said as "the webhook Nightly" because it is in no list a bare
     * name would send the reader to; an action and a condition are bare, because
     * the workspace's own lists are what somebody is looking at when they read it.
     *
     * The conditions are the only half that has to know where the function lives,
     * and it is the half a plugin's function gets wrong if nobody says so. A
     * workspace function can only be asked by a condition in its own workspace, so
     * scoping is the cheaper query and the honest one. A **plugin's** function
     * belongs to no workspace and is offered in every one of them, so the question
     * is installation-wide — and answering it from a null workspace with an empty
     * list would be telling an administrator that nothing calls a function three
     * workspaces are calling. `findByFunctionId` and `findByAuthFunctionId` were
     * already installation-wide, which is why only this one branches.
     */
    fun callersOfFunction(id: Long): List<Dependant> {
        val function = functions.findByIdOrNull(id) ?: return emptyList()
        val asking = function.workspaceId
            ?.let { conditions.findByWorkspaceIdAndFunctionId(it, id) }
            ?: conditions.findByFunctionId(id)
        return actions.findByFunctionId(id).map { plain(DependencyKind.ACTION, it.id, it.name, it.workspaceId) }.byName() +
            asking
                .map { plain(DependencyKind.CONDITION, it.id, it.name, it.workspaceId) }.byName() +
            triggers.findByAuthFunctionId(id)
                .map { qualified(DependencyKind.TRIGGER, it.id, it.name, it.workspaceId, "the webhook ${it.name}") }.byName()
    }

    /** Functions and tools whose code says its name. */
    fun importersOfFunction(id: Long): List<Dependant> =
        functions.findByImportedFunctionId(id).map { plain(DependencyKind.FUNCTION, it.id, it.name, it.workspaceId) }.byName() +
            tools.findByImportedFunctionId(id)
                .map { qualified(DependencyKind.TOOL, it.id, it.name, it.workspaceId, "the tool ${it.name}") }.byName()

    private fun ofTool(id: Long): List<Dependant> {
        val tool = tools.findByIdOrNull(id) ?: return emptyList()
        return grants.toTool(tool.workspaceId, tool.name).byName()
    }

    private fun ofSkillCatalog(id: Long): List<Dependant> {
        val catalog = skillCatalogs.findByIdOrNull(id) ?: return emptyList()
        return grants.toSkillCatalog(catalog.workspaceId, catalog.name).byName()
    }

    private fun ofMemoryCatalog(id: Long): List<Dependant> {
        val catalog = memoryCatalogs.findByIdOrNull(id) ?: return emptyList()
        return grants.toMemoryCatalog(catalog.workspaceId, catalog.name).byName()
    }

    private fun ofAgent(id: Long): List<Dependant> {
        val workspaceId = agents.workspaceIdOf(id) ?: return emptyList()
        // The workflows that run it, and the agents that may ask it a question.
        return references.toAgent(workspaceId, id) + grants.toAgent(workspaceId, id).byName()
    }

    /**
     * The workflows that run it from a node, in every workspace it is in - a
     * workflow can be assigned to several, and a caller in any of them breaks.
     */
    private fun ofWorkflow(id: Long): List<Dependant> =
        assignments.findByWorkflowId(id).map { it.workspaceId }.distinct().flatMap { references.toWorkflow(it, id) }

    /** The workspaces a workflow is in, which is what access to its Used by is decided against. */
    fun workspacesOfWorkflow(id: Long): List<Long> = assignments.findByWorkflowId(id).map { it.workspaceId }.distinct()

    private fun ofAction(id: Long): List<Dependant> {
        val action = actions.findByIdOrNull(id) ?: return emptyList()
        return references.toAction(action.workspaceId, id)
    }

    /** Actions, the condition groups that hold it, workflows, and triggers. */
    private fun ofCondition(id: Long): List<Dependant> {
        val condition = conditions.findByIdOrNull(id) ?: return emptyList()
        val workspaceId = condition.workspaceId
        return actions.findByWorkspaceIdAndConditionId(workspaceId, id)
            .map { plain(DependencyKind.ACTION, it.id, it.name, it.workspaceId) }.byName() +
            conditions.groupsHolding(workspaceId, id)
                .map { plain(DependencyKind.CONDITION, it.id, it.name, it.workspaceId) }.byName() +
            references.toCondition(workspaceId, id) +
            triggers.findByConditionId(id).map { plain(DependencyKind.TRIGGER, it.id, it.name, it.workspaceId) }.byName()
    }

    private fun ofTrigger(id: Long): List<Dependant> {
        val trigger = triggers.findByIdOrNull(id) ?: return emptyList()
        return references.toTrigger(trigger.workspaceId, id)
    }

    private fun ofObject(id: Long): List<Dependant> {
        val held = objects.findByIdOrNull(id) ?: return emptyList()
        /*
         * This owner's shapes and every plugin's. A workspace's property may
         * point at a shape a plugin exports, so the workspace's own list is
         * not the whole of what would break - and a plugin's may point at
         * another plugin's, which is the same question asked the other way.
         */
        return (held.workspaceId?.let(objects::findByWorkspaceId).orEmpty() + objects.findByPluginIdIsNotNull())
            .filter { it.id != id && it.properties.any { property -> id in property.references() } }
            .map { plain(DependencyKind.OBJECT, it.id, it.name, it.workspaceId) }.byName() +
            triggers.findByObjectId(id)
                .map { qualified(DependencyKind.TRIGGER, it.id, it.name, it.workspaceId, "the webhook ${it.name}") }.byName()
    }

    /**
     * What a variable is part of, and what authenticates with it.
     *
     * Two sets again, and again two refusals — [signatureOfVariable] is a
     * function's argument list, [credentialOfVariable] is somebody's token — with
     * different sentences and different ways out.
     */
    private fun ofVariable(id: Long): List<Dependant> = signatureOfVariable(id) + credentialOfVariable(id)

    /** Functions taking it as an external parameter, and actions whose headers read it. */
    fun signatureOfVariable(id: Long): List<Dependant> {
        val variable = variables.findByIdOrNull(id) ?: return emptyList()
        val workspaceId = variable.workspaceId
        return functions.findByWorkspaceId(workspaceId)
            .filter { function -> function.externals.any { it.variableId == id } }
            .map { plain(DependencyKind.FUNCTION, it.id, it.name, it.workspaceId) }.byName() +
            actions.findByWorkspaceId(workspaceId)
                .filter { action -> headers.reads(action, id) }
                .map { plain(DependencyKind.ACTION, it.id, it.name, it.workspaceId) }.byName()
    }

    /**
     * Everything reading it for a credential, in kind order and then by name.
     *
     * The noun is carried by the entry rather than by the sentence around it:
     * "the connection Slack, the MCP server brave-search" reads, and a bare
     * "Slack, brave-search" leaves whoever hit the refusal to go and find out what
     * those are. Asked of the connection module, which owns all three kinds of
     * holder — there is no foreign key across that boundary and there is not meant
     * to be one.
     */
    fun credentialOfVariable(id: Long): List<Dependant> {
        val variable = variables.findByIdOrNull(id) ?: return emptyList()
        val workspaceId = variable.workspaceId
        return models.providersReading(workspaceId, id).map {
            qualified(DependencyKind.MODEL_PROVIDER, it.id, it.name, workspaceId, "the model provider ${it.name}")
        } + connections.connectionsReading(workspaceId, id).map {
            qualified(DependencyKind.CONNECTION, it.id, it.name, workspaceId, "the connection ${it.name}")
        } + mcpServers.serversReading(workspaceId, id).map {
            qualified(DependencyKind.MCP_SERVER, it.id, it.name, workspaceId, "the MCP server ${it.name}")
        } + listOfNotNull(
            // The workspace's own web search key, opened on its settings page at the section.
            workspaces.findByIdOrNull(workspaceId)?.takeIf { search.reads(workspaceId, id) }?.let { held ->
                Dependant(
                    kind = DependencyKind.WORKSPACE,
                    id = workspaceId,
                    name = "Web search key",
                    workspaceId = workspaceId,
                    workspaceName = held.name,
                    published = false,
                    phrase = "the workspace's web search key",
                    section = "search",
                )
            },
        )
    }

    /**
     * Every function and tool importing a library, across every workspace.
     *
     * The one answer that leaves a workspace. A library belongs to the
     * installation because the question an installation has to be able to answer
     * is what code is running inside it, so the workspace is part of the entry —
     * "slugify in Backend" — rather than assumed from where the reader is
     * standing.
     */
    private fun ofLibrary(id: Long): List<Dependant> {
        val named = workspaces.findAll().associate { it.id to it.name }
        fun named(workspaceId: Long?) = named[workspaceId] ?: ""
        return functions.findByImportedLibraryId(id).map {
            Dependant(
                kind = DependencyKind.FUNCTION,
                id = requireNotNull(it.id),
                name = it.name,
                workspaceId = it.workspaceId,
                workspaceName = named(it.workspaceId),
                published = false,
                phrase = "${it.name} in ${named(it.workspaceId)}",
            )
        }.byName() + tools.findByImportedLibraryId(id).map {
            Dependant(
                kind = DependencyKind.TOOL,
                id = requireNotNull(it.id),
                name = it.name,
                workspaceId = it.workspaceId,
                workspaceName = named(it.workspaceId),
                published = false,
                phrase = "${it.name} in ${named(it.workspaceId)}",
            )
        }.byName()
    }

    /** An entry a refusal names by its bare name, which is most of them. */
    /**
     * The agents granted this server.
     *
     * The whole answer, because an agent is the only thing that holds one. A
     * task can be given a server for the length of one run, but a run is
     * history rather than something that would break, which is the definition
     * this class keeps.
     *
     * Matched by name, because that is how the grant is stored - see
     * [AgentRepository.findGrantedMcpServer], and the reason it is spelled
     * exactly: a grant differing by a letter's case already resolves to nothing
     * at the moment the tools are gathered, so a list here that was looser than
     * that would name agents which do not in fact have it.
     */
    private fun ofMcpServer(id: Long): List<Dependant> {
        val server = mcpServers.mcpServer(id) ?: return emptyList()
        return agents.findGrantedMcpServer(server.workspaceId, server.name)
            .map { plain(DependencyKind.AGENT, it.id, it.name, it.workspaceId) }
            .sortedBy { it.name }
    }

    /**
     * What would stop working without this model.
     *
     * The agents that think with it; the workspace's own settings that name it -
     * each a row of its own, said by the setting and opened at it; the actions
     * that speak with it; and the workflows whose image or decision nodes name
     * it, published copies first, as every workflow answer is. A chat or a task
     * that ran on it once is history, and is not here.
     */
    private fun ofModel(id: Long): List<Dependant> {
        val model = models.model(id) ?: return emptyList()
        val workspaceId = model.workspaceId
        val workspace = workspaces.findByIdOrNull(workspaceId)
        val settings = workspace?.let { held ->
            listOf(
                Triple(held.companionModelId, "Companion model", "companion-model"),
                Triple(held.quickChatModelId, "Quick chat model", "quick-chat-model"),
                Triple(held.completionModelId, "Completion model", "completion-model"),
                Triple(held.transcriptionModelId, "Transcription model", "transcription-model"),
                Triple(held.speechModelId, "Speech model", "speech-model"),
                Triple(held.imageModelId, "Image model", "image-model"),
                Triple(held.compactionModelId, "Compaction model", "compaction-model"),
                Triple(held.sessionCompactionModelId, "Session compaction model", "compaction-model"),
            ).filter { (named, _, _) -> named == id }.map { (_, setting, section) ->
                Dependant(
                    kind = DependencyKind.WORKSPACE,
                    id = workspaceId,
                    name = setting,
                    workspaceId = workspaceId,
                    workspaceName = held.name,
                    published = false,
                    phrase = "the workspace's ${setting.lowercase()}",
                    section = section,
                )
            }
        }.orEmpty()
        return agents.findByWorkspaceIdAndModelId(workspaceId, id)
            .map { plain(DependencyKind.AGENT, it.id, it.name, it.workspaceId) }
            .sortedBy { it.name } +
            settings +
            actions.findByWorkspaceId(workspaceId)
                .filter { it.speechModelId == id }
                .map { plain(DependencyKind.ACTION, it.id, it.name, it.workspaceId) }.byName() +
            references.toModel(workspaceId, id)
    }

    /** The models reached through this provider, which go with it. */
    private fun ofModelProvider(id: Long): List<Dependant> {
        val provider = models.provider(id) ?: return emptyList()
        return models.models(provider.workspaceId)
            .filter { it.providerId == id }
            .map { qualified(DependencyKind.MODEL, it.id, it.name, it.workspaceId, "the model ${it.name}") }
            .sortedBy { it.name }
    }

    /**
     * One finder's rows by name, then id: the order a query hands them back in
     * is not one Postgres promises, and a list somebody reads - and a refusal
     * assembled from it - should not change between two asks. Applied to each
     * finder's own rows rather than to the whole answer, because the order
     * between the finders is chosen - callers before importers, agents before
     * the settings that name a model, published workflows first.
     */
    private fun List<Dependant>.byName(): List<Dependant> = sortedWith(compareBy({ it.name.lowercase() }, { it.id }))

    private fun plain(kind: DependencyKind, id: Long?, name: String, workspaceId: Long?) =
        qualified(kind, id, name, workspaceId, name)

    private fun qualified(kind: DependencyKind, id: Long?, name: String, workspaceId: Long?, phrase: String) =
        Dependant(
            kind = kind,
            id = requireNotNull(id),
            name = name,
            workspaceId = workspaceId,
            workspaceName = null,
            published = false,
            phrase = phrase,
        )
}

/** The clauses a refusal is assembled from, in the order the rows came back. */
fun List<Dependant>.phrases(): List<String> = map { it.phrase }
