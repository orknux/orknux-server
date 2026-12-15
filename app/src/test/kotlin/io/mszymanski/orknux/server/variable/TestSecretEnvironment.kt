package io.mszymanski.orknux.server.variable

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import java.util.concurrent.ConcurrentHashMap

/**
 * The process environment External Secrets reads, stood in for across the
 * whole suite: a test cannot set the JVM's real environment, and a stand-in
 * declared on one class would be a Spring context of its own, held for the
 * rest of the run - the 1.6.0 build's SQLite leg ran out of heap on such
 * contexts. A plain configuration in the scanned package is in every context
 * instead, and holds nothing unless [EnvSecretSyncTest] puts something in.
 */
@Configuration
class TestSecretEnvironment {
    @Bean
    @Primary
    fun standIn(): SecretEnvironment = SecretEnvironment { HELD }

    companion object {
        val HELD: MutableMap<String, String> = ConcurrentHashMap()
    }
}
