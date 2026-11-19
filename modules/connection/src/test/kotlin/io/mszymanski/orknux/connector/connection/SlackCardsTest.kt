package io.mszymanski.orknux.connector.connection

import com.slack.api.model.Message
import com.slack.api.util.json.GsonFactory
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * An app's message read as what it says, not as its notification line.
 *
 * Built from JSON the way Slack sends it, through the SDK's own parser, so the
 * block classes are the ones a real answer turns into.
 */
class SlackCardsTest {

    private val gson = GsonFactory.createSnakeCase()

    private fun said(json: String): String {
        val message = gson.fromJson(json, Message::class.java)
        return SlackCards.said(message.text, message.attachments, message.blocks)
    }

    @Test
    fun `an alert's attachment is said with its title, fields and buttons`() {
        val text = said(
            """
            {"type":"message","text":"","attachments":[{
              "fallback":"New alert: #4211 Disk full on db-1",
              "color":"#d00000",
              "title":"#4211: Disk full on db-1",
              "title_link":"https://acme.app.opsgenie.com/alert/detail/abc",
              "text":"/var is at 98%",
              "fields":[{"title":"Priority","value":"P1","short":true},{"title":"Tags","value":"db, prod","short":true}],
              "footer":"Opsgenie",
              "blocks":[{"type":"actions","elements":[
                {"type":"button","text":{"type":"plain_text","text":"Acknowledge"},"value":"ack"},
                {"type":"button","text":{"type":"plain_text","text":"Close"},"value":"close"}]}]
            }]}
            """,
        )

        assertThat(text).isEqualTo(
            """
            *#4211: Disk full on db-1* (https://acme.app.opsgenie.com/alert/detail/abc)
            /var is at 98%
            Priority: P1
            Tags: db, prod
            Buttons: [Acknowledge] [Close]
            Opsgenie
            """.trimIndent(),
        )
    }

    @Test
    fun `a poll's options come after its question, and a repeated line is said once`() {
        val text = said(
            """
            {"type":"message","text":"Where do we eat?","blocks":[
              {"type":"section","text":{"type":"mrkdwn","text":"Where do we eat?"}},
              {"type":"section","text":{"type":"mrkdwn","text":":one: Pizza"},
               "accessory":{"type":"button","text":{"type":"plain_text","text":"Vote"},"value":"1"}},
              {"type":"section","text":{"type":"mrkdwn","text":":two: Sushi"},
               "accessory":{"type":"button","text":{"type":"plain_text","text":"Vote"},"value":"2"}},
              {"type":"context","elements":[{"type":"mrkdwn","text":"Poll by Polly"}]}
            ]}
            """,
        )

        assertThat(text).isEqualTo("Where do we eat?\n\n:one: Pizza\nButtons: [Vote]\n:two: Sushi\nPoll by Polly")
    }

    @Test
    fun `a person's own message reads exactly as its text`() {
        val text = said(
            """
            {"type":"message","text":"hello <@U1>","blocks":[{"type":"rich_text","block_id":"x","elements":[
              {"type":"rich_text_section","elements":[{"type":"text","text":"hello "},{"type":"user","user_id":"U1"}]}]}]}
            """,
        )

        assertThat(text).isEqualTo("hello <@U1>")
    }

    @Test
    fun `a header, a menu and an attachment with only a fallback`() {
        val text = said(
            """
            {"type":"message","text":"","blocks":[
              {"type":"header","text":{"type":"plain_text","text":"Quiz"}},
              {"type":"actions","elements":[{"type":"static_select","placeholder":{"type":"plain_text","text":"Pick"},
                "options":[{"text":{"type":"plain_text","text":"Paris"},"value":"p"},{"text":{"type":"plain_text","text":"Rome"},"value":"r"}]}]}
            ],"attachments":[{"fallback":"Build 12 passed"}]}
            """,
        )

        assertThat(text).isEqualTo("*Quiz*\nOptions: Paris · Rome\nBuild 12 passed")
    }
}
