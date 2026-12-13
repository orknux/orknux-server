package io.mszymanski.orknux.server.modules

import io.mszymanski.orknux.server.attachment.InstallationSetting
import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.chat.ChatDisabledException
import io.mszymanski.orknux.server.graphql.Refusal
import io.mszymanski.orknux.server.security.WorkspaceAccess
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.OffsetDateTime

/**
 * The installation settings that are module switches, read by name.
 *
 * A second repository over the same table rather than a method on the first:
 * the switches are many rows under one prefix, and only this asks for them
 * that way.
 */
interface ModuleSwitchRows : JpaRepository<InstallationSetting, String> {
    fun findByNameStartingWith(prefix: String): List<InstallationSetting>
}

/**
 * Which modules this installation offers, and the one place that answers it.
 *
 * Stored as one installation setting per switch that is off -
 * `modules.explore.feeds.enabled = false`, `modules.design.enabled = false` -
 * so an installation nobody has touched has no rows and every module on, and
 * switching one back on removes its row rather than storing a second kind of
 * on. The Chat perspective's row is the one the old chat switch kept
 * (`chat.enabled`, moved by V741), so chat has one switch and not two.
 *
 * Off is off for everybody in the navigation, administrators included - they
 * are shown what the people they switched it off for will see - but the doors
 * stay open to an administrator, who may open a switched-off page by its
 * address to check it. Agents and MCP clients are refused whoever they act
 * for: a tool is offered by what the installation offers, not by who asked.
 *
 * The operator's floor still holds above all of it: `ORKNUX_CHAT_ENABLED=false`
 * keeps the Chat perspective off and its switch unpressable, as it always did.
 */
@Service
class ModuleSwitches(
    private val rows: ModuleSwitchRows,
    private val settings: InstallationSettings,
    private val access: WorkspaceAccess,
) {

    /** Read at most this often: a tool list is asked for on every round of every turn. */
    @Volatile private var cached: Pair<Long, Set<String>>? = null

    /** The ids switched off: perspectives (`design`) and pages (`explore.feeds`). */
    fun off(): Set<String> {
        val now = System.currentTimeMillis()
        cached?.let { (at, ids) -> if (now - at < CACHE_MILLIS) return ids }
        val stored = rows.findByNameStartingWith(PREFIX)
            .filter { it.value.toBooleanStrictOrNull() == false }
            .map { it.name.removePrefix(PREFIX).removeSuffix(SUFFIX) }
            .toSet()
        val ids = if (settings.chatConfigurable()) stored else stored + Perspective.CHAT.id
        cached = now to ids
        return ids
    }

    fun enabled(module: OrknuxModule): Boolean = off().let { module.id !in it && module.perspective.id !in it }

    fun enabled(perspective: Perspective): Boolean = perspective.id !in off()

    /** Whether the caller may use this module's doors now: it is on, or they administer the installation. */
    fun allows(module: OrknuxModule): Boolean = enabled(module) || access.isAdmin()

    /**
     * Refuses the caller when [module] is switched off for them.
     *
     * The operator's floor first, and in its own words: a chat the file turned
     * off is off for administrators too, as it always was.
     */
    fun require(module: OrknuxModule) {
        if (module.perspective == Perspective.CHAT && !settings.chatConfigurable()) throw ChatDisabledException()
        if (!allows(module)) throw ModuleSwitchedOffException(module.label)
    }

    /** Whether a switch may be pressed: every one, except under Chat where the file says no. */
    fun configurable(id: String): Boolean = settings.chatConfigurable() || id.substringBefore('.') != Perspective.CHAT.id

    @Transactional
    fun set(id: String, enabled: Boolean, by: String) {
        if (id !in IDS) throw UnknownModuleException(id)
        if (!configurable(id)) throw ChatDisabledException()
        val name = settingOf(id)
        if (enabled) {
            if (rows.existsById(name)) rows.deleteById(name)
        } else {
            val held = rows.findById(name).orElse(InstallationSetting(name = name))
            held.value = "false"
            held.lastModifiedAt = OffsetDateTime.now()
            held.lastModifiedBy = by
            rows.save(held)
        }
        cached = null
    }

    /** Every module back on. The file's floor is not a row and stays where it is. */
    @Transactional
    fun reset() {
        rows.deleteAll(rows.findByNameStartingWith(PREFIX))
        cached = null
    }

    companion object {
        const val PREFIX = "modules."
        const val SUFFIX = ".enabled"
        private const val CACHE_MILLIS = 2_000L

        /** The installation setting a module's switch is held under. */
        fun settingOf(id: String) = "$PREFIX$id$SUFFIX"

        /** Every id a switch may be stored under. */
        val IDS: Set<String> = Perspective.entries.map { it.id }.toSet() + OrknuxModule.entries.map { it.id }
    }
}

/**
 * A module, or the perspective it is under, switched off by an administrator,
 * asked for by somebody it is switched off for. Said in English for a log and
 * a model, and by code for the interface to translate.
 */
class ModuleSwitchedOffException(val module: String) :
    RuntimeException("$module is switched off by your administrator"), Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("module" to module)
}

class UnknownModuleException(val id: String) : RuntimeException("There is no module called $id"), Refusal {
    override val arguments: Map<String, Any?> get() = mapOf("id" to id)
}
