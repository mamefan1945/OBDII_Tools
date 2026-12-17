package com.obdiitools.bluetooth

/**
 * Incrementally assembles ELM terminal output across arbitrary transport chunk boundaries.
 * A response is complete only after the ELM prompt ('>') is received.
 */
internal class ElmResponseAccumulator {
    private val currentLine = StringBuilder()
    private val completedLines = mutableListOf<String>()

    var promptReceived: Boolean = false
        private set

    val partialLine: String
        get() = currentLine.toString().replace(" ", "").trim()

    val lines: List<String>
        get() = completedLines.toList()

    /** Includes an unterminated final fragment for diagnostics after a timeout. */
    fun snapshotLines(): List<String> = buildList {
        addAll(completedLines)
        partialLine.takeIf { it.isNotBlank() }?.let(::add)
    }

    fun append(bytes: ByteArray) {
        if (promptReceived) return
        for (byte in bytes) {
            val char = byte.toInt().toChar()
            when {
                char == '>' -> {
                    finishLine()
                    promptReceived = true
                    return
                }
                char == '\r' || char == '\n' -> finishLine()
                char != '\u0000' -> currentLine.append(char)
            }
        }
    }

    private fun finishLine() {
        val line = currentLine.toString().replace(" ", "").trim()
        if (line.isNotBlank()) completedLines.add(line)
        currentLine.clear()
    }
}