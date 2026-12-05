package io.mszymanski.orknux.server.feed

import com.sun.net.httpserver.HttpServer
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.agent.AgentType
import io.mszymanski.orknux.server.chat.BuiltInTools
import io.mszymanski.orknux.server.embedded.HttpToolPolicy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/**
 * `feed_read`, an agent reading any RSS or Atom feed through the feeds page's
 * own reader, against a feed served on the loopback.
 *
 * Pinned: the feed's title and its entries newest first, trimmed and limited;
 * `since` keeping only what is newer; a site's address followed to its feed,
 * and one typed without its scheme; something that is no feed, or a missing
 * address, refused in words; Admin Settings -> HTTP tools switched off
 * refusing it as it refuses `http_get`; and the tool being one of the
 * reaching built-ins - off for an agent until it is named.
 */
@SpringBootTest
class FeedReadToolTest(
    @Autowired val tool: FeedCapability,
    @Autowired val policy: HttpToolPolicy,
    @Autowired val mapper: ObjectMapper,
) {

    private lateinit var server: HttpServer
    private lateinit var base: String

    @BeforeEach
    fun serve() {
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        fun answer(path: String, type: String, body: () -> String) = server.createContext(path) { exchange ->
            val bytes = body().toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", type)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        answer("/feed.xml", "application/rss+xml") { FEED.replace("BASE", base) }
        answer("/plain", "text/html") { "<html><body>Nothing.</body></html>" }
        answer("/", "text/html") { """<html><head><link rel="alternate" type="application/rss+xml" href="/feed.xml"></head></html>""" }
        server.start()
        base = "http://${server.address.hostString}:${server.address.port}"
    }

    @AfterEach
    fun stop() {
        policy.setEnabled(true, "test")
        server.stop(0)
    }

    private fun read(arguments: Map<String, Any?>) = mapper.readTree(tool.run(FeedCapability.READ, mapper.writeValueAsString(arguments), 1, null))

    @Test
    fun `a feed is read, newest first, limited and trimmed`() {
        val answer = read(mapOf("url" to "$base/feed.xml", "limit" to 2))
        assertThat(answer.path("feed").asString()).isEqualTo("The Local Gazette")
        assertThat(answer.path("entries").values().map { it.path("title").asString() }.toList()).containsExactly("Ferry timetable changes", "Harbour reopens after storm")
        assertThat(answer.path("entries")[0].path("link").asString()).isEqualTo("$base/article/ferry")
        assertThat(answer.path("entries")[0].path("published").asString()).startsWith("2026-01-07T09:00")
        assertThat(answer.path("entries")[0].path("summary").asString()).hasSizeLessThanOrEqualTo(FeedCapability.SUMMARY).endsWith("…")
        assertThat(answer.path("more").asBoolean()).isTrue()
    }

    @Test
    fun `since keeps only what is newer`() {
        val answer = read(mapOf("url" to "$base/feed.xml", "since" to "2026-01-05T12:00:00Z"))
        assertThat(answer.path("entries").values().map { it.path("title").asString() }.toList()).containsExactly("Ferry timetable changes")
        assertThat(read(mapOf("url" to "$base/feed.xml", "since" to "2026-01-05")).path("entries").size()).isEqualTo(2)
        assertThat(read(mapOf("url" to "$base/feed.xml", "since" to "last week")).path("error").asString()).contains("is not a date")
    }

    @Test
    fun `a site's address and one typed without its scheme both find the feed`() {
        assertThat(read(mapOf("url" to "$base/")).path("url").asString()).isEqualTo("$base/feed.xml")
        assertThat(read(mapOf("url" to base.removePrefix("http://") + "/feed.xml")).path("feed").asString()).isEqualTo("The Local Gazette")
    }

    @Test
    fun `no feed, no address, and the HTTP tools switched off are refused in words`() {
        assertThat(read(mapOf("url" to "$base/plain")).path("error").asString()).contains("names no feed")
        assertThat(read(emptyMap()).path("error").asString()).contains("Give the url")
        policy.setEnabled(false, "test")
        assertThat(read(mapOf("url" to "$base/feed.xml")).path("error").asString()).isEqualTo(HttpToolPolicy.SWITCHED_OFF_SENTENCE)
    }

    @Test
    fun `it reaches outside, so an agent holds it only once it is named`() {
        val plain = Agent(workspaceId = 1, name = "a", type = AgentType.LLM)
        assertThat(BuiltInTools.reaches(FeedCapability.TOOL)).isTrue()
        assertThat(BuiltInTools.granted(plain, FeedCapability.TOOL)).isFalse()
        plain.tools = mutableListOf(FeedCapability.TOOL)
        assertThat(BuiltInTools.granted(plain, FeedCapability.TOOL)).isTrue()
        assertThat(tool.tools().single().readOnly).isTrue()
    }

    private companion object {
        val LONG = "The quay is open again after a week of repairs. ".repeat(20)
        val FEED = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0"><channel>
              <title>The Local Gazette</title><link>BASE/</link><description>News</description>
              <item><title>Harbour reopens after storm</title><link>BASE/article/harbour</link><guid>harbour-1</guid>
                <description>$LONG</description><pubDate>Mon, 05 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Ferry timetable changes</title><link>BASE/article/ferry</link><guid>ferry-1</guid>
                <description>$LONG</description><pubDate>Wed, 07 Jan 2026 09:00:00 GMT</pubDate></item>
              <item><title>Library extends its hours</title><link>BASE/article/library</link><guid>library-1</guid>
                <description>Open until nine.</description><pubDate>Sun, 04 Jan 2026 09:00:00 GMT</pubDate></item>
            </channel></rss>"""
    }
}
