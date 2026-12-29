package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NissanCvt7ProtocolTest {
    @Test
    fun rejectsKnownSentinelEndpointsForSlipButKeepsRealMeasurements() {
        assertEquals(-126, NissanCvt7Protocol.validatedSlipRpm(-126))
        assertEquals(-4, NissanCvt7Protocol.validatedSlipRpm(-4))
        assertEquals(0, NissanCvt7Protocol.validatedSlipRpm(0))
        assertEquals(126, NissanCvt7Protocol.validatedSlipRpm(126))
        assertNull(NissanCvt7Protocol.validatedSlipRpm(-127))
        assertNull(NissanCvt7Protocol.validatedSlipRpm(127))
    }

    @Test
    fun mapsNissanPhysicalRequestIdsToPairedResponseIds() {
        assertEquals("7E9", NissanCvt7Protocol.responseAddressForRequest("7E1"))
        assertEquals("75A", NissanCvt7Protocol.responseAddressForRequest("752"))
        assertEquals("74D", NissanCvt7Protocol.responseAddressForRequest("745"))
        assertEquals("750", NissanCvt7Protocol.responseAddressForRequest("748"))
    }

    @Test
    fun mapsNissanChassisEcusToTheirDocumentedResponseIds() {
        assertEquals("760", NissanCvt7Protocol.chassisResponseAddressForRequest("740"))
        assertEquals("761", NissanCvt7Protocol.chassisResponseAddressForRequest("73F"))
        assertEquals("735", NissanCvt7Protocol.chassisResponseAddressForRequest("723"))
        assertEquals("70F", NissanCvt7Protocol.chassisResponseAddressForRequest("70E"))
        assertEquals("7B8", NissanCvt7Protocol.chassisResponseAddressForRequest("7B0"))
        assertEquals("765", NissanCvt7Protocol.chassisResponseAddressForRequest("745"))
        // Unmapped physical addresses fall back to the +8 convention...
        assertEquals("7E9", NissanCvt7Protocol.chassisResponseAddressForRequest("7E1"))
        assertEquals("75A", NissanCvt7Protocol.chassisResponseAddressForRequest("752"))
        // ...and addresses with no known pairing return null so Mode 21
        // callers can report unsupported instead of silent NODATA.
        assertNull(NissanCvt7Protocol.chassisResponseAddressForRequest("7DF"))
        assertNull(NissanCvt7Protocol.chassisResponseAddressForRequest("7E8"))
        assertNull(NissanCvt7Protocol.chassisResponseAddressForRequest("XYZ"))
    }

    @Test
    fun rejectsInvalidOrUnsupportedPhysicalRequestIds() {
        assertNull(NissanCvt7Protocol.responseAddressForRequest("7E8"))
        assertNull(NissanCvt7Protocol.responseAddressForRequest("7DF"))
        assertNull(NissanCvt7Protocol.responseAddressForRequest("XYZ"))
        assertNull(NissanCvt7Protocol.responseAddressForRequest("7E1A"))
    }
    @Test
    fun recognizesKnownTransmissionPartNumberFromAsciiDid() {
        val partNumber = "31036-4AT0C"
        val encoded = partNumber.toByteArray(Charsets.US_ASCII)
            .joinToString("") { "%02X".format(it) }
        assertEquals(true, NissanCvt7Protocol.isExpectedTcmIdentity(listOf("62F187$encoded")))
        assertEquals(true, NissanCvt7Protocol.isExpectedTcmIdentity(listOf("04", "62 F1 87 $encoded")))
    }

    @Test
    fun doesNotTreatOtherModuleIdentifiersAsTransmission() {
        val otherPart = "23710-4AT0C".toByteArray(Charsets.US_ASCII)
            .joinToString("") { "%02X".format(it) }
        assertEquals(false, NissanCvt7Protocol.isExpectedTcmIdentity(listOf("62F187$otherPart")))
        assertEquals(false, NissanCvt7Protocol.isExpectedTcmIdentity(listOf("7F2231")))
    }

    @Test
    fun recognizesPositiveResponseInsideIndexedIsoTpOutput() {
        val response = listOf("07A", "0:610100000000", "1:00190500182E8A")
        assertTrue(NissanCvt7Protocol.hasPositiveResponse(response, "6101"))
        assertFalse(NissanCvt7Protocol.hasPositiveResponse(response, "6103"))
    }

    @Test
    fun decodesCarScannerVersaN18CvtSpeedCandidatesAsOneByteKph() {
        listOf("1101", "1102", "1103").forEach { did ->
            val response = UdsResponse.parse("7E1", did, "62$did" + "58")
            assertEquals(88, NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(response))
        }
        // Car Scanner's profile declares DL=1, so trailing bytes are ignored.
        val extraBytes = UdsResponse.parse("7E1", "1103", "6211035801")
        assertEquals(88, NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(extraBytes))
    }

    @Test
    fun rejectsUnsupportedNegativeAndEmptyCarScannerSpeedCandidates() {
        assertNull(NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(
            UdsResponse.parse("7E1", "1103", "7F2231")
        ))
        assertNull(NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(
            UdsResponse.parse("7E1", "1103", "621103")
        ))
        assertNull(NissanCvt7Protocol.parseCarScannerCvtSpeedCandidate(
            UdsResponse.parse("7E1", "F190", "62F190313233")
        ))
    }

    @Test
    fun decodesVerifiedCvt7FieldsFromCapturedResponse() {
        val live = NissanCvt7Protocol.parseLiveData(capturedResponse())

        assertEquals(0, live?.auxiliaryByte6Raw)
        assertEquals(0, live?.vehicleSpeedKph)
        assertEquals(768, live?.engineRpm)
        assertEquals(42, live?.slipRpm)
        assertEquals(56, live?.fluidTemperatureC)
        assertEquals(2.475f, live?.gearRatio ?: 0f, 0.0001f)
        assertEquals(0.25f, live?.primaryPressureMpa ?: 0f, 0.0001f)
        assertEquals(0.575f, live?.secondaryPressureMpa ?: 0f, 0.0001f)
        assertEquals(0.5f, live?.targetSecondaryPressureMpa ?: 0f, 0.0001f)
        assertEquals(0.5f, live?.linePressureMpa ?: 0f, 0.0001f)
        assertEquals(0.0f, live?.accelerator ?: -1f, 0.0001f)
        assertEquals(1.0f, live?.torqueConverterRatio ?: -1f, 0.0001f)
        assertEquals(117, live?.cvtTemperatureCount)
        assertEquals(14.04f, live?.batteryVoltage ?: 0f, 0.01f)
        assertEquals(0.0f, live?.lockupCurrentAmps ?: -1f, 0.001f)
        assertEquals(-0.5f, live?.luPressureMpa ?: 0f, 0.0001f)
        assertEquals("P", live?.selectorPosition)
        assertEquals(1, live?.virtualGear)
        assertEquals(2.16f, live?.dGearRatio ?: 0f, 0.0001f)
        assertEquals(0.0f, live?.gForce ?: -1f, 0.0001f)
        assertEquals(0.0f, live?.engineTorqueNm ?: -1f, 0.0001f)
        assertEquals(0, live?.enginePowerHp)
        assertEquals(0, live?.outputTorqueNm)
        assertTrue(live?.selectorStatusFlag == true)
    }

    @Test
    fun confirmsOnlyTheKnownSentraCvt7PartNumber() {
        assertEquals(true, NissanCvt7Protocol.isExpectedTcmIdentity(
            listOf("62F18733313033362D3441543043")
        ))
        assertEquals(false, NissanCvt7Protocol.isExpectedTcmIdentity(
            listOf("62F18733313033362D3441543044")
        ))
        assertEquals(false, NissanCvt7Protocol.isExpectedTcmIdentity(
            listOf("7F2231")
        ))
    }

    @Test
    fun decodesLowRangeFromObservedCvt7SelectorBit() {
        fun selectorFor(rawSelector: String): String? {
            val payload = capturedResponse().drop(1)
                .joinToString("") { it.substringAfter(':') }
                .chunked(2)
                .toMutableList()
            payload[70] = rawSelector
            val response = listOf("07A") + payload.chunked(7).mapIndexed { index, bytes ->
                "${(index % 16).toString(16).uppercase()}:${bytes.joinToString("")}"
            }
            return NissanCvt7Protocol.parseLiveData(response)?.selectorPosition
        }

        // L captures varied in other bits, but consistently included bit 0x04.
        assertEquals("L", selectorFor("04"))
        assertEquals("L", selectorFor("06"))
        assertEquals("L", selectorFor("0F"))
        assertEquals("D", selectorFor("82"))
        assertEquals("P", selectorFor("19"))
        assertEquals("R", selectorFor("2B"))
        assertEquals("N", selectorFor("4B"))
    }

    @Test
    fun rejectsDamagedFragmentsInsteadOfShiftingSubsequentTelemetryBytes() {
        val damaged = capturedResponse().toMutableList()
        damaged[4] = "2:82B300GG161905"
        assertNull(NissanCvt7Protocol.parseLiveData(damaged))
        assertTrue(NissanCvt7Protocol.diagnoseLiveData(damaged).startsWith("Malformed/non-hex response fragment"))
    }

    @Test
    fun rejectsIncompleteOrUnframedCvt7Responses() {
        val capture = capturedResponse()
        assertNull(NissanCvt7Protocol.parseLiveData(capture.take(10)))
        assertNull(NissanCvt7Protocol.parseLiveData(capture.drop(1)))
        assertNull(NissanCvt7Protocol.parseLiveData(listOf("07A", "0:7F2131")))
    }

    @Test
    fun auxiliaryByte86DoesNotInvalidateCoreTelemetry() {
        val payload = capturedResponse().drop(1)
            .joinToString("") { it.substringAfter(':') }
            .chunked(2)
            .toMutableList()
        payload[86] = "05"
        val invalid = listOf("07A") + payload.chunked(7).mapIndexed { index, bytes ->
            "${(index % 16).toString(16).uppercase()}:${bytes.joinToString("")}"
        }

        val live = NissanCvt7Protocol.parseLiveData(invalid)
        assertTrue(live != null)
        assertEquals(768, live?.engineRpm)
    }

    @Test
    fun decodesNegativeSignedSlipRpm() {
        val payload = capturedResponse().drop(1)
            .joinToString("") { it.substringAfter(':') }
            .chunked(2)
            .toMutableList()
        payload[22] = "FE"
        val response = listOf("07A") + payload.chunked(7).mapIndexed { index, bytes ->
            "${(index % 16).toString(16).uppercase()}:${bytes.joinToString("")}"
        }

        assertEquals(-2, NissanCvt7Protocol.parseLiveData(response)?.slipRpm)
    }

    @Test
    fun parsesCvt7DeteriorationCounterAndAppliesNissanThreshold() {
        val result = NissanCvt7Protocol.parseCvtDeteriorationResponse(
            listOf("07A", "0:610300033450")
        )
        assertEquals(210000L, result?.rawCounter)
        assertEquals(true, result?.fluidReplacementRequired)
        val belowThreshold = NissanCvt7Protocol.parseCvtDeteriorationResponse(
            listOf("61030003344F")
        )
        assertEquals(209999L, belowThreshold?.rawCounter)
        assertEquals(false, belowThreshold?.fluidReplacementRequired)
    }

    @Test
    fun rejectsNegativeAndTruncatedCvt7DeteriorationResponses() {
        assertNull(NissanCvt7Protocol.parseCvtDeteriorationResponse(listOf("7F2131")))
        assertNull(NissanCvt7Protocol.parseCvtDeteriorationResponse(listOf("6103000334")))
        assertNull(NissanCvt7Protocol.parseCvtDeteriorationResponse(emptyList()))
    }

    @Test
    fun parsesNissanCvt7DtcRecordsFromIndexedElmResponse() {
        val codes = NissanCvt7Protocol.parseCvtDtcResponse(
            listOf("07A0:5902FF06150000", "1:07400000")
        )
        assertEquals(listOf("P0615", "P0740"), codes)
    }

    @Test
    fun decodesAllStandardDtcFamiliesFromCvtResponse() {
        val codes = NissanCvt7Protocol.parseCvtDtcResponse(
            listOf("5902FFD00000008000000040000000")
        )
        assertEquals(listOf("U1000", "B0000", "C0000"), codes)
    }

    @Test
    fun distinguishesNoCodesFromInvalidCvtDtcResponse() {
        assertEquals(emptyList<String>(), NissanCvt7Protocol.parseCvtDtcResponse(listOf("5902FF")))
        assertNull(NissanCvt7Protocol.parseCvtDtcResponse(listOf("7F1912")))
        assertNull(NissanCvt7Protocol.parseCvtDtcResponse(listOf("5902FF061500")))
    }

    @Test
    fun rejectsNegativeOrTruncatedResponses() {
        assertFalse(NissanCvt7Protocol.hasPositiveResponse(listOf("7F2131"), "6101"))
        assertNull(NissanCvt7Protocol.parseLiveData(listOf("7F2131")))
        assertNull(NissanCvt7Protocol.parseLiveData(listOf("07A", "0:6101" + "00".repeat(20))))
    }

    @Test
    fun distinguishesMalformedFragmentsFromShortResponses() {
        val malformed = listOf("07A", "0:61010000GG")
        assertEquals(
            "Malformed/non-hex response fragment at line 2: 0:61010000GG.",
            NissanCvt7Protocol.diagnoseLiveData(malformed)
        )

        val oddLength = listOf("07A", "0:6101000")
        assertEquals(
            "Malformed odd-length hex payload (7 hex chars).",
            NissanCvt7Protocol.diagnoseLiveData(oddLength)
        )

        val short = listOf("07A", "0:6101" + "00".repeat(20))
        assertTrue(NissanCvt7Protocol.diagnoseLiveData(short).startsWith("Short response:"))
    }

    @Test
    fun classifiesNoDataAsNoResponseRatherThanFramingMismatch() {
        assertEquals(
            "ECU returned NODATA (no response).",
            NissanCvt7Protocol.diagnoseLiveData(listOf("NODATA"))
        )
        assertEquals(
            "ECU returned NODATA (no response).",
            NissanCvt7Protocol.diagnoseLiveData(listOf("NO DATA"))
        )
        assertEquals(
            "No response lines (timeout/NODATA).",
            NissanCvt7Protocol.diagnoseLiveData(emptyList())
        )
    }

    @Test
    fun rejectsObserved62ByteFlowControlTruncation() {
        // The road-test adapter returned the 07A prefix, a 6-byte first
        // frame, and eight 7-byte continuation frames (62 bytes total).
        // This must remain a failed sample, never be padded or decoded.
        val partial = listOf("07A", "0:610100000000") +
            List(8) { index -> "${(index + 1).toString(16).uppercase()}:${"00".repeat(7)}" }

        assertNull(NissanCvt7Protocol.parseLiveData(partial))
        assertEquals(
            "Short response: 62 bytes; need at least 83.",
            NissanCvt7Protocol.diagnoseLiveData(partial)
        )
    }

    private fun capturedResponse(): List<String> = listOf(
        "07A",
        "0:610100000000",
        "1:00190500182E8A",
        "2:82B30003161905",
        "3:00182A5A370100",
        "4:00000000000000",
        "5:FD401760205A36",
        "6:01CE140A0000FE",
        "7:FEFE0000035203",
        "8:5303E800000000",
        "9:0351035403E700",
        "A:00190081000000",
        "B:80030006000004",
        "C:006D8000B22D6F",
        "D:00000000000000",
        "E:58054E4E084E3C",
        "F:1D000000000000",
        "0:5A000006800D00",
        "1:00400000AAAAAA",
    )
}
