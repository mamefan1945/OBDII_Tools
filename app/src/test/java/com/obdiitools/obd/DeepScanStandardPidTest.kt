package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DeepScanStandardPidTest {

    private fun definition(pid: String) =
        AllPidDefinitions.ALL.firstOrNull { it.command == pid }
            ?: throw AssertionError("Missing PID definition $pid")

    @Test
    fun decodesEvapVaporPressurePid32() {
        // 0x8000 -> (32768 - 32767) / 4 = 0.25 Pa.
        assertEquals(0.25f, definition("0132").parse("41328000")!!, 0.0001f)
    }

    @Test
    fun decodesOxygenSensorEquivalenceRatioPid34() {
        // A:B = 0x8000 -> lambda 1.0. C:D are voltage and retained in raw capture.
        assertEquals(1.0f, definition("0134").parse("413480007FFE")!!, 0.0001f)
        assertNull(definition("0134").parse("41348000"))
    }

    @Test
    fun recognizesFuelTypeAsStateEncodedCode() {
        assertEquals(1.0f, definition("0151").parse("415101")!!, 0.0001f)
    }

    @Test
    fun doesNotInferManufacturerOrModuleFromCanAddress() {
        assertNull(guessModuleName("726"))
        val response = parseEcuScanResult("726", "5001")
        assertNotNull(response)
        assertEquals(true, response!!.hasPositiveResponse)
        assertNull(response.moduleName)
    }
}
