package io.mszymanski.orknux.server.slack

import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.server.workspace.WorkspaceAuditRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.graphql.test.autoconfigure.tester.AutoConfigureGraphQlTester
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.graphql.test.tester.ExecutionGraphQlServiceTester
import org.springframework.security.test.context.support.WithMockUser
import java.time.OffsetDateTime

/**
 * A Slack account linked to an Orknux one: a code made by somebody signed in
 * here, sent from the Slack account in a direct message to the bot. Neither
 * half alone links anything.
 */
@SpringBootTest
@AutoConfigureGraphQlTester
@WithMockUser(username = "alice")
class SlackLinkTest(
    @Autowired val graphQlTester: ExecutionGraphQlServiceTester,
    @Autowired val listener: SlackLinkListener,
    @Autowired val links: SlackLinkRepository,
    @Autowired val codes: SlackLinkCodeRepository,
    @Autowired val audit: WorkspaceAuditRepository,
) {

    @AfterEach
    fun clean() {
        links.deleteAll()
        codes.deleteAll()
        audit.deleteAll()
    }

    private fun start(): String = graphQlTester.document("mutation { startSlackLink { code expiresAt message } }").execute()
        .path("startSlackLink.message").entity(String::class.java).get()

    private fun said(text: String, channel: String = "D0123ABCD", channelType: String? = "im", user: String = "U0ALICE01") =
        IncomingEvent(
            connectionId = 999_999,
            workspaceId = 1,
            action = IncomingAction.MESSAGE,
            text = text,
            context = buildMap {
                put("channel", channel)
                put("user", user)
                put("slackWorkspaceId", "T0TEAM001")
                channelType?.let { put("channelType", it) }
            },
        )

    @Test
    fun `a code sent in a direct message links the Slack account that sent it, once`() {
        val message = start()
        assertThat(message).matches("link [A-Z2-9]{8}")

        listener.onIncomingEvent(said(message))
        val linked = links.findAll().single()
        assertThat(linked.userId).isEqualTo("alice")
        assertThat(linked.slackTeamId).isEqualTo("T0TEAM001")
        assertThat(linked.slackUserId).isEqualTo("U0ALICE01")
        assertThat(codes.findAll()).describedAs("a code is spent by being used").isEmpty()
        assertThat(audit.findAll().map { it.message }).anyMatch { it.startsWith("Slack account") && it.endsWith("linked to alice") }

        graphQlTester.document("query { mySlackLinks { id slackUserId } }").execute()
            .path("mySlackLinks[0].slackUserId").entity(String::class.java).isEqualTo("U0ALICE01")

        // Sent again, it links nothing more: it was spent.
        listener.onIncomingEvent(said(message, user = "U0SOMEONE"))
        assertThat(links.findAll()).hasSize(1)
    }

    @Test
    fun `written loosely it still links - lower case, a dash, a bang in front`() {
        val code = start().removePrefix("link ")
        listener.onIncomingEvent(said("!link ${code.take(4).lowercase()}-${code.drop(4).lowercase()}"))
        assertThat(links.findAll()).hasSize(1)
    }

    @Test
    fun `a code in a channel is not heard, and is not spent`() {
        val message = start()
        listener.onIncomingEvent(said(message, channel = "C0PUBLIC1", channelType = "channel"))
        listener.onIncomingEvent(said(message, channel = "G0PRIVATE", channelType = "group"))
        assertThat(links.findAll()).isEmpty()
        assertThat(codes.findAll()).hasSize(1)
        assertThat(SlackLinkMessages.claims(said(message, channel = "C0PUBLIC1", channelType = "channel"))).isFalse()
        // In a direct message it is the link listener's, and no workflow's.
        assertThat(SlackLinkMessages.claims(said(message))).isTrue()
        // Nor is a Teams personal chat a Slack direct message.
        assertThat(SlackLinkMessages.claims(said(message).copy(context = said(message).context + ("source" to "teams")))).isFalse()
    }

    @Test
    fun `an expired or unknown code links nothing`() {
        start()
        val held = codes.findAll().single()
        codes.delete(held)
        codes.save(SlackLinkCode(held.codeHash, held.userId, OffsetDateTime.now().minusMinutes(1)))
        listener.onIncomingEvent(said("link ABCDEFGH"))
        assertThat(links.findAll()).isEmpty()
    }

    @Test
    fun `a new code replaces the one before, and unlinking takes only one's own`() {
        val first = start()
        val second = start()
        listener.onIncomingEvent(said(first))
        assertThat(links.findAll()).describedAs("the first code was replaced").isEmpty()
        listener.onIncomingEvent(said(second))
        val id = links.findAll().single().id

        links.save(SlackLink(userId = "bob", slackTeamId = "T0TEAM001", slackUserId = "U0BOB0001"))
        val bobs = links.findAll().single { it.userId == "bob" }.id
        graphQlTester.document("mutation(\$id: ID!) { unlinkSlack(id: \$id) }").variable("id", bobs).execute()
            .path("unlinkSlack").entity(Boolean::class.java).isEqualTo(false)
        graphQlTester.document("mutation(\$id: ID!) { unlinkSlack(id: \$id) }").variable("id", id).execute()
            .path("unlinkSlack").entity(Boolean::class.java).isEqualTo(true)
        assertThat(links.findAll().map { it.userId }).containsExactly("bob")
        assertThat(audit.findAll().map { it.message }).anyMatch { it.contains("unlinked from alice") }
    }
}
