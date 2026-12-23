package io.mszymanski.orknux.server.mcp

import io.mszymanski.orknux.connector.model.ToolParameterSpec
import io.mszymanski.orknux.connector.model.ToolSpec
import io.mszymanski.orknux.server.box.BoxAPI
import io.mszymanski.orknux.server.box.BoxInput
import io.mszymanski.orknux.server.box.BoxView
import io.mszymanski.orknux.server.box.Boxes
import io.mszymanski.orknux.server.box.LOCAL_BOX_ID
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI

/**
 * The installation's boxes, read and moved through the `orknux_*` tools, as
 * Admin -> Boxes does.
 *
 * Written after 2026-12-23 (#135): a box entry pointed at a port nothing
 * listened on, every agent that listed it was told only that it was
 * unreachable, and nobody but a person on the admin screen could see the
 * address it was called at or correct it.
 *
 * Every call goes through [BoxAPI], whose `requireAdmin` is the check and whose
 * audit entries are the record, so a conversation that is not an
 * administrator's is refused in words, as the screen refuses it.
 *
 * A box's token goes wherever its address points, so a tool must never be the
 * way it is pointed somewhere new: an agent talked into it would hand the
 * token to whoever listens there. These tools therefore move a box only to
 * another port or path **on the same host**, never from https down to http,
 * and test the stored token only where it could be moved to. A new host is a person's change, on the admin screen.
 * The token itself is never answered and never set here.
 */
@Service
class BoxAdminTools(
    /** Admin -> Boxes. Lazy: it is a controller. */
    @param:Lazy private val boxApi: BoxAPI,
    private val boxes: Boxes,
    private val mapper: ObjectMapper,
) {

    fun specs(scope: OrknuxScope): List<ToolSpec> = buildList {
        add(
            ToolSpec(
                name = BOXES,
                description = "The boxes this server runs sessions on, as Admin -> Boxes shows them - so only an " +
                    "administrator may: each with its id, name, label, the address it is called at, whether a token is " +
                    "kept (never the token), whether it answers and, when it does not, why - refused, timed out, the " +
                    "token refused - and how many sessions it holds and has room for. To use a box, an agent has " +
                    "orkbox_list; this is for finding out why one cannot be reached.",
                parameters = emptyList(),
            ),
        )
        add(
            ToolSpec(
                name = TEST_BOX,
                description = "Calls an address as a box, as Test connection on Admin -> Boxes does, and answers " +
                    "whether an orkbox answered there and which version, or why not. Nothing is saved. Name `box` to " +
                    "ask with that box's stored token - only at an address on the same host as the box's own.",
                parameters = listOf(
                    ToolParameterSpec("address", "Where to call: http://192.168.0.190:8091.", required = true),
                    ToolParameterSpec("box", "A box, by id or name from $BOXES, whose stored token to ask with.", required = false),
                ),
            ),
        )
        if (scope.mayWrite) {
            add(
                ToolSpec(
                    name = UPDATE_BOX,
                    description = "Changes a box's address or name, as Admin -> Boxes does - so only an administrator " +
                        "may. A new address must be on the same host as the box's current one (another port or path), and an " +
                        "https box stays https: " +
                        "the box's token goes wherever it points, so a new host is a person's change on the admin " +
                        "screen. The new address is called with the stored token first, and saved only if an orkbox " +
                        "answers there.",
                    parameters = listOf(
                        ToolParameterSpec("box", "The box, by id or name from $BOXES.", required = true),
                        ToolParameterSpec("address", "Its new address, on the same host and never https down to http: http://192.168.0.190:8091.", required = false),
                        ToolParameterSpec("name", "Its new name.", required = false),
                    ),
                ),
            )
        }
    }

    fun handles(name: String): Boolean = name in NAMES

    /** One call, answered as JSON; a refusal thrown by [BoxAPI] is said by [OrknuxTools]. */
    fun run(scope: OrknuxScope, name: String, arguments: String): String {
        if (name in WRITES && !scope.mayWrite) return refuse("This conversation may read what is here, but not change it")
        val node = runCatching { mapper.readTree(arguments.ifBlank { "{}" }) }.getOrNull()?.takeIf { it.isObject }
            ?: return refuse("The arguments are not a JSON object")
        return when (name) {
            BOXES -> list()
            TEST_BOX -> test(node)
            UPDATE_BOX -> update(node)
            else -> refuse("There is no tool called $name")
        }
    }

    private fun list(): String = mapper.writeValueAsString(mapOf("boxes" to boxApi.boxes().map(::described)))

    private fun described(box: BoxView): Map<String, Any?> = buildMap {
        put("id", box.id)
        put("name", box.name)
        put("kind", box.kind.name.lowercase())
        put("label", box.label)
        box.address?.let { put("address", it) }
        if (box.address == null) {
            // The local box is started by its first session, not by being looked at.
            if (boxes.clientIfRunning(box.known) == null) {
                put("reachable", null)
                put("detail", "Not started; it starts with its first session.")
            } else {
                health(box)
            }
        } else {
            put("tokenKept", box.hasToken)
            health(box)
        }
        runCatching { boxApi.capacity(box) }.getOrNull()?.let { room ->
            put("activeSessions", room.active)
            put("maxSessions", room.max)
            put("freeSessions", room.free)
        }
    }

    /** Whether [box] answers and, when it does not, why - a token it refuses included; see [BoxAPI.health]. */
    private fun MutableMap<String, Any?>.health(box: BoxView) {
        val health = runCatching { boxApi.health(box) }.getOrElse { failed ->
            put("reachable", false)
            put("unreachable", failed.message ?: "It could not be asked")
            return
        }
        val up = health?.status?.name == "UP"
        put("reachable", up)
        if (!up) put("unreachable", health?.detail ?: "It did not answer")
    }

    private fun test(node: JsonNode): String {
        val address = said(node, "address") ?: return refuse("Which address? Give `address`.")
        val target = Boxes.normalisedAddress(address) ?: return refuse("$address is not an http or https address")
        val box = said(node, "box")?.let { find(it) ?: return refuse("There is no box called $it") }
        if (box != null) {
            val current = box.address ?: return refuse("${box.name} is the box inside this server; it has no address or token")
            if (!mayCarryToken(current, target)) return refuse(otherHost(box.name, current, target))
        }
        val tested = boxApi.testBoxConnection(target, null, box?.id)
        return mapper.writeValueAsString(
            buildMap {
                put("address", target)
                put("answered", tested.ok)
                put("said", tested.message)
                tested.version?.let { put("version", it) }
                box?.let { put("withTokenOf", it.name) }
            },
        )
    }

    private fun update(node: JsonNode): String {
        val named = said(node, "box") ?: return refuse("Which box? Give `box`, by id or name.")
        val box = find(named) ?: return refuse("There is no box called $named")
        val current = box.address ?: return refuse("${box.name} is the box inside this server; it cannot be moved or renamed")
        val address = said(node, "address")?.let { given ->
            Boxes.normalisedAddress(given) ?: return refuse("$given is not an http or https address")
        }
        val newName = said(node, "name")
        if (address == null && newName == null) return refuse("Nothing to change: give `address`, `name`, or both.")
        if (address != null && address != current) {
            if (!mayCarryToken(current, address)) return refuse(otherHost(box.name, current, address))
            val tested = boxApi.testBoxConnection(address, null, box.id)
            if (!tested.ok) {
                return refuse("${box.name} was not moved: nothing answered as a box at $address with its token. ${tested.message}")
            }
        }
        // Null keeps the token as it is; BoxInput's name is required and the label is written as given.
        val saved = boxApi.updateBox(box.id, BoxInput(name = newName ?: box.name, label = box.label, address = address ?: current, token = null))
        return mapper.writeValueAsString(mapOf("box" to described(saved)))
    }

    private fun find(given: String): BoxView? {
        val all = boxApi.boxes()
        return all.firstOrNull { it.id == given } ?: all.firstOrNull { it.name.equals(given, ignoreCase = true) }
    }

    private fun said(node: JsonNode, name: String): String? = node.get(name)?.takeUnless { it.isNull }?.let {
        if (it.isString) it.stringValue().trim().ifEmpty { null } else if (it.isNumber) it.asString() else null
    }

    private fun refuse(says: String): String = mapper.writeValueAsString(mapOf("error" to says))

    companion object {
        const val BOXES = "orknux_boxes"
        const val TEST_BOX = "orknux_test_box"
        /** Moves a box to another port on its host, or renames it; starts hidden on every agent. */
        const val UPDATE_BOX = "orknux_update_box"

        private val WRITES = setOf(UPDATE_BOX)
        val NAMES = setOf(BOXES, TEST_BOX) + WRITES

        /**
         * Whether a box's token may go to [wanted] when the box is at [current]:
         * the same host, and not from https down to http, which would send a
         * token kept for an encrypted connection across the network in clear.
         */
        internal fun mayCarryToken(current: String, wanted: String): Boolean {
            val from = runCatching { URI(current) }.getOrNull() ?: return false
            val to = runCatching { URI(wanted) }.getOrNull() ?: return false
            if (from.host == null || !from.host.equals(to.host, ignoreCase = true)) return false
            return !(from.scheme.equals("https", ignoreCase = true) && !to.scheme.equals("https", ignoreCase = true))
        }

        private fun otherHost(box: String, current: String, wanted: String) =
            "$wanted is not on the same host as $box ($current), or would take it from https down to http. Its token " +
                "goes wherever it points, so that is a person's change, on Admin -> Boxes."
    }
}
