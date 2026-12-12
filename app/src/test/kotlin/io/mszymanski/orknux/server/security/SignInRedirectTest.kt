package io.mszymanski.orknux.server.security

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.web.client.RestClient
import java.net.http.HttpClient

/**
 * A person signed out who opens an address the server answers itself - a hosted
 * report at `/api/artifacts/18/preview` - is sent to sign in and back, and a
 * call is still answered 401. Over the real port, because which filter answers
 * is the question.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SignInRedirectTest(@LocalServerPort val port: Int) {

    private val client = RestClient.builder()
        .baseUrl("http://localhost:$port")
        .requestFactory(JdkClientHttpRequestFactory(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()))
        .defaultStatusHandler({ true }, { _, _ -> })
        .build()

    @Test
    fun `a browser opening a hosted page is sent to sign in, carrying where it was going`() {
        val answer = client.get().uri("/api/artifacts/18/preview?x=1")
            .header("Sec-Fetch-Mode", "navigate").header(HttpHeaders.ACCEPT, "text/html,application/xhtml+xml")
            .retrieve().toBodilessEntity()

        assertThat(answer.statusCode).isEqualTo(HttpStatus.FOUND)
        assertThat(answer.headers.location.toString()).endsWith("/login?from=/api/artifacts/18/preview?x%3D1")
    }

    @Test
    fun `an old browser asking for HTML is sent too`() {
        val answer = client.get().uri("/api/artifacts/18/preview").header(HttpHeaders.ACCEPT, "text/html").retrieve().toBodilessEntity()
        assertThat(answer.statusCode).isEqualTo(HttpStatus.FOUND)
    }

    @Test
    fun `a call is still answered 401`() {
        val fetched = client.get().uri("/api/artifacts/18/preview")
            .header("Sec-Fetch-Mode", "cors").header(HttpHeaders.ACCEPT, "text/html").retrieve().toBodilessEntity()
        val plain = client.get().uri("/api/artifacts/18/preview").header(HttpHeaders.ACCEPT, "*/*").retrieve().toBodilessEntity()
        val posted = client.post().uri("/graphql").header(HttpHeaders.ACCEPT, "text/html").body("{}").retrieve().toBodilessEntity()

        assertThat(fetched.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(plain.statusCode).isEqualTo(HttpStatus.UNAUTHORIZED)
        assertThat(posted.statusCode).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN)
    }
}
