package io.mszymanski.orknux.workflow.script

import io.mszymanski.orknux.workflow.ExecutionKnob
import io.mszymanski.orknux.workflow.ExecutionTuning
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The wall between one large file and the rest of the server: a budget of a
 * thousand megabytes here (10% of a 10 GB heap), five copies a read.
 */
class GuestMemoryTest {

    private val mb = 1024L * 1024

    private fun wall(waitSeconds: Int = 0) = GuestMemory(
        tuning = ExecutionTuning {
            when (it) {
                ExecutionKnob.LARGE_FILES_HEAP_PERCENT -> 10
                ExecutionKnob.LARGE_FILES_WAIT_SECONDS -> waitSeconds
                else -> it.fallback
            }
        },
        heap = { 10_000 * mb },
    )

    @Test
    fun `a file that could never fit is refused at once, pointing at the box`() {
        val memory = wall()
        assertThatThrownBy { memory.scoped { memory.charge(300 * mb, "\"slack.F1\"") } }
            .isInstanceOf(GuestMemory.Refused::class.java)
            .hasMessageContaining("\"slack.F1\" is 300 MB")
            .hasMessageContaining("orkbox_import")
        assertThat(memory.heldBytes()).isZero()
    }

    @Test
    fun `what a call charged is held until it ends, and a second waits for room or is refused`() {
        val memory = wall()
        memory.scoped {
            memory.charge(150 * mb, "\"a\"")
            assertThat(memory.heldBytes()).isEqualTo(750 * mb)
            // A second call on another thread finds the room taken.
            var refused: Throwable? = null
            Thread { runCatching { memory.scoped { memory.charge(100 * mb, "\"b\"") } }.onFailure { refused = it } }
                .apply { start(); join() }
            assertThat(refused).isInstanceOf(GuestMemory.Refused::class.java)
            assertThat((refused as GuestMemory.Refused).settled).isFalse()
            assertThat(refused!!.message).contains("other large files already take")
        }
        assertThat(memory.heldBytes()).isZero()
    }

    @Test
    fun `a read waiting for room goes ahead once the call holding it ends`() {
        val memory = wall(waitSeconds = 10)
        val holding = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        Thread {
            memory.scoped {
                memory.charge(150 * mb, "\"a\"")
                holding.countDown()
                letGo.await(10, TimeUnit.SECONDS)
            }
        }.start()
        holding.await(5, TimeUnit.SECONDS)
        Thread { Thread.sleep(300); letGo.countDown() }.start()

        memory.scoped { memory.charge(100 * mb, "\"b\"") }
        assertThat(memory.heldBytes()).isZero()
    }

    @Test
    fun `small reads and reads outside a sandbox call are never stopped`() {
        val memory = wall()
        memory.charge(5_000 * mb, "\"outside\"")
        memory.scoped { repeat(100) { memory.charge(1 * mb, "\"small\"") } }
        assertThat(memory.heldBytes()).isZero()
    }
}
