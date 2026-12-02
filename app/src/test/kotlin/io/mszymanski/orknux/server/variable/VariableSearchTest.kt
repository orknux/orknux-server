package io.mszymanski.orknux.server.variable

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.AgentBriefing
import io.mszymanski.orknux.server.chat.AgentTools
import io.mszymanski.orknux.server.chat.BuiltInGovernance
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * `variable_search`: every agent carries it, it finds a variable by words of
 * its name or of what it is for - typos and all - and it answers only from the
 * catalogs the agent holds, a secret by name and description only. And an
 * agent holding variables is told to read their descriptions before it works.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
class VariableSearchTest(
    @Autowired val tools: AgentTools,
    @Autowired val builtIns: BuiltInTools,
    @Autowired val briefing: AgentBriefing,
    @Autowired val agents: AgentRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val catalogs: VariableCatalogRepository,
    @Autowired val variables: WorkspaceVariableRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private lateinit var agent: Agent

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "search")).id)
        // "Release" in a catalog's name: every variable in it shares the word, which must not make it a match.
        val vault = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Release vault")).id)
        val config = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Config")).id)
        val hidden = requireNotNull(catalogs.save(VariableCatalog(workspaceId = workspaceId, name = "Finance")).id)
        variables.save(
            WorkspaceVariable(
                workspaceId = workspaceId, catalogId = vault, name = "GH_PAT", kind = VariableKind.SECRET,
                description = "GitHub access token of the release bot, for pushing tags", value = SECRET,
            ),
        )
        variables.save(
            WorkspaceVariable(
                workspaceId = workspaceId, catalogId = vault, name = "PERSONAL_GITHUB", kind = VariableKind.SECRET,
                description = "Alice's own token - never for automation", value = "ghp-personal",
            ),
        )
        variables.save(
            WorkspaceVariable(
                workspaceId = workspaceId, catalogId = config, name = "RELEASE_CHANNEL", kind = VariableKind.VALUE,
                description = "Slack channel the release notes go to", value = "#releases",
            ),
        )
        variables.save(
            WorkspaceVariable(
                workspaceId = workspaceId, catalogId = hidden, name = "BANK_TOKEN", kind = VariableKind.SECRET,
                description = "Token for the bank's API", value = "bank-secret",
            ),
        )
        agent = agents.save(
            Agent(workspaceId = workspaceId, name = "Releaser", type = AgentType.LLM).apply {
                secretCatalogs = mutableListOf("Release vault")
                variableCatalogs = mutableListOf("Config")
            },
        )
    }

    @AfterEach
    fun clean() {
        agents.deleteAll()
        variables.deleteAll()
        catalogs.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun search(query: String, who: Agent = agent, limit: Int? = null): JsonNode =
        mapper.readTree(
            tools.run(
                who,
                ToolCall("call", VariableTools.SEARCH, mapper.writeValueAsString(buildMap { put("query", query); limit?.let { put("limit", it) } })),
            ),
        )

    private fun names(answer: JsonNode): List<String> = answer.path("variables").iterator().asSequence().map { it.path("name").asString("") }.toList()

    @Test
    fun `every agent carries it, and its row says so`() {
        val plain = agents.save(Agent(workspaceId = workspaceId, name = "Plain", type = AgentType.LLM))
        assertThat(tools.specsFor(plain).map { it.name }).contains(VariableTools.SEARCH)
        assertThat(tools.specsFor(agent).map { it.name }).contains(VariableTools.SEARCH)
        assertThat(builtIns.all().single { it.name == VariableTools.SEARCH }.governance).isEqualTo(BuiltInGovernance.EVERY_AGENT)
    }

    @Test
    fun `finds by what a variable is for, typos forgiven, best first`() {
        // Both are GitHub tokens; the description is what tells them apart, and it is searched.
        assertThat(names(search("github token")).take(2)).containsExactlyInAnyOrder("GH_PAT", "PERSONAL_GITHUB")
        assertThat(names(search("token for the release bot")).first()).isEqualTo("GH_PAT")
        assertThat(names(search("relase notes chanel"))).containsExactly("RELEASE_CHANNEL")
        assertThat(names(search("gh pat")).first()).isEqualTo("GH_PAT")
        assertThat(names(search("slack"))).containsExactly("RELEASE_CHANNEL")
        assertThat(names(search("kubernetes"))).isEmpty()
        assertThat(search("kubernetes").path("note").stringValue()).contains("variable_list")
        assertThat(search("token", limit = 1).path("more").isMissingNode).isFalse()
    }

    @Test
    fun `a value comes with its value, a secret never`() {
        val channel = search("release channel").path("variables").iterator().asSequence().first { it.path("name").stringValue() == "RELEASE_CHANNEL" }
        assertThat(channel.path("value").stringValue()).isEqualTo("#releases")
        assertThat(channel.path("description").stringValue()).isEqualTo("Slack channel the release notes go to")
        val answer = search("github")
        assertThat(answer.toString()).doesNotContain(SECRET).doesNotContain("ghp-personal")
        val pat = answer.path("variables").iterator().asSequence().first { it.path("name").stringValue() == "GH_PAT" }
        assertThat(pat.path("kind").stringValue()).isEqualTo("secret")
        assertThat(pat.path("set").booleanValue()).isTrue()
        assertThat(pat.path("description").stringValue()).contains("release bot")
    }

    @Test
    fun `only what the agent holds, read now`() {
        assertThat(names(search("bank token"))).doesNotContain("BANK_TOKEN")
        val plain = agents.save(Agent(workspaceId = workspaceId, name = "Plain", type = AgentType.LLM))
        assertThat(search("token", who = plain).path("error").stringValue()).contains("hold no variables")
        // A catalog taken away mid-conversation is gone from the next search, without a new agent object.
        agents.save(agents.findById(requireNotNull(agent.id)).get().apply { secretCatalogs = mutableListOf() })
        assertThat(names(search("github token", who = agent))).isEmpty()
        assertThat(search("", who = agent).path("error").stringValue()).contains("Say what to look for")
    }

    @Test
    fun `an agent holding variables is told to read their descriptions first`() {
        assertThat(briefing.grants(agent)).contains(AgentBriefing.READ_VARIABLES).doesNotContain(AgentBriefing.READ_VARIABLES_BEFORE_BOX)
        val boxed = agents.save(
            Agent(workspaceId = workspaceId, name = "Boxed", type = AgentType.LLM).apply {
                boxLabels = listOf("local")
                variableCatalogs = mutableListOf("Config")
            },
        )
        assertThat(briefing.grants(boxed)).contains(AgentBriefing.READ_VARIABLES_BEFORE_BOX)
        val plain = agents.save(Agent(workspaceId = workspaceId, name = "Plain", type = AgentType.LLM))
        assertThat(briefing.grants(plain).orEmpty()).doesNotContain("variable_list")
    }

    @Test
    fun `words are cut at underscores, case and punctuation`() {
        assertThat(VariableMatch.words("GH_PAT")).containsExactly("gh", "pat")
        assertThat(VariableMatch.words("ghPat")).containsExactly("gh", "pat", "ghpat")
        assertThat(VariableMatch.words("the GitHub token")).contains("github", "token")
        assertThat(VariableMatch.distance("chanel", "channel")).isEqualTo(1)
        assertThat(VariableMatch.distance("relase", "release")).isEqualTo(1)
        assertThat(VariableMatch.score("x", "GH_PAT", null, "Vault")).isEqualTo(0.0)
    }

    companion object {
        const val SECRET = "ghp-release-bot-1234"
    }
}
