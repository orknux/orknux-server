package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.claude.ClaudeCodeChats
import io.mszymanski.orknux.server.device.DeviceCommand
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.issue.IssueNewsRepository
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tunables
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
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
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Agents hear their channels as they happen (#47): what a member's Claude Code is handed from the channels
 * they are in - once, replayed after a reconnect, never to somebody who is not in one - and
 * `orknux_channel_wait` for the clients that cannot be pushed to.
 *
 * The plugin is stood in for by [DeviceLinks.next] with the capability the real one sends; what it does
 * with a delivery inside Claude Code is its own test (orknux-claude/test/run.sh).
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ChannelPushTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val news: IssueNewsRepository,
    @Autowired val links: DeviceLinks,
    @Autowired val tools: OrknuxTools,
    @Autowired val bridge: ClaudeCodeChats,
    @Autowired val tunables: Tunables,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        news.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "backend")).id)
        listOf("alice" to "Alice Admin", "bob" to "Bob Builder", "carol" to "Carol").forEach { (name, shown) ->
            val held = users.findByUsername(name)
            if (held == null) {
                users.save(AppUser(username = name, displayName = shown, type = UserType.INTERNAL).also { it.resolvedAdmin = true })
            } else if (held.displayName != shown || !held.resolvedAdmin) {
                users.save(held.also { it.displayName = shown; it.resolvedAdmin = true })
            }
        }
        tunables.set(Tunable.CHANNEL_PUSH_BATCH_SECONDS, 1, "test")
        tunables.set(Tunable.CHANNEL_WAIT_SECONDS, 5, "test")
    }

    @AfterEach
    fun tidy() {
        tunables.set(Tunable.CHANNEL_PUSH_BATCH_SECONDS, null, "test")
        tunables.set(Tunable.CHANNEL_WAIT_SECONDS, null, "test")
        listOf("alice", "bob", "carol").forEach { links.bye(it, DeviceKind.CLAUDE, "ClaudeCode", null) }
    }

    /** Asks as a plugin that takes channels does: it counts as connected from then on. */
    private fun connect(user: String) {
        links.next(user, DeviceKind.CLAUDE, "ClaudeCode", "1.5.0", 0, null, listOf("files", ChannelClient.CAPABILITY))
    }

    /** The next command the person's Claude Code is handed, waiting for one a few seconds, or null. */
    private fun next(user: String, seconds: Long = 4): DeviceCommand? =
        links.next(user, DeviceKind.CLAUDE, "ClaudeCode", "1.5.0", seconds * 1000, null, listOf("files", ChannelClient.CAPABILITY))

    private fun nothing(user: String) = assertThat(links.next(user, DeviceKind.CLAUDE, "ClaudeCode", "1.5.0", 300, null, listOf(ChannelClient.CAPABILITY))).isNull()

    private fun text(command: DeviceCommand?): String = command?.arguments?.path("text")?.asString("").orEmpty()

    @Test
    fun `a message naming a member reaches their Claude Code at once, once, with the channel and who said it`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        pause()

        say(id, "@Bob Builder the build is red")

        val delivered = next("bob")
        assertThat(delivered?.action).isEqualTo("channel")
        assertThat(delivered?.arguments?.path("chat_id")?.asString("")).isEqualTo("channel-$id")
        assertThat(delivered?.arguments?.path("chat_title")?.asString("")).isEqualTo("Agents")
        assertThat(delivered?.arguments?.path("mention")?.asString("")).isEqualTo("true")
        assertThat(text(delivered)).isEqualTo("Alice Admin: @Bob Builder the build is red")
        // Not again - however many times it asks.
        nothing("bob")
        nothing("bob")
    }

    @Test
    fun `what names nobody is batched into one delivery, and what a person said themselves is not handed back`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        pause()

        say(id, "first thing")
        say(id, "second thing")
        asPerson("bob") { say(id, "my own words") }

        val delivered = next("bob", seconds = 6)
        assertThat(delivered?.arguments?.path("mention")?.asString("")).isEqualTo("false")
        assertThat(delivered?.arguments?.path("count")?.asString("")).isEqualTo("2")
        assertThat(text(delivered)).isEqualTo("Alice Admin: first thing\n\nAlice Admin: second thing")
        nothing("bob")
    }

    @Test
    fun `@all names everybody in the channel`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        pause()

        say(id, "@all stand-up now")

        assertThat(next("bob")?.arguments?.path("mention")?.asString("")).isEqualTo("true")
    }

    @Test
    fun `a message said while the session was away is replayed when it reconnects, once`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        pause()
        links.bye("bob", DeviceKind.CLAUDE, "ClaudeCode", null)
        pause()

        say(id, "@Bob Builder first, while you were away")
        say(id, "second, while you were away")

        connect("bob")
        val replayed = next("bob", seconds = 6)
        assertThat(replayed).isNotNull
        assertThat(text(replayed)).isEqualTo("Alice Admin: @Bob Builder first, while you were away\n\nAlice Admin: second, while you were away")
        nothing("bob")

        // And a later one is only itself: the place moved with the delivery.
        say(id, "@Bob Builder and now")
        assertThat(text(next("bob"))).isEqualTo("Alice Admin: @Bob Builder and now")
    }

    @Test
    fun `a delivery the session never took is taken back when it goes, and handed again when it comes back`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        pause()

        say(id, "@Bob Builder are you there?")
        // It is on the queue, and the session goes without taking it.
        await().atMost(Duration.ofSeconds(3)).until { links.presence("bob", DeviceKind.CLAUDE) != null }
        links.bye("bob", DeviceKind.CLAUDE, "ClaudeCode", null)
        pause()

        connect("bob")
        assertThat(text(next("bob", seconds = 6))).isEqualTo("Alice Admin: @Bob Builder are you there?")
        nothing("bob")
    }

    @Test
    fun `somebody who is not in the channel is handed nothing of it`() {
        val id = create("Agents", people = listOf("bob"))
        connect("bob")
        connect("carol")
        pause()

        say(id, "@Bob Builder @Carol private words")
        say(id, "more private words")

        assertThat(text(next("bob"))).contains("private words")
        assertThat(next("carol", seconds = 3)).isNull()
        assertThat(next("carol", seconds = 3)).isNull()
    }

    @Test
    fun `a client that does not say it takes channels is pushed nothing`() {
        val id = create("Agents", people = listOf("bob"))
        links.next("bob", DeviceKind.CLAUDE, "ClaudeCode", "1.4.0", 0, null, listOf("files"))
        pause()

        say(id, "@Bob Builder hello")

        assertThat(links.next("bob", DeviceKind.CLAUDE, "ClaudeCode", "1.4.0", 1500, null, listOf("files"))).isNull()
    }

    @Test
    fun `Claude's reply in a channel is said there under the person's session, and wakes nobody it does not name`() {
        val id = create("Agents", people = listOf("bob"))

        val taken = bridge.reply("bob", "channel-$id", "On it.")

        assertThat(taken).isTrue()
        val said = graphQlTester.document("""{ groupChatMessages(id: $id) { content authorName username } }""").execute()
            .path("groupChatMessages").entityList(Map::class.java).get().single()
        assertThat(said["content"]).isEqualTo("On it.")
        assertThat(said["authorName"]).isEqualTo("Bob Builder's Claude Code")
        assertThat(said["username"]).isEqualTo("bob")
        // Not a channel a person is in: refused, as a chat that is not theirs is.
        assertThat(bridge.reply("carol", "channel-$id", "Let me in")).isFalse()
        assertThat(bridge.reply("bob", "channel-999999", "nowhere")).isFalse()
    }

    @Test
    fun `orknux_channel_wait answers with the next message from somebody else`() {
        val id = create("Agents", people = listOf("bob"))
        say(id, "an old one")
        val scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)

        val waiting = CompletableFuture.supplyAsync { asPerson("bob") { tools.run(scope, "orknux_channel_wait", """{"channel":"$id"}""") } }
        pause(300)
        assertThat(waiting.isDone).isFalse()
        say(id, "news for Bob")

        val answer = mapper.readTree(waiting.get(8, TimeUnit.SECONDS))
        assertThat(answer["messages"].toList().map { n -> n["text"].asString() }).containsExactly("news for Bob")
        assertThat(answer["waited"].asBoolean()).isFalse()
        val next = answer["next"].asInt()

        // Asked again from where it got to, it waits for the one after - and times out with none.
        val quiet = mapper.readTree(asPerson("bob") { tools.run(scope, "orknux_channel_wait", """{"channel":"$id","after":$next}""") })
        assertThat(quiet["messages"]).isEmpty()
        assertThat(quiet["waited"].asBoolean()).isTrue()
        assertThat(quiet["next"].asInt()).isEqualTo(next)

        // A message already there when it asks is answered at once.
        val already = mapper.readTree(asPerson("bob") { tools.run(scope, "orknux_channel_wait", """{"channel":"$id","after":${next - 1}}""") })
        assertThat(already["messages"].toList().map { n -> n["text"].asString() }).containsExactly("news for Bob")

        // Nobody else's channel, and not the caller's own words.
        asPerson("carol") {
            assertThat(mapper.readTree(tools.run(scope, "orknux_channel_wait", """{"channel":"$id"}"""))["error"].asString()).contains("There is no channel")
        }
        val own = mapper.readTree(asPerson("bob") { say(id, "mine"); tools.run(scope, "orknux_channel_wait", """{"channel":"$id","after":${next + 1}}""") })
        assertThat(own["messages"]).isEmpty()
    }

    private fun pause(ms: Long = 150) = Thread.sleep(ms)

    private fun create(title: String, people: List<String> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun say(id: Long, text: String) {
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text") { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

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
