package com.obdiitools.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ElmResponseAccumulatorTest {

    @Test
    fun assemblesLinesAcrossArbitraryBleNotificationBoundaries() {
        val accumulator = ElmResponseAccumulator()
        accumulator.append("41".toByteArray())
        accumulator.append("10 01".toByteArray())
        accumulator.append("\r\n>".toByteArray())

        assertTrue(accumulator.promptReceived)
        assertEquals(listOf("411001"), accumulator.lines)
    }

    @Test
    fun doesNotTreatPartialResponseAsCompleteWithoutPrompt() {
        val accumulator = ElmResponseAccumulator()
        accumulator.append("410C1AF8\r".toByteArray())

        assertFalse(accumulator.promptReceived)
        assertEquals(listOf("410C1AF8"), accumulator.lines)
    }

    @Test
    fun preservesMultipleResponseLinesAndIgnoresEmptyLines() {
        val accumulator = ElmResponseAccumulator()
        accumulator.append("SEARCHING...\r\n".toByteArray())
        accumulator.append("7E804410C1AF8\r\n7E803410D32\r>".toByteArray())

        assertTrue(accumulator.promptReceived)
        assertEquals(listOf("SEARCHING...", "7E804410C1AF8", "7E803410D32"), accumulator.lines)
    }

    @Test
    fun retainsUnterminatedPartialLineForDiagnostics() {
        val accumulator = ElmResponseAccumulator()
        accumulator.append("410C 1A".toByteArray())

        assertEquals("410C1A", accumulator.partialLine)
        assertFalse(accumulator.promptReceived)
    }
}
