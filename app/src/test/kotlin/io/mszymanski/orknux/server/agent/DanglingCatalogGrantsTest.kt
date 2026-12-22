package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.memory.MemoryCatalog
import io.mszymanski.orknux.server.memory.MemoryCatalogRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * A catalog grant naming nothing in the agent's workspace is taken away, and a
 * renamed memory catalog takes its grants with it so none is left behind.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class DanglingCatalogGrantsTest(
    @Autowired val sweep: DanglingCatalogGrants,
    @Autowired val agents: AgentRepository,
    @Autowired val catalogs: MemoryCatalogRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
) {

    private fun workspace(): Long = requireNotNull(workspaces.save(Workspace(name = "grants-${System.nanoTime()}")).id)

    @Test
    fun `a grant of a catalog that is not in the workspace is taken away, and one that is stays`() {
        val id = workspace()
        catalogs.save(MemoryCatalog(workspaceId = id, name = "NFP"))
        val agent = agents.save(
            Agent(workspaceId = id, name = "Desk", type = AgentType.LLM).also {
                it.memoryCatalogs = mutableListOf("NFP", "OKO")
                it.variableCatalogs = mutableListOf("Elsewhere")
            },
        )

        val gone = sweep.clear(agent)

        assertThat(gone).containsExactlyInAnyOrder("memory catalog OKO", "values of Elsewhere")
        val held = requireNotNull(agents.findByIdOrNull(requireNotNull(agent.id)))
        assertThat(held.memoryCatalogs).containsExactly("NFP")
        assertThat(held.variableCatalogs).isEmpty()
    }

    @Test
    fun `renaming a memory catalog renames the grant`() {
        val id = workspace()
        val catalog = catalogs.save(MemoryCatalog(workspaceId = id, name = "OKO"))
        val agent = agents.save(Agent(workspaceId = id, name = "Desk", type = AgentType.LLM).also { it.memoryCatalogs = mutableListOf("OKO") })

        graphQlTester.document("""mutation { renameMemoryCatalog(id: ${catalog.id}, name: "OKO team") { name } }""")
            .execute().path("renameMemoryCatalog.name").entity(String::class.java).isEqualTo("OKO team")

        assertThat(requireNotNull(agents.findByIdOrNull(requireNotNull(agent.id))).memoryCatalogs).containsExactly("OKO team")
    }

    private fun connection(workspaceId: Long, name: String): Long = graphQlTester.document(
        """mutation { createWorkspaceConnection(input: { workspaceId: $workspaceId, name: "$name", type: HTTP, url: "https://example.invalid" }) { id } }""",
    ).execute().path("createWorkspaceConnection.id").entity(Long::class.java).get()

    private fun held(id: Long): List<Long> = requireNotNull(agents.findByIdOrNull(id)).connections.toList()

    @Test
    fun `deleting a connection takes it off the agents that held it, and only it`() {
        val id = workspace()
        val kept = connection(id, "Kept")
        val deleted = connection(id, "Deleted")
        val agent = requireNotNull(agents.save(Agent(workspaceId = id, name = "Desk", type = AgentType.LLM).also { it.connections = mutableListOf(deleted, kept) }).id)

        graphQlTester.document("mutation { disconnectWorkspaceConnection(id: $deleted) }").execute()
            .path("disconnectWorkspaceConnection").entity(Boolean::class.java).isEqualTo(true)

        assertThat(held(agent)).containsExactly(kept)
    }

    @Test
    fun `a connection left behind by an older version is cleared at start, and does not stop a save before that`() {
        val id = workspace()
        val kept = connection(id, "Kept")
        val gone = 987_654L
        val swept = agents.save(Agent(workspaceId = id, name = "Swept", type = AgentType.LLM).also { it.connections = mutableListOf(gone, kept) })
        assertThat(sweep.clear(swept)).containsExactly("connection $gone")
        assertThat(held(requireNotNull(swept.id))).containsExactly(kept)

        // The settings form sends back everything the agent holds, whatever was changed on it.
        val saved = requireNotNull(agents.save(Agent(workspaceId = id, name = "Saved", type = AgentType.LLM).also { it.connections = mutableListOf(gone, kept) }).id)
        fun save(connections: List<Long>) = graphQlTester.document(
            """mutation { updateAgent(id: $saved, input: { name: "Saved", description: "Changed", connectionIds: $connections }) { description } }""",
        ).execute()
        save(listOf(gone, kept)).path("updateAgent.description").entity(String::class.java).isEqualTo("Changed")
        assertThat(held(saved)).containsExactly(kept)

        // Asked for anew it is still refused, and so is another workspace's.
        save(listOf(gone, kept)).errors().satisfy { said -> assertThat(said).isNotEmpty() }
        save(listOf(kept, connection(workspace(), "Theirs"))).errors().satisfy { said -> assertThat(said).isNotEmpty() }
        assertThat(held(saved)).containsExactly(kept)
    }
}
