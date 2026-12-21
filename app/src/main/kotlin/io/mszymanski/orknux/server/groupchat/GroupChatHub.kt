package io.mszymanski.orknux.server.groupchat

import io.mszymanski.orknux.server.tuning.Tunable
import io.mszymanski.orknux.server.tuning.Tuning
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue

/** One thing that happened in a group chat, as a page following it is told. */
data class GroupChatEvent(val event: String, val payload: Any)

/**
 * Who is following which group chat, and what each of them is told.
 *
 * A chat's answer is followed through its `ChatGeneration`, which keeps one
 * answer's frames from the first; a group chat has no such single answer - it
 * is several people writing and several agents working, for as long as it is
 * open - so each page following it is a queue of its own and everything that
 * happens is put on every queue. What a page that arrives late needs to catch
 * up on is only the turns being worked on now, and [GroupChatAgents] answers
 * that from what it holds; everything older is in the thread, which the page
 * reads once.
 *
 * In memory and in this process, as the generations are: a page that reconnects
 * reads the thread again and follows from there.
 */
@Component
class GroupChatHub(private val tuning: Tuning = Tuning.DEFAULTS) {

    private val followers = ConcurrentHashMap<Long, MutableSet<LinkedBlockingQueue<GroupChatEvent>>>()

    /** A queue that hears everything said in [groupId] from now on, until [leave]. */
    fun follow(groupId: Long): LinkedBlockingQueue<GroupChatEvent> = follow(groupId, LinkedBlockingQueue(tuning[Tunable.GROUP_CHAT_FOLLOW_WAITING]))

    /**
     * Follows with a queue of the caller's own: a test's queue hears each event on the thread that said it, at
     * the instant it is said, which is how an ordering between saying and doing is checked without a race.
     */
    internal fun <Q : LinkedBlockingQueue<GroupChatEvent>> follow(groupId: Long, queue: Q): Q =
        queue.also { followers.computeIfAbsent(groupId) { ConcurrentHashMap.newKeySet() }.add(it) }

    fun leave(groupId: Long, queue: LinkedBlockingQueue<GroupChatEvent>) {
        followers[groupId]?.remove(queue)
    }

    /**
     * Tells everybody following [groupId]. A follower too far behind to take
     * more is dropped rather than waited for: its page reads the thread again
     * when it reconnects, and nobody else's page waits on it.
     */
    fun post(groupId: Long, event: String, payload: Any) {
        /*
         * Told once what it says is true: a page that hears "members changed"
         * and reads them again before the change has committed reads the old
         * ones and keeps them.
         */
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                object : org.springframework.transaction.support.TransactionSynchronization {
                    override fun afterCommit() = tell(groupId, event, payload)
                },
            )
        } else {
            tell(groupId, event, payload)
        }
    }

    /** Whether [queue] is still being told; one dropped for falling behind is not. */
    fun registered(groupId: Long, queue: LinkedBlockingQueue<GroupChatEvent>): Boolean = followers[groupId]?.contains(queue) == true

    private fun tell(groupId: Long, event: String, payload: Any) {
        val held = followers[groupId] ?: return
        val said = GroupChatEvent(event, payload)
        held.toList().forEach { queue -> if (!queue.offer(said)) held.remove(queue) }
    }

    /** How many are following [groupId]; for tests and nothing else. */
    fun following(groupId: Long): Int = followers[groupId]?.size ?: 0
}
