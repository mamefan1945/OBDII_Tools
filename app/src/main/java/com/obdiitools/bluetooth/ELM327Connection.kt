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

class ELM327Connection(private val socket: BluetoothSocket) : OBDConnection {

    private val outputStream: OutputStream = socket.outputStream
    private val inputStream: InputStream   = socket.inputStream

    @Volatile private var _lastByteReceivedMs: Long = System.currentTimeMillis()
    @Volatile private var responseDesynchronized = false
    @Volatile private var socketClosed = false
    override val lastByteReceivedMs: Long get() = _lastByteReceivedMs
    override fun resetActivityTimer() { _lastByteReceivedMs = System.currentTimeMillis() }

    override suspend fun initialize(): Boolean = withContext(Dispatchers.IO) {
        try {
            for (cmd in ELM327Protocol.INIT_COMMANDS) {
                sendRaw(cmd)
                // Consume each command through its own prompt; never let delayed setup
                // output bleed into the next command or the first live PID request.
                readResponseLines(if (cmd == "ATZ") 4000L else 1500L)
            }
            true
        } catch (e: Exception) {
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
        var headerChanged = false
        try {
            prepareForCommand()
            sendRaw("ATSH $ecuAddress")
            headerChanged = true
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
            if (headerChanged) withContext(NonCancellable) {
                runCatching {
                    prepareForCommand()
                    sendRaw("ATSH 7DF")
                    readResponseLines(1000)
                }
            }
        }
    }

    override suspend fun pingEcu(address: String): String = withContext(Dispatchers.IO) {
        var headerChanged = false
        try {
            prepareForCommand()
            sendRaw("ATSH $address")
            headerChanged = true
            readResponseLines(1000)
            sendRaw("1001")
            val udsLines = readResponseLines(timeoutMs = 600)
            val udsResponse = udsLines.joinToString("\n")
            val udsEvidence = udsLines.any { line ->
                val frame = line.replace(Regex("(?i)^[0-9A-F]:"), "")
                    .filterNot { it.isWhitespace() }.uppercase()
                frame.startsWith("5001") || frame.startsWith("7F10")
            }
            if (udsEvidence) {
                udsResponse
            } else {
                // Some legislated OBD ECUs answer PID support requests but do not
                // implement UDS default-session control. Probe the standard OBD path.
                sendRaw("0100")
                readResponseLines(timeoutMs = 1000).joinToString("\n")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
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
        } catch (e: Exception) {
            ""
        }
    }

    override suspend fun querySupportedPids(): Set<String> = withContext(Dispatchers.IO) {
        val supported = mutableSetOf<String>()
        val groups = listOf("0100", "0120", "0140", "0160", "0180", "01A0", "01C0")
        for (groupPid in groups) {
            val prefix = "41" + groupPid.takeLast(2).uppercase()
            // Use queryLines so that "SEARCHING..." or other status lines on the first
            // OBD query after init don't hide the real bitmask response.
            val lines = queryLines(groupPid, 1200)
            val cleaned = lines
                .map { it.replace(" ", "").uppercase() }
                .firstOrNull { it.startsWith(prefix) } ?: continue
            if (cleaned.length < prefix.length + 8) continue
            val bitmask = cleaned.substring(prefix.length, prefix.length + 8).toLongOrNull(16) ?: continue
            val groupBase = groupPid.substring(2).toInt(16)
            for (bit in 0..31) {
                if ((bitmask and (1L shl (31 - bit))) != 0L) {
                    val pidNum = groupBase + bit + 1
                    supported.add("01%02X".format(pidNum))
                }
            }
            // Bit 0 of the bitmask = "next group supported" flag
            if ((bitmask and 1L) == 0L) break
        }
        supported
    }

    /**
     * Streams raw CAN frames via ELM327 ATMA (Monitor All).
     * Temporarily enables headers (ATH1) and spaces (ATS1) for parseable output.
     * Cancelled when the collecting coroutine is cancelled; restores ELM327 state in finally.
     */
    override fun canMonitorFlow(): Flow<String> = flow {
        sendRaw("ATS1")
        Thread.sleep(100)
        drainInput()
        sendRaw("ATH1")
        Thread.sleep(100)
        drainInput()
        sendRaw("ATMA")

        val sb = StringBuilder()
        try {
            while (currentCoroutineContext().isActive) {
                if (inputStream.available() > 0) {
                    val b = inputStream.read()
                    if (b == -1) throw java.io.IOException("Adapter input stream closed (EOF)")
                    val c = b.toChar()
                    when {
                        c == '\n' || c == '\r' -> {
                            val line = sb.toString().trim()
                            if (line.isNotBlank() && !line.startsWith(">")) emit(line)
                            sb.clear()
                        }
                        c == '>' -> throw java.io.IOException("Adapter returned to command prompt; ATMA stopped")
                        else -> sb.append(c)
                    }
                } else {
                    delay(5)
                }
            }
        } finally {
            runCatching {
                // Any byte stops ATMA
                outputStream.write('\r'.code)
                outputStream.flush()
                Thread.sleep(400)
                drainInput()
                sendRaw("ATS0")
                Thread.sleep(100)
                drainInput()
                sendRaw("ATH0")
                Thread.sleep(100)
                drainInput()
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

    /** Finish a timed-out response before issuing another command. */
    private fun prepareForCommand() {
        if (responseDesynchronized) {
            readResponseLines(1800)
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
