package io.mszymanski.orknux.server.chat

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Whoever has read an answer to its end can say the next thing at once.
 *
 * Over was said before the turn was let go, so a message sent in the moment between - a script's, or an MCP client's,
 * which send as soon as the stream closes - found a turn "running", joined it, and was given the answer it had just
 * read a second time (red once in CI, in RemarkBesideCallsTest).
 */
class ChatGenerationsReleaseTest {

    @Test
    fun `a reader who has seen the answer end finds the chat free for the next turn`() {
        val generations = ChatGenerations()
        val reader = Executors.newSingleThreadExecutor()
        try {
            val refused = (1..3_000).count { round ->
                val answer = ChatGeneration()
                assertThat(generations.registerIfIdle(CHAT, answer)).isTrue()
                val next = ChatGeneration()
                val claimed = reader.submit(
                    Callable {
                        answer.awaitOver(5_000)
                        generations.registerIfIdle(CHAT, next)
                    },
                )
                if (round % 3 == 0) Thread.yield()
                generations.release(CHAT, answer)
                claimed.get(5, TimeUnit.SECONDS).also { if (it) generations.release(CHAT, next) }.not()
            }
            assertThat(refused).isZero()
        } finally {
            reader.shutdownNow()
        }
    }

    private companion object {
        const val CHAT = 7L
    }
}
