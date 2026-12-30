package com.obdiitools.bluetooth

/**
 * Hardware CAN receive filter for ATMA monitoring (ELM327 ATCF/ATCM).
 * A frame passes when (id and mask) == (filterId and mask); mask bit 1
 * means "this bit must match". Full-bus ATMA overwhelms clone adapters
 * (BUFFER FULL / prompt bail-out many times per second), so targeted
 * captures filter in hardware and only matching frames reach the phone.
 */
data class CanMonitorFilter(val filterId: Int, val mask: Int) {

    /** ELM327 setup commands replacing the accept-all ATCF 000/ATCM 000. */
    fun setupCommands(): List<String> = listOf(
        "ATCF %03X".format(filterId),
        "ATCM %03X".format(mask),
    )

    fun describe(): String = "ATCF %03X / ATCM %03X".format(filterId, mask)

    companion object {
        /**
         * Tightest filter passing exactly the given 11-bit IDs where they
         * share bits: mask clears every bit where IDs disagree. E.g.
         * 284+285 -> filter 284, mask 7FE (passes only 284 and 285).
         */
        fun forIds(ids: List<Int>): CanMonitorFilter {
            require(ids.isNotEmpty()) { "at least one CAN ID required" }
            var differing = 0
            for (id in ids) differing = differing or (id xor ids.first())
            val mask = differing.inv() and 0x7FF
            return CanMonitorFilter(ids.first() and mask, mask)
        }

        fun forHexIds(ids: List<String>): CanMonitorFilter =
            forIds(ids.map { it.toInt(16) })
    }
}
