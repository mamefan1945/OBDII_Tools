package com.obdiitools.bluetooth

import java.io.IOException

/** An ELM response that began but never reached its prompt; preserves received lines. */
internal class ElmIncompleteResponseException(
    message: String,
    val partialLines: List<String>,
) : IOException(message)

/**
 * Transport-neutral ELM terminal reader shared by BLE notifications and RFCOMM streams.
 * A transaction is complete only when the ELM prompt is observed. Fragment arrival extends
 * the idle deadline, while a hard deadline prevents a continuously dribbling adapter hanging
 * the polling loop.
 */
internal class ElmResponseReader(
    private val isConnected: () -> Boolean,
    private val readChunk: () -> ByteArray?,
    private val onActivity: () -> Unit,
    private val droppedChunkCount: (() -> Long)? = null,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun read(timeoutMs: Long): List<String> {
        val startedAt = now()
        val firstByteDeadline = startedAt + timeoutMs.coerceAtLeast(1L)
        val idleTimeoutMs = minOf(2500L, maxOf(1000L, timeoutMs))
        val hardDeadline = firstByteDeadline + maxOf(2500L, timeoutMs * 2L)
        val droppedAtStart = droppedChunkCount?.invoke() ?: 0L
        val accumulator = ElmResponseAccumulator()
        var receivedAny = false
        var idleDeadline = Long.MAX_VALUE

        while (true) {
            val currentTime = now()
            val deadline = if (receivedAny) minOf(idleDeadline, hardDeadline) else firstByteDeadline
            if (currentTime >= deadline) {
                val reason = if (receivedAny) "idle/hard timeout" else "no response bytes"
                throw ElmIncompleteResponseException(
                    "Incomplete ELM response ($reason); prompt not received; " +
                        "partial=${accumulator.partialLine}; lines=${accumulator.lines.size}",
                    accumulator.snapshotLines(),
                )
            }
            if (!isConnected()) {
                throw ElmIncompleteResponseException(
                    "Adapter disconnected while awaiting ELM prompt; partial=${accumulator.partialLine}",
                    accumulator.snapshotLines(),
                )
            }

            val chunk = readChunk()
            if (chunk == null || chunk.isEmpty()) {
                pause(5L)
                continue
            }

            onActivity()
            receivedAny = true
            idleDeadline = now() + idleTimeoutMs
            accumulator.append(chunk)
            if (accumulator.promptReceived) {
                val dropped = (droppedChunkCount?.invoke() ?: droppedAtStart) - droppedAtStart
                if (dropped > 0L) {
                    throw IOException("Transport dropped $dropped receive chunk(s) during ELM transaction")
                }
                return accumulator.lines
            }
        }
    }
}
