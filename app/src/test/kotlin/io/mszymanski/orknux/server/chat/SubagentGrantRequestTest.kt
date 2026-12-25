package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelKind
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.llm.SessionFrames
import io.mszymanski.orknux.server.revision.ComponentRevisionRecorder
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * An agent asking, in the conversation, for a model to create subagents with
 * and for an agent to ask - the "Dynamic subagents models" and "Agents it may
 * ask" settings - as it asks for a tool or a skill catalog: a card with the
 * items, Accept writing the setting with a revision, an audit line and a word
 * in its inbox. Another workspace's model is never offered, and somebody who
 * may not change the agent cannot accept.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SubagentGrantRequestTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val grants: GrantRequestTools,
    @Autowired val briefing: AgentBriefing,
    @Autowired val agents: AgentRepository,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val revisions: ComponentRevisionRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val permissions: PermissionChanges,
    @Autowired val frames: SessionFrames,
    @Autowired val revisionRecorder: ComponentRevisionRecorder,
) {

    private var workspaceId = 0L
    private var conversation = 0L
    private var writer = 0L
    private var secret = 0L
    private lateinit var agent: Agent
    private lateinit var reviewer: Agent
    private var server: HttpServer? = null
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "subagents-${System.nanoTime()}")).id)
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        conversation = recorder.open(workspaceId, "chat", "help")
        val own = requireNotNull(providers.save(ModelProvider(workspaceId = workspaceId, name = "Local", endpoint = "http://local.invalid")).id)
        writer = requireNotNull(models.save(LlmModel(providerId = own, name = "Writer", modelId = "writer")).id)
        // Not offered: one switched off, and one that does not answer questions.
        models.save(LlmModel(providerId = own, name = "Sleeper", modelId = "sleeper").apply { enabled = false })
        models.save(LlmModel(providerId = own, name = "Vectors", modelId = "vectors", kind = ModelKind.EMBEDDING))
        // Another workspace's model, which the agent must never be offered.
        val theirs = requireNotNull(providers.save(ModelProvider(workspaceId = elsewhere, name = "Theirs", endpoint = "http://theirs.invalid")).id)
        secret = requireNotNull(models.save(LlmModel(providerId = theirs, name = "Hidden", modelId = "hidden")).id)
        agents.save(Agent(workspaceId = elsewhere, name = "Stranger", type = AgentType.LLM))
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
        reviewer = agents.save(Agent(workspaceId = workspaceId, name = "Reviewer", type = AgentType.LLM, description = "Reads diffs."))
    }

    @AfterEach
    fun clean() {
        server?.stop(0)
        server = null
        received.clear()
        chats.deleteAll()
        requests.deleteAll()
        inbox.deleteAll()
        lines.deleteAll()
        revisions.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun fresh(): Agent = agents.findByIdOrNull(agent.id!!)!!

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(fresh(), ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun listed(): List<String> =
        call(GrantRequestTools.LIST).path("tools").values().map { it.path("name").stringValue() }

    @Test
    fun `the list names the workspace's chat models and its other agents, and nothing of another workspace`() {
        assertThat(listed())
            .contains("${GrantRequestTools.MODEL_PREFIX}Writer", "${GrantRequestTools.AGENT_PREFIX}Reviewer")
            .doesNotContain(
                "${GrantRequestTools.MODEL_PREFIX}Hidden", "${GrantRequestTools.MODEL_PREFIX}Sleeper",
                "${GrantRequestTools.MODEL_PREFIX}Vectors", "${GrantRequestTools.AGENT_PREFIX}Stranger",
                "${GrantRequestTools.AGENT_PREFIX}Helper",
            )
        // Asked for by name, another workspace's model is said not to exist here, and nothing is asked.
        val asked = call(GrantRequestTools.ASK, mapOf(GrantRequestTools.MODELS to listOf("Hidden"), "why" to "curious"))
        assertThat(asked.path("error").stringValue()).contains("There is no chat model called Hidden")
        val itself = call(GrantRequestTools.ASK, mapOf(GrantRequestTools.AGENTS to listOf("helper"), "why" to "company"))
        assertThat(itself.path("error").stringValue()).contains("You cannot be given yourself to ask")
        assertThat(requests.findAll()).isEmpty()

        // And the briefing says these can be asked for, with the names.
        val said = briefing.subagentsParagraph(fresh(), conversation)
        assertThat(said).contains(GrantRequestTools.ASK).contains("Writer").contains("Reviewer").doesNotContain("Hidden")
    }

    @Test
    fun `asking for a model and an agent shows both on the card, and accepting writes both settings`() {
        // By name, in any case.
        val asked = call(
            GrantRequestTools.ASK,
            mapOf(GrantRequestTools.MODELS to listOf("writer"), GrantRequestTools.AGENTS to listOf("REVIEWER"), "why" to "to split the review"),
        )
        assertThat(asked.path("status").stringValue()).isEqualTo("pending")
        assertThat(fresh().creatableModelIds).isEmpty()

        graphQlTester.document(
            "{ sessionRequests(sessionId: $conversation) { kind question items { name kind description } } }",
        ).execute()
            .path("sessionRequests[0].kind").entity(String::class.java).isEqualTo(GrantRequestTools.KIND)
            .path("sessionRequests[0].question").entity(String::class.java)
            .satisfies { assertThat(it).contains("these 2 grants").contains("to split the review") }
            .path("sessionRequests[0].items[0].name").entity(String::class.java).isEqualTo("${GrantRequestTools.MODEL_PREFIX}Writer")
            .path("sessionRequests[0].items[0].kind").entity(String::class.java).isEqualTo("model for subagents")
            .path("sessionRequests[0].items[0].description").entity(String::class.java).isEqualTo("Writer on Local")
            .path("sessionRequests[0].items[1].name").entity(String::class.java).isEqualTo("${GrantRequestTools.AGENT_PREFIX}Reviewer")
            .path("sessionRequests[0].items[1].kind").entity(String::class.java).isEqualTo("agent to ask")
            .path("sessionRequests[0].items[1].description").entity(String::class.java).isEqualTo("Reads diffs.")

        graphQlTester.document(
            "mutation { answerRequest(id: ${requests.findAll().single().id}, option: \"${GrantRequestTools.ACCEPT}\") { outcome } }",
        ).execute().path("answerRequest.outcome").entity(String::class.java)
            .satisfies { assertThat(it).startsWith("Granted - ${GrantRequestTools.MODEL_PREFIX}Writer") }

        assertThat(fresh().creatableModelIds).containsExactly(writer)
        assertThat(fresh().agents).containsExactly(reviewer.id)
        val told = inbox.findAll().filter { it.sessionId == conversation }.map { it.body }.single()
        assertThat(told).contains("alice granted you")
            .contains(TemporaryAgentTools.CREATE).contains("\"modelId\": $writer")
            .contains(AgentRunTools.ASK).contains("Reviewer")
        assertThat(audit.findAll().map { it.message }).contains(
            "Agent Helper may create agents with model Writer (asked in chat)",
            "Agent Helper may ask agent Reviewer (asked in chat)",
        ).noneMatch { it.startsWith("Agent Helper granted tools") }
        assertThat(revisions.findAll().map { it.componentId }).contains(agent.id)

        // Held now: neither is listed, and asking again says so rather than asking.
        assertThat(listed()).doesNotContain("${GrantRequestTools.MODEL_PREFIX}Writer", "${GrantRequestTools.AGENT_PREFIX}Reviewer")
        assertThat(call(GrantRequestTools.ASK, mapOf(GrantRequestTools.MODELS to listOf("Writer"), "why" to "again"))
            .path("error").stringValue()).contains("You may already create agents with Writer")
        assertThat(call(GrantRequestTools.ASK, mapOf(GrantRequestTools.AGENTS to listOf("Reviewer"), "why" to "again"))
            .path("error").stringValue()).contains("You may already ask Reviewer")
        assertThat(briefing.subagentsParagraph(fresh(), conversation)).isNull()
    }

    @Test
    fun `another workspace's model is never offered, even held by id`() {
        assertThat(grants.subagentGrantables(fresh()).mapNotNull { it.modelId }).containsExactly(writer).doesNotContain(secret)
    }

    @Test
    fun `somebody who may not change the agent is refused in words, and nothing is granted`() {
        call(GrantRequestTools.ASK, mapOf(GrantRequestTools.MODELS to listOf("Writer"), GrantRequestTools.AGENTS to listOf("Reviewer"), "why" to "help"))
        val request = requests.findAll().single()

        val before = SecurityContextHolder.getContext().authentication
        SecurityContextHolder.getContext().authentication =
            UsernamePasswordAuthenticationToken("mallory", null, listOf(SimpleGrantedAuthority("ROLE_NOBODY")))
        try {
            assertThatThrownBy { grants.accept(request, "mallory") }
                .isInstanceOf(SubagentGrantForbiddenException::class.java)
                .hasMessageContaining("You may not change Helper's settings")
        } finally {
            SecurityContextHolder.getContext().authentication = before
        }
        assertThat(fresh().creatableModelIds).isEmpty()
        assertThat(fresh().agents).isEmpty()
        assertThat(requests.findByIdOrNull(request.id!!)!!.chosen).isNull()
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["NOBODY"])
    fun `through the API, somebody who cannot see the workspace cannot accept`() {
        call(GrantRequestTools.ASK, mapOf(GrantRequestTools.AGENTS to listOf("Reviewer"), "why" to "help"))
        graphQlTester.document(
            "mutation { answerRequest(id: ${requests.findAll().single().id}, option: \"${GrantRequestTools.ACCEPT}\") { outcome } }",
        ).execute().errors().satisfy { assertThat(it).isNotEmpty() }
        assertThat(fresh().agents).isEmpty()
    }

    @Test
    fun `an agent that may not ask is not told it could, and a temporary agent is offered no model`() {
        agents.save(fresh().apply { mayAskForTools = false })
        assertThat(briefing.subagentsParagraph(fresh(), conversation)).isNull()
        val made = agents.save(Agent(workspaceId = workspaceId, name = "Temp", type = AgentType.LLM, temporary = true))
        assertThat(grants.subagentGrantables(made).map { it.kind }).doesNotContain(GrantRequestTools.Kind.MODEL)
    }

    @Test
    fun `a settings save of two kinds mid-conversation keeps the frame and is said in one notice, with agent_create`() {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "${serve()}", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val stub = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Haiku", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val sameSec = OffsetDateTime.of(2026, 12, 25, 1, 0, 0, 0, ZoneOffset.UTC)
        val builder = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Builder", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        // Pin createAgent and updateAgent(modelId) into the exact same epoch second deterministically (#118).
        agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = sameSec.plusNanos(100_000_000) })
        graphQlTester.document("""mutation { updateAgent(id: $builder, input: { name: "Builder", modelId: $stub }) { id } }""").execute()
        agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = sameSec.plusNanos(200_000_000) })
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "Helpers" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $builder) { agentId } }""").execute()

        send(chatId, "hello")
        // Keep modelId intact so this is strictly a permissions-only save (omitting modelId clears it and rebuilds the frame).
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "Builder", modelId: $stub, creatableModelIds: [$stub], agentIds: [${reviewer.id}] }) { id } }""",
        ).execute().errors().verify()
        send(chatId, "you can use haiku now")

        // The turns' own requests, which carry the tools: the chat's title is asked for beside the first.
        val turns = received.filter { mapper.readTree(it).has("tools") }
        assertThat(turns).hasSize(2)
        val (first, second) = turns.map { mapper.readTree(it).path("messages").values().toList() }
        // The frame kept: the system turn goes out as it did.
        assertThat(second.first().path("content").asString()).isEqualTo(first.first().path("content").asString())
        val said = second.map { it.path("content").asString() }.filter { it.contains("Your permissions changed") }
        assertThat(said).hasSize(1)
        assertThat(said.single())
            .contains("models to create agents with (${TemporaryAgentTools.CREATE}): Haiku (modelId $stub)")
            .contains("agents to ask (${AgentRunTools.ASK}): Reviewer")
            .contains(TemporaryAgentTools.CREATE)
            .doesNotContain("Removed")

        // A save that also changes a non-permission field (clearing modelId) must still rebuild the frame (#118).
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "Builder", creatableModelIds: [$stub], agentIds: [${reviewer.id}] }) { id } }""",
        ).execute().errors().verify()
        send(chatId, "model cleared")
        val afterModelClear = received.filter { mapper.readTree(it).has("tools") }
        assertThat(afterModelClear).hasSize(3)
        val third = mapper.readTree(afterModelClear[2]).path("messages").values().toList()
        assertThat(third.first().path("content").asString()).contains(TemporaryAgentTools.CREATE)
    }

    @Test
    fun `an instruction edit in the same second after framing followed by a permissions edit still rebuilds the frame`() {
        val sameSec = OffsetDateTime.of(2026, 12, 25, 2, 0, 0, 0, ZoneOffset.UTC)
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub2", endpoint: "${serve()}", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val stub = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Haiku2", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val builder = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "BuilderPrompt", type: LLM, systemPrompt: "OLD_INSTRUCTIONS_MARKER" }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "BuilderPrompt", modelId: $stub, systemPrompt: "OLD_INSTRUCTIONS_MARKER" }) { id } }""",
        ).execute().errors().verify()
        // Pin state A to sameSec + 100ms before framing Turn 1.
        agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = sameSec.plusNanos(100_000_000) })
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "PromptEdit" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $builder) { agentId } }""").execute()

        // Turn 1 frames the conversation on state A (OLD_INSTRUCTIONS_MARKER, sameSec).
        send(chatId, "turn one")
        // Edit systemPrompt to state B (displaces A with savedAt = sameSec + 100ms) and pin B to sameSec + 200ms.
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "BuilderPrompt", modelId: $stub, systemPrompt: "NEW_INSTRUCTIONS_MARKER" }) { id } }""",
        ).execute().errors().verify()
        agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = sameSec.plusNanos(200_000_000) })
        // Permissions-only edit to state C (displaces B with savedAt = sameSec + 200ms, same second as A!).
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "BuilderPrompt", modelId: $stub, systemPrompt: "NEW_INSTRUCTIONS_MARKER", creatableModelIds: [$stub] }) { id } }""",
        ).execute().errors().verify()

        // Turn 2 must compare A -> C (not B -> C), detect the instruction change, and rebuild the system turn (#118).
        send(chatId, "turn two")
        val turns = received.filter { mapper.readTree(it).has("tools") }
        assertThat(turns).hasSize(2)
        val (first, second) = turns.map { mapper.readTree(it).path("messages").values().toList() }
        assertThat(first.first().path("content").asString()).contains("OLD_INSTRUCTIONS_MARKER")
        assertThat(second.first().path("content").asString())
            .contains("NEW_INSTRUCTIONS_MARKER")
            .doesNotContain("OLD_INSTRUCTIONS_MARKER")
    }

    @Test
    fun `absorbEverywhere does not advance a frame across a same-second instruction edit`() {
        val sameSec = OffsetDateTime.of(2026, 12, 25, 3, 0, 0, 0, ZoneOffset.UTC)
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub3", endpoint: "${serve()}", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val stub = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Haiku3", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val builder = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "BuilderAbsorb", type: LLM, systemPrompt: "OLD_ABSORB_MARKER" }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "BuilderAbsorb", modelId: $stub, systemPrompt: "OLD_ABSORB_MARKER" }) { id } }""",
        ).execute().errors().verify()
        agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = sameSec.plusNanos(100_000_000) })
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "AbsorbEdit" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $builder) { agentId } }""").execute()

        // Turn 1 frames the conversation on state A (OLD_ABSORB_MARKER, sameSec).
        send(chatId, "turn one")
        // Instruction edit to state B within the exact same epoch second.
        graphQlTester.document(
            """mutation { updateAgent(id: $builder, input: { name: "BuilderAbsorb", modelId: $stub, systemPrompt: "NEW_ABSORB_MARKER" }) { id } }""",
        ).execute().errors().verify()
        val atB = sameSec.plusNanos(200_000_000)
        val liveB = agents.save(agents.findByIdOrNull(builder)!!.apply { lastModifiedAt = atB })

        // Now a recipe-mark change runs absorbEverywhere starting from B (same epoch second as A, newer revisionId).
        val wasRev = frames.currentRevisionId(builder)
        revisionRecorder.saved(liveB)
        val atC = sameSec.plusSeconds(2)
        liveB.lastModifiedAt = atC
        agents.save(liveB)
        frames.absorbEverywhere(builder, atB, atC, wasRev)

        // Turn 2 must NOT treat A's stale frame as unchanged — it must rebuild with NEW_ABSORB_MARKER (#118).
        send(chatId, "turn two")
        val turns = received.filter { mapper.readTree(it).has("tools") }
        assertThat(turns).hasSize(2)
        val (first, second) = turns.map { mapper.readTree(it).path("messages").values().toList() }
        assertThat(first.first().path("content").asString()).contains("OLD_ABSORB_MARKER")
        assertThat(second.first().path("content").asString())
            .contains("NEW_ABSORB_MARKER")
            .doesNotContain("OLD_ABSORB_MARKER")
    }

    @Test
    fun `the notice says what was removed and what to do, and a change beyond what it holds is not one`() {
        fun node(json: String) = mapper.readTree(json)
        val said = permissions.between(
            node("""{"version":1,"name":"A","tools":["lookup","fetch"],"orknuxAccess":true,"boxLabels":[]}"""),
            node("""{"version":1,"name":"A","tools":["fetch"],"orknuxAccess":false,"boxLabels":["builders"]}"""),
        )?.notice
        assertThat(said).contains("Added - boxes: builders.")
            .contains("Removed - tools: lookup; Orknux access (the orknux_* tools).")
            .contains("If you were using it, stop")
        // The prompt changed with it: that is the frame made again, not a notice.
        assertThat(permissions.between(node("""{"name":"A","systemPrompt":"x","tools":[]}"""), node("""{"name":"A","systemPrompt":"y","tools":["t"]}"""))).isNull()
    }

    private fun send(chatId: Long, text: String) {
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "$text") { answer { content } } }""")
            .execute().errors().verify()
    }

    private fun serve(): String {
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        made.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"Noted."}}],"usage":{"prompt_tokens":9,"completion_tokens":1}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        made.start()
        server = made
        return "http://${made.address.hostString}:${made.address.port}"
    }
}
