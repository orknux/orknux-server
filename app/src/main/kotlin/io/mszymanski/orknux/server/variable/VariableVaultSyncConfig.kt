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
 * The clock that keeps catalogs in step with Vault.
 *
 * A recurring task on the scheduler the triggers and sweeps already use, so it
 * survives a restart and runs on one instance however many are up. It looks
 * every minute; how often each catalog is actually synced is
 * [io.mszymanski.orknux.server.tuning.Tunable.VAULT_SYNC_MINUTES], which
 * [VariableVaultSync.syncDue] reads. Off where the scheduler is, which is how
 * the suite runs; a test calls the sync itself.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "db-scheduler", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class VariableVaultSyncConfig {

    @Bean
    fun variableVaultSyncTask(sync: VariableVaultSync): RecurringTask<Void> = Tasks
        .recurring(TASK_NAME, Schedules.fixedDelay(EVERY))
        .execute { _, _ ->
            runCatching { sync.syncDue() }
                .onFailure { log.error("Catalogs could not be synced from Vault", it) }
        }

    companion object {
        /** What db-scheduler knows the task as, in its table. */
        const val TASK_NAME = "variable-vault-sync"

        /** How often it looks for a catalog that is due; the interval itself is the Tunable. */
        private val EVERY: Duration = Duration.ofMinutes(1)

        private val log = LoggerFactory.getLogger(VariableVaultSyncConfig::class.java)
    }
}
