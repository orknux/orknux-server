package io.mszymanski.orknux.connector.connection

import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.connector.security.HeldCredential
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Why a Teams bot could not do what it was asked, in words. */
class TeamsBotException(message: String) : RuntimeException(message)

/**
 * A [ConnectionType.TEAMS] bot's outgoing half: the token it answers with, and
 * the answer.
 *
 * Written out rather than taken from a library, which AGENTS.md asks a reason
 * for. Microsoft's SDK for this - the Microsoft 365 Agents SDK, which replaced
 * the Bot Framework SDK - comes for C#, JavaScript and Python only, and the Java
 * Bot Framework SDK was retired before it. What is left is two documented calls:
 * a client-credentials token from the bot's own tenant, for the Bot Framework's
 * audience, and a POST of an activity to the conversation it answers, at the
 * address the incoming message named. Both go through [ProxyRouter], so a bot
 * reaches Microsoft where an administrator allows this server to.
 *
 * Where a reply goes is the address Teams sent the message from - its
 * `serviceUrl` - which the inbound half keeps on the connection's own url; for a
 * single-tenant bot it is one address and does not move.
 */
@Component
class TeamsBot(
    private val credentials: ConnectionCredentials,
    private val router: ProxyRouter,
    private val mapper: ObjectMapper,
    @Value("\${orknux.teams.login-url:$LOGIN_URL}") private val loginUrl: String = LOGIN_URL,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private data class App(val clientId: String, val tenantId: String, val secret: String)

    private data class Token(val value: String, val until: Instant)

    private val tokens = ConcurrentHashMap<String, Token>()

    /** The Test: asks the tenant for a token, which needs the app id, the tenant and the secret to agree. */
    fun check(connection: WorkspaceConnection): CheckResult = try {
        val app = appOf(connection)
        tokens.remove(keyOf(app))
        tokenFor(app)
        CheckResult(CheckOutcome.CONNECTED, "The tenant gave the bot ${app.clientId} a token")
    } catch (refused: TeamsBotException) {
        CheckResult(CheckOutcome.FAILED, refused.message.orEmpty())
    }

    /**
     * Posts [text] into the conversation [conversationId], under [replyToId]
     * where there is one - a channel message's thread - as the bot.
     */
    fun send(connection: WorkspaceConnection, conversationId: String, text: String, replyToId: String?): Delivery {
        val serviceUrl = connection.url.trimEnd('/')
        // Only Teams moves it off the Bot Framework's address: the inbound half keeps it, for Microsoft's own hosts only.
        if (serviceUrl == TEAMS_API_URL || serviceUrl.isBlank()) {
            return Delivery.NotPossible(
                "${connection.name} has not heard from Teams yet, so it does not know where to answer; write to the bot in Teams first",
            )
        }
        return try {
            val app = appOf(connection)
            val activity = mapOf("type" to "message", "text" to text, "textFormat" to "markdown") +
                (if (replyToId.isNullOrBlank()) emptyMap() else mapOf("replyToId" to replyToId))
            val address = "$serviceUrl/v3/conversations/${encoded(conversationId)}/activities" +
                (if (replyToId.isNullOrBlank()) "" else "/${encoded(replyToId)}")
            val answered = post(app, address, mapper.writeValueAsString(activity))
            when (answered.statusCode()) {
                in 200..299 -> Delivery.Sent(conversationId, runCatching { mapper.readTree(answered.body()).path("id").stringValue(null) }.getOrNull())
                401, 403 -> Delivery.Refused("Teams refused the bot's token (${answered.statusCode()}): is the bot's app id the one the Azure Bot has?")
                404 -> Delivery.Refused("Teams has no such conversation (404); the bot may have been removed from it")
                else -> Delivery.Refused("Teams answered ${answered.statusCode()}")
            }
        } catch (refused: TeamsBotException) {
            Delivery.Refused(refused.message.orEmpty())
        }
    }

    private fun post(app: App, address: String, body: String, again: Boolean = true): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(address))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Authorization", "Bearer ${tokenFor(app).value}")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val answered = send(request)
        // A token the far end no longer takes: forget it and ask again, once.
        if (answered.statusCode() == 401 && again) {
            tokens.remove(keyOf(app))
            return post(app, address, body, again = false)
        }
        return answered
    }

    private fun appOf(connection: WorkspaceConnection): App {
        val held = credentials.teamsApp(connection)
            ?: throw TeamsBotException("The Teams connection ${connection.name} needs the bot's app id and its tenant")
        val secret = when (val read = held.secret) {
            is HeldCredential.Held -> read.value
            HeldCredential.Absent -> throw TeamsBotException("The Teams connection ${connection.name} has no client secret set")
            is HeldCredential.Missing -> throw TeamsBotException("The Teams connection ${connection.name} reads a workspace variable that no longer exists")
            is HeldCredential.Empty -> throw TeamsBotException("The Teams connection ${connection.name} reads the variable ${read.name}, which has no value yet")
            is HeldCredential.Sealed -> throw TeamsBotException(
                "The Teams connection ${connection.name}'s secret cannot be read with this installation's secret key; set it again",
            )
        }
        return App(held.clientId, held.tenantId, secret)
    }

    private fun keyOf(app: App) = "${app.tenantId}/${app.clientId}/${app.secret.hashCode()}"

    private fun tokenFor(app: App): Token {
        val key = keyOf(app)
        tokens[key]?.takeIf { it.until.isAfter(Instant.now()) }?.let { return it }
        val form = listOf(
            "grant_type" to "client_credentials",
            "client_id" to app.clientId,
            "client_secret" to app.secret,
            "scope" to SCOPE,
        ).joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
        val request = HttpRequest.newBuilder(URI.create("${loginUrl.trimEnd('/')}/${encoded(app.tenantId)}/oauth2/v2.0/token"))
            .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val answered = send(request)
        val read = runCatching { mapper.readTree(answered.body()) }.getOrNull()
        if (answered.statusCode() !in 200..299) {
            // Entra's own words - AADSTS7000215, "Invalid client secret provided" - which are what its documentation is indexed by.
            val said = read?.path("error_description")?.stringValue(null)?.lineSequence()?.firstOrNull()
            throw TeamsBotException("The tenant refused the bot's app id and secret (${answered.statusCode()})" + (said?.let { ": $it" } ?: ""))
        }
        val value = read?.path("access_token")?.stringValue(null)?.ifBlank { null }
            ?: throw TeamsBotException("The tenant gave no token")
        val seconds = read.path("expires_in").asLong(DEFAULT_TOKEN_SECONDS)
        return Token(value, Instant.now().plusSeconds((seconds - TOKEN_MARGIN_SECONDS).coerceAtLeast(1))).also { tokens[key] = it }
    }

    private fun send(request: HttpRequest): HttpResponse<String> = try {
        router.client().send(router.authorized(request), HttpResponse.BodyHandlers.ofString())
    } catch (failed: java.io.IOException) {
        log.debug("Teams could not be reached", failed)
        throw TeamsBotException("Microsoft could not be reached: ${failed.message ?: failed.javaClass.simpleName}")
    } catch (failed: InterruptedException) {
        java.lang.Thread.currentThread().interrupt()
        throw TeamsBotException("Interrupted while asking Microsoft")
    }

    private fun encoded(part: String) = URLEncoder.encode(part, Charsets.UTF_8).replace("+", "%20")

    companion object {
        const val LOGIN_URL = "https://login.microsoftonline.com"

        /** The Bot Framework's audience: a token for it is what a reply carries. */
        const val SCOPE = "https://api.botframework.com/.default"

        const val TIMEOUT_SECONDS = 20L
        const val DEFAULT_TOKEN_SECONDS = 3600L
        const val TOKEN_MARGIN_SECONDS = 60L
    }
}
