package io.mszymanski.orknux.server.chat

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
 * Which chats the list draws as working: the caller's own, in the workspace
 * asked about, with a turn in flight - and none once that turn is released.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChatsAnsweringTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val sessions: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val generations: ChatGenerations,
) {

    private var workspaceId: Long = 0
    private var otherWorkspaceId: Long = 0

    @BeforeEach
    fun workspaces() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "answering-${System.nanoTime()}")).id)
        otherWorkspaceId = requireNotNull(workspaces.save(Workspace(name = "answering-other-${System.nanoTime()}")).id)
    }

    private fun chat(workspace: Long = workspaceId, owner: String = "alice"): Long =
        requireNotNull(
            sessions.save(ChatSession(workspaceId = workspace, conversationId = UUID.randomUUID().toString(), title = "Answering", userId = owner)).id,
        )

    private fun answering(): List<String> =
        graphQlTester.document("{ chatsAnswering(workspaceId: $workspaceId) }").execute()
            .path("chatsAnswering").entityList(String::class.java).get()

    @Test
    fun `a chat is answering while its turn is in flight, and only the caller's own in this workspace are named`() {
        val mine = chat()
        val idle = chat()
        val elsewhere = chat(otherWorkspaceId)
        val bobs = chat(owner = "bob")
        val turns = listOf(mine, elsewhere, bobs).associateWith { ChatGeneration(durable = false) }
        try {
            turns.forEach { (id, generation) -> assertThat(generations.registerIfIdle(id, generation)).isTrue() }

            assertThat(answering()).containsExactly(mine.toString()).doesNotContain(idle.toString())

            generations.release(mine, requireNotNull(turns[mine]))
            assertThat(answering()).isEmpty()
        } finally {
            turns.forEach { (id, generation) -> generations.release(id, generation) }
        }
    }
}
