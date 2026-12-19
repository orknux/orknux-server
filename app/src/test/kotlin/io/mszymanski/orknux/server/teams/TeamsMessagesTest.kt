package io.mszymanski.orknux.server.teams

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.CheckOutcome
import io.mszymanski.orknux.connector.connection.ConnectionCredentials
import io.mszymanski.orknux.connector.connection.Delivery
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.TeamsBot
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.repository.findByIdOrNull
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import tools.jackson.databind.ObjectMapper
import java.net.InetSocketAddress
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A Teams bot: a connection holding its app id, tenant and secret; messages
 * Teams delivers believed only with Microsoft's signed token for this bot, and
 * raised as the same events a Slack message is; and an answer posted back as
 * the bot, with a token asked of its tenant, to where the message came from.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice", roles = ["ADMINS"])
class TeamsMessagesTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val inbound: TeamsMessagesAPI,
    @Autowired val credentials: ConnectionCredentials,
    @Autowired val router: ProxyRouter,
    @Autowired val mapper: ObjectMapper,
) {

    private var workspaceId = 0L
    private var connectionId = 0L

    @BeforeEach
    fun prepare() {
        TestTeamsKeys.RAISED.clear()
        TestTeamsKeys.ASKED.clear()
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "teams-${System.nanoTime()}")).id)
        connectionId = graphQlTester.document(
            """mutation { createWorkspaceConnection(input: {
                 workspaceId: $workspaceId, name: "Bot", type: TEAMS, clientId: "$APP", tenantId: "$TENANT", secret: "the client secret"
               }) { id clientId tenantId url } }""",
        ).execute()
            .path("createWorkspaceConnection.tenantId").entity(String::class.java).isEqualTo(TENANT)
            .path("createWorkspaceConnection.url").entity(String::class.java).isEqualTo("https://api.botframework.com")
            .path("createWorkspaceConnection.id").entity(Long::class.java).get()
        assertThat(connections.findByIdOrNull(connectionId)?.configured).describedAs("an app id, a tenant and a secret is a bot").isTrue()
    }

    private fun token(issuer: String = "https://api.botframework.com", audience: String = APP, serviceUrl: String? = SERVICE): String =
        SignedJWT(
            JWSHeader(JWSAlgorithm.RS256),
            JWTClaimsSet.Builder().issuer(issuer).audience(audience).expirationTime(Date(System.currentTimeMillis() + 60_000))
                .notBeforeTime(Date(System.currentTimeMillis() - 1000))
                .apply { if (serviceUrl != null) claim("serviceurl", serviceUrl) }
                .build(),
        ).apply { sign(RSASSASigner(TestTeamsKeys.PAIR.private)) }.serialize()

    private fun activity(kind: String = "personal", text: String = "hello there", mentioned: Boolean = false) = mapper.writeValueAsString(
        mapOf(
            "type" to "message", "id" to "1700000000001", "serviceUrl" to SERVICE, "text" to text,
            "from" to mapOf("id" to "29:user", "name" to "Ada Lovelace", "aadObjectId" to "aad-ada"),
            "recipient" to mapOf("id" to "28:$APP", "name" to "Orknux"),
            "conversation" to mapOf("id" to "a:conversation", "conversationType" to kind, "tenantId" to TENANT),
            "entities" to if (mentioned) listOf(mapOf("type" to "mention", "text" to "<at>Orknux</at>", "mentioned" to mapOf("id" to "28:$APP"))) else emptyList(),
        ),
    )

    private fun heard(count: Int): List<io.mszymanski.orknux.connector.connection.IncomingEvent> {
        val until = System.currentTimeMillis() + 5_000
        while (TestTeamsKeys.RAISED.size < count && System.currentTimeMillis() < until) Thread.sleep(20)
        return TestTeamsKeys.RAISED.filter { it.connectionId == connectionId }
    }

    @Test
    fun `a direct message with Microsoft's token for this bot is a message and a mention, and says where to answer`() {
        val answered = inbound.receive(connectionId, "Bearer ${token()}", activity())
        assertThat(answered.statusCode.value()).isEqualTo(200)
        val events = heard(2)
        assertThat(events.map { it.action }).containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.MENTION)
        val event = events.first()
        assertThat(event.workspaceId).isEqualTo(workspaceId)
        assertThat(event.text).isEqualTo("hello there")
        assertThat(event.context).containsEntry("channel", "a:conversation").containsEntry("threadTs", "1700000000001")
            .containsEntry("user", "aad-ada").containsEntry("userName", "Ada Lovelace").containsEntry("channelType", "personal")
        assertThat(TestTeamsKeys.ASKED).containsExactly(TeamsMessagesAPI.BOT_FRAMEWORK_KEYS)
        // Where answers go is where Teams sent it from.
        assertThat(connections.findByIdOrNull(connectionId)?.url).isEqualTo(SERVICE)
    }

    @Test
    fun `in a channel it is a mention only when the bot is mentioned, and the mention is taken out of what was said`() {
        inbound.receive(connectionId, "Bearer ${token()}", activity(kind = "channel", text = "<at>Orknux</at> what broke?", mentioned = true))
        val events = heard(2)
        assertThat(events.map { it.action }).containsExactlyInAnyOrder(IncomingAction.MESSAGE, IncomingAction.MENTION)
        assertThat(events.first().text).describedAs("the bot's own mention is not part of what was said").isEqualTo("what broke?")

        TestTeamsKeys.RAISED.clear()
        inbound.receive(connectionId, "Bearer ${token()}", activity(kind = "channel", text = "talking among ourselves"))
        assertThat(heard(1).map { it.action }).containsExactly(IncomingAction.MESSAGE)
    }

    @Test
    fun `a token for another bot, from another issuer, for another address, or none at all, is refused and raises nothing`() {
        val refused = listOf(
            token(audience = "some-other-bot"),
            token(issuer = "https://evil.example.com"),
            token(serviceUrl = "https://smba.trafficmanager.net/elsewhere/"),
            "not a token",
        )
        refused.forEach { bad ->
            assertThat(inbound.receive(connectionId, "Bearer $bad", activity()).statusCode.value()).describedAs(bad.take(20)).isEqualTo(401)
        }
        assertThat(inbound.receive(connectionId, null, activity()).statusCode.value()).isEqualTo(401)
        Thread.sleep(200)
        assertThat(TestTeamsKeys.RAISED).isEmpty()
        assertThat(connections.findByIdOrNull(connectionId)?.url).describedAs("nothing unproven moves where answers go").isEqualTo("https://api.botframework.com")
    }

    @Test
    fun `a token from the bot's own tenant is checked against that tenant's keys`() {
        assertThat(inbound.receive(connectionId, "Bearer ${token(issuer = "https://login.microsoftonline.com/$TENANT/v2.0", serviceUrl = null)}", activity()).statusCode.value())
            .isEqualTo(200)
        assertThat(TestTeamsKeys.ASKED).containsExactly("https://login.microsoftonline.com/$TENANT/discovery/v2.0/keys")
        // Another tenant's is not this bot's.
        assertThat(inbound.receive(connectionId, "Bearer ${token(issuer = "https://login.microsoftonline.com/another/v2.0", serviceUrl = null)}", activity()).statusCode.value())
            .isEqualTo(401)
    }

    @Test
    fun `an answer is posted as the bot, with a token from its tenant, into the conversation it answers`() {
        val posted = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/$TENANT/oauth2/v2.0/token") { exchange ->
                posted.add("token " + exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val body = """{"access_token":"bot-token","expires_in":3600}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
            createContext("/v3/conversations/") { exchange ->
                posted.add("${exchange.requestURI.rawPath} ${exchange.requestHeaders.getFirst("Authorization")} " + exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val body = """{"id":"reply-1"}""".toByteArray()
                exchange.sendResponseHeaders(201, body.size.toLong()); exchange.responseBody.use { it.write(body) }
            }
            start()
        }
        try {
            val local = "http://127.0.0.1:${server.address.port}"
            val bot = TeamsBot(credentials, router, mapper, loginUrl = local)
            val connection = requireNotNull(connections.findByIdOrNull(connectionId))

            assertThat(bot.send(connection, "a:conversation", "Not yet", null)).isInstanceOf(Delivery.NotPossible::class.java)
            assertThat(bot.check(connection).outcome).isEqualTo(CheckOutcome.CONNECTED)

            connection.url = local
            val sent = bot.send(connection, "a:conversation", "It was the cache.", "1700000000001")
            assertThat(sent).isEqualTo(Delivery.Sent("a:conversation", "reply-1"))
            assertThat(posted.first()).contains("grant_type=client_credentials").contains("client_id=$APP")
                .contains("scope=https%3A%2F%2Fapi.botframework.com%2F.default")
            assertThat(posted.last()).startsWith("/v3/conversations/a%3Aconversation/activities/1700000000001 Bearer bot-token ")
                .contains("\"text\":\"It was the cache.\"").contains("\"replyToId\":\"1700000000001\"")
        } finally {
            server.stop(0)
        }
    }

    private companion object {
        const val APP = "2c1a2b3c-1111-2222-3333-444455556666"
        const val TENANT = "9d2f0000-aaaa-bbbb-cccc-000000000001"
        const val SERVICE = "https://smba.trafficmanager.net/emea/"
    }
}
