package com.xycam.app.media

import com.xycam.app.gl.CropMatrixCalculator
import com.xycam.app.settings.BitrateQuality
import com.xycam.app.settings.OutputMode
import com.xycam.app.settings.VideoCodec
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution
import kotlin.math.roundToInt

/**
 * Pure Kotlin (JVM-testable) dynamic evaluator for the "Video quality" bottom sheet.
 * Combines live Camera2 stream capabilities, MediaCodec hardware encoder capabilities,
 * output mode (Both vs single), and active camera (Back vs Front) without hardcoded device lists.
 */
object VideoQualityEvaluator {

    const val AUDIO_BITRATE_BPS = 128_000

    val ORDERED_RESOLUTIONS = listOf(
        VideoResolution.HD_720P,
        VideoResolution.FHD_1080P,
        VideoResolution.UHD_4K
    )

    val ORDERED_FPS = listOf(
        VideoFps.FPS_30,
        VideoFps.FPS_60
    )

    data class CameraStreamCapabilities(
        val isFrontFacing: Boolean,
        val sensorOrientation: Int,
        val supportedStreamSizes: Map<Pair<VideoResolution, VideoFps>, Pair<Int, Int>>
    ) {
        fun supports(res: VideoResolution, fps: VideoFps): Boolean =
            supportedStreamSizes.containsKey(res to fps)

        fun streamSizeFor(res: VideoResolution, fps: VideoFps): Pair<Int, Int>? =
            supportedStreamSizes[res to fps]
    }

    data class ResolutionOptionState(
        val resolution: VideoResolution,
        val subtitle: String,
        val enabled: Boolean,
        val disabledReason: String?
    )

    data class FpsOptionState(
        val fps: VideoFps,
        val enabled: Boolean,
        val disabledReason: String?
    )

    data class DowngradeResult(
        val resolution: VideoResolution,
        val fps: VideoFps,
        val noticeMessage: String?
    )

    data class OutputDimensionReport(
        val landscapeEncoded: Pair<Int, Int>,
        val landscapeSensorCrop: Pair<Int, Int>?,
        val portraitEncoded: Pair<Int, Int>,
        val portraitSensorCrop: Pair<Int, Int>?,
        val hasSmallerCropThanLabel: Boolean,
        val summaryLine: String?
    )

    data class SheetState(
        val resolutionOptions: List<ResolutionOptionState>,
        val fpsOptions: List<FpsOptionState>,
        val activeResolution: VideoResolution,
        val activeFps: VideoFps,
        val estimatedMbPerMinute: Int,
        val estimatedSizeText: String,
        val dimensionReport: OutputDimensionReport,
        val disabledExplanation: String?
    )

    fun resolutionSubtitle(res: VideoResolution): String = when (res) {
        VideoResolution.HD_720P -> "Small files"
        VideoResolution.FHD_1080P -> "Balanced"
        VideoResolution.UHD_4K -> "Sharpest"
    }

    fun isCombinationSupported(
        res: VideoResolution,
        fps: VideoFps,
        outputMode: OutputMode,
        cameraCaps: CameraStreamCapabilities,
        encoderCaps: EncoderCapabilityResolver.CapabilitySnapshot
    ): Pair<Boolean, String?> {
        // 1. Check Camera2 sensor + FPS capability first
        if (!cameraCaps.supports(res, fps)) {
            val anyFpsForRes = ORDERED_FPS.any { cameraCaps.supports(res, it) }
            val anyResForFps = ORDERED_RESOLUTIONS.any { cameraCaps.supports(it, fps) }
            val reason = when {
                !anyFpsForRes && cameraCaps.isFrontFacing ->
                    "${res.shortLabel} isn't available on front camera"
                !anyFpsForRes ->
                    "${res.shortLabel} isn't supported by this camera"
                !anyResForFps && cameraCaps.isFrontFacing ->
                    "${fps.value} fps isn't available on front camera"
                else ->
                    "${fps.value} fps isn't available in ${res.shortLabel}"
            }
            return false to reason
        }

        // 2. Check Hardware MediaCodec capability (single vs concurrent Both)
        val encoderSupported = if (outputMode == OutputMode.DUAL) {
            when {
                res == VideoResolution.UHD_4K && fps == VideoFps.FPS_60 -> encoderCaps.supportsDual4K60
                res == VideoResolution.UHD_4K -> encoderCaps.supportsDual4K30
                res == VideoResolution.FHD_1080P && fps == VideoFps.FPS_60 -> encoderCaps.supportsDual1080p60
                res == VideoResolution.FHD_1080P -> encoderCaps.supportsDual1080p30
                else -> true
            }
        } else {
            when {
                res == VideoResolution.UHD_4K && fps == VideoFps.FPS_60 -> encoderCaps.supports4K60Single
                res == VideoResolution.UHD_4K -> encoderCaps.supports4K30Single
                else -> true
            }
        }

        if (!encoderSupported) {
            val reason = when {
                outputMode == OutputMode.DUAL && res == VideoResolution.UHD_4K && fps == VideoFps.FPS_60 ->
                    "60 fps isn't available in 4K"
                outputMode == OutputMode.DUAL && res == VideoResolution.UHD_4K ->
                    "4K isn't available in Both mode"
                outputMode == OutputMode.DUAL && fps == VideoFps.FPS_60 ->
                    "60 fps isn't available in Both mode for ${res.shortLabel}"
                fps == VideoFps.FPS_60 ->
                    "60 fps isn't available in ${res.shortLabel}"
                else ->
                    "${res.shortLabel} isn't supported on this device"
            }
            return false to reason
        }

        return true to null
    }

    /**
     * Ensures the active (resolution, fps) pair is supported; if switching resolution, mode, or
     * camera invalidates it, automatically downgrades to the highest valid combination and returns
     * a short user-facing notice.
     */
    fun resolveValidSelection(
        requestedRes: VideoResolution,
        requestedFps: VideoFps,
        outputMode: OutputMode,
        cameraCaps: CameraStreamCapabilities,
        encoderCaps: EncoderCapabilityResolver.CapabilitySnapshot
    ): DowngradeResult {
        val normalizedFps = if (requestedFps == VideoFps.FPS_60) VideoFps.FPS_60 else VideoFps.FPS_30
        if (isCombinationSupported(requestedRes, normalizedFps, outputMode, cameraCaps, encoderCaps).first) {
            return DowngradeResult(requestedRes, normalizedFps, noticeMessage = null)
        }

        // First try keeping the requested resolution at 30 fps
        if (normalizedFps == VideoFps.FPS_60 &&
            isCombinationSupported(requestedRes, VideoFps.FPS_30, outputMode, cameraCaps, encoderCaps).first
        ) {
            val notice = if (cameraCaps.isFrontFacing) {
                "Switched to 30 fps on front camera"
            } else {
                "Switched to 30 fps for ${requestedRes.shortLabel}"
            }
            return DowngradeResult(requestedRes, VideoFps.FPS_30, noticeMessage = notice)
        }

        // Otherwise step down resolution while preserving preferred FPS when possible
        val fallbackOrder = ORDERED_RESOLUTIONS
            .filter { it.longEdge <= requestedRes.longEdge }
            .reversed()

        for (candidateRes in fallbackOrder) {
            if (isCombinationSupported(candidateRes, normalizedFps, outputMode, cameraCaps, encoderCaps).first) {
                val notice = "Switched to ${candidateRes.shortLabel} ${normalizedFps.value} fps"
                return DowngradeResult(candidateRes, normalizedFps, noticeMessage = notice)
            }
            if (isCombinationSupported(candidateRes, VideoFps.FPS_30, outputMode, cameraCaps, encoderCaps).first) {
                val notice = "Switched to ${candidateRes.shortLabel} 30 fps"
                return DowngradeResult(candidateRes, VideoFps.FPS_30, noticeMessage = notice)
            }
        }

        return DowngradeResult(VideoResolution.HD_720P, VideoFps.FPS_30, "Switched to 720p 30 fps")
    }

    fun estimateMegabytesPerMinute(
        resolution: VideoResolution,
        fps: VideoFps,
        codec: VideoCodec,
        quality: BitrateQuality,
        recordAudio: Boolean,
        outputMode: OutputMode
    ): Int {
        val videoBps = EncoderCapabilityResolver.resolveBitrateBps(resolution, fps, codec, quality).toLong()
        val audioBps = if (recordAudio) AUDIO_BITRATE_BPS.toLong() else 0L
        val fileCount = if (outputMode == OutputMode.DUAL) 2L else 1L
        val bytesPerMinute = ((videoBps + audioBps) * 60L / 8L) * fileCount
        return (bytesPerMinute.toDouble() / (1024.0 * 1024.0)).roundToInt().coerceAtLeast(1)
    }

    fun computeOutputDimensions(
        resolution: VideoResolution,
        outputMode: OutputMode,
        streamSize: Pair<Int, Int>?,
        sensorOrientation: Int,
        deviceOrientationDegrees: Int,
        isFrontFacing: Boolean
    ): OutputDimensionReport {
        val targetX = resolution.landscapeWidth to resolution.landscapeHeight
        val targetY = resolution.portraitWidth to resolution.portraitHeight

        if (streamSize == null || streamSize.first <= 0 || streamSize.second <= 0) {
            return OutputDimensionReport(
                landscapeEncoded = targetX,
                landscapeSensorCrop = null,
                portraitEncoded = targetY,
                portraitSensorCrop = null,
                hasSmallerCropThanLabel = false,
                summaryLine = null
            )
        }

        val uprightRot = CropMatrixCalculator.computeUprightRotationCw(
            sensorOrientation = sensorOrientation,
            deviceOrientationDegrees = deviceOrientationDegrees,
            isFrontFacing = isFrontFacing
        )
        val swapped = uprightRot == 90 || uprightRot == 270
        val uprightW = if (swapped) streamSize.second else streamSize.first
        val uprightH = if (swapped) streamSize.first else streamSize.second

        val cropX = computeSensorCropPixels(uprightW, uprightH, CropMatrixCalculator.ASPECT_LANDSCAPE_16_9)
        val cropY = computeSensorCropPixels(uprightW, uprightH, CropMatrixCalculator.ASPECT_PORTRAIT_9_16)

        val xSmaller = outputMode.includesLandscape &&
            (cropX.first < targetX.first - 16 || cropX.second < targetX.second - 16)
        val ySmaller = outputMode.includesPortrait &&
            (cropY.first < targetY.first - 16 || cropY.second < targetY.second - 16)
        val hasSmaller = xSmaller || ySmaller

        val summary = if (hasSmaller) {
            when (outputMode) {
                OutputMode.DUAL -> {
                    val xPart = if (xSmaller) {
                        "Landscape ${cropX.first}x${cropX.second}"
                    } else {
                        "Landscape ${targetX.first}x${targetX.second}"
                    }
                    val yPart = if (ySmaller) {
                        "Portrait ${cropY.first}x${cropY.second}"
                    } else {
                        "Portrait ${targetY.first}x${targetY.second}"
                    }
                    "Actual sensor crop: $xPart, $yPart"
                }
                OutputMode.LANDSCAPE ->
                    "Actual sensor crop: ${cropX.first}x${cropX.second} (scaled to ${targetX.first}x${targetX.second})"
                OutputMode.PORTRAIT ->
                    "Actual sensor crop: ${cropY.first}x${cropY.second} (scaled to ${targetY.first}x${targetY.second})"
            }
        } else {
            null
        }

        return OutputDimensionReport(
            landscapeEncoded = targetX,
            landscapeSensorCrop = cropX,
            portraitEncoded = targetY,
            portraitSensorCrop = cropY,
            hasSmallerCropThanLabel = hasSmaller,
            summaryLine = summary
        )
    }

    private fun computeSensorCropPixels(uprightW: Int, uprightH: Int, targetAspect: Float): Pair<Int, Int> {
        val uprightAspect = uprightW.toFloat() / uprightH.toFloat()
        val w: Int
        val h: Int
        if (targetAspect > uprightAspect) {
            w = uprightW
            h = (uprightW / targetAspect).roundToInt()
        } else {
            h = uprightH
            w = (uprightH * targetAspect).roundToInt()
        }
        return (w and 1.inv()).coerceAtLeast(2) to (h and 1.inv()).coerceAtLeast(2)
    }

    fun evaluateSheet(
        selectedRes: VideoResolution,
        selectedFps: VideoFps,
        outputMode: OutputMode,
        codec: VideoCodec,
        quality: BitrateQuality,
        recordAudio: Boolean,
        deviceOrientationDegrees: Int,
        cameraCaps: CameraStreamCapabilities,
        encoderCaps: EncoderCapabilityResolver.CapabilitySnapshot
    ): SheetState {
        val effectiveCodec = if (codec == VideoCodec.HEVC && !encoderCaps.supportsHevc) {
            VideoCodec.AVC
        } else {
            codec
        }
        val valid = resolveValidSelection(selectedRes, selectedFps, outputMode, cameraCaps, encoderCaps)
        val activeRes = valid.resolution
        val activeFps = valid.fps

        val resOptions = ORDERED_RESOLUTIONS.map { res ->
            val supportedAt30 = isCombinationSupported(res, VideoFps.FPS_30, outputMode, cameraCaps, encoderCaps)
            val supportedAt60 = isCombinationSupported(res, VideoFps.FPS_60, outputMode, cameraCaps, encoderCaps)
            val enabled = supportedAt30.first || supportedAt60.first
            ResolutionOptionState(
                resolution = res,
                subtitle = resolutionSubtitle(res),
                enabled = enabled,
                disabledReason = if (enabled) null else supportedAt30.second
            )
        }

        val fpsOptions = ORDERED_FPS.map { fps ->
            val (ok, reason) = isCombinationSupported(activeRes, fps, outputMode, cameraCaps, encoderCaps)
            FpsOptionState(
                fps = fps,
                enabled = ok,
                disabledReason = reason
            )
        }

        val mbPerMin = estimateMegabytesPerMinute(
            resolution = activeRes,
            fps = activeFps,
            codec = effectiveCodec,
            quality = quality,
            recordAudio = recordAudio,
            outputMode = outputMode
        )
        val sizeText = if (outputMode == OutputMode.DUAL) {
            "About $mbPerMin MB per minute for 2 files"
        } else {
            "About $mbPerMin MB per minute"
        }

        val streamSize = cameraCaps.streamSizeFor(activeRes, activeFps)
        val dimReport = computeOutputDimensions(
            resolution = activeRes,
            outputMode = outputMode,
            streamSize = streamSize,
            sensorOrientation = cameraCaps.sensorOrientation,
            deviceOrientationDegrees = deviceOrientationDegrees,
            isFrontFacing = cameraCaps.isFrontFacing
        )

        // Pick the most relevant disabled explanation to display below the rows (if any option is disabled)
        val explanation = fpsOptions.firstOrNull { !it.enabled }?.disabledReason
            ?: resOptions.firstOrNull { !it.enabled }?.disabledReason

        return SheetState(
            resolutionOptions = resOptions,
            fpsOptions = fpsOptions,
            activeResolution = activeRes,
            activeFps = activeFps,
            estimatedMbPerMinute = mbPerMin,
            estimatedSizeText = sizeText,
            dimensionReport = dimReport,
            disabledExplanation = explanation
        )
    }
}
