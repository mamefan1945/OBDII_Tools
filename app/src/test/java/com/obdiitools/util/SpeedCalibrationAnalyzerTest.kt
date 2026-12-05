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
            obdTimestampMs = time,
            speedKph = obd,
            gpsSpeedKph = gps,
            gpsTimestampMs = time + delta,
            gpsSpeedAccuracyMps = 0.5f,
        )

    @Test fun interpolatesIndependentStreamsAndCalculatesStableWindowFactor() {
        // OBD is sampled on whole seconds; GPS arrives 100 ms later.
        // The final OBD-only point brackets the final GPS reading.
        val points = (0..11).map { point(it * 1_000L) }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(1, result.completedWindows)
        assertEquals(100.0 / 96.0, result.factor!!, 0.000001)
        assertEquals(11, result.sampleCount)
        assertEquals(10.0, result.durationSeconds!!, 0.000001)
        assertEquals(11, result.interpolatedSampleCount)
    }

    @Test fun acceptsOrdinaryRoadSpeedsAndLooserDirectPairTiming() {
        assertTrue(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, gps = 35f, delta = 1_200L)))
        assertFalse(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, gps = 19.9f)))
        assertNull(SpeedCalibrationAnalyzer.analyze((0..11).map {
            point(it * 1_000L, gps = 19.9f)
        }).factor)
    }

    @Test fun aggregatesMultipleStableWindowsUsingMedianFactor() {
        val points = (0..22).map { point(it * 1_000L) }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(2, result.completedWindows)
        assertEquals(100.0 / 96.0, result.factor!!, 0.000001)
    }

    @Test fun findsStableWindowAfterAnEarlierTransientSpeedFluctuation() {
        // A single early GPS spike invalidates windows beginning before t=6s,
        // but must not prevent a later complete stable 10-second interval.
        val points = (0..20).map { index ->
            if (index == 5) point(index * 1_000L, gps = 104f)
            else point(index * 1_000L)
        }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(1, result.completedWindows)
        assertEquals(100.0 / 96.0, result.factor!!, 0.000001)
        assertEquals(11, result.sampleCount)
    }

    @Test fun evaluatesOverlappingCandidateStartsWithoutDoubleCountingStableCruise() {
        val points = (0..22).map { point(it * 1_000L) }
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(2, result.completedWindows)
        assertEquals(22, result.sampleCount)
    }

    @Test fun rejectsInterpolationAcrossLargeObdGaps() {
        val points = listOf(
            point(0L), point(1_000L), point(2_000L),
            point(8_000L), point(9_000L), point(10_000L), point(11_000L),
        )
        val result = SpeedCalibrationAnalyzer.analyze(points)
        assertEquals(0, result.completedWindows)
        assertNull(result.factor)
    }

    @Test fun rejectsZeroObdSpeed() {
        assertFalse(SpeedCalibrationAnalyzer.isEligiblePair(point(1_000L, obd = 0)))
    }
}
