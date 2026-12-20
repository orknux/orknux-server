package io.mszymanski.orknux.server.groupchat

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * What the tracker says in the channels linked to it (#47): "Claude claimed #44", "Claude filed #45 ...",
 * "Claude moved #44 to In progress" - one short line each, so who does what is visible where people talk.
 *
 * A line is a message in the channel's thread under the tracker's own name ([GroupChats.sayAsTracker]), told
 * to every page following it and handed to the members' clients as any message is. It wakes no agent: it has
 * no author to answer. Said once the change it reports has committed, in a transaction of its own - an issue
 * saved and a line that failed to be written are two things, and neither takes the other back.
 */
@Service
class TrackerLines(
    private val groups: GroupChatRepository,
    private val chats: GroupChats,
    private val hub: GroupChatHub,
    transactions: PlatformTransactionManager,
) {

    private val log = LoggerFactory.getLogger(javaClass)

    private val separate = TransactionTemplate(transactions).also { it.propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    /** Says [line] in every channel of [workspaceId] linked to the tracker, after the surrounding transaction commits. */
    fun say(workspaceId: Long, line: String) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit() = post(workspaceId, line)
                },
            )
        } else {
            post(workspaceId, line)
        }
    }

    private fun post(workspaceId: Long, line: String) {
        try {
            groups.trackerLinkedIn(workspaceId).forEach { group ->
                val id = requireNotNull(group.id)
                // The page is told inside the line's own transaction, so it hears once that has committed.
                separate.executeWithoutResult { hub.post(id, "message", GroupChatMessageView.of(chats.sayAsTracker(id, line))) }
            }
        } catch (failure: Exception) {
            log.warn("The tracker's line \"{}\" could not be said in workspace {}'s channels: {}", line, workspaceId, failure.message)
        }
    }
}
