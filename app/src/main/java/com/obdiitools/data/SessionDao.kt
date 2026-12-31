package com.obdiitools.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.OnConflictStrategy
import androidx.room.Update
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Insert
    suspend fun insertSession(session: SessionEntity): Long

    @Update
    suspend fun updateSession(session: SessionEntity)

    @Insert
    suspend fun insertDataPoint(point: SessionDataPoint)

    @Query("""
        SELECT * FROM session_data_points
        WHERE sessionId = :sessionId
          AND ABS(timestampMs - :timestampMs) <= :maxDeltaMs
          AND (rpm IS NOT NULL OR speedKph IS NOT NULL OR coolantTempC IS NOT NULL
               OR throttlePercent IS NOT NULL OR engineLoadPercent IS NOT NULL
               OR mafGramsPerSec IS NOT NULL OR fuelLevelPercent IS NOT NULL OR batteryVoltage IS NOT NULL OR ambientTempC IS NOT NULL)
        ORDER BY ABS(timestampMs - :timestampMs) ASC
        LIMIT 1
    """)
    suspend fun findNearbyObdPoint(sessionId: Long, timestampMs: Long, maxDeltaMs: Long): SessionDataPoint?

    @Query("""
        SELECT * FROM session_data_points
        WHERE sessionId = :sessionId
          AND ABS(timestampMs - :timestampMs) <= :maxDeltaMs
          AND rpm IS NULL AND speedKph IS NULL AND coolantTempC IS NULL
          AND throttlePercent IS NULL AND engineLoadPercent IS NULL
          AND mafGramsPerSec IS NULL AND fuelLevelPercent IS NULL AND batteryVoltage IS NULL AND ambientTempC IS NULL
          AND (mazdaSelectedGear IS NOT NULL OR mazdaTransmissionTempC IS NOT NULL
               OR mazdaFrontLeftWheelSpeedKph IS NOT NULL OR mazdaFrontRightWheelSpeedKph IS NOT NULL
               OR mazdaRearLeftWheelSpeedKph IS NOT NULL OR mazdaRearRightWheelSpeedKph IS NOT NULL)
        ORDER BY ABS(timestampMs - :timestampMs) ASC
        LIMIT 1
    """)
    suspend fun findNearbyMazdaOnlyPoint(sessionId: Long, timestampMs: Long, maxDeltaMs: Long): SessionDataPoint?

    @Query("""
        SELECT * FROM session_data_points
        WHERE sessionId = :sessionId
          AND ABS(timestampMs - :timestampMs) <= :maxDeltaMs
          AND rpm IS NULL AND speedKph IS NULL AND coolantTempC IS NULL
          AND throttlePercent IS NULL AND engineLoadPercent IS NULL
          AND mafGramsPerSec IS NULL AND fuelLevelPercent IS NULL AND batteryVoltage IS NULL
          AND (
               latitude IS NOT NULL AND longitude IS NOT NULL
               OR cvtSpeedKph IS NOT NULL OR cvtEngineRpm IS NOT NULL OR cvtSlipRpm IS NOT NULL
               OR cvtTempC IS NOT NULL OR cvtRatio IS NOT NULL
               OR cvtPrimaryPressureMpa IS NOT NULL OR cvtSecondaryPressureMpa IS NOT NULL
               OR cvtTargetSecondaryPressureMpa IS NOT NULL
          )
        ORDER BY ABS(timestampMs - :timestampMs) ASC
        LIMIT 1
    """)
    suspend fun findNearbyCvtOnlyPoint(sessionId: Long, timestampMs: Long, maxDeltaMs: Long): SessionDataPoint?

    @Query("""
        UPDATE session_data_points SET
            obdTimestampMs = :obdTimestampMs,
            rpm = :rpm, speedKph = :speedKph, coolantTempC = :coolantTempC,
            throttlePercent = :throttlePercent, engineLoadPercent = :engineLoadPercent,
            mafGramsPerSec = :mafGramsPerSec, fuelLevelPercent = :fuelLevelPercent, batteryVoltage = :batteryVoltage,
            ambientTempC = :ambientTempC,
            stftBank1Pct = :stftBank1Pct,
            ltftBank1Pct = :ltftBank1Pct,
            stftBank2Pct = :stftBank2Pct,
            ltftBank2Pct = :ltftBank2Pct,
            timingAdvanceDeg = :timingAdvanceDeg,
            intakeAirTempC = :intakeAirTempC,
            throttleRelativePercent = :throttleRelativePercent,
            throttleBPercent = :throttleBPercent,
            throttleCommandedPercent = :throttleCommandedPercent,
            accelPedalDPercent = :accelPedalDPercent,
            accelPedalEPercent = :accelPedalEPercent,
            accelPedalFPercent = :accelPedalFPercent,
            accelPedalRelativePercent = :accelPedalRelativePercent
        WHERE id = :id
    """)
    suspend fun updatePointWithObd(
        id: Long, obdTimestampMs: Long, rpm: Int?, speedKph: Int?, coolantTempC: Int?,
        throttlePercent: Float?, engineLoadPercent: Float?, mafGramsPerSec: Float?,
        fuelLevelPercent: Float?, batteryVoltage: Float?, ambientTempC: Int?,
        stftBank1Pct: Float?, 
        ltftBank1Pct: Float?, 
        stftBank2Pct: Float?, 
        ltftBank2Pct: Float?, 
        timingAdvanceDeg: Float?, 
        intakeAirTempC: Int?, 
        throttleRelativePercent: Float?, 
        throttleBPercent: Float?, 
        throttleCommandedPercent: Float?, 
        accelPedalDPercent: Float?, 
        accelPedalEPercent: Float?, 
        accelPedalFPercent: Float?, 
        accelPedalRelativePercent: Float?,
    )

    @Query("""
        UPDATE session_data_points SET
            cvtTimestampMs = :cvtTimestampMs,
            cvtSpeedKph = :cvtSpeedKph, cvtSpeedAuxByte6Raw = :cvtSpeedAuxByte6Raw, cvtEngineRpm = :cvtEngineRpm,
            cvtSlipRpm = :cvtSlipRpm, cvtTempC = :cvtTempC, cvtRatio = :cvtRatio,
            cvtPrimaryPressureMpa = :cvtPrimaryPressureMpa,
            cvtSecondaryPressureMpa = :cvtSecondaryPressureMpa,
            cvtTargetSecondaryPressureMpa = :cvtTargetSecondaryPressureMpa
        WHERE id = :id
    """)
    suspend fun updatePointWithCvt(
        id: Long, cvtTimestampMs: Long, cvtSpeedKph: Int?, cvtSpeedAuxByte6Raw: Int?, cvtEngineRpm: Int?, cvtSlipRpm: Int?,
        cvtTempC: Int?, cvtRatio: Float?, cvtPrimaryPressureMpa: Float?,
        cvtSecondaryPressureMpa: Float?, cvtTargetSecondaryPressureMpa: Float?,
    )

    @Query("""
        UPDATE session_data_points SET
            latitude = :latitude, longitude = :longitude, accuracy = :accuracy,
            gpsSpeedKph = :gpsSpeedKph, gpsTimestampMs = :gpsTimestampMs,
            gpsSpeedAccuracyMps = :gpsSpeedAccuracyMps,
            gpsBearingDegrees = :gpsBearingDegrees,
            gpsBearingAccuracyDegrees = :gpsBearingAccuracyDegrees
        WHERE id = :id
    """)
    suspend fun updatePointWithGps(
        id: Long, latitude: Double, longitude: Double, accuracy: Float,
        gpsSpeedKph: Float?, gpsTimestampMs: Long, gpsSpeedAccuracyMps: Float?,
        gpsBearingDegrees: Float?, gpsBearingAccuracyDegrees: Float?,
    )

    @Query("""
        UPDATE session_data_points SET
            mazdaSelectedGear = COALESCE(:gear, mazdaSelectedGear),
            mazdaTransmissionTempC = COALESCE(:temperatureC, mazdaTransmissionTempC),
            mazdaFrontLeftWheelSpeedKph = COALESCE(:frontLeftKph, mazdaFrontLeftWheelSpeedKph),
            mazdaFrontRightWheelSpeedKph = COALESCE(:frontRightKph, mazdaFrontRightWheelSpeedKph),
            mazdaRearLeftWheelSpeedKph = COALESCE(:rearLeftKph, mazdaRearLeftWheelSpeedKph),
            mazdaRearRightWheelSpeedKph = COALESCE(:rearRightKph, mazdaRearRightWheelSpeedKph)
        WHERE id = :id
    """)
    suspend fun updatePointWithMazdaTcm(
        id: Long, gear: String?, temperatureC: Double?,
        frontLeftKph: Int?, frontRightKph: Int?, rearLeftKph: Int?, rearRightKph: Int?,
    )

    @Query("""
        UPDATE session_data_points SET
            nissanFrontLeftWheelSpeedKph = COALESCE(:frontLeftKph, nissanFrontLeftWheelSpeedKph),
            nissanFrontRightWheelSpeedKph = COALESCE(:frontRightKph, nissanFrontRightWheelSpeedKph),
            nissanRearLeftWheelSpeedKph = COALESCE(:rearLeftKph, nissanRearLeftWheelSpeedKph),
            nissanRearRightWheelSpeedKph = COALESCE(:rearRightKph, nissanRearRightWheelSpeedKph),
            nissanWheelSpeedTimestampMs = COALESCE(:timestampMs, nissanWheelSpeedTimestampMs)
        WHERE id = :id
    """)
    suspend fun updatePointWithNissanWheelSpeeds(
        id: Long, frontLeftKph: Double?, frontRightKph: Double?,
        rearLeftKph: Double?, rearRightKph: Double?, timestampMs: Long?,
    )

    @Query("UPDATE session_data_points SET diagnosticEventType = :eventType, diagnosticEventDetail = :detail WHERE id = :id")
    suspend fun updatePointWithDiagnosticEvent(id: Long, eventType: String, detail: String?)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImportedSession(session: SessionEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertImportedDataPoints(points: List<SessionDataPoint>)

    @Transaction
    suspend fun insertImportedSessionWithPoints(
        session: SessionEntity,
        points: List<SessionDataPoint>,
    ): Long {
        if (findMatchingImportedSession(session.startTimeMs) != null) return -1L
        val importedEndTime = (session.endTimeMs
            ?: points.maxOfOrNull { it.timestampMs }
            ?: session.startTimeMs).coerceAtLeast(session.startTimeMs)
        val newId = insertImportedSession(session.copy(id = 0, endTimeMs = importedEndTime))
        if (newId != -1L && points.isNotEmpty()) {
            insertImportedDataPoints(points.map { it.copy(id = 0, sessionId = newId) })
        }
        return newId
    }

    @Query("SELECT * FROM sessions ORDER BY startTimeMs DESC")
    fun getAllSessions(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE startTimeMs = :startTimeMs LIMIT 1")
    suspend fun findMatchingImportedSession(startTimeMs: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun getSessionById(id: Long): SessionEntity?

    @Query("SELECT * FROM sessions WHERE endTimeMs IS NULL")
    suspend fun getOpenSessions(): List<SessionEntity>

    @Query("SELECT MAX(timestampMs) FROM session_data_points WHERE sessionId = :sessionId")
    suspend fun getLastDataPointTimestamp(sessionId: Long): Long?

    @Query("SELECT * FROM session_data_points WHERE sessionId = :sessionId ORDER BY timestampMs ASC")
    suspend fun getDataPointsForSession(sessionId: Long): List<SessionDataPoint>

    @Query("UPDATE sessions SET make = :make, model = :model, vin = :vin WHERE id = :id")
    suspend fun updateMakeModelVin(id: Long, make: String, model: String, vin: String?)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun deleteSession(id: Long)

    @Query("SELECT * FROM session_data_points WHERE sessionId = :sessionId AND latitude IS NOT NULL AND longitude IS NOT NULL ORDER BY timestampMs ASC")
    suspend fun getGpsPointsForSession(sessionId: Long): List<SessionDataPoint>
}
