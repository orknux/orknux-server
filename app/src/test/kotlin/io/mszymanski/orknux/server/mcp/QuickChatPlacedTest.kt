package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ChatTurn
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * One conversation follows a person from page to page. Asked "what do I see here?" on a document after a
 * history about the feeds, the model answered about the feeds: the page was only in the system turn, and the
 * history outweighed it. The newest question carries the page it was asked on beside itself.
 */
class QuickChatPlacedTest {

    @Test
    fun `the newest question says which page it was asked on, and the earlier ones are left as they were`() {
        val said = listOf(
            ChatTurn("user", "what feeds do I have?"),
            ChatTurn("assistant", "Nineteen sources."),
            ChatTurn("user", "what do I see here?"),
        )
        val placed = QuickChat.placed(said, PageContext("Documents", "/workspace/1/design/documents/7"))

        assertThat(placed[0].content).isEqualTo("what feeds do I have?")
        assertThat(placed[1].content).isEqualTo("Nineteen sources.")
        assertThat(placed[2].content).isEqualTo("what do I see here?\n\n[Asked on Documents (/workspace/1/design/documents/7)]")
        assertThat(QuickChat.pageParagraph(PageContext("Documents", "/workspace/1/design/documents/7"), null))
            .contains("Earlier questions in this conversation may have been asked on other pages")
    }

    @Test
    fun `with no page the conversation is sent as it was said`() {
        val said = listOf(ChatTurn("user", "hello"))
        assertThat(QuickChat.placed(said, null)).isEqualTo(said)
    }
}
