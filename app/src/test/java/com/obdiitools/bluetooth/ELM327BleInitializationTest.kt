package com.obdiitools.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ELM327BleInitializationTest {
    @Test
    fun unsupportedOptionalCommandDoesNotAbortInitialization() {
        assertFalse(shouldAbortBleInitialization(required = false, response = listOf("?")))
        assertFalse(shouldAbortBleInitialization(required = false, response = emptyList()))
        assertFalse(shouldAbortBleInitialization(required = false, response = listOf("ERROR")))
    }

    @Test
    fun rejectedRequiredCommandAbortsInitialization() {
        assertTrue(shouldAbortBleInitialization(required = true, response = listOf("?")))
        assertTrue(shouldAbortBleInitialization(required = true, response = listOf("ERROR")))
        assertTrue(shouldAbortBleInitialization(required = true, response = listOf("UNABLE TO CONNECT")))
        assertTrue(shouldAbortBleInitialization(required = true, response = emptyList()))
    }

    @Test
    fun successfulRequiredCommandDoesNotAbortInitialization() {
        assertFalse(shouldAbortBleInitialization(required = true, response = listOf("OK")))
    }
}
