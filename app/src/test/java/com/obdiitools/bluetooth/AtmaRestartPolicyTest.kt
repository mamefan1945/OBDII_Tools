package com.obdiitools.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AtmaRestartPolicyTest {

    @Test
    fun restartsAfterStopsThatProducedFrames() {
        val policy = AtmaRestartPolicy()
        repeat(20) { assertTrue(policy.onStreamStopped(framesSinceStart = 9)) }
        assertEquals(20, policy.restartCount)
    }

    @Test
    fun givesUpAfterFiveConsecutiveZeroFrameStops() {
        val policy = AtmaRestartPolicy()
        repeat(4) { assertTrue(policy.onStreamStopped(framesSinceStart = 0)) }
        assertFalse(policy.onStreamStopped(framesSinceStart = 0))
        assertEquals(4, policy.restartCount)
    }

    @Test
    fun framesResetZeroFrameStreak() {
        val policy = AtmaRestartPolicy()
        repeat(4) { assertTrue(policy.onStreamStopped(framesSinceStart = 0)) }
        assertTrue(policy.onStreamStopped(framesSinceStart = 1))
        repeat(4) { assertTrue(policy.onStreamStopped(framesSinceStart = 0)) }
        assertFalse(policy.onStreamStopped(framesSinceStart = 0))
    }

    @Test
    fun statusLineRoundTrips() {
        val line = atmaRestartStatusLine(3, "adapter prompt BUFFER FULL")
        assertEquals(3, parseAtmaRestartCount(line))
        assertNull(parseAtmaRestartCount("284 00 00 00 00 00 00 6B F1"))
    }
}
