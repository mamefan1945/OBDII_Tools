package com.obdiitools.obd

/**
 * Nissan ABS wheel-speed broadcast frames, validated 2026-12-30 on a 2016
 * Sentra (B17) with the wheel-speed hunt wizard: 284/285 at ~28-31 Hz,
 * counter incrementing, zero at rest; rolling scale fit vs GPS gave
 * 0.005 km/h/count (0.7% mean error; 1/175 rejected at 14.8%).
 *
 * 284: bytes0-1 FR, 2-3 FL (big-endian, 0.005 km/h/count),
 *      bytes4-5 vehicle speed (0.01 km/h/count), byte6 counter, byte7 checksum-ish.
 * 285: bytes0-1 RR, 2-3 RL, byte4 vehicle speed (km/h), byte6 counter.
 */
data class NissanWheelSpeeds(
    val frontLeftKph: Double? = null,
    val frontRightKph: Double? = null,
    val rearLeftKph: Double? = null,
    val rearRightKph: Double? = null,
    val vehicleSpeedKph: Double? = null,
    val capturedAtMs: Long = 0L,
) {
    val meanKph: Double?
        get() = listOfNotNull(frontLeftKph, frontRightKph, rearLeftKph, rearRightKph)
            .takeIf { it.size == 4 }?.average()
    val spreadKph: Double?
        get() = listOfNotNull(frontLeftKph, frontRightKph, rearLeftKph, rearRightKph)
            .takeIf { it.size == 4 }?.let { it.maxOrNull()!! - it.minOrNull()!! }
}

object NissanWheelSpeedProtocol {
    const val FRONT_FRAME_ID = 0x284
    const val REAR_FRAME_ID = 0x285
    const val WHEEL_SCALE_KPH_PER_COUNT = 0.005
    const val VEHICLE_SCALE_KPH_PER_COUNT = 0.01

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    /** Decode one frame into a partial update; null for other IDs/short frames. */
    fun decode(frameId: Int, data: ByteArray, capturedAtMs: Long): NissanWheelSpeeds? {
        if (data.size < 8) return null
        return when (frameId) {
            FRONT_FRAME_ID -> NissanWheelSpeeds(
                frontRightKph = u16(data, 0) * WHEEL_SCALE_KPH_PER_COUNT,
                frontLeftKph = u16(data, 2) * WHEEL_SCALE_KPH_PER_COUNT,
                vehicleSpeedKph = u16(data, 4) * VEHICLE_SCALE_KPH_PER_COUNT,
                capturedAtMs = capturedAtMs,
            )
            REAR_FRAME_ID -> NissanWheelSpeeds(
                rearRightKph = u16(data, 0) * WHEEL_SCALE_KPH_PER_COUNT,
                rearLeftKph = u16(data, 2) * WHEEL_SCALE_KPH_PER_COUNT,
                vehicleSpeedKph = (data[4].toInt() and 0xFF).toDouble(),
                capturedAtMs = capturedAtMs,
            )
            else -> null
        }
    }

    /** Merge a partial frame update into the running four-wheel state. */
    fun merge(current: NissanWheelSpeeds?, update: NissanWheelSpeeds): NissanWheelSpeeds =
        NissanWheelSpeeds(
            frontLeftKph = update.frontLeftKph ?: current?.frontLeftKph,
            frontRightKph = update.frontRightKph ?: current?.frontRightKph,
            rearLeftKph = update.rearLeftKph ?: current?.rearLeftKph,
            rearRightKph = update.rearRightKph ?: current?.rearRightKph,
            vehicleSpeedKph = update.vehicleSpeedKph ?: current?.vehicleSpeedKph,
            capturedAtMs = update.capturedAtMs,
        )
}
