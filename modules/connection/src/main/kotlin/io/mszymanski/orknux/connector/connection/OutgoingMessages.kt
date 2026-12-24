package io.mszymanski.orknux.connector.connection

import com.slack.api.methods.SlackApiException
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import java.time.Duration

/** What became of a message a workflow asked to send. */
sealed interface Delivery {

    /** Sent. [ts] is the message's own timestamp, which is what a reply threads onto. */
    data class Sent(val channel: String, val ts: String?) : Delivery

    /**
     * Nothing was sent, and it was not a failure: a connection with no
     * credentials, or a service this does not speak yet. The step reports it and
     * the run carries on, because a half-drawn workflow is not a broken one.
     */
    data class NotPossible(val reason: String) : Delivery

    /** Tried and refused. The step fails with this, because somebody meant it to send. */
    data class Refused(val reason: String) : Delivery
}

/**
 * Sends what a workflow decided to say.
 *
 * Here rather than in the server because this is where the credentials are: the
 * connection module owns the row, holds the token, and is the only thing that
 * decrypts it. The server asks for a message to go out and is told what
 * happened; it never sees the key.
 *
 * Only Slack for now, and only messages. The other services have connections and
 * no runtime, which is said plainly rather than pretended around.
 */
@Component
class OutgoingMessages(
    private val reach: ConnectionReach,
    private val connections: WorkspaceConnectionRepository,
    private val directory: SlackDirectory,
    /** Where the bot token comes from: the connection's own copy, or a workspace secret. */
    private val credentials: ConnectionCredentials,
    slackClients: SlackClients,
    /** Where a post into a thread is said, for a working mark there to be put back; see [SlackPosted]. */
    private val events: org.springframework.context.ApplicationEventPublisher? = null,
    /** What a Teams bot answers with; null only where a test builds this by hand. */
    private val teams: TeamsBot? = null,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Not `Slack.getInstance()`: that one carries the SDK's own HTTP client and
     * would post to Slack without ever asking whether a proxy rule covers the
     * address. See [SlackClients].
     */
    private val slack = slackClients.webApi

    /**
     * @param target where it goes, exactly as somebody typed it: `#general`,
     *   `general`, `@alice`, an address, or an id pasted out of Slack. Resolved
     *   to Slack's own id before it is posted — see below.
     * @param threadTs when set, the message joins that thread instead of the
     *   channel. This is what makes a workflow answer where it was asked.
     * @param on the only workspace whose connections this may send through, or
     *   null for a caller that answers to no one workspace. A boundary, not a
     *   filter, exactly as [SlackThreads.read] takes one: a script hands over a
     *   connection id it was given, and without this, posting through another
     *   workspace's Slack was a matter of guessing a number. An action passes
     *   null because it resolved the connection from the workspace's own config.
     */
    fun send(connectionId: Long, target: String, text: String, threadTs: String? = null, on: Long? = null): Delivery {
        val connection = connections.findByIdOrNull(connectionId)
            ?: return Delivery.NotPossible("the connection it sends through has been deleted")

        // Said as though it were not there, which is what it is to this caller.
        if (!reach.allows(on, connection)) {
            return Delivery.NotPossible("the connection it sends through has been deleted")
        }

        // A Teams bot answers in the conversation a message came from: [target] is its id, [threadTs] the message answered.
        if (connection.type == ConnectionType.TEAMS && teams != null) {
            return teams.send(connection, target, text, threadTs)
        }

        if (connection.type != ConnectionType.SLACK) {
            return Delivery.NotPossible("${connection.type} connections cannot send messages yet")
        }

        val token = credentials.secretOf(connection).credential
            ?: return Delivery.NotPossible("${connection.name} has no bot token stored")

        // The token that opens the socket is not the token that posts. Saying so
        // here saves reading an `invalid_auth` from Slack and guessing why.
        if (token.startsWith(APP_TOKEN_PREFIX)) {
            return Delivery.Refused(
                "${connection.name} has an app-level token where its bot token belongs; " +
                    "posting needs the xoxb- token",
            )
        }

        /*
         * What was typed, turned into what Slack answers to.
         *
         * `chat.postMessage` resolves a channel *name* itself and does not
         * resolve a person's handle: "@alice" in that argument is a
         * `channel_not_found`, and a person is reached by their user id. So the
         * one field a workflow fills in cannot be handed over as it stands, and
         * the fix belongs here rather than in a rule people have to remember
         * about which sigil to type.
         *
         * Falling back to what was typed is deliberate. A name the connection's
         * listing does not hold is not a name Slack does not have - a private
         * channel this bot is in is the obvious case - and Slack's own answer
         * about it is better than one invented here.
         */
        val channel = directory.resolve(connectionId, target) ?: target

        return try {
            val answer = slack.methods(token).chatPostMessage { request ->
                request.channel(channel).text(text)
                if (!threadTs.isNullOrBlank()) request.threadTs(threadTs)
                request
            }

            if (answer.isOk) {
                if (!threadTs.isNullOrBlank()) runCatching { events?.publishEvent(SlackPosted(connectionId, answer.channel ?: channel, threadTs)) }
                Delivery.Sent(answer.channel ?: channel, answer.ts)
            } else {
                // Slack's own words: `channel_not_found`, `not_in_channel`,
                // `invalid_auth`. Passed through rather than reworded, because
                // they are what the Slack documentation is indexed by.
                Delivery.Refused(answer.error ?: "Slack refused the message")
            }
        } catch (failure: Exception) {
            log.warn("Could not post to Slack on connection {}", connectionId, failure)
            Delivery.Refused(failure.message ?: "Slack could not be reached")
        }
    }

    /**
     * Posts Block Kit [blocks] - JSON, an array - into a thread, with [text] as
     * what a notification or an old client shows instead. How a question an
     * agent asks reaches a Slack thread as buttons; see `SlackChoice`.
     */
    fun sendBlocks(connectionId: Long, channel: String, text: String, blocks: String, threadTs: String?, on: Long? = null): Delivery {
        val token = when (val held = tokenFor(connectionId, on)) {
            is Delivery -> return held
            else -> held as String
        }
        return try {
            val answer = slack.methods(token).chatPostMessage { request ->
                request.channel(channel).text(text).blocksAsString(blocks)
                if (!threadTs.isNullOrBlank()) request.threadTs(threadTs)
                request
            }
            if (answer.isOk) {
                if (!threadTs.isNullOrBlank()) runCatching { events?.publishEvent(SlackPosted(connectionId, answer.channel ?: channel, threadTs)) }
                Delivery.Sent(answer.channel ?: channel, answer.ts)
            } else {
                Delivery.Refused(answer.error ?: "Slack refused the message")
            }
        } catch (failure: Exception) {
            log.warn("Could not post to Slack on connection {}", connectionId, failure)
            Delivery.Refused(failure.message ?: "Slack could not be reached")
        }
    }

    /**
     * Sets what [slackUser] sees on the app's Home tab: [view], a Block Kit
     * `home` view as JSON. Slack keeps one per user and app, so publishing
     * again replaces it.
     *
     * Tried again where Slack was unreachable, busy or failing: until a view is
     * published Slack goes on showing that person its loading state, and nothing
     * asks again before they open the tab once more. Not where Slack refused it
     * for a reason that will be the same a second later. [wanted] is asked before
     * each try, so a view that has been overtaken by a newer one is not put over it.
     */
    fun publishHome(
        connectionId: Long,
        slackUser: String,
        view: String,
        on: Long? = null,
        wanted: () -> Boolean = { true },
    ): Delivery {
        val token = when (val held = tokenFor(connectionId, on)) {
            is Delivery -> return held
            else -> held as String
        }
        var wait = Duration.ZERO
        var tried = 0
        while (true) {
            java.lang.Thread.sleep(wait)
            if (!wanted()) return Delivery.NotPossible("a newer Home view was drawn")
            var asked: Duration? = null
            val refused = try {
                val answer = slack.methods(token).viewsPublish { request -> request.userId(slackUser).viewAsString(view) }
                if (answer.isOk) return Delivery.Sent(slackUser, null)
                Delivery.Refused(answer.error ?: "Slack refused the Home view").also { if (it.reason !in PASSING) return it }
            } catch (failure: Exception) {
                log.warn("Could not publish a Slack Home view on connection {}: {}", connectionId, failure.message)
                asked = (failure as? SlackApiException)?.response?.header("Retry-After")?.toLongOrNull()?.let(Duration::ofSeconds)
                Delivery.Refused(failure.message ?: "Slack could not be reached")
            }
            if (tried == HOME_WAITS.size) return refused
            // As long as Slack asked for, where it did, up to a bound: past that the person has gone or opened it again.
            wait = maxOf(HOME_WAITS[tried++], minOf(asked ?: Duration.ZERO, LONGEST_HOME_WAIT))
        }
    }

    /** Rewrites a message this app posted - a question's buttons replaced by what was chosen. */
    fun update(connectionId: Long, channel: String, ts: String, text: String, blocks: String? = null): Delivery {
        val token = when (val held = tokenFor(connectionId, null)) {
            is Delivery -> return held
            else -> held as String
        }
        return try {
            val answer = slack.methods(token).chatUpdate { request ->
                request.channel(channel).ts(ts).text(text)
                if (blocks != null) request.blocksAsString(blocks)
                request
            }
            if (answer.isOk) Delivery.Sent(answer.channel ?: channel, answer.ts) else Delivery.Refused(answer.error ?: "Slack refused the update")
        } catch (failure: Exception) {
            log.warn("Could not update a Slack message on connection {}", connectionId, failure)
            Delivery.Refused(failure.message ?: "Slack could not be reached")
        }
    }

    /** The bot token to post with, or why there is none. */
    private fun tokenFor(connectionId: Long, on: Long?): Any {
        val connection = connections.findByIdOrNull(connectionId)
            ?: return Delivery.NotPossible("the connection it sends through has been deleted")
        if (!reach.allows(on, connection)) return Delivery.NotPossible("the connection it sends through has been deleted")
        if (connection.type != ConnectionType.SLACK) return Delivery.NotPossible("${connection.type} connections cannot send messages yet")
        val token = credentials.secretOf(connection).credential
            ?: return Delivery.NotPossible("${connection.name} has no bot token stored")
        if (token.startsWith(APP_TOKEN_PREFIX)) {
            return Delivery.Refused("${connection.name} has an app-level token where its bot token belongs; posting needs the xoxb- token")
        }
        return token
    }

    private companion object {
        const val APP_TOKEN_PREFIX = "xapp-"

        /** How long a Home view waits before each further try. */
        val HOME_WAITS: List<Duration> = listOf(Duration.ofSeconds(1), Duration.ofSeconds(4))
        val LONGEST_HOME_WAIT: Duration = Duration.ofSeconds(30)

        /** Slack's own words for "not now", as opposed to "not this". */
        val PASSING = setOf("ratelimited", "internal_error", "fatal_error", "service_unavailable", "request_timeout")
    }
}

/**
 * A button pressed, or a choice submitted, on a message this app posted -
 * Slack's `block_actions`, over the same socket mentions arrive on. Published
 * as it came, like [IncomingEvent]; what it answers is the app's business.
 *
 * @param actionId the button's own id, which names what it answers.
 * @param chosen the values chosen: the button's own, or the ticked boxes' where
 *   the message asked for several and this is its Submit.
 */
data class SlackChoice(
    val connectionId: Long,
    val workspaceId: Long,
    val actionId: String,
    val chosen: List<String>,
    val userId: String?,
    val userName: String?,
    val channel: String?,
    val messageTs: String?,
)

/**
 * Somebody opened the app in Slack - Slack's `app_home_opened`, over the same
 * socket mentions arrive on. Published as it came; what the Home tab shows is
 * the app's business. [tab] is `home` or `messages`.
 */
data class SlackHomeOpened(
    val connectionId: Long,
    val workspaceId: Long,
    val userId: String,
    val slackWorkspaceId: String?,
    val tab: String?,
)

/**
 * The bot posted into [threadTs]. Slack takes an app's "is typing…" off a
 * thread the moment the app posts there, so an agent that says "checking the
 * build" and carries on would look finished; whoever showed the mark hears
 * this and puts it back while the work goes on.
 */
data class SlackPosted(val connectionId: Long, val channel: String, val threadTs: String)

/**
 * A person wrote in [threadTs] - any message, a mention or not. Slack takes an
 * app's "is typing…" off a thread when anybody posts in it, not only the app,
 * so somebody adding a line while the agent works left it looking finished;
 * whoever showed the mark hears this and puts it back, as after [SlackPosted].
 */
data class SlackThreadSpoken(val connectionId: Long, val channel: String, val threadTs: String)
