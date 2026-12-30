package com.obdiitools.util

import com.obdiitools.obd.CanFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelSpeedHuntTest {

    private fun frame(id: String, counter: Int, wheelRaw: Int = 0): CanFrame {
        val hi = (wheelRaw shr 8) and 0xFF
        val lo = wheelRaw and 0xFF
        return CanFrame(id, listOf(hi, lo, hi, lo, 0, 0, counter and 0xFF, 0), "$id test")
    }

    @Test
    fun presenceDetectsCounterAndZeroAtRest() {
        val frames = (0 until 50).map { frame("284", it) } + (0 until 50).map { frame("285", it) }
        val result = WheelSpeedHunt.analyzePresence(frames, 1000)
        assertTrue(result.present("284"))
        assertEquals("284", result.frontId)
        assertEquals("285", result.rearId)
        val stat = result.stats.first { it.id == "284" }
        assertTrue(stat.counterIncrementing)
        assertEquals(true, stat.wheelBytesZeroAtRest)
        assertEquals(50.0, stat.rateHz, 0.001)
        assertFalse(result.present("29A"))
    }

    @Test
    fun presenceEmptyIsNotEvidence() {
        val result = WheelSpeedHunt.analyzePresence(emptyList(), 15_000)
        assertEquals(0, result.totalFrames)
        assertTrue(WheelSpeedHunt.verdictText(result, null).contains("monitor/adapter problem"))
    }

    @Test
    fun scaleFitPicksOpendbcScaleWhenDataMatches() {
        // raw 8000 counts at 0.005 = 40 km/h GPS.
        val samples = (0 until 20).map { i ->
            WheelSpeedHunt.RollingSample(
                elapsedMs = i * 200L,
                frontRightRaw = 8000, frontLeftRaw = 8000,
                rearRightRaw = 8000, rearLeftRaw = 8000,
                gpsKph = 40.0, pid0dKph = 38.0,
            )
        }
        val rolling = WheelSpeedHunt.analyzeRolling(samples, 4000)
        assertEquals(0.005, rolling.bestGpsFit!!.scale, 0.0000001)
        assertEquals(0.005, rolling.fittedScaleVsGps!!, 0.0000001)
        assertEquals(0.0, rolling.fourWheelSpreadPercent!!, 0.001)
    }

    @Test
    fun scaleFitPicksQashqaiScaleWhenDataMatches() {
        // raw 7000 counts at 1/175 = 40 km/h GPS.
        val samples = (0 until 20).map { i ->
            WheelSpeedHunt.RollingSample(
                elapsedMs = i * 200L,
                frontRightRaw = 7000, frontLeftRaw = 7000,
                rearRightRaw = 7000, rearLeftRaw = 7000,
                gpsKph = 40.0, pid0dKph = null,
            )
        }
        val rolling = WheelSpeedHunt.analyzeRolling(samples, 4000)
        assertEquals(1.0 / 175.0, rolling.bestGpsFit!!.scale, 0.0000001)
    }
}
