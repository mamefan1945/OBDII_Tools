package com.obdiitools.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionBackupCsvTest {
    @Test
    fun parsesQuotedCommasAndEscapedQuotes() {
        assertEquals(
            listOf(listOf("timestamp_ms", "diagnostic_event_detail"), listOf("1000", "ECU=7E1, response=\"OK\"")),
            parseCsvRecords("timestamp_ms,diagnostic_event_detail\n1000,\"ECU=7E1, response=\"\"OK\"\"\"")
        )
    }

    @Test
    fun preservesNewlinesInsideQuotedDiagnosticCells() {
        assertEquals(
            listOf(listOf("a", "b"), listOf("1", "line one\nline two"), listOf("2", "end")),
            parseCsvRecords("a,b\r\n1,\"line one\nline two\"\r\n2,end")
        )
    }
    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnterminatedQuotedCell() {
        parseCsvRecords("a,b\n1,\"truncated")
    }

}
