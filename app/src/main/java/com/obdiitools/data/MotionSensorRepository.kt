package com.obdiitools.data

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

data class MotionSample(
    val timestampMs: Long,
    val accelerationX: Float?,
    val accelerationY: Float?,
    val accelerationZ: Float?,
    val accelerationTimestampMs: Long?,
    val gyroscopeX: Float?,
    val gyroscopeY: Float?,
    val gyroscopeZ: Float?,
    val gyroscopeTimestampMs: Long?,
)

@Singleton
class MotionSensorRepository @Inject constructor(
    @ApplicationContext context: Context,
) : SensorEventListener {
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val linearAcceleration = manager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val _samples = MutableSharedFlow<MotionSample>(
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val samples: SharedFlow<MotionSample> = _samples

    @Volatile private var running = false
    private var acceleration = FloatArray(3)
    private var accelerationTimestampNanos: Long? = null
    private var rotation = FloatArray(3)
    private var gyroscopeTimestampNanos: Long? = null
    private var lastEmitNanos = 0L

    @Synchronized
    fun start() {
        if (running) return
        acceleration = FloatArray(3)
        rotation = FloatArray(3)
        accelerationTimestampNanos = null
        gyroscopeTimestampNanos = null
        lastEmitNanos = 0L
        val registeredAcceleration = linearAcceleration?.let {
            manager.registerListener(this, it, SAMPLE_PERIOD_US, MAX_REPORT_LATENCY_US)
        } ?: false
        val registeredGyroscope = gyroscope?.let {
            manager.registerListener(this, it, SAMPLE_PERIOD_US, MAX_REPORT_LATENCY_US)
        } ?: false
        running = registeredAcceleration || registeredGyroscope
    }

    @Synchronized
    fun stop() {
        running = false
        manager.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        synchronized(this) {
            when (event.sensor.type) {
                Sensor.TYPE_LINEAR_ACCELERATION -> {
                    acceleration = event.values.copyOfRange(0, 3)
                    accelerationTimestampNanos = event.timestamp
                }
                Sensor.TYPE_GYROSCOPE -> {
                    rotation = event.values.copyOfRange(0, 3)
                    gyroscopeTimestampNanos = event.timestamp
                }
                else -> return
            }
            if (event.timestamp - lastEmitNanos < MIN_SAMPLE_INTERVAL_NANOS) return
            lastEmitNanos = event.timestamp
            val nowElapsedNanos = SystemClock.elapsedRealtimeNanos()
            fun toEpochMillis(sensorNanos: Long?): Long? = sensorNanos?.let {
                System.currentTimeMillis() - ((nowElapsedNanos - it) / 1_000_000L)
            }
            val accelTime = toEpochMillis(accelerationTimestampNanos)
            val gyroTime = toEpochMillis(gyroscopeTimestampNanos)
            val sampleTime = maxOf(accelTime ?: 0L, gyroTime ?: 0L)
            if (sampleTime <= 0L) return
            _samples.tryEmit(
                MotionSample(
                    timestampMs = sampleTime,
                    accelerationX = accelerationTimestampNanos?.let { acceleration[0] },
                    accelerationY = accelerationTimestampNanos?.let { acceleration[1] },
                    accelerationZ = accelerationTimestampNanos?.let { acceleration[2] },
                    accelerationTimestampMs = accelTime,
                    gyroscopeX = gyroscopeTimestampNanos?.let { rotation[0] },
                    gyroscopeY = gyroscopeTimestampNanos?.let { rotation[1] },
                    gyroscopeZ = gyroscopeTimestampNanos?.let { rotation[2] },
                    gyroscopeTimestampMs = gyroTime,
                )
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val SAMPLE_PERIOD_US = 50_000
        private const val MAX_REPORT_LATENCY_US = 0
        private const val MIN_SAMPLE_INTERVAL_NANOS = 45_000_000L
    }
}
