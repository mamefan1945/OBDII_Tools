package com.obdiitools.obd

enum class CVTDataSource(val badge: String) {
    SENSOR("SENSOR"),
    INFERRED("INFERRED"),
    UNAVAILABLE("N/A"),
}

enum class LockupState(val label: String, val description: String) {
    LOCKED("LOCKED",   "Converter clutch engaged — no slip"),
    SLIPPING("SLIPPING", "Converter clutch partially engaged"),
    OPEN("OPEN",       "Fluid coupling active — torque converter open"),
    UNKNOWN("UNKNOWN", "Insufficient data to determine state"),
}

data class CVTReading<T>(
    val value: T?,
    val source: CVTDataSource = CVTDataSource.UNAVAILABLE,
)

data class CVTData(
    val speedKph:      CVTReading<Int>           = CVTReading(null),
    /** Raw, unidentified byte 6 from the Nissan CVT7 2101 response. */
    val tcmByte6Raw:   CVTReading<Int>           = CVTReading(null),
    val engineRpm:     CVTReading<Int>           = CVTReading(null),
    val inputShaftRpm: CVTReading<Int>           = CVTReading(null),
    val slipRpm:       CVTReading<Int>           = CVTReading(null),
    val lockupState:   CVTReading<LockupState>   = CVTReading(LockupState.UNKNOWN),
    val cvtTempC:      CVTReading<Int>           = CVTReading(null),
    val cvtRatio:      CVTReading<Float>         = CVTReading(null),
    val primaryPressureMpa: CVTReading<Float>   = CVTReading(null),
    val secondaryPressureMpa: CVTReading<Float> = CVTReading(null),
    val targetSecondaryPressureMpa: CVTReading<Float> = CVTReading(null),
    val linePressureMpa: CVTReading<Float>      = CVTReading(null),
    val accelerator: CVTReading<Float>          = CVTReading(null),
    val torqueConverterRatio: CVTReading<Float> = CVTReading(null),
    val cvtTemperatureCount: CVTReading<Int>    = CVTReading(null),
    val batteryVoltage: CVTReading<Float>       = CVTReading(null),
    val lockupCurrentAmps: CVTReading<Float>    = CVTReading(null),
    val luPressureMpa: CVTReading<Float>        = CVTReading(null),
    val selectorPosition: CVTReading<String>    = CVTReading(null),
    val virtualGear: CVTReading<Int>            = CVTReading(null),
    val dGearRatio: CVTReading<Float>           = CVTReading(null),
    val gForce: CVTReading<Float>                = CVTReading(null),
    val engineTorqueNm: CVTReading<Float>        = CVTReading(null),
    val enginePowerHp: CVTReading<Int>           = CVTReading(null),
    val outputTorqueNm: CVTReading<Int>          = CVTReading(null),
    val selectorStatusFlag: CVTReading<Boolean>  = CVTReading(null),
)
