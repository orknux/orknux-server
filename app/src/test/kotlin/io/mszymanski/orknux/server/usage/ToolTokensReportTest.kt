package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.llm.LlmSessionEvent
import io.mszymanski.orknux.server.llm.LlmSessionEventKind
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionFrames
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.time.LocalDate
import java.time.ZoneId

/**
 * Admin > Reports > Tools: the tokens a tool's results put into conversations,
 * estimated from their characters at four to a token and rounded up per call,
 * in all and per call; what its declaration costs a request, read off the
 * session's frame; and both under the report's period like everything else.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ToolTokensReportTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val events: LlmSessionEventRepository,
    @Autowired val frames: SessionFrames,
    @Autowired val workspaces: WorkspaceRepository,
) {

    private var workspaceId = 0L
    private val stamp = System.nanoTime()

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "tool-tokens-$stamp")).id)
    }

    private fun details(agent: String) = """{"agent":"$agent","model":"m","systemPrompt":"p"}"""

    private fun call(session: Long, tool: String, result: String, arguments: String = "{}") =
        recorder.toolReturned(recorder.toolCalled(session, tool, arguments), result)

    @Test
    fun `a tool's results and its declaration are counted in estimated tokens, under the period`() {
        val tool = "zz_tokens_$stamp"
        val session = recorder.open(workspaceId, "chat:", "tokens-$stamp")
        recorder.describeAgent(session, details("Counter-$stamp"))
        // 39 characters is ten tokens at four to a token, rounded up; 21 is six.
        val long = "word word word word word word word word"
        val short = "word word word word w"
        check(long.length == 39 && short.length == 21)
        // What the model wrote to call it is counted the same way: 17 characters is five tokens, "{}" one.
        val arguments = """{"text":"hello!"}"""
        check(arguments.length == 17)
        call(session, tool, long, arguments)
        call(session, tool, short)
        // A tool that answered more sorts above it by tokens though it was called less.
        call(session, "zz_big_$stamp", "word ".repeat(40).trim())

        val spec = ToolSpec(
            name = tool,
            description = "Counts what it is given, for the tokens report.",
            parameters = listOf(ToolParameterSpec("text", "What to count", required = true)),
            summary = "never sent, so never counted",
        )
        frames.write(
            session,
            SessionFrames.Frame(
                agentId = 1, modelId = 1, agentStamp = 0, system = null, tools = listOf(spec),
                hunting = false, seenSystem = null, seenTools = emptyMap(),
            ),
        )
        val declared = (SessionFrames.encodeTools(listOf(spec.copy(summary = null))).length + 3) / 4

        // And one call a year ago, which today's period leaves out and its own finds.
        val old = recorder.open(workspaceId, "chat:", "old-$stamp")
        val zone = ZoneId.systemDefault()
        val yearAgo = LocalDate.now(zone).minusYears(1)
        events.save(LlmSessionEvent(sessionId = old, kind = LlmSessionEventKind.AGENT_DETAILS, actor = "Counter-$stamp", content = details("Counter-$stamp"), at = yearAgo.atTime(10, 0).atZone(zone).toOffsetDateTime()))
        events.save(LlmSessionEvent(sessionId = old, kind = LlmSessionEventKind.TOOL, actor = tool, content = "{}", result = "x".repeat(400), at = yearAgo.atTime(10, 1).atZone(zone).toOffsetDateTime()))

        val fields = "resultTokens callTokens rows { subject uses resultTokens averageResultTokens definitionTokens callTokens averageCallTokens }"
        val now = graphQlTester.document("""{ toolReport(filter: { workspaceId: $workspaceId, search: "$stamp" }, order: RESULT_TOKENS) { $fields } }""").execute()
        now.path("toolReport.rows[*].subject").entityList(String::class.java).containsExactly("zz_big_$stamp", tool)
        now.path("toolReport.rows[1].uses").entity(Int::class.java).isEqualTo(2)
        now.path("toolReport.rows[1].resultTokens").entity(Long::class.java).isEqualTo(16L)
        now.path("toolReport.rows[1].averageResultTokens").entity(Double::class.java).isEqualTo(8.0)
        now.path("toolReport.rows[1].definitionTokens").entity(Long::class.java).isEqualTo(declared.toLong())
        // 199 characters is fifty tokens; no frame declared it, so its declaration is not known.
        now.path("toolReport.rows[0].resultTokens").entity(Long::class.java).isEqualTo(50L)
        now.path("toolReport.rows[0].definitionTokens").valueIsNull()
        now.path("toolReport.resultTokens").entity(Long::class.java).isEqualTo(66L)
        now.path("toolReport.rows[1].callTokens").entity(Long::class.java).isEqualTo(6L)
        now.path("toolReport.rows[1].averageCallTokens").entity(Double::class.java).isEqualTo(3.0)
        now.path("toolReport.rows[0].callTokens").entity(Long::class.java).isEqualTo(1L)
        now.path("toolReport.callTokens").entity(Long::class.java).isEqualTo(7L)

        // Ordered by what the model wrote, the tool it wrote more for comes first.
        graphQlTester.document("""{ toolReport(filter: { workspaceId: $workspaceId, search: "$stamp" }, order: CALL_TOKENS) { rows { subject } } }""")
            .execute().path("toolReport.rows[*].subject").entityList(String::class.java).containsExactly(tool, "zz_big_$stamp")
        graphQlTester.document("""{ toolReport(filter: { workspaceId: $workspaceId, search: "$stamp" }, order: AVERAGE_CALL_TOKENS, ascending: true) { rows { subject } } }""")
            .execute().path("toolReport.rows[*].subject").entityList(String::class.java).containsExactly("zz_big_$stamp", tool)

        // Ascending puts the smaller first.
        graphQlTester.document("""{ toolReport(filter: { workspaceId: $workspaceId, search: "$stamp" }, order: AVERAGE_RESULT_TOKENS, ascending: true) { rows { subject } } }""")
            .execute().path("toolReport.rows[*].subject").entityList(String::class.java).containsExactly(tool, "zz_big_$stamp")

        // The period a year ago holds only the old call: its 400 characters, a hundred tokens.
        val then = graphQlTester.document(
            """{ toolReport(filter: { workspaceId: $workspaceId, search: "$stamp", from: "${yearAgo.minusDays(1)}", to: "${yearAgo.plusDays(1)}" }) { $fields } }""",
        ).execute()
        then.path("toolReport.rows[*].subject").entityList(String::class.java).containsExactly(tool)
        then.path("toolReport.rows[0].uses").entity(Int::class.java).isEqualTo(1)
        then.path("toolReport.rows[0].resultTokens").entity(Long::class.java).isEqualTo(100L)
        then.path("toolReport.resultTokens").entity(Long::class.java).isEqualTo(100L)
        then.path("toolReport.rows[0].callTokens").entity(Long::class.java).isEqualTo(1L)

        // A box has no tokens to count.
        graphQlTester.document("""{ boxReport(filter: { workspaceId: $workspaceId }) { resultTokens callTokens } }""").execute()
            .path("boxReport.resultTokens").valueIsNull()
            .path("boxReport.callTokens").valueIsNull()
    }
}
