package io.mszymanski.orknux.server.teams

import io.mszymanski.orknux.connector.connection.ConnectionType
import io.mszymanski.orknux.connector.connection.IncomingAction
import io.mszymanski.orknux.connector.connection.IncomingEvent
import io.mszymanski.orknux.connector.connection.WorkspaceConnectionRepository
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.security.TEAMS_MESSAGES_PATH
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.ResponseEntity
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoder
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTimestampValidator
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Where Teams delivers a bot's messages: the messaging endpoint an Azure Bot -
 * or a custom engine agent, which is one underneath - is set to, as
 * `/api/teams/{connection}/messages`.
 *
 * Open, because Microsoft cannot sign in here, and proven instead: every
 * request carries a token Microsoft signed for this bot, which is checked -
 * signature against Microsoft's published keys, issuer, audience (the bot's app
 * id), time - before a word of the body is believed. A request that fails is a
 * 401 and nothing else happens.
 *
 * A message raises the same [IncomingEvent]s a Slack message does, so the
 * triggers, workflows and agents that answer Slack answer Teams the same way:
 * MESSAGE for every one, and MENTION where the bot was addressed - always in a
 * direct chat, and in a channel or group chat when it was @mentioned, which in
 * a channel is the only time Teams delivers one at all. The context carries
 * what a reply needs: `channel` is the conversation, `threadTs` the message
 * answered, and the built-in reply action posts there through [TeamsBot].
 *
 * The answer to Teams is immediate and empty. Matching and running happen on a
 * thread of their own: Teams waits fifteen seconds and then sends the message
 * again, and an agent thinks for longer than that.
 */
@RestController
class TeamsMessagesAPI(
    private val connections: WorkspaceConnectionRepository,
    private val keys: TeamsTokenKeys,
    private val events: ApplicationEventPublisher,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("$TEAMS_MESSAGES_PATH/{connectionId}/messages")
    fun receive(
        @PathVariable connectionId: Long,
        @RequestHeader(name = "Authorization", required = false) authorization: String?,
        @RequestBody body: String,
    ): ResponseEntity<Void> {
        val connection = connections.findByIdOrNull(connectionId)?.takeIf { it.type == ConnectionType.TEAMS }
            ?: return ResponseEntity.notFound().build()
        val appId = connection.clientId?.trim()?.ifEmpty { null }
        val tenantId = connection.tenantId?.trim()?.ifEmpty { null }
        if (appId == null || tenantId == null) {
            log.info("A Teams message for connection {} arrived before its app id and tenant were set", connectionId)
            return ResponseEntity.notFound().build()
        }
        val activity = runCatching { mapper.readTree(body) }.getOrNull()?.takeIf { it.isObject }
            ?: return ResponseEntity.badRequest().build()
        val serviceUrl = activity.text("serviceUrl")

        val token = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
        val refused = token?.let { proven(it, appId, tenantId, serviceUrl) } ?: "it carried no token"
        if (refused.isNotEmpty()) {
            log.warn("A Teams message for connection {} was refused: {}", connectionId, refused)
            return ResponseEntity.status(401).build()
        }

        if (activity.text("type") != "message") return ResponseEntity.ok().build()

        /*
         * Where answers go is where this one came from. Kept on the row, after
         * the token was proven and only for one of Microsoft's own hosts, so
         * nothing but Teams can move it.
         */
        if (serviceUrl != null && trusted(serviceUrl) && connection.url != serviceUrl) {
            connection.url = serviceUrl
            connections.save(connection)
        }

        val raised = raised(activity, connectionId, connection.workspaceId)
        Thread.ofVirtual().name("teams-message-$connectionId").start {
            raised.forEach { event ->
                runCatching { events.publishEvent(event) }
                    .onFailure { log.warn("A Teams {} on connection {} could not be delivered", event.action, connectionId, it) }
            }
        }
        return ResponseEntity.ok().build()
    }

    /** Empty when [token] is Microsoft's, for this bot; otherwise why not. */
    private fun proven(token: String, appId: String, tenantId: String, serviceUrl: String?): String {
        val issuer = runCatching { com.nimbusds.jwt.SignedJWT.parse(token).jwtClaimsSet.issuer }.getOrNull()
            ?: return "its token could not be read"
        val keysAt = keysFor(issuer, tenantId) ?: return "its token was issued by $issuer, which is not Microsoft's for this bot"
        val jwt = try {
            keys.decoder(keysAt, issuer, appId).decode(token)
        } catch (failure: Exception) {
            return "its token did not hold: ${failure.message}"
        }
        // The Bot Framework says which address it signed for; a body naming another is not the one it signed.
        val signedFor = jwt.getClaimAsString("serviceurl")
        if (signedFor != null && serviceUrl != null && signedFor.trimEnd('/') != serviceUrl.trimEnd('/')) {
            return "its token was for $signedFor and the message names $serviceUrl"
        }
        return ""
    }

    /** Where the keys for a token from [issuer] are published, or null for an issuer that is not Microsoft's for this bot. */
    private fun keysFor(issuer: String, tenantId: String): String? = when (issuer.trimEnd('/')) {
        BOT_FRAMEWORK_ISSUER -> BOT_FRAMEWORK_KEYS
        "https://sts.windows.net/$tenantId", "https://login.microsoftonline.com/$tenantId/v2.0" ->
            "https://login.microsoftonline.com/$tenantId/discovery/v2.0/keys"
        else -> null
    }

    private fun raised(activity: JsonNode, connectionId: Long, workspaceId: Long): List<IncomingEvent> {
        val conversation = activity.path("conversation")
        val kind = conversation.text("conversationType") ?: "personal"
        val botId = activity.path("recipient").text("id")
        val mentioned = activity.path("entities").let { entities ->
            entities.isArray && entities.any { it.text("type") == "mention" && it.path("mentioned").text("id") == botId }
        }
        val context = buildMap {
            put("connection", connectionId.toString())
            conversation.text("id")?.let { put("channel", it) }
            activity.text("id")?.let { put("ts", it); put("threadTs", it) }
            (activity.path("from").text("aadObjectId") ?: activity.path("from").text("id"))?.let { put("user", it) }
            activity.path("from").text("name")?.let { put("userName", it) }
            put("channelType", kind)
            activity.path("channelData").path("team").text("id")?.let { put("teamId", it) }
            (activity.path("channelData").path("tenant").text("id") ?: conversation.text("tenantId"))?.let { put("tenantId", it) }
            put("source", "teams")
        }
        // The bot's own mention is how it was addressed, not part of what was said to it.
        val own = activity.path("entities").takeIf { it.isArray }?.filter { it.text("type") == "mention" && it.path("mentioned").text("id") == botId }
            ?.mapNotNull { it.text("text") }.orEmpty()
        val text = said(own.fold(activity.text("text").orEmpty()) { written, mention -> written.replace(mention, "") })
        val actions = listOf(IncomingAction.MESSAGE) + if (kind == "personal" || mentioned) listOf(IncomingAction.MENTION) else emptyList()
        return actions.map { IncomingEvent(connectionId, workspaceId, it, text, context) }
    }

    private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isTextual }?.asString()?.ifBlank { null }

    companion object {
        const val BOT_FRAMEWORK_ISSUER = "https://api.botframework.com"
        const val BOT_FRAMEWORK_KEYS = "https://login.botframework.com/v1/.well-known/keys"

        /** The hosts Teams sends from, and so the only ones a reply is ever posted to. */
        fun trusted(serviceUrl: String): Boolean {
            val host = runCatching { URI(serviceUrl) }.getOrNull()?.takeIf { it.scheme == "https" }?.host?.lowercase() ?: return false
            return host.endsWith(".trafficmanager.net") || host.endsWith(".botframework.com") || host.endsWith(".teams.microsoft.com")
        }

        /**
         * What was said, as plain text: Teams writes an @mention as
         * `<at>Name</at>` and formats with HTML, neither of which a model or a
         * command parser wants; other people's names stay as names. The bot's
         * own mention is taken out before this.
         */
        fun said(text: String): String = text
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>"), "\n")
            .replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
            .lines().joinToString("\n") { it.trim() }
            .trim()
    }
}

/** Decoders for Microsoft's tokens, by where their keys are; a seam so a test can sign with a key of its own. */
fun interface TeamsTokenKeys {
    fun decoder(keysAt: String, issuer: String, audience: String): JwtDecoder
}

@Configuration
class TeamsTokenKeysConfig {

    /**
     * Nimbus, through Spring Security, as the OIDC sign-in decodes its tokens:
     * keys fetched from where Microsoft publishes them, through the proxy rules,
     * and cached by the decoder; one decoder per place, issuer and bot.
     */
    @Bean
    fun teamsTokenKeys(proxies: ProxyRouter): TeamsTokenKeys {
        val rest = RestTemplate().apply {
            requestFactory = JdkClientHttpRequestFactory(proxies.builder().connectTimeout(Duration.ofSeconds(10)).build())
                .apply { setReadTimeout(Duration.ofSeconds(10)) }
        }
        val made = ConcurrentHashMap<String, JwtDecoder>()
        return TeamsTokenKeys { keysAt, issuer, audience ->
            made.computeIfAbsent("$keysAt|$issuer|$audience") {
                NimbusJwtDecoder.withJwkSetUri(keysAt).restOperations(rest).build().apply {
                    setJwtValidator(validator(issuer, audience))
                }
            }
        }
    }

    companion object {
        /** In time, from [issuer], and for [audience] - the bot's app id, or the same as a URI. */
        fun validator(issuer: String, audience: String) = DelegatingOAuth2TokenValidator<Jwt>(
            JwtTimestampValidator(Duration.ofMinutes(5)),
            JwtIssuerValidator(issuer),
            { jwt: Jwt ->
                if (jwt.audience.orEmpty().any { it == audience || it == "api://$audience" }) {
                    OAuth2TokenValidatorResult.success()
                } else {
                    OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "the token is not for the bot $audience", null))
                }
            },
        )
    }
}
