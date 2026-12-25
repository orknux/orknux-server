package io.mszymanski.orknux.server.chat

import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentRepository
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.interaction.InteractionRequestRepository
import io.mszymanski.orknux.server.llm.LlmSessionEventRepository
import io.mszymanski.orknux.server.llm.LlmSessionRecorder
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.revision.ComponentRevisionRepository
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
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * connection_offer: the agent proposes a connection and never touches its
 * credential; the person fills it in on a card in the chat and creates it as
 * the Integrations page would, and the agent is told by name and id.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class ConnectionOfferTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val tools: AgentTools,
    @Autowired val agents: AgentRepository,
    @Autowired val requests: InteractionRequestRepository,
    @Autowired val inbox: SessionEventRepository,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val recorder: LlmSessionRecorder,
    @Autowired val lines: LlmSessionEventRepository,
    @Autowired val audit: WorkspaceAuditRepository,
    @Autowired val revisions: ComponentRevisionRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val jdbc: JdbcTemplate,
    @Autowired val briefing: AgentBriefing,
    @Autowired val mapper: ObjectMapper,
    @Autowired val upload: io.mszymanski.orknux.server.plugin.PluginUploadAPI,
    @Autowired val plugins: io.mszymanski.orknux.server.plugin.PluginRepository,
    @Autowired val parameters: io.mszymanski.orknux.server.plugin.PluginParameters,
) {

    private var workspaceId = 0L
    private var conversation = 0L
    private lateinit var agent: Agent

    private val github = mapOf(
        "type" to "HTTP",
        "name" to "GitHub",
        "address" to "https://api.github.com",
        "description" to "The repositories this team works in",
        "settings" to mapOf("authType" to "BEARER_TOKEN", "httpPaths" to true, "httpMethods" to listOf("GET")),
        "headers" to mapOf("Accept" to "application/vnd.github+json"),
        "credentials" to listOf("token"),
        "why" to "To read the open pull requests you asked about.",
        "how" to "A fine-grained token at github.com/settings/personal-access-tokens with Pull requests: read.",
    )

    @BeforeEach
    fun seed() {
        clean()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "offers-${System.nanoTime()}")).id)
        // The quick chat: a conversation a person reads in Orknux, where the card can be pressed.
        conversation = recorder.open(workspaceId, io.mszymanski.orknux.server.mcp.QuickChat.SESSION_PREFIX, "help")
        agent = agents.save(Agent(workspaceId = workspaceId, name = "Helper", type = AgentType.LLM))
    }

    @AfterEach
    fun clean() {
        requests.deleteAll()
        plugins.deleteAll()
        connections.deleteAll()
        inbox.deleteAll()
        lines.deleteAll()
        revisions.deleteAll()
        agents.deleteAll()
        audit.deleteAll()
        workspaces.deleteAll()
    }

    private fun offer(arguments: Map<String, Any?>, session: Long = conversation): JsonNode =
        mapper.readTree(
            tools.run(agents.findByIdOrNull(agent.id!!)!!, ToolCall("call", ConnectionOffers.OFFER, mapper.writeValueAsString(arguments)), session),
        )

    private fun told(): List<String> = inbox.findAll().filter { it.sessionId == conversation }.map { it.body }

    private fun offered(): Long = requireNotNull(requests.findAll().single { it.kind == ConnectionOffers.KIND }.id)

    private fun create(id: Long, secret: String, name: String = "GitHub") = graphQlTester.document(
        """
        mutation {
          createOfferedConnection(id: $id, input: {
            workspaceId: $workspaceId, name: "$name", type: HTTP, url: "https://api.github.com",
            authType: BEARER_TOKEN, secret: "$secret", agentHttpPaths: true, agentHttpMethods: ["GET"]
          }) { chosen chosenBy outcome connectionOffer { connectionId } }
        }
        """.trimIndent(),
    ).execute()

    @Test
    fun `the tool is a built-in at Offer, and takes no credential`() {
        assertThat(BuiltInTools.GRANTED).contains(ConnectionOffers.OFFER)
        assertThat(BuiltInTools.STARTS_OFFERED).contains(ConnectionOffers.OFFER)
        assertThat(tools.specsFor(agents.findByIdOrNull(agent.id!!)!!).map { it.name }).contains(ConnectionOffers.OFFER)
        // No parameter a value of a credential could be handed in.
        assertThat(ConnectionOffers.SPEC.parameters.map { it.name })
            .noneMatch { ConnectionOffers.credentialLike(it) }
        // And the briefing says to offer rather than to list steps.
        assertThat(briefing.of(agents.findByIdOrNull(agent.id!!)!!, session = conversation).orEmpty()).contains("offer it with `connection_offer`")
    }

    @Test
    fun `in a chat it posts a card with the proposal, and the agent is told to wait`() {
        val answer = offer(github)
        assertThat(answer.path("status").stringValue()).isEqualTo("pending")
        assertThat(answer.path("error").isMissingNode).isTrue()

        graphQlTester.document(
            """
            { sessionRequests(sessionId: $conversation) {
                kind askedBy dismissible
                connectionOffer { type name address description credentials why how agentName mayCreate mayGrant integrationsUrl connectionId
                  settings { name value } headers { name value } }
            } }
            """.trimIndent(),
        ).execute()
            .path("sessionRequests[0].kind").entity(String::class.java).isEqualTo(ConnectionOffers.KIND)
            .path("sessionRequests[0].dismissible").entity(Boolean::class.java).isEqualTo(true)
            .path("sessionRequests[0].connectionOffer.type").entity(String::class.java).isEqualTo("HTTP")
            .path("sessionRequests[0].connectionOffer.name").entity(String::class.java).isEqualTo("GitHub")
            .path("sessionRequests[0].connectionOffer.address").entity(String::class.java).isEqualTo("https://api.github.com")
            // "token" is what the model said; the field it means is the connection's one credential.
            .path("sessionRequests[0].connectionOffer.credentials").entityList(String::class.java).containsExactly("secret")
            .path("sessionRequests[0].connectionOffer.settings[*].name").entityList(String::class.java)
            .containsExactly("authType", "httpPaths", "httpMethods")
            .path("sessionRequests[0].connectionOffer.headers[0].value").entity(String::class.java).isEqualTo("application/vnd.github+json")
            .path("sessionRequests[0].connectionOffer.agentName").entity(String::class.java).isEqualTo("Helper")
            .path("sessionRequests[0].connectionOffer.mayCreate").entity(Boolean::class.java).isEqualTo(true)
            .path("sessionRequests[0].connectionOffer.mayGrant").entity(Boolean::class.java).isEqualTo(true)
            .path("sessionRequests[0].connectionOffer.integrationsUrl").entity(String::class.java)
            .isEqualTo("/workspace/$workspaceId/integrations?connection=new&type=HTTP&name=GitHub&url=https%3A%2F%2Fapi.github.com&description=The%20repositories%20this%20team%20works%20in")
            .path("sessionRequests[0].connectionOffer.connectionId").valueIsNull()

        // Offered again while the card is open, it is the same card.
        offer(github)
        assertThat(requests.findAll()).hasSize(1)
    }

    @Test
    fun `a credential is refused under any name, and nothing is shown`() {
        val refusals = listOf(
            github + ("token" to "ghp_abcdefghijklmnopqrstuvwxyz0123456789"),
            github + ("settings" to mapOf("password" to "hunter2")),
            github + ("headers" to mapOf("Authorization" to "Bearer abcdefghijklmnop")),
            github + ("headers" to mapOf("X-Note" to "github_pat_11ABCDEFG0123456789_abcdefghijklmnopqrstuvwxyz")),
            github + ("credentials" to listOf("ghp_abcdefghijklmnopqrstuvwxyz0123456789")),
            github + ("address" to "https://me:hunter2@api.github.com"),
            github + ("address" to "https://api.github.com/?access_token=abc"),
            github + ("how" to "Use xoxb-1234567890-abcdefghij, it works"),
        )
        refusals.forEach { arguments ->
            val error = offer(arguments).path("error").stringValue()
            assertThat(error).describedAs(arguments.toString()).isNotNull()
            assertThat(error).doesNotContain("ghp_").doesNotContain("hunter2").doesNotContain("xoxb-")
        }
        assertThat(offer(github + ("credentials" to listOf("ghp_abcdefghijklmnopqrstuvwxyz0123456789"))).path("error").stringValue())
            .contains("never their values")
        assertThat(requests.findAll()).isEmpty()
    }

    @Test
    fun `a name already taken, or a kind with no address, is said`() {
        offer(github)
        create(offered(), "first-secret-value")
        assertThat(offer(github).path("error").stringValue()).contains("already has a connection called GitHub")
        assertThat(offer(mapOf("type" to "SMTP", "name" to "Mail", "why" to "To send the report")).path("error").stringValue())
            .contains("needs an address")
        assertThat(offer(github + ("type" to "FTP")).path("error").stringValue()).contains("is not a kind of connection")
    }

    @Test
    fun `Create makes the connection encrypted and audited, grants it, and tells the agent without the secret`() {
        offer(github)
        val id = offered()
        create(id, "s3cret-value-12345")
            .path("createOfferedConnection.chosenBy").entity(String::class.java).isEqualTo("alice")
            .path("createOfferedConnection.outcome").entity(String::class.java).isEqualTo("Created GitHub - granted to Helper")

        val made = connections.findAll().single()
        assertThat(made.workspaceId).isEqualTo(workspaceId)
        assertThat(made.name).isEqualTo("GitHub")
        val stored = jdbc.queryForObject("SELECT secret FROM workspace_connection WHERE id = ?", String::class.java, made.id)
        assertThat(stored).startsWith("orkx1:").doesNotContain("s3cret-value-12345")

        assertThat(agents.findByIdOrNull(agent.id!!)!!.connections).containsExactly(made.id)
        val entries = audit.findAll().map { it.message }
        assertThat(entries).contains("Connection GitHub added", "Agent Helper granted connection GitHub (offered in chat)")
        assertThat(entries).noneMatch { it.contains("s3cret") }

        val said = told().single()
        assertThat(said).contains("alice created the connection you offered: GitHub (HTTP, id ${made.id})")
            .contains("It is granted to you").contains("pass id ${made.id}")
            .doesNotContain("s3cret")
        assertThat(requests.findByIdOrNull(id)!!.chosen).isEqualTo("created:${made.id}")

        // Answered once: a second Create is refused, and nothing more is made.
        create(id, "another-secret-value").errors().satisfy { errors ->
            assertThat(errors.single().message).isEqualTo("Request $id has already been answered")
        }
        assertThat(connections.findAll()).hasSize(1)
    }

    @Test
    @WithMockUser(username = "bob", roles = ["USERS"])
    fun `somebody who may not add connections to the workspace is refused in words`() {
        offer(github)
        create(offered(), "s3cret-value-12345").errors().satisfy { errors ->
            assertThat(errors.single().message).startsWith("You may not add connections to the workspace this offer was made in")
            assertThat(errors.single().extensions["code"]).isEqualTo("ConnectionOfferForbidden")
        }
        assertThat(connections.findAll()).isEmpty()
        assertThat(requests.findAll().single().chosen).isNull()
        assertThat(told()).isEmpty()
    }

    /** A plugin whose tools need a kind of connection of its own, with an address of its own and one plain field. */
    private fun loadCards() = upload.upload(
        org.springframework.mock.web.MockMultipartFile(
            "file", "cards.js", "text/javascript",
            """
            export default class Cards extends OrknuxPlugin {
              id() { return 'cards'; }
              apiVersion() { return 1; }
              connectionTypes() {
                return [{
                  name: 'ankiconnect', label: 'AnkiConnect', defaultUrl: 'http://localhost:8765',
                  fields: [{ name: 'profile', label: 'Profile' }],
                }];
              }
            }
            """.trimIndent().toByteArray(),
        ),
        null, null,
    )

    @Test
    fun `a plugin's own kind of connection is offered, and created as that kind`() {
        // Not loaded, there is no such kind, and the ones there are get named.
        val anki = mapOf("type" to "cards/ankiconnect", "name" to "Anki", "why" to "To find your cards.", "settings" to mapOf("profile" to "Home"))
        assertThat(offer(anki).path("error").stringValue()).contains("cards/ankiconnect is not a kind of connection").contains("HTTP")

        loadCards()
        assertThat(offer(github + ("type" to "FTP")).path("error").stringValue()).contains("cards/ankiconnect (AnkiConnect)")
        assertThat(offer(anki + ("settings" to mapOf("deck" to "x"))).path("error").stringValue())
            .contains("deck is not a setting of an AnkiConnect connection").contains("profile")

        // By its label as well as by its id, and with no address, since it has one of its own.
        val answer = offer(anki + ("type" to "AnkiConnect"))
        assertThat(answer.path("error").isMissingNode).describedAs(answer.toString()).isTrue()
        val id = offered()
        graphQlTester.document(
            "{ sessionRequests(sessionId: $conversation) { question connectionOffer { type pluginType pluginLabel address integrationsUrl settings { name value } } } }",
        ).execute()
            .path("sessionRequests[0].question").entity(String::class.java).satisfies { assertThat(it).contains("the AnkiConnect connection Anki") }
            .path("sessionRequests[0].connectionOffer.type").entity(String::class.java).isEqualTo("HTTP")
            .path("sessionRequests[0].connectionOffer.pluginType").entity(String::class.java).isEqualTo("cards/ankiconnect")
            .path("sessionRequests[0].connectionOffer.pluginLabel").entity(String::class.java).isEqualTo("AnkiConnect")
            .path("sessionRequests[0].connectionOffer.address").valueIsNull()
            .path("sessionRequests[0].connectionOffer.integrationsUrl").entity(String::class.java)
            .satisfies { assertThat(it).contains("type=cards%2Fankiconnect") }
            .path("sessionRequests[0].connectionOffer.settings[*].value").entityList(String::class.java).contains("Home")

        // An interface from before this sends no kind; the offer's stands, or the plugin would refuse what was made.
        graphQlTester.document(
            "mutation { createOfferedConnection(id: $id, input: { workspaceId: $workspaceId, name: \"Anki\", type: HTTP, authType: NONE }) { outcome } }",
        ).execute().path("createOfferedConnection.outcome").entity(String::class.java).isEqualTo("Created Anki - granted to Helper")
        val made = connections.findAll().single()
        assertThat(made.pluginType).isEqualTo("cards/ankiconnect")
        assertThat(made.url).isEqualTo("http://localhost:8765")
        assertThat(told().single()).contains("Anki (cards/ankiconnect, id ${made.id})")
    }

    @Test
    fun `Dismiss tells the agent it was declined, and the options are not an answer`() {
        offer(github)
        val id = offered()
        graphQlTester.document("mutation { answerRequest(id: $id, option: \"create\") { chosen } }").execute()
            .errors().satisfy { assertThat(it).isNotEmpty() }

        graphQlTester.document("mutation { dismissRequest(id: $id) { chosen outcome } }").execute()
            .path("dismissRequest.chosen").entity(String::class.java).isEqualTo("dismissed")
            .path("dismissRequest.outcome").entity(String::class.java).isEqualTo("Dismissed")
        assertThat(told().single()).contains("alice dismissed your offer to set up GitHub; nothing was created")
        assertThat(connections.findAll()).isEmpty()
    }

    @Test
    fun `outside a chat the answer is a link to the Integrations page, filled in`() {
        val thread = recorder.open(workspaceId, "slack_", "1792930724.079399")
        val answer = offer(github, session = thread)
        val link = answer.path("link").stringValue()
        assertThat(link).matches("^https?://.+")
            .endsWith("/workspace/$workspaceId/integrations?connection=new&type=HTTP&name=GitHub&url=https%3A%2F%2Fapi.github.com&description=The%20repositories%20this%20team%20works%20in")
        assertThat(answer.path("note").stringValue()).contains("not an Orknux chat").contains("/agents/${agent.id}/settings")
        assertThat(answer.path("status").isMissingNode).isTrue()
        assertThat(requests.findAll()).isEmpty()
    }
}
