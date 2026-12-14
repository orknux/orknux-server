package io.mszymanski.orknux.server.variable

import com.github.kagkarlsson.scheduler.task.helper.RecurringTask
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import com.github.kagkarlsson.scheduler.task.schedule.Schedules
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * The clock that keeps the secrets mounted as files in the workspaces.
 *
 * A recurring task on the scheduler the triggers and sweeps already use, so it
 * survives a restart and runs on one instance however many are up. It looks
 * every minute; how often the files are actually read again is
 * [io.mszymanski.orknux.server.tuning.Tunable.FILE_SECRETS_SYNC_MINUTES], which
 * [FileSecretSync.syncDue] reads. Off where the scheduler is, which is how
 * the suite runs; a test calls the sync itself.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "db-scheduler", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class FileSecretSyncConfig {

    @Bean
    fun fileSecretSyncTask(sync: FileSecretSync): RecurringTask<Void> = Tasks
        .recurring(TASK_NAME, Schedules.fixedDelay(EVERY))
        .execute { _, _ ->
            runCatching { sync.syncDue() }
                .onFailure { log.error("Secrets from files could not be synced", it) }
        }

    companion object {
        /** What db-scheduler knows the task as, in its table. */
        const val TASK_NAME = "file-secret-sync"

        /** How often it looks for a catalog that is due; the interval itself is the Tunable. */
        private val EVERY: Duration = Duration.ofMinutes(1)

        private val log = LoggerFactory.getLogger(FileSecretSyncConfig::class.java)
    }
}
