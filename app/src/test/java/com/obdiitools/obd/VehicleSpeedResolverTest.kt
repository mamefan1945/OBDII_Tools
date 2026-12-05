package com.obdiitools.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VehicleSpeedResolverTest {
    @Test
    fun prefersFreshAgreeingMazdaWheelSpeeds() {
        val result = VehicleSpeedResolver.resolve(
            make = "Mazda",
            model = "CX-5",
            obdSpeedKph = 48,
            obdCapturedAtMs = 9_900L,
            wheelSpeeds = listOf(50, 51, 50, 50).map {
                WheelSpeedObservation(it, 9_800L)
            },
            nowMs = 10_000L,
        )

        assertEquals(VehicleSpeedSource.MAZDA_DSC_WHEEL_AVERAGE, result?.source)
        assertEquals(50, result?.speedKph)
        assertEquals(4, result?.contributingWheelCount)
        assertEquals(1, result?.wheelSpreadKph)
    }

    @Test
    fun rejectsOneWheelOutlierAndUsesThreeAgreeingChannels() {
        val result = VehicleSpeedResolver.resolve(
            make = "Mazda",
            model = "CX-5",
            obdSpeedKph = 48,
            obdCapturedAtMs = 9_900L,
            wheelSpeeds = listOf(60, 61, 60, 95).mapIndexed { index, speed ->
                WheelSpeedObservation(speed, 9_700L + index * 100L)
            },
            nowMs = 10_000L,
        )

        assertEquals(VehicleSpeedSource.MAZDA_DSC_WHEEL_AVERAGE, result?.source)
        assertEquals(60, result?.speedKph)
        assertEquals(3, result?.contributingWheelCount)
    }

    @Test
    fun fallsBackToFreshObdWhenWheelReadingsAreIncomplete() {
        val result = VehicleSpeedResolver.resolve(
            make = "Mazda",
            model = "CX-5",
            obdSpeedKph = 72,
            obdCapturedAtMs = 9_900L,
            wheelSpeeds = listOf(
                WheelSpeedObservation(73, 9_900L),
                WheelSpeedObservation(72, 9_900L),
            ),
            nowMs = 10_000L,
        )

        assertEquals(VehicleSpeedSource.OBD_PID_0D, result?.source)
        assertEquals(72, result?.speedKph)
    }

    @Test
    fun rejectsWheelReadingsThatAreTooOldOrTooFarApartInTime() {
        val old = VehicleSpeedResolver.resolve(
            make = "Mazda",
            model = "CX-5",
            obdSpeedKph = null,
            obdCapturedAtMs = null,
            wheelSpeeds = listOf(70, 70, 70).map {
                WheelSpeedObservation(it, 8_000L)
            },
            nowMs = 10_000L,
        )
        val skewed = VehicleSpeedResolver.resolve(
            make = "Mazda",
            model = "CX-5",
            obdSpeedKph = null,
            obdCapturedAtMs = null,
            wheelSpeeds = listOf(
                WheelSpeedObservation(70, 8_500L),
                WheelSpeedObservation(70, 9_500L),
                WheelSpeedObservation(70, 10_000L),
            ),
            nowMs = 10_000L,
        )

        assertNull(old)
        assertNull(skewed)
    }

    @Test
    fun doesNotPromoteUnvalidatedWheelSpeedsForOtherVehicles() {
        val result = VehicleSpeedResolver.resolve(
            make = "Nissan",
            model = "Sentra",
            obdSpeedKph = 80,
            obdCapturedAtMs = 9_900L,
            wheelSpeeds = listOf(82, 82, 82, 82).map {
                WheelSpeedObservation(it, 9_900L)
            },
            nowMs = 10_000L,
        )

        assertEquals(VehicleSpeedSource.OBD_PID_0D, result?.source)
        assertEquals(80, result?.speedKph)
    }

    @Test
    fun returnsNoReadingWhenEveryVehicleSourceIsStale() {
        val result = VehicleSpeedResolver.resolve(
            make = "Nissan",
            model = "Sentra",
            obdSpeedKph = 80,
            obdCapturedAtMs = 1_000L,
            wheelSpeeds = emptyList(),
            nowMs = 10_000L,
        )

        assertNull(result)
    }
}
