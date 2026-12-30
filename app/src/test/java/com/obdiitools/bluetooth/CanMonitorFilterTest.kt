package com.obdiitools.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanMonitorFilterTest {

    private fun passes(filter: CanMonitorFilter, id: Int): Boolean =
        (id and filter.mask) == (filter.filterId and filter.mask)

    @Test
    fun wheelPair284_285PassesOnlyThoseIds() {
        val filter = CanMonitorFilter.forHexIds(listOf("284", "285"))
        assertEquals(0x284, filter.filterId)
        assertEquals(0x7FE, filter.mask)
        assertTrue(passes(filter, 0x284))
        assertTrue(passes(filter, 0x285))
        assertTrue(!passes(filter, 0x286))
        assertTrue(!passes(filter, 0x280))
        assertTrue(!passes(filter, 0x354))
        assertEquals(listOf("ATCF 284", "ATCM 7FE"), filter.setupCommands())
    }

    @Test
    fun singleIdMaskIsExact() {
        val filter = CanMonitorFilter.forIds(listOf(0x284))
        assertEquals(0x7FF, filter.mask)
        assertTrue(passes(filter, 0x284))
        assertTrue(!passes(filter, 0x285))
    }

    @Test
    fun altPair29A_29B() {
        val filter = CanMonitorFilter.forHexIds(listOf("29A", "29B"))
        assertEquals(0x7FE, filter.mask)
        assertTrue(passes(filter, 0x29A))
        assertTrue(passes(filter, 0x29B))
        assertTrue(!passes(filter, 0x284))
    }
}
