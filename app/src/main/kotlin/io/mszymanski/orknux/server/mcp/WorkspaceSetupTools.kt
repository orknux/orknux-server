package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionService
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionView
import io.mszymanski.orknux.connector.model.CreateModelInput
import io.mszymanski.orknux.connector.model.CreateProviderInput
import io.mszymanski.orknux.connector.model.LlmModelView
import io.mszymanski.orknux.connector.model.ModelService
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.action.CodeLanguage
import io.mszymanski.orknux.server.action.CreateFunctionInput
import io.mszymanski.orknux.server.action.FunctionParamInput
import io.mszymanski.orknux.server.action.FunctionScope
import io.mszymanski.orknux.server.action.ScriptImportInput
import io.mszymanski.orknux.server.action.ScriptLibraryImportInput
import io.mszymanski.orknux.server.action.ValueType
import io.mszymanski.orknux.server.action.WorkflowFunction
import io.mszymanski.orknux.server.action.WorkflowFunctionRepository
import io.mszymanski.orknux.server.library.ScriptLibraryRepository
import io.mszymanski.orknux.server.obj.WorkflowObjectRepository
import io.mszymanski.orknux.server.security.InstallationAddress
import io.mszymanski.orknux.server.security.WebProperties
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import kotlin.reflect.full.memberProperties

/**
 * What a workspace is set up with, read and made through the `orknux_*` tools:
 * its model providers and models, its connections and its functions.
 *
 * Asked for so that a workspace can be recreated on another server over MCP -
 * read here, made there - and a copy that has to stop and ask a person for
 * every provider, model and function is not a copy. So what a read answers is
 * what the matching create takes, under the same names, and a credential is
 * the one thing that is not answered: it is written, never read back. Where a
 * credential is a reference to a workspace secret, the reference is answered
 * by name ("Catalog/Name"), which is what means something on the other server.
 *
 * Every create goes through the browser's own controller - [io.mszymanski.orknux.server.model.ModelAPI],
 * [io.mszymanski.orknux.server.action.FunctionAPI] - so the access check, the
 * validation, the binding of a secret reference and the audit entry are the
 * page's, not a second copy of them here. And what each create takes is read
 * off the mutation's input type in the schema rather than listed here, the way
 * `orknux_update_agent` reads its settings: a field added to the form's
 * mutation is one these tools take the same day.
 */
@Service
class WorkspaceSetupTools(
    /** The schema, where what each create takes is read from. Lazy: it is built from the controllers. */
    @param:Lazy private val graphQl: org.springframework.graphql.execution.GraphQlSource,
    /** The model page's own saves. Lazy: it is a controller. */
    @param:Lazy private val modelApi: io.mszymanski.orknux.server.model.ModelAPI,
    /** The function editor's own create. Lazy: it is a controller. */
    @param:Lazy private val functionApi: io.mszymanski.orknux.server.action.FunctionAPI,
    /** The variables page's own creates. Lazy: it is a controller. */
    @param:Lazy private val variableApi: io.mszymanski.orknux.server.variable.VariableAPI,
    /** The object editor's own create and read. Lazy: it is a controller. */
    @param:Lazy private val objectApi: io.mszymanski.orknux.server.obj.ObjectAPI,
    /** The Integrations page's MCP servers: their list and their Add. Lazy: it is a controller. */
    @param:Lazy private val mcpServerApi: io.mszymanski.orknux.server.integration.McpServerAPI,
    private val models: ModelService,
    private val connections: WorkspaceConnectionService,
    private val functions: WorkflowFunctionRepository,
    private val objects: WorkflowObjectRepository,
    private val variables: WorkspaceVariableRepository,
    private val catalogs: VariableCatalogRepository,
    private val libraries: ScriptLibraryRepository,
    private val web: WebProperties,
    private val address: InstallationAddress,
    private val mapper: ObjectMapper,
) {

    private val binder = org.springframework.graphql.data.GraphQlArgumentBinder()

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = MODEL_PROVIDERS,
                description = "The workspace's model providers - where its models are reached, and how they sign in - " +
                    "with every setting $CREATE_MODEL_PROVIDER takes, under the same names. A credential is never " +
                    "answered: `secretSet` says whether the provider keeps one, and `secretVariable` names the " +
                    "workspace secret it reads instead, as Catalog/Name.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = CONNECTIONS,
                description = "The workspace's connections (Integrations) - Slack, mail, HTTP APIs and the rest - with " +
                    "every setting ${OrknuxTools.CREATE_CONNECTION} takes, under the same names. No credential is " +
                    "answered: `secretSet`, `appTokenSet` and the like say whether one is kept, and `secretVariable` " +
                    "and the like name the workspace secret it reads instead, as Catalog/Name.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = VARIABLES,
                description = "The workspace's variables and the catalogs that hold them, with every setting " +
                    "$CREATE_VARIABLE takes, under the same names. A VALUE variable's value is answered; a SECRET's " +
                    "never is - `valueSet` says whether one is kept. `syncedFrom` marks one kept by a Vault or files " +
                    "sync, which that server's own sync makes rather than a create.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = OBJECTS,
                description = "The workspace's objects - the typed shapes functions take and give back - with their " +
                    "fields, under the names $CREATE_OBJECT takes: a field pointing at another object names it as " +
                    "`object`. Listed so that an object comes after every object it points at, which is the order to make them in.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = MCP_SERVERS,
                description = "The workspace's MCP servers (Integrations -> MCP Servers), with every setting " +
                    "$CREATE_MCP_SERVER takes, under the same names. No credential is answered: `secretSet` says " +
                    "whether one is kept, and `secretVariable` names the workspace secret it reads instead, as Catalog/Name.",
                parameters = emptyList(),
            ),
        )
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = CREATE_VARIABLE_CATALOG,
                    description = "Adds a catalog to this workspace's variables, as the Variables page's New catalog does. " +
                        "$CREATE_VARIABLE makes one by itself where it has to; this is for a catalog to stand empty.",
                    parameters = listOf(ToolParameterSpec("name", "What it is called, unique in the workspace.", required = true)),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_VARIABLE,
                    description = "Adds a variable to this workspace, as the Variables page's New does. A SECRET's value " +
                        "is stored encrypted and never answered back; a VALUE's is readable by anybody here. " +
                        "$VARIABLES answers a variable under the names this takes.",
                    parameters = listOf(
                        ToolParameterSpec("catalog", "Which catalog holds it, by name; made if the workspace has none of that name.", required = true),
                    ) + parametersOf(
                        VARIABLE_INPUT,
                        leaveOut = setOf("workspaceId", "catalogId"),
                        said = mapOf(
                            "name" to "What it is called: an identifier, unique in its catalog.",
                            "kind" to "SECRET, never answered back, or VALUE, readable with the list; left out, SECRET.",
                            "value" to "What it holds. Left out, it is made empty, to be filled on the page.",
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_OBJECT,
                    description = "Makes an object in this workspace - a typed shape a function takes or gives back - as " +
                        "the Objects page's New does. An object a field points at has to be made first; $OBJECTS lists " +
                        "them in that order, under the names this takes.",
                    parameters = listOf(
                        ToolParameterSpec("name", "What it is called: an identifier, unique in the workspace.", required = true),
                        ToolParameterSpec("description", "What it is.", required = false),
                        ToolParameterSpec(
                            "properties",
                            "Its fields, in order: each {\"name\", \"kind\"} - kind one of ${PROPERTY_KINDS.joinToString()} - and " +
                                "with OBJECT or ARRAY, \"object\": the object it holds, by name; with ARRAY of scalars, " +
                                "\"elementKind\"; an OBJECT defined in place gives its own \"properties\" instead. " +
                                "\"description\" says what a field means.",
                            required = false,
                            schema = mapOf("type" to "array", "items" to PROPERTY_SCHEMA),
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_MCP_SERVER,
                    description = "Adds an MCP server to this workspace, as Integrations -> MCP Servers' Add does: where " +
                        "it is, and the credential it is reached with - given here, stored encrypted, and never answered " +
                        "back - or a workspace secret to read it from. Nothing is called by adding it.",
                    parameters = parametersOf(
                        MCP_INPUT,
                        leaveOut = setOf("workspaceId"),
                        said = mapOf(
                            "name" to "What it is called in the workspace.",
                            "address" to "Its address: the URL its MCP endpoint answers at.",
                            "secretVariableId" to SECRET_REFERENCE,
                            "headers" to HEADERS_SAID,
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = SET_MODEL_LIMITS,
                    description = "Sets a model's quotas, throttle and answer time limit, as its page's Quotas and Limits " +
                        "and Throttle cards do. What is left out stays as it is; a null takes that limit off - or, on a " +
                        "throttle, goes back to the provider's. ${OrknuxTools.MODELS} answers them under the same names.",
                    parameters = listOf(
                        ToolParameterSpec("model", "Which model: its name or id, from ${OrknuxTools.MODELS}.", required = true),
                    ) + limitParameters(leaveOut = emptySet()),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_MODEL_PROVIDER,
                    description = "Adds a model provider to this workspace, as the Models page's Add Provider does: " +
                        "where its models are reached, and the key they are reached with - given here, stored " +
                        "encrypted, and never answered back. Nothing is called by adding it. Then add its models " +
                        "with $CREATE_MODEL.",
                    parameters = parametersOf(
                        PROVIDER_INPUT,
                        leaveOut = setOf("workspaceId"),
                        said = mapOf(
                            "name" to "What it is called in the workspace.",
                            "endpoint" to "Its base URL, as the provider documents it.",
                            "type" to "Which kind of provider it is; left out, OPENAI.",
                            "authMethod" to "How it signs in; left out, the type's own.",
                            "secretVariableId" to SECRET_REFERENCE,
                        ),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_MODEL,
                    description = "Adds a model to one of this workspace's providers, as the Models page's Add Model " +
                        "does, with its prices, limits and sampling settings. $MODEL_PROVIDERS lists the providers " +
                        "and ${OrknuxTools.MODELS} the models there are, under the names this takes.",
                    parameters = listOf(
                        ToolParameterSpec("provider", "The provider it is reached through: its name or its id, from $MODEL_PROVIDERS.", required = true),
                        ToolParameterSpec("providerModel", "The model's id at the provider, as its API names it: gpt-4.1, claude-sonnet-4-5.", required = true),
                    ) + parametersOf(
                        MODEL_INPUT,
                        leaveOut = setOf("providerId", "modelId"),
                        said = mapOf(
                            "name" to "What it is called in the workspace.",
                            "kind" to "What it does; left out, CHAT.",
                            "contextWindow" to "How many tokens it reads at once.",
                            "maxOutput" to "The most tokens it may answer with.",
                        ),
                    ) + limitParameters(leaveOut = fieldNames(MODEL_INPUT)) + ToolParameterSpec(
                        "enabled",
                        "Whether it may be used; left out, it may.",
                        required = false,
                        schema = mapOf("type" to "boolean"),
                    ),
                ),
            )
            add(
                ToolSpec(
                    name = CREATE_FUNCTION,
                    description = "Makes a function in this workspace, as the Functions page's New does - code, " +
                        "parameters and all - and answers where to open it. `orknux_function` answers a function " +
                        "under the names this takes. Left without code, it starts from a stub that runs.",
                    parameters = listOf(
                        ToolParameterSpec("name", "What it is called: a JavaScript identifier, unique in the workspace.", required = true),
                        ToolParameterSpec("description", "One line on what it does.", required = false),
                        ToolParameterSpec(
                            "language",
                            "typescript or python; left out, typescript.",
                            required = false,
                            schema = mapOf("type" to "string", "enum" to listOf("typescript", "python")),
                        ),
                        ToolParameterSpec(
                            "code",
                            "Its source: TypeScript, or Python. What its declaration takes has to match `parameters` " +
                                "and then `externals`, in that order.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "javascript",
                            "For TypeScript, the JavaScript it compiles to - which is what runs - as `orknux_function` " +
                                "answers it. Required with TypeScript code; not taken with Python.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "returns",
                            "What it gives back; left out, MAP.",
                            required = false,
                            schema = mapOf("type" to "string", "enum" to ValueType.entries.map { it.name }),
                        ),
                        ToolParameterSpec("returnedObject", "With returns OBJECT: which of the workspace's objects, by name.", required = false),
                        ToolParameterSpec(
                            "parameters",
                            "What it takes, in order: each {\"name\", \"type\"} and, for type OBJECT, \"object\" - one of the workspace's objects, by name.",
                            required = false,
                            schema = mapOf(
                                "type" to "array",
                                "items" to mapOf(
                                    "type" to "object",
                                    "properties" to mapOf(
                                        "name" to mapOf("type" to "string"),
                                        "type" to mapOf("type" to "string", "enum" to ValueType.entries.map { it.name }),
                                        "object" to mapOf("type" to "string"),
                                    ),
                                    "required" to listOf("name", "type"),
                                ),
                            ),
                        ),
                        ToolParameterSpec(
                            "externals",
                            "The workspace variables it is handed after its parameters, in order: each as Catalog/Name, a " +
                                "name or an id, or as `orknux_function` answers it.",
                            required = false,
                        ),
                        ToolParameterSpec(
                            "imports",
                            "The workspace's other functions it calls: each {\"function\": its name, \"name\": what the code calls it}.",
                            required = false,
                            schema = NAMED_LIST("function"),
                        ),
                        ToolParameterSpec(
                            "libraries",
                            "The installation's libraries it uses: each {\"library\": its name or key, \"name\": what the code calls it}.",
                            required = false,
                            schema = NAMED_LIST("library"),
                        ),
                    ),
                ),
            )
        }
    }

    fun handles(name: String): Boolean = name in NAMES

    /** One call, answered as JSON; a refusal is thrown and said by [OrknuxTools]. Run inside the scope's workspace. */
    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        return when (name) {
            MODEL_PROVIDERS -> providers(scope)
            CONNECTIONS -> connectionList(scope)
            CREATE_MODEL_PROVIDER -> createProvider(scope, node)
            CREATE_MODEL -> createModel(scope, node)
            CREATE_FUNCTION -> createFunction(scope, node)
            VARIABLES -> variableList(scope)
            OBJECTS -> objectList(scope)
            MCP_SERVERS -> mcpServerList(scope)
            CREATE_VARIABLE_CATALOG -> createCatalog(scope, node)
            CREATE_VARIABLE -> createVariable(scope, node)
            CREATE_OBJECT -> createObject(scope, node)
            CREATE_MCP_SERVER -> createMcpServer(scope, node)
            SET_MODEL_LIMITS -> setModelLimits(scope, node)
            else -> refuse("There is no tool called $name")
        }
    }

    // ---- Model providers and models ----

    private fun providers(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "providers" to models.providers(scope.workspaceId).map { provider ->
                linkedMapOf<String, Any?>("id" to provider.id) +
                    echoed(provider, PROVIDER_INPUT, leaveOut = setOf("workspaceId"), writeOnly = setOf("secret")) +
                    mapOf(
                        "status" to provider.status.name,
                        "url" to link("/workspace/${scope.workspaceId}/models/providers/${provider.id}"),
                    )
            },
        ),
    )

    private fun createProvider(scope: OrknuxScope, node: JsonNode): String {
        val raw = raw(scope, node, PROVIDER_INPUT, leaveOut = setOf("workspaceId")) + ("workspaceId" to scope.workspaceId)
        val made = modelApi.createModelProvider(bind(CreateProviderInput::class.java, raw))
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "type" to made.type.name,
                "endpoint" to made.endpoint,
                // Whether a key is kept, and never the key: it was written, and is not read back.
                "secretSet" to made.secretSet,
                "secretVariable" to reference(made.secretVariableCatalog, made.secretVariableName),
                "url" to link("/workspace/${scope.workspaceId}/models/providers/${made.id}"),
                "note" to "Added, not checked: the Models page's Test calls it. Add its models with $CREATE_MODEL.",
            ),
        )
    }

    /**
     * Every setting [CREATE_MODEL] takes, read off [model] under the name the
     * tool takes it by - for `orknux_models`, so what it lists can be made again.
     */
    fun modelSettings(model: LlmModelView): Map<String, Any?> =
        echoed(model, MODEL_INPUT, leaveOut = setOf("providerId", "modelId"), writeOnly = emptySet()) +
            echoed(model, QUOTAS_INPUT, leaveOut = emptySet(), writeOnly = emptySet()) +
            echoed(model, THROTTLE_INPUT, leaveOut = emptySet(), writeOnly = emptySet())

    /**
     * The Quotas and Limits card's fields and the Throttle card's, as tool
     * parameters - less [leaveOut], which a create already takes by its own input.
     */
    private fun limitParameters(leaveOut: Set<String>): List<ToolParameterSpec> =
        parametersOf(QUOTAS_INPUT, leaveOut = leaveOut) + parametersOf(THROTTLE_INPUT, leaveOut = leaveOut)

    private fun fieldNames(input: String): Set<String> = fields(input).map { it.name }.toSet()

    /**
     * The model's quotas and throttle as [node] gives them, through the model
     * page's own two saves: each card is saved whole, so what [node] leaves out
     * is read off [model] as it stands, and a null given takes that one off.
     * [skip] names fields a caller has already applied; [cleared] says whether
     * a null given means "take it off" (a set) or "nothing said" (a create).
     */
    private fun applyLimits(scope: OrknuxScope, model: LlmModelView, node: JsonNode, skip: Set<String>, cleared: Boolean): LlmModelView {
        var held = model
        for (input in listOf(QUOTAS_INPUT, THROTTLE_INPUT)) {
            val given = raw(scope, node, input, leaveOut = skip).let { if (cleared) it else it.filterValues { value -> value != null } }
            if (given.isEmpty()) continue
            val now = echoed(held, input, leaveOut = emptySet(), writeOnly = emptySet())
            val whole = (now + given).filterValues { it != null }
            held = if (input == QUOTAS_INPUT) {
                modelApi.updateModelQuotas(held.id, bind(io.mszymanski.orknux.server.model.ModelQuotasArgs::class.java, whole))
            } else {
                modelApi.updateModelThrottle(held.id, bind(io.mszymanski.orknux.server.model.ModelThrottleArgs::class.java, whole))
            }
        }
        return held
    }

    private fun setModelLimits(scope: OrknuxScope, node: JsonNode): String {
        val which = said(node, "model") ?: return refuse("Which model? Give its name or id, from ${OrknuxTools.MODELS}.")
        val all = models.models(scope.workspaceId)
        val model = all.firstOrNull { it.id.toString() == which } ?: all.filter { it.name.equals(which, ignoreCase = true) }.let { named ->
            when (named.size) {
                0 -> return refuse("There is no model called $which here - ${OrknuxTools.MODELS} lists them")
                1 -> named.single()
                else -> return refuse("More than one model is called $which; give its id")
            }
        }
        val limits = fieldNames(QUOTAS_INPUT) + fieldNames(THROTTLE_INPUT)
        if (limits.none { node.has(toolName(it)) }) {
            return refuse("Nothing to set: give one or more of " + limits.joinToString(", "))
        }
        val set = applyLimits(scope, model, node, skip = emptySet(), cleared = true)
        return mapper.writeValueAsString(
            linkedMapOf<String, Any?>("model" to set.name, "id" to set.id) +
                echoed(set, QUOTAS_INPUT, leaveOut = emptySet(), writeOnly = emptySet()) +
                echoed(set, THROTTLE_INPUT, leaveOut = emptySet(), writeOnly = emptySet()) +
                mapOf("url" to link("/workspace/${scope.workspaceId}/models/${set.id}")),
        )
    }

    private fun createModel(scope: OrknuxScope, node: JsonNode): String {
        val asked = said(node, "provider") ?: return refuse("Which provider? Give its name or id, from $MODEL_PROVIDERS.")
        val held = models.providers(scope.workspaceId)
        val provider = held.firstOrNull { it.id.toString() == asked } ?: held.filter { it.name.equals(asked, ignoreCase = true) }.let { named ->
            when (named.size) {
                0 -> return refuse("There is no provider called $asked here - $MODEL_PROVIDERS lists them")
                1 -> named.single()
                else -> return refuse("More than one provider is called $asked; give its id")
            }
        }
        val providerModel = said(node, "providerModel") ?: return refuse("Which model at the provider? Give providerModel, as its API names it.")
        val raw = raw(scope, node, MODEL_INPUT, leaveOut = setOf("providerId", "modelId")) +
            mapOf("providerId" to provider.id, "modelId" to providerModel)
        // Bound before anything is made, so a limit that cannot be read refuses the whole call.
        val enabled = node.get("enabled")?.takeUnless { it.isNull }?.let { given ->
            if (given.isBoolean) given.booleanValue() else textOf(given)?.toBooleanStrictOrNull() ?: return refuse("enabled is true or false")
        }
        val inModel = fieldNames(MODEL_INPUT)
        for (input in listOf(QUOTAS_INPUT, THROTTLE_INPUT)) raw(scope, node, input, leaveOut = inModel)
        val created = modelApi.createModel(bind(CreateModelInput::class.java, raw))
        // The answer time limit and the throttle are the page's other two cards, saved by their own mutations.
        applyLimits(scope, created, node, skip = inModel, cleared = false)
        val made = if (enabled == false) modelApi.setModelEnabled(created.id, false) else created
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "provider" to made.providerName,
                "providerModel" to made.modelId,
                "kind" to made.kind.name,
                "url" to link("/workspace/${scope.workspaceId}/models/${made.id}"),
            ),
        )
    }

    // ---- Connections ----

    private fun connectionList(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "connections" to connections.workspaceConnections(scope.workspaceId).map { connection ->
                linkedMapOf<String, Any?>("id" to connection.id) + connectionSettings(scope, connection) + mapOf(
                    // Following an installation default rather than its own address: made again, it is the workspace's own.
                    "inherited" to connection.inherited,
                    "status" to connection.status.name,
                    "page" to link("/workspace/${scope.workspaceId}/integrations/connections/${connection.id}"),
                )
            },
        ),
    )

    /** What [OrknuxTools.CREATE_CONNECTION] takes, read off [connection] under the tool's own names; no credential. */
    private fun connectionSettings(scope: OrknuxScope, connection: WorkspaceConnectionView): Map<String, Any?> {
        val settings = echoed(
            connection,
            CONNECTION_INPUT,
            leaveOut = setOf("workspaceId", "headers"),
            writeOnly = CONNECTION_SECRETS,
            spelt = CONNECTION_SPELT.entries.associate { (tool, input) -> input to tool },
        )
        return settings + ("headers" to headersOf(scope.workspaceId, connection.headers))
    }

    /** Headers as a create takes them: a name, and a value or the workspace secret it reads, as Catalog/Name. */
    private fun headersOf(workspaceId: Long, headers: List<io.mszymanski.orknux.connector.connection.HttpHeaderView>): List<Map<String, Any?>> {
        val named = if (headers.any { it.variableId != null }) variableNames(workspaceId) else emptyMap()
        return headers.map { header ->
            buildMap {
                put("name", header.name)
                // A header reading a workspace secret is named by it; its value is that secret's, and is not here.
                if (header.variableId != null) put("variable", named[header.variableId]) else put("value", header.value)
            }
        }
    }

    /** The settings [OrknuxTools.CREATE_CONNECTION] takes beyond the ones it spells by hand, read off the schema. */
    fun connectionParameters(): List<ToolParameterSpec> = parametersOf(
        CONNECTION_INPUT,
        leaveOut = setOf("workspaceId") + CONNECTION_SPELT.values + CONNECTION_HAND_SPELT,
        said = CONNECTION_REFERENCES.associateWith { SECRET_REFERENCE } + mapOf(
            "headers" to HEADERS_SAID,
        ),
    )

    /**
     * Those same settings as [arguments] gave them, keyed as the input names
     * them, for the tool to lay its own beside and bind with [bind].
     */
    fun connectionRaw(scope: OrknuxScope, arguments: String): Map<String, Any?> {
        val node = mapper.readTree(arguments.ifBlank { "{}" })
        return raw(scope, node, CONNECTION_INPUT, leaveOut = setOf("workspaceId") + CONNECTION_SPELT.values + CONNECTION_HAND_SPELT)
    }

    // ---- Functions ----

    /**
     * What `orknux_function` adds so that a function can be made again with
     * [CREATE_FUNCTION]: the JavaScript a TypeScript function runs as, what it
     * imports, and its workspace variables named as Catalog/Name.
     */
    fun functionSettings(function: WorkflowFunction): Map<String, Any?> {
        val named = function.workspaceId?.let(::variableNames).orEmpty()
        val imported = functions.findAllById(function.imports.map { it.importedId }).associate { it.id to it.name }
        val used = libraries.findAllById(function.libraries.map { it.importedId }).associate { it.id to it.name }
        return mapOf(
            "javascript" to function.source.takeIf { function.language == CodeLanguage.TYPESCRIPT && function.typescript != null },
            "imports" to function.imports.map { mapOf("function" to imported[it.importedId], "name" to it.importName) },
            "libraries" to function.libraries.map { mapOf("library" to used[it.importedId], "name" to it.importName) },
            // What `externals` already said of each - its name and type - and which workspace secret it is, as Catalog/Name.
            "externals" to variables.findAllById(function.externals.map { it.variableId }).associateBy { it.id }.let { held ->
                function.externals.mapNotNull { external ->
                    held[external.variableId]?.let { mapOf("name" to it.name, "type" to it.type.name, "variable" to named[it.id]) }
                }
            },
        )
    }

    private fun createFunction(scope: OrknuxScope, node: JsonNode): String {
        val name = said(node, "name") ?: return refuse("What is the function called? Give it a name.")
        val language = when (val asked = said(node, "language")?.lowercase()) {
            null, "typescript", "ts", "javascript", "js" -> CodeLanguage.TYPESCRIPT
            "python", "py" -> CodeLanguage.PYTHON
            else -> return refuse("There is no language called $asked; it is typescript or python")
        }
        val code = said(node, "code")
        val javascript = said(node, "javascript")
        if (language == CodeLanguage.TYPESCRIPT && code != null && javascript == null) {
            return refuse(
                "TypeScript code comes with the JavaScript it compiles to, as `javascript` - that is what runs, and " +
                    "orknux_function answers both. Or leave the code out, and the function starts from a stub that runs.",
            )
        }
        val returns = said(node, "returns")?.let { asked ->
            ValueType.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: return refuse("There is no return type called $asked; it is one of " + ValueType.entries.joinToString(", ") { it.name })
        }
        val params = items(node, "parameters").map { item ->
            val parameter = said(item, "name") ?: return refuse("Every parameter needs a name")
            val typed = said(item, "type") ?: return refuse("Parameter $parameter needs a type")
            val type = ValueType.entries.firstOrNull { it.name.equals(typed, ignoreCase = true) }
                ?: return refuse("There is no parameter type called $typed; it is one of " + ValueType.entries.joinToString(", ") { it.name })
            // The read answers a parameter's object as its whole shape; its name is what is needed.
            val shape = item.get("object")?.let { if (it.isObject) said(it, "name") else textOf(it) }
            FunctionParamInput(parameter, type, shape?.let { objectId(scope, it) })
        }
        val input = CreateFunctionInput(
            workspaceId = scope.workspaceId,
            name = name,
            description = said(node, "description"),
            language = language,
            // Python's code is one text in both columns; TypeScript's is the pair.
            source = if (language == CodeLanguage.PYTHON) code else javascript,
            typescript = code,
            returnType = returns,
            returnObjectId = said(node, "returnedObject")?.let { objectId(scope, it) },
            params = params,
            // Each as a name, or as `orknux_function` answers it: {name, type, variable}.
            externalVariableIds = items(node, "externals").map { item ->
                val asked = (if (item.isObject) said(item, "variable") ?: said(item, "name") else textOf(item))
                    ?: return refuse("Every external names its workspace variable")
                variableId(scope.workspaceId, asked)
            },
            imports = items(node, "imports").map { item ->
                ScriptImportInput(functionId(scope, said(item, "function") ?: return refuse("Every import names its function")), said(item, "name") ?: return refuse("Every import says what the code calls it"))
            },
            libraries = items(node, "libraries").map { item ->
                val asked = said(item, "library") ?: return refuse("Every library import names its library")
                val library = libraries.findAll().firstOrNull { it.key.equals(asked, ignoreCase = true) || it.name.equals(asked, ignoreCase = true) || it.id.toString() == asked }
                    ?: return refuse("There is no library called $asked on this server")
                ScriptLibraryImportInput(requireNotNull(library.id), said(item, "name") ?: return refuse("Every library import says what the code calls it"))
            },
        )
        val made = functionApi.createFunction(input)
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "url" to link("/workspace/${scope.workspaceId}/functions/${made.id}"),
            ),
        )
    }

    /** One of the workspace's objects - or a plugin's, which every workspace has - by name or id. */
    private fun objectId(scope: OrknuxScope, asked: String): Long =
        objects.findByWorkspaceIdAndName(scope.workspaceId, asked)?.id
            ?: objects.findByPluginIdIsNotNull().firstOrNull { it.name == asked }?.id
            ?: asked.toLongOrNull()?.let { id -> objects.findByIdOrNull(id)?.takeIf { it.workspaceId == scope.workspaceId || it.pluginId != null }?.id }
            ?: throw SetupRefused("There is no object called $asked in this workspace; it has to be made first")

    private fun functionId(scope: OrknuxScope, asked: String): Long =
        (
            functions.findByWorkspaceIdAndName(scope.workspaceId, asked)
                ?: functions.findByScopeAndName(FunctionScope.PLUGIN, asked)
                ?: functions.findByScopeAndName(FunctionScope.EMBEDDED, asked)
            )?.id
            ?: throw SetupRefused("There is no function called $asked to import; make it first")

    // ---- Variables ----

    private fun variableList(scope: OrknuxScope): String {
        val held = catalogs.findByWorkspaceIdOrderByNameAsc(scope.workspaceId)
        val catalogNames = held.associate { it.id to it.name }
        return mapper.writeValueAsString(
            mapOf(
                "catalogs" to held.map { mapOf("name" to it.name, "id" to it.id) },
                "variables" to variables.findByWorkspaceId(scope.workspaceId)
                    .sortedWith(compareBy({ catalogNames[it.catalogId].orEmpty().lowercase() }, { it.name.lowercase() }))
                    .map { variable ->
                        linkedMapOf<String, Any?>("id" to variable.id, "catalog" to catalogNames[variable.catalogId]) +
                            echoed(variable, VARIABLE_INPUT, leaveOut = setOf("workspaceId", "catalogId", "value"), writeOnly = emptySet()) +
                            // The page's own rule: a value is read with the list, a secret never is.
                            (if (variable.kind == io.mszymanski.orknux.server.variable.VariableKind.VALUE) mapOf("value" to variable.value) else emptyMap()) +
                            mapOf(
                                "valueSet" to !variable.value.isNullOrEmpty(),
                                "syncedFrom" to variable.syncedFrom?.toString(),
                            )
                    },
                "url" to link("/workspace/${scope.workspaceId}/variables"),
            ),
        )
    }

    private fun createCatalog(scope: OrknuxScope, node: JsonNode): String {
        val name = said(node, "name") ?: return refuse("What is the catalog called? Give it a name.")
        val made = variableApi.createVariableCatalog(scope.workspaceId, name)
        return mapper.writeValueAsString(
            mapOf("created" to made.name, "id" to made.id, "url" to link("/workspace/${scope.workspaceId}/variables")),
        )
    }

    private fun createVariable(scope: OrknuxScope, node: JsonNode): String {
        val catalog = said(node, "catalog") ?: return refuse("Which catalog holds it? Give the catalog's name; one is made if there is none.")
        val raw = raw(scope, node, VARIABLE_INPUT, leaveOut = setOf("workspaceId", "catalogId")) + ("workspaceId" to scope.workspaceId)
        // Bound before a catalog is made for it, so arguments that cannot be read leave nothing behind.
        bind(io.mszymanski.orknux.server.variable.CreateVariableInput::class.java, raw + ("catalogId" to 0L))
        val held = catalogs.findByWorkspaceIdOrderByNameAsc(scope.workspaceId).firstOrNull { it.name.equals(catalog.trim(), ignoreCase = true) }
        val madeCatalog = if (held == null) variableApi.createVariableCatalog(scope.workspaceId, catalog) else null
        val made = try {
            variableApi.createVariable(
                bind(io.mszymanski.orknux.server.variable.CreateVariableInput::class.java, raw + ("catalogId" to (held?.id ?: madeCatalog?.id))),
            )
        } catch (failure: Exception) {
            // A variable that could not be made is not a reason to have made a catalog.
            madeCatalog?.let { runCatching { variableApi.deleteVariableCatalog(it.id) } }
            throw failure
        }
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "catalog" to made.catalogName,
                "catalogMade" to (madeCatalog != null),
                "type" to made.type.name,
                "kind" to made.kind.name,
                // Whether a value is kept, and never a secret's value: it was written, and is not read back.
                "valueSet" to made.valueSet,
                "url" to link("/workspace/${scope.workspaceId}/variables"),
            ),
        )
    }

    // ---- Objects ----

    private fun objectList(scope: OrknuxScope): String {
        val own = objects.findByWorkspaceId(scope.workspaceId)
        val names = (own + objects.findByPluginIdIsNotNull()).associate { it.id to it.name }
        val views = own.mapNotNull { held -> objectApi.workflowObject(requireNotNull(held.id)) }.sortedBy { it.name.lowercase() }
        return mapper.writeValueAsString(
            mapOf(
                "objects" to madeInOrder(views).map { view ->
                    mapOf(
                        "id" to view.id,
                        "name" to view.name,
                        "description" to view.description,
                        "properties" to propertiesOf(view.properties, names),
                        "url" to link("/workspace/${scope.workspaceId}/objects/${view.id}"),
                    )
                },
            ),
        )
    }

    /**
     * [views] with every object after the objects it points at, so they can be
     * made one after another. Objects that point at each other in a ring
     * cannot be: each is listed once, where the ring was entered.
     */
    private fun madeInOrder(views: List<io.mszymanski.orknux.server.obj.ObjectView>): List<io.mszymanski.orknux.server.obj.ObjectView> {
        val byId = views.associateBy { it.id }
        fun pointsAt(properties: List<io.mszymanski.orknux.server.obj.ObjectPropertyView>?): List<Long> =
            properties.orEmpty().flatMap { listOfNotNull(it.refObjectId) + pointsAt(it.properties) }
        val ordered = LinkedHashMap<Long, io.mszymanski.orknux.server.obj.ObjectView>()
        val entered = mutableSetOf<Long>()
        fun visit(view: io.mszymanski.orknux.server.obj.ObjectView) {
            if (!entered.add(view.id)) return
            pointsAt(view.properties).mapNotNull(byId::get).forEach(::visit)
            ordered[view.id] = view
        }
        views.forEach(::visit)
        return ordered.values.toList()
    }

    /** An object's fields as [CREATE_OBJECT] takes them: a reference by the name of what it points at. */
    private fun propertiesOf(properties: List<io.mszymanski.orknux.server.obj.ObjectPropertyView>, names: Map<Long?, String>): List<Map<String, Any?>> =
        properties.map { property ->
            buildMap {
                put("name", property.name)
                put("kind", property.kind.name)
                property.refObjectId?.let { put("object", names[it]) }
                property.elementKind?.let { put("elementKind", it.name) }
                property.description?.let { put("description", it) }
                property.properties?.let { put("properties", propertiesOf(it, names)) }
            }
        }

    private fun createObject(scope: OrknuxScope, node: JsonNode): String {
        val name = said(node, "name") ?: return refuse("What is the object called? Give it a name.")
        val made = objectApi.createObject(
            io.mszymanski.orknux.server.obj.CreateObjectInput(
                workspaceId = scope.workspaceId,
                name = name,
                description = said(node, "description"),
                properties = items(node, "properties").map { propertyInput(scope, it) },
            ),
        )
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "properties" to made.propertyCount,
                "url" to link("/workspace/${scope.workspaceId}/objects/${made.id}"),
            ),
        )
    }

    private fun propertyInput(scope: OrknuxScope, item: JsonNode): io.mszymanski.orknux.server.obj.ObjectPropertyInput {
        val name = said(item, "name") ?: throw SetupRefused("Every field needs a name")
        fun kindOf(field: String): io.mszymanski.orknux.server.obj.PropertyKind? = said(item, field)?.let { asked ->
            io.mszymanski.orknux.server.obj.PropertyKind.entries.firstOrNull { it.name.equals(asked, ignoreCase = true) }
                ?: throw SetupRefused("There is no $field called $asked; it is one of ${PROPERTY_KINDS.joinToString()}")
        }
        val kind = kindOf("kind") ?: throw SetupRefused("Field $name needs a kind: one of ${PROPERTY_KINDS.joinToString()}")
        return io.mszymanski.orknux.server.obj.ObjectPropertyInput(
            name = name,
            kind = kind,
            refObjectId = (said(item, "object") ?: said(item, "refObjectId"))?.let { objectId(scope, it) },
            elementKind = kindOf("elementKind"),
            description = said(item, "description"),
            properties = item.get("properties")?.takeUnless { it.isNull }?.let { items(item, "properties").map { inner -> propertyInput(scope, inner) } },
        )
    }

    // ---- MCP servers ----

    private fun mcpServerList(scope: OrknuxScope): String = mapper.writeValueAsString(
        mapOf(
            "servers" to mcpServerApi.mcpServers(scope.workspaceId).map { server ->
                linkedMapOf<String, Any?>("id" to server.id) +
                    echoed(server, MCP_INPUT, leaveOut = setOf("workspaceId", "headers"), writeOnly = setOf("secret")) +
                    mapOf(
                        "headers" to headersOf(scope.workspaceId, server.headers),
                        "reachable" to server.reachable,
                        "url" to link("/workspace/${scope.workspaceId}/integrations/servers/${server.id}"),
                    )
            },
        ),
    )

    private fun createMcpServer(scope: OrknuxScope, node: JsonNode): String {
        val raw = raw(scope, node, MCP_INPUT, leaveOut = setOf("workspaceId")) + ("workspaceId" to scope.workspaceId)
        val made = mcpServerApi.createMcpServer(bind(io.mszymanski.orknux.connector.connection.CreateMcpServerInput::class.java, raw.filterValues { it != null }))
        return mapper.writeValueAsString(
            mapOf(
                "created" to made.name,
                "id" to made.id,
                "address" to made.address,
                // Whether a credential is kept, and never the credential: it was written, and is not read back.
                "secretSet" to made.secretSet,
                "secretVariable" to reference(made.secretVariableCatalog, made.secretVariableName),
                "url" to link("/workspace/${scope.workspaceId}/integrations/servers/${made.id}"),
                "note" to "Added, not checked: its page's Check calls it. An agent reaches it once it is granted on the agent's page.",
            ),
        )
    }

    // ---- Workspace secrets, by name ----

    /** Every variable of the workspace as Catalog/Name, by id. */
    fun variableNames(workspaceId: Long): Map<Long?, String> {
        val catalogNames = catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).associate { it.id to it.name }
        return variables.findByWorkspaceId(workspaceId).associate { it.id to requireNotNull(reference(catalogNames[it.catalogId], it.name)) }
    }

    /**
     * A workspace variable named as a read answers it - Catalog/Name - or by
     * its name alone where only one has it, or by id. Whether it may be read
     * from (a SECRET, this workspace's) is the save's to say, not this.
     */
    fun variableId(workspaceId: Long, asked: String): Long {
        val wanted = asked.trim()
        val all = variables.findByWorkspaceId(workspaceId)
        val names = variableNames(workspaceId)
        all.firstOrNull { names[it.id].equals(wanted, ignoreCase = true) }?.let { return requireNotNull(it.id) }
        val byName = all.filter { it.name.equals(wanted, ignoreCase = true) }
        if (byName.size == 1) return requireNotNull(byName.single().id)
        if (byName.size > 1) throw SetupRefused("More than one variable is called $wanted; name it as Catalog/Name")
        wanted.toLongOrNull()?.let { id -> all.firstOrNull { it.id == id }?.let { return id } }
        throw SetupRefused("There is no variable called $wanted in this workspace; it has to be made first")
    }

    // ---- Read off the schema ----

    private fun fields(input: String): List<graphql.schema.GraphQLInputObjectField> =
        (graphQl.schema().getType(input) as graphql.schema.GraphQLInputObjectType).fields

    /**
     * An input type's fields as tool parameters, under the tool's names: a
     * `…VariableId` is taken as `…Variable`, by name, since an id means nothing
     * on another server.
     */
    fun parametersOf(input: String, leaveOut: Set<String>, said: Map<String, String> = emptyMap()): List<ToolParameterSpec> =
        fields(input).filter { it.name !in leaveOut }.map { field ->
            val reference = field.name.endsWith(VARIABLE_ID)
            ToolParameterSpec(
                toolName(field.name),
                said[field.name] ?: if (reference) SECRET_REFERENCE else field.description?.trim()?.replace(Regex("\\s+"), " ").orEmpty(),
                required = field.type is graphql.schema.GraphQLNonNull,
                schema = if (reference) null else inputSchemaOf(field.type),
            )
        }

    /**
     * The fields of [input] that [node] gave, keyed as the input names them and
     * shaped as the API binds them: an enum matched whatever its case, a list
     * or an object sent as the text of one read as one, a secret named by
     * Catalog/Name turned into its id.
     */
    fun raw(scope: OrknuxScope, node: JsonNode, input: String, leaveOut: Set<String>): Map<String, Any?> = buildMap {
        for (field in fields(input)) {
            if (field.name in leaveOut) continue
            val given = node.get(toolName(field.name)) ?: continue
            put(field.name, valueOf(scope, field.name, given, field.type))
        }
    }

    private fun valueOf(scope: OrknuxScope, field: String, given: JsonNode, type: graphql.schema.GraphQLInputType): Any? {
        if (given.isNull) return null
        if (field.endsWith(VARIABLE_ID) || field == "variableId") return variableId(scope.workspaceId, textOf(given) ?: return null).toString()
        return when (type) {
            is graphql.schema.GraphQLNonNull -> valueOf(scope, field, given, type.wrappedType as graphql.schema.GraphQLInputType)
            is graphql.schema.GraphQLList -> {
                val items = structured(given)
                val element = type.wrappedType as graphql.schema.GraphQLInputType
                if (items.isArray) items.values().map { valueOf(scope, field, it, element) } else listOf(valueOf(scope, field, items, element))
            }
            is graphql.schema.GraphQLInputObjectType -> {
                val shape = structured(given)
                if (!shape.isObject) throw SetupRefused("$field has to be an object")
                buildMap {
                    for (inner in type.fields) {
                        // A secret reference inside, as a header's, is taken by its tool name too: "variable".
                        val value = shape.get(inner.name) ?: shape.get(toolName(inner.name)) ?: continue
                        put(inner.name, valueOf(scope, inner.name, value, inner.type))
                    }
                    // A header reading a workspace secret has no value of its own, and the input still asks for one.
                    if (get("variableId") != null && "value" !in this && type.getField("value") != null) put("value", "")
                }
            }
            is graphql.schema.GraphQLEnumType -> {
                val asked = textOf(given) ?: return null
                type.values.firstOrNull { it.name.equals(asked.trim(), ignoreCase = true) }?.name
                    ?: throw SetupRefused("There is no $field called $asked; it is one of " + type.values.joinToString(", ") { it.name })
            }
            else -> mapper.convertValue(given, Any::class.java)
        }
    }

    /** [raw] bound by the binder the mutation itself binds with, so a value reaches the save converted as the API would convert it. */
    fun <T : Any> bind(type: Class<T>, raw: Map<String, Any?>): T = try {
        @Suppress("UNCHECKED_CAST")
        binder.bind(raw, false, org.springframework.core.ResolvableType.forClass(type)) as T
    } catch (failure: Exception) {
        throw SetupRefused(failure.message?.lineSequence()?.firstOrNull() ?: "Those settings cannot be read")
    }

    /**
     * Every field of [input] read off [view] under the tool's name for it: a
     * [writeOnly] field as whether it is set, never its value; a secret
     * reference as the Catalog/Name it reads.
     */
    fun echoed(
        view: Any,
        input: String,
        leaveOut: Set<String>,
        writeOnly: Set<String>,
        spelt: Map<String, String> = emptyMap(),
    ): Map<String, Any?> {
        val properties = view::class.memberProperties.associateBy { it.name }
        fun read(name: String): Any? = properties[name]?.getter?.call(view)
        return buildMap {
            for (field in fields(input)) {
                val name = field.name
                when {
                    name in leaveOut -> Unit
                    name in writeOnly -> if (properties.containsKey("${name}Set")) put("${name}Set", read("${name}Set"))
                    name.endsWith(VARIABLE_ID) -> {
                        val base = name.removeSuffix("Id")
                        put(toolName(name), reference(read("${base}Catalog") as String?, read("${base}Name") as String?))
                    }
                    properties.containsKey(name) -> put(spelt[name] ?: name, read(name).let { if (it is Enum<*>) it.name else it })
                }
            }
        }
    }

    private fun reference(catalog: String?, name: String?): String? = name?.let { if (catalog == null) it else "$catalog/$it" }

    // ---- Reading what was given ----

    /** A value a model may have sent as the text of a list or an object, read as one. */
    private fun structured(given: JsonNode): JsonNode {
        if (!given.isString) return given
        val text = given.stringValue().trim()
        if (!text.startsWith("[") && !text.startsWith("{")) return given
        return runCatching { mapper.readTree(text) }.getOrElse { throw SetupRefused("That is not JSON: ${text.take(60)}") }
    }

    private fun textOf(node: JsonNode): String? = when {
        node.isString -> node.stringValue().trim().ifEmpty { null }
        node.isNumber || node.isBoolean -> node.asString()
        else -> null
    }

    private fun said(node: JsonNode, name: String): String? = node.get(name)?.let(::textOf)

    private fun items(node: JsonNode, name: String): List<JsonNode> {
        val given = node.get(name)?.takeUnless { it.isNull }?.let(::structured) ?: return emptyList()
        return if (given.isArray) given.values().toList() else listOf(given)
    }

    private fun link(path: String): String =
        io.mszymanski.orknux.server.chat.LinkTools.absolute(
            address.base().ifEmpty { web.allowedOrigins.firstOrNull()?.trimEnd('/').orEmpty() },
            path,
        )

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    /** A call that cannot be done as asked, said in words by [OrknuxTools]. */
    class SetupRefused(message: String) : RuntimeException(message)

    companion object {
        const val MODEL_PROVIDERS = "orknux_model_providers"
        const val CONNECTIONS = "orknux_connections"
        const val CREATE_MODEL_PROVIDER = "orknux_create_model_provider"
        const val CREATE_MODEL = "orknux_create_model"
        const val CREATE_FUNCTION = "orknux_create_function"
        const val VARIABLES = "orknux_variables"
        const val CREATE_VARIABLE_CATALOG = "orknux_create_variable_catalog"
        const val CREATE_VARIABLE = "orknux_create_variable"
        const val OBJECTS = "orknux_objects"
        const val CREATE_OBJECT = "orknux_create_object"
        const val MCP_SERVERS = "orknux_mcp_servers"
        /** Adds an MCP server; starts hidden on every agent, as adding a connection does. */
        const val CREATE_MCP_SERVER = "orknux_create_mcp_server"
        const val SET_MODEL_LIMITS = "orknux_set_model_limits"

        private val WRITES = setOf(
            CREATE_MODEL_PROVIDER, CREATE_MODEL, CREATE_FUNCTION, CREATE_VARIABLE_CATALOG, CREATE_VARIABLE, CREATE_OBJECT,
            CREATE_MCP_SERVER, SET_MODEL_LIMITS,
        )
        val NAMES = setOf(MODEL_PROVIDERS, CONNECTIONS, VARIABLES, OBJECTS, MCP_SERVERS) + WRITES

        private const val PROVIDER_INPUT = "CreateModelProviderInput"
        private const val MODEL_INPUT = "CreateModelInput"
        private const val CONNECTION_INPUT = "CreateWorkspaceConnectionInput"
        private const val VARIABLE_INPUT = "CreateVariableInput"
        private const val MCP_INPUT = "CreateMcpServerInput"
        private const val QUOTAS_INPUT = "ModelQuotasInput"
        private const val THROTTLE_INPUT = "ModelThrottleInput"

        private val PROPERTY_KINDS = io.mszymanski.orknux.server.obj.PropertyKind.entries.map { it.name }

        /** One field of an object, as [CREATE_OBJECT] takes it; an OBJECT defined in place holds more of them. */
        private val PROPERTY_SCHEMA: Map<String, Any?> = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "name" to mapOf("type" to "string"),
                "kind" to mapOf("type" to "string", "enum" to PROPERTY_KINDS),
                "object" to mapOf("type" to "string"),
                "elementKind" to mapOf("type" to "string", "enum" to PROPERTY_KINDS),
                "description" to mapOf("type" to "string"),
                "properties" to mapOf("type" to "array", "items" to mapOf("type" to "object")),
            ),
            "required" to listOf("name", "kind"),
        )

        private const val HEADERS_SAID = "Headers every request carries: each {\"name\", \"value\"}, or {\"name\", \"variable\"} " +
            "for one read from a workspace secret, named as Catalog/Name, a name, or an id."

        private const val VARIABLE_ID = "VariableId"

        private const val SECRET_REFERENCE =
            "A workspace secret to read the credential from instead of keeping a copy, named as Catalog/Name, " +
                "by its name alone, or by id. Not together with the credential itself."

        /** A connection's credentials: written by a create, never answered by a read. */
        val CONNECTION_SECRETS = setOf("secret", "appToken", "userToken", "clientKey", "clientKeyPassword")

        /** What a connection's credentials read instead, where they read a workspace secret. */
        private val CONNECTION_REFERENCES = setOf(
            "secretVariableId", "appTokenVariableId", "userTokenVariableId",
            "clientCertificateVariableId", "clientKeyVariableId", "clientKeyPasswordVariableId",
        )

        /** The names orknux_create_connection has always taken a mail connection's settings by, and the input's for them. */
        val CONNECTION_SPELT = mapOf("username" to "smtpUsername", "from" to "smtpFrom", "port" to "smtpPort", "security" to "smtpSecurity")

        /** What orknux_create_connection has always spelt by hand under the input's own names. */
        private val CONNECTION_HAND_SPELT = setOf("name", "type", "url", "description", "authType", "secret", "appToken", "pluginType")

        /** `abcVariableId` as the tool takes it: `abcVariable`, by name. */
        private fun toolName(field: String): String = when {
            field.endsWith(VARIABLE_ID) -> field.removeSuffix("Id")
            field == "variableId" -> "variable"
            else -> field
        }

        @Suppress("FunctionName")
        private fun NAMED_LIST(what: String) = mapOf(
            "type" to "array",
            "items" to mapOf(
                "type" to "object",
                "properties" to mapOf(what to mapOf("type" to "string"), "name" to mapOf("type" to "string")),
                "required" to listOf(what, "name"),
            ),
        )

        /** A GraphQL input type as the JSON Schema a tool parameter declares, so an enum's values and a list's items reach the model. */
        fun inputSchemaOf(type: graphql.schema.GraphQLInputType): Map<String, Any?> = when (type) {
            is graphql.schema.GraphQLNonNull -> inputSchemaOf(type.wrappedType as graphql.schema.GraphQLInputType)
            is graphql.schema.GraphQLList -> mapOf("type" to "array", "items" to inputSchemaOf(type.wrappedType as graphql.schema.GraphQLInputType))
            is graphql.schema.GraphQLEnumType -> mapOf("type" to "string", "enum" to type.values.map { it.name })
            is graphql.schema.GraphQLInputObjectType -> mapOf(
                "type" to "object",
                "properties" to type.fields.associate { toolName(it.name) to (inputSchemaOf(it.type) + listOfNotNull(it.description?.let { d -> "description" to d.trim() })) },
            )
            is graphql.schema.GraphQLScalarType -> when (type.name) {
                "Boolean" -> mapOf("type" to "boolean")
                "Int" -> mapOf("type" to "integer")
                "Float" -> mapOf("type" to "number")
                else -> mapOf("type" to "string")
            }
            else -> mapOf("type" to "string")
        }
    }
}
