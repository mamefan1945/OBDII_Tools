package com.obdiitools.util

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.obdiitools.data.SessionDataPoint
import com.obdiitools.data.SessionEntity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SessionShareOptions(
    val includeVehicleDetails: Boolean = true,
    val includeTripStatistics: Boolean = true,
    val includeObdTelemetry: Boolean = true,
    val includeCvtTelemetry: Boolean = true,
    val includeGps: Boolean = true,
    val includeMazdaTcmTelemetry: Boolean = true,
    val includeDiagnostics: Boolean = true,
    val includeMotionTelemetry: Boolean = true,
)

object SessionExporter {

    private fun formatFilename(timestampMs: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestampMs))

    private fun formatTimestamp(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))

    fun buildShareIntent(
        context: Context,
        session: SessionEntity,
        points: List<SessionDataPoint>,
        options: SessionShareOptions = SessionShareOptions(),
    ): Intent {
        val csv = buildCsv(session, points, options)
        val filename = "session_${formatFilename(session.startTimeMs)}_${session.id}.csv"
        val dir = File(context.cacheDir, "exports").also { it.mkdirs() }
        val file = File(dir, filename).also { it.writeText(csv) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "OBD Session – ${formatTimestamp(session.startTimeMs)}")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    internal fun buildCsv(
        session: SessionEntity,
        points: List<SessionDataPoint>,
        options: SessionShareOptions,
    ): String {
        val slips = if (options.includeCvtTelemetry) {
            points.mapNotNull { point -> point.cvtSlipRpm?.let { (point.cvtTimestampMs ?: point.timestampMs) to it } }.sortedBy { it.first }
        } else emptyList()
        val endpointSamples = slips.filter { isSlipEndpoint(it.second) }
        val endpointPercent = if (slips.isEmpty()) 0.0 else endpointSamples.size * 100.0 / slips.size
        val longestEndpointRunMs = longestEndpointRunMs(slips)

        val sb = StringBuilder()
        sb.appendLine("# OBDII Tools Session Export")
        if (options.includeVehicleDetails) {
            sb.appendLine("# Device,${csvSafeCell(session.deviceName)}")
            session.vin?.takeIf { it.isNotBlank() }?.let { sb.appendLine("# VIN,${csvSafeCell(it)}") }
            if (session.make.isNotBlank()) sb.appendLine("# Make,${csvSafeCell(session.make)}")
            if (session.model.isNotBlank()) sb.appendLine("# Model,${csvSafeCell(session.model)}")
            if (session.make.isNotBlank() || session.model.isNotBlank()) {
                val vehicle = listOf(session.make, session.model).filter { it.isNotBlank() }.joinToString(" ")
                sb.appendLine("# Vehicle,${csvSafeCell(vehicle)}")
            }
            sb.appendLine("# Adapter Transport,${csvSafeCell(session.transport)}")
            sb.appendLine("# Adapter Address,${csvSafeCell(session.deviceAddress)}")
            sb.appendLine("# Adapter ATI,${csvSafeCell(session.adapterAti)}")
            sb.appendLine("# Adapter Description,${csvSafeCell(session.adapterDescription)}")
            sb.appendLine("# Adapter Manufacturer,${csvSafeCell(session.adapterManufacturer)}")
            sb.appendLine("# Adapter Manufacturer Data,${csvSafeCell(session.adapterManufacturerData)}")
            sb.appendLine("# Adapter Identification Evidence,${csvSafeCell(session.adapterIdentificationEvidence)}")
            sb.appendLine("# Adapter Service UUIDs,${csvSafeCell(session.adapterServiceUUIDs)}")
            session.adapterRssi?.let { sb.appendLine("# Adapter RSSI,$it") }
            sb.appendLine("# Adapter Model,${csvSafeCell(session.adapterModel)}")
            sb.appendLine("# Adapter Model Confidence,${csvSafeCell(session.adapterModelConfidence)}")
        }
        sb.appendLine("# Start,${formatTimestamp(session.startTimeMs)}")
        sb.appendLine("# Data rows,${points.size}")
        session.endTimeMs?.let { sb.appendLine("# End,${formatTimestamp(it)}") }
        if (options.includeTripStatistics) {
            session.endTimeMs?.let {
                val durMin = (it - session.startTimeMs) / 60_000
                sb.appendLine("# Duration,${durMin} min")
            }
            session.distanceKm?.let { sb.appendLine("# Distance,${"%.2f".format(Locale.US, it)} km") }
            session.totalFuelLitres?.let { sb.appendLine("# Total Fuel,${"%.3f".format(Locale.US, it)} L") }
            session.maxRpm?.let { sb.appendLine("# Max RPM,$it") }
            session.maxSpeedKph?.let { sb.appendLine("# Max Speed,$it kph") }
            session.maxCoolantTempC?.let { sb.appendLine("# Max Coolant,$it C") }
        }
        val calibration = if (options.includeGps && options.includeObdTelemetry) {
            SpeedCalibrationAnalyzer.analyze(points)
        } else null
        if (calibration != null) {
            sb.appendLine("# Speed calibration method,independent GPS/OBD streams with bounded linear interpolation")
            sb.appendLine("# Speed calibration minimum GPS speed,20 km/h")
            sb.appendLine("# Speed calibration maximum OBD bracket distance,1500 ms on each side")
            sb.appendLine("# Speed calibration maximum GPS speed accuracy,2.5 m/s when provided")
            sb.appendLine("# Speed calibration stability,GPS and interpolated OBD speed range each <=2.5 km/h")
            sb.appendLine("# Speed calibration target duration,10 sec")
            sb.appendLine("# Speed calibration minimum samples per window,8")
            sb.appendLine("# Speed calibration correction aggregation,median of qualifying window factors")
            sb.appendLine("# Speed calibration aligned GPS samples,${calibration.interpolatedSampleCount}")
            sb.appendLine("# Speed calibration qualifying windows,${calibration.completedWindows}")
            calibration.factor?.let { factor ->
                sb.appendLine("# Proposed speed correction factor,${"%.6f".format(Locale.US, factor)}")
                sb.appendLine("# Calibration GPS average,${"%.2f".format(Locale.US, calibration.averageGpsKph)} km/h")
                sb.appendLine("# Calibration OBD average,${"%.2f".format(Locale.US, calibration.averageObdKph)} km/h")
                sb.appendLine("# Calibration samples,${calibration.sampleCount}")
                sb.appendLine("# Calibration duration,${"%.2f".format(Locale.US, calibration.durationSeconds)} sec")
            } ?: sb.appendLine("# Proposed speed correction factor,not available — no complete stable 10-second window")
            sb.appendLine("# Calibration is diagnostic only; live vehicle speed is not modified.")
        }
        if (options.includeCvtTelemetry) {
            sb.appendLine("# CVT slip endpoint candidates,${endpointSamples.size} of ${slips.size} samples (${"%.1f".format(Locale.US, endpointPercent)}%)")
            sb.appendLine("# Longest endpoint run,${"%.1f".format(Locale.US, longestEndpointRunMs / 1000.0)} sec")
            sb.appendLine("# Endpoint means signed-byte limit (+127 or -128); it is not proof of physical sensor saturation.")
            sb.appendLine("# Raw slip byte is reconstructed losslessly from the signed decoded byte.")
        }

        val columns = mutableListOf("timestamp_ms", "elapsed_sec")
        if (options.includeObdTelemetry) columns += listOf(
            "rpm", "speed_kph", "coolant_c", "throttle_pct", "engine_load_pct",
            "maf_g_s", "fuel_level_pct", "battery_v", "ambient_temp_c",
            "stft_b1_pct", "ltft_b1_pct", "stft_b2_pct", "ltft_b2_pct", "timing_advance_deg", "intake_air_temp_c", "throttle_relative_pct", "throttle_b_pct", "throttle_commanded_pct", "accel_pedal_d_pct", "accel_pedal_e_pct", "accel_pedal_f_pct", "accel_pedal_relative_pct",
        )
        if (options.includeCvtTelemetry) {
            columns += listOf("cvt_speed_kph", "cvt_speed_aux_byte6_raw")
            if (options.includeObdTelemetry) columns += "obd_minus_cvt_speed_kph"
            columns += listOf(
                "cvt_engine_rpm", "cvt_slip_rpm", "cvt_slip_raw_hex",
                "cvt_slip_endpoint_candidate", "cvt_temp_c", "cvt_ratio",
                "cvt_primary_pressure_mpa", "cvt_secondary_pressure_mpa",
                "cvt_target_secondary_pressure_mpa",
            )
        }
        if (options.includeMazdaTcmTelemetry) columns += listOf(
            "mazda_selected_gear", "mazda_transmission_temp_c",
            "mazda_front_left_wheel_speed_kph", "mazda_front_right_wheel_speed_kph",
            "mazda_rear_left_wheel_speed_kph", "mazda_rear_right_wheel_speed_kph",
            "mazda_wheel_speed_count", "mazda_wheel_speed_mean_kph",
            "mazda_wheel_speed_spread_kph",
            "nissan_front_left_wheel_speed_kph", "nissan_front_right_wheel_speed_kph",
            "nissan_rear_left_wheel_speed_kph", "nissan_rear_right_wheel_speed_kph",
            "nissan_wheel_speed_mean_kph", "nissan_wheel_speed_spread_kph",
            "nissan_wheel_speed_timestamp_ms",
        )
        if (options.includeDiagnostics) columns += listOf("diagnostic_event_type", "diagnostic_event_detail")
        if (options.includeGps) {
            columns += listOf(
                "latitude", "longitude", "gps_accuracy_m", "gps_speed_kph", "gps_timestamp_ms",
            )
            if (options.includeObdTelemetry) columns += listOf(
                "obd_timestamp_ms", "gps_obd_time_delta_ms",
                "speed_calibration_pair_eligible", "gps_minus_obd_speed_kph",
            )
            columns += listOf("gps_speed_accuracy_mps", "gps_bearing_deg", "gps_bearing_accuracy_deg")
        }
        if (options.includeCvtTelemetry) columns += "cvt_timestamp_ms"
        if (options.includeMotionTelemetry) columns += listOf(
            "accelerometer_timestamp_ms", "linear_accel_x_mps2",
            "linear_accel_y_mps2", "linear_accel_z_mps2", "gyroscope_timestamp_ms",
            "gyro_x_rad_s", "gyro_y_rad_s", "gyro_z_rad_s",
        )
        sb.appendLine(columns.joinToString(","))

        for (pt in points.sortedBy { it.timestampMs }) {
            val row = mutableListOf<String>()
            row += pt.timestampMs.toString()
            row += "%.1f".format(Locale.US, (pt.timestampMs - session.startTimeMs) / 1000f)
            if (options.includeObdTelemetry) row += listOf(
                pt.rpm?.toString().orEmpty(),
                pt.speedKph?.toString().orEmpty(),
                pt.coolantTempC?.toString().orEmpty(),
                pt.throttlePercent?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                pt.engineLoadPercent?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                pt.mafGramsPerSec?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.fuelLevelPercent?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                pt.batteryVoltage?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.ambientTempC?.toString().orEmpty(),
                pt.stftBank1Pct?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.ltftBank1Pct?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.stftBank2Pct?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.ltftBank2Pct?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.timingAdvanceDeg?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.intakeAirTempC?.toString().orEmpty(),
                pt.throttleRelativePercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.throttleBPercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.throttleCommandedPercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.accelPedalDPercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.accelPedalEPercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.accelPedalFPercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                pt.accelPedalRelativePercent?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
            )
            if (options.includeCvtTelemetry) {
                row += listOf(
                    pt.cvtSpeedKph?.toString().orEmpty(),
                    pt.cvtSpeedAuxByte6Raw?.toString().orEmpty(),
                )
                if (options.includeObdTelemetry) row += if (
                    pt.speedKph != null && pt.cvtSpeedKph != null &&
                    pt.obdTimestampMs != null && pt.cvtTimestampMs != null &&
                    kotlin.math.abs(pt.obdTimestampMs - pt.cvtTimestampMs) <= 300L
                ) (pt.speedKph - pt.cvtSpeedKph).toString() else ""
                row += listOf(
                    pt.cvtEngineRpm?.toString().orEmpty(),
                    pt.cvtSlipRpm?.toString().orEmpty(),
                    pt.cvtSlipRpm?.let(::rawSlipHex).orEmpty(),
                    pt.cvtSlipRpm?.let { isSlipEndpoint(it).toString() }.orEmpty(),
                    pt.cvtTempC?.toString().orEmpty(),
                    pt.cvtRatio?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.cvtPrimaryPressureMpa?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.cvtSecondaryPressureMpa?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.cvtTargetSecondaryPressureMpa?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                )
            }
            if (options.includeMazdaTcmTelemetry) {
                val wheelSpeeds = listOfNotNull(
                    pt.mazdaFrontLeftWheelSpeedKph,
                    pt.mazdaFrontRightWheelSpeedKph,
                    pt.mazdaRearLeftWheelSpeedKph,
                    pt.mazdaRearRightWheelSpeedKph,
                ).map { it.toDouble() }
                val wheelMean = wheelSpeeds.takeIf { it.isNotEmpty() }?.average()
                val wheelSpread = wheelSpeeds.takeIf { it.size >= 2 }
                    ?.let { it.maxOrNull()!! - it.minOrNull()!! }
                row += listOf(
                    pt.mazdaSelectedGear.orEmpty(),
                    pt.mazdaTransmissionTempC?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    pt.mazdaFrontLeftWheelSpeedKph?.toString().orEmpty(),
                    pt.mazdaFrontRightWheelSpeedKph?.toString().orEmpty(),
                    pt.mazdaRearLeftWheelSpeedKph?.toString().orEmpty(),
                    pt.mazdaRearRightWheelSpeedKph?.toString().orEmpty(),
                    wheelSpeeds.size.toString(),
                    wheelMean?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    wheelSpread?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                )
                val nissanSpeeds = listOfNotNull(
                    pt.nissanFrontLeftWheelSpeedKph, pt.nissanFrontRightWheelSpeedKph,
                    pt.nissanRearLeftWheelSpeedKph, pt.nissanRearRightWheelSpeedKph,
                )
                row += listOf(
                    pt.nissanFrontLeftWheelSpeedKph?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.nissanFrontRightWheelSpeedKph?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.nissanRearLeftWheelSpeedKph?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.nissanRearRightWheelSpeedKph?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    nissanSpeeds.takeIf { it.size == 4 }?.average()
                        ?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    nissanSpeeds.takeIf { it.size == 4 }
                        ?.let { it.maxOrNull()!! - it.minOrNull()!! }
                        ?.let { "%.3f".format(Locale.US, it) }.orEmpty(),
                    pt.nissanWheelSpeedTimestampMs?.toString().orEmpty(),
                )
            }
            if (options.includeDiagnostics) row += listOf(
                pt.diagnosticEventType?.let(::csvSafeCell).orEmpty(),
                pt.diagnosticEventDetail?.let(::csvSafeCell).orEmpty(),
            )
            if (options.includeGps) {
                row += listOf(
                    pt.latitude?.let { "%.7f".format(Locale.US, it) }.orEmpty(),
                    pt.longitude?.let { "%.7f".format(Locale.US, it) }.orEmpty(),
                    pt.accuracy?.let { "%.1f".format(Locale.US, it) }.orEmpty(),
                    pt.gpsSpeedKph?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    pt.gpsTimestampMs?.toString().orEmpty(),
                )
                if (options.includeObdTelemetry) row += listOf(
                    pt.obdTimestampMs?.toString().orEmpty(),
                    if (pt.gpsTimestampMs != null && pt.obdTimestampMs != null) (pt.gpsTimestampMs - pt.obdTimestampMs).toString() else "",
                    SpeedCalibrationAnalyzer.isEligiblePair(pt).toString(),
                    if (pt.gpsSpeedKph != null && pt.speedKph != null &&
                        pt.gpsTimestampMs != null && pt.obdTimestampMs != null &&
                        kotlin.math.abs(pt.gpsTimestampMs - pt.obdTimestampMs) <= 300L &&
                        SpeedCalibrationAnalyzer.isEligiblePair(pt))
                        "%.2f".format(Locale.US, pt.gpsSpeedKph - pt.speedKph) else "",
                )
                row += listOf(
                    pt.gpsSpeedAccuracyMps?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    pt.gpsBearingDegrees?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                    pt.gpsBearingAccuracyDegrees?.let { "%.2f".format(Locale.US, it) }.orEmpty(),
                )
            }
            if (options.includeCvtTelemetry) row += pt.cvtTimestampMs?.toString().orEmpty()
            if (options.includeMotionTelemetry) row += listOf(
                pt.accelerometerTimestampMs?.toString().orEmpty(),
                pt.linearAccelerationX?.let { "%.4f".format(Locale.US, it) }.orEmpty(),
                pt.linearAccelerationY?.let { "%.4f".format(Locale.US, it) }.orEmpty(),
                pt.linearAccelerationZ?.let { "%.4f".format(Locale.US, it) }.orEmpty(),
                pt.gyroscopeTimestampMs?.toString().orEmpty(),
                pt.gyroscopeX?.let { "%.5f".format(Locale.US, it) }.orEmpty(),
                pt.gyroscopeY?.let { "%.5f".format(Locale.US, it) }.orEmpty(),
                pt.gyroscopeZ?.let { "%.5f".format(Locale.US, it) }.orEmpty(),
            )
            sb.appendLine(row.joinToString(","))
        }
        return sb.toString()
    }

    private fun isSlipEndpoint(slipRpm: Int): Boolean = slipRpm == 127 || slipRpm == -128

    private fun rawSlipHex(slipRpm: Int): String =
        (slipRpm and 0xFF).toString(16).uppercase(Locale.US).padStart(2, '0')

    private fun longestEndpointRunMs(samples: List<Pair<Long, Int>>): Long {
        var runStart: Long? = null
        var previousTime: Long? = null
        var longest = 0L
        for ((time, slip) in samples) {
            if (!isSlipEndpoint(slip)) {
                runStart = null
                previousTime = null
                continue
            }
            if (previousTime == null || time - previousTime > 2500L) runStart = time
            previousTime = time
            val duration = time - (runStart ?: time)
            if (duration > longest) longest = duration
        }
        return longest
    }
}

/** Quote CSV text and neutralize spreadsheet formula prefixes in untrusted fields. */
internal fun csvSafeCell(value: String): String {
    val firstMeaningful = value.dropWhile { it.isWhitespace() }.firstOrNull()
    val safeValue = if (firstMeaningful in listOf('=', '+', '-', '@')) "'$value" else value
    return "\"" + safeValue.replace("\"", "\"\"") + "\""
}
