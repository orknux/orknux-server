package io.mszymanski.orknux.server.feed

import com.github.kagkarlsson.scheduler.task.helper.RecurringTask
import com.github.kagkarlsson.scheduler.task.helper.Tasks
import com.github.kagkarlsson.scheduler.task.schedule.Schedules
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration

/**
 * The clock behind the RSS sources: a recurring task on the scheduler the
 * triggers and agents' schedules already use, which survives a restart and runs
 * on one instance however many are up. Each tick asks [FeedService.tick] which
 * sources are due by `feed.fetch.minutes`, so changing that Tunable takes
 * effect at the next minute without anything being registered again.
 *
 * Off where the scheduler is, which is how the suite runs; a test calls
 * [FeedService.fetch] or [FeedService.tick] itself.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "db-scheduler", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class FeedSchedulerConfig {

    @Bean
    fun feedFetchTask(feeds: FeedService, pages: io.mszymanski.orknux.server.modules.ModuleSwitches): RecurringTask<Void> = Tasks
        .recurring(TASK_NAME, Schedules.fixedDelay(TICK))
        .execute { _, _ ->
            // Feeds switched off in Admin -> Settings -> Modules are read for nobody, so not read at all;
            // switched back on, the next tick finds every source due and catches up.
            if (!pages.enabled(io.mszymanski.orknux.server.modules.OrknuxModule.FEEDS)) return@execute
            runCatching { feeds.tick() }.onFailure { log.error("The feeds could not be read", it) }
        }

    companion object {
        const val TASK_NAME = "feed-fetch"

        /** How often the due sources are looked for: the finest the Tunable's minutes can be kept to. */
        private val TICK: Duration = Duration.ofMinutes(1)

        private val log = LoggerFactory.getLogger(FeedSchedulerConfig::class.java)
    }
}
