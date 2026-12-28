package com.xycam.app.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size
import com.xycam.app.settings.VideoResolution
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class LensOption(
    val label: String,
    val cameraId: String,
    val zoomRatio: Float,
    val isPhysicalSwitch: Boolean,
    val focalLengthMm: Float?
)

data class CameraHardwareProfile(
    val cameraId: String,
    val isFrontFacing: Boolean,
    val sensorOrientation: Int,
    val activeArraySize: Rect,
    val hasFlash: Boolean,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val evRange: Range<Int>,
    val evStep: Rational,
    val supportsEis: Boolean,
    val supportsOis: Boolean,
    val hardwareLevelName: String,
    val availableFpsRanges: List<Range<Int>>,
    val streamSizes: List<Size>,
    val jpegSizes: List<Size>,
    val minFrameDurationsNs: Map<Size, Long>,
    val focalLengths: FloatArray,
    val isoRange: Range<Int>,
    val exposureTimeRangeNs: Range<Long>,
    val minFocusDistance: Float,
    val availableAwbModes: IntArray
) {
    fun supportsFps(targetFps: Int): Boolean =
        availableFpsRanges.any { it.upper >= targetFps }

    fun chooseBestFpsRange(targetFps: Int, isVideo: Boolean): Range<Int> {
        if (availableFpsRanges.isEmpty()) return Range(15, 30)
        // For video, prefer fixed [fps, fps] range to keep encoder frame pacing smooth
        if (isVideo) {
            availableFpsRanges.firstOrNull { it.lower == targetFps && it.upper == targetFps }
                ?.let { return it }
            availableFpsRanges
                .filter { it.upper == targetFps }
                .maxByOrNull { it.lower }
                ?.let { return it }
        }
        // Fallback: closest upper bound <= targetFps, or highest available
        return availableFpsRanges
            .filter { it.upper <= targetFps }
            .maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
            ?: availableFpsRanges.minByOrNull { abs(it.upper - targetFps) }
            ?: Range(15, 30)
    }

    /**
     * Picks the best 4:3 Open-Gate SurfaceTexture stream size for the active mode and FPS.
     * In Video mode, always picks the highest FPS-capable 4:3 stream (up to ~4200px wide) once,
     * so switching between 720p / 1080p / 4K in the UI never restarts the camera or blinks.
     */
    fun chooseOpenGateStreamSize(
        targetResolution: VideoResolution,
        targetFps: Int,
        isVideoMode: Boolean
    ): Size {
        if (streamSizes.isEmpty()) return Size(1440, 1080)

        val maxReasonableLongEdge = if (isVideoMode) 4200 else 2880

        val maxAllowedDurationNs = if (targetFps > 0) {
            ((1_000_000_000L / targetFps) * 1.10).toLong()
        } else {
            Long.MAX_VALUE
        }

        val fourByThree = streamSizes.filter { size ->
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - (4f / 3f)) <= 0.08f
        }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else streamSizes

        val fpsCapable = pool.filter { size ->
            val minDur = minFrameDurationsNs[size] ?: 0L
            minDur <= 0L || minDur <= maxAllowedDurationNs
        }
        val candidates = if (fpsCapable.isNotEmpty()) fpsCapable else pool

        val bounded = candidates.filter { it.width <= maxReasonableLongEdge }
        val usable = if (bounded.isNotEmpty()) bounded else candidates

        if (!isVideoMode) {
            val previewTarget = usable
                .filter { it.width >= 1440 }
                .minByOrNull { it.width * it.height }
            if (previewTarget != null) return previewTarget
        }

        return usable.maxByOrNull { it.width * it.height } ?: Size(1440, 1080)
    }

    /**
     * Picks the largest 4:3 JPEG capture size for DualPhotoProcessor.
     */
    fun chooseFullRes4x3JpegSize(): Size {
        if (jpegSizes.isEmpty()) return Size(4000, 3000)
        val fourByThree = jpegSizes.filter { size ->
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - (4f / 3f)) <= 0.08f
        }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else jpegSizes
        // Cap around 16MP to avoid extreme memory spikes on 50MP/200MP full-remosaic streams
        val fastPool = pool.filter { it.width.toLong() * it.height.toLong() <= 16_500_000L }
        return (if (fastPool.isNotEmpty()) fastPool else pool)
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?: Size(4000, 3000)
    }

    /**
     * Queries live Camera2 output sizes and minFrameDurations to determine which
     * (VideoResolution, VideoFps) combinations this camera actually supports.
     *
     * Uses the universal short-edge rule for 4:3 Open-Gate streams:
     *   - 720p  -> 4:3 short edge >= ~720  (e.g. 960x720, 1280x960)
     *   - 1080p -> 4:3 short edge >= ~1080 (e.g. 1440x1080, 1600x1200, 1920x1440)
     *   - 4K    -> 4:3 short edge >= ~2160 (e.g. 2880x2160, 3840x2880, 4000x3000)
     */
    fun toVideoStreamCapabilities(): com.xycam.app.media.VideoQualityEvaluator.CameraStreamCapabilities {
        val supported = mutableMapOf<Pair<VideoResolution, com.xycam.app.settings.VideoFps>, Pair<Int, Int>>()
        val fourByThree = streamSizes.filter { size ->
            val ratio = size.width.toFloat() / size.height.toFloat()
            abs(ratio - (4f / 3f)) <= 0.08f
        }
        val pool = if (fourByThree.isNotEmpty()) fourByThree else streamSizes

        for (res in com.xycam.app.media.VideoQualityEvaluator.ORDERED_RESOLUTIONS) {
            // Allow 5% tolerance for non-standard OEM 4:3 dimensions
            val requiredShortEdge = (res.shortEdge * 0.95f).toInt()
            for (fps in com.xycam.app.media.VideoQualityEvaluator.ORDERED_FPS) {
                if (!supportsFps(fps.value)) continue
                val maxAllowedDurationNs = ((1_000_000_000L / fps.value) * 1.10).toLong()
                val matching = pool.filter { size ->
                    val minDur = minFrameDurationsNs[size] ?: 0L
                    val shortEdge = minOf(size.width, size.height)
                    shortEdge >= requiredShortEdge && (minDur <= 0L || minDur <= maxAllowedDurationNs)
                }
                if (matching.isNotEmpty()) {
                    val chosen = chooseOpenGateStreamSize(res, fps.value, isVideoMode = true)
                    supported[res to fps] = chosen.width to chosen.height
                }
            }
        }
        return com.xycam.app.media.VideoQualityEvaluator.CameraStreamCapabilities(
            isFrontFacing = isFrontFacing,
            sensorOrientation = sensorOrientation,
            supportedStreamSizes = supported
        )
    }
}

class CameraCapabilityResolver(context: Context) {

    private val cameraManager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    fun getPrimaryCameraId(front: Boolean): String? {
        val targetFacing = if (front) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return runCatching {
            cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == targetFacing
            }
        }.getOrNull()
    }

    fun resolveProfile(cameraId: String): CameraHardwareProfile {
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
            ?: CameraCharacteristics.LENS_FACING_BACK
        val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            ?: Rect(0, 0, 4000, 3000)
        val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true

        val (minZoom, maxZoom) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                range.lower.coerceAtLeast(0.4f) to range.upper.coerceAtLeast(1f)
            } else {
                1f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
            }
        } else {
            1f to (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
        }

        val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP) ?: Rational(1, 3)

        val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?: IntArray(0)
        val supportsEis = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?: IntArray(0)
        val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val hwLevel = when (chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "UNKNOWN"
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.toList()
            ?: emptyList()

        val configMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val streamSizes = configMap?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val jpegSizes = configMap?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
        val minFrameDurations = buildMap {
            if (configMap != null) {
                for (size in streamSizes) {
                    val dur = runCatching {
                        configMap.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
                    }.getOrDefault(0L)
                    put(size, dur)
                }
            }
        }
        val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            ?: FloatArray(0)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(100, 3200)
        val exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(1_000_000L, 250_000_000L)
        val minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val availableAwbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?: intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)

        return CameraHardwareProfile(
            cameraId = cameraId,
            isFrontFacing = facing == CameraCharacteristics.LENS_FACING_FRONT,
            sensorOrientation = sensorOrientation,
            activeArraySize = activeArray,
            hasFlash = hasFlash,
            minZoomRatio = minZoom,
            maxZoomRatio = maxZoom,
            evRange = evRange,
            evStep = evStep,
            supportsEis = supportsEis,
            supportsOis = supportsOis,
            hardwareLevelName = hwLevel,
            availableFpsRanges = fpsRanges,
            streamSizes = streamSizes,
            jpegSizes = jpegSizes,
            minFrameDurationsNs = minFrameDurations,
            focalLengths = focalLengths,
            isoRange = isoRange,
            exposureTimeRangeNs = exposureTimeRangeNs,
            minFocusDistance = minFocusDistance,
            availableAwbModes = availableAwbModes
        )
    }

    /**
     * Discovers available lenses for the active camera direction.
     *
     * Strategy (OEM-safe):
     * 1. Prefer CONTROL_ZOOM_RATIO on the primary Logical Multi-Camera (API 30+) so vendor HAL
     *    switches seamlessly between Ultrawide (< 1.0x), Main (1.0x), and Telephoto (2x/3x).
     * 2. Fall back to exposed physical camera IDs in getCameraIdList() if minZoomRatio == 1.0f.
     */
    fun discoverLensOptions(front: Boolean): List<LensOption> {
        val primaryId = getPrimaryCameraId(front) ?: return emptyList()
        val primary = resolveProfile(primaryId)
        val primaryFocal = primary.focalLengths.firstOrNull()

        if (front) {
            val options = mutableListOf<LensOption>()
            if (primary.minZoomRatio < 0.92f) {
                val wideLabel = formatZoomLabel(primary.minZoomRatio)
                options += LensOption(wideLabel, primaryId, primary.minZoomRatio, false, primaryFocal)
            }
            options += LensOption("1x", primaryId, 1.0f, false, primaryFocal)
            return options
        }

        val options = mutableListOf<LensOption>()

        // Path 1: Logical camera supports ultrawide via CONTROL_ZOOM_RATIO (< 1.0f)
        if (primary.minZoomRatio < 0.95f) {
            val uwZoom = ((primary.minZoomRatio * 10f).roundToInt() / 10f).coerceAtLeast(primary.minZoomRatio)
            options += LensOption(
                label = formatZoomLabel(uwZoom),
                cameraId = primaryId,
                zoomRatio = primary.minZoomRatio,
                isPhysicalSwitch = false,
                focalLengthMm = null
            )
            options += LensOption("1x", primaryId, 1.0f, false, primaryFocal)
            if (primary.maxZoomRatio >= 2.0f) {
                options += LensOption("2x", primaryId, 2.0f, false, null)
            }
            if (primary.maxZoomRatio >= 5.0f) {
                options += LensOption("3x", primaryId, 3.0f, false, null)
            }
            return options
        }

        // Path 2: Fallback to exposed physical back camera IDs sorted by focal length
        val backPhysicals = runCatching {
            cameraManager.cameraIdList.mapNotNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) return@mapNotNull null
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
                if (focal == null || focal <= 0f) return@mapNotNull null
                id to focal
            }
        }.getOrDefault(emptyList())

        if (backPhysicals.size > 1 && primaryFocal != null && primaryFocal > 0f) {
            val seenLabels = mutableSetOf<String>()
            val sorted = backPhysicals.sortedBy { it.second }
            for ((id, focal) in sorted) {
                val ratio = focal / primaryFocal
                val label = when {
                    ratio < 0.85f -> formatZoomLabel(ratio.coerceIn(0.5f, 0.8f))
                    ratio in 0.85f..1.35f -> "1x"
                    else -> "${ratio.roundToInt().coerceAtLeast(2)}x"
                }
                if (seenLabels.add(label)) {
                    options += LensOption(
                        label = label,
                        cameraId = id,
                        zoomRatio = 1.0f,
                        isPhysicalSwitch = id != primaryId,
                        focalLengthMm = focal
                    )
                }
            }
            if (options.isNotEmpty()) {
                if (options.none { it.label == "2x" } && primary.maxZoomRatio >= 2.0f) {
                    options += LensOption("2x", primaryId, 2.0f, false, primaryFocal)
                }
                return options
            }
        }

        // Default single-sensor back camera with digital 2x shortcut if available
        options += LensOption("1x", primaryId, 1.0f, false, primaryFocal)
        if (primary.maxZoomRatio >= 2.0f) {
            options += LensOption("2x", primaryId, 2.0f, false, primaryFocal)
        }
        return options
    }

    fun buildLensDiagnosticsSummary(): String {
        val sb = StringBuilder()
        runCatching {
            val ids = cameraManager.cameraIdList
            for (id in ids) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "Back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    else -> "External"
                }
                val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.joinToString(", ") { String.format(Locale.US, "%.2fmm", it) }
                    ?: "N/A"
                val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                        ?.let { String.format(Locale.US, "%.1fx to %.1fx", it.lower, it.upper) }
                        ?: "1.0x"
                } else {
                    val maxZ = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                    String.format(Locale.US, "1.0x to %.1fx", maxZ)
                }
                val profile = resolveProfile(id)
                sb.append("ID $id ($facing, ${profile.hardwareLevelName}): $focals, zoom $zoomRange\n")
            }
        }.onFailure {
            sb.append("Unable to inspect cameras: ${it.message}")
        }
        return sb.toString().trimEnd()
    }

    private fun formatZoomLabel(zoom: Float): String {
        val rounded = (zoom * 10f).roundToInt() / 10f
        return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
            "${rounded.roundToInt()}x"
        } else {
            String.format(Locale.US, "%.1fx", rounded)
        }
    }
}
