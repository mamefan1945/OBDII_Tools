package com.obdiitools.viewmodel

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.obdiitools.bluetooth.BluetoothDeviceScanner
import com.obdiitools.bluetooth.OBDForegroundService
import com.obdiitools.bluetooth.OBDRepository
import com.obdiitools.data.AlertThresholds
import com.obdiitools.data.AlertType
import com.obdiitools.data.AirMassUnit
import com.obdiitools.data.FuelEconomyUnit
import com.obdiitools.data.FuelPriceMode
import com.obdiitools.data.CustomPidDefinition
import com.obdiitools.data.CustomPidRepository
import com.obdiitools.data.EiaRepository
import com.obdiitools.data.PreferencesRepository
import com.obdiitools.data.TripSummary
import com.obdiitools.data.PressureUnit
import com.obdiitools.data.SpeedUnit
import com.obdiitools.data.TemperatureUnit
import com.obdiitools.data.TorqueUnit
import com.obdiitools.data.UserPreferences
import com.obdiitools.data.SessionRepository
import com.obdiitools.data.VinDiagnostic
import com.obdiitools.data.VinInfo
import com.obdiitools.data.VehicleDiscoveryRepository
import com.obdiitools.data.VehicleDiscoveryItem
import com.obdiitools.obd.AllPidDefinitions
import com.obdiitools.data.VinRepository
import com.obdiitools.obd.BluetoothDeviceInfo
import com.obdiitools.obd.ConnectionState
import com.obdiitools.obd.DTC
import com.obdiitools.obd.FreezeFrame
import com.obdiitools.obd.OBDData
import com.obdiitools.obd.MazdaCx5DashboardData
import com.obdiitools.obd.ReadinessStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class MainViewModel @Inject constructor(
    private val repository: OBDRepository,
    private val scanner: BluetoothDeviceScanner,
    private val prefsRepository: PreferencesRepository,
    private val vinRepository: VinRepository,
    private val vehicleDiscoveryRepository: VehicleDiscoveryRepository,
    private val sessionRepository: SessionRepository,
    private val customPidRepository: CustomPidRepository,
    private val eiaRepository: EiaRepository,
    @ApplicationContext private val context: Context,
) : ViewModel() {

    val connectionState: StateFlow<ConnectionState> = repository.connectionState
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ConnectionState.Disconnected)

    val obdData: StateFlow<OBDData> = repository.obdData
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), OBDData())

    val mazdaCx5DashboardData: StateFlow<MazdaCx5DashboardData?> = repository.mazdaCx5DashboardData
    val nissanWheelSpeeds = repository.nissanWheelSpeeds
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val vehicleSpeed: StateFlow<com.obdiitools.obd.VehicleSpeedReading?> = repository.vehicleSpeed
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val livePidValues: StateFlow<Map<String, Float>> = repository.livePidValues
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val confirmedPids: StateFlow<Set<String>> = repository.confirmedPids
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val vehicleCapabilities = repository.vehicleCapabilities

    val previouslyKnownPids: StateFlow<Set<String>> = repository.previouslyKnownPids
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val dtcList: StateFlow<List<DTC>> = repository.dtcList
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val lowVoltageWarning: StateFlow<Boolean> = repository.lowVoltageWarning
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val userPreferences: StateFlow<UserPreferences> = prefsRepository.userPreferences
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UserPreferences())

    val readinessStatus: StateFlow<ReadinessStatus?> = repository.readinessStatus
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val freezeFrames: StateFlow<List<FreezeFrame>> = repository.freezeFrames
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeAlerts: StateFlow<Set<AlertType>> = repository.activeAlerts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val customPidValues: StateFlow<Map<String, Float?>> = repository.customPidValues
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val lastTripSummary: StateFlow<TripSummary?> = repository.lastTripSummary
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val sessionFuelLitres: StateFlow<Float> = sessionRepository.sessionFuelLitres
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0f)

    private val _vinInfo = MutableStateFlow<VinInfo?>(null)
    val vinInfo: StateFlow<VinInfo?> = _vinInfo

    private val _vinLoading = MutableStateFlow(false)
    val vinLoading: StateFlow<Boolean> = _vinLoading

    private val _vinDiagnostic = MutableStateFlow<VinDiagnostic?>(null)
    val vinDiagnostic: StateFlow<VinDiagnostic?> = _vinDiagnostic

    private val _vinDiagRunning = MutableStateFlow(false)
    val vinDiagRunning: StateFlow<Boolean> = _vinDiagRunning

    private var vinFetchJob: Job? = null
    private var profilePidJob: Job? = null

    init {
        viewModelScope.launch {
            repository.connectionState.collect { state ->
                when (state) {
                    is ConnectionState.Connecting -> {
                        vinFetchJob?.cancel()
                        profilePidJob?.cancel()
                        profilePidJob = null
                        vinRepository.clearCache()
                        repository.setVehicleIdentity(null)
                        _vinInfo.value = null
                        _vinLoading.value = false
                    }
                    is ConnectionState.Connected -> {
                        vinFetchJob?.cancel()
                        // Always read the newly connected car; never reuse a VIN
                        // cached for an earlier adapter/session.
                        vinRepository.clearCache()
                        repository.setVehicleIdentity(null)
                        _vinInfo.value = null
                        profilePidJob?.cancel()
                        profilePidJob = null
                        vinFetchJob = viewModelScope.launch {
                            _vinLoading.value = true
                            try {
                                applyVinInfo(vinRepository.fetchAndDecodeVin())
                            } finally {
                                _vinLoading.value = false
                            }
                        }
                    }
                    is ConnectionState.Disconnected -> {
                        vinFetchJob?.cancel()
                        profilePidJob?.cancel()
                        profilePidJob = null
                        repository.setVehicleIdentity(null)
                        _vinInfo.value = null
                        _vinLoading.value = false
                        vinRepository.clearCache()
                    }
                    else -> Unit
                }
            }
        }
        viewModelScope.launch { attemptAutoConnectToLastAdapter() }
    }

    fun onAdapterPresenceDetected() {
        autoConnectAttempted = false
        viewModelScope.launch { attemptAutoConnectToLastAdapter() }
    }

    private suspend fun attemptAutoConnectToLastAdapter() {
        if (autoConnectAttempted) return
        // BluetoothDevice access on Android 12+ requires the runtime CONNECT grant.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        val prefs = prefsRepository.userPreferences.first()
        val address = prefs.lastAdapterAddress?.takeIf { it.isNotBlank() } ?: return
        if (!prefs.autoConnectToLastAdapter || !scanner.isBluetoothEnabled) return
        if (repository.connectionState.value !is ConnectionState.Disconnected) return
        val device = scanner.getRemoteDevice(address) ?: return
        autoConnectAttempted = true
        runCatching {
            startForegroundService()
            repository.connect(
                BluetoothDeviceInfo(
                    name = prefs.lastAdapterName ?: "OBD adapter",
                    address = device.address,
                    isPaired = device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED,
                    isBle = prefs.lastAdapterIsBle,
                )
            )
        }
    }

    val customPids: StateFlow<List<CustomPidDefinition>> = customPidRepository.customPids
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isBluetoothEnabled: Boolean get() = scanner.isBluetoothEnabled

    fun getPairedDevices(): List<BluetoothDeviceInfo> = scanner.getPairedDevices()

    private val _bleDevices = MutableStateFlow<List<BluetoothDeviceInfo>>(emptyList())
    val bleDevices: StateFlow<List<BluetoothDeviceInfo>> = _bleDevices

    private val _isBleScanRunning = MutableStateFlow(false)
    val isBleScanRunning: StateFlow<Boolean> = _isBleScanRunning

    private val _bleScanError = MutableStateFlow<String?>(null)
    val bleScanError: StateFlow<String?> = _bleScanError

    private var bleScanJob: Job? = null
    @Volatile private var autoConnectAttempted = false

    fun startBleScan() {
        bleScanJob?.cancel()
        _bleScanError.value = null
        if (!scanner.isBluetoothEnabled) {
            _bleDevices.value = emptyList()
            _isBleScanRunning.value = false
            _bleScanError.value = "Bluetooth is turned off. Turn on Bluetooth and try again."
            return
        }
        bleScanJob = viewModelScope.launch {
            _bleDevices.value = emptyList()
            _isBleScanRunning.value = true
            try {
                scanner.startBleScan().collect { device ->
                    _bleDevices.value = (_bleDevices.value + device).distinctBy { it.address }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                _bleScanError.value = e.message
            } finally {
                _isBleScanRunning.value = false
            }
        }
    }

    fun stopBleScan() {
        bleScanJob?.cancel()
        bleScanJob = null
    }

    fun forgetBleDevice(address: String) {
        _bleDevices.value = _bleDevices.value.filter { it.address != address }
    }

    fun connect(device: BluetoothDeviceInfo) {
        viewModelScope.launch {
            startForegroundService()
            repository.connect(device)
        }
    }

    fun disconnect() {
        repository.disconnect()
    }

    suspend fun scanDTCs() = repository.scanDTCs()

    suspend fun clearDTCs() = repository.clearDTCs()

    fun setSpeedUnit(unit: SpeedUnit) {
        viewModelScope.launch { prefsRepository.setSpeedUnit(unit) }
    }

    fun setTemperatureUnit(unit: TemperatureUnit) {
        viewModelScope.launch { prefsRepository.setTemperatureUnit(unit) }
    }

    fun setPressureUnit(unit: PressureUnit) {
        viewModelScope.launch { prefsRepository.setPressureUnit(unit) }
    }

    fun setTorqueUnit(unit: TorqueUnit) {
        viewModelScope.launch { prefsRepository.setTorqueUnit(unit) }
    }

    fun setAirMassUnit(unit: AirMassUnit) {
        viewModelScope.launch { prefsRepository.setAirMassUnit(unit) }
    }

    fun setFuelEconomyUnit(unit: FuelEconomyUnit) {
        viewModelScope.launch { prefsRepository.setFuelEconomyUnit(unit) }
    }

    fun setAlertThresholds(thresholds: AlertThresholds) {
        viewModelScope.launch { prefsRepository.setAlertThresholds(thresholds) }
    }

    fun setKeepScreenOn(enabled: Boolean) {
        viewModelScope.launch { prefsRepository.setKeepScreenOn(enabled) }
    }

    fun setAutoConnectToLastAdapter(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepository.setAutoConnectToLastAdapter(enabled)
            if (enabled) attemptAutoConnectToLastAdapter()
        }
    }
    fun setAutoLaunchOnAdapterPresence(enabled: Boolean) {
        viewModelScope.launch { prefsRepository.setAutoLaunchOnAdapterPresence(enabled) }
    }

    fun setFuelPriceMode(mode: FuelPriceMode) {
        viewModelScope.launch { prefsRepository.setFuelPriceMode(mode) }
    }

    fun setManualFuelPrice(price: Float) {
        viewModelScope.launch { prefsRepository.setManualFuelPrice(price) }
    }

    fun setEiaApiKey(key: String) {
        viewModelScope.launch { prefsRepository.setEiaApiKey(key) }
    }

    private val _eiaRefreshing = MutableStateFlow(false)
    val eiaRefreshing: StateFlow<Boolean> = _eiaRefreshing

    fun refreshEiaPrice(apiKey: String) {
        if (apiKey.isBlank()) return
        viewModelScope.launch {
            _eiaRefreshing.value = true
            val price = eiaRepository.fetchRegularGasolinePriceUsdPerGallon(apiKey)
            if (price != null) prefsRepository.setEiaFuelPrice(price, System.currentTimeMillis())
            _eiaRefreshing.value = false
        }
    }

    fun fetchReadinessMonitors() {
        viewModelScope.launch { repository.fetchReadinessMonitors() }
    }

    fun fetchVin() {
        vinFetchJob?.cancel()
        vinFetchJob = viewModelScope.launch {
            vinRepository.clearCache()
            _vinLoading.value = true
            try {
                applyVinInfo(vinRepository.fetchAndDecodeVin())
            } finally {
                _vinLoading.value = false
            }
        }
    }

    private suspend fun applyVinInfo(info: VinInfo?) {
        _vinInfo.value = info
        repository.setVehicleIdentity(
            vin = info?.vin,
            make = info?.make.orEmpty(),
            model = info?.model.orEmpty(),
        )
        if (info != null && (info.vin.isNotBlank() || info.make.isNotBlank() || info.model.isNotBlank())) {
            sessionRepository.updateCurrentSessionMakeModel(info.make, info.model, info.vin)
        }
        profilePidJob?.cancel()
        profilePidJob = null
        if (info != null && info.vin.isNotBlank()) {
            vehicleDiscoveryRepository.recordScan(
                vin = info.vin,
                items = emptyList(),
                ecuCount = 0,
                make = info.make,
                model = info.model,
                year = info.year,
            )
            profilePidJob = viewModelScope.launch {
                repository.confirmedPids.collect { confirmed ->
                    val definitions = AllPidDefinitions.ALL.filter { it.command in confirmed }
                    val items = definitions.map { definition ->
                        VehicleDiscoveryItem(
                            key = "7DF:${definition.command}",
                            name = definition.name,
                            ecuAddress = "7DF",
                            category = definition.category.label,
                            known = true,
                            status = "Confirmed by normal live polling",
                        )
                    }
                    vehicleDiscoveryRepository.recordScan(
                        vin = info.vin,
                        items = items,
                        ecuCount = 0,
                        make = info.make,
                        model = info.model,
                        year = info.year,
                    )
                }
            }
        }
    }

    fun runVinDiagnostic() {
        viewModelScope.launch {
            _vinDiagnostic.value = null
            _vinDiagRunning.value = true
            try {
                _vinDiagnostic.value = vinRepository.runDiagnostic(cachedVin = _vinInfo.value?.vin)
            } finally {
                _vinDiagRunning.value = false
            }
        }
    }

    fun addCustomPid(definition: CustomPidDefinition) {
        viewModelScope.launch { customPidRepository.addPid(definition) }
    }

    fun removeCustomPid(id: String) {
        viewModelScope.launch { customPidRepository.removePid(id) }
    }

    fun dismissTripSummary() { repository.clearTripSummary() }

    private fun startForegroundService() {
        val intent = Intent(context, OBDForegroundService::class.java)
        context.startForegroundService(intent)
    }
}
