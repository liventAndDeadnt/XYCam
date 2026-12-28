package com.xycam.app.camera

import android.hardware.camera2.CameraMetadata
import java.util.Locale
import kotlin.math.roundToInt

enum class WhiteBalancePreset(val label: String, val awbMode: Int) {
    AUTO("Auto", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("Day", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("Cloudy", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("Tungsten", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("Fluor", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT);

    fun next(): WhiteBalancePreset {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }
}

data class ProControlsState(
    val enabled: Boolean = false,
    val manualIso: Int? = null,
    val manualShutterNs: Long? = null,
    val manualFocusDiopters: Float? = null,
    val whiteBalance: WhiteBalancePreset = WhiteBalancePreset.AUTO,
    val aeAfLocked: Boolean = false
) {
    val isManualExposure: Boolean
        get() = enabled && (manualIso != null || manualShutterNs != null)

    companion object {
        // Standard photographic shutter stops (nanoseconds)
        val SHUTTER_STOPS_NS = longArrayOf(
            250_000L,       // 1/4000s
            500_000L,       // 1/2000s
            1_000_000L,     // 1/1000s
            2_000_000L,     // 1/500s
            4_000_000L,     // 1/250s
            8_000_000L,     // 1/125s
            16_666_667L,    // 1/60s
            33_333_333L,    // 1/30s
            66_666_667L,    // 1/15s
            125_000_000L,   // 1/8s
            250_000_000L,   // 1/4s
            500_000_000L    // 1/2s
        )

        fun formatShutter(ns: Long): String {
            if (ns <= 0L) return "Auto"
            val secs = ns / 1_000_000_000.0
            return if (secs >= 0.25) {
                String.format(Locale.US, "%.1fs", secs)
            } else {
                val denom = (1.0 / secs).roundToInt().coerceAtLeast(1)
                "1/${denom}s"
            }
        }
    }
}
