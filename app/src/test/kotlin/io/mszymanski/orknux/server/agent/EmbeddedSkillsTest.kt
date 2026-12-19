package io.mszymanski.orknux.server.agent

import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.revision.ComponentSnapshot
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
 * The third mark a skill can have on an agent: Embedded, its page written
 * into the system turn under its name, so it is in force with nothing to load.
 *
 * A skill holds one of Always and Embedded; the briefing writes the embedded
 * ones out and leaves them off the list to load; a cap on the total cuts the
 * rest, and says so; and the mark travels wherever Always does - a copy, which
 * is an export and an import, and a version.
 *
 * Makes a workspace, its skills and its agents, and leaves them: every name is
 * the workspace's own.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class EmbeddedSkillsTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val agents: AgentRepository,
    @Autowired val catalogs: SkillCatalogRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val briefing: AgentBriefing,
) {

    private var workspaceId: Long = 0
    private lateinit var catalog: String

    @BeforeEach
    fun make() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "embedded-${System.nanoTime()}")).id)
        skill("Tone", TONE_SAYS)
        skill("Escalating", ESCALATING_SAYS)
        catalog = catalogs.findAll().first { it.workspaceId == workspaceId }.name
    }

    @Test
    fun `an embedded skill is set and cleared, and holds one of Always and Embedded`() {
        val id = agent("Marks")

        update(id, """requiredSkills: ["tone", "escalating"]""")
        val embedded = update(id, """embeddedSkills: ["tone"]""")
        assertThat(embedded.embeddedSkills).containsExactly("tone")
        assertThat(embedded.requiredSkills).describedAs("Embedded takes it from Always").doesNotContain("tone").contains("escalating")

        val always = update(id, """requiredSkills: ["tone", "escalating"]""")
        assertThat(always.requiredSkills).contains("tone", "escalating")
        assertThat(always.embeddedSkills).describedAs("and Always from Embedded").isEmpty()

        val both = update(id, """requiredSkills: ["tone"], embeddedSkills: ["tone"]""")
        assertThat(both.embeddedSkills).describedAs("named in both, Embedded is kept").containsExactly("tone")
        assertThat(both.requiredSkills).doesNotContain("tone")

        val cleared = update(id, """embeddedSkills: []""")
        assertThat(cleared.embeddedSkills).isEmpty()

        update(id, """embeddedSkills: ["escalating"]""")
        val hidden = update(id, """hiddenSkills: ["escalating"]""")
        assertThat(hidden.embeddedSkills).describedAs("a hidden skill is not written out").isEmpty()
    }

    @Test
    fun `an embedded skill is written out in full and not listed to be loaded`() {
        val id = agent("Briefed")
        update(id, """requiredSkills: ["escalating"], embeddedSkills: ["tone"]""")

        val said = requireNotNull(briefing.grants(agents.findById(id).orElseThrow()))

        assertThat(said)
            .contains("These skills are written out here and in force")
            .contains("## Tone (")
            .contains(TONE_SAYS)
            // The frontmatter is left off: the heading already names it.
            .doesNotContain("description: How to sound")
            // The Always one is listed, by name and not by page.
            .contains("These skills are in force here. Load each of them with skill_load")
            .doesNotContain(ESCALATING_SAYS)
        assertThat(said.lines().filter { it.startsWith("- Tone (") })
            .describedAs("not on the list to load").isEmpty()
        assertThat(said.lines().filter { it.startsWith("- Escalating (") }).hasSize(1)
    }

    @Test
    fun `past the cap the rest are cut, and the agent is told to load them`() {
        val id = agent("Capped")
        update(id, """embeddedSkills: ["tone", "escalating"]""")
        graphQlTester.document("""mutation { setTunable(key: "embedded.skills.characters", value: ${TONE_SAYS.length + 10}) { value } }""")
            .execute()
        try {
            val said = requireNotNull(briefing.grants(agents.findById(id).orElseThrow()))
            assertThat(said).contains(TONE_SAYS).doesNotContain(ESCALATING_SAYS)
            assertThat(said)
                .contains("The rest of the skills written out for you are cut here")
                .contains("Escalating (")
                .contains("load each of them in full with skill_load")
        } finally {
            graphQlTester.document("""mutation { setTunable(key: "embedded.skills.characters", value: null) { value } }""").execute()
        }
    }

    @Test
    fun `a copy and a version keep the embedded skills`() {
        val id = agent("Carried")
        update(id, """embeddedSkills: ["tone"]""")

        // A duplicate is an export and an import.
        graphQlTester.document("""mutation { duplicateComponent(workspaceId: $workspaceId, kind: AGENT, id: $id) { name } }""")
            .execute().path("duplicateComponent.name").entity(String::class.java).isEqualTo("Carried (2)")
        assertThat(requireNotNull(agents.findByWorkspaceIdAndName(workspaceId, "Carried (2)")).embeddedSkills)
            .containsExactly("tone")

        val mapper = ObjectMapper()
        val version = ComponentSnapshot.of(agents.findById(id).orElseThrow(), mapper)
        update(id, """embeddedSkills: []""")
        val agent = agents.findById(id).orElseThrow()
        ComponentSnapshot.restore(agent, version, mapper)
        assertThat(agent.embeddedSkills).describedAs("restored from the version").containsExactly("tone")
    }

    private fun skill(name: String, says: String) {
        val content = "---\nname: $name\ndescription: How to sound, for $name\n---\n\n# $name\n\n$says\n"
        graphQlTester.document(
            """mutation(${'$'}content: String) { createSkill(input: { workspaceId: $workspaceId, name: "$name", content: ${'$'}content }) { id } }""",
        ).variable("content", content).execute().errors().verify()
    }

    private fun agent(name: String): Long {
        val id = graphQlTester.document(
            """mutation { createAgent(input: { workspaceId: $workspaceId, name: "$name", type: LLM }) { id } }""",
        ).execute().path("createAgent.id").entity(Long::class.java).get()
        update(id, """skillCatalogs: ["$catalog"]""", name)
        return id
    }

    private data class Marks(val requiredSkills: List<String>, val embeddedSkills: List<String>)

    private fun update(id: Long, fields: String, name: String? = null): Marks {
        val called = name ?: agents.findById(id).orElseThrow().name
        val path = graphQlTester.document(
            """mutation { updateAgent(id: $id, input: { name: "$called", $fields }) { requiredSkills embeddedSkills } }""",
        ).execute()
        return Marks(
            path.path("updateAgent.requiredSkills").entityList(String::class.java).get(),
            path.path("updateAgent.embeddedSkills").entityList(String::class.java).get(),
        )
    }

    private companion object {
        const val TONE_SAYS = "Answer in two sentences, plainly, and never apologise for the weather."
        const val ESCALATING_SAYS = "Page the on-call engineer when a customer says the word outage."
    }
}
