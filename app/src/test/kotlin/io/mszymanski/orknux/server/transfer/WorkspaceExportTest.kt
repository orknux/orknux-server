package io.mszymanski.orknux.server.transfer

import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.HttpHeader
import io.mszymanski.orknux.connector.connection.McpServer
import io.mszymanski.orknux.connector.connection.McpServerRepository
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.security.AdminRequiredException
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.http.HttpHeaders
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * A workspace exported to a file and imported as a new one. Issue #590.
 *
 * What is pinned: the import brings what the source had - its components, its
 * connections, MCP servers, providers and models field for field without their
 * credentials, and its settings with the model choices pointed at the imported
 * models - and the file never holds a credential. A file of another kind or a
 * newer format is refused before anything is made, an import given no name
 * takes the next free one, and only an administrator may do either.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceExportTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val functions: io.mszymanski.orknux.server.action.WorkflowFunctionRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val mcpServers: McpServerRepository,
    @Autowired val audits: WorkspaceAuditRepository,
    @Autowired val exportApi: WorkspaceExportAPI,
    @Autowired val mapper: ObjectMapper,
    @Autowired val chats: io.mszymanski.orknux.server.chat.ChatSessionRepository,
    @Autowired val chatHistory: ChatHistoryTransfer,
    @Autowired val memoryCatalogs: io.mszymanski.orknux.server.memory.MemoryCatalogRepository,
    @Autowired val memories: io.mszymanski.orknux.server.memory.MemoryRepository,
    @Autowired val jdbc: org.springframework.jdbc.core.JdbcTemplate,
    @Autowired val feedSources: io.mszymanski.orknux.server.feed.FeedSourceRepository,
    @Autowired val feedItems: io.mszymanski.orknux.server.feed.FeedItemRepository,
    @Autowired val feedStates: io.mszymanski.orknux.server.feed.FeedItemStateRepository,
    @Autowired val variableCatalogs: io.mszymanski.orknux.server.variable.VariableCatalogRepository,
    @Autowired val workspaceVariables: io.mszymanski.orknux.server.variable.WorkspaceVariableRepository,
) {

    private val stamp = System.nanoTime()
    private val providerKey = "sk-roundtrip-provider-$stamp"
    private val connectionToken = "xoxb-roundtrip-connection-$stamp"
    private val appToken = "xapp-roundtrip-app-$stamp"
    private val serverKey = "mcp-roundtrip-server-$stamp"

    /** A workspace with something of everything Duplicate carries, credentials included. */
    private fun seeded(name: String): Long {
        val source = requireNotNull(workspaces.save(Workspace(name = name, description = "Desk $stamp")).id)
        graphQlTester.document(
            """mutation { createFunction(input: { workspaceId: $source, name: "greet$stamp" }) { id } }""",
        ).execute().errors().verify()
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $source, name: "Local $stamp", endpoint: "http://localhost:9/v1", secret: "$providerKey"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Gemma $stamp", modelId: "gemma", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        models.findByIdOrNull(modelId)!!.let {
            it.temperature = 0.3
            it.inputCostPerMillion = BigDecimal("1.25")
            it.contextWindow = 32_000
            models.save(it)
        }
        agents.save(Agent(workspaceId = source, name = "Tester $stamp", type = AgentType.LLM, modelId = modelId))
        connections.save(
            WorkspaceConnection(
                workspaceId = source, name = "Slack $stamp", type = ConnectionType.SLACK, url = "https://slack.com/api",
                authType = AuthType.BEARER_TOKEN, secret = connectionToken, appToken = appToken,
                headers = mutableListOf(HttpHeader("X-Team", "desk")),
            ),
        )
        mcpServers.save(
            McpServer(
                workspaceId = source, name = "Search $stamp", address = "http://search.invalid/mcp",
                authType = AuthType.API_KEY, secret = serverKey,
            ),
        )
        workspaces.findByIdOrNull(source)!!.let {
            it.quickChatModelId = modelId
            it.companionModelId = modelId
            it.taskMaxTurns = 17
            it.commandMarker = "!"
            it.functionTimeoutSeconds = 45
            workspaces.save(it)
        }
        return source
    }

    private fun exported(id: Long, parts: String? = null): Pair<String, String> {
        val answer = exportApi.export(id, parts)
        val disposition = answer.headers.getFirst(HttpHeaders.CONTENT_DISPOSITION).orEmpty()
        return disposition to String(requireNotNull(answer.body), Charsets.UTF_8)
    }

    private fun imported(content: String, name: String? = null, password: String? = null) = graphQlTester.document(
        """mutation(${'$'}content: String!, ${'$'}name: String, ${'$'}password: String) { importWorkspace(content: ${'$'}content, name: ${'$'}name, password: ${'$'}password) {
             workspace { id name } carried { kind count } credentialsToSet variablesToSet problems } }""",
    ).variable("content", content).variable("name", name).variable("password", password).execute()

    @Test
    fun `a workspace exported and imported is the same workspace, without its credentials`() {
        val source = seeded("export-source-$stamp")
        val (disposition, file) = exported(source)

        assertThat(disposition).contains("attachment").contains("export-source-$stamp.orkx-workspace.json")
        // Not one credential, in any of its forms.
        listOf(providerKey, connectionToken, appToken, serverKey).forEach { assertThat(file).doesNotContain(it) }
        assertThat(audits.findAll().map { it.message }).contains("Workspace export-source-$stamp exported")

        val answer = imported(file, "export-copy-$stamp")
        answer.errors().verify()
        val copyId = answer.path("importWorkspace.workspace.id").entity(Long::class.java).get()
        assertThat(answer.path("importWorkspace.problems").entityList(String::class.java).get()).isEmpty()
        assertThat(answer.path("importWorkspace.credentialsToSet").entityList(String::class.java).get())
            .containsExactlyInAnyOrder("connection Slack $stamp", "MCP server Search $stamp", "model provider Local $stamp")
        assertThat(audits.findAll().map { it.message }).contains("Workspace export-copy-$stamp imported")

        // The components.
        assertThat(functions.findByWorkspaceIdAndName(copyId, "greet$stamp")).isNotNull()
        val copiedProvider = requireNotNull(providers.findByWorkspaceIdAndName(copyId, "Local $stamp"))
        val copiedModel = requireNotNull(models.findByProviderIdAndName(copiedProvider.id!!, "Gemma $stamp"))
        assertThat(agents.findByWorkspaceIdAndName(copyId, "Tester $stamp")!!.modelId).isEqualTo(copiedModel.id)

        // The externals, field for field, less what is left on purpose.
        val byName = Sort.by("name")
        sameFields(connections.findByWorkspaceId(source, byName).single(), connections.findByWorkspaceId(copyId, byName).single())
        sameFields(mcpServers.findByWorkspaceId(source, byName).single(), mcpServers.findByWorkspaceId(copyId, byName).single())
        sameFields(providers.findByWorkspaceIdAndName(source, "Local $stamp")!!, copiedProvider)
        val sourceProvider = providers.findByWorkspaceIdAndName(source, "Local $stamp")!!
        sameFields(models.findByProviderIdAndName(sourceProvider.id!!, "Gemma $stamp")!!, copiedModel)
        assertThat(copiedProvider.secret).isNull()
        connections.findByWorkspaceId(copyId, byName).single().let {
            assertThat(it.secret).isNull()
            assertThat(it.appToken).isNull()
        }
        assertThat(mcpServers.findByWorkspaceId(copyId, byName).single().secret).isNull()

        // The settings, and the model choices pointed at the imported model.
        val original = workspaces.findByIdOrNull(source)!!
        val copy = workspaces.findByIdOrNull(copyId)!!
        assertThat(settingsOf(copy)).isEqualTo(settingsOf(original))
        assertThat(copy.quickChatModelId).isEqualTo(copiedModel.id)
        assertThat(copy.companionModelId).isEqualTo(copiedModel.id)
        assertThat(copy.imageModelId).isNull()
        assertThat(copy.taskMaxTurns).isEqualTo(17)
    }

    @Test
    fun `an export holds the parts chosen, and its chats and memories come back whole`() {
        val source = seeded("export-parts-$stamp")
        val agentId = agents.findByWorkspaceIdAndName(source, "Tester $stamp")!!.id
        val catalog = memoryCatalogs.save(io.mszymanski.orknux.server.memory.MemoryCatalog(workspaceId = source, name = "Notes $stamp", createdBy = "alice", isDefault = true))
        memories.save(io.mszymanski.orknux.server.memory.Memory(catalogId = catalog.id!!, title = "Deploys", content = "Fridays never.", createdBy = "bob", lastModifiedBy = "bob"))
        val said = java.time.OffsetDateTime.parse("2026-11-02T10:15:00+01:00")
        chatHistory.write(
            source,
            listOf(
                ChatHistoryTransfer.Chat(
                    title = "Release plan", owner = "bob", pinned = true, agent = "Tester $stamp", model = null, createdAt = said,
                    lines = listOf(
                        ChatHistoryTransfer.Line("USER", "When do we ship?", said),
                        ChatHistoryTransfer.Line("ASSISTANT", "Thursday, after the freeze.", said.plusMinutes(1)),
                    ),
                ),
            ),
            emptyMap(),
            mutableListOf(),
            "alice",
        )
        assertThat(chats.findByWorkspaceIdOrderByIdDesc(source, org.springframework.data.domain.Pageable.unpaged()).content.single().agentId).isEqualTo(agentId)

        // Left to itself an export holds no chats and no memories.
        val (_, plain) = exported(source)
        val plainRoot = mapper.readTree(plain)
        assertThat(plainRoot.has("chats")).isFalse()
        assertThat(plainRoot.has("memoryCatalogs")).isFalse()

        // Chosen: the agent and its model, the memories and the chats - and not the function.
        val (_, file) = exported(source, "MODELS,AGENTS,MEMORIES,CHATS")
        val root = mapper.readTree(file)
        assertThat(root.path("formatVersion").asInt()).isEqualTo(2)
        assertThat(root.path("components").values().map { it.path("roots").path(0).path("kind").asString() }).containsExactly("AGENT")
        assertThat(root.path("connections").size()).isZero()
        assertThat(root.path("chats").path(0).path("messages").size()).isEqualTo(2)
        assertThat(audits.findAll().map { it.message }).anySatisfy {
            assertThat(it).startsWith("Workspace export-parts-$stamp exported, with memories, chats, without ").contains("functions")
        }

        val answer = imported(file, "export-parts-copy-$stamp")
        answer.errors().verify()
        val copyId = answer.path("importWorkspace.workspace.id").entity(Long::class.java).get()
        assertThat(functions.findByWorkspaceIdAndName(copyId, "greet$stamp")).isNull()
        val copiedAgent = agents.findByWorkspaceIdAndName(copyId, "Tester $stamp")!!

        val chat = chatHistory.read(copyId) { null }.single()
        assertThat(chat.title).isEqualTo("Release plan")
        assertThat(chat.owner).isEqualTo("bob")
        assertThat(chat.pinned).isTrue()
        assertThat(chat.agent).isEqualTo("Tester $stamp")
        assertThat(chats.findByWorkspaceIdOrderByIdDesc(copyId, org.springframework.data.domain.Pageable.unpaged()).content.single().agentId).isEqualTo(copiedAgent.id)
        assertThat(chat.lines.map { it.type to it.content }).containsExactly("USER" to "When do we ship?", "ASSISTANT" to "Thursday, after the freeze.")
        // Said when it was said, not when it was imported.
        assertThat(chat.lines.map { it.at?.toInstant() }).containsExactly(said.toInstant(), said.plusMinutes(1).toInstant())

        val copiedCatalog = memoryCatalogs.findByWorkspaceIdOrderByNameAsc(copyId).single { it.name == "Notes $stamp" }
        assertThat(copiedCatalog.isDefault).isTrue()
        val copiedMemory = memories.findByCatalogIdInOrderByLastModifiedAtDesc(listOf(copiedCatalog.id!!)).single()
        assertThat(copiedMemory.title to copiedMemory.content).isEqualTo("Deploys" to "Fridays never.")
        assertThat(copiedMemory.createdBy).isEqualTo("bob")
    }

    @Test
    fun `an agent holding a tool this installation lacks arrives without it, with its chats`() {
        val source = seeded("export-lacking-$stamp")
        agents.findByWorkspaceIdAndName(source, "Tester $stamp")!!.let {
            it.tools = mutableListOf("anki_decks$stamp")
            agents.save(it)
        }
        val said = java.time.OffsetDateTime.parse("2026-11-03T09:00:00+01:00")
        val chat = { title: String, agent: String ->
            ChatHistoryTransfer.Chat(title, "alice", false, agent, null, said, listOf(ChatHistoryTransfer.Line("USER", "Hi", said)))
        }
        chatHistory.write(source, listOf(chat("One", "Tester $stamp"), chat("Two", "Tester $stamp")), emptyMap(), mutableListOf(), "alice")
        // Two chats with an agent that is not in the file at all.
        val (_, file) = exported(source, "FUNCTIONS,MODELS,AGENTS,CHATS")
        val withStranger = (mapper.readTree(file) as ObjectNode).also { root ->
            val chats = root.path("chats") as tools.jackson.databind.node.ArrayNode
            repeat(2) { chats.add(mapper.valueToTree<tools.jackson.databind.JsonNode>(mapOf("title" to "Lost $it", "owner" to "alice", "agent" to "Gone $stamp", "messages" to emptyList<Any>()))) }
        }

        val answer = imported(mapper.writeValueAsString(withStranger), "export-lacking-copy-$stamp")
        answer.errors().verify()
        val copyId = answer.path("importWorkspace.workspace.id").entity(Long::class.java).get()
        val problems = answer.path("importWorkspace.problems").entityList(String::class.java).get()
        val copied = requireNotNull(agents.findByWorkspaceIdAndName(copyId, "Tester $stamp"))
        assertThat(copied.tools).doesNotContain("anki_decks$stamp")
        assertThat(problems).anySatisfy { assertThat(it).contains("agent \"Tester $stamp\" came without").contains("anki_decks$stamp") }
        // The chats keep the agent that came; the two whose agent never existed are said once, not once each.
        val held = chats.findByWorkspaceIdOrderByIdDesc(copyId, org.springframework.data.domain.Pageable.unpaged()).content
        assertThat(held.filter { it.title == "One" || it.title == "Two" }.map { it.agentId }).containsOnly(copied.id)
        assertThat(problems.filter { it.contains("Gone $stamp") }).containsExactly("2 chats with the agent Gone $stamp came without it, because the agent did not come")
        assertThat(answer.path("importWorkspace.credentialsToSet").entityList(String::class.java).get()).noneSatisfy { assertThat(it).contains("chat") }
    }

    @Test
    fun `feeds travel with their entries and marks, and a server nobody signs in to hands its things to the importer`() {
        val source = seeded("export-feeds-$stamp")
        val feed = feedSources.save(
            io.mszymanski.orknux.server.feed.FeedSource(
                workspaceId = source, kind = io.mszymanski.orknux.server.feed.FeedSourceKind.RSS, name = "Harbour $stamp",
                url = "https://news.invalid/rss", fetchMinutes = 60, createdBy = "everyone",
            ),
        )
        val item = feedItems.save(
            io.mszymanski.orknux.server.feed.FeedItem(
                sourceId = feed.id!!, workspaceId = source, guid = "g-1", title = "Harbour reopens", link = "https://news.invalid/1",
                publishedAt = java.time.OffsetDateTime.parse("2026-11-01T08:00:00Z"),
                mediaUrl = "https://cdn.invalid/harbour.mp3", mediaType = "audio/mpeg", mediaBytes = 5_000_000_000L,
                durationSeconds = 1800, episode = 4, season = 2, explicitContent = false,
            ),
        )
        feedStates.save(
            io.mszymanski.orknux.server.feed.FeedItemState(
                io.mszymanski.orknux.server.feed.FeedItemStateId(item.id!!, "everyone"),
                readAt = java.time.OffsetDateTime.parse("2026-11-01T09:00:00Z"), bookmarked = true, positionSeconds = 420,
            ),
        )
        val said = java.time.OffsetDateTime.parse("2026-11-04T09:00:00+01:00")
        chatHistory.write(
            source,
            listOf(ChatHistoryTransfer.Chat("Mine", "everyone", false, null, null, said, listOf(ChatHistoryTransfer.Line("USER", "Hi", said)))),
            emptyMap(), mutableListOf(), "everyone",
        )

        val (_, file) = exported(source, "FEEDS,CHATS")
        assertThat(mapper.readTree(file).path("formatVersion").asInt()).isEqualTo(2)
        val answer = imported(file, "export-feeds-copy-$stamp")
        answer.errors().verify()
        val copyId = answer.path("importWorkspace.workspace.id").entity(Long::class.java).get()

        val copied = feedSources.findByWorkspaceIdOrderByNameAsc(copyId).single()
        assertThat(copied.name to copied.url).isEqualTo("Harbour $stamp" to "https://news.invalid/rss")
        assertThat(copied.fetchMinutes).isEqualTo(60)
        val entry = feedItems.findBySourceIdOrderByPublishedAtDescIdDesc(copied.id!!).single()
        assertThat(entry.title).isEqualTo("Harbour reopens")
        // A podcast episode arrives as one, and where somebody stopped in it with it.
        assertThat(listOf(entry.mediaUrl, entry.mediaType, entry.mediaBytes, entry.durationSeconds, entry.episode, entry.season, entry.explicitContent))
            .containsExactly("https://cdn.invalid/harbour.mp3", "audio/mpeg", 5_000_000_000L, 1800, 4, 2, false)
        // Read and bookmarked by nobody-signed-in there: by the person importing it here.
        val mark = feedStates.findByIdUserNameAndIdItemIdIn("alice", listOf(entry.id!!)).single()
        assertThat(mark.bookmarked).isTrue()
        assertThat(mark.positionSeconds).isEqualTo(420)
        assertThat(mark.readAt?.toInstant()).isEqualTo(java.time.Instant.parse("2026-11-01T09:00:00Z"))
        assertThat(chats.findByWorkspaceIdOrderByIdDesc(copyId, org.springframework.data.domain.Pageable.unpaged()).content.single().userId).isEqualTo("alice")
    }

    @Test
    fun `credentials travel sealed with a password, and variables come whole`() {
        val source = seeded("export-sealed-$stamp")
        val catalog = variableCatalogs.save(io.mszymanski.orknux.server.variable.VariableCatalog(workspaceId = source, name = "Keys $stamp", createdBy = "alice"))
        workspaceVariables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = catalog.id!!, name = "region", kind = io.mszymanski.orknux.server.variable.VariableKind.VALUE,
                value = "eu-west", createdBy = "alice",
            ),
        )
        val tokenValue = "ghp-sealed-$stamp"
        workspaceVariables.save(
            io.mszymanski.orknux.server.variable.WorkspaceVariable(
                workspaceId = source, catalogId = catalog.id!!, name = "githubToken", kind = io.mszymanski.orknux.server.variable.VariableKind.SECRET,
                value = tokenValue, createdBy = "alice",
            ),
        )
        val password = "correct horse $stamp"
        val answer = exportApi.exportWithCredentials(source, WorkspaceExportAPI.ExportAsked(null, password))
        val file = String(requireNotNull(answer.body), Charsets.UTF_8)
        // Sealed: not one credential in the clear, and the secret variable's value neither.
        listOf(providerKey, connectionToken, appToken, serverKey, tokenValue).forEach { assertThat(file).doesNotContain(it) }
        assertThat(mapper.readTree(file).path("credentials").path("algorithm").asString()).isEqualTo(SealedCredentials.ALGORITHM)
        assertThat(audits.findAll().map { it.message }).contains("Workspace export-sealed-$stamp exported with its credentials, sealed")

        // A wrong password makes nothing.
        imported(file, "export-sealed-wrong-$stamp", "not it")
            .errors().satisfy { errors -> assertThat(errors.single().extensions["code"]).isEqualTo("WorkspaceFilePassword") }
        assertThat(workspaces.findByName("export-sealed-wrong-$stamp")).isNull()

        // No password: imported without them, and said.
        val without = imported(file, "export-sealed-none-$stamp")
        without.errors().verify()
        assertThat(without.path("importWorkspace.problems").entityList(String::class.java).get()).anySatisfy { assertThat(it).contains("credentials were not opened") }
        assertThat(without.path("importWorkspace.credentialsToSet").entityList(String::class.java).get()).contains("model provider Local $stamp")
        assertThat(without.path("importWorkspace.variablesToSet").entityList(String::class.java).get()).containsExactly("githubToken")

        // The password: everything as it was.
        val with = imported(file, "export-sealed-copy-$stamp", password)
        with.errors().verify()
        val copyId = with.path("importWorkspace.workspace.id").entity(Long::class.java).get()
        assertThat(with.path("importWorkspace.credentialsToSet").entityList(String::class.java).get()).isEmpty()
        assertThat(with.path("importWorkspace.variablesToSet").entityList(String::class.java).get()).isEmpty()
        assertThat(providers.findByWorkspaceIdAndName(copyId, "Local $stamp")!!.secret).isEqualTo(providerKey)
        val byName = Sort.by("name")
        connections.findByWorkspaceId(copyId, byName).single().let {
            assertThat(it.secret).isEqualTo(connectionToken)
            assertThat(it.appToken).isEqualTo(appToken)
        }
        assertThat(mcpServers.findByWorkspaceId(copyId, byName).single().secret).isEqualTo(serverKey)
        val copiedCatalog = variableCatalogs.findByWorkspaceIdAndName(copyId, "Keys $stamp")!!
        assertThat(workspaceVariables.findByCatalogIdAndName(copiedCatalog.id!!, "region")!!.value).isEqualTo("eu-west")
        assertThat(workspaceVariables.findByCatalogIdAndName(copiedCatalog.id!!, "githubToken")!!.value).isEqualTo(tokenValue)
        assertThat(audits.findAll().map { it.message }).contains("Workspace export-sealed-copy-$stamp imported, with its credentials")
    }

    @Test
    fun `an export refuses a part it does not know`() {
        val source = seeded("export-unknown-$stamp")
        assertThatThrownBy { exportApi.export(source, "AGENTS,GHOSTS") }
            .isInstanceOf(org.springframework.web.server.ResponseStatusException::class.java)
            .hasMessageContaining("GHOSTS")
    }

    @Test
    fun `an import given no name takes the file's, and then the next free one`() {
        val source = seeded("export-named-$stamp")
        val (_, file) = exported(source)
        // The source still holds the file's name, so the first import is already the second.
        assertThat(imported(file).path("importWorkspace.workspace.name").entity(String::class.java).get())
            .isEqualTo("export-named-$stamp 2")
        assertThat(imported(file).path("importWorkspace.workspace.name").entity(String::class.java).get())
            .isEqualTo("export-named-$stamp 3")
        // A name chosen and taken is refused rather than changed.
        imported(file, "export-named-$stamp").errors().satisfy { errors ->
            assertThat(errors.single().extensions["code"]).isEqualTo("WorkspaceNameTaken")
        }
    }

    @Test
    fun `a file from a newer format, or of another kind, is refused before anything is made`() {
        val source = seeded("export-future-$stamp")
        val (_, file) = exported(source)
        val before = workspaces.count()

        val future = (mapper.readTree(file) as ObjectNode).put("formatVersion", WORKSPACE_FILE_VERSION + 1)
        imported(mapper.writeValueAsString(future), "export-future-copy-$stamp").errors().satisfy { errors ->
            val refusal = errors.single()
            assertThat(refusal.extensions["code"]).isEqualTo("WorkspaceFileVersionUnknown")
            assertThat(refusal.message).contains("format version ${WORKSPACE_FILE_VERSION + 1}")
        }

        val functionId = functions.findByWorkspaceIdAndName(source, "greet$stamp")!!.id
        val component = graphQlTester.document(
            """{ exportComponent(workspaceId: $source, kind: FUNCTION, id: $functionId) { json } }""",
        ).execute().path("exportComponent.json").entity(String::class.java).get()
        imported(component, "export-component-$stamp").errors().satisfy { errors ->
            assertThat(errors.single().extensions["code"]).isEqualTo("WorkspaceFileUnreadable")
            assertThat(errors.single().message).contains("component export")
        }
        imported("not json", "export-garbage-$stamp").errors().satisfy { errors ->
            assertThat(errors.single().extensions["code"]).isEqualTo("WorkspaceFileUnreadable")
        }

        assertThat(workspaces.count()).isEqualTo(before)
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `only an administrator exports or imports a workspace`() {
        val source = requireNotNull(workspaces.save(Workspace(name = "export-refused-$stamp")).id)
        assertThatThrownBy { exportApi.export(source, null) }.isInstanceOf(AdminRequiredException::class.java)
        imported("""{"format":"orknux-workspace","formatVersion":1,"workspace":{"name":"x"}}""", "export-refused-copy-$stamp")
            .errors().satisfy { errors -> assertThat(errors.single().extensions["code"]).isEqualTo("AdminRequired") }
        assertThat(workspaces.findByName("export-refused-copy-$stamp")).isNull()
    }

    /** The workspace's settings as a file would write them, which is every one a copy carries. */
    private fun settingsOf(workspace: Workspace): ObjectNode =
        mapper.createObjectNode().also { node -> WORKSPACE_SETTINGS.forEach { it.write(workspace, node) } }

    /**
     * Every field of two rows alike, except what a copy leaves on purpose - the
     * list `WorkspaceDuplicateTest` keeps. Read by reflection, so a field the
     * file forgets fails here even though nobody listed it.
     */
    private fun sameFields(original: Any, copy: Any) {
        val left = setOf("id", "workspaceId", "providerId", "secret", "secretVariableId", "appToken",
            "appTokenVariableId", "userToken", "userTokenVariableId", "lastCheckStatus", "lastCheckMessage",
            "lastCheckedAt", "status", "reachable", "checkDetail", "toolCount")
        original.javaClass.declaredFields
            .filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) && !it.isSynthetic && it.name !in left }
            .forEach { field ->
                field.isAccessible = true
                assertThat(comparable(field.get(copy)))
                    .describedAs("${original.javaClass.simpleName}.${field.name}")
                    .isEqualTo(comparable(field.get(original)))
            }
    }

    private fun comparable(value: Any?): Any? = when (value) {
        is BigDecimal -> value.stripTrailingZeros()
        is Collection<*> -> value.map { if (it is HttpHeader) it.name to it.value else it }
        else -> value
    }
}
