package io.mszymanski.orknux.connector.connection

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** What a Kafka connection's URL field may say, and what each spelling becomes. */
class KafkaAddressTest {

    private fun parsed(url: String, signsIn: Boolean = false) = KafkaAddress.parse(url, signsIn).getOrThrow()

    private fun refused(url: String, signsIn: Boolean = false): String =
        KafkaAddress.parse(url, signsIn).exceptionOrNull()?.message ?: error("$url was accepted")

    @Test
    fun `bare brokers are plaintext without a login and SASL_SSL with one`() {
        assertThat(parsed("b1:9092, b2:9092")).isEqualTo(KafkaAddress("PLAINTEXT", listOf("b1:9092", "b2:9092"), "PLAIN"))
        assertThat(parsed("b1:9093", signsIn = true).protocol).isEqualTo("SASL_SSL")
    }

    @Test
    fun `a protocol and a mechanism are said the way Kafka spells them`() {
        assertThat(parsed("sasl_plaintext://b1:9092?mechanism=scram-sha-512", signsIn = true))
            .isEqualTo(KafkaAddress("SASL_PLAINTEXT", listOf("b1:9092"), "SCRAM-SHA-512"))
        assertThat(parsed("SSL://b1:9093").protocol).isEqualTo("SSL")
        assertThat(parsed("kafka://b1:9092").protocol).isEqualTo("PLAINTEXT")
    }

    @Test
    fun `the http the connection form puts in front is the form's, not a protocol`() {
        assertThat(parsed("http://b1:9092,b2:9092")).isEqualTo(KafkaAddress("PLAINTEXT", listOf("b1:9092", "b2:9092"), "PLAIN"))
        assertThat(parsed("http://SASL_SSL://b1:9093?mechanism=SCRAM-SHA-256", signsIn = true))
            .isEqualTo(KafkaAddress("SASL_SSL", listOf("b1:9093"), "SCRAM-SHA-256"))
    }

    @Test
    fun `what is not an address is refused in words`() {
        assertThat(refused("https://b1:9092")).contains("HTTPS is not a Kafka security protocol")
        assertThat(refused("b1")).contains("b1 is not host:port")
        assertThat(refused("b1:99999")).contains("not host:port")
        assertThat(refused(" , ")).contains("there is no broker")
        assertThat(refused("b1:9092?mechanism=GSSAPI", signsIn = true)).contains("GSSAPI is not a SASL mechanism")
        assertThat(refused("SASL_SSL://b1:9093")).contains("holds no user and password")
        assertThat(refused("SSL://b1:9093", signsIn = true)).contains("does not sign in")
    }

    @Test
    fun `a Basic credential is user and password, typed or in base64`() {
        assertThat(KafkaMetadata.loginOf("reader:p:a:ss")).isEqualTo("reader" to "p:a:ss")
        assertThat(KafkaMetadata.loginOf("cmVhZGVyOnNlY3JldA==")).isEqualTo("reader" to "secret")
        assertThat(KafkaMetadata.loginOf(":nobody")).isNull()
        assertThat(KafkaMetadata.loginOf("justatoken")).isNull()
    }
}
