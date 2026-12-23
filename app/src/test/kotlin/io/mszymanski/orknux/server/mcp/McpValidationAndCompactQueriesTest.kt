package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.issue.Issue
import io.mszymanski.orknux.server.issue.IssueComment
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.task.Task
import io.mszymanski.orknux.server.task.TaskRepository
import io.mszymanski.orknux.server.task.TaskStatus
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * Issue #108: strict pre-dispatch tool-call validation, placeholder/retry safety on issue creation,
 * compact `orknux_issue` comment filtering/summary mode, and `orknux_tasks` list/search tool.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class McpValidationAndCompactQueriesTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val tasks: TaskRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId: Long = 0

    @BeforeEach
    fun reset() {
        tasks.deleteAll()
        issues.deleteAll()
        agents.deleteAll()
        workspaces.deleteAll()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "mcp-108")).id)
    }

    private fun scope(mayWrite: Boolean = true) = OrknuxScope(workspaceId = workspaceId, mayWrite = mayWrite, actor = "alice")

    private fun call(name: String, args: String, mayWrite: Boolean = true) =
        mapper.readTree(tools.run(scope(mayWrite), name, args))

    @Test
    fun `rejects malformed JSON and empty required parameters before dispatch with tool name and requestId`() {
        val badJson = call("orknux_open_issue", "{not json")
        assertThat(badJson.path("error").stringValue()).contains("orknux_open_issue").contains("JSON object")
        assertThat(badJson.path("tool").stringValue()).isEqualTo("orknux_open_issue")
        assertThat(badJson.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val arrayArgs = call("orknux_open_issue", "[]")
        assertThat(arrayArgs.path("error").stringValue()).contains("orknux_open_issue").contains("JSON object")
        assertThat(issues.findAll()).isEmpty()

        val blankTitle = call("orknux_open_issue", """{"title": "   "}""")
        assertThat(blankTitle.path("error").stringValue()).contains("orknux_open_issue").contains("title")
        assertThat(blankTitle.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val arrayTitle = call("orknux_open_issue", """{"title": []}""")
        assertThat(arrayTitle.path("error").stringValue()).contains("orknux_open_issue").contains("title")
        assertThat(arrayTitle.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val objectTitle = call("orknux_open_issue", """{"title": {"nested": "value"}}""")
        assertThat(objectTitle.path("error").stringValue()).contains("orknux_open_issue").contains("title")
        assertThat(objectTitle.path("tool").stringValue()).isEqualTo("orknux_open_issue")
        assertThat(objectTitle.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val boolTitle = call("orknux_open_issue", """{"title": false}""")
        assertThat(boolTitle.path("error").stringValue()).contains("orknux_open_issue").contains("title")
        assertThat(boolTitle.path("tool").stringValue()).isEqualTo("orknux_open_issue")
        assertThat(boolTitle.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val numTitle = call("orknux_open_issue", """{"title": 123}""")
        assertThat(numTitle.path("error").stringValue()).contains("orknux_open_issue").contains("title")
        assertThat(numTitle.path("tool").stringValue()).isEqualTo("orknux_open_issue")
        assertThat(numTitle.path("requestId").stringValue()).isNotBlank()
        assertThat(issues.findAll()).isEmpty()

        val placeholder = call("orknux_open_issue", """{"title": "placeholder"}""")
        assertThat(placeholder.path("error").stringValue()).contains("placeholder")
        assertThat(issues.findAll()).isEmpty()
    }

    @Test
    fun `retrying an identical orknux_open_issue call does not silently create duplicate issues`() {
        val first = call("orknux_open_issue", """{"title": "Fix intermittent cache eviction on restart", "description": "Details here"}""")
        assertThat(first.path("issue").asInt()).isEqualTo(1)
        assertThat(issues.findAll()).hasSize(1)

        val retry = call("orknux_open_issue", """{"title": "Fix intermittent cache eviction on restart", "description": "Details here"}""")
        assertThat(retry.path("filed").asBoolean()).isFalse()
        assertThat(retry.path("similar").size()).isGreaterThanOrEqualTo(1)
        assertThat(issues.findAll()).hasSize(1)
    }

    @Test
    fun `orknux_issue supports comments_limit, comments_since, and summary mode`() {
        val now = OffsetDateTime.now()
        val issue = issues.save(
            Issue(
                workspaceId = workspaceId,
                number = 1,
                title = "Active issue",
                description = "A".repeat(700),
                reporter = "alice",
            ).also { item ->
                (1..5).forEach { i ->
                    item.comments.add(
                        IssueComment(
                            author = "alice",
                            content = "Comment #$i",
                            createdAt = now.minusMinutes((6 - i).toLong()),
                        ),
                    )
                }
            },
        )

        val limited = call("orknux_issue", """{"issue": ${issue.number}, "comments_limit": 2}""")
        assertThat(limited.path("comments_total").asInt()).isEqualTo(5)
        assertThat(limited.path("comments").size()).isEqualTo(2)
        assertThat(limited.path("comments")[0].path("said").stringValue()).isEqualTo("Comment #4")
        assertThat(limited.path("comments")[1].path("said").stringValue()).isEqualTo("Comment #5")

        val sinceCount = call("orknux_issue", """{"issue": ${issue.number}, "comments_since": 3}""")
        assertThat(sinceCount.path("comments").size()).isEqualTo(2)
        assertThat(sinceCount.path("comments")[0].path("said").stringValue()).isEqualTo("Comment #4")

        val sinceTime = call("orknux_issue", """{"issue": ${issue.number}, "comments_since": "${now.minusMinutes(2).minusSeconds(30)}"}""")
        assertThat(sinceTime.path("comments").size()).isEqualTo(2)

        val summary = call("orknux_issue", """{"issue": ${issue.number}, "summary": true}""")
        assertThat(summary.path("comments_total").asInt()).isEqualTo(5)
        assertThat(summary.path("comments").size()).isEqualTo(0)
        assertThat(summary.path("description").stringValue().length).isLessThanOrEqualTo(501)
    }

    @Test
    fun `orknux_tasks lists and filters workspace tasks by status, issue, agent, and query`() {
        val alpha = agents.save(Agent(workspaceId = workspaceId, name = "AlphaBot", type = AgentType.LLM))
        val beta = agents.save(Agent(workspaceId = workspaceId, name = "BetaBot", type = AgentType.LLM))
        val issue1 = issues.save(Issue(workspaceId = workspaceId, number = 1, title = "Issue one", reporter = "alice"))

        tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(alpha.id),
                issueId = issue1.id,
                title = "Fix login timeout",
                prompt = "Investigate timeout",
                createdBy = "alice",
                status = TaskStatus.RUNNING,
                turnsAllowed = 10,
                secondsAllowed = 600,
                startedAt = OffsetDateTime.now().minusMinutes(5),
            ),
        )
        tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(beta.id),
                title = "Clean up docs",
                prompt = "Fix typos",
                createdBy = "alice",
                status = TaskStatus.DONE,
                turnsAllowed = 10,
                secondsAllowed = 600,
                outcome = "Updated README and changelog",
                startedAt = OffsetDateTime.now().minusMinutes(1),
            ),
        )

        val all = call("orknux_tasks", """{}""", mayWrite = false)
        assertThat(all.path("total").asInt()).isEqualTo(2)
        assertThat(all.path("tasks").size()).isEqualTo(2)

        val running = call("orknux_tasks", """{"status": "RUNNING"}""", mayWrite = false)
        assertThat(running.path("total").asInt()).isEqualTo(1)
        assertThat(running.path("tasks")[0].path("title").stringValue()).isEqualTo("Fix login timeout")
        assertThat(running.path("tasks")[0].path("issue").asInt()).isEqualTo(1)

        val byIssue = call("orknux_tasks", """{"issue": 1}""", mayWrite = false)
        assertThat(byIssue.path("total").asInt()).isEqualTo(1)
        assertThat(byIssue.path("tasks")[0].path("agent").stringValue()).isEqualTo("AlphaBot")

        val byQuery = call("orknux_tasks", """{"query": "changelog"}""", mayWrite = false)
        assertThat(byQuery.path("total").asInt()).isEqualTo(1)
        assertThat(byQuery.path("tasks")[0].path("agent").stringValue()).isEqualTo("BetaBot")
    }

    @Test
    fun `orknux_tasks scans past the first 100 tasks when filtering by agent and query`() {
        val alpha = agents.save(Agent(workspaceId = workspaceId, name = "AlphaBot", type = AgentType.LLM))
        val needle = agents.save(Agent(workspaceId = workspaceId, name = "NeedleBot", type = AgentType.LLM))
        val base = OffsetDateTime.now()

        // Oldest task (101st when ordered newest-first) is the only match
        tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(needle.id),
                title = "Legacy needle task",
                prompt = "Find old needle",
                createdBy = "alice",
                status = TaskStatus.DONE,
                turnsAllowed = 10,
                secondsAllowed = 600,
                outcome = "rare-sentinel-token",
                startedAt = base.minusMinutes(200),
            ),
        )
        (1..100).forEach { i ->
            tasks.save(
                Task(
                    workspaceId = workspaceId,
                    agentId = requireNotNull(alpha.id),
                    title = "Routine task #$i",
                    prompt = "Routine work",
                    createdBy = "alice",
                    status = TaskStatus.DONE,
                    turnsAllowed = 10,
                    secondsAllowed = 600,
                    startedAt = base.minusMinutes((101 - i).toLong()),
                ),
            )
        }

        val byAgent = call("orknux_tasks", """{"agent": "NeedleBot"}""", mayWrite = false)
        assertThat(byAgent.path("total").asInt()).isEqualTo(1)
        assertThat(byAgent.path("tasks").size()).isEqualTo(1)
        assertThat(byAgent.path("tasks")[0].path("title").stringValue()).isEqualTo("Legacy needle task")

        val byQuery = call("orknux_tasks", """{"query": "rare-sentinel-token"}""", mayWrite = false)
        assertThat(byQuery.path("total").asInt()).isEqualTo(1)
        assertThat(byQuery.path("tasks").size()).isEqualTo(1)
        assertThat(byQuery.path("tasks")[0].path("agent").stringValue()).isEqualTo("NeedleBot")
    }

    /** What a tool has an answer for reaches it: refusing these before the call broke drawing, automations and reactions. */
    @Test
    fun `a call its tool can read is not refused before it gets there`() {
        val withoutShow = call("orknux_create_diagram", """{"name": "No show said"}""")
        assertThat(withoutShow.path("error").asString("")).describedAs(withoutShow.toString()).doesNotContain("rejected")

        val listsAsText = call("orknux_save_workflow_graph", """{"workflow": "nonexistent-wf", "nodes": "[]", "edges": "[]"}""")
        assertThat(listsAsText.path("error").asString("")).describedAs(listsAsText.toString()).doesNotContain("rejected")

        val numericMessage = call("orknux_channel_react", """{"channel": 999999, "message": 999999, "emoji": "+1"}""")
        assertThat(numericMessage.path("error").asString("")).describedAs(numericMessage.toString()).isNotBlank().doesNotContain("rejected")

        // A list whose schema is said only in words.
        val undeclaredList = call("orknux_create_automation", """{"project": "NOPE", "name": "x", "trigger": "issue_created", "actions": []}""")
        assertThat(undeclaredList.path("error").asString("")).describedAs(undeclaredList.toString()).isNotBlank().doesNotContain("rejected")
    }

    @Test
    fun `a list or object sent as text has to be one`() {
        fun saved(nodes: String, edges: String) =
            call("orknux_save_workflow_graph", """{"workflow": "nonexistent-wf", "nodes": $nodes, "edges": $edges}""").path("error").asString("")

        assertThat(saved("\"garbage\"", "[]")).contains("rejected").contains("nodes").doesNotContain("edges")
        assertThat(saved("[]", "\"{}\"")).contains("rejected").contains("edges").doesNotContain("nodes")
        assertThat(saved("\"[{\"", "[]")).contains("rejected").contains("nodes")

        assertThat(call("orknux_create_trigger", """{"name": "t", "fields": "garbage"}""").path("error").asString("")).contains("rejected").contains("fields")
        assertThat(call("orknux_create_trigger", """{"name": "t", "fields": "[]"}""").path("error").asString("")).contains("rejected").contains("fields")
        assertThat(call("orknux_create_trigger", """{"name": "t", "fields": "{}"}""").path("error").asString("")).doesNotContain("rejected")
    }

    @Test
    fun `show may be left out, but one that cannot be read is refused rather than shown`() {
        for ((at, readable) in listOf("false", "true", "\"false\"", "\" False \"", "null").withIndex()) {
            val drawn = call("orknux_create_diagram", """{"name": "Readable $at", "show": $readable}""")
            assertThat(drawn.has("error")).describedAs("$readable: $drawn").isFalse()
        }
        for (unreadable in listOf("\"flase\"", "\"no\"", "0", "[]", "\"\"")) {
            val refused = call("orknux_create_diagram", """{"name": "Draft", "show": $unreadable}""")
            assertThat(refused.path("error").asString("")).describedAs("$unreadable: $refused").contains("rejected").contains("show")
        }
        // Nothing was drawn by the refused ones.
        assertThat(call("orknux_diagrams", "{}").toString()).contains("Readable 0").doesNotContain("Draft")
    }

    @Test
    fun `valid boolean toggles and numeric rerun ids pass pre-dispatch validation and reach their handlers`() {
        val agent = agents.save(Agent(workspaceId = workspaceId, name = "ToggleBot", type = AgentType.LLM))
        val toggledAgent = call("orknux_set_agent_enabled", """{"agent": "ToggleBot", "enabled": false}""")
        assertThat(toggledAgent.has("error")).isFalse()
        assertThat(toggledAgent.path("enabled").asBoolean()).isFalse()

        val wfToggle = call("orknux_set_workflow_enabled", """{"workflow": "nonexistent-wf", "enabled": true}""")
        assertThat(wfToggle.has("requestId")).isFalse()
        assertThat(wfToggle.path("error").stringValue()).doesNotContain("rejected")

        val rerun = call("orknux_rerun_execution", """{"id": 999999}""")
        assertThat(rerun.has("requestId")).isFalse()
        assertThat(rerun.path("error").stringValue()).doesNotContain("rejected")

        // Fractional IDs, non-numeric IDs, and invalid boolean strings are rejected before dispatch (#108)
        val fractionalId = call("orknux_rerun_execution", """{"id": 1.9}""")
        assertThat(fractionalId.path("tool").stringValue()).isEqualTo("orknux_rerun_execution")
        assertThat(fractionalId.path("requestId").stringValue()).isNotBlank()
        assertThat(fractionalId.path("error").stringValue()).contains("rejected").contains("id")

        val alphaId = call("orknux_rerun_execution", """{"id": "abc"}""")
        assertThat(alphaId.path("tool").stringValue()).isEqualTo("orknux_rerun_execution")
        assertThat(alphaId.path("requestId").stringValue()).isNotBlank()
        assertThat(alphaId.path("error").stringValue()).contains("rejected").contains("id")

        val badBool = call("orknux_set_workflow_enabled", """{"workflow": "wf", "enabled": "maybe"}""")
        assertThat(badBool.path("tool").stringValue()).isEqualTo("orknux_set_workflow_enabled")
        assertThat(badBool.path("requestId").stringValue()).isNotBlank()
        assertThat(badBool.path("error").stringValue()).contains("rejected").contains("enabled")

        // Oversized issue numbers (which would wrap to 1 via Long.toInt()) are rejected before dispatch (#108)
        val issue1 = issues.save(Issue(workspaceId = workspaceId, number = 1, title = "Protected issue #1", reporter = "alice"))
        val oversizedNum = call("orknux_comment_on_issue", """{"issue": 4294967297, "content": "should not reach #1"}""")
        assertThat(oversizedNum.path("tool").stringValue()).isEqualTo("orknux_comment_on_issue")
        assertThat(oversizedNum.path("requestId").stringValue()).isNotBlank()
        assertThat(oversizedNum.path("error").stringValue()).contains("rejected").contains("issue")

        val oversizedStr = call("orknux_comment_on_issue", """{"issue": "4294967297", "content": "should not reach #1"}""")
        assertThat(oversizedStr.path("tool").stringValue()).isEqualTo("orknux_comment_on_issue")
        assertThat(oversizedStr.path("requestId").stringValue()).isNotBlank()
        assertThat(oversizedStr.path("error").stringValue()).contains("rejected").contains("issue")

        val oversizedHash = call("orknux_comment_on_issue", """{"issue": "#4294967297", "content": "should not reach #1"}""")
        assertThat(oversizedHash.path("tool").stringValue()).isEqualTo("orknux_comment_on_issue")
        assertThat(oversizedHash.path("requestId").stringValue()).isNotBlank()
        assertThat(oversizedHash.path("error").stringValue()).contains("rejected").contains("issue")

        assertThat(call("orknux_issue", """{"issue": "#1"}""").path("comments_total").asInt()).isEqualTo(0)

        // Read queries (orknux_issue and orknux_tasks) also reject oversized issue numbers without returning issue #1's data (#108)
        val worker = agents.save(Agent(workspaceId = workspaceId, name = "Worker", type = AgentType.LLM))
        tasks.save(
            Task(
                workspaceId = workspaceId,
                agentId = requireNotNull(worker.id),
                issueId = issue1.id,
                title = "Task for issue #1",
                prompt = "Inspect issue #1",
                status = TaskStatus.DONE,
                createdBy = "alice",
                turnsAllowed = 10,
                secondsAllowed = 600,
            ),
        )
        for (raw in listOf("""4294967297""", """"4294967297"""", """"#4294967297"""")) {
            val badIssueRead = call("orknux_issue", """{"issue": $raw}""")
            assertThat(badIssueRead.path("tool").stringValue()).isEqualTo("orknux_issue")
            assertThat(badIssueRead.path("requestId").stringValue()).isNotBlank()
            assertThat(badIssueRead.path("error").stringValue()).contains("rejected").contains("issue")
            assertThat(badIssueRead.has("title")).isFalse()

            val badTasksRead = call("orknux_tasks", """{"issue": $raw}""")
            assertThat(badTasksRead.path("tool").stringValue()).isEqualTo("orknux_tasks")
            assertThat(badTasksRead.path("requestId").stringValue()).isNotBlank()
            assertThat(badTasksRead.path("error").stringValue()).contains("rejected").contains("issue")
            assertThat(badTasksRead.has("tasks")).isFalse()
        }
    }
}
