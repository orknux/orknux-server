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

        val result = graphQlTester.document("query { myNotificationCounts { total chatMentions chatMessagesOrMentions issuesAndTasks } }").execute()
        result.path("myNotificationCounts.total").entity(Int::class.java).isEqualTo(2)
        // And the two that are counted can be listed, though neither is among the newest fifty (#128).
        graphQlTester.document("{ myNotifications(limit: 50) { unread } }").execute()
            .path("myNotifications[*].unread").entityList(Boolean::class.java).get().let { assertThat(it).hasSize(50).containsOnly(false) }
        graphQlTester.document("{ myNotifications(unread: true) { says unread } }").execute()
            .path("myNotifications[*].unread").entityList(Boolean::class.java).get().let { assertThat(it).containsExactly(true, true) }
        result.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(1)
        result.path("myNotificationCounts.chatMessagesOrMentions").entity(Int::class.java).isEqualTo(1)
        result.path("myNotificationCounts.issuesAndTasks").entity(Int::class.java).isEqualTo(1)

        // The chat page's list is about chats alone, and the tracker's fifty newer ones do not push its own out (#155).
        fun kinds(asked: String) = graphQlTester.document("{ myNotifications($asked) { kind } }").execute()
            .path("myNotifications[*].kind").entityList(String::class.java).get()
        assertThat(kinds("chat: true")).containsExactly("NOTE")
        assertThat(kinds("chat: true, unread: true")).containsExactly("NOTE")
        assertThat(kinds("chat: false, unread: true")).containsExactly("COMMENT")

        // And its Mark all as read leaves the issue's waiting in the bell.
        graphQlTester.document("mutation { readMyNotifications(chat: true) }").execute().path("readMyNotifications").entity(Int::class.java).isEqualTo(1)
        val left = graphQlTester.document("{ myNotificationCounts { chatMentions issuesAndTasks } }").execute()
        left.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(0)
        left.path("myNotificationCounts.issuesAndTasks").entity(Int::class.java).isEqualTo(1)
    }

    @Test
    fun `chatMessagesOrMentions computes exact distinct union within a channel and across workspaces`() {
        val role = roles.findByName("counts-member")!!
        val ws2 = workspaces.save(Workspace(name = "counts-ws-2").also { it.roles.add(role) })
        val ws2Id = requireNotNull(ws2.id)

        val ch1Id = graphQlTester.document(
            "mutation (\$input: CreateGroupChatInput!) { createGroupChat(input: \$input) { id } }",
        )
            .variable("input", mapOf("workspaceId" to workspaceId.toString(), "title" to "ws1-room", "people" to listOf("bob")))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()
        val ch2Id = graphQlTester.document(
            "mutation (\$input: CreateGroupChatInput!) { createGroupChat(input: \$input) { id } }",
        )
            .variable("input", mapOf("workspaceId" to ws2Id.toString(), "title" to "ws2-room", "people" to listOf("bob")))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()
        val ch1 = groups.findById(ch1Id).orElseThrow()
        val ch2 = groups.findById(ch2Id).orElseThrow()

        // 1 plain unread message in workspace 1 + 1 unread mention in workspace 2 -> distinct union is 2 (not 1!)
        chats.sayAsPerson(ch1Id, "bob", "plain message in ws1")
        val mWs2 = chats.sayAsPerson(ch2Id, "bob", "hey @alice mention in ws2")
        chats.notifyMentioned(ch2, mWs2)

        val crossWs = graphQlTester.document("query { myNotificationCounts { total chatMentions chatMessagesOrMentions issuesAndTasks } }").execute()
        crossWs.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(1)
        crossWs.path("myNotificationCounts.chatMessagesOrMentions").entity(Int::class.java).isEqualTo(2)

        // Adding a mention in workspace 1 (same channel as the plain message) -> 3 distinct unread messages, 2 mentions (never double-counted!)
        val mWs1 = chats.sayAsPerson(ch1Id, "bob", "hey @alice mention in ws1")
        chats.notifyMentioned(ch1, mWs1)

        val overlapping = graphQlTester.document("query { myNotificationCounts { total chatMentions chatMessages chatMessagesOrMentions issuesAndTasks } }").execute()
        overlapping.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(2)
        overlapping.path("myNotificationCounts.chatMessages").entity(Int::class.java).isEqualTo(3)
        overlapping.path("myNotificationCounts.chatMessagesOrMentions").entity(Int::class.java).isEqualTo(3)
    }

    @Test
    fun `chatMessages excludes read channel messages even when their mention notification remains unread`() {
        val chId = graphQlTester.document(
            "mutation (\$input: CreateGroupChatInput!) { createGroupChat(input: \$input) { id } }",
        )
            .variable("input", mapOf("workspaceId" to workspaceId.toString(), "title" to "read-mention-room", "people" to listOf("bob")))
            .execute()
            .path("createGroupChat.id")
            .entity(String::class.java)
            .get()
            .toLong()
        val ch = groups.findById(chId).orElseThrow()

        val mentioned = chats.sayAsPerson(chId, "bob", "hey @alice read this channel message")
        chats.notifyMentioned(ch, mentioned)

        // Alice reads the channel message itself, while the bell mention notification remains unread.
        graphQlTester.document("mutation (\$id: ID!) { markGroupChatRead(id: \$id) { id } }")
            .variable("id", chId.toString())
            .execute()
            .errors()
            .verify()

        val result = graphQlTester.document("query { myNotificationCounts { total chatMentions chatMessages chatMessagesOrMentions issuesAndTasks } }").execute()
        result.path("myNotificationCounts.chatMessages").entity(Int::class.java).isEqualTo(0)
        result.path("myNotificationCounts.chatMentions").entity(Int::class.java).isEqualTo(1)
        result.path("myNotificationCounts.chatMessagesOrMentions").entity(Int::class.java).isEqualTo(1)
    }
}
