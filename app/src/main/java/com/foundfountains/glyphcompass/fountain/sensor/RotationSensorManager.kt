package com.foundfountains.glyphcompass.fountain.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class RotationSensorManager(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val proximitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)

    private val _azimuthFlow = MutableStateFlow(0f)
    val azimuthFlow: StateFlow<Float> = _azimuthFlow.asStateFlow()

    private val _isObscuredFlow = MutableStateFlow(false)
    val isObscuredFlow: StateFlow<Boolean> = _isObscuredFlow.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    // Low-pass filter state using sin/cos decomposition to prevent 0/360 discontinuity
    private var smoothedSin = 0.0
    private var smoothedCos = 1.0
    private var isInitialized = false

    // Smoothing factor: 0.15 gives very smooth yet responsive rotation at 15-20Hz
    private val alpha = 0.18

    fun start() {
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        } ?: Log.w("RotationSensorManager", "TYPE_ROTATION_VECTOR sensor not available!")

        proximitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        isInitialized = false
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return

        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)

                // Azimuth in radians: -PI to +PI, where 0 is Magnetic/True North
                val rawAzimuthRad = orientationAngles[0].toDouble()

                val rawSin = sin(rawAzimuthRad)
                val rawCos = cos(rawAzimuthRad)

                if (!isInitialized) {
                    smoothedSin = rawSin
                    smoothedCos = rawCos
                    isInitialized = true
                } else {
                    // Spherical/angular low-pass filter
                    smoothedSin = (1.0 - alpha) * smoothedSin + alpha * rawSin
                    smoothedCos = (1.0 - alpha) * smoothedCos + alpha * rawCos
                }

                val smoothedRad = atan2(smoothedSin, smoothedCos)
                val smoothedDeg = (Math.toDegrees(smoothedRad).toFloat() + 360f) % 360f

                _azimuthFlow.value = smoothedDeg
            }

            Sensor.TYPE_PROXIMITY -> {
                val distance = event.values[0]
                val maxRange = event.sensor.maximumRange
                // If distance is less than maxRange (or near 0), device is obscured/in pocket
                val isObscured = distance < maxRange && distance < 5.0f
                _isObscuredFlow.value = isObscured
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        // No-op
    }
}
