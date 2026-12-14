package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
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

/**
 * Direct conversations: a group chat of exactly two people, listed among their
 * Chats and never among Channels, read by the two of them and by nobody else.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatDirectTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol").forEach { (name, shown) ->
            // As these tests expect - named so, and able to open the workspace - even where another test made the
            // account first, under another name or without its access.
            val held = users.findByUsername(name)
            if (held == null) {
                users.save(AppUser(username = name, displayName = shown, type = UserType.INTERNAL).also { it.resolvedAdmin = true })
            } else if (held.displayName != shown || !held.resolvedAdmin) {
                users.save(held.also { it.displayName = shown; it.resolvedAdmin = true })
            }
        }
    }

    @Test
    fun `starting a direct conversation twice reopens the one there, and the other person has it under their own Chats`() {
        val id = start("bob")
        assertThat(start("bob")).isEqualTo(id)
        // Whichever of the two starts it, it is the same conversation.
        assertThat(asPerson("bob") { start("alice") }).isEqualTo(id)

        // Alice sees Bob's name, Bob sees Alice's; both see a direct conversation and neither may delete it.
        graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id title direct mayDelete members { kind username } } }""").execute()
            .path("directChats[*].id").entityList(Long::class.java).containsExactly(id)
            .path("directChats[0].title").entity(String::class.java).isEqualTo("Bob Builder")
            .path("directChats[0].direct").entity(Boolean::class.java).isEqualTo(true)
            .path("directChats[0].mayDelete").entity(Boolean::class.java).isEqualTo(false)
            .path("directChats[0].members[*].username").entityList(String::class.java).containsExactly("alice", "bob")
        asPerson("bob") {
            graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id title } }""").execute()
                .path("directChats[0].title").entity(String::class.java).isEqualTo("Alice Admin")
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "hello Alice") { authorName } }""").execute()
                .path("sendGroupChatMessage.authorName").entity(String::class.java).isEqualTo("Bob Builder")
        }
        graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { unreadCount } }""").execute()
            .path("directChats[0].unreadCount").entity(Int::class.java).isEqualTo(1)
        graphQlTester.document("""{ groupChatMessages(id: $id) { content username } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).containsExactly("hello Alice")

        // It is not a channel, for either of them.
        val channel = graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "Planning", people: ["bob"] }) { id direct } }""",
        ).execute().path("createGroupChat.direct").entity(Boolean::class.java).isEqualTo(false)
            .path("createGroupChat.id").entity(Long::class.java).get()
        graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { id } }""").execute()
            .path("groupChats[*].id").entityList(Long::class.java).containsExactly(channel)
        asPerson("bob") {
            graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { id } }""").execute()
                .path("groupChats[*].id").entityList(Long::class.java).containsExactly(channel)
        }

        // Started once, audited once - and what was said is not in the audit.
        val said = audit.findAll().map { it.message }
        assertThat(said.filter { it.startsWith("Direct conversation") }).containsExactly("Direct conversation between alice and bob started")
        assertThat(said).noneMatch { it.contains("hello Alice") }
    }

    @Test
    fun `a third person cannot read a direct conversation, nor be brought into one`() {
        val id = start("bob")
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "just us") { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()

        // Carol administers the installation and still does not see it, in any door.
        asPerson("carol") {
            graphQlTester.document("""{ groupChat(id: $id) { id } }""").execute().path("groupChat").valueIsNull()
            graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id } }""").execute()
                .path("directChats").entityList(Any::class.java).hasSize(0)
            graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "hi") { index } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }

        // The two of them cannot widen it, rename it, delete it, or take each other out.
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatPeopleFixed")
        }
        graphQlTester.document("""mutation { renameGroupChat(id: $id, title: "Ours") { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatNotRenamable")
        }
        graphQlTester.document("""mutation { deleteGroupChat(id: $id) }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatNotDeletable")
        }
        val bob = graphQlTester.document("""{ groupChat(id: $id) { members { id username } } }""").execute()
            .path("groupChat.members").entityList(Map::class.java).get().first { it["username"] == "bob" }["id"]
        graphQlTester.document("""mutation { removeGroupChatMember(id: $id, memberId: $bob) { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatPeopleFixed")
        }
        graphQlTester.document("""mutation { startDirectChat(workspaceId: $workspaceId, username: "alice") { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("DirectChatWithYourself")
        }
        graphQlTester.document("""mutation { startDirectChat(workspaceId: $workspaceId, username: "nobody") { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatPersonUnknown")
        }
    }

    @Test
    fun `hiding one is for yourself, and it comes back when somebody writes in it`() {
        val id = start("bob")
        graphQlTester.document("""mutation { leaveGroupChat(id: $id) }""").execute().path("leaveGroupChat").entity(Boolean::class.java).isEqualTo(true)
        graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id } }""").execute()
            .path("directChats").entityList(Any::class.java).hasSize(0)
        // Still there, and still Alice's to read; Bob keeps it in his list.
        graphQlTester.document("""{ groupChat(id: $id) { id } }""").execute().path("groupChat.id").entity(Long::class.java).isEqualTo(id)
        asPerson("bob") {
            graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id } }""").execute()
                .path("directChats[*].id").entityList(Long::class.java).containsExactly(id)
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "still there?") { index } }""").execute()
                .path("sendGroupChatMessage.index").hasValue()
        }
        graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id unreadCount } }""").execute()
            .path("directChats[*].id").entityList(Long::class.java).containsExactly(id)
            .path("directChats[0].unreadCount").entity(Int::class.java).isEqualTo(1)

        // Hidden again, starting it again brings it back too.
        graphQlTester.document("""mutation { leaveGroupChat(id: $id) }""").execute().path("leaveGroupChat").hasValue()
        assertThat(start("bob")).isEqualTo(id)
        graphQlTester.document("""{ directChats(workspaceId: $workspaceId) { id } }""").execute()
            .path("directChats[*].id").entityList(Long::class.java).containsExactly(id)
    }

    private fun start(username: String): Long =
        graphQlTester.document("""mutation { startDirectChat(workspaceId: $workspaceId, username: "$username") { id } }""")
            .execute().path("startDirectChat.id").entity(Long::class.java).get()

    private fun <T> asPerson(name: String, block: () -> T): T {
        val before = SecurityContextHolder.getContext()
        val context = SecurityContextHolder.createEmptyContext()
        context.authentication = UsernamePasswordAuthenticationToken(name, "n/a", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        SecurityContextHolder.setContext(context)
        try {
            return block()
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }
}
