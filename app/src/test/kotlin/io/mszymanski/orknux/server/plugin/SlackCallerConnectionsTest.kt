package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper

/**
 * Which Slack a plugin's call may reach through the door: during an agent's
 * call, only what the agent was granted (and the plugin's own), whether the
 * plugin names it by id or by name; outside one, any of the workspace's.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class SlackCallerConnectionsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val host: SlackPluginHost,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private var granted = 0L
    private var other = 0L

    private fun slack(name: String): Long = graphQlTester.document(
        """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "$name", type: SLACK }) { id } }""",
    ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()

    @BeforeEach
    fun setUp() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "slack-grants-${System.nanoTime()}")).id)
        granted = slack("Team Slack")
        other = slack("Private Slack")
    }

    private fun resolve(said: String): Long? = host.connectionOf(mapper.readTree(said), workspaceId)

    @Test
    fun `outside an agent's call every Slack of the workspace is reachable, by id or name`() {
        assertThat(resolve("\"Private Slack\"")).isEqualTo(other)
        assertThat(resolve("$other")).isEqualTo(other)
    }

    @Test
    fun `an agent's call reaches what it was granted, and nothing else by either name or id`() {
        CallerConnections.within(setOf(granted)) {
            assertThat(resolve("\"Team Slack\"")).isEqualTo(granted)
            assertThat(resolve("\"team slack\"")).isEqualTo(granted)
            assertThat(resolve("$granted")).isEqualTo(granted)
            assertThat(resolve("""{"id": $granted, "type": "SLACK"}""")).isEqualTo(granted)

            assertThat(resolve("\"Private Slack\"")).isNull()
            assertThat(resolve("\"$other\"")).isNull()
            assertThat(resolve("$other")).isNull()
            assertThat(resolve("""{"id": $other, "type": "SLACK"}""")).isNull()
        }
        // And the scope ends with the call.
        assertThat(resolve("\"Private Slack\"")).isEqualTo(other)
    }
}
