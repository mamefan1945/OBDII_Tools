package com.obdiitools.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import com.obdiitools.util.AppLogger
import com.obdiitools.obd.ELM327Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

internal fun shouldAbortBleInitialization(required: Boolean, response: List<String>): Boolean {
    val rejected = response.any { line ->
        val normalized = line.trim().uppercase()
        normalized == "?" || normalized.contains("ERROR") ||
            normalized.contains("UNABLE TO CONNECT")
    }
    return required && (rejected || response.isEmpty())
}

@SuppressLint("MissingPermission")
class ELM327BleConnection(
    private val context: Context,
    private val device: BluetoothDevice,
    private val onLinkStateChanged: ((String) -> Unit)? = null,
) : OBDConnection {

    private val rxChannel = Channel<ByteArray>(capacity = 256)
    private val writeAck = Semaphore(0)
    // Android permits only one outstanding GATT operation per connection. Serialize
    // every TX write and never reuse a connection after an ambiguous write timeout.
    private val gattWriteMutex = Mutex()
    @Volatile private var writeTransportFailed = false
    @Volatile private var lastNoResponseWriteAtMs = 0L
    // Released when CCCD write completes (or immediately if no CCCD needed)
    private val notifyReady = Semaphore(0)
    private val servicesReady = Semaphore(0)
    @Volatile private var initializationFailed = false
    @Volatile private var lastWriteStatus = BluetoothGatt.GATT_SUCCESS
    @Volatile private var lastGattStatus = BluetoothGatt.GATT_SUCCESS
    @Volatile private var lastGattNewState = BluetoothProfile.STATE_DISCONNECTED
    @Volatile private var lastGattDisconnectAtMs: Long? = null
    private var gatt: BluetoothGatt? = null
    @Volatile private var txChar: BluetoothGattCharacteristic? = null
    @Volatile private var rxChar: BluetoothGattCharacteristic? = null

    @Volatile private var connected = false
    @Volatile private var responseDesynchronized = false
    private val adapterCommandState = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val monitorNotificationCount = AtomicLong(0)
    private val monitorDroppedNotificationCount = AtomicLong(0)
    @Volatile private var _lastByteReceivedMs: Long = System.currentTimeMillis()
    override val lastByteReceivedMs: Long get() = _lastByteReceivedMs
    override fun resetActivityTimer() { _lastByteReceivedMs = System.currentTimeMillis() }

    companion object {
        private const val TAG = "ELM327BLE"

        private data class BleProfile(val serviceUuid: UUID, val txUuid: UUID, val rxUuid: UUID)

        // Known UART-over-BLE profiles tried in order.
        // txUuid = write to adapter; rxUuid = notifications from adapter (may be the same char).
        private val KNOWN_PROFILES = listOf(
            // HM-10 / CC2541 — bidirectional single char (FFE1 has both WRITE and NOTIFY)
            BleProfile(
                serviceUuid = UUID.fromString("0000FFE0-0000-1000-8000-00805F9B34FB"),
                txUuid      = UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB"),
                rxUuid      = UUID.fromString("0000FFE1-0000-1000-8000-00805F9B34FB"),
            ),
            // FFF0 profile — split: FFF2 write, FFF1 notify (e.g. Veepeak OBDCheck BLE+)
            BleProfile(
                serviceUuid = UUID.fromString("0000FFF0-0000-1000-8000-00805F9B34FB"),
                txUuid      = UUID.fromString("0000FFF2-0000-1000-8000-00805F9B34FB"),
                rxUuid      = UUID.fromString("0000FFF1-0000-1000-8000-00805F9B34FB"),
            ),
        )
        private val CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        // ATZ is deliberately absent: on HM-10/CC2541 adapters ATZ resets the ELM327 MCU
        // which can also reset the BLE radio, dropping the GATT connection.
        // We rely on ATE0 etc. to put the chip into a known state without a full reset.
        private data class InitCommand(val command: String, val required: Boolean)

        private val BLE_INIT_COMMANDS = listOf(
            InitCommand("ATE0", true),    // Echo off
            InitCommand("ATL0", true),    // Linefeeds off
            InitCommand("ATS0", true),    // Spaces off
            InitCommand("ATH0", true),    // Headers off
            InitCommand("ATAT2", false),  // Optional adaptive timing mode 2
            // BLE deliberately skips ATZ. Set the known functional engine ECU
            // response filter explicitly; bare ATCRA is rejected by some adapters
            // and can leave a stale physical-ECU filter active.
            InitCommand("ATCRA 7E8", false), // Engine ECU response filter
            InitCommand("ATFCSM0", false),// Optional: disable manual flow control
            InitCommand("ATNL", false),   // Optional normal-length message mode
            InitCommand("ATSH 7DF", true),// Functional OBD request header
            InitCommand("ATCAF1", true),  // Automatic CAN formatting
            InitCommand("ATST32", false), // Optional response timeout
            InitCommand("ATSP0", true),   // Auto select OBD protocol
        )
    }

    @Volatile private var writeNoResponse = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            // connectGatt() may deliver the first callback before its returned
            // BluetoothGatt has been assigned to this field. Accept that initial
            // callback, but reject callbacks from a superseded GATT instance.
            val activeGatt = this@ELM327BleConnection.gatt
            if (activeGatt != null && activeGatt !== gatt) {
                AppLogger.w(TAG, "Ignoring stale GATT connection callback status=$status newState=$newState")
                return
            }
            // Android can deliver the first callback before connectGatt() returns.
            // Adopt that exact GATT instance so the immediately following
            // onServicesDiscovered callback is not mistaken for a stale callback.
            if (activeGatt == null) {
                this@ELM327BleConnection.gatt = gatt
                AppLogger.d(TAG, "Adopted initial GATT instance from early connection callback")
            }
            lastGattStatus = status
            lastGattNewState = newState
            AppLogger.w(TAG, "GATT state change status=$status newState=$newState")
            connected = status == BluetoothGatt.GATT_SUCCESS &&
                newState == BluetoothProfile.STATE_CONNECTED
            if (!connected) {
                lastGattDisconnectAtMs = System.currentTimeMillis()
                AppLogger.e(TAG, "BLE link lost: status=$status newState=$newState; notifications=${monitorNotificationCount.get()}; dropped=${monitorDroppedNotificationCount.get()}")
            }
            val linkDetail = "status=$status; newState=$newState; connected=$connected; " +
                "disconnect_at_ms=${lastGattDisconnectAtMs ?: "none"}; " +
                "notifications=${monitorNotificationCount.get()}; dropped=${monitorDroppedNotificationCount.get()}"
            runCatching { onLinkStateChanged?.invoke(linkDetail) }
            if (connected) {
                if (!gatt.discoverServices()) {
                    initializationFailed = true
                    servicesReady.release()
                }
            } else {
                initializationFailed = true
                servicesReady.release()
                notifyReady.release()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (this@ELM327BleConnection.gatt !== gatt || !connected) {
                AppLogger.w(TAG, "Ignoring stale GATT services callback status=$status")
                return
            }
            AppLogger.d(TAG, "onServicesDiscovered status=$status services=${gatt.services.map { it.uuid }}")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                initializationFailed = true
                servicesReady.release()
                notifyReady.release()
                return
            }

            // Try known profiles first (supports split TX/RX), then fall back to auto-detect.
            val (txC, rxC) = KNOWN_PROFILES.firstNotNullOfOrNull { profile ->
                val svc = gatt.getService(profile.serviceUuid) ?: return@firstNotNullOfOrNull null
                val tx  = svc.getCharacteristic(profile.txUuid)  ?: return@firstNotNullOfOrNull null
                val rx  = svc.getCharacteristic(profile.rxUuid)  ?: return@firstNotNullOfOrNull null
                tx to rx
            } ?: run {
                // Auto-detect: find a single characteristic with both write and notify.
                val bidirectional = gatt.services.firstNotNullOfOrNull { svc ->
                    svc.characteristics.firstOrNull { c ->
                        val p = c.properties
                        (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 ||
                         p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) &&
                         p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
                    }
                } ?: run {
                    AppLogger.w(TAG, "No suitable characteristic found — services: ${gatt.services.map { svc -> svc.uuid to svc.characteristics.map { it.uuid to it.properties } }}")
                    initializationFailed = true
                    servicesReady.release()
                    notifyReady.release()
                    return
                }
                bidirectional to bidirectional
            }

            writeNoResponse = txC.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0 &&
                              txC.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
            txChar = txC
            rxChar = rxC
            AppLogger.d(TAG, "Using tx=${txC.uuid} rx=${rxC.uuid} writeNoResponse=$writeNoResponse tx.properties=${txC.properties} rx.properties=${rxC.properties}")

            if (!gatt.setCharacteristicNotification(rxC, true)) {
                initializationFailed = true
                servicesReady.release()
                notifyReady.release()
                return
            }

            // Write CCCD on the RX characteristic immediately — don't wait for MTU.
            val descriptor = rxC.getDescriptor(CCCD_UUID)
            if (descriptor != null) {
                AppLogger.d(TAG, "Writing CCCD ENABLE_NOTIFICATION_VALUE")
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
                if (!started) {
                    initializationFailed = true
                    notifyReady.release()
                }
                // notifyReady released in onDescriptorWrite
            } else {
                AppLogger.d(TAG, "No CCCD descriptor — peripheral auto-notifies")
                notifyReady.release()
            }
            servicesReady.release()
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (this@ELM327BleConnection.gatt !== gatt || descriptor.uuid != CCCD_UUID ||
                descriptor.characteristic.uuid != rxChar?.uuid) {
                AppLogger.w(TAG, "Ignoring stale/unrelated GATT descriptor callback")
                return
            }
            AppLogger.d(TAG, "onDescriptorWrite status=$status descriptor=${descriptor.uuid}")
            if (status != BluetoothGatt.GATT_SUCCESS) initializationFailed = true
            notifyReady.release()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (this@ELM327BleConnection.gatt !== gatt || characteristic.uuid != txChar?.uuid) {
                AppLogger.w(TAG, "Ignoring stale/unrelated GATT write callback")
                return
            }
            lastWriteStatus = status
            writeAck.release()
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (this@ELM327BleConnection.gatt !== gatt || !connected ||
                characteristic.uuid != rxChar?.uuid) return
            @Suppress("DEPRECATION")
            val bytes = characteristic.value
            AppLogger.v(TAG, "onCharacteristicChanged (deprecated) ${bytes?.size ?: 0} bytes")
            if (bytes != null) {
                monitorNotificationCount.incrementAndGet()
                if (rxChannel.trySend(bytes.copyOf()).isFailure) monitorDroppedNotificationCount.incrementAndGet()
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (this@ELM327BleConnection.gatt !== gatt || !connected ||
                characteristic.uuid != rxChar?.uuid) return
            AppLogger.v(TAG, "onCharacteristicChanged ${value.size} bytes: ${value.take(20).map { it.toInt().toChar() }.joinToString("")}")
            monitorNotificationCount.incrementAndGet()
            if (rxChannel.trySend(value.copyOf()).isFailure) monitorDroppedNotificationCount.incrementAndGet()
        }
    }

    override val isConnected: Boolean get() = connected && gatt != null && !writeTransportFailed
    override val transportStatusDescription: String
        get() = "gattConnected=$connected; gattPresent=${gatt != null}; writeTransportFailed=$writeTransportFailed; " +
            "lastGattStatus=$lastGattStatus; lastGattNewState=$lastGattNewState; " +
            "lastGattDisconnectAtMs=${lastGattDisconnectAtMs ?: "none"}; " +
            "notifications=${monitorNotificationCount.get()}; dropped=${monitorDroppedNotificationCount.get()}"

    override suspend fun initialize(): Boolean {
        gatt = device.connectGatt(context, false, callback)

        // Service discovery and notification subscription must succeed before any command.
        val servicesDiscovered = servicesReady.tryAcquire(8000, TimeUnit.MILLISECONDS)
        if (!servicesDiscovered || initializationFailed || !isConnected || txChar == null) {
            AppLogger.w(TAG, "BLE service discovery failed or timed out")
            close()
            return false
        }
        val cccReady = notifyReady.tryAcquire(3000, TimeUnit.MILLISECONDS)
        if (!cccReady || initializationFailed) {
            AppLogger.w(TAG, "BLE notification subscription failed or timed out")
            close()
            return false
        }
        AppLogger.d(TAG, "BLE services and notifications ready; recovering ELM command mode")

        // A previous ATMA monitor or interrupted transaction can leave the ELM
        // parser outside command mode even though GATT is connected. A bare CR
        // terminates monitor mode and requests a fresh prompt without resetting
        // the ELM MCU (ATZ can drop the BLE radio on these adapters).
        drainRxChannel()
        var promptRecovered = false
        var recoveryError: String? = null
        repeat(2) { attempt ->
            if (!promptRecovered) {
                try {
                    sendRaw("")
                    val recoveryLines = readResponseLines(1800)
                    AppLogger.i(TAG, "BLE command-mode recovery attempt=${attempt + 1} response=$recoveryLines")
                    promptRecovered = true
                } catch (error: java.io.IOException) {
                    recoveryError = error.message
                    AppLogger.w(TAG, "BLE command-mode recovery attempt=${attempt + 1} failed: ${error.message}")
                    responseDesynchronized = false
                    drainRxChannel()
                }
            }
        }
        if (!promptRecovered) {
            AppLogger.e(TAG, "BLE adapter did not return to ELM command mode: $recoveryError")
            return false
        }

        // Configure the ELM327 — ATZ is intentionally skipped (see BLE_INIT_COMMANDS).
        // Reject explicit adapter errors rather than silently proceeding with an
        // unknown configuration; retain each reply in logcat for diagnosis.
        for (initCommand in BLE_INIT_COMMANDS) {
            val cmd = initCommand.command
            sendRaw(cmd)
            val response = readResponseLines(1800)
            AppLogger.d(TAG, "BLE init $cmd -> $response")
            val rejected = response.any { line ->
                val normalized = line.trim().uppercase()
                normalized == "?" || normalized.contains("ERROR") ||
                    normalized.contains("UNABLE TO CONNECT")
            }
            if (shouldAbortBleInitialization(initCommand.required, response)) {
                val reason = if (rejected) "adapter rejected command" else "no adapter response"
                AppLogger.e(TAG, "BLE initialization failed: $reason for $cmd; response=$response")
                return false
            }
            if (!initCommand.required && (rejected || response.isEmpty())) {
                AppLogger.w(TAG, "BLE adapter does not support optional setup command $cmd; continuing. response=$response")
            }
        }

        // Force OBD protocol detection now (ATSP0 auto-selects on the first OBD request).
        AppLogger.d(TAG, "Sending OBD wake-up probe (0100)…")
        sendRaw("0100")
        val probeLines = readResponseLines(5000)
        AppLogger.d(TAG, "OBD probe response: $probeLines")

        return true
    }

    override suspend fun recoverCommandMode(): Boolean = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext false
        return@withContext try {
            // A command timeout does not prove that GATT disconnected. Send a bare
            // carriage return to terminate any unfinished ELM response and wait for
            // the prompt before allowing another request.
            sendRaw("")
            val lines = readResponseLines(2500)
            responseDesynchronized = false
            AppLogger.w(TAG, "Recovered ELM command mode after incomplete transaction; response=$lines")
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.e(TAG, "ELM command-mode recovery failed; gattConnected=$isConnected: ${error.message}")
            false
        }
    }

    override suspend fun query(command: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        prepareForCommand()
        sendRaw(command)
        firstUsefulResponse(readResponseLines(timeoutMs))
    }

    override suspend fun queryLines(command: String, timeoutMs: Long): List<String> = withContext(Dispatchers.IO) {
        prepareForCommand()
        sendRaw(command)
        readResponseLines(timeoutMs)
    }

    override suspend fun queryUds(ecuAddress: String, did: String): String = withContext(Dispatchers.IO) {
        var routingChanged = false
        try {
            prepareForCommand()
            // Match the receive filter to the physical ECU response ID. BLE
            // initialization defaults to 7E8, which otherwise drops Mazda 768.
            ELM327Protocol.udsResponseAddress(ecuAddress)?.let { responseAddress ->
                routingChanged = true
                sendRaw("ATCRA $responseAddress")
                readResponseLines(1000)
            }
            routingChanged = true
            sendRaw("ATSH $ecuAddress")
            readResponseLines(1000)
            sendRaw("22$did")
            // Preserve indexed continuation lines for the UDS parser.
            readResponseLines(3000).joinToString("\n")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            if (routingChanged) withContext(NonCancellable) {
                runCatching {
                    if (isConnected) {
                        prepareForCommand()
                        sendRaw("ATCRA 7E8")
                        readResponseLines(1000)
                        sendRaw("ATSH 7DF")
                        readResponseLines(1000)
                    }
                }
            }
        }
    }
    override suspend fun pingEcu(address: String): String = withContext(Dispatchers.IO) {
        var headerChanged = false
        suspend fun readOptionalEcuResponse(timeoutMs: Long): List<String> {
            return try {
                readResponseLines(timeoutMs)
            } catch (error: java.io.IOException) {
                // No reply from an unpopulated ECU address is expected during a sweep.
                // Re-synchronize the ELM prompt and continue with the standard OBD probe.
                if (!isConnected || !recoverCommandMode()) throw error
                emptyList()
            }
        }
        try {
            prepareForCommand()
            sendRaw("ATSH $address")
            headerChanged = true
            readResponseLines(1000)
            sendRaw("1001")
            val udsLines = readOptionalEcuResponse(900)
            val udsResponse = udsLines.joinToString("\n")
            val udsEvidence = udsLines.any { line ->
                val frame = line.replace(Regex("(?i)^[0-9A-F]:"), "")
                    .filterNot { it.isWhitespace() }.uppercase()
                frame.startsWith("5001") || frame.startsWith("7F10")
            }
            if (udsEvidence) {
                udsResponse
            } else {
                sendRaw("0100")
                readOptionalEcuResponse(1500).joinToString("\n")
            }
        } finally {
            if (headerChanged) withContext(NonCancellable) {
                runCatching {
                    if (isConnected) {
                        prepareForCommand()
                        sendRaw("ATSH 7DF")
                        readResponseLines(1000)
                    }
                }
            }
        }
    }

    override suspend fun queryFreezeFrame(pid: String): String = withContext(Dispatchers.IO) {
        val pidByte = pid.takeLast(2)
        prepareForCommand()
        sendRaw("02${pidByte}00")
        readResponseLines(1000).firstOrNull { it.uppercase().startsWith("42") } ?: ""
    }

    override suspend fun querySupportedPids(): Set<String> = withContext(Dispatchers.IO) {
        val supported = mutableSetOf<String>()
        for (group in listOf("00", "20", "40", "60", "80", "A0", "C0", "E0")) {
            val parsed = ELM327Protocol.parseSupportedPidGroup(
                mode = "01",
                group = group,
                rawLines = queryLines("01$group", 1200),
            ) ?: break
            supported += parsed.pids
            if (!parsed.hasNextGroup) break
        }
        supported
    }

    override fun canMonitorFlow(filter: CanMonitorFilter?): Flow<String> = flow {
        val sb = StringBuilder()
        val recentAdapterLines = ArrayDeque<String>()
        val notificationStart = monitorNotificationCount.get()
        val droppedStart = monitorDroppedNotificationCount.get()
        var adapterIdentity = "<not queried>"
        var activeProtocol = "<not queried>"
        val policy = AtmaRestartPolicy()
        try {
            adapterIdentity = readMonitorAtCommand("ATI")
            activeProtocol = readMonitorAtCommand("ATDPN")
            AppLogger.i(TAG, "CAN monitor adapter=$adapterIdentity protocol=$activeProtocol")

            while (currentCoroutineContext().isActive) {
                prepareForCommand()
                // Normal polling / Mode 21 probes leave a CAN receive filter
                // active (ATCRA 7E8 / 760), suppressing all periodic broadcast
                // frames in ATMA. Force 11-bit 500k CAN and zero the CAN
                // filter/mask (accept all IDs); bare ATCRA is rejected by some
                // BLE adapters, so it is not used to clear filtering. Re-apply
                // on every restart: a bail-out may drop filter/protocol.
                for (command in listOf("ATSP6") + (filter?.setupCommands() ?: listOf("ATCF 000", "ATCM 000")) + listOf("ATS1", "ATH1")) {
                    sendRaw(command)
                    val setupResponse = readResponseLines(800)
                    AppLogger.i(
                        TAG,
                        "CAN monitor setup $command -> " +
                            setupResponse.joinToString("|").ifBlank { "<no response>" },
                    )
                }
                sendRaw("ATMA")
                var framesSinceStart = 0
                var stopReason: String? = null
                while (currentCoroutineContext().isActive && stopReason == null) {
                    try {
                        val bytes = withTimeout(200) { rxChannel.receive() }
                        for (b in bytes) {
                            val c = b.toInt().toChar()
                            when {
                                c == '\n' || c == '\r' -> {
                                    val line = sb.toString().trim()
                                    if (line.isNotBlank() && !line.startsWith(">")) {
                                        val upper = line.uppercase()
                                        if (upper.contains("BUFFER FULL") || upper == "STOPPED") {
                                            recentAdapterLines.addLast(line)
                                            while (recentAdapterLines.size > 6) recentAdapterLines.removeFirst()
                                        } else {
                                            if (!line.matches(Regex("(?i)^[0-9A-F]{3,8}(?:\\s+[0-9A-F]{2}){1,8}$"))) {
                                                recentAdapterLines.addLast(line)
                                                while (recentAdapterLines.size > 6) recentAdapterLines.removeFirst()
                                            } else {
                                                framesSinceStart++
                                            }
                                            emit(line)
                                        }
                                    }
                                    sb.clear()
                                }
                                c == '>' -> {
                                    sb.clear()
                                    stopReason = recentAdapterLines.lastOrNull()
                                        ?.takeIf { it.uppercase().contains("BUFFER FULL") || it.uppercase() == "STOPPED" }
                                        ?: "adapter returned to command prompt"
                                }
                                else -> sb.append(c)
                            }
                        }
                    } catch (_: TimeoutCancellationException) { /* no data in 200ms, continue */ }
                    catch (_: ClosedReceiveChannelException) {
                        throw java.io.IOException(
                            "BLE receive channel closed during ATMA; restarts=${policy.restartCount}; " +
                                "adapter=$adapterIdentity; protocol=$activeProtocol"
                        )
                    }
                }
                if (!currentCoroutineContext().isActive) break
                val reason = stopReason ?: break
                if (!policy.onStreamStopped(framesSinceStart)) {
                    val notifications = monitorNotificationCount.get() - notificationStart
                    val dropped = monitorDroppedNotificationCount.get() - droppedStart
                    val adapterText = recentAdapterLines.joinToString("|").ifBlank { "<none>" }
                    responseDesynchronized = false
                    throw java.io.IOException(
                        "ATMA stopped repeatedly with no frames; restarts=${policy.restartCount}; " +
                            "last stop: $reason; adapter=$adapterIdentity; protocol=$activeProtocol; " +
                            "BLE notifications=$notifications; dropped=$dropped; " +
                            "recent_adapter_text=$adapterText"
                    )
                }
                responseDesynchronized = false
                emit(atmaRestartStatusLine(policy.restartCount, reason))
                delay(250)
            }
        } finally {
            // Do not attempt adapter-state restoration after an unexpected disconnect.
            if (isConnected) {
                runCatching {
                    sendRaw("\r")
                    readResponseLines(1800)
                    // Restore functional OBD state so polling resumes with
                    // the engine response filter, functional header, auto
                    // flow control/protocol, and normal formatting.
                    for (command in listOf(
                        "ATCRA 7E8", "ATFCSM0", "ATSH 7DF", "ATSP0", "ATCAF1", "ATH0", "ATS0",
                    )) {
                        sendRaw(command)
                        readResponseLines(800)
                    }
                }
            }
        }
    }

    private suspend fun readMonitorAtCommand(command: String): String {
        prepareForCommand()
        sendRaw(command)
        val response = readResponseLines(1200)
        return response.joinToString("|").ifBlank { "<no response>" }
    }

    override fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        txChar = null
        rxChar = null
        connected = false
        responseDesynchronized = false
        rxChannel.close()
    }


    private fun firstUsefulResponse(lines: List<String>): String =
        lines.firstOrNull { line ->
            val normalized = line.filterNot { it.isWhitespace() }.uppercase()
            normalized.isNotEmpty() &&
                !normalized.startsWith("SEARCHING") &&
                !normalized.startsWith("BUSINIT") &&
                normalized != "OK"
        } ?: ""

    private suspend fun sendRaw(command: String) = gattWriteMutex.withLock {
        val char = txChar ?: throw java.io.IOException("BLE transmit characteristic is unavailable")
        val activeGatt = gatt ?: throw java.io.IOException("BLE GATT connection is closed")
        if (!connected || writeTransportFailed) throw java.io.IOException("BLE adapter is disconnected or its GATT write channel is unusable; $transportStatusDescription")
        val bytes = "$command\r".toByteArray(Charsets.UTF_8)

        if (writeNoResponse) {
            // Android can transiently reject a GATT write while its internal
            // operation queue is busy. A false/non-success start result means
            // the write was not queued, so retrying is safe; never retry a write
            // that was accepted by Android because its delivery would be ambiguous.
            val started = startCharacteristicWriteWithRetry(
                activeGatt, char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            )
            if (!started) {
                writeTransportFailed = true
                throw java.io.IOException(
                    "BLE write was rejected by the platform after bounded retries; GATT write channel marked unusable; " +
                        "gattConnected=$connected; $transportStatusDescription"
                )
            }
            // WRITE_TYPE_NO_RESPONSE has no completion acknowledgement. Give Android's
            // single-operation GATT queue time to drain before accepting another TX.
            val now = System.currentTimeMillis()
            val remaining = 50L - (now - lastNoResponseWriteAtMs)
            if (lastNoResponseWriteAtMs != 0L && remaining > 0L) delay(remaining)
            lastNoResponseWriteAtMs = System.currentTimeMillis()
            recordAdapterCommand(command)
            return@withLock
        }

        writeAck.drainPermits()
        lastWriteStatus = BluetoothGatt.GATT_SUCCESS
        val started = startCharacteristicWriteWithRetry(
            activeGatt, char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        )
        if (!started) {
            writeTransportFailed = true
            throw java.io.IOException(
                "BLE write-with-response was rejected by the platform after bounded retries; GATT write channel marked unusable; " +
                    "gattConnected=$connected; $transportStatusDescription"
            )
        }
        if (!writeAck.tryAcquire(1000, TimeUnit.MILLISECONDS)) {
            // The platform accepted the operation but never acknowledged it. Its
            // completion is now ambiguous; do not drain/reuse the semaphore or send
            // another command on this GATT instance (a late callback could ack the wrong write).
            writeTransportFailed = true
            throw java.io.IOException(
                "BLE characteristic write timed out; GATT write channel marked unusable; $transportStatusDescription"
            )
        }
        if (lastWriteStatus != BluetoothGatt.GATT_SUCCESS) {
            throw java.io.IOException("BLE characteristic write failed with status $lastWriteStatus")
        }
        recordAdapterCommand(command)
    }

    private fun startCharacteristicWriteWithRetry(
        activeGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        bytes: ByteArray,
        writeType: Int,
    ): Boolean {
        val retryDelaysMs = longArrayOf(40L, 100L, 200L)
        for (attempt in 0..retryDelaysMs.size) {
            if (!connected || writeTransportFailed || gatt !== activeGatt) return false
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activeGatt.writeCharacteristic(
                    characteristic,
                    bytes,
                    writeType,
                ) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = bytes
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                activeGatt.writeCharacteristic(characteristic)
            }
            if (started) return true
            if (attempt < retryDelaysMs.size) {
                AppLogger.w(TAG, "Android rejected BLE write start; retry ${attempt + 1}/${retryDelaysMs.size}")
                try {
                    Thread.sleep(retryDelaysMs[attempt])
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    /**
     * Keep an observable shadow of commands that alter ELM state. This records the last
     * successfully transmitted setting; it is diagnostic state, not proof of ECU acceptance.
     */
    private fun recordAdapterCommand(command: String) {
        val normalized = command.replace(" ", "").uppercase()
        val key = when {
            normalized.startsWith("ATSH") -> "header"
            normalized.startsWith("ATCRA") -> "receiveAddress"
            normalized.startsWith("ATCM") -> "canMask"
            normalized.startsWith("ATFCSH") -> "flowControlHeader"
            normalized.startsWith("ATFCSD") -> "flowControlData"
            normalized.startsWith("ATFCSM") -> "flowControlMode"
            normalized.startsWith("ATCFC") -> "flowControl"
            normalized.startsWith("ATCF") -> "canFilter"
            normalized.startsWith("ATSP") -> "protocol"
            normalized.startsWith("ATCAF") -> "canAutoFormat"
            normalized.startsWith("ATH") -> "headers"
            normalized.startsWith("ATS") -> "spaces"
            normalized.startsWith("ATL") -> "linefeeds"
            normalized.startsWith("ATE") -> "echo"
            else -> null
        } ?: return
        adapterCommandState[key] = normalized
        AppLogger.v(TAG, "ELM state command: $key=$normalized; state=$adapterCommandState")
    }

    /**
     * If a previous request timed out before the ELM prompt, finish consuming that response
     * before sending another command. Never discard an unfinished response as ordinary noise.
     */
    private suspend fun prepareForCommand() {
        if (!responseDesynchronized) {
            drainRxChannel()
            return
        }

        AppLogger.w(TAG, "ELM response stream desynchronized; waiting for previous prompt; state=$adapterCommandState")
        try {
            // The original response may simply have been delayed. Consume it if its
            // prompt arrives before sending another command.
            readResponseLines(1800)
            AppLogger.i(TAG, "Previous ELM response completed; state=$adapterCommandState")
            return
        } catch (drainError: java.io.IOException) {
            // A timed-out ECU response often never produces a prompt. A bare CR
            // terminates the unfinished command and asks the ELM for a fresh prompt.
            // Do this before the next command or stale bytes can poison every request.
            AppLogger.w(TAG, "Previous ELM response did not complete; attempting command-mode recovery: ${drainError.message}")
            if (!recoverCommandMode()) {
                throw java.io.IOException(
                    "ELM command stream remains desynchronized; command-mode recovery failed; $transportStatusDescription",
                    drainError,
                )
            }
            AppLogger.i(TAG, "ELM command mode recovered; state=$adapterCommandState")
        }
    }

    /**
     * Reads one complete ELM transaction. The first byte may use the full command timeout;
     * after data starts, each fragment extends an idle deadline, bounded by a hard deadline.
     */
    private fun readResponseLines(timeoutMs: Long): List<String> = try {
        ElmResponseReader(
            isConnected = { isConnected },
            readChunk = { rxChannel.tryReceive().getOrNull() },
            onActivity = { _lastByteReceivedMs = System.currentTimeMillis() },
            droppedChunkCount = { monitorDroppedNotificationCount.get() },
        ).read(timeoutMs).also {
            responseDesynchronized = false
        }
    } catch (e: ElmIncompleteResponseException) {
        responseDesynchronized = true
        val dropped = monitorDroppedNotificationCount.get()
        // Keep the typed timeout and its partial ELM lines intact so the CVT
        // poller can distinguish a short response from NODATA/framing errors.
        throw ElmIncompleteResponseException(
            "${e.message}; BLE notifications=${monitorNotificationCount.get()}; " +
                "dropped_total=$dropped; state=$adapterCommandState; $transportStatusDescription",
            e.partialLines,
        )
    } catch (e: java.io.IOException) {
        responseDesynchronized = true
        val dropped = monitorDroppedNotificationCount.get()
        throw java.io.IOException(
            "${e.message}; BLE notifications=${monitorNotificationCount.get()}; " +
                "dropped_total=$dropped; state=$adapterCommandState; $transportStatusDescription",
            e
        )
    }

    private fun drainRxChannel() {
        while (rxChannel.tryReceive().isSuccess) { /* drain */ }
    }
}
