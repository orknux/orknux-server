package io.mszymanski.orknux.connector.connection

import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

/** How a message was told that something is working on it, so it can be untold. */
sealed interface Working {

    /** The thread's status line - "is typing…" under the message - set through `assistant.threads.setStatus`. */
    data class Status(val connectionId: Long, val channel: String, val threadTs: String) : Working

    /** An hourglass on the message, where Slack would not show a status. */
    data class Reacted(val connectionId: Long, val channel: String, val ts: String) : Working

    /** Nothing could be shown, and why; there is nothing to take off. */
    data class NotShown(val reason: String) : Working
}

/**
 * Tells somebody who wrote to the bot that it is working on what they said.
 *
 * Slack has no "typing" for a bot outside its own assistant pane: the old RTM
 * typing indicator went with RTM. What it has instead is the status line of an
 * app's thread, `assistant.threads.setStatus`, drawn under the message as
 * "<app> is typing…" and cleared by Slack itself the moment the app posts in
 * that thread - which is exactly the indicator wanted, and the first thing
 * asked for. It needs the `assistant:write` scope and an app with Slack's
 * Agents & AI Apps feature switched on; an app without either is refused, and
 * then the message gets an hourglass reaction instead (`reactions:write`,
 * which a bot that reacts already has), taken off again when the work ends.
 * Either way, failing to show it never stops the work.
 */
@Component
class SlackWorking(
    private val reach: ConnectionReach,
    private val connections: WorkspaceConnectionRepository,
    private val credentials: ConnectionCredentials,
    slackClients: SlackClients,
) {

    private val log = LoggerFactory.getLogger(javaClass)
    private val slack = slackClients.webApi

    /**
     * Shows it on the message at [ts] in [channel], in the thread [threadTs]
     * (the message's own `ts` for one that starts a thread).
     *
     * @param status what the status line says after the app's name.
     */
    fun show(connectionId: Long, channel: String, ts: String, threadTs: String?, on: Long? = null, status: String = DEFAULT_STATUS): Working {
        val token = tokenOf(connectionId, on) ?: return Working.NotShown("the connection has no bot token to use")
        val thread = threadTs ?: ts
        try {
            val answer = slack.methods(token).assistantThreadsSetStatus { it.channelId(channel).threadTs(thread).status(status) }
            if (answer.isOk) return Working.Status(connectionId, channel, thread)
            log.debug("Slack would not set a thread status on connection {} ({}); reacting instead", connectionId, answer.error)
        } catch (failure: Exception) {
            log.debug("Could not set a thread status on connection {}; reacting instead", connectionId, failure)
        }
        return try {
            val answer = slack.methods(token).reactionsAdd { it.channel(channel).timestamp(ts).name(REACTION) }
            if (answer.isOk || answer.error == "already_reacted") {
                Working.Reacted(connectionId, channel, ts)
            } else {
                Working.NotShown(answer.error ?: "Slack refused the reaction")
            }
        } catch (failure: Exception) {
            log.warn("Could not show that connection {} is working", connectionId, failure)
            Working.NotShown(failure.message ?: "Slack could not be reached")
        }
    }

    /** Puts a status back on, where Slack took it off when the app posted in the thread. Quiet about failure. */
    fun again(shown: Working.Status, status: String = DEFAULT_STATUS) {
        runCatching {
            tokenOf(shown.connectionId, null)?.let { token ->
                slack.methods(token).assistantThreadsSetStatus { it.channelId(shown.channel).threadTs(shown.threadTs).status(status) }
            }
        }.onFailure { log.debug("Could not put the working mark back on Slack", it) }
    }

    /**
     * Takes it off again. A status is cleared by setting it empty - Slack has
     * usually done so already, when the answer was posted - and a reaction is
     * removed. Quiet about failure: the work is over either way.
     */
    fun clear(shown: Working) {
        runCatching {
            when (shown) {
                is Working.Status -> tokenOf(shown.connectionId, null)?.let { token ->
                    slack.methods(token).assistantThreadsSetStatus { it.channelId(shown.channel).threadTs(shown.threadTs).status("") }
                }
                is Working.Reacted -> tokenOf(shown.connectionId, null)?.let { token ->
                    slack.methods(token).reactionsRemove { it.channel(shown.channel).timestamp(shown.ts).name(REACTION) }
                }
                is Working.NotShown -> Unit
            }
        }.onFailure { log.debug("Could not take the working mark off on Slack", it) }
    }

    private fun tokenOf(connectionId: Long, on: Long?): String? {
        val connection = connections.findByIdOrNull(connectionId) ?: return null
        if (!reach.allows(on, connection) || connection.type != ConnectionType.SLACK) return null
        return credentials.secretOf(connection).credential?.takeUnless { it.startsWith("xapp-") }
    }

    companion object {
        const val DEFAULT_STATUS = "is typing…"

        /** ⏳ - what a person reads as "on it" without being told. */
        const val REACTION = "hourglass_flowing_sand"
    }
}
