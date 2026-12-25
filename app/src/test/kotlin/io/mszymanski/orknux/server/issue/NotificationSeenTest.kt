package io.mszymanski.orknux.server.issue

import io.mszymanski.orknux.server.groupchat.GroupChatEvent
import io.mszymanski.orknux.server.groupchat.GroupChatHub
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.test.context.support.WithMockUser
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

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
    @Autowired val notificationApi: NotificationAPI,
    @Autowired val hub: GroupChatHub,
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
    fun `readMyNotificationsFor clears only seen channel message indices while keeping unseen messages and other channels unread`() {
        val ch1Id = createRoom("room-1")
        val ch2Id = createRoom("room-2")
        val ch1 = groups.findById(ch1Id).orElseThrow()
        val ch2 = groups.findById(ch2Id).orElseThrow()

        val m1 = chats.sayAsPerson(ch1Id, "bob", "hey @alice look at message 1")
        chats.notifyMentioned(ch1, m1)
        val m2 = chats.sayAsPerson(ch1Id, "bob", "hey @alice off-screen message 2")
        chats.notifyMentioned(ch1, m2)
        val mOther = chats.sayAsPerson(ch2Id, "bob", "hey @alice in room 2")
        chats.notifyMentioned(ch2, mOther)

        assertThat(bellCount()).isEqualTo(3)

        // markGroupChatRead alone must not blindly clear unseen channel notifications
        graphQlTester.document("mutation (\$id: ID!) { markGroupChatRead(id: \$id) { id } }")
            .variable("id", ch1Id.toString())
            .execute()
            .errors()
            .verify()
        assertThat(bellCount()).isEqualTo(3)

        // Marking only m1 as seen clears m1, leaving m2 (same channel, unseen) and mOther (room 2) unread
        val cleared1 = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}g: ID!, ${'$'}idx: [Int!]) {
                readMyNotificationsFor(workspaceId: ${'$'}w, groupChatId: ${'$'}g, messageIndices: ${'$'}idx)
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("g", ch1Id.toString())
            .variable("idx", listOf(m1.index))
            .execute()
            .path("readMyNotificationsFor")
            .entity(Int::class.java)
            .get()

        assertThat(cleared1).isEqualTo(1)
        assertThat(bellCount()).isEqualTo(2)

        // Marking m2 as seen clears m2, leaving only room-2 unread
        val cleared2 = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}g: ID!, ${'$'}idx: [Int!]) {
                readMyNotificationsFor(workspaceId: ${'$'}w, groupChatId: ${'$'}g, messageIndices: ${'$'}idx)
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("g", ch1Id.toString())
            .variable("idx", listOf(m2.index))
            .execute()
            .path("readMyNotificationsFor")
            .entity(Int::class.java)
            .get()

        assertThat(cleared2).isEqualTo(1)
        assertThat(bellCount()).isEqualTo(1)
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

    @Test
    fun `readMyNotificationsFor with seenCommentIds clears only rendered comments and keeps newer comments unread`() {
        val i1 = issues.save(Issue(workspaceId = workspaceId, number = 1, title = "First", reporter = "alice"))
        desk.commented(i1, "bob", "first comment", commentId = 101L)
        desk.commented(i1, "bob", "second comment", commentId = 102L)

        assertThat(bellCount()).isEqualTo(2)

        val clearedFirst = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}n: Int, ${'$'}c: [ID!]) {
                readMyNotificationsFor(workspaceId: ${'$'}w, issueNumber: ${'$'}n, seenCommentIds: ${'$'}c)
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("n", 1)
            .variable("c", listOf("101"))
            .execute()
            .path("readMyNotificationsFor")
            .entity(Int::class.java)
            .get()

        assertThat(clearedFirst).isEqualTo(1)
        assertThat(bellCount()).isEqualTo(1)

        val clearedSecond = graphQlTester.document(
            """
            mutation (${'$'}w: ID!, ${'$'}n: Int, ${'$'}c: [ID!]) {
                readMyNotificationsFor(workspaceId: ${'$'}w, issueNumber: ${'$'}n, seenCommentIds: ${'$'}c)
            }
            """.trimIndent(),
        )
            .variable("w", workspaceId.toString())
            .variable("n", 1)
            .variable("c", listOf("101", "102"))
            .execute()
            .path("readMyNotificationsFor")
            .entity(Int::class.java)
            .get()

        assertThat(clearedSecond).isEqualTo(1)
        assertThat(bellCount()).isEqualTo(0)
    }

    @Test
    fun `setMyChannelFocus tracks focused channels per client so one client leaving does not cancel another`() {
        val ch1Id = createRoom("focus-room")

        // Two clients focus the same channel
        for (cid in listOf("client-a", "client-b")) {
            graphQlTester.document("mutation (\$g: ID!, \$f: Boolean!, \$c: String) { setMyChannelFocus(groupChatId: \$g, focused: \$f, clientId: \$c) }")
                .variable("g", ch1Id.toString())
                .variable("f", true)
                .variable("c", cid)
                .execute()
                .path("setMyChannelFocus")
                .entity(Boolean::class.java)
                .isEqualTo(true)
        }

        // client-b blurs/leaves; client-a is still focused so channel remains active
        graphQlTester.document("mutation (\$g: ID!, \$f: Boolean!, \$c: String) { setMyChannelFocus(groupChatId: \$g, focused: \$f, clientId: \$c) }")
            .variable("g", ch1Id.toString())
            .variable("f", false)
            .variable("c", "client-b")
            .execute()
            .path("setMyChannelFocus")
            .entity(Boolean::class.java)
            .isEqualTo(true)

        val stillFocused = graphQlTester.document("query { myFocusedChannels }")
            .execute()
            .path("myFocusedChannels")
            .entityList(String::class.java)
            .get()
        assertThat(stillFocused).contains(ch1Id.toString())

        // Once client-a also leaves, channel is no longer focused
        graphQlTester.document("mutation (\$g: ID!, \$f: Boolean!, \$c: String) { setMyChannelFocus(groupChatId: \$g, focused: \$f, clientId: \$c) }")
            .variable("g", ch1Id.toString())
            .variable("f", false)
            .variable("c", "client-a")
            .execute()
            .path("setMyChannelFocus")
            .entity(Boolean::class.java)
            .isEqualTo(true)

        val afterAllBlur = graphQlTester.document("query { myFocusedChannels }")
            .execute()
            .path("myFocusedChannels")
            .entityList(String::class.java)
            .get()
        assertThat(afterAllBlur).doesNotContain(ch1Id.toString())
    }

    /**
     * A page clears the notifications of a message once, the moment it draws it. One written after the message
     * reached the page was cleared by nothing, and stayed in the bell of somebody who had read it.
     */
    @Test
    fun `a message's notification is there before any page is told of the message`() {
        val room = createRoom("told-first")
        val waiting = mutableListOf<Long>()
        val page = hub.follow(
            room,
            object : LinkedBlockingQueue<GroupChatEvent>() {
                override fun offer(event: GroupChatEvent): Boolean {
                    if (event.event == "message") waiting += news.count()
                    return super.offer(event)
                }
            },
        )
        try {
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $room, text: "hey @bob look") { index } }""")
                .execute().errors().verify()
        } finally {
            hub.leave(room, page)
        }
        assertThat(waiting).containsExactly(1L)
    }

    @Test
    fun `concurrent channel focus register and blur never drops an active client registration`() {
        val chId = createRoom("concurrent-focus-room")
        val auth = UsernamePasswordAuthenticationToken("alice", "n/a", listOf(SimpleGrantedAuthority("ROLE_ADMINS")))
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(200) { iter ->
                val clientA = "client-a-$iter"
                val clientB = "client-b-$iter"
                notificationApi.setMyChannelFocus(chId, true, clientA)

                val start = CountDownLatch(1)
                val blurA = pool.submit {
                    SecurityContextHolder.getContext().authentication = auth
                    try {
                        start.await()
                        notificationApi.setMyChannelFocus(chId, false, clientA)
                    } finally {
                        SecurityContextHolder.clearContext()
                    }
                }
                val focusB = pool.submit {
                    SecurityContextHolder.getContext().authentication = auth
                    try {
                        start.await()
                        notificationApi.setMyChannelFocus(chId, true, clientB)
                    } finally {
                        SecurityContextHolder.clearContext()
                    }
                }
                start.countDown()
                blurA.get(5, TimeUnit.SECONDS)
                focusB.get(5, TimeUnit.SECONDS)

                assertThat(notificationApi.myFocusedChannels()).contains(chId)
                notificationApi.setMyChannelFocus(chId, false, clientB)
            }
            assertThat(notificationApi.myFocusedChannels()).doesNotContain(chId)
        } finally {
            pool.shutdownNow()
        }
    }
}
