package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.device.DeviceCommand
import io.mszymanski.orknux.server.device.DeviceConnected
import io.mszymanski.orknux.server.device.DeviceDisconnected
import io.mszymanski.orknux.server.device.DeviceKind
import io.mszymanski.orknux.server.device.DeviceLinks
import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import io.mszymanski.orknux.server.user.AppUserRepository
import org.slf4j.LoggerFactory
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The kinds of client that are handed the channels their person is in, and what each calls them. */
enum class ChannelClient(val kind: DeviceKind, val key: String) {
    /** The person's Claude Code session, through the Orknux channel plugin. */
    CLAUDE(DeviceKind.CLAUDE, "claude"),

    /** The person's Orknux for Windows or Linux: a notification, and the message in its chat panel. */
    DESKTOP(DeviceKind.DESKTOP, "desktop"),
    ;

    companion object {
        /** What a client says on its poll it can take: the channels it is a member of, pushed. */
        const val CAPABILITY = "channels"

        /** The action a channel delivery is left under, which an older client logs as unknown and ignores. */
        const val ACTION = "channel"

        fun of(kind: DeviceKind): ChannelClient? = entries.firstOrNull { it.kind == kind }
    }
}

/**
 * The channels a person is in, pushed to their clients as they happen (#47).
 *
 * A client that says `channels` among what it can take - the Claude Code
 * plugin, the Windows app - is handed, for each channel its person is in:
 * a message that mentions them (by name, or @all, @online) at once, and every
 * other message batched into one delivery after
 * [Tunable.CHANNEL_PUSH_BATCH_SECONDS]. A delivery says the channel, who said
 * each message and what; what the person said themselves is never handed back
 * to them.
 *
 * **Exactly once, and what was missed is replayed.** The server keeps, per
 * member and client, the place in the thread of the last message delivered
 * ([GroupChatDelivery]). A delivery is left on the client's queue and the place
 * moves with it; a delivery the client had not taken when it went away is taken
 * back and the place with it, and a client that connects again is handed
 * everything newer than its place. A channel a client has never heard starts at
 * the newest message when the client first connects - a session started today is
 * not handed a year of talk - and at the message that made it a member's
 * afterwards.
 *
 * Only the people in a channel are ever handed it: the cursors are made from
 * the members' own rows, and nothing here reads a channel on behalf of anybody else.
 * Orknux holds no Claude credential for this and runs no model: the message goes
 * to the person's own session, which answers under its own sign-in, as every
 * message to it does (see `ClaudeCodeChats`).
 */
@Service
class ChannelDeliveries(
    private val groups: GroupChatRepository,
    private val members: GroupChatMemberRepository,
    private val cursors: GroupChatDeliveryRepository,
    private val chats: GroupChats,
    private val links: DeviceLinks,
    private val users: AppUserRepository,
    private val tuning: Tuning,
    private val mapper: ObjectMapper,
    transactions: PlatformTransactionManager,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    // A transaction of its own: a push is often made from the end of somebody else's, where joining one that has committed would write nothing.
    private val writing = TransactionTemplate(transactions).also { it.propagationBehavior = org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    /** What was left on a client's queue and may not have been taken: the command, and the place the cursor was at before it. */
    private class Outstanding(val command: DeviceCommand, val before: Int, val last: Int)

    private val outstanding = ConcurrentHashMap<Triple<String, ChannelClient, Long>, Outstanding>()

    private val timers = ConcurrentHashMap<Pair<String, ChannelClient>, ScheduledFuture<*>>()

    private val locks = ConcurrentHashMap<Pair<String, ChannelClient>, Any>()

    private val clock = Executors.newSingleThreadScheduledExecutor { run -> Thread(run, "channel-deliveries").also { it.isDaemon = true } }

    @jakarta.annotation.PreDestroy
    fun stop() {
        clock.shutdownNow()
    }

    /** A message was put in a channel: its members' clients are handed it, at once where it names them and batched where it does not. */
    @EventListener
    fun onSaid(said: ChannelSaid) {
        try {
            val group = chats.group(said.groupId)?.takeIf { !it.direct } ?: return
            val message = chats.said(group, said.index) ?: return
            chats.membersOf(requireNotNull(group.id)).mapNotNull { it.userId }.distinct().forEach { person ->
                ChannelClient.entries.filter { takes(person, it) }.forEach { client ->
                    if (isOwn(message, person)) {
                        // Their own words are never handed back, but the place moves past them.
                        pass(person, client, only = group.id, baseline = said.index - 1)
                    } else if (mentions(message.content, person)) {
                        pass(person, client, only = group.id, baseline = said.index - 1)
                    } else {
                        // Where the client has no place here yet it starts just before this message, so the batch holds it.
                        ensurePlace(requireNotNull(group.id), person, client, said.index - 1)
                        later(person, client)
                    }
                }
            }
        } catch (failure: Exception) {
            log.warn("Channel {} message {} could not be handed to its members' clients: {}", said.groupId, said.index, failure.message)
        }
    }

    /** A client of a person's began asking: what it missed while it was away is handed to it now. */
    @EventListener
    fun onConnected(connected: DeviceConnected) {
        val client = ChannelClient.of(connected.kind) ?: return
        if (!takes(connected.user, client)) return
        try {
            pass(connected.user, client, only = null, baseline = null)
        } catch (failure: Exception) {
            log.warn("Channels could not be replayed to {}'s {}: {}", connected.user, client.key, failure.message)
        }
    }

    /** A client of a person's went: what it was handed and never took is taken back, to be handed again when one is there. */
    @EventListener
    fun onDisconnected(gone: DeviceDisconnected) {
        val client = ChannelClient.of(gone.kind) ?: return
        recall(gone.user, client)
    }

    /** Whether [user] has a [client] connected that takes channels. */
    fun takes(user: String, client: ChannelClient): Boolean =
        links.presence(user, client.kind)?.capabilities?.contains(ChannelClient.CAPABILITY) == true

    /** Waits the batch window and then hands everything unhanded; one wait per client, however many messages come. */
    private fun later(user: String, client: ChannelClient) {
        val key = user to client
        timers.compute(key) { _, held ->
            if (held != null && !held.isDone) {
                held
            } else {
                clock.schedule(
                    {
                        timers.remove(key)
                        try {
                            pass(user, client, only = null, baseline = null)
                        } catch (failure: Exception) {
                            log.warn("Channels could not be handed to {}'s {}: {}", user, client.key, failure.message)
                        }
                    },
                    tuning[Tunable.CHANNEL_PUSH_BATCH_SECONDS].toLong(),
                    TimeUnit.SECONDS,
                )
            }
        }
    }

    /**
     * Takes back what [user]'s [client] was handed and has not taken, and the
     * places with it - for a client that is no longer there to take it.
     */
    private fun recall(user: String, client: ChannelClient) = synchronized(locks.computeIfAbsent(user to client) { Any() }) {
        outstanding.entries.filter { it.key.first == user && it.key.second == client }.forEach { (key, held) ->
            if (!links.pending(user, client.kind, held.command)) {
                outstanding.remove(key)
            } else if (links.presence(user, client.kind) == null && links.withdraw(user, client.kind, held.command)) {
                outstanding.remove(key)
                writing.executeWithoutResult {
                    cursors.findByGroupChatIdAndUserIdAndClient(key.third, user, client.key)?.let {
                        if (it.delivered == held.last) {
                            it.delivered = held.before
                            cursors.save(it)
                        }
                    }
                }
            }
        }
    }

    /**
     * One look at what [user]'s [client] has not been handed, in every channel
     * they are in (or just [only]), handing it. [baseline] is where a channel the
     * client has no place in yet starts: the message before the one just said,
     * or - null - the newest, for a client that has just connected.
     */
    fun pass(user: String, client: ChannelClient, only: Long?, baseline: Int?) {
        synchronized(locks.computeIfAbsent(user to client) { Any() }) {
            recall(user, client)
            if (!takes(user, client)) return
            val mine = members.findByUserId(user).map { it.groupChatId }.distinct().filter { only == null || it == only }
            mine.forEach { groupId ->
                val group = chats.group(groupId)?.takeIf { !it.direct } ?: return@forEach
                handOver(user, client, group, baseline)
            }
        }
    }

    private fun handOver(user: String, client: ChannelClient, group: GroupChat, baseline: Int?) {
        val groupId = requireNotNull(group.id)
        val key = Triple(user, client, groupId)
        // The last one is not yet taken: what came since goes with the next look, after it.
        outstanding[key]?.let { held ->
            if (links.pending(user, client.kind, held.command)) {
                later(user, client)
                return
            }
            outstanding.remove(key)
        }
        val held = cursors.findByGroupChatIdAndUserIdAndClient(groupId, user, client.key)
        if (held == null) {
            val start = baseline ?: chats.lastIndex(groupId) ?: -1
            writing.executeWithoutResult { cursors.save(GroupChatDelivery(groupChatId = groupId, userId = user, client = client.key, delivered = start)) }
            if (baseline == null) return
        }
        val from = held?.delivered ?: requireNotNull(baseline)
        val unhanded = chats.since(group, from)
        if (unhanded.isEmpty()) return
        val last = unhanded.last().index
        val foreign = unhanded.filterNot { isOwn(it, user) }
        if (foreign.isEmpty()) {
            advance(groupId, user, client, last)
            return
        }
        val named = foreign.any { mentions(it.content, user) }
        val command = links.leave(user, client.kind, ChannelClient.ACTION, mapper.valueToTree(payload(group, foreign, named))) ?: return
        advance(groupId, user, client, last)
        outstanding[key] = Outstanding(command, from, last)
    }

    private fun ensurePlace(groupId: Long, user: String, client: ChannelClient, at: Int) {
        writing.executeWithoutResult {
            if (cursors.findByGroupChatIdAndUserIdAndClient(groupId, user, client.key) == null) {
                cursors.save(GroupChatDelivery(groupChatId = groupId, userId = user, client = client.key, delivered = at))
            }
        }
    }

    private fun advance(groupId: Long, user: String, client: ChannelClient, to: Int) {
        writing.executeWithoutResult {
            val row = cursors.findByGroupChatIdAndUserIdAndClient(groupId, user, client.key)
                ?: GroupChatDelivery(groupChatId = groupId, userId = user, client = client.key, delivered = to)
            row.delivered = to
            row.updatedAt = OffsetDateTime.now()
            cursors.save(row)
        }
    }

    /**
     * What the client is handed: the channel by its `chat_id` - the place Claude's reply is
     * posted back to, `channel-<id>` - its title and workspace, whether it names the person, and
     * the messages as text, each with who said it.
     */
    private fun payload(group: GroupChat, messages: List<GroupSaid>, named: Boolean): Map<String, Any> = linkedMapOf(
        "chat_id" to "$PLACE${group.id}",
        "chat_title" to group.title,
        "workspace_id" to group.workspaceId.toString(),
        "from" to "channel",
        "channel_id" to group.id.toString(),
        "mention" to named.toString(),
        "count" to messages.size.toString(),
        "last" to messages.last().index.toString(),
        "text" to messages.joinToString("\n\n") { "${it.authorName}: ${it.content}" },
    )

    private fun isOwn(message: GroupSaid, user: String): Boolean = message.userId?.equals(user, ignoreCase = true) == true

    /**
     * Whether [text] names [user]: @ and their username or the name on their card, a name followed by
     * anything that cannot carry one on - so `@alice,` names Alice and `@alices` does not - or
     * `@all`, or `@online` (read here as everybody whose client is connected, which is who is handed
     * it at all).
     */
    fun mentions(text: String, user: String): Boolean {
        val names = listOfNotNull(user, users.findByUsername(user)?.displayName?.takeIf { it.isNotBlank() }, "all", "online")
        return GroupChats.mentioned(text, names).isNotEmpty()
    }

    companion object {
        /** The place a channel's messages are written and answered from, as a chat's id is for a chat. */
        const val PLACE = "channel-"
    }
}

/**
 * Whoever is waiting on a channel for its next message - `orknux_channel_wait` - woken as one comes.
 */
@org.springframework.stereotype.Component
class ChannelBell {

    private val waiting = ConcurrentHashMap<Long, MutableSet<java.util.concurrent.CountDownLatch>>()

    @EventListener
    fun rung(said: ChannelSaid) {
        waiting[said.groupId]?.forEach { it.countDown() }
    }

    /**
     * What [look] finds in [groupId], waiting up to [seconds] for it: asked once at once, and again each
     * time a message is put there. Null where nothing came in time.
     */
    fun <T : Any> waitFor(groupId: Long, seconds: Long, look: () -> T?): T? {
        val until = System.currentTimeMillis() + seconds * 1000
        while (true) {
            val latch = java.util.concurrent.CountDownLatch(1)
            val here = waiting.computeIfAbsent(groupId) { ConcurrentHashMap.newKeySet() }
            here.add(latch)
            try {
                // Registered before it looks, so a message between the two is not slept through.
                look()?.let { return it }
                val left = until - System.currentTimeMillis()
                if (left <= 0) return null
                latch.await(left, TimeUnit.MILLISECONDS)
            } finally {
                here.remove(latch)
            }
        }
    }
}

/**
 * Claude's replies, posted back with `/api/claude/replies` and a `channel-<id>` place, go into the
 * channel as a message from the person whose session wrote it - under the name "<person>'s Claude
 * Code", so the others can tell their words from their session's - and wake the agents it names, as
 * the composer's own send does.
 */
@Service
class ChannelReplies(
    private val chats: GroupChats,
    private val hub: GroupChatHub,
    @org.springframework.context.annotation.Lazy private val answering: GroupChatAgents,
) : io.mszymanski.orknux.server.claude.ClaudeCodeDestination {

    override fun owns(place: String): Boolean = place.startsWith(ChannelDeliveries.PLACE)

    override fun reply(user: String, place: String, text: String): Boolean {
        val id = place.removePrefix(ChannelDeliveries.PLACE).toLongOrNull() ?: return false
        chats.group(id)?.takeIf { !it.direct } ?: return false
        if (chats.membersOf(id).none { it.userId.equals(user, ignoreCase = true) }) return false
        if (text.isBlank()) return true
        val said = chats.sayAsPerson(id, user, text, asName = "${chats.nameOf(user)}'s Claude Code".take(GroupChats.TITLE_LENGTH))
        hub.post(id, "message", GroupChatMessageView.of(said))
        answering.heard(id, said)
        return true
    }

    override fun permission(user: String, place: String, request: io.mszymanski.orknux.server.claude.ClaudeCodePermission): Boolean = false
}
