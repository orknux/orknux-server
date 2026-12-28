package io.mszymanski.orknux.server.automation

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.AuthType
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.issue.IssueProjects
import io.mszymanski.orknux.server.mcp.OrknuxScope
import io.mszymanski.orknux.server.mcp.OrknuxTools
import io.mszymanski.orknux.server.plugin.PluginRepository
import io.mszymanski.orknux.server.plugin.PluginUploadAPI
import io.mszymanski.orknux.server.variable.VariableCatalog
import io.mszymanski.orknux.server.variable.VariableCatalogRepository
import io.mszymanski.orknux.server.variable.VariableKind
import io.mszymanski.orknux.server.variable.WorkspaceVariable
import io.mszymanski.orknux.server.variable.WorkspaceVariableRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.mock.web.MockMultipartFile
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Project automation running plugin actions directly in "then", with workspace object
 * references (connections and variables/secrets) in plugin_settings (#93).
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class AutomationPluginActionTest(
    @Autowired val surface: OrknuxTools,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val upload: PluginUploadAPI,
    @Autowired val plugins: PluginRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val projects: IssueProjects,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private class Received(val body: String, val auth: String?)

    private val received = CopyOnWriteArrayList<Received>()
    private lateinit var server: HttpServer
    private var workspaceId = 0L
    private var otherWorkspaceId = 0L
    private var projectId = 0L
    private lateinit var scope: OrknuxScope
    private val base get() = "http://localhost:${server.address.port}"

    private val pluginSource = """
        export default class NotifierPlugin extends OrknuxPlugin {
          id() { return 'notifier93'; }
          apiVersion() { return 1; }
          capabilities() {
            return ['NETWORK_REQUEST'];
          }
          connectionTypes() {
            return [{ name: 'webhook', label: 'Notifier Endpoint', auth: ['bearer_token', 'none'] }];
          }
          parameters() {
            return [
              { name: 'endpoint', type: 'connection', connectionType: 'webhook', required: true },
              { name: 'prefix', type: 'string', required: false, secret: true }
            ];
          }
          actions() {
            return [
              {
                name: 'notify',
                label: 'Send notification',
                description: 'Posts a formatted notification to the configured endpoint.',
                parameters: [
                  { name: 'title', type: 'string', required: true },
                  { name: 'priority', type: 'number', required: false },
                  { name: 'urgent', type: 'boolean', required: false },
                  { name: 'tags', type: 'array', required: false }
                ],
                outputs: [
                  { name: 'sent', type: 'boolean' }
                ],
                run: (input, context) => {
                  const ep = context.settings.endpoint;
                  const prefix = context.settings.prefix || '';
                  const headers = Object.assign({ 'content-type': 'application/json' }, ep.headers || {});
                  const res = orknux.http.request({
                    url: ep.url + '/notify',
                    method: 'POST',
                    headers,
                    body: JSON.stringify({
                      title: prefix + input.title,
                      priority: input.priority,
                      urgent: input.urgent,
                      tags: input.tags,
                      workspaceId: context.workspaceId,
                    }),
                  });
                  if (res.status >= 400) throw new Error('HTTP ' + res.status);
                  return { sent: true };
                }
              },
              {
                name: 'explode',
                label: 'Explode with secrets',
                description: 'Throws an error containing resolved secrets to verify redaction.',
                parameters: [
                  { name: 'title', type: 'string', required: true }
                ],
                outputs: [],
                run: (input, context) => {
                  throw new Error('boom ' + context.settings.endpoint.secret + ' ' + context.settings.prefix);
                }
              }
            ];
          }
        }
    """.trimIndent()

    @BeforeEach
    fun seed() {
        received.clear()
        server = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            createContext("/") { exchange ->
                received += Received(
                    exchange.requestBody.readAllBytes().toString(Charsets.UTF_8),
                    exchange.requestHeaders.getFirst("Authorization"),
                )
                val answer = """{"ok":true}""".toByteArray()
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }
        plugins.findByKey("notifier93")?.let { plugins.delete(it) }
        val file = MockMultipartFile("file", "notifier93.js", "application/javascript", pluginSource.toByteArray())
        upload.upload(file, null, "NETWORK_REQUEST")

        workspaceId = requireNotNull(workspaces.save(Workspace(name = "AutoPlugin93-${System.nanoTime()}")).id)
        otherWorkspaceId = requireNotNull(workspaces.save(Workspace(name = "Other93-${System.nanoTime()}")).id)
        projects.ensure(workspaceId, "AutoPlugin93")
        projectId = requireNotNull(projects.match(workspaceId, "AUT").id)
        scope = OrknuxScope(workspaceId = workspaceId, mayWrite = true)
    }

    @AfterEach
    fun stop() {
        server.stop(0)
        plugins.findByKey("notifier93")?.let { plugins.delete(it) }
    }

    private fun call(name: String, args: Map<String, Any?> = emptyMap()): JsonNode =
        mapper.readTree(surface.run(scope, name, mapper.writeValueAsString(args)))

    private fun makeConnection(wsId: Long, name: String, token: String): Long =
        requireNotNull(
            connections.save(
                WorkspaceConnection(
                    workspaceId = wsId,
                    name = name,
                    type = ConnectionType.HTTP,
                    pluginType = "notifier93/webhook",
                    url = base,
                    authType = AuthType.BEARER_TOKEN,
                    secret = token,
                ),
            ).id,
        )

    private fun makeSecretVariable(wsId: Long, key: String, value: String): Long {
        val catalog = catalogs.save(VariableCatalog(workspaceId = wsId, name = "Secrets-${System.nanoTime()}"))
        return requireNotNull(
            variables.save(
                WorkspaceVariable(
                    workspaceId = wsId,
                    catalogId = requireNotNull(catalog.id),
                    name = key,
                    value = value,
                    kind = VariableKind.SECRET,
                ),
            ).id,
        )
    }

    @Test
    fun `plugin action fires with placeholders, typed params, and workspace object overrides without leaking secrets in dry run`() {
        val connId = makeConnection(workspaceId, "Prod Hook", "super-secret-token-93")
        val varId = makeSecretVariable(workspaceId, "ALERT_PREFIX", "[SECRET-PREFIX] ")

        val pluginSettingsJson = """{"endpoint":{"connectionId":$connId},"prefix":{"variableId":$varId}}"""
        val inputMappingJson = """{"title":"{{issue.title}}","priority":"2","urgent":"true","tags":"[\"ops\",\"{{event.kind}}\"]"}"""

        val createdId = graphQlTester.document(
            """
            mutation(${'$'}projectId: ID!, ${'$'}input: IssueAutomationInput!) {
              createIssueAutomation(projectId: ${'$'}projectId, input: ${'$'}input) {
                id
                actions {
                  kind
                  pluginKey
                  pluginName
                  pluginAction
                  pluginActionLabel
                  pluginSettings
                  inputMapping
                }
              }
            }
            """.trimIndent(),
        )
            .variable("projectId", projectId)
            .variable(
                "input",
                mapOf(
                    "name" to "Notify via plugin",
                    "trigger" to mapOf("kind" to "issue_created"),
                    "actions" to listOf(
                        mapOf(
                            "kind" to "plugin_action",
                            "pluginKey" to "notifier93",
                            "pluginAction" to "notify",
                            "inputMapping" to inputMappingJson,
                            "pluginSettings" to pluginSettingsJson,
                        ),
                    ),
                ),
            )
            .execute()
            .path("createIssueAutomation.actions[0].kind").entity(String::class.java).isEqualTo("plugin_action")
            .path("createIssueAutomation.actions[0].pluginKey").entity(String::class.java).isEqualTo("notifier93")
            .path("createIssueAutomation.actions[0].pluginAction").entity(String::class.java).isEqualTo("notify")
            .path("createIssueAutomation.actions[0].pluginActionLabel").entity(String::class.java).isEqualTo("Send notification")
            .path("createIssueAutomation.id").entity(Long::class.java).get()

        val issueNum = call("orknux_open_issue", mapOf("title" to "Disk full on prod")).path("issue").asInt()

        assertThat(received).hasSize(1)
        val got = received.single()
        assertThat(got.auth).isEqualTo("Bearer super-secret-token-93")
        val payload = mapper.readTree(got.body)
        assertThat(payload.path("title").asString()).isEqualTo("[SECRET-PREFIX] Disk full on prod")
        assertThat(payload.path("priority").asInt()).isEqualTo(2)
        assertThat(payload.path("urgent").asBoolean()).isTrue()
        assertThat(payload.path("tags").values().map { it.asString() }).containsExactly("ops", "issue_created")

        // Dry run must succeed and must never leak either the connection token or secret variable value.
        val dryRun = call("orknux_test_automation", mapOf("project" to "AUT", "rule" to createdId.toString(), "issue" to issueNum))
        assertThat(dryRun.path("wouldFire").asBoolean()).isTrue()
        val dryRunText = mapper.writeValueAsString(dryRun)
        assertThat(dryRunText).doesNotContain("super-secret-token-93")
        assertThat(dryRunText).doesNotContain("[SECRET-PREFIX]")
        assertThat(dryRun.path("actions")[0].path("pluginActionLabel").asString()).isEqualTo("Send notification")
    }

    @Test
    fun `refuses cross-workspace objects and missing required action parameters`() {
        val foreignConn = makeConnection(otherWorkspaceId, "Foreign Hook", "foreign-secret")
        val foreignVar = makeSecretVariable(otherWorkspaceId, "FOREIGN_VAR", "nope")
        val ownConn = makeConnection(workspaceId, "Own Hook", "own-secret")

        val badConn = call(
            "orknux_create_automation",
            mapOf(
                "project" to "AUT",
                "name" to "Foreign conn",
                "trigger" to "issue_created",
                "actions" to listOf(
                    mapOf(
                        "kind" to "plugin_action",
                        "plugin_key" to "notifier93",
                        "plugin_action" to "notify",
                        "input_mapping" to mapOf("title" to "{{issue.title}}"),
                        "plugin_settings" to mapOf("endpoint" to mapOf("connectionId" to foreignConn)),
                    ),
                ),
            ),
        )
        assertThat(badConn.path("error").asString()).contains("not available in this workspace")

        val badVar = call(
            "orknux_create_automation",
            mapOf(
                "project" to "AUT",
                "name" to "Foreign var",
                "trigger" to "issue_created",
                "actions" to listOf(
                    mapOf(
                        "kind" to "plugin_action",
                        "plugin_key" to "notifier93",
                        "plugin_action" to "notify",
                        "input_mapping" to mapOf("title" to "{{issue.title}}"),
                        "plugin_settings" to mapOf(
                            "endpoint" to mapOf("connectionId" to ownConn),
                            "prefix" to mapOf("variableId" to foreignVar),
                        ),
                    ),
                ),
            ),
        )
        assertThat(badVar.path("error").asString()).contains("not available in this workspace")

        val missingRequired = call(
            "orknux_create_automation",
            mapOf(
                "project" to "AUT",
                "name" to "Missing title",
                "trigger" to "issue_created",
                "actions" to listOf(
                    mapOf(
                        "kind" to "plugin_action",
                        "plugin_key" to "notifier93",
                        "plugin_action" to "notify",
                        "input_mapping" to emptyMap<String, String>(),
                    ),
                ),
            ),
        )
        assertThat(missingRequired.path("error").asString()).contains("requires \"title\"")
    }

    @Test
    fun `failed plugin action does not persist resolved secrets into firing history or audit`() {
        val connSecret = "conn-sentinel-secret-93"
        val varSecret = "var-sentinel-secret-93"
        val connId = makeConnection(workspaceId, "Explode Hook", connSecret)
        val varId = makeSecretVariable(workspaceId, "EXPLODE_SECRET", varSecret)

        val created = call(
            "orknux_create_automation",
            mapOf(
                "project" to "AUT",
                "name" to "Exploding plugin",
                "trigger" to "issue_created",
                "actions" to listOf(
                    mapOf(
                        "kind" to "plugin_action",
                        "plugin_key" to "notifier93",
                        "plugin_action" to "explode",
                        "input_mapping" to mapOf("title" to "{{issue.title}}"),
                        "plugin_settings" to mapOf(
                            "endpoint" to mapOf("connectionId" to connId),
                            "prefix" to mapOf("variableId" to varId),
                        ),
                    ),
                ),
            ),
        )
        assertThat(created.path("id").asLong()).isGreaterThan(0)

        call("orknux_open_issue", mapOf("title" to "Trigger failure"))

        val history = call("orknux_automation_history", mapOf("project" to "AUT", "rule" to "Exploding plugin"))
        val firings = history.path("firings").values().toList()
        assertThat(firings).hasSize(1)
        assertThat(firings.single().path("outcome").asString()).isEqualTo("failed")
        val historyJson = mapper.writeValueAsString(history)
        assertThat(historyJson).doesNotContain(connSecret)
        assertThat(historyJson).doesNotContain(varSecret)

        val auditLines = audit.findAll().filter { it.workspaceId == workspaceId }.joinToString("\n") { it.message }
        assertThat(auditLines).doesNotContain(connSecret)
        assertThat(auditLines).doesNotContain(varSecret)
    }
}
