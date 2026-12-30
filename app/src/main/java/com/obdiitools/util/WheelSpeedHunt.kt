package com.obdiitools.util

import com.obdiitools.obd.CanFrame
import kotlin.math.abs

/**
 * Pure analysis for the Nissan wheel-speed hunt.
 *
 * Documented candidates (same-era Nissan, unverified on the 2016 Sentra B17):
 *  - 0x284 front / 0x285 rear (Qashqai J10, commaai opendbc Nissan)
 *  - 0x29A front / 0x29B rear (X-Trail variant layout)
 * Layout: bytes 0-1 = right wheel, bytes 2-3 = left wheel, big-endian
 * unsigned; byte 6 (index 6) is a rolling counter. Scale is disputed:
 * Qashqai source says 1/175 km/h per count, opendbc says 0.005 km/h per
 * count (~14% apart), so the wizard fits both against GPS/PID 0D.
 */
object WheelSpeedHunt {

    val CANDIDATE_IDS = listOf("284", "285", "29A", "29B", "286", "354", "280")
    val FRONT_IDS = listOf("284", "29A")
    val REAR_IDS = listOf("285", "29B")
    val SCALE_CANDIDATES = listOf(0.005, 1.0 / 175.0)

    data class IdStats(
        val id: String,
        val count: Int,
        val rateHz: Double,
        val counterIncrementing: Boolean,
        val counterSamples: Int,
        val wheelBytesZeroAtRest: Boolean?,
        val lastDataHex: String?,
    )

    data class PresenceResult(
        val durationMs: Long,
        val totalFrames: Int,
        val distinctIds: Int,
        val stats: List<IdStats>,
        val topIds: List<Pair<String, Int>>,
        val error: String?,
    ) {
        fun present(id: String): Boolean = stats.firstOrNull { it.id == id }?.let { it.count > 0 } == true
        val frontId: String? get() = FRONT_IDS.firstOrNull { present(it) }
        val rearId: String? get() = REAR_IDS.firstOrNull { present(it) }
    }

    /** One rolling sample: raw wheel counts plus independent speed references. */
    data class RollingSample(
        val elapsedMs: Long,
        val frontRightRaw: Int?,
        val frontLeftRaw: Int?,
        val rearRightRaw: Int?,
        val rearLeftRaw: Int?,
        val gpsKph: Double?,
        val pid0dKph: Double?,
    ) {
        val meanRaw: Double?
            get() = listOfNotNull(frontRightRaw, frontLeftRaw, rearRightRaw, rearLeftRaw)
                .takeIf { it.size >= 2 }?.average()
    }

    data class ScaleFit(
        val scale: Double,
        val sampleCount: Int,
        val meanAbsErrorKph: Double,
        val meanAbsPercentError: Double,
    )

    data class RollingResult(
        val durationMs: Long,
        val samples: List<RollingSample>,
        val gpsFits: List<ScaleFit>,
        val pid0dFits: List<ScaleFit>,
        val fittedScaleVsGps: Double?,
        val fourWheelSpreadPercent: Double?,
        val maxGpsKph: Double?,
        val error: String?,
    ) {
        val bestGpsFit: ScaleFit? get() = gpsFits.minByOrNull { it.meanAbsPercentError }
    }

    fun analyzePresence(
        frames: List<CanFrame>,
        durationMs: Long,
        error: String? = null,
    ): PresenceResult {
        val byId = frames.groupBy { it.id.uppercase() }
        val stats = CANDIDATE_IDS.map { id ->
            val list = byId[id].orEmpty()
            val counters = list.mapNotNull { it.data.getOrNull(6) }
            val increments = counters.zipWithNext().count { (a, b) -> b == (a + 1) and 0xFF }
            val wheelFrames = list.filter { it.data.size >= 4 }
            IdStats(
                id = id,
                count = list.size,
                rateHz = if (durationMs > 0) list.size * 1000.0 / durationMs else 0.0,
                counterIncrementing = counters.size >= 3 && increments >= (counters.size - 1) * 0.8,
                counterSamples = counters.size,
                wheelBytesZeroAtRest = wheelFrames.takeIf { it.isNotEmpty() }
                    ?.all { f -> (0..3).all { f.data[it] == 0 } },
                lastDataHex = list.lastOrNull()?.dataHex,
            )
        }
        return PresenceResult(
            durationMs = durationMs,
            totalFrames = frames.size,
            distinctIds = byId.size,
            stats = stats,
            topIds = byId.entries.sortedByDescending { it.value.size }.take(15)
                .map { it.key to it.value.size },
            error = error,
        )
    }

    /** Big-endian unsigned 16-bit at [offset], or null if frame too short. */
    fun rawWheel(data: List<Int>, offset: Int): Int? {
        if (data.size < offset + 2) return null
        return (data[offset] shl 8) or data[offset + 1]
    }

    fun fitScale(samples: List<RollingSample>, reference: (RollingSample) -> Double?): List<ScaleFit> {
        val usable = samples.mapNotNull { s ->
            val raw = s.meanRaw ?: return@mapNotNull null
            val ref = reference(s) ?: return@mapNotNull null
            if (raw <= 0 || ref < 10.0) null else raw to ref
        }
        if (usable.size < 5) return emptyList()
        return SCALE_CANDIDATES.map { scale ->
            val errors = usable.map { (raw, ref) -> abs(raw * scale - ref) }
            val pct = usable.map { (raw, ref) -> abs(raw * scale - ref) / ref * 100.0 }
            ScaleFit(scale, usable.size, errors.average(), pct.average())
        }
    }

    /** Least-squares scale through origin: sum(raw*ref)/sum(raw^2). */
    fun fittedScale(samples: List<RollingSample>, reference: (RollingSample) -> Double?): Double? {
        val usable = samples.mapNotNull { s ->
            val raw = s.meanRaw ?: return@mapNotNull null
            val ref = reference(s) ?: return@mapNotNull null
            if (raw <= 0 || ref < 10.0) null else raw to ref
        }
        if (usable.size < 5) return null
        val num = usable.sumOf { (raw, ref) -> raw * ref }
        val den = usable.sumOf { (raw, _) -> raw * raw }
        return if (den > 0) num / den else null
    }

    fun analyzeRolling(
        samples: List<RollingSample>,
        durationMs: Long,
        error: String? = null,
    ): RollingResult {
        val spreads = samples.mapNotNull { s ->
            val wheels = listOfNotNull(s.frontRightRaw, s.frontLeftRaw, s.rearRightRaw, s.rearLeftRaw)
            val mean = s.meanRaw ?: return@mapNotNull null
            if (wheels.size < 4 || mean <= 0) null
            else (wheels.max() - wheels.min()) / mean * 100.0
        }
        return RollingResult(
            durationMs = durationMs,
            samples = samples,
            gpsFits = fitScale(samples) { it.gpsKph },
            pid0dFits = fitScale(samples) { it.pid0dKph },
            fittedScaleVsGps = fittedScale(samples) { it.gpsKph },
            fourWheelSpreadPercent = spreads.takeIf { it.isNotEmpty() }?.sorted()?.let { it[it.size / 2] },
            maxGpsKph = samples.mapNotNull { it.gpsKph }.maxOrNull(),
            error = error,
        )
    }

    fun verdictText(presence: PresenceResult?, rolling: RollingResult?): String {
        val sb = StringBuilder()
        sb.appendLine("Wheel-speed hunt verdict")
        if (presence == null) {
            sb.appendLine("Presence test: not run")
        } else {
            sb.appendLine(
                "Presence test: ${presence.totalFrames} frames, ${presence.distinctIds} distinct IDs " +
                    "in ${presence.durationMs / 1000}s" +
                    (presence.error?.let { " (error: $it)" } ?: "")
            )
            presence.stats.forEach { s ->
                sb.appendLine(
                    "  ${s.id}: " + if (s.count == 0) "ABSENT" else
                        "PRESENT count=${s.count} rate=${"%.1f".format(s.rateHz)}Hz " +
                            "counter=${if (s.counterIncrementing) "incrementing" else "not confirmed"} " +
                            "wheelBytesZeroAtRest=${s.wheelBytesZeroAtRest} last=${s.lastDataHex}"
                )
            }
            if (presence.totalFrames == 0) {
                sb.appendLine("  No CAN frames at all: monitor/adapter problem, not evidence about the car.")
            } else {
                sb.appendLine("  Top IDs: " + presence.topIds.joinToString { "${it.first}x${it.second}" })
            }
            sb.appendLine("  Front frame: ${presence.frontId ?: "none"}, rear frame: ${presence.rearId ?: "none"}")
        }
        if (rolling == null) {
            sb.appendLine("Rolling capture: not run")
        } else {
            sb.appendLine(
                "Rolling capture: ${rolling.samples.size} samples in ${rolling.durationMs / 1000}s, " +
                    "max GPS ${rolling.maxGpsKph?.let { "%.1f km/h".format(it) } ?: "n/a"}" +
                    (rolling.error?.let { " (error: $it)" } ?: "")
            )
            rolling.gpsFits.forEach { f ->
                sb.appendLine(
                    "  scale ${"%.6f".format(f.scale)} vs GPS: mean abs error " +
                        "${"%.2f".format(f.meanAbsErrorKph)} km/h (${"%.1f".format(f.meanAbsPercentError)}%, n=${f.sampleCount})"
                )
            }
            rolling.pid0dFits.forEach { f ->
                sb.appendLine(
                    "  scale ${"%.6f".format(f.scale)} vs PID 0D: mean abs error " +
                        "${"%.2f".format(f.meanAbsErrorKph)} km/h (${"%.1f".format(f.meanAbsPercentError)}%, n=${f.sampleCount})"
                )
            }
            rolling.fittedScaleVsGps?.let {
                sb.appendLine("  Fitted scale vs GPS: ${"%.6f".format(it)} km/h/count")
            }
            rolling.fourWheelSpreadPercent?.let {
                sb.appendLine("  Median four-wheel spread: ${"%.1f".format(it)}% of mean")
            }
            val best = rolling.bestGpsFit
            val confidence = when {
                presence?.frontId == null && presence?.rearId == null -> "no candidate frames; wheel speeds not on these IDs (or monitor failed)"
                best == null -> "frames present but rolling data insufficient to settle scale"
                best.meanAbsPercentError < 3.0 -> "high: scale ${"%.6f".format(best.scale)} matches GPS within ${"%.1f".format(best.meanAbsPercentError)}%"
                best.meanAbsPercentError < 8.0 -> "medium: best scale ${"%.6f".format(best.scale)}, ${"%.1f".format(best.meanAbsPercentError)}% mean error vs GPS"
                else -> "low: neither documented scale fits GPS well; layout/scale needs raw-capture analysis"
            }
            sb.appendLine("Confidence: $confidence")
        }
        return sb.toString().trimEnd()
    }
}
