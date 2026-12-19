package io.mszymanski.orknux.server.client

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.web.client.RestClient

/**
 * The guide Claude Code follows to set the channel up: served to anybody, since
 * the session reading it has no sign-in, with this server's own address
 * written in, and nothing in double braces left for Claude to puzzle over.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ClientGuidesTest(@LocalServerPort private val port: Int) {

    @Test
    fun `the setup guide is public, names this server, and keeps no placeholder`() {
        val answer = RestClient.create("http://localhost:$port").get().uri(ClientGuideAPI.CLAUDE_SETUP_PATH)
            .retrieve().toEntity(String::class.java)
        assertThat(answer.statusCode.value()).isEqualTo(200)
        assertThat(answer.headers.contentType.toString()).startsWith("text/markdown")
        val text = answer.body.orEmpty()
        assertThat(text).startsWith("# Set up Orknux in Claude Code")
        assertThat(text).containsPattern("ORKNUX_URL=https?://[^\\s{]+").contains("plugin:orknux@orknux", "orknux-claude")
        assertThat(text).doesNotContain("{{", "version:")
    }

    @Test
    fun `a guide's front matter gives its version, and the text starts after it`() {
        val guide = ClientGuides.parse("---\nversion: 7\nclient: CLAUDE\n---\n# Hello\n")
        assertThat(guide.version).isEqualTo(7)
        assertThat(guide.markdown).isEqualTo("# Hello\n")
        assertThat(ClientGuides.parse("# No front matter").version).isEqualTo(0)
    }
}
