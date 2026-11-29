package io.mszymanski.orknux.server.sharing

import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.variable.VariableTools
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser

/**
 * One workspace lending another a variable catalog and a model provider: the
 * borrower's agents use them, by a grant the owner's renames cannot break,
 * and taking the share back takes the use back with it.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class WorkspaceSharingTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val agents: AgentRepository,
    @Autowired val variableTools: VariableTools,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val secretVariables: io.mszymanski.orknux.server.variable.AppSecretVariables,
    @Autowired val connectionTools: io.mszymanski.orknux.server.chat.ConnectionTools,
    @Autowired val reach: io.mszymanski.orknux.connector.connection.ConnectionReach,
    @Autowired val connectionRows: io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository,
    @Autowired val everyone: WorkspaceShareEveryoneRepository,
) {

    private var owner: Long = 0
    private var borrower: Long = 0
    private var catalog: Long = 0
    private var provider: Long = 0
    private var model: Long = 0

    /*
     * A share to every workspace reaches every workspace any other test makes,
     * which is the point of it - so none outlives the test that made it.
     */
    @org.junit.jupiter.api.AfterEach
    fun forgetEveryone() = everyone.deleteAll()

    @BeforeEach
    fun make() {
        everyone.deleteAll()
        owner = requireNotNull(workspaces.save(Workspace(name = "platform-${System.nanoTime()}")).id)
        borrower = requireNotNull(workspaces.save(Workspace(name = "team-${System.nanoTime()}")).id)
        catalog = id("""mutation { createVariableCatalog(workspaceId: $owner, name: "Shared keys") { id } }""", "createVariableCatalog.id")
        graphQlTester.document(
            """mutation { createVariable(input: { workspaceId: $owner, catalogId: $catalog, name: "region",
                 type: STRING, kind: VALUE, value: "westeurope" }) { id } }""",
        ).execute().errors().verify()
        provider = id(
            """mutation { createModelProvider(input: { workspaceId: $owner, name: "Azure", endpoint: "http://models.invalid",
                 secret: "sk-never-shown" }) { id } }""",
            "createModelProvider.id",
        )
        model = id(
            """mutation { createModel(input: { providerId: $provider, name: "GPT", modelId: "gpt", kind: CHAT }) { id } }""",
            "createModel.id",
        )
    }

    private fun id(document: String, path: String): Long =
        graphQlTester.document(document).execute().errors().verify().path(path).entity(Long::class.java).get()

    private fun share(kind: String, component: Long, to: Long = borrower) = graphQlTester.document(
        """mutation { shareWithWorkspace(input: { workspaceId: $owner, granteeWorkspaceId: $to, kind: $kind, componentId: $component })
             { id grant componentName ownerWorkspaceName } }""",
    ).execute()

    private fun agent(): Agent = agents.save(Agent(workspaceId = borrower, name = "Helper ${System.nanoTime()}", type = AgentType.LLM))

    @Test
    fun `a borrower's agent reads a lent catalog and answers on a lent provider's model`() {
        val catalogShare = share("VARIABLE_CATALOG", catalog)
        catalogShare.path("shareWithWorkspace.grant").entity(String::class.java).isEqualTo("share:$catalog")
        catalogShare.path("shareWithWorkspace.componentName").entity(String::class.java).isEqualTo("Shared keys")
        share("MODEL_PROVIDER", provider).errors().verify()

        graphQlTester.document("query { workspaceSharesReceived(workspaceId: $borrower) { kind grant } }").execute()
            .path("workspaceSharesReceived[*].kind").entityList(String::class.java).containsExactly("VARIABLE_CATALOG", "MODEL_PROVIDER")
        graphQlTester.document("query { sharedModels(workspaceId: $borrower) { id name } }").execute()
            .path("sharedModels[*].name").entityList(String::class.java).containsExactly("GPT")
        // Lent to the borrower, not to the owner's own list.
        graphQlTester.document("query { workspaceSharesGiven(workspaceId: $owner) { granteeWorkspaceId } }").execute()
            .path("workspaceSharesGiven[*].granteeWorkspaceId").entityList(Long::class.java).containsExactly(borrower, borrower)

        val helper = agent()
        graphQlTester.document(
            """mutation { updateAgent(id: ${helper.id}, input: { name: "${helper.name}", modelId: $model,
                 variableCatalogs: ["share:$catalog"] }) { modelId variableCatalogs } }""",
        ).execute().errors().verify()
            .path("updateAgent.modelId").entity(Long::class.java).isEqualTo(model)

        val held = requireNotNull(agents.findById(requireNotNull(helper.id)).orElse(null))
        assertThat(variableTools.run(held, VariableTools.GET, """{"name":"region"}""")).contains("westeurope")
    }

    @Test
    fun `a lent variable is offered to the borrower's pickers and usable by its components, until the share is taken back`() {
        val token = id(
            """mutation { createVariable(input: { workspaceId: $owner, catalogId: $catalog, name: "token",
                 type: STRING, kind: SECRET, value: "s3cret" }) { id } }""",
            "createVariable.id",
        )
        // Not the borrower's before it is lent: a connection there naming it reads nothing.
        assertThat(secretVariables.find(borrower, token)).isNull()

        val lent = share("VARIABLE_CATALOG", catalog).path("shareWithWorkspace.id").entity(Long::class.java).get()
        val offered = graphQlTester.document("query { lentVariables(workspaceId: $borrower) { name catalogName value lentFrom } }").execute()
            .path("lentVariables[*].name").entityList(String::class.java).containsExactly("region", "token")
            .path("lentVariables[0].value").valueIsNull()
        assertThat(offered.path("lentVariables[0].catalogName").entity(String::class.java).get()).startsWith("Shared keys · shared from platform-")
        assertThat(offered.path("lentVariables[0].lentFrom").entity(String::class.java).get()).startsWith("platform-")
        assertThat(secretVariables.find(borrower, token)?.value).isEqualTo("s3cret")

        graphQlTester.document("mutation { removeWorkspaceShare(id: $lent) }").execute().errors().verify()
        assertThat(secretVariables.find(borrower, token)).isNull()
        graphQlTester.document("query { lentVariables(workspaceId: $borrower) { name } }").execute()
            .path("lentVariables").entityList(Any::class.java).hasSize(0)
    }

    @Test
    fun `taking a share back takes the catalog and the model from the borrower's agents`() {
        val catalogShare = share("VARIABLE_CATALOG", catalog).path("shareWithWorkspace.id").entity(Long::class.java).get()
        val providerShare = share("MODEL_PROVIDER", provider).path("shareWithWorkspace.id").entity(Long::class.java).get()
        val helper = agent()
        graphQlTester.document(
            """mutation { updateAgent(id: ${helper.id}, input: { name: "${helper.name}", modelId: $model,
                 secretCatalogs: ["share:$catalog"], variableCatalogs: ["share:$catalog"] }) { id } }""",
        ).execute().errors().verify()

        graphQlTester.document("mutation { removeWorkspaceShare(id: $catalogShare) }").execute().errors().verify()
        graphQlTester.document("mutation { removeWorkspaceShare(id: $providerShare) }").execute().errors().verify()

        val after = requireNotNull(agents.findById(requireNotNull(helper.id)).orElse(null))
        assertThat(after.variableCatalogs).isEmpty()
        assertThat(after.secretCatalogs).isEmpty()
        assertThat(after.modelId).isNull()
        assertThat(audit.findAll().filter { it.workspaceId == borrower }.map { it.message })
            .contains("Agent ${helper.name} has no model: its provider is no longer shared")

        // And a grant to a catalog nobody lends is refused rather than kept.
        graphQlTester.document(
            """mutation { updateAgent(id: ${helper.id}, input: { name: "${helper.name}", variableCatalogs: ["share:$catalog"] }) { id } }""",
        ).execute().errors().expect { it.extensions["code"] == "AgentCatalogNotLent" }
        graphQlTester.document(
            """mutation { updateAgent(id: ${helper.id}, input: { name: "${helper.name}", modelId: $model }) { id } }""",
        ).execute().errors().expect { it.message?.contains("another workspace") == true }
    }

    @Test
    fun `a share to itself, twice, or of what the workspace does not own is refused`() {
        share("VARIABLE_CATALOG", catalog, to = owner).errors().expect { it.extensions["code"] == "ShareToItself" }
        share("VARIABLE_CATALOG", catalog).errors().verify()
        share("VARIABLE_CATALOG", catalog).errors().expect { it.extensions["code"] == "ShareExists" }
        val theirs = id("""mutation { createVariableCatalog(workspaceId: $borrower, name: "Theirs") { id } }""", "createVariableCatalog.id")
        share("VARIABLE_CATALOG", theirs).errors().expect { it.extensions["code"] == "SharedComponentNotFound" }
    }

    @Test
    fun `removing a lent catalog removes its shares`() {
        share("VARIABLE_CATALOG", catalog).errors().verify()
        val variable = graphQlTester.document("query { workspaceVariables(workspaceId: $owner, catalogId: $catalog) { content { id } } }")
            .execute().path("workspaceVariables.content[0].id").entity(Long::class.java).get()
        graphQlTester.document("mutation { deleteVariable(id: $variable) }").execute().errors().verify()
        graphQlTester.document("mutation { deleteVariableCatalog(id: $catalog) }").execute().errors().verify()
        graphQlTester.document("query { workspaceSharesReceived(workspaceId: $borrower) { id } }").execute()
            .path("workspaceSharesReceived").entityList(Any::class.java).hasSize(0)
    }

    /** One of the owner's connections, with a token and a header that is a credential too. */
    private fun connection(): Long = id(
        """mutation { createWorkspaceConnection(input: { workspaceId: $owner, name: "Billing API ${System.nanoTime()}", type: HTTP,
             url: "http://billing.invalid", authType: BEARER_TOKEN, secret: "tok-never-shown",
             headers: [{ name: "X-Api-Key", value: "key-never-shown" }] }) { id } }""",
        "createWorkspaceConnection.id",
    )

    @Test
    fun `a lent connection can be granted to the borrower's agents and called through, without its credentials`() {
        val lent = connection()
        val helper = agent()
        val grant = """mutation { updateAgent(id: ${helper.id}, input: { name: "${helper.name}", connectionIds: [$lent] }) { connectionIds } }"""

        // Not lent: another workspace's connection, so not this agent's to be granted.
        graphQlTester.document(grant).execute().errors().expect { it.extensions["code"] == "AgentConnectionUnusable" }

        val shared = share("CONNECTION", lent).errors().verify().path("shareWithWorkspace.id").entity(String::class.java).get()
        graphQlTester.document(grant).execute().errors().verify().path("updateAgent.connectionIds[0]").entity(Long::class.java).isEqualTo(lent)

        // The agent holds it as its own: in its list, and a call made on the borrower's behalf may go through it.
        val held = requireNotNull(agents.findById(requireNotNull(helper.id)).orElse(null))
        assertThat(connectionTools.granted(held).map { it.id }).containsExactly(lent)
        assertThat(reach.allows(borrower, connectionRows.findById(lent).get())).isTrue()

        // The borrower sees that it is there, and none of what would let somebody use it by hand.
        graphQlTester.document("query { sharedConnections(workspaceId: $borrower) { id name secretSet headers { name value } } }").execute()
            .path("sharedConnections[0].id").entity(Long::class.java).isEqualTo(lent)
            .path("sharedConnections[0].secretSet").entity(Boolean::class.java).isEqualTo(true)
            .path("sharedConnections[0].headers[0].name").entity(String::class.java).isEqualTo("X-Api-Key")
            .path("sharedConnections[0].headers[0].value").entity(String::class.java).isEqualTo("")
        val everything = graphQlTester.document(
            "query { sharedConnections(workspaceId: $borrower) { id name url secretSet secretVariableName headers { name value } } }",
        ).execute().path("sharedConnections").entityList(Any::class.java).get().toString()
        assertThat(everything).doesNotContain("tok-never-shown").doesNotContain("key-never-shown")

        // Taken back, the agent no longer holds it, nor may a call use it.
        graphQlTester.document("""mutation { removeWorkspaceShare(id: "$shared") }""").execute().errors().verify()
        val after = requireNotNull(agents.findById(requireNotNull(helper.id)).orElse(null))
        assertThat(after.connections).isEmpty()
        assertThat(reach.allows(borrower, connectionRows.findById(lent).get())).isFalse()
        assertThat(audit.findAll().filter { it.workspaceId == borrower }.map { it.message })
            .contains("Agent ${helper.name} no longer holds a connection: it is no longer shared")
    }

    @Test
    fun `a share to every workspace reaches one made later, and taking it back takes it from all of them`() {
        val every = graphQlTester.document(
            """mutation { shareWithWorkspace(input: { workspaceId: $owner, everyWorkspace: true, kind: MODEL_PROVIDER, componentId: $provider })
                 { id everyWorkspace granteeWorkspaceId } }""",
        ).execute().errors().verify()
            .path("shareWithWorkspace.everyWorkspace").entity(Boolean::class.java).isEqualTo(true)
            .path("shareWithWorkspace.granteeWorkspaceId").valueIsNull()
            .path("shareWithWorkspace.id").entity(String::class.java).get()
        assertThat(every).startsWith("every:")

        val later = requireNotNull(workspaces.save(Workspace(name = "later-${System.nanoTime()}")).id)
        graphQlTester.document("query { sharedModels(workspaceId: $later) { id } }").execute()
            .path("sharedModels[*].id").entityList(Long::class.java).contains(model)
        graphQlTester.document("query { workspaceSharesReceived(workspaceId: $later) { id everyWorkspace kind } }").execute()
            .path("workspaceSharesReceived[?(@.kind == 'MODEL_PROVIDER')].id").entityList(String::class.java).contains(every)
        // Not lent to itself, by the share that names every workspace.
        graphQlTester.document("query { sharedModels(workspaceId: $owner) { id } }").execute()
            .path("sharedModels[*].id").entityList(Long::class.java).doesNotContain(model)
        // And a second share of it, to one workspace, says what already covers it.
        share("MODEL_PROVIDER", provider).errors().expect { it.message?.contains("every workspace") == true }

        val answering = agents.save(Agent(workspaceId = later, name = "Later ${System.nanoTime()}", type = AgentType.LLM, modelId = model))
        graphQlTester.document("""mutation { removeWorkspaceShare(id: "$every") }""").execute().errors().verify()
        graphQlTester.document("query { sharedModels(workspaceId: $later) { id } }").execute()
            .path("sharedModels[*].id").entityList(Long::class.java).doesNotContain(model)
        assertThat(agents.findById(requireNotNull(answering.id)).get().modelId).isNull()
    }

    @Test
    fun `a share to one workspace is folded into a later share to every workspace`() {
        share("VARIABLE_CATALOG", catalog).errors().verify()
        graphQlTester.document(
            """mutation { shareWithWorkspace(input: { workspaceId: $owner, everyWorkspace: true, kind: VARIABLE_CATALOG, componentId: $catalog }) { id } }""",
        ).execute().errors().verify()
        graphQlTester.document("query { workspaceSharesGiven(workspaceId: $owner) { everyWorkspace kind componentId } }").execute()
            .path("workspaceSharesGiven[?(@.componentId == '$catalog')].everyWorkspace").entityList(Boolean::class.java).containsExactly(true)
        // Neither a grantee nor every workspace is refused in words.
        graphQlTester.document(
            """mutation { shareWithWorkspace(input: { workspaceId: $owner, kind: MODEL_PROVIDER, componentId: $provider }) { id } }""",
        ).execute().errors().expect { it.extensions["code"] == "ShareGranteeMissing" }
    }
}
