package com.obdiitools.util

import com.obdiitools.data.SessionDataPoint
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Independent GPS/OBD speed comparison using bounded timestamp interpolation. */
object SpeedCalibrationAnalyzer {
    const val MINIMUM_GPS_SPEED_KPH = 20f
    const val MAX_OBD_BRACKET_GAP_MS = 1_500L
    const val MAX_GPS_SPEED_ACCURACY_MPS = 2.5f
    const val MAX_SPEED_RANGE_KPH = 2.5f
    const val TARGET_WINDOW_MS = 10_000L
    const val MAX_ALIGNED_SAMPLE_GAP_MS = 2_500L
    const val MINIMUM_WINDOW_SAMPLES = 8

    data class Result(
        val completedWindows: Int,
        val factor: Double?,
        val averageGpsKph: Double?,
        val averageObdKph: Double?,
        val sampleCount: Int,
        val durationSeconds: Double?,
        val interpolatedSampleCount: Int = 0,
    )

    private data class SpeedSample(val timeMs: Long, val speedKph: Float)
    private data class AlignedSample(val timeMs: Long, val gpsKph: Float, val obdKph: Float)

    /** Direct-pair indicator for CSV rows; full analysis also uses interpolation. */
    fun isEligiblePair(point: SessionDataPoint): Boolean {
        val gpsTime = point.gpsTimestampMs ?: return false
        val gpsSpeed = point.gpsSpeedKph ?: return false
        val obdSpeed = point.speedKph ?: return false
        val obdTime = point.obdTimestampMs ?: point.timestampMs
        val accuracy = point.gpsSpeedAccuracyMps
        return gpsSpeed >= MINIMUM_GPS_SPEED_KPH &&
            abs(gpsTime - obdTime) <= MAX_OBD_BRACKET_GAP_MS &&
            (accuracy == null || accuracy <= MAX_GPS_SPEED_ACCURACY_MPS) &&
            obdSpeed > 0
    }

    fun analyze(points: List<SessionDataPoint>): Result {
        val obd = points.mapNotNull { point ->
            val speed = point.speedKph?.toFloat() ?: return@mapNotNull null
            val time = point.obdTimestampMs ?: point.timestampMs
            if (speed <= 0f) null else SpeedSample(time, speed)
        }.distinctBy { it.timeMs }.sortedBy { it.timeMs }
        if (obd.size < 2) return emptyResult()

        val gps = points.mapNotNull { point ->
            val time = point.gpsTimestampMs ?: return@mapNotNull null
            val speed = point.gpsSpeedKph ?: return@mapNotNull null
            val accuracy = point.gpsSpeedAccuracyMps
            if (speed < MINIMUM_GPS_SPEED_KPH ||
                (accuracy != null && accuracy > MAX_GPS_SPEED_ACCURACY_MPS)) null
            else SpeedSample(time, speed)
        }.distinctBy { it.timeMs }.sortedBy { it.timeMs }

        val aligned = gps.mapNotNull { sample ->
            interpolateObd(sample.timeMs, obd)?.let {
                AlignedSample(sample.timeMs, sample.speedKph, it)
            }
        }
        if (aligned.size < MINIMUM_WINDOW_SAMPLES) return emptyResult(aligned.size)

        // Test every possible start. The former greedy candidate could be poisoned by
        // one early speed fluctuation and discard a later, genuinely stable interval.
        // Accepted windows are non-overlapping so a long cruise is not over-weighted.
        val windows = mutableListOf<List<AlignedSample>>()
        var startIndex = 0
        while (startIndex < aligned.size - MINIMUM_WINDOW_SAMPLES + 1) {
            val startTime = aligned[startIndex].timeMs
            var endIndex = startIndex + 1
            var reachedDuration = false
            var brokenByGap = false
            while (endIndex < aligned.size) {
                val previous = aligned[endIndex - 1]
                val current = aligned[endIndex]
                if (current.timeMs - previous.timeMs > MAX_ALIGNED_SAMPLE_GAP_MS) {
                    brokenByGap = true
                    break
                }
                if (current.timeMs - startTime >= TARGET_WINDOW_MS) {
                    reachedDuration = true
                    break
                }
                endIndex++
            }

            if (!reachedDuration) {
                startIndex++
                continue
            }
            val candidate = aligned.subList(startIndex, endIndex + 1)
            val gpsRange = candidate.maxOf { it.gpsKph } - candidate.minOf { it.gpsKph }
            val obdRange = candidate.maxOf { it.obdKph } - candidate.minOf { it.obdKph }
            if (!brokenByGap && candidate.size >= MINIMUM_WINDOW_SAMPLES &&
                gpsRange <= MAX_SPEED_RANGE_KPH && obdRange <= MAX_SPEED_RANGE_KPH) {
                windows.add(candidate.toList())
                startIndex = endIndex + 1
            } else {
                startIndex++
            }
        }

        if (windows.isEmpty()) return Result(
            completedWindows = 0, factor = null, averageGpsKph = null,
            averageObdKph = null, sampleCount = aligned.size,
            durationSeconds = if (aligned.size >= 2)
                (aligned.last().timeMs - aligned.first().timeMs) / 1000.0 else null,
            interpolatedSampleCount = aligned.size,
        )

        val windowGps = windows.map { it.map { s -> s.gpsKph.toDouble() }.average() }
        val windowObd = windows.map { it.map { s -> s.obdKph.toDouble() }.average() }
        val factors = windows.indices.map { windowGps[it] / windowObd[it] }.sorted()
        val medianFactor = if (factors.size % 2 == 1) factors[factors.size / 2]
            else (factors[factors.size / 2 - 1] + factors[factors.size / 2]) / 2.0
        val totalSamples = windows.sumOf { it.size }
        val averageGps = windows.indices.sumOf { windowGps[it] * windows[it].size } / totalSamples
        val averageObd = windows.indices.sumOf { windowObd[it] * windows[it].size } / totalSamples
        val duration = windows.sumOf { (it.last().timeMs - it.first().timeMs).coerceAtLeast(0L) } / 1000.0

        return Result(
            completedWindows = windows.size,
            factor = medianFactor.takeIf { averageObd > 0.0 },
            averageGpsKph = averageGps,
            averageObdKph = averageObd,
            sampleCount = totalSamples,
            durationSeconds = duration,
            interpolatedSampleCount = aligned.size,
        )
    }

    private fun interpolateObd(timeMs: Long, samples: List<SpeedSample>): Float? {
        val index = samples.binarySearch { it.timeMs.compareTo(timeMs) }
        if (index >= 0) return samples[index].speedKph
        val insertion = -index - 1
        if (insertion <= 0 || insertion >= samples.size) return null
        val before = samples[insertion - 1]
        val after = samples[insertion]
        val beforeGap = timeMs - before.timeMs
        val afterGap = after.timeMs - timeMs
        if (beforeGap < 0L || afterGap < 0L ||
            beforeGap > MAX_OBD_BRACKET_GAP_MS || afterGap > MAX_OBD_BRACKET_GAP_MS) return null
        val span = after.timeMs - before.timeMs
        if (span <= 0L || span > MAX_OBD_BRACKET_GAP_MS * 2) return null
        val fraction = beforeGap.toFloat() / span.toFloat()
        return before.speedKph + (after.speedKph - before.speedKph) * fraction
    }

    private fun emptyResult(count: Int = 0) = Result(
        completedWindows = 0, factor = null, averageGpsKph = null,
        averageObdKph = null, sampleCount = count,
        durationSeconds = null, interpolatedSampleCount = count,
    )
}
