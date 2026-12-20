package io.mszymanski.orknux.server.box

import io.mszymanski.orknux.connector.Addresses
import io.mszymanski.orknux.connector.proxy.ProxyRouter
import io.mszymanski.orknux.server.agent.Agent
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.net.URI
import java.time.Duration

/** One box as everything above the clients sees it, whichever kind it is. */
data class KnownBox(
    /** `local`, or the remote box's row id as text. */
    val id: String,
    val name: String,
    val kind: BoxKind,
    /** What an agent's grant names; several boxes may share it. */
    val label: String?,
    /** The row behind a remote box; null for the local one. */
    val row: Box? = null,
)

/**
 * A box's sessions: how many are open, the most it takes, and the room left.
 *
 * [busy] are being made or running a command, and are what the limit counts;
 * [idle] are open with nothing running - waiting on an agent or a person until
 * their idle timeout stops them - and take no place until they start one.
 */
data class BoxCapacity(val busy: Int, val idle: Int, val max: Int) {
    val active: Int get() = busy + idle
    val free: Int get() = (max - busy).coerceAtLeast(0)
}

/**
 * Every box this installation has, and a client for each.
 *
 * The one place that knows the local box and the remote ones are both boxes:
 * the API lists them through here, and the tools find the ones an agent may use
 * through here, so the two cannot disagree about what exists or who may reach
 * it. Also the one place a remote box's token is read.
 */
@Service
class Boxes(
    private val boxes: BoxRepository,
    private val settings: BoxSettings,
    private val local: LocalBox,
    private val router: ProxyRouter,
    /** The address guard every outbound call is put past; see [RemoteBoxClient]. */
    private val probe: io.mszymanski.orknux.connector.connection.ConnectionProbe,
    private val agents: io.mszymanski.orknux.server.agent.AgentRepository,
    /** What a task was approved, whose boxes are its worker's too; see [labelsNow]. */
    private val taskGrants: io.mszymanski.orknux.server.task.TaskGrantRepository,
) {

    /** The local box while it is switched on, then the remote ones by name. */
    fun all(): List<KnownBox> = buildList {
        localBox()?.let(::add)
        boxes.findAllByOrderByNameAsc().forEach { add(known(it)) }
    }

    fun byId(id: String): KnownBox? =
        if (id == LOCAL_BOX_ID) localBox() else id.toLongOrNull()?.let { boxes.findByIdOrNull(it) }?.let(::known)

    fun byName(name: String): KnownBox? =
        if (name.trim().equals(LOCAL_BOX_NAME, ignoreCase = true)) localBox() else boxes.findByName(name.trim())?.let(::known)

    /**
     * The boxes [agent] may open a session on: those whose label it was
     * granted. Boxes share labels, so one grant can be a group of boxes. An
     * agent granted no label reaches none - the local box included.
     */
    fun usableBy(agent: Agent): List<KnownBox> {
        val granted = labelsNow(agent)
        if (granted.isEmpty()) return emptyList()
        return all().filter { it.label != null && it.label in granted }
    }

    /** Whether [agent] may use [box] now. Asked on every call, so a grant taken back is taken back at once. */
    fun mayUse(agent: Agent, box: KnownBox): Boolean = box.label != null && box.label in labelsNow(agent)

    /**
     * Whether [agent] may work in a session on [box] that the agent [openerId]
     * opened: on its own grant, or on the opener's. A session is shared within
     * a conversation - an asker and the subagents it asks - and asking somebody
     * to work in your sandbox is handing them your grant for that sandbox, not
     * for the box: opening a session of its own still takes a grant of its own.
     */
    fun mayUseSession(agent: Agent, box: KnownBox, openerId: Long?): Boolean =
        mayUse(agent, box) ||
            openerId?.takeIf { it != agent.id }
                ?.let { agents.findById(it).orElse(null) }
                ?.let { mayUse(it, box) } == true

    /**
     * What [agent] is granted at this moment, not when its turn began.
     *
     * A turn holds the agent it loaded at its start, and a turn can run for an
     * hour. A label granted part way through reached the watcher, which reads
     * the agent fresh, and not the box tools: the watcher fired on a box that
     * `orkbox_list` then said was not there, and `orkbox_open` refused it, in
     * the same turn - and the agent concluded the box was flapping.
     *
     * And, for a task's own turn, the labels approved for that task: they are
     * the task's and not the row's, so reading the row alone refused every
     * box a person had just approved.
     */
    fun labelsNow(agent: Agent): Set<String> =
        (agent.id?.takeIf(agents::existsById)?.let { id -> Agent.parseBoxLabels(agents.boxLabelsTextOf(id)) } ?: agent.boxLabels).toSet() +
            agent.workingOnTask?.let { task ->
                taskGrants.findByTaskIdOrderByGrantedAtAscIdAsc(task)
                    .filter { it.capability == io.mszymanski.orknux.server.task.TaskCapability.BOX }.mapNotNull { it.subject }
            }.orEmpty()

    /**
     * How full [box] is: the sessions working on it against the most it takes,
     * and those idle beside them, or null when it could not be asked. Counted
     * as orkbox counts when it refuses one, so a box said to have room has it.
     * The local box is not started to say so: stopped, it holds none.
     *
     * An orkbox from before idle sessions stopped counting refuses on every
     * open session, and counted the newer way such a box read "9 free" while
     * it refused every `orkbox_open` - issue #43. A box seen to do that
     * ([refusedWithRoom]) is counted its own way from then on: every open
     * session takes a place, and none is idle beside them.
     */
    fun capacity(box: KnownBox): BoxCapacity? = runCatching {
        val client = clientIfRunning(box) ?: return BoxCapacity(0, 0, settings.localMaxSessions())
        val open = client.sessions(null).filter { it.status in OPEN_STATUSES }
        val most = client.info().maxSessions
        if (box.id in countingOpen) return BoxCapacity(open.size, 0, most)
        // Being made counts as working: it is not waiting on anybody.
        val busy = open.count { it.status != "ready" || it.executions.running > 0 }
        BoxCapacity(busy, open.size - busy, most)
    }.getOrNull()

    /** The boxes seen to count every open session against their limit, by id; learnt, so gone with a restart of this server. */
    private val countingOpen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * [box] refused a session as full. Where this side counted room on it, the
     * box counts differently - every open session, not only those working -
     * and [capacity] counts that way from here on.
     */
    fun refusedAsFull(box: KnownBox) {
        if (box.id in countingOpen) return
        val room = capacity(box) ?: return
        if (room.busy < room.max && room.active >= room.max) countingOpen += box.id
    }

    /**
     * [box] opened a session. Where it now holds more open sessions than its
     * limit, idle ones do not count on it after all - it was upgraded since it
     * was last refused - and [capacity] goes back to counting those working.
     */
    fun openedOn(box: KnownBox) {
        if (box.id !in countingOpen) return
        val room = capacity(box) ?: return
        if (room.busy > room.max) countingOpen -= box.id
    }

    /** A client for [box]; the local one is started if it was not. */
    fun client(box: KnownBox): BoxClient = when (box.kind) {
        BoxKind.LOCAL -> local.client()
        BoxKind.REMOTE -> remote(requireNotNull(box.row))
    }

    /** A client for [box] only if one can be had without starting anything. */
    fun clientIfRunning(box: KnownBox): BoxClient? = when (box.kind) {
        BoxKind.LOCAL -> local.runningClient()
        BoxKind.REMOTE -> remote(requireNotNull(box.row))
    }

    fun remote(row: Box): RemoteBoxClient = remote(row.address, row.token)

    /** A client for an address that may not be saved yet, for testing a connection. */
    fun remote(address: String, token: String?, waiting: Duration = Duration.ZERO): RemoteBoxClient =
        RemoteBoxClient(address, token, router.client(), requestTimeout().plus(waiting), probe::vet)

    fun requestTimeout(): Duration = Duration.ofSeconds(settings.requestTimeoutSeconds().toLong())

    private fun localBox(): KnownBox? =
        if (local.enabled()) KnownBox(LOCAL_BOX_ID, LOCAL_BOX_NAME, BoxKind.LOCAL, LOCAL_BOX_LABEL) else null

    private fun known(row: Box) = KnownBox(requireNotNull(row.id).toString(), row.name, BoxKind.REMOTE, row.label, row)

    companion object {
        /**
         * An address a box can be reached at, as it is stored: an http or https
         * URL with a host, without a trailing slash - typed without a scheme,
         * it is taken as http, by [Addresses.withScheme]. Null where it is not one.
         */
        fun normalisedAddress(address: String): String? {
            val given = Addresses.withScheme(address).trimEnd('/')
            val uri = runCatching { URI(given) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank()) return null
            if (uri.query != null || uri.fragment != null) return null
            return given
        }
    }
}
