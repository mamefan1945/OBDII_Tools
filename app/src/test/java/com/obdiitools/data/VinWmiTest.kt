package com.obdiitools.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VinWmiTest {
    @Test
    fun mapsNissanWmisToNissan() {
        // 3N1 = Nissan Mexico (e.g. Sentra); JN1/JN8 = Nissan Japan;
        // 1N4/1N6/5N1 = Nissan US.
        assertEquals("Nissan", VinWmi.makeForVin("3N1AB7AP7FY327967"))
        assertEquals("Nissan", VinWmi.makeForVin("JN1AZ4EH7DM123456"))
        assertEquals("Nissan", VinWmi.makeForVin("JN8AT2MV7BW123456"))
        assertEquals("Nissan", VinWmi.makeForVin("1N4AL3AP7JC123456"))
        assertEquals("Nissan", VinWmi.makeForVin("1N6AD0ER7JN123456"))
        assertEquals("Nissan", VinWmi.makeForVin("5N1AT2MV7JC123456"))
    }

    @Test
    fun mapsMazdaWmisToMazda() {
        assertEquals("Mazda", VinWmi.makeForVin("JM3KFBDM7L0123456"))
        assertEquals("Mazda", VinWmi.makeForVin("JM1BPBDM7M1123456"))
        assertEquals("Mazda", VinWmi.makeForVin("3MZBPBDM7M1123456"))
    }

    @Test
    fun returnsNullForUnmappedOrMalformedVins() {
        assertNull(VinWmi.makeForVin("1HGCM82633A123456")) // Honda: no vehicle-specific logic
        assertNull(VinWmi.makeForVin("3N1AB7AP7FY32796")) // 16 chars
        assertNull(VinWmi.makeForVin(""))
        assertNull(VinWmi.makeForVin(null))
    }

    @Test
    fun normalizesCaseAndSeparators() {
        assertEquals("Nissan", VinWmi.makeForVin("3n1ab7ap7fy327967"))
    }
}
