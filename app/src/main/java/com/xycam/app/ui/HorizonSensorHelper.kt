package com.xycam.app.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Low-power gravity/accelerometer listener for the optional Horizon Level indicator.
 *
 * Handles the flat-device singularity: when the phone lies flat on a table, gravity is almost
 * entirely along the Z axis (gx ≈ 0, gy ≈ 0), making atan2(gx, gy) noisy. When in-plane gravity
 * falls below [MIN_IN_PLANE_GRAVITY], the horizon indicator smoothly hides instead of jittering.
 */
class HorizonSensorHelper(
    context: Context,
    private val onHorizonUpdated: (tiltDegrees: Float, isValid: Boolean) -> Unit
) : SensorEventListener {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var registered = false
    private var smoothedTilt = 0f
    private var lastEmittedTilt = Float.NaN
    private var lastValid = false
    private var hasSample = false

    fun start() {
        if (registered || sensor == null) return
        hasSample = false
        lastEmittedTilt = Float.NaN
        lastValid = false
        registered = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        if (!registered) return
        sensorManager.unregisterListener(this)
        registered = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val gx = event.values[0]
        val gy = event.values[1]
        val inPlaneMag = hypot(gx.toDouble(), gy.toDouble()).toFloat()

        // Hysteresis around flat-on-table threshold so it doesn't flicker near the boundary
        val threshold = if (lastValid) FLAT_HIDE_THRESHOLD else FLAT_SHOW_THRESHOLD
        if (inPlaneMag < threshold) {
            if (lastValid || !hasSample) {
                lastValid = false
                hasSample = false
                onHorizonUpdated(0f, false)
            }
            return
        }

        val rawDeg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        val nearestCardinal = (rawDeg / 90f).roundToInt() * 90f
        val relativeTilt = (rawDeg - nearestCardinal).coerceIn(-45f, 45f)

        smoothedTilt = if (!hasSample) {
            hasSample = true
            relativeTilt
        } else {
            // Shortest angular delta in [-45, 45] range to avoid jumps at ±45° boundary
            var delta = relativeTilt - smoothedTilt
            if (delta > 45f) delta -= 90f
            if (delta < -45f) delta += 90f
            (smoothedTilt + SMOOTH_ALPHA * delta).coerceIn(-45f, 45f)
        }

        // Deadband to suppress micro-jitter when holding steady
        if (!lastValid || lastEmittedTilt.isNaN() || abs(smoothedTilt - lastEmittedTilt) >= DEADBAND_DEGREES) {
            lastValid = true
            lastEmittedTilt = smoothedTilt
            onHorizonUpdated(smoothedTilt, true)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val FLAT_HIDE_THRESHOLD = 2.6f // m/s^2 (~75 deg from upright)
        private const val FLAT_SHOW_THRESHOLD = 3.2f // m/s^2 (~70 deg from upright)
        private const val SMOOTH_ALPHA = 0.14f
        private const val DEADBAND_DEGREES = 0.25f
    }
}
