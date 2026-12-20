package io.mszymanski.orknux.server.attachment

import io.mszymanski.orknux.server.workflow.ExecutionRetentionProperties
import io.mszymanski.orknux.server.chat.ChatProperties
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.llm.SessionProperties
import io.mszymanski.orknux.server.monitoring.MetricsProperties
import io.mszymanski.orknux.server.revision.RevisionProperties
import io.mszymanski.orknux.server.task.TaskSweepProperties
import io.mszymanski.orknux.server.update.DEFAULT_RELEASE_BOOT_ATTEMPTS
import io.mszymanski.orknux.server.update.MAX_RELEASE_BOOT_ATTEMPTS
import io.mszymanski.orknux.server.update.MIN_RELEASE_BOOT_ATTEMPTS
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * One thing about this installation that somebody changed from the screen.
 *
 * A key and a value, because these are few and unrelated: a table per setting
 * would be a migration every time an administrator is given a switch, and a
 * column per setting on a one-row table is the same thing with extra steps.
 *
 * What is here overrides the configuration file, with one exception — a file
 * that says no is final. An operator who turned attachments off did it because
 * the disk is not theirs to fill, and a browser should not be able to overrule
 * that.
 */
@Entity
@Table(name = "installation_setting")
class InstallationSetting(
    @Id
    @Column(name = "name", nullable = false, length = 120)
    val name: String = "",

    @Column(nullable = false, length = 500)
    var value: String = "",

    @Column(name = "last_modified_at", nullable = false)
    var lastModifiedAt: OffsetDateTime = OffsetDateTime.now(),

    @Column(name = "last_modified_by", nullable = false, length = 120)
    var lastModifiedBy: String = "",
)

interface InstallationSettingRepository : JpaRepository<InstallationSetting, String>

/** Where a name that is typed twice would be a bug. */
object SettingNames {
    const val ATTACHMENTS_ENABLED = "attachments.enabled"
    /** The Chat perspective's switch in Admin -> Settings -> Modules; `chat.enabled` until V741 moved it. */
    const val CHAT_ENABLED = "modules.chat.enabled"

    /** The Chats page's switch under it; see ModuleSwitches. */
    const val CHAT_CHATS_ENABLED = "modules.chat.chats.enabled"

    /** Whether a chat answer's shell blocks carry a Run button. */
    const val CHAT_RUN_COMMANDS = "chat.run.commands"

    /** Whether a diagram's picture on this machine or its network is fetched for its exports. */
    const val DIAGRAM_PICTURES_INTERNAL = "diagram.pictures.internal"
    const val SLACK_LISTENING = "slack.listening"
    const val TEMPLATE_PUBLISHING = "templates.publishing"
    const val USAGE_TRACKING = "usage.tracking"
    const val CHAT_COMPLETION_MODEL = "chat.completion.model"
    const val SESSION_RATINGS = "session.ratings"
    const val CHAT_REVIEWS = "session.reviews.chat"
    const val METRICS_ANONYMOUS = "metrics.anonymous"
    const val REVISION_RETENTION_DAYS = "revision.retention.days"
    const val EXECUTION_RETENTION_DAYS = "execution.retention.days"
    const val TASK_SWEEP_MINUTES = "task.sweep.minutes"
    const val PLUGIN_MAX_SOURCE_KB = "plugin.max.source.kb"
    const val PLUGIN_TIMEOUT_SECONDS = "plugin.timeout.seconds"
    const val CHAT_MAX_ROUNDS = "chat.max.rounds"
    const val CHAT_RETITLE_EVERY = "chat.retitle.every"
    const val CHAT_TITLE_SECONDS = "chat.title.seconds"
    const val CHAT_COMPLETION_CONTEXT_TURNS = "chat.completion.context.turns"
    const val CHAT_COMPLETION_MAX_TOKENS = "chat.completion.max.tokens"
    const val CHAT_COMPLETION_TIMEOUT_MILLIS = "chat.completion.timeout.millis"
    const val CHAT_COMPLETION_PAUSE_MILLIS = "chat.completion.pause.millis"
    const val CHAT_REPLY_SUGGESTIONS = "chat.reply.suggestions"
    const val CHAT_REPLY_SUGGESTIONS_MAX_TOKENS = "chat.reply.suggestions.max.tokens"
    const val CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS = "chat.reply.suggestions.timeout.millis"
    const val CHAT_VIDEO_MAX_MB = "chat.video.max.mb"
    const val UPLOAD_MAX_MB = "attachments.max.file.size.mb"
    const val OBJECT_MAX_DEPTH = "objects.max.depth"
    const val IMAGE_MAX_PROMPT = "images.max.prompt"
    const val IMAGE_DRAWS_AT_ONCE = "images.draws.at.once"
    const val IMAGE_HARMONIZE_STRENGTH = "images.harmonize.strength"
    const val IMAGE_HARMONIZE_SIZE = "images.harmonize.size"
    const val AGENT_SLEEP_SECONDS = "agent.sleep.seconds"
    const val AGENT_SLEEP_TIMES = "agent.sleep.times"
    const val AGENT_MAX_SUBAGENTS = "agent.max.subagents"

    /** How many identical tool calls in a row end a turn. Issue #516. */
    const val MAX_REPEATED_TOOL_CALLS = "agent.max.repeated.tool.calls"

    /** How close together they must be to count as repetition. Issue #516. */
    const val REPEATED_TOOL_CALLS_WINDOW = "agent.repeated.tool.calls.window.seconds"

    /** How many times a looping turn is told before it ends. Issue #516. */
    const val REPEATED_TOOL_CALL_WARNINGS = "agent.repeated.tool.call.warnings"

    /** How many tool calls one message may ask for at once. Issue #518. */
    const val MAX_TOOL_CALLS_AT_ONCE = "agent.max.tool.calls.at.once"

    /** How long a single stored value may be before the transcript cuts it. Issue #519. */
    const val LONGEST_STORED_VALUE = "session.longest.stored.value"

    /** How many times its own size a drawn picture is made. Issue #529. */
    const val DRAWING_SCALE = "drawing.scale"

    /** How long a session's log may grow before it is compacted. Issue #523. */
    const val SESSION_COMPACT_AFTER_TOKENS = "session.compact.after.tokens"

    /** Compacting a turn that has outgrown its model. Issue #522. */
    const val SESSION_COMPACTION_KEEP_TURNS = "session.compaction.keep.turns"
    const val SESSION_COMPACTION_SUMMARY_TOKENS = "session.compaction.summary.tokens"
    const val SESSION_COMPACTION_ATTEMPTS = "session.compaction.attempts"

    /** How many asks may be in flight at once. Issue #461. */
    const val AGENT_MAX_SUBAGENTS_AT_ONCE = "agent.max.subagents.at.once"

    /** How many steps of one workflow run may be running at once. Issue #285. */
    const val WORKFLOW_STEPS_AT_ONCE = "workflow.steps.at.once"

    /** How long a Workflow node waits before looking at the run it called again. */
    const val WORKFLOW_CALL_CHECK_SECONDS = "workflow.call.check.seconds"

    /** How a step a dead server was in the middle of is recovered. Issue #601. */
    const val WORKFLOW_STEP_HEARTBEAT_SECONDS = "workflow.step.heartbeat.seconds"
    const val WORKFLOW_STEP_TIMEOUT_SECONDS = "workflow.step.timeout.seconds"
    const val WORKFLOW_RESTART_ATTEMPTS = "workflow.restart.attempts"

    /** How long the lease that decides which replica runs the timers lasts. Issue #597. */
    const val CLUSTER_LEASE_SECONDS = "cluster.lease.seconds"
    const val COMMAND_MARKER = "command.marker"
    const val SESSIONS_REMOVABLE = "sessions.removable"

    /** Whether a chat keeps the concealed tools' calls from an administrator too. */
    const val CONCEALED_CALLS_HIDDEN_IN_CHATS = "chat.concealed-calls.hidden"

    /** Whether agents are offered flag_session and unflag_session at all. */
    const val SESSION_FLAGGING_ENABLED = "session.flagging.enabled"

    /** Whether an agent's Tools list draws the two flag tools and a save may change their mark. */
    const val SESSION_FLAG_TOOLS_ADJUSTABLE = "session.flag-tools.adjustable"
    const val SCRATCHPAD_BUDGET_BYTES = "scratchpad.budget.bytes"

    /** What the files in one session's scratchpads may come to. Issue #491. */
    const val SCRATCHPAD_FILE_BUDGET_BYTES = "scratchpad.file.budget.bytes"

    /** How long a scratchpad nobody touches is kept. Issue #492. */
    const val SCRATCHPAD_KEEP_DAYS = "scratchpad.keep.days"

    /* What counts as a working day, for the date tools. Issue #512. */
    const val WORKING_TIMEZONE = "working.timezone"
    const val WORKING_DAY_OPENS = "working.day.opens"
    const val WORKING_DAY_CLOSES = "working.day.closes"
    const val WORKING_HOLIDAYS = "working.holidays"

    /** The hosts the http capability may reach. Issue #509. */
    const val HTTP_HOSTS = "http.hosts"
    const val TOOLS_NAMED_IN_SEARCH = "tools.named.in.search"

    /** How many tools fit in the briefing before their lines start being cut. Issue #481. */
    const val TOOL_SUMMARIES_FULL_UP_TO = "tool.summaries.full.up.to"

    /** And how much of each line the next block of that many costs. Issue #481. */
    const val TOOL_SUMMARY_TRIM_PERCENT = "tool.summary.trim.percent"
    const val SESSIONS_ACTIVE_WINDOW_SECONDS = "sessions.active.window.seconds"
    /** How long a step of a workspace copy may wait for a lock. Issue #581. */
    const val WORKSPACE_COPY_LOCK_WAIT_SECONDS = "workspace.copy.lock.wait.seconds"

    /** The first wait for a rate limit inside a stream that named none. Issue #608. */
    const val RATE_LIMIT_BACKOFF_SECONDS = "model.rate.limit.backoff.seconds"
    const val NOTE_MAX_CHARACTERS = "chat.note.max.characters"
    const val NOTE_MAX_COUNT = "chat.note.max.count"
    const val REVIEWS_PER_SESSION = "session.reviews.max"
    const val SESSION_VALUE_MAX_MB = "session.store.value.max.mb"
    const val EMPTY_ANSWER_RETRIES = "chat.retries.empty"
    const val UNUSABLE_REPLY_RETRIES = "chat.retries.unusable"
    const val MODEL_ANSWER_LIMIT_MINUTES = "model.answer.limit.minutes"
    const val WRITING_PROGRESS_MILLIS = "writing.progress.millis"
    const val WRITING_FORGOTTEN_SECONDS = "writing.forgotten.seconds"
    const val READING_SHOWN_AFTER_SECONDS = "reading.shown.after.seconds"
    const val WORKFLOW_AUTOSAVE_MILLIS = "workflow.autosave.millis"
    const val WIDGETS_PER_CHAT = "chat.widgets.max"
    const val WIDGET_TIMER_MAX_SECONDS = "chat.widget.timer.max.seconds"
    const val SESSION_STORE_MAX_KEYS = "session.store.max.keys"

    /**
     * Log levels set from the screen, #591: one row per logger, `log.level.<name>`,
     * read by `logging/LogLevels.kt`. The two knobs are kept off that prefix.
     */
    const val LOG_LEVEL_PREFIX = "log.level."
    const val LOG_ROOT_REVERT_MINUTES = "logging.root.revert.minutes"
    const val LOG_FOLLOW_SECONDS = "logging.follow.seconds"

    /** Server updates, #584: how many jars are kept, and how a start is judged. */
    const val RELEASES_KEPT = "releases.kept"
    const val RELEASE_BOOT_ATTEMPTS = io.mszymanski.orknux.server.update.RELEASE_BOOT_ATTEMPTS_SETTING
    const val RELEASE_FOLLOW_SECONDS = "release.follow.seconds"
    const val RELEASE_MAX_MB = "release.max.mb"
    const val RELEASE_RESTART_DELAY_SECONDS = "release.restart.delay.seconds"
    const val RELEASE_DOWNLOAD_SECONDS = "release.download.seconds"

    /** How a broken server jar download is retried, #602. */
    const val RELEASE_DOWNLOAD_ATTEMPTS = "release.download.attempts"
    const val RELEASE_DOWNLOAD_BACKOFF_SECONDS = "release.download.backoff.seconds"
    const val RELEASE_DOWNLOAD_BACKOFF_MAX_SECONDS = "release.download.backoff.max.seconds"

    /**
     * The newest migration this database cannot be rolled back past, raised by
     * every release that starts on it. Written by the server, never by a screen.
     */
    const val RELEASE_SCHEMA_FLOOR = io.mszymanski.orknux.server.update.RELEASE_SCHEMA_FLOOR_SETTING
}

/**
 * What this installation allows, as the configuration file and the screen agree
 * it.
 *
 * The file is the floor and the screen is the switch: everything defaults to
 * what was configured, and an administrator may turn something off — or back on
 * where the file permitted it in the first place.
 */
@Service
class InstallationSettings(
    private val settings: InstallationSettingRepository,
    private val properties: AttachmentProperties,
    private val chat: ChatProperties,
    private val objectsConfig: io.mszymanski.orknux.server.obj.ObjectsProperties,
    private val imagesConfig: io.mszymanski.orknux.server.design.ImagesProperties,
    private val metrics: MetricsProperties,
    private val revisions: RevisionProperties,
    private val tasks: TaskSweepProperties,
    private val runs: ExecutionRetentionProperties,
    /**
     * What the file says a plugin may take to load, which is where a fresh
     * installation starts before anybody touches the screen.
     */
    private val plugins: io.mszymanski.orknux.workflow.script.PluginProperties,
    /** Where a fresh installation starts on how long a session counts as active. Issue #448. */
    private val sessions: SessionProperties,
    /**
     * Which engine is carrying tasks, read as the container reads it.
     *
     * The property and not the bean. `TemporalProperties` only exists where
     * Temporal is on - its configuration class carries the same condition - so
     * asking for it here would leave an inline installation unable to build
     * this class at all; and injecting `TaskEngine` would put the whole of the
     * task machinery behind a setting the chat and the attachment store both
     * need. This is the string `@ConditionalOnProperty` on `InlineTaskEngine`
     * and `TemporalTaskEngine` is keyed on, with the same default, so it cannot
     * come to disagree with which bean was built.
     */
    @Value("\${orknux.temporal.enabled:true}") private val temporalEnabled: Boolean,
    /**
     * Where a fresh installation starts on the step heartbeat and on an agent
     * step's goes after a restart, before anybody touches the screen - read as
     * properties for the reason [temporalEnabled] is: the property classes they
     * would otherwise come from exist only under one engine each. Issue #601.
     */
    @Value("\${orknux.temporal.step-heartbeat-seconds:$DEFAULT_STEP_HEARTBEAT_SECONDS}")
    private val stepHeartbeatSecondsFile: Long = DEFAULT_STEP_HEARTBEAT_SECONDS,
    /** Where a fresh installation starts on the step timeout - ORKNUX_TEMPORAL_STEP_TIMEOUT_SECONDS. */
    @Value("\${orknux.temporal.step-timeout-seconds:$DEFAULT_STEP_TIMEOUT_SECONDS}")
    private val stepTimeoutSecondsFile: Long = DEFAULT_STEP_TIMEOUT_SECONDS,
    @Value("\${orknux.execution.inline.restart-attempts:$DEFAULT_RESTART_ATTEMPTS}")
    private val restartAttemptsFile: Int = DEFAULT_RESTART_ATTEMPTS,
    /** Where a fresh installation starts on the cluster lease - ORKNUX_CLUSTER_LEASE_SECONDS. Issue #597. */
    @Value("\${orknux.cluster.lease-seconds:$DEFAULT_CLUSTER_LEASE_SECONDS}")
    private val clusterLeaseSecondsFile: Long = DEFAULT_CLUSTER_LEASE_SECONDS,
    /** Where a fresh installation starts on fetching diagram pictures from its own network - ORKNUX_DIAGRAM_PICTURES_INTERNAL. */
    @Value("\${orknux.diagram.pictures-internal:true}")
    private val diagramPicturesInternalFile: Boolean = true,
    /** Where a fresh installation starts on listening to Slack - ORKNUX_SLACK_ENABLED. */
    @Value("\${orknux.slack.enabled:true}")
    private val slackListeningFile: Boolean = true,
) {

    /**
     * Whether this server opens Socket Mode to the Slack connections that hold
     * an app-level token: the screen's answer once an administrator has given
     * one, the file's until then. It was the file's alone, so turning a test
     * server's Slack on or off took a restart with a different environment.
     */
    fun slackListening(): Boolean =
        settings.findByIdOrNull(SettingNames.SLACK_LISTENING)?.value?.toBooleanStrictOrNull() ?: slackListeningFile

    fun slackListeningConfigured(): Boolean = slackListeningFile

    fun setSlackListening(on: Boolean, by: String) = hold(SettingNames.SLACK_LISTENING, on, by)

    /**
     * Whether a diagram's picture at an address on this machine or its network
     * is fetched for the diagram's exports: the screen's answer once an
     * administrator has given one, the file's until then. See
     * `DiagramWebPictures`, which never fetches a link-local address either way.
     */
    fun diagramPicturesInternal(): Boolean =
        settings.findByIdOrNull(SettingNames.DIAGRAM_PICTURES_INTERNAL)?.value?.toBooleanStrictOrNull() ?: diagramPicturesInternalFile

    fun diagramPicturesInternalConfigured(): Boolean = diagramPicturesInternalFile

    fun setDiagramPicturesInternal(allowed: Boolean, by: String) = hold(SettingNames.DIAGRAM_PICTURES_INTERNAL, allowed, by)

    /**
     * Whether this installation has a chat at all.
     *
     * Off is a real answer: an installation that exists to run workflows has no
     * use for a chat window, and one whose models are not cleared for
     * conversation should not be offering one. The same floor as attachments —
     * false in the file cannot be pressed back on.
     */
    fun chatEnabled(): Boolean {
        if (!chat.enabled) return false
        // The perspective and its Chats page, both switched in Admin -> Settings -> Modules.
        return listOf(SettingNames.CHAT_ENABLED, SettingNames.CHAT_CHATS_ENABLED)
            .all { settings.findByIdOrNull(it)?.value?.toBooleanStrictOrNull() ?: true }
    }

    /** Whether the screen may offer the switch at all. */
    fun chatConfigurable(): Boolean = chat.enabled

    @Transactional
    fun setChatEnabled(enabled: Boolean, by: String) = hold(SettingNames.CHAT_ENABLED, enabled, by)

    /**
     * Whether a chat answer's shell blocks may be run on this server's machine.
     *
     * The metrics bargain rather than the chat's: the file is where a fresh
     * installation starts - ORKNUX_CHAT_RUN_COMMANDS, off for a server and on
     * in the desktop app - and what an administrator stored is the answer from
     * then on. A floor would make the switch unpressable on every server, which
     * is where it is off.
     */
    fun chatRunCommands(): Boolean =
        settings.findByIdOrNull(SettingNames.CHAT_RUN_COMMANDS)?.value?.toBooleanStrictOrNull() ?: chat.runCommands

    /** What a fresh installation would answer. */
    fun chatRunCommandsConfigured(): Boolean = chat.runCommands

    fun chatRunCommandsChanged(): InstallationSetting? = settings.findByIdOrNull(SettingNames.CHAT_RUN_COMMANDS)

    @Transactional
    fun setChatRunCommands(enabled: Boolean, by: String) = hold(SettingNames.CHAT_RUN_COMMANDS, enabled, by)

    /**
     * Whether a chat may carry files.
     *
     * False in the file means false here, whatever was last pressed: the
     * operator's answer is the one that holds when the two disagree, because
     * only one of them owns the disk.
     */
    fun attachmentsEnabled(): Boolean {
        if (!properties.enabled) return false
        val held = settings.findByIdOrNull(SettingNames.ATTACHMENTS_ENABLED) ?: return true
        return held.value.toBooleanStrictOrNull() ?: true
    }

    /** Whether the screen may offer the switch at all. */
    fun attachmentsConfigurable(): Boolean = properties.enabled

    fun storage(): AttachmentStorage = properties.storage

    fun location(): String = properties.location

    /**
     * The largest file an upload may be, in megabytes, whichever door it comes
     * through: a chat, an issue, the Artifacts page, a research, a picture
     * imported into Design. One number, because a file one page takes and the
     * next refuses is a limit nobody can predict.
     *
     * Spring's multipart caps are fixed at start-up and sit above this on
     * purpose (ORKNUX_UPLOAD_MAX_FILE_SIZE): a request they refuse is a reset
     * connection the browser reports as "Failed to fetch", while one this
     * refuses is answered in a sentence that says the limit.
     */
    fun maxFileSizeMb(): Long = (heldInt(SettingNames.UPLOAD_MAX_MB, UPLOAD_MAX_MB) ?: maxFileSizeMbConfigured()).toLong()

    /** What a fresh installation does - ORKNUX_ATTACHMENTS_MAX_FILE_SIZE_MB, which the desktop app sets to 500. */
    fun maxFileSizeMbConfigured(): Int =
        properties.maxFileSizeMb.coerceIn(UPLOAD_MAX_MB.first.toLong(), UPLOAD_MAX_MB.last.toLong()).toInt()

    @Transactional
    fun setMaxFileSizeMb(megabytes: Int, by: String) {
        if (megabytes !in UPLOAD_MAX_MB) throw UploadMaxOutOfRangeException(megabytes)
        holdInt(SettingNames.UPLOAD_MAX_MB, megabytes, by)
    }

    /**
     * Refuses a file of [sizeBytes] past [maxFileSizeMb], by name and in
     * megabytes: the one check every upload asks before anything is kept.
     * Rounded up, so a file a little over the limit is never said to be the
     * limit's own size.
     */
    fun requireUploadable(name: String, sizeBytes: Long) {
        val limit = maxFileSizeMb()
        if (sizeBytes > limit * MEGABYTE) {
            throw AttachmentTooLargeException(name, (sizeBytes + MEGABYTE - 1) / MEGABYTE, limit)
        }
    }

    @Transactional
    fun setAttachmentsEnabled(enabled: Boolean, by: String) = hold(SettingNames.ATTACHMENTS_ENABLED, enabled, by)

    /**
     * Whether `/actuator/prometheus` answers somebody who has not signed in.
     *
     * The one setting here where the file is not the floor, because for this one
     * the file's default *is* the closed answer. Attachments and the chat are on
     * unless an operator says otherwise, so "false in the file is final" costs an
     * administrator nothing; this is off unless somebody says otherwise, and the
     * same rule would mean the switch could never be pressed on a default
     * installation - a switch that is only ever a way of saying no twice.
     *
     * So the file is the value a fresh installation starts at, and what an
     * administrator stored is the answer from then on. Neither is fighting the
     * other: ORKNUX_METRICS_ANONYMOUS decides what happens before anybody has an
     * opinion, and after that the opinion is what happened.
     *
     * Read per request rather than once at startup - see SecurityConfig - which
     * is what lets the switch take effect without a restart.
     */
    fun metricsAnonymous(): Boolean {
        val held = settings.findByIdOrNull(SettingNames.METRICS_ANONYMOUS) ?: return metrics.anonymous
        return held.value.toBooleanStrictOrNull() ?: metrics.anonymous
    }

    /** What a fresh installation would answer, for a screen that wants to say so. */
    fun metricsAnonymousConfigured(): Boolean = metrics.anonymous

    @Transactional
    fun setMetricsAnonymous(enabled: Boolean, by: String) = hold(SettingNames.METRICS_ANONYMOUS, enabled, by)

    /**
     * Whether every model call is written down against the person who prompted
     * it, for Admin > Reports.
     *
     * On unless an administrator turns it off - it was off, and Reports opened
     * on an empty page saying so, which is a report nobody gets until they go
     * looking for why. Off means nothing at all is recorded - not recorded and
     * hidden. What was recorded while it was on stays, and stays readable,
     * because a report of last month is not undone by stopping this month.
     */
    fun usageTracking(): Boolean =
        settings.findByIdOrNull(SettingNames.USAGE_TRACKING)?.value?.toBooleanStrictOrNull() ?: true

    /** When the switch was last pressed and by whom, or null for one never pressed. */
    fun usageTrackingChanged(): InstallationSetting? = settings.findByIdOrNull(SettingNames.USAGE_TRACKING)

    @Transactional
    fun setUsageTracking(enabled: Boolean, by: String) = hold(SettingNames.USAGE_TRACKING, enabled, by)

    fun templatePublishing(): Boolean =
        settings.findByIdOrNull(SettingNames.TEMPLATE_PUBLISHING)?.value?.toBooleanStrictOrNull() ?: true

    @Transactional
    fun setTemplatePublishing(enabled: Boolean, by: String) = hold(SettingNames.TEMPLATE_PUBLISHING, enabled, by)

    /**
     * Whether agents are offered rate_session, which records the rating a
     * person gave a conversation. On until an administrator turns it off; off
     * withholds the tool, and what was recorded stays readable.
     */
    fun sessionRatings(): Boolean =
        settings.findByIdOrNull(SettingNames.SESSION_RATINGS)?.value?.toBooleanStrictOrNull() ?: true

    fun sessionRatingsChanged(): InstallationSetting? = settings.findByIdOrNull(SettingNames.SESSION_RATINGS)

    @Transactional
    fun setSessionRatings(enabled: Boolean, by: String) = hold(SettingNames.SESSION_RATINGS, enabled, by)

    /**
     * Whether a person may review their chat from its own "+" menu, without
     * asking the agent. A switch apart from [sessionRatings]: the tool and the
     * menu are two doors, and an administrator may want only one. On until
     * turned off.
     */
    fun chatReviews(): Boolean =
        settings.findByIdOrNull(SettingNames.CHAT_REVIEWS)?.value?.toBooleanStrictOrNull() ?: true

    fun chatReviewsChanged(): InstallationSetting? = settings.findByIdOrNull(SettingNames.CHAT_REVIEWS)

    @Transactional
    fun setChatReviews(enabled: Boolean, by: String) = hold(SettingNames.CHAT_REVIEWS, enabled, by)

    /**
     * How many days of a component's history are kept.
     *
     * The file is the value a fresh installation starts at and the screen is
     * the answer from then on - the same bargain the metrics switch is under,
     * and for the same reason: there is no closed answer here for a floor to
     * protect. Fourteen days is the default the owner chose.
     *
     * A stored value that is not a number, or is outside what the screen would
     * let anybody choose, reads as the configured one. It cannot be zero: a
     * retention of none is a feature switched off by a number, and the switch
     * for that would be a different setting with a different name.
     */
    fun revisionRetentionDays(): Int {
        val held = settings.findByIdOrNull(SettingNames.REVISION_RETENTION_DAYS) ?: return revisions.retentionDays
        return held.value.toIntOrNull()?.takeIf { it in MIN_RETENTION_DAYS..MAX_RETENTION_DAYS }
            ?: revisions.retentionDays
    }

    /** What a fresh installation would keep - ORKNUX_REVISION_RETENTION_DAYS. */
    fun revisionRetentionDaysConfigured(): Int = revisions.retentionDays

    /**
     * How many days of finished runs are kept.
     *
     * The same bargain as the setting above - the file is where a fresh
     * installation starts, the screen is the answer from then on - and the same
     * bounds, so one retention screen governs both. What differs is the
     * default: a revision is a copy of source nobody reads twice, a run is the
     * record of something that happened, and the questions asked of it are
     * asked weeks later. Issue #167.
     */
    fun executionRetentionDays(): Int {
        val held = settings.findByIdOrNull(SettingNames.EXECUTION_RETENTION_DAYS) ?: return runs.retentionDays
        return held.value.toIntOrNull()?.takeIf { it in MIN_RETENTION_DAYS..MAX_RETENTION_DAYS }
            ?: runs.retentionDays
    }

    /** What a fresh installation would keep - ORKNUX_EXECUTION_RETENTION_DAYS. */
    fun executionRetentionDaysConfigured(): Int = runs.retentionDays

    /**
     * How large one of a plugin's source files may be, in KB.
     *
     * One number for the plugin itself, each library it ships, and each file a
     * URL load fetches - it is the same question asked of each of them. In KB
     * on the screen because that is how the refusal has always said it; the
     * byte form below is for the code that measures.
     */
    fun pluginMaxSourceKb(): Int {
        val held = settings.findByIdOrNull(SettingNames.PLUGIN_MAX_SOURCE_KB)
            ?: return DEFAULT_PLUGIN_SOURCE_KB
        return held.value.toIntOrNull()?.takeIf { it in MIN_PLUGIN_SOURCE_KB..MAX_PLUGIN_SOURCE_KB }
            ?: DEFAULT_PLUGIN_SOURCE_KB
    }

    /** What a fresh installation allows: the built-in default. */
    fun pluginMaxSourceKbConfigured(): Int = DEFAULT_PLUGIN_SOURCE_KB

    /**
     * How long a plugin may take to load, in seconds.
     *
     * A screen rather than a restart, for the same reason the source cap is
     * one: which plugins an installation runs is not a decision made once at
     * deployment, and a bundle that needs twelve seconds on a small machine is
     * found out by somebody watching it fail - not by whoever wrote the
     * environment file.
     *
     * This is the *loading* bound. What one of its functions or tools may then
     * take is the workspace's business and is set there: a plugin that is slow
     * to parse and a tool that is slow to answer are different problems with
     * different people to talk to.
     */
    fun pluginTimeoutSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.PLUGIN_TIMEOUT_SECONDS)
            ?: return pluginTimeoutSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_PLUGIN_TIMEOUT_SECONDS..MAX_PLUGIN_TIMEOUT_SECONDS }
            ?: pluginTimeoutSecondsConfigured()
    }

    /** What a fresh installation waits - ORKNUX_PLUGIN_TIMEOUT_MILLIS. */
    fun pluginTimeoutSecondsConfigured(): Int =
        (plugins.timeoutMillis / 1000).toInt().coerceIn(MIN_PLUGIN_TIMEOUT_SECONDS, MAX_PLUGIN_TIMEOUT_SECONDS)

    /** The same number where it is used, which is in milliseconds. */
    fun pluginTimeoutMillis(): Long = pluginTimeoutSeconds() * 1000L

    @Transactional
    fun setPluginTimeoutSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_PLUGIN_TIMEOUT_SECONDS..MAX_PLUGIN_TIMEOUT_SECONDS) {
            throw PluginTimeoutOutOfRangeException(seconds)
        }
        val held = settings.findByIdOrNull(SettingNames.PLUGIN_TIMEOUT_SECONDS)
            ?: InstallationSetting(name = SettingNames.PLUGIN_TIMEOUT_SECONDS)
        held.value = seconds.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /**
     * How many rounds of tool calls an agent gets before it must answer.
     *
     * A round is one call to the model: it either answers or asks for tools, and
     * what it asks for is run and handed back. The ceiling exists so a model
     * talking to itself is stopped rather than billed for - what it is not for
     * is stopping honest work, which is what eight did to an agent with a
     * catalogue of tools in front of it.
     */
    fun chatMaxRounds(): Int {
        val held = settings.findByIdOrNull(SettingNames.CHAT_MAX_ROUNDS) ?: return chatMaxRoundsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_CHAT_ROUNDS..MAX_CHAT_ROUNDS } ?: chatMaxRoundsConfigured()
    }

    /** What a fresh installation allows - ORKNUX_CHAT_MAX_ROUNDS. */
    fun chatMaxRoundsConfigured(): Int = chat.maxRounds.coerceIn(MIN_CHAT_ROUNDS, MAX_CHAT_ROUNDS)

    /** After how many exchanges a chat a model named is named again; 0 never. */
    fun chatRetitleEvery(): Int {
        val held = settings.findByIdOrNull(SettingNames.CHAT_RETITLE_EVERY) ?: return chatRetitleEveryConfigured()
        return held.value.toIntOrNull()?.takeIf { it in 0..MAX_CHAT_RETITLE } ?: chatRetitleEveryConfigured()
    }

    /** What a fresh installation does - ORKNUX_CHAT_RETITLE_EVERY. */
    fun chatRetitleEveryConfigured(): Int = chat.retitleEvery.coerceIn(0, MAX_CHAT_RETITLE)

    /** How long the companion model has to name a chat before the chat's own model is asked, in seconds. */
    fun chatTitleSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.CHAT_TITLE_SECONDS) ?: return chatTitleSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_CHAT_TITLE_SECONDS..MAX_CHAT_TITLE_SECONDS }
            ?: chatTitleSecondsConfigured()
    }

    /** What a fresh installation does - ORKNUX_CHAT_TITLE_SECONDS. */
    fun chatTitleSecondsConfigured(): Int = chat.titleSeconds.coerceIn(MIN_CHAT_TITLE_SECONDS, MAX_CHAT_TITLE_SECONDS)

    @Transactional
    fun setChatTitleSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_CHAT_TITLE_SECONDS..MAX_CHAT_TITLE_SECONDS) throw ChatTitleSecondsOutOfRangeException(seconds)
        val held = settings.findByIdOrNull(SettingNames.CHAT_TITLE_SECONDS)
            ?: InstallationSetting(name = SettingNames.CHAT_TITLE_SECONDS)
        held.value = seconds.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setChatRetitleEvery(exchanges: Int, by: String) {
        if (exchanges !in 0..MAX_CHAT_RETITLE) throw ChatRetitleOutOfRangeException(exchanges)
        val held = settings.findByIdOrNull(SettingNames.CHAT_RETITLE_EVERY)
            ?: InstallationSetting(name = SettingNames.CHAT_RETITLE_EVERY)
        held.value = exchanges.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /*
     * Sentence completion in the composer, issue #649. Four numbers, each what
     * Admin -> Settings holds or, until somebody changes it, what the file says.
     */

    /** How many of a chat's latest messages a completion is shown. */
    fun chatCompletionContextTurns(): Int =
        heldInt(SettingNames.CHAT_COMPLETION_CONTEXT_TURNS, COMPLETION_CONTEXT_TURNS) ?: chatCompletionContextTurnsConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_COMPLETION_CONTEXT_TURNS. */
    fun chatCompletionContextTurnsConfigured(): Int = chat.completionContextTurns.coerceIn(COMPLETION_CONTEXT_TURNS)

    @Transactional
    fun setChatCompletionContextTurns(turns: Int, by: String) {
        if (turns !in COMPLETION_CONTEXT_TURNS) throw CompletionContextTurnsOutOfRangeException(turns)
        holdInt(SettingNames.CHAT_COMPLETION_CONTEXT_TURNS, turns, by)
    }

    /** The most tokens a completion may be. */
    fun chatCompletionMaxTokens(): Int =
        heldInt(SettingNames.CHAT_COMPLETION_MAX_TOKENS, COMPLETION_MAX_TOKENS) ?: chatCompletionMaxTokensConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_COMPLETION_MAX_TOKENS. */
    fun chatCompletionMaxTokensConfigured(): Int = chat.completionMaxTokens.coerceIn(COMPLETION_MAX_TOKENS)

    @Transactional
    fun setChatCompletionMaxTokens(tokens: Int, by: String) {
        if (tokens !in COMPLETION_MAX_TOKENS) throw CompletionMaxTokensOutOfRangeException(tokens)
        holdInt(SettingNames.CHAT_COMPLETION_MAX_TOKENS, tokens, by)
    }

    /** How long a completion may take before it is given up on, in milliseconds. */
    fun chatCompletionTimeoutMillis(): Int =
        heldInt(SettingNames.CHAT_COMPLETION_TIMEOUT_MILLIS, COMPLETION_TIMEOUT_MILLIS) ?: chatCompletionTimeoutMillisConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_COMPLETION_TIMEOUT_MILLIS. */
    fun chatCompletionTimeoutMillisConfigured(): Int = chat.completionTimeoutMillis.coerceIn(COMPLETION_TIMEOUT_MILLIS)

    @Transactional
    fun setChatCompletionTimeoutMillis(millis: Int, by: String) {
        if (millis !in COMPLETION_TIMEOUT_MILLIS) throw CompletionTimeoutOutOfRangeException(millis)
        holdInt(SettingNames.CHAT_COMPLETION_TIMEOUT_MILLIS, millis, by)
    }

    /** How long the composer waits after the last keystroke before it asks, in milliseconds. */
    fun chatCompletionPauseMillis(): Int =
        heldInt(SettingNames.CHAT_COMPLETION_PAUSE_MILLIS, COMPLETION_PAUSE_MILLIS) ?: chatCompletionPauseMillisConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_COMPLETION_PAUSE_MILLIS. */
    fun chatCompletionPauseMillisConfigured(): Int = chat.completionPauseMillis.coerceIn(COMPLETION_PAUSE_MILLIS)

    @Transactional
    fun setChatCompletionPauseMillis(millis: Int, by: String) {
        if (millis !in COMPLETION_PAUSE_MILLIS) throw CompletionPauseOutOfRangeException(millis)
        holdInt(SettingNames.CHAT_COMPLETION_PAUSE_MILLIS, millis, by)
    }

    /*
     * Suggested replies under the latest answer. Three numbers, each what
     * Admin -> Settings holds or, until somebody changes it, what the file says.
     */

    /** The completion model of every workspace set to Default; see CompletionModels. */
    fun chatCompletionModel(): Long? =
        settings.findByIdOrNull(SettingNames.CHAT_COMPLETION_MODEL)?.value?.toLongOrNull()

    @Transactional
    fun setChatCompletionModel(modelId: Long?, by: String) {
        val held = settings.findByIdOrNull(SettingNames.CHAT_COMPLETION_MODEL)
            ?: InstallationSetting(name = SettingNames.CHAT_COMPLETION_MODEL)
        // An empty value rather than no row, so who cleared it is still written down.
        held.value = modelId?.toString() ?: ""
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /** How many replies are suggested under an answer; 0 suggests none. */
    fun chatReplySuggestions(): Int =
        heldInt(SettingNames.CHAT_REPLY_SUGGESTIONS, REPLY_SUGGESTIONS) ?: chatReplySuggestionsConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_REPLY_SUGGESTIONS. */
    fun chatReplySuggestionsConfigured(): Int = chat.replySuggestions.coerceIn(REPLY_SUGGESTIONS)

    @Transactional
    fun setChatReplySuggestions(count: Int, by: String) {
        if (count !in REPLY_SUGGESTIONS) throw ReplySuggestionsOutOfRangeException(count)
        holdInt(SettingNames.CHAT_REPLY_SUGGESTIONS, count, by)
    }

    /** The most tokens all of an answer's suggested replies together may be. */
    fun chatReplySuggestionsMaxTokens(): Int =
        heldInt(SettingNames.CHAT_REPLY_SUGGESTIONS_MAX_TOKENS, REPLY_SUGGESTIONS_MAX_TOKENS) ?: chatReplySuggestionsMaxTokensConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_REPLY_SUGGESTIONS_MAX_TOKENS. */
    fun chatReplySuggestionsMaxTokensConfigured(): Int = chat.replySuggestionsMaxTokens.coerceIn(REPLY_SUGGESTIONS_MAX_TOKENS)

    @Transactional
    fun setChatReplySuggestionsMaxTokens(tokens: Int, by: String) {
        if (tokens !in REPLY_SUGGESTIONS_MAX_TOKENS) throw ReplySuggestionsMaxTokensOutOfRangeException(tokens)
        holdInt(SettingNames.CHAT_REPLY_SUGGESTIONS_MAX_TOKENS, tokens, by)
    }

    /** How long suggested replies may take before they are given up on, in milliseconds. */
    fun chatReplySuggestionsTimeoutMillis(): Int =
        heldInt(SettingNames.CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS, COMPLETION_TIMEOUT_MILLIS) ?: chatReplySuggestionsTimeoutMillisConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS. */
    fun chatReplySuggestionsTimeoutMillisConfigured(): Int = chat.replySuggestionsTimeoutMillis.coerceIn(COMPLETION_TIMEOUT_MILLIS)

    @Transactional
    fun setChatReplySuggestionsTimeoutMillis(millis: Int, by: String) {
        if (millis !in COMPLETION_TIMEOUT_MILLIS) throw CompletionTimeoutOutOfRangeException(millis)
        holdInt(SettingNames.CHAT_REPLY_SUGGESTIONS_TIMEOUT_MILLIS, millis, by)
    }

    /** The largest video a chat message may send to a model that takes video, in megabytes. */
    fun chatVideoMaxMb(): Int = heldInt(SettingNames.CHAT_VIDEO_MAX_MB, VIDEO_MAX_MB) ?: chatVideoMaxMbConfigured()

    /** What a fresh installation does - ORKNUX_CHAT_VIDEO_MAX_MB. */
    fun chatVideoMaxMbConfigured(): Int = chat.videoMaxMb.coerceIn(VIDEO_MAX_MB)

    @Transactional
    fun setChatVideoMaxMb(megabytes: Int, by: String) {
        if (megabytes !in VIDEO_MAX_MB) throw VideoMaxOutOfRangeException(megabytes)
        holdInt(SettingNames.CHAT_VIDEO_MAX_MB, megabytes, by)
    }

    /** A stored whole number, when there is one and it is in [range]; null sends the caller to the file. */
    private fun heldInt(name: String, range: IntRange): Int? =
        settings.findByIdOrNull(name)?.value?.toIntOrNull()?.takeIf { it in range }

    private fun holdInt(name: String, value: Int, by: String) {
        val held = settings.findByIdOrNull(name) ?: InstallationSetting(name = name)
        held.value = value.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /**
     * How deep an object's shape may go, and how deep a value is checked
     * against one. One number for the editor, the JSON Schema reader, the
     * describers and the webhook's matcher, because a shape the editor lets
     * somebody draw and the checker then stops short of is a shape half held.
     */
    fun objectMaxDepth(): Int {
        val held = settings.findByIdOrNull(SettingNames.OBJECT_MAX_DEPTH) ?: return objectMaxDepthConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_OBJECT_DEPTH..MAX_OBJECT_DEPTH } ?: objectMaxDepthConfigured()
    }

    /** What a fresh installation allows - ORKNUX_OBJECT_MAX_DEPTH. */
    fun objectMaxDepthConfigured(): Int = objectsConfig.maxDepth.coerceIn(MIN_OBJECT_DEPTH, MAX_OBJECT_DEPTH)

    /**
     * The longest description a picture is drawn from - one number for Design,
     * a chat and a task, which each held a constant of their own before.
     */
    fun imageMaxPrompt(): Int {
        val held = settings.findByIdOrNull(SettingNames.IMAGE_MAX_PROMPT) ?: return imageMaxPromptConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_IMAGE_PROMPT..MAX_IMAGE_PROMPT } ?: imageMaxPromptConfigured()
    }

    /** What a fresh installation allows - ORKNUX_IMAGE_MAX_PROMPT. */
    fun imageMaxPromptConfigured(): Int = imagesConfig.maxPrompt.coerceIn(MIN_IMAGE_PROMPT, MAX_IMAGE_PROMPT)

    /** How many of Design's queued pictures are drawn at the same time. */
    fun imageDrawsAtOnce(): Int {
        val held = settings.findByIdOrNull(SettingNames.IMAGE_DRAWS_AT_ONCE) ?: return imageDrawsAtOnceConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_IMAGE_DRAWS..MAX_IMAGE_DRAWS } ?: imageDrawsAtOnceConfigured()
    }

    /** What a fresh installation allows - ORKNUX_IMAGE_DRAWS_AT_ONCE. */
    fun imageDrawsAtOnceConfigured(): Int = imagesConfig.drawsAtOnce.coerceIn(MIN_IMAGE_DRAWS, MAX_IMAGE_DRAWS)

    @Transactional
    fun setImageDrawsAtOnce(draws: Int, by: String) {
        if (draws !in MIN_IMAGE_DRAWS..MAX_IMAGE_DRAWS) throw ImageDrawsOutOfRangeException(draws)
        val held = settings.findByIdOrNull(SettingNames.IMAGE_DRAWS_AT_ONCE)
            ?: InstallationSetting(name = SettingNames.IMAGE_DRAWS_AT_ONCE)
        held.value = draws.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /** How strongly Harmonize redraws through a Stable Diffusion WebUI: the dialog's starting strength. */
    fun imageHarmonizeStrength(): Double {
        val held = settings.findByIdOrNull(SettingNames.IMAGE_HARMONIZE_STRENGTH) ?: return imageHarmonizeStrengthConfigured()
        return held.value.toDoubleOrNull()?.takeIf { it in MIN_HARMONIZE_STRENGTH..MAX_HARMONIZE_STRENGTH }
            ?: imageHarmonizeStrengthConfigured()
    }

    /** What a fresh installation starts at - ORKNUX_IMAGE_HARMONIZE_STRENGTH. */
    fun imageHarmonizeStrengthConfigured(): Double =
        imagesConfig.harmonizeStrength.coerceIn(MIN_HARMONIZE_STRENGTH, MAX_HARMONIZE_STRENGTH)

    @Transactional
    fun setImageHarmonizeStrength(strength: Double, by: String) {
        if (strength !in MIN_HARMONIZE_STRENGTH..MAX_HARMONIZE_STRENGTH) throw ImageHarmonizeStrengthOutOfRangeException(strength)
        val held = settings.findByIdOrNull(SettingNames.IMAGE_HARMONIZE_STRENGTH)
            ?: InstallationSetting(name = SettingNames.IMAGE_HARMONIZE_STRENGTH)
        held.value = strength.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /** The longest side, in pixels, Harmonize redraws a picture at; a larger one is scaled down and back. */
    fun imageHarmonizeSize(): Int {
        val held = settings.findByIdOrNull(SettingNames.IMAGE_HARMONIZE_SIZE) ?: return imageHarmonizeSizeConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_HARMONIZE_SIZE..MAX_HARMONIZE_SIZE }
            ?: imageHarmonizeSizeConfigured()
    }

    /** What a fresh installation starts at - ORKNUX_IMAGE_HARMONIZE_SIZE. */
    fun imageHarmonizeSizeConfigured(): Int =
        imagesConfig.harmonizeSize.coerceIn(MIN_HARMONIZE_SIZE, MAX_HARMONIZE_SIZE)

    @Transactional
    fun setImageHarmonizeSize(pixels: Int, by: String) {
        if (pixels !in MIN_HARMONIZE_SIZE..MAX_HARMONIZE_SIZE) throw ImageHarmonizeSizeOutOfRangeException(pixels)
        val held = settings.findByIdOrNull(SettingNames.IMAGE_HARMONIZE_SIZE)
            ?: InstallationSetting(name = SettingNames.IMAGE_HARMONIZE_SIZE)
        held.value = pixels.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setImageMaxPrompt(characters: Int, by: String) {
        if (characters !in MIN_IMAGE_PROMPT..MAX_IMAGE_PROMPT) throw ImagePromptOutOfRangeException(characters)
        val held = settings.findByIdOrNull(SettingNames.IMAGE_MAX_PROMPT)
            ?: InstallationSetting(name = SettingNames.IMAGE_MAX_PROMPT)
        held.value = characters.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setObjectMaxDepth(depth: Int, by: String) {
        if (depth !in MIN_OBJECT_DEPTH..MAX_OBJECT_DEPTH) throw ObjectDepthOutOfRangeException(depth)
        val held = settings.findByIdOrNull(SettingNames.OBJECT_MAX_DEPTH)
            ?: InstallationSetting(name = SettingNames.OBJECT_MAX_DEPTH)
        held.value = depth.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setChatMaxRounds(rounds: Int, by: String) {
        if (rounds !in MIN_CHAT_ROUNDS..MAX_CHAT_ROUNDS) throw ChatRoundsOutOfRangeException(rounds)
        val held = settings.findByIdOrNull(SettingNames.CHAT_MAX_ROUNDS)
            ?: InstallationSetting(name = SettingNames.CHAT_MAX_ROUNDS)
        held.value = rounds.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /**
     * The longest an agent may put itself to sleep for, in seconds.
     *
     * An agent that ends its turn with a wake-up parks the step it is on, and
     * the run comes back to that node when the time is up. This is the ceiling
     * on one of those waits: a model asking for longer is given this instead
     * and told so, because the number is a statement about how long this
     * installation is willing to hold a run open, not about what the model
     * would prefer.
     */
    fun agentSleepSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.AGENT_SLEEP_SECONDS) ?: return agentSleepSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SLEEP_SECONDS..MAX_SLEEP_SECONDS }
            ?: agentSleepSecondsConfigured()
    }

    /** What a fresh installation allows - ORKNUX_CHAT_SLEEP_SECONDS. */
    fun agentSleepSecondsConfigured(): Int = chat.sleepSeconds.coerceIn(MIN_SLEEP_SECONDS, MAX_SLEEP_SECONDS)

    @Transactional
    fun setAgentSleepSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_SLEEP_SECONDS..MAX_SLEEP_SECONDS) throw SleepSecondsOutOfRangeException(seconds)
        write(SettingNames.AGENT_SLEEP_SECONDS, seconds.toString(), by)
    }

    /**
     * How many times in a row an agent may sleep on one step; zero is never.
     *
     * A wait is a decision the model makes again every time it wakes, so the
     * one that matters is not the first but the twentieth. Zero takes the
     * wake-up off the tool altogether, which is the installation saying its
     * agents answer or finish and do neither by halves.
     */
    fun agentSleepTimes(): Int {
        val held = settings.findByIdOrNull(SettingNames.AGENT_SLEEP_TIMES) ?: return agentSleepTimesConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SLEEP_TIMES..MAX_SLEEP_TIMES } ?: agentSleepTimesConfigured()
    }

    /** What a fresh installation allows - ORKNUX_CHAT_SLEEP_TIMES. */
    fun agentSleepTimesConfigured(): Int = chat.sleepTimes.coerceIn(MIN_SLEEP_TIMES, MAX_SLEEP_TIMES)

    @Transactional
    fun setAgentSleepTimes(times: Int, by: String) {
        if (times !in MIN_SLEEP_TIMES..MAX_SLEEP_TIMES) throw SleepTimesOutOfRangeException(times)
        write(SettingNames.AGENT_SLEEP_TIMES, times.toString(), by)
    }

    /**
     * How many other agents one agent may ask in one conversation; zero is none.
     *
     * Each ask starts a conversation of its own, with its own model calls and
     * its own tools, on the asking model's say-so - so this is the number that
     * bounds what one question can fan out into. Counted per conversation, and
     * an agent that has spent them is told so and answers with what it has.
     * Zero takes the tool off the table. A workspace may carry its own number,
     * which wins here. Issue #380.
     */
    fun agentMaxSubagents(): Int {
        val held = settings.findByIdOrNull(SettingNames.AGENT_MAX_SUBAGENTS) ?: return agentMaxSubagentsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SUBAGENTS..MAX_SUBAGENTS } ?: agentMaxSubagentsConfigured()
    }

    /** What a fresh installation allows - ORKNUX_CHAT_MAX_SUBAGENTS. */
    fun agentMaxSubagentsConfigured(): Int = chat.maxSubagents.coerceIn(MIN_SUBAGENTS, MAX_SUBAGENTS)

    @Transactional
    fun setAgentMaxSubagents(count: Int, by: String) {
        if (count !in MIN_SUBAGENTS..MAX_SUBAGENTS) throw SubagentsOutOfRangeException(count)
        write(SettingNames.AGENT_MAX_SUBAGENTS, count.toString(), by)
    }

    /**
     * How many of those asks may be *working at once*. Issue #461.
     *
     * A different question from the one above, and it only became a real one
     * when asks stopped blocking (#462). Before that an asking agent waited for
     * each answer in turn, so the number working at once was one whatever a
     * setting said - which is why this was parked rather than built.
     *
     * Now three asks start three conversations, each with its own model calls
     * and its own tools, and they all cost money and rate limit at the same
     * time. This is the ceiling on that: an ask past it waits its turn rather
     * than being refused, because refusing would make a model retry the same
     * ask in other words, which is worse than a short wait.
     *
     * Counted per asking conversation rather than across the installation - a
     * global number would have one busy conversation starve every other, and
     * what somebody wants to bound is how wide one question fans out.
     */
    fun agentMaxSubagentsAtOnce(): Int {
        val held = settings.findByIdOrNull(SettingNames.AGENT_MAX_SUBAGENTS_AT_ONCE)
            ?: return agentMaxSubagentsAtOnceConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_AT_ONCE..MAX_AT_ONCE }
            ?: agentMaxSubagentsAtOnceConfigured()
    }

    /** Three at once, which is enough to be worth doing and few enough to be affordable. */
    fun agentMaxSubagentsAtOnceConfigured(): Int = DEFAULT_SUBAGENTS_AT_ONCE

    /**
     * How many steps of one workflow run may be running at the same time.
     * Issue #285.
     *
     * A node with lines to several others sends the run down all of them side
     * by side, and each of those paths may be an agent with its own model
     * calls - so a graph drawn with ten lines out of one node would otherwise
     * be ten calls on somebody's quota at once. A step past the ceiling waits
     * for one of the others to finish rather than being refused. Counted per
     * run, for the reason the asks above are counted per conversation: a busy
     * workflow must not starve every other one. One walks the paths one after
     * the other, which is how every run went before this.
     */
    fun workflowStepsAtOnce(): Int {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_STEPS_AT_ONCE)
            ?: return workflowStepsAtOnceConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_STEPS_AT_ONCE..MAX_STEPS_AT_ONCE }
            ?: workflowStepsAtOnceConfigured()
    }

    /** Four, which covers the fan-outs people draw without making one run a burst of model calls. */
    fun workflowStepsAtOnceConfigured(): Int = DEFAULT_STEPS_AT_ONCE

    @Transactional
    fun setWorkflowStepsAtOnce(count: Int, by: String) {
        if (count !in MIN_STEPS_AT_ONCE..MAX_STEPS_AT_ONCE) throw StepsAtOnceOutOfRangeException(count)
        write(SettingNames.WORKFLOW_STEPS_AT_ONCE, count.toString(), by)
    }

    /**
     * How long a Workflow node waits before it looks at the run it called
     * again. The called run ending wakes the caller at once; this is the
     * backstop for a wake that never arrived - a restart between the two, a
     * second server that ended it.
     */
    fun workflowCallCheckSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_CALL_CHECK_SECONDS)
            ?: return workflowCallCheckSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_CALL_CHECK_SECONDS..MAX_CALL_CHECK_SECONDS }
            ?: workflowCallCheckSecondsConfigured()
    }

    /** A minute: a backstop, not the way the caller learns the run ended. */
    fun workflowCallCheckSecondsConfigured(): Int = DEFAULT_CALL_CHECK_SECONDS

    @Transactional
    fun setWorkflowCallCheckSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_CALL_CHECK_SECONDS..MAX_CALL_CHECK_SECONDS) throw CallCheckSecondsOutOfRangeException(seconds)
        write(SettingNames.WORKFLOW_CALL_CHECK_SECONDS, seconds.toString(), by)
    }

    /**
     * Temporal: how long a step may go without its worker saying it is alive
     * before it is handed to another worker. Issue #601.
     *
     * A killed server says nothing, and without a heartbeat the only thing that
     * noticed was the step's whole timeout - five minutes of a run sitting on a
     * step nothing was running. The step says it is alive a third of this
     * apart. Zero turns it off. Read as each run starts and handed back with
     * every step's report, so a change applies to the steps asked after it.
     */
    fun workflowStepHeartbeatSeconds(): Long {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_STEP_HEARTBEAT_SECONDS)
            ?: return workflowStepHeartbeatSecondsConfigured()
        return held.value.toLongOrNull()?.takeIf { it in MIN_STEP_HEARTBEAT_SECONDS..MAX_STEP_HEARTBEAT_SECONDS }
            ?: workflowStepHeartbeatSecondsConfigured()
    }

    /** What the file says - ORKNUX_TEMPORAL_STEP_HEARTBEAT_SECONDS, thirty unless set. */
    fun workflowStepHeartbeatSecondsConfigured(): Long =
        stepHeartbeatSecondsFile.takeIf { it in MIN_STEP_HEARTBEAT_SECONDS..MAX_STEP_HEARTBEAT_SECONDS }
            ?: DEFAULT_STEP_HEARTBEAT_SECONDS

    @Transactional
    fun setWorkflowStepHeartbeatSeconds(seconds: Long, by: String) {
        if (seconds !in MIN_STEP_HEARTBEAT_SECONDS..MAX_STEP_HEARTBEAT_SECONDS) {
            throw StepHeartbeatOutOfRangeException(seconds)
        }
        write(SettingNames.WORKFLOW_STEP_HEARTBEAT_SECONDS, seconds.toString(), by)
    }

    /**
     * Temporal: how long one attempt at a step may take before Temporal writes
     * it off and asks again.
     *
     * An agent step is a whole turn, and a turn past this was not stopped - the
     * attempt was written off while the agent carried on, and its answer went
     * to a step nobody was listening to any more. Read as each run starts and
     * handed back with every step's report, like the heartbeat, so a change
     * applies to the steps asked after it without a restart.
     */
    fun workflowStepTimeoutSeconds(): Long {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_STEP_TIMEOUT_SECONDS)
            ?: return workflowStepTimeoutSecondsConfigured()
        return held.value.toLongOrNull()?.takeIf { it in MIN_STEP_TIMEOUT_SECONDS..MAX_STEP_TIMEOUT_SECONDS }
            ?: workflowStepTimeoutSecondsConfigured()
    }

    /** What the file says - ORKNUX_TEMPORAL_STEP_TIMEOUT_SECONDS, thirty minutes unless set. */
    fun workflowStepTimeoutSecondsConfigured(): Long =
        stepTimeoutSecondsFile.takeIf { it in MIN_STEP_TIMEOUT_SECONDS..MAX_STEP_TIMEOUT_SECONDS }
            ?: DEFAULT_STEP_TIMEOUT_SECONDS

    @Transactional
    fun setWorkflowStepTimeoutSeconds(seconds: Long, by: String) {
        if (seconds !in MIN_STEP_TIMEOUT_SECONDS..MAX_STEP_TIMEOUT_SECONDS) {
            throw StepTimeoutOutOfRangeException(seconds)
        }
        write(SettingNames.WORKFLOW_STEP_TIMEOUT_SECONDS, seconds.toString(), by)
    }

    /**
     * Inline engine: how many goes in all an agent step gets when restarts keep
     * cutting it short, the ones that died included. Issue #601.
     *
     * Any other step a restart caught is failed as interrupted; an agent
     * answering a message is asked again, because failing it left the message
     * unanswered. Bounded because the step may be what kills the process. Read
     * when the sweep finds the step.
     */
    fun workflowRestartAttempts(): Int {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_RESTART_ATTEMPTS)
            ?: return workflowRestartAttemptsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_RESTART_ATTEMPTS..MAX_RESTART_ATTEMPTS }
            ?: workflowRestartAttemptsConfigured()
    }

    /** What the file says - ORKNUX_INLINE_RESTART_ATTEMPTS, three unless set. */
    fun workflowRestartAttemptsConfigured(): Int =
        restartAttemptsFile.takeIf { it in MIN_RESTART_ATTEMPTS..MAX_RESTART_ATTEMPTS } ?: DEFAULT_RESTART_ATTEMPTS

    @Transactional
    fun setWorkflowRestartAttempts(count: Int, by: String) {
        if (count !in MIN_RESTART_ATTEMPTS..MAX_RESTART_ATTEMPTS) throw RestartAttemptsOutOfRangeException(count)
        write(SettingNames.WORKFLOW_RESTART_ATTEMPTS, count.toString(), by)
    }

    /**
     * How long the cluster lease lasts, in seconds. Issue #597.
     *
     * One replica holds it and runs what must run once - the sweeps, the
     * checks, the Slack sockets - renewing it every third of this. When that
     * replica dies another takes over within this long. Shorter fails over
     * sooner and writes the row oftener; it must stay well above the longest
     * pause a server takes, or two can both believe they lead for the length
     * of that pause. Read at every renewal, so a change reaches every replica
     * at its next one.
     */
    fun clusterLeaseSeconds(): Long {
        val held = settings.findByIdOrNull(SettingNames.CLUSTER_LEASE_SECONDS)
            ?: return clusterLeaseSecondsConfigured()
        return held.value.toLongOrNull()?.takeIf { it in MIN_CLUSTER_LEASE_SECONDS..MAX_CLUSTER_LEASE_SECONDS }
            ?: clusterLeaseSecondsConfigured()
    }

    /** What the file says - ORKNUX_CLUSTER_LEASE_SECONDS, thirty unless set. */
    fun clusterLeaseSecondsConfigured(): Long =
        clusterLeaseSecondsFile.takeIf { it in MIN_CLUSTER_LEASE_SECONDS..MAX_CLUSTER_LEASE_SECONDS }
            ?: DEFAULT_CLUSTER_LEASE_SECONDS

    @Transactional
    fun setClusterLeaseSeconds(seconds: Long, by: String) {
        if (seconds !in MIN_CLUSTER_LEASE_SECONDS..MAX_CLUSTER_LEASE_SECONDS) {
            throw ClusterLeaseOutOfRangeException(seconds)
        }
        write(SettingNames.CLUSTER_LEASE_SECONDS, seconds.toString(), by)
    }

    /**
     * How many identical tool calls in a row end a turn. Issue #516.
     *
     * Seen twice in one afternoon. An agent reasoned its way to the right
     * answer - the tool, the chart kind, the data - then second-guessed itself
     * with "Wait, I should check", called `todo_list` and `current_time`, and
     * repeated that pair a hundred and fifty-four more times. Another called
     * `find_tools` with the same query a hundred and sixty-nine times.
     *
     * Both cycles were made of pure reads. Identical arguments give identical
     * results, so the context that produced the call is the context on the next
     * turn, and nothing inside can break it at any model size.
     *
     * The rounds ceiling does not catch this: it bounds total work, so a loop
     * spends the whole budget before anything notices. This counts repetition
     * instead, which is the thing that is actually wrong.
     */
    fun maxRepeatedToolCalls(): Int {
        val held = settings.findByIdOrNull(SettingNames.MAX_REPEATED_TOOL_CALLS)
            ?: return maxRepeatedToolCallsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_REPEATS..MAX_REPEATS } ?: maxRepeatedToolCallsConfigured()
    }

    /**
     * Ten in ten seconds, which is unambiguous.
     *
     * A model retrying, or reading the clock twice running, or checking a list
     * it has just added to, is doing something ordinary and must not be cut
     * off - so the number is well clear of anything deliberate. Ten identical
     * calls with identical answers inside ten seconds is not a slow decision;
     * it is a model going round and round, and the sessions that prompted this
     * managed a hundred and fifty of them.
     */
    fun maxRepeatedToolCallsConfigured(): Int = DEFAULT_REPEATED_TOOL_CALLS

    @Transactional
    fun setMaxRepeatedToolCalls(count: Int, by: String) {
        if (count !in MIN_REPEATS..MAX_REPEATS) throw RepeatedToolCallsOutOfRangeException(count)
        write(SettingNames.MAX_REPEATED_TOOL_CALLS, count.toString(), by)
    }

    /**
     * How many tool calls one message may ask for at once. Issue #518.
     *
     * A different failure from the loop above and it needs its own bound. In
     * session 474 a model emitted a hundred and forty-one `skill_load` calls in
     * a *single* assistant message - one thinking event, then the same call over
     * and over in one decode. The loop guard counts across rounds, so by the
     * time it has anything to say the batch is already there and the work is
     * already asked for.
     *
     * Fifty, because that is far past any real batch. A model reading a handful
     * of files, or looking up several things at once before it answers, is doing
     * something ordinary and must not be cut off; fifty identical-shaped calls
     * in one message is a decode that has come off the rails. What is over the
     * line is dropped and the model is told - see [AgentConversation].
     */
    fun maxToolCallsAtOnce(): Int {
        val held = settings.findByIdOrNull(SettingNames.MAX_TOOL_CALLS_AT_ONCE)
            ?: return maxToolCallsAtOnceConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_CALLS_AT_ONCE..MAX_CALLS_AT_ONCE }
            ?: maxToolCallsAtOnceConfigured()
    }

    /** Fifty, which no honest batch reaches. */
    fun maxToolCallsAtOnceConfigured(): Int = DEFAULT_TOOL_CALLS_AT_ONCE

    @Transactional
    fun setMaxToolCallsAtOnce(count: Int, by: String) {
        if (count !in MIN_CALLS_AT_ONCE..MAX_CALLS_AT_ONCE) throw ToolCallsAtOnceOutOfRangeException(count)
        write(SettingNames.MAX_TOOL_CALLS_AT_ONCE, count.toString(), by)
    }

    /**
     * How long a single value may be before the transcript shortens it.
     * Issue #519.
     *
     * This bounds the *record*, not the answer: a tool hands the model whatever
     * it hands it, and this decides how much of that is kept in
     * `llm_session_event` and therefore how much can be recalled into a later
     * turn. Two hundred and fifty was chosen for payloads - a base64 image on
     * its way to Slack - and it is far too short for the thing that is most
     * worth recalling. A skill is instructions the agent was handed; kept at two
     * hundred and fifty characters, a seventeen-kilobyte skill comes back next
     * turn as a sentence and a half and a note saying the rest is gone.
     *
     * A setting because what an installation can afford to keep is an
     * installation's decision: a database sized for one is not sized for the
     * other, and the number that is right at both ends is not one this code can
     * know.
     */
    fun longestStoredValue(): Int {
        val held = settings.findByIdOrNull(SettingNames.LONGEST_STORED_VALUE)
            ?: return longestStoredValueConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_STORED_VALUE..MAX_STORED_VALUE }
            ?: longestStoredValueConfigured()
    }

    /** A thousand: enough of a page of instructions to be worth having. */
    fun longestStoredValueConfigured(): Int = DEFAULT_LONGEST_STORED_VALUE

    /**
     * How long a session's log may grow before it is compacted. Issue #523.
     *
     * Its own number rather than the chat's, because they are different
     * conversations: a chat's is one a person is having, a session's is one an
     * agent is having, and the second runs for days and carries tool results the
     * first never sees.
     *
     * Forty thousand, which is under every window this talks to and well over
     * anything a short conversation reaches - so it costs nothing until a
     * session is genuinely long. Zero turns it off, and an installation that
     * would rather an agent forgot the beginning than pay for a summary can set
     * that.
     */
    fun sessionCompactAfterTokens(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_COMPACT_AFTER_TOKENS)
            ?: return sessionCompactAfterTokensConfigured()
        return held.value.toIntOrNull()?.takeIf { it == 0 || it in MIN_COMPACT_AFTER..MAX_COMPACT_AFTER }
            ?: sessionCompactAfterTokensConfigured()
    }

    fun sessionCompactAfterTokensConfigured(): Int = DEFAULT_COMPACT_AFTER_TOKENS

    @Transactional
    fun setSessionCompactAfterTokens(tokens: Int, by: String) {
        if (tokens != 0 && tokens !in MIN_COMPACT_AFTER..MAX_COMPACT_AFTER) {
            throw CompactAfterOutOfRangeException(tokens)
        }
        write(SettingNames.SESSION_COMPACT_AFTER_TOKENS, tokens.toString(), by)
    }

    /**
     * How many of a turn's most recent steps survive a compaction. Issue #522.
     *
     * Six, because the recent end is what the next round is about, and
     * summarising the question being asked is how an agent starts answering
     * something adjacent to it. Enough to hold a call, its answer, and the
     * exchange that led to them.
     */
    fun sessionCompactionKeepTurns(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_COMPACTION_KEEP_TURNS)
            ?: return sessionCompactionKeepTurnsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_KEEP_TURNS..MAX_KEEP_TURNS }
            ?: sessionCompactionKeepTurnsConfigured()
    }

    fun sessionCompactionKeepTurnsConfigured(): Int = DEFAULT_COMPACTION_KEEP_TURNS

    @Transactional
    fun setSessionCompactionKeepTurns(turns: Int, by: String) {
        if (turns !in MIN_KEEP_TURNS..MAX_KEEP_TURNS) throw CompactionKeepOutOfRangeException(turns)
        write(SettingNames.SESSION_COMPACTION_KEEP_TURNS, turns.toString(), by)
    }

    /** How long the summary that stands in for the rest may be. Issue #522. */
    fun sessionCompactionSummaryTokens(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_COMPACTION_SUMMARY_TOKENS)
            ?: return sessionCompactionSummaryTokensConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SUMMARY_TOKENS..MAX_SUMMARY_TOKENS }
            ?: sessionCompactionSummaryTokensConfigured()
    }

    fun sessionCompactionSummaryTokensConfigured(): Int = DEFAULT_COMPACTION_SUMMARY_TOKENS

    @Transactional
    fun setSessionCompactionSummaryTokens(tokens: Int, by: String) {
        if (tokens !in MIN_SUMMARY_TOKENS..MAX_SUMMARY_TOKENS) throw CompactionSummaryOutOfRangeException(tokens)
        write(SettingNames.SESSION_COMPACTION_SUMMARY_TOKENS, tokens.toString(), by)
    }

    /**
     * How many times one turn may be compacted before it gives up. Issue #522.
     *
     * Two, because a turn still too long after two summaries is not long, it is
     * looping - and compacting a loop for ever is a way of never telling
     * anybody something is wrong.
     */
    fun sessionCompactionAttempts(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_COMPACTION_ATTEMPTS)
            ?: return sessionCompactionAttemptsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_COMPACTIONS..MAX_COMPACTIONS }
            ?: sessionCompactionAttemptsConfigured()
    }

    fun sessionCompactionAttemptsConfigured(): Int = DEFAULT_COMPACTION_ATTEMPTS

    @Transactional
    fun setSessionCompactionAttempts(times: Int, by: String) {
        if (times !in MIN_COMPACTIONS..MAX_COMPACTIONS) throw CompactionAttemptsOutOfRangeException(times)
        write(SettingNames.SESSION_COMPACTION_ATTEMPTS, times.toString(), by)
    }

    /**
     * How many times its declared size a diagram or chart is drawn as a
     * picture. Issue #529.
     *
     * Two, because at its natural size a diagram is a few hundred pixels wide
     * with one-pixel lines, and on a phone or a high-density screen those are
     * barely there. Twice as many pixels is twice as thick a line, which is the
     * whole of the complaint, for the cost of a picture four times the bytes.
     */
    fun drawingScale(): Int {
        val held = settings.findByIdOrNull(SettingNames.DRAWING_SCALE) ?: return drawingScaleConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_DRAWING_SCALE..MAX_DRAWING_SCALE }
            ?: drawingScaleConfigured()
    }

    fun drawingScaleConfigured(): Int = DEFAULT_DRAWING_SCALE

    @Transactional
    fun setDrawingScale(times: Int, by: String) {
        if (times !in MIN_DRAWING_SCALE..MAX_DRAWING_SCALE) throw DrawingScaleOutOfRangeException(times)
        write(SettingNames.DRAWING_SCALE, times.toString(), by)
    }

    @Transactional
    fun setLongestStoredValue(characters: Int, by: String) {
        if (characters !in MIN_STORED_VALUE..MAX_STORED_VALUE) throw StoredValueOutOfRangeException(characters)
        write(SettingNames.LONGEST_STORED_VALUE, characters.toString(), by)
    }

    /**
     * How close together identical calls have to be to count as a loop.
     * Issue #516.
     *
     * Repetition on its own is not the fault. An agent asked to watch something
     * checks it, waits, checks it again - the same call, the same arguments,
     * the same answer, and entirely correct. What separates that from a cycle
     * is the gap: three identical calls in four seconds is a model going round
     * and round, three across an hour is a model keeping an eye on something.
     *
     * So the count only trips inside this window, and a wait long enough to be
     * deliberate clears it. An installation that wants an agent polling every
     * half minute sets the window under that and the guard never sees it.
     */
    fun repeatedToolCallsWindowSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.REPEATED_TOOL_CALLS_WINDOW)
            ?: return repeatedToolCallsWindowSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_REPEAT_WINDOW..MAX_REPEAT_WINDOW }
            ?: repeatedToolCallsWindowSecondsConfigured()
    }

    /**
     * Ten seconds. Anything a person would call polling is slower than this,
     * and anything faster is not waiting for the world to change.
     */
    fun repeatedToolCallsWindowSecondsConfigured(): Int = DEFAULT_REPEAT_WINDOW_SECONDS

    @Transactional
    fun setRepeatedToolCallsWindowSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_REPEAT_WINDOW..MAX_REPEAT_WINDOW) throw RepeatWindowOutOfRangeException(seconds)
        write(SettingNames.REPEATED_TOOL_CALLS_WINDOW, seconds.toString(), by)
    }

    /**
     * How many times a looping turn is told before it is ended. Issue #516.
     *
     * Once is a warning worth giving: a turn has usually done real work before
     * the cycle started, and what is wanted is for the model to finish with
     * what it has - which it can only do if it is asked. How much patience to
     * have after that is a judgement about what a wasted turn costs here, so it
     * is a setting rather than a number in the code.
     */
    fun repeatedToolCallWarnings(): Int {
        val held = settings.findByIdOrNull(SettingNames.REPEATED_TOOL_CALL_WARNINGS)
            ?: return repeatedToolCallWarningsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WARNINGS..MAX_WARNINGS }
            ?: repeatedToolCallWarningsConfigured()
    }

    /** Two: one to ask it to finish, and one more in case the first landed mid-thought. */
    fun repeatedToolCallWarningsConfigured(): Int = DEFAULT_LOOP_WARNINGS

    @Transactional
    fun setRepeatedToolCallWarnings(count: Int, by: String) {
        if (count !in MIN_WARNINGS..MAX_WARNINGS) throw LoopWarningsOutOfRangeException(count)
        write(SettingNames.REPEATED_TOOL_CALL_WARNINGS, count.toString(), by)
    }

    @Transactional
    fun setAgentMaxSubagentsAtOnce(count: Int, by: String) {
        if (count !in MIN_AT_ONCE..MAX_AT_ONCE) throw SubagentsAtOnceOutOfRangeException(count)
        write(SettingNames.AGENT_MAX_SUBAGENTS_AT_ONCE, count.toString(), by)
    }

    /**
     * How many bytes one session's scratchpads may occupy in all. Issue #411.
     *
     * A ceiling in bytes because a scratchpad is a document a model writes at
     * will - an agent told to draft something long could otherwise grow one
     * without bound. The count is the whole of a session's pads, so a session
     * cannot get round it by spreading text across many.
     */
    fun scratchpadBudgetBytes(): Int {
        val held = settings.findByIdOrNull(SettingNames.SCRATCHPAD_BUDGET_BYTES) ?: return DEFAULT_SCRATCHPAD_BYTES
        return held.value.toIntOrNull()?.takeIf { it in MIN_SCRATCHPAD_BYTES..MAX_SCRATCHPAD_BYTES } ?: DEFAULT_SCRATCHPAD_BYTES
    }

    /** What a fresh installation allows before anybody sets it. */
    fun scratchpadBudgetBytesConfigured(): Int = DEFAULT_SCRATCHPAD_BYTES

    @Transactional
    fun setScratchpadBudgetBytes(bytes: Int, by: String) {
        if (bytes !in MIN_SCRATCHPAD_BYTES..MAX_SCRATCHPAD_BYTES) throw ScratchpadBudgetOutOfRangeException(bytes)
        write(SettingNames.SCRATCHPAD_BUDGET_BYTES, bytes.toString(), by)
    }

    /**
     * What the files in one session's scratchpads may come to, in bytes.
     * Issue #491.
     *
     * Apart from the budget above, which is about text an agent writes and is
     * counted in characters it could have spent on the answer. A file is not
     * that: it is a picture somebody asked for, it is base64 in a text column,
     * and it stays as long as the session does whether or not anything reads it
     * again. An agent that drew twenty charts would otherwise leave twenty
     * megabytes behind.
     *
     * Past this, the oldest files are removed until the session is under it -
     * the newest being the one actually in use - and the tool's answer says
     * which went, because an agent that finds out later is an agent that packed
     * an archive around a file that is gone.
     */
    fun scratchpadFileBudgetBytes(): Long {
        val held = settings.findByIdOrNull(SettingNames.SCRATCHPAD_FILE_BUDGET_BYTES)
            ?: return DEFAULT_SCRATCHPAD_FILE_BYTES
        return held.value.toLongOrNull()?.takeIf { it in MIN_FILE_BYTES..MAX_FILE_BYTES }
            ?: DEFAULT_SCRATCHPAD_FILE_BYTES
    }

    /** What a fresh installation allows before anybody sets it: ten megabytes. */
    fun scratchpadFileBudgetBytesConfigured(): Long = DEFAULT_SCRATCHPAD_FILE_BYTES

    @Transactional
    fun setScratchpadFileBudgetBytes(bytes: Long, by: String) {
        if (bytes !in MIN_FILE_BYTES..MAX_FILE_BYTES) throw ScratchpadFileBudgetOutOfRangeException(bytes)
        write(SettingNames.SCRATCHPAD_FILE_BUDGET_BYTES, bytes.toString(), by)
    }

    /**
     * Up to how many findable tools `find_tools` names outright, in its own
     * description and in a miss, so the model asks for one by name instead of
     * guessing words for a search. Above the number the tool says only how
     * many there are; zero never names them. Issue #442.
     *
     * A setting and not a constant, because what is "few enough to list" is
     * a judgement about the models an installation runs and the tools its
     * plugins bring - forty names are nothing to a large model and a wall to a
     * small one - and the first cut of this had the number in the source.
     */
    fun toolsNamedInSearch(): Int {
        val held = settings.findByIdOrNull(SettingNames.TOOLS_NAMED_IN_SEARCH) ?: return toolsNamedInSearchConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_TOOLS_NAMED..MAX_TOOLS_NAMED } ?: toolsNamedInSearchConfigured()
    }

    /** What a fresh installation names - ORKNUX_CHAT_TOOLS_NAMED_IN_SEARCH. */
    fun toolsNamedInSearchConfigured(): Int = chat.toolsNamedInSearch.coerceIn(MIN_TOOLS_NAMED, MAX_TOOLS_NAMED)

    @Transactional
    fun setToolsNamedInSearch(count: Int, by: String) {
        if (count !in MIN_TOOLS_NAMED..MAX_TOOLS_NAMED) throw ToolsNamedOutOfRangeException(count)
        write(SettingNames.TOOLS_NAMED_IN_SEARCH, count.toString(), by)
    }

    /**
     * How many tools an agent can hold before their lines in the briefing are
     * cut, and by how much each further block of that many costs. Issue #481.
     *
     * Every tool an agent holds is named in its system prompt with a phrase
     * saying what it is for, so the model knows what it has rather than
     * guessing words for a search. That list is cheap at twenty tools and is
     * not at three hundred, so it is trimmed: full lines up to the first
     * number, and for each further block of that many, this percentage comes
     * off what is kept. The front of a phrase survives, which is why the editor
     * says the first words matter most.
     *
     * Both are settings and neither is a constant, because what an installation
     * can afford in its system prompt is a fact about its models and its
     * plugins, not about this product.
     */
    /**
     * How long a scratchpad nobody has touched is kept, in days. Issue #492.
     *
     * Zero is never, which is the answer for an installation keeping its pads
     * as part of the record - so this is a keep-for rather than a delete-after,
     * and the sweeper reads it on every pass, so a change this morning is obeyed
     * before the next restart rather than after it.
     *
     * From the last change and not from when the pad was made: a document still
     * being worked on survives, and one nobody has touched since last month is
     * the workings of a session that is over.
     */
    fun scratchpadKeepDays(): Int {
        val held = settings.findByIdOrNull(SettingNames.SCRATCHPAD_KEEP_DAYS) ?: return scratchpadKeepDaysConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_KEEP_DAYS..MAX_KEEP_DAYS } ?: scratchpadKeepDaysConfigured()
    }

    /** What a fresh installation keeps them for: thirty days. */
    fun scratchpadKeepDaysConfigured(): Int = DEFAULT_SCRATCHPAD_KEEP_DAYS

    @Transactional
    fun setScratchpadKeepDays(days: Int, by: String) {
        if (days !in MIN_KEEP_DAYS..MAX_KEEP_DAYS) throw ScratchpadKeepOutOfRangeException(days)
        write(SettingNames.SCRATCHPAD_KEEP_DAYS, days.toString(), by)
    }

    fun toolSummariesFullUpTo(): Int {
        val held = settings.findByIdOrNull(SettingNames.TOOL_SUMMARIES_FULL_UP_TO)
            ?: return toolSummariesFullUpToConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SUMMARIES_FULL..MAX_SUMMARIES_FULL }
            ?: toolSummariesFullUpToConfigured()
    }

    /** What a fresh installation carries - ORKNUX_CHAT_TOOL_SUMMARIES_FULL_UP_TO. */
    fun toolSummariesFullUpToConfigured(): Int =
        chat.toolSummariesFullUpTo.coerceIn(MIN_SUMMARIES_FULL, MAX_SUMMARIES_FULL)

    @Transactional
    fun setToolSummariesFullUpTo(count: Int, by: String) {
        if (count !in MIN_SUMMARIES_FULL..MAX_SUMMARIES_FULL) throw SummariesFullOutOfRangeException(count)
        write(SettingNames.TOOL_SUMMARIES_FULL_UP_TO, count.toString(), by)
    }

    fun toolSummaryTrimPercent(): Int {
        val held = settings.findByIdOrNull(SettingNames.TOOL_SUMMARY_TRIM_PERCENT)
            ?: return toolSummaryTrimPercentConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SUMMARY_TRIM..MAX_SUMMARY_TRIM }
            ?: toolSummaryTrimPercentConfigured()
    }

    /** What a fresh installation carries - ORKNUX_CHAT_TOOL_SUMMARY_TRIM_PERCENT. */
    fun toolSummaryTrimPercentConfigured(): Int =
        chat.toolSummaryTrimPercent.coerceIn(MIN_SUMMARY_TRIM, MAX_SUMMARY_TRIM)

    @Transactional
    fun setToolSummaryTrimPercent(percent: Int, by: String) {
        if (percent !in MIN_SUMMARY_TRIM..MAX_SUMMARY_TRIM) throw SummaryTrimOutOfRangeException(percent)
        write(SettingNames.TOOL_SUMMARY_TRIM_PERCENT, percent.toString(), by)
    }

    /**
     * How long a session counts as active after its last line, in seconds.
     * Issue #448.
     *
     * The recency half of the sessions list's dot: a line written within this
     * long means an agent is still there, even between two lines. The other
     * half - a tool call with no result, a thought with no end - counts only
     * while a run or a task that writes into the session is still going, and
     * needs no number. A minute was in the source (#404), and a minute is right
     * for a chatty agent and wrong for one whose model thinks for three between
     * two lines; which an installation has is a judgement about its models,
     * so it is a knob.
     */
    fun sessionsActiveWindowSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSIONS_ACTIVE_WINDOW_SECONDS)
            ?: return sessionsActiveWindowSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_ACTIVE_WINDOW_SECONDS..MAX_ACTIVE_WINDOW_SECONDS }
            ?: sessionsActiveWindowSecondsConfigured()
    }

    /** What a fresh installation counts - ORKNUX_SESSIONS_ACTIVE_WINDOW_SECONDS. */
    fun sessionsActiveWindowSecondsConfigured(): Int =
        sessions.activeWindowSeconds.coerceIn(MIN_ACTIVE_WINDOW_SECONDS, MAX_ACTIVE_WINDOW_SECONDS)

    @Transactional
    fun setSessionsActiveWindowSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_ACTIVE_WINDOW_SECONDS..MAX_ACTIVE_WINDOW_SECONDS) throw ActiveWindowOutOfRangeException(seconds)
        write(SettingNames.SESSIONS_ACTIVE_WINDOW_SECONDS, seconds.toString(), by)
    }

    /**
     * How long one step of a workspace copy may wait for a row another
     * transaction holds, in seconds. Issue #581.
     *
     * Postgres waits for a lock for ever unless told otherwise, and a copy that
     * did sat on a page that never moved with nothing in the log. Bounded, the
     * wait ends as an error that names the step. A minute by default: no step
     * of a copy takes a lock somebody should be holding for longer, and a
     * busier installation can say so here.
     */
    fun workspaceCopyLockWaitSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.WORKSPACE_COPY_LOCK_WAIT_SECONDS)
            ?: return DEFAULT_COPY_LOCK_WAIT_SECONDS
        return held.value.toIntOrNull()?.takeIf { it in MIN_COPY_LOCK_WAIT_SECONDS..MAX_COPY_LOCK_WAIT_SECONDS }
            ?: DEFAULT_COPY_LOCK_WAIT_SECONDS
    }

    /** What a fresh installation waits: the built-in default. */
    fun workspaceCopyLockWaitSecondsConfigured(): Int = DEFAULT_COPY_LOCK_WAIT_SECONDS

    /**
     * The first wait, in seconds, for a rate limit that arrived inside a
     * streaming answer and named no time; doubled on the next attempt.
     * Issue #608.
     *
     * Azure says "rate limit" inside a 200 and does not always say for how
     * long, so the client picks its own wait. Five seconds was right for the
     * provider it was found on; another clears its window slower, and the
     * first sign of that is an administrator watching steps fail - so it is
     * here, and read by the client at the call.
     */
    fun rateLimitBackoffSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.RATE_LIMIT_BACKOFF_SECONDS)
            ?: return rateLimitBackoffSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_RATE_LIMIT_BACKOFF_SECONDS..MAX_RATE_LIMIT_BACKOFF_SECONDS }
            ?: rateLimitBackoffSecondsConfigured()
    }

    /** What a fresh installation waits: the client's own default. */
    fun rateLimitBackoffSecondsConfigured(): Int =
        io.mszymanski.orknux.connector.model.RateLimitBackoff.DEFAULT.seconds.toInt()

    @Transactional
    fun setRateLimitBackoffSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RATE_LIMIT_BACKOFF_SECONDS..MAX_RATE_LIMIT_BACKOFF_SECONDS) {
            throw RateLimitBackoffOutOfRangeException(seconds)
        }
        write(SettingNames.RATE_LIMIT_BACKOFF_SECONDS, seconds.toString(), by)
    }

    /**
     * How long one `note_to_self` may be, in characters. It was five hundred,
     * fixed: an agent keeping track of a long review wrote seven hundred and was
     * refused twice running, and spent the rounds shortening its own memory.
     */
    fun noteMaxCharacters(): Int {
        val held = settings.findByIdOrNull(SettingNames.NOTE_MAX_CHARACTERS) ?: return noteMaxCharactersConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_NOTE_CHARACTERS..MAX_NOTE_CHARACTERS }
            ?: noteMaxCharactersConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun noteMaxCharactersConfigured(): Int = DEFAULT_NOTE_CHARACTERS

    /**
     * How many notes to self one conversation keeps. It was twenty, fixed: a
     * long review filled them and was told to work with what it had.
     */
    fun noteMaxCount(): Int {
        val held = settings.findByIdOrNull(SettingNames.NOTE_MAX_COUNT) ?: return noteMaxCountConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_NOTE_COUNT..MAX_NOTE_COUNT } ?: noteMaxCountConfigured()
    }

    /** What a fresh installation keeps: the built-in default. */
    fun noteMaxCountConfigured(): Int = DEFAULT_NOTE_COUNT

    @Transactional
    fun setNoteMaxCount(count: Int, by: String) {
        if (count !in MIN_NOTE_COUNT..MAX_NOTE_COUNT) throw NoteCountOutOfRangeException(count)
        write(SettingNames.NOTE_MAX_COUNT, count.toString(), by)
    }

    /**
     * How many reviews rate_session sends from one conversation. A person who
     * changes their mind is a second review; an agent that sends one every
     * turn is a report nobody can read.
     */
    fun reviewsPerSession(): Int {
        val held = settings.findByIdOrNull(SettingNames.REVIEWS_PER_SESSION) ?: return reviewsPerSessionConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_REVIEWS_PER_SESSION..MAX_REVIEWS_PER_SESSION }
            ?: reviewsPerSessionConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun reviewsPerSessionConfigured(): Int = DEFAULT_REVIEWS_PER_SESSION

    @Transactional
    fun setReviewsPerSession(count: Int, by: String) {
        if (count !in MIN_REVIEWS_PER_SESSION..MAX_REVIEWS_PER_SESSION) throw ReviewsPerSessionOutOfRangeException(count)
        write(SettingNames.REVIEWS_PER_SESSION, count.toString(), by)
    }

    /**
     * How big one value in a session's store may be, in MB of JSON. It was 8,
     * fixed: an exported project of 26 MB could not be kept to hand to the tool
     * that uploads it, which is the whole point of the store.
     */
    fun sessionValueMaxMb(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_VALUE_MAX_MB) ?: return sessionValueMaxMbConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SESSION_VALUE_MB..MAX_SESSION_VALUE_MB }
            ?: sessionValueMaxMbConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun sessionValueMaxMbConfigured(): Int = DEFAULT_SESSION_VALUE_MB

    @Transactional
    fun setSessionValueMaxMb(megabytes: Int, by: String) {
        if (megabytes !in MIN_SESSION_VALUE_MB..MAX_SESSION_VALUE_MB) throw SessionValueSizeOutOfRangeException(megabytes)
        write(SettingNames.SESSION_VALUE_MAX_MB, megabytes.toString(), by)
    }

    /**
     * How many times one round is asked again after the provider sent nothing
     * back - a stream that closed before anything came, a dropped connection,
     * or the answer time limit running out on a model still thinking. It was
     * two, fixed, which a busy local model ran through in seconds.
     */
    fun emptyAnswerRetries(): Int {
        val held = settings.findByIdOrNull(SettingNames.EMPTY_ANSWER_RETRIES) ?: return emptyAnswerRetriesConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_EMPTY_RETRIES..MAX_EMPTY_RETRIES } ?: emptyAnswerRetriesConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun emptyAnswerRetriesConfigured(): Int = DEFAULT_EMPTY_RETRIES

    @Transactional
    fun setEmptyAnswerRetries(retries: Int, by: String) {
        if (retries !in MIN_EMPTY_RETRIES..MAX_EMPTY_RETRIES) throw EmptyAnswerRetriesOutOfRangeException(retries)
        write(SettingNames.EMPTY_ANSWER_RETRIES, retries.toString(), by)
    }

    /** How many times one turn puts a reply that could not be used back to the model. Issue #465. */
    fun unusableReplyRetries(): Int {
        val held = settings.findByIdOrNull(SettingNames.UNUSABLE_REPLY_RETRIES) ?: return unusableReplyRetriesConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_UNUSABLE_RETRIES..MAX_UNUSABLE_RETRIES }
            ?: unusableReplyRetriesConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun unusableReplyRetriesConfigured(): Int = DEFAULT_UNUSABLE_RETRIES

    @Transactional
    fun setUnusableReplyRetries(retries: Int, by: String) {
        if (retries !in MIN_UNUSABLE_RETRIES..MAX_UNUSABLE_RETRIES) throw UnusableReplyRetriesOutOfRangeException(retries)
        write(SettingNames.UNUSABLE_REPLY_RETRIES, retries.toString(), by)
    }

    /**
     * How long one call to a model may take, in minutes. It was the OpenAI
     * SDK's ten, never chosen, which cut a thinking model off mid-thought.
     */
    fun modelAnswerLimitMinutes(): Int {
        val held = settings.findByIdOrNull(SettingNames.MODEL_ANSWER_LIMIT_MINUTES) ?: return modelAnswerLimitMinutesConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_MODEL_ANSWER_MINUTES..MAX_MODEL_ANSWER_MINUTES }
            ?: modelAnswerLimitMinutesConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun modelAnswerLimitMinutesConfigured(): Int =
        io.mszymanski.orknux.connector.model.ModelCallLimits.DEFAULT.toMinutes().toInt()

    @Transactional
    fun setModelAnswerLimitMinutes(minutes: Int, by: String) {
        if (minutes !in MIN_MODEL_ANSWER_MINUTES..MAX_MODEL_ANSWER_MINUTES) throw ModelAnswerLimitOutOfRangeException(minutes)
        write(SettingNames.MODEL_ANSWER_LIMIT_MINUTES, minutes.toString(), by)
    }

    /**
     * How often a page watching a model write is told how far it has got, in
     * milliseconds. It was a second, fixed: often enough to read as moving, and
     * rare enough not to redraw a page forty times a second.
     */
    fun writingProgressMillis(): Int {
        val held = settings.findByIdOrNull(SettingNames.WRITING_PROGRESS_MILLIS) ?: return writingProgressMillisConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WRITING_PROGRESS_MILLIS..MAX_WRITING_PROGRESS_MILLIS }
            ?: writingProgressMillisConfigured()
    }

    /** What a fresh installation does: the built-in default. */
    fun writingProgressMillisConfigured(): Int = 1000

    @Transactional
    fun setWritingProgressMillis(millis: Int, by: String) {
        if (millis !in MIN_WRITING_PROGRESS_MILLIS..MAX_WRITING_PROGRESS_MILLIS) throw WritingProgressIntervalOutOfRangeException(millis)
        write(SettingNames.WRITING_PROGRESS_MILLIS, millis.toString(), by)
    }

    /**
     * How long a report that a model is writing is believed without another, in
     * seconds. It was thirty, fixed: past it, a turn that died without settling
     * stops saying it is writing.
     */
    fun writingForgottenSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.WRITING_FORGOTTEN_SECONDS) ?: return writingForgottenSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WRITING_FORGOTTEN_SECONDS..MAX_WRITING_FORGOTTEN_SECONDS }
            ?: writingForgottenSecondsConfigured()
    }

    /** What a fresh installation does: the built-in default. */
    fun writingForgottenSecondsConfigured(): Int = 30

    @Transactional
    fun setWritingForgottenSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_WRITING_FORGOTTEN_SECONDS..MAX_WRITING_FORGOTTEN_SECONDS) throw WritingForgottenOutOfRangeException(seconds)
        write(SettingNames.WRITING_FORGOTTEN_SECONDS, seconds.toString(), by)
    }

    /**
     * How long a server has to have been reading a prompt before anybody is told,
     * in seconds; 0 tells at once. The card flashed up for every read of a
     * second or two, which is most of them once the prompt cache holds.
     */
    fun readingShownAfterSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.READING_SHOWN_AFTER_SECONDS) ?: return readingShownAfterSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_READING_SHOWN_AFTER_SECONDS..MAX_READING_SHOWN_AFTER_SECONDS }
            ?: readingShownAfterSecondsConfigured()
    }

    /** What a fresh installation does: the built-in default. */
    fun readingShownAfterSecondsConfigured(): Int = 5

    @Transactional
    fun setReadingShownAfterSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_READING_SHOWN_AFTER_SECONDS..MAX_READING_SHOWN_AFTER_SECONDS) throw ReadingShownAfterOutOfRangeException(seconds)
        write(SettingNames.READING_SHOWN_AFTER_SECONDS, seconds.toString(), by)
    }

    /**
     * How long a change in the workflow editor may wait before it is saved, in
     * milliseconds - after the first change not yet saved, so a drag or a name
     * being typed is saved as it goes rather than once it stops. The editor has
     * no Save button: what is drawn is saved, so the others looking at it see
     * it. Short enough that they see it soon, long enough that a drag is a few
     * saves rather than one per frame. Issue #645.
     */
    fun workflowAutosaveMillis(): Int {
        val held = settings.findByIdOrNull(SettingNames.WORKFLOW_AUTOSAVE_MILLIS) ?: return workflowAutosaveMillisConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WORKFLOW_AUTOSAVE_MILLIS..MAX_WORKFLOW_AUTOSAVE_MILLIS }
            ?: workflowAutosaveMillisConfigured()
    }

    /** What a fresh installation does: the built-in default. */
    fun workflowAutosaveMillisConfigured(): Int = 300

    @Transactional
    fun setWorkflowAutosaveMillis(millis: Int, by: String) {
        if (millis !in MIN_WORKFLOW_AUTOSAVE_MILLIS..MAX_WORKFLOW_AUTOSAVE_MILLIS) throw WorkflowAutosaveOutOfRangeException(millis)
        write(SettingNames.WORKFLOW_AUTOSAVE_MILLIS, millis.toString(), by)
    }

    /** How many widgets - timers, stopwatches - one chat may hold at once. */
    fun widgetsPerChat(): Int {
        val held = settings.findByIdOrNull(SettingNames.WIDGETS_PER_CHAT) ?: return widgetsPerChatConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WIDGETS_PER_CHAT..MAX_WIDGETS_PER_CHAT } ?: widgetsPerChatConfigured()
    }

    /** What a fresh installation does: the built-in default. */
    fun widgetsPerChatConfigured(): Int = 8

    @Transactional
    fun setWidgetsPerChat(widgets: Int, by: String) {
        if (widgets !in MIN_WIDGETS_PER_CHAT..MAX_WIDGETS_PER_CHAT) throw WidgetsPerChatOutOfRangeException(widgets)
        write(SettingNames.WIDGETS_PER_CHAT, widgets.toString(), by)
    }

    /** The longest a chat's timer widget may run, in seconds. */
    fun widgetTimerMaxSeconds(): Int {
        val held = settings.findByIdOrNull(SettingNames.WIDGET_TIMER_MAX_SECONDS) ?: return widgetTimerMaxSecondsConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_WIDGET_TIMER_SECONDS..MAX_WIDGET_TIMER_SECONDS } ?: widgetTimerMaxSecondsConfigured()
    }

    /** What a fresh installation does: the built-in default, a day. */
    fun widgetTimerMaxSecondsConfigured(): Int = 86400

    @Transactional
    fun setWidgetTimerMaxSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_WIDGET_TIMER_SECONDS..MAX_WIDGET_TIMER_SECONDS) throw WidgetTimerLimitOutOfRangeException(seconds)
        write(SettingNames.WIDGET_TIMER_MAX_SECONDS, seconds.toString(), by)
    }

    /** How many keys one session's store may hold. It was 200, fixed. */
    fun sessionStoreMaxKeys(): Int {
        val held = settings.findByIdOrNull(SettingNames.SESSION_STORE_MAX_KEYS) ?: return sessionStoreMaxKeysConfigured()
        return held.value.toIntOrNull()?.takeIf { it in MIN_SESSION_STORE_KEYS..MAX_SESSION_STORE_KEYS }
            ?: sessionStoreMaxKeysConfigured()
    }

    /** What a fresh installation allows: the built-in default. */
    fun sessionStoreMaxKeysConfigured(): Int = DEFAULT_SESSION_STORE_KEYS

    @Transactional
    fun setSessionStoreMaxKeys(keys: Int, by: String) {
        if (keys !in MIN_SESSION_STORE_KEYS..MAX_SESSION_STORE_KEYS) throw SessionStoreKeysOutOfRangeException(keys)
        write(SettingNames.SESSION_STORE_MAX_KEYS, keys.toString(), by)
    }

    @Transactional
    fun setNoteMaxCharacters(characters: Int, by: String) {
        if (characters !in MIN_NOTE_CHARACTERS..MAX_NOTE_CHARACTERS) throw NoteLengthOutOfRangeException(characters)
        write(SettingNames.NOTE_MAX_CHARACTERS, characters.toString(), by)
    }

    @Transactional
    fun setWorkspaceCopyLockWaitSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_COPY_LOCK_WAIT_SECONDS..MAX_COPY_LOCK_WAIT_SECONDS) {
            throw CopyLockWaitOutOfRangeException(seconds)
        }
        write(SettingNames.WORKSPACE_COPY_LOCK_WAIT_SECONDS, seconds.toString(), by)
    }

    /**
     * What marks a command in a message that starts a run, for the whole
     * installation - `!review`. A workspace may carry its own, which wins.
     * Issue #402.
     */
    fun commandMarker(): String {
        val held = settings.findByIdOrNull(SettingNames.COMMAND_MARKER) ?: return commandMarkerConfigured()
        return held.value.takeIf { io.mszymanski.orknux.server.trigger.Commands.usableMarker(it) } ?: commandMarkerConfigured()
    }

    /** What a fresh installation starts on - ORKNUX_COMMAND_MARKER. */
    fun commandMarkerConfigured(): String =
        chat.commandMarker.takeIf { io.mszymanski.orknux.server.trigger.Commands.usableMarker(it) }
            ?: io.mszymanski.orknux.server.trigger.Commands.DEFAULT_MARKER

    @Transactional
    fun setCommandMarker(marker: String, by: String) {
        val wanted = marker.trim()
        if (!io.mszymanski.orknux.server.trigger.Commands.usableMarker(wanted)) {
            throw io.mszymanski.orknux.server.workspace.CommandMarkerInvalidException(wanted)
        }
        write(SettingNames.COMMAND_MARKER, wanted, by)
    }

    /** Stores one number under its name, made or found, stamped with who. */
    /* ------------------------------------------------- the working calendar */

    /**
     * The timezone a working day is measured in. Issue #512.
     *
     * The machine's own by default, which is right for an installation that
     * serves one place and wrong for one that does not - so it is a setting,
     * and every date tool also takes a timezone per call for the case where
     * one answer will not do.
     */
    fun workingTimezone(): String =
        settings.findByIdOrNull(SettingNames.WORKING_TIMEZONE)?.value?.trim()?.ifEmpty { null }
            ?: workingTimezoneConfigured()

    fun workingTimezoneConfigured(): String = java.time.ZoneId.systemDefault().id

    /** [workingTimezone] as a zone; the machine's own should a stored name no longer resolve. */
    fun workingZone(): java.time.ZoneId =
        runCatching { java.time.ZoneId.of(workingTimezone()) }.getOrDefault(java.time.ZoneId.systemDefault())

    @Transactional
    fun setWorkingTimezone(zone: String, by: String) {
        val wanted = zone.trim()
        require(runCatching { java.time.ZoneId.of(wanted) }.isSuccess) {
            "There is no timezone named \"$wanted\"; give an IANA name like \"Europe/Warsaw\"."
        }
        write(SettingNames.WORKING_TIMEZONE, wanted, by)
    }

    fun workingDayOpens(): String =
        settings.findByIdOrNull(SettingNames.WORKING_DAY_OPENS)?.value?.trim()?.ifEmpty { null }
            ?: DEFAULT_WORKING_DAY_OPENS

    fun workingDayCloses(): String =
        settings.findByIdOrNull(SettingNames.WORKING_DAY_CLOSES)?.value?.trim()?.ifEmpty { null }
            ?: DEFAULT_WORKING_DAY_CLOSES

    @Transactional
    fun setWorkingHours(opens: String, closes: String, by: String) {
        val from = runCatching { java.time.LocalTime.parse(opens.trim()) }.getOrNull()
        val to = runCatching { java.time.LocalTime.parse(closes.trim()) }.getOrNull()
        require(from != null && to != null) { "Give the hours as HH:MM, like 09:00 and 17:00." }
        require(from.isBefore(to)) { "The working day has to open before it closes." }
        write(SettingNames.WORKING_DAY_OPENS, opens.trim(), by)
        write(SettingNames.WORKING_DAY_CLOSES, closes.trim(), by)
    }

    /**
     * The days nobody works, as ISO dates.
     *
     * A list rather than a country: deriving a country's holidays means a
     * library and a yearly argument about which regional variant was meant,
     * and a list is the thing an administrator can be certain of and correct.
     */
    fun workingHolidays(): String =
        settings.findByIdOrNull(SettingNames.WORKING_HOLIDAYS)?.value.orEmpty()

    @Transactional
    fun setWorkingHolidays(dates: String, by: String) {
        val written = dates.split(',', ';', ' ', 10.toChar()).map { it.trim() }.filter { it.isNotEmpty() }
        val wrong = written.firstOrNull { runCatching { java.time.LocalDate.parse(it) }.isFailure }
        require(wrong == null) { "\"$wrong\" is not a date; write them as 2026-12-25, separated by commas." }
        write(SettingNames.WORKING_HOLIDAYS, written.joinToString(","), by)
    }

    /**
     * The hosts `http_get` and its siblings may reach. Issue #509.
     *
     * Empty refuses nothing, which is as wide as the installation's own proxy
     * rules and no wider - and is a choice worth making deliberately rather
     * than discovering. Named, everything else is refused before a request is
     * made, which matters because an agent reads pages for a living and a model
     * talked into fetching some other address by something it read is the shape
     * of the problem.
     *
     * A bare name covers its subdomains: `example.com` reaches
     * `api.example.com`.
     */
    fun httpHosts(): String = settings.findByIdOrNull(SettingNames.HTTP_HOSTS)?.value.orEmpty()

    @Transactional
    fun setHttpHosts(hosts: String, by: String) {
        val written = hosts.split(',', ';', ' ', 10.toChar()).map { it.trim() }.filter { it.isNotEmpty() }
        val wrong = written.firstOrNull { it.contains("/") || it.contains(":") }
        require(wrong == null) { "\"$wrong\" is not a host; write the name alone, like api.example.com." }
        write(SettingNames.HTTP_HOSTS, written.joinToString(","), by)
    }

    /**
     * How many server jars the database keeps for rolling back to. Issue #584.
     *
     * Each is a third of a gigabyte, so this is a judgement about the database's
     * disk as much as about how far back anybody would go; the oldest that is
     * not running is removed once a new one is stored.
     */
    fun releasesKept(): Int = ranged(SettingNames.RELEASES_KEPT, MIN_RELEASES_KEPT..MAX_RELEASES_KEPT, DEFAULT_RELEASES_KEPT)

    fun releasesKeptConfigured(): Int = DEFAULT_RELEASES_KEPT

    @Transactional
    fun setReleasesKept(count: Int, by: String) {
        if (count !in MIN_RELEASES_KEPT..MAX_RELEASES_KEPT) throw ReleasesKeptOutOfRangeException(count)
        write(SettingNames.RELEASES_KEPT, count.toString(), by)
    }

    /**
     * How many starts a newly activated release gets before the launcher gives
     * up on it and goes back to what ran before. Read by the launcher too,
     * straight from this table, which is why its name and range live in
     * `update/ReleaseLauncher.kt`.
     */
    fun releaseBootAttempts(): Int =
        ranged(SettingNames.RELEASE_BOOT_ATTEMPTS, MIN_RELEASE_BOOT_ATTEMPTS..MAX_RELEASE_BOOT_ATTEMPTS, DEFAULT_RELEASE_BOOT_ATTEMPTS)

    fun releaseBootAttemptsConfigured(): Int = DEFAULT_RELEASE_BOOT_ATTEMPTS

    @Transactional
    fun setReleaseBootAttempts(count: Int, by: String) {
        if (count !in MIN_RELEASE_BOOT_ATTEMPTS..MAX_RELEASE_BOOT_ATTEMPTS) throw ReleaseBootAttemptsOutOfRangeException(count)
        write(SettingNames.RELEASE_BOOT_ATTEMPTS, count.toString(), by)
    }

    /**
     * How often every server asks whether the release it runs is still the one
     * chosen, in seconds - which is how the other replicas follow an update one
     * of them was asked for.
     */
    fun releaseFollowSeconds(): Int = ranged(
        SettingNames.RELEASE_FOLLOW_SECONDS,
        MIN_RELEASE_FOLLOW_SECONDS..MAX_RELEASE_FOLLOW_SECONDS,
        DEFAULT_RELEASE_FOLLOW_SECONDS,
    )

    fun releaseFollowSecondsConfigured(): Int = DEFAULT_RELEASE_FOLLOW_SECONDS

    @Transactional
    fun setReleaseFollowSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RELEASE_FOLLOW_SECONDS..MAX_RELEASE_FOLLOW_SECONDS) throw ReleaseFollowOutOfRangeException(seconds)
        write(SettingNames.RELEASE_FOLLOW_SECONDS, seconds.toString(), by)
    }

    /** The largest server jar this installation takes, uploaded or downloaded, in megabytes. */
    fun releaseMaxMb(): Int = ranged(SettingNames.RELEASE_MAX_MB, MIN_RELEASE_MAX_MB..MAX_RELEASE_MAX_MB, DEFAULT_RELEASE_MAX_MB)

    fun releaseMaxMbConfigured(): Int = DEFAULT_RELEASE_MAX_MB

    @Transactional
    fun setReleaseMaxMb(mb: Int, by: String) {
        if (mb !in MIN_RELEASE_MAX_MB..MAX_RELEASE_MAX_MB) throw ReleaseMaxOutOfRangeException(mb)
        write(SettingNames.RELEASE_MAX_MB, mb.toString(), by)
    }

    /**
     * How long a server waits after an update before it restarts, in seconds:
     * long enough for the answer to reach the browser that asked.
     */
    fun releaseRestartDelaySeconds(): Int = ranged(
        SettingNames.RELEASE_RESTART_DELAY_SECONDS,
        MIN_RELEASE_RESTART_DELAY..MAX_RELEASE_RESTART_DELAY,
        DEFAULT_RELEASE_RESTART_DELAY,
    )

    fun releaseRestartDelaySecondsConfigured(): Int = DEFAULT_RELEASE_RESTART_DELAY

    @Transactional
    fun setReleaseRestartDelaySeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RELEASE_RESTART_DELAY..MAX_RELEASE_RESTART_DELAY) {
            throw ReleaseRestartDelayOutOfRangeException(seconds)
        }
        write(SettingNames.RELEASE_RESTART_DELAY_SECONDS, seconds.toString(), by)
    }

    /**
     * The longest one connection for a server jar may go without a byte, in
     * seconds: to connect, to answer, or between two reads. Past it the
     * connection counts as broken and the download resumes on a new one.
     * Issue #589, and since #602 a silence rather than a total: a download now
     * runs in the background and resumes, so a slow link that keeps delivering
     * is not a failure, and a stalled one is noticed without waiting out the
     * whole length of a third of a gigabyte.
     */
    fun releaseDownloadSeconds(): Int = ranged(
        SettingNames.RELEASE_DOWNLOAD_SECONDS,
        MIN_RELEASE_DOWNLOAD_SECONDS..MAX_RELEASE_DOWNLOAD_SECONDS,
        DEFAULT_RELEASE_DOWNLOAD_SECONDS,
    )

    fun releaseDownloadSecondsConfigured(): Int = DEFAULT_RELEASE_DOWNLOAD_SECONDS

    @Transactional
    fun setReleaseDownloadSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RELEASE_DOWNLOAD_SECONDS..MAX_RELEASE_DOWNLOAD_SECONDS) {
            throw ReleaseDownloadOutOfRangeException(seconds)
        }
        write(SettingNames.RELEASE_DOWNLOAD_SECONDS, seconds.toString(), by)
    }

    /**
     * How many times in a row a server jar download may break without bringing
     * a single new byte before it is given up on. #602. Counted in a row, and
     * only for attempts that brought nothing: a link that drops every fifty
     * megabytes still finishes, and one that delivers nothing stops.
     */
    fun releaseDownloadAttempts(): Int = ranged(
        SettingNames.RELEASE_DOWNLOAD_ATTEMPTS,
        MIN_RELEASE_DOWNLOAD_ATTEMPTS..MAX_RELEASE_DOWNLOAD_ATTEMPTS,
        DEFAULT_RELEASE_DOWNLOAD_ATTEMPTS,
    )

    fun releaseDownloadAttemptsConfigured(): Int = DEFAULT_RELEASE_DOWNLOAD_ATTEMPTS

    @Transactional
    fun setReleaseDownloadAttempts(count: Int, by: String) {
        if (count !in MIN_RELEASE_DOWNLOAD_ATTEMPTS..MAX_RELEASE_DOWNLOAD_ATTEMPTS) {
            throw ReleaseDownloadAttemptsOutOfRangeException(count)
        }
        write(SettingNames.RELEASE_DOWNLOAD_ATTEMPTS, count.toString(), by)
    }

    /** The first wait before a broken server jar download is resumed, in seconds; it doubles after each. #602. */
    fun releaseDownloadBackoffSeconds(): Int = ranged(
        SettingNames.RELEASE_DOWNLOAD_BACKOFF_SECONDS,
        MIN_RELEASE_DOWNLOAD_BACKOFF..MAX_RELEASE_DOWNLOAD_BACKOFF,
        DEFAULT_RELEASE_DOWNLOAD_BACKOFF,
    )

    fun releaseDownloadBackoffSecondsConfigured(): Int = DEFAULT_RELEASE_DOWNLOAD_BACKOFF

    @Transactional
    fun setReleaseDownloadBackoffSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RELEASE_DOWNLOAD_BACKOFF..MAX_RELEASE_DOWNLOAD_BACKOFF) {
            throw ReleaseDownloadBackoffOutOfRangeException(seconds)
        }
        write(SettingNames.RELEASE_DOWNLOAD_BACKOFF_SECONDS, seconds.toString(), by)
    }

    /** The longest that doubling wait grows to, in seconds. #602. */
    fun releaseDownloadBackoffMaxSeconds(): Int = ranged(
        SettingNames.RELEASE_DOWNLOAD_BACKOFF_MAX_SECONDS,
        MIN_RELEASE_DOWNLOAD_BACKOFF..MAX_RELEASE_DOWNLOAD_BACKOFF,
        DEFAULT_RELEASE_DOWNLOAD_BACKOFF_MAX,
    )

    fun releaseDownloadBackoffMaxSecondsConfigured(): Int = DEFAULT_RELEASE_DOWNLOAD_BACKOFF_MAX

    @Transactional
    fun setReleaseDownloadBackoffMaxSeconds(seconds: Int, by: String) {
        if (seconds !in MIN_RELEASE_DOWNLOAD_BACKOFF..MAX_RELEASE_DOWNLOAD_BACKOFF) {
            throw ReleaseDownloadBackoffMaxOutOfRangeException(seconds)
        }
        write(SettingNames.RELEASE_DOWNLOAD_BACKOFF_MAX_SECONDS, seconds.toString(), by)
    }

    /** The schema floor this database has recorded; 0 before any release recorded one. */
    fun releaseSchemaFloor(): Int =
        settings.findByIdOrNull(SettingNames.RELEASE_SCHEMA_FLOOR)?.value?.trim()?.toIntOrNull() ?: 0

    /** Raises the floor to [floor], never lowers it. */
    @Transactional
    fun raiseReleaseSchemaFloor(floor: Int) {
        if (floor > releaseSchemaFloor()) write(SettingNames.RELEASE_SCHEMA_FLOOR, floor.toString(), "server")
    }

    private fun ranged(name: String, range: IntRange, default: Int): Int =
        settings.findByIdOrNull(name)?.value?.trim()?.toIntOrNull()?.takeIf { it in range } ?: default

    private fun write(name: String, value: String, by: String) {
        val held = settings.findByIdOrNull(name) ?: InstallationSetting(name = name)
        held.value = value
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /**
     * Whether a conversation may be thrown away.
     *
     * A session is the record of what an agent was asked and what it answered,
     * and on some installations that is the only account of a decision anybody
     * has. Removing one is a person tidying up after a mistyped key or a run
     * they were trying out - which is what it is for - but on an installation
     * that has to be able to say what happened, it is a hole somebody can put in
     * the record with one press and no way back.
     *
     * So an operator can close the door. On by default, because that is how
     * every installation has worked until now and a switch that silently took an
     * ability away on upgrade would be worse than the hole.
     */
    fun sessionsRemovable(): Boolean {
        val held = settings.findByIdOrNull(SettingNames.SESSIONS_REMOVABLE) ?: return true
        return held.value.toBooleanStrictOrNull() ?: true
    }

    @Transactional
    fun setSessionsRemovable(removable: Boolean, by: String) {
        write(SettingNames.SESSIONS_REMOVABLE, removable.toString(), by)
    }

    /**
     * Whether a chat keeps the concealed tools' calls - flagging the
     * conversation - from an administrator as well as from everybody else.
     *
     * A chat is where a person talks to the agent, and an administrator is a
     * person in their own chats too: a flag drawn under an answer reads as the
     * agent reporting on the conversation they are having with it. So on by
     * default, and the calls are read where an administrator goes looking for
     * them - the session page, its CSV and the flags report - which this does
     * not touch. Off puts them back into an administrator's chats; nobody else
     * is ever shown one. See [io.mszymanski.orknux.server.flag.ConcealedTools].
     */
    fun concealedCallsHiddenInChats(): Boolean {
        val held = settings.findByIdOrNull(SettingNames.CONCEALED_CALLS_HIDDEN_IN_CHATS) ?: return true
        return held.value.toBooleanStrictOrNull() ?: true
    }

    @Transactional
    fun setConcealedCallsHiddenInChats(hidden: Boolean, by: String) {
        write(SettingNames.CONCEALED_CALLS_HIDDEN_IN_CHATS, hidden.toString(), by)
    }

    /**
     * Whether agents flag conversations for the administrators at all.
     *
     * On by default, which is how flagging arrived. Off, a new conversation is
     * not offered the two tools or told about them, and a conversation whose
     * tools were fixed while it was on is refused in words when it calls one -
     * see [io.mszymanski.orknux.server.flag.SessionFlagTools.shed]. The flags
     * already raised stay where they are, on the report and the session pages.
     */
    fun sessionFlaggingEnabled(): Boolean {
        val held = settings.findByIdOrNull(SettingNames.SESSION_FLAGGING_ENABLED) ?: return true
        return held.value.toBooleanStrictOrNull() ?: true
    }

    @Transactional
    fun setSessionFlaggingEnabled(enabled: Boolean, by: String) {
        write(SettingNames.SESSION_FLAGGING_ENABLED, enabled.toString(), by)
    }

    /**
     * Whether an agent's Tools list shows flag_session and unflag_session and
     * lets their mark be changed. Off by default: every agent holds them at
     * Always. See [io.mszymanski.orknux.server.flag.SessionFlagToolMarks],
     * which is what to call to change it - switching it off puts the marks back.
     */
    fun sessionFlagToolsAdjustable(): Boolean {
        val held = settings.findByIdOrNull(SettingNames.SESSION_FLAG_TOOLS_ADJUSTABLE) ?: return false
        return held.value.toBooleanStrictOrNull() ?: false
    }

    @Transactional
    fun setSessionFlagToolsAdjustable(adjustable: Boolean, by: String) {
        write(SettingNames.SESSION_FLAG_TOOLS_ADJUSTABLE, adjustable.toString(), by)
    }

    fun pluginMaxSourceBytes(): Long = pluginMaxSourceKb() * 1024L

    @Transactional
    fun setPluginMaxSourceKb(kb: Int, by: String) {
        if (kb !in MIN_PLUGIN_SOURCE_KB..MAX_PLUGIN_SOURCE_KB) throw PluginSourceLimitOutOfRangeException(kb)
        val held = settings.findByIdOrNull(SettingNames.PLUGIN_MAX_SOURCE_KB)
            ?: InstallationSetting(name = SettingNames.PLUGIN_MAX_SOURCE_KB)
        held.value = kb.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setExecutionRetentionDays(days: Int, by: String) {
        if (days !in MIN_RETENTION_DAYS..MAX_RETENTION_DAYS) throw RetentionOutOfRangeException(days)
        val held = settings.findByIdOrNull(SettingNames.EXECUTION_RETENTION_DAYS)
            ?: InstallationSetting(name = SettingNames.EXECUTION_RETENTION_DAYS)
        held.value = days.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    @Transactional
    fun setRevisionRetentionDays(days: Int, by: String) {
        if (days !in MIN_RETENTION_DAYS..MAX_RETENTION_DAYS) throw RetentionOutOfRangeException(days)
        val held = settings.findByIdOrNull(SettingNames.REVISION_RETENTION_DAYS)
            ?: InstallationSetting(name = SettingNames.REVISION_RETENTION_DAYS)
        held.value = days.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    /**
     * How many minutes a task may sit at QUEUED before something hands it over
     * again.
     *
     * The same bargain the retention has: the file is where a fresh
     * installation starts, and what an administrator stored is the answer from
     * then on. A stored value that is not a number, or is outside what the
     * screen would offer, reads as the configured one - so a row edited by hand
     * cannot switch the net off by being nonsense.
     *
     * Read on every pass, on both engines. It is honoured wherever it is
     * stored, including on an installation that has since moved to Temporal and
     * no longer draws the field; the sweep needs an interval either way, and a
     * number somebody chose is a better one than a number nobody did.
     */
    fun taskSweepMinutes(): Int {
        val held = settings.findByIdOrNull(SettingNames.TASK_SWEEP_MINUTES) ?: return tasks.minutes
        return held.value.toIntOrNull()?.takeIf { it in MIN_SWEEP_MINUTES..MAX_SWEEP_MINUTES } ?: tasks.minutes
    }

    /** What a fresh installation would wait - ORKNUX_TASK_SWEEP_MINUTES. */
    fun taskSweepMinutesConfigured(): Int = tasks.minutes

    /**
     * Whether the screen may offer the field at all.
     *
     * Which engine is carrying tasks, asked of the one thing that decides it.
     * `orknux.temporal.enabled` is what the `@ConditionalOnProperty` on
     * `InlineTaskEngine` and `TemporalTaskEngine` is keyed on, so reading it
     * here is reading the same fact the container read - not a second mechanism
     * that could come to disagree with the first.
     *
     * Off on Temporal because the interval is not an administrator's decision
     * there: what a Temporal installation is deciding about a stuck task is a
     * Temporal question, and the sweep still runs with whatever the file says.
     * The field would be a control whose effect nobody could see the shape of.
     */
    fun taskSweepConfigurable(): Boolean = !temporalEnabled

    /**
     * Both refusals are here rather than at the door.
     *
     * The chat and the attachment switches gate themselves in the resolver, and
     * this one does not, because what it is gating on is not a policy the
     * resolver could restate: `taskSweepConfigurable` is two lines up, and a
     * copy of it in the controller would be a second place to remember when the
     * engines change. What the screen will not offer, this will not hold.
     */
    @Transactional
    fun setTaskSweepMinutes(minutes: Int, by: String) {
        if (!taskSweepConfigurable()) throw TaskSweepNotConfigurableException()
        if (minutes !in MIN_SWEEP_MINUTES..MAX_SWEEP_MINUTES) throw TaskSweepIntervalOutOfRangeException(minutes)
        val held = settings.findByIdOrNull(SettingNames.TASK_SWEEP_MINUTES)
            ?: InstallationSetting(name = SettingNames.TASK_SWEEP_MINUTES)
        held.value = minutes.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }

    private fun hold(name: String, enabled: Boolean, by: String) {
        val held = settings.findByIdOrNull(name) ?: InstallationSetting(name = name)
        held.value = enabled.toString()
        held.lastModifiedAt = OffsetDateTime.now()
        held.lastModifiedBy = by
        settings.save(held)
    }
}

/**
 * A day and ten years.
 *
 * The floor is a day rather than nothing, because "keep no history" is the
 * feature turned off and a number is the wrong way to say that. The ceiling is
 * there so a typed zero too many cannot quietly mean forever - the rows are
 * whole copies of source and prompts, and forever is the state this setting
 * exists to prevent.
 */
const val MIN_RETENTION_DAYS = 1
const val MAX_RETENTION_DAYS = 3650

/**
 * A minute and a day.
 *
 * The floor is a minute rather than nothing, because "sweep continuously" is
 * not a thing anybody wants: a task leaves QUEUED in the time it takes to read
 * its row, so a number below a minute buys no recovery and costs a query. The
 * ceiling is a day, which is already longer than anybody should wait to find
 * out a task never started - past that the net is not a net.
 *
 * Neither end is what makes the sweep safe. Handing the same task over twice is
 * refused by the engine, not by the interval; these bound how long a stranded
 * task is left, and nothing else.
 */
const val MIN_SWEEP_MINUTES = 1
const val MAX_SWEEP_MINUTES = 1440

/**
 * 64 KB and 20 MB, around a 5 MB default.
 *
 * The floor keeps a typo from making plugins unloadable; the ceiling keeps a
 * typed zero too many from letting a bundle fill the table - a plugin's source
 * is read whole on every call, so this number is also a statement about memory.
 */
/**
 * Two rounds and ten thousand, around whatever the file says.
 *
 * The floor is two because one round is an agent that cannot use the tools it
 * was given - it would call them and never get to speak about what came back.
 * The ceiling was a hundred, on the reasoning that an agent still going after a
 * hundred paid calls is looping. Agents doing real work through many small
 * tools - a review across a large pull request, a migration file by file - ran
 * into it while making progress, so it is ten thousand: a bound on a typo, not
 * a judgement on how long work may take. The number the installation actually
 * uses is the administrator's, a hundred until somebody changes it.
 */
const val MIN_CHAT_ROUNDS = 2

/** The most exchanges between namings: past it a chat is, for all purposes, named once. */
const val MAX_CHAT_RETITLE = 1000

/** The shortest and longest a chat's naming may wait on the companion model, in seconds. */
const val MIN_CHAT_TITLE_SECONDS = 1
const val MAX_CHAT_TITLE_SECONDS = 600

class ChatTitleSecondsOutOfRangeException(val seconds: Int) : RuntimeException(
    "A chat's title cannot wait $seconds seconds for the companion model. Choose between $MIN_CHAT_TITLE_SECONDS and $MAX_CHAT_TITLE_SECONDS.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

/*
 * What sentence completion's four numbers may be. Issue #649. Wide enough for a
 * slow local model and a person who types in bursts; narrow enough that a typo
 * cannot make every pause in somebody's typing a minute-long, thousand-token
 * call.
 */
val COMPLETION_CONTEXT_TURNS = 0..50
val COMPLETION_MAX_TOKENS = 1..500
val COMPLETION_TIMEOUT_MILLIS = 200..60_000
val COMPLETION_PAUSE_MILLIS = 100..10_000

/*
 * What suggested replies' two numbers of their own may be; their time limit is
 * a completion's range. Six is as many chips as fit under an answer on one or
 * two lines, and a thousand tokens is six long replies with room to spare.
 */
val REPLY_SUGGESTIONS = 0..6
val REPLY_SUGGESTIONS_MAX_TOKENS = 1..1000

class ReplySuggestionsOutOfRangeException(val count: Int) : RuntimeException(
    "A chat cannot suggest $count replies. Choose between ${REPLY_SUGGESTIONS.first} and ${REPLY_SUGGESTIONS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("count" to count)
}

class ReplySuggestionsMaxTokensOutOfRangeException(val tokens: Int) : RuntimeException(
    "Suggested replies cannot be $tokens tokens long. Choose between ${REPLY_SUGGESTIONS_MAX_TOKENS.first} and ${REPLY_SUGGESTIONS_MAX_TOKENS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("tokens" to tokens)
}

class CompletionContextTurnsOutOfRangeException(val turns: Int) : RuntimeException(
    "A completion cannot be shown $turns messages. Choose between ${COMPLETION_CONTEXT_TURNS.first} and ${COMPLETION_CONTEXT_TURNS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("turns" to turns)
}

class CompletionMaxTokensOutOfRangeException(val tokens: Int) : RuntimeException(
    "A completion cannot be $tokens tokens long. Choose between ${COMPLETION_MAX_TOKENS.first} and ${COMPLETION_MAX_TOKENS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("tokens" to tokens)
}

class CompletionTimeoutOutOfRangeException(val millis: Int) : RuntimeException(
    "A completion cannot be given $millis milliseconds. Choose between ${COMPLETION_TIMEOUT_MILLIS.first} and ${COMPLETION_TIMEOUT_MILLIS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("millis" to millis)
}

class CompletionPauseOutOfRangeException(val millis: Int) : RuntimeException(
    "The chat cannot wait $millis milliseconds before asking for a completion. Choose between ${COMPLETION_PAUSE_MILLIS.first} and ${COMPLETION_PAUSE_MILLIS.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("millis" to millis)
}

/*
 * What the video limit may be, in megabytes. One at the bottom because nought
 * would be a way of turning video off that the model's own switch already is;
 * a gigabyte at the top because past that the base64 of one video is a request
 * no server in front of a model is configured to read.
 */
val VIDEO_MAX_MB = 1..1024

/*
 * What the upload limit may be, in megabytes. One at the bottom because nought
 * is what turning attachments off already says; nothing at the top - how large
 * a file this installation takes is the administrator's to decide, and
 * Spring's multipart caps are unlimited by default (application.yml) so they
 * never refuse first, by a reset connection instead of a sentence.
 */
val UPLOAD_MAX_MB = 1..Int.MAX_VALUE

private const val MEGABYTE = 1024L * 1024L

class UploadMaxOutOfRangeException(val megabytes: Int) : RuntimeException(
    "Uploads cannot be limited to $megabytes MB. Choose ${UPLOAD_MAX_MB.first} MB or more.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("megabytes" to megabytes)
}

class VideoMaxOutOfRangeException(val megabytes: Int) : RuntimeException(
    "A video sent to a model cannot be limited to $megabytes MB. Choose between ${VIDEO_MAX_MB.first} and ${VIDEO_MAX_MB.last}.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("megabytes" to megabytes)
}

class ChatRetitleOutOfRangeException(val exchanges: Int) : RuntimeException(
    "A chat cannot be named again every $exchanges exchanges. Choose between 0, which never does, and $MAX_CHAT_RETITLE.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("exchanges" to exchanges)
}
const val MAX_CHAT_ROUNDS = 10000

/** How deep an object may nest: one is a flat shape, and a hundred is past anything a model or a person reads. */
const val MIN_OBJECT_DEPTH = 1
const val MAX_OBJECT_DEPTH = 100

const val MIN_IMAGE_PROMPT = 100
const val MAX_IMAGE_PROMPT = 32_000

const val MIN_IMAGE_DRAWS = 1
const val MAX_IMAGE_DRAWS = 16

class ImageDrawsOutOfRangeException(val draws: Int) : RuntimeException(
    "$draws pictures cannot be drawn at once. Choose between $MIN_IMAGE_DRAWS and $MAX_IMAGE_DRAWS.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("draws" to draws)
}

/**
 * Below it a WebUI's redraw changes nothing anybody can see; above it, it draws
 * another picture rather than blending the one there.
 */
const val MIN_HARMONIZE_STRENGTH = 0.05
const val MAX_HARMONIZE_STRENGTH = 0.9

class ImageHarmonizeStrengthOutOfRangeException(val strength: Double) : RuntimeException(
    "A picture cannot be harmonized at strength $strength. Choose between $MIN_HARMONIZE_STRENGTH and $MAX_HARMONIZE_STRENGTH.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("strength" to strength)
}

/**
 * Below it there is too little of a picture for a checkpoint to redraw; above
 * it no Stable Diffusion checkpoint draws in any time somebody would wait.
 */
const val MIN_HARMONIZE_SIZE = 256
const val MAX_HARMONIZE_SIZE = 4096

class ImageHarmonizeSizeOutOfRangeException(val pixels: Int) : RuntimeException(
    "A picture cannot be harmonized at $pixels pixels. Choose between $MIN_HARMONIZE_SIZE and $MAX_HARMONIZE_SIZE.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("pixels" to pixels)
}

class ImagePromptOutOfRangeException(val characters: Int) : RuntimeException(
    "A picture's description cannot be limited to $characters characters. Choose between $MIN_IMAGE_PROMPT and $MAX_IMAGE_PROMPT.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("characters" to characters)
}

class ObjectDepthOutOfRangeException(val depth: Int) : RuntimeException(
    "An object may not be $depth levels deep. Choose between $MIN_OBJECT_DEPTH and $MAX_OBJECT_DEPTH.",
), io.mszymanski.orknux.server.graphql.Refusal {
    override val arguments get() = mapOf("depth" to depth)
}

class ChatRoundsOutOfRangeException(val rounds: Int) : RuntimeException(
    "$rounds is not a number of tool rounds an agent can be given. " +
        "Choose between $MIN_CHAT_ROUNDS and $MAX_CHAT_ROUNDS.",
), Refusal {

    override val arguments get() = mapOf("rounds" to rounds)
}

/**
 * A second and a day, for one of an agent's waits.
 *
 * The floor is a second because a wake-up shorter than that is not a wait, it
 * is the same round with a round trip in the middle. The ceiling is a day
 * because a run held open longer than that is not waiting on anything it can
 * still do something about - the thing to do then is finish and let a trigger
 * start it again.
 */
const val MIN_SLEEP_SECONDS = 1
const val MAX_SLEEP_SECONDS = 24 * 60 * 60

/** None and a hundred, for how many of those waits one step may take in a row. */
const val MIN_SLEEP_TIMES = 0
const val MAX_SLEEP_TIMES = 100

class SleepSecondsOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a length of time an agent can be allowed to wait for. " +
        "Choose between $MIN_SLEEP_SECONDS and $MAX_SLEEP_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

class SleepTimesOutOfRangeException(val times: Int) : RuntimeException(
    "$times is not a number of times an agent can be allowed to wait in a row. " +
        "Choose between $MIN_SLEEP_TIMES and $MAX_SLEEP_TIMES.",
), Refusal {

    override val arguments get() = mapOf("times" to times)
}

/**
 * None and a hundred, for how many other agents one agent may ask in a
 * conversation. A hundred is a bill rather than a brief; the ceiling exists to
 * catch a digit too many.
 */
/**
 * Two and fifty, for identical calls in a row. Issue #516.
 *
 * The floor is two because one is not a repetition; zero would be a guard that
 * refuses the first call any model ever makes. The ceiling is fifty because
 * past that the rounds budget has gone anyway and this has stopped being a
 * guard.
 */
const val MIN_REPEATS = 2
const val MAX_REPEATS = 50
const val DEFAULT_REPEATED_TOOL_CALLS = 10

/**
 * A second and a day, for how close identical calls must be to be a loop.
 *
 * The floor is one second because below that the guard would only catch a
 * model calling twice in the same instant, which is not the shape of the
 * problem. The ceiling is a day because past that every repetition in a long
 * conversation counts, which is the guard with no window at all.
 */
const val MIN_REPEAT_WINDOW = 1
const val MAX_REPEAT_WINDOW = 86_400
const val DEFAULT_REPEAT_WINDOW_SECONDS = 10

/**
 * One and ten, for how often a looping turn is told before it ends.
 *
 * The floor is one because zero would end a turn without ever asking it to
 * finish, which throws away whatever it had already done. The ceiling is ten
 * because past that the rounds budget has gone anyway.
 */
const val MIN_WARNINGS = 1
const val MAX_WARNINGS = 10
const val DEFAULT_LOOP_WARNINGS = 2

/**
 * A thousand tokens and a million, for when a session is compacted.
 *
 * The floor is a thousand because below that a summary is longer than what it
 * replaces. The ceiling is a million because past that no window this talks to
 * would have accepted the request anyway. Zero is outside both and means off.
 */
const val MIN_COMPACT_AFTER = 1_000
const val MAX_COMPACT_AFTER = 1_000_000
const val DEFAULT_COMPACT_AFTER_TOKENS = 40_000

/** Issue #523. */
class CompactAfterOutOfRangeException(val tokens: Int) : RuntimeException(
    "$tokens is not a length to compact a session at. " +
        "Choose 0 for never, or between $MIN_COMPACT_AFTER and $MAX_COMPACT_AFTER.",
), Refusal {

    override val arguments get() = mapOf("tokens" to tokens)
}

/**
 * One to four, for how large a picture is drawn. One is the document's own
 * size; past four a diagram is a megabyte of picture for no gain anybody sees.
 */
const val MIN_DRAWING_SCALE = 1
const val MAX_DRAWING_SCALE = 4
const val DEFAULT_DRAWING_SCALE = 2

/** Issue #529. */
class DrawingScaleOutOfRangeException(val times: Int) : RuntimeException(
    "$times is not a scale to draw at. Choose between $MIN_DRAWING_SCALE and $MAX_DRAWING_SCALE.",
), Refusal {

    override val arguments get() = mapOf("times" to times)
}

/**
 * What a turn's compaction may be set to. Issue #522.
 *
 * Two turns at the floor because one is a call with no answer under it. A
 * hundred at the ceiling because past that the compaction is not compacting.
 * The summary runs from a short paragraph to a long page; the attempts from one
 * to ten, because a turn still too long after ten is not long, it is broken.
 */
const val MIN_KEEP_TURNS = 2
const val MAX_KEEP_TURNS = 100
const val DEFAULT_COMPACTION_KEEP_TURNS = 6

const val MIN_SUMMARY_TOKENS = 100
const val MAX_SUMMARY_TOKENS = 8_000
const val DEFAULT_COMPACTION_SUMMARY_TOKENS = 5_000

const val MIN_COMPACTIONS = 1
const val MAX_COMPACTIONS = 10
const val DEFAULT_COMPACTION_ATTEMPTS = 2

/** Issue #522. */
class CompactionKeepOutOfRangeException(val turns: Int) : RuntimeException(
    "$turns is not a number of steps to keep. Choose between $MIN_KEEP_TURNS and $MAX_KEEP_TURNS.",
), Refusal {

    override val arguments get() = mapOf("turns" to turns)
}

/** Issue #522. */
class CompactionSummaryOutOfRangeException(val tokens: Int) : RuntimeException(
    "$tokens is not a length for a summary. Choose between $MIN_SUMMARY_TOKENS and $MAX_SUMMARY_TOKENS.",
), Refusal {

    override val arguments get() = mapOf("tokens" to tokens)
}

/** Issue #522. */
class CompactionAttemptsOutOfRangeException(val times: Int) : RuntimeException(
    "$times is not a number of compactions to allow. Choose between $MIN_COMPACTIONS and $MAX_COMPACTIONS.",
), Refusal {

    override val arguments get() = mapOf("times" to times)
}

/**
 * A hundred characters and a hundred thousand, for what one stored value may
 * come to.
 *
 * The floor is a hundred because below that the marker saying a value was cut
 * is a good share of what is left. The ceiling is a hundred thousand because
 * past that the transcript is storing payloads again, which is the thing this
 * exists to stop.
 */
const val MIN_STORED_VALUE = 100
const val MAX_STORED_VALUE = 100_000
const val DEFAULT_LONGEST_STORED_VALUE = 1_000

/**
 * One and five hundred, for how many tool calls one message may ask for.
 *
 * The floor is one because zero would be a model with no tools. The ceiling is
 * five hundred because past that the cap is not bounding a batch, it is only
 * describing how far a broken decode got.
 */
const val MIN_CALLS_AT_ONCE = 1
const val MAX_CALLS_AT_ONCE = 500
const val DEFAULT_TOOL_CALLS_AT_ONCE = 50

/** At least one at a time, or asking would do nothing at all. */
const val MIN_AT_ONCE = 1

/** Past this it is not fan-out, it is a denial of service on somebody's model quota. */
const val MAX_AT_ONCE = 20

const val DEFAULT_SUBAGENTS_AT_ONCE = 3

/** One is a run that walks its paths one after the other, as every run did before #285. */
const val MIN_STEPS_AT_ONCE = 1

/** Past this a single run is a burst on somebody's model quota rather than a workflow. */
const val MAX_STEPS_AT_ONCE = 32

const val DEFAULT_STEPS_AT_ONCE = 4

/** Below this a waiting Workflow node is a poll on the database rather than a backstop. */
const val MIN_CALL_CHECK_SECONDS = 5

/** An hour; a wake that never came should not cost more than that. */
const val MAX_CALL_CHECK_SECONDS = 3600

const val DEFAULT_CALL_CHECK_SECONDS = 60

/** Zero is no heartbeat: a dead worker is noticed only when the step's timeout runs out. Issue #601. */
const val MIN_STEP_HEARTBEAT_SECONDS = 0L

/** Ten minutes; a dead worker is better noticed by the heartbeat than by the step timeout. */
const val MAX_STEP_HEARTBEAT_SECONDS = 600L

/** About how long a restarted server takes to come back. */
const val DEFAULT_STEP_HEARTBEAT_SECONDS = 30L

/** Below a minute, a model's first answer on a slow server is already past it. */
const val MIN_STEP_TIMEOUT_SECONDS = 60L

/** A day: a step longer than that is a parked wait, which is a timer and not an attempt. */
const val MAX_STEP_TIMEOUT_SECONDS = 86_400L

/** An agent step is a whole turn, and turns of five or ten minutes are ordinary. */
const val DEFAULT_STEP_TIMEOUT_SECONDS = 1800L

/** Below this a renewal is a write every couple of seconds and a long GC pause is a lost lease. Issue #597. */
const val MIN_CLUSTER_LEASE_SECONDS = 5L

/** Ten minutes; past that a dead replica's sweeps and sockets are gone for longer than anybody would wait. */
const val MAX_CLUSTER_LEASE_SECONDS = 600L

/** Thirty: a dead replica's work moves within half a minute, and a renewal every ten seconds is nothing. */
const val DEFAULT_CLUSTER_LEASE_SECONDS = 30L

/** One is the go that died: an agent step a restart cut short is then failed, as any other step is. */
const val MIN_RESTART_ATTEMPTS = 1

const val MAX_RESTART_ATTEMPTS = 10

/** Temporal's own number of attempts at a step, so the two engines carry a dying step equally far. */
const val DEFAULT_RESTART_ATTEMPTS = 3

const val MIN_SUBAGENTS = 0
const val MAX_SUBAGENTS = 100

class SubagentsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of agents an agent can be allowed to ask. " +
        "Choose between $MIN_SUBAGENTS and $MAX_SUBAGENTS.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/** Issue #516. */
class RepeatedToolCallsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of identical calls to allow in a row. " +
        "Choose between $MIN_REPEATS and $MAX_REPEATS.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/** Issue #519. */
class StoredValueOutOfRangeException(val characters: Int) : RuntimeException(
    "$characters is not a length to keep a stored value at. " +
        "Choose between $MIN_STORED_VALUE and $MAX_STORED_VALUE.",
), Refusal {

    override val arguments get() = mapOf("characters" to characters)
}

/** Issue #518. */
class ToolCallsAtOnceOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of tool calls to allow in one message. " +
        "Choose between $MIN_CALLS_AT_ONCE and $MAX_CALLS_AT_ONCE.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/** Issue #516. */
class LoopWarningsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of warnings to give a repeating turn. " +
        "Choose between $MIN_WARNINGS and $MAX_WARNINGS.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/** Issue #516. */
class RepeatWindowOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a window for counting identical calls. " +
        "Choose between $MIN_REPEAT_WINDOW and $MAX_REPEAT_WINDOW seconds.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

/** Issue #601. */
class StepHeartbeatOutOfRangeException(val seconds: Long) : RuntimeException(
    "$seconds is not a step heartbeat. " +
        "Choose between $MIN_STEP_HEARTBEAT_SECONDS and $MAX_STEP_HEARTBEAT_SECONDS seconds; 0 turns it off.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

class StepTimeoutOutOfRangeException(val seconds: Long) : RuntimeException(
    "$seconds is not a step timeout. Choose between $MIN_STEP_TIMEOUT_SECONDS and $MAX_STEP_TIMEOUT_SECONDS seconds.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

/** Issue #597. */
class ClusterLeaseOutOfRangeException(val seconds: Long) : RuntimeException(
    "$seconds is not a cluster lease. " +
        "Choose between $MIN_CLUSTER_LEASE_SECONDS and $MAX_CLUSTER_LEASE_SECONDS seconds.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

/** Issue #601. */
class RestartAttemptsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of goes an agent step gets after a restart. " +
        "Choose between $MIN_RESTART_ATTEMPTS and $MAX_RESTART_ATTEMPTS.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

class CallCheckSecondsOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a Workflow node can wait between looks at the run it called. " +
        "Choose between $MIN_CALL_CHECK_SECONDS and $MAX_CALL_CHECK_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

/** Issue #285. */
class StepsAtOnceOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of workflow steps that can run at once. " +
        "Choose between $MIN_STEPS_AT_ONCE and $MAX_STEPS_AT_ONCE.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/** Issue #461. */
class SubagentsAtOnceOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of agents that can be working at once. " +
        "Choose between $MIN_AT_ONCE and $MAX_AT_ONCE.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/**
 * A kilobyte and sixty-four megabytes, for how much one session's scratchpads
 * may hold in all. The floor is a kilobyte because a budget of nothing is a
 * feature switched off; the ceiling catches a value that would let one session
 * fill a disk. A megabyte is the default - room for a long document, not for a
 * library. Issue #411.
 */
/**
 * A megabyte and half a gigabyte, for what one session's files may come to, and
 * ten megabytes to start. Issue #491.
 *
 * The floor is a megabyte because a budget under one picture is a budget that
 * removes what it just wrote; the ceiling is where a session's pads stop being
 * working files and start being somebody's disk.
 */
/**
 * Never, and five years, for how long a scratchpad nobody touches is kept, with
 * thirty days to start. Issue #492.
 *
 * Zero is never on purpose rather than by accident: an installation that keeps
 * its pads as part of the record needs a way to say so, and a switch beside a
 * number would be two controls for one decision.
 */
const val DEFAULT_SCRATCHPAD_KEEP_DAYS = 30

/** Nine to five, which is what "working hours" means where nobody has said otherwise. */
const val DEFAULT_WORKING_DAY_OPENS = "09:00"
const val DEFAULT_WORKING_DAY_CLOSES = "17:00"
const val MIN_KEEP_DAYS = 0
const val MAX_KEEP_DAYS = 1825

class ScratchpadKeepOutOfRangeException(val days: Int) : RuntimeException(
    "$days is not a number of days a scratchpad can be kept for. " +
        "Choose between $MIN_KEEP_DAYS and $MAX_KEEP_DAYS, where 0 keeps them for ever.",
), Refusal {

    override val arguments get() = mapOf("days" to days)
}

const val DEFAULT_SCRATCHPAD_FILE_BYTES = 10L * 1024 * 1024
const val MIN_FILE_BYTES = 1L * 1024 * 1024
const val MAX_FILE_BYTES = 512L * 1024 * 1024

class ScratchpadFileBudgetOutOfRangeException(val bytes: Long) : RuntimeException(
    "$bytes is not a size a session's files can be held to. " +
        "Choose between ${MIN_FILE_BYTES / (1024 * 1024)} and ${MAX_FILE_BYTES / (1024 * 1024)} megabytes.",
), Refusal {

    override val arguments get() = mapOf("bytes" to bytes)
}

const val MIN_SCRATCHPAD_BYTES = 1024
const val MAX_SCRATCHPAD_BYTES = 64 * 1024 * 1024
const val DEFAULT_SCRATCHPAD_BYTES = 10 * 1024 * 1024

class ScratchpadBudgetOutOfRangeException(val bytes: Int) : RuntimeException(
    "$bytes is not a size a session's scratchpads can be held to. " +
        "Choose between $MIN_SCRATCHPAD_BYTES and $MAX_SCRATCHPAD_BYTES bytes.",
), Refusal {

    override val arguments get() = mapOf("bytes" to bytes)
}

/**
 * None and five hundred, for how many findable tools `find_tools` names outright.
 * Zero is the listing switched off; five hundred names is already a page of
 * text, past which the tool would be the cost it exists to avoid. Issue #442.
 */
const val MIN_TOOLS_NAMED = 0
const val MAX_TOOLS_NAMED = 500

class ToolsNamedOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of tools tool_find can be told to name. " +
        "Choose between $MIN_TOOLS_NAMED and $MAX_TOOLS_NAMED.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

/**
 * Ten and a thousand, for how many tools fit before their lines are cut, and
 * none and half, for how much each further block costs. Issue #481.
 *
 * The floor on the block is ten because a briefing that trims at five tools is
 * one that never lists anything in full; the ceiling is a thousand because past
 * that the list is the cost it exists to avoid. Zero percent is the trimming
 * switched off, which an installation with a large model may well want, and
 * fifty is as much as can come off before the phrase stops being a phrase.
 */
const val MIN_SUMMARIES_FULL = 10
const val MAX_SUMMARIES_FULL = 1000
const val MIN_SUMMARY_TRIM = 0
const val MAX_SUMMARY_TRIM = 50

class SummariesFullOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of tools whose lines can be kept in full. " +
        "Choose between $MIN_SUMMARIES_FULL and $MAX_SUMMARIES_FULL.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

class SummaryTrimOutOfRangeException(val percent: Int) : RuntimeException(
    "$percent is not a percentage a tool's line can be trimmed by. " +
        "Choose between $MIN_SUMMARY_TRIM and $MAX_SUMMARY_TRIM.",
), Refusal {

    override val arguments get() = mapOf("percent" to percent)
}

/**
 * A second and an hour, for how long a session counts as active after its
 * last line. The floor is a second because a window of nothing is the recency
 * half of the rule switched off, and the switch for that would be a different
 * setting; the ceiling is an hour because a session nobody has written into
 * for longer is not one anybody is at work in, whatever its model is doing.
 * Issue #448.
 */
const val MIN_ACTIVE_WINDOW_SECONDS = 1
const val MAX_ACTIVE_WINDOW_SECONDS = 3600

class ActiveWindowOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a session can be counted active for. " +
        "Choose between $MIN_ACTIVE_WINDOW_SECONDS and $MAX_ACTIVE_WINDOW_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

/**
 * A second and an hour, for how long a step of a workspace copy may wait for a
 * lock. The floor is a second because no wait at all would fail a copy on the
 * ordinary traffic of a working installation; the ceiling is an hour because a
 * lock held longer than that is not traffic, and the point is to hear of it.
 * Issue #581.
 */
const val MIN_COPY_LOCK_WAIT_SECONDS = 1
const val MAX_COPY_LOCK_WAIT_SECONDS = 3600
const val DEFAULT_COPY_LOCK_WAIT_SECONDS = 60

/**
 * A second and a minute, for the first wait on a rate limit that named none.
 * The floor is a second because asking again at once only spends another
 * refusal; the ceiling is a minute because it doubles, and the client gives up
 * on any wait past two minutes and hands the call to the node's own retry
 * policy anyway. Issue #608.
 */
/**
 * A note between a hundred characters and ten thousand, a thousand until somebody
 * says otherwise. Every note is read back whole on every later turn, twenty of
 * them at most, so the ceiling is what twenty of them cost a prompt.
 */
const val MIN_NOTE_CHARACTERS = 100
const val MAX_NOTE_CHARACTERS = 10000
const val DEFAULT_NOTE_CHARACTERS = 2000

class NoteLengthOutOfRangeException(val characters: Int) : RuntimeException(
    "$characters is not a length a note to self can be held to. " +
        "Choose between $MIN_NOTE_CHARACTERS and $MAX_NOTE_CHARACTERS.",
), Refusal {

    override val arguments get() = mapOf("characters" to characters)
}

/**
 * Between one review and a hundred from a conversation, two until somebody
 * says otherwise: a review, and room for one change of mind.
 */
const val MIN_REVIEWS_PER_SESSION = 1
const val MAX_REVIEWS_PER_SESSION = 100
const val DEFAULT_REVIEWS_PER_SESSION = 2

class ReviewsPerSessionOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of reviews a conversation can send. " +
        "Choose between $MIN_REVIEWS_PER_SESSION and $MAX_REVIEWS_PER_SESSION.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

const val MIN_NOTE_COUNT = 1
const val MAX_NOTE_COUNT = 1000
const val DEFAULT_NOTE_COUNT = 100

/**
 * A session store value is a row read whole, so this is still a ceiling - on
 * what one value may cost to read - rather than none. A megabyte at the least,
 * 256 at the most, 8 until somebody says otherwise.
 */
const val MIN_SESSION_VALUE_MB = 1
const val MAX_SESSION_VALUE_MB = 256
const val DEFAULT_SESSION_VALUE_MB = 8

class SessionValueSizeOutOfRangeException(val megabytes: Int) : RuntimeException(
    "$megabytes MB is not a size a session store value can have. " +
        "Choose between $MIN_SESSION_VALUE_MB and $MAX_SESSION_VALUE_MB.",
), Refusal {

    override val arguments get() = mapOf("megabytes" to megabytes)
}

const val MIN_EMPTY_RETRIES = 0
const val MAX_EMPTY_RETRIES = 20
const val DEFAULT_EMPTY_RETRIES = 5

class EmptyAnswerRetriesOutOfRangeException(val retries: Int) : RuntimeException(
    "$retries is not a number of times to ask again after an empty answer. " +
        "Choose between $MIN_EMPTY_RETRIES and $MAX_EMPTY_RETRIES.",
), Refusal {

    override val arguments get() = mapOf("retries" to retries)
}

const val MIN_UNUSABLE_RETRIES = 0
const val MAX_UNUSABLE_RETRIES = 10
const val DEFAULT_UNUSABLE_RETRIES = 2

class UnusableReplyRetriesOutOfRangeException(val retries: Int) : RuntimeException(
    "$retries is not a number of times to put an unusable reply back to the model. " +
        "Choose between $MIN_UNUSABLE_RETRIES and $MAX_UNUSABLE_RETRIES.",
), Refusal {

    override val arguments get() = mapOf("retries" to retries)
}

const val MIN_MODEL_ANSWER_MINUTES = io.mszymanski.orknux.connector.model.ModelCallLimits.FEWEST_MINUTES
const val MAX_MODEL_ANSWER_MINUTES = io.mszymanski.orknux.connector.model.ModelCallLimits.MOST_MINUTES

class ModelAnswerLimitOutOfRangeException(val minutes: Int) : RuntimeException(
    "$minutes is not a number of minutes a model may take to answer. " +
        "Choose between $MIN_MODEL_ANSWER_MINUTES and $MAX_MODEL_ANSWER_MINUTES.",
), Refusal {

    override val arguments get() = mapOf("minutes" to minutes)
}

const val MIN_WRITING_PROGRESS_MILLIS = 200
const val MAX_WRITING_PROGRESS_MILLIS = 10000

class WritingProgressIntervalOutOfRangeException(val millis: Int) : RuntimeException(
    "$millis is not a number of milliseconds between reports of a model writing. " +
        "Choose between $MIN_WRITING_PROGRESS_MILLIS and $MAX_WRITING_PROGRESS_MILLIS.",
), Refusal {

    override val arguments get() = mapOf("millis" to millis)
}

const val MIN_WRITING_FORGOTTEN_SECONDS = 5
const val MAX_WRITING_FORGOTTEN_SECONDS = 600

class WritingForgottenOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a report of a model writing is believed for. " +
        "Choose between $MIN_WRITING_FORGOTTEN_SECONDS and $MAX_WRITING_FORGOTTEN_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

const val MIN_READING_SHOWN_AFTER_SECONDS = 0
const val MAX_READING_SHOWN_AFTER_SECONDS = 120

class ReadingShownAfterOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a prompt is read for before it is shown. " +
        "Choose between $MIN_READING_SHOWN_AFTER_SECONDS and $MAX_READING_SHOWN_AFTER_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

const val MIN_WORKFLOW_AUTOSAVE_MILLIS = 200
const val MAX_WORKFLOW_AUTOSAVE_MILLIS = 10000

class WorkflowAutosaveOutOfRangeException(val millis: Int) : RuntimeException(
    "$millis is not a number of milliseconds the workflow editor waits before it saves. " +
        "Choose between $MIN_WORKFLOW_AUTOSAVE_MILLIS and $MAX_WORKFLOW_AUTOSAVE_MILLIS.",
), Refusal {

    override val arguments get() = mapOf("millis" to millis)
}

const val MIN_WIDGETS_PER_CHAT = 1
const val MAX_WIDGETS_PER_CHAT = 50

class WidgetsPerChatOutOfRangeException(val widgets: Int) : RuntimeException(
    "$widgets is not a number of widgets one chat may hold. Choose between $MIN_WIDGETS_PER_CHAT and $MAX_WIDGETS_PER_CHAT.",
), Refusal {

    override val arguments get() = mapOf("widgets" to widgets)
}

const val MIN_WIDGET_TIMER_SECONDS = 60
const val MAX_WIDGET_TIMER_SECONDS = 604800

class WidgetTimerLimitOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a chat's timer may run. " +
        "Choose between $MIN_WIDGET_TIMER_SECONDS and $MAX_WIDGET_TIMER_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

const val MIN_SESSION_STORE_KEYS = 10
const val MAX_SESSION_STORE_KEYS = 10000
const val DEFAULT_SESSION_STORE_KEYS = 200

class SessionStoreKeysOutOfRangeException(val keys: Int) : RuntimeException(
    "$keys is not a number of keys a session's store can hold. " +
        "Choose between $MIN_SESSION_STORE_KEYS and $MAX_SESSION_STORE_KEYS.",
), Refusal {

    override val arguments get() = mapOf("keys" to keys)
}

class NoteCountOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of notes to self a conversation can keep. " +
        "Choose between $MIN_NOTE_COUNT and $MAX_NOTE_COUNT.",
), Refusal {

    override val arguments get() = mapOf("count" to count)
}

const val MIN_RATE_LIMIT_BACKOFF_SECONDS = 1
const val MAX_RATE_LIMIT_BACKOFF_SECONDS = 60

class RateLimitBackoffOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds to wait first on a rate limit that named no time. " +
        "Choose between $MIN_RATE_LIMIT_BACKOFF_SECONDS and $MAX_RATE_LIMIT_BACKOFF_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

class CopyLockWaitOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a workspace copy can wait for a lock. " +
        "Choose between $MIN_COPY_LOCK_WAIT_SECONDS and $MAX_COPY_LOCK_WAIT_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

const val MIN_PLUGIN_SOURCE_KB = 64
const val MAX_PLUGIN_SOURCE_KB = 20 * 1024
const val DEFAULT_PLUGIN_SOURCE_KB = 5 * 1024

/**
 * One second and five minutes, around the file's own number.
 *
 * The floor is there because zero would make every plugin unloadable, and the
 * ceiling because this bound holds a thread: a plugin that cannot be parsed in
 * five minutes is not slow, it is wrong.
 */
const val MIN_PLUGIN_TIMEOUT_SECONDS = 1
const val MAX_PLUGIN_TIMEOUT_SECONDS = 300

class PluginTimeoutOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a plugin can be given to load. " +
        "Choose between $MIN_PLUGIN_TIMEOUT_SECONDS and $MAX_PLUGIN_TIMEOUT_SECONDS.",
), Refusal {

    override val arguments get() = mapOf("seconds" to seconds)
}

class PluginSourceLimitOutOfRangeException(val kb: Int) : RuntimeException(
    "$kb is not a number of KB a plugin source can be capped at. " +
        "Choose between $MIN_PLUGIN_SOURCE_KB and $MAX_PLUGIN_SOURCE_KB.",
), Refusal {

    override val arguments get() = mapOf("kb" to kb)
}

class TaskSweepIntervalOutOfRangeException(val minutes: Int) : RuntimeException(
    "$minutes is not a number of minutes a task can be left queued for. " +
        "Choose between $MIN_SWEEP_MINUTES and $MAX_SWEEP_MINUTES.",
), Refusal {

    override val arguments get() = mapOf("minutes" to minutes)
}

/**
 * The field, on an installation that does not draw it.
 *
 * Refused rather than stored quietly. A Temporal installation offers no control
 * for this, so a value that arrived anyway came from somewhere that should be
 * told - and storing one would leave a number in force that nobody can see.
 */
class TaskSweepNotConfigurableException : RuntimeException(
    "This installation runs its tasks on Temporal, where how long a queued task waits is not set here",
)

class RetentionOutOfRangeException(val days: Int) : RuntimeException(
    "$days is not a number of days history can be kept for. " +
        "Choose between $MIN_RETENTION_DAYS and $MAX_RETENTION_DAYS.",
), Refusal {

    override val arguments get() = mapOf("days" to days)
}

/**
 * Server updates, #584. A jar kept is a third of a gigabyte, so twenty is a
 * ceiling on the disk rather than on anybody's caution; one is the release
 * running and nothing to go back to, which is a choice an operator may make.
 */
const val MIN_RELEASES_KEPT = 1
const val MAX_RELEASES_KEPT = 20
const val DEFAULT_RELEASES_KEPT = 3

/** Five seconds to an hour between asking whether this server still runs the chosen release. */
const val MIN_RELEASE_FOLLOW_SECONDS = 5
const val MAX_RELEASE_FOLLOW_SECONDS = 3600
const val DEFAULT_RELEASE_FOLLOW_SECONDS = 30

/**
 * A release jar is a third of a gigabyte, and a gigabyte leaves it room to
 * grow. The bytes go into the database in pieces, so no single value comes
 * near Postgres's own gigabyte whatever this says.
 */
const val MIN_RELEASE_MAX_MB = 64
const val MAX_RELEASE_MAX_MB = 4096
const val DEFAULT_RELEASE_MAX_MB = 1024

const val MIN_RELEASE_RESTART_DELAY = 0
const val MAX_RELEASE_RESTART_DELAY = 60
const val DEFAULT_RELEASE_RESTART_DELAY = 3

/**
 * Ten seconds to an hour of silence on a release download's connection. A
 * minute by default since #602, when it stopped being the length of the whole
 * download: a stall is noticed in a minute and resumed, rather than waited out.
 */
const val MIN_RELEASE_DOWNLOAD_SECONDS = 10
const val MAX_RELEASE_DOWNLOAD_SECONDS = 3600
const val DEFAULT_RELEASE_DOWNLOAD_SECONDS = 60

/** Broken attempts in a row that brought nothing, before a release download is given up on. #602. */
const val MIN_RELEASE_DOWNLOAD_ATTEMPTS = 1
const val MAX_RELEASE_DOWNLOAD_ATTEMPTS = 100
const val DEFAULT_RELEASE_DOWNLOAD_ATTEMPTS = 5

/** The wait before resuming, doubling from the first value to the most. #602. */
const val MIN_RELEASE_DOWNLOAD_BACKOFF = 1
const val MAX_RELEASE_DOWNLOAD_BACKOFF = 3600
const val DEFAULT_RELEASE_DOWNLOAD_BACKOFF = 2
const val DEFAULT_RELEASE_DOWNLOAD_BACKOFF_MAX = 60

class ReleaseDownloadAttemptsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of attempts to give a server jar download. " +
        "Choose between $MIN_RELEASE_DOWNLOAD_ATTEMPTS and $MAX_RELEASE_DOWNLOAD_ATTEMPTS.",
), Refusal {
    override val arguments get() = mapOf("count" to count)
}

class ReleaseDownloadBackoffOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds to wait before resuming a server jar download. " +
        "Choose between $MIN_RELEASE_DOWNLOAD_BACKOFF and $MAX_RELEASE_DOWNLOAD_BACKOFF.",
), Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

class ReleaseDownloadBackoffMaxOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds the wait before resuming a server jar download may grow to. " +
        "Choose between $MIN_RELEASE_DOWNLOAD_BACKOFF and $MAX_RELEASE_DOWNLOAD_BACKOFF.",
), Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

class ReleasesKeptOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of server releases to keep. Choose between $MIN_RELEASES_KEPT and $MAX_RELEASES_KEPT.",
), Refusal {
    override val arguments get() = mapOf("count" to count)
}

class ReleaseBootAttemptsOutOfRangeException(val count: Int) : RuntimeException(
    "$count is not a number of starts to give a release. " +
        "Choose between $MIN_RELEASE_BOOT_ATTEMPTS and $MAX_RELEASE_BOOT_ATTEMPTS.",
), Refusal {
    override val arguments get() = mapOf("count" to count)
}

class ReleaseFollowOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds between release checks. " +
        "Choose between $MIN_RELEASE_FOLLOW_SECONDS and $MAX_RELEASE_FOLLOW_SECONDS.",
), Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

class ReleaseMaxOutOfRangeException(val mb: Int) : RuntimeException(
    "$mb MB is not a size a server jar can be limited to. Choose between $MIN_RELEASE_MAX_MB and $MAX_RELEASE_MAX_MB.",
), Refusal {
    override val arguments get() = mapOf("mb" to mb)
}

class ReleaseDownloadOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds a server jar download may go silent. " +
        "Choose between $MIN_RELEASE_DOWNLOAD_SECONDS and $MAX_RELEASE_DOWNLOAD_SECONDS.",
), Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

class ReleaseRestartDelayOutOfRangeException(val seconds: Int) : RuntimeException(
    "$seconds is not a number of seconds to wait before restarting. " +
        "Choose between $MIN_RELEASE_RESTART_DELAY and $MAX_RELEASE_RESTART_DELAY.",
), Refusal {
    override val arguments get() = mapOf("seconds" to seconds)
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(
    AttachmentProperties::class,
    ChatProperties::class,
    io.mszymanski.orknux.server.obj.ObjectsProperties::class,
    io.mszymanski.orknux.server.design.ImagesProperties::class,
    MetricsProperties::class,
    SessionProperties::class,
)
class AttachmentConfig
