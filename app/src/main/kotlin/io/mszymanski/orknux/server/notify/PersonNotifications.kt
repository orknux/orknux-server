package io.mszymanski.orknux.server.notify

import io.mszymanski.orknux.connector.model.ToolCall
import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.agent.Agent
import io.mszymanski.orknux.server.chat.ChatSessionRepository
import io.mszymanski.orknux.server.chat.ToolShed
import io.mszymanski.orknux.server.issue.AssigneeKind
import io.mszymanski.orknux.server.issue.IssueNewsDesk
import io.mszymanski.orknux.server.issue.NewsReader
import io.mszymanski.orknux.server.task.TaskRepository
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime

/**
 * `notify_person`: an agent telling the person it works for something - now,
 * or at a time they asked for ("remind me in two hours").
 *
 * It rings the bell the tracker rings, through [IssueNewsDesk], so what follows
 * is what follows any news: the mail, for whoever chose it, and a push to every
 * device they switched on ([PushNews]) - a phone's, so it arrives in a pocket.
 * One asked for later is held in [PersonNotification] and written when it is
 * due, by [deliverDue] on the scheduler's tick.
 *
 * Only to the person the conversation belongs to: a chat's owner, a task's
 * starter. An agent may not ring anybody's bell it likes - a model that could
 * would be a way to send anyone anything - and a run started from Slack has no
 * person in Orknux to ring, so there it is not offered.
 */
@Service
class PersonNotifications(
    private val desk: IssueNewsDesk,
    private val chats: ChatSessionRepository,
    private val tasks: TaskRepository,
    private val held: PersonNotificationRepository,
    private val mapper: ObjectMapper,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    /** Who [session] belongs to, and where it is opened; null where nobody in Orknux does. */
    data class Owner(val user: String, val link: String)

    fun ownerOf(session: Long): Owner? {
        chats.findFirstByLlmSessionId(session)?.let { chat ->
            return Owner(chat.userId, "/chat/${chat.id}")
        }
        tasks.findFirstBySessionId(session)?.let { task ->
            return Owner(task.createdBy, "/workspace/${task.workspaceId}/tasks/${task.id}")
        }
        return null
    }

    /** The shed for [agent] in [session]: only where the session has a person to tell. */
    fun shed(agent: Agent, session: Long?): ToolShed? {
        if (session == null) return null
        val owner = ownerOf(session) ?: return null
        return Shed(agent, session, owner)
    }

    /** What is due, written to the bell; answers how many. Called by the scheduler's tick, and by a test. */
    fun deliverDue(now: OffsetDateTime = OffsetDateTime.now()): Int {
        var sent = 0
        held.findBySentAtIsNullAndDueAtLessThanEqualOrderByDueAtAsc(now).forEach { due ->
            runCatching {
                desk.note(due.workspaceId, due.agentName, due.body, due.link, NewsReader(AssigneeKind.USER, due.userName))
                due.sentAt = OffsetDateTime.now()
                held.save(due)
                sent += 1
            }.onFailure { log.warn("A notification for {} could not be delivered: {}", due.userName, it.message) }
        }
        return sent
    }

    private inner class Shed(private val agent: Agent, private val session: Long, private val owner: Owner) : ToolShed {

        override fun specs(): List<ToolSpec> = listOf(SPEC)

        override fun handles(name: String): Boolean = name == NOTIFY

        override fun run(call: ToolCall): String {
            fun refuse(said: String) = mapper.writeValueAsString(mapOf("error" to said))
            val args = runCatching { mapper.readTree(call.arguments.ifBlank { "{}" }) }.getOrNull()
                ?: return refuse("The arguments were not a JSON object")
            val message = args.path(MESSAGE).takeIf { it.isString }?.stringValue()?.trim()?.ifEmpty { null }
                ?: return refuse("Write the $MESSAGE to send.")
            if (message.length > MESSAGE_MOST) return refuse("Keep the $MESSAGE under $MESSAGE_MOST characters: it is read on a lock screen.")
            val minutes = args.path(IN_MINUTES).let { if (it.isNumber) it.asDouble() else it.asString("").trim().toDoubleOrNull() }
            val at = args.path(AT).asString("").trim().ifEmpty { null }
            val due = when {
                minutes != null -> {
                    if (minutes < 0 || minutes > MINUTES_MOST) return refuse("$IN_MINUTES must be between 0 and $MINUTES_MOST.")
                    OffsetDateTime.now().plusSeconds((minutes * 60).toLong())
                }
                at != null -> runCatching { OffsetDateTime.parse(at) }.getOrElse {
                    return refuse("$AT must be a date and time with its offset, like 2026-12-12T17:00:00+01:00; date_now says what it is now.")
                }
                else -> null
            }
            val workspaceId = agent.workspaceId
            if (due == null || !due.isAfter(OffsetDateTime.now().plusSeconds(5))) {
                desk.note(workspaceId, agent.name, message, owner.link, NewsReader(AssigneeKind.USER, owner.user))
                return mapper.writeValueAsString(
                    mapOf("sent" to true, "to" to owner.user, "note" to "Sent: their bell, and their phone or mail where they switched those on."),
                )
            }
            val saved = held.save(
                PersonNotification(
                    workspaceId = workspaceId, userName = owner.user, agentName = agent.name, body = message,
                    link = owner.link, sessionId = session, dueAt = due,
                ),
            )
            return mapper.writeValueAsString(
                mapOf(
                    "scheduled" to true, "id" to saved.id, "to" to owner.user, "at" to due.toString(),
                    "note" to "It will be sent then, whether or not this conversation is still going - you need not stay to send it.",
                ),
            )
        }
    }

    companion object {
        const val NOTIFY = "notify_person"
        private const val MESSAGE = "message"
        private const val IN_MINUTES = "in_minutes"
        private const val AT = "at"
        private const val MESSAGE_MOST = 1000

        /** A week ahead at most: further is a calendar's job, not a reminder's. */
        private const val MINUTES_MOST = 7 * 24 * 60

        val SPEC = ToolSpec(
            name = NOTIFY,
            description = "Sends the person you are working for a notification: it rings their Orknux bell and " +
                "reaches their phone (where they switched notifications on) and their mail (where they chose it). " +
                "Send it now, or later with $IN_MINUTES or $AT - for \"remind me in two hours\", \"tell me when it " +
                "is done\", or anything they asked to be told outside this conversation. One short message, " +
                "written to be read on a lock screen. A later one is sent at its time whether or not this " +
                "conversation is still going.",
            parameters = listOf(
                ToolParameterSpec(MESSAGE, "What to tell them, in a sentence or two.", required = true),
                ToolParameterSpec(
                    IN_MINUTES,
                    "Send it this many minutes from now; leave out to send at once.",
                    required = false,
                    schema = mapOf("type" to "number"),
                ),
                ToolParameterSpec(
                    AT,
                    "Or send it at this date and time, with its offset (2026-12-12T17:00:00+01:00).",
                    required = false,
                ),
            ),
            summary = "send the person a notification, now or later",
        )
    }
}
