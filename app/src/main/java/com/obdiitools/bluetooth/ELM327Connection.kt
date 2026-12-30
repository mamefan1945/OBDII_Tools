package com.obdiitools.bluetooth

import android.bluetooth.BluetoothSocket
import com.obdiitools.obd.ELM327Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream

private val FRAME_LINE_REGEX = Regex("(?i)^[0-9A-F]{3,8}(?:\\s+[0-9A-F]{2}){1,8}$")

class ELM327Connection(private val socket: BluetoothSocket) : OBDConnection {

    private val outputStream: OutputStream = socket.outputStream
    private val inputStream: InputStream   = socket.inputStream

    @Volatile private var _lastByteReceivedMs: Long = System.currentTimeMillis()
    @Volatile private var responseDesynchronized = false
    @Volatile private var socketClosed = false
    @Volatile private var _initializationFailureDescription: String? = null
    override val initializationFailureDescription: String? get() = _initializationFailureDescription
    override val lastByteReceivedMs: Long get() = _lastByteReceivedMs
    override fun resetActivityTimer() { _lastByteReceivedMs = System.currentTimeMillis() }

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        try {
            for (cmd in ELM327Protocol.INIT_COMMANDS) {
                sendRaw(cmd)
                // Consume each command through its own prompt; never let delayed setup
                // output bleed into the next command or the first live PID request.
                val response = readResponseLines(if (cmd == "ATZ") 4000L else 1500L)
                val failure = response.firstOrNull { line ->
                    val normalized = line.trim().uppercase()
                    normalized == "?" || normalized.contains("ERROR") ||
                        normalized.contains("UNABLE TO CONNECT")
                }
                if (failure != null) {
                    _initializationFailureDescription = "Command $cmd returned: ${failure.take(160)}"
                    android.util.Log.e("ELM327Connection", "Initialization failed: ${_initializationFailureDescription}; response=${response.joinToString(" | ").take(400)}")
                    return@withContext false
                }
                android.util.Log.d("ELM327Connection", "Initialization command $cmd response: ${response.joinToString(" | ").take(200)}")
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            _initializationFailureDescription = "${e.javaClass.simpleName}: ${e.message.orEmpty().take(200)}"
            android.util.Log.e("ELM327Connection", "Initialization threw: ${_initializationFailureDescription}", e)
            false
        }
    }

    override suspend fun recoverCommandMode(): Boolean = withContext(Dispatchers.IO) {
        if (!isConnected) return@withContext false
        try {
            sendRaw("")
            readResponseLines(2500)
            responseDesynchronized = false
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            false
        }
    }

    override suspend fun query(command: String, timeoutMs: Long): String = withContext(Dispatchers.IO) {
        try {
            prepareForCommand()
            sendRaw(command)
            firstUsefulResponse(readResponseLines(timeoutMs))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            throw e  // let polling loop detect disconnection
        } catch (e: Exception) {
            ""
        }
    }

    override suspend fun queryLines(command: String, timeoutMs: Long): List<String> = withContext(Dispatchers.IO) {
        try {
            prepareForCommand()
            sendRaw(command)
            readResponseLines(timeoutMs)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            throw e  // let polling loop detect disconnection
        } catch (e: Exception) {
            emptyList()
        }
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
            // UDS Mode 22: ReadDataByIdentifier — 3000 ms allows multi-frame reassembly.
            sendRaw("22$did")
            readResponseLines(timeoutMs = 3000).joinToString("\n")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            throw e
        } catch (_: Exception) {
            ""
        } finally {
            if (routingChanged) withContext(NonCancellable) {
                runCatching {
                    prepareForCommand()
                    sendRaw("ATCRA 7E8")
                    readResponseLines(1000)
                    sendRaw("ATSH 7DF")
                    readResponseLines(1000)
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
                // An ECU that does not implement UDS/OBD is a normal empty scan result.
                // Recover the ELM prompt before trying the next service/address; only
                // abort the scan if the adapter itself cannot recover.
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
            val udsLines = readOptionalEcuResponse(600)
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
                readOptionalEcuResponse(1000).joinToString("\n")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            throw e
        } catch (e: Exception) {
            ""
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
        try {
            prepareForCommand()
            val pidByte = pid.takeLast(2)
            sendRaw("02${pidByte}00")
            readResponseLines(timeoutMs = 1000)
                .firstOrNull { it.uppercase().startsWith("42") } ?: ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: java.io.IOException) {
            throw e
        } catch (e: Exception) {
            ""
        }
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

    /**
     * Streams raw CAN frames via ELM327 ATMA (Monitor All).
     * Normal polling and Nissan Mode 21 probes leave a CAN receive filter
     * active (ATCRA 7E8 / 760), which suppresses every periodic broadcast
     * frame in monitor mode. Force 11-bit 500k CAN and zero the CAN
     * filter/mask (accept all IDs) before ATMA; bare ATCRA is rejected by
     * some adapters, so it is not used to clear filtering. Headers/spaces
     * are enabled for parseable output. Cancelled when the collecting
     * coroutine is cancelled; functional OBD adapter state is restored in
     * finally so subsequent polling is unaffected.
     */
    override fun canMonitorFlow(filter: CanMonitorFilter?): Flow<String> = flow {
        val policy = AtmaRestartPolicy()
        val sb = StringBuilder()
        try {
            while (currentCoroutineContext().isActive) {
                // (Re-)apply monitor setup every start: a clone adapter that
                // bailed out of ATMA may also have dropped filter/protocol.
                for (command in listOf("ATSP6") + (filter?.setupCommands() ?: listOf("ATCF 000", "ATCM 000")) + listOf("ATS1", "ATH1")) {
                    sendRaw(command)
                    Thread.sleep(100)
                    drainInput()
                }
                sendRaw("ATMA")
                var framesSinceStart = 0
                var stopReason: String? = null
                var lastAdapterLine = ""
                while (currentCoroutineContext().isActive && stopReason == null) {
                    if (inputStream.available() > 0) {
                        val b = inputStream.read()
                        if (b == -1) throw java.io.IOException(
                            "Adapter input stream closed (EOF) during ATMA; " +
                                "restarts=${policy.restartCount}; last_adapter_text=$lastAdapterLine"
                        )
                        val c = b.toChar()
                        when {
                            c == '\n' || c == '\r' -> {
                                val line = sb.toString().trim()
                                if (line.isNotBlank() && !line.startsWith(">")) {
                                    val upper = line.uppercase()
                                    if (upper.contains("BUFFER FULL") || upper == "STOPPED") {
                                        // Prompt follows; wait for it, then restart.
                                        lastAdapterLine = line
                                    } else {
                                        emit(line)
                                        if (line.matches(FRAME_LINE_REGEX)) framesSinceStart++
                                    }
                                }
                                sb.clear()
                            }
                            c == '>' -> {
                                sb.clear()
                                stopReason = lastAdapterLine.ifBlank { "adapter returned to command prompt" }
                            }
                            else -> sb.append(c)
                        }
                    } else {
                        delay(5)
                    }
                }
                if (!currentCoroutineContext().isActive) break
                val reason = stopReason ?: break
                if (!policy.onStreamStopped(framesSinceStart)) {
                    throw java.io.IOException(
                        "ATMA stopped repeatedly with no frames; restarts=${policy.restartCount}; " +
                            "last stop: $reason"
                    )
                }
                emit(atmaRestartStatusLine(policy.restartCount, reason))
                delay(250)
            }
        } finally {
            runCatching {
                // Any byte stops ATMA
                outputStream.write('\r'.code)
                outputStream.flush()
                Thread.sleep(400)
                drainInput()
                // Restore functional OBD state: engine response filter,
                // functional header, auto flow control/protocol, formatting.
                for (command in listOf(
                    "ATCRA 7E8", "ATFCSM0", "ATSH 7DF", "ATSP0", "ATCAF1", "ATH0", "ATS0",
                )) {
                    sendRaw(command)
                    Thread.sleep(100)
                    drainInput()
                }
            }
        }
    }.flowOn(Dispatchers.IO)


    private fun firstUsefulResponse(lines: List<String>): String =
        lines.firstOrNull { line ->
            val normalized = line.filterNot { it.isWhitespace() }.uppercase()
            normalized.isNotEmpty() &&
                !normalized.startsWith("SEARCHING") &&
                !normalized.startsWith("BUSINIT") &&
                normalized != "OK"
        } ?: ""

    private fun sendRaw(command: String) {
        outputStream.write("$command\r".toByteArray(Charsets.UTF_8))
        outputStream.flush()
    }

    private fun readResponseLines(timeoutMs: Long): List<String> = try {
        ElmResponseReader(
            isConnected = { isConnected },
            readChunk = {
                val available = inputStream.available()
                if (available <= 0) null else {
                    val buffer = ByteArray(minOf(available, 1024))
                    val count = inputStream.read(buffer)
                    when {
                        count < 0 -> throw java.io.IOException("Adapter input stream closed (EOF)")
                        count == 0 -> null
                        else -> buffer.copyOf(count)
                    }
                }
            },
            onActivity = { _lastByteReceivedMs = System.currentTimeMillis() },
        ).read(timeoutMs).also {
            responseDesynchronized = false
        }
    } catch (e: java.io.IOException) {
        responseDesynchronized = true
        throw e
    }

    /** Finish a timed-out response or explicitly recover the ELM prompt before issuing another command. */
    private suspend fun prepareForCommand() {
        if (!responseDesynchronized) return
        try {
            readResponseLines(1800)
        } catch (drainError: java.io.IOException) {
            if (!recoverCommandMode()) {
                throw java.io.IOException(
                    "ELM command stream remains desynchronized; command-mode recovery failed",
                    drainError,
                )
            }
        }
    }

    private fun drainInput() {
        try {
            val deadline = System.currentTimeMillis() + 1500
            while (System.currentTimeMillis() < deadline) {
                if (inputStream.available() > 0) {
                    val b = inputStream.read()
                    if (b == -1 || b.toChar() == '>') return
                } else {
                    Thread.sleep(20)
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    override fun close() {
        socketClosed = true
        runCatching { socket.close() }
    }

    override val isConnected: Boolean get() = socket.isConnected && !socketClosed
}
