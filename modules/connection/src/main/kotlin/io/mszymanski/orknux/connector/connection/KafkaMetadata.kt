package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.ConnectionKnob
import io.mszymanski.orknux.connector.ConnectionTuning
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.proxy.TrustedCertificates
import io.mszymanski.orknux.connector.security.HeldCredential
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.ConfigEntry
import org.apache.kafka.clients.admin.ListGroupsOptions
import org.apache.kafka.clients.admin.ListTopicsOptions
import org.apache.kafka.clients.admin.OffsetSpec
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.Node
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.errors.GroupIdNotFoundException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.serialization.StringSerializer
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.Base64
import java.util.Properties
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * One record to write: its value, and optionally its key, headers and partition.
 * Text, all of it - what a plugin hands over crosses as JSON, and a topic read
 * by people and services is text far more often than not.
 */
data class KafkaRecord(
    val value: String?,
    val key: String? = null,
    val headers: Map<String, String> = emptyMap(),
    /** Null lets Kafka choose: by the key's hash where there is one. */
    val partition: Int? = null,
)

/** What a metadata read came to, or why there was none. */
sealed interface KafkaRead {

    /** Read: a JSON-shaped answer, built from maps, lists and scalars only. */
    data class Found(val answer: Map<String, Any?>) : KafkaRead

    /** Nothing was asked, and it was not Kafka's doing: no such connection, an address that is not one. */
    data class NotPossible(val reason: String) : KafkaRead

    /** Asked, and Kafka refused or did not answer. Its own words where it had some. */
    data class Refused(val reason: String) : KafkaRead
}

/**
 * Where a Kafka connection points, read from the connection's URL field.
 *
 * Kafka has no URL, so the field holds what Kafka itself is configured with: a
 * comma-separated list of `host:port` bootstrap brokers, optionally led by the
 * security protocol as Kafka spells a listener - `SASL_SSL://b1:9093,b2:9093` -
 * and optionally followed by `?mechanism=SCRAM-SHA-512`. With no protocol, a
 * connection holding a login is `SASL_SSL`, one holding only a client
 * certificate is `SSL`, and one holding neither is `PLAINTEXT`, which is what
 * each of them almost always is.
 */
data class KafkaAddress(
    val protocol: String,
    val brokers: List<String>,
    val mechanism: String,
) {
    companion object {
        val PROTOCOLS = listOf("PLAINTEXT", "SSL", "SASL_PLAINTEXT", "SASL_SSL")
        val MECHANISMS = listOf("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512")

        /** The address, or the reason it is not one. */
        fun parse(url: String, signsIn: Boolean, certifies: Boolean = false): Result<KafkaAddress> {
            /*
             * The connection is an HTTP one underneath, and saving one puts
             * `http://` in front of an address that has no scheme - which a
             * broker list never has, and which `SASL_SSL://` does not count as
             * having, since a scheme takes no underscore. So `http://` is the
             * form's and never the person's, and means nothing was said.
             */
            var rest = url.trim().let { if (it.startsWith("http://", ignoreCase = true)) it.substring(7) else it }
            var protocol: String? = null
            val scheme = rest.indexOf("://")
            if (scheme >= 0) {
                val named = rest.substring(0, scheme).uppercase()
                protocol = when (named) {
                    in PROTOCOLS -> named
                    "KAFKA" -> null
                    else -> return failure(
                        "$named is not a Kafka security protocol; write one of ${PROTOCOLS.joinToString(", ")}, or none",
                    )
                }
                rest = rest.substring(scheme + 3)
            }

            var mechanism = "PLAIN"
            val query = rest.indexOf('?')
            if (query >= 0) {
                for (pair in rest.substring(query + 1).split('&').filter { it.isNotBlank() }) {
                    val (name, value) = pair.split('=', limit = 2).let { it[0].trim() to it.getOrElse(1) { "" }.trim() }
                    if (!name.equals("mechanism", ignoreCase = true)) {
                        return failure("$name is not something the address takes; only ?mechanism=")
                    }
                    mechanism = value.uppercase().takeIf { it in MECHANISMS }
                        ?: return failure("$value is not a SASL mechanism this reads with; one of ${MECHANISMS.joinToString(", ")}")
                }
                rest = rest.substring(0, query)
            }

            val brokers = rest.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (brokers.isEmpty()) return failure("there is no broker in it; write host:port, or several separated by commas")
            for (broker in brokers) {
                val port = broker.substringAfterLast(':', "").toIntOrNull()
                if (':' !in broker || broker.substringBeforeLast(':').isBlank() || port == null || port !in 1..65535) {
                    return failure("$broker is not host:port")
                }
            }

            /*
             * A client certificate is shown in a TLS handshake, so a connection
             * holding one is TLS unless it says otherwise - and may not say
             * otherwise, since a certificate over plaintext is never shown.
             */
            val chosen = protocol ?: when {
                signsIn -> "SASL_SSL"
                certifies -> "SSL"
                else -> "PLAINTEXT"
            }
            if (certifies && !chosen.endsWith("SSL")) {
                return failure("$chosen is not TLS, and a client certificate is shown only over TLS; write SSL:// or SASL_SSL://, or remove the certificate")
            }
            if (chosen.startsWith("SASL") && !signsIn) {
                return failure("$chosen signs in, and the connection holds no user and password; choose Basic and type user:password")
            }
            if (!chosen.startsWith("SASL") && signsIn) {
                return failure("$chosen does not sign in, but the connection holds a login; write SASL_SSL:// or SASL_PLAINTEXT:// before the brokers, or remove the login")
            }
            return Result.success(KafkaAddress(chosen, brokers, mechanism))
        }

        private fun failure(reason: String): Result<KafkaAddress> = Result.failure(IllegalArgumentException(reason))
    }
}

/**
 * Which cluster a read goes to: a saved connection, by its id, or one the Add
 * dialog is testing before it has been saved and so has no id to be found by.
 */
sealed interface KafkaTarget {
    data class Saved(val id: Long) : KafkaTarget

    /** Never stored: [connection] is the form's, as it was typed. */
    data class Draft(val connection: WorkspaceConnection) : KafkaTarget
}

/**
 * A Kafka cluster's metadata - its brokers, topics, partitions and offsets,
 * consumer groups and their lag - read with Kafka's own Admin client.
 *
 * **Never a record read.** Nothing here consumes or changes a topic's
 * settings: every read is a describe or a list, which is the whole of what the
 * grant over it, `KAFKA_READ_METADATA`, says. The one write, [produce], appends
 * records and is its own grant, `KAFKA_PRODUCE`.
 *
 * Here for the reason [SlackThreads] is: this is where the credentials are, and
 * a plugin has no socket. The connection is a plugin's declared kind over the
 * generic one - an HTTP connection whose URL field holds the brokers (see
 * [KafkaAddress]) and whose Basic credential, `user:password`, is the SASL login.
 *
 * **Under the proxy rules, as far as Kafka allows.** Kafka's client cannot go
 * through a proxy at all, so a broker that a rule routes - matched as
 * `kafka://host:port` - is refused in words rather than reached directly behind
 * the rule's back. Only the bootstrap brokers can be checked: the rest are the
 * ones the cluster advertises, and the client finds them itself.
 *
 * One client per call, closed after it. A metadata read is an occasional
 * question rather than a stream, and a client kept open would be a socket per
 * connection held for nobody.
 */
@Component
class KafkaMetadata(
    private val reach: ConnectionReach,
    private val connections: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    private val proxies: ProxyRouter,
    private val tuning: ConnectionTuning,
    private val trust: TrustedCertificates,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** The cluster: its id, its controller and every broker it advertises. */
    fun cluster(target: KafkaTarget, on: Long?): KafkaRead = reading(target, on) { admin, wait ->
        val described = admin.describeCluster()
        val brokers = described.nodes().get(wait, TimeUnit.SECONDS)
        mapOf(
            "clusterId" to described.clusterId().get(wait, TimeUnit.SECONDS),
            "controller" to described.controller().get(wait, TimeUnit.SECONDS)?.let(::node),
            "brokers" to brokers.sortedBy { it.id() }.map(::node),
        )
    }

    /**
     * The topics, by name, each with how many partitions it has and how many
     * copies of each are kept.
     *
     * @param query words every one of which a name has to contain, any case; empty for all.
     */
    fun topics(target: KafkaTarget, query: String, internal: Boolean, limit: Int, on: Long?): KafkaRead =
        reading(target, on) { admin, wait ->
            val terms = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val names = admin.listTopics(ListTopicsOptions().listInternal(internal)).names().get(wait, TimeUnit.SECONDS)
                .filter { name -> terms.all { it in name.lowercase() } }
                .sorted()
            val shown = names.take(limit.coerceIn(1, MAX_TOPICS))
            val described = if (shown.isEmpty()) {
                emptyMap()
            } else {
                admin.describeTopics(shown).allTopicNames().get(wait, TimeUnit.SECONDS)
            }
            mapOf(
                "topics" to shown.mapNotNull { described[it] }.map { topic ->
                    mapOf(
                        "name" to topic.name(),
                        "internal" to topic.isInternal,
                        "partitions" to topic.partitions().size,
                        "replicationFactor" to (topic.partitions().firstOrNull()?.replicas()?.size ?: 0),
                    )
                },
                "total" to names.size,
                "complete" to (shown.size == names.size),
            )
        }

    /**
     * One topic whole: every partition's leader, replicas and in-sync replicas,
     * its earliest and latest offset, and the settings it has that are not the
     * broker's defaults. A secret setting's value is never said.
     */
    fun topic(target: KafkaTarget, name: String, on: Long?): KafkaRead = reading(target, on) { admin, wait ->
        val topic = try {
            admin.describeTopics(listOf(name)).allTopicNames().get(wait, TimeUnit.SECONDS).getValue(name)
        } catch (failure: ExecutionException) {
            if (failure.cause is UnknownTopicOrPartitionException) throw Unanswerable("there is no topic called $name")
            throw failure
        }
        val partitions = topic.partitions().map { TopicPartition(name, it.partition()) }
        val earliest = offsets(admin, partitions, OffsetSpec.earliest(), wait)
        val latest = offsets(admin, partitions, OffsetSpec.latest(), wait)
        val resource = ConfigResource(ConfigResource.Type.TOPIC, name)
        val configs = admin.describeConfigs(listOf(resource)).all().get(wait, TimeUnit.SECONDS)[resource]
            ?.entries().orEmpty()
            .filter { !it.isDefault && it.source() != ConfigEntry.ConfigSource.DEFAULT_CONFIG }
            .sortedBy { it.name() }
            .associate { it.name() to if (it.isSensitive) null else it.value() }
        mapOf(
            "name" to topic.name(),
            "internal" to topic.isInternal,
            "id" to topic.topicId()?.toString(),
            "partitions" to topic.partitions().map { one ->
                val at = TopicPartition(name, one.partition())
                val first = earliest[at]
                val last = latest[at]
                mapOf(
                    "partition" to one.partition(),
                    "leader" to one.leader()?.takeUnless { it.isEmpty }?.id(),
                    "replicas" to one.replicas().map { it.id() },
                    "isr" to one.isr().map { it.id() },
                    "earliest" to first,
                    "latest" to last,
                    "messages" to if (first != null && last != null) last - first else null,
                )
            },
            "messages" to partitions.sumOf { at ->
                val first = earliest[at]
                val last = latest[at]
                if (first != null && last != null) last - first else 0L
            },
            "configs" to configs,
        )
    }

    /** The consumer groups, by id, each with its state. */
    fun groups(target: KafkaTarget, query: String, limit: Int, on: Long?): KafkaRead = reading(target, on) { admin, wait ->
        val terms = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val groups = admin.listGroups(ListGroupsOptions.forConsumerGroups()).all().get(wait, TimeUnit.SECONDS)
            .filter { group -> terms.all { it in group.groupId().lowercase() } }
            .sortedBy { it.groupId() }
        val shown = groups.take(limit.coerceIn(1, MAX_GROUPS))
        mapOf(
            "groups" to shown.map { group ->
                mapOf(
                    "id" to group.groupId(),
                    "state" to group.groupState().map { it.toString() }.orElse(null),
                    "simple" to group.isSimpleConsumerGroup,
                )
            },
            "total" to groups.size,
            "complete" to (shown.size == groups.size),
        )
    }

    /**
     * One consumer group whole: its state, its members and what each is
     * assigned, and for every partition it has committed to, how far behind
     * the end of it the group is.
     */
    fun group(target: KafkaTarget, id: String, on: Long?): KafkaRead = reading(target, on) { admin, wait ->
        val group = try {
            admin.describeConsumerGroups(listOf(id)).all().get(wait, TimeUnit.SECONDS).getValue(id)
        } catch (failure: ExecutionException) {
            if (failure.cause is GroupIdNotFoundException) throw Unanswerable("there is no consumer group called $id")
            throw failure
        }
        val committed = admin.listConsumerGroupOffsets(id).partitionsToOffsetAndMetadata().get(wait, TimeUnit.SECONDS)
            .filterValues { it != null }
        val latest = offsets(admin, committed.keys, OffsetSpec.latest(), wait)
        val rows = committed.entries
            .sortedWith(compareBy({ it.key.topic() }, { it.key.partition() }))
            .map { (at, offset) ->
                val end = latest[at]
                mapOf(
                    "topic" to at.topic(),
                    "partition" to at.partition(),
                    "committed" to offset.offset(),
                    "latest" to end,
                    "lag" to end?.let { (it - offset.offset()).coerceAtLeast(0) },
                )
            }
        // A group nobody has committed for, and an id Kafka simply does not know, look the same here.
        if (group.members().isEmpty() && rows.isEmpty() && group.groupState().toString() == "DEAD") {
            throw Unanswerable("there is no consumer group called $id")
        }
        mapOf(
            "id" to group.groupId(),
            "state" to group.groupState()?.toString(),
            "coordinator" to group.coordinator()?.let(::node),
            "assignor" to group.partitionAssignor()?.takeIf { it.isNotBlank() },
            "members" to group.members().sortedBy { it.clientId() }.map { member ->
                mapOf(
                    "memberId" to member.consumerId(),
                    "clientId" to member.clientId(),
                    "host" to member.host(),
                    "assigned" to member.assignment().topicPartitions()
                        .sortedWith(compareBy({ it.topic() }, { it.partition() }))
                        .map { "${it.topic()}-${it.partition()}" },
                )
            },
            "offsets" to rows,
            "lag" to rows.sumOf { (it["lag"] as Long?) ?: 0L },
        )
    }

    private fun offsets(admin: Admin, partitions: Collection<TopicPartition>, spec: OffsetSpec, wait: Long): Map<TopicPartition, Long> {
        if (partitions.isEmpty()) return emptyMap()
        return admin.listOffsets(partitions.associateWith { spec }).all().get(wait, TimeUnit.SECONDS)
            .mapValues { it.value.offset() }
    }

    /** A refusal that is the answer rather than a failure: a topic that is not there. */
    private class Unanswerable(reason: String) : RuntimeException(reason)

    /**
     * The connection resolved and checked, a client made for it, [ask] run, the
     * client closed - and every way that can go wrong said as a sentence.
     */
    private fun reading(target: KafkaTarget, on: Long?, ask: (Admin, Long) -> Map<String, Any?>): KafkaRead {
        val ready = when (val prepared = prepare(target, on)) {
            is Prepared.Ready -> prepared
            is Prepared.Not -> return prepared.why
        }
        val (connection, address, login, client, wait) = ready
        return try {
            Admin.create(properties(address, login, client, wait)).use { admin ->
                KafkaRead.Found(ask(admin, wait))
            }
        } catch (failure: Unanswerable) {
            KafkaRead.Refused(failure.message.orEmpty())
        } catch (failure: TimeoutException) {
            KafkaRead.Refused("Kafka at ${address.brokers.joinToString(",")} did not answer within $wait seconds${plainHint(address)}")
        } catch (failure: ExecutionException) {
            KafkaRead.Refused(said(failure.cause ?: failure, address, wait, client != null))
        } catch (failure: KafkaException) {
            log.warn("Could not read Kafka metadata on connection {}", connection.id ?: "being added", failure)
            KafkaRead.Refused(said(failure, address, wait, client != null))
        } catch (failure: InterruptedException) {
            java.lang.Thread.currentThread().interrupt()
            KafkaRead.Refused("the read was interrupted")
        }
    }

    /**
     * Records written to [topic], each acknowledged by every in-sync replica
     * before this answers - so an offset said is an offset kept.
     *
     * The one call here that changes a cluster, and its own grant says so:
     * `KAFKA_PRODUCE`, which is never given to a function without asking and is
     * a separate decision from reading. Through the same connection, the same
     * login, certificate and proxy rules as every read: [prepare] is shared, so
     * a write can never reach what a read could not.
     *
     * Not idempotent, deliberately: an idempotent producer needs the
     * IdempotentWrite permission on the cluster, which many logins that may
     * write a topic do not hold, and a refusal over it would read as a refusal
     * to write at all. A batch is sent and flushed once; a record that fails
     * fails the answer, with the offsets of those that landed said beside it.
     */
    fun produce(target: KafkaTarget, topic: String, records: List<KafkaRecord>, on: Long?): KafkaRead {
        if (topic.isBlank()) return KafkaRead.NotPossible("which topic? pass its name")
        if (records.isEmpty()) return KafkaRead.NotPossible("there is nothing to write; pass at least one record")
        if (records.size > MAX_RECORDS) return KafkaRead.NotPossible("${records.size} records is more than one call writes; send at most $MAX_RECORDS at a time")
        val ready = when (val prepared = prepare(target, on)) {
            is Prepared.Ready -> prepared
            is Prepared.Not -> return prepared.why
        }
        val (connection, address, login, client, wait) = ready
        val settings = properties(address, login, client, wait).apply {
            // An Admin setting; a producer warns about it and ignores it.
            remove(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG)
            val millis = Duration.ofSeconds(wait).toMillis().toInt()
            this[ProducerConfig.ACKS_CONFIG] = "all"
            this[ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG] = false
            this[ProducerConfig.RETRIES_CONFIG] = 2
            this[ProducerConfig.MAX_BLOCK_MS_CONFIG] = millis
            this[ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG] = millis * 2
            this[ProducerConfig.LINGER_MS_CONFIG] = 0
            this[ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG] = StringSerializer::class.java.name
            this[ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG] = StringSerializer::class.java.name
        }
        return try {
            KafkaProducer<String, String>(settings).use { producer ->
                val sent = records.map { record ->
                    val headers = record.headers.map { (name, value) -> RecordHeader(name, value.toByteArray(Charsets.UTF_8)) }
                    producer.send(ProducerRecord(topic, record.partition, record.key, record.value, headers))
                }
                producer.flush()
                val written = sent.mapIndexed { index, future ->
                    val landed = try {
                        future.get(wait * 2, TimeUnit.SECONDS)
                    } catch (failure: ExecutionException) {
                        val before = sent.take(index).map { it.get() }
                        val kept = if (before.isEmpty()) "" else "; the ${before.size} before it were written, up to offset ${before.last().offset()} of partition ${before.last().partition()}"
                        return KafkaRead.Refused("record ${index + 1} of ${records.size} was not written: ${said(failure.cause ?: failure, address, wait, client != null)}$kept")
                    }
                    mapOf("partition" to landed.partition(), "offset" to landed.offset(), "timestamp" to landed.timestamp())
                }
                KafkaRead.Found(mapOf("topic" to topic, "written" to written.size, "records" to written))
            }
        } catch (failure: TimeoutException) {
            KafkaRead.Refused("Kafka at ${address.brokers.joinToString(",")} did not acknowledge within ${wait * 2} seconds${plainHint(address)}")
        } catch (failure: KafkaException) {
            log.warn("Could not write to Kafka on connection {}", connection.id ?: "being added", failure)
            KafkaRead.Refused(said(failure, address, wait, client != null))
        } catch (failure: InterruptedException) {
            java.lang.Thread.currentThread().interrupt()
            KafkaRead.Refused("the write was interrupted")
        }
    }

    /** A connection resolved and checked, ready to dial; or why it cannot be. */
    private sealed interface Prepared {
        data class Ready(
            val connection: WorkspaceConnection,
            val address: KafkaAddress,
            val login: Pair<String, String>?,
            val client: ClientCertificate?,
            val wait: Long,
        ) : Prepared

        data class Not(val why: KafkaRead) : Prepared
    }

    /**
     * The connection resolved, its login and certificate read and checked, its
     * address parsed and held up to the proxy rules - everything short of
     * dialling, so a read and a write are refused for the same reasons in the
     * same words.
     */
    private fun prepare(target: KafkaTarget, on: Long?): Prepared {
        val connection = when (target) {
            is KafkaTarget.Saved -> {
                val saved = connections.findByIdOrNull(target.id)
                    ?: return Prepared.Not(KafkaRead.NotPossible("the connection it would read through has been deleted"))
                // Said as though it were not there, which is what it is to this caller; see SlackThreads.read.
                if (!reach.allows(on, saved)) {
                    return Prepared.Not(KafkaRead.NotPossible("the connection it would read through has been deleted"))
                }
                saved
            }
            // Typed into this workspace's Add dialog moments ago, and held only while its test runs.
            is KafkaTarget.Draft -> target.connection.takeIf { it.workspaceId == on }
                ?: return Prepared.Not(KafkaRead.NotPossible("the connection it would read through has been deleted"))
        }
        if (connection.type != ConnectionType.HTTP || connection.pluginType?.substringAfter('/') != KIND) {
            return Prepared.Not(KafkaRead.NotPossible("${connection.name} is not a Kafka connection"))
        }

        val login = when (connection.authType) {
            AuthType.NONE -> null
            AuthType.BASIC -> {
                val secret = credentials.secretOf(connection).credential
                    ?: return Prepared.Not(KafkaRead.NotPossible("${connection.name} signs in with Basic and holds no user:password"))
                loginOf(secret)
                    ?: return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s Basic credential is not user:password"))
            }
            else -> return Prepared.Not(KafkaRead.NotPossible(
                "${connection.name} signs in with ${connection.authType}; Kafka takes Basic, as user:password, or none",
            ))
        }

        /*
         * The certificate the cluster may ask the client for - mutual TLS. Read
         * and checked here, before anything is dialled, because a handshake
         * that refuses it says only that it failed.
         */
        val certified = when (val held = credentials.clientCertificateOf(connection)) {
            is HeldCredential.Held -> held.value.takeIf { it.isNotBlank() }
            HeldCredential.Absent -> null
            is HeldCredential.Missing -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client certificate reads a workspace variable that is no longer there"))
            is HeldCredential.Empty -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client certificate reads the variable ${held.name}, which has no value"))
            is HeldCredential.Sealed -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client certificate was encrypted with another installation's key and cannot be read"))
        }
        val heldKey = credentials.clientKeyOf(connection)
        val client = if (certified == null && heldKey == HeldCredential.Absent) {
            null
        } else {
            val key = when (heldKey) {
                is HeldCredential.Held -> heldKey.value
                HeldCredential.Absent -> null
                is HeldCredential.Missing -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client key reads a workspace variable that is no longer there"))
                is HeldCredential.Empty -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client key reads the variable ${heldKey.name}, which has no value"))
                is HeldCredential.Sealed -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client key was encrypted with another installation's key and cannot be read"))
            }
            val password = when (val held = credentials.clientKeyPasswordOf(connection)) {
                is HeldCredential.Held -> held.value
                HeldCredential.Absent -> null
                is HeldCredential.Missing -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s key passphrase reads a workspace variable that is no longer there"))
                is HeldCredential.Empty -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s key passphrase reads the variable ${held.name}, which has no value"))
                is HeldCredential.Sealed -> return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s key passphrase was encrypted with another installation's key and cannot be read"))
            }
            ClientCertificate.read(certified, key, password = password).getOrElse {
                return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s client certificate: ${it.message}"))
            }
        }

        val address = KafkaAddress.parse(connection.effectiveUrl, login != null, client != null).getOrElse {
            return Prepared.Not(KafkaRead.NotPossible("${connection.name}'s address: ${it.message}"))
        }

        for (broker in address.brokers) {
            val routed = proxies.resolve("kafka://$broker")
            if (routed != null) {
                return Prepared.Not(KafkaRead.Refused(
                    "the proxy rule ${routed.ruleName} routes kafka://$broker, and Kafka's client cannot go " +
                        "through a proxy; an administrator can let it through by leaving Kafka out of that rule",
                ))
            }
        }

        val wait = tuning.valueOf(ConnectionKnob.KAFKA_TIMEOUT_SECONDS).toLong()
        return Prepared.Ready(connection, address, login, client, wait)
    }

    /** Kafka's own words, with what was asking for them, so "Timed out" says what timed out. */
    private fun said(failure: Throwable, address: KafkaAddress, wait: Long, certified: Boolean): String {
        val words = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
        return when (failure) {
            is org.apache.kafka.common.errors.TimeoutException ->
                "Kafka at ${address.brokers.joinToString(",")} did not answer within $wait seconds ($words)${plainHint(address)}"
            is org.apache.kafka.common.errors.SaslAuthenticationException ->
                "Kafka refused the login: $words"
            /*
             * Kafka says only that the handshake failed; what is worth knowing is
             * which side refused, and that turns on whether a certificate was shown.
             */
            is org.apache.kafka.common.errors.SslAuthenticationException -> if (certified) {
                "Kafka refused the TLS handshake ($words): the broker may not accept this client certificate - check that its authority issued it - or this server may not trust the broker's certificate, whose authority is added under Admin → Networking"
            } else {
                "Kafka refused the TLS handshake ($words): if the cluster asks clients for a certificate (mutual TLS), add one to the connection; if the broker's certificate is from an internal authority, add that authority under Admin → Networking"
            }
            is org.apache.kafka.common.errors.AuthorizationException ->
                "the login may not read that: $words"
            else -> words
        }
    }

    /**
     * What a silence most often means on a plaintext connection: a TLS listener,
     * which never answers a client that does not open with a handshake. The
     * address chose plaintext only because it named no protocol.
     */
    private fun plainHint(address: KafkaAddress): String =
        if (address.protocol.endsWith("PLAINTEXT")) {
            "; if the broker listens with TLS, write ${if (address.protocol == "PLAINTEXT") "SSL://" else "SASL_SSL://"} before the brokers"
        } else {
            ""
        }

    private fun properties(address: KafkaAddress, login: Pair<String, String>?, client: ClientCertificate?, wait: Long) = Properties().apply {
        val millis = Duration.ofSeconds(wait).toMillis().toInt()
        this[AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG] = address.brokers.joinToString(",")
        this[AdminClientConfig.SECURITY_PROTOCOL_CONFIG] = address.protocol
        this[AdminClientConfig.CLIENT_ID_CONFIG] = "orknux"
        this[AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG] = millis
        this[AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG] = millis
        // One attempt's worth of reconnecting, not the default's minutes of it.
        this[AdminClientConfig.RECONNECT_BACKOFF_MAX_MS_CONFIG] = 1000
        /*
         * The installation's certificate authorities, where it has added any.
         * Kafka builds its TLS from its own settings and never reads the
         * context every HTTP client here is made with, so a broker certified by
         * an internal authority failed its handshake while the Networking page
         * said that authority was trusted. Its PEM trust store takes the roots
         * as text - the JVM's and the added ones, so adding one is still adding.
         */
        if (address.protocol == "SSL" || address.protocol == "SASL_SSL") {
            trust.pemRoots()?.let { roots ->
                this["ssl.truststore.type"] = "PEM"
                this["ssl.truststore.certificates"] = roots
            }
        }
        // The client's own certificate, for a cluster that asks for one; PEM in, as the trust store is.
        if (client != null) {
            this["ssl.keystore.type"] = "PEM"
            this["ssl.keystore.certificate.chain"] = client.chain
            this["ssl.keystore.key"] = client.key
        }
        if (login != null) {
            val module = if (address.mechanism == "PLAIN") {
                "org.apache.kafka.common.security.plain.PlainLoginModule"
            } else {
                "org.apache.kafka.common.security.scram.ScramLoginModule"
            }
            this["sasl.mechanism"] = address.mechanism
            this["sasl.jaas.config"] =
                "$module required username=\"${quoted(login.first)}\" password=\"${quoted(login.second)}\";"
        }
    }

    private fun node(node: Node): Map<String, Any?> = mapOf(
        "id" to node.id(),
        "host" to node.host(),
        "port" to node.port(),
        "rack" to node.rack(),
    )

    companion object {
        /** The plugin's declared name for its kind; the key in front of it is the plugin's. */
        const val KIND = "kafka"

        /** Formats rather than behaviour: how much one answer may hold. */
        const val MAX_TOPICS = 500
        const val MAX_GROUPS = 500

        /** How many records one write may carry: a batch, not a bulk load. */
        const val MAX_RECORDS = 100

        /** `user:password`, or its base64 as some people paste it - the reading ConnectionProbe gives Basic. */
        fun loginOf(secret: String): Pair<String, String>? {
            val typed = secret.trim()
            val plain = if (':' in typed) {
                typed
            } else {
                runCatching { String(Base64.getDecoder().decode(typed), Charsets.UTF_8) }.getOrNull()
                    ?.takeIf { ':' in it } ?: return null
            }
            val user = plain.substringBefore(':')
            return if (user.isEmpty()) null else user to plain.substringAfter(':')
        }

        /** A JAAS string value: a quote or a backslash in a password would otherwise end it. */
        private fun quoted(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")
    }
}
