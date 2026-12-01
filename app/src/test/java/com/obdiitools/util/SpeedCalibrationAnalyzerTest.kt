package com.obdiitools.util

import com.obdiitools.data.SessionDataPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedCalibrationAnalyzerTest {
    private fun point(time: Long, gps: Float = 100f, obd: Int = 96, delta: Long = 100L) =
        SessionDataPoint(
            sessionId = 1,
            timestampMs = time,
            speedKph = obd,
            gpsSpeedKph = gps,
            gpsTimestampMs = time + delta,
        )

    @Test fun calculatesCarScannerStyleFactorAfterStableTenSeconds() {
        val points = (0..10).map { point(it * 1_000L) }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(1, result.completedWindows)
        assertEquals(100.0 / 96.0, result.factor!!, 0.000001)
        assertEquals(11, result.sampleCount)
        assertEquals(10.0, result.durationSeconds!!, 0.000001)
    }

    @Test fun rejectsGpsObdPairsAtOrBeyondThreeHundredMilliseconds() {
        assertTrue(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, delta = 299L)))
        assertFalse(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, delta = 300L)))
        assertNull(SpeedCalibrationAnalyzer.analyze((0..10).map { point(it * 1_000L, delta = 300L) }).factor)
    }

    @Test fun requiresAtLeastEightyKph() {
        assertFalse(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, gps = 79.9f)))
        assertNull(SpeedCalibrationAnalyzer.analyze((0..10).map { point(it * 1_000L, gps = 79.9f) }).factor)
    }

    @Test fun resetsWhenSpeedIsNotStable() {
        val points = (0..12).map { index ->
            when (index) {
                5 -> point(index * 1_000L, gps = 102f)
                else -> point(index * 1_000L)
            }
        }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(0, result.completedWindows)
        assertNull(result.factor)
    }

    @Test fun rejectsZeroObdSpeed() {
        assertFalse(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, obd = 0)))
    }
}
