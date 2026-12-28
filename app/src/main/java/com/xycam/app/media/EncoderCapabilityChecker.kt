package com.xycam.app.media

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import com.xycam.app.settings.BitrateQuality
import com.xycam.app.settings.OutputMode
import com.xycam.app.settings.VideoCodec
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution
import kotlin.math.roundToInt

/**
 * Pure Kotlin (JVM-testable) bitrate and concurrent Dual Video fallback resolver.
 */
object EncoderCapabilityResolver {

    data class CapabilitySnapshot(
        val supportsHevc: Boolean,
        val maxConcurrentInstances: Int,
        val supports4K60Single: Boolean,
        val supports4K30Single: Boolean,
        val supportsDual4K60: Boolean,
        val supportsDual4K30: Boolean,
        val supportsDual1080p60: Boolean,
        val supportsDual1080p30: Boolean
    ) {
        fun maxDualProfileLabel(): String = when {
            supportsDual4K60 -> "Dual 4K 60fps"
            supportsDual4K30 -> "Dual 4K 30fps"
            supportsDual1080p60 -> "Dual 1080p 60fps"
            supportsDual1080p30 -> "Dual 1080p 30fps"
            else -> "Dual 720p 30fps"
        }
    }

    data class ResolvedVideoProfile(
        val resolution: VideoResolution,
        val fps: VideoFps,
        val codec: VideoCodec,
        val bitrateBps: Int,
        val wasCapped: Boolean,
        val fallbackReason: String?
    )

    fun resolveBitrateBps(
        resolution: VideoResolution,
        fps: VideoFps,
        codec: VideoCodec,
        quality: BitrateQuality
    ): Int {
        val baseH264At30 = when (resolution) {
            VideoResolution.UHD_4K -> 44_000_000f
            VideoResolution.FHD_1080P -> 16_000_000f
            VideoResolution.HD_720P -> 8_000_000f
        }
        val codecFactor = when (codec) {
            VideoCodec.HEVC -> 0.68f
            VideoCodec.AVC -> 1.0f
        }
        val fpsFactor = when (fps) {
            VideoFps.FPS_60 -> 1.45f
            VideoFps.FPS_30 -> 1.0f
            VideoFps.FPS_24 -> 0.85f
        }
        return (baseH264At30 * codecFactor * fpsFactor * quality.multiplier)
            .roundToInt()
            .coerceAtLeast(3_000_000)
    }

    fun resolveProfile(
        outputMode: OutputMode,
        requestedResolution: VideoResolution,
        requestedFps: VideoFps,
        requestedCodec: VideoCodec,
        quality: BitrateQuality,
        caps: CapabilitySnapshot
    ): ResolvedVideoProfile {
        val effectiveCodec = if (requestedCodec == VideoCodec.HEVC && !caps.supportsHevc) {
            VideoCodec.AVC
        } else {
            requestedCodec
        }

        if (outputMode != OutputMode.DUAL) {
            var res = requestedResolution
            var fps = requestedFps
            var capped = false
            var reason: String? = null

            if (res == VideoResolution.UHD_4K && fps == VideoFps.FPS_60 && !caps.supports4K60Single) {
                if (caps.supports4K30Single) {
                    fps = VideoFps.FPS_30
                    capped = true
                    reason = "4K60 unsupported; using 4K30"
                } else {
                    res = VideoResolution.FHD_1080P
                    capped = true
                    reason = "4K unsupported; using 1080p60"
                }
            } else if (res == VideoResolution.UHD_4K && !caps.supports4K30Single) {
                res = VideoResolution.FHD_1080P
                capped = true
                reason = "4K unsupported; using 1080p"
            }

            return ResolvedVideoProfile(
                resolution = res,
                fps = fps,
                codec = effectiveCodec,
                bitrateBps = resolveBitrateBps(res, fps, effectiveCodec, quality),
                wasCapped = capped,
                fallbackReason = reason
            )
        }

        // Dual mode (X+Y): cap to highest safe concurrent profile <= requested
        val candidates = listOf(
            VideoResolution.UHD_4K to VideoFps.FPS_60,
            VideoResolution.UHD_4K to VideoFps.FPS_30,
            VideoResolution.UHD_4K to VideoFps.FPS_24,
            VideoResolution.FHD_1080P to VideoFps.FPS_60,
            VideoResolution.FHD_1080P to VideoFps.FPS_30,
            VideoResolution.FHD_1080P to VideoFps.FPS_24,
            VideoResolution.HD_720P to VideoFps.FPS_30
        )

        fun isSupportedDual(r: VideoResolution, f: VideoFps): Boolean = when {
            r == VideoResolution.UHD_4K && f == VideoFps.FPS_60 -> caps.supportsDual4K60
            r == VideoResolution.UHD_4K -> caps.supportsDual4K30
            r == VideoResolution.FHD_1080P && f == VideoFps.FPS_60 -> caps.supportsDual1080p60
            r == VideoResolution.FHD_1080P -> caps.supportsDual1080p30
            else -> true
        }

        if (isSupportedDual(requestedResolution, requestedFps)) {
            return ResolvedVideoProfile(
                resolution = requestedResolution,
                fps = requestedFps,
                codec = effectiveCodec,
                bitrateBps = resolveBitrateBps(requestedResolution, requestedFps, effectiveCodec, quality),
                wasCapped = false,
                fallbackReason = null
            )
        }

        val requestedPixelsPerSec = requestedResolution.longEdge.toLong() *
            requestedResolution.shortEdge.toLong() * requestedFps.value.toLong()

        val chosen = candidates.firstOrNull { (r, f) ->
            val pps = r.longEdge.toLong() * r.shortEdge.toLong() * f.value.toLong()
            pps <= requestedPixelsPerSec && isSupportedDual(r, f)
        } ?: (VideoResolution.HD_720P to VideoFps.FPS_30)

        return ResolvedVideoProfile(
            resolution = chosen.first,
            fps = chosen.second,
            codec = effectiveCodec,
            bitrateBps = resolveBitrateBps(chosen.first, chosen.second, effectiveCodec, quality),
            wasCapped = true,
            fallbackReason = "Dual capped to ${chosen.first.shortLabel} ${chosen.second.value}fps"
        )
    }

    fun nextFallbackForDual(
        currentRes: VideoResolution,
        currentFps: VideoFps
    ): Pair<VideoResolution, VideoFps>? = when {
        currentRes == VideoResolution.UHD_4K && currentFps == VideoFps.FPS_60 ->
            VideoResolution.UHD_4K to VideoFps.FPS_30
        currentRes == VideoResolution.UHD_4K ->
            VideoResolution.FHD_1080P to VideoFps.FPS_60
        currentRes == VideoResolution.FHD_1080P && currentFps == VideoFps.FPS_60 ->
            VideoResolution.FHD_1080P to VideoFps.FPS_30
        currentRes == VideoResolution.FHD_1080P ->
            VideoResolution.HD_720P to VideoFps.FPS_30
        else -> null
    }

    fun alignDimension(value: Int, alignment: Int): Int {
        if (alignment <= 1) return value
        return ((value + alignment / 2) / alignment) * alignment
    }
}

data class SurfaceEncodingGeometry(
    val surfaceWidth: Int,
    val surfaceHeight: Int,
    val orientationHintCw: Int
)

class EncoderCapabilityChecker {

    private val codecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

    fun findBestEncoderInfo(mimeType: String): MediaCodecInfo? {
        val matching = codecList.codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
        }
        // Prefer hardware-accelerated encoders (API 29+)
        return matching.firstOrNull { it.isHardwareAccelerated } ?: matching.firstOrNull()
    }

    fun inspectCapabilities(preferredCodec: VideoCodec = VideoCodec.HEVC): EncoderCapabilityResolver.CapabilitySnapshot {
        val hevcInfo = findBestEncoderInfo(VideoCodec.HEVC.mimeType)
        val avcInfo = findBestEncoderInfo(VideoCodec.AVC.mimeType)
        val activeInfo = if (preferredCodec == VideoCodec.HEVC && hevcInfo != null) hevcInfo else avcInfo
        val activeMime = if (preferredCodec == VideoCodec.HEVC && hevcInfo != null) {
            VideoCodec.HEVC.mimeType
        } else {
            VideoCodec.AVC.mimeType
        }

        val caps = runCatching { activeInfo?.getCapabilitiesForType(activeMime) }.getOrNull()
        val videoCaps = caps?.videoCapabilities
        val maxInstances = caps?.maxSupportedInstances ?: 2

        val supports4K60 = videoCaps?.areSizeAndRateSupported(3840, 2160, 60.0) == true
        val supports4K30 = videoCaps?.areSizeAndRateSupported(3840, 2160, 30.0) == true
        val supports1080p60 = videoCaps?.areSizeAndRateSupported(1920, 1080, 60.0) == true
        val supports1080p30 = videoCaps?.areSizeAndRateSupported(1920, 1080, 30.0) == true

        // Estimate safe concurrent dual load using achieved frame rates / performance points
        val max4kFps = runCatching {
            videoCaps?.getSupportedFrameRatesFor(3840, 2160)?.upper ?: 0.0
        }.getOrDefault(0.0)
        val max1080Fps = runCatching {
            videoCaps?.getSupportedFrameRatesFor(1920, 1080)?.upper ?: 0.0
        }.getOrDefault(0.0)

        val canRunTwo = maxInstances >= 2
        val supportsDual4K60 = canRunTwo && supports4K60 && max4kFps >= 115.0
        val supportsDual4K30 = canRunTwo && supports4K30 && (supports4K60 || max4kFps >= 58.0)
        val supportsDual1080p60 = canRunTwo && supports1080p60 && max1080Fps >= 110.0
        val supportsDual1080p30 = canRunTwo && supports1080p30

        return EncoderCapabilityResolver.CapabilitySnapshot(
            supportsHevc = hevcInfo != null,
            maxConcurrentInstances = maxInstances,
            supports4K60Single = supports4K60,
            supports4K30Single = supports4K30,
            supportsDual4K60 = supportsDual4K60,
            supportsDual4K30 = supportsDual4K30,
            supportsDual1080p60 = supportsDual1080p60,
            supportsDual1080p30 = supportsDual1080p30
        )
    }

    /**
     * Resolves whether the hardware encoder accepts direct upright portrait dimensions (e.g. 2160x3840)
     * or requires a landscape surface (3840x2160) combined with MediaMuxer orientationHint = 90.
     */
    fun resolveSurfaceGeometry(
        codec: VideoCodec,
        desiredWidth: Int,
        desiredHeight: Int,
        fps: Int
    ): SurfaceEncodingGeometry {
        val info = findBestEncoderInfo(codec.mimeType)
        val videoCaps = runCatching {
            info?.getCapabilitiesForType(codec.mimeType)?.videoCapabilities
        }.getOrNull()

        val wAlign = videoCaps?.widthAlignment ?: 16
        val hAlign = videoCaps?.heightAlignment ?: 16
        val alignedW = EncoderCapabilityResolver.alignDimension(desiredWidth, wAlign)
        val alignedH = EncoderCapabilityResolver.alignDimension(desiredHeight, hAlign)

        if (desiredWidth >= desiredHeight) {
            return SurfaceEncodingGeometry(alignedW, alignedH, orientationHintCw = 0)
        }

        // Portrait target: prefer direct upright portrait surface if hardware explicitly supports it
        val directPortraitSupported = videoCaps?.areSizeAndRateSupported(
            alignedW,
            alignedH,
            fps.toDouble()
        ) == true

        return if (directPortraitSupported) {
            SurfaceEncodingGeometry(alignedW, alignedH, orientationHintCw = 0)
        } else {
            // Fallback: encode landscape pixels pre-rotated 90° CCW with orientationHint = 90° CW
            val swapW = EncoderCapabilityResolver.alignDimension(desiredHeight, wAlign)
            val swapH = EncoderCapabilityResolver.alignDimension(desiredWidth, hAlign)
            SurfaceEncodingGeometry(swapW, swapH, orientationHintCw = 90)
        }
    }

    fun buildEncoderDiagnosticsSummary(): String {
        val hevc = findBestEncoderInfo(VideoCodec.HEVC.mimeType)
        val avc = findBestEncoderInfo(VideoCodec.AVC.mimeType)
        val caps = inspectCapabilities(if (hevc != null) VideoCodec.HEVC else VideoCodec.AVC)
        val hevcLabel = if (hevc != null) "Supported (${hevc.name})" else "Not Available"
        val avcLabel = avc?.name ?: "Default"
        val portrait4kDirect = resolveSurfaceGeometry(
            codec = if (hevc != null) VideoCodec.HEVC else VideoCodec.AVC,
            desiredWidth = 2160,
            desiredHeight = 3840,
            fps = 30
        ).orientationHintCw == 0

        return buildString {
            append("H.265 (HEVC): $hevcLabel\n")
            append("H.264 (AVC): $avcLabel\n")
            append("Max concurrent encoders: ${caps.maxConcurrentInstances}\n")
            append("Max safe dual profile: ${caps.maxDualProfileLabel()}\n")
            append("4K portrait mode: ${if (portrait4kDirect) "Direct 2160x3840" else "Landscape with rotation hint"}\n")
            append("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
        }
    }
}
