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
 * Issue #96: myNotificationCounts returns authoritative unread counts by category
 * without the 50-item feed cap (even when an unread mention is followed by >50 newer read notifications).
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class NotificationCountsTest(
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
        val role = roles.findByName("counts-member") ?: roles.save(Role(name = "counts-member"))
        val ws = workspaces.save(Workspace(name = "counts-ws").also { it.roles.add(role) })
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

    @Test
    fun `myNotificationCounts separates chat mentions and issuesAndTasks even beyond 50 newer read notifications`() {
        val chId = graphQlTester.document(
            """
            mutation (${'$'}input: CreateGroupChatInput!) {
                createGroupChat(input: ${'$'}input) { id }
            }
            """.trimIndent(),
        )
            .variable("input", mapOf("workspaceId" to workspaceId.toString(), "title" to "counts-room", "people" to listOf("bob")))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()
        val ch = groups.findById(chId).orElseThrow()

        // 1 older unread mention
        val m1 = chats.sayAsPerson(chId, "bob", "hey @alice older unread mention")
        chats.notifyMentioned(ch, m1)

        // 1 unread issue comment
        val issue = issues.save(Issue(workspaceId = workspaceId, number = 1, title = "Badge issue", reporter = "alice"))
        desk.commented(issue, "bob", "unread issue comment")

        // 55 newer READ notifications so myNotifications(50) would not even contain the older unread mention
        repeat(55) { i ->
            news.save(
                IssueNewsItem(
                    workspaceId = workspaceId,
                    issueId = issue.id,
                    issueNumber = issue.number,
                    issueTitle = issue.title,
                    kind = IssueNewsKind.COMMENT,
                    actor = "bob",
                    says = "read comment $i",
                    audienceKind = AssigneeKind.USER,
                    audienceName = "alice",
                    opened = true,
                ),
            )
        }

        val result = graphQlTester.document("query { myNotificationCounts { total chatMentions issuesAndTasks } }").execute()
        result.path("myNotificationCounts.total").entity(Int::class.java).isEqualTo(2)
        result.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(1)
        result.path("myNotificationCounts.issuesAndTasks").entity(Int::class.java).isEqualTo(1)
    }
}
