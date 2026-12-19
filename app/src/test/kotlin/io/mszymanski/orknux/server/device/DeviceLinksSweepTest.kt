package io.mszymanski.orknux.server.device

import io.mszymanski.orknux.server.tuning.Tuning
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.context.ApplicationEventPublisher

/**
 * The sweep's thread ends with its context. Left looping it held DeviceLinks
 * and, through the publisher, the context itself: the suite closes contexts as
 * it goes, kept every one in memory, and ran out of its heap on both engines.
 */
class DeviceLinksSweepTest {
    @Test
    fun `the sweep stops when the context closes`() {
        val links = DeviceLinks(mock(Tuning::class.java), mock(ApplicationEventPublisher::class.java))
        val sweeper = requireNotNull(links.sweeper)
        assertThat(sweeper.isAlive).isTrue()

        links.stop()
        sweeper.join(2_000)

        assertThat(sweeper.isAlive).isFalse()
    }

    @Test
    fun `nobody listening, no clock`() {
        assertThat(DeviceLinks(mock(Tuning::class.java)).sweeper).isNull()
    }
}
