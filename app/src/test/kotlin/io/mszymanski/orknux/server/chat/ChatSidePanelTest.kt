package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.box.BoxKind
import io.mszymanski.orknux.server.box.BoxSession
import io.mszymanski.orknux.server.box.BoxSessionRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.security.Role
import io.mszymanski.orknux.server.security.RoleRepository
import io.mszymanski.orknux.server.user.AppUser
import io.mszymanski.orknux.server.user.AppUserRepository
import io.mszymanski.orknux.server.user.UserType
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.execution.ErrorType
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import java.util.UUID

/**
 * The panel on the right of a chat lists the agents its conversation asked,
 * with how each stands, and the box sessions it worked in, with the last
 * command and whether one is running - and only to the chat's owner.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
class ChatSidePanelTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val chats: ChatSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val roles: RoleRepository,
    @Autowired val users: AppUserRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val boxSessions: BoxSessionRepository,
) {

    private var workspaceId = 0L
    private lateinit var alice: String
    private lateinit var bob: String
    private var chatId = 0L
    private var conversation = 0L

    @BeforeEach
    fun arrange() {
        val n = System.nanoTime()
        val crew = roles.save(Role(name = "side-crew-$n"))
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "side-$n", roles = mutableSetOf(crew))).id)
        alice = users.save(AppUser(username = "side-alice-$n", displayName = "Alice", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username
        bob = users.save(AppUser(username = "side-bob-$n", displayName = "Bob", type = UserType.INTERNAL, roles = mutableSetOf(crew))).username

        val uuid = UUID.randomUUID().toString()
        val chat = chats.save(ChatSession(workspaceId = workspaceId, conversationId = uuid, title = "long one", userId = alice))
        chatId = requireNotNull(chat.id)
        conversation = recorder.open(workspaceId, "chat", uuid)
        chat.llmSessionId = conversation
        chats.save(chat)
        recorder.userSaid(conversation, alice, "build it and check the docs")
    }

    @AfterEach
    fun leave() = SecurityContextHolder.clearContext()

    private fun signIn(name: String) {
        SecurityContextHolder.setContext(
            SecurityContextImpl(UsernamePasswordAuthenticationToken(name, "n/a", emptyList<SimpleGrantedAuthority>())),
        )
    }

    private val query = """
        query(${'$'}id: ID!) {
          chatSidePanel(chatId: ${'$'}id) {
            subagents { sessionId title agentName modelName status depth inputTokens url }
            boxes { id name label url sessions { id status active openedBy lastCommand commandRunning url } }
          }
        }
    """

    @Test
    fun `lists what the conversation asked and where it ran commands, with how each stands`() {
        val librarian = agents.save(Agent(workspaceId = workspaceId, name = "Librarian", type = AgentType.LLM))

        // One that answered, one that could not, one still at work - and one that one asked in turn.
        val answered = recorder.openUnder(conversation, "find the docs")
        recorder.describeAgent(answered, """{"agent":"Librarian","agentId":${librarian.id},"model":"Stub"}""")
        recorder.agentSaid(answered, "Librarian", "Here they are.")
        val failed = recorder.openUnder(conversation, "check the licence")
        recorder.note(failed, "Librarian could not answer: the model refused")
        val working = recorder.openUnder(conversation, "read the changelog")
        recorder.toolCalled(working, "orknux_documents", "{}")
        val nested = recorder.openUnder(working, "summarise it")
        recorder.agentSaid(nested, "Summariser", "Short.")

        // Two box sessions on the local box: one with a command still going, one whose command finished.
        val busy = requireNotNull(
            boxSessions.save(
                BoxSession(
                    workspaceId = workspaceId, llmSessionId = conversation, boxKind = BoxKind.LOCAL,
                    boxName = "local", agentName = "Builder", remoteSessionId = "ses_busy", status = "ready",
                ),
            ).id,
        )
        val quiet = requireNotNull(
            boxSessions.save(
                BoxSession(
                    workspaceId = workspaceId, llmSessionId = answered, boxKind = BoxKind.LOCAL,
                    boxName = "local", agentName = "Librarian", remoteSessionId = "ses_quiet", status = "ready",
                ),
            ).id,
        )
        val first = recorder.toolCalled(conversation, "orkbox_exec", """{"session":$busy,"command":"make test","wait":false}""")
        recorder.toolReturned(first, """{"session":$busy,"execution":"ex_1","status":"running"}""")
        val done = recorder.toolCalled(answered, "orkbox_exec", """{"session":$quiet,"argv":["ls","-la"]}""")
        recorder.toolReturned(done, """{"session":$quiet,"execution":"ex_2","status":"exited","exitCode":0}""")
        // A later look at a command that had been left running, which says it has ended.
        val started = recorder.toolCalled(answered, "orkbox_exec", """{"session":$quiet,"command":"sleep 5","wait":false}""")
        recorder.toolReturned(started, """{"session":$quiet,"execution":"ex_3","status":"running"}""")
        val looked = recorder.toolCalled(answered, "orkbox_execution", """{"session":$quiet,"execution":"ex_3"}""")
        recorder.toolReturned(looked, """{"session":$quiet,"execution":"ex_3","status":"exited"}""")

        signIn(alice)
        val panel = graphQlTester.document(query).variable("id", chatId).execute()

        val subagents = panel.path("chatSidePanel.subagents").entity(List::class.java).get().map { it as Map<*, *> }
        assertThat(subagents.map { it["sessionId"] })
            .containsExactly(answered.toString(), failed.toString(), working.toString(), nested.toString())
        val byId = subagents.associateBy { it["sessionId"] }
        assertThat(byId[answered.toString()]!!["status"]).isEqualTo("DONE")
        assertThat(byId[answered.toString()]!!["agentName"]).isEqualTo("Librarian")
        assertThat(byId[answered.toString()]!!["modelName"]).isEqualTo("Stub")
        assertThat(byId[answered.toString()]!!["title"]).isEqualTo("find the docs")
        assertThat(byId[answered.toString()]!!["url"]).isEqualTo("/workspace/$workspaceId/sessions/$answered")
        assertThat(byId[failed.toString()]!!["status"]).isEqualTo("FAILED")
        assertThat(byId[working.toString()]!!["status"]).isEqualTo("WORKING")
        assertThat(byId[nested.toString()]!!["depth"]).isEqualTo(2)

        val boxes = panel.path("chatSidePanel.boxes").entity(List::class.java).get().map { it as Map<*, *> }
        assertThat(boxes).hasSize(1)
        val box = boxes.single()
        assertThat(box["id"]).isEqualTo("local")
        assertThat(box["label"]).isEqualTo("local")
        assertThat(box["url"]).isEqualTo("/workspace/$workspaceId/boxes/local")
        val sessions = (box["sessions"] as List<*>).map { it as Map<*, *> }.associateBy { it["id"] }
        assertThat(sessions.keys).containsExactlyInAnyOrder(busy.toString(), quiet.toString())
        assertThat(sessions[busy.toString()]!!["lastCommand"]).isEqualTo("make test")
        assertThat(sessions[busy.toString()]!!["commandRunning"]).isEqualTo(true)
        assertThat(sessions[busy.toString()]!!["url"]).isEqualTo("/workspace/$workspaceId/sessions/$conversation?box=$busy")
        assertThat(sessions[quiet.toString()]!!["lastCommand"]).isEqualTo("sleep 5")
        assertThat(sessions[quiet.toString()]!!["commandRunning"]).isEqualTo(false)
        assertThat(sessions[quiet.toString()]!!["openedBy"]).isEqualTo("Librarian")
    }

    private val doingQuery = """
        query(${'$'}id: ID!) {
          chatSidePanel(chatId: ${'$'}id) {
            subagents {
              sessionId status doing doingKind
              all: recent { kind title summary running }
              two: recent(limit: 2) { kind title summary running }
            }
          }
        }
    """

    @Test
    fun `each asked agent says in one line what it is doing, and its newest steps when asked, never a secret`() {
        // At work: it thought, ran one command, and is waiting on a second.
        val working = recorder.openUnder(conversation, "build it")
        val thought = recorder.thinking(working, "Builder", "First list the files, then run the tests.")
        recorder.thoughtFor(thought, "First list the files, then run the tests.", 40)
        val listed = recorder.toolCalled(working, "orkbox_exec", """{"session":7,"command":"ls -la"}""")
        recorder.toolReturned(listed, """{"status":"exited"}""")
        recorder.toolCalled(working, "orkbox_exec", """{"session":7,"token":"hunter2","command":"make test"}""")

        // Done, with an answer far longer than a line.
        val done = recorder.openUnder(conversation, "write it up")
        val answer = "The build is green on both engines. " + "Every check passed and nothing was skipped. ".repeat(20)
        recorder.agentSaid(done, "Writer", answer)

        signIn(alice)
        val subagents = graphQlTester.document(doingQuery).variable("id", chatId).execute()
            .path("chatSidePanel.subagents").entity(List::class.java).get().map { it as Map<*, *> }
            .associateBy { it["sessionId"] }

        val busy = subagents[working.toString()]!!
        assertThat(busy["status"]).isEqualTo("WORKING")
        assertThat(busy["doing"]).isEqualTo("orkbox_exec · make test")
        assertThat(busy["doingKind"]).isEqualTo("TOOL")

        val steps = (busy["all"] as List<*>).map { it as Map<*, *> }
        assertThat(steps.map { it["kind"] }).containsExactly("THINKING", "TOOL", "TOOL")
        assertThat(steps.map { it["summary"] })
            .containsExactly("First list the files, then run the tests.", "ls -la", "make test")
        assertThat(steps.map { it["running"] }).containsExactly(false, false, true)
        assertThat(steps.map { it["title"] }).containsExactly("Thinking", "orkbox_exec", "orkbox_exec")
        assertThat(steps.toString()).doesNotContain("hunter2")

        val two = (busy["two"] as List<*>).map { it as Map<*, *> }
        assertThat(two.map { it["summary"] }).containsExactly("ls -la", "make test")

        val finished = subagents[done.toString()]!!
        assertThat(finished["status"]).isEqualTo("DONE")
        assertThat(finished["doingKind"]).isEqualTo("ANSWER")
        val line = finished["doing"] as String
        assertThat(line).startsWith("The build is green on both engines.").endsWith("…")
        assertThat(line.length).isLessThanOrEqualTo(120)
        val said = (finished["all"] as List<*>).map { it as Map<*, *> }.single()
        assertThat(said["kind"]).isEqualTo("ANSWER")
        assertThat((said["summary"] as String).length).isLessThanOrEqualTo(200)
        assertThat(said["summary"] as String).endsWith("…")

        // One row's steps alone, as a row opened out asks - and only for a session under this chat.
        val stepsQuery = """
            query(${'$'}id: ID!, ${'$'}session: ID!) {
              chatSubagentSteps(chatId: ${'$'}id, sessionId: ${'$'}session, limit: 2) { kind summary running }
            }
        """
        val alone = graphQlTester.document(stepsQuery).variable("id", chatId).variable("session", working).execute()
            .path("chatSubagentSteps[*].summary").entityList(String::class.java).get()
        assertThat(alone).containsExactly("ls -la", "make test")
        val elsewhere = recorder.open(workspaceId, "chat", UUID.randomUUID().toString())
        graphQlTester.document(stepsQuery).variable("id", chatId).variable("session", elsewhere).execute()
            .errors().satisfy { errors -> assertThat(errors.single().errorType).isEqualTo(ErrorType.NOT_FOUND) }
    }

    @Test
    fun `a chat with nothing asked and no box says so with two empty lists`() {
        signIn(alice)
        val panel = graphQlTester.document(query).variable("id", chatId).execute()
        assertThat(panel.path("chatSidePanel.subagents").entity(List::class.java).get()).isEmpty()
        assertThat(panel.path("chatSidePanel.boxes").entity(List::class.java).get()).isEmpty()
    }

    @Test
    fun `somebody else in the workspace is answered as for a chat that is not there`() {
        recorder.openUnder(conversation, "find the docs")
        signIn(bob)
        graphQlTester.document(query).variable("id", chatId).execute().errors().satisfy { errors ->
            assertThat(errors).hasSize(1)
            assertThat(errors.single().errorType).isEqualTo(ErrorType.NOT_FOUND)
            assertThat(errors.single().extensions["code"]).isEqualTo("ChatSessionNotFound")
        }
    }
}
