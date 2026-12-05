package com.obdiitools.obd

import kotlin.math.roundToInt

enum class VehicleSpeedSource(val label: String) {
    MAZDA_DSC_WHEEL_AVERAGE("MAZDA DSC WHEEL AVG"),
    OBD_PID_0D("OBD PID 0D"),
}

data class WheelSpeedObservation(
    val speedKph: Int,
    val capturedAtMs: Long,
)

data class VehicleSpeedReading(
    val speedKph: Int,
    val source: VehicleSpeedSource,
    val capturedAtMs: Long,
    val contributingWheelCount: Int = 0,
    val wheelSpreadKph: Int? = null,
}

/**
 * Selects an operational speed source using vehicle-side readings only.
 *
 * GPS is deliberately not an input. Mazda DSC wheel speeds are preferred only
 * when at least three fresh, closely timed channels agree. Nissan's CVT7 speed
 * remains diagnostic until the 2016 Sentra signal is independently validated;
 * it therefore does not displace standard PID 0D yet.
 */
object VehicleSpeedResolver {
    const val MAX_WHEEL_SAMPLE_AGE_MS = 1_500L
    const val MAX_WHEEL_TIMESTAMP_SPAN_MS = 1_250L
    const val MAX_WHEEL_DEVIATION_FROM_MEDIAN_KPH = 8
    const val MAX_WHEEL_SPREAD_KPH = 12
    const val MAX_OBD_SAMPLE_AGE_MS = 3_000L

    fun resolve(
        make: String,
        model: String,
        obdSpeedKph: Int?,
        obdCapturedAtMs: Long?,
        wheelSpeeds: List<WheelSpeedObservation>,
        nowMs: Long,
    ): VehicleSpeedReading? {
        if (make.equals("Mazda", ignoreCase = true) &&
            model.contains("CX-5", ignoreCase = true)
        ) {
            val fresh = wheelSpeeds.filter {
                it.speedKph in 0..200 &&
                    it.capturedAtMs <= nowMs &&
                    nowMs - it.capturedAtMs <= MAX_WHEEL_SAMPLE_AGE_MS
            }
            if (fresh.size >= 3) {
                val oldest = fresh.minOf { it.capturedAtMs }
                val newest = fresh.maxOf { it.capturedAtMs }
                if (newest - oldest <= MAX_WHEEL_TIMESTAMP_SPAN_MS) {
                    val sorted = fresh.map { it.speedKph }.sorted()
                    val median = if (sorted.size % 2 == 0) {
                        (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
                    } else {
                        sorted[sorted.size / 2].toDouble()
                    }
                    val inliers = fresh.filter {
                        kotlin.math.abs(it.speedKph - median) <= MAX_WHEEL_DEVIATION_FROM_MEDIAN_KPH
                    }
                    if (inliers.size >= 3) {
                        val min = inliers.minOf { it.speedKph }
                        val max = inliers.maxOf { it.speedKph }
                        val spread = max - min
                        if (spread <= MAX_WHEEL_SPREAD_KPH) {
                            return VehicleSpeedReading(
                                speedKph = inliers.map { it.speedKph }.average().roundToInt(),
                                source = VehicleSpeedSource.MAZDA_DSC_WHEEL_AVERAGE,
                                capturedAtMs = inliers.maxOf { it.capturedAtMs },
                                contributingWheelCount = inliers.size,
                                wheelSpreadKph = spread,
                            )
                        }
                    }
                }
            }
        }

        val obdFresh = obdSpeedKph != null &&
            obdSpeedKph in 0..255 &&
            obdCapturedAtMs != null &&
            obdCapturedAtMs <= nowMs &&
            nowMs - obdCapturedAtMs <= MAX_OBD_SAMPLE_AGE_MS
        return if (obdFresh) {
            VehicleSpeedReading(
                speedKph = obdSpeedKph!!,
                source = VehicleSpeedSource.OBD_PID_0D,
                capturedAtMs = obdCapturedAtMs!!,
            )
        } else {
            null
        }
    }
}
