package io.mszymanski.orknux.server.plugin

import com.github.dockerjava.api.model.ExposedPort
import com.github.dockerjava.api.model.PortBinding
import com.github.dockerjava.api.model.Ports
import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.TrustedCertificateRepository
import io.mszymanski.orknux.connector.proxy.TrustedCertificates
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.PluginCapability
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.MountableFile
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.ServerSocket
import java.time.Duration

/**
 * Mutual TLS to Kafka, against a broker that requires it.
 *
 * The broker in the container is certified by a test authority and accepts
 * only clients certified by the same one, so each half is proved by a real
 * handshake: without a certificate the broker refuses, with one it answers,
 * and with one from elsewhere it refuses again. The authority is trusted the
 * way an administrator trusts one, under Networking.
 */
/* A short wait, because one case is a broker that never answers, and a test that waits must not really wait. */
@SpringBootTest(properties = ["orknux.tuning.kafka.timeout.seconds=3"])
@WithMockUser(username = "alice", roles = ["ADMINS"])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaClientCertificateTest(
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val host: SlackPluginHost,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val trusted: TrustedCertificates,
    @Autowired val certificates: TrustedCertificateRepository,
    @Autowired val mapper: ObjectMapper,
) {

    /** Fixed on the host, because the broker advertises its address and the client then dials that. */
    private val port = ServerSocket(0).use { it.localPort }

    private val kafka = GenericContainer("apache/kafka-native:3.8.0")
        .withExposedPorts(INSIDE)
        .withCreateContainerCmdModifier { command ->
            command.hostConfig!!.withPortBindings(PortBinding(Ports.Binding.bindPort(port), ExposedPort(INSIDE)))
        }
        .withCopyFileToContainer(MountableFile.forClasspathResource("kafka-mtls/broker-keystore.pem", 0b110_100_100), "/certs/broker-keystore.pem")
        .withCopyFileToContainer(MountableFile.forClasspathResource("kafka-mtls/ca.crt", 0b110_100_100), "/certs/ca.crt")
        .withCopyToContainer(
            Transferable.of(text("kafka-mtls/server.properties") + "\nadvertised.listeners=SSL://localhost:$port\n"),
            "/mnt/shared/config/server.properties",
        )
        .waitingFor(Wait.forLogMessage(".*Kafka Server started.*", 1).withStartupTimeout(Duration.ofMinutes(2)))

    private var workspaceId: Long = 0

    @BeforeAll
    fun start() {
        kafka.start()
        certificates.deleteAll()
        trusted.add("Test Kafka authority", text("kafka-mtls/ca.crt"), "alice")
    }

    @AfterAll
    fun stop() {
        kafka.stop()
        trusted.list().forEach { trusted.remove(it.id) }
    }

    @BeforeEach
    fun workspace() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "kafka-mtls-${System.nanoTime()}")).id)
    }

    private fun text(resource: String): String =
        requireNotNull(javaClass.classLoader.getResource(resource)) { resource }.readText()

    private fun cluster(certificate: String?, key: String?, url: String = "localhost:$port"): JsonNode {
        val id = connections.save(
            WorkspaceConnection(
                workspaceId = workspaceId,
                name = "Secured cluster",
                type = ConnectionType.HTTP,
                url = url,
                pluginType = "kafka/kafka",
                clientCertificate = certificate,
                clientKey = key,
            ),
        ).id
        return mapper.readTree(host.ask(PluginCapability.KAFKA_READ_METADATA, """[$id,{"what":"cluster"}]""", workspaceId))
    }

    @Test
    fun `a connection showing its certificate is answered, and over TLS without saying so`() {
        val said = cluster(text("kafka-mtls/client.crt"), text("kafka-mtls/client.key"))

        assertThat(said.path("error").isMissingNode).describedAs(said.toString()).isTrue()
        assertThat(said.path("brokers").size()).isEqualTo(1)
    }

    @Test
    fun `without a certificate the broker refuses the handshake`() {
        val said = cluster(null, null, "SSL://localhost:$port")

        assertThat(said.path("error").asString()).contains("Kafka refused the TLS handshake").contains("add one to the connection")
        assertThat(said.path("brokers").isMissingNode).isTrue()
    }

    @Test
    fun `a certificate the broker's authority did not issue is refused too`() {
        val said = cluster(text("client-certificates/rsa.crt"), text("client-certificates/rsa-pkcs8.key"))

        assertThat(said.path("error").asString()).contains("Kafka refused the TLS handshake").contains("may not accept this client certificate")
        assertThat(said.path("brokers").isMissingNode).isTrue()
    }

    @Test
    fun `a key that is not the certificate's is said before anything is dialled`() {
        val said = cluster(text("kafka-mtls/client.crt"), text("client-certificates/rsa-pkcs8.key"))

        assertThat(said.path("error").asString())
            .isEqualTo("Secured cluster's client certificate: the private key is not the client certificate's; paste the key it was issued for")
    }

    /**
     * No protocol and no certificate is plaintext, which a TLS listener never
     * answers; the silence is said with what most often explains it.
     */
    @Test
    fun `plaintext to a TLS broker times out, and says to write SSL`() {
        val said = cluster(null, null)

        assertThat(said.path("error").asString())
            .contains("did not answer within 3 seconds")
            .endsWith("if the broker listens with TLS, write SSL:// before the brokers")
    }

    @Test
    fun `a certificate is never shown over plaintext`() {
        val said = cluster(text("kafka-mtls/client.crt"), text("kafka-mtls/client.key"), "PLAINTEXT://localhost:$port")

        assertThat(said.path("error").asString()).contains("a client certificate is shown only over TLS")
    }

    private companion object {
        const val INSIDE = 19094
    }
}
