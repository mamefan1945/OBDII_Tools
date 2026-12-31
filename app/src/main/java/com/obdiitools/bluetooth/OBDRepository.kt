package com.obdiitools.bluetooth

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.obdiitools.data.AlertThresholds
import com.obdiitools.data.AlertType
import com.obdiitools.data.CustomPidDefinition
import com.obdiitools.data.CustomPidRepository
import com.obdiitools.data.EiaRepository
import com.obdiitools.data.FuelPriceMode
import com.obdiitools.data.PreferencesRepository
import com.obdiitools.data.SessionRepository
import com.obdiitools.data.TripSummary
import com.obdiitools.data.VinWmi
import com.obdiitools.obd.BluetoothDeviceInfo
import com.obdiitools.obd.CanFrame
import com.obdiitools.obd.ConnectionState
import com.obdiitools.obd.DTC
import com.obdiitools.obd.DTCDatabase
import com.obdiitools.obd.ELM327Protocol
import com.obdiitools.obd.FreezeFrame
import com.obdiitools.obd.OBDData
import com.obdiitools.obd.MazdaCx5DashboardData
import com.obdiitools.obd.MazdaCx5TransmissionData
import com.obdiitools.obd.ObdexDtcDatabase
import com.obdiitools.obd.ReadinessStatus
import com.obdiitools.obd.UdsResponse
import com.obdiitools.obd.parseReadinessStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OBDRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scanner: BluetoothDeviceScanner,
    private val sessionRepository: SessionRepository,
    private val customPidRepository: CustomPidRepository,
    private val preferencesRepository: PreferencesRepository,
    private val eiaRepository: EiaRepository,
) {
    private val SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    /**
     * Some ELM327 SPP firmwares expose the standard serial service without
     * supporting authenticated/secure RFCOMM. Try secure SPP first, then retry
     * with Android's insecure RFCOMM socket if secure negotiation fails.
     */
    @SuppressLint("MissingPermission")
    private fun connectClassicSocket(device: android.bluetooth.BluetoothDevice): BluetoothSocket {
        var secureFailure: Exception? = null
        try {
            val secureSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            try {
                secureSocket.connect()
                return secureSocket
            } catch (error: Exception) {
                secureFailure = error
                runCatching { secureSocket.close() }
            }
        } catch (error: Exception) {
            secureFailure = error
        }

        val insecureSocket = try {
            device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
        } catch (error: Exception) {
            throw java.io.IOException(
                "Classic Bluetooth secure SPP failed (${secureFailure?.javaClass?.simpleName}: ${secureFailure?.message}); " +
                    "insecure SPP socket could not be created (${error.javaClass.simpleName}: ${error.message})",
                error,
            )
        }
        try {
            insecureSocket.connect()
            return insecureSocket
        } catch (error: Exception) {
            runCatching { insecureSocket.close() }
            throw java.io.IOException(
                "Classic Bluetooth SPP connection failed. Secure attempt: " +
                    "${secureFailure?.javaClass?.simpleName}: ${secureFailure?.message}; " +
                    "insecure attempt: ${error.javaClass.simpleName}: ${error.message}",
                error,
            )
        }
    }

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _obdData = MutableStateFlow(OBDData())
    val obdData: StateFlow<OBDData> = _obdData.asStateFlow()

    private val _mazdaCx5DashboardData = MutableStateFlow<MazdaCx5DashboardData?>(null)
    val mazdaCx5DashboardData: StateFlow<MazdaCx5DashboardData?> = _mazdaCx5DashboardData.asStateFlow()

    private val _vehicleSpeed = MutableStateFlow<com.obdiitools.obd.VehicleSpeedReading?>(null)
    val vehicleSpeed: StateFlow<com.obdiitools.obd.VehicleSpeedReading?> = _vehicleSpeed.asStateFlow()
    @Volatile private var activeVehicleMake = ""
    @Volatile private var activeVehicleModel = ""
    @Volatile private var lastObdSpeedKph: Int? = null
    @Volatile private var lastObdSpeedCapturedAtMs: Long? = null
    private var lastReportedVehicleSpeedSource: com.obdiitools.obd.VehicleSpeedSource? = null

    private val _nissanCvt7Data = MutableStateFlow(com.obdiitools.obd.CVTData())
    val nissanCvt7Data: StateFlow<com.obdiitools.obd.CVTData> = _nissanCvt7Data.asStateFlow()
    private val _nissanCvt7Status = MutableStateFlow("Waiting for Nissan vehicle identification…")
    val nissanCvt7Status: StateFlow<String> = _nissanCvt7Status.asStateFlow()
    private val _nissanCvt7Diagnostics = MutableStateFlow("Waiting for first live poll…")
    val nissanCvt7Diagnostics: StateFlow<String> = _nissanCvt7Diagnostics.asStateFlow()
    private val _nissanCvt7EcuAddress = MutableStateFlow<String?>(null)
    val nissanCvt7EcuAddress: StateFlow<String?> = _nissanCvt7EcuAddress.asStateFlow()
    private val _nissanWheelSpeeds = MutableStateFlow<com.obdiitools.obd.NissanWheelSpeeds?>(null)
    /** Live Nissan ABS wheel speeds (284/285), null until first burst decodes. */
    val nissanWheelSpeeds: StateFlow<com.obdiitools.obd.NissanWheelSpeeds?> = _nissanWheelSpeeds.asStateFlow()
    private var nissanWheelSpeedJob: Job? = null
    @Volatile private var isNissanVehicle = false
    @Volatile private var cvtPollingSkippedEventSessionId: Long? = null
    private var nissanCvt7PollingJob: Job? = null
    private var lastNissanCvt7FailureEventAtMs = 0L
    private var lastNissanCvt7RoutingDiagnosticAtMs = 0L
    private var nissanCvt7FailureCount = 0
    private var nissanCvt7SuccessCount = 0
    private val nissanCvt7FailureReasons = linkedMapOf<String, Int>()

    @Volatile private var mazdaCx5PollingEnabled = false
    private var lastMazdaGearPollAtMs = 0L
    private var lastMazdaTemperaturePollAtMs = 0L
    private var lastMazdaGearFailureAtMs = 0L
    private var lastMazdaTemperatureFailureAtMs = 0L
    private var lastMazdaWheelSpeedPollAtMs = 0L
    private var nextMazdaWheelSpeedDidIndex = 0
    private var lastMazdaWheelSpeedFailureAtMs = mutableMapOf<String, Long>()
    private var mazdaWheelSpeedCapturedAtMs = mutableMapOf<String, Long>()
    // Keep repeated identical TCM failures from creating hundreds of duplicate session rows.
    private val lastMazdaDiagnosticEventAtMs = mutableMapOf<String, Long>()
    private var mazdaGearCapturedAtMs: Long? = null
    private var mazdaTemperatureCapturedAtMs: Long? = null

    fun updateMazdaCx5DashboardData(data: MazdaCx5TransmissionData?, capturedAtMs: Long) {
        mazdaGearCapturedAtMs = capturedAtMs.takeIf { data?.gear != null }
        mazdaTemperatureCapturedAtMs = capturedAtMs.takeIf { data?.transmissionTemperatureC != null }
        _mazdaCx5DashboardData.value = data?.let {
            MazdaCx5DashboardData(
                transmission = it,
                capturedAtMs = capturedAtMs,
                gearCapturedAtMs = capturedAtMs.takeIf { _ -> it.gear != null },
                temperatureCapturedAtMs = capturedAtMs.takeIf { _ -> it.transmissionTemperatureC != null },
            )
        }
    }

    fun setVehicleIdentity(vin: String?, make: String = "", model: String = "") {
        // Defense in depth: if identity arrives with a VIN but blank make
        // (online VIN decode failed), derive make from the VIN WMI so
        // vehicle-specific capture is not silently disabled by a network
        // hiccup. A decoded make always wins.
        val normalizedMake = make.trim().ifBlank { VinWmi.makeForVin(vin).orEmpty() }
        val normalizedModel = model.trim()
        val normalized = vin.orEmpty().uppercase().filter { it.isLetterOrDigit() }
        val key = if (normalized.length == 17 && normalized != "00000000000000000") {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
            "vin_" + digest.joinToString("") { "%02x".format(it) }
        } else null
        val vehicleChanged = activeVehicleProfileKey != key
        val identityChanged = vehicleChanged ||
            !activeVehicleMake.equals(normalizedMake, ignoreCase = true) ||
            !activeVehicleModel.equals(normalizedModel, ignoreCase = true)
        activeVehicleProfileKey = key
        activeVehicleMake = normalizedMake
        activeVehicleModel = normalizedModel
        if (identityChanged) {
            lastObdSpeedKph = null
            lastObdSpeedCapturedAtMs = null
            lastReportedVehicleSpeedSource = null
            _vehicleSpeed.value = null
        }
        _previouslyKnownPids.value = key?.let {
            capabilityProfilePreferences.getStringSet(it, emptySet())?.toSet()
        } ?: emptySet()

        val isMazdaCx5 = normalizedMake.equals("Mazda", ignoreCase = true) &&
            model.contains("CX-5", ignoreCase = true)
        if (mazdaCx5PollingEnabled != isMazdaCx5 || vehicleChanged) {
            mazdaCx5PollingEnabled = isMazdaCx5
            lastMazdaGearPollAtMs = 0L
            lastMazdaTemperaturePollAtMs = 0L
            lastMazdaGearFailureAtMs = 0L
            lastMazdaTemperatureFailureAtMs = 0L
            lastMazdaWheelSpeedPollAtMs = 0L
            nextMazdaWheelSpeedDidIndex = 0
            lastMazdaWheelSpeedFailureAtMs.clear()
            mazdaWheelSpeedCapturedAtMs.clear()
            lastMazdaDiagnosticEventAtMs.clear()
            mazdaGearCapturedAtMs = null
            mazdaTemperatureCapturedAtMs = null
            _mazdaCx5DashboardData.value = null
        }

        isNissanVehicle = normalizedMake.equals("Nissan", ignoreCase = true)
        if (isNissanVehicle && connection?.isConnected == true) {
            startNissanCvt7SessionPolling()
            startNissanWheelSpeedAcquisition()
        } else {
            stopNissanWheelSpeedAcquisition()
            stopNissanCvt7SessionPolling()
            // Never silent: a real VIN whose identity is not Nissan means CVT
            // capture is off for this session. Log once per recording session
            // (identity is re-applied on connect/decode, so throttle by session).
            val sessionId = activeSessionId
            if (normalized.length == 17 && sessionId != null &&
                cvtPollingSkippedEventSessionId != sessionId
            ) {
                cvtPollingSkippedEventSessionId = sessionId
                val detail = "make=${normalizedMake.ifBlank { "<blank>" }}; vinWmi=${normalized.take(3)}; " +
                    "reason=vehicle identity is not Nissan; CVT capture disabled this session"
                scope.launch {
                    sessionRepository.recordDiagnosticEvent(
                        "NISSAN_CVT7_POLLING_SKIPPED", detail, expectedSessionId = sessionId,
                    )
                }
            }
        }
        refreshVehicleSpeedSelection()
    }

    private fun refreshVehicleSpeedSelection() {
        val dashboard = _mazdaCx5DashboardData.value
        val transmission = dashboard?.transmission
        val wheelSamples = listOfNotNull(
            transmission?.frontLeftWheelSpeedKph?.let { speed ->
                dashboard?.frontLeftWheelSpeedCapturedAtMs?.let { com.obdiitools.obd.WheelSpeedObservation(speed, it) }
            },
            transmission?.frontRightWheelSpeedKph?.let { speed ->
                dashboard?.frontRightWheelSpeedCapturedAtMs?.let { com.obdiitools.obd.WheelSpeedObservation(speed, it) }
            },
            transmission?.rearLeftWheelSpeedKph?.let { speed ->
                dashboard?.rearLeftWheelSpeedCapturedAtMs?.let { com.obdiitools.obd.WheelSpeedObservation(speed, it) }
            },
            transmission?.rearRightWheelSpeedKph?.let { speed ->
                dashboard?.rearRightWheelSpeedCapturedAtMs?.let { com.obdiitools.obd.WheelSpeedObservation(speed, it) }
            },
        )
        val reading = com.obdiitools.obd.VehicleSpeedResolver.resolve(
            make = activeVehicleMake,
            model = activeVehicleModel,
            obdSpeedKph = lastObdSpeedKph,
            obdCapturedAtMs = lastObdSpeedCapturedAtMs,
            wheelSpeeds = wheelSamples,
            nowMs = System.currentTimeMillis(),
        )
        _vehicleSpeed.value = reading
        if (reading != null && reading.source != lastReportedVehicleSpeedSource) {
            lastReportedVehicleSpeedSource = reading.source
            val detail = buildString {
                append("source=").append(reading.source.name)
                append("; speed_kph=").append(reading.speedKph)
                append("; captured_at_ms=").append(reading.capturedAtMs)
                if (reading.contributingWheelCount > 0) {
                    append("; wheel_count=").append(reading.contributingWheelCount)
                    append("; wheel_spread_kph=").append(reading.wheelSpreadKph)
                }
            }
            val expectedSessionId = activeSessionId
            scope.launch {
                sessionRepository.recordDiagnosticEvent(
                    "VEHICLE_SPEED_SOURCE", detail, expectedSessionId = expectedSessionId
                )
            }
        }
    }

    private val _livePidValues = MutableStateFlow<Map<String, Float>>(emptyMap())
    val livePidValues: StateFlow<Map<String, Float>> = _livePidValues.asStateFlow()

    private val _dtcList = MutableStateFlow<List<DTC>>(emptyList())
    val dtcList: StateFlow<List<DTC>> = _dtcList.asStateFlow()

    private val _lowVoltageWarning = MutableStateFlow(false)
    val lowVoltageWarning: StateFlow<Boolean> = _lowVoltageWarning.asStateFlow()

    private val _supportedPids = MutableStateFlow<Set<String>>(emptySet())
    val supportedPids: StateFlow<Set<String>> = _supportedPids.asStateFlow()

    private val capabilityTracker = com.obdiitools.obd.VehicleCapabilityTracker()
    val vehicleCapabilities = capabilityTracker.capabilities
    private val _confirmedPids = MutableStateFlow<Set<String>>(emptySet())
    val confirmedPids: StateFlow<Set<String>> = _confirmedPids.asStateFlow()

    private val capabilityProfilePreferences =
        context.getSharedPreferences("vehicle_capability_profiles", Context.MODE_PRIVATE)
    @Volatile private var activeVehicleProfileKey: String? = null
    private val _previouslyKnownPids = MutableStateFlow<Set<String>>(emptySet())
    val previouslyKnownPids: StateFlow<Set<String>> = _previouslyKnownPids.asStateFlow()

    private fun persistCapabilityProfile() {
        val key = activeVehicleProfileKey ?: return
        val confirmed = _confirmedPids.value
        // Do not replace a useful prior profile with an empty set while a
        // newly connected vehicle is still being sampled.
        if (confirmed.isEmpty()) return
        capabilityProfilePreferences.edit()
            .putStringSet(key, confirmed.toSet())
            .apply()
    }

    private val _readinessStatus = MutableStateFlow<ReadinessStatus?>(null)
    val readinessStatus: StateFlow<ReadinessStatus?> = _readinessStatus.asStateFlow()

    private val _freezeFrames = MutableStateFlow<List<FreezeFrame>>(emptyList())
    val freezeFrames: StateFlow<List<FreezeFrame>> = _freezeFrames.asStateFlow()

    private val _activeAlerts = MutableStateFlow<Set<AlertType>>(emptySet())
    val activeAlerts: StateFlow<Set<AlertType>> = _activeAlerts.asStateFlow()

    private val _customPidValues = MutableStateFlow<Map<String, Float?>>(emptyMap())
    val customPidValues: StateFlow<Map<String, Float?>> = _customPidValues.asStateFlow()

    private val _lastTripSummary = MutableStateFlow<TripSummary?>(null)
    val lastTripSummary: StateFlow<TripSummary?> = _lastTripSummary.asStateFlow()

    fun clearTripSummary() { _lastTripSummary.value = null }

    @Volatile private var connection: OBDConnection? = null
    @Volatile private var activeDeviceAddress: String? = null
    @Volatile private var activeDeviceIsBle: Boolean? = null
    @Volatile private var activeSessionId: Long? = null
    @Volatile private var disconnectFinalizationJob: Job? = null
    private val pendingFuelProbeDiagnostics = mutableListOf<String>()
    private val lastFuelPidPollDiagnosticAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastFuelPidAdapterRecoveryAtMs = 0L
    private var pollingJob: Job? = null
    private val adaptivePidScheduler = com.obdiitools.obd.AdaptivePidPollingScheduler(maxRequestsPerPass = 4)
    private val lastAdaptivePollAtMs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val connectMutex = Mutex()
    private val notifId = AtomicInteger(2000)

    private val pollingPauseCount = AtomicInteger(0)
    // Derive pause state from the atomic count. Maintaining a separate volatile
    // Boolean allows concurrent pause/resume calls to leave it true even when
    // the count has returned to zero, silently disabling live OBD polling.
    private val pollingPaused: Boolean
        get() = pollingPauseCount.get() > 0
    @Volatile private var pollCycleCount = 0
    private var slowPidCursor = 0
    private var lastAmbientTempDiagnosticAtMs = 0L
    @Volatile private var multiPidCapable: Boolean? = null
    @Volatile private var cachedThresholds = AlertThresholds()

    init {
        scope.launch {
            preferencesRepository.userPreferences.collect { prefs ->
                cachedThresholds = prefs.alertThresholds
            }
        }
    }

    /** Reference-counted pause ownership prevents overlapping screens from resuming one another. */
    fun pausePolling() {
        pollingPauseCount.incrementAndGet()
    }

    fun resumePolling() {
        pollingPauseCount.updateAndGet { count -> (count - 1).coerceAtLeast(0) }
    }

    suspend fun queryRaw(command: String): String =
        try { connection?.query(command) ?: "" } catch (_: java.io.IOException) { "" }

    suspend fun queryRawLines(
        command: String,
        timeoutMs: Long = 1000,
        allowLongMessages: Boolean = false,
        throwOnIoError: Boolean = false,
    ): List<String> {
        val conn = connection ?: return emptyList()
        return try {
            if (!allowLongMessages) {
                conn.queryLines(command, timeoutMs)
            } else {
                conn.withTransaction {
                    try {
                        query("ATAL", 300)
                        queryLines(command, timeoutMs)
                    } finally {
                        withContext(NonCancellable) { runCatching { query("ATNL", 300) } }
                    }
                }
            }
        } catch (error: java.io.IOException) {
            if (throwOnIoError) throw error
            emptyList()
        }
    }

    /**
     * Recover the adapter's functional OBD configuration after a failed VIN read.
     * This is read-only: it clears receive filtering/manual flow control, restores
     * the functional request header and automatic protocol selection, then verifies
     * that the engine ECU responds to the standard support query.
     */
    suspend fun recoverAdapterStateForVin(): Boolean {
        val conn = connection ?: return false
        return conn.withTransaction {
            // The shared restore routine validates each AT response and confirms
            // a positive 4100 response. Do not retry VIN reads after partial restore.
            restoreFunctionalObdAdapterState()
        }
    }

    suspend fun queryRawUds(ecuAddress: String, did: String): String =
        connection?.queryUds(ecuAddress, did) ?: ""

    /**
     * Runs Car Scanner's Nissan ECU identification sequence using physical
     * 11-bit addressing and response filtering. 10C0 opens Nissan's diagnostic
     * session; 1081 is sent in finally to return the ECU to its default session.
     * No coding, security access, actuator, reset, or clear commands are used.
     */
    suspend fun probeNissanEcuIdentification(
        requestAddress: String,
        responseAddress: String,
    ): List<Pair<String, String>> {
        val conn = connection ?: return emptyList()
        val request = requestAddress.uppercase()
        val response = responseAddress.uppercase()
        if (!request.matches(Regex("^[0-9A-F]{3}$")) ||
            !response.matches(Regex("^[0-9A-F]{3}$"))) return emptyList()

        val commands = listOf("10C0", "2183", "22F150", "22F18A", "22F18B")
        return conn.withTransaction {
            val tx = this
            val results = mutableListOf<Pair<String, String>>()
            var sessionAttempted = false
            try {
                tx.query("ATSH $request", 400)
                tx.query("ATFCSH $request", 300)
                tx.query("ATFCSD300010", 300)
                tx.query("ATFCSM1", 300)
                tx.query("ATAL", 300)
                tx.query("ATCRA $response", 300)
                for (command in commands) {
                    if (command == "10C0") sessionAttempted = true
                    val raw = tx.queryLines(command, 1800)
                        .joinToString(" | ")
                        .ifBlank { "NO DATA / no adapter response" }
                    results += command to raw
                }
            } finally {
                // Close any opened Nissan diagnostic session even when the scan
                // is cancelled, then restore the functional OBD adapter state.
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) {
                        val closeRaw = runCatching {
                            tx.queryLines("1081", 1200).joinToString(" | ")
                                .ifBlank { "NO DATA / no adapter response" }
                        }.getOrDefault("ERROR: failed to send session-close command")
                        results += "1081" to closeRaw
                    }
                    runCatching { tx.restoreFunctionalObdAdapterState(responseAddress = "7E8") }
                }
            }
            results
        }
    }

    /**
     * Probes Car Scanner's Nissan engine-ECU speed candidates at 7E0 -> 7E8.
     * Car Scanner defines 221102 = byte A * 2 and 2212A1 = unsigned AB / 10.
     * These read-only candidates do not require a session change.
     */
    suspend fun probeNissanEngineSpeedDids(): List<Pair<String, String>> {
        val conn = connection ?: return emptyList()
        return conn.withTransaction {
            val tx = this
            val results = mutableListOf<Pair<String, String>>()
            try {
                tx.query("ATSH 7E0", 400)
                tx.query("ATFCSH 7E0", 300)
                tx.query("ATFCSD300010", 300)
                tx.query("ATFCSM1", 300)
                tx.query("ATAL", 300)
                tx.query("ATCRA 7E8", 300)
                for (command in listOf("221102", "2212A1")) {
                    val raw = tx.queryLines(command, 1800).joinToString("\n")
                        .ifBlank { "NO DATA / no adapter response" }
                    results += command to raw
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { tx.restoreFunctionalObdAdapterState(responseAddress = "7E8") }
                }
            }
            results
        }
    }

    /**
     * Probes Car Scanner's 2019+ Versa N18 CVT speed DIDs on the Sentra's
     * identified CVT7 TCM address. These are read-only Mode 22 requests; the
     * profile uses 10C0 to enter its diagnostic session and 1081 to close it.
     * Raw responses are retained because the Versa profile is not confirmed
     * for the 2016 Sentra and must not replace the current live-speed decoder.
     */
    suspend fun probeNissanCvtSpeedDids(): List<Pair<String, String>> {
        val conn = connection ?: return emptyList()
        val request = "7E1"
        val response = "7E9"
        val commands = listOf("10C0", "221101", "221102", "221103")
        return conn.withTransaction {
            val tx = this
            val results = mutableListOf<Pair<String, String>>()
            var sessionAttempted = false
            try {
                tx.query("ATSH $request", 400)
                tx.query("ATFCSH $request", 300)
                tx.query("ATFCSD300010", 300)
                tx.query("ATFCSM1", 300)
                tx.query("ATAL", 300)
                tx.query("ATCRA $response", 300)
                for (command in commands) {
                    if (command == "10C0") sessionAttempted = true
                    val raw = tx.queryLines(command, 1800)
                        .joinToString("\n")
                        .ifBlank { "NO DATA / no adapter response" }
                    results += command to raw
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) {
                        val closeRaw = runCatching {
                            tx.queryLines("1081", 1200).joinToString("\n")
                                .ifBlank { "NO DATA / no adapter response" }
                        }.getOrDefault("ERROR: failed to send session-close command")
                        results += "1081" to closeRaw
                    }
                    runCatching { tx.restoreFunctionalObdAdapterState(responseAddress = "7E8") }
                }
            }
            results
        }
    }

    /**
     * Sends an overridden UDS header and request as one serialized operation,
     * restoring the normal functional-request header even if the request fails.
     */
    suspend fun queryRawUdsOverride(header: String?, command: String): String {
        val conn = connection ?: return ""
        if (!command.matches(Regex("(?i)^[0-9A-F]{6,10}$")) ||
            (header != null && !header.matches(Regex("(?i)^(?:[0-9A-F]{3}|[0-9A-F]{8})$")))) return ""
        return conn.withTransaction {
            val tx = this
            try {
                tx.query("ATAL", 300)
                if (header != null) tx.query("ATSH $header", 400)
                val lines = tx.queryLines(command, 3000)
                // Keep the complete response. UdsResponse.parse handles ELM
                // frame-index prefixes and validates the assembled DID payload.
                lines.joinToString("\n")
            } finally {
                withContext(NonCancellable) { runCatching { tx.restoreFunctionalObdAdapterState() } }
            }
        }
    }

    /**
     * Read-only Nissan enhanced-diagnostic discovery.
     * Sweeps all 256 Mode 21 local identifiers inside Nissan's read-only C0
     * diagnostic session (entered internally, closed on exit); no coding,
     * adaptations, or actuator state is changed. Every request is retained as a
     * positive response, negative response (with NRC), or no-response result.
     * Raw adapter text is preserved; no payload is interpreted as a sensor value.
     */
    suspend fun probeNissanLocalIdentifiers(
        ecuAddress: String,
        onResult: suspend (row: String) -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit,
    ): List<String> {
        val conn = connection ?: return emptyList()
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$"))) return emptyList()
        return conn.withTransaction {
            val tx = this
            val hits = mutableListOf<String>()
            var diagnosticSessionEntered = false
            try {
                val requestAddress = ecuAddress.uppercase()
                val responseAddress = com.obdiitools.obd.NissanCvt7Protocol
                    .chassisResponseAddressForRequest(requestAddress)
                    ?: throw IllegalArgumentException("Unsupported Nissan ECU request address: 0x$requestAddress")
                // The adapter may still be filtering the engine ECU response ID
                // (7E8) after normal polling. Select the paired chassis response
                // ID before transmitting, or valid ABS replies (740 -> 760) vanish.
                tx.query("ATCRA $responseAddress", 400)
                tx.query("ATSH $requestAddress", 400)
                // The ABS identification probe already confirmed Nissan's C0
                // diagnostic session on this ECU. Mode 21 live-data reads can be
                // session-gated, so enter it before sweeping and restore default
                // session on exit. This does not alter coding or actuator state.
                val sessionReply = tx.queryLines("10C0", 1500)
                val sessionReplyRaw = sessionReply.joinToString(" | ")
                    .ifBlank { "NO DATA / no adapter response" }
                diagnosticSessionEntered = sessionReply.any { line ->
                    line.replace(Regex("[^0-9A-Fa-f]"), "").uppercase().contains("50C0")
                }
                sessionRepository.recordDiagnosticPayload(
                    "NISSAN_ABS_SESSION_ENTRY",
                    "request_ecu=0x$requestAddress; response_ecu=0x$responseAddress; " +
                        "command=10C0; entered=$diagnosticSessionEntered; captured_at_ms=" +
                        System.currentTimeMillis(),
                    sessionReplyRaw,
                )
                // Fail closed. A sweep outside the confirmed diagnostic session
                // produces hundreds of NRC 12 responses and adds needless bus load.
                if (!diagnosticSessionEntered) return@withTransaction emptyList()
                for (identifier in 0x00..0xFF) {
                    val id = "%02X".format(identifier)
                    val lines = tx.queryLines("21$id", 350)
                    // ELM adapters may prefix a response with a frame index (for
                    // example "0:") or SEARCHING text. Search the complete raw
                    // adapter output rather than requiring the response at column 0.
                    val raw = lines.joinToString(" | ").ifBlank { "NO DATA / no adapter response" }
                    val compact = raw.replace(" ", "").uppercase()
                    val positive = compact.contains("61$id")
                    val negativeMatch = Regex("7F21([0-9A-F]{2})").find(compact)
                    val result = when {
                        positive -> "POSITIVE"
                        negativeMatch != null -> "NRC ${negativeMatch.groupValues[1]}"
                        else -> "NO RESPONSE"
                    }
                    val row = "21$id | $result | $raw"
                    hits.add(row)
                    // Persist each identifier immediately. A long sweep can be
                    // interrupted by a vehicle disconnect or app lifecycle event;
                    // waiting until all 256 requests finish would lose every result.
                    onResult(row)
                    onProgress(identifier + 1, 256)
                    // Pace read-only chassis requests for clone ELM adapters.
                    delay(80)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (diagnosticSessionEntered) {
                        runCatching { tx.queryLines("1081", 1200) }
                    }
                    runCatching { tx.restoreFunctionalObdAdapterState() }
                }
            }
            hits
        }
    }

    /**
     * Runs [block] against one Nissan ECU with the adapter routed to that
     * ECU's paired response ID and Nissan's read-only C0 diagnostic session
     * entered, mirroring probeNissanLocalIdentifiers/probeNissanEcuIdentification.
     *
     * This setup is not optional: normal polling leaves ATCRA filtering the
     * engine ECU response (7E8), so chassis replies (e.g. ABS 740 -> 760)
     * vanish as NODATA, and Mode 21 live-data reads can be session-gated.
     * Session entry/close is internal plumbing for read-only requests; no
     * coding, reset, security-access, actuator, or clear commands are exposed.
     *
     * [block] receives whether 10C0 was accepted (50C0 seen) and its raw
     * reply, so callers can surface a session failure instead of silent
     * NODATA. 1081 and the functional adapter restore always run in finally.
     * If the ECU has no known paired response address, [onUnsupported] is
     * returned without touching the adapter.
     */
    private suspend fun <T> runNissanMode21Session(
        ecuAddress: String,
        onUnsupported: () -> T,
        block: suspend OBDConnection.(sessionEntered: Boolean, sessionRaw: String) -> T,
    ): T {
        val conn = connection ?: return onUnsupported()
        val requestAddress = ecuAddress.uppercase()
        val responseAddress = com.obdiitools.obd.NissanCvt7Protocol
            .chassisResponseAddressForRequest(requestAddress)
            ?: return onUnsupported()
        return conn.withTransaction {
            val tx = this
            var sessionAttempted = false
            try {
                // Select the paired response ID before transmitting, or valid
                // replies are filtered out by the adapter (740 -> 760).
                tx.query("ATCRA $responseAddress", 400)
                tx.query("ATSH $requestAddress", 400)
                // Manual ISO-TP flow control, as in the identification probe,
                // so multi-frame live-data blocks are not truncated.
                tx.query("ATFCSH $requestAddress", 300)
                tx.query("ATFCSD300010", 300)
                tx.query("ATFCSM1", 300)
                tx.query("ATAL", 300)
                sessionAttempted = true
                val sessionReply = tx.queryLines("10C0", 1500)
                val sessionRaw = sessionReply.joinToString(" | ")
                    .ifBlank { "NO DATA / no adapter response" }
                val sessionEntered = sessionReply.any { line ->
                    line.replace(Regex("[^0-9A-Fa-f]"), "").uppercase().contains("50C0")
                }
                tx.block(sessionEntered, sessionRaw)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) {
                        runCatching { tx.queryLines("1081", 1200) }
                    }
                    runCatching { tx.restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    private fun unsupportedNissanMode21Ecu(ecuAddress: String): String =
        "ERROR: no known paired response address for ECU 0x${ecuAddress.uppercase()}; " +
            "Mode 21 reads support the documented Nissan chassis ECUs " +
            "(740, 745, 73F, 723, 70E, 7B0) and physical addresses 700-77F / 7E0-7E7 " +
            "(response = request + 8). Nothing was sent."

    /**
     * Reads one Nissan Mode 21 local identifier from a selected physical ECU.
     * The request is restricted to service 0x21 plus a single-byte identifier;
     * the C0 diagnostic session is entered/closed internally (read-only) and
     * no coding, reset, security, or actuator commands are exposed.
     * The complete adapter response is returned without interpreting its data.
     * If session entry fails the read is still attempted once (some ECUs
     * answer Mode 21 in the default session) and the failure is prefixed.
     */
    suspend fun readNissanLocalIdentifier(ecuAddress: String, identifier: String): String {
        if (connection == null) return ""
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$")) ||
            !identifier.matches(Regex("(?i)^[0-9A-F]{2}$"))) return ""
        val id = identifier.uppercase()
        return runNissanMode21Session(
            ecuAddress,
            onUnsupported = { unsupportedNissanMode21Ecu(ecuAddress) },
        ) { sessionEntered, sessionRaw ->
            val raw = queryLines("21$id", 1800).joinToString(" | ")
                .ifBlank { "NO DATA / no adapter response" }
            if (sessionEntered) raw
            else "SESSION_ENTRY_FAILED (10C0 -> $sessionRaw); read attempted anyway: $raw"
        }
    }

    /**
     * Batch-probes a list of Nissan Mode 21 identifiers on one ECU inside a
     * single diagnostic session (setup/session entered once, closed once),
     * returning identifier to raw response pairs. The first pair is
     * "10C0" to the raw session-entry reply so callers can tell a
     * session/routing failure apart from per-identifier NODATA. If session
     * entry fails the identifiers are still probed once each.
     */
    suspend fun probeNissanLocalIdentifierList(
        ecuAddress: String,
        identifiers: List<String>,
    ): List<Pair<String, String>> {
        if (connection == null) return emptyList()
        val ids = identifiers.map { it.uppercase() }
            .filter { it.matches(Regex("^[0-9A-F]{2}$")) }
            .distinct()
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$")) || ids.isEmpty()) return emptyList()
        return runNissanMode21Session(
            ecuAddress,
            onUnsupported = {
                listOf("10C0" to unsupportedNissanMode21Ecu(ecuAddress)) +
                    ids.map { it to "NOT SENT (unsupported ECU)" }
            },
        ) { _, sessionRaw ->
            val results = mutableListOf("10C0" to sessionRaw)
            for (id in ids) {
                val raw = queryLines("21$id", 700).joinToString(" | ")
                    .ifBlank { "NO DATA / no adapter response" }
                results += id to raw
                // Pace read-only chassis requests for clone ELM adapters.
                delay(50)
            }
            results
        }
    }

    /**
     * Repeatedly samples previously discovered Nissan Mode 21 identifiers
     * inside one diagnostic session. Output is CSV:
     * elapsed_ms,identifier,raw_response, preceded by a SESSION row carrying
     * the raw 10C0 reply. If session entry fails, sampling is not attempted
     * and the SESSION row says so instead of emitting silent NO DATA samples.
     * Read-only.
     */
    suspend fun rollingScanNissanLocalIdentifiers(
        ecuAddress: String,
        identifiers: List<String>,
        durationMs: Long = 60_000L,
        onSample: (count: Int) -> Unit = {},
    ): List<String> {
        if (connection == null) return emptyList()
        val address = ecuAddress.uppercase()
        val ids = identifiers.map { it.uppercase() }
            .filter { it.matches(Regex("^[0-9A-F]{2}$")) }
            .distinct()
        if (!address.matches(Regex("^[0-9A-F]{3}$")) || ids.isEmpty()) return emptyList()

        fun csvRow(elapsed: Long, identifier: String, raw: String): String {
            val escaped = raw.replace("\"", "\"\"")
            return "$elapsed,$identifier,\"$escaped\""
        }

        return runNissanMode21Session(
            address,
            onUnsupported = {
                listOf(
                    "elapsed_ms,identifier,raw_response",
                    csvRow(0, "SESSION", unsupportedNissanMode21Ecu(address)),
                )
            },
        ) { sessionEntered, sessionRaw ->
            val rows = mutableListOf("elapsed_ms,identifier,raw_response")
            if (!sessionEntered) {
                rows.add(csvRow(0, "SESSION",
                    "SESSION_ENTRY_FAILED (10C0 -> $sessionRaw); capture not attempted"))
                return@runNissanMode21Session rows
            }
            rows.add(csvRow(0, "SESSION", "10C0 -> $sessionRaw"))
            val startedAt = SystemClock.elapsedRealtime()
            var index = 0
            while (SystemClock.elapsedRealtime() - startedAt < durationMs) {
                val identifier = ids[index % ids.size]
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val raw = queryLines("21$identifier", 700)
                    .joinToString(" | ")
                    .ifBlank { "NO DATA" }
                rows.add(csvRow(elapsed, identifier, raw))
                onSample(rows.size - 2)
                // Prevent fast NO DATA responses from hammering a clone adapter.
                delay(100)
                index++
            }
            rows
        }
    }
    /**
     * Identifies the transmission with Nissan enhanced diagnostic reads before
     * attempting live-data decoding. Only read/session-selection requests are
     * used; erase, reset, programming, security-access and actuator operations
     * are deliberately excluded.
     */
    suspend fun discoverNissanCvt7(
        onProgress: (String) -> Unit = {},
    ): com.obdiitools.obd.NissanCvt7DiscoveryResult? {
        val conn = connection ?: return null
        return conn.withTransaction {
            var activeSessionAddress: String? = null
            suspend fun closeActiveSession() {
                if (activeSessionAddress != null) {
                    runCatching { queryLines("1081", 1200) }
                    activeSessionAddress = null
                }
            }
            try {
                // Do not issue ATZ here: it can reset the Bluetooth radio on
                // BLE ELM327 adapters. The connection initialization already
                // configured the adapter; reassert only safe runtime settings.
                query("ATE0", 300)
                query("ATAL", 300)
                query("ATH0", 300)
                query("ATS0", 300)
                query("ATST32", 300)
                query("ATSW00", 300)
                query("ATSP6", 600)
                query("ATCAF1", 300)

                val trace = mutableListOf<String>()
                for (address in NISSAN_CVT7_ECU_CANDIDATES) {
                    onProgress("Identifying transmission controller at $address…")
                    // Adapter restoration deliberately leaves ATCRA 7E8 active
                    // for engine polling. Discovery must select this candidate's
                    // paired response ID before probing it, or valid TCM replies
                    // (7E9 for request 7E1) are filtered out by the adapter.
                    val responseAddress = com.obdiitools.obd.NissanCvt7Protocol
                        .responseAddressForRequest(address) ?: continue
                    query("ATCRA $responseAddress", 300)
                    query("ATSH $address", 400)

                    // Read the standardized Nissan spare-part-number DID before
                    // entering the enhanced session. A matching 31036-4AT0C is
                    // strong CVT7 identity evidence; retain raw identity either way.
                    val identityReply = queryLines("22F187", 1800)
                    val identityConfirmed = com.obdiitools.obd.NissanCvt7Protocol
                        .isExpectedTcmIdentity(identityReply)
                    trace.add("$address 22F187: ${summarizeDiagnosticResponse(identityReply)}" +
                        if (identityConfirmed) " [31036-4AT0C confirmed]" else " [part number not confirmed]")
                    onProgress(trace.takeLast(3).joinToString("\n"))

                    activeSessionAddress = address
                    val session = queryLines("10C0", 1500)
                    trace.add("$address 10C0: ${summarizeDiagnosticResponse(session)}")
                    onProgress(trace.takeLast(3).joinToString("\n"))

                    val statusReply = queryLines("2103", 1800)
                    trace.add("$address 2103: ${summarizeDiagnosticResponse(statusReply)}")
                    onProgress(trace.takeLast(4).joinToString("\n"))

                    val liveReply = queryLines("2101", 8000)
                    trace.add("$address 2101: ${summarizeDiagnosticResponse(liveReply)}")
                    onProgress(trace.takeLast(5).joinToString("\n"))

                    // A complete, correctly framed 6101 payload is the
                    // strongest live-data proof. Do not make detection depend on
                    // optional 10C0/2103 replies: the reference client proceeds
                    // with 2101 after the session command reaches the ELM prompt.
                    val tcmResponded =
                        com.obdiitools.obd.NissanCvt7Protocol.hasPositiveResponse(liveReply, "6101") &&
                        com.obdiitools.obd.NissanCvt7Protocol.parseLiveData(liveReply) != null
                    if (tcmResponded) {
                        val sample = com.obdiitools.obd.NissanCvt7Protocol.parseLiveData(liveReply)
                        onProgress("Nissan CVT7 controller confirmed at $address; live response captured.")
                        closeActiveSession()
                        return@withTransaction com.obdiitools.obd.NissanCvt7DiscoveryResult(
                            ecuAddress = address,
                            liveData = sample,
                            identityRawResponse = identityReply.joinToString(" | "),
                            liveRawResponse = liveReply.joinToString(" | "),
                            partNumberConfirmed = identityConfirmed,
                        )
                    }

                    trace.add("$address: required positive TCM responses not received")
                    closeActiveSession()
                    onProgress(trace.takeLast(8).joinToString("\n"))
                }
                onProgress("TCM NOT CONFIRMED\n" + trace.takeLast(28).joinToString("\n"))
                null
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    closeActiveSession()
                    runCatching { restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    /**
     * Reset temporary physical addressing, receive filtering, and manual
     * flow-control state before returning the adapter to functional OBD polling.
     * Nissan probes configure ATCRA/ATFCSH/ATFCSD; restoring only ATSH leaves
     * adapter state that can suppress responses from the next ECU.
     */
    private suspend fun OBDConnection.restoreFunctionalObdAdapterState(
        responseAddress: String = "7E8",
    ): Boolean {
        // Do not silently assume that the ELM accepted these settings. A stale
        // receive filter or physical header can make every subsequent functional
        // request look like an ECU NODATA response while BLE remains healthy.
        // When a vehicle-specific response address is known, set it explicitly:
        // some BLE adapters reject bare ATCRA and leave the previous filter active.
        val receiveFilterCommand = ELM327Protocol.receiveAddressFilterCommand(responseAddress)
        val commands = listOf(
            "ATE0" to 300L,
            "ATL0" to 300L,
            receiveFilterCommand to 300L,
            "ATFCSM0" to 300L,
            "ATNL" to 300L,
            "ATSH 7DF" to 300L,
            "ATSP0" to 600L,
            "ATCAF1" to 300L,
            "ATH0" to 300L,
            "ATS0" to 300L,
            "ATST32" to 300L,
        )
        val failures = mutableListOf<String>()
        val optionalUnsupported = mutableListOf<String>()
        for ((command, timeoutMs) in commands) {
            // query() filters the ELM "OK" acknowledgement; inspect raw lines.
            val responseLines = try {
                queryLines(command, timeoutMs)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                listOf("ERROR: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            }
            if (responseLines.none { it.trim().equals("OK", ignoreCase = true) }) {
                val response = responseLines.joinToString(" | ").ifBlank { "<empty>" }
                // Some ELM-compatible BLE adapters reject bare ATCRA with '?'
                // even though their receive filter is already clear. Treat only
                // that explicit unsupported-command response as optional; an
                // empty response/timeout must still fail restoration.
                val explicitlyUnsupportedOptionalCommand =
                    command == "ATCRA" && responseLines.any { it.trim() == "?" }
                if (explicitlyUnsupportedOptionalCommand) {
                    optionalUnsupported += "$command=${response.take(80)}"
                } else {
                    failures += "$command=${response.take(80)}"
                }
            }
        }

        // ATSP0 is auto-detect; prove the functional engine ECU is reachable
        // before allowing the caller to retry a sensor PID.
        val probe = try {
            queryLines("0100", 5000)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
        val hasPositiveSupportResponse = probe.any { line ->
            line.filterNot(Char::isWhitespace).uppercase().contains("4100")
        }
        if (!hasPositiveSupportResponse) failures += "0100=${probe.joinToString(" | ").ifBlank { "<empty>" }.take(120)}"

        sessionRepository.recordDiagnosticEvent(
            "OBD_ADAPTER_STATE_RESTORE",
            "success=${failures.isEmpty()}; commands=${commands.size}; receive_filter=$receiveFilterCommand; optional_unsupported=${optionalUnsupported.joinToString("; ").ifBlank { "<none>" }}; failures=${failures.joinToString("; ").ifBlank { "<none>" }}; probe=${probe.joinToString(" | ").take(180)}"
        )
        return failures.isEmpty()
    }

    /**
     * Return from one CVT7 sample to functional OBD routing without repeating
     * the full adapter reset and 0100 verification on every sample. The CVT7
     * poll changes only the request header and receive filter; protocol,
     * formatting, timeout, and flow-control settings remain valid for Mode 01.
     * If either routing command is not acknowledged, fall back to the complete
     * verified restore before releasing the serialized adapter transaction.
     */
    private suspend fun OBDConnection.restoreFunctionalObdRouting(): Boolean {
        val commands = listOf("ATCRA 7E8", "ATSH 7DF")
        val failures = mutableListOf<String>()
        for (command in commands) {
            val lines = try {
                queryLines(command, 300)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                listOf("ERROR: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
            }
            if (lines.none { it.trim().equals("OK", ignoreCase = true) }) {
                failures += "$command=${lines.joinToString(" | ").ifBlank { "<empty>" }.take(100)}"
            }
        }

        if (failures.isNotEmpty()) {
            val restored = restoreFunctionalObdAdapterState(responseAddress = "7E8")
            sessionRepository.recordDiagnosticEvent(
                "NISSAN_CVT7_ROUTING_RESTORE_FAILED",
                "fast_restore_failures=${failures.joinToString("; ")}; full_restore=$restored"
            )
            return restored
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastNissanCvt7RoutingDiagnosticAtMs >= 60_000L) {
            lastNissanCvt7RoutingDiagnosticAtMs = now
            sessionRepository.recordDiagnosticEvent(
                "NISSAN_CVT7_ROUTING_RESTORE",
                "success=true; commands=2; receive_filter=ATCRA 7E8; request_header=ATSH 7DF; full_restore=false"
            )
        }
        return true
    }

    private fun summarizeDiagnosticResponse(lines: List<String>): String {
        val summary = lines
            .map { it.filterNot(Char::isWhitespace).uppercase() }
            .filter { it.isNotBlank() }
            .joinToString(" ")
        return summary.ifBlank { "empty response" }.take(512)
    }

    /**
     * Captures raw replies for the read identifiers present in the supplied
     * transmission profile. No values are interpreted and no write/control
     * services are sent. Indexed ELM response lines are retained verbatim.
     */
    suspend fun captureNissanCvt7RawData(
        ecuAddress: String,
        onProgress: (String) -> Unit = {},
    ): String {
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$"))) return "Invalid TCM address."
        val conn = connection ?: return "OBD adapter is disconnected."
        val requests = buildList {
            addAll(listOf("2100", "2101", "2102", "2110", "2120", "2170"))
            (0x80..0x90).forEach { add("21%02X".format(it)) }
            add("21E0")
            (0xF0..0xFF).forEach { add("21%02X".format(it)) }
            addAll(listOf("22F100", "22F1A0", "22F190"))
        }
        return conn.withTransaction {
            val tx = this
            val report = StringBuilder()
            var sessionAttempted = false
            try {
                // Do not reset the adapter while its Bluetooth link is active.
                // Some BLE ELM327 adapters reset their radio when ATZ is issued.
                tx.query("ATE0", 300)
                tx.query("ATAL", 300)
                tx.query("ATH0", 300)
                tx.query("ATS0", 300)
                tx.query("ATST32", 300)
                tx.query("ATSW00", 300)
                tx.query("ATSP6", 600)
                tx.query("ATCAF1", 300)
                tx.query("ATSH ${ecuAddress.uppercase()}", 400)
                sessionAttempted = true
                val session = tx.queryLines("10C0", 1500)
                report.append("NISSAN CVT7 RAW CAPTURE — ECU ${ecuAddress.uppercase()}\n")
                report.append("Session 10C0: ").append(session.joinToString(" | ")).append("\n")
                report.append("Requests are read-only profile identifiers; values are not decoded.\n\n")
                requests.forEachIndexed { index, request ->
                    val lines = if (request == "2110") {
                        // Capture this unusually large response as individual CAN frames.
                        // CAF0 keeps ISO-TP frames separate; automatic flow control remains enabled.
                        tx.query("ATCAF0", 300)
                        tx.query("ATH1", 300)
                        tx.query("ATS1", 300)
                        try {
                            tx.queryLines("02 21 10", 8000)
                        } finally {
                            tx.query("ATH0", 300)
                            tx.query("ATS0", 300)
                            tx.query("ATCAF1", 300)
                        }
                    } else {
                        tx.queryLines(request, 4000)
                    }
                    val raw = lines.joinToString(" ")
                    report.append(if (request == "2110") "2110 (raw CAN frames): " else "$request: ")
                    if (lines.isEmpty()) {
                        report.append("NO RESPONSE")
                    } else {
                        report.append(raw)
                        if (raw.contains("BUFFERFULL", ignoreCase = true)) {
                            report.append(" [INCOMPLETE: adapter reported BUFFERFULL; do not decode]")
                        }
                    }
                    report.append("\n")
                    onProgress("Capturing ${index + 1}/${requests.size}: $request")
                }
                report.append("\nCapture finished. BUFFERFULL responses, if any, are incomplete and excluded from decoding.")
                report.toString()
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) runCatching { tx.queryLines("1081", 1200) }
                    runCatching { tx.restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    /** Reads one sample from the already-discovered physical controller address. */
    suspend fun queryNissanCvt7LiveData(
        ecuAddress: String,
    ): com.obdiitools.obd.NissanCvt7PollResult {
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$"))) {
            return com.obdiitools.obd.NissanCvt7PollResult(null, "", "Invalid TCM address.")
        }
        val conn = connection ?: return com.obdiitools.obd.NissanCvt7PollResult(null, "", "Adapter disconnected.")
        return conn.withTransaction {
            var sessionResponse = emptyList<String>()
            var statusResponse = emptyList<String>()
            var response = emptyList<String>()
            var liveReadStarted = false
            var sessionAttempted = false
            try {
                query("ATE0", 300)
                query("ATAL", 300)
                query("ATH0", 300)
                query("ATS0", 300)

                // A prior diagnostic may have left a receive filter or custom
                // flow-control settings active. The explicit ATCRA 7E9 below
                // replaces any previous filter; bare ATCRA is rejected by this
                // adapter and therefore cannot be relied on to clear it.
                query("ATFCSM0", 300)
                // ATAL is required for the 83-byte multi-frame CVT7 2101 response.
                // Do not follow it with ATNL: that immediately disables long messages.
                query("ATST32", 300)
                query("ATSW00", 300)
                query("ATSP6", 600)
                query("ATCAF1", 300)
                query("ATSH ${ecuAddress.uppercase()}", 400)
                query("ATCRA 7E9", 300)

                // Follow the verified CVT7 request order: enter the enhanced
                // session, read the supported 2103 status identifier, then
                // request the complete multi-frame 2101 live-data block.
                // 17FF00 is intentionally omitted: prior Sentra captures showed
                // NRC 11, so it is not a required/accepted request on this TCM.
                sessionAttempted = true
                sessionResponse = queryLines("10C0", 1500)
                statusResponse = queryLines("2103", 1800)
                liveReadStarted = true
                response = queryLines("2101", 8000)
                val sample = com.obdiitools.obd.NissanCvt7Protocol.parseLiveData(response)
                val sessionStatus = if (com.obdiitools.obd.NissanCvt7Protocol.hasPositiveResponse(sessionResponse, "50C0")) {
                    "50C0 confirmed"
                } else {
                    "10C0 response did not include 50C0"
                }
                val statusSummary = statusResponse.joinToString(" | ").ifBlank { "(empty)" }.take(160)
                val status = if (sample != null) "2101 decoded OK ($sessionStatus; 2103: $statusSummary)." else
                    com.obdiitools.obd.NissanCvt7Protocol.diagnoseLiveData(response)
                com.obdiitools.obd.NissanCvt7PollResult(
                    sample = sample,
                    rawResponse = "10C0: ${sessionResponse.joinToString(" | ").take(220)}  ||  2103: ${statusSummary}  ||  2101: ${response.joinToString(" | ").take(600)}",
                    parseStatus = status,
                )
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (liveReadStarted && error is ElmIncompleteResponseException) {
                    response = error.partialLines
                }
                com.obdiitools.obd.NissanCvt7PollResult(
                    sample = null,
                    rawResponse = "10C0: ${sessionResponse.joinToString(" | ").take(180)} || 2103: ${statusResponse.joinToString(" | ").take(180)} || 2101: ${response.joinToString(" | ").take(500)}",
                    parseStatus = if (liveReadStarted && error is ElmIncompleteResponseException) {
                        "2101 incomplete: ${com.obdiitools.obd.NissanCvt7Protocol.diagnoseLiveData(response)}; ${error.message}"
                    } else {
                        "Request exception: ${error.javaClass.simpleName}: ${error.message ?: "no detail"}"
                    },
                )
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) runCatching { queryLines("1081", 1200) }
                    runCatching { restoreFunctionalObdRouting() }
                }
            }
        }
    }

    /**
     * Reads the Nissan CVT7 fluid-deterioration counter with the read-only 2103
     * request. It requires a confirmed C0 diagnostic session and restores the
     * standard adapter configuration before releasing the transaction.
     */
    suspend fun readNissanCvt7Deterioration(
        ecuAddress: String,
    ): com.obdiitools.obd.NissanCvt7DeteriorationResult? {
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$"))) return null
        val conn = connection ?: return null
        return conn.withTransaction {
            var sessionAttempted = false
            try {
                query("ATE0", 300)
                query("ATAL", 300)
                query("ATH0", 300)
                query("ATS0", 300)
                query("ATST32", 300)
                query("ATSW00", 300)
                query("ATSP6", 600)
                query("ATCAF1", 300)
                query("ATSH ${ecuAddress.uppercase()}", 400)
                sessionAttempted = true
                val session = queryLines("10C0", 1500)
                if (!com.obdiitools.obd.NissanCvt7Protocol.hasPositiveResponse(session, "50C0")) {
                    return@withTransaction null
                }
                val response = queryLines("2103", 2500)
                com.obdiitools.obd.NissanCvt7Protocol.parseCvtDeteriorationResponse(response)
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    if (sessionAttempted) runCatching { queryLines("1081", 1200) }
                    runCatching { restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    /** Reads Nissan CVT7 stored DTCs only after the TCM identity was confirmed. */
    suspend fun readNissanCvt7DTCs(ecuAddress: String): List<DTC>? {
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$"))) return null
        val conn = connection ?: return null
        return conn.withTransaction {
            try {
                query("ATE0", 300)
                query("ATH0", 300)
                query("ATS0", 300)
                query("ATAL", 300)
                query("ATCAF1", 300)
                query("ATSP6", 600)
                query("ATSH ${ecuAddress.uppercase()}", 400)
                query("ATST32", 300)
                val response = queryLines("19022F", 4000)
                val codes = com.obdiitools.obd.NissanCvt7Protocol.parseCvtDtcResponse(response)
                    ?: return@withTransaction null
                codes.map { code ->
                    DTC(
                        code = code,
                        description = DTCDatabase.getNissanCvt7Description(code),
                    )
                }
            } finally {
                // This routine changes protocol, addressing, and response formatting.
                // Restore the complete functional configuration before polling resumes.
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    // ── Per-ECU PID support discovery ────────────────────────────────────────
    // Sends availability PIDs (00, 20, 40 …) to the given ECU address and decodes
    // the 32-bit bitmasks to build the full set of supported PID codes.
    // Always restores ATSH 7DF on completion.
    /**
     * Read one advertised Mode 01 PID without requiring an existing decoder.
     * Used by Deep Scan to capture raw evidence for supported-but-unimplemented
     * parameters. The request header is always restored after the read.
     */
    suspend fun queryRawMode01Pid(ecuAddress: String, pid: String): String {
        val conn = connection ?: return ""
        val address = ecuAddress.uppercase()
        val command = pid.uppercase()
        if (!address.matches(Regex("^[0-9A-F]{3}$")) ||
            !command.matches(Regex("^01[0-9A-F]{2}$"))) return ""
        return conn.withTransaction {
            val tx = this
            try {
                tx.query("ATSH $address", 300)
                tx.queryLines(command, 1200).joinToString("\n")
            } finally {
                withContext(NonCancellable) {
                    runCatching { tx.restoreFunctionalObdAdapterState() }
                }
            }
        }
    }

    suspend fun queryModeSupport(ecuAddress: String, mode: String): Set<String> {
        val conn = connection ?: return emptySet()
        val normalizedMode = mode.uppercase()
        val modeVal = normalizedMode.toIntOrNull(16) ?: return emptySet()
        if (!ecuAddress.uppercase().matches(Regex("^[0-9A-F]{3}$")) ||
            !normalizedMode.matches(Regex("^[0-9A-F]{2}$")) || modeVal !in 1..0x0A) return emptySet()
        return withContext(Dispatchers.IO) {
            conn.withTransaction {
                val tx = this
                val supported = mutableSetOf<String>()
                try {
                    tx.query("ATSH ${ecuAddress.uppercase()}", 400)
                    delay(150)
                    for (group in listOf("00", "20", "40", "60", "80", "A0", "C0", "E0")) {
                        val parsed = ELM327Protocol.parseSupportedPidGroup(
                            mode = normalizedMode,
                            group = group,
                            rawLines = tx.queryLines("$normalizedMode$group", 1200),
                            leadingBytesBeforeBitmask = if (modeVal == 9) 1 else 0,
                        ) ?: break
                        supported += parsed.pids
                        if (!parsed.hasNextGroup) break
                    }
                } finally {
                    // This operation changes only the request header; restore it
                    // without resetting protocol selection or unrelated adapter state.
                    withContext(NonCancellable) {
                        runCatching { tx.query("ATSH 7DF", 300) }
                    }
                }
                supported
            }
        }
    }

    /**
     * Validate a Mode 01 PID by requiring two independently decoded responses.
     * This is read-only and is used by Deep Scan to distinguish advertised
     * support from a value this ECU actually returns.
     */
    suspend fun validateMode01Pid(ecuAddress: String, pid: String, diagnosticLabel: String? = null): Boolean {
        val conn = connection ?: return false
        val address = ecuAddress.uppercase()
        val command = pid.uppercase()
        if (!address.matches(Regex("^[0-9A-F]{3}$")) || !command.matches(Regex("^01[0-9A-F]{2}$"))) return false
        return conn.withTransaction {
            try {
                query("ATSH $address", 300)
                suspend fun readAttempt(attempt: Int): Any? {
                    val rawLines: List<String>
                    val raw: String
                    try {
                        rawLines = queryLines(command, 1200)
                        // Require the exact positive service/PID response. A leading
                        // NODATA or unrelated ECU response must not mask a later match.
                        raw = ELM327Protocol.findPositiveMode01Response(command, rawLines) ?: ""
                    } catch (e: Exception) {
                        if (diagnosticLabel != null) {
                            recordFuelProbeDiagnostic(
                                "$diagnosticLabel PID=$command command=$command timeout_ms=1200 attempt=$attempt raw_lines=<exception> selected=<none> parsed=null plausible=false error=${e.javaClass.simpleName}:${e.message.orEmpty().take(120)}"
                            )
                        }
                        throw e
                    }
                    val parsed = ELM327Protocol.parseResponse(command, raw)
                    val plausible = isPlausibleMode01Value(command, parsed)
                    if (diagnosticLabel != null) {
                        recordFuelProbeDiagnostic(
                            "$diagnosticLabel PID=$command command=$command timeout_ms=1200 attempt=$attempt " +
                                "raw_lines=${rawLines.joinToString(" | ")} selected=${raw.ifBlank { "<none>" }} " +
                                "parsed=${parsed?.toString() ?: "null"} plausible=$plausible"
                        )
                    }
                    return parsed.takeIf { plausible }
                }
                val first = readAttempt(1)
                delay(80)
                val second = readAttempt(2)
                if (address == "7DF") {
                    capabilityTracker.record(command, first)
                    capabilityTracker.record(command, second)
                    _confirmedPids.value = capabilityTracker.confirmedPids
                    persistCapabilityProfile()
                }
                first != null && second != null
            } finally {
                // Validation changes only the transmit header; restore that
                // header without forcing protocol renegotiation on every PID.
                withContext(NonCancellable) {
                    runCatching { query("ATSH 7DF", 300) }
                }
            }
        }
    }

    private fun fuelPidEventType(pid: String, phase: String): String = when (pid.uppercase()) {
        "0110" -> "MAF_PID_$phase"
        "012F" -> "FUEL_LEVEL_PID_$phase"
        else -> "MODE01_PID_$phase"
    }

    private suspend fun recordFuelProbeDiagnostic(detail: String) {
        val pid = Regex("""\bPID=([0-9A-Fa-f]{4})\b""").find(detail)?.groupValues?.get(1).orEmpty()
        val eventType = fuelPidEventType(pid, "PROBE")
        if (activeSessionId == null) pendingFuelProbeDiagnostics.add("$eventType $detail".take(512))
        else sessionRepository.recordDiagnosticEvent(eventType, detail)
    }

    val isConnected: Boolean
        get() = _connectionState.value is ConnectionState.Connected

    @SuppressLint("MissingPermission")
    suspend fun connect(deviceInfo: BluetoothDeviceInfo) {
        connectMutex.withLock {
            val state = _connectionState.value
            if (connection?.isConnected == true &&
                state is ConnectionState.Connected &&
                activeDeviceAddress == deviceInfo.address &&
                activeDeviceIsBle == deviceInfo.isBle
            ) return@withLock

            // Replace any previous adapter/session cleanly before opening another.
            if (connection != null || activeSessionId != null) disconnect()
            // Finish the previous session before creating a new one, so its final
            // disconnect event cannot be attached to (or lost behind) the next trip.
            disconnectFinalizationJob?.join()
            // Reset vehicle-specific state before opening a new adapter session.
            setVehicleIdentity(null)
            lastObdSpeedKph = null
            lastObdSpeedCapturedAtMs = null
            lastReportedVehicleSpeedSource = null
            lastFuelPidPollDiagnosticAtMs.clear()
            lastFuelPidAdapterRecoveryAtMs = 0L
            lastAmbientTempDiagnosticAtMs = 0L
            _vehicleSpeed.value = null
            _obdData.value = OBDData()
            _livePidValues.value = emptyMap()
            _nissanCvt7Data.value = com.obdiitools.obd.CVTData()
            _nissanCvt7EcuAddress.value = null
            _nissanCvt7Status.value = "Waiting for Nissan vehicle identification…"
            _nissanCvt7Diagnostics.value = "Waiting for first live poll…"
            isNissanVehicle = false
            mazdaCx5PollingEnabled = false
            _mazdaCx5DashboardData.value = null
            lastMazdaGearPollAtMs = 0L
            lastMazdaTemperaturePollAtMs = 0L
            lastMazdaGearFailureAtMs = 0L
            lastMazdaTemperatureFailureAtMs = 0L
            mazdaGearCapturedAtMs = null
            mazdaTemperatureCapturedAtMs = null
            _connectionState.value = ConnectionState.Connecting(deviceInfo.name, deviceInfo.address)
            withContext(Dispatchers.IO) {
                var candidateConnection: OBDConnection? = null
                var candidateSessionId: Long? = null
                try {
                    val device = scanner.getRemoteDevice(deviceInfo.address)
                        ?: throw Exception("Device not found")
                    scanner.adapter?.cancelDiscovery()

                    val conn: OBDConnection = SerializedOBDConnection(
                        if (deviceInfo.isBle) {
                            ELM327BleConnection(context, device) { detail ->
                                val expectedSessionId = activeSessionId
                                if (expectedSessionId != null) {
                                    scope.launch {
                                        sessionRepository.recordDiagnosticEvent(
                                            "BLE_GATT_LINK_STATE", detail,
                                            expectedSessionId = expectedSessionId,
                                        )
                                    }
                                }
                            }
                        } else {
                            ELM327Connection(connectClassicSocket(device))
                        }
                    )

                    candidateConnection = conn
                    val initialized = conn.initialize()
                    if (!initialized) {
                        conn.close()
                        val initDetail = conn.initializationFailureDescription
                        _connectionState.value = ConnectionState.Error(
                            "Classic Bluetooth connected to ${deviceInfo.name}, but ELM327 initialization failed" +
                                (initDetail?.let { ": $it" } ?: ". The adapter did not return a valid response.") +
                                " Check adapter power and retry."
                        )
                        return@withContext
                    }

                    capabilityTracker.reset()
                    _confirmedPids.value = emptySet()
                    val supported = conn.querySupportedPids().toMutableSet()

                    // Restore the previously working connection-time validation:
                    // some ECUs return usable MAF/fuel-level data despite omitting
                    // those PIDs from the support bitmap. Require two decoded,
                    // plausible direct reads before adding either PID to the
                    // vehicle's supported set. This is read-only Mode 01 polling.
                    connection = conn
                    pendingFuelProbeDiagnostics.clear()
                    for (fuelPid in listOf(ELM327Protocol.PID.MAF, ELM327Protocol.PID.FUEL_LEVEL)) {
                        val confirmed = try {
                            validateMode01Pid("7DF", fuelPid, diagnosticLabel = "CONNECT_PROBE")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            recordFuelProbeDiagnostic("CONNECT_PROBE PID=" + fuelPid + " validation_exception=" + error.message.orEmpty().take(160))
                            false
                        }
                        if (confirmed) supported.add(fuelPid)
                    }
                    _supportedPids.value = supported

                    // Refresh EIA gas price at the start of every session
                    val prefs = preferencesRepository.userPreferences.first()
                    if (prefs.fuelPriceMode == FuelPriceMode.EIA_AVERAGE && prefs.eiaApiKey.isNotBlank()) {
                        val price = eiaRepository.fetchRegularGasolinePriceUsdPerGallon(prefs.eiaApiKey)
                        if (price != null) preferencesRepository.setEiaFuelPrice(price, System.currentTimeMillis())
                    }

                    connection = conn
                    _lastTripSummary.value = null
                    val adapterIdentity = conn.withTransaction {
                        query("ATI", 1200).trim().take(256) to query("AT@1", 1200).trim().take(256)
                    }
                    val startedSessionId = sessionRepository.startSession(
                        deviceName = deviceInfo.name,
                        deviceAddress = deviceInfo.address,
                        transport = if (deviceInfo.isBle) "BLE" else "Bluetooth Classic",
                        adapterAti = adapterIdentity.first,
                        adapterDescription = adapterIdentity.second,
                        adapterManufacturerData = deviceInfo.manufacturerDataHex,
                        adapterServiceUUIDs = deviceInfo.serviceUUIDs.joinToString(","),
                        adapterRssi = deviceInfo.rssi,
                    )
                    candidateSessionId = startedSessionId
                    activeSessionId = startedSessionId
                    pendingFuelProbeDiagnostics.toList().forEach { stored ->
                        val eventType = stored.substringBefore(' ')
                            .takeIf { it.endsWith("_PID_PROBE") } ?: "MODE01_PID_PROBE"
                        val detail = stored.removePrefix("$eventType ").ifBlank { stored }
                        sessionRepository.recordDiagnosticEvent(eventType, detail)
                    }
                    pendingFuelProbeDiagnostics.clear()
                    // The VIN observer runs on Connected; publish only after the session exists.
                    activeDeviceAddress = deviceInfo.address
                    activeDeviceIsBle = deviceInfo.isBle
                    runCatching { preferencesRepository.setLastUsedAdapter(deviceInfo.name, deviceInfo.address, deviceInfo.isBle) }
                    _connectionState.value = ConnectionState.Connected(deviceInfo.name, deviceInfo.address)
                    startPolling()
                    if (isNissanVehicle) { startNissanCvt7SessionPolling(); startNissanWheelSpeedAcquisition() }
                    candidateConnection = null
                } catch (cancelled: CancellationException) {
                    pollingJob?.cancel()
                    pollingJob = null
                    stopNissanCvt7SessionPolling()
                    candidateConnection?.let { candidate ->
                        candidate.close()
                        if (connection === candidate) {
                        connection = null
                        activeDeviceAddress = null
                        activeDeviceIsBle = null
                    }
                    }
                    candidateSessionId?.let { sessionId ->
                        if (activeSessionId == sessionId) activeSessionId = null
                        withContext(NonCancellable) {
                            runCatching {
                                sessionRepository.recordDiagnosticEvent(
                                    "OBD_CONNECT_ABORTED", "Connection setup cancelled",
                                    expectedSessionId = sessionId,
                                )
                            }
                            runCatching { sessionRepository.endSession(sessionId) }
                        }
                    }
                    _connectionState.value = ConnectionState.Disconnected
                    throw cancelled
                } catch (e: Exception) {
                    pollingJob?.cancel()
                    pollingJob = null
                    stopNissanCvt7SessionPolling()
                    candidateConnection?.let { candidate ->
                        candidate.close()
                        if (connection === candidate) {
                        connection = null
                        activeDeviceAddress = null
                        activeDeviceIsBle = null
                    }
                    }
                    candidateSessionId?.let { sessionId ->
                        if (activeSessionId == sessionId) activeSessionId = null
                        withContext(NonCancellable) {
                            runCatching {
                                sessionRepository.recordDiagnosticEvent(
                                    "OBD_CONNECT_ABORTED",
                                    "Connection setup failed: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(160)}",
                                    expectedSessionId = sessionId,
                                )
                            }
                            runCatching { sessionRepository.endSession(sessionId) }
                        }
                    }
                    _connectionState.value = ConnectionState.Error(
                        friendlyBluetoothConnectionError(deviceInfo.name, e)
                    )
                }
            }
        }
    }

    private fun friendlyBluetoothConnectionError(deviceName: String, error: Exception): String {
        val detail = error.message.orEmpty()
        val normalized = detail.lowercase()
        val device = deviceName.ifBlank { "the selected adapter" }

        return when {
            normalized.contains("read failed") ||
                normalized.contains("socket might closed") ||
                normalized.contains("timeout") ||
                normalized.contains("ret: -1") ||
                normalized.contains("connection refused") ||
                normalized.contains("host is down") ||
                normalized.contains("software caused connection abort") ||
                error is java.io.IOException -> {
                "Couldn't connect to $device. The adapter may be out of range, switched off, or already connected to another device. Move closer, check its power and vehicle connection, disconnect it from any other phone or app, then try again."
            }
            normalized.contains("device not found") -> {
                "Couldn't find $device. Make sure it is powered on, nearby, and still paired with this phone. Scan again and retry."
            }
            else -> {
                "Couldn't connect to $device. Check that Bluetooth is on and the adapter is nearby and powered, then try again. ${detail.take(120)}"
            }
        }
    }

    fun disconnect() {
        stopNissanWheelSpeedAcquisition()
        stopNissanCvt7SessionPolling()
        mazdaCx5PollingEnabled = false
        pollingJob?.cancel()
        pollingJob = null
        pollCycleCount = 0
        lastAdaptivePollAtMs.clear()
        multiPidCapable = null
        // Pause ownership is reference-counted; disconnect must not overwrite it.
        connection?.close()
        connection = null
        activeDeviceAddress = null
        activeDeviceIsBle = null
        _connectionState.value = ConnectionState.Disconnected
        _mazdaCx5DashboardData.value = null
        lastMazdaGearPollAtMs = 0L
        lastMazdaTemperaturePollAtMs = 0L
        lastMazdaGearFailureAtMs = 0L
        lastMazdaTemperatureFailureAtMs = 0L
        mazdaGearCapturedAtMs = null
        mazdaTemperatureCapturedAtMs = null
        _obdData.value = OBDData()
        _livePidValues.value = emptyMap()
        lastObdSpeedKph = null
        lastObdSpeedCapturedAtMs = null
        lastReportedVehicleSpeedSource = null
        _vehicleSpeed.value = null
        _nissanCvt7Data.value = com.obdiitools.obd.CVTData()
        _nissanCvt7EcuAddress.value = null
        _nissanCvt7Status.value = "Waiting for Nissan vehicle identification…"
        _nissanCvt7Diagnostics.value = "Waiting for first live poll…"
        _lowVoltageWarning.value = false
        _supportedPids.value = emptySet()
        capabilityTracker.reset()
        _confirmedPids.value = emptySet()
        _readinessStatus.value = null
        _dtcList.value = emptyList()
        _freezeFrames.value = emptyList()
        _activeAlerts.value = emptySet()
        _customPidValues.value = emptyMap()
        val endingSessionId = activeSessionId
        activeSessionId = null
        // Keep the disconnect event and session finalization in one coroutine.
        // Otherwise the event can race endSession(), land in the pending queue,
        // and be attached to the next vehicle's session instead.
        if (endingSessionId != null) {
            disconnectFinalizationJob = scope.launch {
                try {
                    sessionRepository.recordDiagnosticEvent(
                        "OBD_DISCONNECTED", "Adapter disconnected", expectedSessionId = endingSessionId
                    )
                } finally {
                    _lastTripSummary.value = sessionRepository.endSession(endingSessionId)
                }
            }
        }
    }


    /**
     * Owns Nissan CVT7 acquisition at the OBD connection/session level, not at
     * the CVT screen lifecycle. Leaving the monitor screen must never stop
     * transmission samples from being written to an active trip.
     */
    private fun startNissanCvt7SessionPolling() {
        if (!isNissanVehicle || connection?.isConnected != true || nissanCvt7PollingJob?.isActive == true) return
        val connectedAdapter = connection ?: return
        val recordingSessionId = activeSessionId ?: return
        nissanCvt7PollingJob = scope.launch {
            _nissanCvt7Status.value = "Searching for the Nissan CVT7 transmission controller…"
            var discovery: com.obdiitools.obd.NissanCvt7DiscoveryResult? = null
            while (isActive && connection === connectedAdapter && connectedAdapter.isConnected && discovery == null) {
                if (pollingPaused) {
                    delay(250)
                    continue
                }
                discovery = try {
                    discoverNissanCvt7 { progress -> _nissanCvt7Status.value = progress }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    _nissanCvt7Status.value = "Nissan CVT7 discovery error: ${error.message ?: error.javaClass.simpleName}"
                    null
                }
                if (discovery == null && connection === connectedAdapter && connectedAdapter.isConnected) {
                    sessionRepository.recordDiagnosticEvent(
                        "NISSAN_CVT7_DISCOVERY_FAILED",
                        _nissanCvt7Status.value,
                        expectedSessionId = recordingSessionId,
                    )
                    delay(30_000)
                }
            }
            val confirmed = discovery ?: return@launch
            if (connection !== connectedAdapter || !connectedAdapter.isConnected) return@launch

            _nissanCvt7EcuAddress.value = confirmed.ecuAddress
            _nissanCvt7Status.value = "Nissan CVT7 controller confirmed at ${confirmed.ecuAddress}. Live acquisition continues during session recording, even when the CVT screen is closed."
            confirmed.liveData?.let { sample ->
                val capturedAtMs = System.currentTimeMillis()
                val decoded = toNissanCvtData(sample)
                _nissanCvt7Data.value = decoded
                sessionRepository.recordCvtData(decoded, capturedAtMs, recordingSessionId)
                sessionRepository.recordDiagnosticPayload(
                    "NISSAN_TCM_2101_RAW",
                    "ECU=" + confirmed.ecuAddress + "; request=2101; byte15_speed_kph=" + sample.vehicleSpeedKph + "; captured_at_ms=" + capturedAtMs,
                    confirmed.liveRawResponse,
                    expectedSessionId = recordingSessionId,
                )
            }

            while (isActive && connection === connectedAdapter && connectedAdapter.isConnected) {
                if (pollingPaused) {
                    delay(250)
                    continue
                }
                val result = queryNissanCvt7LiveData(confirmed.ecuAddress)
                val capturedAtMs = System.currentTimeMillis()
                val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                    .format(java.util.Date(capturedAtMs))
                val sample = result.sample
                if (sample != null) {
                    nissanCvt7SuccessCount++
                    val decoded = toNissanCvtData(sample)
                    _nissanCvt7Data.value = decoded
                    sessionRepository.recordCvtData(decoded, capturedAtMs, recordingSessionId)
                    sessionRepository.recordDiagnosticPayload(
                        "NISSAN_TCM_2101_RAW",
                        "ECU=" + confirmed.ecuAddress + "; request=2101; byte15_speed_kph=" + sample.vehicleSpeedKph + "; captured_at_ms=" + capturedAtMs,
                        result.rawResponse,
                        expectedSessionId = recordingSessionId,
                    )
                } else {
                    nissanCvt7FailureCount++
                    val reason = result.parseStatus.substringBefore(":").substringBefore("(").trim()
                        .ifBlank { "Unclassified failure" }
                    nissanCvt7FailureReasons[reason] = (nissanCvt7FailureReasons[reason] ?: 0) + 1
                }
                val now = SystemClock.elapsedRealtime()
                _nissanCvt7Diagnostics.value = buildString {
                    append("Last poll: ").append(time).append(" — ").append(result.parseStatus)
                    append("\nSince last summary: ").append(nissanCvt7SuccessCount)
                        .append(" successful, ").append(nissanCvt7FailureCount).append(" failed")
                    append("\nFailure types: ").append(
                        nissanCvt7FailureReasons.entries.joinToString { "${it.key}=${it.value}" }
                            .ifBlank { "none" }
                    )
                    append("\nRaw 2101: ").append(result.rawResponse.ifBlank { "(empty)" })
                }
                // Keep event volume bounded, but report every failure in the
                // interval as counts by cause rather than retaining only the
                // first failure encountered in each minute.
                if (now - lastNissanCvt7FailureEventAtMs >= 60_000L) {
                    if (nissanCvt7FailureCount > 0) {
                        sessionRepository.recordDiagnosticEvent(
                            "NISSAN_CVT7_POLL_FAILED",
                            "Window totals: successful=${nissanCvt7SuccessCount}, failed=${nissanCvt7FailureCount}; " +
                                "failure_types=${nissanCvt7FailureReasons.entries.joinToString { "${it.key}=${it.value}" }}; " +
                                "latest=${result.parseStatus}; raw=${result.rawResponse.take(300)}",
                            expectedSessionId = recordingSessionId,
                        )
                    }
                    nissanCvt7FailureCount = 0
                    nissanCvt7SuccessCount = 0
                    nissanCvt7FailureReasons.clear()
                    lastNissanCvt7FailureEventAtMs = now
                }
                // Keep transmission sampling useful without monopolizing the
                // serialized adapter transaction needed by standard OBD PIDs.
                delay(1_000)
            }
        }
    }


    /**
     * Nissan wheel speeds via short hardware-filtered ATMA bursts.
     * Arbitration: ATMA monopolizes the adapter (SerializedOBDConnection mutex),
     * so listen 1.2s, then release for 2.8s so CVT/live polling queries queued
     * on the mutex run between bursts. Skipped entirely while pollingPaused
     * (CAN monitor / wheel hunt / diagnostics own the adapter then).
     * Correctness over rate: ~1 fresh four-wheel sample per 4s cycle.
     */
    private fun startNissanWheelSpeedAcquisition() {
        if (!isNissanVehicle || connection?.isConnected != true || nissanWheelSpeedJob?.isActive == true) return
        val connectedAdapter = connection ?: return
        nissanWheelSpeedJob = scope.launch {
            val filter = CanMonitorFilter.forIds(listOf(
                com.obdiitools.obd.NissanWheelSpeedProtocol.FRONT_FRAME_ID,
                com.obdiitools.obd.NissanWheelSpeedProtocol.REAR_FRAME_ID,
            ))
            var lastRecordedMs = 0L
            while (isActive && connection === connectedAdapter && connectedAdapter.isConnected && isNissanVehicle) {
                if (pollingPaused) { delay(500); continue }
                try {
                    withTimeoutOrNull(1_200) {
                        canMonitorFlow(filter).collect { frame ->
                            val id = frame.id.toIntOrNull(16) ?: return@collect
                            val now = System.currentTimeMillis()
                            val update = com.obdiitools.obd.NissanWheelSpeedProtocol.decode(
                                id, frame.data.map { it.toByte() }.toByteArray(), now,
                            ) ?: return@collect
                            val merged = com.obdiitools.obd.NissanWheelSpeedProtocol.merge(
                                _nissanWheelSpeeds.value, update,
                            )
                            _nissanWheelSpeeds.value = merged
                            if (merged.meanKph != null && now - lastRecordedMs >= 2_000) {
                                lastRecordedMs = now
                                sessionRepository.recordNissanWheelSpeeds(merged, activeSessionId)
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    // Adapter hiccup: next burst retries; stale data ages out in UI.
                }
                delay(2_800)
            }
        }
    }

    private fun stopNissanWheelSpeedAcquisition() {
        nissanWheelSpeedJob?.cancel()
        nissanWheelSpeedJob = null
        _nissanWheelSpeeds.value = null
    }

    private fun stopNissanCvt7SessionPolling() {
        nissanCvt7PollingJob?.cancel()
        nissanCvt7PollingJob = null
        _nissanCvt7Data.value = com.obdiitools.obd.CVTData()
        _nissanCvt7Status.value = "Nissan CVT7 monitor is not active."
        _nissanCvt7Diagnostics.value = "Waiting for first live poll…"
        _nissanCvt7EcuAddress.value = null
        lastNissanCvt7FailureEventAtMs = 0L
        nissanCvt7FailureCount = 0
        nissanCvt7SuccessCount = 0
        nissanCvt7FailureReasons.clear()
    }

    private fun toNissanCvtData(
        sample: com.obdiitools.obd.NissanCvt7LiveData,
    ): com.obdiitools.obd.CVTData {
        fun measured(value: Float) =
            com.obdiitools.obd.CVTReading(value, com.obdiitools.obd.CVTDataSource.SENSOR)
        val validatedSlip = com.obdiitools.obd.NissanCvt7Protocol.validatedSlipRpm(sample.slipRpm)
        return com.obdiitools.obd.CVTData(
            speedKph = com.obdiitools.obd.CVTReading(sample.vehicleSpeedKph),
            engineRpm = com.obdiitools.obd.CVTReading(sample.engineRpm),
            inputShaftRpm = com.obdiitools.obd.CVTReading(null),
            slipRpm = com.obdiitools.obd.CVTReading(
                validatedSlip,
                if (validatedSlip != null) com.obdiitools.obd.CVTDataSource.SENSOR
                else com.obdiitools.obd.CVTDataSource.UNAVAILABLE,
            ),
            lockupState = com.obdiitools.obd.CVTReading(
                com.obdiitools.obd.LockupState.UNKNOWN,
                com.obdiitools.obd.CVTDataSource.UNAVAILABLE,
            ),
            cvtTempC = com.obdiitools.obd.CVTReading(sample.fluidTemperatureC),
            cvtRatio = measured(sample.gearRatio),
            primaryPressureMpa = measured(sample.primaryPressureMpa),
            secondaryPressureMpa = measured(sample.secondaryPressureMpa),
            targetSecondaryPressureMpa = measured(sample.targetSecondaryPressureMpa),
            linePressureMpa = measured(sample.linePressureMpa),
            accelerator = measured(sample.accelerator),
            torqueConverterRatio = measured(sample.torqueConverterRatio),
            cvtTemperatureCount = com.obdiitools.obd.CVTReading(sample.cvtTemperatureCount),
            batteryVoltage = measured(sample.batteryVoltage),
            lockupCurrentAmps = measured(sample.lockupCurrentAmps),
            luPressureMpa = measured(sample.luPressureMpa),
            selectorPosition = com.obdiitools.obd.CVTReading(sample.selectorPosition),
            virtualGear = com.obdiitools.obd.CVTReading(sample.virtualGear),
            dGearRatio = measured(sample.dGearRatio),
            gForce = measured(sample.gForce),
            engineTorqueNm = measured(sample.engineTorqueNm),
            enginePowerHp = com.obdiitools.obd.CVTReading(sample.enginePowerHp),
            outputTorqueNm = com.obdiitools.obd.CVTReading(sample.outputTorqueNm),
            selectorStatusFlag = com.obdiitools.obd.CVTReading(sample.selectorStatusFlag),
        )
    }

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            var wasResumedFromPause = false
            while (isActive && connection?.isConnected == true) {
                if (pollingPaused) {
                    // Reset the no-response watchdog so pauses (VIN fetch, DTC scan, etc.)
                    // don't count against the adapter silence threshold.
                    connection?.resetActivityTimer()
                    wasResumedFromPause = true
                    delay(100)
                    continue
                }
                if (wasResumedFromPause) {
                    wasResumedFromPause = false
                    // Re-assert ELM327 state after any external operation that used the port
                    // (VIN fetch, DTC scan, etc.). Prevents stale ATSH, echo, or header settings
                    // from breaking response parsing.
                    val conn = connection ?: break
                    try {
                        conn.query("ATSH 7DF", 300)
                        conn.query("ATE0", 300)
                        conn.query("ATH0", 300)
                        conn.query("ATS0", 300)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The next live PID request will report an unrecoverable adapter state.
                    }
                }
                try {
                    pollAllPids()
                } catch (e: Exception) {
                    if (!isActive) return@launch
                    val activeConnection = connection
                    if (e is java.io.IOException && activeConnection?.isConnected == true) {
                        // An incomplete ELM prompt/transaction is not itself a Bluetooth
                        // disconnect. Attempt bounded in-band command-mode recovery while
                        // preserving the live session and transport.
                        var recovered = false
                        repeat(2) { attempt ->
                            if (!recovered && activeConnection.isConnected) {
                                recovered = try {
                                    activeConnection.recoverCommandMode()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    false
                                }
                                sessionRepository.recordDiagnosticEvent(
                                    "OBD_TRANSACTION_RECOVERY",
                                    "attempt=${attempt + 1}; recovered=$recovered; transportConnected=${activeConnection.isConnected}; error=${e.message.orEmpty().take(180)}"
                                )
                                if (!recovered) delay(500)
                            }
                        }
                        if (recovered && activeConnection.isConnected) {
                            delay(150)
                            continue
                        }
                    }
                    val failedTransport = connection
                    val transportState = failedTransport?.transportStatusDescription ?: "connection reference unavailable"
                    val transportConnected = failedTransport?.isConnected == true
                    sessionRepository.recordDiagnosticEvent(
                        "OBD_CONNECTION_LOST",
                        "Polling aborted: ${e.javaClass.simpleName}: ${e.message.orEmpty().take(220)}; " +
                            "transportConnected=$transportConnected; $transportState"
                    )
                    _connectionState.value = ConnectionState.Error(
                        if (transportConnected) "Adapter is connected but not responding"
                        else "Bluetooth connection lost: $transportState"
                    )
                    disconnect()
                    return@launch
                }
                // Silence can mean an ELM stall or a BLE supervision timeout. Probe the
                // command channel before deciding whether the transport is actually lost.
                val conn = connection
                if (conn != null && System.currentTimeMillis() - conn.lastByteReceivedMs > NO_RESPONSE_TIMEOUT_MS) {
                    val silenceMs = System.currentTimeMillis() - conn.lastByteReceivedMs
                    sessionRepository.recordDiagnosticEvent(
                        "OBD_NO_RESPONSE_TIMEOUT",
                        "No adapter bytes for ${silenceMs} ms; transportConnected=${conn.isConnected}; ${conn.transportStatusDescription}"
                    )
                    if (!conn.isConnected) {
                        _connectionState.value = ConnectionState.Error("Bluetooth link lost: ${conn.transportStatusDescription}")
                        disconnect()
                        return@launch
                    }
                    // Silence alone is not proof that the BLE link has dropped. Probe
                    // the ELM command channel in-band and keep the session alive if the
                    // adapter responds; only a native GATT disconnect ends the transport.
                    val recovered = try {
                        conn.recoverCommandMode()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    sessionRepository.recordDiagnosticEvent(
                        "OBD_SILENCE_RECOVERY",
                        "silence_ms=${silenceMs}; recovered=${recovered}; transportConnected=${conn.isConnected}; ${conn.transportStatusDescription}"
                    )
                    if (recovered) {
                        delay(150)
                    } else if (!conn.isConnected) {
                        _connectionState.value = ConnectionState.Error("Bluetooth link lost: ${conn.transportStatusDescription}")
                        disconnect()
                        return@launch
                    } else {
                        // Don't tear down a still-connected GATT link after a single
                        // missing response. Let the next normal poll re-establish activity.
                        delay(500)
                    }
                }
                delay(50)
            }
            // Loop exited because isConnected became false (e.g. BLE adapter removed from OBD port).
            // If still nominally connected, treat this as an unplanned loss and clean up.
            if (isActive && _connectionState.value is ConnectionState.Connected) {
                val lost = connection
                sessionRepository.recordDiagnosticEvent(
                    "OBD_TRANSPORT_DISCONNECTED",
                    lost?.transportStatusDescription ?: "connection reference unavailable"
                )
                _connectionState.value = ConnectionState.Error(
                    "Bluetooth connection lost: ${lost?.transportStatusDescription ?: "transport unavailable"}"
                )
                disconnect()
            }
        }
    }

    private suspend fun pollAllPids() {
        val conn = connection ?: return
        conn.withTransaction { pollAllPidsLocked(this) }
    }

    /** Caller owns the adapter transaction for the complete polling cycle. */
    private suspend fun pollAllPidsLocked(conn: OBDConnection) {
        if (pollingPaused) return
        val supported = _supportedPids.value
        // Bind persisted samples to the session that owned this poll cycle.
        val recordingSessionId = activeSessionId

        fun filterPids(pids: List<String>) =
            ELM327Protocol.filterSupportedPids(pids, supported)

        // Mode 01 requests contain exactly one PID byte after the service byte.
        // Concatenating several PID bytes (for example "01 0C 0D 11") is not a
        // valid multi-PID request. Some ECUs respond with fragmented/partial data,
        // which can poison the following reads. Query each PID independently.
        val fastPids = filterPids(ELM327Protocol.FAST_PIDS)
        if (fastPids.isNotEmpty()) {
            pollSequential(conn, fastPids, recordingSessionId)
        }

        // --- Mazda CX-5 TCM data (serialized with all other adapter I/O) ---
        pollMazdaCx5Transmission(conn, recordingSessionId)

        // Spread slow standard PIDs across cycles rather than issuing a long
        // burst every fifth cycle. That burst starved the next speed request.
        val slowPids = filterPids(ELM327Protocol.SLOW_PIDS)
        if (slowPids.isNotEmpty() && !pollingPaused) {
            val batchSize = minOf(3, slowPids.size)
            val batch = (0 until batchSize).map { offset ->
                slowPids[(slowPidCursor + offset) % slowPids.size]
            }
            slowPidCursor = (slowPidCursor + batchSize) % slowPids.size
            pollSequential(conn, batch, recordingSessionId)
        }

        // Learned and custom PID probes remain lower priority and rate-limited.
        if (pollCycleCount % 5 == 0) {
            if (supported.isNotEmpty() && !pollingPaused) pollAdaptivePids(conn, supported)
            val customPids = customPidRepository.customPids.first()
            if (customPids.isNotEmpty() && !pollingPaused) pollCustomPids(conn, customPids)
            checkAlerts()
        }

        // --- Battery voltage every 5th cycle (matches data-point cadence, ATRV is an AT command so ~50ms) ---
        if (pollCycleCount % 5 == 0 && !pollingPaused) {
            val voltage = ELM327Protocol.parseResponse(
                ELM327Protocol.PID.VOLTAGE,
                conn.query(ELM327Protocol.PID.VOLTAGE),
            ) as? Float
            if (voltage != null) {
                _obdData.value = _obdData.value.copy(batteryVoltage = voltage)
                _lowVoltageWarning.value = voltage < 12.2f
            }
        }

        // --- Session data point every 5th cycle (~1s) ---
        if (pollCycleCount % 5 == 0 && recordingSessionId != null) {
            sessionRepository.recordDataPoint(
                _obdData.value,
                _vehicleSpeed.value,
                expectedSessionId = recordingSessionId,
            )
        }

        pollCycleCount = (pollCycleCount + 1) % 150
    }

    private fun classifyMazdaReadFailure(raw: String, defaultType: String): String {
        val normalized = raw.filterNot(Char::isWhitespace).uppercase()
        return when {
            normalized.contains("CANERROR") -> "MAZDA_TCM_TRANSPORT_ERROR"
            normalized.contains("7F22" + "21") -> "MAZDA_TCM_ECU_BUSY"
            normalized.contains("NODATA") || normalized.isBlank() -> "MAZDA_TCM_NO_RESPONSE"
            else -> defaultType
        }
    }

    private suspend fun recordMazdaDiagnosticEventThrottled(
        key: String,
        eventType: String,
        detail: String,
        recordingSessionId: Long?,
    ) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastMazdaDiagnosticEventAtMs[key]
        if (previous != null && now - previous < MAZDA_DIAGNOSTIC_EVENT_INTERVAL_MS) return
        lastMazdaDiagnosticEventAtMs[key] = now
        sessionRepository.recordDiagnosticEvent(
            eventType, detail, expectedSessionId = recordingSessionId
        )
    }

    /**
     * Polls confirmed Mazda CX-5 TCM data and the four documented DSC wheel-speed
     * identifiers. All reads run inside the normal serialized polling transaction.
     */
    private suspend fun pollMazdaCx5Transmission(
        conn: OBDConnection,
        recordingSessionId: Long?,
    ) {
        if (!mazdaCx5PollingEnabled || pollingPaused) return
        val now = SystemClock.elapsedRealtime()
        val gearDue = now - lastMazdaGearPollAtMs >= MAZDA_GEAR_POLL_INTERVAL_MS &&
            now - lastMazdaGearFailureAtMs >= MAZDA_FAILED_READ_RETRY_MS
        val temperatureDue = now - lastMazdaTemperaturePollAtMs >= MAZDA_TEMPERATURE_POLL_INTERVAL_MS &&
            now - lastMazdaTemperatureFailureAtMs >= MAZDA_FAILED_READ_RETRY_MS
        val wheelSpeedsDue = now - lastMazdaWheelSpeedPollAtMs >= MAZDA_WHEEL_SPEED_POLL_INTERVAL_MS
        if (!gearDue && !temperatureDue && !wheelSpeedsDue) return

        var gear: String? = _mazdaCx5DashboardData.value?.transmission?.gear
        var temperatureC: Double? =
            _mazdaCx5DashboardData.value?.transmission?.transmissionTemperatureC
        var gearRaw = _mazdaCx5DashboardData.value?.transmission?.rawGearResponse.orEmpty()
        var temperatureRaw = _mazdaCx5DashboardData.value?.transmission?.rawTemperatureResponse.orEmpty()
        var frontLeftKph = _mazdaCx5DashboardData.value?.transmission?.frontLeftWheelSpeedKph
        var frontRightKph = _mazdaCx5DashboardData.value?.transmission?.frontRightWheelSpeedKph
        var rearLeftKph = _mazdaCx5DashboardData.value?.transmission?.rearLeftWheelSpeedKph
        var rearRightKph = _mazdaCx5DashboardData.value?.transmission?.rearRightWheelSpeedKph
        var receivedValidData = false

        if (gearDue) {
            lastMazdaGearPollAtMs = now
            try {
                val raw = conn.queryUds(
                    com.obdiitools.obd.MazdaCx5Protocol.TCM_REQUEST_ID,
                    com.obdiitools.obd.MazdaCx5Protocol.GEAR_DID,
                )
                val parsed = UdsResponse.parse(
                    com.obdiitools.obd.MazdaCx5Protocol.TCM_REQUEST_ID,
                    com.obdiitools.obd.MazdaCx5Protocol.GEAR_DID,
                    raw,
                )
                val decoded = com.obdiitools.obd.MazdaCx5Protocol.parseGear(parsed)
                if (decoded != null) {
                    gear = decoded
                    gearRaw = raw
                    mazdaGearCapturedAtMs = System.currentTimeMillis()
                    lastMazdaGearFailureAtMs = 0L
                    receivedValidData = true
                } else {
                    lastMazdaGearFailureAtMs = now
                    recordMazdaDiagnosticEventThrottled(
                        key = "1E12:${raw.trim().uppercase()}",
                        eventType = classifyMazdaReadFailure(raw, "MAZDA_TCM_READ_FAILED"),
                        detail = "ECU=7E1 DID=1E12 raw=${raw.take(180)}; retryAfterMs=${MAZDA_FAILED_READ_RETRY_MS}",
                        recordingSessionId = recordingSessionId,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastMazdaGearFailureAtMs = now
                recordMazdaDiagnosticEventThrottled(
                    key = "1E12:ERROR:${error.javaClass.simpleName}",
                    eventType = "MAZDA_TCM_READ_ERROR",
                    detail = "ECU=7E1 DID=1E12 ${error.javaClass.simpleName}: ${error.message.orEmpty().take(180)}",
                    recordingSessionId = recordingSessionId,
                )
            }
        }

        if (temperatureDue && !pollingPaused) {
            lastMazdaTemperaturePollAtMs = now
            try {
                val raw = conn.queryUds(
                    com.obdiitools.obd.MazdaCx5Protocol.TCM_REQUEST_ID,
                    com.obdiitools.obd.MazdaCx5Protocol.TRANSMISSION_TEMPERATURE_DID,
                )
                val parsed = UdsResponse.parse(
                    com.obdiitools.obd.MazdaCx5Protocol.TCM_REQUEST_ID,
                    com.obdiitools.obd.MazdaCx5Protocol.TRANSMISSION_TEMPERATURE_DID,
                    raw,
                )
                val decoded = com.obdiitools.obd.MazdaCx5Protocol.parseTransmissionTemperatureC(parsed)
                if (decoded != null) {
                    temperatureC = decoded
                    temperatureRaw = raw
                    mazdaTemperatureCapturedAtMs = System.currentTimeMillis()
                    lastMazdaTemperatureFailureAtMs = 0L
                    receivedValidData = true
                } else {
                    lastMazdaTemperatureFailureAtMs = now
                    recordMazdaDiagnosticEventThrottled(
                        key = "1E1C:${raw.trim().uppercase()}",
                        eventType = classifyMazdaReadFailure(raw, "MAZDA_TCM_READ_FAILED"),
                        detail = "ECU=7E1 DID=1E1C raw=${raw.take(180)}; retryAfterMs=${MAZDA_FAILED_READ_RETRY_MS}",
                        recordingSessionId = recordingSessionId,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastMazdaTemperatureFailureAtMs = now
                recordMazdaDiagnosticEventThrottled(
                    key = "1E1C:ERROR:${error.javaClass.simpleName}",
                    eventType = "MAZDA_TCM_READ_ERROR",
                    detail = "ECU=7E1 DID=1E1C ${error.javaClass.simpleName}: ${error.message.orEmpty().take(180)}",
                    recordingSessionId = recordingSessionId,
                )
            }
        }

        if (wheelSpeedsDue && !pollingPaused) {
            lastMazdaWheelSpeedPollAtMs = now
            val wheelDids = listOf(
                com.obdiitools.obd.MazdaCx5Protocol.FRONT_LEFT_WHEEL_SPEED_DID,
                com.obdiitools.obd.MazdaCx5Protocol.FRONT_RIGHT_WHEEL_SPEED_DID,
                com.obdiitools.obd.MazdaCx5Protocol.REAR_LEFT_WHEEL_SPEED_DID,
                com.obdiitools.obd.MazdaCx5Protocol.REAR_RIGHT_WHEEL_SPEED_DID,
            )
            val nextDid = (0 until wheelDids.size)
                .map { (nextMazdaWheelSpeedDidIndex + it) % wheelDids.size }
                .firstOrNull { index ->
                    now - (lastMazdaWheelSpeedFailureAtMs[wheelDids[index]] ?: 0L) >= MAZDA_FAILED_READ_RETRY_MS
                }
            if (nextDid != null) {
                val did = wheelDids[nextDid]
                nextMazdaWheelSpeedDidIndex = (nextDid + 1) % wheelDids.size
                try {
                    val raw = conn.queryUds(com.obdiitools.obd.MazdaCx5Protocol.DSC_REQUEST_ID, did)
                    val parsed = UdsResponse.parse(
                        com.obdiitools.obd.MazdaCx5Protocol.DSC_REQUEST_ID, did, raw
                    )
                    val decoded = com.obdiitools.obd.MazdaCx5Protocol.parseWheelSpeedKph(parsed, did)
                    if (decoded != null) {
                        when (did) {
                            com.obdiitools.obd.MazdaCx5Protocol.FRONT_LEFT_WHEEL_SPEED_DID -> frontLeftKph = decoded
                            com.obdiitools.obd.MazdaCx5Protocol.FRONT_RIGHT_WHEEL_SPEED_DID -> frontRightKph = decoded
                            com.obdiitools.obd.MazdaCx5Protocol.REAR_LEFT_WHEEL_SPEED_DID -> rearLeftKph = decoded
                            com.obdiitools.obd.MazdaCx5Protocol.REAR_RIGHT_WHEEL_SPEED_DID -> rearRightKph = decoded
                        }
                        mazdaWheelSpeedCapturedAtMs[did] = System.currentTimeMillis()
                        lastMazdaWheelSpeedFailureAtMs[did] = 0L
                        receivedValidData = true
                    } else {
                        lastMazdaWheelSpeedFailureAtMs[did] = now
                        recordMazdaDiagnosticEventThrottled(
                            key = "DSC:$did:${raw.trim().uppercase()}",
                            eventType = if (raw.filterNot(Char::isWhitespace).uppercase().contains("7F2221")) {
                                "MAZDA_DSC_ECU_BUSY"
                            } else {
                                "MAZDA_DSC_WHEEL_SPEED_READ_FAILED"
                            },
                            detail = "ECU=760 DID=$did raw=${raw.take(180)}; retryAfterMs=${MAZDA_FAILED_READ_RETRY_MS}",
                            recordingSessionId = recordingSessionId,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastMazdaWheelSpeedFailureAtMs[did] = now
                    recordMazdaDiagnosticEventThrottled(
                        key = "DSC:$did:ERROR:${error.javaClass.simpleName}",
                        eventType = "MAZDA_DSC_WHEEL_SPEED_READ_ERROR",
                        detail = "ECU=760 DID=$did ${error.javaClass.simpleName}: ${error.message.orEmpty().take(180)}",
                        recordingSessionId = recordingSessionId,
                    )
                }
            }
        }

        val capturedAt = System.currentTimeMillis()
        val gearFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaGearCapturedAtMs, capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        val temperatureFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaTemperatureCapturedAtMs, capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        if (!gearFresh) gear = null
        if (!temperatureFresh) temperatureC = null
        val frontLeftFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.FRONT_LEFT_WHEEL_SPEED_DID], capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        val frontRightFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.FRONT_RIGHT_WHEEL_SPEED_DID], capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        val rearLeftFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.REAR_LEFT_WHEEL_SPEED_DID], capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        val rearRightFresh = com.obdiitools.obd.MazdaCx5Protocol.isFresh(
            mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.REAR_RIGHT_WHEEL_SPEED_DID], capturedAt, MAZDA_DATA_STALE_AFTER_MS
        )
        if (!frontLeftFresh) frontLeftKph = null
        if (!frontRightFresh) frontRightKph = null
        if (!rearLeftFresh) rearLeftKph = null
        if (!rearRightFresh) rearRightKph = null

        val previousDashboard = _mazdaCx5DashboardData.value
        val staleValueExpired =
            previousDashboard?.transmission?.gear != gear ||
                previousDashboard?.transmission?.transmissionTemperatureC != temperatureC ||
                previousDashboard?.transmission?.frontLeftWheelSpeedKph != frontLeftKph ||
                previousDashboard?.transmission?.frontRightWheelSpeedKph != frontRightKph ||
                previousDashboard?.transmission?.rearLeftWheelSpeedKph != rearLeftKph ||
                previousDashboard?.transmission?.rearRightWheelSpeedKph != rearRightKph
        if (receivedValidData || gearDue || temperatureDue || wheelSpeedsDue || staleValueExpired) {
            val data = MazdaCx5TransmissionData(
                gear = gear,
                transmissionTemperatureC = temperatureC,
                rawGearResponse = gearRaw,
                rawTemperatureResponse = temperatureRaw,
                frontLeftWheelSpeedKph = frontLeftKph,
                frontRightWheelSpeedKph = frontRightKph,
                rearLeftWheelSpeedKph = rearLeftKph,
                rearRightWheelSpeedKph = rearRightKph,
            )
            _mazdaCx5DashboardData.value = if (gearFresh || temperatureFresh || frontLeftFresh || frontRightFresh || rearLeftFresh || rearRightFresh) {
                MazdaCx5DashboardData(
                    transmission = data,
                    capturedAtMs = capturedAt,
                    gearCapturedAtMs = mazdaGearCapturedAtMs.takeIf { gearFresh },
                    temperatureCapturedAtMs = mazdaTemperatureCapturedAtMs.takeIf { temperatureFresh },
                    frontLeftWheelSpeedCapturedAtMs = mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.FRONT_LEFT_WHEEL_SPEED_DID].takeIf { frontLeftFresh },
                    frontRightWheelSpeedCapturedAtMs = mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.FRONT_RIGHT_WHEEL_SPEED_DID].takeIf { frontRightFresh },
                    rearLeftWheelSpeedCapturedAtMs = mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.REAR_LEFT_WHEEL_SPEED_DID].takeIf { rearLeftFresh },
                    rearRightWheelSpeedCapturedAtMs = mazdaWheelSpeedCapturedAtMs[com.obdiitools.obd.MazdaCx5Protocol.REAR_RIGHT_WHEEL_SPEED_DID].takeIf { rearRightFresh },
                )
            } else null
        }
        refreshVehicleSpeedSelection()

        if (receivedValidData && (gearFresh || temperatureFresh || frontLeftFresh || frontRightFresh || rearLeftFresh || rearRightFresh)) {
            sessionRepository.recordMazdaTcmData(
                gear = gear.takeIf { gearFresh },
                transmissionTemperatureC = temperatureC.takeIf { temperatureFresh },
                frontLeftWheelSpeedKph = frontLeftKph.takeIf { frontLeftFresh },
                frontRightWheelSpeedKph = frontRightKph.takeIf { frontRightFresh },
                rearLeftWheelSpeedKph = rearLeftKph.takeIf { rearLeftFresh },
                rearRightWheelSpeedKph = rearRightKph.takeIf { rearRightFresh },
                expectedSessionId = recordingSessionId,
            )
        }
    }

    private suspend fun pollAdaptivePids(conn: OBDConnection, supported: Set<String>) {
        val now = SystemClock.elapsedRealtime()
        val standardPids = (ELM327Protocol.FAST_PIDS + ELM327Protocol.SLOW_PIDS).toSet()
        val adaptiveSupported = supported.map { it.uppercase() }.toSet() - standardPids
        if (adaptiveSupported.isEmpty()) return
        val confirmed = _confirmedPids.value
        val capabilities = capabilityTracker.capabilities.value
        val due = adaptivePidScheduler.selectDue(
            supportedPids = adaptiveSupported,
            confirmedPids = confirmed,
            capabilities = capabilities,
            lastPolledAtMs = lastAdaptivePollAtMs,
            nowMs = now,
        )
        for (pid in due) {
            if (pollingPaused) return
            // Stamp before the request to prevent a slow/no-response PID from
            // being retried repeatedly in the same connection window.
            lastAdaptivePollAtMs[pid] = SystemClock.elapsedRealtime()
            val raw = conn.query(pid, 700)
            val value = ELM327Protocol.parseResponse(pid, raw)
            applyPidValues(mapOf(pid to value))
        }
    }

    /**
     * Multi-PID replies are not guaranteed to contain every requested PID.
     * Some ELM adapters/ECUs silently omit unsupported or delayed responses
     * while returning the rest of the batch. Retry every missing or malformed
     * item individually so one good PID cannot mask several dead dashboard
     * fields, and so a failed individual read clears any stale value.
     */
    private suspend fun pollMissingPidsIndividually(
        conn: OBDConnection,
        requestedPids: List<String>,
        batchValues: Map<String, Any?>,
        batchRaw: String = "",
        recordingSessionId: Long? = null,
    ) {
        val resolved = batchValues.toMutableMap()
        val watchedPids = setOf(ELM327Protocol.PID.MAF, ELM327Protocol.PID.FUEL_LEVEL)
        requestedPids.filter { it in watchedPids }.forEach { pid ->
            recordFuelPollDiagnostic(pid, "MULTI", batchRaw, batchValues[pid], batchValues.containsKey(pid), recordingSessionId)
        }
        val missingOrMalformed = requestedPids.filter { pid ->
            !batchValues.containsKey(pid) || batchValues[pid] == null
        }
        for (pid in missingOrMalformed) {
            if (pollingPaused) return
            val timeoutMs = if (isFuelDiagnosticPid(pid)) 1200L else 500L
            val (raw, parsed) = queryPolledPid(conn, pid, timeoutMs, "INDIVIDUAL_RETRY", recordingSessionId)
            if (isFuelDiagnosticPid(pid)) {
                recordFuelPollDiagnostic(pid, "INDIVIDUAL_RETRY", raw, parsed, true, recordingSessionId)
            }
            resolved[pid] = parsed
        }
        applyPidValues(resolved)
    }

    private fun isFuelDiagnosticPid(pid: String): Boolean =
        pid == ELM327Protocol.PID.MAF || pid == ELM327Protocol.PID.FUEL_LEVEL

    /**
     * For MAF and fuel level, inspect every ELM response line and select the
     * matching 41xx response. The single-line query helper can return an earlier
     * status/NODATA line even when another ECU response is present in the same
     * functional-request result.
     */
    /**
     * Mode 01 reads are idempotent. If an ELM transaction times out while the
     * native Bluetooth transport is still connected, terminate the partial
     * response, regain the prompt, and retry that same PID once instead of
     * abandoning the entire polling pass.
     */
    private suspend fun queryMode01LinesWithRecovery(
        conn: OBDConnection,
        pid: String,
        timeoutMs: Long,
        recordingSessionId: Long? = null,
    ): List<String> {
        return try {
            conn.queryLines(pid, timeoutMs)
        } catch (error: java.io.IOException) {
            if (!conn.isConnected || !conn.recoverCommandMode()) throw error
            sessionRepository.recordDiagnosticEvent(
                "OBD_PID_TRANSACTION_RETRY",
                "PID=$pid; timeout_ms=$timeoutMs; recovered_prompt=true; original_error=${error.message.orEmpty().take(180)}",
                expectedSessionId = recordingSessionId,
            )
            conn.queryLines(pid, timeoutMs)
        }
    }

    private suspend fun queryPolledPid(
        conn: OBDConnection,
        pid: String,
        timeoutMs: Long,
        stage: String,
        recordingSessionId: Long? = null,
    ): Pair<String, Any?> {
        if (!isFuelDiagnosticPid(pid)) {
            val lines = queryMode01LinesWithRecovery(conn, pid, timeoutMs, recordingSessionId)
            val raw = ELM327Protocol.findPositiveMode01Response(pid, lines)
                ?: lines.joinToString(" | ")
            return raw to ELM327Protocol.parseResponse(pid, raw)
        }

        var lines = emptyList<String>()
        var traceLines = emptyList<String>()
        var selected: String? = null
        var parsed: Any? = null
        var error: String? = null
        var traceStage = stage
        try {
            lines = queryMode01LinesWithRecovery(conn, pid, timeoutMs, recordingSessionId)
            traceLines = lines.map { "initial:$it" }
            selected = ELM327Protocol.findPositiveMode01Response(pid, lines)

            // A truly empty BLE response is different from an ECU's explicit
            // NODATA reply. The Nissan CVT/ECU discovery routines temporarily
            // change ELM receive filtering, protocol, and physical headers.
            // If those settings were left stale, restore the known functional
            // OBD state once per 30 seconds and retry this PID before declaring
            // it unavailable. This recovery is limited to MAF/fuel-level.
            val explicitNoData = lines.any { line ->
                line.contains("NODATA", ignoreCase = true) ||
                    line.contains("NO DATA", ignoreCase = true)
            }
            // Connection-time validation proved these PIDs can return valid data.
            // The live export showed routine polls receiving an explicit NODATA
            // line (not an empty timeout), so recover the adapter state for that
            // case too. Previously this recovery ran only for an empty response.
            if (selected == null && (lines.isEmpty() || explicitNoData) &&
                SystemClock.elapsedRealtime() - lastFuelPidAdapterRecoveryAtMs >= 30_000L) {
                lastFuelPidAdapterRecoveryAtMs = SystemClock.elapsedRealtime()
                traceStage = "${stage}_AFTER_ADAPTER_RESTORE"
                // Hold the serialized connection lock across the complete reset
                // and retry so a concurrent TCM poll cannot interleave AT commands.
                val (restored, retryLines) = conn.withTransaction {
                    val restoreSucceeded = restoreFunctionalObdAdapterState()
                    val retry = if (restoreSucceeded) queryLines(pid, timeoutMs) else emptyList()
                    restoreSucceeded to retry
                }
                traceLines = traceLines + "adapter_restore_success=$restored"
                if (restored) {
                    lines = retryLines
                    traceLines = traceLines + lines.map { "retry:$it" }
                    selected = ELM327Protocol.findPositiveMode01Response(pid, lines)
                }
            }

            val raw = selected ?: lines.joinToString(" | ")
            parsed = ELM327Protocol.parseResponse(pid, raw)
            return raw to parsed
        } catch (e: Exception) {
            error = "${e.javaClass.simpleName}: ${e.message.orEmpty()}".take(180)
            throw e
        } finally {
            // Preserve both the original response and any post-restore retry.
            try {
                recordFuelPidIoTrace(pid, traceStage, timeoutMs, traceLines, selected, parsed, error, recordingSessionId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Diagnostics must not replace the sensor result or original transport error.
            }
        }
    }

    private suspend fun recordFuelPidIoTrace(
        pid: String,
        stage: String,
        timeoutMs: Long,
        rawLines: List<String>,
        selected: String?,
        parsed: Any?,
        error: String?,
        recordingSessionId: Long? = null,
    ) {
        val prefix = "command=$pid; stage=$stage; timeout_ms=$timeoutMs; " +
            "line_count=${rawLines.size}; selected=${selected ?: "<none>"}; " +
            "parsed=${parsed ?: "null"}; error=${error ?: "<none>"}; raw_lines="
        sessionRepository.recordDiagnosticPayload(
            fuelPidEventType(pid, "IO_TRACE"),
            prefix,
            rawLines.joinToString(" | "),
            expectedSessionId = recordingSessionId,
        )
    }

    private suspend fun pollSequential(
        conn: OBDConnection,
        pids: List<String>,
        recordingSessionId: Long?,
    ) {
        for (pid in pids) {
            if (pollingPaused) return
            // Match the 1.2 s timeout used by the successful connection-time
            // validation for the two PIDs that were failing in normal polling.
            val timeoutMs = if (pid == ELM327Protocol.PID.MAF ||
                pid == ELM327Protocol.PID.FUEL_LEVEL) 1200L else 1000L
            val (raw, parsed) = queryPolledPid(conn, pid, timeoutMs, "SEQUENTIAL", recordingSessionId)
            if (isFuelDiagnosticPid(pid)) {
                recordFuelPollDiagnostic(pid, "SEQUENTIAL", raw, parsed, true, recordingSessionId)
            }
            if (pid == ELM327Protocol.PID.SPEED && parsed is Int) {
                val capturedAt = System.currentTimeMillis()
                lastObdSpeedKph = parsed
                lastObdSpeedCapturedAtMs = capturedAt
                refreshVehicleSpeedSelection()
                _vehicleSpeed.value?.let { selected ->
                    sessionRepository.recordSpeedSample(
                        selected.speedKph,
                        selected.capturedAtMs,
                        selected.source.name,
                        expectedSessionId = recordingSessionId,
                    )
                }
            } else if (pid == ELM327Protocol.PID.SPEED) {
                lastObdSpeedKph = null
                lastObdSpeedCapturedAtMs = null
                refreshVehicleSpeedSelection()
            }
            if (pid == ELM327Protocol.PID.AMBIENT_TEMP) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastAmbientTempDiagnosticAtMs >= 30_000L) {
                    lastAmbientTempDiagnosticAtMs = now
                    val celsius = parsed as? Int
                    val fahrenheit = celsius?.let { it * 9.0 / 5.0 + 32.0 }
                    sessionRepository.recordDiagnosticEvent(
                        "AMBIENT_TEMP_PID_SAMPLE",
                        "PID=0146 raw=${raw.ifBlank { "<empty>" }.take(100)} parsed_c=${celsius ?: "null"} parsed_f=${fahrenheit?.let { "%.1f".format(java.util.Locale.US, it) } ?: "null"}",
                        expectedSessionId = recordingSessionId,
                    )
                }
            }
            applyPidValues(mapOf(pid to parsed))
        }
    }

    private suspend fun pollCustomPids(conn: OBDConnection, pids: List<CustomPidDefinition>) {
        val results = mutableMapOf<String, Float?>()
        for (pid in pids) {
            if (pollingPaused) return
            if (!CustomPidDefinition.isValidCommand(pid.command)) {
                results[pid.id] = null
                continue
            }
            val raw = conn.query(pid.command, 500)
            results[pid.id] = pid.evaluate(raw)
        }
        _customPidValues.value = results
    }

    private suspend fun recordFuelPollDiagnostic(
        pid: String,
        stage: String,
        raw: String,
        parsed: Any?,
        presentInBatch: Boolean,
        recordingSessionId: Long? = null,
    ) {
        val now = SystemClock.elapsedRealtime()
        val diagnosticKey = "$pid:$stage"
        val previous = lastFuelPidPollDiagnosticAtMs[diagnosticKey] ?: 0L
        if (now - previous < 2_000L) return
        lastFuelPidPollDiagnosticAtMs[diagnosticKey] = now
        val detail = "POLL PID=$pid stage=$stage batch_contains=$presentInBatch raw=${raw.ifBlank { "<empty>" }.take(260)} parsed=${parsed?.toString() ?: "null"} plausible=${isPlausibleMode01Value(pid, parsed)}"
        sessionRepository.recordDiagnosticEvent(
            fuelPidEventType(pid, "POLL"), detail, expectedSessionId = recordingSessionId
        )
    }

    private fun isPlausibleMode01Value(pid: String, value: Any?): Boolean {
        val number = (value as? Number)?.toFloat() ?: return false
        if (!number.isFinite()) return false
        val definition = com.obdiitools.obd.AllPidDefinitions.ALL
            .firstOrNull { it.command == pid.uppercase() } ?: return true
        return number in definition.minValue..definition.maxValue
    }

    private fun applyPidValues(values: Map<String, Any?>) {
        var current = _obdData.value
        val genericValues = _livePidValues.value.toMutableMap()
        for ((pid, value) in values) {
            val normalizedPid = pid.uppercase()
            val plausible = isPlausibleMode01Value(normalizedPid, value)
            capabilityTracker.record(normalizedPid, value.takeIf { plausible })
            val numericValue = (value as? Number)?.toFloat()
            if (!plausible || numericValue == null) genericValues.remove(normalizedPid)
            else genericValues[normalizedPid] = numericValue
            // A present PID with a null parse result means the adapter returned
            // NO DATA or malformed bytes. Clear the old value instead of
            // retaining a stale dashboard reading indefinitely.
            current = when (pid.uppercase()) {
                ELM327Protocol.PID.RPM          -> current.copy(rpm = value as? Int)
                ELM327Protocol.PID.SPEED        -> current.copy(speedKph = value as? Int)
                ELM327Protocol.PID.THROTTLE     -> current.copy(throttlePercent = value as? Float)
                ELM327Protocol.PID.COOLANT_TEMP -> current.copy(coolantTempC = value as? Int)
                ELM327Protocol.PID.ENGINE_LOAD  -> current.copy(engineLoadPercent = value as? Float)
                ELM327Protocol.PID.MAF          -> current.copy(mafGramsPerSec = value as? Float)
                ELM327Protocol.PID.INTAKE_TEMP  -> current.copy(intakeAirTempC = value as? Int)
                ELM327Protocol.PID.TIMING_ADV   -> current.copy(timingAdvanceDeg = value as? Float)
                ELM327Protocol.PID.FUEL_LEVEL   -> current.copy(fuelLevelPercent = value as? Float)
                ELM327Protocol.PID.AMBIENT_TEMP -> current.copy(ambientTempC = value as? Int)
                ELM327Protocol.PID.STFT_BANK1   -> current.copy(stftBank1Pct = value as? Float)
                ELM327Protocol.PID.LTFT_BANK1   -> current.copy(ltftBank1Pct = value as? Float)
                ELM327Protocol.PID.STFT_BANK2   -> current.copy(stftBank2Pct = value as? Float)
                ELM327Protocol.PID.LTFT_BANK2   -> current.copy(ltftBank2Pct = value as? Float)
                ELM327Protocol.PID.O2_B1S1      -> current.copy(o2Bank1S1Volts = value as? Float)
                ELM327Protocol.PID.O2_B1S2      -> current.copy(o2Bank1S2Volts = value as? Float)
                ELM327Protocol.PID.O2_B2S1      -> current.copy(o2Bank2S1Volts = value as? Float)
                ELM327Protocol.PID.O2_B2S2      -> current.copy(o2Bank2S2Volts = value as? Float)
                ELM327Protocol.PID.OIL_TEMP     -> current.copy(oilTempC = value as? Int)
                ELM327Protocol.PID.BARO_PRESSURE -> current.copy(baroPressureKpa = value as? Int)
                ELM327Protocol.PID.THROTTLE_RELATIVE -> current.copy(throttleRelativePercent = value as? Float)
                ELM327Protocol.PID.THROTTLE_B -> current.copy(throttleBPercent = value as? Float)
                ELM327Protocol.PID.THROTTLE_COMMANDED -> current.copy(throttleCommandedPercent = value as? Float)
                ELM327Protocol.PID.ACCEL_PEDAL_D -> current.copy(accelPedalDPercent = value as? Float)
                ELM327Protocol.PID.ACCEL_PEDAL_E -> current.copy(accelPedalEPercent = value as? Float)
                ELM327Protocol.PID.ACCEL_PEDAL_F -> current.copy(accelPedalFPercent = value as? Float)
                ELM327Protocol.PID.ACCEL_PEDAL_RELATIVE -> current.copy(accelPedalRelativePercent = value as? Float)
                ELM327Protocol.PID.FUEL_PRESSURE -> current.copy(fuelPressureKpa = value as? Int)
                else -> current
            }
        }
        _obdData.value = current
        _livePidValues.value = genericValues
        _confirmedPids.value = capabilityTracker.confirmedPids
        persistCapabilityProfile()
    }

    private fun checkAlerts() {
        val thresholds = cachedThresholds
        val data = _obdData.value
        val prev = _activeAlerts.value
        val current = mutableSetOf<AlertType>()

        data.coolantTempC?.let { if (it > thresholds.coolantMaxC) current.add(AlertType.HIGH_COOLANT) }
        data.fuelLevelPercent?.let { if (it < thresholds.fuelMinPct) current.add(AlertType.LOW_FUEL) }
        data.batteryVoltage?.let { if (it < thresholds.batteryMinV) current.add(AlertType.LOW_BATTERY) }
        data.rpm?.let { if (it > thresholds.rpmMax) current.add(AlertType.HIGH_RPM) }

        // Edge detection: fire notification only on new alerts (ok → alert transitions)
        val newAlerts = current - prev
        if (newAlerts.isNotEmpty()) {
            newAlerts.forEach { postAlertNotification(it) }
        }

        _activeAlerts.value = current
    }

    private fun postAlertNotification(alertType: AlertType) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(ALERT_CHANNEL_ID, "OBD Alerts", NotificationManager.IMPORTANCE_HIGH)
                )
            }
        }
        val notification = NotificationCompat.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("OBD Alert: ${alertType.label}")
            .setContentText(alertType.label)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        nm.notify(notifId.getAndIncrement(), notification)
    }

    // Collects all frames of a Mode 03/07 DTC response, strips ELM327 "N:" frame-index
    // prefixes, and joins the raw hex bytes into one compact string for parseDTCs().
    private suspend fun readDtcRaw(conn: OBDConnection, command: String): String {
        val framePrefix = Regex("(?i)^[0-9A-F]:")
        // Preserve one line per ECU response. The CAN header is needed to
        // distinguish its count-byte format from K-line's direct DTC pairs.
        return conn.queryLines(command, 2000)
            .map { raw ->
                val line = raw.trim().let { if (framePrefix.containsMatchIn(it)) it.substring(2) else it }
                line.filterNot(Char::isWhitespace).uppercase()
            }
            .filter { it.isNotBlank() }
            .joinToString("\n")
    }

    suspend fun scanDTCs() {
        val conn = connection ?: return
        _dtcList.value = emptyList()
        _freezeFrames.value = emptyList()
        pausePolling()
        try {
            delay(120)
            conn.withTransaction {
                val tx = this
                val stored: String
                val pending: String
                try {
                    // Temporarily expose ECU CAN IDs so the parser can correctly
                    // recognize CAN count bytes and keep responses from ECUs apart.
                    tx.query("ATH1", 300)
                    stored = readDtcRaw(tx, ELM327Protocol.PID.GET_STORED_DTC)
                    pending = readDtcRaw(tx, ELM327Protocol.PID.GET_PENDING_DTC)
                } finally {
                    withContext(NonCancellable) {
                        runCatching { tx.query("ATH0", 300) }
                    }
                }
                val storedDtcs = ELM327Protocol.parseDTCs(stored, false)
                val pendingDtcs = ELM327Protocol.parseDTCs(pending, true)
                val allDtcs = (storedDtcs + pendingDtcs).map { dtc ->
                    ObdexDtcDatabase.enrich(context, dtc)
                }.distinctBy { it.code }
                _dtcList.value = allDtcs
                if (storedDtcs.isNotEmpty()) fetchFreezeFrames(tx, storedDtcs)
            }
        } catch (_: java.io.IOException) {
            // Adapter went offline mid-scan; polling loop handles disconnection.
        } finally {
            resumePolling()
        }
    }

    private suspend fun fetchFreezeFrames(conn: OBDConnection, dtcs: List<DTC>) {
        val frames = dtcs.map { dtc ->
            val pids = listOf(
                ELM327Protocol.PID.RPM, ELM327Protocol.PID.SPEED,
                ELM327Protocol.PID.COOLANT_TEMP, ELM327Protocol.PID.THROTTLE,
                ELM327Protocol.PID.ENGINE_LOAD, ELM327Protocol.PID.MAF,
                ELM327Protocol.PID.STFT_BANK1, ELM327Protocol.PID.LTFT_BANK1,
                ELM327Protocol.PID.INTAKE_TEMP, ELM327Protocol.PID.TIMING_ADV,
            )
            val values = mutableMapOf<String, Any?>()
            for (pid in pids) {
                val raw = conn.queryFreezeFrame(pid)
                if (raw.isNotBlank()) {
                    // Mode 02 includes a frame-number byte after the PID.
                    // Remove it before passing the payload to the Mode 01 decoder.
                    val converted = ELM327Protocol.normalizeFreezeFrameResponse(pid, raw) ?: continue
                    values[pid] = ELM327Protocol.parseResponse(pid, converted)
                }
            }
            FreezeFrame(
                dtcCode           = dtc.code,
                rpm               = values[ELM327Protocol.PID.RPM] as? Int,
                speedKph          = values[ELM327Protocol.PID.SPEED] as? Int,
                coolantTempC      = values[ELM327Protocol.PID.COOLANT_TEMP] as? Int,
                throttlePercent   = values[ELM327Protocol.PID.THROTTLE] as? Float,
                engineLoadPercent = values[ELM327Protocol.PID.ENGINE_LOAD] as? Float,
                mafGramsPerSec    = values[ELM327Protocol.PID.MAF] as? Float,
                stftBank1Pct      = values[ELM327Protocol.PID.STFT_BANK1] as? Float,
                ltftBank1Pct      = values[ELM327Protocol.PID.LTFT_BANK1] as? Float,
                intakeAirTempC    = values[ELM327Protocol.PID.INTAKE_TEMP] as? Int,
                timingAdvanceDeg  = values[ELM327Protocol.PID.TIMING_ADV] as? Float,
            )
        }
        _freezeFrames.value = frames.filter { it.hasData }
    }

    suspend fun fetchReadinessMonitors() {
        val conn = connection ?: return
        pausePolling()
        try {
            delay(120)
            val raw = conn.withTransaction { query(ELM327Protocol.PID.READINESS, 1000) }
            _readinessStatus.value = parseReadinessStatus(raw)
        } catch (_: java.io.IOException) {
            // adapter went offline; polling loop will handle disconnect
        } finally {
            resumePolling()
        }
    }

    private val _canMonitorRestartCount = MutableStateFlow(0)
    /** Cumulative ATMA auto-restarts this session (clone adapters bail out under full-bus ATMA). */
    val canMonitorRestartCount: StateFlow<Int> = _canMonitorRestartCount.asStateFlow()

    fun canMonitorFlow(filter: CanMonitorFilter? = null): Flow<CanFrame> =
        (connection?.canMonitorFlow(filter) ?: emptyFlow()).mapNotNull { line ->
            parseAtmaRestartCount(line)?.let { _canMonitorRestartCount.value += 1; return@mapNotNull null }
            CanFrame.parse(line)
        }

    suspend fun queryUds(ecuAddress: String, did: String): UdsResponse {
        if (!ecuAddress.matches(Regex("(?i)^[0-9A-F]{3}$")) ||
            !did.matches(Regex("(?i)^[0-9A-F]{4}$"))) {
            return UdsResponse.parse(ecuAddress, did, "ERROR")
        }
        val conn = connection ?: return UdsResponse.parse(ecuAddress, did, "")
        val raw = if (did.equals("F190", ignoreCase = true)) {
            // VIN DID F190 is a multi-frame 17-byte response. Enable long messages
            // only for this read and restore normal length before releasing the port.
            conn.withTransaction {
                try {
                    query("ATAL", 300)
                    queryUds(ecuAddress, did)
                } finally {
                    withContext(NonCancellable) { runCatching { query("ATNL", 300) } }
                }
            }
        } else {
            conn.queryUds(ecuAddress, did)
        }
        return UdsResponse.parse(ecuAddress, did, raw)
    }

    suspend fun scanEcus(
        onResult: (com.obdiitools.obd.EcuScanResult) -> Unit,
        onProgress: (done: Int, total: Int) -> Unit,
    ) {
        val conn = connection ?: return
        // Nissan and many other vehicles use standard 11-bit diagnostic
        // request IDs 0x7E0-0x7E7 for powertrain ECUs (e.g. ECM/TCM).
        // Keep the manufacturer-specific 0x700 range as well.
        val addresses = ((0x700..0x77F) + (0x7E0..0x7E7)).map { "%03X".format(it) }
        val total = addresses.size
        conn.withTransaction {
            val tx = this
            try {
                withContext(Dispatchers.IO) {
                    for ((index, addr) in addresses.withIndex()) {
                        onProgress(index, total)
                        val raw = tx.pingEcu(addr)
                        val result = com.obdiitools.obd.parseEcuScanResult(addr, raw)
                        if (result != null) onResult(result)
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { runCatching { tx.restoreFunctionalObdAdapterState() } }
            }
        }
        onProgress(total, total)
    }

    suspend fun clearDTCs(): Boolean {
        val conn = connection ?: return false
        pausePolling()
        return try {
            delay(120)
            val response = conn.withTransaction { query(ELM327Protocol.PID.CLEAR_DTC) }
            if (response.contains("ERROR", ignoreCase = true) || response.contains("?")) {
                false
            } else {
                _dtcList.value = emptyList()
                _freezeFrames.value = emptyList()
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            false
        } finally {
            resumePolling()
        }
    }

    companion object {
        private const val MAZDA_GEAR_POLL_INTERVAL_MS = 1_000L
        private const val MAZDA_TEMPERATURE_POLL_INTERVAL_MS = 2_500L
        private const val MAZDA_WHEEL_SPEED_POLL_INTERVAL_MS = 250L
        private const val MAZDA_FAILED_READ_RETRY_MS = 5_000L
        private const val MAZDA_DIAGNOSTIC_EVENT_INTERVAL_MS = 60_000L
        private const val MAZDA_DATA_STALE_AFTER_MS = 10_000L

        // Candidate 11-bit Nissan enhanced-diagnostic addresses. Accept only
        // a valid CVT7 0x21/0x01 data block, not merely an ECU response.
        // Candidate physical addresses retained from prior Sentra/CVT7 discovery
        // work. A candidate is accepted only after a complete 0x21/0x01 CVT7
        // payload parses; address response alone never establishes TCM identity.
        private val NISSAN_CVT7_ECU_CANDIDATES = listOf("7E1", "752", "745", "748")
        private const val ALERT_CHANNEL_ID = "obd_alerts"
        private const val NO_RESPONSE_TIMEOUT_MS = 10_000L
    }
}
