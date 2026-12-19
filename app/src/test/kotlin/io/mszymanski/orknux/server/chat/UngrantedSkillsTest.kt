package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentSkill
import io.mszymanski.orknux.server.agent.AgentSkillRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.agent.SkillCatalog
import io.mszymanski.orknux.server.agent.SkillCatalogRepository
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
import io.mszymanski.orknux.server.security.InstallationAddress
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
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * `!boxes` written to an agent whose workspace has a boxes skill in a catalog
 * the agent was not given. The agent said there was no such command, and then
 * that it could not ask for the catalog; both were false.
 *
 * What it is told now - with the message, and when `skill_load` misses - is
 * which skill and which catalog, that the catalog is not granted to it, how to
 * ask for it and where its settings page is; and asking for the catalog is the
 * same question in the conversation a tool is asked for with. Another
 * workspace's skills are never named.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class UngrantedSkillsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val grants: GrantRequestTools,
    @Autowired val agents: AgentRepository,
    @Autowired val catalogs: SkillCatalogRepository,
    @Autowired val skills: AgentSkillRepository,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val revisions: ComponentRevisionRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val address: InstallationAddress,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private var elsewhere = 0L
    private var conversation = 0L
    private lateinit var agent: Agent
    private lateinit var server: HttpServer
    private val received = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "skills-${System.nanoTime()}")).id)
        elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        conversation = recorder.open(workspaceId, "chat", "help")
        val infra = requireNotNull(catalogs.save(SkillCatalog(workspaceId = workspaceId, name = "Infra")).id)
        skills.save(page(workspaceId, infra, "Boxes", "boxes"))
        skills.save(page(workspaceId, infra, "Box setup", "box-setup"))
        // Another workspace's catalog, which the agent must never be told of.
        val secret = requireNotNull(catalogs.save(SkillCatalog(workspaceId = elsewhere, name = "Secret")).id)
        skills.save(page(elsewhere, secret, "Hush", "hush"))
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
        received.clear()
    }

    @AfterEach
    fun clean() {
        if (::server.isInitialized) server.stop(0)
        requests.deleteAll()
        inbox.deleteAll()
        lines.deleteAll()
        revisions.deleteAll()
        chats.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        skills.deleteAll()
        catalogs.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun page(workspace: Long, catalog: Long, name: String, key: String) = AgentSkill(
        workspaceId = workspace,
        catalogId = catalog,
        name = name,
        key = key,
        description = "How $name goes.",
        content = "---\nname: $name\ndescription: How $name goes.\n---\n\n# $name\n\nThe $key page itself.",
    )

    private fun fresh(): Agent = agents.findByIdOrNull(agent.id!!)!!

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(fresh(), ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun settings(id: Long? = agent.id) =
        address.base().ifEmpty { "http://localhost:5173" } + "/workspace/$workspaceId/agents/$id/settings"

    @Test
    fun `skill_load of a workspace skill the agent was not given names it, its catalog, how to ask and the settings page`() {
        val said = call("skill_load", mapOf("name" to "boxes")).path("error").stringValue()

        assertThat(said)
            .contains("!boxes is the Boxes skill in catalog Infra in this workspace; it isn't granted to you")
            .contains(GrantRequestTools.ASK).contains(GrantRequestTools.SKILL_CATALOGS).contains("Infra")
            .contains(settings())
            .doesNotContain("You have no skill called")
        assertThat(settings()).startsWith("http")
    }

    @Test
    fun `a skill of another workspace is never named, by skill_load or by a command`() {
        val said = call("skill_load", mapOf("name" to "hush")).path("error").stringValue()
        assertThat(said).contains("You have no skill called hush").doesNotContain("Secret").doesNotContain("Hush skill")

        // Nor is its catalog something to ask for, or listed.
        val listed = call(GrantRequestTools.LIST).path("tools").values().map { it.path("name").stringValue() }
        assertThat(listed).contains("${GrantRequestTools.SKILLS_PREFIX}Infra").doesNotContain("${GrantRequestTools.SKILLS_PREFIX}Secret")
        val asked = call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("Secret"), "why" to "curious"))
        assertThat(asked.path("error").stringValue()).contains("There is no skill catalog called Secret")
        assertThat(requests.findAll()).isEmpty()
    }

    @Test
    fun `a command in a chat message for a skill it cannot see is said to the model with the message`() {
        val agentId = chatAgent(model(serve()))
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "Boxes" }) { id } }""",
        ).execute().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { agentId } }""").execute()

        send(chatId, "!boxes please, and !hush")

        val sent = received.single()
        assertThat(sent)
            .contains("!boxes is the Boxes skill in catalog Infra in this workspace; it isn't granted to you")
            .contains(settings(agentId))
            .doesNotContain("Secret")
        // What the person wrote is kept as they wrote it.
        val shown = graphQlTester.document("""query { chatMessages(id: $chatId) { content } }""").execute()
            .path("chatMessages[*].content").entityList(String::class.java).get()
        assertThat(shown).contains("!boxes please, and !hush").noneMatch { it.contains("isn't granted to you") }
    }

    @Test
    fun `asking for the catalog shows its skills on the card, and accepting grants it, says so and lets skill_load read it`() {
        // By name, in any case, as the briefing's note told it to.
        val asked = call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("infra"), "why" to "to set up boxes"))
        assertThat(asked.path("status").stringValue()).isEqualTo("pending")
        assertThat(fresh().skillCatalogs).doesNotContain("Infra")

        val card = graphQlTester.document(
            "{ sessionRequests(sessionId: $conversation) { kind question items { name kind description } } }",
        ).execute()
        card.path("sessionRequests[0].kind").entity(String::class.java).isEqualTo(GrantRequestTools.KIND)
            .path("sessionRequests[0].question").entity(String::class.java)
            .satisfies { assertThat(it).contains("this skill catalog").contains("to set up boxes") }
            .path("sessionRequests[0].items[0].name").entity(String::class.java).isEqualTo("${GrantRequestTools.SKILLS_PREFIX}Infra")
            .path("sessionRequests[0].items[0].kind").entity(String::class.java).isEqualTo("skill catalog")
            .path("sessionRequests[0].items[0].description").entity(String::class.java)
            .satisfies { assertThat(it).contains("Boxes (!boxes)").contains("Box setup (!box-setup)") }

        graphQlTester.document(
            "mutation { answerRequest(id: ${requests.findAll().single().id}, option: \"${GrantRequestTools.ACCEPT}\") { outcome } }",
        ).execute().path("answerRequest.outcome").entity(String::class.java)
            .satisfies { assertThat(it).startsWith("Granted - ${GrantRequestTools.SKILLS_PREFIX}Infra") }

        assertThat(fresh().skillCatalogs).contains("Infra")
        val told = inbox.findAll().filter { it.sessionId == conversation }.map { it.body }.single()
        assertThat(told).contains("alice granted you").contains("The skills in catalog Infra are yours now").contains("skill_load")
        assertThat(audit.findAll().map { it.message }).contains("Agent Helper given skill catalog Infra (asked in chat)")
        assertThat(revisions.findAll().map { it.componentId }).contains(agent.id)

        val loaded = call("skill_load", mapOf("name" to "boxes"))
        assertThat(loaded.path("error").isMissingNode).isTrue()
        assertThat(loaded.path("catalog").stringValue()).isEqualTo("Infra")
        assertThat(loaded.path("content").stringValue()).contains("The boxes page itself.")
        // Held now, so asking again says so rather than asking.
        assertThat(call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("Infra"), "why" to "again"))
            .path("error").stringValue()).contains("You already hold the skill catalog Infra")
    }

    @Test
    fun `an agent that may not ask is told where its settings are instead`() {
        agents.save(fresh().apply { mayAskForTools = false })
        val said = call("skill_load", mapOf("name" to "boxes")).path("error").stringValue()
        assertThat(said).contains("catalog Infra").contains("cannot ask for it from here").contains(settings())
        assertThat(call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("Infra"), "why" to "x"))
            .path("error").stringValue()).isNotBlank()
        assertThat(requests.findAll()).isEmpty()
    }

    @Test
    fun `somebody who may not change the agent is refused in words, and the catalog is not granted`() {
        call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("Infra"), "why" to "boxes"))
        val request = requests.findAll().single()

        val before = org.springframework.security.core.context.SecurityContextHolder.getContext().authentication
        org.springframework.security.core.context.SecurityContextHolder.getContext().authentication =
            org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                "mallory", null, listOf(org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_NOBODY")),
            )
        try {
            assertThatThrownBy { grants.accept(request, "mallory") }
                .isInstanceOf(SkillCatalogGrantForbiddenException::class.java)
                .hasMessageContaining("You may not change Helper's settings")
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.getContext().authentication = before
        }
        assertThat(fresh().skillCatalogs).doesNotContain("Infra")
        assertThat(requests.findByIdOrNull(request.id!!)!!.chosen).isNull()
    }

    @Test
    @WithMockUser(username = "mallory", roles = ["NOBODY"])
    fun `through the API, somebody who cannot see the workspace cannot accept a catalog for it`() {
        call(GrantRequestTools.ASK, mapOf(GrantRequestTools.SKILL_CATALOGS to listOf("Infra"), "why" to "boxes"))
        graphQlTester.document(
            "mutation { answerRequest(id: ${requests.findAll().single().id}, option: \"${GrantRequestTools.ACCEPT}\") { outcome } }",
        ).execute().errors().satisfy { assertThat(it).isNotEmpty() }
        assertThat(fresh().skillCatalogs).doesNotContain("Infra")
    }

    private fun send(chatId: Long, text: String) {
        graphQlTester.document("""mutation { sendChatMessage(id: $chatId, text: "$text") { answer { content } } }""")
            .execute().errors().verify()
    }

    private fun serve(): String {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/chat/completions") { exchange ->
            received += exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"Noted."}}],"usage":{"prompt_tokens":9,"completion_tokens":1}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        return "http://${server.address.hostString}:${server.address.port}"
    }

    private fun chatAgent(modelId: Long): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Builder", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $id, input: { name: "Builder", modelId: $modelId }) { id } }""").execute()
        return id
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }
}
