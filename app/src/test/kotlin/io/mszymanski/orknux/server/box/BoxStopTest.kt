package io.mszymanski.orknux.server.box

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.Hangup
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.attachment.InstallationSettingRepository
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.ChatGenerations
import io.mszymanski.orknux.server.chat.ChatStreamAPI
import io.mszymanski.orknux.server.chat.ChatStreamRequest
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stop in a chat stops the box command the turn is waiting on.
 *
 * Pinned, against the local box on the `local` runtime: a command an agent is
 * waiting on with orkbox_exec is sent TERM when the turn is hung up on - Stop
 * in a chat, or a workflow's stop, which hangs the same handle up - and the
 * tool's answer says a person stopped it, with what it printed so far, so a
 * conversation taken up again knows. A command started with wait=false is the
 * agent's to leave running and is not touched. And end to end: a chat turn
 * whose model called orkbox_exec on a long command is interrupted, the turn
 * ends in seconds rather than when the command would have, and the session
 * keeps the stopped result.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class BoxStopTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val settings: BoxSettings,
    @Autowired val local: LocalBox,
    @Autowired val stored: InstallationSettingRepository,
    @Autowired val sessions: BoxSessionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val mapper: ObjectMapper,
    @Autowired val streaming: ChatStreamAPI,
    @Autowired val generations: ChatGenerations,
    @Autowired val chats: io.mszymanski.orknux.server.chat.ChatSessionRepository,
    @Autowired val history: org.springframework.ai.chat.memory.ChatMemoryRepository,
    @Autowired val models: io.mszymanski.orknux.connector.model.LlmModelRepository,
    @Autowired val providers: io.mszymanski.orknux.connector.model.ModelProviderRepository,
    @Autowired val usage: io.mszymanski.orknux.connector.model.ModelUsageRepository,
    @Autowired val llmSessions: io.mszymanski.orknux.server.llm.LlmSessionRepository,
) {

    @TempDir
    lateinit var root: Path

    private var workspaceId = 0L
    private var conversation = 0L
    private lateinit var agent: Agent
    private var server: HttpServer? = null

    @BeforeEach
    fun seed() {
        clean()
        settings.setLocalLocation(root.toString(), "alice")
        settings.setLocalRuntime("local", "alice")
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "box-stop")).id)
        conversation = recorder.open(workspaceId, "chat", "build")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Builder", type = AgentType.LLM).apply { boxLabels = listOf(LOCAL_BOX_LABEL) })
    }

    @AfterEach
    fun clean() {
        server?.stop(0)
        stored.deleteAll(stored.findAll().filter { it.name.startsWith("tin.") })
        local.refresh()
        sessions.deleteAll()
        chats.findAll().forEach { history.deleteByConversationId(it.conversationId) }
        chats.deleteAll()
        lines.deleteAll()
        llmSessions.deleteAll()
        agents.deleteAll()
        usage.deleteAll()
        models.deleteAll()
        providers.deleteAll()
        workspaces.deleteAll(workspaces.findAll().filter { it.name.startsWith("box-stop") })
    }

    private fun call(name: String, arguments: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(tools.run(agent, ToolCall("call", name, mapper.writeValueAsString(arguments)), conversation))

    private fun opened(): Long {
        val answer = call("orkbox_open")
        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        return answer.path("session").asLong()
    }

    @Test
    fun `a command the turn is waiting on is stopped when the turn is, and says so with its output`() {
        val session = opened()
        val hangup = Hangup()
        val worker = Executors.newSingleThreadExecutor()
        val began = System.nanoTime()
        val answer = worker.submit<JsonNode> {
            Hangup.during(hangup) {
                call("orkbox_exec", mapOf("session" to session, "command" to LONG, "wait_seconds" to 40))
            }
        }
        Thread.sleep(1_500)
        hangup.hangUp()
        val result = answer.get(20, TimeUnit.SECONDS)
        worker.shutdownNow()

        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began)).describedAs("stopped, not waited out").isLessThan(15)
        assertThat(result.path("status").stringValue()).describedAs(result.toString()).isNotEqualTo("running")
        assertThat(result.path("status").stringValue() == "killed" || result.path("exitCode").asInt(0) != 0)
            .describedAs("ended by the signal, not by itself: $result").isTrue()
        assertThat(result.path("stoppedByPerson").asBoolean()).isTrue()
        assertThat(result.path("note").stringValue()).contains("The person stopped this turn")
        assertThat(result.path("stdout").stringValue()).contains("started").doesNotContain("finished")
    }

    @Test
    fun `a sequence stopped mid-way does not go on to its next command`() {
        val session = opened()
        val hangup = Hangup()
        val worker = Executors.newSingleThreadExecutor()
        val answer = worker.submit<JsonNode> {
            Hangup.during(hangup) {
                call("orkbox_exec", mapOf("session" to session, "command" to "echo a; sleep 25; echo b > after.marker", "wait_seconds" to 40))
            }
        }
        Thread.sleep(1_500)
        hangup.hangUp()
        answer.get(20, TimeUnit.SECONDS)
        worker.shutdownNow()
        Thread.sleep(1_500)
        assertThat(call("orkbox_read", mapOf("session" to session, "path" to "after.marker")).path("error").isMissingNode)
            .describedAs("the command after the stopped one never ran").isFalse()
    }

    @Test
    fun `a command started without waiting is the agent's to leave running, and Stop leaves it`() {
        val session = opened()
        val hangup = Hangup()
        val started = Hangup.during(hangup) {
            call("orkbox_exec", mapOf("session" to session, "command" to LONG, "wait" to false))
        }
        hangup.hangUp()
        Thread.sleep(1_000)
        val execution = started.path("execution").stringValue()
        val seen = call("orkbox_execution", mapOf("session" to session, "execution" to execution))
        assertThat(seen.path("status").stringValue()).describedAs(seen.toString()).isEqualTo("running")
        assertThat(started.path("stoppedByPerson").isMissingNode).isTrue()
        call("orkbox_signal", mapOf("session" to session, "execution" to execution, "signal" to "KILL"))
    }

    @Test
    fun `Stop in a chat ends the turn while its box command runs, and the session keeps that it was stopped`() {
        val asked = AtomicInteger()
        val chatId = chatWithAgent(model(stub(asked)))
        val response = MockHttpServletResponse()
        val body = streaming.stream(chatId, ChatStreamRequest("Run the long job", voice = false), response)
        val worker = Executors.newSingleThreadExecutor()
        worker.submit { runCatching { body.writeTo(response.outputStream) } }

        // Asked for orkbox_open, then orkbox_exec: once the second answer is out, the command is running.
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (asked.get() < 2 && System.nanoTime() < until) Thread.sleep(50)
        assertThat(asked.get()).describedAs("the model was asked twice").isGreaterThanOrEqualTo(2)
        Thread.sleep(2_000)
        val pressed = System.nanoTime()
        streaming.interrupt(chatId)

        assertThat(generations.awaitIdle(chatId, 15_000)).describedAs("the turn ended").isTrue()
        assertThat(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - pressed)).describedAs("in seconds, not when the command would have").isLessThan(15)
        worker.shutdownNow()

        val kept = lines.findAll().mapNotNull { it.result }.firstOrNull { "stoppedByPerson" in it }
        assertThat(kept).describedAs("the stopped result is in the session").isNotNull()
        assertThat(kept).contains("started").doesNotContain("finished")
    }

    /**
     * A provider that asks for orkbox_open, then orkbox_exec on a long command
     * in the session that answered, then answers in words - picked by how many
     * tool results the request carries. Plain JSON, which a client asking for a
     * stream accepts as an answer.
     */
    private fun stub(asked: AtomicInteger): String {
        val made = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        made.executor = Executors.newCachedThreadPool()
        made.createContext("/chat/completions") { exchange ->
            val request = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
            val results = Regex("\"role\"\\s*:\\s*\"tool\"").findAll(request).count()
            val answer = when (results) {
                0 -> toolCall("open", "orkbox_open", "{}")
                1 -> {
                    val session = Regex("""\\"session\\"\s*:\s*(\d+)""").find(request)?.groupValues?.get(1) ?: "0"
                    toolCall("exec", "orkbox_exec", mapper.writeValueAsString(mapOf("session" to session.toLong(), "command" to LONG, "wait_seconds" to 40)))
                }
                else -> """{"id":"x","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":"Done."},"finish_reason":"stop"}]}"""
            }
            if (results < 2) asked.set(maxOf(asked.get(), results + 1))
            val bytes = answer.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        made.start()
        server = made
        return "http://${made.address.hostString}:${made.address.port}"
    }

    private fun toolCall(id: String, name: String, arguments: String): String =
        """{"id":"x","object":"chat.completion","choices":[{"index":0,"message":{"role":"assistant","content":null,""" +
            """"tool_calls":[{"id":"$id","type":"function","function":{"name":"$name","arguments":${mapper.writeValueAsString(arguments)}}}]},""" +
            """"finish_reason":"tool_calls"}]}"""

    private fun chatWithAgent(modelId: Long): Long {
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Worker", type: LLM, boxLabels: ["$LOCAL_BOX_LABEL"] }) { id } }""",
        ).execute().errors().verify().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $agentId, input: { name: "Worker", modelId: $modelId, boxLabels: ["$LOCAL_BOX_LABEL"] }) { id } }""",
        ).execute().errors().verify()
        val chatId = graphQlTester.document(
            """mutation { startChat(input: { workspaceId: $workspaceId, title: "Work" }) { id } }""",
        ).execute().errors().verify().path("startChat.id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { chooseChatAgent(id: $chatId, agentId: $agentId) { id } }""")
            .execute().errors().verify()
        return chatId
    }

    private fun model(endpoint: String): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "Stub", type: OPENAI, endpoint: "$endpoint", secret: "sk-test"
               }) { id } }""",
        ).execute().errors().verify().path("createModelProvider.id").entity(Long::class.java).get()
        return graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT }) { id } }""",
        ).execute().errors().verify().path("createModel.id").entity(Long::class.java).get()
    }

    private companion object {
        /** Prints, then sleeps far longer than any assertion waits, then prints again: "finished" seen is a sequence that went on after Stop. */
        const val LONG = "echo started; sleep 25; echo finished"
    }
}
