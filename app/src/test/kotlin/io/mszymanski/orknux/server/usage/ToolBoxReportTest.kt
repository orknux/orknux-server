package io.mszymanski.orknux.server.usage

import io.mszymanski.orknux.server.box.BoxSession
import io.mszymanski.orknux.server.box.BoxSessionRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Admin > Reports > Tools and Boxes: a row per tool (or box) and agent, read
 * from the transcript and the box sessions, and the sessions behind a row.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ToolBoxReportTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val boxSessions: BoxSessionRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: io.mszymanski.orknux.server.agent.AgentRepository,
    @Autowired val tools: io.mszymanski.orknux.server.agent.AgentToolRepository,
) {

    private var workspaceId = 0L
    private val stamp = System.nanoTime()

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "reports-$stamp")).id)
    }

    private fun details(agent: String) = """{"agent":"$agent","model":"m","systemPrompt":"p"}"""

    @Test
    fun `each tool is listed under the agent that called it, with its sessions`() {
        // Two agents taking turns in one session: each call belongs to whoever's setup came before it.
        val shared = recorder.open(workspaceId, "chat:", "shared-$stamp")
        recorder.describeAgent(shared, details("Reader-$stamp"))
        recorder.toolCalled(shared, "zz_read_$stamp", "{}")
        recorder.toolCalled(shared, "zz_read_$stamp", "{}")
        recorder.agentSaid(shared, "Reader-$stamp", "read it")
        recorder.describeAgent(shared, details("Writer-$stamp"))
        recorder.toolCalled(shared, "zz_read_$stamp", "{}")
        val second = recorder.open(workspaceId, "chat:", "second-$stamp")
        recorder.describeAgent(second, details("Reader-$stamp"))
        recorder.toolCalled(second, "zz_read_$stamp", "{}")

        val filter = """{ workspaceId: $workspaceId, search: "$stamp" }"""
        val shown = graphQlTester.document("{ toolReport(filter: $filter) { total uses subjects agents rows { subject agent uses sessions } } }").execute()
        shown.path("toolReport.total").entity(Int::class.java).isEqualTo(2)
        shown.path("toolReport.uses").entity(Int::class.java).isEqualTo(4)
        shown.path("toolReport.agents").entity(Int::class.java).isEqualTo(2)
        // Most used first.
        shown.path("toolReport.rows[0].agent").entity(String::class.java).isEqualTo("Reader-$stamp")
        shown.path("toolReport.rows[0].uses").entity(Int::class.java).isEqualTo(3)
        shown.path("toolReport.rows[0].sessions").entity(Int::class.java).isEqualTo(2)
        shown.path("toolReport.rows[1].agent").entity(String::class.java).isEqualTo("Writer-$stamp")
        shown.path("toolReport.rows[1].uses").entity(Int::class.java).isEqualTo(1)

        // The search reads the tool's name only: an agent's name finds nothing.
        graphQlTester.document("""{ toolReport(filter: { workspaceId: $workspaceId, search: "Reader-$stamp" }) { total } }""").execute()
            .path("toolReport.total").entity(Int::class.java).isEqualTo(0)

        val page = graphQlTester.document(
            """{ toolReportSessions(filter: $filter, subject: "zz_read_$stamp", agent: "Reader-$stamp", size: 1) {
                 total items { sessionId uses workspaceId } } }""",
        ).execute()
        page.path("toolReportSessions.total").entity(Int::class.java).isEqualTo(2)
        // The most recently used first, one to a page as asked.
        page.path("toolReportSessions.items[*].sessionId").entityList(Long::class.java).containsExactly(second)
        page.path("toolReportSessions.items[0].workspaceId").entity(Long::class.java).isEqualTo(workspaceId)
    }

    @Test
    fun `each box is listed under the agent that opened it, with its conversations`() {
        val one = recorder.open(workspaceId, "chat:", "box-one-$stamp")
        val two = recorder.open(workspaceId, "chat:", "box-two-$stamp")
        listOf(one, one, two).forEach { conversation ->
            boxSessions.save(BoxSession(workspaceId = workspaceId, llmSessionId = conversation, agentName = "Builder-$stamp", boxName = "zzbox-$stamp", remoteSessionId = "r", status = "OPEN"))
        }

        val filter = """{ workspaceId: $workspaceId, search: "$stamp" }"""
        val shown = graphQlTester.document("{ boxReport(filter: $filter) { total rows { subject agent uses sessions } } }").execute()
        shown.path("boxReport.total").entity(Int::class.java).isEqualTo(1)
        shown.path("boxReport.rows[0].subject").entity(String::class.java).isEqualTo("zzbox-$stamp")
        shown.path("boxReport.rows[0].agent").entity(String::class.java).isEqualTo("Builder-$stamp")
        shown.path("boxReport.rows[0].uses").entity(Int::class.java).isEqualTo(3)
        shown.path("boxReport.rows[0].sessions").entity(Int::class.java).isEqualTo(2)

        graphQlTester.document(
            """{ boxReportSessions(filter: $filter, subject: "zzbox-$stamp", agent: "Builder-$stamp") { total items { sessionId uses } } }""",
        ).execute().path("boxReportSessions.total").entity(Int::class.java).isEqualTo(2)
    }

    /**
     * A row is a tool, an agent and a workspace: the same agent's name in two
     * workspaces is two rows, each naming its workspace and linking its agent.
     * And each tool says where it comes from - a workspace's own, or built in -
     * which the report can be narrowed to.
     */
    @Test
    fun `a row names its workspace and its agent, and a tool where it comes from`() {
        val other = requireNotNull(workspaces.save(Workspace(name = "reports-other-$stamp")).id)
        val reader = requireNotNull(agents.save(io.mszymanski.orknux.server.agent.Agent(workspaceId = workspaceId, name = "Reader-$stamp", type = io.mszymanski.orknux.server.agent.AgentType.LLM)).id)
        val own = requireNotNull(tools.save(io.mszymanski.orknux.server.agent.AgentTool(workspaceId = workspaceId, name = "zz_own_$stamp", source = "export function run() { return 1 }", typescript = "export function run() { return 1 }")).id)
        listOf(workspaceId, other).forEach { ws ->
            val session = recorder.open(ws, "chat:", "ws-$ws-$stamp")
            recorder.describeAgent(session, details("Reader-$stamp"))
            recorder.toolCalled(session, "zz_own_$stamp", "{}")
        }
        val built = recorder.open(workspaceId, "chat:", "built-$stamp")
        recorder.describeAgent(built, details("Reader-$stamp"))
        recorder.toolCalled(built, "date_today_$stamp", "{}")

        val filter = """{ search: "$stamp" }"""
        val fields = "total origins { key uses } rows { subject agent workspaceId workspaceName agentId agentWorkspaceId origin toolId toolWorkspaceId }"
        val all = graphQlTester.document("{ toolReport(filter: $filter, order: WORKSPACE, ascending: true) { $fields } }").execute()
        all.path("toolReport.total").entity(Int::class.java).isEqualTo(3)
        all.path("toolReport.origins[*].key").entityList(String::class.java).containsExactly("BUILT_IN", "WORKSPACE")
        all.path("toolReport.rows[*].workspaceName").entityList(String::class.java).contains("reports-$stamp", "reports-other-$stamp")

        val mine = graphQlTester.document("""{ toolReport(filter: { search: "$stamp", workspaceId: $workspaceId, origin: "WORKSPACE" }) { $fields } }""").execute()
        mine.path("toolReport.total").entity(Int::class.java).isEqualTo(1)
        mine.path("toolReport.rows[0].origin").entity(String::class.java).isEqualTo("WORKSPACE")
        mine.path("toolReport.rows[0].toolId").entity(Long::class.java).isEqualTo(own)
        mine.path("toolReport.rows[0].agentId").entity(Long::class.java).isEqualTo(reader)
        mine.path("toolReport.rows[0].agentWorkspaceId").entity(Long::class.java).isEqualTo(workspaceId)
        // In the other workspace no agent of that name exists, so nothing is linked.
        graphQlTester.document("""{ toolReport(filter: { search: "$stamp", workspaceId: $other }) { $fields } }""").execute()
            .path("toolReport.rows[0].agentId").valueIsNull()

        // And the sessions behind a row are that workspace's alone.
        graphQlTester.document(
            """{ toolReportSessions(filter: $filter, subject: "zz_own_$stamp", agent: "Reader-$stamp", workspaceId: $other) { total items { workspaceId } } }""",
        ).execute().path("toolReportSessions.items[*].workspaceId").entityList(Long::class.java).containsExactly(other)
    }

    /** A report's rows as a workbook: the header in bold, a plain number as a number, text as text. */
    @Test
    fun `a report's rows come back as an xlsx workbook`() {
        val encoded = graphQlTester.document(
            """{ reportWorkbook(name: "Tools: by agent", columns: ["Tool", "Calls"], rows: [["zz_read", "12"], ["007", null]]) }""",
        ).execute().path("reportWorkbook").entity(String::class.java).get()
        org.apache.poi.xssf.usermodel.XSSFWorkbook(java.io.ByteArrayInputStream(java.util.Base64.getDecoder().decode(encoded))).use { book ->
            val sheet = book.getSheetAt(0)
            org.assertj.core.api.Assertions.assertThat(sheet.sheetName).isEqualTo("Tools  by agent")
            org.assertj.core.api.Assertions.assertThat(sheet.getRow(0).getCell(0).stringCellValue).isEqualTo("Tool")
            org.assertj.core.api.Assertions.assertThat(sheet.getRow(1).getCell(1).numericCellValue).isEqualTo(12.0)
            org.assertj.core.api.Assertions.assertThat(sheet.getRow(2).getCell(0).stringCellValue).isEqualTo("007")
        }
    }
}
