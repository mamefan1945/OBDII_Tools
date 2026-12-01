package com.obdiitools.obd

/** Read-only Nissan engine-ECU speed candidates from Car Scanner's decompiled PID definitions. */
object NissanSpeedProtocol {
    /**
     * Car Scanner defines 221102 on 7E0 -> 7E8 as unsigned byte A * 2 km/h,
     * with an optional global GPS-derived correction factor applied afterward.
     * 2212A1 is unsigned AB / 10 km/h. Raw candidates exclude calibration.
     */
    fun parseCarScannerEngineSpeedCandidate(response: UdsResponse): Double? {
        if (!response.isSuccess || !response.ecuAddress.equals("7E0", ignoreCase = true)) return null
        val bytes = response.dataBytes
        return when (response.did.uppercase()) {
            "1102" -> bytes.firstOrNull()?.times(2.0)
            "12A1" -> if (bytes.size >= 2) (bytes[0] * 256 + bytes[1]) / 10.0 else null
            else -> null
        }
    }
}
