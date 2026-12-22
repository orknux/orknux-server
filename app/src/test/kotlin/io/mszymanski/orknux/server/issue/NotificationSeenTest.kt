package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.groupchat.GroupChatRepository
import io.mszymanski.orknux.server.groupchat.GroupChats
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
import org.springframework.security.test.context.support.WithMockUser

/**
 * Issues #85 and #128: marking a channel read clears bell notifications up to the seen message index,
 * leaving notifications for newer messages or other channels unread; readMyNotificationsFor clears
 * notifications for a viewed issue or task.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class NotificationSeenTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val chats: GroupChats,
    @Autowired val desk: IssueNewsDesk,
    @Autowired val news: IssueNewsRepository,
    @Autowired val issues: IssueRepository,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        news.deleteAll()
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        issues.deleteAll()
        workspaces.deleteAll()
        val role = roles.findByName("notif-member") ?: roles.save(Role(name = "notif-member"))
        val ws = workspaces.save(Workspace(name = "notif-ws").also { it.roles.add(role) })
        workspaceId = requireNotNull(ws.id)
        upsert("alice", "Alice", admin = true, role = null)
        upsert("bob", "Bob", admin = false, role = role)
    }

    private fun upsert(username: String, name: String, admin: Boolean, role: Role?) {
        val user = users.findByUsername(username) ?: AppUser(username = username, displayName = name, type = UserType.INTERNAL)
        user.displayName = name
        user.resolvedAdmin = admin
        user.roles.clear()
        if (role != null) {
            user.roles.add(role)
            user.resolvedRoles = role.id.toString()
        }
        users.save(user)
    }

    private fun bellCount(): Int =
        graphQlTester.document("query { myNotificationCount }")
            .execute()
            .path("myNotificationCount")
            .entity(Int::class.java)
            .get()

    private fun createRoom(title: String): Long =
        graphQlTester.document(
            """
            mutation (${'$'}input: CreateGroupChatInput!) {
                createGroupChat(input: ${'$'}input) { id }
            }
            """.trimIndent(),
        )
            .variable("input", mapOf("workspaceId" to workspaceId.toString(), "title" to title, "people" to listOf("bob")))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()

    @Test
    fun `marking a channel read clears its bell notifications up to the seen message while keeping other channels unread`() {
        val ch1Id = createRoom("room-1")
        val ch2Id = createRoom("room-2")
        val ch1 = groups.findById(ch1Id).orElseThrow()
        val ch2 = groups.findById(ch2Id).orElseThrow()

        val m1 = chats.sayAsPerson(ch1Id, "bob", "hey @alice look here")
        chats.notifyMentioned(ch1, m1)
        val m2 = chats.sayAsPerson(ch2Id, "bob", "hey @alice in room 2")
        chats.notifyMentioned(ch2, m2)

        assertThat(bellCount()).isEqualTo(2)

        // Marking room-1 read clears room-1's notification, leaving room-2 unread
        graphQlTester.document("mutation (\$id: ID!) { markGroupChatRead(id: \$id) { id } }")
            .variable("id", ch1Id.toString())
            .execute()
            .errors()
            .verify()

        assertThat(bellCount()).isEqualTo(1)

        // Another mention in room-1 arrives later and shows up in the bell again
        val m3 = chats.sayAsPerson(ch1Id, "bob", "another ping @alice")
        chats.notifyMentioned(ch1, m3)
        assertThat(bellCount()).isEqualTo(2)
    }

    @Test
    fun `readMyNotificationsFor clears unread notifications for a viewed issue without clearing other issues`() {
        val i1 = issues.save(Issue(workspaceId = workspaceId, number = 1, title = "First", reporter = "alice"))
        val i2 = issues.save(Issue(workspaceId = workspaceId, number = 2, title = "Second", reporter = "alice"))
        desk.commented(i1, "bob", "comment on first")
        desk.commented(i2, "bob", "comment on second")

        assertThat(bellCount()).isEqualTo(2)

        val cleared = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}n: Int) {
                readMyNotificationsFor(workspaceId: ${'$'}w, issueNumber: ${'$'}n)
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("n", 1)
            .execute()
            .path("readMyNotificationsFor")
            .entity(Int::class.java)
            .get()

        assertThat(cleared).isEqualTo(1)
        assertThat(bellCount()).isEqualTo(1)
    }
}
