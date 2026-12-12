package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper

/**
 * orknux_create_connection: an agent adds a connection the way the
 * Integrations page does - credential stored encrypted, the change audited
 * under the agent's name - and no agent holds the tool until its owner turns
 * it on.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class OrknuxCreateConnectionTest(
    @Autowired val tools: OrknuxTools,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private fun workspace() = requireNotNull(workspaces.save(Workspace(name = "connect-${System.nanoTime()}")).id)

    private fun call(workspaceId: Long, arguments: Map<String, Any?>, write: Boolean = true) = mapper.readTree(
        tools.run(OrknuxScope(workspaceId = workspaceId, mayWrite = write, actor = "Builder"), OrknuxTools.CREATE_CONNECTION, mapper.writeValueAsString(arguments)),
    )

    @Test
    fun `an agent adds a connection as the page does, its credential stored and the change audited`() {
        val workspaceId = workspace()
        val said = call(
            workspaceId,
            mapOf("name" to "Status API", "type" to "http", "url" to "https://status.invalid", "authType" to "BEARER_TOKEN", "secret" to "tok-123"),
        )
        assertThat(said.path("created").asString()).isEqualTo("Status API")
        val held = requireNotNull(connections.findByIdOrNull(said.path("id").asLong()))
        assertThat(held.workspaceId).isEqualTo(workspaceId)
        assertThat(held.url).isEqualTo("https://status.invalid")
        assertThat(held.secret).isEqualTo("tok-123")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message })
            .anyMatch { "Connection Status API added" in it }
    }

    @Test
    fun `a kind there is not, or a caller that may only read, is refused in words`() {
        val workspaceId = workspace()
        assertThat(call(workspaceId, mapOf("name" to "X", "type" to "telepathy")).path("error").asString())
            .contains("no connection type called telepathy")
        assertThat(call(workspaceId, mapOf("name" to "X", "type" to "HTTP"), write = false).has("error")).isTrue()
        assertThat(connections.findAll().filter { it.workspaceId == workspaceId }).isEmpty()
    }

    @Test
    fun `a new agent starts with it hidden, for its owner to turn on`() {
        val workspaceId = workspace()
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "Wirer", type: LLM, orknuxAccess: true }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        assertThat(requireNotNull(agents.findByIdOrNull(id)).hiddenTools).contains(OrknuxTools.CREATE_CONNECTION)
    }
}
