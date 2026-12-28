package com.obdiitools.viewmodel

import androidx.lifecycle.ViewModel
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.lifecycle.viewModelScope
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.data.SessionRepository
import com.obdiitools.data.VinRepository
import com.obdiitools.data.VehicleDiscoveryRepository
import com.obdiitools.data.VehicleDiscoveryItem
import com.obdiitools.obd.AllPidDefinitions
import com.obdiitools.obd.ConnectionState
import com.obdiitools.obd.MazdaCx5Protocol
import com.obdiitools.obd.MazdaCx5TransmissionData
import com.obdiitools.obd.NissanCvt7Protocol
import com.obdiitools.obd.NissanSpeedProtocol
import com.obdiitools.obd.UdsResponse
import com.obdiitools.obd.guessModuleName
import com.obdiitools.obd.parseUdsVin
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DeepScanViewModel @Inject constructor(
    private val repository: OBDRepository,
    private val sessionRepository: SessionRepository,
    private val vinRepository: VinRepository,
    private val vehicleDiscoveryRepository: VehicleDiscoveryRepository,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    data class SupportedPid(val code: String, val name: String)

    data class RawPidCandidate(
        val code: String,
        val rawResponse: String,
        val responseDataBytes: Int,
    )

    data class NissanProbeResult(
        val requestAddress: String,
        val responseAddress: String,
        val command: String,
        val rawResponse: String,
    )

    data class NissanMode21ProbeResult(
        val requestAddress: String,
        val identifier: String,
        val status: String,
        val rawResponse: String,
    )

    data class NissanCvtSpeedProbeResult(
        val command: String,
        val description: String,
        val status: String,
        val rawResponse: String,
        val candidateSpeedKph: Int? = null,
    )

    data class NissanEngineSpeedProbeResult(
        val command: String,
        val description: String,
        val status: String,
        val rawResponse: String,
        val candidateSpeedKph: Double? = null,
    )

    data class EcuResult(
        val address: String,
        val addressHint: String?,
        val mode01Pids: List<SupportedPid>,
        val mode09Pids: List<SupportedPid>,
        val ecuVin: String? = null,
        val identityStatus: String? = null,
        val ecuPartNumber: String? = null,
        val partNumberStatus: String? = null,
        val rawPartNumberResponse: String? = null,
        val validatedMode01Pids: List<SupportedPid> = emptyList(),
        val rawMode01Candidates: List<RawPidCandidate> = emptyList(),
        val nissanProbeResults: List<NissanProbeResult> = emptyList(),
    ) {
        val totalPids get() = mode01Pids.size + mode09Pids.size
        val validatedCount get() = validatedMode01Pids.size
    }

    data class MazdaDidResult(
        val did: String,
        val description: String,
        val status: String,
        val rawResponse: String,
        val requestCommand: String = "22$did",
        val requestAddress: String = MazdaCx5Protocol.TCM_REQUEST_ID,
        val expectedResponseAddress: String = "7E9",
        val capturedAtMs: Long = System.currentTimeMillis(),
    )

    data class ScanState(
        val isScanning: Boolean = false,
        val phase: String = "",
        val progress: Pair<Int, Int>? = null,
        val results: List<EcuResult> = emptyList(),
        val vehicleVin: String? = null,
        val vehicleVinSource: String? = null,
        val vehicleMake: String? = null,
        val vehicleModel: String? = null,
        val vehicleYear: String? = null,
        val isProbingMazda: Boolean = false,
        val mazdaProbeStatus: String? = null,
        val mazdaTransmission: MazdaCx5TransmissionData? = null,
        val mazdaProbeCapturedAtMs: Long? = null,
        val isDiscoveringMazdaDids: Boolean = false,
        val mazdaDidProgress: Pair<Int, Int>? = null,
        val mazdaDidResults: List<MazdaDidResult> = emptyList(),
        val isDiscoveringMazdaDscDids: Boolean = false,
        val mazdaDscDidProgress: Pair<Int, Int>? = null,
        val mazdaDscDidResults: List<MazdaDidResult> = emptyList(),
        val isProbingNissanMode21: Boolean = false,
        val nissanMode21Results: List<NissanMode21ProbeResult> = emptyList(),
        val isProbingNissanCvtSpeed: Boolean = false,
        val nissanCvtSpeedResults: List<NissanCvtSpeedProbeResult> = emptyList(),
        val isProbingNissanEngineSpeed: Boolean = false,
        val nissanEngineSpeedResults: List<NissanEngineSpeedProbeResult> = emptyList(),
    )

    private val capturePreferences = appContext.getSharedPreferences("mazda_diagnostic_captures", Context.MODE_PRIVATE)

    private fun mazdaDidResultsKey(vin: String?): String? {
        val normalized = vin.orEmpty().uppercase().filter { it.isLetterOrDigit() }
        if (normalized.length != 17 || normalized == "00000000000000000") return null
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        return "did_results_" + digest.joinToString("") { "%02x".format(it) }
    }

    /** Saved raw Mazda captures are isolated by VIN; no cross-vehicle reuse. */
    private fun loadSavedMazdaDidResults(vin: String?): List<MazdaDidResult> {
        val key = mazdaDidResultsKey(vin) ?: return emptyList()
        return runCatching {
            val json = JSONArray(capturePreferences.getString(key, "[]"))
            List(json.length()) { index ->
                val item = json.getJSONObject(index)
                MazdaDidResult(
                    did = item.getString("did"),
                    description = item.getString("description"),
                    status = item.getString("status"),
                    rawResponse = item.getString("rawResponse"),
                    requestCommand = item.optString("requestCommand", "22" + item.getString("did")),
                    requestAddress = item.optString("requestAddress", MazdaCx5Protocol.TCM_REQUEST_ID),
                    expectedResponseAddress = item.optString("expectedResponseAddress", "7E9"),
                    capturedAtMs = item.optLong("capturedAtMs", 0L),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun saveMazdaDidResults(results: List<MazdaDidResult>, vin: String?) {
        val key = mazdaDidResultsKey(vin) ?: return
        val json = JSONArray()
        results.forEach { result ->
            json.put(JSONObject().apply {
                put("did", result.did)
                put("description", result.description)
                put("status", result.status)
                put("rawResponse", result.rawResponse)
                put("requestCommand", result.requestCommand)
                put("requestAddress", result.requestAddress)
                put("expectedResponseAddress", result.expectedResponseAddress)
                put("capturedAtMs", result.capturedAtMs)
            })
        }
        capturePreferences.edit().putString(key, json.toString()).apply()
    }

    private val _scanState = MutableStateFlow(ScanState())
    val scanState: StateFlow<ScanState> = _scanState.asStateFlow()

    val connectionState: StateFlow<ConnectionState> = repository.connectionState
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectionState.Disconnected)

    private var scanJob: Job? = null
    private var automaticMazdaJob: Job? = null
    private var automaticNissanJob: Job? = null
    private val scanMutex = Mutex()

    private val mode01Names: Map<String, String> by lazy {
        AllPidDefinitions.ALL.associate { it.command.uppercase() to it.name }
    }

    fun startScan() {
        automaticMazdaJob?.cancel()
        automaticMazdaJob = null
        automaticNissanJob?.cancel()
        automaticNissanJob = null
        scanJob?.cancel()
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                // Reuse the VIN already fetched on Bluetooth connection. If the cache
                // is empty, VinRepository performs the same Mode 09 PID 02 read used
                // by the connection flow before falling back to UDS F190.
                val connectedVehicle = try {
                    vinRepository.fetchAndDecodeVin()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                // Each new Deep Scan owns the pending pre-session evidence queue,
                // regardless of make. The next session receives this scan's results.
                sessionRepository.clearPendingDiagnosticEvents()
                repository.pausePolling()
                _scanState.value = ScanState(
                    isScanning = true,
                    phase = if (!connectedVehicle?.vin.isNullOrBlank()) "VIN reused — discovering ECUs on CAN bus…" else "Discovering ECUs on CAN bus…",
                    vehicleVin = connectedVehicle?.vin,
                    vehicleVinSource = connectedVehicle?.let { "Shared connection VIN reader (${it.source})" },
                    vehicleMake = connectedVehicle?.make,
                    vehicleModel = connectedVehicle?.model,
                    vehicleYear = connectedVehicle?.year,
                    // New scans never inherit live values or raw captures from a
                    // previous connection. Only VIN-keyed saved TCM evidence is restored.
                    mazdaProbeStatus = null,
                    mazdaTransmission = null,
                    mazdaProbeCapturedAtMs = null,
                    mazdaDidResults = if (connectedVehicle?.make.equals("Mazda", true) &&
                        connectedVehicle?.model.orEmpty().contains("CX-5", true) &&
                        connectedVehicle?.year == "2016") loadSavedMazdaDidResults(connectedVehicle?.vin) else emptyList(),
                    mazdaDscDidResults = emptyList(),
                    nissanMode21Results = emptyList(),
                    nissanCvtSpeedResults = emptyList(),
                    nissanEngineSpeedResults = emptyList(),
                )
                try {
                    delay(300)
                // ── Phase 1: ECU discovery ────────────────────────────────────
                val foundAddresses = mutableListOf<String>()
                repository.scanEcus(
                    onResult = { result ->
                        // Include ECUs that replied with either a positive (5001) or negative (7F...)
                        // response — both indicate an active module on the bus.
                        foundAddresses.add(result.address)
                    },
                    onProgress = { done, total ->
                        _scanState.value = _scanState.value.copy(
                            phase = "Discovering ECUs… $done / $total addresses",
                            progress = done to total,
                        )
                    },
                )

                if (!isActive) return@launch

                // Car Scanner's NissanCANECU catalogue identifies these
                // request/response pairs as chassis/braking-related modules. Their
                // presence on this particular vehicle is NOT assumed. Include them
                // as read-only identification candidates for VIN-confirmed Nissans.
                val isNissan = connectedVehicle?.make.equals("Nissan", ignoreCase = true)
                val addresses = (listOf("7DF") + foundAddresses +
                    if (isNissan) NISSAN_CHASSIS_PROBE_ADDRESSES else emptyList()).distinct()

                // ── Phase 2: PID bitmask per address ─────────────────────────
                val results = mutableListOf<EcuResult>()
                addresses.forEachIndexed { idx, addr ->
                    if (!isActive) return@forEachIndexed
                    _scanState.value = _scanState.value.copy(
                        phase = "Mode 01 PIDs — ECU 0x$addr",
                        progress = (idx + 1) to addresses.size,
                    )
                    // Forced Nissan chassis candidates that did not answer
                    // generic discovery get only the targeted read-only identity
                    // probes below. Avoid seven Mode-01 bitmap requests to a
                    // module that may not even be fitted to this model.
                    val mode01 = if (isNissan &&
                        addr in NISSAN_CHASSIS_PROBE_ADDRESSES &&
                        addr != "740" && addr !in foundAddresses) {
                        emptySet()
                    } else {
                        repository.queryModeSupport(addr, "01")
                    }
                    if (!isActive) return@forEachIndexed

                    // Bitmaps are only advertised capability. Validate every
                    // advertised Mode 01 PID with two decoded reads from this ECU.
                    val validatedMode01 = mutableListOf<SupportedPid>()
                    mode01.sorted().forEachIndexed pidLoop@ { pidIndex, pid ->
                        if (!isActive) return@pidLoop
                        _scanState.value = _scanState.value.copy(
                            phase = "Validating 0x$addr — $pid (" + (pidIndex + 1) + "/" + mode01.size + ")",
                        )
                        if (repository.validateMode01Pid(addr, pid)) {
                            validatedMode01 += SupportedPid(pid, mode01PidName(pid))
                        }
                    }
                    if (!isActive) return@forEachIndexed

                    // Capture raw responses for advertised standard PIDs that do not
                    // yet have a decoder. Two positive reads of the same byte length
                    // reduce false leads while preserving values for later analysis.
                    val knownPidCodes = AllPidDefinitions.ALL.map { it.command }.toSet()
                    val rawCandidates = mutableListOf<RawPidCandidate>()
                    if (addr != "7DF") {
                        mode01.asSequence()
                            .filter { it !in knownPidCodes }
                        .sorted()
                        .take(MAX_RAW_MODE01_CANDIDATES_PER_ECU)
                        .forEach { pid ->
                            if (!isActive) return@forEach
                            _scanState.value = _scanState.value.copy(
                                phase = "Capturing undecoded PID — ECU 0x$addr / $pid",
                            )
                            val firstRaw = repository.queryRawMode01Pid(addr, pid)
                            if (!isPositiveMode01Response(firstRaw, pid)) return@forEach
                            delay(100)
                            val secondRaw = repository.queryRawMode01Pid(addr, pid)
                            if (!isPositiveMode01Response(secondRaw, pid)) return@forEach
                            val firstBytes = mode01ResponseDataBytes(firstRaw, pid)
                            val secondBytes = mode01ResponseDataBytes(secondRaw, pid)
                            if (firstBytes > 0 && firstBytes == secondBytes) {
                                rawCandidates += RawPidCandidate(
                                    code = pid,
                                    rawResponse = secondRaw.take(180),
                                    responseDataBytes = secondBytes,
                                )
                            }
                        }
                    }
                    if (!isActive) return@forEachIndexed

                    // Mode 09 is queried on the broadcast address and conventional
                    // engine request address. A response proves support, not ECU identity.
                    val mode09 = if (addr == "7DF" || addr.uppercase() == "7E0") {
                        _scanState.value = _scanState.value.copy(
                            phase = "Mode 09 (vehicle info) — ECU 0x$addr",
                        )
                        repository.queryModeSupport(addr, "09")
                    } else emptySet()
                    if (!isActive) return@forEachIndexed

                    // Read standardized UDS VIN DID F190 from each responding ECU.
                    // Unsupported DIDs remain explicitly unavailable, never inferred.
                    val identity = if (addr != "7DF") {
                        _scanState.value = _scanState.value.copy(
                            phase = "UDS VIN (F190) — ECU 0x$addr",
                        )
                        val response = repository.queryUds(addr, "F190")
                        response to parseUdsVin(response)
                    } else null
                    if (!isActive) return@forEachIndexed

                    // Nissan CONSULT exposes ABS ECU identification as a part number.
                    // UDS DID F187 is the standardized spare-part-number identifier.
                    // Probe it read-only on every responding ECU; never infer module
                    // function from the address or from a part number we cannot verify.
                    val partNumberResponse = if (addr != "7DF") {
                        _scanState.value = _scanState.value.copy(
                            phase = "UDS part number (F187) — ECU 0x$addr",
                        )
                        repository.queryUds(addr, "F187")
                    } else null
                    val partNumber = partNumberResponse?.takeIf { it.isSuccess }?.dataBytes
                        ?.mapNotNull { byte -> if (byte in 0x20..0x7E) byte.toChar() else null }
                        ?.joinToString("")?.trim()
                        ?.takeIf { value -> value.length >= 4 && value.any { it.isLetterOrDigit() } }
                    val partNumberStatus = partNumberResponse?.let { response ->
                        when {
                            partNumber != null -> "F187 part number read"
                            response.errorCode == "11" || response.errorCode == "31" ->
                                "F187 unsupported (NRC ${response.errorCode})"
                            response.errorCode == "NC" || response.errorCode == "ND" ->
                                "No F187 response"
                            response.errorCode != null -> "F187 unavailable (${response.errorCode})"
                            else -> "F187 positive response was not printable part-number text"
                        }
                    }
                    if (!isActive) return@forEachIndexed

                    // Car Scanner's Nissan ECU table supplies explicit request /
                    // response pairs. Probe only pairs we can verify; do not guess
                    // a response CAN ID for other discovered addresses (e.g. 71D).
                    val nissanResponseAddress = if (isNissan) {
                        NISSAN_RESPONSE_HEADERS[addr.uppercase()]
                    } else null
                    val nissanProbeResults = if (nissanResponseAddress != null) {
                        _scanState.value = _scanState.value.copy(
                            phase = "Nissan ECU identification — 0x$addr → 0x$nissanResponseAddress",
                        )
                        repository.probeNissanEcuIdentification(addr, nissanResponseAddress)
                            .map { (command, raw) ->
                                NissanProbeResult(addr, nissanResponseAddress, command, raw)
                            }
                    } else emptyList()
                    if (isNissan && addr in NISSAN_CHASSIS_PROBE_ADDRESSES) {
                        val capturedAtMs = System.currentTimeMillis()
                        partNumberResponse?.let { response ->
                            sessionRepository.recordDiagnosticPayload(
                                "NISSAN_CHASSIS_F187_RAW",
                                "request=22F187; ecu=0x$addr; captured_at_ms=$capturedAtMs; status=" + partNumberStatus.orEmpty(),
                                response.displayHex.ifBlank { response.errorDescription.orEmpty() },
                            )
                        }
                        nissanProbeResults.forEach { probe ->
                            sessionRepository.recordDiagnosticPayload(
                                "NISSAN_CHASSIS_ID_RAW",
                                "request_ecu=0x" + probe.requestAddress + "; response_ecu=0x" + probe.responseAddress + "; command=" + probe.command + "; captured_at_ms=" + capturedAtMs,
                                probe.rawResponse,
                            )
                        }
                    }
                    if (!isActive) return@forEachIndexed

                    results.add(
                        EcuResult(
                            address = addr,
                            addressHint = if (addr == "7DF") "OBD2 Broadcast" else
                                if (connectedVehicle?.make.equals("Mazda", true) &&
                                    connectedVehicle?.model.orEmpty().contains("CX-5", true) &&
                                    connectedVehicle?.year == "2016") {
                                    MazdaCx5Protocol.catalogueModuleHint(addr) ?: guessModuleName(addr)
                                } else guessModuleName(addr),
                            mode01Pids = mode01.sorted().map { SupportedPid(it, mode01PidName(it)) },
                            mode09Pids = mode09.sorted().map { SupportedPid(it, mode09PidName(it)) },
                            ecuVin = identity?.second,
                            ecuPartNumber = partNumber,
                            partNumberStatus = partNumberStatus,
                            rawPartNumberResponse = partNumberResponse?.let { repositoryRaw ->
                                if (repositoryRaw.isSuccess) repositoryRaw.displayHex else repositoryRaw.errorDescription
                            },
                            identityStatus = identity?.let { (response, vin) ->
                                when {
                                    vin != null -> "VIN read from UDS DID F190"
                                    response.errorCode == "11" || response.errorCode == "31" ->
                                        "F190 unsupported (NRC ${response.errorCode})"
                                    response.errorCode == "NC" || response.errorCode == "ND" ->
                                        "No F190 response"
                                    response.errorCode != null -> "F190 unavailable (${response.errorCode})"
                                    else -> "F190 response was not a valid 17-character VIN"
                                }
                            },
                            validatedMode01Pids = validatedMode01,
                            rawMode01Candidates = rawCandidates,
                            nissanProbeResults = nissanProbeResults,
                        )
                    )
                    // Emit partial results as we go so the UI updates live
                    _scanState.value = _scanState.value.copy(results = results.toList())
                }

                recordStandardScanEvidence(results, connectedVehicle)
                val profileItems = results.flatMap { ecu ->
                    buildList {
                        ecu.validatedMode01Pids.forEach { pid -> add(VehicleDiscoveryItem("${ecu.address}:01:${pid.code}",pid.name,ecu.address,"Mode 01",true,"Validated (two successful reads)")) }
                        ecu.mode09Pids.forEach { pid -> add(VehicleDiscoveryItem("${ecu.address}:09:${pid.code}",pid.name,ecu.address,"Mode 09",true,"Advertised by ECU")) }
                        ecu.rawMode01Candidates.forEach { raw -> add(VehicleDiscoveryItem("${ecu.address}:01:${raw.code}","Undecoded PID ${raw.code}",ecu.address,"Mode 01",false,"Positive response; decoder unknown",raw.rawResponse)) }
                    }
                }
                // Prefer an ECU VIN if one was independently read; otherwise use the
                // VIN obtained by the normal connection flow. This keeps Deep Scan
                // attached to the existing vehicle profile when F190 is unavailable.
                val scanVin = results.firstNotNullOfOrNull { it.ecuVin } ?: connectedVehicle?.vin
                vehicleDiscoveryRepository.recordScan(
                    vin = scanVin,
                    items = profileItems,
                    ecuCount = results.count { it.address != "7DF" },
                    make = connectedVehicle?.make.orEmpty(),
                    model = connectedVehicle?.model.orEmpty(),
                    year = connectedVehicle?.year.orEmpty(),
                )
                val total = results.sumOf { it.totalPids }
                val isConfirmed2016Cx5 =
                    connectedVehicle?.make.equals("Mazda", ignoreCase = true) &&
                    connectedVehicle?.model.orEmpty().contains("CX-5", ignoreCase = true) &&
                    connectedVehicle?.year == "2016"
                val isConfirmedNissanSentra =
                    connectedVehicle?.make.equals("Nissan", ignoreCase = true) &&
                    connectedVehicle?.model.orEmpty().contains("Sentra", ignoreCase = true)
                _scanState.value = _scanState.value.copy(
                    isScanning = isConfirmed2016Cx5 || isConfirmedNissanSentra,
                    phase = when {
                        isConfirmed2016Cx5 -> "Standard scan complete — starting 2016 CX-5 TCM/DSC diagnostics…"
                        isConfirmedNissanSentra -> "Standard scan complete — checking known Nissan Mode 21 responses…"
                        else -> "Complete — $total PIDs across ${results.size} address${if (results.size != 1) "es" else ""}"
                    },
                    progress = null,
                )
                // Manufacturer routines are stages of Deep Scan, not separate user actions.
                // Run them only when the VIN decoder confirms the exact vehicle application.
                if (isConfirmed2016Cx5) {
                    automaticMazdaJob = viewModelScope.launch {
                        delay(350) // allow the standard scan job to release its scan mutex
                        probeMazdaCx5Transmission()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        discoverMazdaTcmDids()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        discoverMazdaDscDids()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        _scanState.value = _scanState.value.copy(
                            isScanning = false,
                            progress = null,
                            phase = "Complete — standard diagnostics, TCM and DSC checks finished",
                        )
                        automaticMazdaJob = null
                    }
                } else if (isConfirmedNissanSentra) {
                    automaticNissanJob = viewModelScope.launch {
                        delay(350)
                        discoverNissanKnownMode21Responses()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        discoverNissanAbsMode21Identifiers(results.toList())
                        if (!isActive) return@launch
                        discoverNissanCvtMode22SpeedCandidates()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        discoverNissanEngineMode22SpeedCandidates()
                        while (scanJob?.isActive == true) delay(100)
                        if (!isActive) return@launch
                        _scanState.value = _scanState.value.copy(
                            isScanning = false,
                            progress = null,
                            phase = "Complete — standard diagnostics, Mode 21 rechecks and Nissan engine/TCM speed candidates finished",
                        )
                        automaticNissanJob = null
                    }
                }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    _scanState.value = _scanState.value.copy(isScanning = false, phase = "Scan interrupted")
                } finally {
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Preserve generic Deep Scan findings for every vehicle, not only makes
     * with a dedicated manufacturer-specific probe.
     */
    private suspend fun recordStandardScanEvidence(
        results: List<EcuResult>,
        vehicle: com.obdiitools.data.VinInfo?,
    ) {
        val capturedAtMs = System.currentTimeMillis()
        val summary = buildString {
            appendLine("captured_at_ms=$capturedAtMs")
            appendLine("vin=${vehicle?.vin ?: "unknown"}")
            appendLine("make=${vehicle?.make ?: "unknown"}")
            appendLine("model=${vehicle?.model ?: "unknown"}")
            appendLine("year=${vehicle?.year ?: "unknown"}")
            appendLine("responding_ecus=${results.count { it.address != "7DF" }}")
            appendLine("total_advertised_pids=${results.sumOf { it.totalPids }}")
            appendLine("total_validated_mode01_pids=${results.sumOf { it.validatedCount }}")
        }
        sessionRepository.recordDiagnosticPayload(
            "DEEP_SCAN_SUMMARY",
            "scope=all_vehicles; captured_at_ms=$capturedAtMs",
            summary,
        )
        results.forEach { ecu ->
            val detail = buildString {
                appendLine("address=0x${ecu.address}")
                appendLine("address_hint=${ecu.addressHint ?: "unverified"}")
                appendLine("identity_status=${ecu.identityStatus ?: "unavailable"}")
                appendLine("ecu_vin=${ecu.ecuVin ?: "unavailable"}")
                appendLine("part_number_status=${ecu.partNumberStatus ?: "unavailable"}")
                appendLine("part_number=${ecu.ecuPartNumber ?: "unavailable"}")
                appendLine("raw_f187=${ecu.rawPartNumberResponse ?: "unavailable"}")
                appendLine("mode01_advertised=${ecu.mode01Pids.joinToString(",") { it.code }}")
                appendLine("mode01_validated=${ecu.validatedMode01Pids.joinToString(",") { it.code }}")
                appendLine("mode09_advertised=${ecu.mode09Pids.joinToString(",") { it.code }}")
                ecu.rawMode01Candidates.forEach { candidate ->
                    appendLine("raw_mode01_candidate=${candidate.code}; bytes=${candidate.responseDataBytes}; response=${candidate.rawResponse}")
                }
                ecu.nissanProbeResults.forEach { probe ->
                    appendLine("enhanced_probe=${probe.command}; request_ecu=0x${probe.requestAddress}; response_ecu=0x${probe.responseAddress}; raw=${probe.rawResponse}")
                }
            }
            sessionRepository.recordDiagnosticPayload(
                "DEEP_SCAN_ECU_RESULT",
                "scope=all_vehicles; ecu=0x${ecu.address}; captured_at_ms=$capturedAtMs",
                detail,
            )
        }
    }

    /** Explicit, read-only Mode 22 probe for the 2016 CX-5 automatic TCM. */
    fun probeMazdaCx5Transmission() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                _scanState.value = _scanState.value.copy(
                    isProbingMazda = true,
                    mazdaProbeStatus = "Probing Mazda TCM at 0x7E1…",
                    mazdaTransmission = null,
                    mazdaProbeCapturedAtMs = System.currentTimeMillis(),
                )
                try {
                    val rawGear = repository.queryRawUds(MazdaCx5Protocol.TCM_REQUEST_ID, MazdaCx5Protocol.GEAR_DID)
                    if (!isActive) throw CancellationException("Mazda TCM probe cancelled")
                    val rawTemp = repository.queryRawUds(MazdaCx5Protocol.TCM_REQUEST_ID, MazdaCx5Protocol.TRANSMISSION_TEMPERATURE_DID)
                    val gear = UdsResponse.parse(MazdaCx5Protocol.TCM_REQUEST_ID, MazdaCx5Protocol.GEAR_DID, rawGear)
                    val temp = UdsResponse.parse(MazdaCx5Protocol.TCM_REQUEST_ID, MazdaCx5Protocol.TRANSMISSION_TEMPERATURE_DID, rawTemp)
                    val data = MazdaCx5Protocol.parseTransmissionData(gear, temp, rawGear, rawTemp)
                    val found = data.gear != null || data.transmissionTemperatureC != null
                    val capturedAtMs = _scanState.value.mazdaProbeCapturedAtMs ?: System.currentTimeMillis()
                    sessionRepository.recordDiagnosticPayload(
                        "MAZDA_TCM_LIVE_RAW",
                        "request_ecu=0x${MazdaCx5Protocol.TCM_REQUEST_ID}; captured_at_ms=$capturedAtMs",
                        "DID ${MazdaCx5Protocol.GEAR_DID}: $rawGear\nDID ${MazdaCx5Protocol.TRANSMISSION_TEMPERATURE_DID}: $rawTemp",
                    )
                    repository.updateMazdaCx5DashboardData(data.takeIf { found }, capturedAtMs)
                    if (found) {
                        sessionRepository.recordMazdaTcmData(data.gear, data.transmissionTemperatureC)
                    }
                    _scanState.value = _scanState.value.copy(
                        isProbingMazda = false,
                        mazdaProbeStatus = if (found) "Read-only Mazda TCM response received" else
                            "No recognized Mazda TCM data; values remain unavailable",
                        mazdaTransmission = data,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    _scanState.value = _scanState.value.copy(
                        isProbingMazda = false,
                        mazdaProbeStatus = "Mazda TCM probe failed: " + (error.message ?: "communication error"),
                        mazdaTransmission = null,
                    )
                } finally {
                    _scanState.value = _scanState.value.copy(isProbingMazda = false)
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Bounded, read-only Mode 22 discovery against the confirmed 2016 CX-5 TCM.
     * Candidate identifiers come from the CX-5 parameter catalogue; positive
     * replies are reported as raw data only until their layouts are independently
     * validated on this vehicle. No writes, session changes, or actuator commands.
     */
    fun discoverMazdaTcmDids() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                _scanState.value = _scanState.value.copy(
                    isDiscoveringMazdaDids = true,
                    mazdaDidProgress = 0 to MazdaCx5Protocol.TCM_DISCOVERY_CANDIDATES.size,
                    mazdaDidResults = emptyList(),
                )
                val results = mutableListOf<MazdaDidResult>()
                try {
                    MazdaCx5Protocol.TCM_DISCOVERY_CANDIDATES.forEachIndexed { index, candidate ->
                        if (!isActive) throw CancellationException("Mazda DID discovery cancelled")
                        val capturedAt = System.currentTimeMillis()
                        val raw = try {
                            repository.queryRawUds(MazdaCx5Protocol.TCM_REQUEST_ID, candidate.did)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            "ERROR: ${error.message ?: "communication error"}"
                        }
                        val parsed = UdsResponse.parse(MazdaCx5Protocol.TCM_REQUEST_ID, candidate.did, raw)
                        val status = when {
                            raw.startsWith("ERROR:", ignoreCase = true) -> "ADAPTER ERROR"
                            parsed.isSuccess -> "POSITIVE RESPONSE — raw only"
                            parsed.errorCode != null && parsed.errorCode !in setOf("NC", "ND", "ERR", "UNK") ->
                                "NEGATIVE RESPONSE — NRC 0x${parsed.errorCode}"
                            parsed.errorCode == "ND" -> "NO DATA"
                            parsed.errorCode == "ERR" -> "ADAPTER ERROR"
                            parsed.errorCode == "UNK" -> "MALFORMED RESPONSE"
                            else -> "NO RESPONSE"
                        }
                        sessionRepository.recordDiagnosticPayload(
                            "MAZDA_TCM_DID_RAW",
                            "request_ecu=0x${MazdaCx5Protocol.TCM_REQUEST_ID}; command=22${candidate.did}; status=$status; captured_at_ms=$capturedAt",
                            raw,
                        )
                        results += MazdaDidResult(
                            did = candidate.did,
                            description = candidate.description,
                            status = status,
                            rawResponse = raw.ifBlank { "(no response)" },
                            requestCommand = "22${candidate.did}",
                            capturedAtMs = capturedAt,
                        )
                        if (status.startsWith("POSITIVE RESPONSE")) {
                            vehicleDiscoveryRepository.recordMazdaDids(listOf(VehicleDiscoveryItem(
                                "0x${MazdaCx5Protocol.TCM_REQUEST_ID}:22:${candidate.did}",candidate.description,
                                MazdaCx5Protocol.TCM_REQUEST_ID,"Manufacturer-specific UDS DID",
                                candidate.did.uppercase() in setOf("1E12","1E1C"),
                                if(candidate.did.uppercase() in setOf("1E12","1E1C")) "Positive response; decoder available" else "Positive response; raw only",
                                raw,capturedAt
                            )), _scanState.value.vehicleVin)
                        }
                        saveMazdaDidResults(results, _scanState.value.vehicleVin)
                        _scanState.value = _scanState.value.copy(
                            mazdaDidProgress = (index + 1) to MazdaCx5Protocol.TCM_DISCOVERY_CANDIDATES.size,
                            mazdaDidResults = results.toList(),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    results += MazdaDidResult("----", "Discovery error", error.message ?: "Communication error", "")
                    saveMazdaDidResults(results, _scanState.value.vehicleVin)
                    _scanState.value = _scanState.value.copy(mazdaDidResults = results.toList())
                } finally {
                    _scanState.value = _scanState.value.copy(
                        isDiscoveringMazdaDids = false,
                        mazdaDidProgress = null,
                    )
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Read-only Mode 22 discovery against the Mazda CX-5 DSC controller.
     * Existing wheel-speed DIDs are already decoded and are deliberately not
     * reprobed here. New catalogue candidates are retained as raw responses
     * until their scaling is independently validated on this vehicle.
     */
    fun discoverMazdaDscDids() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                val candidates = MazdaCx5Protocol.DSC_DISCOVERY_CANDIDATES
                _scanState.value = _scanState.value.copy(
                    isDiscoveringMazdaDscDids = true,
                    mazdaDscDidProgress = 0 to candidates.size,
                    mazdaDscDidResults = emptyList(),
                )
                val results = mutableListOf<MazdaDidResult>()
                try {
                    candidates.forEachIndexed { index, candidate ->
                        if (!isActive) throw CancellationException("Mazda DSC DID discovery cancelled")
                        val capturedAt = System.currentTimeMillis()
                        val raw = try {
                            repository.queryRawUds(MazdaCx5Protocol.DSC_REQUEST_ID, candidate.did)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            "ERROR: ${error.message ?: "communication error"}"
                        }
                        val parsed = UdsResponse.parse(MazdaCx5Protocol.DSC_REQUEST_ID, candidate.did, raw)
                        val status = when {
                            raw.startsWith("ERROR:", true) -> "ADAPTER ERROR"
                            parsed.isSuccess -> "POSITIVE RESPONSE — raw only; decoder not verified"
                            parsed.errorCode != null && parsed.errorCode !in setOf("NC", "ND", "ERR", "UNK") ->
                                "NEGATIVE RESPONSE — NRC 0x${parsed.errorCode}"
                            parsed.errorCode == "ND" -> "NO DATA"
                            parsed.errorCode == "ERR" -> "ADAPTER ERROR"
                            parsed.errorCode == "UNK" -> "MALFORMED RESPONSE"
                            else -> "NO RESPONSE"
                        }
                        val result = MazdaDidResult(
                            did = candidate.did,
                            description = candidate.description,
                            status = status,
                            rawResponse = raw.ifBlank { "(no response)" },
                            requestCommand = "22${candidate.did}",
                            requestAddress = MazdaCx5Protocol.DSC_REQUEST_ID,
                            expectedResponseAddress = "768",
                            capturedAtMs = capturedAt,
                        )
                        results += result
                        sessionRepository.recordDiagnosticPayload(
                            "MAZDA_DSC_DID_RAW",
                            "request_ecu=0x${MazdaCx5Protocol.DSC_REQUEST_ID}; response_ecu=0x768; command=22${candidate.did}; status=$status; captured_at_ms=$capturedAt",
                            raw,
                        )
                        if (parsed.isSuccess) {
                            vehicleDiscoveryRepository.recordMazdaDids(listOf(VehicleDiscoveryItem(
                                "0x760:22:${candidate.did}", candidate.description, "760",
                                "Manufacturer-specific UDS DID", false,
                                "Positive response; raw only; scaling not verified", raw, capturedAt
                            )), _scanState.value.vehicleVin)
                        }
                        _scanState.value = _scanState.value.copy(
                            mazdaDscDidProgress = (index + 1) to candidates.size,
                            mazdaDscDidResults = results.toList(),
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    results += MazdaDidResult(
                        "----", "DSC discovery error", error.message ?: "Communication error", ""
                    )
                    _scanState.value = _scanState.value.copy(mazdaDscDidResults = results.toList())
                } finally {
                    _scanState.value = _scanState.value.copy(
                        isDiscoveringMazdaDscDids = false,
                        mazdaDscDidProgress = null,
                    )
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Rechecks only Nissan Mode 21 identifiers with prior positive captures:
     * 0x745/21 02 and 0x74D/21 00, 40, 41, 4C. These addresses are deliberately
     * left unidentified; this is raw evidence collection, not an ABS decoder.
     */
    fun discoverNissanKnownMode21Responses() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                val requests = listOf(
                    "745" to "02",
                    "74D" to "00",
                    "74D" to "40",
                    "74D" to "41",
                    "74D" to "4C",
                )
                val results = mutableListOf<NissanMode21ProbeResult>()
                _scanState.value = _scanState.value.copy(
                    isProbingNissanMode21 = true,
                    nissanMode21Results = emptyList(),
                )
                try {
                    requests.forEachIndexed { index, (address, identifier) ->
                        if (!isActive) throw CancellationException("Nissan Mode 21 probe cancelled")
                        _scanState.value = _scanState.value.copy(
                            phase = "Nissan Mode 21 raw probe — 0x$address / 0x$identifier (${index + 1}/${requests.size})"
                        )
                        val raw = try {
                            repository.readNissanLocalIdentifier(address, identifier)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            "ERROR: ${error.message ?: "communication error"}"
                        }
                        val compact = raw.filter { it in "0123456789ABCDEFabcdef" }.uppercase()
                        val status = when {
                            raw.startsWith("ERROR:", true) -> "ADAPTER ERROR"
                            compact.contains("61$identifier") -> "POSITIVE RESPONSE — raw only"
                            Regex("7F21[0-9A-F]{2}").containsMatchIn(compact) ->
                                "NEGATIVE RESPONSE — ${Regex("7F21([0-9A-F]{2})").find(compact)?.groupValues?.get(1) ?: "unknown NRC"}"
                            raw.isBlank() || raw.contains("NO DATA", true) -> "NO RESPONSE"
                            else -> "UNCLASSIFIED RESPONSE"
                        }
                        results += NissanMode21ProbeResult(address, identifier, status, raw.ifBlank { "(no response)" })
                        sessionRepository.recordDiagnosticPayload(
                            "NISSAN_MODE21_RAW",
                            "request_ecu=0x$address; command=21$identifier; status=$status; captured_at_ms=" + System.currentTimeMillis(),
                            raw,
                        )
                        _scanState.value = _scanState.value.copy(nissanMode21Results = results.toList())
                        delay(80)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    _scanState.value = _scanState.value.copy(isProbingNissanMode21 = false)
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Run the complete read-only Mode 21 identifier sweep only on Nissan ABS /
     * stability controllers whose own F187 or 2183 identity read was positive.
     * This avoids sending 256 requests to an address that merely appeared in a
     * cross-model address catalogue. Every response, including NRC/no-response,
     * is retained in the next session export for later signal research.
     */
    private suspend fun discoverNissanAbsMode21Identifiers(results: List<EcuResult>) {
        val candidates = listOf("740", "73F")
        val confirmedAddresses = candidates.filter { address ->
            val ecu = results.firstOrNull { it.address.equals(address, ignoreCase = true) }
            ecu != null && (
                ecu.ecuPartNumber != null ||
                    ecu.nissanProbeResults.any { probe ->
                        probe.command == "2183" &&
                            probe.rawResponse.replace(Regex("[^0-9A-Fa-f]"), "")
                                .uppercase().contains("6183")
                    }
                )
        }
        if (confirmedAddresses.isEmpty()) {
            _scanState.value = _scanState.value.copy(
                phase = "Nissan ABS/stability identification finished — no chassis controller confirmed for Mode 21 sweep",
            )
            return
        }

        // ABS identifier discovery is restricted to a confirmed stationary,
        // Parked vehicle. Never run a 256-request chassis sweep while driving.
        val speedReading = repository.vehicleSpeed.value
        val selector = repository.nissanCvt7Data.value.selectorPosition.value
        val nowMs = System.currentTimeMillis()
        val speedIsFreshAndZero = speedReading != null &&
            speedReading.speedKph == 0 &&
            nowMs - speedReading.capturedAtMs in 0L..3_000L
        if (!speedIsFreshAndZero || selector != "P") {
            val reason = "requires fresh OBD speed=0 km/h and live CVT selector=P; " +
                "speed_kph=\${speedReading?.speedKph}; " +
                "speed_age_ms=\${speedReading?.let { nowMs - it.capturedAtMs }}; selector=$selector"
            _scanState.value = _scanState.value.copy(
                phase = "Nissan ABS Mode 21 sweep skipped — vehicle must be stationary in Park",
                progress = null,
            )
            sessionRepository.recordDiagnosticPayload(
                "NISSAN_ABS_MODE21_SWEEP_SKIPPED",
                reason,
                reason,
            )
            return
        }

        repository.pausePolling()
        try {
            confirmedAddresses.forEach { address ->
                if (!kotlin.coroutines.coroutineContext.isActive) {
                    throw CancellationException("Nissan ABS Mode 21 sweep cancelled")
                }
                repository.probeNissanLocalIdentifiers(
                    ecuAddress = address,
                    onProgress = { done, total ->
                        _scanState.value = _scanState.value.copy(
                            phase = "Nissan ABS/stability Mode 21 — 0x" + address + " (" + done + "/" + total + ")",
                            progress = done to total,
                        )
                    },
                    onResult = { row ->
                        val fields = row.split(" | ", limit = 3)
                        val command = fields.getOrNull(0).orEmpty()
                        val status = fields.getOrNull(1).orEmpty()
                        val raw = fields.getOrNull(2).orEmpty()
                        sessionRepository.recordDiagnosticPayload(
                            "NISSAN_ABS_MODE21_RAW",
                            "request_ecu=0x" + address + "; command=" + command +
                                "; status=" + status + "; captured_at_ms=" + System.currentTimeMillis(),
                            raw,
                        )
                    },
                )
            }
        } finally {
            _scanState.value = _scanState.value.copy(progress = null)
            repository.resumePolling()
        }
    }

    /**
     * Tests Car Scanner's 2019+ Versa N18 CVT speed DIDs on the confirmed
     * Sentra CVT7 TCM. This is raw evidence only: the Versa profile is not a
     * Sentra profile, so these values are never fed into live vehicle speed.
     */
    fun discoverNissanCvtMode22SpeedCandidates() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                val results = mutableListOf<NissanCvtSpeedProbeResult>()
                _scanState.value = _scanState.value.copy(
                    isProbingNissanCvtSpeed = true,
                    nissanCvtSpeedResults = emptyList(),
                )
                try {
                    val rawResults = try {
                        repository.probeNissanCvtSpeedDids()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        listOf("ERROR" to "ERROR: ${error.message ?: "communication error"}")
                    }
                    val descriptions = mapOf(
                        "10C0" to "Enter Nissan diagnostic session",
                        "221101" to "CVT VSP sensor",
                        "221102" to "CVT estimated VSP",
                        "221103" to "CVT vehicle speed",
                        "1081" to "Restore default diagnostic session",
                    )
                    val expectedCommands = listOf("10C0", "221101", "221102", "221103", "1081")
                    val responses = rawResults.toMap()
                    expectedCommands.forEachIndexed { index, command ->
                        if (!isActive) throw CancellationException("Nissan CVT Mode 22 probe cancelled")
                        _scanState.value = _scanState.value.copy(
                            phase = "Nissan CVT Mode 22 candidate — $command (${index + 1}/${expectedCommands.size})",
                        )
                        val raw = responses[command] ?: if (rawResults.isEmpty()) {
                            "NO DATA / no adapter response"
                        } else {
                            "(command not returned)"
                        }
                        val candidate = if (command.startsWith("22")) {
                            val did = command.substring(2)
                            val parsed = UdsResponse.parse("7E1", did, raw)
                            NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(parsed)
                        } else null
                        val compact = raw.filter { it in "0123456789ABCDEFabcdef" }.uppercase()
                        val status = when {
                            command == "10C0" && compact.contains("50C0") ->
                                "POSITIVE — diagnostic session entered"
                            command == "1081" && compact.contains("5081") ->
                                "POSITIVE — default session restored"
                            command.startsWith("22") && candidate != null ->
                                "POSITIVE — $candidate km/h candidate (Versa N18 profile; not Sentra-verified)"
                            command.startsWith("22") && Regex("7F22[0-9A-F]{2}").containsMatchIn(compact) ->
                                "NEGATIVE — NRC ${Regex("7F22([0-9A-F]{2})").find(compact)?.groupValues?.get(1) ?: "unknown"}"
                            command == "10C0" && Regex("7F10[0-9A-F]{2}").containsMatchIn(compact) ->
                                "SESSION REJECTED — NRC ${Regex("7F10([0-9A-F]{2})").find(compact)?.groupValues?.get(1) ?: "unknown"}"
                            command == "1081" && Regex("7F10[0-9A-F]{2}").containsMatchIn(compact) ->
                                "SESSION CLOSE REJECTED — NRC ${Regex("7F10([0-9A-F]{2})").find(compact)?.groupValues?.get(1) ?: "unknown"}"
                            raw.startsWith("ERROR:", true) -> "ADAPTER ERROR"
                            raw.contains("NO DATA", true) || raw.isBlank() -> "NO RESPONSE"
                            command.startsWith("22") && compact.startsWith("62") ->
                                "POSITIVE RESPONSE — raw only; no candidate byte"
                            else -> "UNCLASSIFIED RESPONSE"
                        }
                        results += NissanCvtSpeedProbeResult(
                            command = command,
                            description = descriptions[command] ?: command,
                            status = status,
                            rawResponse = raw.ifBlank { "(no response)" },
                            candidateSpeedKph = candidate,
                        )
                        sessionRepository.recordDiagnosticPayload(
                            "NISSAN_TCM_SPEED_CANDIDATE_RAW",
                            "request_ecu=0x7E1; response_ecu=0x7E9; command=$command; status=$status; captured_at_ms=" + System.currentTimeMillis(),
                            raw,
                        )
                        _scanState.value = _scanState.value.copy(nissanCvtSpeedResults = results.toList())
                        delay(80)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    _scanState.value = _scanState.value.copy(isProbingNissanCvtSpeed = false)
                    repository.resumePolling()
                }
            }
        }
    }

    /**
     * Tests Car Scanner's Nissan engine-ECU speed PIDs on 7E0 -> 7E8.
     * 221102 is byte A * 2 km/h; 2212A1 is unsigned AB / 10 km/h.
     * These reference-app mappings are candidates, not yet confirmed on this Sentra.
     */
    fun discoverNissanEngineMode22SpeedCandidates() {
        if (scanJob?.isActive == true) return
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                repository.pausePolling()
                val results = mutableListOf<NissanEngineSpeedProbeResult>()
                _scanState.value = _scanState.value.copy(
                    isProbingNissanEngineSpeed = true,
                    nissanEngineSpeedResults = emptyList(),
                )
                try {
                    val rawResults = try {
                        repository.probeNissanEngineSpeedDids()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        listOf("ERROR" to ("ERROR: " + (error.message ?: "communication error")))
                    }
                    val descriptions = mapOf(
                        "221102" to "Nissan vehicle speed — byte A × 2",
                        "2212A1" to "Nissan vehicle speed — unsigned AB ÷ 10",
                    )
                    val responses = rawResults.toMap()
                    listOf("221102", "2212A1").forEachIndexed { index, command ->
                        if (!isActive) throw CancellationException("Nissan engine speed probe cancelled")
                        _scanState.value = _scanState.value.copy(
                            phase = "Nissan engine Mode 22 candidate — " + command + " (" + (index + 1) + "/2)",
                        )
                        val raw = responses[command] ?: if (rawResults.isEmpty()) {
                            "NO DATA / no adapter response"
                        } else "(command not returned)"
                        val did = command.substring(2)
                        val parsed = UdsResponse.parse("7E0", did, raw)
                        val candidate = NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(parsed)
                        val compact = raw.filter { it in "0123456789ABCDEFabcdef" }.uppercase()
                        val nrc = Regex("7F22([0-9A-F]{2})").find(compact)?.groupValues?.get(1)
                        val status = when {
                            candidate != null -> "POSITIVE — " + candidate + " km/h profile candidate; not Sentra-verified"
                            nrc != null -> "NEGATIVE — NRC " + nrc
                            raw.startsWith("ERROR:", true) -> "ADAPTER ERROR"
                            raw.contains("NO DATA", true) || raw.isBlank() -> "NO RESPONSE"
                            compact.startsWith("62") -> "POSITIVE RESPONSE — raw only; payload incomplete"
                            else -> "UNCLASSIFIED RESPONSE"
                        }
                        results += NissanEngineSpeedProbeResult(
                            command = command,
                            description = descriptions[command] ?: command,
                            status = status,
                            rawResponse = raw.ifBlank { "(no response)" },
                            candidateSpeedKph = candidate,
                        )
                        sessionRepository.recordDiagnosticPayload(
                            "NISSAN_ENGINE_SPEED_CANDIDATE_RAW",
                            "request_ecu=0x7E0; response_ecu=0x7E8; command=$command; status=$status; captured_at_ms=" + System.currentTimeMillis(),
                            raw,
                        )
                        _scanState.value = _scanState.value.copy(nissanEngineSpeedResults = results.toList())
                        delay(80)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    _scanState.value = _scanState.value.copy(isProbingNissanEngineSpeed = false)
                    repository.resumePolling()
                }
            }
        }
    }

    fun cancelScan() {
        automaticMazdaJob?.cancel()
        automaticMazdaJob = null
        automaticNissanJob?.cancel()
        automaticNissanJob = null
        scanJob?.cancel()
        _scanState.value = _scanState.value.copy(
            isScanning = false, isProbingNissanMode21 = false, isProbingNissanCvtSpeed = false, isProbingNissanEngineSpeed = false, isProbingMazda = false,
            isDiscoveringMazdaDscDids = false, progress = null, mazdaDidProgress = null,
            mazdaDscDidProgress = null, phase = "Cancelled"
        )
    }

    override fun onCleared() {
        automaticMazdaJob?.cancel()
        automaticNissanJob?.cancel()
        scanJob?.cancel()
        super.onCleared()
    }

    private fun mode01PidName(code: String) = mode01Names[code.uppercase()] ?: "PID $code"

    private fun mode09PidName(code: String) = MODE09_NAMES[code.uppercase()] ?: "Info ${code.takeLast(2)}"

    companion object {
        private const val MAX_RAW_MODE01_CANDIDATES_PER_ECU = 12

        // Request/response pairs transcribed from Car Scanner's NissanCANECU
        // table. These are cross-model Nissan candidates, not proof that a module
        // is fitted to the 2016 Sentra. All extra probes below are read-only.
        private val NISSAN_RESPONSE_HEADERS = mapOf(
            "7E0" to "7E8",
            "7E1" to "7E9",
            "740" to "760", // ABS
            "745" to "765", // BCM
            "73F" to "761", // Vehicle stability control
            "723" to "735", // Intelligent brake assist
            "70E" to "70F", // e-ACT brake controller
            "7B0" to "7B8", // Electronically controlled brake system
        )

        // Keep this list limited to chassis/braking candidates relevant to the
        // requested signals. Do not add the catalogue's unrelated airbags, HVAC,
        // steering variants, etc. merely because they appear in its global table.
        private val NISSAN_CHASSIS_PROBE_ADDRESSES = listOf(
            "740", "73F", "723", "70E", "7B0"
        )

        private fun isPositiveMode01Response(raw: String, pid: String): Boolean {
            val prefix = "41" + pid.takeLast(2)
            return raw.split(Regex("[\\r\\n]+")).any { line ->
                line.replace(Regex("[^0-9A-Fa-f]"), "")
                    .uppercase()
                    .let { it.startsWith(prefix) && it.length >= prefix.length + 2 }
            }
        }

        private fun mode01ResponseDataBytes(raw: String, pid: String): Int {
            val prefix = "41" + pid.takeLast(2)
            val line = raw.split(Regex("[\\r\\n]+"))
                .map { it.replace(Regex("[^0-9A-Fa-f]"), "").uppercase() }
                .firstOrNull { it.startsWith(prefix) && it.length >= prefix.length + 2 }
                ?: return 0
            return (line.length - prefix.length) / 2
        }

        private val MODE09_NAMES = mapOf(
            "0901" to "VIN Message Count",
            "0902" to "Vehicle Identification Number (VIN)",
            "0903" to "Calibration ID Count",
            "0904" to "Calibration ID",
            "0905" to "CVN Count",
            "0906" to "Calibration Verification Number (CVN)",
            "0907" to "Performance Tracking Count",
            "0908" to "In-Use Performance Tracking",
            "0909" to "ECU Name Count",
            "090A" to "ECU Name",
            "090B" to "Performance Tracking (compression ignition)",
        )
    }
}
