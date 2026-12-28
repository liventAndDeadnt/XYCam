package com.xycam.app.media

import com.xycam.app.settings.BitrateQuality
import com.xycam.app.settings.OutputMode
import com.xycam.app.settings.VideoCodec
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoQualityEvaluatorTest {

    private val backCameraCaps = VideoQualityEvaluator.CameraStreamCapabilities(
        isFrontFacing = false,
        sensorOrientation = 90,
        supportedStreamSizes = mapOf(
            (VideoResolution.HD_720P to VideoFps.FPS_30) to (1440 to 1080),
            (VideoResolution.HD_720P to VideoFps.FPS_60) to (1440 to 1080),
            (VideoResolution.FHD_1080P to VideoFps.FPS_30) to (2560 to 1920),
            (VideoResolution.FHD_1080P to VideoFps.FPS_60) to (1920 to 1440),
            (VideoResolution.UHD_4K to VideoFps.FPS_30) to (4000 to 3000)
        )
    )

    private val frontCameraCaps = VideoQualityEvaluator.CameraStreamCapabilities(
        isFrontFacing = true,
        sensorOrientation = 270,
        supportedStreamSizes = mapOf(
            (VideoResolution.HD_720P to VideoFps.FPS_30) to (1440 to 1080),
            (VideoResolution.FHD_1080P to VideoFps.FPS_30) to (1920 to 1440)
        )
    )

    private val encoderCaps = EncoderCapabilityResolver.CapabilitySnapshot(
        supportsHevc = true,
        maxConcurrentInstances = 4,
        supports4K60Single = true,
        supports4K30Single = true,
        supportsDual4K60 = false,
        supportsDual4K30 = true,
        supportsDual1080p60 = true,
        supportsDual1080p30 = true
    )

    @Test
    fun evaluateSheet_disables4K60WithClearReasonAndKeepsOrderLowToHigh() {
        val sheet = VideoQualityEvaluator.evaluateSheet(
            selectedRes = VideoResolution.UHD_4K,
            selectedFps = VideoFps.FPS_30,
            outputMode = OutputMode.DUAL,
            codec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            recordAudio = true,
            deviceOrientationDegrees = 0,
            cameraCaps = backCameraCaps,
            encoderCaps = encoderCaps
        )

        assertEquals(
            listOf(VideoResolution.HD_720P, VideoResolution.FHD_1080P, VideoResolution.UHD_4K),
            sheet.resolutionOptions.map { it.resolution }
        )
        assertEquals(
            listOf("Small files", "Balanced", "Sharpest"),
            sheet.resolutionOptions.map { it.subtitle }
        )
        assertEquals(
            listOf(VideoFps.FPS_30, VideoFps.FPS_60),
            sheet.fpsOptions.map { it.fps }
        )

        assertTrue(sheet.fpsOptions[0].enabled)
        assertFalse(sheet.fpsOptions[1].enabled)
        assertEquals("60 fps isn't available in 4K", sheet.fpsOptions[1].disabledReason)
        assertTrue(sheet.estimatedSizeText.contains("for 2 files"))
    }

    @Test
    fun resolveValidSelection_autoDowngradesFpsWhenSwitchingTo4KOrFrontCamera() {
        val to4k = VideoQualityEvaluator.resolveValidSelection(
            requestedRes = VideoResolution.UHD_4K,
            requestedFps = VideoFps.FPS_60,
            outputMode = OutputMode.LANDSCAPE,
            cameraCaps = backCameraCaps,
            encoderCaps = encoderCaps
        )
        assertEquals(VideoResolution.UHD_4K, to4k.resolution)
        assertEquals(VideoFps.FPS_30, to4k.fps)
        assertNotNull(to4k.noticeMessage)

        val toFront = VideoQualityEvaluator.resolveValidSelection(
            requestedRes = VideoResolution.UHD_4K,
            requestedFps = VideoFps.FPS_60,
            outputMode = OutputMode.DUAL,
            cameraCaps = frontCameraCaps,
            encoderCaps = encoderCaps
        )
        assertEquals(VideoResolution.FHD_1080P, toFront.resolution)
        assertEquals(VideoFps.FPS_30, toFront.fps)
        assertNotNull(toFront.noticeMessage)
    }

    @Test
    fun estimateMegabytesPerMinute_doublesInBothMode() {
        val singleMb = VideoQualityEvaluator.estimateMegabytesPerMinute(
            resolution = VideoResolution.FHD_1080P,
            fps = VideoFps.FPS_30,
            codec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            recordAudio = true,
            outputMode = OutputMode.LANDSCAPE
        )
        val dualMb = VideoQualityEvaluator.estimateMegabytesPerMinute(
            resolution = VideoResolution.FHD_1080P,
            fps = VideoFps.FPS_30,
            codec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            recordAudio = true,
            outputMode = OutputMode.DUAL
        )
        assertTrue(kotlin.math.abs(dualMb - singleMb * 2) <= 1)
    }

    @Test
    fun outputDimensions_reportsActualCropWhenSmallerThan4KLabel() {
        // 4000x3000 held portrait -> upright 3000x4000 -> Landscape 16:9 crop is 3000x1688 (< 3840x2160)
        val report = VideoQualityEvaluator.computeOutputDimensions(
            resolution = VideoResolution.UHD_4K,
            outputMode = OutputMode.DUAL,
            streamSize = 4000 to 3000,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false
        )
        assertTrue(report.hasSmallerCropThanLabel)
        assertNotNull(report.summaryLine)
        assertTrue(report.summaryLine!!.contains("3000x1688"))

        // 720p from 1440x1080 upright 1080x1440 -> Landscape crop is 1080x608 (< 1280x720)
        val report720FromBig = VideoQualityEvaluator.computeOutputDimensions(
            resolution = VideoResolution.HD_720P,
            outputMode = OutputMode.DUAL,
            streamSize = 2560 to 1920,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false
        )
        assertFalse(report720FromBig.hasSmallerCropThanLabel)
        assertNull(report720FromBig.summaryLine)
    }

    @Test
    fun redmiNote12Profile_enables720pAnd1080pAt30FpsAndReportsActualSensorCrop() {
        // Real Redmi Note 12 (Snapdragon 685) capabilities: 1600x1200 @ 30fps max 4:3, no 4K@30, no 60fps
        val rn12Caps = VideoQualityEvaluator.CameraStreamCapabilities(
            isFrontFacing = false,
            sensorOrientation = 90,
            supportedStreamSizes = mapOf(
                (VideoResolution.HD_720P to VideoFps.FPS_30) to (1600 to 1200),
                (VideoResolution.FHD_1080P to VideoFps.FPS_30) to (1600 to 1200)
            )
        )
        val sheet = VideoQualityEvaluator.evaluateSheet(
            selectedRes = VideoResolution.FHD_1080P,
            selectedFps = VideoFps.FPS_30,
            outputMode = OutputMode.DUAL,
            codec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            recordAudio = true,
            deviceOrientationDegrees = 0,
            cameraCaps = rn12Caps,
            encoderCaps = encoderCaps
        )

        assertTrue(sheet.resolutionOptions[0].enabled)  // 720p
        assertTrue(sheet.resolutionOptions[1].enabled)  // 1080p
        assertFalse(sheet.resolutionOptions[2].enabled) // 4K
        assertTrue(sheet.fpsOptions[0].enabled)         // 30 fps
        assertFalse(sheet.fpsOptions[1].enabled)        // 60 fps
        assertTrue(sheet.dimensionReport.hasSmallerCropThanLabel)
        assertNotNull(sheet.dimensionReport.summaryLine)
    }
}
