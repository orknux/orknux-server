package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.stream.ReaderWatch
import io.mszymanski.orknux.server.stream.ServerSentEvents
import io.mszymanski.orknux.server.stream.Untimed
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContext
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A group chat, live, for a page open on it.
 *
 * The first frame is `state`: the agent working now, if one is, with what its
 * round has done so far - so a page that arrives in the middle of a turn can
 * say who is working and show what it is doing. After it, everything that
 * happens, as it happens:
 *
 * - `message` - something said, by a person or an agent, as `GroupChatMessage`;
 * - `notice` - something that happened - somebody added, removed or leaving,
 *   a rename - as `GroupChatNotice`; it comes before the `members` that says
 *   to read who is in it again;
 * - `reading` - an agent is deciding whether a person's message is for it,
 *   before it writes or passes; `working` or `passed` ends it;
 * - `read` - somebody's read receipt moved, as `GroupChatRead`;
 * - `thread_read` - the reader's own reading of a thread moved, on another page of theirs: `{ username, parentIndex, index }`;
 * - `queued` - the agents waiting to answer behind the one working, in order,
 *   whenever that list changes, as `{ agents: [{ agentId, name }] }`;
 * - `working` / `idle` - an agent began a turn, and ended it;
 * - `work` - a frame of that turn's round, under the agent's id and numbered
 *   from nought: `thinking`, `thought`, `said`, `call` and `called`, in the
 *   chat's own vocabulary;
 * - `passed` - an agent judged the message was not for it, or answered PASS;
 * - `stopped`, `failed` - a turn stopped on purpose, or one that broke;
 * - `held` - an agent named by an agent and not woken, the allowance spent;
 * - `members`, `deleted` - read the group chat again, or leave it.
 *
 * A stream rather than a GraphQL subscription for the reason the chat's is:
 * the interface reads server-sent events with `fetch`, and has no websocket
 * client to add one for. Only a member may follow, as only a member may read.
 */
@RestController
class GroupChatStreamAPI(
    private val chats: GroupChats,
    private val answering: GroupChatAgents,
    private val hub: GroupChatHub,
    private val readers: ReaderWatch,
    /** A page following a channel is there, which is what @online counts. */
    private val presence: io.mszymanski.orknux.server.live.WorkspacePresence,
    private val mapper: ObjectMapper,
    /** Whether this door is switched off in Admin -> Settings -> Modules. */
    private val pages: io.mszymanski.orknux.server.modules.ModuleSwitches,
) {

    @Untimed
    @GetMapping("/api/group-chats/{id}/follow", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun follow(@PathVariable id: Long, response: HttpServletResponse): StreamingResponseBody {
        pages.require(io.mszymanski.orknux.server.modules.OrknuxModule.GROUP_CHATS)
        val group = chats.requireMember(id)
        response.setHeader("Cache-Control", "no-cache, no-transform")
        response.setHeader("X-Accel-Buffering", "no")
        val reader = chats.currentUser()
        val asker = SecurityContextHolder.getContext()
        ServerSentEvents.open(response)
        return StreamingResponseBody { _ ->
            val stream = ServerSentEvents(response, mapper)
            // Listening before the state is read, so nothing falls between the two; a frame in both is numbered, and drawn once.
            val queue = hub.follow(id)
            try {
                val working = answering.working(id)
                val state = mapOf(
                    // One per lane: a named agent may be answering beside one nobody named.
                    "working" to working.map { GroupChatAgents.workingView(it) + ("frames" to it.frames.toList()) },
                    "reading" to listOfNotNull(answering.reading(id)?.let(GroupChatAgents::readingView)),
                    "queued" to answering.queued(id),
                )
                if (runCatching { stream.send("state", state) }.isFailure) return@StreamingResponseBody
                val gone = AtomicBoolean(false)
                var checked = System.nanoTime()
                presence.seen(group.workspaceId, reader)
                readers.whileReading(stream, gone = { gone.set(true) }) {
                    while (!gone.get() && hub.registered(id, queue)) {
                        /*
                         * Somebody a role no longer lets into the workspace
                         * loses its group chats with it - every read asks again,
                         * and a page left open must too, or it goes on hearing
                         * what it could no longer open. Asked now and then
                         * rather than per frame: two lookups by key.
                         */
                        if (System.nanoTime() - checked >= ACCESS_CHECK_NANOS) {
                            checked = System.nanoTime()
                            // Followed and still open: online, as a tab in view says it is.
                            presence.seen(group.workspaceId, reader)
                            if (!stillMember(group, reader, asker)) {
                                runCatching { stream.send("removed", mapOf<String, Any>()) }
                                break
                            }
                        }
                        val next = try {
                            queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
                        } catch (_: InterruptedException) {
                            break
                        } ?: continue
                        // Somebody taken out of the group chat stops hearing it at once.
                        if (next.event == "members" && chats.membersOf(id).none { it.userId == reader }) {
                            runCatching { stream.send("removed", mapOf<String, Any>()) }
                            break
                        }
                        // Which threads somebody opened is theirs alone to know.
                        if ((next.payload as? GroupChatThreadReadFrame)?.let { it.username != reader } == true) continue
                        if (runCatching { stream.send(next.event, next.payload) }.isFailure) break
                        if (next.event == "deleted") break
                    }
                }
            } finally {
                hub.leave(id, queue)
            }
        }
    }

    /** [GroupChats.isMember], asked as the person who opened the stream - this thread is the container's, not theirs. */
    private fun stillMember(group: GroupChat, reader: String, asker: SecurityContext): Boolean {
        val before = SecurityContextHolder.getContext()
        SecurityContextHolder.setContext(asker)
        return try {
            // A lookup that failed is not an answer: the next check asks again, rather than a database hiccup closing every page.
            runCatching { chats.isMember(group, reader) }.getOrDefault(true)
        } finally {
            SecurityContextHolder.setContext(before)
        }
    }

    private companion object {
        /** How often a quiet stream looks whether its reader has gone. */
        const val POLL_MILLIS = 1_000L

        /** How often a stream asks again whether its reader may still read the group chat. */
        val ACCESS_CHECK_NANOS = TimeUnit.SECONDS.toNanos(10)
    }
}
