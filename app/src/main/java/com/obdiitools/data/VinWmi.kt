package com.obdiitools.data

/**
 * Local make identification from a VIN's World Manufacturer Identifier
 * (first three characters). This is a fallback for when the online NHTSA
 * decode fails or returns a blank make: vehicle-specific capture (Nissan
 * CVT7 polling, Mazda CX-5 polling) must not silently depend on network
 * availability. Only makes the app has vehicle-specific logic for are
 * mapped; anything else returns null. A successful online decode always
 * wins over this fallback.
 */
object VinWmi {
    private val MAKE_BY_WMI: Map<String, String> = buildMap {
        // Nissan (Japan, US, Mexico, UK, Thailand/India plants)
        listOf("JN1", "JN6", "JN8", "JNK", "1N4", "1N6", "3N1", "5N1", "SJN", "MNT")
            .forEach { put(it, "Nissan") }
        // Mazda (Japan, Mexico, Europe)
        listOf("JM1", "JM3", "JM6", "JM7", "JMZ", "3MZ")
            .forEach { put(it, "Mazda") }
    }

    /** Make for [vin]'s WMI, or null if the VIN is malformed or unmapped. */
    fun makeForVin(vin: String?): String? {
        val normalized = vin.orEmpty().uppercase().filter { it.isLetterOrDigit() }
        if (normalized.length != 17) return null
        return MAKE_BY_WMI[normalized.take(3)]
    }
}
