package io.mszymanski.orknux.server.ui

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.client.RestClient
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The interface served by the server, nobody signed in. Issue #585.
 *
 * A stand-in bundle sits at `static/` on the test classpath, where `-Pwith-ui`
 * puts the real one. What these pin is the part nginx used to do: the files, a
 * route of the page answered with the page, the caching - and that none of it
 * leaks into the paths the server answers itself.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InterfaceResourcesTest(@LocalServerPort private val port: Int) {

    private val client = RestClient.builder()
        .baseUrl("http://localhost:$port")
        .defaultStatusHandler({ true }, { _, _ -> })
        .build()

    private fun get(path: String): ResponseEntity<String> =
        client.get().uri(path).retrieve().toEntity(String::class.java)

    @Test
    fun `the page loads before anybody has signed in, and is never cached`() {
        val page = get("/")

        assertThat(page.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(page.body).contains("Orknux test bundle")
        assertThat(page.headers.getFirst(HttpHeaders.CACHE_CONTROL)).contains("no-cache")
    }

    @Test
    fun `a route the page draws is answered with the page`() {
        val route = get("/workspace/9/tasks/28")

        assertThat(route.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(route.body).contains("Orknux test bundle")
    }

    @Test
    fun `a file of the bundle is served as itself, and a hashed asset is kept for a year`() {
        val asset = get("/assets/app-3f2a.js")
        val icon = get("/favicon.svg")

        assertThat(asset.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(asset.body).contains("bundle")
        assertThat(asset.headers.getFirst(HttpHeaders.CACHE_CONTROL)).contains("max-age=31536000").contains("immutable")
        // Starts with, because a Windows checkout ends the line differently.
        assertThat(icon.body).startsWith("icon")
    }

    /**
     * The build writes a `.br` and a `.gz` beside each script, and a browser that
     * accepts one is sent it - the same bytes the build wrote, labelled - while
     * one that accepts neither still gets the file itself. `Vary` is what keeps
     * a cache between the two from handing one browser's answer to the other.
     */
    @Test
    fun `an asset is sent compressed as the build wrote it, to a browser that accepts it`() {
        /*
         * The JDK's client, because it decodes nothing by itself: the RestClient
         * here unpacks a gzip answer and drops its Content-Encoding on the way,
         * which hides exactly what this is about.
         */
        val http = HttpClient.newHttpClient()
        fun fetch(encoding: String): HttpResponse<ByteArray> =
            http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:$port/assets/app-3f2a.js")).header(HttpHeaders.ACCEPT_ENCODING, encoding).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )

        fun file(name: String): ByteArray = javaClass.getResourceAsStream("/static/assets/$name")!!.use { it.readAllBytes() }
        fun HttpResponse<ByteArray>.header(name: String): String? = headers().firstValue(name).orElse(null)

        // gzip first, as every browser lists them: brotli is still chosen.
        val brotli = fetch("gzip, deflate, br, zstd")
        val gzip = fetch("gzip, deflate")
        val plain = fetch("identity")

        assertThat(brotli.header(HttpHeaders.CONTENT_ENCODING)).isEqualTo("br")
        assertThat(brotli.body()).isEqualTo(file("app-3f2a.js.br"))
        assertThat(gzip.header(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip")
        assertThat(gzip.body()).isEqualTo(file("app-3f2a.js.gz"))
        assertThat(plain.header(HttpHeaders.CONTENT_ENCODING)).isNull()
        assertThat(String(plain.body())).contains("bundle")

        listOf(brotli, gzip).forEach {
            assertThat(it.headers().allValues(HttpHeaders.VARY).joinToString(",")).containsIgnoringCase("Accept-Encoding")
            // Still a script, not a download of something called .br.
            assertThat(it.header(HttpHeaders.CONTENT_TYPE)).startsWith("text/javascript")
            assertThat(it.header(HttpHeaders.CACHE_CONTROL)).contains("immutable")
        }
    }

    @Test
    fun `a missing asset is a 404, not the page`() {
        assertThat(get("/assets/gone-0000.js").statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `the server's own paths are still the server's, and still ask who is calling`() {
        val api = get("/api/workspaces/nothing-here")
        val graphql = get("/graphql")
        val actuator = get("/actuator/env")

        listOf(api, graphql, actuator).forEach {
            assertThat(it.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
            assertThat(it.body.orEmpty()).doesNotContain("Orknux test bundle")
        }
    }

    /**
     * What nginx's mime.types used to say for each kind of file the bundle holds.
     * A font served as octet-stream still loads in most browsers and is refused
     * by the strict ones; a stylesheet served as text/plain is ignored outright.
     */
    @Test
    fun `every kind of file in the bundle is served as what it is`() {
        fun type(path: String) = get(path).headers.contentType?.let { "${it.type}/${it.subtype}" }

        assertThat(type("/")).isEqualTo("text/html")
        assertThat(type("/assets/app-3f2a.js")).isEqualTo("text/javascript")
        assertThat(type("/assets/index-77aa.css")).isEqualTo("text/css")
        assertThat(type("/assets/font-9c1d.woff2")).isEqualTo("font/woff2")
        assertThat(type("/assets/font-9c1d.woff")).isEqualTo("font/woff")
        assertThat(type("/screens/chat.png")).isEqualTo("image/png")
        assertThat(type("/favicon.svg")).isEqualTo("image/svg+xml")
    }

    /** What an uptime monitor or a load balancer asks with. */
    @Test
    fun `a HEAD for the page is answered like its GET, without a body`() {
        val head = client.head().uri("/").retrieve().toBodilessEntity()

        assertThat(head.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(head.headers.contentType.toString()).startsWith("text/html")
    }

    @Test
    fun `routes the page draws with odd shapes are still the page`() {
        listOf(
            "/workspace/9/",
            "/workspace/9/files/report.v2.pdf",
            "/apiary",
            "/graphqlish/thing",
            "/workspace/9/issues?status=OPEN#comments",
            "/index.html",
        ).forEach { path ->
            val answer = get(path)
            assertThat(answer.statusCode).describedAs(path).isEqualTo(HttpStatus.OK)
            assertThat(answer.body).describedAs(path).contains("Orknux test bundle")
        }
    }

    @Test
    fun `a path climbing out of the bundle is refused`() {
        listOf("/assets/../application.yml", "/%2e%2e/application.yml", "/assets/%2e%2e/%2e%2e/application.yml").forEach { path ->
            val answer = client.get().uri(java.net.URI.create("http://localhost:$port$path")).retrieve().toEntity(String::class.java)
            assertThat(answer.body.orEmpty()).describedAs(path).doesNotContain("spring:").doesNotContain("datasource")
        }
    }

    @Test
    fun `only a GET is answered with the page`() {
        val posted = client.post().uri("/workspace/9").retrieve().toEntity(String::class.java)

        assertThat(posted.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(posted.body.orEmpty()).doesNotContain("Orknux test bundle")
    }
}
