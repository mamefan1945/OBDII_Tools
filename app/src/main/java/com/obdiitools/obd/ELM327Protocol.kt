package com.obdiitools.obd

object ELM327Protocol {

    val INIT_COMMANDS = listOf(
        "ATZ",      // Reset
        "ATE0",     // Echo off
        "ATL0",     // Linefeeds off
        "ATS0",     // Spaces off
        "ATH0",     // Headers off
        "ATAT1",    // Adaptive timing mode 1
        "ATFCSM0",  // Disable manual flow control
        "ATNL",     // Restore normal-length messages for standard OBD polling
        "ATSH 7DF", // Functional OBD request header
        "ATCAF1",   // Automatic CAN formatting
        "ATST32",   // Known response timeout
        "ATSP0",    // Auto select protocol
    )

    object PID {
        const val ENGINE_LOAD   = "0104"
        const val COOLANT_TEMP  = "0105"
        const val STFT_BANK1    = "0106"
        const val LTFT_BANK1    = "0107"
        const val STFT_BANK2    = "0108"
        const val LTFT_BANK2    = "0109"
        const val FUEL_PRESSURE = "010A"
        const val TIMING_ADV    = "010E"
        const val INTAKE_TEMP   = "010F"
        const val MAF           = "0110"
        const val THROTTLE      = "0111"
        const val O2_SENSORS    = "0113"
        const val O2_B1S1       = "0114"
        const val O2_B1S2       = "0115"
        const val O2_B2S1       = "0118"
        const val O2_B2S2       = "0119"
        const val RPM           = "010C"
        const val SPEED         = "010D"
        const val FUEL_LEVEL    = "012F"
        const val BARO_PRESSURE = "0133"
        const val AMBIENT_TEMP  = "0146"
        const val THROTTLE_RELATIVE = "0145"
        const val THROTTLE_B    = "0147"
        const val ACCEL_PEDAL_D = "0149"
        const val ACCEL_PEDAL_E = "014A"
        const val ACCEL_PEDAL_F = "014B"
        const val THROTTLE_COMMANDED = "014C"
        const val ACCEL_PEDAL_RELATIVE = "015A"
        const val OIL_TEMP      = "015C"
        const val READINESS     = "0101"

        const val GET_STORED_DTC  = "03"
        const val GET_PENDING_DTC = "07"
        const val CLEAR_DTC       = "04"
        const val VOLTAGE         = "ATRV"
    }

    // Keep the four most useful dashboard signals on every polling pass.
    // MAF and calculated engine load are useful, but cost additional serial
    // transactions and are sampled in the lower-priority group instead.
    val FAST_PIDS = listOf(
        PID.RPM, PID.SPEED, PID.THROTTLE, PID.COOLANT_TEMP,
    )

    // Lower-priority sensors are sampled periodically after the dashboard set.
    val SLOW_PIDS = listOf(
        PID.ENGINE_LOAD, PID.MAF, PID.INTAKE_TEMP, PID.TIMING_ADV, PID.FUEL_LEVEL, PID.AMBIENT_TEMP,
        PID.OIL_TEMP, PID.BARO_PRESSURE, PID.FUEL_PRESSURE,
        PID.STFT_BANK1, PID.LTFT_BANK1, PID.STFT_BANK2, PID.LTFT_BANK2,
        // Pedal vs throttle: distinguishes driver demand from plate opening
        // (low-power diagnosis). Supported-PID gating drops unsupported ones.
        PID.ACCEL_PEDAL_D, PID.ACCEL_PEDAL_E, PID.THROTTLE_RELATIVE,
        PID.THROTTLE_COMMANDED, PID.THROTTLE_B, PID.ACCEL_PEDAL_F,
        PID.ACCEL_PEDAL_RELATIVE,
        PID.O2_B1S1, PID.O2_B1S2, PID.O2_B2S1, PID.O2_B2S2,
    )

    // Lookup: PID byte (e.g. "0C") → full PID constant (e.g. "010C")
    private val PID_BYTE_TO_FULL: Map<String, String> by lazy {
        (FAST_PIDS + SLOW_PIDS).associateBy { it.takeLast(2).uppercase() }
    }

    /**
     * Select an explicit engine-ECU receive-address filter. Never emit bare
     * ATCRA: some ELM-compatible adapters reject it and retain the prior filter.
     */
    fun receiveAddressFilterCommand(responseAddress: String = "7E8"): String {
        val normalized = responseAddress.uppercase()
        require(normalized.matches(Regex("^[0-9A-F]{3}$"))) {
            "Response address must be a three-digit CAN identifier"
        }
        return "ATCRA $normalized"
    }
    /** Resolve the normal 11-bit physical response ID for a request ID.
     * Mazda DSC 0x760 responds at 0x768; powertrain 0x7E1 responds at 0x7E9.
     * The ELM receive filter must follow the selected ECU or its reply is discarded.
     */
    fun udsResponseAddress(requestAddress: String): String? {
        val requestId = requestAddress.toIntOrNull(16) ?: return null
        if (requestAddress.length != 3 || requestId !in 0x700..0x7F7) return null
        return "%03X".format(requestId + 8)
    }

    /**
     * The support bitmap is advisory on some ECUs. Continue sampling the two
     * standard fuel-economy inputs even when omitted; only decoded live samples
     * can confirm them for the Dashboard.
     */
    fun filterSupportedPids(requestedPids: List<String>, supportedPids: Set<String>): List<String> {
        if (supportedPids.isEmpty()) return requestedPids
        val alwaysProbe = setOf(PID.MAF, PID.FUEL_LEVEL)
        return requestedPids.filter { it in supportedPids || it in alwaysProbe }
    }

    data class SupportedPidGroup(val pids: Set<String>, val hasNextGroup: Boolean)

    /**
     * Decode one SAE Mode 01/09 supported-parameter bitmask.
     * The least-significant bit is a continuation flag, not a PID. Bits 31..1
     * map to the next 31 PID numbers. CAN headers and ELM frame indexes may
     * precede the positive response, so locate the exact service/group prefix.
     */
    fun parseSupportedPidGroup(
        mode: String,
        group: String,
        rawLines: List<String>,
        leadingBytesBeforeBitmask: Int = 0,
    ): SupportedPidGroup? {
        val modeValue = mode.toIntOrNull(16) ?: return null
        if (modeValue !in 1..0x0A || !mode.matches(Regex("(?i)^[0-9A-F]{2}$")) ||
            !group.matches(Regex("(?i)^[0-9A-F]{2}$")) || leadingBytesBeforeBitmask < 0) return null
        val prefix = "%02X".format(modeValue + 0x40) + group.uppercase()
        val payload = rawLines.firstNotNullOfOrNull { raw ->
            val compact = raw.replace(Regex("(?i)^[0-9A-F]:"), "")
                .filterNot(Char::isWhitespace).uppercase()
            val start = compact.indexOf(prefix)
            if (start < 0) null else compact.substring(start + prefix.length)
        } ?: return null
        val bitmaskStart = leadingBytesBeforeBitmask * 2
        if (payload.length < bitmaskStart + 8) return null
        val bitmask = payload.substring(bitmaskStart, bitmaskStart + 8).toLongOrNull(16) ?: return null
        val base = group.toInt(16)
        val supported = buildSet {
            for (bit in 0..30) {
                if ((bitmask and (1L shl (31 - bit))) != 0L) {
                    val pidNumber = base + bit + 1
                    if (pidNumber <= 0xFF) add("$mode" + "%02X".format(pidNumber))
                }
            }
        }
        return SupportedPidGroup(supported, (bitmask and 1L) != 0L)
    }

    fun buildMultiPidCommand(pids: List<String>): String =
        "01 " + pids.joinToString(" ") { it.takeLast(2) }

    fun parseMultiPidResponse(lines: List<String>): Map<String, Any?> {
        val result = mutableMapOf<String, Any?>()
        for (rawLine in lines) {
            // ELM adapters may return one PID per line OR concatenate several
            // positive responses into one line (e.g. 410C1AF8410D32...). Walk
            // the known response lengths so every requested PID is decoded.
            val line = rawLine.trim()
                .replace(Regex("(?i)^[0-9A-F]:"), "")
                .filterNot { it.isWhitespace() }
                .uppercase()
            var offset = 0
            while (offset + 4 <= line.length) {
                if (line.regionMatches(offset, "41", 0, 2, ignoreCase = true)) {
                    val pidByte = line.substring(offset + 2, offset + 4)
                    val fullPid = PID_BYTE_TO_FULL[pidByte]
                    if (fullPid != null) {
                        val payloadBytes = responsePayloadBytes(fullPid)
                        val end = offset + 4 + payloadBytes * 2
                        val response = line.substring(offset, minOf(end, line.length))
                        result[fullPid] = parseResponse(fullPid, response)
                        // A truncated response is retained as null, but cannot
                        // be allowed to consume a later response marker.
                        offset = if (end <= line.length) end else line.length
                        continue
                    }
                }
                offset++
            }
        }
        return result
    }

    private fun responsePayloadBytes(pid: String): Int = when (pid.uppercase()) {
        PID.RPM, PID.MAF, PID.O2_B1S1, PID.O2_B1S2, PID.O2_B2S1, PID.O2_B2S2 -> 2
        else -> 1
    }

    /**
     * Selects the positive response for one Mode 01 PID from all ELM response
     * lines. Functional requests can produce status/negative lines alongside
     * ECU data; callers must not let an earlier NODATA line hide a later 41xx
     * response. Any CAN header or ELM frame index is stripped by locating the
     * exact positive service/PID prefix.
     */
    fun findPositiveMode01Response(pid: String, rawLines: List<String>): String? {
        val normalizedPid = pid.uppercase()
        if (!normalizedPid.matches(Regex("^01[0-9A-F]{2}$"))) return null
        val prefix = "41" + normalizedPid.takeLast(2)
        return rawLines.firstNotNullOfOrNull { raw ->
            val compact = raw.filterNot { it.isWhitespace() }.uppercase()
            val start = compact.indexOf(prefix)
            if (start >= 0) compact.substring(start) else null
        }
    }

    /**
     * Convert a Mode 02 freeze-frame response (42, PID, frame number, data)
     * into the equivalent Mode 01-shaped payload for the shared PID decoder.
     * The frame-number byte must be removed; it is not sensor data.
     */
    fun normalizeFreezeFrameResponse(pid: String, rawResponse: String): String? {
        val normalizedPid = pid.uppercase()
        if (!normalizedPid.matches(Regex("^01[0-9A-F]{2}$"))) return null
        val compact = rawResponse.filterNot(Char::isWhitespace).uppercase()
        val prefix = "42" + normalizedPid.takeLast(2)
        val start = compact.indexOf(prefix)
        if (start < 0) return null
        val response = compact.substring(start)
        if (response.length < 8 || response.length % 2 != 0) return null
        return "41" + normalizedPid.takeLast(2) + response.substring(6)
    }

    fun parseResponse(pid: String, rawResponse: String): Any? {
        val cleaned = rawResponse
            .replace("\r", "")
            .replace("\n", "")
            .replace(" ", "")
            .trim()
            .uppercase()

        if (cleaned.contains("NODATA") || cleaned.contains("NO DATA") ||
            cleaned.contains("ERROR") || cleaned.contains("?") || cleaned.isEmpty()) return null

        // A Mode 01 value is valid only when the ECU returned the positive
        // response service (41) and the exact PID requested. In particular,
        // negative responses such as 7F 01 11 must never be decoded as data.
        val normalizedPid = pid.uppercase()
        val mode01Response = if (normalizedPid.matches(Regex("^01[0-9A-F]{2}$"))) {
            val positivePrefix = "41" + normalizedPid.takeLast(2)
            val responseStart = cleaned.indexOf(positivePrefix)
            if (responseStart < 0) return null
            cleaned.substring(responseStart)
        } else cleaned

        return try {
            when (normalizedPid) {
                PID.RPM -> {
                    val bytes = extractBytes(mode01Response, 2)
                    if (bytes.size < 2) null
                    else ((bytes[0] * 256) + bytes[1]) / 4
                }
                PID.SPEED -> extractBytes(mode01Response, 1).firstOrNull()
                PID.COOLANT_TEMP -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull() ?: return null
                    a - 40
                }
                PID.INTAKE_TEMP -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull() ?: return null
                    a - 40
                }
                PID.THROTTLE, PID.THROTTLE_RELATIVE, PID.THROTTLE_B,
                PID.THROTTLE_COMMANDED, PID.ACCEL_PEDAL_D, PID.ACCEL_PEDAL_E,
                PID.ACCEL_PEDAL_F, PID.ACCEL_PEDAL_RELATIVE -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    (a * 100f) / 255f
                }
                PID.ENGINE_LOAD -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    (a * 100f) / 255f
                }
                PID.FUEL_LEVEL -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    (a * 100f) / 255f
                }
                PID.TIMING_ADV -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    (a / 2f) - 64f
                }
                PID.MAF -> {
                    val bytes = extractBytes(mode01Response, 2)
                    if (bytes.size < 2) null
                    else ((bytes[0] * 256) + bytes[1]) / 100f
                }
                PID.OIL_TEMP -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull() ?: return null
                    a - 40
                }
                PID.FUEL_PRESSURE -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull() ?: return null
                    a * 3
                }
                PID.BARO_PRESSURE -> extractBytes(mode01Response, 1).firstOrNull()
                PID.AMBIENT_TEMP -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull() ?: return null
                    a - 40
                }
                PID.STFT_BANK1, PID.STFT_BANK2, PID.LTFT_BANK1, PID.LTFT_BANK2 -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    (a - 128f) * 100f / 128f
                }
                PID.O2_B1S1, PID.O2_B1S2, PID.O2_B2S1, PID.O2_B2S2 -> {
                    val a = extractBytes(mode01Response, 1).firstOrNull()?.toFloat() ?: return null
                    a / 200f
                }
                PID.VOLTAGE -> {
                    val vStr = cleaned.replace("V", "").trim()
                    vStr.toFloatOrNull()
                }
                else -> AllPidDefinitions.ALL.firstOrNull { it.command == normalizedPid }
                    ?.parse(mode01Response)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun parseDTCs(rawResponse: String, isPending: Boolean = false): List<DTC> {
        val responsePrefix = if (isPending) "47" else "43"
        val negativePrefix = if (isPending) "7F07" else "7F03"
        val decoded = linkedMapOf<String, DTC>()
        val hexDigits = "0123456789ABCDEF"

        rawResponse.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
                .replace(Regex("(?i)^[0-9A-F]:"), "")
                .filterNot(Char::isWhitespace)
                .uppercase()
            if (line.isEmpty()) return@forEach

            val firstPositive = line.indexOf(responsePrefix)
            val firstNegative = line.indexOf(negativePrefix)
            if (firstPositive < 0 || (firstNegative >= 0 && firstNegative < firstPositive)) {
                return@forEach
            }

            var searchFrom = 0
            while (searchFrom < line.length) {
                val responseStart = line.indexOf(responsePrefix, searchFrom)
                if (responseStart < 0) break

                // CAN with headers enabled: 7E8 06 43 02 01 33 ...
                // The CAN ID and ISO-TP length precede a DTC-count byte.
                // K-line replies carry DTC pairs directly after 43/47.
                val threeDigitHeaderStart = responseStart - 5
                val eightDigitHeaderStart = responseStart - 10
                val threeDigitBoundary = threeDigitHeaderStart >= searchFrom && (
                    threeDigitHeaderStart == searchFrom ||
                        line.substring(searchFrom, threeDigitHeaderStart).all { it == '0' } ||
                        (threeDigitHeaderStart > 0 && line[threeDigitHeaderStart - 1] !in hexDigits)
                    )
                val eightDigitBoundary = eightDigitHeaderStart >= searchFrom && (
                    eightDigitHeaderStart == searchFrom ||
                        line.substring(searchFrom, eightDigitHeaderStart).all { it == '0' } ||
                        (eightDigitHeaderStart > 0 && line[eightDigitHeaderStart - 1] !in hexDigits)
                    )
                val canPrefixLength = when {
                    responseStart >= 5 && threeDigitBoundary &&
                        line.substring(threeDigitHeaderStart, responseStart).matches(Regex("^[0-9A-F]{3}[0-9A-F]{2}$")) -> 5
                    responseStart >= 10 && eightDigitBoundary &&
                        line.substring(eightDigitHeaderStart, responseStart).matches(Regex("^[0-9A-F]{8}[0-9A-F]{2}$")) -> 10
                    else -> 0
                }

                val payloadStart = responseStart + responsePrefix.length
                if (canPrefixLength == 0) {
                    var offset = payloadStart
                    while (offset + 4 <= line.length) {
                        val byte1 = line.substring(offset, offset + 2).toIntOrNull(16)
                        val byte2 = line.substring(offset + 2, offset + 4).toIntOrNull(16)
                        if (byte1 != null && byte2 != null && (byte1 != 0 || byte2 != 0)) {
                            val code = decodeDTCBytes(byte1, byte2)
                            if (code.isNotEmpty()) decoded.putIfAbsent(code, DTC(code = code, isPending = isPending))
                        }
                        offset += 4
                    }
                    break
                }

                val countEnd = payloadStart + 2
                if (countEnd > line.length) break
                val count = line.substring(payloadStart, countEnd).toIntOrNull(16) ?: break
                val dataStart = countEnd
                val availableBytes = maxOf(0, (line.length - dataStart) / 2)
                val bytesToRead = minOf(count * 2, availableBytes)
                var offset = 0
                while (offset + 1 < bytesToRead) {
                    val byte1 = line.substring(dataStart + offset * 2, dataStart + offset * 2 + 2).toIntOrNull(16)
                    val byte2 = line.substring(dataStart + offset * 2 + 2, dataStart + offset * 2 + 4).toIntOrNull(16)
                    if (byte1 != null && byte2 != null && (byte1 != 0 || byte2 != 0)) {
                        val code = decodeDTCBytes(byte1, byte2)
                        if (code.isNotEmpty()) decoded.putIfAbsent(code, DTC(code = code, isPending = isPending))
                    }
                    offset += 2
                }
                searchFrom = dataStart + bytesToRead * 2
                if (searchFrom <= responseStart) break
            }
        }
        return decoded.values.toList()
    }

    private fun decodeDTCBytes(byte1: Int, byte2: Int): String {
        val prefix = when ((byte1 shr 6) and 0x03) {
            0 -> "P"
            1 -> "C"
            2 -> "B"
            3 -> "U"
            else -> "P"
        }
        val digit1 = (byte1 shr 4) and 0x03
        val digit2 = byte1 and 0x0F
        val digit3 = (byte2 shr 4) and 0x0F
        val digit4 = byte2 and 0x0F
        return "$prefix$digit1${digit2.toString(16).uppercase()}${digit3.toString(16).uppercase()}${digit4.toString(16).uppercase()}"
    }

    private fun extractBytes(response: String, count: Int): List<Int> {
        // Skip mode byte (41) + PID byte = 4 hex chars total
        val modeStripped = if (response.length >= 4) response.substring(4) else response
        val bytes = mutableListOf<Int>()
        var i = 0
        while (i + 1 < modeStripped.length && bytes.size < count) {
            try {
                bytes.add(modeStripped.substring(i, i + 2).toInt(16))
            } catch (e: Exception) {
                break
            }
            i += 2
        }
        return bytes
    }
}
