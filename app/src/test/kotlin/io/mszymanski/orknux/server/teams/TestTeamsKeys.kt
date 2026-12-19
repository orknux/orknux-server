package io.mszymanski.orknux.server.teams

import io.mszymanski.orknux.connector.connection.IncomingEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.event.EventListener
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Microsoft's keys, stood in for across the whole suite: a test signs a token
 * with [PAIR] and the decoder checks it with the public half, through the same
 * validator the real one uses. Suite-wide rather than on one class for the
 * reason [io.mszymanski.orknux.server.variable.TestSecretEnvironment] gives - a
 * stand-in on one class is a Spring context of its own. Also keeps what was
 * raised, since a Teams message is delivered on a thread of its own.
 */
@Configuration
class TestTeamsKeys {
    @Bean
    @Primary
    fun standInKeys(): TeamsTokenKeys = TeamsTokenKeys { keysAt, issuer, audience ->
        ASKED.add(keysAt)
        NimbusJwtDecoder.withPublicKey(PAIR.public as RSAPublicKey).build().apply {
            setJwtValidator(TeamsTokenKeysConfig.validator(issuer, audience))
        }
    }

    @EventListener
    fun heard(event: IncomingEvent) {
        RAISED.add(event)
    }

    companion object {
        val PAIR = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()!!
        val ASKED: MutableList<String> = CopyOnWriteArrayList()
        val RAISED: MutableList<IncomingEvent> = CopyOnWriteArrayList()
    }
}
