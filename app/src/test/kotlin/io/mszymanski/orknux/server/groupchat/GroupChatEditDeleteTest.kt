package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import java.util.concurrent.TimeUnit

/**
 * Editing and deleting messages in channels and direct chats (issue #126).
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatEditDeleteTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val hub: GroupChatHub,
    @Autowired val chats: GroupChats,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        workspaces.deleteAll()
        val memberRole = roles.findByName("edit-delete-member") ?: roles.save(Role(name = "edit-delete-member"))
        val ws = workspaces.save(Workspace(name = "edit-delete-ws").also { it.roles.add(memberRole) })
        workspaceId = requireNotNull(ws.id)
        upsertUser("alice", "Alice Admin", admin = true, role = null)
        upsertUser("bob", "Bob Member", admin = false, role = memberRole)
        upsertUser("carol", "Carol Member", admin = false, role = memberRole)
    }

    private fun upsertUser(username: String, displayName: String, admin: Boolean, role: Role?) {
        val held = users.findByUsername(username)
        val user = held ?: AppUser(username = username, displayName = displayName, type = UserType.INTERNAL)
        user.displayName = displayName
        user.resolvedAdmin = admin
        user.roles.clear()
        if (role != null) {
            user.roles.add(role)
            user.resolvedRoles = role.id.toString()
        } else {
            user.resolvedRoles = null
        }
        users.save(user)
    }

    private fun <T> asUser(username: String, admin: Boolean = false, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        try {
            val roles = if (admin) listOf(SimpleGrantedAuthority("ROLE_ADMINS")) else listOf(SimpleGrantedAuthority("ROLE_USER"))
            val ctx = SecurityContextHolder.createEmptyContext()
            ctx.authentication = UsernamePasswordAuthenticationToken(username, "n/a", roles)
            SecurityContextHolder.setContext(ctx)
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    private fun createChannel(title: String, people: List<String> = listOf("bob", "carol")): Long =
        graphQlTester.document(
            """
            mutation (${'$'}input: CreateGroupChatInput!) {
                createGroupChat(input: ${'$'}input) { id }
            }
            """.trimIndent(),
        )
            .variable("input", mapOf("workspaceId" to workspaceId.toString(), "title" to title, "people" to people))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()

    private fun send(groupId: Long, text: String, replyTo: Int? = null, parentIndex: Int? = null): Int =
        graphQlTester.document(
            """
            mutation (${'$'}id: ID!, ${'$'}text: String!, ${'$'}replyTo: Int, ${'$'}parentIndex: Int) {
                sendGroupChatMessage(id: ${'$'}id, text: ${'$'}text, replyTo: ${'$'}replyTo, parentIndex: ${'$'}parentIndex) { index }
            }
            """.trimIndent(),
        )
            .variable("id", groupId.toString())
            .variable("text", text)
            .variable("replyTo", replyTo)
            .variable("parentIndex", parentIndex)
            .execute()
            .path("sendGroupChatMessage.index")
            .entity(Int::class.java)
            .get()

    @Test
    fun `author edits own message, broadcasts message_edited, and non-author or empty edits are refused`() {
        val groupId = createChannel("edit-room")
        val idx = send(groupId, "original wording")
        val queue = hub.follow(groupId)
        try {
            val edited = graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!, ${'$'}text: String!) {
                    editGroupChatMessage(id: ${'$'}id, index: ${'$'}index, text: ${'$'}text) {
                        index content editedAt deleted
                    }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("index", idx)
                .variable("text", "updated wording")
                .execute()

            edited.path("editGroupChatMessage.content").entity(String::class.java).isEqualTo("updated wording")
            edited.path("editGroupChatMessage.editedAt").hasValue()
            edited.path("editGroupChatMessage.deleted").entity(Boolean::class.java).isEqualTo(false)

            val frame = queue.poll(2, TimeUnit.SECONDS)
            assertThat(frame).isNotNull
            assertThat(frame!!.event).isEqualTo("message_edited")
            val payload = frame.payload as GroupChatMessageView
            assertThat(payload.content).isEqualTo("updated wording")
            assertThat(payload.editedAt).isNotNull()

            // Non-author cannot edit
            asUser("bob", admin = false) {
                graphQlTester.document(
                    """
                    mutation (${'$'}id: ID!, ${'$'}index: Int!, ${'$'}text: String!) {
                        editGroupChatMessage(id: ${'$'}id, index: ${'$'}index, text: ${'$'}text) { index }
                    }
                    """.trimIndent(),
                )
                    .variable("id", groupId.toString())
                    .variable("index", idx)
                    .variable("text", "hijacked")
                    .execute()
                    .errors()
                    .expect { it.message?.contains("author", ignoreCase = true) == true }
            }

            // Empty text refused
            graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!, ${'$'}text: String!) {
                    editGroupChatMessage(id: ${'$'}id, index: ${'$'}index, text: ${'$'}text) { index }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("index", idx)
                .variable("text", "   ")
                .execute()
                .errors()
                .expect { it.message?.contains("nothing to send", ignoreCase = true) == true }
        } finally {
            hub.leave(groupId, queue)
        }
    }

    @Test
    fun `delete wipes content from store, clears reactions, tombstones quotes, hides from search, and broadcasts message_deleted`() {
        val groupId = createChannel("delete-room")
        val secretIdx = send(groupId, "super-secret-token-123")
        val replyIdx = asUser("bob", admin = false) { send(groupId, "quoting secret", replyTo = secretIdx) }
        // React to the original message
        graphQlTester.document(
            """
            mutation (${'$'}g: ID!, ${'$'}i: Int!) {
                reactToGroupChatMessage(groupChatId: ${'$'}g, messageIndex: ${'$'}i, emoji: "👍", on: true) { emoji }
            }
            """.trimIndent(),
        )
            .variable("g", groupId.toString())
            .variable("i", secretIdx)
            .execute()
            .errors()
            .verify()

        val queue = hub.follow(groupId)
        try {
            val res = graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!) {
                    deleteGroupChatMessage(id: ${'$'}id, index: ${'$'}index) {
                        index content editedAt deleted reactions { emoji }
                    }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("index", secretIdx)
                .execute()

            res.path("deleteGroupChatMessage.deleted").entity(Boolean::class.java).isEqualTo(true)
            res.path("deleteGroupChatMessage.content").entity(String::class.java).isEqualTo("")
            res.path("deleteGroupChatMessage.editedAt").valueIsNull()
            res.path("deleteGroupChatMessage.reactions").entityList(Map::class.java).hasSize(0)

            val frame = queue.poll(2, TimeUnit.SECONDS)
            assertThat(frame).isNotNull
            assertThat(frame!!.event).isEqualTo("message_deleted")

            // Stored chat memory text is wiped
            val group = groups.findById(groupId).orElseThrow()
            assertThat(history.findByConversationId(group.conversationId)[secretIdx].text).isEmpty()

            // Quote pointing to it reads as deleted with null text
            val messages = chats.thread(group)
            assertThat(messages[secretIdx].deleted).isTrue()
            assertThat(messages[secretIdx].content).isEmpty()
            assertThat(messages[replyIdx].quote?.deleted).isTrue()
            assertThat(messages[replyIdx].quote?.text).isNull()

            // Search does not return the deleted message
            graphQlTester.document(
                """
                query (${'$'}id: ID!, ${'$'}q: String!) {
                    searchGroupChatMessages(id: ${'$'}id, query: ${'$'}q) { index }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("q", "super-secret-token")
                .execute()
                .path("searchGroupChatMessages")
                .entityList(Map::class.java)
                .hasSize(0)

            // Cannot edit a deleted message
            graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!, ${'$'}text: String!) {
                    editGroupChatMessage(id: ${'$'}id, index: ${'$'}index, text: ${'$'}text) { index }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("index", secretIdx)
                .variable("text", "revive")
                .execute()
                .errors()
                .expect { it.message?.contains("deleted", ignoreCase = true) == true }
        } finally {
            hub.leave(groupId, queue)
        }
    }

    @Test
    fun `channel admin can delete another member's message, non-admin cannot, and thread reply delete updates replyCount`() {
        val groupId = createChannel("mod-room")
        val rootIdx = send(groupId, "thread root")
        val bobReply = asUser("bob", admin = false) { send(groupId, "bob's reply", parentIndex = rootIdx) }

        // Carol (non-author, non-admin) cannot delete Bob's reply
        asUser("carol", admin = false) {
            graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!) {
                    deleteGroupChatMessage(id: ${'$'}id, index: ${'$'}index) { index }
                }
                """.trimIndent(),
            )
                .variable("id", groupId.toString())
                .variable("index", bobReply)
                .execute()
                .errors()
                .expect { it.message?.contains("delete", ignoreCase = true) == true }
        }

        // Alice (workspace admin) can delete Bob's reply in a channel
        graphQlTester.document(
            """
            mutation (${'$'}id: ID!, ${'$'}index: Int!) {
                deleteGroupChatMessage(id: ${'$'}id, index: ${'$'}index) { index deleted }
            }
            """.trimIndent(),
        )
            .variable("id", groupId.toString())
            .variable("index", bobReply)
            .execute()
            .path("deleteGroupChatMessage.deleted")
            .entity(Boolean::class.java)
            .isEqualTo(true)

        // Root replyCount drops back to 0
        graphQlTester.document(
            """
            query (${'$'}id: ID!) {
                groupChatMessages(id: ${'$'}id) { index replyCount deleted }
            }
            """.trimIndent(),
        )
            .variable("id", groupId.toString())
            .execute()
            .path("groupChatMessages[0].replyCount")
            .entity(Int::class.java)
            .isEqualTo(0)
    }

    @Test
    fun `direct chat allows author edit and delete but refuses admin deleting the other person's message`() {
        val directId = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}u: String!) {
                startDirectChat(workspaceId: ${'$'}w, username: ${'$'}u) { id mayModerate }
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("u", "bob")
            .execute()
            .let { resp ->
                resp.path("startDirectChat.mayModerate").entity(Boolean::class.java).isEqualTo(false)
                resp.path("startDirectChat.id").entity(String::class.java).get().toLong()
            }

        val bobMsg = asUser("bob", admin = false) { send(directId, "hello alice") }

        // Even though alice is admin, direct chats do not allow deleting the other person's message
        graphQlTester.document(
            """
            mutation (${'$'}id: ID!, ${'$'}index: Int!) {
                deleteGroupChatMessage(id: ${'$'}id, index: ${'$'}index) { index }
            }
            """.trimIndent(),
        )
            .variable("id", directId.toString())
            .variable("index", bobMsg)
            .execute()
            .errors()
            .expect { it.message?.contains("delete", ignoreCase = true) == true }

        // Bob can edit and delete his own direct message
        asUser("bob", admin = false) {
            graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!, ${'$'}text: String!) {
                    editGroupChatMessage(id: ${'$'}id, index: ${'$'}index, text: ${'$'}text) { content editedAt }
                }
                """.trimIndent(),
            )
                .variable("id", directId.toString())
                .variable("index", bobMsg)
                .variable("text", "edited hello alice")
                .execute()
                .path("editGroupChatMessage.content")
                .entity(String::class.java)
                .isEqualTo("edited hello alice")

            graphQlTester.document(
                """
                mutation (${'$'}id: ID!, ${'$'}index: Int!) {
                    deleteGroupChatMessage(id: ${'$'}id, index: ${'$'}index) { deleted }
                }
                """.trimIndent(),
            )
                .variable("id", directId.toString())
                .variable("index", bobMsg)
                .execute()
                .path("deleteGroupChatMessage.deleted")
                .entity(Boolean::class.java)
                .isEqualTo(true)
        }
    }
}
