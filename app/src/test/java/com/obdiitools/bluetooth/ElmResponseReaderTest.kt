package com.obdiitools.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ElmResponseReaderTest {
    @Test fun assemblesFragmentsUntilPromptForAnyTransport() {
        val chunks = ArrayDeque(listOf("41".toByteArray(), "00\r".toByteArray(), "BE EF\r>".toByteArray()))
        val reader = ElmResponseReader(
            isConnected = { true },
            readChunk = { chunks.removeFirstOrNull() },
            onActivity = {},
            pause = {},
        )
        assertEquals(listOf("4100", "BEEF"), reader.read(1000))
    }

    @Test fun refusesPartialResponseWithoutPrompt() {
        var now = 0L
        val chunks = ArrayDeque(listOf("4100\r".toByteArray()))
        val reader = ElmResponseReader(
            isConnected = { true },
            readChunk = { chunks.removeFirstOrNull() },
            onActivity = {},
            pause = { now += it },
            now = { now },
        )
        assertThrows(IOException::class.java) { reader.read(10) }
    }

    @Test fun preservesCompleteAndUnterminatedLinesWhenPromptTimesOut() {
        var now = 0L
        val chunks = ArrayDeque(listOf("07A\\r0:61010000\\r1:0019".toByteArray()))
        val reader = ElmResponseReader(
            isConnected = { true },
            readChunk = { chunks.removeFirstOrNull() },
            onActivity = {},
            pause = { now += it },
            now = { now },
        )
        val error = assertThrows(ElmIncompleteResponseException::class.java) { reader.read(10) }
        assertEquals(listOf("07A", "0:61010000", "1:0019"), error.partialLines)
    }

    @Test fun rejectsTransactionWhenTransportReportsDroppedChunks() {
        var dropped = 0L
        val chunks = ArrayDeque(listOf("4100>".toByteArray()))
        val reader = ElmResponseReader(
            isConnected = { true },
            readChunk = {
                val chunk = chunks.removeFirstOrNull()
                dropped = 1
                chunk
            },
            onActivity = {},
            droppedChunkCount = { dropped },
            pause = {},
        )
        assertThrows(IOException::class.java) { reader.read(1000) }
    }
}
