package com.obdiitools.util

import com.obdiitools.data.SessionDataPoint
import kotlin.math.abs

/**
 * Offline implementation of Car Scanner's SpeedCalibrationModelV2 capture rules.
 * This only proposes a correction factor; it never changes live vehicle speed.
 */
object SpeedCalibrationAnalyzer {
    const val MINIMUM_GPS_SPEED_KPH = 80f
    const val MAX_PAIR_TIME_DELTA_MS = 300L
    const val MAX_SPEED_FLUCTUATION_KPH = 1f
    const val TARGET_WINDOW_MS = 10_000L

    data class Result(
        val completedWindows: Int,
        val factor: Double?,
        val averageGpsKph: Double?,
        val averageObdKph: Double?,
        val sampleCount: Int,
        val durationSeconds: Double?,
    )

    fun isEligiblePair(point: SessionDataPoint): Boolean {
        val gpsTime = point.gpsTimestampMs ?: return false
        val gpsSpeed = point.gpsSpeedKph ?: return false
        val obdSpeed = point.speedKph ?: return false
        val obdTime = point.obdTimestampMs ?: point.timestampMs
        return gpsSpeed >= MINIMUM_GPS_SPEED_KPH &&
            abs(gpsTime - obdTime) < MAX_PAIR_TIME_DELTA_MS &&
            obdSpeed > 0
    }

    fun analyze(points: List<SessionDataPoint>): Result {
        var samples = mutableListOf<Pair<Float, Float>>()
        var firstTime = 0L
        var lastGps = 0f
        var firstObd = 0f

        fun start(point: SessionDataPoint, gpsTime: Long, gps: Float, obd: Float) {
            firstTime = gpsTime
            lastGps = gps
            firstObd = obd
            samples = mutableListOf(gps to obd)
        }

        for (point in points.sortedBy { it.gpsTimestampMs ?: Long.MAX_VALUE }) {
            val gpsTime = point.gpsTimestampMs ?: continue
            val gps = point.gpsSpeedKph ?: continue
            val obd = point.speedKph ?: continue
            val obdTime = point.obdTimestampMs ?: point.timestampMs

            if (gps < MINIMUM_GPS_SPEED_KPH) {
                samples.clear()
                continue
            }
            val timeMatches = abs(gpsTime - obdTime) < MAX_PAIR_TIME_DELTA_MS
            if (samples.isEmpty()) {
                if (timeMatches && obd > 0f) start(point, gpsTime, gps, obd)
                continue
            }

            val speedsStable = abs(lastGps - gps) <= MAX_SPEED_FLUCTUATION_KPH &&
                abs(firstObd - obd) <= MAX_SPEED_FLUCTUATION_KPH
            if (!speedsStable) {
                samples.clear()
                if (timeMatches && obd > 0f) start(point, gpsTime, gps, obd)
                continue
            }
            if (!timeMatches) {
                samples.clear()
                continue
            }

            samples += gps to obd
            lastGps = gps
            if (gpsTime >= firstTime + TARGET_WINDOW_MS) {
                val averageGps = samples.sumOf { it.first.toDouble() } / samples.size
                val averageObd = samples.sumOf { it.second.toDouble() } / samples.size
                return Result(
                    completedWindows = 1,
                    factor = if (averageObd > 0.0) averageGps / averageObd else null,
                    averageGpsKph = averageGps,
                    averageObdKph = averageObd,
                    sampleCount = samples.size,
                    durationSeconds = (gpsTime - firstTime) / 1000.0,
                )
            }
        }
        return Result(0, null, null, null, samples.size, if (samples.isEmpty()) null else {
            val lastTime = points.mapNotNull { it.gpsTimestampMs }.maxOrNull() ?: firstTime
            ((lastTime - firstTime).coerceAtLeast(0L)) / 1000.0
        })
    }
}
