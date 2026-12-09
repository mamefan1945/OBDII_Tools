package com.obdiitools.util

import com.obdiitools.data.SessionDataPoint
import com.obdiitools.data.SessionEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExporterOptionsTest {
    private val session = SessionEntity(startTimeMs = 1_000L, endTimeMs = 2_000L)
    private val point = SessionDataPoint(
        sessionId = 1L,
        timestampMs = 1_000L,
        obdTimestampMs = 1_000L,
        speedKph = 50,
        cvtSpeedKph = 45,
        cvtTimestampMs = 1_000L,
        latitude = 40.0,
        longitude = -111.0,
        gpsSpeedKph = 52f,
        gpsTimestampMs = 1_000L,
    )

    @Test
    fun excludingObdTelemetryDoesNotLeakObdDerivedGpsOrCvtColumns() {
        val csv = SessionExporter.buildCsv(
            session,
            listOf(point),
            SessionShareOptions(
                includeVehicleDetails = false,
                includeTripStatistics = false,
                includeObdTelemetry = false,
                includeCvtTelemetry = true,
                includeGps = true,
                includeMazdaTcmTelemetry = false,
            ),
        )
        val header = csv.lineSequence().first { it.startsWith("timestamp_ms,") }
        assertTrue(header.contains("gps_speed_kph"))
        assertTrue(header.contains("cvt_speed_kph"))
        assertFalse(header.contains("obd_timestamp_ms"))
        assertFalse(header.contains("gps_obd_time_delta_ms"))
        assertFalse(header.contains("speed_calibration_pair_eligible"))
        assertFalse(header.contains("gps_minus_obd_speed_kph"))
        assertFalse(header.contains("obd_minus_cvt_speed_kph"))
    }

    @Test
    fun includingObdTelemetryAddsDerivedAlignmentColumns() {
        val csv = SessionExporter.buildCsv(
            session,
            listOf(point),
            SessionShareOptions(
                includeVehicleDetails = false,
                includeTripStatistics = false,
                includeObdTelemetry = true,
                includeCvtTelemetry = true,
                includeGps = true,
                includeMazdaTcmTelemetry = false,
            ),
        )
        val header = csv.lineSequence().first { it.startsWith("timestamp_ms,") }
        assertTrue(header.contains("obd_timestamp_ms"))
        assertTrue(header.contains("gps_obd_time_delta_ms"))
        assertTrue(header.contains("speed_calibration_pair_eligible"))
        assertTrue(header.contains("gps_minus_obd_speed_kph"))
        assertTrue(header.contains("obd_minus_cvt_speed_kph"))
    }
}
