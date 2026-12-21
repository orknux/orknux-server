package io.mszymanski.orknux.server.automation

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.issue.IssueRepository
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.execution.WorkflowExecutionRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project automation, end to end on both engines: a rule is made through the
 * tools the page's service backs, an issue is filed, moved and commented on
 * through the same doors people use, and what the rule did is read back.
 * A stub server stands in for the webhook.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class IssueAutomationTest(
    @Autowired val surface: OrknuxTools,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val issues: IssueRepository,
    @Autowired val projects: IssueProjects,
    @Autowired val rules: IssueAutomationRepository,
    @Autowired val firings: IssueAutomationFiringRepository,
    @Autowired val service: IssueAutomations,
    @Autowired val dispatcher: AutomationDispatcher,
    @Autowired val events: AutomationEvents,
    @Autowired val executions: WorkflowExecutionRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private class Received(val method: String, val path: String, val authorization: String?, val body: String)

    private val received = CopyOnWriteArrayList<Received>()
    private lateinit var server: HttpServer
    private var status = 200
    private var workspaceId = 0L
    private lateinit var scope: OrknuxScope
    private val base get() = "http://localhost:${server.address.port}"

    @BeforeEach
    fun seed() {
        received.clear()
        status = 200
        server = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/") { exchange ->
                received += Received(
                    exchange.requestMethod,
                    exchange.requestURI.toString(),
                    exchange.requestHeaders.getFirst("Authorization"),
                    exchange.requestBody.readAllBytes().toString(Charsets.UTF_8),
                )
                val answer = """{"ok":true}""".toByteArray()
                exchange.sendResponseHeaders(status, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "Orknux auto-${System.nanoTime()}")).id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun call(name: String, args: Map<String, Any?> = emptyMap(), with: OrknuxScope = scope): JsonNode =
        mapper.readTree(surface.run(with, name, mapper.writeValueAsString(args)))

    private fun hook(path: String = "/hook", body: String = """{"rule":"{{rule.name}}","title":"{{issue.title}}","by":"{{event.by}}"}""") =
        mapOf("kind" to "send_http", "method" to "POST", "url" to "$base$path", "body" to body)

    private fun rule(name: String, trigger: String, vararg actions: Map<String, Any?>, extra: Map<String, Any?> = emptyMap()): JsonNode =
        call("orknux_create_automation", mapOf("project" to "ORK", "name" to name, "trigger" to trigger, "actions" to actions.toList()) + extra)

    private fun open(title: String, labels: String? = null): Int =
        call("orknux_open_issue", mapOf("title" to title, "labels" to labels).filterValues { it != null }).path("issue").asInt()

    private fun received(path: String) = received.filter { it.path == path }

    private fun historyOf(name: String): List<JsonNode> =
        call("orknux_automation_history", mapOf("project" to "ORK", "rule" to name)).path("firings").values().toList()

    /** A published workflow whose one node is a trigger, which is all a run needs to start and finish. */
    private fun workflow(name: String): Long {
        val id = graphQlTester.document("""mutation { createWorkflow(input: { workspaceId: $workspaceId, name: "$name" }) { workflowId } }""")
            .execute().path("createWorkflow.workflowId").entity(Long::class.java).get()
        val trigger = graphQlTester.document(
            """mutation { createTrigger(input: { workspaceId: $workspaceId, name: "tick $name", type: SCHEDULED, cron: "0 0 1 1 *", timezone: "UTC" }) { id } }""",
        ).execute().path("createTrigger.id").entity(Long::class.java).get()
        graphQlTester.document(
            """mutation { saveWorkflowGraph(workspaceId: $workspaceId, workflowId: $id, input: {
                 nodes: [{ key: "start", kind: TRIGGER, name: "Start", triggerId: $trigger, x: 0, y: 0 }], edges: [] }) { nodes { key } } }""",
        ).execute().errors().verify()
        graphQlTester.document("""mutation { publishWorkflow(workspaceId: $workspaceId, workflowId: $id) { status } }""").execute().errors().verify()
        return id
    }

    @Test
    fun `each trigger fires on its event and not on the others`() {
        rule("on created", "issue_created", hook("/created"))
        rule("to closed", "status_changed", hook("/closed"), extra = mapOf("to" to "CLOSED"))
        rule("from open", "status_changed", hook("/fromopen"), extra = mapOf("from" to "OPEN"))
        rule("any change", "status_changed", hook("/any"))
        rule("person comments", "comment_added", hook("/person"), extra = mapOf("by" to "person"))
        rule("agent comments", "comment_added", hook("/agent"), extra = mapOf("by" to "agent"))
        rule("anyone comments", "comment_added", hook("/anyone"))

        val number = open("A fresh issue")
        assertThat(received.map { it.path }).containsExactly("/created")
        received.clear()

        call("orknux_set_issue_status", mapOf("issue" to number, "status" to "IN_PROGRESS"))
        assertThat(received.map { it.path }).containsExactlyInAnyOrder("/fromopen", "/any")
        received.clear()

        call("orknux_set_issue_status", mapOf("issue" to number, "status" to "CLOSED"))
        assertThat(received.map { it.path }).containsExactlyInAnyOrder("/closed", "/any")
        received.clear()

        // Setting the status it already has is not a change.
        call("orknux_set_issue_status", mapOf("issue" to number, "status" to "CLOSED"))
        assertThat(received).isEmpty()

        // A person comments.
        call("orknux_comment_on_issue", mapOf("issue" to number, "content" to "Looks fine"))
        assertThat(received.map { it.path }).containsExactlyInAnyOrder("/person", "/anyone")
        received.clear()

        // An agent comments.
        val agent = graphQlTester.document("""mutation { createAgent(input: { workspaceId: $workspaceId, name: "triage-bot", type: LLM }) { id } }""")
            .execute().path("createAgent.id").entity(Long::class.java).get()
        assertThat(agent).isPositive()
        events.commented(issues.findByWorkspaceIdAndNumber(workspaceId, number)!!, "Checked", "triage-bot")
        assertThat(received.map { it.path }).containsExactlyInAnyOrder("/agent", "/anyone")
    }

    @Test
    fun `conditions filter, and the query and the builder's groups say the same thing`() {
        rule("only releases", "issue_created", hook("/release"), extra = mapOf("conditions" to "labels = release AND (title ~ ship OR labels = p1)"))

        open("Ship it", "release")
        open("Ship it too", "docs")
        open("Fix it", "release")
        assertThat(received.map { mapper.readTree(it.body).path("title").asString() }).containsExactly("Ship it")

        val listed = call("orknux_project_automations", mapOf("project" to "ORK")).path("automations").single()
        assertThat(listed.path("conditions").asString()).isEqualTo("labels = release AND (title ~ ship OR labels = p1)")
        val groups = listed.path("conditionGroups")
        assertThat(groups.path("mode").asString()).isEqualTo("all")
        assertThat(groups.path("groups").single().path("mode").asString()).isEqualTo("any")

        // A query that names nothing here is refused when it is saved, not on the first firing.
        assertThat(call("orknux_update_automation", mapOf("project" to "ORK", "rule" to "only releases", "conditions" to "status = Nonesuch")).path("error").asString())
            .contains("no status")
        assertThat(call("orknux_update_automation", mapOf("project" to "ORK", "rule" to "only releases", "conditions" to "labels = ")).path("error").asString()).isNotBlank()

        // And one the builder cannot show is kept as text, with no groups.
        call("orknux_update_automation", mapOf("project" to "ORK", "rule" to "only releases", "conditions" to "NOT labels = docs"))
        assertThat(call("orknux_project_automations", mapOf("project" to "ORK")).path("automations").single().path("conditionGroups").isNull).isTrue()
    }

    @Test
    fun `who acted is a condition`() {
        rule("only alice", "issue_created", hook("/alice"), extra = mapOf("conditions" to "actor = alice"))
        rule("not alice", "issue_created", hook("/notalice"), extra = mapOf("conditions" to "actor != alice AND actor != agent"))
        open("By alice")
        assertThat(received.map { it.path }).containsExactly("/alice")
    }

    @Test
    fun `run workflow starts a run with the issue and the event as its input`() {
        val id = workflow("Release notes")
        rule(
            "run it", "status_changed",
            mapOf("kind" to "run_workflow", "workflow" to "Release notes", "input_mapping" to mapOf("headline" to "Done: {{issue.title}}")),
            extra = mapOf("to" to "CLOSED"),
        )
        val number = open("Ship the thing", "release")
        assertThat(executions.findAll().filter { it.workspaceId == workspaceId }).isEmpty()

        call("orknux_set_issue_status", mapOf("issue" to number, "status" to "CLOSED"))
        val run = executions.findAll().single { it.workspaceId == workspaceId }
        assertThat(run.workflowId).isEqualTo(id)
        val input = mapper.readTree(run.input)
        assertThat(input.path("issue").path("number").asInt()).isEqualTo(number)
        assertThat(input.path("issue").path("title").asString()).isEqualTo("Ship the thing")
        assertThat(input.path("issue").path("status").asString()).isEqualTo("CLOSED")
        assertThat(input.path("issue").path("labels").values().map { it.asString() }).containsExactly("release")
        assertThat(input.path("issue").path("url").asString()).endsWith("/workspace/$workspaceId/issues/$number")
        assertThat(input.path("event").path("kind").asString()).isEqualTo("status_changed")
        assertThat(input.path("event").path("from").asString()).isEqualTo("OPEN")
        assertThat(input.path("event").path("to").asString()).isEqualTo("CLOSED")
        assertThat(input.path("event").path("by").asString()).isEqualTo("alice")
        assertThat(input.path("headline").asString()).isEqualTo("Done: Ship the thing")

        // The firing links to the run; the run's own audit line says what started it.
        val firing = historyOf("run it").single()
        assertThat(firing.path("outcome").asString()).isEqualTo("ok")
        assertThat(firing.path("executionId").asLong()).isEqualTo(run.id)
        assertThat(audit.findAll().map { it.message }).anyMatch { it.startsWith("Workflow Release notes run started by automation:run it") }
    }

    /** One of the workspace's actions: an HTTP request, which takes a url and a body, in the workspace [of]. */
    private fun action(name: String, of: Long = workspaceId, path: String = "/action"): Long = graphQlTester.document(
        """mutation { createAction(input: { workspaceId: $of, name: "$name", type: EXECUTE, subtype: HTTP_REQUEST, method: "POST",
             url: "$base$path" }) { id inputParams { name } } }""",
    ).execute().path("createAction.id").entity(Long::class.java).get()

    /** alice, #37: "then... choose action from list". The runner is the workflow's own, so what it sends is what a node sends. */
    @Test
    fun `run action runs a workspace action by itself, with the rule's words in its parameters`() {
        val id = action("Tell the team")
        val made = rule("tell", "issue_created", mapOf("kind" to "run_action", "action" to "Tell the team", "input_mapping" to mapOf("body" to "New: {{issue.title}}")))
        assertThat(made.has("error")).describedAs(made.toString()).isFalse()

        // A title that looks like a placeholder is a title: filled in once, and handed over as it is.
        open("Ship {{event.by}} \"today\"")

        assertThat(received("/action").map { it.body }).containsExactly("New: Ship {{event.by}} \"today\"")
        val firing = historyOf("tell").single()
        assertThat(firing.path("outcome").asString()).describedAs(firing.toString()).isEqualTo("ok")
        assertThat(firing.path("detail").asString()).contains("Ran Tell the team")
        assertThat(rules.findAll().single { it.name == "tell" }.actions.single().actionId).isEqualTo(id)
    }

    @Test
    fun `run action refuses what a rule cannot run, and never reaches another workspace's action`() {
        fun refused(action: Map<String, Any?>) = rule("no-${System.nanoTime()}", "issue_created", action).path("error").asString("")
        action("Tell the team")
        assertThat(refused(mapOf("kind" to "run_action"))).contains("which action?")
        assertThat(refused(mapOf("kind" to "run_action", "action" to "Nobody"))).contains("no action called Nobody")
        assertThat(refused(mapOf("kind" to "run_action", "action" to "Tell the team", "input_mapping" to mapOf("subject" to "x")))).contains("takes no \"subject\"").contains("url, body")
        graphQlTester.document("""mutation { createAction(input: { workspaceId: $workspaceId, name: "Hold on", type: WAIT, subtype: TIME, durationSeconds: 5 }) { id } }""").execute().errors().verify()
        assertThat(refused(mapOf("kind" to "run_action", "action" to "Hold on"))).contains("waits")

        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "Elsewhere-${System.nanoTime()}")).id)
        val theirs = action("Theirs", of = elsewhere, path = "/theirs")
        assertThat(refused(mapOf("kind" to "run_action", "action" to theirs.toString()))).contains("no action called")

        // And one that reached the rule some other way - its row changed under it - is still not run.
        rule("moved", "issue_created", mapOf("kind" to "run_action", "action" to "Tell the team"))
        rules.findAll().single { it.name == "moved" }.let { it.actions.single().actionId = theirs; rules.save(it) }
        open("Anything")
        assertThat(received("/theirs")).isEmpty()
        assertThat(historyOf("moved").single().path("detail").asString()).contains("not in this workspace any more")
    }

    @Test
    fun `a workflow that is switched off is a failed firing, not a lost event`() {
        workflow("Quiet")
        rule("run quiet", "issue_created", mapOf("kind" to "run_workflow", "workflow" to "Quiet"))
        val assignment = graphQlTester.document("""query { workspaceWorkflows(workspaceId: $workspaceId, page: 0, size: 50) { content { id workflowId } } }""")
            .execute().path("workspaceWorkflows.content[0].id").entity(Long::class.java).get()
        graphQlTester.document("""mutation { setWorkflowEnabled(id: $assignment, enabled: false) { id } }""").execute().errors().verify()
        open("Nothing runs")
        val firing = historyOf("run quiet").single()
        assertThat(firing.path("outcome").asString()).isEqualTo("failed")
        assertThat(firing.path("detail").asString()).contains("switched off")
        assertThat(executions.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
    }

    @Test
    fun `an HTTP action sends the templated body through a connection, and the credential is the connection's`() {
        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Release webhook", type: HTTP, url: "$base/api", authType: BEARER_TOKEN, secret: "s3cr3t-token" }) { id } }""",
        ).execute().errors().verify()
        rule(
            "notify", "comment_added",
            mapOf(
                "kind" to "send_http", "connection" to "Release webhook", "method" to "POST", "path" to "/hooks/release",
                "headers" to mapOf("x-event" to "{{event.kind}}"),
                "body" to """{"text": "{{issue.title}}: {{event.comment}}"}""",
            ),
        )
        val number = open("Say \"hello\"")
        call("orknux_comment_on_issue", mapOf("issue" to number, "content" to "line one\nline \"two\""))

        val sent = received.single()
        assertThat(sent.method).isEqualTo("POST")
        assertThat(sent.path).isEqualTo("/api/hooks/release")
        assertThat(sent.authorization).isEqualTo("Bearer s3cr3t-token")
        // Placeholders go into a JSON body escaped, so a quote cannot break it or add a field.
        assertThat(mapper.readTree(sent.body).path("text").asString()).isEqualTo("Say \"hello\": line one\nline \"two\"")

        val firing = historyOf("notify").single()
        assertThat(firing.path("outcome").asString()).isEqualTo("ok")
        assertThat(firing.path("httpStatus").asInt()).isEqualTo(200)
        // Nowhere the rule or its history is read does the credential appear.
        val everything = call("orknux_project_automations", mapOf("project" to "ORK")).toString() + historyOf("notify") +
            audit.findAll().joinToString { it.message }
        assertThat(everything).doesNotContain("s3cr3t-token")
    }

    @Test
    fun `a credential cannot be typed into a rule`() {
        assertThat(rule("typed", "issue_created", mapOf("kind" to "send_http", "url" to "$base/x", "headers" to mapOf("Authorization" to "Bearer abc"))).path("error").asString())
            .contains("credential").contains("connection")
        assertThat(rule("no way", "issue_created", mapOf("kind" to "send_http", "method" to "POST")).path("error").asString()).contains("connection")
        assertThat(rule("bad template", "issue_created", hook("/x", "{{issue.nonesuch}}")).path("error").asString()).contains("names nothing")
        assertThat(rule("no action", "issue_created").path("error").asString()).contains("at least one action")
        assertThat(rule("no such trigger", "issue_deleted", hook()).path("error").asString()).contains("no trigger")
        assertThat(rules.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
    }

    @Test
    fun `a failing request is a failed firing the history shows`() {
        status = 502
        rule("flaky", "issue_created", hook("/flaky"))
        open("Anything")
        val firing = historyOf("flaky").single()
        assertThat(firing.path("outcome").asString()).isEqualTo("failed")
        assertThat(firing.path("httpStatus").asInt()).isEqualTo(502)
        assertThat(firing.path("detail").asString()).contains("HTTP 502")
        // What the person did went through all the same.
        assertThat(issues.findAll().filter { it.workspaceId == workspaceId }).hasSize(1)
    }

    @Test
    fun `a change made by a rule's own run does not fire that rule again, and a chain is capped`() {
        rule("closing", "status_changed", hook("/closing"))
        rule("also", "status_changed", hook("/also"))
        val number = open("Looping")
        val id = rules.findAll().single { it.workspaceId == workspaceId && it.name == "closing" }.id!!

        // The status is changed from inside "closing"'s own run: it does not hear of it, the other rule does.
        AutomationOrigin.within(listOf(id)) { call("orknux_set_issue_status", mapOf("issue" to number, "status" to "IN_PROGRESS")) }
        assertThat(received.map { it.path }).containsExactly("/also")
        val skipped = historyOf("closing").single()
        assertThat(skipped.path("outcome").asString()).isEqualTo("skipped")
        assertThat(skipped.path("detail").asString()).contains("does not fire again")
        received.clear()

        // However many rules are chained, only so many fire one after another.
        AutomationOrigin.within(listOf(-1, -2, -3)) { call("orknux_set_issue_status", mapOf("issue" to number, "status" to "REVIEW")) }
        assertThat(received).isEmpty()
        assertThat(historyOf("also").first().path("detail").asString()).contains("one after another")
    }

    @Test
    fun `one rule fires only so often for one issue in a minute`() {
        rule("chatty", "comment_added", hook("/chatty"))
        val number = open("Busy")
        repeat(12) { call("orknux_comment_on_issue", mapOf("issue" to number, "content" to "again $it")) }
        assertThat(received).hasSize(10)
        assertThat(historyOf("chatty").first().path("outcome").asString()).isEqualTo("skipped")
    }

    @Test
    fun `a disabled rule fires on nothing, and enabling it again is audited`() {
        rule("sleepy", "issue_created", hook("/sleepy"))
        call("orknux_set_automation_enabled", mapOf("project" to "ORK", "rule" to "sleepy", "enabled" to false))
        open("One")
        assertThat(received).isEmpty()
        call("orknux_set_automation_enabled", mapOf("project" to "ORK", "rule" to "sleepy", "enabled" to true))
        open("Two")
        assertThat(received).hasSize(1)
        assertThat(audit.findAll().map { it.message }).contains(
            "Automation sleepy added to project ORK", "Automation sleepy disabled in project ORK", "Automation sleepy enabled in project ORK",
        )
    }

    @Test
    fun `a dry run says what would be sent and sends nothing`() {
        graphQlTester.document(
            """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "Hooks", type: HTTP, url: "$base", authType: BEARER_TOKEN, secret: "dry-secret" }) { id } }""",
        ).execute().errors().verify()
        rule(
            "dry", "status_changed",
            mapOf("kind" to "send_http", "connection" to "Hooks", "method" to "POST", "path" to "/done", "body" to """{"t":"{{issue.title}}"}"""),
            extra = mapOf("to" to "CLOSED", "conditions" to "labels = release"),
        )
        val yes = open("Releasing", "release")
        val no = open("Docs only", "docs")

        val tested = call("orknux_test_automation", mapOf("project" to "ORK", "rule" to "dry", "issue" to yes))
        assertThat(tested.path("triggerMatched").asBoolean()).isTrue()
        assertThat(tested.path("conditionsHeld").asBoolean()).isTrue()
        assertThat(tested.path("wouldFire").asBoolean()).isTrue()
        val action = tested.path("actions").single()
        assertThat(action.path("url").asString()).isEqualTo("$base/done")
        assertThat(action.path("body").asString()).isEqualTo("""{"t":"Releasing"}""")
        assertThat(action.path("connectionHeaders").values().map { it.asString() }).containsExactly("Authorization")
        assertThat(tested.toString()).doesNotContain("dry-secret")

        val refused = call("orknux_test_automation", mapOf("project" to "ORK", "rule" to "dry", "issue" to no))
        assertThat(refused.path("conditionsHeld").asBoolean()).isFalse()
        assertThat(refused.path("wouldFire").asBoolean()).isFalse()

        assertThat(received).isEmpty()
        assertThat(historyOf("dry")).isEmpty()
        assertThat(call("orknux_test_automation", mapOf("project" to "ORK", "rule" to "dry", "issue" to 999)).path("error").asString()).contains("no issue #999")
    }

    @Test
    fun `rules are changed, renamed, listed with their last firing, and deleted`() {
        rule("first", "issue_created", hook("/first"))
        open("Fires it")
        call("orknux_update_automation", mapOf("project" to "ORK", "rule" to "first", "new_name" to "renamed", "trigger" to "status_changed", "to" to "CLOSED", "actions" to listOf(hook("/second"))))
        val listed = call("orknux_project_automations", mapOf("project" to "ORK")).path("automations").single()
        assertThat(listed.path("name").asString()).isEqualTo("renamed")
        assertThat(listed.path("trigger").path("kind").asString()).isEqualTo("status_changed")
        assertThat(listed.path("trigger").path("to").asString()).isEqualTo("CLOSED")
        assertThat(listed.path("actions").single().path("url").asString()).endsWith("/second")
        assertThat(rule("renamed", "issue_created", hook()).path("error").asString()).contains("already has an automation")

        assertThat(call("orknux_delete_automation", mapOf("project" to "ORK", "rule" to "renamed")).path("deleted").asString()).isEqualTo("renamed")
        assertThat(call("orknux_project_automations", mapOf("project" to "ORK")).path("automations")).isEmpty()
        assertThat(firings.findAll().filter { it.workspaceId == workspaceId }).describedAs("a rule's history goes with it").isEmpty()
        assertThat(call("orknux_automation_history", mapOf("project" to "ORK", "rule" to "renamed")).path("error").asString()).contains("no automation called renamed")
        assertThat(audit.findAll().map { it.message }).contains("Automation first renamed to renamed in project ORK", "Automation renamed removed from project ORK")
    }

    @Test
    fun `the tools offer reading to a reader and writing only where the scope may write`() {
        val reading = surface.specs(OrknuxScope(workspaceId = workspaceId)).map { it.name }
        assertThat(reading).contains("orknux_project_automations", "orknux_automation_history")
        assertThat(reading).doesNotContain(
            "orknux_create_automation", "orknux_update_automation", "orknux_set_automation_enabled", "orknux_delete_automation", "orknux_test_automation",
        )
        assertThat(surface.specs(scope).map { it.name }).contains(
            "orknux_project_automations", "orknux_create_automation", "orknux_update_automation", "orknux_set_automation_enabled",
            "orknux_delete_automation", "orknux_automation_history", "orknux_test_automation",
        )
        val read = OrknuxScope(workspaceId = workspaceId)
        assertThat(call("orknux_create_automation", mapOf("project" to "ORK", "name" to "x"), read).path("error").asString()).contains("may read")
        assertThat(call("orknux_delete_automation", mapOf("project" to "ORK", "rule" to "x"), read).path("error").asString()).contains("may read")
    }

    private fun seeded(name: String = "seeded"): Pair<Long, Long> {
        val project = projects.ensure(workspaceId, "Orknux").first()
        val made = service.create(
            project, name, true, TriggerInput("issue_created"), "",
            listOf(ActionInput(kind = "send_http", url = "$base/x", method = "POST")), "alice",
        ) { }
        return requireNotNull(project.id) to requireNotNull(made.id)
    }

    @Test
    @WithMockUser(username = "alice", roles = ["ADMINS"])
    fun `over GraphQL an administrator makes, reads, tests and removes a rule`() {
        val project = projects.ensure(workspaceId, "Orknux").first().id!!
        val id = graphQlTester.document(
            """mutation { createIssueAutomation(projectId: $project, input: {
                 name: "Over GraphQL", trigger: { kind: "comment_added", by: "person" }, conditions: "labels = release",
                 actions: [{ kind: "send_http", method: "POST", url: "$base/gql", body: "{{issue.title}}" }]
               }) { id enabled trigger { kind by } conditionGroups { mode rows { field op values } } actions { kind url } } }""",
        ).execute().errors().verify()
            .path("createIssueAutomation.trigger.by").entity(String::class.java).isEqualTo("person")
            .path("createIssueAutomation.conditionGroups.rows[0].field").entity(String::class.java).isEqualTo("labels")
            .path("createIssueAutomation.id").entity(Long::class.java).get()
        graphQlTester.document("""{ issueAutomations(projectId: $project) { name lastFiring { outcome } } }""").execute().errors().verify()
            .path("issueAutomations[0].name").entity(String::class.java).isEqualTo("Over GraphQL")
        val number = open("From the page", "release")
        graphQlTester.document("""{ testIssueAutomation(id: $id, issueNumber: $number) { triggerMatched conditionsHeld actions { summary body } } }""").execute().errors().verify()
            .path("testIssueAutomation.conditionsHeld").entity(Boolean::class.java).isEqualTo(true)
            .path("testIssueAutomation.actions[0].body").entity(String::class.java).isEqualTo("From the page")
        graphQlTester.document("""{ readIssueAutomationConditions(projectId: $project, query: "type = bug OR NOT labels = x") { note } }""").execute().errors().verify()
            .path("readIssueAutomationConditions.note").hasValue()
        graphQlTester.document("""{ writeIssueAutomationConditions(group: { mode: "any", rows: [{ field: "type", op: "=", values: ["bug"] }, { field: "labels", op: "=", values: ["p1"] }] }) }""")
            .execute().errors().verify().path("writeIssueAutomationConditions").entity(String::class.java).isEqualTo("type = bug OR labels = p1")
        graphQlTester.document("""mutation { setIssueAutomationEnabled(id: $id, enabled: false) { enabled } }""").execute().errors().verify()
            .path("setIssueAutomationEnabled.enabled").entity(Boolean::class.java).isEqualTo(false)
        graphQlTester.document("""mutation { deleteIssueAutomation(id: $id) }""").execute().errors().verify()
            .path("deleteIssueAutomation").entity(Boolean::class.java).isEqualTo(true)
        assertThat(rules.findById(id)).isEmpty
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `somebody who cannot see the workspace cannot read or change its rules`() {
        val (project, id) = seeded()
        graphQlTester.document("""{ issueAutomations(projectId: $project) { name } }""").execute().errors().satisfy { assertThat(it).isNotEmpty() }
        graphQlTester.document("""{ issueAutomation(id: $id) { name } }""").execute().path("issueAutomation").valueIsNull()
        graphQlTester.document("""mutation { setIssueAutomationEnabled(id: $id, enabled: false) { id } }""").execute().errors().satisfy { assertThat(it).isNotEmpty() }
        graphQlTester.document("""mutation { deleteIssueAutomation(id: $id) }""").execute().path("deleteIssueAutomation").entity(Boolean::class.java).isEqualTo(false)
        graphQlTester.document("""mutation { createIssueAutomation(projectId: $project, input: { name: "n" }) { id } }""").execute().errors().satisfy { assertThat(it).isNotEmpty() }
        assertThat(rules.findById(id)).isPresent
        assertThat(rules.findById(id).get().enabled).isTrue()
    }

    @Test
    fun `a reader reads the rules and their history and changes none`() {
        seeded()
        val read = OrknuxScope(workspaceId = workspaceId)
        assertThat(call("orknux_project_automations", mapOf("project" to "ORK"), read).path("automations").single().path("name").asString()).isEqualTo("seeded")
        assertThat(call("orknux_automation_history", mapOf("project" to "ORK", "rule" to "seeded"), read).path("firings")).isEmpty()
        listOf(
            "orknux_update_automation" to mapOf("project" to "ORK", "rule" to "seeded", "new_name" to "x"),
            "orknux_set_automation_enabled" to mapOf("project" to "ORK", "rule" to "seeded", "enabled" to false),
            "orknux_test_automation" to mapOf("project" to "ORK", "rule" to "seeded", "issue" to 1),
        ).forEach { (tool, args) -> assertThat(call(tool, args, read).path("error").asString()).describedAs(tool).contains("may read") }
        // The page's mutations are refused to a read-only token by the interceptor every mutation passes through.
        assertThat(rules.findAll().single { it.workspaceId == workspaceId }.enabled).isTrue()
    }

    @Test
    fun `every action a firing took is in the audit log, under the rule's name`() {
        rule("audited", "issue_created", hook("/audited"))
        val number = open("Audit me")
        val line = audit.findAll().map { it.message }.single { it.startsWith("Automation audited fired for issue #$number") }
        assertThat(line).contains("HTTP 200")
        assertThat(audit.findAll().single { it.message == line }.userId).isEqualTo("automation:audited")
    }
}
