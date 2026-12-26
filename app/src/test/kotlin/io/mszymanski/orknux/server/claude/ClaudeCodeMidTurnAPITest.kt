package io.mszymanski.orknux.server.claude

import io.mszymanski.orknux.server.chat.ChatGeneration
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatService
import io.mszymanski.orknux.server.chat.ChatSession
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.util.UUID

/**
 * The page's door for a message written while My Claude Code answers -
 * `postChatMessageDuringTurn`, the one an agent's chat writes into its turn
 * through - refusing in words a client can translate when no Claude Code is
 * connected to take it. What happens when one is is [ClaudeCodeChatsTest]'s,
 * which drives a plugin.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ClaudeCodeMidTurnAPITest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val service: ChatService,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val generations: ChatGenerations,
) {

    @BeforeEach
    fun setUp() {
        bridge.forceAvailable = true
    }

    @AfterEach
    fun tearDown() {
        bridge.forceAvailable = null
    }

    @Test
    fun `a message written mid-turn to a Claude Code that is not connected is refused with a code, and nothing is written`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-mid-turn-" + System.nanoTime())).id)
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "New chat", userId = "alice"))
        val chat = service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE)
        val chatId = requireNotNull(chat.id)
        val generation = ChatGeneration(durable = false)
        check(generations.registerIfIdle(chatId, generation))
        try {
            graphQlTester.document("""mutation { postChatMessageDuringTurn(id: $chatId, text: "are you there?") }""")
                .execute().errors().satisfy { errors ->
                    assertThat(errors).singleElement().satisfies({ error ->
                        assertThat(error.message).isEqualTo(ClaudeCodeChats.NOT_CONNECTED)
                        assertThat(error.extensions?.get("code")).isEqualTo("ChatClaudeCodeNotConnected")
                    })
                }
            assertThat(history.findByConversationId(chat.conversationId)).isEmpty()
        } finally {
            generations.release(chatId, generation)
        }
    }

    @Test
    fun `with no turn running it is not taken, and the page sends it as a turn of its own`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "claude-mid-turn-" + System.nanoTime())).id)
        val made = chats.save(ChatSession(workspaceId = workspaceId, conversationId = UUID.randomUUID().toString(), title = "New chat", userId = "alice"))
        val chatId = requireNotNull(service.chooseOwn(requireNotNull(made.id), io.mszymanski.orknux.server.claude.OwnAssistant.CLAUDE).id)

        graphQlTester.document("""mutation { postChatMessageDuringTurn(id: $chatId, text: "hello") }""")
            .execute().path("postChatMessageDuringTurn").entity(Boolean::class.java).isEqualTo(false)
    }
}
