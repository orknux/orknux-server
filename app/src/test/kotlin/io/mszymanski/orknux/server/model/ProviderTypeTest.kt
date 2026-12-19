package io.mszymanski.orknux.server.model

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.connector.model.ProviderType
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.util.UUID

/**
 * Every place an interface draws an agent's face can say which kind of
 * provider its model is on - an agent, a model, a chat, a group chat's member
 * and an asked agent in a chat's side panel - and says nothing where there is
 * no model to say it of.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "pt-alice", roles = ["ADMINS"])
class ProviderTypeTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val recorder: LlmSessionRecorder,
) {
    private val stamp = System.nanoTime()
    private var workspaceId = 0L
    private var claude = 0L
    private var llama = 0L
    private var writer = 0L
    private var idle = 0L

    @BeforeEach
    fun arrange() {
        val held = users.findByUsername("pt-alice")
        if (held == null) {
            users.save(AppUser(username = "pt-alice", displayName = "Alice", type = UserType.INTERNAL).also { it.resolvedAdmin = true })
        } else if (!held.resolvedAdmin) {
            users.save(held.also { it.resolvedAdmin = true })
        }
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "provider-type-$stamp")).id)
        val anthropic = requireNotNull(
            providers.save(ModelProvider(workspaceId = workspaceId, name = "Anthropic $stamp", type = ProviderType.ANTHROPIC, endpoint = "https://api.anthropic.invalid")).id,
        )
        val ollama = requireNotNull(
            providers.save(ModelProvider(workspaceId = workspaceId, name = "Ollama $stamp", type = ProviderType.OLLAMA, endpoint = "http://ollama.invalid")).id,
        )
        claude = requireNotNull(models.save(LlmModel(providerId = anthropic, name = "Claude $stamp", modelId = "claude-x")).id)
        llama = requireNotNull(models.save(LlmModel(providerId = ollama, name = "Llama $stamp", modelId = "llama-x")).id)
        writer = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Writer $stamp", type = AgentType.LLM, modelId = claude).also { it.icon = "pen" }).id,
        )
        idle = requireNotNull(agents.save(Agent(workspaceId = workspaceId, name = "Idle $stamp", type = AgentType.LLM)).id)
    }

    @Test
    fun `an agent and a model say their provider's kind, and an agent with no model says none`() {
        graphQlTester.document("""{ agent(id: $writer) { providerType } }""").execute()
            .path("agent.providerType").entity(String::class.java).isEqualTo("ANTHROPIC")
        graphQlTester.document("""{ agent(id: $idle) { providerType } }""").execute()
            .path("agent.providerType").valueIsNull()
        graphQlTester.document("""{ models(workspaceId: $workspaceId) { name providerType } }""").execute()
            .path("models[*].providerType").entityList(String::class.java).get()
            .let { assertThat(it).containsExactlyInAnyOrder("ANTHROPIC", "OLLAMA") }
    }

    @Test
    fun `a chat says the kind of provider its model is on`() {
        val chat = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "t", userId = "pt-alice"))
        chat.modelId = llama
        chats.save(chat)
        graphQlTester.document("""{ chatSession(id: ${chat.id}) { providerType } }""").execute()
            .path("chatSession.providerType").entity(String::class.java).isEqualTo("OLLAMA")
    }

    @Test
    fun `a group chat's agents say their provider's kind and icon, and its people say neither`() {
        val id = graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "faces", people: [], agents: [{ agentId: $writer, replies: MENTIONED }] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
        val members = graphQlTester.document("""{ groupChat(id: $id) { members { kind agentId providerType icon } } }""").execute()
            .path("groupChat.members").entity(List::class.java).get().map { it as Map<*, *> }
        assertThat(members.first { it["kind"] == "PERSON" }["providerType"]).isNull()
        assertThat(members.first { it["agentId"] == writer.toString() }["providerType"]).isEqualTo("ANTHROPIC")
        // Its own icon goes with it, for the interface to draw before the mark; one with none says none.
        assertThat(members.first { it["agentId"] == writer.toString() }["icon"]).isEqualTo("pen")
        assertThat(members.first { it["kind"] == "PERSON" }["icon"]).isNull()
    }

    @Test
    fun `an asked agent in the side panel says its model's provider, also once the agent has gone`() {
        val uuid = UUID.randomUUID().toString()
        val chat = chats.save(ChatSession(workspaceId = workspaceId, conversationId = uuid, title = "panel", userId = "pt-alice"))
        val conversation = recorder.open(workspaceId, "chat", uuid)
        chat.llmSessionId = conversation
        chats.save(chat)
        val asked = recorder.openUnder(conversation, "write it")
        recorder.describeAgent(asked, """{"agent":"Writer $stamp","agentId":$writer,"model":"Claude $stamp"}""")
        // A temporary agent, dismissed since: its row is gone and only the model's name was recorded.
        val gone = recorder.openUnder(conversation, "check it")
        recorder.describeAgent(gone, """{"agent":"Checker","agentId":999999999,"model":"Llama $stamp"}""")
        val unknown = recorder.openUnder(conversation, "guess it")
        recorder.describeAgent(unknown, """{"agent":"Ghost","model":"Nothing here $stamp"}""")

        val rows = graphQlTester.document("""query { chatSidePanel(chatId: ${chat.id}) { subagents { sessionId providerType icon } } }""").execute()
            .path("chatSidePanel.subagents").entity(List::class.java).get().map { it as Map<*, *> }
        val byId = rows.associateBy { it["sessionId"] }
        val kinds = rows.associate { it["sessionId"] to it["providerType"] }
        assertThat(kinds[asked.toString()]).isEqualTo("ANTHROPIC")
        assertThat(kinds[gone.toString()]).isEqualTo("OLLAMA")
        assertThat(kinds[unknown.toString()]).isNull()
        assertThat(byId[asked.toString()]!!["icon"]).isEqualTo("pen")
        assertThat(byId[gone.toString()]!!["icon"]).isNull()
    }
}
