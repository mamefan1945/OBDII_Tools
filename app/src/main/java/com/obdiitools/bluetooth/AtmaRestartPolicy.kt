package com.obdiitools.bluetooth

/**
 * Decides whether an ATMA monitor stream that stopped (adapter returned to
 * its command prompt, BUFFER FULL, STOPPED) should be restarted.
 *
 * Clone ELM327 adapters (e.g. Veepeak Bluetooth Classic, ELM327v1.5) bail
 * out of ATMA almost immediately under full-bus traffic, then work again
 * when ATMA is re-issued. Restarting is therefore the normal path, not an
 * error. Give up only after [maxConsecutiveZeroFrameStops] stops in a row
 * that produced no frames at all, which indicates a genuinely dead stream
 * rather than a buffer-full bail-out.
 */
internal class AtmaRestartPolicy(
    private val maxConsecutiveZeroFrameStops: Int = 5,
) {
    var restartCount: Int = 0
        private set

    private var consecutiveZeroFrameStops: Int = 0

    /**
     * Record one stream stop after [framesSinceStart] frame lines were
     * emitted since ATMA was (re-)issued. Returns true if ATMA should be
     * re-issued, false if the monitor should fail with a diagnostic.
     */
    fun onStreamStopped(framesSinceStart: Int): Boolean {
        if (framesSinceStart > 0) {
            consecutiveZeroFrameStops = 0
        } else {
            consecutiveZeroFrameStops++
            if (consecutiveZeroFrameStops >= maxConsecutiveZeroFrameStops) return false
        }
        restartCount++
        return true
    }
}

/** Synthetic status line emitted into the raw monitor flow on each restart. */
internal fun atmaRestartStatusLine(restartCount: Int, reason: String): String =
    "#ATMA_RESTART count=$restartCount reason=${reason.replace(Regex("\\s+"), "_")}"

internal fun parseAtmaRestartCount(line: String): Int? {
    if (!line.startsWith("#ATMA_RESTART")) return null
    return Regex("count=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull()
}
