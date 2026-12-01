package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NissanSpeedProtocolTest {
    @Test
    fun decodesCarScannerNissan221102AsByteAMultipliedByTwo() {
        val response = UdsResponse.parse("7E0", "1102", "6211022C")
        assertEquals(88.0, NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(response)!!, 0.0001)
    }

    @Test
    fun decodesCarScannerNissan2212A1AsUnsignedAbDividedByTen() {
        val response = UdsResponse.parse("7E0", "12A1", "6212A101F4")
        assertEquals(50.0, NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(response)!!, 0.0001)
    }

    @Test
    fun rejectsWrongEcuDidNegativeAndTruncatedResponses() {
        assertNull(NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(UdsResponse.parse("7E1", "1102", "6211022C")))
        assertNull(NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(UdsResponse.parse("7E0", "1102", "7F2231")))
        assertNull(NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(UdsResponse.parse("7E0", "12A1", "6212A1")))
        assertNull(NissanSpeedProtocol.parseCarScannerEngineSpeedCandidate(UdsResponse.parse("7E0", "F190", "62F190313233")))
    }
}
