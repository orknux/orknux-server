package io.mszymanski.orknux.server.schedule

import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.llm.LlmSessionRepository
import io.mszymanski.orknux.server.llm.SessionEventKind
import io.mszymanski.orknux.server.llm.SessionEventRepository
import io.mszymanski.orknux.server.trigger.TriggerType
import io.mszymanski.orknux.server.trigger.WorkflowTriggerRepository
import org.springframework.data.domain.PageRequest
import org.springframework.scheduling.support.CronExpression
import org.springframework.stereotype.Service
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * Everything in a workspace that will happen later on its own, in one list -
 * what `/schedules` and `orknux_schedules` answer. Three kinds, each kept
 * where it always was: an agent's schedule that comes round, a reminder an
 * agent set once (`timer_set`), and a workflow trigger that fires on a cron.
 * They were three pages, or no page at all for the reminders, and "what is
 * going to run tonight?" had no single answer.
 */
@Service
class WorkspaceSchedules(
    private val schedules: AgentScheduleRepository,
    private val sessions: LlmSessionRepository,
    private val events: SessionEventRepository,
    private val triggers: WorkflowTriggerRepository,
    private val installation: InstallationSettings,
) {

    /** One thing that will happen later, as the list says it. */
    data class Coming(
        val kind: String,
        val what: String,
        val who: String?,
        val when_: String,
        val next: OffsetDateTime?,
        val sessionId: Long? = null,
        val id: Long? = null,
    )

    /** The zone the times are said in: the installation's working one. */
    fun zone(): ZoneId = installation.workingZone()

    /** What is to come in [workspaceId], soonest first; at most [most] of each kind. */
    fun of(workspaceId: Long, most: Int = 50, now: OffsetDateTime = OffsetDateTime.now()): List<Coming> {
        val zone = installation.workingZone()
        val page = PageRequest.of(0, most)
        val agentSchedules = schedules.findByWorkspaceIdAndStatusOrderByCreatedAtDescIdDesc(workspaceId, ScheduleStatus.ACTIVE, page).content
        val reminders = events.waitingIn(workspaceId, SessionEventKind.TIMER, page)
        val titles = sessions.findAllById((agentSchedules.map { it.sessionId } + reminders.map { it.sessionId }).distinct())
            .associate { requireNotNull(it.id) to it.title }
        val coming = buildList {
            agentSchedules.forEach { schedule ->
                add(
                    Coming(
                        kind = "agent schedule",
                        what = schedule.note,
                        who = schedule.agentName + (titles[schedule.sessionId]?.let { " in \"$it\"" } ?: ""),
                        when_ = schedule.cron?.let { "cron $it" + (schedule.timezone?.let { z -> " ($z)" } ?: "") }
                            ?: schedule.everySeconds?.let { "every ${every(it)}" } ?: "",
                        next = schedule.nextRunAt,
                        sessionId = schedule.sessionId,
                        id = schedule.id,
                    ),
                )
            }
            reminders.forEach { reminder ->
                add(
                    Coming(
                        kind = "reminder",
                        what = reminder.body.lineSequence().firstOrNull().orEmpty().take(200),
                        who = titles[reminder.sessionId]?.let { "in \"$it\"" },
                        when_ = "once",
                        next = reminder.dueAt,
                        sessionId = reminder.sessionId,
                        id = reminder.id,
                    ),
                )
            }
            triggers.findByTypeAndEnabledTrue(TriggerType.SCHEDULED)
                .filter { it.workspaceId == workspaceId && !it.cron.isNullOrBlank() }
                .take(most)
                .forEach { trigger ->
                    val at = trigger.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone
                    add(
                        Coming(
                            kind = "workflow trigger",
                            what = trigger.name,
                            who = null,
                            when_ = "cron ${trigger.cron}" + (trigger.timezone?.let { " ($it)" } ?: ""),
                            next = nextOf(requireNotNull(trigger.cron), at, now),
                            id = trigger.id,
                        ),
                    )
                }
        }
        return coming.sortedWith(compareBy(nullsLast()) { it.next })
    }

    private fun nextOf(cron: String, zone: ZoneId, now: OffsetDateTime): OffsetDateTime? =
        ScheduleService.nextCron(cron, zone, now)
            ?: runCatching { CronExpression.parse(cron).next(now.atZoneSameInstant(zone))?.toOffsetDateTime() }.getOrNull()

    private fun every(seconds: Int): String = when {
        seconds % 86_400 == 0 -> "${seconds / 86_400} d"
        seconds % 3_600 == 0 -> "${seconds / 3_600} h"
        seconds % 60 == 0 -> "${seconds / 60} min"
        else -> "$seconds s"
    }
}
