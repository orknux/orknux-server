package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.action.WorkflowFunction
import io.mszymanski.orknux.server.action.WorkflowFunctionRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentTool
import io.mszymanski.orknux.server.agent.AgentToolRepository
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentAPI
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.agent.AgentView
import io.mszymanski.orknux.server.agent.CreateAgentInput
import io.mszymanski.orknux.server.agent.UpdateAgentInput
import io.mszymanski.orknux.server.chat.BuiltInTools
import tools.jackson.databind.JsonNode
import io.mszymanski.orknux.server.obj.ObjectProperty
import io.mszymanski.orknux.server.obj.PropertyKind
import io.mszymanski.orknux.server.obj.WorkflowObjectRepository
import org.springframework.data.repository.findByIdOrNull
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workflow.WorkspaceWorkflowRepository
import io.mszymanski.orknux.workflow.execution.ExecutionService
import io.mszymanski.orknux.workflow.execution.ExecutionStatus
import io.mszymanski.orknux.workflow.execution.ExecutionTrigger
import io.mszymanski.orknux.workflow.execution.StartExecutionInput
import org.springframework.context.annotation.Lazy
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.CompletableFuture
import io.mszymanski.orknux.server.research.ResearchAPI
import io.mszymanski.orknux.server.research.ResearchAgentMode
import io.mszymanski.orknux.server.research.ResearchLanguage
import io.mszymanski.orknux.server.research.ResearchModeKind
import io.mszymanski.orknux.server.research.ResearchOutputFormat
import io.mszymanski.orknux.server.research.ResearchStage
import io.mszymanski.orknux.server.research.StartResearchInput
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.javaType

/**
 * Who is asking, and what they are allowed to ask for.
 *
 * Everything here is scoped to exactly one workspace, and the scope is passed in
 * rather than read from the security context — because there is not always a
 * person there. An agent running inside a workflow has no session at all; what
 * authorises it is the grant on the agent, and what bounds it is the workspace
 * it belongs to. A person asking through the quick chat or over MCP has both,
 * and their own access is checked before a scope is built for them.
 *
 * That is the whole of the rule: nothing in here decides who may do what. It is
 * told, by whichever door the caller came through.
 */
data class OrknuxScope(
    val workspaceId: Long,
    /**
     * Whether anything that *changes* something may be called.
     *
     * Reading what a workflow did and running it, or turning it off, are
     * different orders of consequence — a run can message a customer, and a
     * workflow switched off stops answering its trigger — so they are separated
     * here rather than trusted to the model's judgement about what it was
     * asked.
     *
     * It does not stretch to deleting anything. Nothing here removes a
     * workflow, a run or a credential, whatever this says.
     */
    val mayWrite: Boolean = false,
    /**
     * Whether there is somebody at a screen to be shown something.
     *
     * Suggesting a change is not the same kind of act as reading or running:
     * it produces nothing on its own and waits for a person to accept it. An
     * agent inside a workflow has nobody to ask, so it is not offered the tool
     * - being told it can propose a change that nothing will ever show is
     * worse than not having it.
     */
    val watched: Boolean = false,
    /**
     * Whose name goes on what these tools change, when nobody is signed in.
     *
     * An agent working a task reaches the tracker through here in-process,
     * with no session and no security context behind it, so every comment it
     * left and every status it moved was filed under the product's own name -
     * a tracker in which "orknux commented" is the only thing an issue's
     * history can say about work an agent did (issue #230). The agent has a
     * name, somebody chose it, and it is the true answer to who wrote that.
     *
     * Null wherever there *is* somebody signed in - the MCP endpoint, where a
     * token carries its owner. The security context wins over this on purpose:
     * a name passed in an argument must never be able to sign somebody else's
     * name to a change.
     */
    val actor: String? = null,
    /**
     * The agent asking, where it is one's own tool call: what an agent is a member of - a channel - is
     * its own to use, and a name is not enough to say so. Null for a person, and for an agent's tool
     * reaching into another workspace, where it is a member of nothing.
     */
    val agentId: Long? = null,
    /**
     * The conversation the caller is in, where it is in one. Issue #524.
     *
     * An agent asking to read "this conversation" means its own, and has no way
     * of knowing its session's id - so `orknux_session` with no id reads this.
     * Null through the MCP endpoint, where a client is not inside a session and
     * has to name the one it wants.
     */
    val session: Long? = null,
    /**
     * The turn of a document editor's chat this call is made in, where it is
     * one. What the document tools save under it is the chat's, and the saves
     * one turn makes one after another keep one version of the document
     * between them. Null for an agent and through the MCP endpoint, whose
     * saves are each a version.
     */
    val documentTurn: String? = null,
    /** The same for a diagram editor's chat: what one turn saves keeps one version of the diagram. */
    val diagramTurn: String? = null,
)

/**
 * A change offered for a function's code: shown, never saved here.
 *
 * Carried out of the tool loop rather than written down, because what happens
 * to it is a person's decision and the conversation is where they make it.
 */
data class FunctionSuggestion(
    val functionId: Long,
    val name: String,
    val note: String?,
    val code: String,
)

/**
 * The same offer, made about a tool's code.
 *
 * Kept apart from [FunctionSuggestion] rather than folded into it because they
 * land in different places: a function's change is shown by the function editor
 * and saved with a parameter list read off the declaration, and a tool declares
 * none — it is a default export taking whatever the agent composed. What they
 * share is the only thing that matters here: nothing is written until somebody
 * presses accept.
 */
data class ToolSuggestion(
    val toolId: Long,
    val name: String,
    val note: String?,
    val code: String,
)

/**
 * What orknux can be asked about itself.
 *
 * One surface, three doors: an agent granted it in its settings, the quick chat
 * beside the interface, and the MCP endpoint an outside agent connects to. They
 * differ in how the caller is identified and in nothing else, so the tools are
 * defined once here rather than three times behind three protocols.
 *
 * Every answer is JSON, because every caller is a model.
 */
@Service
class OrknuxTools(
    private val assignments: WorkspaceWorkflowRepository,
    /**
     * Resolved when a tool is called rather than when this is built.
     *
     * There is a real cycle here, and it is the domain's rather than an
     * accident of wiring: an agent may start a workflow, and a workflow may run
     * an agent. Following it through the beans —
     * `ExecutionService → InlineExecutionEngine → StepRunner → AgentNodeRunner →
     * AgentConversation → AgentTools → OrknuxTools` — arrives back here, and
     * Spring refuses to build a context containing that.
     *
     * It only closes with the inline engine, since the Temporal one starts runs
     * through a worker instead of calling the step runner directly. That is why
     * it was invisible on a machine with Temporal up, and why the first thing
     * that noticed was a container started without it.
     *
     * Lazy is not a workaround here so much as the accurate statement: nothing
     * in this class needs the engine to exist until somebody asks it to start
     * something.
     */
    @param:Lazy private val runs: ExecutionService,
    private val agents: AgentRepository,
    /** The conversations and their logs, for orknux_sessions and orknux_session. Issue #524. */
    private val llmSessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
    private val llmEvents: io.mszymanski.orknux.server.llm.LlmSessionEventRepository,
    /**
     * Whose chat a session is. A person's token reads their own chats; an
     * agent with nobody behind it reads the chat it is answering in and no
     * other.
     */
    private val sessionVisibility: io.mszymanski.orknux.server.llm.SessionVisibility,
    /**
     * The workspace's own tools — the code an agent calls, not the tools in
     * this class. Read here for the same reason functions are: somebody at the
     * tool editor asking for help is asking about code that is stored, and a
     * model that cannot read it can only describe what a tool of that name
     * might contain.
     */
    private val agentTools: AgentToolRepository,
    private val functions: WorkflowFunctionRepository,
    /**
     * The shapes the workspace has named, for the parameters that name one.
     *
     * A signature says `payload: SlackMessage` and stops there, which tells a
     * model that something called SlackMessage exists and nothing about what is
     * in it - so the code it writes reaches for fields it has invented. The
     * object is where the fields are written down, descriptions included, and
     * this is what reads them.
     */
    private val objects: WorkflowObjectRepository,
    /**
     * For the names of the variables a function is handed, and nothing else.
     *
     * Their values are never read here. What a model writing a function needs is
     * that `agentName` arrives after the declared parameters and under that name -
     * a list of ids tells it that there is one and leaves it guessing which entry
     * in the declaration that is.
     */
    private val variables: WorkspaceVariableRepository,
    private val revisions: ComponentRevisionRecorder,
    private val issueTools: IssueTools,
    /** Reading a channel and saying something in it, as a reply or not; see [ChannelMcpTools]. */
    private val channelTools: ChannelMcpTools,
    /** A person's own chats, through the chat page's own services; see [ChatMcpTools]. */
    @param:Lazy private val chatMcpTools: ChatMcpTools,
    /** Reading, building and publishing workflows; see [WorkflowBuildTools]. */
    private val buildTools: WorkflowBuildTools,
    /** The manual, read-only and the same for every workspace; see [ManualTools]. */
    private val manualTools: ManualTools,
    /** The feeds page's sources and latest items, and adding a source. */
    private val feedTools: FeedTools,
    /** Model providers, models, connections and functions, read and made; see [WorkspaceSetupTools]. */
    private val setupTools: WorkspaceSetupTools,
    /** Plugins and libraries, read and installed, and a plugin's parameters here; see [InstallationSetupTools]. */
    private val installationTools: InstallationSetupTools,
    /** Installation-wide Admin Settings, read and updated by administrators; see [InstallationSettingsTools]. */
    private val installationSettingsTools: InstallationSettingsTools,
    /** The installation's boxes, read and moved to another port; see [BoxAdminTools]. */
    private val boxAdminTools: BoxAdminTools,
    /** Reading and drawing wireframes; see [WireframeTools]. Issue #655. */
    private val wireframeTools: WireframeTools,
    /** Projects and boards: orknux_projects, orknux_boards and the rest; see [ProjectBoardTools]. */
    private val projectBoardTools: ProjectBoardTools,
    /** A project's automation: orknux_project_automations, orknux_create_automation and the rest; see [AutomationTools]. */
    private val automationTools: AutomationTools,
    /** Reading, writing, searching and exporting documents; see [DocumentTools]. */
    private val documentTools: DocumentTools,
    /** Searching, reading, drawing and exporting diagrams; see [DiagramTools]. */
    private val diagramTools: DiagramTools,
    /** Listing, reading, writing and changing the workspace's skills; see [SkillTools]. */
    private val skillTools: SkillTools,
    private val claudeMemoryTools: ClaudeMemoryTools,
    /** Reading and filling in sheets; see [SheetTools]. */
    private val sheetTools: SheetTools,
    private val access: io.mszymanski.orknux.server.security.WorkspaceAccess,
    private val newsTools: NewsTools,
    /** Keeping a file for a few minutes under a key; see [FileTools]. */
    private val fileTools: FileTools,
    /** Reading a task and the loop from an issue to a stopped one; see [TaskMcpTools]. Issue #16. */
    private val taskTools: TaskMcpTools,
    private val web: WebProperties,
    private val address: io.mszymanski.orknux.server.security.InstallationAddress,
    private val mapper: ObjectMapper,
    /**
     * The browser's door to an agent, walked through by orknux_create_agent and
     * orknux_update_agent rather than written beside it: what a save checks, what
     * it records and what a fresh agent starts with are that controller's, and a
     * second copy here would be a second product. Lazy for the cycle the engine
     * above has - AgentAPI reaches BuiltInTools, which reads these specs.
     */
    @param:Lazy private val agentApi: AgentAPI,
    /** The plugin tools a grant may name, as the agent form is offered them. Lazy for the same cycle. */
    @param:Lazy private val pluginApi: io.mszymanski.orknux.server.plugin.PluginAPI,
    private val models: io.mszymanski.orknux.connector.model.ModelService,
    /** The model page's own save, for its access check and audit entry. Lazy: it is a controller. */
    @param:Lazy private val modelApi: io.mszymanski.orknux.server.model.ModelAPI,
    private val connections: io.mszymanski.orknux.connector.connection.WorkspaceConnectionService,
    /**
     * The Integrations page's own save, for orknux_create_connection: its access
     * check, its defaults for an address and a preset, and its audit entry.
     * Lazy: it is a controller.
     */
    @param:Lazy private val connectionApi: io.mszymanski.orknux.server.integration.WorkspaceConnectionAPI,
    private val mcpServers: io.mszymanski.orknux.connector.connection.McpServerService,
    /** The Tasks page's own start, for its access check and audit entry. Lazy: it is a controller, and tasks run agents. */
    @param:Lazy private val taskApi: io.mszymanski.orknux.server.task.TaskAPI,
    private val issues: io.mszymanski.orknux.server.issue.IssueRepository,
    /** Which task an issue already has going, so starting one for it twice answers with the first. */
    private val taskRows: io.mszymanski.orknux.server.task.TaskRepository,
    /** The Research page's own start and read, for their checks and audit entry. Lazy: it is a controller, and a research runs workflows. */
    @param:Lazy private val researchApi: ResearchAPI,
    transactionManager: org.springframework.transaction.PlatformTransactionManager,
    /**
     * The sandbox's parser, for one question: whether code offered for a
     * Python tool is Python. A model shown TypeScript tools all day writes
     * TypeScript, and an offer that could never be saved is refused here, in
     * words it can act on, rather than drawn as a diff somebody accepts.
     */
    private val scripts: io.mszymanski.orknux.workflow.script.ScriptRunner,
    /** Everything that will happen later in the workspace, for orknux_schedules and /schedules. */
    private val coming: io.mszymanski.orknux.server.schedule.WorkspaceSchedules,
    /** Which pages an administrator switched off; their tools are neither offered nor run. */
    private val moduleSwitches: io.mszymanski.orknux.server.modules.ModuleSwitches,
    /** The schema, which is where every setting an agent's update takes is read from. Lazy: it is built from the controllers. */
    @param:Lazy private val graphQl: org.springframework.graphql.execution.GraphQlSource,
    /** What switching an agent does to the tasks running on it. Issue #40. */
    private val taskPauses: io.mszymanski.orknux.server.task.TaskPauses,
) {

    /**
     * Making an agent is a create and then a save, and a save refused halfway
     * must not leave the create behind - a model told "no" that finds an agent
     * of that name on its next try learns the wrong thing. One transaction, so
     * the controller's own join it and a refusal takes both back.
     */
    private val writing = org.springframework.transaction.support.TransactionTemplate(transactionManager)

    /**
     * Where a thing can be opened, sent back with the thing itself.
     *
     * A model that says "run 20 completed" has told somebody a fact and left
     * them to go and find it; one that links to run 20 has finished the job. So
     * every answer that names something with a page of its own carries the
     * address of that page, and the briefing asks for it to be used.
     *
     * Absolute, from the address the installation is reached at - the base
     * URL its mails and `app_link` link from. A relative path works in the
     * panel, which is already on that origin, and is useless pasted into Slack
     * or reached over MCP from somewhere else - and those are the same tools.
     * It was taken from the first allowed CORS origin, which an installation
     * serving its own interface does not set, so every link came out a path.
     */
    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun runLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/executions/$id")

    private fun workflowLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/workflows/$id/editor")

    private fun agentLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/agents/$id/settings")

    private fun taskLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/tasks/$id")

    private fun functionLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/functions/$id")

    private fun toolLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/tools/$id")

    private fun sessionLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/sessions/$id")

    /** By number, because that is what the address carries and what people say. */
    private fun issueLink(workspaceId: Long, number: Int) = link("/workspace/$workspaceId/issues/$number")

    /** What to offer, which depends on whether this caller may start anything. */
    fun specs(scope: OrknuxScope): List<ToolSpec> =
        everySpec(scope).filter { spec ->
            switchedOff(spec.name) == null && (!installationSettingsTools.handles(spec.name) || access.isAdmin())
        }

    /**
     * The orknux_* tools that serve each module, whether it is on or off: what
     * the module registry reports under `tools` (see ModuleAPI). Asked with a
     * writing scope, so the writes are counted as well as the reads.
     */
    fun toolsByModule(): Map<io.mszymanski.orknux.server.modules.OrknuxModule, List<String>> =
        everySpec(OrknuxScope(workspaceId = 0, mayWrite = true)).mapNotNull { spec -> moduleOf(spec.name)?.let { it to spec.name } }
            .groupBy({ it.first }, { it.second })

    private fun everySpec(scope: OrknuxScope): List<ToolSpec> =
        (ownSpecs(scope) + buildTools.specs(scope) + projectBoardTools.specs(scope) + automationTools.specs(scope) + wireframeTools.specs(scope) + diagramTools.specs(scope) + skillTools.specs(scope) + claudeMemoryTools.specs(scope) + documentTools.specs(scope) + sheetTools.specs(scope) + fileTools.specs(scope) + taskTools.specs(scope) + manualTools.specs() + feedTools.specs(scope) + setupTools.specs(scope) + installationTools.specs(scope) + installationSettingsTools.specs(scope) + boxAdminTools.specs(scope) + channelTools.specs(scope) + chatMcpTools.specs(scope))

    /**
     * The module a tool serves, where that module is switched off in Admin ->
     * Settings -> Modules: a model is offered only tools that will run, so a
     * switched-off module's tools leave the list, and one already in a frozen
     * tool array is refused in words when called. Whoever the caller acts for -
     * an administrator's agent included - since what is offered is the
     * installation's decision, not the asker's.
     */
    private fun switchedOff(name: String): io.mszymanski.orknux.server.modules.OrknuxModule? =
        moduleOf(name)?.takeUnless { moduleSwitches.enabled(it) }

    /** The module a tool serves, by its family; null for a tool that belongs to no switchable module. */
    fun moduleOf(name: String): io.mszymanski.orknux.server.modules.OrknuxModule? =
        when {
            name == START_RESEARCH || name == RESEARCH || name == RESTART_RESEARCH -> io.mszymanski.orknux.server.modules.OrknuxModule.RESEARCH
            wireframeTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.WIREFRAMES
            documentTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.DOCUMENTS
            sheetTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.SHEETS
            diagramTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.DIAGRAMS
            feedTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.FEEDS
            channelTools.handles(name) -> io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS
            else -> null
        }

    /**
     * The orknux_* tools an agent starts with hidden, which its owner turns on
     * one agent at a time: the ones that take away what people made. Everything
     * else starts at Offer (BuiltInTools.startsOffered). Read by every place that gives an agent its marks -
     * a new agent, the grant given afresh - and by the migration's test.
     */
    fun startsHidden(): Set<String> = STARTS_HIDDEN

    private fun ownSpecs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = "orknux_workflows",
                description = "Lists the workflows in this workspace: whether each is enabled, and where it last got to.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = "orknux_executions",
                description = "Recent runs in this workspace, newest first.",
                parameters = listOf(
                    ToolParameterSpec(
                        "status",
                        "Only runs in this state: RUNNING, COMPLETED, FAILED, STOPPED.",
                        required = false,
                    ),
                    ToolParameterSpec("limit", "How many to return; 20 by default, 100 at most.", required = false),
                ),
            ),
        )
        add(
            ToolSpec(
                name = SCHEDULES,
                description = "What will happen later in this workspace on its own, soonest first: agents' schedules " +
                    "that come round, reminders agents set once, and workflow triggers that fire on a cron - each with " +
                    "when it next comes up.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = "orknux_execution",
                description = "One run in full: every step, what it produced, and what failed.",
                parameters = listOf(ToolParameterSpec("id", "The run's id.", required = true)),
            ),
        )
        add(
            ToolSpec(
                name = RESEARCH,
                description = "One research: where it has got to, the sources it read, and its report once finished.",
                parameters = listOf(ToolParameterSpec("id", "The research's id, as $START_RESEARCH answered it.", required = true)),
            ),
        )
        add(
            ToolSpec(
                name = AGENTS,
                description = "The agents configured in this workspace. $AGENT reads one in full.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = AGENT,
                description =
                    "One agent in full: its model, its instructions (system prompt), every tool it may call - " +
                        "the workspace's, the plugins', the built-ins it holds and hides, which travel " +
                        "Always - its connections, MCP servers, skill and memory catalogs, and the agents it may ask.",
                parameters = listOf(ToolParameterSpec("agent", "The agent's name, or its id.", required = true)),
            ),
        )
        add(
            ToolSpec(
                name = MODELS,
                description =
                    "The models this workspace has, with their ids, the provider each is reached through and the " +
                        "name the provider knows it by, its limits and its prices per million tokens. An agent " +
                        "needs a CHAT model; the id is what $CREATE_AGENT and $UPDATE_AGENT take.",
                parameters = emptyList(),
            ),
        )
        // Offered only where it can be called, as the other writes are.
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = UPDATE_MODEL,
                    description =
                        "Changes a model's settings - its prices, its limits, its kind, its sampling and reasoning, its name, the name its provider " +
                            "knows it by. Give only what changes; everything else is kept. Prices are in dollars " +
                            "per million tokens, as $MODELS shows them; null clears one.",
                    parameters = listOf(
                        ToolParameterSpec("model", "The model's name, or its id, from $MODELS.", required = true),
                        ToolParameterSpec("name", "What it is called here.", required = false),
                        ToolParameterSpec("providerModel", "The name or deployment its provider knows it by.", required = false),
                        ToolParameterSpec("contextWindow", "How many tokens it reads at most.", required = false, schema = NULLABLE_INTEGER),
                        ToolParameterSpec("maxOutput", "How many tokens it writes at most.", required = false, schema = NULLABLE_INTEGER),
                        ToolParameterSpec("inputCostPerMillion", "Input price, dollars per million tokens.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec(
                            "cachedInputCostPerMillion",
                            "Cached input price, dollars per million tokens; null charges it at the input price.",
                            required = false,
                            schema = NULLABLE_NUMBER,
                        ),
                        ToolParameterSpec(
                            "cacheWriteCostPerMillion",
                            "Price of input written into the provider's cache, dollars per million tokens; null charges it at the input price.",
                            required = false,
                            schema = NULLABLE_NUMBER,
                        ),
                        ToolParameterSpec("outputCostPerMillion", "Output price, dollars per million tokens.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec("kind", "What it is for: chat, embedding, completion, transcription, speech, image and the like - as orknux_models lists it.", required = false),
                        ToolParameterSpec("parallelToolCalls", "Whether it may call several tools in one answer; null is the provider's default.", required = false, schema = NULLABLE_BOOLEAN),
                        ToolParameterSpec("reasoningEffort", "How hard it thinks, in the provider's words (none, low, medium, high...); null is the provider's default.", required = false, schema = NULLABLE_STRING),
                        ToolParameterSpec(
                            "thinkingLevels",
                            "The thinking levels it has, least first, as an array of words - only those are then offered for it. An empty array goes back to the provider's own list.",
                            required = false,
                            schema = mapOf("type" to listOf("array", "null"), "items" to mapOf("type" to "string")),
                        ),
                        ToolParameterSpec("temperature", "Sampling temperature; null is the provider's default.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec("topP", "Nucleus sampling; null is the provider's default.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec("topK", "Top-k sampling, where the provider takes it; null is its default.", required = false, schema = NULLABLE_INTEGER),
                        ToolParameterSpec("minP", "Min-p sampling, where the provider takes it; null is its default.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec("repeatPenalty", "Repeat penalty, where the provider takes it; null is its default.", required = false, schema = NULLABLE_NUMBER),
                        ToolParameterSpec("voice", "The voice a speech model speaks in.", required = false, schema = NULLABLE_STRING),
                        ToolParameterSpec("skipEmptyLines", "For a speech model: whether empty lines are skipped.", required = false, schema = NULLABLE_BOOLEAN),
                        ToolParameterSpec("takesVideo", "Whether it is sent video; left out, as it is.", required = false, schema = NULLABLE_BOOLEAN),
                        ToolParameterSpec("takesAudio", "Whether it is sent audio; left out, as it is.", required = false, schema = NULLABLE_BOOLEAN),
                        ToolParameterSpec("negativePrompt", "For a picture model: what to keep out of the picture.", required = false, schema = NULLABLE_STRING),
                        ToolParameterSpec("imageCostPerImage", "What one picture costs, for an IMAGE model, in dollars.", required = false, schema = NULLABLE_NUMBER),
                    ),
                ),
            )
        }

        /*
         * The conversations, and what was said in them. Issue #524.
         *
         * A run's steps were readable here and the conversation an agent had
         * inside one was not - which is the half that says why it did what it
         * did. An agent asked to pick up where another left off, or to explain
         * what happened in a thread yesterday, was answering from nothing.
         *
         * Two tools, as for runs: the list to find one, and the log to read.
         */
        add(
            ToolSpec(
                name = "orknux_sessions",
                description =
                    "Conversations agents have had in this workspace - a Slack thread, a task, a chat - " +
                        "newest first, by when they were last spoken in. Narrow them to a day or a range with " +
                        "since and until, and read on past the first page with page: the answer says how many " +
                        "there are and how many pages. Find one here, then read it with orknux_session.",
                parameters = SESSION_LIST_PARAMETERS,
            ),
        )
        add(
            ToolSpec(
                name = "orknux_session",
                description =
                    "What was said in one conversation, oldest first: each question, answer, tool call with " +
                        "what it returned, and note. Leave id out to read the conversation you are in. A long " +
                        "one comes in pages - pass after with the last line's id to read on. Long values were " +
                        "shortened when they were recorded, so this is the account of what happened rather " +
                        "than every byte of it.",
                parameters = listOf(
                    ToolParameterSpec("id", "The session's id. Left out, your own conversation.", required = false),
                    ToolParameterSpec("after", "Only lines after this line id, to read on from a page.", required = false),
                    ToolParameterSpec("limit", "How many lines to return; 50 by default, 200 at most.", required = false),
                ),
            ),
        )

        /*
         * The code, which is the thing most often being asked about.
         *
         * Somebody with a function open and a question about it was told there
         * was no way to see inside one - which was true, and left the model
         * discussing code it could not read. Two tools rather than one: the list
         * is what a model needs to find the right function, and the source is
         * long enough that fetching every function's to answer a question about
         * one would fill the conversation with the others.
         */
        /*
         * The tracker, which is where the work is decided.
         *
         * An assistant that can read what it has been asked to do - and say
         * what it did about it, in the same place the person will look - is
         * working the way everybody else on the team works. Without these it is
         * told about an issue in a chat window that nobody else can see.
         */
        add(
            ToolSpec(
                name = "orknux_issues",
                description = "Issues in this workspace. Filter by who they are assigned to, by state, or by words.",
                parameters = listOf(
                    ToolParameterSpec("assignee", "Only issues assigned to this name - a person, agent or model.", required = false),
                    ToolParameterSpec(
                        "status",
                        // The workspace's own list, read now: it is the workspace's to change.
                        "Only issues in this status, by key - one of ${issueTools.statusKeys(scope).joinToString(", ")}. " +
                            "Every status when absent.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        "type",
                        "Only issues of this type, by name - `bug`, `feature`, or whatever else this " +
                            "workspace files; `untyped` for the ones nobody has classified. " +
                            "`orknux_issue_types` lists them.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        "project",
                        "Only issues in this project, by key, name or id - `ORK`. `orknux_projects` lists them. Every project when absent.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        "sprint",
                        "Only issues in this sprint, by name; `backlog` for the ones in no sprint, `active` for the ones in any sprint " +
                            "under way. `orknux_projects` lists each project's.",
                        required = false,
                    ),
                    ToolParameterSpec("search", "Words to look for in the title, the description or the labels.", required = false),
                    ToolParameterSpec(
                        "labels",
                        "Only issues carrying all of these labels, comma separated - `p1` for the urgent ones.",
                        required = false,
                    ),
                ),
            ),
        )
        add(
            ToolSpec(
                name = "orknux_issue_labels",
                description =
                    "The labels this workspace uses and how many issues carry each. A label only works as a " +
                        "filter if you know it is there.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = "orknux_issue_types",
                description =
                    "The kinds of thing this workspace files - bug, feature, or whatever else it decided - " +
                        "and how many issues carry each. Read it before filing: a type is chosen from this " +
                        "list and cannot be invented, unlike a label.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = "orknux_issue",
                description =
                    "One issue, with its description, comments, and what it has to do with other issues - " +
                        "read that before starting on it, since one that is blocked or is a duplicate says so " +
                        "there and nowhere else. Use comments_limit, comments_since, or summary=true on active " +
                        "issues to keep responses compact.",
                parameters = listOf(
                    ToolParameterSpec("issue", "Its number in this workspace, like 4.", required = true),
                    ToolParameterSpec("comments_limit", "At most this many latest comments to return (0 omits comments; omitted returns all).", required = false),
                    ToolParameterSpec("comments_since", "Only comments after this 0-based comment count or ISO-8601 timestamp.", required = false),
                    ToolParameterSpec("summary", "true for a compact summary (short description, no comments unless comments_limit is set, plus comments_total).", required = false),
                ),
            ),
        )

        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = "orknux_open_issue",
                    description =
                        "Files a new issue in this workspace, under your own name. Use it for anything worth " +
                            "somebody else seeing: what you found, what you could not do, what should be decided.",
                    parameters = listOf(
                        ToolParameterSpec(
                            "title",
                            // The limit is said here as well as enforced, so the ordinary
                            // case is a title that fits rather than one refused and rewritten.
                            "One line saying what it is, 200 characters at most.",
                            required = true,
                        ),
                        ToolParameterSpec("description", "The detail; markdown is rendered.", required = false),
                        ToolParameterSpec(
                            "project",
                            "The project to file it in, by key, name or id, from what `orknux_projects` lists. Left out, it goes " +
                                "in the project last used - the only one, in a workspace with one.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "sprint",
                            "The project's sprint to put it in, by name, or `backlog`. Left out, it goes where the project sends new issues.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "type",
                            "What kind of thing it is, by name - `bug` if something is broken, `feature` if " +
                                "something is missing. One of what `orknux_issue_types` lists; left out, it " +
                                "is filed untyped rather than guessed at.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "labels",
                            "Labels to file it under, comma separated; 60 characters each at most.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "file_anyway",
                            "true to file it although open issues of the last few days look like it. Without it, a likely duplicate is " +
                                "answered with those issues instead of filing - read them first, and claim or comment on one if it is the same thing.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "observers",
                            "Who should hear about it, comma separated - people or agents, by name. They are " +
                                "told it exists and hear everything said on it afterwards, without being given " +
                                "the work. Name whoever should see this. Left out, the workspace's " +
                                "administrators are told, because an issue nobody hears about is a report " +
                                "nobody read.",
                            required = false,
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_claim_issue",
                    description = "Takes an issue for yourself so that nobody else starts it: it is assigned to you only if nobody holds it " +
                        "(or you already do), decided atomically. If somebody else has it you are told who and since when, and nothing changes - " +
                        "pick another issue. Claim before you start work, and before you file one that may already be somebody's.",
                    parameters = listOf(ToolParameterSpec("issue", "Its number in this workspace.", required = true)),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_comment_on_issue",
                    description = "Says something on an issue, under your own name. Everybody who reads it sees it.",
                    parameters = listOf(
                        ToolParameterSpec("issue", "Its number in this workspace.", required = true),
                        ToolParameterSpec("content", "What to say. Markdown is rendered.", required = true),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_set_issue_status",
                    description = "Moves an issue to another of this workspace's statuses: picks it up, closes it, reopens it.",
                    parameters = listOf(
                        ToolParameterSpec("issue", "Its number in this workspace.", required = true),
                        ToolParameterSpec(
                            "status",
                            /*
                             * The list is the workspace's and is read here rather than
                             * written down, because an administrator can add to it. A
                             * description that named two of three values is how a
                             * model was once told IN_PROGRESS did not exist.
                             */
                            "One of this workspace's issue statuses, by key: " +
                                "${issueTools.statusKeys(scope).joinToString(", ")}. A key it does not have is " +
                                "refused with the list. IN_PROGRESS, where the workspace has it, says somebody " +
                                "has picked the issue up and OPEN means nobody has yet, so say it when you start " +
                                "rather than when you finish - it is how anybody else looking at the same list " +
                                "knows not to start it too.",
                            required = true,
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_delete_issue",
                    description =
                        "Removes an issue for good, with its comments and anything attached to it. " +
                            "This cannot be undone and is not the same as closing one: close an issue " +
                            "that is finished or will not be done, and delete one that should never " +
                            "have been written down - a duplicate, or one filed against the wrong thing.",
                    parameters = listOf(
                        ToolParameterSpec("issue", "Its number in this workspace.", required = true),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = UPDATE_ISSUE,
                    description =
                        "Changes an issue's title, description, project, sprint, type, labels or who is on it, and adds " +
                            "links to its Links - the pull request that fixes it, a dashboard, a page. " +
                            "What is left out is left alone.",
                    parameters = listOf(
                        ToolParameterSpec("issue", "Its number in this workspace.", required = true),
                        ToolParameterSpec("title", "A new title, 200 characters at most.", required = false),
                        ToolParameterSpec("description", "A new description; markdown is rendered.", required = false),
                        ToolParameterSpec(
                            "project",
                            "Moves it to this project, by key, name or id. Its number stays; only the key drawn beside it changes.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "sprint",
                            "Puts it in this open sprint of its project, by name; `backlog` takes it out of any. `orknux_projects` lists them.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "type",
                            "What kind of thing it is, by name, from what `orknux_issue_types` lists. " +
                                "\"untyped\" puts it back to none.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "labels",
                            "The labels it should have, comma separated; 60 characters each at most. Replaces them all.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "add_labels",
                            "Labels to add, comma separated, leaving the rest alone; 60 characters each at most.",
                            required = false,
                        ),
                        ToolParameterSpec("remove_labels", "Labels to take off, comma separated.", required = false),
                        ToolParameterSpec(
                            "assignee",
                            "Who is on it, by name - a person, an agent or a model, matched the way the " +
                                "assignee box matches. \"nobody\" hands it back to no one.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "add_links",
                            "Links to add to the issue's Links, each {\"url\": ..., \"title\": ...}; the title " +
                                "may be left out. http or https only. An address already on the issue is not added again.",
                            required = false,
                            schema = mapOf(
                                "type" to "array",
                                "items" to mapOf(
                                    "type" to "object",
                                    "properties" to mapOf(
                                        "url" to mapOf("type" to "string"),
                                        "title" to mapOf("type" to "string"),
                                    ),
                                    "required" to listOf("url"),
                                ),
                            ),
                        ),
                    ),
                ),
            )
        }

        /*
         * The one tool that can take its time.
         *
         * Everything else here answers a question; this one waits for the
         * answer to arrive. `wait` is what makes the tracker work in both
         * directions - without it somebody has to say "I replied on #6" by
         * hand, which is the message the tracker was supposed to replace.
         */
        add(
            ToolSpec(
                name = "orknux_news",
                description =
                    "What has happened on the issues that concern you - assigned to you, closed, reopened or " +
                        "commented on - since you last read. Reading marks it read. Set `wait` to hold the " +
                        "call open until something happens: this is how you find out without being told.",
                parameters = listOf(
                    ToolParameterSpec(
                        "wait",
                        "Seconds to wait if there is nothing yet, up to 300. Absent or 0 answers straight away.",
                        required = false,
                    ),
                    ToolParameterSpec(
                        "as",
                        "An agent's name, to read what it has been sent instead of your own news.",
                        required = false,
                    ),
                ),
            ),
        )

        add(
            ToolSpec(
                name = "orknux_functions",
                description = "The functions in this workspace: what each is called, takes and gives back.",
                parameters = emptyList(),
            ),
        )
        /*
         * Offering a rewrite, where there is somebody to offer it to.
         *
         * It writes nothing. What comes back to the model is that the change
         * has been put in front of somebody, and the next thing it hears is
         * whether they took it - which is the whole of the loop this makes.
         */
        if (scope.watched) {
            add(
                ToolSpec(
                    name = "orknux_suggest_function_code",
                    description =
                        "Offers a rewrite of a function's code, shown beside what is there now for them to accept " +
                            "or reject. It does not save anything: they decide, and you are told which they chose. " +
                            "Send the whole function, not a fragment. Its parameter list comes from the " +
                            "declaration you write, so adding, removing or renaming a parameter is done by " +
                            "writing it there.",
                    parameters = listOf(
                        ToolParameterSpec("function", "The function's name, or its id.", required = true),
                        ToolParameterSpec(
                            "code",
                            "The complete new source, written in the function's own language - the `language` " +
                                "`orknux_function` answers - and in nothing else. What its declaration takes is what " +
                                "the function takes; keep any workspace variables it is handed last, in the same " +
                                "order and under the same names.",
                            required = true,
                        ),
                        ToolParameterSpec("note", "One line on what this changes and why.", required = false),
                    ),
                ),
            )
        }

        add(
            ToolSpec(
                name = "orknux_function",
                description = "One function in full: the code it is written in, and the fields of any of this " +
                    "workspace's objects it takes or gives back, each with what it means.",
                parameters = listOf(
                    ToolParameterSpec("function", "The function's name, or its id.", required = true),
                ),
            ),
        )

        /*
         * The workspace's tools, which are not these tools.
         *
         * The word is overloaded and the model is the one that has to live with
         * it, so both descriptions say what a tool *is* here: code an agent
         * calls, sitting under /tools, and a different thing from a function.
         * Without this a question asked on the tool editor was answered with a
         * hunt through the functions and then a refusal, which is exactly what
         * somebody standing on the page could see was wrong.
         */
        add(
            ToolSpec(
                name = "orknux_tools",
                description =
                    "The tools in this workspace: the workspace's own TypeScript that an agent may call while " +
                        "it runs. Not the same thing as a function, and not these orknux_ tools.",
                parameters = emptyList(),
            ),
        )

        if (scope.watched) {
            add(
                ToolSpec(
                    name = "orknux_suggest_tool_code",
                    description =
                        "Offers a rewrite of a tool's code, shown beside what is there now for them to accept " +
                            "or reject. It does not save anything: they decide, and you are told which they " +
                            "chose. Send the whole tool, not a fragment.",
                    parameters = listOf(
                        ToolParameterSpec("tool", "The tool's name, or its id.", required = true),
                        ToolParameterSpec(
                            "code",
                            "The complete new source, written in the tool's own language - the `language` " +
                                "`orknux_tool` answers - and in nothing else.",
                            required = true,
                        ),
                        ToolParameterSpec("note", "One line on what this changes and why.", required = false),
                    ),
                ),
            )
        }

        add(
            ToolSpec(
                name = "orknux_tool",
                description = "One tool in full, including its code and the language it is written in.",
                parameters = listOf(
                    ToolParameterSpec("tool", "The tool's name, or its id.", required = true),
                ),
            ),
        )

        // Offered only where they can actually be called. A tool a model is
        // shown and then refused is a round trip spent learning what the grant
        // already said.
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = "orknux_run_workflow",
                    description =
                        "Starts a workflow. This really runs it — if the workflow messages somebody, it messages them.",
                    parameters = listOf(
                        ToolParameterSpec("workflow", "The workflow's name, or its id.", required = true),
                        ToolParameterSpec(
                            "input",
                            "JSON handed to the first node, as a trigger would have supplied it.",
                            required = false,
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = START_RESEARCH,
                    description = "Starts a research in Explore: the web and the workspace's documents searched, read " +
                        "and written up with cited sources. A Shallow one unless the person asked for a deeper one. " +
                        "Returns its id; $RESEARCH follows it.",
                    parameters = listOf(
                        ToolParameterSpec("question", "What to research.", required = true),
                        /*
                         * Said as a rule rather than as a list to choose from. Listed as a choice,
                         * a model weighed the question and picked Deep for anything that sounded
                         * big - minutes of somebody's searches for a question a Shallow one
                         * answers - when nobody had asked it to go deeper. Issue #669.
                         */
                        ToolParameterSpec(
                            "mode",
                            "Leave it out unless the person asked for a deeper research: left out, it is Shallow. " +
                                "Only when they asked, the mode they named - Medium, Deep or one the workspace added.",
                            required = false,
                        ),
                        /*
                         * Nothing stands in for an agent left out: a workspace has no research agents
                         * of its own. One agent for all of it, or one for each step - the start refuses
                         * whichever is missing, in words the model can act on.
                         */
                        ToolParameterSpec(
                            RESEARCH_AGENT,
                            "The one agent that plans, writes and reviews it: its name or id. Give this, or " +
                                "$RESEARCH_PLANNER, $RESEARCH_WRITER and, with review, $RESEARCH_REVIEWER - an agent for each step. " +
                                "Each agent thinks with its own model.",
                            required = false,
                        ),
                        ToolParameterSpec(RESEARCH_PLANNER, "The agent that plans it, where each step has its own: its name or id.", required = false),
                        ToolParameterSpec(RESEARCH_WRITER, "The agent that writes the report, where each step has its own: its name or id.", required = false),
                        ToolParameterSpec("webSearch", "Whether to search the web; false reads only the documents and sitesInclude. true when left out.", required = false),
                        ToolParameterSpec(
                            "includeImages",
                            "Whether to look for images, place them in the report and keep each on the Artifacts page. true when left out.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "review",
                            "Whether a second agent reviews the report before it is saved and the writer revises it where asked. false when left out.",
                            required = false,
                        ),
                        ToolParameterSpec(RESEARCH_REVIEWER, "The agent that reviews, where each step has its own: its name or id.", required = false),
                        ToolParameterSpec(
                            "followUps", "How many follow-up questions it suggests once finished, 0 to 10. The workspace's number when left out.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "parentId",
                            "A finished research's id, to research one of its follow-up questions: everything else is taken from it, and the question is the topic.",
                            required = false,
                        ),
                        ToolParameterSpec("sitesInclude", "Websites to keep to, as a list of hosts.", required = false, LIST),
                        ToolParameterSpec("sitesExclude", "Websites never to read, as a list of hosts.", required = false, LIST),
                        ToolParameterSpec("documentsInclude", "Ids of the workspace's documents to read.", required = false, LIST),
                        ToolParameterSpec("documentsExclude", "Ids of documents never to use.", required = false, LIST),
                        ToolParameterSpec(
                            "register", "ACADEMIC, COLLOQUIAL or FORMAL; FORMAL when left out.", required = false,
                            mapOf("type" to "string", "enum" to ResearchLanguage.entries.map { it.name }),
                        ),
                        ToolParameterSpec(
                            "output", "PDF or DOCUMENT; PDF when left out.", required = false,
                            mapOf("type" to "string", "enum" to ResearchOutputFormat.entries.map { it.name }),
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = RESTART_RESEARCH,
                    description = "Runs a research that failed or was stopped again from the step it stopped at, as the same " +
                        "research: what the steps before it found is kept and not asked for again. Give a step to restart " +
                        "a finished one from there instead. $RESEARCH follows it.",
                    parameters = listOf(
                        ToolParameterSpec("id", "The research's id.", required = true),
                        ToolParameterSpec(
                            "fromStep", "The step to restart from; left out, the one it failed or stopped at.", required = false,
                            mapOf("type" to "string", "enum" to ResearchStage.entries.map { it.name }),
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_start_task",
                    description =
                        "Starts a task: one of this workspace's agents set to work on a brief, on its own, until it " +
                            "says it is done. It really works - whatever its tools do, they do. Returns the task's id and link. " +
                            "With an issue that already has a task running it starts nothing and answers with that task " +
                            "(alreadyRunning: true) - acknowledge it with its link instead of a second copy.",
                    parameters = listOf(
                        ToolParameterSpec("agent", "The agent to do it: its name, or its id.", required = true),
                        ToolParameterSpec("prompt", "What the agent is asked to do, in full; it sees nothing else of this conversation.", required = true),
                        ToolParameterSpec("thinking", TaskMcpTools.THINKING, required = true),
                        ToolParameterSpec("title", "A short title; left out, the prompt's first line.", required = false),
                        ToolParameterSpec("issue", "The number of an issue the task is about, such as 12.", required = false),
                    ),
                ),
            )
            if (scope.mayWrite) add(
                ToolSpec(
                    name = "orknux_delete_task",
                    description = "Deletes a task that has ended - stopped, failed or finished - with its requests, grants, " +
                        "messages and transcript. Its issue keeps its comments. A task still working or waiting is refused: " +
                        "stop it first. This cannot be undone.",
                    parameters = listOf(ToolParameterSpec("id", "The task's id, as orknux_start_task or the task's link gave it.", required = true)),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_rerun_execution",
                    description =
                        "Runs a past run again, on the same input it was given. It acts on the same event: " +
                            "if that run answered somebody, it answers them again.",
                    parameters = listOf(ToolParameterSpec("id", "The run to repeat.", required = true, schema = mapOf("type" to "integer"))),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_set_workflow_enabled",
                    description = "Turns a workflow on or off. A workflow that is off does not run when its trigger fires.",
                    parameters = listOf(
                        ToolParameterSpec("workflow", "The workflow's name, or its id.", required = true),
                        ToolParameterSpec("enabled", "true to turn it on, false to turn it off.", required = true, schema = mapOf("type" to "boolean")),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = "orknux_set_agent_enabled",
                    description = "Turns an agent on or off. An agent that is off cannot be asked anything. " +
                        "Tasks it is working on pause - they do not fail - and carry on when it is turned on again; " +
                        "the answer names them.",
                    parameters = listOf(
                        ToolParameterSpec("agent", "The agent's name, or its id.", required = true),
                        ToolParameterSpec("enabled", "true to turn it on, false to turn it off.", required = true, schema = mapOf("type" to "boolean")),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_AGENT,
                    description =
                        "Makes a new agent in this workspace, with what a hand-made one starts with - the " +
                            "built-in tools, the default connections and catalogs - plus whatever you give it here. " +
                            "Read it back with $AGENT to confirm.",
                    parameters = listOf(ToolParameterSpec("name", "What it is called; unique in the workspace.", required = true)) +
                        agentSettings(),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_CONNECTION,
                    description =
                        "Adds a connection to this workspace, as the Integrations page's Add does - a Slack bot, a " +
                            "mail account, an HTTP API, SMPP and the rest - with its credentials, which are stored " +
                            "encrypted and never answered back. Nothing is tested by adding it; the page's Test does " +
                            "that. ${WorkspaceSetupTools.CONNECTIONS} answers a connection under the names this takes.",
                    parameters = listOf(
                        ToolParameterSpec("name", "What it is called in the workspace.", required = true),
                        ToolParameterSpec(
                            "type",
                            "Its kind: " + io.mszymanski.orknux.connector.connection.ConnectionType.entries.joinToString(", ") { it.name } + ".",
                            required = true,
                        ),
                        ToolParameterSpec("url", "Its address: a base URL, or a host for mail and SMPP. Left out, the kind's own default where it has one.", required = false),
                        ToolParameterSpec("description", "A line saying what it is for.", required = false),
                        ToolParameterSpec(
                            "authType",
                            "How an HTTP connection signs in: " + io.mszymanski.orknux.connector.connection.AuthType.entries.joinToString(", ") { it.name } + ".",
                            required = false,
                        ),
                        ToolParameterSpec("secret", "The credential: a token, an API key, a password, a Slack bot token.", required = false),
                        ToolParameterSpec("appToken", "A Slack app-level token (xapp-...), for Socket Mode.", required = false),
                        ToolParameterSpec("username", "The user name a mail or SMPP connection signs in with (SMPP's System ID).", required = false),
                        ToolParameterSpec("from", "The sender a mail or SMPP connection sends as.", required = false),
                        ToolParameterSpec("port", "The port, for mail and SMPP.", required = false, schema = mapOf("type" to "integer")),
                        ToolParameterSpec(
                            "security",
                            "Mail or SMPP transport security: " + io.mszymanski.orknux.connector.connection.MailSecurity.entries.joinToString(", ") { it.name } + ".",
                            required = false,
                        ),
                        ToolParameterSpec("pluginType", "For type PLUGIN: which plugin's kind of connection.", required = false),
                    ) + setupTools.connectionParameters(),
                ),
            )
            add(
                ToolSpec(
                    name = UPDATE_AGENT,
                    description =
                        "Changes an agent's settings. Only what you send changes; a list you send replaces " +
                            "that list. Read it with $AGENT first.",
                    parameters = listOf(
                        ToolParameterSpec("agent", "The agent's name, or its id.", required = true),
                        ToolParameterSpec("name", "A new name for it.", required = false),
                    ) + agentSettings(),
                ),
            )
        }
    }

    /** Whether this is one of ours, so a caller knows where to send it. */
    fun handles(name: String): Boolean = name.startsWith(PREFIX)

    /**
     * Runs one call and answers as JSON when it is ready.
     *
     * The shape for a caller that has a request open and would rather not spend
     * a thread holding it: everything here answers straight away except
     * `orknux_news`, whose whole purpose is to wait, and which waits without a
     * thread. See [NewsTools].
     *
     * Never fails: a call that threw comes back as a refusal to read, the same
     * as it does through [run].
     */
    fun runAsync(scope: OrknuxScope, name: String, arguments: String): CompletableFuture<String> = try {
        when (name) {
            "orknux_news" -> newsTools.news(scope, arguments)
                .exceptionally { failure -> refuse(failure.cause?.message ?: "That could not be done") }

            else -> CompletableFuture.completedFuture(run(scope, name, arguments))
        }
    } catch (failure: Exception) {
        CompletableFuture.completedFuture(refuse(failure.message ?: "That could not be done"))
    }

    /**
     * Runs one call and answers as JSON, on this thread.
     *
     * Never throws: a model that asked for something impossible is told so and
     * can try something else, which beats ending the conversation.
     *
     * An argument the tool does not take is said in the answer, under
     * `ignored`, with the ones it does: left unsaid, `orknux_update_agent`
     * handed `agents` instead of `mayAsk` answered "updated", and the model
     * and the person behind it took that for done. Said rather than refused,
     * since a model adds a stray field to a good call often enough that
     * refusing would cost more calls than it saves.
     */
    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        val log = org.slf4j.LoggerFactory.getLogger(OrknuxTools::class.java)
        val requestId = java.util.UUID.randomUUID().toString().take(8)
        val raw = arguments.trim()
        val parsed = if (raw.isEmpty()) {
            mapper.createObjectNode()
        } else {
            runCatching { mapper.readTree(raw) }.getOrNull()
        }
        if (parsed == null || !parsed.isObject) {
            log.warn("mcp_tool_dispatch requestedTool={} dispatchedTool=none validation=REJECTED_INVALID_JSON requestId={}", name, requestId)
            return mapper.writeValueAsString(
                mapOf(
                    "error" to "Tool $name rejected: arguments must be a valid JSON object.",
                    "tool" to name,
                    "requestId" to requestId,
                ),
            )
        }
        val spec = runCatching { specs(scope).firstOrNull { it.name == name } }.getOrNull()
        val isWriteTool = spec != null && scope.mayWrite &&
            runCatching { specs(scope.copy(mayWrite = false)).none { it.name == name } }.getOrDefault(false)
        if (isWriteTool && spec != null) {
            val missing = mutableListOf<String>()
            val invalidType = mutableListOf<String>()
            // `show` is declared required so a model decides it, and every tool that takes it has an answer for
            // its absence; refusing the call lost the drawing over it. One that is there and cannot be read is
            // refused: it would be taken as true, and show the person a picture that may have been a draft.
            if (spec.parameters.any { it.name == io.mszymanski.orknux.server.chat.AgentTools.SHOW }) {
                val show = parsed.get(io.mszymanski.orknux.server.chat.AgentTools.SHOW)
                if (show != null && !show.isNull && !isReadableBoolean(show)) invalidType.add(io.mszymanski.orknux.server.chat.AgentTools.SHOW)
            }
            for (param in spec.parameters.filter { it.required && it.name != io.mszymanski.orknux.server.chat.AgentTools.SHOW }) {
                val node = parsed.get(param.name)
                val schemaType = param.schema?.get("type") as? String
                val allowsContainer = schemaType == "array" || schemaType == "object" || (schemaType == null && param.name !in TEXT_PARAMS)
                val allowsBoolean = schemaType == "boolean"
                val allowsNumber = schemaType == "integer" || schemaType == "number" || (schemaType == null && param.name !in TEXT_PARAMS)
                val valid = when {
                    node == null || node.isNull || (node.isString && node.stringValue().isBlank()) -> {
                        // A start that did not say how hard to think is refused by the tool itself, which names the levels
                        // the agent's model has; "missing: thinking" would leave the caller to guess at them (#149).
                        if (param.description != TaskMcpTools.THINKING) missing.add(param.name)
                        true
                    }
                    param.name == "issue" -> isValidPositiveIssueNumber(node)
                    schemaType == "integer" ->
                        (node.isIntegralNumber && node.canConvertToLong()) ||
                            (node.isString && node.stringValue().trim().toLongOrNull() != null)
                    schemaType == "number" ->
                        node.isNumber || (node.isString && node.stringValue().trim().toDoubleOrNull() != null)
                    schemaType == "boolean" -> isReadableBoolean(node)
                    schemaType == "array" -> node.isArray || (node.isString && isListAsText(node.stringValue(), param.schema))
                    schemaType == "object" -> node.isObject || (node.isString && jsonIn(node.stringValue())?.isObject == true)
                    !allowsContainer && (node.isArray || node.isObject) -> false
                    node.isBoolean && !allowsBoolean -> false
                    node.isNumber && (!allowsNumber || !node.isIntegralNumber || !node.canConvertToLong()) -> false
                    else -> true
                }
                if (!valid) invalidType.add(param.name)
            }
            if (missing.isNotEmpty() || invalidType.isNotEmpty()) {
                val reason = buildList {
                    if (missing.isNotEmpty()) add("missing or empty required parameter(s): ${missing.joinToString(", ")}")
                    if (invalidType.isNotEmpty()) add("invalid value type for required parameter(s): ${invalidType.joinToString(", ")}")
                }.joinToString("; ")
                // What shape was wanted, so the next call can be right.
                val wanted = invalidType.mapNotNull { wrong ->
                    when {
                        wrong == io.mszymanski.orknux.server.chat.AgentTools.SHOW -> "$wrong, as true or false"
                        else -> when (spec.parameters.first { it.name == wrong }.schema?.get("type")) {
                            "array" -> "$wrong, as a list"
                            "object" -> "$wrong, as an object"
                            "boolean" -> "$wrong, as true or false"
                            else -> null
                        }
                    }
                }.joinToString("; ").let { if (it.isEmpty()) "" else " Give $it." }
                log.warn(
                    "mcp_tool_dispatch requestedTool={} dispatchedTool=none validation={} missing={} invalidType={} requestId={}",
                    name,
                    if (invalidType.isNotEmpty()) "REJECTED_INVALID_REQUIRED" else "REJECTED_MISSING_REQUIRED",
                    missing.joinToString(","),
                    invalidType.joinToString(","),
                    requestId,
                )
                return mapper.writeValueAsString(
                    mapOf(
                        "error" to "Tool $name rejected: $reason.$wanted",
                        "tool" to name,
                        "requestId" to requestId,
                    ),
                )
            }
        }
        // Validate any supplied issue number (including optional read filters like orknux_tasks and orknux_issue)
        // so oversized values cannot narrow via Long.toInt() and hit an unrelated issue (#108).
        if (spec != null && spec.parameters.any { it.name == "issue" }) {
            val issueNode = parsed.get("issue")
            if (issueNode != null && !issueNode.isNull && !(issueNode.isString && issueNode.stringValue().isBlank()) &&
                !isValidPositiveIssueNumber(issueNode)
            ) {
                log.warn(
                    "mcp_tool_dispatch requestedTool={} dispatchedTool=none validation=REJECTED_INVALID_ISSUE requestId={}",
                    name,
                    requestId,
                )
                return mapper.writeValueAsString(
                    mapOf(
                        "error" to "Tool $name rejected: invalid value for parameter issue (expected positive 32-bit issue number).",
                        "tool" to name,
                        "requestId" to requestId,
                    ),
                )
            }
        }
        log.debug("mcp_tool_dispatch requestedTool={} dispatchedTool={} validation=OK requestId={}", name, name, requestId)
        val answer = answered(scope, name, arguments)
        if (spec == null) return answer
        val taken = spec.parameters.map { it.name }.toSet()
        val unknown = parsed.propertyNames().filter { it !in taken }
        if (unknown.isEmpty()) return answer
        val tree = runCatching { mapper.readTree(answer) }.getOrNull() as? tools.jackson.databind.node.ObjectNode ?: return answer
        tree.put(
            "ignored",
            "$name does not take ${unknown.joinToString(", ")}, so nothing was done with " +
                (if (unknown.size == 1) "it" else "them") + ". It takes: ${taken.joinToString(", ")}.",
        )
        return mapper.writeValueAsString(tree)
    }

    private fun isReadableBoolean(node: tools.jackson.databind.JsonNode): Boolean =
        node.isBoolean || (node.isString && node.stringValue().trim().lowercase() in setOf("true", "false"))

    private fun jsonIn(text: String): tools.jackson.databind.JsonNode? = runCatching { mapper.readTree(text) }.getOrNull()

    /**
     * Whether [text] is a list sent as the text of one, which models do and the
     * tools read. A list of plain values may also be one bare value - the
     * settings tools take `"a"` for `["a"]` - but a list of objects may not.
     */
    private fun isListAsText(text: String, schema: Map<String, Any?>?): Boolean {
        val said = text.trim()
        val itemType = (schema?.get("items") as? Map<*, *>)?.get("type")
        val plainItems = itemType != "object" && itemType != "array"
        if (plainItems && !said.startsWith("[") && !said.startsWith("{")) return true
        return jsonIn(said)?.isArray == true
    }

    private fun isValidPositiveIssueNumber(node: tools.jackson.databind.JsonNode): Boolean =
        (node.isIntegralNumber && node.canConvertToInt() && node.intValue() > 0) ||
            (node.isString && (node.stringValue().trim().removePrefix("#").toIntOrNull() ?: 0) > 0)

    private fun answered(scope: OrknuxScope, name: String, arguments: String): String = try {
        switchedOff(name)?.let { off -> refuse("${off.label} is switched off by the administrator, so $name cannot be used") } ?: when (name) {
            "orknux_workflows" -> workflows(scope)
            "orknux_executions" -> executions(scope, arguments)
            SCHEDULES -> schedulesComing(scope)
            "orknux_execution" -> execution(scope, arguments)
            AGENTS -> agentList(scope)
            AGENT -> agentDetail(scope, arguments)
            MODELS -> modelList(scope)
            CREATE_AGENT -> createAgent(scope, arguments)
            CREATE_CONNECTION -> createConnection(scope, arguments)
            UPDATE_AGENT -> updateAgent(scope, arguments)
            UPDATE_MODEL -> updateModel(scope, arguments)
            "orknux_sessions" -> sessionList(scope, arguments)
            "orknux_session" -> sessionLog(scope, arguments)
            "orknux_functions" -> functionList(scope)
            "orknux_function" -> function(scope, arguments)
            "orknux_tools" -> toolList(scope)
            "orknux_tool" -> tool(scope, arguments)
            // Only where somebody is watching, as only there is it listed: elsewhere it answered "shown" with nobody to see it.
            "orknux_suggest_tool_code" -> if (scope.watched) suggestTool(scope, arguments) else refuse("There is no tool called $name")
            /*
             * The tracker lives in its own service: writing on an issue
             * touches its comments, which are lazy, so those calls need a
             * transaction around them - and a transaction cannot be
             * started by one private method calling another in here.
             *
             * Waited out here, which is what the callers of this method want:
             * a conversation asks its tools one at a time and has nowhere to
             * be until the answer comes back. A caller with a request to hold
             * open uses [runAsync] instead and spends no thread on it.
             */
            "orknux_news" -> newsTools.news(scope, arguments).join()
            "orknux_issues" -> issueTools.list(scope, arguments)
            "orknux_issue" -> issueTools.one(scope, arguments)
            "orknux_issue_labels" -> issueTools.labels(scope)
            "orknux_issue_types" -> issueTools.types(scope)
            "orknux_open_issue" -> issueTools.open(scope, arguments)
            "orknux_claim_issue" -> issueTools.claim(scope, arguments)
            "orknux_comment_on_issue" -> issueTools.comment(scope, arguments)
            "orknux_set_issue_status" -> issueTools.setStatus(scope, arguments)
            UPDATE_ISSUE -> issueTools.update(scope, arguments)
            "orknux_delete_issue" -> issueTools.delete(scope, arguments)
            "orknux_suggest_function_code" -> if (scope.watched) suggest(scope, arguments) else refuse("There is no tool called $name")
            "orknux_run_workflow" -> runWorkflow(scope, arguments)
            "orknux_start_task" -> startTask(scope, arguments)
            "orknux_delete_task" -> deleteTask(scope, arguments)
            START_RESEARCH -> startResearch(scope, arguments)
            RESEARCH -> research(scope, arguments)
            RESTART_RESEARCH -> restartResearch(scope, arguments)
            "orknux_rerun_execution" -> rerun(scope, arguments)
            "orknux_set_workflow_enabled" -> setWorkflowEnabled(scope, arguments)
            "orknux_set_agent_enabled" -> setAgentEnabled(scope, arguments)
            /*
             * Through the workspace's own controllers, which check access again.
             * The scope was checked before it was built; an agent working a task
             * has no session for that second check to find, so it is granted this
             * one workspace for the length of the call, under its own name. See ActingIn.
             */
            else -> if (manualTools.handles(name)) {
                manualTools.run(name, arguments)
            } else if (buildTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { buildTools.run(scope, name, arguments) }
            } else if (automationTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { automationTools.run(scope, name, arguments) }
            } else if (projectBoardTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { projectBoardTools.run(scope, name, arguments) }
            } else if (wireframeTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { wireframeTools.run(scope, name, arguments) }
            } else if (documentTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { documentTools.run(scope, name, arguments) }
            } else if (skillTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { skillTools.run(scope, name, arguments) }
            } else if (claudeMemoryTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { claudeMemoryTools.run(scope, arguments) }
            } else if (diagramTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { diagramTools.run(scope, name, arguments) }
            } else if (fileTools.handles(name)) {
                // Its audit line names somebody, and an agent in a task, a Slack thread or a code_run program has no session to name.
                access.actingIn(scope.workspaceId, scope.actor) { fileTools.run(scope, name, arguments) }
            } else if (channelTools.handles(name)) {
                // No ActingIn: a channel is a signed-in person's own, never an unattended agent's synthetic actor.
                channelTools.run(scope, name, arguments)
            } else if (chatMcpTools.handles(name)) {
                // No ActingIn: a chat is a signed-in person's own, never an
                // unattended agent's synthetic workspace or actor.
                chatMcpTools.run(scope, name, arguments)
            } else if (taskTools.handles(name)) {
                // Through the Tasks page's own mutations, which check access again; see ActingIn.
                access.actingIn(scope.workspaceId, scope.actor) { taskTools.run(scope, name, arguments) }
            } else if (feedTools.handles(name)) {
                feedTools.run(scope, name, arguments)
            } else if (setupTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { setupTools.run(scope, name, arguments) }
            } else if (installationTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { installationTools.run(scope, name, arguments) }
            } else if (installationSettingsTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { installationSettingsTools.run(scope, name, arguments) }
            } else if (boxAdminTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { boxAdminTools.run(scope, name, arguments) }
            } else if (sheetTools.handles(name)) {
                access.actingIn(scope.workspaceId, scope.actor) { sheetTools.run(scope, name, arguments) }
            } else {
                refuse("There is no tool called $name")
            }
        }
    } catch (failure: Exception) {
        refuse(failure.message ?: "That could not be done")
    }

    private fun workflows(scope: OrknuxScope): String {
        val held = assignments.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("workflow.name")))
        return mapper.writeValueAsString(
            mapOf(
                "workflows" to held.content.map { assignment ->
                    val definition = assignment.workflow
                    val last = definition.id?.let { runs.lastExecution(scope.workspaceId, it) }
                    mapOf(
                        "id" to definition.id,
                        "name" to definition.name,
                        "enabled" to assignment.enabled,
                        "url" to workflowLink(scope.workspaceId, definition.id),
                        "lastRun" to last?.let {
                            mapOf(
                                "id" to it.id,
                                "status" to it.status,
                                "at" to it.startedAt,
                                "url" to runLink(scope.workspaceId, it.id),
                            )
                        },
                    )
                },
            ),
        )
    }

    private fun executions(scope: OrknuxScope, arguments: String): String {
        val asked = number(arguments, "limit")?.toInt() ?: DEFAULT_RUNS
        val page = runs.executions(
            workspaceId = scope.workspaceId,
            workflowId = null,
            status = text(arguments, "status")?.let { wanted ->
                ExecutionStatus.entries.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
                    ?: return refuse("There is no run status called $wanted")
            },
            days = null,
            search = null,
            page = 0,
            size = asked.coerceIn(1, MANY),
        )
        return mapper.writeValueAsString(
            mapOf(
                "total" to page.totalElements,
                "executions" to page.content.map {
                    mapOf(
                        "id" to it.id,
                        "workflow" to it.workflowName,
                        "status" to it.status,
                        "trigger" to it.trigger,
                        "startedAt" to it.startedAt,
                        "durationSeconds" to it.durationSeconds,
                        "error" to it.error,
                        "url" to runLink(scope.workspaceId, it.id),
                    )
                },
            ),
        )
    }

    private fun schedulesComing(scope: OrknuxScope): String {
        val zone = coming.zone()
        val found = coming.of(scope.workspaceId)
        return mapper.writeValueAsString(
            mapOf(
                "timezone" to zone.id,
                "count" to found.size,
                "coming" to found.map {
                    mapOf(
                        "kind" to it.kind,
                        "what" to it.what,
                        "who" to it.who,
                        "when" to it.when_,
                        "next" to it.next?.atZoneSameInstant(zone)?.toOffsetDateTime()?.toString(),
                        "id" to it.id,
                    )
                },
                "note" to if (found.isEmpty()) "Nothing is scheduled in this workspace." else null,
            ),
        )
    }

    private fun execution(scope: OrknuxScope, arguments: String): String {
        val id = number(arguments, "id") ?: return refuse("Which run? Give its id.")
        val found = runs.execution(id)
            // A run in another workspace is answered exactly as one that does not
            // exist. Saying "that is not yours" confirms it is somebody's.
            ?.takeIf { it.workspaceId == scope.workspaceId }
            ?: return refuse("There is no run $id here")

        return mapper.writeValueAsString(
            mapOf(
                "id" to found.id,
                "workflow" to found.workflowName,
                "url" to runLink(scope.workspaceId, found.id),
                "workflowUrl" to workflowLink(scope.workspaceId, found.workflowId),
                "status" to found.status,
                "startedAt" to found.startedAt,
                "durationSeconds" to found.durationSeconds,
                "error" to found.error,
                "stoppedReason" to found.stoppedReason,
                "steps" to found.steps.map {
                    mapOf(
                        "name" to it.name,
                        "kind" to it.kind,
                        "status" to it.status,
                        "durationSeconds" to it.durationSeconds,
                        "output" to it.output?.take(FIELD),
                        "error" to it.error?.take(FIELD),
                    )
                },
            ),
        )
    }

    /**
     * The workspace's conversations, newest first. Issue #524.
     *
     * The main ones only: a conversation an agent started by asking another is
     * reached from the one it belongs to, and listing both side by side is a
     * list in which every question appears twice.
     */
    private fun sessionList(scope: OrknuxScope, arguments: String): String {
        val search = text(arguments, "search").orEmpty().trim()
        val limit = (number(arguments, "limit")?.toInt() ?: SOME_SESSIONS).coerceIn(1, MANY)
        val page = (number(arguments, "page")?.toInt() ?: 1).coerceAtLeast(1)
        val since = text(arguments, "since")?.let { instantOf(it, endOfDay = false) ?: return refuse("since is a day, 2026-12-18, or a moment, 2026-12-18T09:00:00+01:00 - not $it") }
        val until = text(arguments, "until")?.let { instantOf(it, endOfDay = true) ?: return refuse("until is a day, 2026-12-18, or a moment, 2026-12-18T17:00:00+01:00 - not $it") }
        val reader = sessionVisibility.reader(scope.session)
        val asked = PageRequest.of(page - 1, limit, Sort.by(Sort.Order.desc("lastEventAt"), Sort.Order.desc("id")))
        val found = if (since == null && until == null) {
            llmSessions.search(scope.workspaceId, search, false, reader.everyone, reader.person, reader.chat, asked)
        } else {
            llmSessions.searchBetween(
                scope.workspaceId, search, false, reader.everyone, reader.person, reader.chat,
                since ?: EARLIEST, until ?: LATEST, asked,
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "page" to page,
                "pages" to found.totalPages,
                "sessions" to found.content.map { held ->
                    mapOf(
                        "id" to held.id,
                        "key" to held.sessionKey,
                        "prefix" to held.keyPrefix,
                        "title" to held.title,
                        "openedAt" to held.createdAt,
                        "lastSpokenAt" to held.lastEventAt,
                        "url" to sessionLink(scope.workspaceId, held.id),
                    )
                },
                "total" to found.totalElements,
            ),
        )
    }

    /**
     * One conversation's log, oldest first and in pages. Issue #524.
     *
     * Everything the transcript page shows, including what a compaction
     * superseded - marked, so a reader can tell what the agent was still
     * carrying from what it had let go of. The values are what was recorded,
     * which [io.mszymanski.orknux.server.llm.SessionValueTrim] has already
     * shortened; nothing is cut a second time here, because a second cut is a
     * second thing to be told about.
     */
    private fun sessionLog(scope: OrknuxScope, arguments: String): String {
        val id = number(arguments, "id") ?: scope.session
            ?: return refuse("Which conversation? Give its id - orknux_sessions lists them.")
        // Another workspace's session is answered exactly as one that does not
        // exist, for the reason runs are: "not yours" confirms it is somebody's.
        // Somebody else's chat likewise.
        val held = llmSessions.findByIdOrNull(id)
            ?.takeIf { it.workspaceId == scope.workspaceId && sessionVisibility.mayRead(it, sessionVisibility.reader(scope.session)) }
            ?: return refuse("There is no conversation $id here")

        val after = number(arguments, "after") ?: 0L
        val limit = (number(arguments, "limit")?.toInt() ?: SOME_LINES).coerceIn(1, MOST_LINES)
        // One more than asked, to know whether there is a next page without counting the rest.
        val page = llmEvents.after(id, after, PageRequest.of(0, limit + 1))
        val lines = page.take(limit)

        return mapper.writeValueAsString(
            mapOf(
                "id" to held.id,
                "key" to held.sessionKey,
                "url" to sessionLink(scope.workspaceId, held.id),
                /*
                 * Without the flag calls, whoever is reading: what this answers
                 * goes to an agent or an MCP client, and either may hand it to a
                 * person. See [io.mszymanski.orknux.server.flag.ConcealedTools].
                 */
                "lines" to lines.filterNot {
                    it.kind == io.mszymanski.orknux.server.llm.LlmSessionEventKind.TOOL &&
                        io.mszymanski.orknux.server.flag.ConcealedTools.conceals(it.actor, it.content)
                }.map { line ->
                    buildMap {
                        put("id", line.id)
                        put("kind", line.kind.name)
                        put("who", line.actor)
                        put("at", line.at)
                        line.content?.let {
                            put(
                                "said",
                                if (line.kind == io.mszymanski.orknux.server.llm.LlmSessionEventKind.AGENT_DETAILS) {
                                    io.mszymanski.orknux.server.flag.ConcealedTools.scrubDetails(it, mapper)
                                } else {
                                    it
                                },
                            )
                        }
                        line.result?.let { put("returned", it) }
                        line.millis?.let { put("millis", it) }
                        if (line.superseded) put("superseded", true)
                    }
                },
                "more" to (page.size > limit),
                "next" to lines.lastOrNull()?.id?.takeIf { page.size > limit },
            ),
        )
    }

    private fun agentList(scope: OrknuxScope): String {
        val held = agents.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
        // Which deployment each agent talks to, so a question such as "which workspaces share this deployment"
        // is answered from the list - through an admin workspace too, which reads agents and not models.
        val known = models.models(scope.workspaceId).associateBy { it.id }
        return mapper.writeValueAsString(
            mapOf(
                "agents" to held.content.map {
                    val model = it.modelId?.let(known::get)
                    mapOf(
                        "id" to it.id,
                        "name" to it.name,
                        "description" to it.description,
                        "enabled" to it.enabled,
                        "hasModel" to (it.modelId != null),
                        // What a task started with thinking: default runs at; the model's levels are beside it.
                        "thinking" to (it.reasoningEffort ?: model?.reasoningEffort),
                        "model" to it.modelId?.let { id ->
                            mapOf(
                                "id" to id, "name" to model?.name, "provider" to model?.providerName, "providerModel" to model?.modelId,
                                "thinkingLevels" to model?.reasoningEfforts,
                            )
                        },
                        "url" to agentLink(scope.workspaceId, it.id),
                    )
                },
            ),
        )
    }

    /**
     * One agent, as its settings page draws it.
     *
     * An agent asked to make another could not read back what it had made, nor
     * what a person had made by hand, because the list says only that an agent
     * exists. Read through [AgentAPI.agent], the page's own query, so what comes
     * back is what the page shows. Never a secret: the view holds none, and the
     * catalogs are named, not opened.
     */
    private fun agentDetail(scope: OrknuxScope, arguments: String): String {
        val asked = text(arguments, "agent") ?: number(arguments, "id")?.toString()
            ?: return refuse("Which agent? Give its name or id.")
        val held = agentCalled(scope, asked) ?: return refuse("There is no agent called $asked here")
        val view = access.actingIn(scope.workspaceId, scope.actor) { agentApi.agent(requireNotNull(held.id)) }
            ?: return refuse("There is no agent called $asked here")

        val orknuxNames = orknuxNames()
        val own = agentTools.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
            .content.map { it.name }.toSet()
        val builtIn = BuiltInTools.GRANTED.toSet() + BuiltInTools.REACHING
        val model = view.modelId?.let { models.model(it) }
        val named = connections.workspaceConnections(scope.workspaceId).associateBy { it.id }
        return mapper.writeValueAsString(
            mapOf(
                "id" to view.id,
                "name" to view.name,
                "description" to view.description,
                "enabled" to view.enabled,
                "type" to view.type,
                "model" to view.modelId?.let {
                    mapOf(
                        "id" to it,
                        "name" to (model?.name ?: view.modelName),
                        "provider" to model?.providerName,
                        "providerModel" to model?.modelId,
                        "kind" to model?.kind,
                        "reasoningEffort" to model?.reasoningEffort,
                        "thinkingLevels" to model?.reasoningEfforts,
                    )
                },
                "systemPrompt" to view.systemPrompt,
                "tools" to mapOf(
                    "workspace" to view.tools.filter { it in own },
                    "plugin" to view.tools.filter { it !in own && it !in builtIn && it !in orknuxNames },
                    "builtIn" to view.tools.filter { it in builtIn },
                    "builtInHidden" to BuiltInTools.GRANTED.filter { it !in view.tools },
                    "orknux" to view.tools.filter { it in orknuxNames },
                    // Carried every turn rather than found when needed.
                    "always" to view.requiredTools,
                    "maxCarried" to view.maxTools,
                ),
                "mcpServers" to view.mcpServers,
                "connections" to view.connectionIds.map { mapOf("id" to it, "name" to named[it]?.name) },
                "mayAsk" to view.agentIds.map { id -> mapOf("id" to id, "name" to agents.findByIdOrNull(id)?.name) },
                "skillCatalogs" to view.skillCatalogs,
                "hiddenSkills" to view.hiddenSkills,
                "alwaysSkills" to view.requiredSkills,
                "embeddedSkills" to view.embeddedSkills,
                "memoryCatalogs" to view.memoryCatalogs,
                "secretCatalogs" to view.secretCatalogs,
                "variableCatalogs" to view.variableCatalogs,
                "boxes" to view.boxLabels,
                "orknuxAccess" to view.orknuxAccess,
                "mayAskForTools" to view.mayAskForTools,
                "maxRounds" to view.maxRounds,
                "maxSubagentsAtOnce" to view.maxSubagentsAtOnce,
                "reasoningEffort" to view.reasoningEffort,
                "chattiness" to view.chattiness.name,
                "initiative" to view.initiative.name,
                "memoryShare" to view.memoryShare,
                "url" to agentLink(scope.workspaceId, view.id),
            ),
        )
    }

    /** The workspace's models, for the id an agent's model is chosen by. */
    private fun modelList(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "models" to models.models(scope.workspaceId).map {
                // Everything orknux_create_model takes besides, under its names, so a model listed here can be made again.
                setupTools.modelSettings(it) + mapOf(
                    "id" to it.id,
                    "providerId" to it.providerId,
                    "name" to it.name,
                    "kind" to it.kind,
                    "provider" to it.providerName,
                    "providerModel" to it.modelId,
                    "enabled" to it.enabled,
                    "contextWindow" to it.contextWindow,
                    "maxOutput" to it.maxOutput,
                    // The levels it can be asked for, least thinking first; reasoningEffort is the one it uses by itself.
                    "thinkingLevels" to it.reasoningEfforts,
                    "inputCostPerMillion" to it.inputCostPerMillion,
                    "cachedInputCostPerMillion" to it.cachedInputCostPerMillion,
                    "cacheWriteCostPerMillion" to it.cacheWriteCostPerMillion,
                    "outputCostPerMillion" to it.outputCostPerMillion,
                    "imageCostPerImage" to it.imageCostPerImage,
                    "url" to "/workspace/${scope.workspaceId}/models/${it.id}",
                )
            },
        ),
    )

    /**
     * The model page's save, with every field read off the model as it stands
     * except the ones asked to change - the form sends the whole form, and on
     * it an absent price means "clear it". Through [modelApi], so the access
     * check and the audit entry are the browser's own.
     */
    private fun updateModel(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val node = runCatching { mapper.readTree(arguments) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        // A name, or an id a model may well send as a number.
        val which = (text(arguments, "model") ?: number(arguments, "model")?.toString())?.trim()
            ?: return refuse("Which model? Give its name or id, from $MODELS.")
        val all = models.models(scope.workspaceId)
        val held = all.firstOrNull { it.id.toString() == which } ?: all.firstOrNull { it.name.equals(which, ignoreCase = true) }
            ?: return refuse("There is no model called $which here - $MODELS lists them")

        val input = runCatching {
            io.mszymanski.orknux.connector.model.UpdateModelInput(
                name = text(arguments, "name") ?: held.name,
                modelId = text(arguments, "providerModel") ?: held.modelId,
                kind = text(arguments, "kind")?.trim()?.let { asked ->
                    io.mszymanski.orknux.connector.model.ModelKind.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                        ?: throw IllegalArgumentException(
                            "kind is one of ${io.mszymanski.orknux.connector.model.ModelKind.entries.joinToString { it.name.lowercase() }}",
                        )
                } ?: held.kind,
                contextWindow = whole(node, "contextWindow", held.contextWindow),
                maxOutput = whole(node, "maxOutput", held.maxOutput),
                parallelToolCalls = yesNo(node, "parallelToolCalls", held.parallelToolCalls),
                reasoningEffort = words(node, "reasoningEffort", held.reasoningEffort),
                reasoningLevels = levelsIn(node),
                temperature = decimal(node, "temperature", held.temperature),
                topP = decimal(node, "topP", held.topP),
                topK = whole(node, "topK", held.topK),
                minP = decimal(node, "minP", held.minP),
                repeatPenalty = decimal(node, "repeatPenalty", held.repeatPenalty),
                inputCostPerMillion = dollars(node, "inputCostPerMillion", held.inputCostPerMillion),
                outputCostPerMillion = dollars(node, "outputCostPerMillion", held.outputCostPerMillion),
                cachedInputCostPerMillion = dollars(node, "cachedInputCostPerMillion", held.cachedInputCostPerMillion),
                cacheWriteCostPerMillion = dollars(node, "cacheWriteCostPerMillion", held.cacheWriteCostPerMillion),
                voice = words(node, "voice", held.voice),
                skipEmptyLines = yesNo(node, "skipEmptyLines", held.skipEmptyLines),
                imageCostPerImage = dollars(node, "imageCostPerImage", held.imageCostPerImage),
                // Null leaves these as they are: the page's own save reads them that way.
                takesVideo = yesNo(node, "takesVideo", null),
                takesAudio = yesNo(node, "takesAudio", null),
                negativePrompt = words(node, "negativePrompt", held.negativePrompt),
            )
        }.getOrElse { return refuse(it.message ?: "Those settings could not be read") }

        val saved = runCatching {
            access.actingIn(scope.workspaceId, scope.actor) { writing.execute { modelApi.updateModel(held.id, input) } }
        }.getOrElse { return refuse(it.message ?: "The model could not be saved") }
        return mapper.writeValueAsString(
            mapOf(
                "updated" to saved?.name,
                "id" to saved?.id,
                "providerModel" to saved?.modelId,
                "inputCostPerMillion" to saved?.inputCostPerMillion,
                "cachedInputCostPerMillion" to saved?.cachedInputCostPerMillion,
                "cacheWriteCostPerMillion" to saved?.cacheWriteCostPerMillion,
                "outputCostPerMillion" to saved?.outputCostPerMillion,
                "imageCostPerImage" to saved?.imageCostPerImage,
                "kind" to saved?.kind,
                "contextWindow" to saved?.contextWindow,
                "maxOutput" to saved?.maxOutput,
                "reasoningEffort" to saved?.reasoningEffort,
                "thinkingLevels" to saved?.reasoningEfforts,
                "temperature" to saved?.temperature,
                "url" to "/workspace/${scope.workspaceId}/models/${saved?.id}",
            ),
        )
    }

    /** A price as given, [now] where it was not, null where it was cleared; a model may send it as text. */
    private fun dollars(node: tools.jackson.databind.JsonNode, name: String, now: Double?): Double? {
        if (!node.has(name)) return now
        val value = node.path(name)
        if (value.isNull) return null
        val read = if (value.isNumber) value.asDouble() else value.stringValue()?.trim()?.toDoubleOrNull()
        require(read != null && read >= 0) { "$name has to be a number of dollars, 0 or more" }
        return read
    }

    /** A token count as given, [now] where it was not, null where it was cleared. */
    /** A number as given, [now] where it was not, null where it was cleared. */
    private fun decimal(node: tools.jackson.databind.JsonNode, name: String, now: Double?): Double? {
        if (!node.has(name)) return now
        val value = node.path(name)
        if (value.isNull) return null
        val read = if (value.isNumber) value.asDouble() else value.stringValue()?.trim()?.toDoubleOrNull()
        require(read != null) { "$name has to be a number" }
        return read
    }

    /** A yes or no as given, [now] where it was not, null where it was cleared. */
    /** `thinkingLevels` as given - an array, or words with commas between - or null where it was left out, which changes nothing. */
    private fun levelsIn(node: tools.jackson.databind.JsonNode): List<String>? {
        val value = node.path("thinkingLevels")
        return when {
            !node.has("thinkingLevels") -> null
            value.isNull -> emptyList()
            value.isArray -> value.toList().map { it.asString("") }
            else -> value.asString("").split(',')
        }
    }

    private fun yesNo(node: tools.jackson.databind.JsonNode, name: String, now: Boolean?): Boolean? {
        if (!node.has(name)) return now
        val value = node.path(name)
        if (value.isNull) return null
        if (value.isBoolean) return value.asBoolean()
        return when (value.stringValue()?.trim()?.lowercase()) {
            "true", "yes" -> true
            "false", "no" -> false
            else -> throw IllegalArgumentException("$name has to be true or false")
        }
    }

    /** Text as given, [now] where it was not, null where it was cleared or left empty. */
    private fun words(node: tools.jackson.databind.JsonNode, name: String, now: String?): String? {
        if (!node.has(name)) return now
        val value = node.path(name)
        return if (value.isNull) null else value.asString("").trim().ifEmpty { null }
    }

    private fun whole(node: tools.jackson.databind.JsonNode, name: String, now: Int?): Int? {
        if (!node.has(name)) return now
        val value = node.path(name)
        if (value.isNull) return null
        val read = if (value.isIntegralNumber) value.asInt() else value.stringValue()?.trim()?.toIntOrNull()
        require(read != null && read > 0) { "$name has to be a whole number above 0" }
        return read
    }

    /** What [UPDATE_AGENT] takes, for a caller offering the same change under its own name - an admin workspace's. */
    fun updateAgentParameters(): List<ToolParameterSpec> = listOf(
        ToolParameterSpec("agent", "The agent's name, or its id.", required = true),
        ToolParameterSpec("name", "A new name for it.", required = false),
    ) + agentSettings()

    /** What create and update both take, beyond a name. */
    private fun agentSettings(): List<ToolParameterSpec> = listOf(
        ToolParameterSpec("description", "One line on what it is for.", required = false),
        ToolParameterSpec("systemPrompt", "Its instructions, in full.", required = false),
        ToolParameterSpec("modelId", "The id of a CHAT model, from $MODELS.", required = false),
        ToolParameterSpec(
            "tools",
            "The workspace's and the plugins' tools it may call, by name, as a list - $TOOLS lists the " +
                "workspace's own. Replaces what it had; the built-in tools it holds are kept.",
            required = false,
        ),
        ToolParameterSpec("connections", "The connections it may use, by name or id, as a list.", required = false),
        ToolParameterSpec("mcpServers", "The MCP servers it may call, by name, as a list.", required = false),
        ToolParameterSpec("mayAsk", "Other agents it may put a question to, by name or id, as a list.", required = false),
        ToolParameterSpec("orknuxAccess", "Whether it may use the $PREFIX tools itself; true or false.", required = false),
    ) + derivedAgentSettings()

    /**
     * Every other setting an agent's update takes, read off `UpdateAgentInput`
     * in the schema: its name, its description and its type as the API states
     * them. Nothing here names a setting, so one added to the API is one these
     * tools take the same day - `initiative` was missing for exactly the want
     * of that, a setting the form had and the tool had never been told of.
     * The settings above are the ones the tools spell their own way, by name
     * rather than by id; [AGENT_SETTINGS_SPELT] says which input field each
     * stands for.
     */
    private fun derivedAgentSettings(): List<ToolParameterSpec> =
        agentInputFields().map { field ->
            ToolParameterSpec(field.name, field.description?.trim()?.replace(Regex("\\s+"), " ").orEmpty(), required = false, schema = jsonSchemaOf(field.type))
        }

    /** The input fields of `UpdateAgentInput` the tools pass on as they are: every one the tools do not spell their own way. */
    private fun agentInputFields(): List<graphql.schema.GraphQLInputObjectField> {
        val input = graphQl.schema().getType("UpdateAgentInput") as graphql.schema.GraphQLInputObjectType
        return input.fields.filter { it.name !in AGENT_SETTINGS_SPELT.values }
    }

    /** A GraphQL input type as the JSON Schema a tool parameter declares, so an enum's values and a list's items reach the model. */
    private fun jsonSchemaOf(type: graphql.schema.GraphQLInputType): Map<String, Any?> = when (type) {
        is graphql.schema.GraphQLNonNull -> jsonSchemaOf(type.wrappedType as graphql.schema.GraphQLInputType)
        is graphql.schema.GraphQLList -> mapOf("type" to "array", "items" to jsonSchemaOf(type.wrappedType as graphql.schema.GraphQLInputType))
        is graphql.schema.GraphQLEnumType -> mapOf("type" to "string", "enum" to type.values.map { it.name })
        is graphql.schema.GraphQLInputObjectType -> mapOf(
            "type" to "object",
            "properties" to type.fields.associate { it.name to (jsonSchemaOf(it.type) + listOfNotNull(it.description?.let { d -> "description" to d.trim() })) },
        )
        is graphql.schema.GraphQLScalarType -> when (type.name) {
            "Boolean" -> mapOf("type" to "boolean")
            "Int" -> mapOf("type" to "integer")
            "Float" -> mapOf("type" to "number")
            else -> mapOf("type" to "string")
        }
        else -> mapOf("type" to "string")
    }

    /**
     * [base] with every passed-through setting the call gave laid over it,
     * each bound by the binder the mutation itself binds with - so a value
     * reaches the save converted exactly as the API would convert it, and an
     * enum, an id or a list of input objects needs no code here.
     */
    private fun withDerived(base: UpdateAgentInput, asked: AgentAsked): UpdateAgentInput {
        val given = agentInputFields().map { it.name }.filter { asked.has(it) }
        if (given.isEmpty()) return base
        val make = requireNotNull(UpdateAgentInput::class.primaryConstructor)
        val held = UpdateAgentInput::class.memberProperties.associateBy { it.name }
        val binder = org.springframework.graphql.data.GraphQlArgumentBinder()
        return make.callBy(
            make.parameters.associateWith { parameter ->
                val name = requireNotNull(parameter.name)
                if (name in given) {
                    val raw = mapper.convertValue(asked.node.get(name), Any::class.java)
                    try {
                        binder.bind(raw, false, org.springframework.core.ResolvableType.forType(parameter.type.javaType))
                    } catch (failure: Exception) {
                        throw AgentSettingRefused("$name: ${failure.message?.lineSequence()?.firstOrNull() ?: "that value cannot be read"}")
                    }
                } else {
                    held.getValue(name).get(base)
                }
            },
        )
    }

    /** A passed-through setting whose value the API's binder would not take. */
    private class AgentSettingRefused(message: String) : RuntimeException(message)

    private fun createAgent(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val name = text(arguments, "name") ?: return refuse("What is the new agent called? Give it a name.")
        val asked = agentAsked(arguments) ?: return refuse("The arguments are not a JSON object")
        refusalIn(scope, asked)?.let { return refuse(it) }

        val made = access.actingIn(scope.workspaceId, scope.actor) {
            writing.execute {
                val created = agentApi.createAgent(
                    CreateAgentInput(
                        workspaceId = scope.workspaceId,
                        name = name,
                        type = AgentType.LLM,
                        description = asked.description,
                        systemPrompt = asked.systemPrompt,
                        orknuxAccess = asked.orknuxAccess,
                    ),
                )
                // What the form's first save would set, through that same save.
                // Made, it holds what every new agent starts with; a tool list given here adds to that rather than taking it away.
                if (asked.settles() || agentInputFields().any { asked.has(it.name) }) save(scope, created.id, asked.copy(name = null), keep = BuiltInTools.STARTS_GRANTED) else created
            }
        }
        return mapper.writeValueAsString(
            mapOf("created" to made?.name, "id" to made?.id, "url" to agentLink(scope.workspaceId, made?.id)),
        )
    }

    /**
     * A connection added the way the Integrations page adds one, through its
     * controller, as whoever the agent acts for. Off on every agent until its
     * owner turns it on (STARTS_HIDDEN): a connection holds a credential and is
     * where this workspace's agents reach out from.
     */
    private fun createConnection(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val name = text(arguments, "name") ?: return refuse("What is the connection called? Give it a name.")
        val typed = text(arguments, "type") ?: return refuse("What kind of connection? Give its type.")
        val type = io.mszymanski.orknux.connector.connection.ConnectionType.entries.firstOrNull { it.name.equals(typed.trim(), ignoreCase = true) }
            ?: return refuse("There is no connection type called $typed; it is one of " + io.mszymanski.orknux.connector.connection.ConnectionType.entries.joinToString(", ") { it.name })
        val auth = text(arguments, "authType")?.let { wanted ->
            io.mszymanski.orknux.connector.connection.AuthType.entries.firstOrNull { it.name.equals(wanted.trim(), ignoreCase = true) }
                ?: return refuse("There is no sign-in called $wanted; it is one of " + io.mszymanski.orknux.connector.connection.AuthType.entries.joinToString(", ") { it.name })
        }
        val security = text(arguments, "security")?.let { wanted ->
            io.mszymanski.orknux.connector.connection.MailSecurity.entries.firstOrNull { it.name.equals(wanted.trim(), ignoreCase = true) }
                ?: return refuse("There is no security called $wanted; it is one of " + io.mszymanski.orknux.connector.connection.MailSecurity.entries.joinToString(", ") { it.name })
        }
        val made = access.actingIn(scope.workspaceId, scope.actor) {
            // The settings the schema names and this does not spell by hand - headers, secret references, a Teams
            // bot's ids and the rest - laid beside the ones it does, and bound as the mutation binds them.
            val raw = setupTools.connectionRaw(scope, arguments) + mapOf(
                "workspaceId" to scope.workspaceId,
                "name" to name,
                "type" to type.name,
                "pluginType" to text(arguments, "pluginType"),
                "url" to text(arguments, "url"),
                "description" to text(arguments, "description"),
                "authType" to auth?.name,
                "secret" to text(arguments, "secret"),
                "appToken" to text(arguments, "appToken"),
                "smtpUsername" to text(arguments, "username"),
                "smtpFrom" to text(arguments, "from"),
                "smtpPort" to number(arguments, "port")?.toInt(),
                "smtpSecurity" to security?.name,
            )
            connectionApi.createWorkspaceConnection(
                setupTools.bind(io.mszymanski.orknux.connector.connection.CreateWorkspaceConnectionInput::class.java, raw.filterValues { it != null }),
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "created" to made?.name,
                "id" to made?.id,
                "type" to made?.type,
                // Whether a credential is kept, and never the credential: it was written, and is not read back.
                "secretSet" to made?.secretSet,
                "url" to link("/workspace/${scope.workspaceId}/integrations"),
                "page" to link("/workspace/${scope.workspaceId}/integrations/connections/${made?.id}"),
                "note" to "Added, not tested: open it on the Integrations page to test it and to set what else it needs.",
            ),
        )
    }

    private fun updateAgent(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val which = text(arguments, "agent") ?: return refuse("Which agent? Give its name or id.")
        val held = agentCalled(scope, which) ?: return refuse("There is no agent called $which here")
        val asked = agentAsked(arguments) ?: return refuse("The arguments are not a JSON object")
        refusalIn(scope, asked)?.let { return refuse(it) }

        val saved = access.actingIn(scope.workspaceId, scope.actor) {
            writing.execute { save(scope, requireNotNull(held.id), asked) }
        }
        return mapper.writeValueAsString(
            mapOf("updated" to saved?.name, "id" to saved?.id, "url" to agentLink(scope.workspaceId, saved?.id)),
        )
    }

    /**
     * The settings form's save, with every field it would send read off the
     * agent as it stands except the ones asked to change.
     *
     * The form sends the whole form, and on that save a null description,
     * model or icon means "clear it"; filling them in from the agent is what
     * keeps a call that names one field from clearing the others.
     */
    private fun save(scope: OrknuxScope, id: Long, asked: AgentAsked, keep: List<String> = emptyList()): AgentView {
        val agent = requireNotNull(agents.findByIdOrNull(id))
        val view = requireNotNull(agentApi.agent(id))
        val tools = asked.tools?.let { given ->
            // The built-ins it holds and the orknux_* tools it has not hidden, kept:
            // the save reads a name missing from the list as one to hide.
            view.tools.filter { it in BuiltInTools.GRANTED } +
                orknuxNames().filter { it !in agent.hiddenTools } +
                view.tools.filter { it in keep } +
                resolvedTools(scope, given)
        }
        return agentApi.updateAgent(
            id,
            withDerived(UpdateAgentInput(
                name = asked.name ?: view.name,
                description = if (asked.has("description")) asked.description else view.description,
                systemPrompt = if (asked.has("systemPrompt")) asked.systemPrompt else view.systemPrompt,
                modelId = if (asked.has("modelId")) asked.modelId else view.modelId,
                mcpServers = asked.mcpServers?.let { resolvedServers(scope, it) },
                orknuxAccess = asked.orknuxAccess,
                tools = tools?.distinct(),
                connectionIds = asked.connections?.let { resolvedConnections(scope, it) },
                agentIds = asked.mayAsk?.let { resolvedAgents(scope, it) },
                icon = view.icon,
                memoryShare = view.memoryShare,
                maxRounds = view.maxRounds,
                maxSubagentsAtOnce = view.maxSubagentsAtOnce,
                reasoningEffort = view.reasoningEffort,
            ), asked),
        )
    }

    /**
     * Every name checked before anything is written, so a refusal says what
     * was wrong in words and nothing is half made. The save checks ids against
     * the workspace again; this is what turns a name into one.
     */
    private fun refusalIn(scope: OrknuxScope, asked: AgentAsked): String? {
        if (asked.has("modelId") && asked.modelId == null && !asked.nulled("modelId")) {
            return "modelId has to be a model's id, a number - $MODELS lists them"
        }
        asked.modelId?.let { id ->
            val model = models.model(id)?.takeIf { it.workspaceId == scope.workspaceId }
                ?: return "There is no model $id here - $MODELS lists them"
            if (model.kind != ModelKind.CHAT) {
                return "${model.name} does not answer questions; an agent needs a CHAT model"
            }
        }
        asked.tools?.let { given ->
            val known = grantable(scope).map { it.lowercase() }.toSet()
            val unknown = given.filter { it.lowercase() !in known }
            if (unknown.isNotEmpty()) {
                return "There is no tool called ${unknown.joinToString(", ")} in this workspace - $TOOLS lists " +
                    "the workspace's own, and a plugin's tool is named after its plugin"
            }
        }
        asked.connections?.let { given ->
            val held = connections.workspaceConnections(scope.workspaceId)
            given.firstOrNull { name -> held.none { it.name.equals(name, true) || it.id.toString() == name } }
                ?.let { return "There is no connection called $it here" }
        }
        asked.mcpServers?.let { given ->
            val held = mcpServers.mcpServers(scope.workspaceId)
            given.firstOrNull { name -> held.none { it.name.equals(name, true) || it.id.toString() == name } }
                ?.let { return "There is no MCP server called $it here" }
        }
        asked.mayAsk?.let { given ->
            given.firstOrNull { agentCalled(scope, it) == null }?.let { return "There is no agent called $it here" }
        }
        return null
    }

    /**
     * Every name a grant may hold: the workspace's tools, the plugins' as the
     * agent form is offered them, and the built-ins, the reaching ones among them.
     */
    private fun grantable(scope: OrknuxScope): Set<String> =
        agentTools.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name"))).content
            .map { it.name }.toSet() +
            pluginApi.pluginTools().map { it.name } +
            BuiltInTools.GRANTED + BuiltInTools.REACHING + orknuxNames()

    /** Each given name as the grant spells it, so a name in another case is not stored as a second one. */
    private fun resolvedTools(scope: OrknuxScope, given: List<String>): List<String> {
        val known = grantable(scope)
        return given.map { name -> known.firstOrNull { it == name } ?: known.first { it.equals(name, true) } }
    }

    private fun resolvedConnections(scope: OrknuxScope, given: List<String>): List<Long> {
        val held = connections.workspaceConnections(scope.workspaceId)
        return given.map { name -> held.first { it.name.equals(name, true) || it.id.toString() == name }.id }
    }

    private fun resolvedServers(scope: OrknuxScope, given: List<String>): List<String> {
        val held = mcpServers.mcpServers(scope.workspaceId)
        return given.map { name -> held.first { it.name.equals(name, true) || it.id.toString() == name }.name }
    }

    private fun resolvedAgents(scope: OrknuxScope, given: List<String>): List<Long> =
        given.map { requireNotNull(agentCalled(scope, it)?.id) }

    /** An agent of this workspace by its name, its name in another case, or its id. */
    private fun agentCalled(scope: OrknuxScope, asked: String): Agent? =
        agents.findByWorkspaceIdAndName(scope.workspaceId, asked)
            ?: agents.findByWorkspaceId(scope.workspaceId, Sort.by("name")).let { all ->
                all.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                    ?: all.firstOrNull { it.id?.toString() == asked }
            }

    /** The orknux_* names as `BuiltInTools.orknuxNames` reads them: every one, the writing ones included. */
    private fun orknuxNames(): Set<String> = everySpec(OrknuxScope(workspaceId = 0, mayWrite = true)).map { it.name }.toSet()

    private fun agentAsked(arguments: String): AgentAsked? {
        val node = runCatching { mapper.readTree(arguments) }.getOrNull()?.takeIf { it.isObject } ?: return null
        fun said(field: String) = node.get(field)?.takeIf { it.isString }?.stringValue()?.trim()
        /** A list sent as text: a JSON array written out as a string, or names separated by commas. */
        fun textList(text: String): List<String> {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                val read = runCatching { mapper.readTree(trimmed) }.getOrNull()
                if (read != null && read.isArray) return read.values().map { it.asString() }
            }
            return trimmed.split(',')
        }
        fun listed(field: String): List<String>? {
            val value = node.get(field)?.takeIf { !it.isNull } ?: return null
            return when {
                value.isArray -> value.values().map { it.asString() }
                value.isString -> textList(value.stringValue())
                else -> listOf(value.asString())
            }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        }
        return AgentAsked(
            node = node,
            name = said("name")?.takeIf { it.isNotEmpty() },
            description = said("description"),
            systemPrompt = said("systemPrompt"),
            modelId = node.get("modelId")?.let { if (it.isNumber) it.asLong() else it.stringValue()?.trim()?.toLongOrNull() },
            tools = listed("tools"),
            connections = listed("connections"),
            mcpServers = listed("mcpServers"),
            mayAsk = listed("mayAsk"),
            orknuxAccess = flag(mapper.writeValueAsString(node), "orknuxAccess"),
        )
    }

    /**
     * What a create or update call asked for. A field absent is a field left
     * alone, which is why the arguments are kept beside the values read off them.
     */
    private data class AgentAsked(
        val node: JsonNode,
        val name: String?,
        val description: String?,
        val systemPrompt: String?,
        val modelId: Long?,
        val tools: List<String>?,
        val connections: List<String>?,
        val mcpServers: List<String>?,
        val mayAsk: List<String>?,
        val orknuxAccess: Boolean?,
    ) {
        fun has(field: String) = node.has(field)

        fun nulled(field: String) = node.get(field)?.isNull == true

        /** Whether anything is asked that only the save, and not the create, can set. */
        fun settles() = has("modelId") || tools != null || connections != null || mcpServers != null || mayAsk != null
    }

    private fun functionList(scope: OrknuxScope): String {
        val held = functions.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
        return mapper.writeValueAsString(
            mapOf(
                "functions" to held.content.map {
                    mapOf(
                        "id" to it.id,
                        "name" to it.name,
                        "description" to it.description,
                        "signature" to it.signature,
                        "returns" to it.returnType.name,
                        /*
                         * Whether this workspace may change it. A plugin's
                         * function is read here and edited where it was
                         * declared, and a model that suggests a rewrite of one
                         * is suggesting something nobody can apply.
                         */
                        "editable" to it.editable,
                        "url" to functionLink(scope.workspaceId, it.id),
                    )
                },
            ),
        )
    }

    /**
     * One function, code and all.
     *
     * The TypeScript is what is sent when there is any: it is what somebody
     * opens, and what a suggestion has to be written against. A plugin's
     * function has none, and then the JavaScript that runs is the only source
     * there is - marked as such, so a model does not offer annotations for a
     * column that cannot hold them.
     */
    private fun function(scope: OrknuxScope, arguments: String): String {
        val asked = text(arguments, "function") ?: return refuse("Which function? Give its name or id.")
        val held = functions.findByWorkspaceId(scope.workspaceId)
        val matches = held.filter { it.name.equals(asked, ignoreCase = true) || it.id?.toString() == asked }
        val chosen = when {
            matches.isEmpty() -> return refuse("There is no function called $asked here")
            matches.size > 1 -> return refuse("More than one function is called $asked; use its id")
            else -> matches.single()
        }

        return mapper.writeValueAsString(
            mapOf(
                "id" to chosen.id,
                "name" to chosen.name,
                "description" to chosen.description,
                "signature" to chosen.signature,
                "returns" to chosen.returnType.name,
                "editable" to chosen.editable,
                "language" to when {
                    chosen.language == io.mszymanski.orknux.server.action.CodeLanguage.PYTHON -> "python"
                    chosen.typescript != null -> "typescript"
                    else -> "javascript"
                },
                "code" to (chosen.typescript ?: chosen.source),
                "parameters" to chosen.params.map { parameter ->
                    buildMap<String, Any?> {
                        put("name", parameter.name)
                        put("type", parameter.type.name)
                        shapeOf(scope, parameter.objectId)?.let { put("object", it) }
                    }
                },
                // The same for what comes back, for the same reason: a function
                // that returns a named shape is one whose `return` statement has
                // to name its fields.
                "returnedObject" to shapeOf(scope, chosen.returnObjectId),
                /*
                 * Named, not valued. An external is a workspace value and often
                 * a secret; what a model needs to write the code is that the
                 * function is handed one, under which name and in which position.
                 *
                 * In the function's own order, not the repository's: they are
                 * passed positionally, so the order is half of what is being said.
                 */
                "externals" to externalsOf(chosen),
                "url" to functionLink(scope.workspaceId, chosen.id),
                // What orknux_create_function takes besides: the JavaScript it runs as, its imports, and its externals named as secrets.
            ) + setupTools.functionSettings(chosen),
        )
    }

    /**
     * One of the workspace's shapes, spelled out for a model.
     *
     * Every field with what it is and what it means, because the description is
     * the half a model cannot infer. `tier` is a word three readers read three
     * ways; "the customer's support plan - one of free, pro or enterprise" is
     * read one way by all of them. A field with nothing written on it is sent as
     * a field with nothing written on it rather than with its name repeated back
     * as prose, so what the author said and what nobody said stay distinguishable.
     *
     * Scoped like everything else here: a parameter pointing at another
     * workspace's object is answered with nothing rather than with that
     * workspace's shape.
     */
    private fun shapeOf(scope: OrknuxScope, objectId: Long?): Map<String, Any?>? {
        val shape = objectId?.let { objects.findByIdOrNull(it) } ?: return null
        if (shape.workspaceId != scope.workspaceId) return null
        val names = objects.findByWorkspaceId(scope.workspaceId).associate { it.id to it.name }
        return mapOf(
            "name" to shape.name,
            "description" to shape.description,
            "fields" to shape.properties.map { property ->
                mapOf(
                    "name" to property.name,
                    "type" to fieldType(property, names),
                    "description" to property.description,
                )
            },
        )
    }

    /** A field's type as a signature spells it: `string`, `Customer`, `array<Line>`. */
    private fun fieldType(property: ObjectProperty, names: Map<Long?, String>): String = when (property.kind) {
        PropertyKind.OBJECT -> names[property.refObjectId] ?: "object"
        PropertyKind.ARRAY -> {
            val element = property.refObjectId?.let { names[it] }
                ?: property.elementKind?.name?.lowercase()
                ?: "unknown"
            "array<$element>"
        }
        else -> property.kind.name.lowercase()
    }

    /**
     * The variables a function is handed, by name, in the order it is handed them.
     *
     * One read for all of them rather than one each, and anything that has been
     * deleted out from under the function is left out - a name it never had is
     * worse than a gap, since the model would write the code to take it.
     */
    private fun externalsOf(function: WorkflowFunction): List<Map<String, Any?>> {
        val named = variables.findAllById(function.externals.map { it.variableId }).associateBy { it.id }
        return function.externals.mapNotNull { external ->
            named[external.variableId]?.let { mapOf("name" to it.name, "type" to it.type.name) }
        }
    }

    /**
     * What the model is told when it offers a change.
     *
     * Checked here rather than at the far end: a function that is not in this
     * workspace, or that a plugin declared and nobody may edit, is a suggestion
     * that could never be taken - and the model finding that out now can say so
     * instead of showing somebody a change they cannot accept.
     */
    private fun suggest(scope: OrknuxScope, arguments: String): String {
        val asked = text(arguments, "function")
        val code = text(arguments, "code")
        val chosen = asked?.let { named ->
            functions.findByWorkspaceId(scope.workspaceId).singleOrNull { it.name.equals(named, ignoreCase = true) || it.id?.toString() == named }
        }
        if (chosen != null && code != null) notPython(chosen.name, chosen.language, code)?.let { return refuse(it) }
        val offered = suggestionIn(scope, arguments) ?: return refuse(
            "Which function, and what code? Both are needed.",
        )
        return mapper.writeValueAsString(
            mapOf(
                "shown" to true,
                "function" to offered.name,
                "waiting" to "They will accept or reject it. You will be told which.",
                "url" to functionLink(scope.workspaceId, offered.functionId),
            ),
        )
    }

    /**
     * The suggestion a call is making, or null if it is not making one.
     *
     * Read by the caller as well as run, because what a suggestion is *for* is
     * outside these tools: it has to reach the screen the person is looking at,
     * and only the door they came through knows where that is.
     */
    fun suggestionIn(scope: OrknuxScope, arguments: String): FunctionSuggestion? {
        val asked = text(arguments, "function") ?: return null
        val code = text(arguments, "code")?.takeIf { it.isNotBlank() } ?: return null

        val held = functions.findByWorkspaceId(scope.workspaceId)
        val chosen = held.singleOrNull { it.name.equals(asked, ignoreCase = true) || it.id?.toString() == asked }
            ?: return null
        // A plugin's function changes where it was declared, not here.
        if (!chosen.editable) return null
        // Never shown: an offer for a Python function that is not Python could not be saved.
        if (notPython(chosen.name, chosen.language, code) != null) return null

        return FunctionSuggestion(
            functionId = requireNotNull(chosen.id),
            name = chosen.name,
            note = text(arguments, "note"),
            code = code,
        )
    }

    private fun toolList(scope: OrknuxScope): String {
        val held = agentTools.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
        return mapper.writeValueAsString(
            mapOf(
                "tools" to held.content.map {
                    mapOf(
                        "id" to it.id,
                        "name" to it.name,
                        "description" to it.description,
                        // A tool switched off is still code somebody may be
                        // editing; what it means is that no agent can reach it.
                        "enabled" to it.enabled,
                        "url" to toolLink(scope.workspaceId, it.id),
                    )
                },
            ),
        )
    }

    /**
     * One tool, code and all.
     *
     * The TypeScript, never the JavaScript: what somebody has open is what they
     * wrote, and a suggestion has to be written against that. Every tool has
     * both halves — they are only ever saved together — so unlike a function
     * there is no case here where the compiled half is the only source there is.
     */
    private fun tool(scope: OrknuxScope, arguments: String): String {
        val chosen = toolCalled(scope, text(arguments, "tool"))
            ?: return refuse(toolMissing(text(arguments, "tool")))

        return mapper.writeValueAsString(
            mapOf(
                "id" to chosen.id,
                "name" to chosen.name,
                "description" to chosen.description,
                "enabled" to chosen.enabled,
                "language" to chosen.language.name.lowercase(),
                "code" to chosen.typescript,
                /*
                 * Said rather than left to be inferred from the code, because
                 * the declaration in the code is one spelling of it and the
                 * stored list is the other. This is the stored one, which is
                 * what the model is shown and what the sandbox fills in order.
                 */
                "takes" to chosen.signature,
                "url" to toolLink(scope.workspaceId, chosen.id),
            ),
        )
    }

    /**
     * The tool a call is naming, by name or by id, within this workspace.
     *
     * The workspace is the boundary, and it is applied by loading that
     * workspace's tools rather than by loading the id and checking afterwards —
     * the same way functions are found, so a tool elsewhere is not there at all
     * rather than there and refused.
     */
    private fun toolCalled(scope: OrknuxScope, asked: String?): AgentTool? {
        if (asked == null) return null
        val held = agentTools.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
        return held.content.singleOrNull { it.name.equals(asked, ignoreCase = true) || it.id?.toString() == asked }
    }

    /**
     * Why [code] cannot be offered for [tool] when the tool is Python, or null
     * when it can - which is always, for a TypeScript tool.
     *
     * Parsed by the sandbox's own Python parser, the one a save goes through,
     * so what is refused here is exactly what would be refused there.
     */
    private fun notPython(tool: AgentTool, code: String): String? = notPython(tool.name, tool.language, code)

    /** The same for anything with a name and a language: a tool, or a function. */
    private fun notPython(name: String, language: io.mszymanski.orknux.server.action.CodeLanguage, code: String): String? {
        if (language != io.mszymanski.orknux.server.action.CodeLanguage.PYTHON) return null
        val parsed = scripts.validate(code, io.mszymanski.orknux.workflow.script.ScriptLanguage.PYTHON)
        if (parsed.valid) return null
        val where = parsed.line?.let { " (line $it: ${parsed.message})" } ?: " (${parsed.message})"
        return "$name is written in Python, and that code does not parse as Python$where. " +
            "Offer it again as Python - `def main(...)` taking the parameters in order, no type annotations, " +
            "no `export`, no braces. Nothing was shown."
    }

    private fun toolMissing(asked: String?): String =
        if (asked == null) "Which tool? Give its name or id." else "There is no tool called $asked here"

    /**
     * What the model is told when it offers a change to a tool.
     *
     * Nothing is written. The answer is that somebody has been shown it, and
     * the next thing the model hears is which of the two buttons they pressed.
     */
    private fun suggestTool(scope: OrknuxScope, arguments: String): String {
        val chosen = toolCalled(scope, text(arguments, "tool"))
        val code = text(arguments, "code")
        if (chosen != null && code != null) notPython(chosen, code)?.let { return refuse(it) }
        val offered = toolSuggestionIn(scope, arguments) ?: return refuse(
            "Which tool, and what code? Both are needed, and the tool must be one of this workspace's.",
        )
        return mapper.writeValueAsString(
            mapOf(
                "shown" to true,
                "tool" to offered.name,
                "waiting" to "They will accept or reject it. You will be told which.",
                "url" to toolLink(scope.workspaceId, offered.toolId),
            ),
        )
    }

    /**
     * The tool change a call is offering, or null if it is not offering one.
     *
     * Read by the caller as well as run, for the reason [suggestionIn] is: the
     * offer has to reach the screen somebody is looking at, and only the door
     * they came through knows where that is.
     */
    fun toolSuggestionIn(scope: OrknuxScope, arguments: String): ToolSuggestion? {
        val code = text(arguments, "code")?.takeIf { it.isNotBlank() } ?: return null
        val chosen = toolCalled(scope, text(arguments, "tool")) ?: return null
        // Never shown: an offer for a Python tool that is not Python could not be saved.
        if (notPython(chosen, code) != null) return null

        return ToolSuggestion(
            toolId = requireNotNull(chosen.id),
            name = chosen.name,
            note = text(arguments, "note"),
            code = code,
        )
    }

    private fun runWorkflow(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return refuse("This conversation may read what workflows did, but not start one")

        val asked = text(arguments, "workflow") ?: return refuse("Which workflow? Give its name or id.")
        val held = assignments.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("workflow.name")))
            .content

        /*
         * By name or by id, and a name that matches two is refused rather than
         * guessed at. Starting the wrong workflow is not an error anybody can
         * take back.
         */
        val matches = held.filter { assignment ->
            assignment.workflow.name.equals(asked, ignoreCase = true) || assignment.workflow.id?.toString() == asked
        }
        val chosen = when {
            matches.isEmpty() -> return refuse("There is no workflow called $asked here")
            matches.size > 1 -> return refuse("More than one workflow is called $asked; use its id")
            else -> matches.single()
        }

        /*
         * The switch means a workflow does not start by itself, and a tool call
         * is by itself: nobody is looking at the workflow when this arrives.
         * Somebody who wants it running again can say so with
         * orknux_set_workflow_enabled, which is why the refusal names it.
         */
        if (!chosen.enabled) {
            return refuse(
                "${chosen.workflow.name} is switched off in this workspace, so it is not started by a tool call. " +
                    "Turn it back on with orknux_set_workflow_enabled first.",
            )
        }

        val started = runs.startExecution(
            StartExecutionInput(
                workspaceId = scope.workspaceId,
                workflowId = requireNotNull(chosen.workflow.id),
                trigger = ExecutionTrigger.API,
                payload = text(arguments, "input"),
            ),
        )
        return mapper.writeValueAsString(
            mapOf(
                "started" to started.id,
                "workflow" to started.workflowName,
                "status" to started.status,
                "url" to runLink(scope.workspaceId, started.id),
                "note" to "Ask orknux_execution about this id to see where it got to.",
            ),
        )
    }

    /**
     * Starts a task, through the Tasks page's own mutation: the same access
     * check, the same audit entry, under the caller's name - an agent's own
     * where one is asking. What can refuse it - an agent switched off, one with
     * no model - refuses here in that mutation's words.
     */
    /**
     * Deletes an ended task through the task's own mutation, under the caller's
     * name, so the refusal and the audit line are the page's. Writing scope only.
     */
    private fun deleteTask(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val id = number(arguments, "id") ?: return refuse("Which task? Give its id.")
        val deleted = access.actingIn(scope.workspaceId, scope.actor) { taskApi.deleteTask(id) }
        return if (deleted) mapper.writeValueAsString(mapOf("deleted" to id)) else refuse("There is no task $id here")
    }

    private fun startTask(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()

        val which = text(arguments, "agent") ?: return refuse("Which agent should do it? Give its name or id.")
        val prompt = text(arguments, "prompt")?.trim()?.ifEmpty { null }
            ?: return refuse("What is the task? Give the prompt the agent is to work from.")
        val agent = agentCalled(scope, which) ?: return refuse("There is no agent called $which here")
        val thinking = text(arguments, "thinking")?.trim()?.ifEmpty { null }
            ?: return refuse(TaskMcpTools.chooseThinking(agent.name, agent.modelId?.let(models::reasoningEfforts).orEmpty()))
        val issueId = text(arguments, "issue")?.trim()?.removePrefix("#")?.let { asked ->
            val number = asked.toIntOrNull() ?: return refuse("An issue is named by its number, such as 12")
            issues.findByWorkspaceIdAndNumber(scope.workspaceId, number)?.id
                ?: return refuse("There is no issue #$number here")
        }

        /*
         * One task at a time for an issue, as the issue's own button keeps it (IssueTaskStarter.runningOn): asked again
         * - by another agent in a channel, a second window, a turn that did not see the first - this answers with the
         * task that is running, its id and link, and starts nothing. Said so, so the caller acknowledges that one.
         */
        issueId?.let { id ->
            taskRows.findByIssueIdOrderByCreatedAtDescIdDesc(id).firstOrNull { !it.status.over }?.let { running ->
                return mapper.writeValueAsString(
                    mapOf(
                        "alreadyRunning" to true,
                        "started" to null,
                        "task" to running.id,
                        "title" to running.title,
                        "status" to running.status.name,
                        "url" to taskLink(scope.workspaceId, running.id),
                        "note" to "This issue already has a task working on it, so no second one was started. Say so and link this one.",
                    ),
                )
            }
        }

        val started = try {
            access.actingIn(scope.workspaceId, scope.actor) {
                taskApi.startTask(
                    io.mszymanski.orknux.server.task.StartTaskInput(
                        workspaceId = scope.workspaceId,
                        prompt = prompt,
                        title = text(arguments, "title"),
                        agentId = requireNotNull(agent.id),
                        issueId = issueId,
                        reasoningEffort = thinking,
                    ),
                )
            }
        } catch (already: io.mszymanski.orknux.server.task.IssueAlreadyHasRunningTaskException) {
            val running = already.running
            return mapper.writeValueAsString(
                mapOf(
                    "alreadyRunning" to true,
                    "started" to null,
                    "task" to running.id,
                    "title" to running.title,
                    "status" to running.status.name,
                    "url" to taskLink(scope.workspaceId, running.id),
                    "note" to "This issue already has a task working on it, so no second one was started. Say so and link this one.",
                ),
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "started" to started.id,
                "title" to started.title,
                "agent" to agent.name,
                "thinking" to started.reasoningEffort,
                "url" to taskLink(scope.workspaceId, started.id),
            ),
        )
    }

    /**
     * Starts a research, through the Research page's own mutation: the same
     * checks, the same audit entry, under the caller's name. Issue #659.
     */
    private fun startResearch(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()

        val question = text(arguments, "question")?.trim()?.ifEmpty { null }
            ?: return refuse("What should be researched? Give the question.")
        // A follow-up of another research: what it was started with, the question its topic.
        number(arguments, "parentId")?.let { parentId ->
            val followed = access.actingIn(scope.workspaceId, scope.actor) { researchApi.startFollowUpResearch(parentId, question) }
            return mapper.writeValueAsString(
                mapOf(
                    "started" to followed.id,
                    "mode" to followed.modeName,
                    "status" to followed.status,
                    "parent" to followed.parentId,
                    "url" to researchLink(scope.workspaceId, followed.id),
                    "note" to "It runs on its own; ask $RESEARCH about this id to see where it has got to.",
                ),
            )
        }
        val modes = access.actingIn(scope.workspaceId, scope.actor) { researchApi.researchModes(scope.workspaceId) }
        val asked = text(arguments, "mode")?.trim()
        val mode = if (asked == null) {
            modes.firstOrNull { it.kind == ResearchModeKind.SHALLOW }
        } else {
            modes.firstOrNull { it.name.equals(asked, ignoreCase = true) || it.kind.name.equals(asked, ignoreCase = true) }
        } ?: return refuse("There is no research mode called ${asked ?: "Shallow"}; there are ${modes.joinToString(", ") { it.name }}")
        /*
         * The agents it runs with, by name or id: one for all of it, or one for
         * each step. Which is missing the start says, along with the model each
         * thinks with. Issue #678.
         */
        val workspaceAgents = agents.findByWorkspaceId(scope.workspaceId, org.springframework.data.domain.Sort.by("name"))
        val named = listOf(RESEARCH_AGENT, RESEARCH_PLANNER, RESEARCH_WRITER, RESEARCH_REVIEWER)
            .associateWith { key -> text(arguments, key)?.trim()?.takeIf { it.isNotEmpty() } }
        val chosen = named.mapValues { (_, said) ->
            said?.let {
                (said.toLongOrNull()?.let { id -> workspaceAgents.firstOrNull { it.id == id } }
                    ?: workspaceAgents.firstOrNull { it.name.equals(said, ignoreCase = true) })?.id
                    ?: return refuse("There is no agent called $said here")
            }
        }
        val single = chosen[RESEARCH_AGENT]
        val planner = chosen[RESEARCH_PLANNER]
        val writer = chosen[RESEARCH_WRITER]
        val reviewer = chosen[RESEARCH_REVIEWER]
        if (single != null && (planner != null || writer != null || reviewer != null)) {
            return refuse("Give $RESEARCH_AGENT for one agent doing all of it, or $RESEARCH_PLANNER, $RESEARCH_WRITER and $RESEARCH_REVIEWER for one each - not both")
        }
        val review = flag(arguments, "review") ?: false
        val register = text(arguments, "register")?.trim()?.uppercase()?.let { said ->
            ResearchLanguage.entries.firstOrNull { it.name == said } ?: return refuse("The register is ACADEMIC, COLLOQUIAL or FORMAL")
        } ?: ResearchLanguage.FORMAL
        val output = text(arguments, "output")?.trim()?.uppercase()?.let { said ->
            ResearchOutputFormat.entries.firstOrNull { it.name == said } ?: return refuse("The output is PDF or DOCUMENT")
        } ?: ResearchOutputFormat.PDF
        val documents = listOf("documentsInclude", "documentsExclude").associateWith { name ->
            strings(arguments, name).map { one ->
                one.removePrefix("#").toLongOrNull() ?: return refuse("A document is named by its id, such as 12; $one is not one")
            }
        }

        val started = access.actingIn(scope.workspaceId, scope.actor) {
            researchApi.startResearch(
                StartResearchInput(
                    workspaceId = scope.workspaceId,
                    question = question,
                    modeId = mode.id,
                    agentMode = if (single != null) ResearchAgentMode.SINGLE else ResearchAgentMode.PER_STEP,
                    agentId = single,
                    plannerAgentId = planner,
                    writerAgentId = writer,
                    language = register,
                    outputFormat = output,
                    websitesInclude = strings(arguments, "sitesInclude"),
                    websitesExclude = strings(arguments, "sitesExclude"),
                    documentsInclude = documents.getValue("documentsInclude"),
                    documentsExclude = documents.getValue("documentsExclude"),
                    useWebSearch = flag(arguments, "webSearch"),
                    includeImages = flag(arguments, "includeImages"),
                    review = review,
                    reviewerAgentId = reviewer?.takeIf { review },
                    followUps = number(arguments, "followUps")?.toInt(),
                ),
            )
        }
        return mapper.writeValueAsString(
            mapOf(
                "started" to started.id,
                "mode" to started.modeName,
                "status" to started.status,
                "url" to researchLink(scope.workspaceId, started.id),
                "note" to "It runs on its own; ask $RESEARCH about this id to see where it has got to.",
            ),
        )
    }

    /**
     * Restarts a research through the Research page's own mutation: the same
     * checks, the same refusals and the same audit entry, under the caller's name.
     */
    private fun restartResearch(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()
        val id = number(arguments, "id") ?: return refuse("Which research? Give its id.")
        access.actingIn(scope.workspaceId, scope.actor) { researchApi.research(id) }
            ?.takeIf { it.workspaceId == scope.workspaceId }
            ?: return refuse("There is no research $id here")
        val stage = text(arguments, "fromStep")?.trim()?.uppercase()?.let { said ->
            ResearchStage.entries.firstOrNull { it.name == said.replace(' ', '_') }
                ?: return refuse("A step is one of ${ResearchStage.entries.joinToString(", ") { it.name }}")
        }
        val restarted = access.actingIn(scope.workspaceId, scope.actor) { researchApi.restartResearch(id, stage) }
        return mapper.writeValueAsString(
            linkedMapOf(
                "restarted" to restarted.id,
                "status" to restarted.status,
                "step" to restarted.progress?.step,
                "run" to restarted.executionId?.let { runLink(scope.workspaceId, it) },
                "earlierRuns" to restarted.earlierExecutionIds,
                "url" to researchLink(scope.workspaceId, restarted.id),
                "note" to "It runs on its own; ask $RESEARCH about this id to see where it has got to.",
            ),
        )
    }

    /** Where a research has got to, and its report once it has one. */
    private fun research(scope: OrknuxScope, arguments: String): String {
        val id = number(arguments, "id") ?: return refuse("Which research? Give its id.")
        val held = access.actingIn(scope.workspaceId, scope.actor) { researchApi.research(id) }
            ?.takeIf { it.workspaceId == scope.workspaceId }
            ?: return refuse("There is no research $id here")
        return mapper.writeValueAsString(
            linkedMapOf(
                "id" to held.id,
                "question" to held.question,
                "mode" to held.modeName,
                "agents" to held.agentMode?.name,
                "planner" to held.plannerAgentName,
                "writer" to held.writerAgentName,
                "model" to held.modelName,
                "webSearch" to held.useWebSearch,
                "includeImages" to held.includeImages,
                "followUps" to held.followUps,
                "parent" to held.parentId,
                "children" to held.children.map { mapOf("id" to it.id, "question" to it.question, "status" to it.status) },
                "reviewed" to held.review,
                "reviewer" to held.reviewerAgentName,
                "reviewerModel" to held.reviewerModelName,
                "review" to held.reviewRounds.map { round ->
                    mapOf(
                        "round" to round.round,
                        "verdict" to round.verdict,
                        "summary" to round.summary,
                        "issues" to round.issues.map { mapOf("kind" to it.kind, "issue" to it.issue, "fix" to it.fix) },
                        "revised" to round.revised,
                    )
                },
                "status" to held.status,
                "step" to held.progress?.step,
                "subQuestions" to held.progress?.subQuestions.orEmpty(),
                "sourcesRead" to (held.progress?.sourcesRead ?: 0),
                "sources" to held.sources.map { mapOf("number" to it.number, "title" to it.title, "url" to absolute(it.url)) },
                "report" to held.result,
                "file" to held.fileUrl?.let(::absolute),
                "images" to held.images.map {
                    mapOf("number" to it.number, "caption" to it.caption, "file" to absolute(it.fileUrl), "from" to (it.page ?: it.url).let(::absolute))
                },
                "error" to held.error,
                "run" to held.executionId?.let { runLink(scope.workspaceId, it) },
                "earlierRuns" to held.earlierExecutionIds.map { runLink(scope.workspaceId, it) },
                "secondsLeft" to held.estimatedSecondsLeft,
                "url" to researchLink(scope.workspaceId, held.id),
            ),
        )
    }

    /** A source or a file the server hosts, linked so it opens from wherever the answer is read. */
    private fun absolute(url: String): String = if (url.startsWith("/")) link(url) else url

    private fun researchLink(workspaceId: Long, id: Long?) = link("/workspace/$workspaceId/explore/research/$id")

    /** A list a model sent as a JSON array, or as the text of one, or as words with commas between. */
    private fun strings(arguments: String, name: String): List<String> = runCatching {
        val node = mapper.readTree(arguments).path(name)
        val held = if (node.isString) {
            val said = node.stringValue().trim()
            if (said.startsWith("[")) mapper.readTree(said) else return@runCatching said.split(',').map { it.trim() }
        } else {
            node
        }
        held.mapNotNull { one -> if (one.isString) one.stringValue().trim() else if (one.isNumber) one.asString() else null }
    }.getOrDefault(emptyList()).filter { it.isNotEmpty() }

    /** Runs a past run again, on the input it was given. */
    private fun rerun(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()

        val id = number(arguments, "id") ?: return refuse("Which run? Give its id.")
        val original = runs.execution(id)?.takeIf { it.workspaceId == scope.workspaceId }
            ?: return refuse("There is no run $id here")

        // Off for the same reason it is off above: repeating a run is still a
        // start, and this one is asked for by a tool rather than by a person.
        val assignment = assignments.findByWorkspaceIdAndWorkflowId(scope.workspaceId, original.workflowId)
        if (assignment != null && !assignment.enabled) {
            return refuse("${original.workflowName} is switched off in this workspace, so its runs are not repeated")
        }

        val started = runs.startExecution(
            StartExecutionInput(
                workspaceId = scope.workspaceId,
                workflowId = original.workflowId,
                trigger = ExecutionTrigger.API,
                // The original input, so it acts on the same event rather than
                // on nothing — which is what makes this a repeat at all.
                payload = original.input,
                // So the new run points back at this one, and what followed the
                // old one - a research - follows the repeat.
                startedFrom = id,
            ),
        )
        return mapper.writeValueAsString(
            mapOf(
                "started" to started.id,
                "workflow" to started.workflowName,
                "repeated" to id,
                "url" to runLink(scope.workspaceId, started.id),
            ),
        )
    }

    /*
     * Saved rather than left to dirty checking, and deliberately not
     * `@Transactional`.
     *
     * These are reached from `run` on this same object, so a proxy-based
     * annotation would not apply to them at all — the call never leaves the
     * bean. That failed quietly in exactly the worst way: no transaction, no
     * flush, and a model reporting that it had turned a workflow off while the
     * row was untouched. An explicit save is what actually happens here.
     */
    private fun setWorkflowEnabled(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()

        val asked = text(arguments, "workflow") ?: return refuse("Which workflow? Give its name or id.")
        val wanted = flag(arguments, "enabled") ?: return refuse("On or off? Say enabled true or false.")

        val matches = assignments
            .findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("workflow.name")))
            .content
            .filter { it.workflow.name.equals(asked, ignoreCase = true) || it.workflow.id?.toString() == asked }
        val chosen = when {
            matches.isEmpty() -> return refuse("There is no workflow called $asked here")
            matches.size > 1 -> return refuse("More than one workflow is called $asked; use its id")
            else -> matches.single()
        }

        chosen.enabled = wanted
        assignments.save(chosen)
        return mapper.writeValueAsString(
            mapOf(
                "workflow" to chosen.workflow.name,
                "enabled" to wanted,
                "url" to workflowLink(scope.workspaceId, chosen.workflow.id),
            ),
        )
    }

    private fun setAgentEnabled(scope: OrknuxScope, arguments: String): String {
        if (!scope.mayWrite) return readOnly()

        val asked = text(arguments, "agent") ?: return refuse("Which agent? Give its name or id.")
        val wanted = flag(arguments, "enabled") ?: return refuse("On or off? Say enabled true or false.")

        val chosen = agents.findByWorkspaceIdAndName(scope.workspaceId, asked)
            ?: agents.findByWorkspaceId(scope.workspaceId, PageRequest.of(0, MANY, Sort.by("name")))
                .content
                .firstOrNull { it.id?.toString() == asked }
            ?: return refuse("There is no agent called $asked here")

        /*
         * The same recording the browser's toggle makes.
         *
         * This is the door the tracker's history was missing for a year: the
         * MCP tools wrote and nothing wrote it down, so the gaps in the record
         * lined up exactly with the work nobody was watching. An agent switched
         * off from here is the same thing happening to that agent.
         */
        revisions.saved(chosen)
        chosen.enabled = wanted
        chosen.lastModifiedAt = OffsetDateTime.now()
        chosen.lastModifiedBy = currentUser(scope)
        agents.save(chosen)
        // Its tasks pause rather than fail, and carry on when it is back - the same as the page's toggle. #40.
        val touched = taskPauses.agentSwitched(chosen, wanted, currentUser(scope)).mapNotNull { it.id }
        return mapper.writeValueAsString(
            buildMap {
                put("agent", chosen.name)
                put("enabled", wanted)
                put("url", agentLink(scope.workspaceId, chosen.id))
                if (touched.isNotEmpty()) put(if (wanted) "tasks_resumed" else "tasks_paused", touched)
            },
        )
    }

    /**
     * Whoever is acting, for the stamp a revision of this state will carry.
     *
     * See `IssueTools.currentUser`: an in-process agent's [OrknuxScope.actor]
     * wins over the asker's security context (#77); external MCP calls leave
     * [OrknuxScope.actor] null and resolve to their authenticated owner.
     */
    private fun currentUser(scope: OrknuxScope): String =
        scope.actor?.trim()?.takeIf { it.isNotEmpty() }
            ?: SecurityContextHolder.getContext().authentication?.name
            ?: "orknux"

    private fun readOnly(): String = refuse("This conversation may read what is here, but not change it")

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    /** Arguments arrive as a JSON object in a string, whichever shape asked. */
    private fun text(arguments: String, name: String): String? = runCatching {
        mapper.readTree(arguments).path(name).stringValue()?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** The same, for a boolean a model may well have sent as "true". */
    private fun flag(arguments: String, name: String): Boolean? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        when {
            node.isBoolean -> node.booleanValue()
            node.isString -> node.stringValue()?.trim()?.lowercase()?.toBooleanStrictOrNull()
            else -> null
        }
    }.getOrNull()

    /** The same, for a number a model may well have sent as a string. */
    private fun number(arguments: String, name: String): Long? = runCatching {
        val node = mapper.readTree(arguments).path(name)
        if (node.isNumber) node.asLong() else node.stringValue()?.trim()?.toLongOrNull()
    }.getOrNull()

    companion object {
        /**
         * The agent settings these tools spell their own way, and the
         * `UpdateAgentInput` field each stands for: names where the API takes
         * ids, and the fields the save fills from the agent as it stands.
         * Every other field of that input is offered as it is.
         */
        private val AGENT_SETTINGS_SPELT = mapOf(
            "name" to "name",
            "description" to "description",
            "systemPrompt" to "systemPrompt",
            "modelId" to "modelId",
            "tools" to "tools",
            "connections" to "connectionIds",
            "mcpServers" to "mcpServers",
            "mayAsk" to "agentIds",
            "orknuxAccess" to "orknuxAccess",
        )

        const val PREFIX = "orknux_"

        /** Changing an issue, its Links included - named by a task on an issue told to link its pull request. */
        const val UPDATE_ISSUE = "orknux_update_issue"

        const val AGENTS = "orknux_agents"
        const val AGENT = "orknux_agent"
        const val MODELS = "orknux_models"
        const val CREATE_AGENT = "orknux_create_agent"

        /** Adds a connection; starts hidden on every agent, see [startsHidden]. */
        const val CREATE_CONNECTION = "orknux_create_connection"

        /**
         * The orknux_* tools a new agent starts with hidden: the one that takes
         * away what people drew, and the ones that add a connection, a model
         * provider or an MCP server - a credential, and somewhere every agent
         * here could reach out to, or send its conversations - and the two that
         * install code for the whole server, a plugin or a library. Each is
         * turned on one agent at a time; V451, V731, V766 and V767 hid them on
         * the agents already there. orknux_update_box too, which moves where a
         * box's token is sent (V786).
         */
        val STARTS_HIDDEN: Set<String> = DiagramTools.STARTS_HIDDEN + CREATE_CONNECTION + WorkspaceSetupTools.CREATE_MODEL_PROVIDER +
            WorkspaceSetupTools.CREATE_MCP_SERVER + InstallationSetupTools.INSTALL_PLUGIN + InstallationSetupTools.INSTALL_LIBRARY +
            InstallationSettingsTools.SET_SETTINGS + BoxAdminTools.UPDATE_BOX +
            ProjectBoardTools.STARTS_HIDDEN + AutomationTools.STARTS_HIDDEN
        const val UPDATE_AGENT = "orknux_update_agent"

        /** Everything that will happen later in the workspace; `/schedules` in a chat. */
        const val SCHEDULES = "orknux_schedules"
        const val UPDATE_MODEL = "orknux_update_model"
        const val START_RESEARCH = "orknux_start_research"
        const val RESEARCH = "orknux_research"
        const val RESTART_RESEARCH = "orknux_restart_research"
        /** What orknux_start_research calls the agents it runs with: one for all of it, or one per step. */
        const val RESEARCH_AGENT = "agent"
        const val RESEARCH_PLANNER = "planner"
        const val RESEARCH_WRITER = "writer"
        const val RESEARCH_REVIEWER = "reviewer"

        /** What a list parameter is declared as, so a model sends a list rather than the text of one. */
        val LIST = mapOf("type" to "array", "items" to mapOf("type" to "string"))
        val NULLABLE_INTEGER = mapOf("type" to listOf("integer", "null"))
        val NULLABLE_NUMBER = mapOf("type" to listOf("number", "null"))
        val NULLABLE_STRING = mapOf("type" to listOf("string", "null"))
        val NULLABLE_BOOLEAN = mapOf("type" to listOf("boolean", "null"))
        const val TOOLS = "orknux_tools"

        /** One page, big enough that a workspace's whole catalogue fits in it. */
        const val MANY = 100

        /** Sessions a list answers with when nobody said how many. Issue #524. */
        /** The bounds a session list is narrowed between when only one end is given. */
        private val EARLIEST: OffsetDateTime = OffsetDateTime.parse("1970-01-01T00:00:00Z")
        private val LATEST: OffsetDateTime = OffsetDateTime.parse("9999-01-01T00:00:00Z")

        /** What orknux_sessions takes, and what an admin workspace's list of another workspace's sessions takes too. */
        val SESSION_LIST_PARAMETERS: List<ToolParameterSpec> = listOf(
            ToolParameterSpec("search", "Only sessions whose key or prefix contains this, like a Slack thread's timestamp.", required = false),
            ToolParameterSpec(
                "since",
                "Only sessions last spoken in from this day or moment on: 2026-12-18 (from the start of that day, " +
                    "in the server's time zone) or 2026-12-18T09:00:00+01:00.",
                required = false,
            ),
            ToolParameterSpec("until", "Only sessions last spoken in up to this day (to its end) or before this moment.", required = false),
            ToolParameterSpec("limit", "How many to a page; 20 by default, 100 at most.", required = false),
            ToolParameterSpec("page", "Which page, from 1; the answer says how many pages there are.", required = false),
        )

        /**
         * A day or a moment, as a model writes one. A day is the server's day:
         * from its first instant, or for an end, up to the first instant of the next.
         */
        fun instantOf(said: String, endOfDay: Boolean): OffsetDateTime? {
            val text = said.trim()
            runCatching { return OffsetDateTime.parse(text) }
            runCatching { return java.time.LocalDateTime.parse(text).atZone(java.time.ZoneId.systemDefault()).toOffsetDateTime() }
            return runCatching {
                val day = java.time.LocalDate.parse(text).let { if (endOfDay) it.plusDays(1) else it }
                day.atStartOfDay(java.time.ZoneId.systemDefault()).toOffsetDateTime()
            }.getOrNull()
        }

        const val SOME_SESSIONS = 20

        /**
         * Lines a page of a log answers with, and the most one may. Fifty is a
         * turn or two with its tool calls; two hundred is where a page stops
         * being something a model can read in one go.
         */
        const val SOME_LINES = 50
        const val MOST_LINES = 200
        const val DEFAULT_RUNS = 20

        /** A step's output can be a megabyte; a model reading it needs the shape. */
        const val FIELD = 2_000

        /** Entity-reference and numeric parameter names that legitimately accept a JSON number (or name/id). */
        /**
         * What a person reads as words, where a bare number or a list is a call gone wrong.
         * Everything else undeclared may be an id - a message, a member, a request - or
         * a list described in words, as an automation's actions are, and is left to
         * its tool, which refuses in words of its own: a list of the ids instead
         * refused every one nobody had remembered to put on it.
         */
        private val TEXT_PARAMS = setOf("title", "content", "description", "prompt", "text", "name")
    }
}
