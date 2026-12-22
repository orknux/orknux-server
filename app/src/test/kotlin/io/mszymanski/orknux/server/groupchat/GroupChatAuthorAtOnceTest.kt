package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfSystemProperty
import org.mockito.ArgumentMatchers.anyList
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.doAnswer
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * A channel message and who said it are there at the same instant.
 *
 * The message store commits by itself, in the middle of the write, and the author was written after it: a reader in
 * between got an answer from nobody. Read here from another thread at exactly that point, the store's save having
 * returned and the rest of the write not yet run.
 */
@DisabledIfSystemProperty(
    named = "orknux.test.database", matches = "sqlite",
    disabledReason = "SQLite is used through one connection: nothing else can read while a message is being written",
)
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatAuthorAtOnceTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val chats: GroupChats,
) {

    @MockitoSpyBean
    private lateinit var history: ChatMemoryRepository

    @Test
    fun `a message is never read without its author`() {
        val workspaceId = requireNotNull(workspaces.save(Workspace(name = "at once ${System.nanoTime()}")).id)
        val id = graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "At once", people: [], agents: [] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()

        val between = mutableListOf<List<GroupSaid>>()
        doAnswer { call ->
            call.callRealMethod()
            between += CompletableFuture.supplyAsync { chats.thread(groups.findById(id).get()) }.get(20, TimeUnit.SECONDS)
            null
        }.`when`(history).saveAll(anyString(), anyList())

        chats.sayAsPerson(id, "alice", "hello")

        assertThat(between).hasSize(1)
        // Either nothing is there yet, or all of it is.
        assertThat(between.single()).allSatisfy { said -> assertThat(said.userId).isEqualTo("alice") }
        assertThat(chats.thread(groups.findById(id).get()).map { it.userId to it.content }).containsExactly("alice" to "hello")
    }
}
