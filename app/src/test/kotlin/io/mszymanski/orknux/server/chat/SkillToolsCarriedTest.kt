package io.mszymanski.orknux.server.chat

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.model.ChatCompletion
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.FinishAnswerTools
import io.mszymanski.orknux.server.agent.SkillTool
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The skill tools and finish_answer are in the tool array from the first
 * request, whatever the agent marked, whatever its ceiling, and whatever the
 * workspace says about fixing its built-ins.
 *
 * Seen in production: an agent with a skill at Always, its built-ins at Offer
 * under a ceiling, in a workspace that lets its agents demote them, was sent
 * `"tools": []` - skill_load marked "load it first" like everything else -
 * while its briefing told it to skill_load the skill before its first answer.
 * The first round went on tool_load for skill_load.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SkillToolsCarriedTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val chats: ChatService,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val tools: AgentTools,
    @Autowired val ceilings: ToolCeilings,
) {

    private var workspaceId: Long = 0
    private var server: HttpServer? = null
    private val received = CopyOnWriteArrayList<String>()
    private val mapper = ObjectMapper()

    @BeforeEach
    fun make() {
        // A workspace that does not fix its built-ins: its agents may hold any of them at Offer.
        workspaceId = requireNotNull(
            workspaces.save(Workspace(name = "skill-tools-${System.nanoTime()}").also { it.unsafeBuiltInTools = true }).id,
        )
        received.clear()
    }

    @AfterEach
    fun stop() {
        server?.stop(0)
        server = null
    }

    @Test
    fun `an agent with every built-in at Offer and a skill at Always carries the skill tools from its first request`() {
        val chat = chatWith()
        val start = chats.beginSend(chat, "What is the weather like?")
        val said = chats.ask(start)
        assertThat(said).isInstanceOf(ChatCompletion.Answered::class.java)
        chats.finishSend(chat, (said as ChatCompletion.Answered).content)

        val first = mapper.readTree(received.first())
        val carried = first.path("tools").values().map { it.path("function").path("name").asString() }
        assertThat(carried).contains(SkillTool.LIST.name, SkillTool.LOAD.name, SkillTool.SEARCH.name)
        val system = first.path("messages").values()
            .first { it.path("role").asString() == "system" }.path("content").asString()
        // The briefing does name the skill to load, which is why the tool has to be there.
        assertThat(system).contains("Load each of them with skill_load")
        assertThat(system.lines().filter { it.startsWith("- " + SkillTool.LOAD.name + " (") })
            .noneMatch { it.contains("load it first") }
    }

    /**
     * finish_answer is lent by a workflow step's shed rather than held, so it
     * is asked of the split itself: lent, under a ceiling too low to carry
     * anything past the finder, it is carried with the skill tools.
     */
    @Test
    fun `finish_answer and the skill tools survive a ceiling that leaves no room`() {
        val agent = io.mszymanski.orknux.server.agent.Agent(
            workspaceId = workspaceId, name = "Narrow", type = io.mszymanski.orknux.server.agent.AgentType.LLM,
            maxTools = ToolSearchTools.OFFERED + ToolRun.SLOTS,
        )
        val spec = { name: String -> io.mszymanski.orknux.connector.model.ToolSpec(name, name) }
        val own = listOf("note_to_self", "current_time", SkillTool.LIST.name, SkillTool.LOAD.name, SkillTool.SEARCH.name)
        val offering = tools.offeringFor(agent, agent.maxTools).let { held ->
            Offering(core = held.core.filter { it.name in own }, searchable = held.searchable.filter { it.name in own })
        }
        val start = ceilings.split(agent, null, offering, listOf(spec(FinishAnswerTools.FINISH), spec("task_done"))) {
            tools.offeringFor(agent, it)
        }
        assertThat(start.carried).contains(SkillTool.LIST.name, SkillTool.LOAD.name, SkillTool.SEARCH.name, FinishAnswerTools.FINISH)
        assertThat(start.findable.map { it.name }).doesNotContain(SkillTool.LOAD.name, FinishAnswerTools.FINISH)
    }

    private fun endpoint(): String {
        val running = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also { made ->
            made.createContext("/chat/completions") { exchange ->
                val body = exchange.requestBody.reader(StandardCharsets.UTF_8).use { it.readText() }
                received += body
                val bytes = """{"choices":[{"message":{"role":"assistant","content":"Sunny."}}],
                   "usage":{"prompt_tokens":9,"completion_tokens":1}}""".toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            made.start()
            server = made
        }
        return "http://${running.address.hostString}:${running.address.port}"
    }

    /** An agent with nothing at Always, a ceiling below what it holds, and the server's own skill at Always. */
    private fun chatWith(): Long {
        val providerId = graphQlTester.document(
            """mutation { createModelProvider(input: {
                 workspaceId: $workspaceId, name: "local-${System.nanoTime()}", type: OPENAI, endpoint: "${endpoint()}",
                 secret: "sk-test"
               }) { id } }""",
        ).execute().path("createModelProvider.id").entity(Long::class.java).get()
        val modelId = graphQlTester.document(
            """mutation { createModel(input: { providerId: $providerId, name: "Stub", modelId: "stub", kind: CHAT })
               { id } }""",
        ).execute().path("createModel.id").entity(Long::class.java).get()
        val agentId = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Offered", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { updateAgent(id: $agentId, input: { name: "Offered", modelId: $modelId, requiredTools: [],
                 requiredSkills: ["$ALWAYS_SKILL"] }) { id } }""",
        ).execute().errors().verify()
        val agent = agents.findById(agentId).orElseThrow()
        assertThat(agent.requiredTools).describedAs("every built-in at Offer")
            .doesNotContainAnyElementsOf(BuiltInTools.FIXED_ALWAYS)
        assertThat(agent.requiredSkills).contains(ALWAYS_SKILL)
        agent.maxTools = CEILING
        agents.save(agent)
        return requireNotNull(chats.start(workspaceId, "alice", "Weather", agentId).id)
    }

    private companion object {
        /** Room for the finder and tool_run and nothing else: what sent production's request with `"tools": []`. */
        const val CEILING = ToolSearchTools.OFFERED + ToolRun.SLOTS
        /** One of the server's own skills, which reach every agent. */
        const val ALWAYS_SKILL = "memory"
    }
}
