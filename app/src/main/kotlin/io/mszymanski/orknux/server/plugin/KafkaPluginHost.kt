package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.KafkaMetadata
import io.mszymanski.orknux.connector.connection.KafkaRead
import io.mszymanski.orknux.connector.connection.KafkaRecord
import io.mszymanski.orknux.connector.connection.KafkaTarget
import org.springframework.stereotype.Component
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * `orknux.kafka.metadata` and `orknux.kafka.produce`, on the server's side of the door.
 *
 * `[connection, { what, name?, query?, limit?, internal? }]` in, what the
 * cluster says - or `{ error }` - out. Scoped like the Slack doors: [on] is the
 * run's own workspace, and a connection of another reads as deleted.
 */
@Component
class KafkaPluginHost(
    private val kafka: KafkaMetadata,
    private val mapper: ObjectMapper,
    private val drafts: DraftConnections,
) {

    fun metadata(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) return refusal("kafka.metadata takes a connection, what to read, and its arguments")
        val connection = target(given.get(0)).getOrElse { return refusal(it.message.orEmpty()) }

        val asked = given.get(1)?.takeIf { it.isObject } ?: return refusal("what to read has to be an object")
        val query = text(asked, "query").orEmpty()
        val limit = asked.get("limit")?.takeIf { it.isNumber }?.asInt() ?: DEFAULT_LIMIT

        val read = when (val what = text(asked, "what").orEmpty()) {
            "cluster" -> kafka.cluster(connection, on)
            "topics" -> kafka.topics(connection, query, asked.get("internal")?.asBoolean() == true, limit, on)
            "topic" -> kafka.topic(connection, text(asked, "name")?.takeIf { it.isNotBlank() } ?: return refusal("which topic? pass its name"), on)
            "groups" -> kafka.groups(connection, query, limit, on)
            "group" -> kafka.group(connection, text(asked, "name")?.takeIf { it.isNotBlank() } ?: return refusal("which consumer group? pass its id as name"), on)
            else -> return refusal("$what is not something this reads; it reads cluster, topics, topic, groups and group")
        }
        return answer(read)
    }

    /**
     * `orknux.kafka.produce`: `[connection, { topic, records: [{ value, key?,
     * headers?, partition? }] }]` in, what was written - or `{ error }` - out.
     * The same connection rules as a read; see [KafkaMetadata.produce].
     */
    fun produce(argument: String, on: Long?): String {
        val given = runCatching { mapper.readTree(argument) }.getOrNull()
            ?: return refusal("the arguments were not JSON")
        if (!given.isArray || given.size() < 2) return refusal("kafka.produce takes a connection, a topic and the records to write")
        val connection = target(given.get(0)).getOrElse { return refusal(it.message.orEmpty()) }
        val asked = given.get(1)?.takeIf { it.isObject } ?: return refusal("what to write has to be an object")
        val topic = text(asked, "topic")?.trim().orEmpty()
        val records = asked.get("records")?.takeIf { it.isArray }?.values()?.map { one ->
            KafkaRecord(
                value = one.get("value")?.takeIf { it.isTextual }?.asString(),
                key = one.get("key")?.takeIf { it.isTextual }?.asString(),
                headers = one.get("headers")?.takeIf { it.isObject }?.properties()
                    ?.associate { (name, value) -> name to (if (value.isTextual) value.asString() else value.toString()) }
                    .orEmpty(),
                partition = one.get("partition")?.takeIf { it.isNumber }?.asInt(),
            )
        }.orEmpty()
        return answer(kafka.produce(connection, topic, records, on))
    }

    /** The connection a guest named: a saved one by its id, or the Add dialog's by its test's token. */
    private fun target(id: JsonNode?): Result<KafkaTarget> {
        val found = when {
            id == null -> null
            id.isNumber -> KafkaTarget.Saved(id.asLong())
            id.isTextual -> id.asString().trim().toLongOrNull()?.let { KafkaTarget.Saved(it) }
            id.isObject && id.path("draft").isString ->
                drafts.find(id.path("draft").asString())?.let { KafkaTarget.Draft(it) }
                    ?: return Result.failure(IllegalStateException("the connection being tested is no longer being tested"))
            else -> null
        }
        return found?.let { Result.success(it) }
            ?: Result.failure(IllegalArgumentException("there is no Kafka connection to go through; pass one"))
    }

    private fun answer(read: KafkaRead): String = when (read) {
        is KafkaRead.Found -> mapper.writeValueAsString(read.answer)
        is KafkaRead.NotPossible -> refusal(read.reason)
        is KafkaRead.Refused -> refusal(read.reason)
    }

    private fun text(node: JsonNode, field: String): String? =
        node.get(field)?.takeIf { it.isTextual }?.asString()

    private fun refusal(why: String): String =
        mapper.writeValueAsString(mapper.createObjectNode().put("error", why))

    private companion object {
        const val DEFAULT_LIMIT = 100
    }
}
