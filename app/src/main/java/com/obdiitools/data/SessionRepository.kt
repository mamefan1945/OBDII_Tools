package com.obdiitools.data

import com.obdiitools.bluetooth.AdapterFingerprintClassifier
import com.obdiitools.obd.OBDData
import com.obdiitools.obd.CVTData
import com.obdiitools.util.UnitConverter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionRepository @Inject constructor(
    private val dao: SessionDao,
    private val gpsRepository: GpsRepository,
    private val motionSensorRepository: MotionSensorRepository,
) {
    private val mutex = Mutex()
    private val lifecycleMutex = Mutex()
    private val gpsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var gpsCollectionJob: Job? = null
    private var motionCollectionJob: Job? = null
    private var currentSessionId: Long? = null
    private data class PendingDiagnosticEvent(
        val eventType: String,
        val detail: String?,
        val timestampMs: Long,
    )
    private val pendingDiagnosticEvents = mutableListOf<PendingDiagnosticEvent>()
    private var sessionMaxRpm: Int? = null
    private var sessionMaxSpeed: Int? = null
    private var sessionMaxCoolant: Int? = null
    private var sessionSpeedSum: Long = 0
    private var sessionSpeedCount: Int = 0
    private var lastSpeedKph: Int? = null
    private var lastTimestampMs: Long? = null
    private var totalDistanceKm: Float = 0f
    private var totalFuelLitres: Float = 0f
    private var lastCvtPointMs: Long = 0L
    private var lastDedicatedSpeedSampleMs: Long = 0L

    private suspend fun closeSessionAtLastSample(sessionId: Long) {
        val session = dao.getSessionById(sessionId) ?: return
        val lastSampleMs = dao.getLastDataPointTimestamp(sessionId) ?: session.startTimeMs
        dao.updateSession(session.copy(endTimeMs = lastSampleMs.coerceAtLeast(session.startTimeMs)))
    }

    private suspend fun closeOpenSessionsAtLastSample() {
        dao.getOpenSessions().forEach { orphan -> closeSessionAtLastSample(orphan.id) }
    }

    private companion object {
        const val SESSION_POINT_MATCH_WINDOW_MS = 750L
        const val MAX_PENDING_DIAGNOSTIC_EVENTS = 1024
        const val MAX_STALE_CONNECTION_DIAGNOSTIC_AGE_MS = 5 * 60 * 1000L
        val STALE_CONNECTION_DIAGNOSTIC_TYPES = setOf(
            "OBD_ADAPTER_STATE_RESTORE",
            "NISSAN_CVT7_ROUTING_RESTORE_FAILED",
            "OBD_TRANSACTION_RECOVERY",
            "OBD_CONNECTION_LOST",
            "OBD_DISCONNECTED",
        )
        const val DIAGNOSTIC_PAYLOAD_CHUNK_SIZE = 300
        const val MAX_TRIP_GPS_ACCURACY_METERS = 50f
        const val MAX_TRIP_GPS_GAP_MS = 5_000L
        const val MAX_TRIP_GPS_SEGMENT_METERS = 50.0
        const val MAX_TRIP_GPS_SPEED_MPS = 80.0
        const val EARTH_RADIUS_METERS = 6_371_000.0
    }

    private val _sessionFuelLitres = MutableStateFlow(0f)
    val sessionFuelLitres: StateFlow<Float> = _sessionFuelLitres.asStateFlow()

    // Recover sessions left open by process death when history is first observed.
    val allSessions: Flow<List<SessionEntity>> = flow {
        lifecycleMutex.withLock {
            if (currentSessionId == null) closeOpenSessionsAtLastSample()
        }
        emitAll(dao.getAllSessions())
    }

    suspend fun startSession(
        deviceName: String,
        deviceAddress: String = "",
        transport: String = "unknown",
        adapterAti: String = "",
        adapterDescription: String = "",
        adapterManufacturerData: String = "",
        adapterServiceUUIDs: String = "",
        adapterRssi: Int? = null,
    ): Long = lifecycleMutex.withLock {
        if (currentSessionId != null) endSessionLocked()
        closeOpenSessionsAtLastSample()
        val fingerprint = AdapterFingerprintClassifier.identify(
            advertisedName = deviceName,
            ati = adapterAti,
            description = adapterDescription,
            manufacturerDataHex = adapterManufacturerData,
        )
        val session = SessionEntity(
            startTimeMs = System.currentTimeMillis(), deviceName = deviceName,
            deviceAddress = deviceAddress, transport = transport,
            adapterAti = adapterAti, adapterDescription = adapterDescription,
            adapterManufacturerData = adapterManufacturerData,
            adapterManufacturer = fingerprint.manufacturer,
            adapterIdentificationEvidence = fingerprint.evidence,
            adapterServiceUUIDs = adapterServiceUUIDs,
            adapterRssi = adapterRssi,
            adapterModel = fingerprint.model,
            adapterModelConfidence = fingerprint.confidence,
        )
        val id = dao.insertSession(session)
        currentSessionId = id
        // Deep Scan can run before the user starts recording a trip. Retain its
        // bounded diagnostic evidence and attach it to the next session export.
        try {
            mutex.withLock {
                // Transport cleanup/recovery events left after an earlier trip
                // must not be attached to a later session as if they happened
                // during that drive. Keep recent connection diagnostics and all
                // pre-drive scan evidence, which can legitimately be older.
                val staleConnectionEventCutoff =
                    session.startTimeMs - MAX_STALE_CONNECTION_DIAGNOSTIC_AGE_MS
                pendingDiagnosticEvents.removeAll { event ->
                    event.eventType in STALE_CONNECTION_DIAGNOSTIC_TYPES &&
                        event.timestampMs < staleConnectionEventCutoff
                }
                // Remove each queued event only after its insert succeeds, so a
                // partial database failure cannot duplicate already-written rows.
                while (pendingDiagnosticEvents.isNotEmpty()) {
                    val event = pendingDiagnosticEvents.first()
                    dao.insertDataPoint(
                        SessionDataPoint(
                            sessionId = id,
                            timestampMs = event.timestampMs,
                            diagnosticEventType = event.eventType.take(64),
                            diagnosticEventDetail = event.detail?.take(512),
                        )
                    )
                    pendingDiagnosticEvents.removeAt(0)
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                mutex.withLock { if (currentSessionId == id) currentSessionId = null }
                try { closeSessionAtLastSample(id) } catch (_: Exception) { }
            }
            throw cancelled
        } catch (error: Exception) {
            withContext(NonCancellable) {
                mutex.withLock { if (currentSessionId == id) currentSessionId = null }
                try { closeSessionAtLastSample(id) } catch (_: Exception) { }
            }
            throw error
        }
        sessionMaxRpm = null
        sessionMaxSpeed = null
        sessionMaxCoolant = null
        sessionSpeedSum = 0
        sessionSpeedCount = 0
        lastSpeedKph = null
        lastTimestampMs = null
        totalDistanceKm = 0f
        totalFuelLitres = 0f
        lastCvtPointMs = 0L
        lastDedicatedSpeedSampleMs = 0L
        _sessionFuelLitres.value = 0f
        gpsCollectionJob?.cancel()
        gpsCollectionJob = gpsScope.launch {
            gpsRepository.locations.collect { location ->
                mutex.withLock {
                    val activeSessionId = currentSessionId ?: return@withLock
                    val nearbyObdPoint = dao.findNearbyObdPoint(
                        activeSessionId, location.time, SESSION_POINT_MATCH_WINDOW_MS
                    )
                    if (nearbyObdPoint != null) {
                        dao.updatePointWithGps(
                            nearbyObdPoint.id, location.latitude, location.longitude, location.accuracy,
                            location.takeIf { it.hasSpeed() }?.speed?.times(3.6f),
                            location.time,
                            location.takeIf { it.hasSpeedAccuracy() }?.speedAccuracyMetersPerSecond,
                            location.takeIf { it.hasBearing() }?.bearing,
                            if (android.os.Build.VERSION.SDK_INT >= 26 && location.hasBearingAccuracy()) location.bearingAccuracyDegrees else null,
                        )
                    } else {
                        dao.insertDataPoint(
                            SessionDataPoint(
                                sessionId = activeSessionId,
                                timestampMs = location.time,
                                latitude = location.latitude,
                                longitude = location.longitude,
                                accuracy = location.accuracy,
                                gpsSpeedKph = location.takeIf { it.hasSpeed() }?.speed?.times(3.6f),
                                gpsTimestampMs = location.time,
                                gpsSpeedAccuracyMps = location.takeIf { it.hasSpeedAccuracy() }?.speedAccuracyMetersPerSecond,
                                gpsBearingDegrees = location.takeIf { it.hasBearing() }?.bearing,
                                gpsBearingAccuracyDegrees = if (android.os.Build.VERSION.SDK_INT >= 26 && location.hasBearingAccuracy()) location.bearingAccuracyDegrees else null,
                            )
                        )
                    }
                }
            }
        }
        gpsRepository.startUpdates()
        motionCollectionJob?.cancel()
        motionSensorRepository.start()
        motionCollectionJob = gpsScope.launch {
            motionSensorRepository.samples.collect { sample ->
                val activeSessionId = currentSessionId ?: return@collect
                dao.insertDataPoint(SessionDataPoint(
                    sessionId = activeSessionId,
                    timestampMs = sample.timestampMs,
                    linearAccelerationX = sample.accelerationX,
                    linearAccelerationY = sample.accelerationY,
                    linearAccelerationZ = sample.accelerationZ,
                    accelerometerTimestampMs = sample.accelerationTimestampMs,
                    gyroscopeX = sample.gyroscopeX,
                    gyroscopeY = sample.gyroscopeY,
                    gyroscopeZ = sample.gyroscopeZ,
                    gyroscopeTimestampMs = sample.gyroscopeTimestampMs,
                ))
            }
        }
        id
    }

    /** Store independently sampled selected vehicle speed with its source and acquisition time. */
    suspend fun recordSpeedSample(
        speedKph: Int,
        capturedAtMs: Long = System.currentTimeMillis(),
        source: String? = null,
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val sessionId = currentSessionId ?: return@withLock
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        if (speedKph < 0 || capturedAtMs - lastDedicatedSpeedSampleMs < 650L) return@withLock
        lastDedicatedSpeedSampleMs = capturedAtMs
        dao.insertDataPoint(
            SessionDataPoint(
                sessionId = sessionId,
                timestampMs = capturedAtMs,
                obdTimestampMs = capturedAtMs,
                speedKph = speedKph,
                diagnosticEventType = source?.let { "VEHICLE_SPEED_SAMPLE" },
                diagnosticEventDetail = source?.let { "source=$it" },
            )
        )
    }

    suspend fun recordDataPoint(
        data: OBDData,
        selectedVehicleSpeed: com.obdiitools.obd.VehicleSpeedReading? = null,
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val sessionId = currentSessionId ?: return@withLock
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        val now = System.currentTimeMillis()
        val effectiveSpeedKph = selectedVehicleSpeed?.speedKph ?: data.speedKph

        data.rpm?.let { if (sessionMaxRpm == null || it > sessionMaxRpm!!) sessionMaxRpm = it }
        data.coolantTempC?.let { if (sessionMaxCoolant == null || it > sessionMaxCoolant!!) sessionMaxCoolant = it }
        effectiveSpeedKph?.let { speed ->
            if (sessionMaxSpeed == null || speed > sessionMaxSpeed!!) sessionMaxSpeed = speed
            sessionSpeedSum += speed
            sessionSpeedCount++
            lastTimestampMs?.let { prevTime ->
                lastSpeedKph?.let { prevSpeed ->
                    val elapsedHours = (now - prevTime) / 3_600_000f
                    totalDistanceKm += ((prevSpeed + speed) / 2f) * elapsedHours
                }
            }
        }

        // Accumulate fuel consumed using MAF-based flow rate
        data.mafGramsPerSec?.let { maf ->
            if (maf > 0f) {
                lastTimestampMs?.let { prevTime ->
                    val elapsedHours = (now - prevTime) / 3_600_000f
                    totalFuelLitres += UnitConverter.fuelFlowLph(maf) * elapsedHours
                    _sessionFuelLitres.value = totalFuelLitres
                }
            }
        }

        lastSpeedKph = effectiveSpeedKph
        lastTimestampMs = now

        val nearbyCvtPoint = dao.findNearbyCvtOnlyPoint(sessionId, now, SESSION_POINT_MATCH_WINDOW_MS)
        if (nearbyCvtPoint != null) {
            dao.updatePointWithObd(
                id = nearbyCvtPoint.id,
                obdTimestampMs = now,
                rpm = data.rpm,
                speedKph = data.speedKph,
                coolantTempC = data.coolantTempC,
                throttlePercent = data.throttlePercent,
                engineLoadPercent = data.engineLoadPercent,
                mafGramsPerSec = data.mafGramsPerSec,
                fuelLevelPercent = data.fuelLevelPercent,
                batteryVoltage = data.batteryVoltage,
                ambientTempC = data.ambientTempC,
                stftBank1Pct = data.stftBank1Pct,
                ltftBank1Pct = data.ltftBank1Pct,
                stftBank2Pct = data.stftBank2Pct,
                ltftBank2Pct = data.ltftBank2Pct,
                timingAdvanceDeg = data.timingAdvanceDeg,
                intakeAirTempC = data.intakeAirTempC,
                throttleRelativePercent = data.throttleRelativePercent,
                throttleBPercent = data.throttleBPercent,
                throttleCommandedPercent = data.throttleCommandedPercent,
                accelPedalDPercent = data.accelPedalDPercent,
                accelPedalEPercent = data.accelPedalEPercent,
                accelPedalFPercent = data.accelPedalFPercent,
                accelPedalRelativePercent = data.accelPedalRelativePercent,
            )
        } else {
            dao.insertDataPoint(
                SessionDataPoint(
                    sessionId = sessionId,
                    timestampMs = now,
                    obdTimestampMs = now,
                    rpm = data.rpm,
                    speedKph = data.speedKph,
                    coolantTempC = data.coolantTempC,
                    throttlePercent = data.throttlePercent,
                    engineLoadPercent = data.engineLoadPercent,
                    mafGramsPerSec = data.mafGramsPerSec,
                    fuelLevelPercent = data.fuelLevelPercent,
                    batteryVoltage = data.batteryVoltage,
                    ambientTempC = data.ambientTempC,
                    stftBank1Pct = data.stftBank1Pct,
                    ltftBank1Pct = data.ltftBank1Pct,
                    stftBank2Pct = data.stftBank2Pct,
                    ltftBank2Pct = data.ltftBank2Pct,
                    timingAdvanceDeg = data.timingAdvanceDeg,
                    intakeAirTempC = data.intakeAirTempC,
                    throttleRelativePercent = data.throttleRelativePercent,
                    throttleBPercent = data.throttleBPercent,
                    throttleCommandedPercent = data.throttleCommandedPercent,
                    accelPedalDPercent = data.accelPedalDPercent,
                    accelPedalEPercent = data.accelPedalEPercent,
                    accelPedalFPercent = data.accelPedalFPercent,
                    accelPedalRelativePercent = data.accelPedalRelativePercent,
                    latitude = null,
                    longitude = null,
                    accuracy = null,
                )
            )
        }
    }

    suspend fun recordDiagnosticEvent(
        eventType: String,
        detail: String? = null,
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val now = System.currentTimeMillis()
        val sessionId = currentSessionId
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        if (sessionId == null) {
            // Keep a bounded queue so a pre-drive Deep Scan is not lost merely
            // because session recording has not started yet.
            if (pendingDiagnosticEvents.size >= MAX_PENDING_DIAGNOSTIC_EVENTS) {
                pendingDiagnosticEvents.removeAt(0)
            }
            pendingDiagnosticEvents += PendingDiagnosticEvent(eventType, detail, now)
            return@withLock
        }
        dao.insertDataPoint(
            SessionDataPoint(
                sessionId = sessionId,
                timestampMs = now,
                diagnosticEventType = eventType.take(64),
                diagnosticEventDetail = detail?.take(512),
            )
        )
    }

    /** Store a complete raw response across bounded export rows without truncation. */
    suspend fun recordDiagnosticPayload(
        eventType: String,
        detailPrefix: String,
        rawPayload: String,
        expectedSessionId: Long? = null,
    ) {
        val payload = rawPayload.ifBlank { "(empty response)" }
        val chunks = payload.chunked(DIAGNOSTIC_PAYLOAD_CHUNK_SIZE)
        chunks.forEachIndexed { index, chunk ->
            recordDiagnosticEvent(
                eventType,
                detailPrefix + "; part=" + (index + 1) + "/" + chunks.size + "; raw=" + chunk,
                expectedSessionId = expectedSessionId,
            )
        }
    }

    suspend fun clearPendingDiagnosticEvents() = mutex.withLock {
        pendingDiagnosticEvents.clear()
    }

    suspend fun recordMazdaTcmData(
        gear: String?,
        transmissionTemperatureC: Double?,
        frontLeftWheelSpeedKph: Int? = null,
        frontRightWheelSpeedKph: Int? = null,
        rearLeftWheelSpeedKph: Int? = null,
        rearRightWheelSpeedKph: Int? = null,
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val sessionId = currentSessionId ?: return@withLock
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        if (gear == null && transmissionTemperatureC == null &&
            frontLeftWheelSpeedKph == null && frontRightWheelSpeedKph == null &&
            rearLeftWheelSpeedKph == null && rearRightWheelSpeedKph == null) return@withLock
        val now = System.currentTimeMillis()
        // Prefer attaching TCM values to the nearest standard OBD sample. If none
        // exists, merge with a nearby Mazda-only sample before creating another row.
        val nearbyPoint = dao.findNearbyObdPoint(sessionId, now, SESSION_POINT_MATCH_WINDOW_MS)
            ?: dao.findNearbyMazdaOnlyPoint(sessionId, now, SESSION_POINT_MATCH_WINDOW_MS)
        if (nearbyPoint != null) {
            dao.updatePointWithMazdaTcm(nearbyPoint.id, gear, transmissionTemperatureC, frontLeftWheelSpeedKph, frontRightWheelSpeedKph, rearLeftWheelSpeedKph, rearRightWheelSpeedKph)
        } else {
            dao.insertDataPoint(
                SessionDataPoint(
                    sessionId = sessionId,
                    timestampMs = now,
                    mazdaSelectedGear = gear,
                    mazdaTransmissionTempC = transmissionTemperatureC,
                    mazdaFrontLeftWheelSpeedKph = frontLeftWheelSpeedKph,
                    mazdaFrontRightWheelSpeedKph = frontRightWheelSpeedKph,
                    mazdaRearLeftWheelSpeedKph = rearLeftWheelSpeedKph,
                    mazdaRearRightWheelSpeedKph = rearRightWheelSpeedKph,
                )
            )
        }
    }

    suspend fun recordNissanWheelSpeeds(
        speeds: com.obdiitools.obd.NissanWheelSpeeds,
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val sessionId = currentSessionId ?: return@withLock
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        if (speeds.meanKph == null) return@withLock
        val now = speeds.capturedAtMs
        val nearbyPoint = dao.findNearbyObdPoint(sessionId, now, SESSION_POINT_MATCH_WINDOW_MS)
        if (nearbyPoint != null) {
            dao.updatePointWithNissanWheelSpeeds(
                nearbyPoint.id, speeds.frontLeftKph, speeds.frontRightKph,
                speeds.rearLeftKph, speeds.rearRightKph, now,
            )
        } else {
            dao.insertDataPoint(
                SessionDataPoint(
                    sessionId = sessionId,
                    timestampMs = now,
                    nissanFrontLeftWheelSpeedKph = speeds.frontLeftKph,
                    nissanFrontRightWheelSpeedKph = speeds.frontRightKph,
                    nissanRearLeftWheelSpeedKph = speeds.rearLeftKph,
                    nissanRearRightWheelSpeedKph = speeds.rearRightKph,
                    nissanWheelSpeedTimestampMs = now,
                )
            )
        }
    }

    suspend fun recordCvtData(
        data: CVTData,
        capturedAtMs: Long = System.currentTimeMillis(),
        expectedSessionId: Long? = null,
    ) = mutex.withLock {
        val sessionId = currentSessionId ?: return@withLock
        if (expectedSessionId != null && sessionId != expectedSessionId) return@withLock
        val now = capturedAtMs
        if (now - lastCvtPointMs < 1000L) return@withLock
        val values = listOf(
            data.speedKph.value, data.engineRpm.value, data.slipRpm.value,
            data.cvtTempC.value, data.cvtRatio.value, data.primaryPressureMpa.value,
            data.secondaryPressureMpa.value, data.targetSecondaryPressureMpa.value,
            data.tcmByte6Raw.value,
        )
        if (values.all { it == null }) return@withLock
        val nearbyObdPoint = dao.findNearbyObdPoint(sessionId, now, SESSION_POINT_MATCH_WINDOW_MS)
        if (nearbyObdPoint != null) {
            dao.updatePointWithCvt(
                id = nearbyObdPoint.id,
                cvtTimestampMs = now,
                cvtSpeedKph = data.speedKph.value,
                cvtSpeedAuxByte6Raw = data.tcmByte6Raw.value,
                cvtEngineRpm = data.engineRpm.value,
                cvtSlipRpm = data.slipRpm.value,
                cvtTempC = data.cvtTempC.value,
                cvtRatio = data.cvtRatio.value,
                cvtPrimaryPressureMpa = data.primaryPressureMpa.value,
                cvtSecondaryPressureMpa = data.secondaryPressureMpa.value,
                cvtTargetSecondaryPressureMpa = data.targetSecondaryPressureMpa.value,
            )
        } else {
            dao.insertDataPoint(
                SessionDataPoint(
                    sessionId = sessionId,
                    timestampMs = now,
                    cvtTimestampMs = now,
                    cvtSpeedKph = data.speedKph.value,
                    cvtSpeedAuxByte6Raw = data.tcmByte6Raw.value,
                    cvtEngineRpm = data.engineRpm.value,
                    cvtSlipRpm = data.slipRpm.value,
                    cvtTempC = data.cvtTempC.value,
                    cvtRatio = data.cvtRatio.value,
                    cvtPrimaryPressureMpa = data.primaryPressureMpa.value,
                    cvtSecondaryPressureMpa = data.secondaryPressureMpa.value,
                    cvtTargetSecondaryPressureMpa = data.targetSecondaryPressureMpa.value,
                )
            )
        }
        lastCvtPointMs = now
    }

    suspend fun endSession(expectedSessionId: Long? = null): TripSummary? =
        lifecycleMutex.withLock { endSessionLocked(expectedSessionId) }

    private suspend fun endSessionLocked(expectedSessionId: Long? = null): TripSummary? {
        // A delayed disconnect callback must never end a newer trip session.
        if (expectedSessionId != null && currentSessionId != expectedSessionId) return null
        // Atomically snapshot accumulated stats and mark session ended so no
        // further recordDataPoint() calls can modify them.
        data class Snap(val id: Long, val maxRpm: Int?, val maxSpeed: Int?, val maxCoolant: Int?,
                        val distKm: Float?, val speedSum: Long, val speedCount: Int, val fuelLitres: Float?)

        gpsRepository.stopUpdates()
        motionSensorRepository.stop()
        motionCollectionJob?.cancelAndJoin()
        motionCollectionJob = null
        gpsCollectionJob?.cancelAndJoin()
        gpsCollectionJob = null

        val snap = mutex.withLock {
            val id = currentSessionId ?: return@withLock null
            Snap(id, sessionMaxRpm, sessionMaxSpeed, sessionMaxCoolant,
                 totalDistanceKm.takeIf { it > 0f }, sessionSpeedSum, sessionSpeedCount,
                 totalFuelLitres.takeIf { it > 0f })
                .also { currentSessionId = null }
        } ?: return null

        val session = dao.getSessionById(snap.id) ?: return null
        val endTime = System.currentTimeMillis()

        // OBD speed is polled less frequently than GPS and may be missing on
        // individual cycles. Prefer the recorded GPS track for trip distance,
        // rejecting inaccurate fixes, long gaps, and implausible jumps.
        val gpsDistanceKm = calculateGpsDistanceKm(dao.getGpsPointsForSession(snap.id))
        val tripDistanceKm = gpsDistanceKm?.takeIf { it > 0f } ?: snap.distKm

        dao.updateSession(session.copy(
            endTimeMs = endTime,
            maxRpm = snap.maxRpm,
            maxSpeedKph = snap.maxSpeed,
            maxCoolantTempC = snap.maxCoolant,
            distanceKm = tripDistanceKm,
            totalFuelLitres = snap.fuelLitres,
        ))

        val duration = endTime - session.startTimeMs
        return if (duration < 30_000L) null else TripSummary(
            deviceName = session.deviceName,
            make = session.make,
            model = session.model,
            durationMs = duration,
            distanceKm = tripDistanceKm,
            maxRpm = snap.maxRpm,
            maxSpeedKph = snap.maxSpeed,
            maxCoolantTempC = snap.maxCoolant,
            totalFuelLitres = snap.fuelLitres,
            avgSpeedKph = tripDistanceKm?.let { dist ->
                val hours = (endTime - session.startTimeMs) / 3_600_000f
                if (hours > 0f) dist / hours else null
            } ?: if (snap.speedCount > 0) snap.speedSum.toFloat() / snap.speedCount else null,
        )
    }

    suspend fun updateCurrentSessionMakeModel(make: String, model: String, vin: String? = null) {
        val id = currentSessionId ?: return
        dao.updateMakeModelVin(id, make, model, vin)
    }

    suspend fun getDataPoints(sessionId: Long): List<SessionDataPoint> =
        dao.getDataPointsForSession(sessionId)

    suspend fun importSessions(
        sessions: List<SessionEntity>,
        pointsByOldId: Map<Long, List<SessionDataPoint>>,
    ): Pair<Int, Int> = lifecycleMutex.withLock {
        var imported = 0
        var skipped = 0
        sessions.forEach { oldSession ->
            // The DAO transaction inserts the parent and all child points atomically.
            val points = pointsByOldId[oldSession.id].orEmpty()
            val newId = dao.insertImportedSessionWithPoints(oldSession, points)
            if (newId == -1L) skipped++ else imported++
        }
        imported to skipped
    }

    suspend fun getGpsPoints(sessionId: Long): List<SessionDataPoint> =
        dao.getGpsPointsForSession(sessionId)

    suspend fun deleteSession(sessionId: Long) = dao.deleteSession(sessionId)

    private fun calculateGpsDistanceKm(points: List<SessionDataPoint>): Float? {
        val fixes = points.asSequence()
            .filter { it.latitude != null && it.longitude != null }
            .filter { (it.accuracy ?: Float.MAX_VALUE) <= MAX_TRIP_GPS_ACCURACY_METERS }
            .sortedBy { it.gpsTimestampMs ?: it.timestampMs }
            .toList()
        if (fixes.size < 2) return null

        var distanceMeters = 0.0
        for (index in 1 until fixes.size) {
            val previous = fixes[index - 1]
            val current = fixes[index]
            // A GPS fix can be merged into an OBD row whose timestamp differs
            // by up to the matching window. Use the GPS acquisition time.
            val previousGpsTime = previous.gpsTimestampMs ?: previous.timestampMs
            val currentGpsTime = current.gpsTimestampMs ?: current.timestampMs
            val elapsedMs = currentGpsTime - previousGpsTime
            if (elapsedMs <= 0L || elapsedMs > MAX_TRIP_GPS_GAP_MS) continue

            val lat1 = Math.toRadians(previous.latitude!!)
            val lat2 = Math.toRadians(current.latitude!!)
            val deltaLat = lat2 - lat1
            val deltaLon = Math.toRadians(current.longitude!! - previous.longitude!!)
            val a = kotlin.math.sin(deltaLat / 2) * kotlin.math.sin(deltaLat / 2) +
                kotlin.math.cos(lat1) * kotlin.math.cos(lat2) *
                kotlin.math.sin(deltaLon / 2) * kotlin.math.sin(deltaLon / 2)
            val segmentMeters = 2.0 * EARTH_RADIUS_METERS *
                kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))

            // A single bad fix must not inflate the trip distance.
            val maximumPlausibleSegmentMeters = maxOf(
                MAX_TRIP_GPS_SEGMENT_METERS,
                (elapsedMs / 1000.0) * MAX_TRIP_GPS_SPEED_MPS,
            )
            if (segmentMeters <= maximumPlausibleSegmentMeters) distanceMeters += segmentMeters
        }
        return (distanceMeters / 1000.0).toFloat().takeIf { it > 0f }
    }

}
