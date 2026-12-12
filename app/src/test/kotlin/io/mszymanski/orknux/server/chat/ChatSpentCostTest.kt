package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.model.LlmModel
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProvider
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.math.BigDecimal
import java.util.UUID

/**
 * What a chat has cost, for the line by its composer: its own session's spend
 * and every agent it asked, or, on a bare model with no session, its token
 * totals at that model's prices.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChatSpentCostTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val sessions: LlmSessionRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val models: LlmModelRepository,
) {

    private fun chat(workspaceId: Long, configure: (ChatSession) -> Unit): Long = requireNotNull(
        chats.save(
            ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "Costs", userId = "alice")
                .also(configure),
        ).id,
    )

    private fun cost(chatId: Long) = graphQlTester.document("{ chatSession(id: $chatId) { spentCost { amount partlyUnpriced } } }")
        .execute().errors().verify()

    @Test
    fun `a chat costs what its session and the agents it asked were charged`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "cost-${System.nanoTime()}")).id)
        val own = recorder.open(workspaceId, "chat", UUID.randomUUID().toString())
        val asked = recorder.openUnder(own, "Summarise")
        val askedInTurn = recorder.openUnder(asked, "Look it up")
        sessions.addSpend(own, 1000, 100, 0, BigDecimal("1.25"), false)
        sessions.addSpend(asked, 1000, 100, 0, BigDecimal("0.50"), false)
        sessions.addSpend(askedInTurn, 1000, 100, 0, BigDecimal.ZERO, true)
        val chatId = chat(workspaceId) { it.llmSessionId = own }

        cost(chatId)
            .path("chatSession.spentCost.amount").entity(String::class.java).isEqualTo("1.75")
            .path("chatSession.spentCost.partlyUnpriced").entity(Boolean::class.java).isEqualTo(true)
    }

    @Test
    fun `a bare-model chat is priced from its totals, and nothing spent is no cost`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "cost-${System.nanoTime()}")).id)
        val providerId = requireNotNull(
            providers.save(ModelProvider(workspaceId = workspaceId, name = "Priced", endpoint = "http://priced.invalid")).id,
        )
        val modelId = requireNotNull(
            models.save(
                LlmModel(providerId = providerId, name = "Priced", modelId = "priced").apply {
                    inputCostPerMillion = BigDecimal("2")
                    outputCostPerMillion = BigDecimal("10")
                },
            ).id,
        )
        val spent = chat(workspaceId) {
            it.modelId = modelId
            it.spentInputTokens = 1_000_000
            it.spentOutputTokens = 100_000
        }
        cost(spent)
            .path("chatSession.spentCost.amount").entity(String::class.java).isEqualTo("3")
            .path("chatSession.spentCost.partlyUnpriced").entity(Boolean::class.java).isEqualTo(false)

        val silent = chat(workspaceId) { it.modelId = modelId }
        cost(silent).path("chatSession.spentCost").valueIsNull()
    }
}
