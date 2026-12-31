package com.obdiitools.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [SessionEntity::class, SessionDataPoint::class],
    version = 19,
    exportSchema = true,
)
abstract class OBDDatabase : RoomDatabase() {
    abstract fun sessionDao(): SessionDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN maxCoolantTempC INTEGER")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN make TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN model TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN totalFuelLitres REAL")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtSpeedKph INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtEngineRpm INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtSlipRpm INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtTempC INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtRatio REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtPrimaryPressureMpa REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtSecondaryPressureMpa REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtTargetSecondaryPressureMpa REAL")
            }
        }


        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN deviceAddress TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN transport TEXT NOT NULL DEFAULT 'unknown'")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterAti TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterDescription TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterManufacturerData TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterModel TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterModelConfidence TEXT NOT NULL DEFAULT 'unknown'")
            }
        }

        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN stftBank1Pct REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN ltftBank1Pct REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN stftBank2Pct REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN ltftBank2Pct REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN timingAdvanceDeg REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN intakeAirTempC INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN throttleRelativePercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN throttleBPercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN throttleCommandedPercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accelPedalDPercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accelPedalEPercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accelPedalFPercent REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accelPedalRelativePercent REAL")
            }
        }

        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN nissanFrontLeftWheelSpeedKph REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN nissanFrontRightWheelSpeedKph REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN nissanRearLeftWheelSpeedKph REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN nissanRearRightWheelSpeedKph REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN nissanWheelSpeedTimestampMs INTEGER")
            }
        }

        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gpsBearingDegrees REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gpsBearingAccuracyDegrees REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtTimestampMs INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN linearAccelerationX REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN linearAccelerationY REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN linearAccelerationZ REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accelerometerTimestampMs INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gyroscopeX REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gyroscopeY REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gyroscopeZ REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gyroscopeTimestampMs INTEGER")
            }
        }

        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN obdTimestampMs INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gpsSpeedKph REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gpsTimestampMs INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN gpsSpeedAccuracyMps REAL")
            }
        }

        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN cvtSpeedAuxByte6Raw INTEGER")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterServiceUUIDs TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterRssi INTEGER")
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterManufacturer TEXT NOT NULL DEFAULT ''")
                database.execSQL("ALTER TABLE sessions ADD COLUMN adapterIdentificationEvidence TEXT NOT NULL DEFAULT ''")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN fuelLevelPercent REAL")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaFrontLeftWheelSpeedKph INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaFrontRightWheelSpeedKph INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaRearLeftWheelSpeedKph INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaRearRightWheelSpeedKph INTEGER")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN ambientTempC INTEGER")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN diagnosticEventType TEXT")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN diagnosticEventDetail TEXT")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaSelectedGear TEXT")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN mazdaTransmissionTempC REAL")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE sessions ADD COLUMN vin TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN latitude REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN longitude REAL")
                database.execSQL("ALTER TABLE session_data_points ADD COLUMN accuracy REAL")
            }
        }
    }
}
