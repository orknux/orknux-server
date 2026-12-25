package io.mszymanski.orknux.server.database

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.memory.ChatMemoryRepository
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * Verifies that [ChatMemoryRepository.saveAll] participates in the application's
 * enclosing transaction instead of committing early on a private transaction manager.
 * Runs on both Postgres and SQLite. Issue #90.
 */
@SpringBootTest
class ChatMemoryTransactionTest(
    @Autowired val history: ChatMemoryRepository,
    @Autowired val transactions: PlatformTransactionManager,
) {

    @Test
    fun `rolling back the enclosing transaction rolls back messages saved by history saveAll`() {
        val conversationId = UUID.randomUUID().toString()
        val tx = TransactionTemplate(transactions)

        assertThatThrownBy {
            tx.executeWithoutResult {
                history.saveAll(conversationId, listOf(UserMessage("must not survive rollback")))
                throw IllegalStateException("simulated failure after saveAll")
            }
        }.isInstanceOf(IllegalStateException::class.java)

        assertThat(history.findByConversationId(conversationId)).isEmpty()
    }

    @Test
    fun `committing the enclosing transaction persists messages saved by history saveAll`() {
        val conversationId = UUID.randomUUID().toString()
        val tx = TransactionTemplate(transactions)

        try {
            tx.executeWithoutResult {
                history.saveAll(conversationId, listOf(UserMessage("persisted on commit")))
            }

            assertThat(history.findByConversationId(conversationId).map { it.text })
                .containsExactly("persisted on commit")
        } finally {
            history.deleteByConversationId(conversationId)
        }
    }
}
