package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.attachment.InstallationSettings
import io.mszymanski.orknux.server.chat.ChatDisabledException
import io.mszymanski.orknux.server.stream.ReaderWatch
import io.mszymanski.orknux.server.stream.ServerSentEvents
import io.mszymanski.orknux.server.stream.Untimed
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.MediaType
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
    private val settings: InstallationSettings,
    private val readers: ReaderWatch,
    private val mapper: ObjectMapper,
) {

    @Untimed
    @GetMapping("/api/group-chats/{id}/follow", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun follow(@PathVariable id: Long, response: HttpServletResponse): StreamingResponseBody {
        if (!settings.chatEnabled()) throw ChatDisabledException()
        chats.requireMember(id)
        response.setHeader("Cache-Control", "no-cache, no-transform")
        response.setHeader("X-Accel-Buffering", "no")
        val reader = chats.currentUser()
        return StreamingResponseBody { _ ->
            val stream = ServerSentEvents(response, mapper)
            // Listening before the state is read, so nothing falls between the two; a frame in both is numbered, and drawn once.
            val queue = hub.follow(id)
            try {
                val working = answering.working(id)
                val state = mapOf(
                    "working" to listOfNotNull(working?.let { GroupChatAgents.workingView(it) + ("frames" to it.frames.toList()) }),
                )
                if (runCatching { stream.send("state", state) }.isFailure) return@StreamingResponseBody
                val gone = AtomicBoolean(false)
                readers.whileReading(stream, gone = { gone.set(true) }) {
                    while (!gone.get() && hub.registered(id, queue)) {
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
                        if (runCatching { stream.send(next.event, next.payload) }.isFailure) break
                        if (next.event == "deleted") break
                    }
                }
            } finally {
                hub.leave(id, queue)
            }
        }
    }

    private companion object {
        /** How often a quiet stream looks whether its reader has gone. */
        const val POLL_MILLIS = 1_000L
    }
}
