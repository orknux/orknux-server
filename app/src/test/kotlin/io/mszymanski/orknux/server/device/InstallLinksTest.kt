package io.mszymanski.orknux.server.device

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * Where the Chrome extension is installed from: orknux.ai's link, asked at most
 * hourly and never while somebody waits; its redirect where orknux.ai has not
 * heard of the question or cannot be reached; an administrator's own where set.
 */
class InstallLinksTest {

    private val store = "https://chromewebstore.google.com/detail/orknux/ccfilpkddbechjpdehifabnefgffligm"
    private var clock = Instant.parse("2026-12-16T21:00:00Z")
    private var asked = 0

    /** Run at once, so a test reads what the background question found. */
    private fun links(pinned: String = "", answer: () -> String?) =
        InstallLinks({ client -> asked++; assertThat(client).isEqualTo("CHROME"); answer() }, pinned, { it() }, { clock })

    @Test
    fun `orknux_ai's link is handed out, and asked again only after an hour`() {
        var held = store
        val links = links { held }
        assertThat(links.chrome()).isEqualTo(store)
        held = "https://example.com/elsewhere"
        clock = clock.plus(Duration.ofMinutes(59))
        assertThat(links.chrome()).isEqualTo(store)
        assertThat(asked).isEqualTo(1)
        clock = clock.plus(Duration.ofMinutes(2))
        links.chrome()
        assertThat(links.chrome()).describedAs("changed on orknux.ai, followed here").isEqualTo("https://example.com/elsewhere")
        assertThat(asked).isEqualTo(2)
    }

    @Test
    fun `an orknux_ai that has not heard of the question is its own redirect`() {
        assertThat(links { null }.chrome()).isEqualTo(InstallLinks.FALLBACK_CHROME)
    }

    @Test
    fun `an orknux_ai that cannot be reached leaves the last link known`() {
        var down = false
        val links = links { if (down) error("unreachable") else store }
        assertThat(links.chrome()).isEqualTo(store)
        down = true
        clock = clock.plus(Duration.ofHours(2))
        assertThat(links.chrome()).isEqualTo(store)
        assertThat(links { error("unreachable") }.chrome()).isEqualTo(InstallLinks.FALLBACK_CHROME)
    }

    @Test
    fun `a link that is not https is not handed out`() {
        assertThat(links { "javascript:alert(1)" }.chrome()).isEqualTo(InstallLinks.FALLBACK_CHROME)
    }

    @Test
    fun `an administrator's own link wins, and nothing is asked`() {
        assertThat(links("https://chrome.internal.example/orknux") { store }.chrome()).isEqualTo("https://chrome.internal.example/orknux")
        assertThat(asked).isZero()
    }
}
