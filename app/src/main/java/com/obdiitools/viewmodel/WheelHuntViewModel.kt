package com.obdiitools.viewmodel

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obdiitools.bluetooth.CanMonitorFilter
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.data.DiagnosticsBundleService
import com.obdiitools.data.GpsRepository
import com.obdiitools.obd.CanFrame
import com.obdiitools.obd.ConnectionState
import com.obdiitools.util.WheelSpeedHunt
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import javax.inject.Inject

/**
 * Guided wheel-speed hunt: parked presence test, then rolling capture with
 * GPS (and interleaved PID 0D) references, then a copyable verdict.
 * Read-only CAN listening via repository.canMonitorFlow (ATMA); the flow's
 * finally-block restores adapter state, and polling pause is always released.
 */
@HiltViewModel
class WheelHuntViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: OBDRepository,
    private val gpsRepository: GpsRepository,
    private val bundleService: DiagnosticsBundleService,
) : ViewModel() {

    enum class Phase { IDLE, PRESENCE_RUNNING, PRESENCE_DONE, ROLLING_RUNNING, DONE, ERROR }

    data class UiState(
        val phase: Phase = Phase.IDLE,
        val status: String = "Park, engine running, adapter connected. Then run the presence test.",
        val presence: WheelSpeedHunt.PresenceResult? = null,
        val rolling: WheelSpeedHunt.RollingResult? = null,
        val verdict: String = "",
        val liveGpsKph: Double? = null,
        val liveFrames: Int = 0,
        val shareIntent: Intent? = null,
        val buildingBundle: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()
    val connectionState: StateFlow<ConnectionState> = repository.connectionState

    private var job: Job? = null
    @Volatile private var latestGpsKph: Double? = null
    @Volatile private var latestGpsAtMs: Long = 0L

    init {
        viewModelScope.launch {
            gpsRepository.locations.collect { loc ->
                if (loc.hasSpeed()) {
                    latestGpsKph = loc.speed * 3.6
                    latestGpsAtMs = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    private fun freshGpsKph(): Double? =
        latestGpsKph?.takeIf { SystemClock.elapsedRealtime() - latestGpsAtMs < 5_000L }

    fun runPresenceTest() {
        if (job?.isActive == true) return
        _state.value = _state.value.copy(
            phase = Phase.PRESENCE_RUNNING,
            status = "Sniffing bus ${SNIFF_MS / 1000}s, then hardware-filtered wheel-frame capture… stay parked.",
            liveFrames = 0,
        )
        job = viewModelScope.launch(Dispatchers.IO) {
            val frames = mutableListOf<CanFrame>()
            var error: String? = null
            val started = SystemClock.elapsedRealtime()
            val restartsBefore = repository.canMonitorRestartCount.value
            var filterNote = "unfiltered"
            repository.pausePolling()
            try {
                // Brief unfiltered sniff for top-ID context. Full-bus ATMA
                // overwhelms clone adapters, so the bulk of the test runs
                // hardware-filtered to the wheel-frame pair only.
                withTimeoutOrNull(SNIFF_MS) {
                    repository.canMonitorFlow().collect { frame -> frames += frame }
                }
                val sniffIds = frames.map { it.id.uppercase() }.toSet()
                val pair = if ("284" !in sniffIds && "285" !in sniffIds &&
                    ("29A" in sniffIds || "29B" in sniffIds)
                ) listOf("29A", "29B") else listOf("284", "285")
                val filter = CanMonitorFilter.forHexIds(pair)
                filterNote = "sniff ${SNIFF_MS / 1000}s unfiltered + filtered ${pair.joinToString("/")} (${filter.describe()})"
                _state.value = _state.value.copy(
                    status = "Filtered capture ${pair.joinToString("/")}… stay parked.",
                    liveFrames = frames.size,
                )
                val remaining = PRESENCE_MS - (SystemClock.elapsedRealtime() - started)
                if (remaining > 0) {
                    withTimeoutOrNull(remaining) {
                        repository.canMonitorFlow(filter).collect { frame ->
                            frames += frame
                            if (frames.size % 50 == 0) {
                                _state.value = _state.value.copy(liveFrames = frames.size)
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                repository.resumePolling()
            }
            val duration = SystemClock.elapsedRealtime() - started
            val presence = WheelSpeedHunt.analyzePresence(frames, duration, error)
            savePresenceCapture(frames)
            _state.value = _state.value.copy(
                phase = Phase.PRESENCE_DONE,
                presence = presence,
                liveFrames = frames.size,
                status = when {
                    frames.isEmpty() ->
                        "No frames at all${error?.let { " ($it)" } ?: ""}. That is a monitor/adapter problem, " +
                            "not evidence about the car. Check connection, then share diagnostics."
                    presence.frontId != null || presence.rearId != null ->
                        "Candidate frames present (front=${presence.frontId}, rear=${presence.rearId}). " +
                            "Next: rolling capture with a passenger operating the phone."
                    else ->
                        "${frames.size} frames seen but no 284/285/29A/29B. Wheel speeds are not on the " +
                            "documented IDs on this bus; share diagnostics so the top IDs can be analyzed."
                },
                verdict = WheelSpeedHunt.verdictText(presence, _state.value.rolling) +
                    "\nPresence capture mode: $filterNote" +
                    "\nATMA restarts during presence test: " +
                    "${repository.canMonitorRestartCount.value - restartsBefore}",
            )
            persistVerdict()
        }
    }

    fun runRollingCapture() {
        if (job?.isActive == true) return
        val presence = _state.value.presence
        val frontId = presence?.frontId ?: "284"
        val rearId = presence?.rearId ?: "285"
        gpsRepository.startUpdates()
        _state.value = _state.value.copy(
            phase = Phase.ROLLING_RUNNING,
            status = "Capturing ${ROLLING_MS / 1000}s. Passenger operates the phone; driver just drives " +
                "steady speed (about 40-60 km/h) on a straight road.",
            liveFrames = 0,
        )
        job = viewModelScope.launch(Dispatchers.IO) {
            val samples = mutableListOf<WheelSpeedHunt.RollingSample>()
            val captureRows = StringBuilder("elapsed_ms,can_id,data_hex,gps_kph,pid0d_kph\n")
            var error: String? = null
            var lastFront: CanFrame? = null
            var lastRear: CanFrame? = null
            var lastPid0d: Double? = null
            var frameCount = 0
            val restartsBefore = repository.canMonitorRestartCount.value
            val rollingFilter = CanMonitorFilter.forHexIds(listOf(frontId, rearId))
            val started = SystemClock.elapsedRealtime()
            try {
                // ATMA monopolizes the adapter, so PID 0D is sampled between
                // short CAN bursts and attached to samples in the next burst.
                while (SystemClock.elapsedRealtime() - started < ROLLING_MS) {
                    repository.pausePolling()
                    try {
                        withTimeoutOrNull(BURST_MS) {
                            repository.canMonitorFlow(rollingFilter).collect { frame ->
                                frameCount++
                                val id = frame.id.uppercase()
                                if (id == frontId) lastFront = frame
                                if (id == rearId) lastRear = frame
                                if (id == frontId || id == rearId) {
                                    val elapsed = SystemClock.elapsedRealtime() - started
                                    val gps = freshGpsKph()
                                    captureRows.appendLine(
                                        "$elapsed,$id,${frame.dataHex.replace(" ", "")}," +
                                            "${gps ?: ""},${lastPid0d ?: ""}"
                                    )
                                    // Sample at most ~5/s per frame pair for fitting.
                                    if (samples.isEmpty() || elapsed - samples.last().elapsedMs >= 200L) {
                                        samples += WheelSpeedHunt.RollingSample(
                                            elapsedMs = elapsed,
                                            frontRightRaw = lastFront?.let { WheelSpeedHunt.rawWheel(it.data, 0) },
                                            frontLeftRaw = lastFront?.let { WheelSpeedHunt.rawWheel(it.data, 2) },
                                            rearRightRaw = lastRear?.let { WheelSpeedHunt.rawWheel(it.data, 0) },
                                            rearLeftRaw = lastRear?.let { WheelSpeedHunt.rawWheel(it.data, 2) },
                                            gpsKph = gps,
                                            pid0dKph = lastPid0d,
                                        )
                                    }
                                }
                                if (frameCount % 100 == 0) {
                                    _state.value = _state.value.copy(
                                        liveFrames = frameCount,
                                        liveGpsKph = freshGpsKph(),
                                    )
                                }
                            }
                        }
                    } finally {
                        repository.resumePolling()
                    }
                    // Interleaved PID 0D reference between bursts.
                    runCatching { repository.queryRaw("010D") }.getOrNull()?.let { raw ->
                        parsePid0d(raw)?.let { lastPid0d = it }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName}: ${e.message}"
            }
            val duration = SystemClock.elapsedRealtime() - started
            val rolling = WheelSpeedHunt.analyzeRolling(samples, duration, error)
            saveRollingCapture(captureRows.toString())
            _state.value = _state.value.copy(
                phase = Phase.DONE,
                rolling = rolling,
                liveFrames = frameCount,
                status = "Rolling capture done: ${samples.size} samples, $frameCount frames. " +
                    "Copy the verdict or share diagnostics (bundle includes this capture).",
                verdict = WheelSpeedHunt.verdictText(_state.value.presence, rolling) +
                    "\nRolling capture filter: ${rollingFilter.describe()} ($frontId/$rearId)" +
                    "\nATMA restarts during rolling capture: " +
                    "${repository.canMonitorRestartCount.value - restartsBefore}",
            )
            persistVerdict()
        }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _state.value = _state.value.copy(
            phase = Phase.IDLE,
            status = "Cancelled. Adapter state restored; run a step again when ready.",
        )
    }

    fun shareDiagnostics() {
        if (_state.value.buildingBundle) return
        _state.value = _state.value.copy(buildingBundle = true)
        viewModelScope.launch(Dispatchers.IO) {
            val intent = runCatching { bundleService.buildShareIntent() }.getOrNull()
            _state.value = _state.value.copy(
                buildingBundle = false,
                shareIntent = intent,
                status = if (intent != null) _state.value.status
                    else "Could not build diagnostics bundle; try again.",
            )
        }
    }

    fun consumeShareIntent() {
        _state.value = _state.value.copy(shareIntent = null)
    }

    private fun parsePid0d(raw: String): Double? {
        val tokens = raw.uppercase().split(Regex("[^0-9A-F]+")).filter { it.length == 2 }
        val idx = tokens.zipWithNext().indexOfFirst { (a, b) -> a == "41" && b == "0D" }
        if (idx < 0 || idx + 2 >= tokens.size) return null
        return tokens[idx + 2].toIntOrNull(16)?.toDouble()
    }

    private fun huntDir(): File =
        File(context.filesDir, DiagnosticsBundleService.WHEEL_HUNT_DIR).also { it.mkdirs() }

    private fun savePresenceCapture(frames: List<CanFrame>) {
        runCatching {
            val sb = StringBuilder("can_id,data_hex\n")
            frames.forEach { sb.appendLine("${it.id},${it.dataHex.replace(" ", "")}") }
            File(huntDir(), "presence_capture.csv").writeText(sb.toString())
        }
    }

    private fun saveRollingCapture(csv: String) {
        runCatching { File(huntDir(), "rolling_capture.csv").writeText(csv) }
    }

    private fun persistVerdict() {
        runCatching {
            File(huntDir(), "verdict.txt").writeText(_state.value.verdict)
        }
    }

    companion object {
        const val PRESENCE_MS = 15_000L
        const val SNIFF_MS = 3_000L
        const val ROLLING_MS = 45_000L
        const val BURST_MS = 4_000L
    }
}
