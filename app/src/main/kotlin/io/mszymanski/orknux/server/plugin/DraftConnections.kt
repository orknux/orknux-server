package io.mszymanski.orknux.server.plugin

import io.mszymanski.orknux.connector.connection.WorkspaceConnection
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Connections the Add dialog is testing, held for as long as the test runs.
 *
 * A plugin's check reaches its host itself when it has the address and the
 * credential in hand, which the draft's handle gives it. A kind whose host the
 * server speaks to - Kafka, through [KafkaPluginHost] - has the plugin pass the
 * connection back, and a saved one is found by its id. An unsaved one has none,
 * so the check failed on every connection somebody was still adding. It is held
 * here under a token nobody can guess, and only between [hold] and the end of
 * its block: a door accepts a draft only while its own test is running, so a
 * plugin cannot name one to reach an address nobody typed.
 */
@Component
class DraftConnections {

    private val held = ConcurrentHashMap<String, WorkspaceConnection>()

    /** [draft] under a fresh token for the duration of [during], which is given the token. */
    fun <T> hold(draft: WorkspaceConnection, during: (String) -> T): T {
        val token = UUID.randomUUID().toString()
        held[token] = draft
        try {
            return during(token)
        } finally {
            held.remove(token)
        }
    }

    /** The draft a token names, while its test is still running. */
    fun find(token: String): WorkspaceConnection? = held[token]
}
