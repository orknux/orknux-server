package io.mszymanski.orknux.server.device

import io.mszymanski.orknux.server.plugin.Marketplace
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where a person installs the Orknux extension for Chrome: the link orknux.ai
 * holds for it now - the Chrome Web Store listing - which an orknux.ai
 * administrator can change at any time without a release here. See section 5
 * of `docs/orknux-ai/client-releases.graphql`.
 *
 * Asked at most once an hour, and never while somebody waits: the link handed
 * out is always the last one known, and a stale one starts a fresh question in
 * the background. Where orknux.ai has not heard of the question, cannot be
 * reached, or this installation has no marketplace, it is orknux.ai's own
 * redirect, which needs nothing asked. An administrator's
 * `ORKNUX_CHROME_INSTALL_URL` wins over all of it, and then nothing is asked.
 */
@Service
class ClientInstalls(
    marketplace: Marketplace,
    @Value("\${orknux.clients.chrome-install-url:}") pinned: String,
) {
    private val links = InstallLinks({ marketplace.clientInstall(it) }, pinned)

    /** The link to install the Chrome extension, as a person is handed it. */
    fun chrome(): String = links.chrome()
}

/** [ClientInstalls]' rule, apart from the marketplace it asks, so a test can ask a function instead. */
class InstallLinks(
    /** orknux.ai's `clientInstall` for a client kind: its installUrl, or null where it has not heard of the question. Throws where it cannot be asked. */
    private val ask: (String) -> String?,
    pinned: String,
    private val inBackground: (() -> Unit) -> Unit = { work -> Thread.ofVirtual().name("client-install-link").start(work) },
    private val now: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pinned = pinned.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") }

    @Volatile private var known: String? = null
    @Volatile private var askedAt: Instant? = null
    private val asking = AtomicBoolean(false)

    fun chrome(): String {
        pinned?.let { return it }
        val last = askedAt
        if (last == null || Duration.between(last, now()) >= EVERY) refresh()
        return known ?: FALLBACK_CHROME
    }

    private fun refresh() {
        if (!asking.compareAndSet(false, true)) return
        askedAt = now()
        inBackground {
            try {
                ask(CHROME)?.takeIf { it.startsWith("https://") }?.let { known = it }
            } catch (failure: Exception) {
                // Kept as it was: the last link known, or the redirect. Asked again within the hour.
                log.info("Could not ask orknux.ai where the Chrome extension is installed from: {}", failure.message)
            } finally {
                asking.set(false)
            }
        }
    }

    companion object {
        const val CHROME = "CHROME"

        /** orknux.ai's own redirect to wherever the link is now; needs no question asked. */
        const val FALLBACK_CHROME = "https://orknux.ai/install/chrome"

        val EVERY: Duration = Duration.ofHours(1)
    }
}
