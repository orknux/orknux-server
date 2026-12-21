package io.mszymanski.orknux.server.issue

import com.github.kagkarlsson.scheduler.task.helper.RecurringTask
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import com.github.kagkarlsson.scheduler.task.schedule.Schedules
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * The clock that closes an issue in Review once its pull requests have merged (#54).
 *
 * A recurring task on the scheduler the triggers and sweeps already share, so it
 * survives a restart and runs on one instance however many are up. It looks every
 * minute; how often pull requests are actually read is
 * [io.mszymanski.orknux.server.tuning.Tunable.ISSUE_MERGE_WATCH_MINUTES], which
 * [IssueMergeWatch.sweepDue] reads on each tick. Off where the scheduler is, which is
 * how the suite runs; a test calls the watch itself.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "db-scheduler", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class IssueMergeWatchConfig {

    @Bean
    fun issueMergeWatchTask(watch: IssueMergeWatch): RecurringTask<Void> = Tasks
        .recurring(TASK_NAME, Schedules.fixedDelay(EVERY))
        .execute { _, _ ->
            runCatching { watch.sweepDue() }
                .onFailure { log.error("Issues in Review could not be checked for merged pull requests", it) }
        }

    companion object {
        /** What db-scheduler knows the task as, in its table. */
        const val TASK_NAME = "issue-merge-watch"

        /** How often it looks whether a check is due; the interval itself is the Tunable. */
        private val EVERY: Duration = Duration.ofMinutes(1)

        private val log = LoggerFactory.getLogger(IssueMergeWatchConfig::class.java)
    }
}
