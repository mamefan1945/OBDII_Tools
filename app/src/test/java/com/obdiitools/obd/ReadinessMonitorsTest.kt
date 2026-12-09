package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadinessMonitorsTest {
    @Test
    fun parsesExactPid0101ResponseIncludingCanHeaders() {
        val status = parseReadinessStatus(listOf("SEARCHING...", "7E8 06 41 01 80 00 FF 00").joinToString(System.lineSeparator()))
        assertNotNull(status)
        assertTrue(status!!.milOn)
        assertEquals(0, status.dtcCount)
        assertTrue(status.monitors.filter { it.isSupported }.all { it.isComplete })
    }

    @Test
    fun rejectsNegativeAndMismatchedPidResponses() {
        assertNull(parseReadinessStatus("7F 01 11"))
        assertNull(parseReadinessStatus("41 0C 1A F8 00 00"))
    }
}
