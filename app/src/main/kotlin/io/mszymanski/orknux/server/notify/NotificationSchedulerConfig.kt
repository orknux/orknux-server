package io.mszymanski.orknux.server.notify

import com.github.kagkarlsson.scheduler.task.helper.RecurringTask
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import com.github.kagkarlsson.scheduler.task.schedule.Schedules
import io.mszymanski.orknux.server.trigger.TriggerSchedulerProperties
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The clock behind notifications asked for later: a recurring task on the
 * scheduler the triggers and schedules already use, which survives a restart
 * and runs on one instance however many are up. Off where the scheduler is,
 * which is how the suite runs; a test calls [PersonNotifications.deliverDue].
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "db-scheduler", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class NotificationSchedulerConfig {

    @Bean
    fun personNotificationTask(
        notifications: PersonNotifications,
        properties: TriggerSchedulerProperties,
    ): RecurringTask<Void> = Tasks
        .recurring(TASK_NAME, Schedules.fixedDelay(properties.tickInterval))
        .execute { _, _ ->
            runCatching { notifications.deliverDue() }
                .onFailure { log.error("Notifications due could not be delivered", it) }
        }

    companion object {
        const val TASK_NAME = "person-notifications"
        private val log = LoggerFactory.getLogger(NotificationSchedulerConfig::class.java)
    }
}
