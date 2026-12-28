package com.xycam.app.camera

import android.content.Context
import android.view.OrientationEventListener
import kotlin.math.abs

/**
 * Gravity-aware orientation tracker that snaps raw accelerometer angles (0..359)
 * into discrete 0 / 90 / 180 / 270 degree device rotations with hysteresis to prevent jitter.
 */
class DeviceOrientationTracker(
    context: Context,
    private val onOrientationChanged: (Int) -> Unit
) {
    @Volatile
    var currentDegrees: Int = 0
        private set

    private val listener = object : OrientationEventListener(context.applicationContext) {
        override fun onOrientationChanged(orientation: Int) {
            if (orientation == ORIENTATION_UNKNOWN) return
            val next = snapWithHysteresis(orientation, currentDegrees)
            if (next != currentDegrees) {
                currentDegrees = next
                onOrientationChanged(next)
            }
        }
    }

    fun enable() {
        if (listener.canDetectOrientation()) {
            listener.enable()
        }
    }

    fun disable() {
        listener.disable()
    }

    companion object {
        private const val HYSTERESIS_DEGREES = 15

        fun snapWithHysteresis(rawDegrees: Int, previousSnapped: Int): Int {
            val normalized = ((rawDegrees % 360) + 360) % 360
            val distFromPrev = angularDistance(normalized, previousSnapped)
            if (distFromPrev < 45 + HYSTERESIS_DEGREES) {
                return previousSnapped
            }
            return when {
                normalized >= 315 || normalized < 45 -> 0
                normalized in 45 until 135 -> 90
                normalized in 135 until 225 -> 180
                else -> 270
            }
        }

        private fun angularDistance(a: Int, b: Int): Int {
            val diff = abs(a - b)
            return if (diff > 180) 360 - diff else diff
        }
    }
}
