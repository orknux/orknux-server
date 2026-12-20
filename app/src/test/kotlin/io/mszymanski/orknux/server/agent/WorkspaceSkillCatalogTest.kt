package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.workspace.WorkspaceAPI
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * Every workspace starts with a skill catalog of its own, "Workspace skills":
 * a skill made with no catalog named goes into it, a new agent is granted it,
 * and it behaves like any other catalog - renamed, and deleted only when
 * another of the workspace's own exists. Runs on both engines, the suite's.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceSkillCatalogTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaceApi: WorkspaceAPI,
    @Autowired val catalogs: SkillCatalogRepository,
    @Autowired val skills: AgentSkillRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    private fun newWorkspace(): Long =
        requireNotNull(workspaceApi.create("skills-start-${System.nanoTime()}", null).id)

    private fun agent(workspaceId: Long, name: String): Long = graphQlTester.document(
        """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM }) { id } }""",
    ).execute().path("createAgent.id").entity(Long::class.java).get()

    private fun deleteCatalog(id: Long) =
        graphQlTester.document("""mutation { deleteSkillCatalog(id: $id) }""").execute()

    @Test
    fun `a new workspace has the catalog, made by the system and said so in its audit`() {
        val workspaceId = newWorkspace()

        val held = catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId)
        assertThat(held.map { it.name }).containsExactly("Workspace skills")
        assertThat(held.single().isDefault).isTrue()
        assertThat(held.single().createdBy).isEqualTo("system")
        assertThat(audit.findAll().filter { it.workspaceId == workspaceId }.map { it.message to it.userId })
            .contains("Skill catalog Workspace skills added" to "system")

        // And the page's own query lists it, rather than answering with nothing.
        graphQlTester.document("""query { skillCatalogs(workspaceId: $workspaceId) { name skillCount } }""")
            .execute()
            .path("skillCatalogs[0].name").entity(String::class.java).isEqualTo("Workspace skills")
            .path("skillCatalogs[0].skillCount").entity(Int::class.java).isEqualTo(0)
    }

    @Test
    fun `it cannot be the last catalog deleted, and says so, but can once another exists`() {
        val workspaceId = newWorkspace()
        val own = requireNotNull(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).single().id)

        deleteCatalog(own).errors().satisfy { errors ->
            assertThat(errors.single().message)
                .contains("Workspace skills", "only skill catalog", "Add another catalog first")
        }
        assertThat(catalogs.findById(own)).isPresent()

        graphQlTester.document("""mutation { createSkillCatalog(workspaceId: $workspaceId, name: "Reviews") { id } }""")
            .execute().path("createSkillCatalog.id").hasValue()
        deleteCatalog(own).path("deleteSkillCatalog").entity(Boolean::class.java).isEqualTo(true)
        assertThat(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).map { it.name }).containsExactly("Reviews")

        // The other is now the last, and stays.
        deleteCatalog(requireNotNull(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).single().id))
            .errors().satisfy { errors -> assertThat(errors.single().message).contains("only skill catalog") }
    }

    @Test
    fun `a skill made with no catalog named lands in it, even renamed`() {
        val workspaceId = newWorkspace()
        val own = requireNotNull(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).single().id)
        // A catalog that sorts before it by name, so that being first is not what puts the skill there.
        graphQlTester.document("""mutation { createSkillCatalog(workspaceId: $workspaceId, name: "Aardvarks") { id } }""")
            .execute().path("createSkillCatalog.id").hasValue()

        val first = graphQlTester.document(
            """mutation { createSkill(input: { workspaceId: $workspaceId, name: "first one" }) { catalogId } }""",
        ).execute().path("createSkill.catalogId").entity(Long::class.java).get()
        assertThat(first).isEqualTo(own)

        graphQlTester.document("""mutation { renameSkillCatalog(id: $own, name: "Our skills") { name } }""")
            .execute().path("renameSkillCatalog.name").entity(String::class.java).isEqualTo("Our skills")
        val second = graphQlTester.document(
            """mutation { createSkill(input: { workspaceId: $workspaceId, name: "second one" }) { catalogId } }""",
        ).execute().path("createSkill.catalogId").entity(Long::class.java).get()
        assertThat(second).isEqualTo(own)
        assertThat(skills.findByCatalogId(own).map { it.name }).containsExactlyInAnyOrder("first one", "second one")
    }

    @Test
    fun `a new agent holds it and one made before is left as it was`() {
        val workspaceId = newWorkspace()
        val before = requireNotNull(
            agents.save(Agent(workspaceId = workspaceId, name = "Made before", type = AgentType.LLM)).id,
        )

        val after = agent(workspaceId, "Made after")

        assertThat(agents.findById(after).get().skillCatalogs).contains("Workspace skills")
        assertThat(agents.findById(before).get().skillCatalogs).doesNotContain("Workspace skills")
    }

    @Test
    fun `a renamed catalog is still what a new agent is granted, by its new name`() {
        val workspaceId = newWorkspace()
        val own = requireNotNull(catalogs.findByWorkspaceIdOrderByNameAsc(workspaceId).single().id)
        val before = agent(workspaceId, "Follows the name")

        graphQlTester.document("""mutation { renameSkillCatalog(id: $own, name: "Our skills") { name } }""")
            .execute().path("renameSkillCatalog.name").hasValue()

        // The grant followed the rename, and a new agent starts with the new name.
        assertThat(agents.findById(before).get().skillCatalogs).contains("Our skills").doesNotContain("Workspace skills")
        assertThat(agents.findById(agent(workspaceId, "Made later")).get().skillCatalogs)
            .contains("Our skills").doesNotContain("Workspace skills")
    }
}
