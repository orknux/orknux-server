package io.mszymanski.orknux.server.integration

import com.slack.api.Slack
import com.slack.api.SlackConfig
import com.slack.api.bolt.request.RequestHeaders
import com.slack.api.bolt.request.builtin.EventRequest
import com.slack.api.model.event.AppHomeOpenedEvent
import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.connector.connection.SocketModeSockets
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * What stands between an event arriving and its handler. Issue #138.
 *
 * A socket's events are taken one at a time, and Bolt asks Slack's `auth.test`
 * again every ten minutes unless told not to - so a Slack too busy to answer
 * just then lost the events that were waiting on it.
 */
class SlackEventAuthTest {

    private val asked = AtomicInteger()

    @Volatile private var reachable = true
    private lateinit var api: HttpServer

    /** Slack says who the bot is while the app is built, and is too busy to once events arrive. */
    @BeforeEach
    fun slack() {
        api = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        api.createContext("/api/auth.test") { exchange ->
            asked.incrementAndGet()
            val up = reachable
            val bytes = (if (up) """{"ok":true,"user_id":"U0BOT0001","team_id":"T0TEAM001"}""" else "busy").toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (up) 200 else 429, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        api.start()
    }

    @AfterEach
    fun leave() = api.stop(0)

    @Test
    fun `Slack is asked who the bot is when the app starts, and not again`() {
        val config = SlackConfig().apply { methodsEndpointUrlPrefix = "http://${api.address.hostString}:${api.address.port}/api/" }
        val app = SocketModeSockets.boltApp("xoxb-not-a-real-token", Slack.getInstance(config))
        val opened = AtomicInteger()
        app.event(AppHomeOpenedEvent::class.java) { _, context ->
            opened.incrementAndGet()
            context.ack()
        }

        app.run(homeOpened())
        reachable = false
        asked.set(0)
        repeat(20) { app.run(homeOpened()) }

        // Ten minutes cannot be waited out here, so the lifetime is read as well: negative is for good.
        assertThat(app.config().authTestCacheExpirationMillis).isNegative()
        assertThat(opened.get()).describedAs("every event reached its handler").isEqualTo(21)
        assertThat(asked.get()).describedAs("auth.test calls for twenty events").isEqualTo(0)
    }

    private fun homeOpened() = EventRequest(
        """{"type":"event_callback","team_id":"T0TEAM001","api_app_id":"A0","event":{"type":"app_home_opened","user":"U0ADA0001","channel":"D0","tab":"home"}}""",
        RequestHeaders(emptyMap()),
    ).apply { isSocketMode = true }
}
