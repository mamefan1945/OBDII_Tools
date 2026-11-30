package com.obdiitools.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.obd.ConnectionState
import com.obdiitools.obd.EcuScanResult
import com.obdiitools.obd.KnownEcu
import com.obdiitools.obd.UdsResponse
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class UdsViewModel @Inject constructor(
    private val repository: OBDRepository,
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = repository.connectionState
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectionState.Disconnected)

    private val _selectedEcu = MutableStateFlow(KnownEcu.ENGINE)
    val selectedEcu: StateFlow<KnownEcu> = _selectedEcu.asStateFlow()

    private val _customAddress = MutableStateFlow("")
    val customAddress: StateFlow<String> = _customAddress.asStateFlow()

    private val _headerInput = MutableStateFlow("")
    val headerInput: StateFlow<String> = _headerInput.asStateFlow()

    private val _prefixInput = MutableStateFlow("")
    val prefixInput: StateFlow<String> = _prefixInput.asStateFlow()

    private val _didInput = MutableStateFlow("")
    val didInput: StateFlow<String> = _didInput.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _responses = MutableStateFlow<List<UdsResponse>>(emptyList())
    val responses: StateFlow<List<UdsResponse>> = _responses.asStateFlow()

    private val _scanResults = MutableStateFlow<List<EcuScanResult>>(emptyList())
    val scanResults: StateFlow<List<EcuScanResult>> = _scanResults.asStateFlow()

    // Pair(done, total); null = not scanning
    private val _scanProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val scanProgress: StateFlow<Pair<Int, Int>?> = _scanProgress.asStateFlow()

    private val _nissanProbeProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val nissanProbeProgress: StateFlow<Pair<Int, Int>?> = _nissanProbeProgress.asStateFlow()

    private val _nissanProbeResults = MutableStateFlow<List<String>>(emptyList())
    private val _nissanProbeEcuAddress = MutableStateFlow<String?>(null)
    val nissanProbeResults: StateFlow<List<String>> = _nissanProbeResults.asStateFlow()

    private val _nissanProbeStatus = MutableStateFlow<String?>(null)
    val nissanProbeStatus: StateFlow<String?> = _nissanProbeStatus.asStateFlow()

    private val _nissanIdentityProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val nissanIdentityProgress: StateFlow<Pair<Int, Int>?> = _nissanIdentityProgress.asStateFlow()
    private val _nissanIdentityResults = MutableStateFlow<List<String>>(emptyList())
    val nissanIdentityResults: StateFlow<List<String>> = _nissanIdentityResults.asStateFlow()
    private val _nissanIdentityStatus = MutableStateFlow<String?>(null)
    val nissanIdentityStatus: StateFlow<String?> = _nissanIdentityStatus.asStateFlow()

    private val _mode21Identifier = MutableStateFlow("41")
    val mode21Identifier: StateFlow<String> = _mode21Identifier.asStateFlow()

    private val _mode21Result = MutableStateFlow<String?>(null)
    val mode21Result: StateFlow<String?> = _mode21Result.asStateFlow()

    /**
     * Compares Nissan Mode 21 identifier 02 across the already-discovered
     * Sentra diagnostic addresses. Printable payloads are surfaced as ASCII;
     * no ECU type is inferred except by a separately verified part-number match.
     */
    fun startNissanIdentityScan() {
        if (_isLoading.value || _scanProgress.value != null || _nissanProbeProgress.value != null ||
            _nissanIdentityProgress.value != null) return
        val addresses = listOf("71D", "71E", "740", "742", "743", "745", "74D", "752", "7E0", "7E1")
        viewModelScope.launch {
            _isLoading.value = true
            _nissanIdentityResults.value = emptyList()
            _nissanIdentityStatus.value = null
            _nissanIdentityProgress.value = 0 to addresses.size
            repository.pausePolling()
            try {
                val rawResults = repository.probeNissanEcuIdentityIdentifier02(addresses) { done, total ->
                    _nissanIdentityProgress.value = done to total
                }
                _nissanIdentityResults.value = rawResults.map { line ->
                    val compact = line.replace(" ", "")
                    val payload = Regex("(?i)6102([0-9A-F]+)").find(compact)?.groupValues?.get(1)
                    val ascii = payload?.takeIf { it.length >= 2 && it.length % 2 == 0 }
                        ?.chunked(2)
                        ?.mapNotNull { it.toIntOrNull(16)?.toChar() }
                        ?.takeIf { chars -> chars.isNotEmpty() && chars.all { it.code in 0x20..0x7E } }
                        ?.joinToString("")
                    if (ascii != null) "$line | ASCII: $ascii" else line
                }
                val readable = _nissanIdentityResults.value.count { " | ASCII: " in it }
                _nissanIdentityStatus.value =
                    "Identifier 02 comparison complete: ${rawResults.size} addresses checked; $readable returned printable ASCII."
            } catch (e: Exception) {
                _nissanIdentityStatus.value = "Identity comparison failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _nissanIdentityProgress.value = null
                repository.resumePolling()
                _isLoading.value = false
            }
        }
    }

    fun startNissanDiscovery() {
        if (_isLoading.value || _scanProgress.value != null || _nissanProbeProgress.value != null) return
        val address = if (_selectedEcu.value == KnownEcu.CUSTOM) _customAddress.value else _selectedEcu.value.address
        if (!address.matches(Regex("(?i)^[0-9A-F]{3}$"))) return
        viewModelScope.launch {
            _isLoading.value = true
            _nissanProbeResults.value = emptyList()
            _nissanProbeStatus.value = null
            _nissanProbeProgress.value = 0 to 256
            repository.pausePolling()
            try {
                val hits = repository.probeNissanLocalIdentifiers(address) { done, total ->
                    _nissanProbeProgress.value = done to total
                }
                _nissanProbeResults.value = hits
                _nissanProbeEcuAddress.value = address
                val positiveCount = hits.count { " | POSITIVE | " in it }
                val negativeCount = hits.count { " | NRC " in it }
                val noResponseCount = hits.count { " | NO RESPONSE | " in it }
                _nissanProbeStatus.value =
                    "Sweep complete on 0x$address: $positiveCount positive, $negativeCount negative, $noResponseCount no-response (256 requests).";
            } catch (e: Exception) {
                _nissanProbeStatus.value = "Probe failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                _nissanProbeProgress.value = null
                repository.resumePolling()
                _isLoading.value = false
            }
        }
    }

    private var rollingScanJob: Job? = null
    private val _rollingScanRunning = MutableStateFlow(false)
    val rollingScanRunning: StateFlow<Boolean> = _rollingScanRunning.asStateFlow()
    private val _rollingScanResults = MutableStateFlow<List<String>>(emptyList())
    val rollingScanResults: StateFlow<List<String>> = _rollingScanResults.asStateFlow()
    private val _rollingScanStatus = MutableStateFlow<String?>(null)
    val rollingScanStatus: StateFlow<String?> = _rollingScanStatus.asStateFlow()
    private val _rollingScanSampleCount = MutableStateFlow(0)
    val rollingScanSampleCount: StateFlow<Int> = _rollingScanSampleCount.asStateFlow()

    fun startRollingMode21Scan(identifierOnly: String? = null) {
        if (_rollingScanRunning.value || _isLoading.value || _scanProgress.value != null || _nissanProbeProgress.value != null) return
        val address = if (_selectedEcu.value == KnownEcu.CUSTOM) _customAddress.value else _selectedEcu.value.address
        if (!address.matches(Regex("(?i)^[0-9A-F]{3}$"))) return
        if (_nissanProbeEcuAddress.value != address) {
            _rollingScanStatus.value = "Run a full Mode 21 sweep on selected ECU 0x$address first; the current sweep belongs to ${_nissanProbeEcuAddress.value ?: "no ECU"}."
            return
        }
        // Use only identifiers that positively responded in the completed sweep.
        // Skip boundary/support-like IDs; retain ordinary IDs including 02 as a stable control.
        val identifiers = _nissanProbeResults.value
            .filter { " | POSITIVE | " in it }
            .mapNotNull { Regex("(?i)^21([0-9A-F]{2})").find(it)?.groupValues?.get(1) }
            .filterNot { it in setOf("00", "20", "40", "60") }
            .distinct()
        if (identifiers.isEmpty()) {
            _rollingScanStatus.value = "Run a full Mode 21 sweep on this ECU first; no positive identifiers are available."
            return
        }
        val selectedIdentifiers = if (identifierOnly == null) identifiers else {
            val requested = identifierOnly.uppercase()
            if (requested !in identifiers) {
                _rollingScanStatus.value = "Mode 21 identifier $requested did not respond positively in the latest sweep on 0x$address."
                return
            }
            listOf(requested)
        }
        rollingScanJob = viewModelScope.launch {
            _rollingScanRunning.value = true
            _isLoading.value = true
            _rollingScanResults.value = emptyList()
            _rollingScanSampleCount.value = 0
            _rollingScanStatus.value = if (identifierOnly != null) {
                "Capturing only Mode 21 identifier ${selectedIdentifiers.single()} from ECU 0x$address for 60 seconds."
            } else {
                "Capturing 0x$address for 60 seconds across ${selectedIdentifiers.size} positive identifiers: ${selectedIdentifiers.joinToString(", ")}"
            }
            repository.pausePolling()
            try {
                val rows = repository.rollingScanNissanLocalIdentifiers(address, selectedIdentifiers, 60_000L) { count ->
                    _rollingScanSampleCount.value = count
                }
                val compact = compactRollingScan(rows)
                _rollingScanResults.value = compact
                _rollingScanStatus.value =
                    if (identifierOnly != null) {
                        "Focused 0x${selectedIdentifiers.single()} capture complete: ${_rollingScanSampleCount.value} raw samples. ${compact.size} copyable chunks."
                    } else {
                        "Rolling scan complete: ${_rollingScanSampleCount.value} raw samples across ${selectedIdentifiers.size} identifiers. ${compact.size} copyable chunks; identifiers are ranked by changing responses."
                    }
            } catch (e: CancellationException) {
                _rollingScanStatus.value = "Rolling scan stopped. ${_rollingScanSampleCount.value} samples captured."
                throw e
            } catch (e: Exception) {
                _rollingScanStatus.value = "Rolling scan failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                repository.resumePolling()
                _rollingScanRunning.value = false
                _isLoading.value = false
                rollingScanJob = null
            }
        }
    }

    /**
     * Converts the raw capture into change-only text. Each identifier keeps its
     * first observation and subsequent transitions; identical consecutive
     * responses are suppressed. Identifiers are ranked by transition count.
     * The result is split into independently selectable chunks under 5 KB.
     */
    private fun compactRollingScan(rows: List<String>): List<String> {
        val samplesById = linkedMapOf<String, MutableList<Pair<Long, String>>>()
        rows.drop(1).forEach { row ->
            val firstComma = row.indexOf(',')
            val secondComma = row.indexOf(',', firstComma + 1)
            if (firstComma <= 0 || secondComma <= firstComma) return@forEach
            val elapsed = row.substring(0, firstComma).toLongOrNull() ?: return@forEach
            val id = row.substring(firstComma + 1, secondComma)
            val raw = row.substring(secondComma + 1).trim().removeSurrounding("\"")
                .replace("\"\"", "\"")
            val values = samplesById.getOrPut(id) { mutableListOf() }
            if (values.lastOrNull()?.second != raw) values.add(elapsed to raw)
            else if (values.isEmpty()) values.add(elapsed to raw)
        }

        val ranked = samplesById.map { (id, changes) ->
            val sampleCount = rows.drop(1).count { it.substringAfter(',', "").substringBefore(',') == id }
            Triple(id, changes, sampleCount)
        }.sortedWith(compareByDescending<Triple<String, MutableList<Pair<Long, String>>, Int>> { it.second.size - 1 }
            .thenBy { it.first })

        val lines = mutableListOf<String>()
        lines.add("NISSAN MODE 21 — CHANGE-ONLY CAPTURE")
        lines.add("Raw samples: ${rows.size - 1}; IDs sampled: ${samplesById.size}")
        lines.add("Repeated identical responses omitted. Ranked by response transitions.")
        ranked.forEach { (id, changes, sampleCount) ->
            lines.add("")
            lines.add("ID $id | $sampleCount samples | ${(changes.size - 1).coerceAtLeast(0)} changes | ${changes.size} distinct states")
            changes.forEach { (elapsed, raw) -> lines.add("  ${elapsed}ms = $raw") }
        }

        val maxChunkChars = 5000
        val chunks = mutableListOf<String>()
        var current = StringBuilder()
        lines.forEach { line ->
            val addition = if (current.isEmpty()) line else "\n$line"
            if (current.length + addition.length > maxChunkChars && current.isNotEmpty()) {
                chunks.add(current.toString())
                current = StringBuilder(line)
            } else {
                current.append(addition)
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        val total = chunks.size
        return chunks.mapIndexed { index, content ->
            "CHUNK ${index + 1}/$total (copy this section only)\n$content"
        }
    }

    fun stopRollingMode21Scan() { rollingScanJob?.cancel() }
    fun selectEcu(ecu: KnownEcu) { _selectedEcu.value = ecu }
    fun setCustomAddress(addr: String) { _customAddress.value = addr.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(3) }
    fun setHeader(header: String) { _headerInput.value = header.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(8) }
    fun setPrefix(prefix: String) { _prefixInput.value = prefix.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(2) }
    fun setDid(did: String) { _didInput.value = did.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(4) }
    fun clearHistory() { _responses.value = emptyList() }

    fun setMode21Identifier(value: String) {
        _mode21Identifier.value = value.uppercase()
            .filter { it in '0'..'9' || it in 'A'..'F' }
            .take(2)
        _mode21Result.value = null
    }

    fun sendMode21Read() {
        val ecu = _selectedEcu.value
        val address = if (ecu == KnownEcu.CUSTOM) _customAddress.value else ecu.address
        val identifier = _mode21Identifier.value
        if (!address.matches(Regex("(?i)^[0-9A-F]{3}$")) ||
            !identifier.matches(Regex("(?i)^[0-9A-F]{2}$")) ||
            _isLoading.value || _scanProgress.value != null || _nissanProbeProgress.value != null) return

        viewModelScope.launch {
            _isLoading.value = true
            _mode21Result.value = null
            repository.pausePolling()
            try {
                val raw = repository.readNissanLocalIdentifier(address, identifier)
                _mode21Result.value = if (raw.isBlank()) {
                    "ECU $address — request 21$identifier: no response"
                } else {
                    "ECU $address — request 21$identifier\n$raw"
                }
            } catch (e: Exception) {
                _mode21Result.value = "ECU $address — request 21$identifier failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                repository.resumePolling()
                _isLoading.value = false
            }
        }
    }

    fun startEcuScan() {
        if (_scanProgress.value != null || _isLoading.value) return
        _scanProgress.value = 0 to 128
        viewModelScope.launch {
            _scanResults.value = emptyList()
            repository.pausePolling()
            try {
                repository.scanEcus(
                    onResult = { result -> _scanResults.value = _scanResults.value + result },
                    onProgress = { done, total -> _scanProgress.value = done to total },
                )
            } finally {
                _scanProgress.value = null
                repository.resumePolling()
            }
        }
    }

    fun selectScanResult(result: EcuScanResult) {
        _selectedEcu.value = KnownEcu.CUSTOM
        _customAddress.value = result.address
    }

    fun sendRequest() {
        val ecu = _selectedEcu.value
        val address = if (ecu == KnownEcu.CUSTOM) _customAddress.value else ecu.address
        val did = _didInput.value
        val header = _headerInput.value.trim()
        val prefix = _prefixInput.value.trim()
        if (!address.matches(Regex("(?i)^[0-9A-F]{3}$")) ||
            !did.matches(Regex("(?i)^[0-9A-F]{4}$")) ||
            (header.isNotEmpty() && !header.matches(Regex("(?i)^(?:[0-9A-F]{3}|[0-9A-F]{8})$"))) ||
            (prefix.isNotEmpty() && prefix != "22") ||
            _isLoading.value || _scanProgress.value != null) return

        viewModelScope.launch {
            _isLoading.value = true
            repository.pausePolling()
            try {
                val response = if (header.isBlank() && prefix.isBlank()) {
                    repository.queryUds(address, did)
                } else {
                    val command = "${prefix.ifBlank { "22" }}$did"
                    val raw = repository.queryRawUdsOverride(header.ifBlank { address }, command)
                    UdsResponse.parse(address, did, raw)
                }
                _responses.value = listOf(response) + _responses.value
            } finally {
                repository.resumePolling()
                _isLoading.value = false
            }
        }
    }
}
