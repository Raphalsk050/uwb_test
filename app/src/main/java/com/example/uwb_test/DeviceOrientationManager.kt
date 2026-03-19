package com.example.uwb_test

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Manages device orientation using the rotation vector sensor.
 * Provides a continuous stream of compass heading (azimuth) in degrees (0-360).
 */
class DeviceOrientationManager(context: Context) : SensorEventListener {

    companion object {
        private const val TAG = "DeviceOrientation"
        private const val ALPHA = 0.15f // Low-pass filter smoothing factor
    }

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val _heading = MutableStateFlow(0f)
    val heading: StateFlow<Float> = _heading.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)
    private var lastHeading = 0f
    private var isStarted = false

    fun start() {
        if (isStarted) return
        if (rotationSensor == null) {
            Log.w(TAG, "Rotation vector sensor not available!")
            return
        }
        sensorManager.registerListener(
            this, rotationSensor, SensorManager.SENSOR_DELAY_UI
        )
        isStarted = true
        Log.d(TAG, "Started compass heading tracking")
    }

    fun stop() {
        if (!isStarted) return
        sensorManager.unregisterListener(this)
        isStarted = false
        Log.d(TAG, "Stopped compass heading tracking")
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ROTATION_VECTOR) return

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
        SensorManager.getOrientation(rotationMatrix, orientationAngles)

        // orientationAngles[0] = azimuth in radians (-π to π)
        var azimuthDeg = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        if (azimuthDeg < 0) azimuthDeg += 360f

        // Low-pass filter to smooth jitter
        lastHeading = lowPassFilter(azimuthDeg, lastHeading)
        _heading.value = lastHeading
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        val accuracyStr = when (accuracy) {
            SensorManager.SENSOR_STATUS_UNRELIABLE -> "UNRELIABLE"
            SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "LOW"
            SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "MEDIUM"
            SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "HIGH"
            else -> "UNKNOWN"
        }
        Log.d(TAG, "Compass accuracy changed: $accuracyStr")
    }

    /**
     * Circular low-pass filter that handles the 0/360 degree wraparound.
     */
    private fun lowPassFilter(newValue: Float, oldValue: Float): Float {
        var diff = newValue - oldValue
        // Handle wraparound
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f

        var result = oldValue + ALPHA * diff
        if (result < 0f) result += 360f
        if (result >= 360f) result -= 360f
        return result
    }
}
