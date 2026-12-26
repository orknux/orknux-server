package io.mszymanski.orknux.server.groupchat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.LlmModelRepository
import io.mszymanski.orknux.connector.model.ModelProviderRepository
import io.mszymanski.orknux.server.agent.AgentRepository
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Read receipts in group chats: where each member - people and agents - has
 * read up to. An agent has read a message once its turn took it in, also
 * when it judged the message was not for it, or answered PASS.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatReadTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val groups: GroupChatRepository,
    @Autowired val history: ChatMemoryRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val models: LlmModelRepository,
    @Autowired val providers: ModelProviderRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val hub: GroupChatHub,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    @BeforeEach
    fun reset() {
        groups.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        groups.deleteAll()
        agents.deleteAll()
        models.deleteAll()
        providers.deleteAll()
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
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `an agent has read a message once its turn took it in, also when it judged no or passed`() {
        val endpoint = serve { body ->
            when {
                body.contains("Should Judge reply") -> "NO"
                body.contains("You are Quiet,") -> "PASS"
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val judge = agent("Judge", modelId)
        val quiet = agent("Quiet", modelId)
        val deaf = agent("Deaf", modelId)
        val id = create("Room", people = listOf("bob"), agents = listOf(judge to "JUDGES", quiet to "MENTIONED", deaf to "MENTIONED"))
        val frames = hub.follow(id)

        say(id, "@Quiet anything to add?")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val read = reads(id)
            assertThat(read.filter { it["kind"] == "AGENT" }.associate { it["name"] to it["index"] }).isEqualTo(mapOf("Quiet" to 0, "Judge" to 0))
        }
        // Neither said anything: the receipt says they saw it, not that they answered.
        assertThat(lines(id)).containsExactly("@Quiet anything to add?")
        // Deaf replies only when named, and was not: it never took the message in.
        assertThat(reads(id).map { it["name"] }).doesNotContain("Deaf")
        // Alice wrote it, so she has read it; Bob has not opened the channel.
        assertThat(reads(id).filter { it["kind"] == "PERSON" }.associate { it["username"] to it["index"] }).isEqualTo(mapOf("alice" to 0))

        // The judging was told as "reading", and every receipt that moved as "read".
        Thread.sleep(300)
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList()
        hub.leave(id, frames)
        assertThat(heard.map { it.event }).contains("reading", "read", "passed")
        assertThat(heard.filter { it.event == "reading" }.map { (it.payload as Map<*, *>)["name"] }).containsExactly("Judge")
        assertThat(heard.filter { it.event == "read" }.map { (it.payload as GroupChatReadView).name }).contains("Alice Admin", "Quiet", "Judge")
    }

    /**
     * Two agents named in one message answer one at a time; the second is
     * shown waiting while the first works, rather than nowhere.
     */
    @Test
    fun `agents named together are queued, and the page is told who waits behind the one working`() {
        val endpoint = serve { body ->
            when {
                body.contains("You are First,") -> "First here."
                body.contains("You are Second,") -> "Second here."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val first = agent("First", modelId)
        val second = agent("Second", modelId)
        val id = create("Room", agents = listOf(first to "MENTIONED", second to "MENTIONED"))
        val frames = hub.follow(id)

        say(id, "@First and @Second, both of you")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(lines(id)).containsExactly("@First and @Second, both of you", "First here.", "Second here.")
        }
        Thread.sleep(300)
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList()
        hub.leave(id, frames)

        @Suppress("UNCHECKED_CAST")
        val story = heard.mapNotNull { frame ->
            val payload = frame.payload as? Map<String, Any?> ?: return@mapNotNull null
            when (frame.event) {
                "queued" -> "queued " + (payload["agents"] as List<Map<String, Any?>>).joinToString(",") { it["name"].toString() }
                "working" -> "working ${payload["name"]}"
                else -> null
            }
        }
        // Both waiting; First taken off to work while Second waits; then Second, with nobody left behind it.
        assertThat(story).containsSubsequence("queued First,Second", "queued Second", "working First", "queued ", "working Second")
    }

    /**
     * An agent's message has readers too, which the eye under it is drawn
     * from: the agent it named took it in when its turn began - a `read` frame
     * at that message, before its own answer moved it on - and the person who
     * opened the channel read through to the newest. The author is never told
     * as having "read" somebody else's line it had not reached.
     */
    @Test
    fun `an agent's message is read by the agent it woke and by the person who opens the channel`() {
        val endpoint = serve { body ->
            when {
                body.contains("You are First,") -> "@Second over to you."
                body.contains("You are Second,") -> "Second here."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val first = agent("First", modelId)
        val second = agent("Second", modelId)
        val id = create("Room", agents = listOf(first to "MENTIONED", second to "MENTIONED"))
        val frames = hub.follow(id)

        say(id, "@First go on")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            assertThat(lines(id)).containsExactly("@First go on", "@Second over to you.", "Second here.")
        }
        graphQlTester.document("""mutation { markGroupChatRead(id: $id) { unreadCount } }""").execute()
            .path("markGroupChatRead.unreadCount").entity(Int::class.java).isEqualTo(0)
        Thread.sleep(300)
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList()
        hub.leave(id, frames)

        val read = heard.filter { it.event == "read" }.map { it.payload as GroupChatReadView }
        // Second took First's message in at the start of its turn, then its own answer.
        assertThat(read.filter { it.name == "Second" }.map { it.index }).containsExactly(1, 2)
        // First read the person's line and then wrote its own: never "read" Second's before it was said.
        assertThat(read.filter { it.name == "First" }.map { it.index }).containsExactly(0, 1)
        assertThat(reads(id).associate { it["name"] to it["index"] }).containsEntry("Alice Admin", 2)
    }

    @Test
    fun `a person's receipt moves when they read, and only the channel's own members are listed`() {
        val id = create("Planning", people = listOf("bob"))
        val other = create("Elsewhere", people = listOf("carol"))
        asPerson("carol") { say(other, "over here") }
        say(id, "first")
        say(id, "second")

        assertThat(reads(id).associate { it["username"] to it["index"] }).isEqualTo(mapOf("alice" to 1))
        asPerson("bob") {
            graphQlTester.document("""mutation { markGroupChatRead(id: $id) { unreadCount } }""").execute()
                .path("markGroupChatRead.unreadCount").entity(Int::class.java).isEqualTo(0)
        }
        val read = reads(id)
        assertThat(read.associate { it["username"] to it["index"] }).isEqualTo(mapOf("alice" to 1, "bob" to 1))
        assertThat(read.first { it["username"] == "bob" }["at"]).isNotNull()
        // Carol said something in another channel; she is nowhere in this one's receipts.
        assertThat(read.map { it["username"] }).doesNotContain("carol")
        // And in that one, only those who read it: Alice started it and never opened it.
        assertThat(asPerson("carol") { reads(other) }.map { it["username"] }).containsExactly("carol")
    }

    @Test
    fun `somebody outside a channel cannot read its receipts`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "private")
        asPerson("carol") {
            graphQlTester.document("""{ groupChatReads(id: $id) { name index } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }
    }

    /**
     * Which replies are new to somebody: looking at the channel does not read
     * its threads, opening one does, up to what the page had - and it is their
     * own affair, told to nobody else.
     */
    @Test
    fun `a thread is read when it is opened, up to what was there, and by the one who opened it`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "what do we ship?")
        listOf("the parser", "and the notes").forEach { reply(id, it, to = 0) }
        assertThat(threads(id)).isEqualTo(mapOf("from" to 0, "threads" to emptyList<Any>()))

        asPerson("bob") {
            graphQlTester.document("""mutation { markGroupChatRead(id: $id) { unreadCount } }""").execute()
                .path("markGroupChatRead.unreadCount").entity(Int::class.java).isEqualTo(0)
            assertThat(threads(id)["threads"]).isEqualTo(emptyList<Any>())
            val frames = hub.follow(id)
            readThread(id, 0, through = 1)
            assertThat(threads(id)["threads"]).isEqualTo(listOf(mapOf("parentIndex" to 0, "index" to 1)))
            readThread(id, 0, through = 2)
            // Back, and past everything said: neither moves it.
            readThread(id, 0, through = 1)
            readThread(id, 0, through = 99)
            assertThat(threads(id)["threads"]).isEqualTo(listOf(mapOf("parentIndex" to 0, "index" to 2)))
            val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.toList()
            hub.leave(id, frames)
            assertThat(heard.filter { it.event == "thread_read" }.map { it.payload })
                .containsExactly(GroupChatThreadReadFrame("bob", 0, 1), GroupChatThreadReadFrame("bob", 0, 2))
            // A message that was never said opens no thread.
            readThread(id, 40, through = 41)
            assertThat(threads(id)["threads"] as List<*>).hasSize(1)
        }
        assertThat(threads(id)["threads"]).isEqualTo(emptyList<Any>())
    }

    @Test
    fun `replies from before somebody joined are not new to them, and an outsider is told nothing`() {
        val id = create("Planning")
        say(id, "what do we ship?")
        reply(id, "the parser", to = 0)
        asPerson("carol") {
            listOf(
                """{ groupChatThreadReads(id: $id) { from } }""",
                """mutation { markGroupChatThreadRead(id: $id, parentIndex: 0, through: 1) }""",
            ).forEach { asked ->
                graphQlTester.document(asked).execute().errors().satisfy {
                    assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
                }
            }
        }
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute()
            .path("addGroupChatPerson.id").hasValue()
        assertThat(asPerson("carol") { threads(id) }["from"]).isEqualTo(2)
        assertThat(threads(id)["from"]).isEqualTo(0)
    }

    /** A channel that shows who has seen the replies in its threads (#160): on until a member turns it off, and then for nobody. */
    @Test
    fun `who has read a thread is told to the channel only where it shows that`() {
        val id = create("Planning", people = listOf("bob"))
        say(id, "what do we ship?")
        reply(id, "the parser", to = 0)
        assertThat(graphQlTester.document("""{ groupChat(id: $id) { threadReceipts } }""").execute().path("groupChat.threadReceipts").entity(Boolean::class.java).get()).isTrue()
        receipts(id, false)
        val frames = hub.follow(id)
        asPerson("bob") { readThread(id, 0, through = 1) }
        assertThat(threadSeen(id)).isEmpty()
        assertThat(generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.map { it.event }.toList()).doesNotContain("thread_seen")

        receipts(id, true)
        // What was read before counts too, with the time it was read.
        assertThat(threadSeen(id).single()).containsEntry("username", "bob").containsEntry("parentIndex", 0).containsEntry("index", 1)
        assertThat(threadSeen(id).single()["at"]).isNotNull()
        reply(id, "and the notes", to = 0)
        asPerson("bob") { readThread(id, 0, through = 2) }
        val told = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.filter { it.event == "thread_seen" }.map { it.payload as GroupChatThreadSeenView }.toList()
        hub.leave(id, frames)
        assertThat(told.map { it.username to it.index }).containsExactly("bob" to 2)
        asPerson("carol") {
            graphQlTester.document("""{ groupChatThreadSeen(id: $id) { index } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }

        receipts(id, false)
        assertThat(threadSeen(id)).isEmpty()
        assertThat(audit.findAll().map { it.message }).contains(
            "Threads in group chat Planning now show who has seen their replies",
            "Threads in group chat Planning no longer show who has seen their replies",
        )
    }

    /** Named in the channel, an agent is given the channel to read and no thread under it; named in a thread, that thread. */
    @Test
    fun `an agent has seen the replies of a thread only where it was asked there`() {
        val endpoint = serve { "Here." }
        val named = agent("Named", model(endpoint))
        val id = create("Room", agents = listOf(named to "MENTIONED"))
        say(id, "topic: the release plan")
        reply(id, "a side remark", to = 0)

        say(id, "@Named are you there?")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(lines(id).count { it == "Here." }).isEqualTo(1) }
        assertThat(reads(id).first { it["name"] == "Named" }["index"] as Int).isGreaterThan(1)
        assertThat(threadSeen(id).filter { it["parentIndex"] == 0 }).isEmpty()

        reply(id, "@Named what about the plan?", to = 0)
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted { assertThat(lines(id).count { it == "Here." }).isEqualTo(2) }
        val seen = threadSeen(id).single { it["parentIndex"] == 0 }
        assertThat(seen).containsEntry("name", "Named").containsEntry("kind", "AGENT").containsEntry("index", 4)
    }

    private fun receipts(id: Long, on: Boolean) {
        graphQlTester.document("""mutation { setGroupChatThreadReceipts(id: $id, on: $on) { threadReceipts } }""").execute()
            .path("setGroupChatThreadReceipts.threadReceipts").entity(Boolean::class.java).isEqualTo(on)
    }

    private fun threadSeen(id: Long): List<Map<String, Any?>> =
        graphQlTester.document("""{ groupChatThreadSeen(id: $id) { parentIndex memberId kind username agentId name index at } }""").execute()
            .path("groupChatThreadSeen").entityList(object : org.springframework.core.ParameterizedTypeReference<Map<String, Any?>>() {}).get()

    private fun threads(id: Long): Map<*, *> =
        graphQlTester.document("""{ groupChatThreadReads(id: $id) { from threads { parentIndex index } } }""").execute()
            .path("groupChatThreadReads").entity(Map::class.java).get()

    private fun readThread(id: Long, root: Int, through: Int) {
        graphQlTester.document("""mutation { markGroupChatThreadRead(id: $id, parentIndex: $root, through: $through) }""").execute()
            .path("markGroupChatThreadRead").entity(Boolean::class.java).isEqualTo(true)
    }

    private fun reply(id: Long, text: String, to: Int) {
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text", parentIndex: $to) { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

    private fun reads(id: Long): List<Map<*, *>> =
        graphQlTester.document("""{ groupChatReads(id: $id) { memberId kind username agentId name index at } }""").execute()
            .path("groupChatReads").entityList(Map::class.java).get()

    private fun create(title: String, people: List<String> = emptyList(), agents: List<Pair<Long, String>> = emptyList()): Long {
        val peopleList = people.joinToString(",") { "\"$it\"" }
        val agentList = agents.joinToString(",") { "{ agentId: ${it.first}, replies: ${it.second} }" }
        return graphQlTester.document(
            """mutation { createGroupChat(input: { workspaceId: $workspaceId, title: "$title", people: [$peopleList], agents: [$agentList] }) { id } }""",
        ).execute().path("createGroupChat.id").entity(Long::class.java).get()
    }

    private fun say(id: Long, text: String) {
        graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "$text") { index } }""").execute()
            .path("sendGroupChatMessage.index").hasValue()
    }

    private fun lines(id: Long): List<String> =
        graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).get()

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

    /** A model that answers whatever [reply] says to the request it was sent. */
    private fun serve(reply: (String) -> String): String {
        val stub = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        stub.createContext("/chat/completions") { exchange ->
            val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val answer = reply(body).replace("\"", "\\\"")
            val bytes = """{"choices":[{"message":{"role":"assistant","content":"$answer"}}],"usage":{"prompt_tokens":9,"completion_tokens":4}}"""
                .toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        stub.start()
        server = stub
        return "http://${stub.address.hostString}:${stub.address.port}"
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: { workspaceId: $workspaceId, name: "Stub", endpoint: "$endpoint", secret: "sk-test" }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
    }

    private fun agent(name: String, modelId: Long): Long {
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { updateAgent(id: $agentId, input: { name: "$name", modelId: $modelId }) { id } }""").execute()
        return agentId
    }
}