package io.mszymanski.orknux.server.database

import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepository
import org.springframework.ai.chat.memory.repository.jdbc.JdbcChatMemoryRepositoryDialect
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import javax.sql.DataSource

/**
 * Wires Spring AI's [JdbcChatMemoryRepository] onto the application's own
 * [PlatformTransactionManager] ([OneWriterTransactionManager] / `JpaTransactionManager`).
 *
 * Spring AI's auto-configuration builds [JdbcChatMemoryRepository] without passing a
 * transaction manager, so it falls back to a private `DataSourceTransactionManager`
 * that commits in the middle of an enclosing JPA transaction (and bypasses SQLite's
 * fair writer lock). Providing the bean here makes `saveAll` join the caller's
 * transaction so messages commit or roll back atomically with the metadata written
 * alongside them. Issue #90.
 */
@Configuration
class ChatMemoryConfig {

    @Bean
    fun jdbcChatMemoryRepository(
        jdbcTemplate: JdbcTemplate,
        dataSource: DataSource,
        transactions: PlatformTransactionManager,
    ): JdbcChatMemoryRepository = JdbcChatMemoryRepository.builder()
        .jdbcTemplate(jdbcTemplate)
        .dialect(JdbcChatMemoryRepositoryDialect.from(dataSource))
        .transactionManager(transactions)
        .build()
}
