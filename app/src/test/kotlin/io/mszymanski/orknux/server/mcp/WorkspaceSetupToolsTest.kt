package io.mszymanski.orknux.server.mcp

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.feed.FeedSourceRepository
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.VariableType
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress

/**
 * A workspace's set-up, read on one server and made on another through the
 * `orknux_*` tools: model providers and models, connections, functions and
 * feed sources. Each is made, read back under the names its create takes, and
 * - for the ones that carry one - checked never to answer its credential. A
 * read in one workspace is handed as it stands to the create in another, which
 * is the copy somebody asked for.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceSetupToolsTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val sources: FeedSourceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val functions: io.mszymanski.orknux.server.action.WorkflowFunctionRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private val made = mutableListOf<Long>()

    private fun workspace() = requireNotNull(workspaces.save(Workspace(name = "setup-${System.nanoTime()}")).id).also { made += it }

    /**
     * Taken away again, functions first: a function handed a workspace secret
     * holds that variable by a key with no cascade, so a workspace left with
     * one could not be deleted by the next class's `deleteAll()` on SQLite.
     */
    @org.junit.jupiter.api.AfterEach
    fun clear() {
        functions.deleteAll(functions.findAll().filter { it.workspaceId in made })
        audit.deleteAll(audit.findAll().filter { it.workspaceId in made })
        workspaces.deleteAllById(made)
        made.clear()
    }

    private fun call(workspaceId: Long, name: String, arguments: Map<String, Any?> = emptyMap(), write: Boolean = true): JsonNode =
        mapper.readTree(tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = write), name, mapper.writeValueAsString(arguments)))

    private fun raw(workspaceId: Long, name: String, arguments: Map<String, Any?> = emptyMap()): String =
        tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = true), name, mapper.writeValueAsString(arguments))

    private fun messages(workspaceId: Long) = audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message }

    /** A workspace secret, in a catalog, for a credential to read instead of keeping a copy. */
    private fun secretVariable(workspaceId: Long, catalog: String, name: String): Long {
        val catalogId = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = catalog)).id)
        return requireNotNull(
            variables.save(
                WorkspaceVariable(workspaceId = workspaceId, catalogId = catalogId, name = name, type = VariableType.STRING, kind = VariableKind.SECRET, value = "from-the-variable"),
            ).id,
        )
    }

    /** Everything a read said about one thing, less what belongs to the server it was read on. */
    private fun portable(read: JsonNode, vararg drop: String): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        val all = mapper.convertValue(read, Map::class.java) as Map<String, Any?>
        return all.filterKeys { it !in drop.toSet() }.filterValues { it != null }
    }

    @Test
    fun `a provider is made with its key, which is stored and never answered, and read back under the names the create takes`() {
        val workspaceId = workspace()
        val made = raw(
            workspaceId,
            WorkspaceSetupTools.CREATE_MODEL_PROVIDER,
            mapOf("name" to "Luna", "type" to "openai", "endpoint" to "https://api.luna.invalid/v1", "secret" to "sk-never-again", "sendsReasoning" to true, "maxTools" to 64),
        )
        assertThat(made).doesNotContain("sk-never-again")
        val said = mapper.readTree(made)
        assertThat(said.path("created").asString()).isEqualTo("Luna")
        assertThat(said.path("secretSet").asBoolean()).isTrue()
        assertThat(requireNotNull(providers.findByIdOrNull(said.path("id").asLong())).secret).isEqualTo("sk-never-again")
        assertThat(messages(workspaceId)).contains("Provider Luna added", "Model provider Luna sends thinking back")

        val listed = raw(workspaceId, WorkspaceSetupTools.MODEL_PROVIDERS)
        assertThat(listed).doesNotContain("sk-never-again")
        val provider = mapper.readTree(listed).path("providers").single()
        assertThat(provider.path("name").asString()).isEqualTo("Luna")
        assertThat(provider.path("type").asString()).isEqualTo("OPENAI")
        assertThat(provider.path("endpoint").asString()).isEqualTo("https://api.luna.invalid/v1")
        assertThat(provider.path("sendsReasoning").asBoolean()).isTrue()
        assertThat(provider.path("maxTools").asInt()).isEqualTo(64)
        assertThat(provider.path("secretSet").asBoolean()).isTrue()
        assertThat(provider.has("secret")).isFalse()

        // Its model, on it by name, and read back the same way.
        val model = call(
            workspaceId,
            WorkspaceSetupTools.CREATE_MODEL,
            mapOf("provider" to "luna", "name" to "Luna Large", "providerModel" to "luna-large-2", "contextWindow" to 128000, "maxOutput" to 8000, "inputCostPerMillion" to 2.5, "outputCostPerMillion" to "10"),
        )
        assertThat(model.path("created").asString()).isEqualTo("Luna Large")
        assertThat(messages(workspaceId)).contains("Model Luna Large added to Luna")
        val read = call(workspaceId, OrknuxTools.MODELS).path("models").single()
        assertThat(read.path("providerModel").asString()).isEqualTo("luna-large-2")
        assertThat(read.path("provider").asString()).isEqualTo("Luna")
        assertThat(read.path("contextWindow").asInt()).isEqualTo(128000)
        assertThat(read.path("outputCostPerMillion").asDouble()).isEqualTo(10.0)
        assertThat(read.path("kind").asString()).isEqualTo("CHAT")

        // Copied: what was read is what the other workspace's create takes, the key given again.
        val copy = workspace()
        val again = call(copy, WorkspaceSetupTools.CREATE_MODEL_PROVIDER, portable(provider, "id", "status", "url", "secretSet") + ("secret" to "sk-on-the-other-side"))
        assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        val copied = call(copy, WorkspaceSetupTools.CREATE_MODEL, portable(read, "id", "providerId", "enabled", "url", "takesNegativePrompt"))
        assertThat(copied.has("error")).describedAs(copied.toString()).isFalse()
        val there = call(copy, OrknuxTools.MODELS).path("models").single()
        assertThat(portable(there, "id", "providerId", "url")).isEqualTo(portable(read, "id", "providerId", "url"))
        assertThat(portable(call(copy, WorkspaceSetupTools.MODEL_PROVIDERS).path("providers").single(), "id", "url"))
            .isEqualTo(portable(provider, "id", "url"))
    }

    @Test
    fun `a provider may read its key from a workspace secret, named as its catalog and name`() {
        val workspaceId = workspace()
        val variable = secretVariable(workspaceId, "Keys", "LUNA_KEY")
        val said = call(
            workspaceId,
            WorkspaceSetupTools.CREATE_MODEL_PROVIDER,
            mapOf("name" to "Luna", "endpoint" to "https://api.luna.invalid/v1", "secretVariable" to "Keys/LUNA_KEY"),
        )
        assertThat(said.path("secretVariable").asString()).isEqualTo("Keys/LUNA_KEY")
        assertThat(requireNotNull(providers.findByIdOrNull(said.path("id").asLong())).secretVariableId).isEqualTo(variable)
        val provider = call(workspaceId, WorkspaceSetupTools.MODEL_PROVIDERS).path("providers").single()
        assertThat(provider.path("secretVariable").asString()).isEqualTo("Keys/LUNA_KEY")
        assertThat(provider.path("secretSet").asBoolean()).isFalse()

        assertThat(call(workspaceId, WorkspaceSetupTools.CREATE_MODEL_PROVIDER, mapOf("name" to "Sol", "endpoint" to "https://sol.invalid", "secretVariable" to "Keys/NOPE")).path("error").asString())
            .contains("no variable called Keys/NOPE")
    }

    @Test
    fun `a connection is made with its credentials and headers, and read back without a credential`() {
        val workspaceId = workspace()
        secretVariable(workspaceId, "Slack", "APP_TOKEN")
        val made = raw(
            workspaceId,
            OrknuxTools.CREATE_CONNECTION,
            mapOf(
                "name" to "Status API", "type" to "HTTP", "url" to "https://status.invalid", "authType" to "BEARER_TOKEN",
                "secret" to "tok-very-secret", "headers" to listOf(mapOf("name" to "X-Team", "value" to "core")),
                "grantNewAgents" to true, "agentHttpPaths" to true, "description" to "Where the status page reads from.",
            ),
        )
        assertThat(made).doesNotContain("tok-very-secret")
        val said = mapper.readTree(made)
        assertThat(said.has("error")).describedAs(made).isFalse()
        val held = requireNotNull(connections.findByIdOrNull(said.path("id").asLong()))
        assertThat(held.secret).isEqualTo("tok-very-secret")
        assertThat(held.grantNewAgents).isTrue()
        assertThat(messages(workspaceId)).contains("Connection Status API added")

        // A Slack connection whose app-level token is a workspace secret.
        val slack = call(workspaceId, OrknuxTools.CREATE_CONNECTION, mapOf("name" to "Slack", "type" to "slack", "secret" to "xoxb-bot", "appTokenVariable" to "APP_TOKEN"))
        assertThat(slack.has("error")).describedAs(slack.toString()).isFalse()

        val listed = raw(workspaceId, WorkspaceSetupTools.CONNECTIONS)
        assertThat(listed).doesNotContain("tok-very-secret").doesNotContain("xoxb-bot").doesNotContain("from-the-variable")
        val all = mapper.readTree(listed).path("connections")
        val http = all.single { it.path("name").asString() == "Status API" }
        assertThat(http.path("type").asString()).isEqualTo("HTTP")
        assertThat(http.path("url").asString()).isEqualTo("https://status.invalid")
        assertThat(http.path("authType").asString()).isEqualTo("BEARER_TOKEN")
        assertThat(http.path("secretSet").asBoolean()).isTrue()
        assertThat(http.has("secret")).isFalse()
        assertThat(http.path("grantNewAgents").asBoolean()).isTrue()
        assertThat(http.path("agentHttpPaths").asBoolean()).isTrue()
        assertThat(http.path("headers").single().path("value").asString()).isEqualTo("core")
        val read = all.single { it.path("name").asString() == "Slack" }
        assertThat(read.path("appTokenVariable").asString()).isEqualTo("Slack/APP_TOKEN")
        assertThat(read.path("secretSet").asBoolean()).isTrue()
        assertThat(read.has("appToken")).isFalse()

        // Copied as it was read, the credential given again.
        val copy = workspace()
        val again = call(copy, OrknuxTools.CREATE_CONNECTION, portable(http, "id", "status", "page", "inherited", "secretSet", "appTokenSet", "userTokenSet", "clientKeySet", "clientKeyPasswordSet") + ("secret" to "tok-other"))
        assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        val there = call(copy, WorkspaceSetupTools.CONNECTIONS).path("connections").single()
        assertThat(portable(there, "id", "page")).isEqualTo(portable(http, "id", "page"))
    }

    @Test
    fun `a function is made with its code, parameters and externals, and made again from what its read answers`() {
        val workspaceId = workspace()
        secretVariable(workspaceId, "Keys", "GREETING")
        val typescript = "export default async function greet(name: string, greeting: string) { return { said: greeting + ' ' + name }; }"
        val javascript = "export default async function greet(name, greeting) { return { said: greeting + ' ' + name }; }"
        val said = call(
            workspaceId,
            WorkspaceSetupTools.CREATE_FUNCTION,
            mapOf(
                "name" to "greet", "description" to "Says hello.", "code" to typescript, "javascript" to javascript,
                "parameters" to listOf(mapOf("name" to "name", "type" to "STRING")), "externals" to listOf("Keys/GREETING"),
            ),
        )
        assertThat(said.path("created").asString()).describedAs(said.toString()).isEqualTo("greet")
        assertThat(messages(workspaceId)).contains("Function greet created")

        val read = call(workspaceId, "orknux_function", mapOf("function" to "greet"))
        assertThat(read.path("code").asString()).isEqualTo(typescript)
        assertThat(read.path("javascript").asString()).isEqualTo(javascript)
        assertThat(read.path("language").asString()).isEqualTo("typescript")
        assertThat(read.path("parameters").single().path("name").asString()).isEqualTo("name")
        assertThat(read.path("externals").single().path("variable").asString()).isEqualTo("Keys/GREETING")

        // The other workspace has the secret under the same name, and takes the read as it stands.
        val copy = workspace()
        secretVariable(copy, "Keys", "GREETING")
        val again = call(copy, WorkspaceSetupTools.CREATE_FUNCTION, portable(read, "id", "url", "signature", "editable", "returnedObject"))
        assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        val there = call(copy, "orknux_function", mapOf("function" to "greet"))
        assertThat(portable(there, "id", "url")).isEqualTo(portable(read, "id", "url"))

        // TypeScript without what it runs as is refused in words, and nothing is made.
        val refused = call(workspaceId, WorkspaceSetupTools.CREATE_FUNCTION, mapOf("name" to "half", "code" to typescript))
        assertThat(refused.path("error").asString()).contains("javascript")
        assertThat(call(workspaceId, "orknux_functions").path("functions").values().map { it.path("name").asString() }).containsExactly("greet")
    }

    @Test
    fun `a feed source is added into the asker's list of that name, and read back under the names the add takes`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/feed.xml") { exchange ->
            val body = FEED.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/rss+xml")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val workspaceId = workspace()
            val address = "http://127.0.0.1:${server.address.port}/feed.xml"
            val said = call(workspaceId, FeedTools.CREATE_SOURCE, mapOf("kind" to "rss", "url" to address, "list" to "Tech", "updateEvery" to "HOUR"))
            assertThat(said.path("created").asString()).describedAs(said.toString()).isEqualTo("The Local Gazette")
            assertThat(said.path("list").asString()).isEqualTo("Tech")
            assertThat(said.path("listMade").asBoolean()).isTrue()
            assertThat(said.path("updateEvery").asString()).isEqualTo("HOUR")
            assertThat(messages(workspaceId)).contains("A private feed source was added")

            val source = call(workspaceId, FeedTools.SOURCES).path("sources").single()
            assertThat(source.path("kind").asString()).isEqualTo("RSS")
            assertThat(source.path("url").asString()).isEqualTo(address)
            assertThat(source.path("list").asString()).isEqualTo("Tech")
            assertThat(source.path("updateEvery").asString()).isEqualTo("HOUR")

            // Nobody signed in behind the call - an agent working alone - has no list to put one in.
            val held = SecurityContextHolder.getContext()
            SecurityContextHolder.clearContext()
            try {
                val alone = mapper.readTree(tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = true, actor = "Reader"), FeedTools.CREATE_SOURCE, """{"kind": "RSS", "url": "$address"}"""))
                assertThat(alone.path("error").asString()).contains("nobody is signed in")
            } finally {
                SecurityContextHolder.setContext(held)
            }
            assertThat(sources.findAll().filter { it.workspaceId == workspaceId }).hasSize(1)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a scope that may only read is not offered the creates, and is refused them in words`() {
        val workspaceId = workspace()
        val reading = OrknuxScope(workspaceId = workspaceId, mayWrite = false)
        val offered = tools.specs(reading).map { it.name }
        assertThat(offered).contains(WorkspaceSetupTools.MODEL_PROVIDERS, WorkspaceSetupTools.CONNECTIONS, FeedTools.SOURCES)
        assertThat(offered).doesNotContain(
            WorkspaceSetupTools.CREATE_MODEL_PROVIDER, WorkspaceSetupTools.CREATE_MODEL, WorkspaceSetupTools.CREATE_FUNCTION,
            FeedTools.CREATE_SOURCE, OrknuxTools.CREATE_CONNECTION,
        )
        for (name in listOf(WorkspaceSetupTools.CREATE_MODEL_PROVIDER, WorkspaceSetupTools.CREATE_MODEL, WorkspaceSetupTools.CREATE_FUNCTION, FeedTools.CREATE_SOURCE)) {
            assertThat(call(workspaceId, name, mapOf("name" to "x", "endpoint" to "https://x.invalid", "kind" to "RSS"), write = false).path("error").asString())
                .describedAs(name).contains("may read what is here, but not change it")
        }
        assertThat(call(workspaceId, WorkspaceSetupTools.MODEL_PROVIDERS, write = false).path("providers").isEmpty).isTrue()
        assertThat(providers.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
        assertThat(messages(workspaceId)).isEmpty()
    }

    @Test
    fun `a new agent starts with adding a model provider hidden, for its owner to turn on`() {
        val workspaceId = workspace()
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Wirer", type: LLM, orknuxAccess: true }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        assertThat(requireNotNull(agents.findByIdOrNull(id)).hiddenTools).contains(WorkspaceSetupTools.CREATE_MODEL_PROVIDER)
    }

    @Test
    fun `variables are made in their catalogs, a secret never answered back, and copied from what the read answers`() {
        val workspaceId = workspace()
        val made = raw(
            workspaceId,
            WorkspaceSetupTools.CREATE_VARIABLE,
            mapOf("catalog" to "Keys", "name" to "API_KEY", "type" to "string", "kind" to "SECRET", "value" to "s3cret-value", "description" to "The partner's key."),
        )
        assertThat(made).doesNotContain("s3cret-value")
        val said = mapper.readTree(made)
        assertThat(said.path("catalogMade").asBoolean()).describedAs(made).isTrue()
        assertThat(said.path("valueSet").asBoolean()).isTrue()
        assertThat(requireNotNull(variables.findByIdOrNull(said.path("id").asLong())).value).isEqualTo("s3cret-value")
        val plain = call(workspaceId, WorkspaceSetupTools.CREATE_VARIABLE, mapOf("catalog" to "keys", "name" to "REGION", "type" to "STRING", "kind" to "VALUE", "value" to "eu-west"))
        assertThat(plain.path("catalogMade").asBoolean()).describedAs(plain.toString()).isFalse()
        assertThat(call(workspaceId, WorkspaceSetupTools.CREATE_VARIABLE_CATALOG, mapOf("name" to "Empty")).path("created").asString()).isEqualTo("Empty")
        assertThat(messages(workspaceId)).contains("Catalog Keys created", "Catalog Empty created", "Variable API_KEY created", "Variable REGION created")

        val listed = raw(workspaceId, WorkspaceSetupTools.VARIABLES)
        assertThat(listed).doesNotContain("s3cret-value")
        val read = mapper.readTree(listed)
        assertThat(read.path("catalogs").values().map { it.path("name").asString() }).containsExactly("Empty", "Keys")
        val secret = read.path("variables").single { it.path("name").asString() == "API_KEY" }
        assertThat(secret.path("catalog").asString()).isEqualTo("Keys")
        assertThat(secret.path("kind").asString()).isEqualTo("SECRET")
        assertThat(secret.path("type").asString()).isEqualTo("STRING")
        assertThat(secret.has("value")).isFalse()
        assertThat(secret.path("valueSet").asBoolean()).isTrue()
        val value = read.path("variables").single { it.path("name").asString() == "REGION" }
        assertThat(value.path("value").asString()).isEqualTo("eu-west")

        // Copied as read: the plain value comes with it, the secret is given again.
        val copy = workspace()
        call(copy, WorkspaceSetupTools.CREATE_VARIABLE_CATALOG, mapOf("name" to "Empty"))
        for (variable in read.path("variables").values()) {
            val again = call(copy, WorkspaceSetupTools.CREATE_VARIABLE, portable(variable, "id", "valueSet", "syncedFrom") + if (variable.has("value")) emptyMap() else mapOf("value" to "other-secret"))
            assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        }
        val there = mapper.readTree(raw(copy, WorkspaceSetupTools.VARIABLES))
        assertThat(there.path("variables").values().map { portable(it, "id") }).isEqualTo(read.path("variables").values().map { portable(it, "id") })
        assertThat(there.path("catalogs").values().map { it.path("name").asString() }).containsExactly("Empty", "Keys")

        // A variable that cannot be made leaves no catalog made for it behind.
        val refused = call(workspaceId, WorkspaceSetupTools.CREATE_VARIABLE, mapOf("catalog" to "Fresh", "name" to "not a name", "type" to "STRING"))
        assertThat(refused.has("error")).describedAs(refused.toString()).isTrue()
        assertThat(catalogs.findByWorkspaceIdAndName(workspaceId, "Fresh")).isNull()
    }

    @Test
    fun `objects are read in the order they can be made, and made again from that read in another workspace`() {
        val workspaceId = workspace()
        // Made in the order a person would - and named so that the alphabet would get it wrong.
        assertThat(call(workspaceId, WorkspaceSetupTools.CREATE_OBJECT, mapOf("name" to "Zone", "properties" to listOf(mapOf("name" to "code", "kind" to "STRING")))).has("error")).isFalse()
        val person = call(
            workspaceId,
            WorkspaceSetupTools.CREATE_OBJECT,
            mapOf(
                "name" to "Account", "description" to "Somebody we bill.",
                "properties" to listOf(
                    mapOf("name" to "name", "kind" to "string", "description" to "What they are called."),
                    mapOf("name" to "home", "kind" to "OBJECT", "object" to "Zone"),
                    mapOf("name" to "visited", "kind" to "ARRAY", "object" to "Zone"),
                    mapOf("name" to "tags", "kind" to "ARRAY", "elementKind" to "STRING"),
                    mapOf("name" to "card", "kind" to "OBJECT", "properties" to listOf(mapOf("name" to "last4", "kind" to "STRING"))),
                ),
            ),
        )
        assertThat(person.path("created").asString()).describedAs(person.toString()).isEqualTo("Account")
        assertThat(messages(workspaceId)).contains("Object Zone created", "Object Account created")
        assertThat(call(workspaceId, WorkspaceSetupTools.CREATE_OBJECT, mapOf("name" to "Orphan", "properties" to listOf(mapOf("name" to "x", "kind" to "OBJECT", "object" to "Nowhere")))).path("error").asString())
            .contains("no object called Nowhere")

        val read = call(workspaceId, WorkspaceSetupTools.OBJECTS).path("objects")
        assertThat(read.values().map { it.path("name").asString() }).containsExactly("Zone", "Account")
        val account = read.single { it.path("name").asString() == "Account" }
        val home = account.path("properties").single { it.path("name").asString() == "home" }
        assertThat(home.path("object").asString()).isEqualTo("Zone")
        assertThat(account.path("properties").single { it.path("name").asString() == "card" }.path("properties").single().path("name").asString()).isEqualTo("last4")

        val copy = workspace()
        for (shape in read.values()) {
            val again = call(copy, WorkspaceSetupTools.CREATE_OBJECT, portable(shape, "id", "url"))
            assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        }
        assertThat(call(copy, WorkspaceSetupTools.OBJECTS).path("objects").values().map { portable(it, "id", "url") }).isEqualTo(read.values().map { portable(it, "id", "url") })
    }

    @Test
    fun `an MCP server is made with its credential and headers, read back without the credential, and copied`() {
        val workspaceId = workspace()
        secretVariable(workspaceId, "Keys", "TRACE")
        val made = raw(
            workspaceId,
            WorkspaceSetupTools.CREATE_MCP_SERVER,
            mapOf(
                "name" to "Search", "address" to "https://mcp.search.invalid/mcp", "authType" to "bearer_token", "secret" to "mcp-very-secret",
                "description" to "Finds things.", "headers" to listOf(mapOf("name" to "X-Team", "value" to "core"), mapOf("name" to "X-Trace", "variable" to "Keys/TRACE")),
            ),
        )
        assertThat(made).doesNotContain("mcp-very-secret")
        val said = mapper.readTree(made)
        assertThat(said.path("secretSet").asBoolean()).describedAs(made).isTrue()
        assertThat(messages(workspaceId)).contains("MCP Server Search added")

        val listed = raw(workspaceId, WorkspaceSetupTools.MCP_SERVERS)
        assertThat(listed).doesNotContain("mcp-very-secret").doesNotContain("from-the-variable")
        val server = mapper.readTree(listed).path("servers").single()
        assertThat(server.path("address").asString()).isEqualTo("https://mcp.search.invalid/mcp")
        assertThat(server.path("authType").asString()).isEqualTo("BEARER_TOKEN")
        assertThat(server.path("secretSet").asBoolean()).isTrue()
        assertThat(server.has("secret")).isFalse()
        assertThat(server.path("headers").values().map { if (it.has("variable")) it.path("variable").asString() else it.path("value").asString() }).isEqualTo(listOf("core", "Keys/TRACE"))

        val copy = workspace()
        secretVariable(copy, "Keys", "TRACE")
        val again = call(copy, WorkspaceSetupTools.CREATE_MCP_SERVER, portable(server, "id", "url", "reachable", "secretSet") + ("secret" to "mcp-other"))
        assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        assertThat(portable(call(copy, WorkspaceSetupTools.MCP_SERVERS).path("servers").single(), "id", "url")).isEqualTo(portable(server, "id", "url"))
    }

    @Test
    fun `a model's quotas, throttle and answer limit are made with it, set on their own, read with it, and copied`() {
        val workspaceId = workspace()
        call(workspaceId, WorkspaceSetupTools.CREATE_MODEL_PROVIDER, mapOf("name" to "Luna", "endpoint" to "https://api.luna.invalid/v1"))
        val made = call(
            workspaceId,
            WorkspaceSetupTools.CREATE_MODEL,
            mapOf(
                "provider" to "Luna", "name" to "Luna Small", "providerModel" to "luna-small", "tokenLimit" to 1000000, "resetInterval" to "daily",
                "answerLimitMinutes" to 7, "throttleTokensPerSecond" to 500, "acceptRetryAfter" to false, "enabled" to false,
            ),
        )
        assertThat(made.has("error")).describedAs(made.toString()).isFalse()
        assertThat(messages(workspaceId)).contains("Quotas for Luna Small updated", "Throttle for Luna Small updated", "Model Luna Small deactivated")
        val read = call(workspaceId, OrknuxTools.MODELS).path("models").single()
        assertThat(read.path("tokenLimit").asLong()).isEqualTo(1000000)
        assertThat(read.path("resetInterval").asString()).isEqualTo("DAILY")
        assertThat(read.path("answerLimitMinutes").asInt()).isEqualTo(7)
        assertThat(read.path("throttleTokensPerSecond").asLong()).isEqualTo(500)
        assertThat(read.path("acceptRetryAfter").asBoolean()).isFalse()
        assertThat(read.path("enabled").asBoolean()).isFalse()

        // Set on their own: what is left out stays, a null takes one off.
        val set = call(workspaceId, WorkspaceSetupTools.SET_MODEL_LIMITS, mapOf("model" to "luna small", "requestsPerMinute" to 30, "throttleTokensPerSecond" to null))
        assertThat(set.has("error")).describedAs(set.toString()).isFalse()
        val after = call(workspaceId, OrknuxTools.MODELS).path("models").single()
        assertThat(after.path("requestsPerMinute").asInt()).isEqualTo(30)
        assertThat(after.path("answerLimitMinutes").asInt()).isEqualTo(7)
        assertThat(after.path("tokenLimit").asLong()).isEqualTo(1000000)
        assertThat(after.path("throttleTokensPerSecond").isNull).isTrue()
        assertThat(after.path("acceptRetryAfter").asBoolean()).isFalse()
        assertThat(call(workspaceId, WorkspaceSetupTools.SET_MODEL_LIMITS, mapOf("model" to "Luna Small")).path("error").asString()).contains("Nothing to set")

        val copy = workspace()
        call(copy, WorkspaceSetupTools.CREATE_MODEL_PROVIDER, mapOf("name" to "Luna", "endpoint" to "https://api.luna.invalid/v1"))
        val again = call(copy, WorkspaceSetupTools.CREATE_MODEL, portable(after, "id", "providerId", "url", "takesNegativePrompt"))
        assertThat(again.has("error")).describedAs(again.toString()).isFalse()
        assertThat(portable(call(copy, OrknuxTools.MODELS).path("models").single(), "id", "providerId", "url")).isEqualTo(portable(after, "id", "providerId", "url"))
    }

    @Test
    fun `a feed list is read with whether it is shared, and shared through the tool with an audit entry`() {
        val workspaceId = workspace()
        graphQlTester.document("""mutation { createFeedList(workspaceId: $workspaceId, name: "Tech") { id } }""").execute()
        val before = call(workspaceId, FeedTools.LISTS).path("lists")
        val tech = before.single { it.path("name").asString() == "Tech" }
        assertThat(tech.path("shared").asBoolean()).isFalse()
        assertThat(tech.path("mine").asBoolean()).isTrue()

        val shared = call(workspaceId, FeedTools.SHARE_LIST, mapOf("list" to "tech", "shared" to true))
        assertThat(shared.path("shared").asBoolean()).describedAs(shared.toString()).isTrue()
        assertThat(messages(workspaceId)).contains("Feed list Tech shared with the workspace")
        assertThat(call(workspaceId, FeedTools.LISTS).path("lists").single { it.path("name").asString() == "Tech" }.path("shared").asBoolean()).isTrue()
        assertThat(call(workspaceId, FeedTools.SHARE_LIST, mapOf("list" to "Nope", "shared" to true)).path("error").asString()).contains("no feed list called Nope")
        assertThat(call(workspaceId, FeedTools.SHARE_LIST, mapOf("list" to "Tech", "shared" to false), write = false).path("error").asString())
            .contains("may read what is here, but not change it")
    }

    @Test
    fun `a plugin's parameters are read and set by name, and installing is an administrator's`() {
        val workspaceId = workspace()
        // Nothing installed in this suite's database: read, an empty list rather than a refusal.
        assertThat(call(workspaceId, InstallationSetupTools.PLUGINS).path("plugins").isArray).isTrue()
        assertThat(call(workspaceId, InstallationSetupTools.LIBRARIES).path("libraries").isArray).isTrue()
        assertThat(call(workspaceId, InstallationSetupTools.SET_PLUGIN_PARAMETER, mapOf("plugin" to "nothing-here", "name" to "x", "value" to "y")).path("error").asString())
            .contains("no plugin called nothing-here")

        // Somebody who is not an administrator is refused an install in words, before anything is fetched.
        val held = SecurityContextHolder.getContext()
        SecurityContextHolder.setContext(
            SecurityContextHolder.createEmptyContext().also {
                it.authentication = org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                    "bob", "n/a", listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USERS")),
                )
            },
        )
        try {
            for (name in listOf(InstallationSetupTools.INSTALL_PLUGIN, InstallationSetupTools.INSTALL_LIBRARY)) {
                val refused = call(workspaceId, name, mapOf("plugin" to "slack", "spec" to "slugs@1.0.0"))
                assertThat(refused.path("error").asString()).describedAs(name).contains("requires the administrator role")
            }
        } finally {
            SecurityContextHolder.setContext(held)
        }
    }

    @Test
    fun `the creates added for a copy are not offered to a scope that may only read, and are refused it`() {
        val workspaceId = workspace()
        val offered = tools.specs(OrknuxScope(workspaceId = workspaceId, mayWrite = false)).map { it.name }
        assertThat(offered).contains(
            WorkspaceSetupTools.VARIABLES, WorkspaceSetupTools.OBJECTS, WorkspaceSetupTools.MCP_SERVERS,
            InstallationSetupTools.PLUGINS, InstallationSetupTools.LIBRARIES, FeedTools.LISTS,
        )
        val writes = listOf(
            WorkspaceSetupTools.CREATE_VARIABLE_CATALOG, WorkspaceSetupTools.CREATE_VARIABLE, WorkspaceSetupTools.CREATE_OBJECT,
            WorkspaceSetupTools.CREATE_MCP_SERVER, WorkspaceSetupTools.SET_MODEL_LIMITS, InstallationSetupTools.INSTALL_PLUGIN,
            InstallationSetupTools.INSTALL_LIBRARY, InstallationSetupTools.SET_PLUGIN_PARAMETER, FeedTools.SHARE_LIST,
        )
        assertThat(offered).doesNotContainAnyElementsOf(writes)
        for (name in writes) {
            assertThat(call(workspaceId, name, mapOf("name" to "x", "catalog" to "C", "type" to "STRING", "address" to "https://x.invalid"), write = false).path("error").asString())
                .describedAs(name).contains("may read what is here, but not change it")
        }
        assertThat(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId)).isEmpty()
        assertThat(messages(workspaceId)).isEmpty()
        // And the ones that hand out a credential's destination or install code start hidden on a new agent.
        assertThat(OrknuxTools.STARTS_HIDDEN).contains(WorkspaceSetupTools.CREATE_MCP_SERVER, InstallationSetupTools.INSTALL_PLUGIN, InstallationSetupTools.INSTALL_LIBRARY)
    }

    private companion object {
        val FEED = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>The Local Gazette</title><link>http://127.0.0.1/</link><description>News</description>
              <item><title>Harbour reopens</title><link>http://127.0.0.1/harbour</link><guid>harbour-1</guid>
                <description>The quay is open again.</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""
    }
}
