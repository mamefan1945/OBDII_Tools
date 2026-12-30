package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NissanWheelSpeedProtocolTest {
    private fun hex(s: String): ByteArray =
        s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test fun frontFrameValidationVector() {
        val d = NissanWheelSpeedProtocol.decode(0x284, hex("28 E9 28 FA 13 AA EC 62"), 1000L)!!
        assertEquals(52.365, d.frontRightKph!!, 0.001)
        assertEquals(52.45, d.frontLeftKph!!, 0.001)
        assertEquals(50.34, d.vehicleSpeedKph!!, 0.001)
        assertNull(d.rearLeftKph)
    }

    @Test fun rearFrameValidationVector() {
        val d = NissanWheelSpeedProtocol.decode(0x285, hex("28 AB 28 A6 32 00 EB 45"), 1000L)!!
        assertEquals(52.055, d.rearRightKph!!, 0.001)
        assertEquals(52.03, d.rearLeftKph!!, 0.001)
        assertEquals(50.0, d.vehicleSpeedKph!!, 0.001)
    }

    @Test fun zeroAtRestAndMerge() {
        val front = NissanWheelSpeedProtocol.decode(0x284, ByteArray(8), 1L)!!
        val rear = NissanWheelSpeedProtocol.decode(0x285, ByteArray(8), 2L)!!
        val merged = NissanWheelSpeedProtocol.merge(front, rear)
        assertEquals(0.0, merged.meanKph!!, 0.001)
        assertEquals(0.0, merged.spreadKph!!, 0.001)
    }

    @Test fun rejectsOtherIdsAndShortFrames() {
        assertNull(NissanWheelSpeedProtocol.decode(0x286, ByteArray(8), 0L))
        assertNull(NissanWheelSpeedProtocol.decode(0x284, ByteArray(4), 0L))
    }
}
