package com.obdiitools.util

import android.content.Context
import android.net.Uri
import com.obdiitools.data.SessionDataPoint
import com.obdiitools.data.SessionEntity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream


/**
 * RFC 4180-style CSV record reader. Handles quoted commas, doubled quotes,
 * CR/LF inside quoted cells, and both LF and CRLF record separators.
 */
internal fun parseCsvRecords(raw: String): List<List<String>> {
    val records = mutableListOf<List<String>>()
    var record = mutableListOf<String>()
    val field = StringBuilder()
    var inQuotes = false
    var index = 0
    while (index < raw.length) {
        val char = raw[index]
        when {
            char == '"' && inQuotes && index + 1 < raw.length && raw[index + 1] == '"' -> {
                field.append('"')
                index++
            }
            char == '"' -> inQuotes = !inQuotes
            char == ',' && !inQuotes -> {
                record.add(field.toString())
                field.setLength(0)
            }
            (char == '\n' || char == '\r') && !inQuotes -> {
                record.add(field.toString())
                field.setLength(0)
                records.add(record)
                record = mutableListOf()
                if (char == '\r' && index + 1 < raw.length && raw[index + 1] == '\n') index++
            }
            else -> field.append(char)
        }
        index++
    }
    require(!inQuotes) { "CSV contains an unterminated quoted field" }
    if (field.isNotEmpty() || record.isNotEmpty()) {
        record.add(field.toString())
        records.add(record)
    }
    return records
}

data class SessionBackupOptions(
    val includeVehicleDetails: Boolean = true,
    val includeTripStatistics: Boolean = true,
    val includeTelemetry: Boolean = true,
    val includeGps: Boolean = true,
)

data class ImportedSessionBackup(
    val sessions: List<SessionEntity>,
    val pointsByOldId: Map<Long, List<SessionDataPoint>>,
)

object SessionBackup {
    private const val MAX_BACKUP_BYTES = 128 * 1024 * 1024
    private const val MAX_README_BYTES = 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 16

    fun writeBackup(
        context: Context,
        destination: Uri,
        sessions: List<SessionEntity>,
        pointsBySession: Map<Long, List<SessionDataPoint>>,
        options: SessionBackupOptions,
    ) {
        val json = JSONObject().put("format", "obdiitools-session-backup")
            .put("version", 1)
            .put("options", JSONObject()
                .put("vehicleDetails", options.includeVehicleDetails)
                .put("tripStatistics", options.includeTripStatistics)
                .put("telemetry", options.includeTelemetry)
                .put("gps", options.includeGps))
        val sessionArray = JSONArray()
        val pointArray = JSONArray()
        sessions.forEach { s ->
            val item = JSONObject()
                .put("id", s.id)
                .put("startTimeMs", s.startTimeMs)
                .put("endTimeMs", s.endTimeMs ?: JSONObject.NULL)
            if (options.includeTripStatistics) {
                item.put("maxRpm", s.maxRpm ?: JSONObject.NULL)
                    .put("maxSpeedKph", s.maxSpeedKph ?: JSONObject.NULL)
                    .put("maxCoolantTempC", s.maxCoolantTempC ?: JSONObject.NULL)
                    .put("distanceKm", s.distanceKm ?: JSONObject.NULL)
                    .put("totalFuelLitres", s.totalFuelLitres ?: JSONObject.NULL)
            }
            if (options.includeVehicleDetails) {
                item.put("deviceName", s.deviceName).put("make", s.make)
                    .put("model", s.model).put("vin", s.vin ?: JSONObject.NULL)
                    .put("deviceAddress", s.deviceAddress).put("transport", s.transport)
                    .put("adapterAti", s.adapterAti).put("adapterDescription", s.adapterDescription)
                    .put("adapterManufacturerData", s.adapterManufacturerData)
                    .put("adapterManufacturer", s.adapterManufacturer)
                    .put("adapterIdentificationEvidence", s.adapterIdentificationEvidence)
                    .put("adapterServiceUUIDs", s.adapterServiceUUIDs)
                    .put("adapterRssi", s.adapterRssi ?: JSONObject.NULL)
                    .put("adapterModel", s.adapterModel)
                    .put("adapterModelConfidence", s.adapterModelConfidence)
            }
            sessionArray.put(item)
            pointsBySession[s.id].orEmpty().forEach { p ->
                val point = JSONObject().put("sessionId", s.id).put("timestampMs", p.timestampMs)
                    .put("obdTimestampMs", p.obdTimestampMs ?: JSONObject.NULL)
                if (options.includeTelemetry) {
                    point.put("rpm", p.rpm ?: JSONObject.NULL)
                        .put("speedKph", p.speedKph ?: JSONObject.NULL)
                        .put("coolantTempC", p.coolantTempC ?: JSONObject.NULL)
                        .put("throttlePercent", p.throttlePercent ?: JSONObject.NULL)
                        .put("engineLoadPercent", p.engineLoadPercent ?: JSONObject.NULL)
                        .put("mafGramsPerSec", p.mafGramsPerSec ?: JSONObject.NULL)
                        .put("fuelLevelPercent", p.fuelLevelPercent ?: JSONObject.NULL)
                        .put("batteryVoltage", p.batteryVoltage ?: JSONObject.NULL)
                        .put("ambientTempC", p.ambientTempC ?: JSONObject.NULL)
                        .put("stftBank1Pct", p.stftBank1Pct ?: JSONObject.NULL)
                        .put("ltftBank1Pct", p.ltftBank1Pct ?: JSONObject.NULL)
                        .put("stftBank2Pct", p.stftBank2Pct ?: JSONObject.NULL)
                        .put("ltftBank2Pct", p.ltftBank2Pct ?: JSONObject.NULL)
                        .put("timingAdvanceDeg", p.timingAdvanceDeg ?: JSONObject.NULL)
                        .put("intakeAirTempC", p.intakeAirTempC ?: JSONObject.NULL)
                        .put("throttleRelativePercent", p.throttleRelativePercent ?: JSONObject.NULL)
                        .put("throttleBPercent", p.throttleBPercent ?: JSONObject.NULL)
                        .put("throttleCommandedPercent", p.throttleCommandedPercent ?: JSONObject.NULL)
                        .put("accelPedalDPercent", p.accelPedalDPercent ?: JSONObject.NULL)
                        .put("accelPedalEPercent", p.accelPedalEPercent ?: JSONObject.NULL)
                        .put("accelPedalFPercent", p.accelPedalFPercent ?: JSONObject.NULL)
                        .put("accelPedalRelativePercent", p.accelPedalRelativePercent ?: JSONObject.NULL)
                        .put("diagnosticEventType", p.diagnosticEventType ?: JSONObject.NULL)
                        .put("diagnosticEventDetail", p.diagnosticEventDetail ?: JSONObject.NULL)
                        .put("cvtSpeedKph", p.cvtSpeedKph ?: JSONObject.NULL)
                        .put("cvtSpeedAuxByte6Raw", p.cvtSpeedAuxByte6Raw ?: JSONObject.NULL)
                        .put("cvtEngineRpm", p.cvtEngineRpm ?: JSONObject.NULL)
                        .put("cvtSlipRpm", p.cvtSlipRpm ?: JSONObject.NULL)
                        .put("cvtTempC", p.cvtTempC ?: JSONObject.NULL)
                        .put("cvtRatio", p.cvtRatio ?: JSONObject.NULL)
                        .put("cvtPrimaryPressureMpa", p.cvtPrimaryPressureMpa ?: JSONObject.NULL)
                        .put("cvtSecondaryPressureMpa", p.cvtSecondaryPressureMpa ?: JSONObject.NULL)
                        .put("cvtTargetSecondaryPressureMpa", p.cvtTargetSecondaryPressureMpa ?: JSONObject.NULL)
                        .put("mazdaSelectedGear", p.mazdaSelectedGear ?: JSONObject.NULL)
                        .put("mazdaTransmissionTempC", p.mazdaTransmissionTempC ?: JSONObject.NULL)
                        .put("mazdaFrontLeftWheelSpeedKph", p.mazdaFrontLeftWheelSpeedKph ?: JSONObject.NULL)
                        .put("mazdaFrontRightWheelSpeedKph", p.mazdaFrontRightWheelSpeedKph ?: JSONObject.NULL)
                        .put("mazdaRearLeftWheelSpeedKph", p.mazdaRearLeftWheelSpeedKph ?: JSONObject.NULL)
                        .put("mazdaRearRightWheelSpeedKph", p.mazdaRearRightWheelSpeedKph ?: JSONObject.NULL)
                }
                if (options.includeGps) {
                    point.put("latitude", p.latitude ?: JSONObject.NULL)
                        .put("longitude", p.longitude ?: JSONObject.NULL)
                        .put("accuracy", p.accuracy ?: JSONObject.NULL)
                        .put("gpsSpeedKph", p.gpsSpeedKph ?: JSONObject.NULL)
                        .put("gpsTimestampMs", p.gpsTimestampMs ?: JSONObject.NULL)
                        .put("gpsSpeedAccuracyMps", p.gpsSpeedAccuracyMps ?: JSONObject.NULL)
                        .put("gpsBearingDegrees", p.gpsBearingDegrees ?: JSONObject.NULL)
                        .put("gpsBearingAccuracyDegrees", p.gpsBearingAccuracyDegrees ?: JSONObject.NULL)
                }
                if (options.includeTelemetry) {
                    point.put("cvtTimestampMs", p.cvtTimestampMs ?: JSONObject.NULL)
                        .put("linearAccelerationX", p.linearAccelerationX ?: JSONObject.NULL)
                        .put("linearAccelerationY", p.linearAccelerationY ?: JSONObject.NULL)
                        .put("linearAccelerationZ", p.linearAccelerationZ ?: JSONObject.NULL)
                        .put("accelerometerTimestampMs", p.accelerometerTimestampMs ?: JSONObject.NULL)
                        .put("gyroscopeX", p.gyroscopeX ?: JSONObject.NULL)
                        .put("gyroscopeY", p.gyroscopeY ?: JSONObject.NULL)
                        .put("gyroscopeZ", p.gyroscopeZ ?: JSONObject.NULL)
                        .put("gyroscopeTimestampMs", p.gyroscopeTimestampMs ?: JSONObject.NULL)
                }
                if (options.includeTelemetry || options.includeGps) pointArray.put(point)
            }
        }
        json.put("sessions", sessionArray).put("dataPoints", pointArray)
        val output = context.contentResolver.openOutputStream(destination, "w")
            ?: error("Unable to create the selected backup file")
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("backup.json"))
            zip.write(json.toString().toByteArray(Charsets.UTF_8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("README.txt"))
            zip.write("OBDII Tools session backup. Restore it from Drive History > Restore Sessions.\n".toByteArray())
            zip.closeEntry()
        }
    }

    fun readImport(context: Context, uri: Uri): ImportedSessionBackup {
        val source = context.contentResolver.openInputStream(uri)
            ?: error("Unable to open the selected file")
        return BufferedInputStream(source).use { input ->
            input.mark(2)
            val firstSignatureByte = input.read()
            val secondSignatureByte = input.read()
            input.reset()
            val isZip = firstSignatureByte == 'P'.code && secondSignatureByte == 'K'.code
            if (!isZip) {
                return@use parseLegacyCsv(input.readLimited(MAX_BACKUP_BYTES).toString(Charsets.UTF_8))
            }

            var backupJson: String? = null
            var totalUncompressedBytes = 0
            var entryCount = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entryCount++
                    require(entryCount <= MAX_ZIP_ENTRIES) { "Backup ZIP contains too many entries" }
                    require(entry.name == "backup.json" || entry.name == "README.txt") {
                        "Backup ZIP contains an unexpected entry"
                    }
                    if (entry.name == "backup.json") {
                        require(backupJson == null) { "Backup ZIP contains duplicate backup data" }
                    }
                    val limit = if (entry.name == "backup.json") MAX_BACKUP_BYTES else MAX_README_BYTES
                    val entryBytes = zip.readLimited(limit)
                    totalUncompressedBytes += entryBytes.size
                    require(totalUncompressedBytes <= MAX_BACKUP_BYTES) { "Backup expands beyond the 128 MB import limit" }
                    if (entry.name == "backup.json") backupJson = entryBytes.toString(Charsets.UTF_8)
                    zip.closeEntry()
                }
            }
            parseBackup(backupJson ?: error("This ZIP does not contain an OBDII Tools backup"))
        }
    }

    private fun InputStream.readLimited(maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            require(total <= maxBytes) { "Selected backup exceeds the import size limit" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun parseBackup(raw: String): ImportedSessionBackup {
        val root = JSONObject(raw)
        require(root.optString("format") == "obdiitools-session-backup") { "Unrecognized backup format" }
        require(root.optInt("version") == 1) { "Unsupported backup version" }
        val sessions = mutableListOf<SessionEntity>()
        val points = mutableMapOf<Long, MutableList<SessionDataPoint>>()
        val array = root.getJSONArray("sessions")
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            sessions += SessionEntity(
                id = o.getLong("id"), startTimeMs = o.getLong("startTimeMs"),
                endTimeMs = o.nullableLong("endTimeMs"),
                maxRpm = o.nullableInt("maxRpm"), maxSpeedKph = o.nullableInt("maxSpeedKph"),
                maxCoolantTempC = o.nullableInt("maxCoolantTempC"),
                distanceKm = o.nullableFloat("distanceKm"),
                deviceName = o.optString("deviceName"), make = o.optString("make"),
                model = o.optString("model"), totalFuelLitres = o.nullableFloat("totalFuelLitres"),
                vin = o.nullableString("vin"),
                deviceAddress = o.optString("deviceAddress"),
                transport = o.optString("transport", "unknown"),
                adapterAti = o.optString("adapterAti"),
                adapterDescription = o.optString("adapterDescription"),
                adapterManufacturerData = o.optString("adapterManufacturerData"),
                adapterManufacturer = o.optString("adapterManufacturer"),
                adapterIdentificationEvidence = o.optString("adapterIdentificationEvidence"),
                adapterServiceUUIDs = o.optString("adapterServiceUUIDs"),
                adapterRssi = o.nullableInt("adapterRssi"),
                adapterModel = o.optString("adapterModel"),
                adapterModelConfidence = o.optString("adapterModelConfidence", "unknown"),
            )
        }
        val pointArray = root.optJSONArray("dataPoints") ?: JSONArray()
        for (i in 0 until pointArray.length()) {
            val o = pointArray.getJSONObject(i)
            val sessionId = o.getLong("sessionId")
            points.getOrPut(sessionId) { mutableListOf() } += SessionDataPoint(
                sessionId = sessionId, timestampMs = o.getLong("timestampMs"),
                obdTimestampMs = o.nullableLong("obdTimestampMs"),
                rpm = o.nullableInt("rpm"), speedKph = o.nullableInt("speedKph"),
                coolantTempC = o.nullableInt("coolantTempC"),
                throttlePercent = o.nullableFloat("throttlePercent"),
                engineLoadPercent = o.nullableFloat("engineLoadPercent"),
                mafGramsPerSec = o.nullableFloat("mafGramsPerSec"),
                fuelLevelPercent = o.nullableFloat("fuelLevelPercent"),
                batteryVoltage = o.nullableFloat("batteryVoltage"),
                ambientTempC = o.nullableInt("ambientTempC"),
                stftBank1Pct = o.nullableFloat("stftBank1Pct"),
                ltftBank1Pct = o.nullableFloat("ltftBank1Pct"),
                stftBank2Pct = o.nullableFloat("stftBank2Pct"),
                ltftBank2Pct = o.nullableFloat("ltftBank2Pct"),
                timingAdvanceDeg = o.nullableFloat("timingAdvanceDeg"),
                intakeAirTempC = o.nullableInt("intakeAirTempC"),
                throttleRelativePercent = o.nullableFloat("throttleRelativePercent"),
                throttleBPercent = o.nullableFloat("throttleBPercent"),
                throttleCommandedPercent = o.nullableFloat("throttleCommandedPercent"),
                accelPedalDPercent = o.nullableFloat("accelPedalDPercent"),
                accelPedalEPercent = o.nullableFloat("accelPedalEPercent"),
                accelPedalFPercent = o.nullableFloat("accelPedalFPercent"),
                accelPedalRelativePercent = o.nullableFloat("accelPedalRelativePercent"),
                diagnosticEventType = o.nullableString("diagnosticEventType"),
                diagnosticEventDetail = o.nullableString("diagnosticEventDetail"),
                cvtSpeedKph = o.nullableInt("cvtSpeedKph"),
                cvtSpeedAuxByte6Raw = o.nullableInt("cvtSpeedAuxByte6Raw"),
                cvtEngineRpm = o.nullableInt("cvtEngineRpm"),
                cvtSlipRpm = o.nullableInt("cvtSlipRpm"),
                cvtTempC = o.nullableInt("cvtTempC"),
                cvtRatio = o.nullableFloat("cvtRatio"),
                cvtPrimaryPressureMpa = o.nullableFloat("cvtPrimaryPressureMpa"),
                cvtSecondaryPressureMpa = o.nullableFloat("cvtSecondaryPressureMpa"),
                cvtTargetSecondaryPressureMpa = o.nullableFloat("cvtTargetSecondaryPressureMpa"),
                mazdaSelectedGear = if (o.isNull("mazdaSelectedGear")) null else o.optString("mazdaSelectedGear"),
                mazdaTransmissionTempC = o.nullableDouble("mazdaTransmissionTempC"),
                mazdaFrontLeftWheelSpeedKph = o.nullableInt("mazdaFrontLeftWheelSpeedKph"),
                mazdaFrontRightWheelSpeedKph = o.nullableInt("mazdaFrontRightWheelSpeedKph"),
                mazdaRearLeftWheelSpeedKph = o.nullableInt("mazdaRearLeftWheelSpeedKph"),
                mazdaRearRightWheelSpeedKph = o.nullableInt("mazdaRearRightWheelSpeedKph"),
                latitude = o.nullableDouble("latitude"), longitude = o.nullableDouble("longitude"),
                accuracy = o.nullableFloat("accuracy"),
                gpsSpeedKph = o.nullableFloat("gpsSpeedKph"),
                gpsTimestampMs = o.nullableLong("gpsTimestampMs"),
                gpsSpeedAccuracyMps = o.nullableFloat("gpsSpeedAccuracyMps"),
                gpsBearingDegrees = o.nullableFloat("gpsBearingDegrees"),
                gpsBearingAccuracyDegrees = o.nullableFloat("gpsBearingAccuracyDegrees"),
                cvtTimestampMs = o.nullableLong("cvtTimestampMs"),
                linearAccelerationX = o.nullableFloat("linearAccelerationX"),
                linearAccelerationY = o.nullableFloat("linearAccelerationY"),
                linearAccelerationZ = o.nullableFloat("linearAccelerationZ"),
                accelerometerTimestampMs = o.nullableLong("accelerometerTimestampMs"),
                gyroscopeX = o.nullableFloat("gyroscopeX"),
                gyroscopeY = o.nullableFloat("gyroscopeY"),
                gyroscopeZ = o.nullableFloat("gyroscopeZ"),
                gyroscopeTimestampMs = o.nullableLong("gyroscopeTimestampMs"),
            )
        }
        return ImportedSessionBackup(sessions, points)
    }

    // Backward compatibility with the per-session CSV files produced by earlier app versions.
    private fun parseLegacyCsv(raw: String): ImportedSessionBackup {
        val headerOffset = raw.indexOf("timestamp_ms,")
        require(raw.contains("# OBDII Tools Session Export") && headerOffset >= 0) {
            "Select an OBDII Tools ZIP backup or a previously exported session CSV"
        }
        val metadataLines = raw.substring(0, headerOffset).lineSequence()
        val meta = metadataLines.filter { it.startsWith("# ") && it.contains(',') }
            .associate { line ->
                val fields = parseCsvRecords(line.removePrefix("# ")).firstOrNull().orEmpty()
                fields.getOrElse(0) { "" } to fields.getOrElse(1) { "" }
            }
        val start = meta["Start"] ?: error("CSV is missing its session start time")
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
        val startMs = sdf.parse(start)?.time ?: error("Invalid session start time")
        val endMs = meta["End"]?.let { sdf.parse(it)?.time }
        val device = meta["Device"].orEmpty()
        val vehicle = meta["Vehicle"].orEmpty().split(' ', limit = 2)
        val sessionId = startMs
        val importedPoints = mutableListOf<SessionDataPoint>()
        val csvRecords = parseCsvRecords(raw.substring(headerOffset))
        if (csvRecords.isNotEmpty()) {
            val headers = csvRecords.first().mapIndexed { index, name -> name to index }.toMap()
            csvRecords.drop(1).forEach { c ->
                fun cell(name: String): String? = headers[name]?.let(c::getOrNull)?.takeIf { it.isNotBlank() }
                val ts = cell("timestamp_ms")?.toLongOrNull() ?: return@forEach
                importedPoints += SessionDataPoint(
                    sessionId = sessionId,
                    timestampMs = ts,
                    obdTimestampMs = cell("obd_timestamp_ms")?.toLongOrNull(),
                    rpm = cell("rpm")?.toIntOrNull(),
                    speedKph = cell("speed_kph")?.toIntOrNull(),
                    coolantTempC = cell("coolant_c")?.toIntOrNull(),
                    throttlePercent = cell("throttle_pct")?.toFloatOrNull(),
                    engineLoadPercent = cell("engine_load_pct")?.toFloatOrNull(),
                    mafGramsPerSec = cell("maf_g_s")?.toFloatOrNull(),
                    fuelLevelPercent = cell("fuel_level_pct")?.toFloatOrNull(),
                    batteryVoltage = cell("battery_v")?.toFloatOrNull(),
                    ambientTempC = cell("ambient_temp_c")?.toIntOrNull(),
                    stftBank1Pct = cell("stft_b1_pct")?.toFloatOrNull(),
                    ltftBank1Pct = cell("ltft_b1_pct")?.toFloatOrNull(),
                    stftBank2Pct = cell("stft_b2_pct")?.toFloatOrNull(),
                    ltftBank2Pct = cell("ltft_b2_pct")?.toFloatOrNull(),
                    timingAdvanceDeg = cell("timing_advance_deg")?.toFloatOrNull(),
                    intakeAirTempC = cell("intake_air_temp_c")?.toIntOrNull(),
                    throttleRelativePercent = cell("throttle_relative_pct")?.toFloatOrNull(),
                    throttleBPercent = cell("throttle_b_pct")?.toFloatOrNull(),
                    throttleCommandedPercent = cell("throttle_commanded_pct")?.toFloatOrNull(),
                    accelPedalDPercent = cell("accel_pedal_d_pct")?.toFloatOrNull(),
                    accelPedalEPercent = cell("accel_pedal_e_pct")?.toFloatOrNull(),
                    accelPedalFPercent = cell("accel_pedal_f_pct")?.toFloatOrNull(),
                    accelPedalRelativePercent = cell("accel_pedal_relative_pct")?.toFloatOrNull(),
                    diagnosticEventType = cell("diagnostic_event_type"),
                    diagnosticEventDetail = cell("diagnostic_event_detail"),
                    cvtSpeedKph = cell("cvt_speed_kph")?.toIntOrNull(),
                    cvtSpeedAuxByte6Raw = cell("cvt_speed_aux_byte6_raw")?.toIntOrNull(),
                    cvtEngineRpm = cell("cvt_engine_rpm")?.toIntOrNull(),
                    cvtSlipRpm = cell("cvt_slip_rpm")?.toIntOrNull(),
                    cvtTempC = cell("cvt_temp_c")?.toIntOrNull(),
                    cvtRatio = cell("cvt_ratio")?.toFloatOrNull(),
                    cvtPrimaryPressureMpa = cell("cvt_primary_pressure_mpa")?.toFloatOrNull(),
                    cvtSecondaryPressureMpa = cell("cvt_secondary_pressure_mpa")?.toFloatOrNull(),
                    cvtTargetSecondaryPressureMpa = cell("cvt_target_secondary_pressure_mpa")?.toFloatOrNull(),
                    mazdaSelectedGear = cell("mazda_selected_gear"),
                    mazdaTransmissionTempC = cell("mazda_transmission_temp_c")?.toDoubleOrNull(),
                    mazdaFrontLeftWheelSpeedKph = cell("mazda_front_left_wheel_speed_kph")?.toIntOrNull(),
                    mazdaFrontRightWheelSpeedKph = cell("mazda_front_right_wheel_speed_kph")?.toIntOrNull(),
                    mazdaRearLeftWheelSpeedKph = cell("mazda_rear_left_wheel_speed_kph")?.toIntOrNull(),
                    mazdaRearRightWheelSpeedKph = cell("mazda_rear_right_wheel_speed_kph")?.toIntOrNull(),
                    latitude = cell("latitude")?.toDoubleOrNull(),
                    longitude = cell("longitude")?.toDoubleOrNull(),
                    accuracy = cell("gps_accuracy_m")?.toFloatOrNull(),
                    gpsSpeedKph = cell("gps_speed_kph")?.toFloatOrNull(),
                    gpsTimestampMs = cell("gps_timestamp_ms")?.toLongOrNull(),
                    gpsSpeedAccuracyMps = cell("gps_speed_accuracy_mps")?.toFloatOrNull(),
                    gpsBearingDegrees = cell("gps_bearing_deg")?.toFloatOrNull(),
                    gpsBearingAccuracyDegrees = cell("gps_bearing_accuracy_deg")?.toFloatOrNull(),
                    cvtTimestampMs = cell("cvt_timestamp_ms")?.toLongOrNull(),
                    linearAccelerationX = cell("linear_accel_x_mps2")?.toFloatOrNull(),
                    linearAccelerationY = cell("linear_accel_y_mps2")?.toFloatOrNull(),
                    linearAccelerationZ = cell("linear_accel_z_mps2")?.toFloatOrNull(),
                    accelerometerTimestampMs = cell("accelerometer_timestamp_ms")?.toLongOrNull(),
                    gyroscopeTimestampMs = cell("gyroscope_timestamp_ms")?.toLongOrNull(),
                    gyroscopeX = cell("gyro_x_rad_s")?.toFloatOrNull(),
                    gyroscopeY = cell("gyro_y_rad_s")?.toFloatOrNull(),
                    gyroscopeZ = cell("gyro_z_rad_s")?.toFloatOrNull(),
                )
            }
        }
        return ImportedSessionBackup(
            listOf(SessionEntity(
                id = sessionId, startTimeMs = startMs, endTimeMs = endMs,
                deviceName = device, make = meta["Make"] ?: vehicle.getOrElse(0) { "" },
                model = meta["Model"] ?: vehicle.getOrElse(1) { "" }, vin = meta["VIN"],
                totalFuelLitres = meta["Total Fuel"]?.substringBefore(' ')?.toFloatOrNull(),
                transport = meta["Adapter Transport"] ?: "unknown",
                deviceAddress = meta["Adapter Address"].orEmpty(),
                adapterAti = meta["Adapter ATI"].orEmpty(),
                adapterDescription = meta["Adapter Description"].orEmpty(),
                adapterManufacturer = meta["Adapter Manufacturer"].orEmpty(),
                adapterManufacturerData = meta["Adapter Manufacturer Data"].orEmpty(),
                adapterIdentificationEvidence = meta["Adapter Identification Evidence"].orEmpty(),
                adapterServiceUUIDs = meta["Adapter Service UUIDs"].orEmpty(),
                adapterRssi = meta["Adapter RSSI"]?.toIntOrNull(),
                adapterModel = meta["Adapter Model"].orEmpty(),
                adapterModelConfidence = meta["Adapter Model Confidence"] ?: "unknown",
                maxRpm = meta["Max RPM"]?.toIntOrNull(),
                maxSpeedKph = meta["Max Speed"]?.substringBefore(' ')?.toIntOrNull(),
                maxCoolantTempC = meta["Max Coolant"]?.substringBefore(' ')?.toIntOrNull(),
                distanceKm = meta["Distance"]?.substringBefore(' ')?.toFloatOrNull(),
            )),
            mapOf(sessionId to importedPoints),
        )
    }

    private fun JSONObject.nullableString(key: String): String? =
        if (isNull(key) || !has(key)) null else optString(key)
    private fun JSONObject.nullableLong(key: String): Long? =
        if (isNull(key) || !has(key)) null else optLong(key)
    private fun JSONObject.nullableInt(key: String): Int? =
        if (isNull(key) || !has(key)) null else optInt(key)
    private fun JSONObject.nullableFloat(key: String): Float? =
        if (isNull(key) || !has(key)) null else optDouble(key).toFloat()
    private fun JSONObject.nullableDouble(key: String): Double? =
        if (isNull(key) || !has(key)) null else optDouble(key)
}
