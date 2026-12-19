package io.mszymanski.orknux.server.client

import io.mszymanski.orknux.server.plugin.Marketplace
import io.mszymanski.orknux.server.security.WebProperties
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How a client is set up, as orknux-guide writes it: the steps Claude Code
 * carries out when a person pastes one line into it. Section 6 of
 * `docs/orknux-ai/client-releases.graphql`.
 *
 * The guide is content and changes faster than Orknux is released, so it is
 * asked of orknux.ai at most once an hour, never while somebody waits; this
 * jar carries its own copy, and whichever has the higher version is served. A
 * server that cannot reach orknux.ai - air-gapped, or orknux.ai not answering
 * the question yet - serves its own.
 */
@Service
class ClientGuides(
    private val marketplace: Marketplace,
    private val inBackground: (() -> Unit) -> Unit = { work -> Thread.ofVirtual().name("client-guide").start(work) },
    private val now: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val builtIn: Guide = parse(
        requireNotNull(javaClass.getResourceAsStream("/clients/claude-agent.md")) { "the built-in Claude Code guide is missing" }
            .readAllBytes().toString(StandardCharsets.UTF_8),
    )

    @Volatile private var fetched: Guide? = null
    @Volatile private var askedAt: Instant? = null
    private val asking = AtomicBoolean(false)

    /** The guide Claude Code follows, with [server] - this installation's own address - written in. */
    fun claudeAgent(server: String): String {
        val last = askedAt
        if (last == null || Duration.between(last, now()) >= EVERY) refresh()
        val newest = fetched?.takeIf { it.version > builtIn.version } ?: builtIn
        return newest.markdown.replace("{{server}}", server.trimEnd('/'))
    }

    private fun refresh() {
        if (!asking.compareAndSet(false, true)) return
        askedAt = now()
        inBackground {
            try {
                marketplace.clientGuide("CLAUDE", "AGENT")?.let { (version, markdown) -> fetched = Guide(version, markdown) }
            } catch (failure: Exception) {
                // Kept as it was: the last guide fetched, or the built-in one. Asked again within the hour.
                log.info("Could not ask orknux.ai for the Claude Code setup guide: {}", failure.message)
            } finally {
                asking.set(false)
            }
        }
    }

    data class Guide(val version: Int, val markdown: String)

    companion object {
        val EVERY: Duration = Duration.ofHours(1)

        /** A guide file as orknux-guide writes it: front matter with its version, then the Markdown. */
        fun parse(text: String): Guide {
            val plain = text.replace("\r\n", "\n")
            if (!plain.startsWith("---\n")) return Guide(0, plain)
            val end = plain.indexOf("\n---", 4).takeIf { it > 0 } ?: return Guide(0, plain)
            val version = plain.substring(4, end).lines().firstOrNull { it.startsWith("version:") }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            return Guide(version, plain.substring(end + 4).trimStart('\n'))
        }
    }
}

/**
 * The guide at an address a Claude Code session can read: public, because the
 * session has no Orknux sign-in, and harmless, because it holds no secret -
 * the pairing link travels in the line the person pastes.
 */
@RestController
class ClientGuideAPI(private val guides: ClientGuides, private val web: WebProperties) {

    @GetMapping(CLAUDE_SETUP_PATH)
    fun claude(request: HttpServletRequest): ResponseEntity<String> {
        // This installation as the reader reached it, where no address is configured.
        val server = web.baseUrl.trimEnd('/').ifEmpty {
            val port = request.serverPort
            val standard = (request.scheme == "http" && port == 80) || (request.scheme == "https" && port == 443)
            "${request.scheme}://${request.serverName}${if (standard) "" else ":$port"}${request.contextPath}"
        }
        return ResponseEntity.ok()
            .contentType(MediaType("text", "markdown", StandardCharsets.UTF_8))
            .header("Cache-Control", "no-cache")
            .body(guides.claudeAgent(server))
    }

    companion object {
        const val CLAUDE_SETUP_PATH = "/clients/claude/setup.md"
    }
}
