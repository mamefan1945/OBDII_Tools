package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Test

class ELM327ProtocolTest {

    @Test
    fun positiveMode01ResponseSkipsEarlierStatusLinesAndExtractsPayload() {
        val maf = ELM327Protocol.findPositiveMode01Response(
            "0110",
            listOf("NODATA", "7E8044110015D"),
        )
        assertEquals("4110015D", maf)
        assertEquals(3.49f, ELM327Protocol.parseResponse("0110", maf!! ) as Float, 0.001f)

        val fuel = ELM327Protocol.findPositiveMode01Response(
            "012F",
            listOf("SEARCHING...", "412FD6"),
        )
        assertEquals("412FD6", fuel)
        assertEquals(83.92157f, ELM327Protocol.parseResponse("012F", fuel!!) as Float, 0.001f)
    }

    @Test
    fun positiveMode01ResponseReturnsNullWhenNoMatchingPidWasReturned() {
        assertEquals(null, ELM327Protocol.findPositiveMode01Response("0110", listOf("NODATA", "410C1AF8")))
    }

    @Test
    fun parsesCompactMultiPidLines() {
        val values = ELM327Protocol.parseMultiPidResponse(
            listOf("410C1AF8", "410D32", "41111A")
        )
        assertEquals(1726, values["010C"])
        assertEquals(50, values["010D"])
        assertEquals(10.196078f, values["0111"] as Float, 0.0001f)
    }

    @Test
    fun parsesSpacedAndIndexedMultiPidLines() {
        val values = ELM327Protocol.parseMultiPidResponse(
            listOf("0: 41 0C 1A F8", "1:41 0D 32", "SEARCHING...")
        )
        assertEquals(1726, values["010C"])
        assertEquals(50, values["010D"])
    }

    @Test
    fun preservesNullForMalformedKnownPidSoCallerCanClearStaleValue() {
        val values = ELM327Protocol.parseMultiPidResponse(listOf("410C"))
        assertEquals(true, values.containsKey("010C"))
        assertEquals(null, values["010C"])
    }

    @Test
    fun ignoresUnknownPidsAndAdapterNoise() {
        val values = ELM327Protocol.parseMultiPidResponse(
            listOf("NO DATA", "7E8 04 41 0C 1A F8", "41FF00")
        )
        assertEquals(1726, values["010C"])
        assertEquals(false, values.containsKey("01FF"))
    }

    @Test
    fun receiveAddressFilterCanBeRestoredExplicitlyWhenBareClearIsUnsupported() {
        assertEquals("ATCRA 7E8", ELM327Protocol.receiveAddressFilterCommand("7e8"))
        assertEquals("ATCRA 7E8", ELM327Protocol.receiveAddressFilterCommand())
    }

    @Test
    fun resolvesPhysicalUdsResponseAddressesForMazdaAndPowertrainEcus() {
        assertEquals("768", ELM327Protocol.udsResponseAddress("760"))
        assertEquals("7E9", ELM327Protocol.udsResponseAddress("7E1"))
        assertEquals("7E8", ELM327Protocol.udsResponseAddress("7E0"))
        assertEquals(null, ELM327Protocol.udsResponseAddress("7F8"))
        assertEquals(null, ELM327Protocol.udsResponseAddress("bad"))
    }

    @Test
    fun adapterInitializationDoesNotSendUnsupportedBareReceiveFilterCommand() {
        assertEquals(false, ELM327Protocol.INIT_COMMANDS.contains("ATCRA"))
        assertEquals(true, ELM327Protocol.INIT_COMMANDS.containsAll(
            listOf("ATFCSM0", "ATNL", "ATSH 7DF", "ATCAF1", "ATSP0")
        ))
    }

    @Test
    fun supportedPidBitmapDoesNotTreatContinuationBitAsPid() {
        val first = ELM327Protocol.parseSupportedPidGroup("01", "00", listOf("7E8 06 41 00 80 00 00 01"))
        assertEquals(setOf("0101"), first?.pids)
        assertEquals(true, first?.hasNextGroup)

        val last = ELM327Protocol.parseSupportedPidGroup("01", "20", listOf("4120 00 00 00 01"))
        assertEquals(emptySet<String>(), last?.pids)
        assertEquals(true, last?.hasNextGroup)
    }

    @Test
    fun supportedPidBitmapHandlesFrameIndexesAndMode09CountByte() {
        val mode01 = ELM327Protocol.parseSupportedPidGroup("01", "20", listOf("0: 41 20 40 00 00 00"))
        assertEquals(setOf("0122"), mode01?.pids)
        assertEquals(false, mode01?.hasNextGroup)

        val mode09 = ELM327Protocol.parseSupportedPidGroup("09", "00", listOf("49 00 01 80 00 00 00"), leadingBytesBeforeBitmask = 1)
        assertEquals(setOf("0901"), mode09?.pids)
    }

    @Test
    fun fuelEconomyPidsAreStillPolledWhenOmittedFromSupportBitmap() {
        val requested = listOf(
            ELM327Protocol.PID.RPM,
            ELM327Protocol.PID.MAF,
            ELM327Protocol.PID.FUEL_LEVEL,
            ELM327Protocol.PID.OIL_TEMP,
        )
        val supported = setOf(ELM327Protocol.PID.RPM, ELM327Protocol.PID.OIL_TEMP)

        assertEquals(
            listOf(ELM327Protocol.PID.RPM, ELM327Protocol.PID.MAF, ELM327Protocol.PID.FUEL_LEVEL, ELM327Protocol.PID.OIL_TEMP),
            ELM327Protocol.filterSupportedPids(requested, supported),
        )
    }

    @Test
    fun supportedPidFilterPreservesAllRequestsWhenBitmapIsEmpty() {
        val requested = listOf(ELM327Protocol.PID.RPM, ELM327Protocol.PID.MAF)
        assertEquals(requested, ELM327Protocol.filterSupportedPids(requested, emptySet()))
    }

    @Test
    fun parsesConcatenatedMultiPidResponsesOnOneLine() {
        val values = ELM327Protocol.parseMultiPidResponse(
            listOf("410C1AF8410D3241111A41054A41042B41101234")
        )
        assertEquals(1726, values["010C"])
        assertEquals(50, values["010D"])
        assertEquals(10.196078f, values["0111"] as Float, 0.0001f)
        assertEquals(34, values["0105"])
        assertEquals(46.6f, values["0110"] as Float, 0.001f)
    }

    @Test
    fun parsesConcatenatedResponsesWithSeparatorsAndIndexes() {
        val values = ELM327Protocol.parseMultiPidResponse(
            listOf("0: 41 0C 1A F8 41 0D 32", "1: 41 10 12 34")
        )
        assertEquals(1726, values["010C"])
        assertEquals(50, values["010D"])
        assertEquals(46.6f, values["0110"] as Float, 0.001f)
    }

    @Test
    fun genericPidDecoderStripsCanHeaderAndNormalizesPidCase() {
        assertEquals(100f, ELM327Protocol.parseResponse("011F", "7E8 04 41 1F 00 64") as Float, 0.001f)
        assertEquals(100f, ELM327Protocol.parseResponse("011f", "411F0064") as Float, 0.001f)
    }

    @Test
    fun freezeFrameNormalizerRemovesFrameNumberBeforePidDecoding() {
        val coolant = ELM327Protocol.normalizeFreezeFrameResponse("0105", "4205005A")
        assertEquals("41055A", coolant)
        assertEquals(50, ELM327Protocol.parseResponse("0105", coolant!!))

        val rpm = ELM327Protocol.normalizeFreezeFrameResponse("010C", "7E8 06 42 0C 00 1A F8")
        assertEquals("410C1AF8", rpm)
        assertEquals(1726, ELM327Protocol.parseResponse("010C", rpm!!))
        assertEquals(null, ELM327Protocol.normalizeFreezeFrameResponse("0105", "420C005A"))
    }

    @Test
    fun dtcParserRejectsNegativeResponsesAndAdapterChatter() {
        assertEquals(emptyList<String>(), ELM327Protocol.parseDTCs("7F 03 11").map { it.code })
        assertEquals(emptyList<String>(), ELM327Protocol.parseDTCs(listOf("SEARCHING...", "7F 03 11").joinToString(System.lineSeparator())).map { it.code })
        assertEquals(emptyList<String>(), ELM327Protocol.parseDTCs("7F 07 11", isPending = true).map { it.code })
    }

    @Test
    fun dtcParserHandlesCanCountKLineAndSeparateEcuResponses() {
        assertEquals(
            listOf("P0133"),
            ELM327Protocol.parseDTCs(
                listOf("SEARCHING...", "7E8 06 43 02 01 33 00 00").joinToString(System.lineSeparator())
            ).map { it.code },
        )
        assertEquals(
            listOf("P0133", "P0420"),
            ELM327Protocol.parseDTCs(
                listOf("7E8 04 43 01 01 33", "7E9 04 43 01 04 20").joinToString(System.lineSeparator())
            ).map { it.code },
        )
        assertEquals(
            listOf("P0133", "P0420"),
            ELM327Protocol.parseDTCs("7E8 04 43 01 01 33 7E9 04 43 01 04 20").map { it.code },
        )
        // K-line responses contain DTC pairs immediately after the service byte.
        assertEquals(listOf("P0133"), ELM327Protocol.parseDTCs("48 6B 10 43 01 33 00 00 00").map { it.code })
        assertEquals(listOf("P0133"), ELM327Protocol.parseDTCs("7E8 04 47 01 01 33", isPending = true).map { it.code })
        assertEquals(listOf("P0133"), ELM327Protocol.parseDTCs("48 6B 10 47 01 33 00 00 00", isPending = true).map { it.code })
    }

    @Test
    fun rejectsMode01NegativeResponsesInsteadOfDecodingThemAsSensorValues() {
        assertEquals(null, ELM327Protocol.parseResponse("012F", "7F0111"))
        assertEquals(null, ELM327Protocol.parseResponse("0146", "7F0111"))
        assertEquals(null, ELM327Protocol.parseResponse("0110", "7F0112"))
    }

    @Test
    fun mode01ParserRequiresMatchingPositiveServiceAndPid() {
        assertEquals(null, ELM327Protocol.parseResponse("012F", "410C1AF8"))
        assertEquals(null, ELM327Protocol.parseResponse("012F", "7E8037F0111"))
        assertEquals(57.2549f, ELM327Protocol.parseResponse("012F", "7E803412F92") as Float, 0.001f)
        assertEquals(1, ELM327Protocol.parseResponse("0146", "7E803414629"))
    }

}
