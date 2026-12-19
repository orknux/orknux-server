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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Group chats: who may read one, who is in one, and which of its agents
 * answers what - including the allowance that stops two agents from naming
 * each other for ever.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class GroupChatTest(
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
    @Autowired val chats: GroupChats,
    @Autowired val sessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
    @Autowired val inbox: io.mszymanski.orknux.server.llm.SessionInbox,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null

    /** What the stub model was asked, in order. */
    private val asked = CopyOnWriteArrayList<String>()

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

    @AfterEach
    fun stop() {
        server?.stop(0)
    }

    @Test
    fun `only the people in a group chat can read it, write in it or follow it`() {
        val id = create("Planning", people = listOf("bob"))

        // Bob is in it.
        asPerson("bob") {
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "hi all") { authorName username } }""")
                .execute().path("sendGroupChatMessage.authorName").entity(String::class.java).isEqualTo("Bob Builder")
        }

        // Carol sees the workspace and is not in it: the group chat is not there for her, in every door.
        asPerson("carol") {
            graphQlTester.document("""{ groupChat(id: $id) { id } }""").execute().path("groupChat").valueIsNull()
            graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { id } }""").execute()
                .path("groupChats").entityList(Any::class.java).hasSize(0)
            graphQlTester.document("""{ groupChatMessages(id: $id) { content } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
            graphQlTester.document("""mutation { sendGroupChatMessage(id: $id, text: "let me in") { index } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
            graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "carol") { id } }""").execute().errors().satisfy {
                assertThat(it.single().extensions["code"]).isEqualTo("GroupChatNotFound")
            }
        }

        graphQlTester.document("""{ groupChatMessages(id: $id) { content authorName username } }""").execute()
            .path("groupChatMessages[*].content").entityList(String::class.java).containsExactly("hi all")
        // Alice has not read Bob's line.
        graphQlTester.document("""{ groupChats(workspaceId: $workspaceId) { title unreadCount } }""").execute()
            .path("groupChats[0].unreadCount").entity(Int::class.java).isEqualTo(1)
        graphQlTester.document("""mutation { markGroupChatRead(id: $id) { unreadCount } }""").execute()
            .path("markGroupChatRead.unreadCount").entity(Int::class.java).isEqualTo(0)
    }

    @Test
    fun `adding and removing people and agents writes the audit, and the last person cannot leave`() {
        val agentId = agent("Helper", model(serve { "ok" }))
        val id = create("Planning")
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "bob") { members { kind username name mention } } }""")
            .execute().path("addGroupChatPerson.members[*].mention").entityList(String::class.java).containsExactly("alice", "bob")
        graphQlTester.document("""mutation { addGroupChatAgent(id: $id, agentId: $agentId, replies: JUDGES) { members { id kind replies mention } } }""")
            .execute().path("addGroupChatAgent.members[2].mention").entity(String::class.java).isEqualTo("Helper")
            .path("addGroupChatAgent.members[2].replies").entity(String::class.java).isEqualTo("JUDGES")
        graphQlTester.document("""mutation { addGroupChatPerson(id: $id, username: "nobody") { id } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatPersonUnknown")
        }
        val bob = memberId(id, "bob")
        graphQlTester.document("""mutation { removeGroupChatMember(id: $id, memberId: $bob) { members { mention } } }""")
            .execute().path("removeGroupChatMember.members[*].mention").entityList(String::class.java).containsExactly("alice", "Helper")

        assertThat(audit.findAll().map { it.message }).contains(
            "Group chat Planning started",
            "bob added to group chat Planning",
            "Agent Helper added to group chat Planning, replying when it judges it should",
            "bob removed from group chat Planning",
        )

        // Alice is the last person: leaving would leave a group chat nobody can open.
        graphQlTester.document("""mutation { leaveGroupChat(id: $id) }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatLastPerson")
        }
        // Whoever started it may delete it.
        graphQlTester.document("""mutation { deleteGroupChat(id: $id) }""").execute().path("deleteGroupChat").entity(Boolean::class.java).isEqualTo(true)
        assertThat(audit.findAll().map { it.message }).contains("Group chat Planning deleted")
    }

    @Test
    fun `an agent named with @ answers, and one that judges answers only when it says yes`() {
        val endpoint = serve { body ->
            when {
                body.contains("Should Judge reply") -> if (body.contains("deploy")) "YES" else "NO"
                body.contains("You are Named,") -> "Named here."
                body.contains("You are Judge,") -> "Judge on deploys."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val named = agent("Named", modelId)
        val judge = agent("Judge", modelId)
        val id = create("Room", agents = listOf(named to "MENTIONED", judge to "JUDGES"))

        val frames = hub.follow(id)
        say(id, "@Named are you there?")
        awaitAgentLines(id, "Named here.")
        // The judge was asked - after Named, since the agents answer one at a time - said no, and took no turn.
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).until { asked.count { it.contains("Should Judge reply") } == 1 }
        Thread.sleep(300)
        assertThat(asked.none { it.contains("You are Judge,") }).isTrue()

        say(id, "how do we deploy this?")
        awaitAgentLines(id, "Named here.", "Judge on deploys.")
        // Named was not named this time, and does not judge: it took no turn.
        assertThat(asked.count { it.contains("You are Named,") }).isEqualTo(1)

        // A page following it heard the lines, and who was working.
        val heard = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.map { it.event }.toList()
        assertThat(heard).contains("message", "working", "idle", "passed")
        hub.leave(id, frames)
    }

    /**
     * A question to the whole channel is asked of every agent in it. "do you
     * have any suggestions?" in a channel of one person and two agents left
     * both quiet: the judge read it as addressed to nobody, and the turn was
     * told to answer only if the others needed something. The judge now hears
     * who is in the chat and that a question to nobody in particular is for
     * the agents, and says YES.
     */
    @Test
    fun `a question to the whole channel is put to the judge as one for every agent`() {
        val endpoint = serve { body ->
            when {
                body.contains("Should Thinker reply") ->
                    if (body.contains("only person here") && body.contains("addressed to every agent")) "YES" else "NO"
                body.contains("You are Thinker,") -> "Here is an idea."
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val thinker = agent("Thinker", modelId)
        val other = agent("Other", modelId)
        val id = create("Ideas", agents = listOf(thinker to "JUDGES", other to "MENTIONED"))

        say(id, "do you have any suggestions?")

        awaitAgentLines(id, "Here is an idea.")
        val judged = asked.first { it.contains("Should Thinker reply") }
        assertThat(judged).contains("1 person and 2 agents")
        // And the turn itself is told a question to the chat is asked of it too, not to stay quiet unless needed.
        assertThat(asked.first { it.contains("You are Thinker,") }).contains("it is asked of you too")
    }

    @Test
    fun `an agent that answers PASS is not heard`() {
        val endpoint = serve { body -> if (body.contains("Should Quiet reply")) "YES" else "PASS" }
        val quiet = agent("Quiet", model(endpoint))
        val id = create("Room", agents = listOf(quiet to "JUDGES"))
        say(id, "anything to add?")
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).until { asked.any { it.contains("You are Quiet,") } }
        Thread.sleep(500)
        assertThat(lines(id)).containsExactly("anything to add?")
    }

    @Test
    fun `two agents naming each other stop when the allowance is spent`() {
        val endpoint = serve { body ->
            when {
                body.contains("You are Ping,") -> "@Pong your turn"
                body.contains("You are Pong,") -> "@Ping your turn"
                else -> "?"
            }
        }
        val modelId = model(endpoint)
        val ping = agent("Ping", modelId)
        val pong = agent("Pong", modelId)
        val id = create("Loop", agents = listOf(ping to "MENTIONED", pong to "MENTIONED"))

        say(id, "@Ping start")
        // One answer to the person, then three of agents answering agents - the default allowance - and no more.
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).until { lines(id).size == 5 }
        Thread.sleep(1500)
        assertThat(lines(id)).containsExactly("@Ping start", "@Pong your turn", "@Ping your turn", "@Pong your turn", "@Ping your turn")

        // A person speaking fills it again.
        say(id, "@Pong once more")
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).until { lines(id).size == 10 }
        Thread.sleep(1500)
        assertThat(lines(id)).hasSize(10)
    }

    /**
     * A channel of three agents with the names a person gave them - hyphens,
     * digits, a space - where one wrote "@claude-sonnet-5-5's merged priority
     * order holds up well", the name drawn as a chip, and the agent never
     * answered. The mention is read: it wakes the agent while the agents
     * have answers to each other left. Once they are spent it does not, and
     * the page is told who was not woken, who named it and how many answers
     * the agents had - not a bare `held` it drew for six seconds as "named by
     * an agent", which is how the person never learnt why.
     */
    @Test
    fun `an agent named by an agent with an apostrophe after the name is woken, and once the allowance is spent the page is told who and why`() {
        val claudeName = "claude-sonnet-5-5"
        val endpoint = serve { body ->
            when {
                body.contains("You are gemini-helum,") -> "With those scoped right, **@$claudeName's** merged priority order holds up well. Ready whenever @alice confirms"
                body.contains("You are $claudeName,") -> "@gemini-helum agreed, thanks"
                else -> "PASS"
            }
        }
        val modelId = model(endpoint)
        val gemini = agent("gemini-helum", modelId)
        val claude = agent(claudeName, modelId)
        val qwen = agent("Qwen 3.8 Flash Next", modelId)
        val id = create("Priorities", agents = listOf(gemini to "MENTIONED", claude to "MENTIONED", qwen to "MENTIONED"))

        val frames = hub.follow(id)
        say(id, "@gemini-helum what do you make of it?")
        // gemini answers the person and names claude (1), claude names gemini (2), gemini claude (3), claude gemini: held.
        await().pollInSameThread().atMost(Duration.ofSeconds(20)).until { lines(id).size == 5 }
        Thread.sleep(1500)
        val said = lines(id)
        assertThat(said).hasSize(5)
        assertThat(listOf(said[2], said[4])).containsOnly("@gemini-helum agreed, thanks")

        val held = generateSequence { frames.poll(100, TimeUnit.MILLISECONDS) }.filter { it.event == "held" }.toList()
        assertThat(held).hasSize(1)
        @Suppress("UNCHECKED_CAST")
        val told = held.single().payload as Map<String, Any?>
        assertThat(told["agentId"]).isEqualTo(gemini.toString())
        assertThat(told["name"]).isEqualTo("gemini-helum")
        assertThat(told["by"]).isEqualTo(claudeName)
        assertThat(told["allowance"]).isEqualTo(3)
        hub.leave(id, frames)
    }

    /**
     * Something an agent is owed - a reminder, an answer it asked for - wakes
     * it in its group chat even though the last line is its own, and even when
     * it arrives while that agent is mid-turn, after the turn last read its
     * inbox. Both used to be dropped: the turn refused to answer after its own
     * line, and a wake for an agent at work was thrown away - and the sweep
     * announces an event only once.
     *
     * The turn is held where it has finished asking its model and is about to
     * write its answer - the group chat's write lock, taken here - so the event
     * lands after its last look at the inbox and while it is still working.
     */
    @Test
    fun `an agent woken by what it is owed answers after its own line, also when it arrived mid-turn`() {
        val endpoint = serve { body ->
            when {
                body.contains("BUILD-REMINDER-XYZ") -> "Build is green."
                body.contains("You are Helper,") -> "Hello."
                else -> "?"
            }
        }
        val helper = agent("Helper", model(endpoint))
        val id = create("Room", agents = listOf(helper to "MENTIONED"))
        @Suppress("UNCHECKED_CAST")
        val locks = GroupChats::class.java.getDeclaredField("locks").apply { isAccessible = true }
            .get(org.springframework.test.util.AopTestUtils.getTargetObject<GroupChats>(chats)) as java.util.concurrent.ConcurrentHashMap<Long, Any>
        val frames = hub.follow(id)

        say(id, "@Helper hi")
        synchronized(locks.computeIfAbsent(id) { Any() }) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            while (frames.poll(100, TimeUnit.MILLISECONDS)?.event != "idle") {
                check(System.nanoTime() < deadline) { "the agent never finished asking its model" }
            }
            val session = requireNotNull(sessions.findByWorkspaceIdAndSessionKey(workspaceId, "group:$id:agent-$helper")?.id)
            inbox.post(session, io.mszymanski.orknux.server.llm.SessionEventKind.ANSWER, "BUILD-REMINDER-XYZ")
        }
        hub.leave(id, frames)

        awaitAgentLines(id, "Hello.", "Build is green.")
    }

    /**
     * A group agent's session holds what every member said, so it is the group
     * chat's: it goes when the group chat is deleted. And a session in another
     * workspace keyed like one - a workflow node may use any prefix - is not
     * taken for this group chat's agent.
     */
    @Test
    fun `deleting a group chat deletes its agents' sessions, and only its own workspace's key is its own`() {
        val helper = agent("Helper", model(serve { "Hello." }))
        val id = create("Room", agents = listOf(helper to "MENTIONED"))
        say(id, "@Helper hi")
        awaitAgentLines(id, "Hello.")
        val key = "group:$id:agent-$helper"
        assertThat(sessions.findByWorkspaceIdAndSessionKey(workspaceId, key)).isNotNull
        assertThat(chats.agentSessionOf(workspaceId, key)).isEqualTo(id to helper)
        assertThat(chats.agentSessionOf(workspaceId + 1_000_000, key)).isNull()

        graphQlTester.document("""mutation { deleteGroupChat(id: $id) }""").execute().path("deleteGroupChat").entity(Boolean::class.java).isEqualTo(true)
        assertThat(sessions.findByWorkspaceIdAndSessionKey(workspaceId, key)).isNull()
    }

    @Test
    fun `how many group chats the sidebar lists is a person's own setting, inside its range`() {
        graphQlTester.document("""mutation { setGroupChatsShown(count: 8) { groupChatsShown } }""").execute()
            .path("setGroupChatsShown.groupChatsShown").entity(Int::class.java).isEqualTo(8)
        graphQlTester.document("""mutation { setGroupChatsShown(count: 0) { groupChatsShown } }""").execute().errors().satisfy {
            assertThat(it.single().extensions["code"]).isEqualTo("GroupChatsShownInvalid")
        }
    }

    @Test
    fun `a mention is a whole name, longest first`() {
        val names = listOf("Code", "Code Review", "bob")
        assertThat(GroupChats.mentioned("@Code Review please, and @bob.", names)).containsExactlyInAnyOrder(1, 2)
        assertThat(GroupChats.mentioned("@Codes and mail@bob", names)).isEmpty()
        assertThat(GroupChats.mentioned("hey @code", names)).containsExactly(0)
        // As an agent writes one: after Markdown's emphasis, before an apostrophe - straight or curly - and in code.
        val room = listOf("gemini-helum", "claude-sonnet-5-5", "Qwen 3.8 Flash Next")
        assertThat(GroupChats.mentioned("With those scoped right, @claude-sonnet-5-5's merged order holds up.", room)).containsExactly(1)
        assertThat(GroupChats.mentioned("**@claude-sonnet-5-5**’s order", room)).containsExactly(1)
        assertThat(GroupChats.mentioned("ask `@Qwen 3.8 Flash Next`", room)).containsExactly(2)
        assertThat(GroupChats.mentioned("@claude-sonnet-5-55 and @gemini-helumx", room)).isEmpty()
        assertThat(GroupChatAgents.passes(" pass. ")).isTrue()
        assertThat(GroupChatAgents.passes("I pass on this one")).isFalse()
    }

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

    private fun awaitAgentLines(id: Long, vararg expected: String) {
        await().pollInSameThread().atMost(Duration.ofSeconds(15)).untilAsserted {
            val said = graphQlTester.document("""{ groupChatMessages(id: $id) { content agentId } }""").execute()
                .path("groupChatMessages").entityList(Map::class.java).get()
            assertThat(said.filter { it["agentId"] != null }.map { it["content"] }).containsExactly(*expected)
        }
    }

    private fun memberId(id: Long, username: String): Long =
        graphQlTester.document("""{ groupChat(id: $id) { members { id username } } }""").execute()
            .path("groupChat.members").entityList(Map::class.java).get()
            .first { it["username"] == username }["id"].toString().toLong()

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
            asked += body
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
