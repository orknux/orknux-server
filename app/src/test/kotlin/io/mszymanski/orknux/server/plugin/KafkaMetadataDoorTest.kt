package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.ProxyRule
import io.mszymanski.orknux.connector.proxy.ProxyRuleRepository
import io.mszymanski.orknux.server.workspace.Workspace
import io.mszymanski.orknux.server.workspace.WorkspaceRepository
import io.mszymanski.orknux.workflow.script.PluginCapability
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.serialization.StringSerializer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.security.test.context.support.WithMockUser
import org.testcontainers.kafka.KafkaContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * `KAFKA_READ_METADATA`, end to end: the door, the connection's address read
 * as Kafka's, Kafka's own Admin client, and a real broker answering it.
 *
 * A broker in a container because nothing else can say whether the client
 * was asked the right questions - a stand-in would answer what this test
 * expected. It is started once for the class and holds one topic with five
 * records and one consumer group two records into its first partition.
 */
@SpringBootTest
@WithMockUser(username = "alice", roles = ["ADMINS"])
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KafkaMetadataDoorTest(
    @Autowired val connections: WorkspaceConnectionRepository,
    @Autowired val host: SlackPluginHost,
    @Autowired val workspaces: WorkspaceRepository,
    @Autowired val proxyRules: ProxyRuleRepository,
    @Autowired val proxies: ProxyRouter,
    @Autowired val mapper: ObjectMapper,
    @Autowired val drafts: DraftConnections,
) {

    private val kafka = KafkaContainer("apache/kafka-native:3.8.0")

    private lateinit var brokers: String
    private var workspaceId: Long = 0
    private var connectionId: Long = 0

    @BeforeAll
    fun startBroker() {
        kafka.start()
        brokers = kafka.bootstrapServers
        Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
            admin.createTopics(listOf(NewTopic("orders", 3, 1).configs(mapOf("retention.ms" to "3600000")))).all().get()
            KafkaProducer<String, String>(
                mapOf<String, Any>(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to brokers,
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                ),
            ).use { producer ->
                repeat(5) { producer.send(ProducerRecord("orders", 0, "k$it", "order $it")).get() }
            }
            admin.alterConsumerGroupOffsets("billing", mapOf(TopicPartition("orders", 0) to OffsetAndMetadata(2))).all().get()
        }
    }

    @AfterAll
    fun stopBroker() {
        kafka.stop()
    }

    @BeforeEach
    fun connection() {
        workspaceId = requireNotNull(workspaces.save(Workspace(name = "kafka-${System.nanoTime()}")).id)
        connectionId = create(workspaceId, "kafka/kafka", brokers)
    }

    /**
     * Saved as the plugin's form would save it, straight to the table: the
     * connection API refuses a kind no loaded plugin declares, and this test
     * is of the door rather than of loading the Kafka plugin.
     */
    private fun create(workspace: Long, pluginType: String, url: String, name: String = "Orders cluster"): Long =
        requireNotNull(
            connections.save(
                WorkspaceConnection(workspaceId = workspace, name = name, type = ConnectionType.HTTP, url = url, pluginType = pluginType),
            ).id,
        )

    private fun ask(what: String, extra: String = "", connection: Long = connectionId, on: Long = workspaceId): JsonNode =
        mapper.readTree(
            host.ask(PluginCapability.KAFKA_READ_METADATA, """[$connection,{"what":"$what"$extra}]""", on),
        )

    @Test
    fun `the cluster says its brokers`() {
        val cluster = ask("cluster")

        assertThat(cluster.path("error").isMissingNode).describedAs(cluster.toString()).isTrue()
        assertThat(cluster.path("clusterId").asString()).isNotBlank()
        assertThat(cluster.path("brokers").size()).isEqualTo(1)
    }

    @Test
    fun `topics are found by words in their names, and one is read whole`() {
        val topics = ask("topics", ""","query":"ORD"""")
        assertThat(topics.path("topics").items().map { it.path("name").asString() }).containsExactly("orders")
        assertThat(topics.path("topics").get(0).path("partitions").asInt()).isEqualTo(3)
        assertThat(ask("topics", ""","query":"nothing like it"""").path("total").asInt()).isZero()

        val orders = ask("topic", ""","name":"orders"""")
        assertThat(orders.path("messages").asLong()).isEqualTo(5)
        assertThat(orders.path("partitions").items().map { it.path("latest").asLong() }).containsExactly(5L, 0L, 0L)
        assertThat(orders.path("configs").path("retention.ms").asString()).isEqualTo("3600000")

        assertThat(ask("topic", ""","name":"nope"""").path("error").asString()).isEqualTo("there is no topic called nope")
    }

    @Test
    fun `a consumer group says how far behind it is`() {
        assertThat(ask("groups").path("groups").items().map { it.path("id").asString() }).contains("billing")

        val billing = ask("group", ""","name":"billing"""")
        assertThat(billing.path("error").isMissingNode).describedAs(billing.toString()).isTrue()
        assertThat(billing.path("lag").asLong()).isEqualTo(3)
        val first = billing.path("offsets").get(0)
        assertThat(first.path("topic").asString()).isEqualTo("orders")
        assertThat(first.path("committed").asLong()).isEqualTo(2)
        assertThat(first.path("latest").asLong()).isEqualTo(5)
    }

    @Test
    fun `another workspace's connection reads as deleted, and an HTTP one is not Kafka`() {
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "kafka-other-${System.nanoTime()}")).id)
        assertThat(ask("cluster", on = elsewhere).path("error").asString())
            .isEqualTo("the connection it would read through has been deleted")

        val prometheus = create(workspaceId, "prometheus/prometheus", "http://prometheus:9090", "Metrics")
        assertThat(ask("cluster", connection = prometheus).path("error").asString()).isEqualTo("Metrics is not a Kafka connection")
        assertThat(ask("offsets").path("error").asString()).contains("offsets is not something this reads")
    }

    /*
     * The Add dialog's Test: the connection is not saved, so it has no id, and
     * every test of a Kafka connection being added failed with "not a
     * connection". It is held under a token while its test runs, and read by it.
     */
    @Test
    fun `a connection still being added is read while its test holds it, and not after`() {
        val draft = WorkspaceConnection(workspaceId = workspaceId, name = "Being added", type = ConnectionType.HTTP, url = "http://$brokers", pluginType = "kafka/kafka")
        val ask = { token: String, on: Long ->
            mapper.readTree(host.ask(PluginCapability.KAFKA_READ_METADATA, """[{"draft":"$token"},{"what":"cluster"}]""", on))
        }

        val (during, token) = drafts.hold(draft) { token -> ask(token, workspaceId) to token }
        assertThat(during.path("error").isMissingNode).describedAs(during.toString()).isTrue()
        assertThat(during.path("brokers").size()).isEqualTo(1)

        assertThat(ask(token, workspaceId).path("error").asString()).isEqualTo("the connection being tested is no longer being tested")
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "kafka-draft-${System.nanoTime()}")).id)
        assertThat(drafts.hold(draft) { ask(it, elsewhere) }.path("error").asString())
            .isEqualTo("the connection it would read through has been deleted")
        assertThat(ask("guessed", workspaceId).path("error").asString()).isEqualTo("the connection being tested is no longer being tested")
    }

    @Test
    fun `a broker a proxy rule routes is refused rather than reached behind it`() {
        val rule = proxyRules.save(
            ProxyRule(name = "everything via the gateway", pattern = "^kafka://", proxyHost = "gateway.invalid", proxyPort = 3128, enabled = true),
        )
        proxies.reload()
        try {
            assertThat(ask("cluster").path("error").asString())
                .contains("everything via the gateway")
                .contains("cannot go through a proxy")
        } finally {
            proxyRules.delete(rule)
            proxies.reload()
        }
    }

    private fun write(body: String, connection: Long = connectionId, on: Long = workspaceId): JsonNode =
        mapper.readTree(host.ask(PluginCapability.KAFKA_PRODUCE, "[$connection,$body]", on))

    /*
     * `KAFKA_PRODUCE`: records written through the connection, acknowledged,
     * and there when the topic is read back - keys, headers and a chosen
     * partition included.
     */
    @Test
    fun `records are written to a topic, and a read finds them there`() {
        Admin.create(mapOf<String, Any>(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG to brokers)).use { admin ->
            admin.createTopics(listOf(NewTopic("shipments-${workspaceId}", 2, 1))).all().get()
        }
        val topic = "shipments-$workspaceId"

        val written = write(
            """{"topic":"$topic","records":[
                 {"value":"{\"id\":1}","key":"order-1","headers":{"source":"orknux"}},
                 {"value":"second","partition":1}
               ]}""",
        )
        assertThat(written.path("error").isMissingNode).describedAs(written.toString()).isTrue()
        assertThat(written.path("written").asInt()).isEqualTo(2)
        assertThat(written.path("records").get(1).path("partition").asInt()).isEqualTo(1)
        assertThat(written.path("records").get(1).path("offset").asLong()).isEqualTo(0)

        assertThat(ask("topic", ""","name":"$topic"""").path("messages").asLong()).isEqualTo(2)

        val consumer = org.apache.kafka.clients.consumer.KafkaConsumer<String, String>(
            mapOf<String, Any>(
                "bootstrap.servers" to brokers,
                "key.deserializer" to org.apache.kafka.common.serialization.StringDeserializer::class.java,
                "value.deserializer" to org.apache.kafka.common.serialization.StringDeserializer::class.java,
                "auto.offset.reset" to "earliest",
                "group.id" to "check-$workspaceId",
            ),
        )
        val read = consumer.use {
            it.subscribe(listOf(topic))
            val got = mutableListOf<org.apache.kafka.clients.consumer.ConsumerRecord<String, String>>()
            val until = System.currentTimeMillis() + 15_000
            while (got.size < 2 && System.currentTimeMillis() < until) got += it.poll(java.time.Duration.ofMillis(500))
            got
        }
        val keyed = read.single { it.key() == "order-1" }
        assertThat(keyed.value()).isEqualTo("{\"id\":1}")
        assertThat(String(keyed.headers().lastHeader("source").value())).isEqualTo("orknux")
        assertThat(read.single { it.key() == null }.partition()).isEqualTo(1)
    }

    @Test
    fun `a write says what it lacks, and reaches only the run's own workspace`() {
        assertThat(write("""{"topic":"orders","records":[]}""").path("error").asString()).contains("nothing to write")
        assertThat(write("""{"topic":"","records":[{"value":"x"}]}""").path("error").asString()).contains("which topic")
        val elsewhere = requireNotNull(workspaces.save(Workspace(name = "other-${System.nanoTime()}")).id)
        assertThat(write("""{"topic":"orders","records":[{"value":"x"}]}""", on = elsewhere).path("error").asString())
            .contains("has been deleted")
        assertThat(ask("topic", ""","name":"orders"""").path("messages").asLong()).describedAs("nothing was written").isEqualTo(5)
    }
}

/** The elements of an array node, as a list a Kotlin collection call can take. */
private fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }
