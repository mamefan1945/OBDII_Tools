package com.obdiitools.data

import com.obdiitools.bluetooth.OBDRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VinRepository @Inject constructor(
    private val obdRepository: OBDRepository,
    private val sessionRepository: SessionRepository,
) {
    @Volatile private var cached: VinInfo? = null
    private var lastVinSource: String = "Unknown"
    private val mutex = Mutex()

    private companion object {
        const val VIN_READ_ATTEMPTS = 3
        val VIN_RETRY_DELAYS_MS = longArrayOf(350L, 700L)
    }

    suspend fun fetchAndDecodeVin(ecuAddress: String = "7E0"): VinInfo? {
        cached?.let { return it }
        return mutex.withLock {
            cached?.let { return@withLock it }  // double-check after acquiring lock
            obdRepository.pausePolling()
            try {
                delay(150)  // let any in-flight poll complete before we take the serial port
                recordVinEvent("VIN_READ_STARTED", "ecu=0x$ecuAddress; attempts=$VIN_READ_ATTEMPTS")
                val vin = fetchVinString(ecuAddress)
                if (vin == null) {
                    recordVinEvent("VIN_READ_FAILED", "all $VIN_READ_ATTEMPTS attempts failed; no valid VIN from Mode 09 or UDS")
                    return@withLock null
                }
                recordVinEvent("VIN_READ_SUCCEEDED", "source=$lastVinSource; vin=$vin")
                val decoded = decodeViaNhtsa(vin)
                // A failed/blank online decode must not disable vehicle-specific
                // capture (e.g. Nissan CVT7 polling keys off make). Fall back to
                // the VIN's WMI for make; a successful decode always wins.
                val wmiMake = if (decoded?.make.isNullOrBlank()) VinWmi.makeForVin(vin) else null
                val base = decoded ?: VinInfo(vin = vin)
                val info = base.copy(
                    make = base.make.ifBlank { wmiMake.orEmpty() },
                    source = lastVinSource,
                )
                recordVinEvent(
                    if (decoded != null && decoded.make.isNotBlank() && decoded.model.isNotBlank()) "VIN_DECODE_SUCCEEDED" else "VIN_DECODE_INCOMPLETE",
                    "vin=$vin; make=${info.make}; model=${info.model}; year=${info.year}; decoder=NHTSA VPIC" +
                        if (wmiMake != null) "; makeSource=VIN WMI fallback" else if (decoded == null) "; fallback=VIN only" else ""
                )
                cached = info
                info
            } finally {
                obdRepository.resumePolling()
            }
        }
    }

    private suspend fun fetchVinString(ecuAddress: String): String? {
        // VIN reads are especially vulnerable to a transient empty/partial reply
        // immediately after BLE connects. Do not turn one missed multi-frame
        // exchange (or one failed adapter-state verification) into a permanent
        // "no VIN" result for this connection.
        for (attempt in 0 until VIN_READ_ATTEMPTS) {
            try {
                fetchVinStringOnce(ecuAddress)?.let { return it }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Try the alternate VIN service on the next attempt.
            }

            if (attempt < VIN_READ_ATTEMPTS - 1) {
                delay(VIN_RETRY_DELAYS_MS[attempt])
                // Recovery is best-effort. Some compatible adapters reject or
                // time out one restore command even though a subsequent VIN
                // request can succeed; never let a failed verification suppress
                // the bounded retry itself.
                try {
                    obdRepository.recoverAdapterStateForVin()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Continue with the next bounded read attempt.
                }
            }
        }
        return null
    }

    private suspend fun fetchVinStringOnce(ecuAddress: String): String? {
        // Try OBD-II Mode 09 PID 02 first — legislated on all OBD-II vehicles.
        // UDS DID F190 works on some ECUs (e.g. Nissan UDS-only modules) but is
        // not universally supported, so it is the fallback.
        val mode09Vin = fetchMode09Vin()
        if (mode09Vin != null) {
            lastVinSource = "Mode 09 PID 02"
            return mode09Vin
        }

        val udsResponse = try {
            obdRepository.queryUds(ecuAddress, "F190")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            recordVinEvent("VIN_UDS_ERROR", "request=22F190; ecu=0x$ecuAddress; error=" + (error.message ?: error.javaClass.simpleName))
            throw error
        }
        val udsVin = if (udsResponse.isSuccess) parseVinFromHex(udsResponse.dataHex) else null
        if (udsVin != null) lastVinSource = "UDS DID F190 at 0x$ecuAddress"
        recordVinEvent(
            if (udsVin != null) "VIN_UDS_SUCCEEDED" else "VIN_UDS_NO_VALID_VIN",
            "request=22F190; ecu=0x$ecuAddress; success=" + udsResponse.isSuccess +
                "; dataHex=" + udsResponse.dataHex + "; parsedVin=" + (udsVin ?: "none")
        )
        return udsVin
    }

    private suspend fun fetchMode09Vin(): String? {
        // Mode 09 VIN is a multi-frame ISO-TP exchange; allow 5 s for the ELM327 to
        // finish protocol detection, reassemble the frames, and return the full response.
        val lines = try {
            obdRepository.queryRawLines("0902", timeoutMs = 5000, allowLongMessages = true, throwOnIoError = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            recordVinEvent("VIN_MODE09_ERROR", "request=0902; error=" + (error.message ?: error.javaClass.simpleName))
            throw error
        }
        val result = parseMode09Lines(lines)
        val vin = extractVinFromHexStream(result.allHex)
        recordVinEvent(
            if (vin != null) "VIN_MODE09_SUCCEEDED" else "VIN_MODE09_NO_VALID_VIN",
            "request=0902; frames=" + lines.size + "; frameFormat=" + result.isFrameFormat +
                "; filteredHex=" + result.allHex + "; parsedVin=" + (vin ?: "none")
        )
        recordVinPayload("VIN_MODE09_RAW", "request=0902; frameCount=" + lines.size, lines.joinToString(" | "))
        return vin
    }

    private data class Mode09Result(val allHex: String, val isFrameFormat: Boolean)

    private fun parseMode09Lines(rawLines: List<String>): Mode09Result {
        val cleaned = rawLines.map { it.replace(" ", "").uppercase().trim() }
        // ELM327 multi-frame format: lines prefixed with a frame index like "0:", "1:", "2:"
        // Frame 0 contains the 4902 mode/PID header; continuation frames are raw VIN bytes.
        val framePattern = Regex("^([0-9A-F]):(.+)$")
        val isFrameFormat = cleaned.any { framePattern.matches(it) }

        val allHex = if (isFrameFormat) {
            cleaned.mapNotNull { line ->
                val m = framePattern.matchEntire(line) ?: return@mapNotNull null
                val frameNum = m.groupValues[1].toIntOrNull(16) ?: return@mapNotNull null
                val data = m.groupValues[2]
                when {
                    frameNum == 0 && data.startsWith("4902") -> data.substring(4) // strip 4902 + keep NODI (filtered later)
                    frameNum == 0 -> null
                    else -> data  // continuation frames: raw VIN bytes, no header
                }
            }.joinToString("")
        } else {
            cleaned
                .filter { it.length > 4 && it.startsWith("4902") }
                .joinToString("") { it.substring(4) }
        }
        return Mode09Result(allHex, isFrameFormat)
    }

    private fun extractVinFromHexStream(hexData: String): String? {
        // Walk byte-by-byte keeping only printable ASCII (0x20–0x7E).
        // NODI and ISO-TP sequence bytes (< 0x20) are silently discarded.
        val vinChars = buildString {
            var i = 0
            while (i + 1 < hexData.length && length < 17) {
                val b = hexData.substring(i, i + 2).toIntOrNull(16) ?: break
                if (b in 0x20..0x7E) append(b.toChar())
                i += 2
            }
        }
        return vinChars.takeIf { it.matches(Regex("^[A-HJ-NPR-Z0-9]{17}$")) }
    }

    private suspend fun recordVinPayload(type: String, prefix: String, payload: String) {
        try {
            sessionRepository.recordDiagnosticPayload(type, prefix, payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics persistence must never prevent VIN acquisition.
        }
    }

    private suspend fun recordVinEvent(type: String, detail: String) {
        try {
            sessionRepository.recordDiagnosticEvent(type, detail)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Diagnostics persistence must never prevent VIN acquisition.
        }
    }

    fun clearCache() { cached = null; lastVinSource = "Unknown" }

    suspend fun runDiagnostic(ecuAddress: String = "7E0", cachedVin: String? = null): VinDiagnostic = withContext(Dispatchers.IO) {
        var diag = VinDiagnostic()
        obdRepository.pausePolling()
        try {
            delay(150)
            // ── Mode 09 PID 02 ───────────────────────────────────────────────
            val rawLines = obdRepository.queryRawLines("0902", timeoutMs = 5000, allowLongMessages = true)
            val mode09Result = parseMode09Lines(rawLines)
            diag = diag.copy(
                mode09RawLines    = rawLines,
                mode09FrameFormat = mode09Result.isFrameFormat,
                mode09FilteredHex = mode09Result.allHex,
                mode09ParsedVin   = extractVinFromHexStream(mode09Result.allHex),
            )

            // ── UDS DID F190 ─────────────────────────────────────────────────
            diag = diag.copy(udsAttempted = true)
            val udsRaw = obdRepository.queryRawUds(ecuAddress, "F190")
            val udsResponse = com.obdiitools.obd.UdsResponse.parse(ecuAddress, "F190", udsRaw)
            val udsVin = if (udsResponse.isSuccess) parseVinFromHex(udsResponse.dataHex) else null
            diag = diag.copy(udsRaw = udsRaw, udsParsedVin = udsVin)

            // ── Select VIN ────────────────────────────────────────────────────
            val liveVin = diag.mode09ParsedVin ?: udsVin
            val fallbackVin = cachedVin?.takeIf { it.matches(Regex("^[A-HJ-NPR-Z0-9]{17}$")) }
            val vin = liveVin ?: fallbackVin
            diag = diag.copy(
                vinSelected = vin,
                vinSource = when {
                    liveVin != null -> "Live OBD read"
                    fallbackVin != null -> "Previously retrieved VIN (fallback)"
                    else -> null
                },
            )

            // ── NHTSA VPIC ───────────────────────────────────────────────────
            if (vin != null) {
                diag = diag.copy(nhtsaAttempted = true)
                try {
                    val url = URL("https://vpic.nhtsa.dot.gov/api/vehicles/decodevin/$vin?format=json")
                    val conn = url.openConnection() as HttpURLConnection
                    try {
                        conn.connectTimeout = 6000
                        conn.readTimeout = 6000
                        val status = conn.responseCode
                        diag = diag.copy(nhtsaHttpStatus = status)
                        if (status == 200) {
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            val results = JSONObject(body).getJSONArray("Results")
                            fun field(v: String): String? {
                                for (i in 0 until results.length()) {
                                    val o = results.getJSONObject(i)
                                    if (o.getString("Variable") == v) {
                                        val s = o.getString("Value")
                                        return if (s == "null" || s.isBlank()) null else s
                                    }
                                }
                                return null
                            }
                            diag = diag.copy(
                                nhtsaMake = field("Make"),
                                nhtsaModel = field("Model"),
                                nhtsaYear = field("Model Year"),
                            )
                        }
                    } finally {
                        conn.disconnect()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    diag = diag.copy(nhtsaError = e.message ?: "Unknown error")
                }
            }
        } finally {
            obdRepository.resumePolling()
        }
        diag
    }

    private fun parseVinFromHex(dataHex: String): String? {
        if (dataHex.length < 34) return null // 17 bytes = 34 hex chars
        return buildString {
            for (i in 0 until 34 step 2) {
                val byte = dataHex.substring(i, i + 2).toIntOrNull(16) ?: return null
                if (byte in 0x20..0x7E) append(byte.toChar())
            }
        }.takeIf { it.matches(Regex("^[A-HJ-NPR-Z0-9]{17}$")) }
    }

    private suspend fun decodeViaNhtsa(vin: String): VinInfo? = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://vpic.nhtsa.dot.gov/api/vehicles/decodevin/$vin?format=json")
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val status = conn.responseCode
                if (status != 200) {
                    recordVinEvent("VIN_DECODE_HTTP_ERROR", "decoder=NHTSA VPIC; httpStatus=$status; vin=$vin")
                    return@withContext null
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val results = JSONObject(body).getJSONArray("Results")
                fun field(variable: String): String {
                    for (i in 0 until results.length()) {
                        val obj = results.getJSONObject(i)
                        if (obj.getString("Variable") == variable) {
                            val v = obj.getString("Value")
                            return if (v == "null" || v.isBlank()) "" else v
                        }
                    }
                    return ""
                }
                VinInfo(
                    vin = vin,
                    make = field("Make"),
                    model = field("Model"),
                    year = field("Model Year"),
                    trim = field("Trim"),
                )
            } finally {
                conn.disconnect()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            recordVinEvent("VIN_DECODE_ERROR", "decoder=NHTSA VPIC; vin=$vin; error=" + (e.message ?: e.javaClass.simpleName))
            null
        }
    }
}
