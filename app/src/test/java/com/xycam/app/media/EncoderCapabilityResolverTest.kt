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

class EncoderCapabilityResolverTest {

    private val midRangeCaps = EncoderCapabilityResolver.CapabilitySnapshot(
        supportsHevc = true,
        maxConcurrentInstances = 4,
        supports4K60Single = true,
        supports4K30Single = true,
        supportsDual4K60 = false,
        supportsDual4K30 = false,
        supportsDual1080p60 = true,
        supportsDual1080p30 = true
    )

    @Test
    fun singleMode_remainsUnlockedUpTo4K60() {
        val resX = EncoderCapabilityResolver.resolveProfile(
            outputMode = OutputMode.LANDSCAPE,
            requestedResolution = VideoResolution.UHD_4K,
            requestedFps = VideoFps.FPS_60,
            requestedCodec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            caps = midRangeCaps
        )
        assertEquals(VideoResolution.UHD_4K, resX.resolution)
        assertEquals(VideoFps.FPS_60, resX.fps)
        assertEquals(VideoCodec.HEVC, resX.codec)
        assertFalse(resX.wasCapped)
        assertNull(resX.fallbackReason)
    }

    @Test
    fun dualMode_gracefullyCapsToHighestSafeConcurrentProfile() {
        val resDual = EncoderCapabilityResolver.resolveProfile(
            outputMode = OutputMode.DUAL,
            requestedResolution = VideoResolution.UHD_4K,
            requestedFps = VideoFps.FPS_60,
            requestedCodec = VideoCodec.HEVC,
            quality = BitrateQuality.HIGH,
            caps = midRangeCaps
        )
        assertEquals(VideoResolution.FHD_1080P, resDual.resolution)
        assertEquals(VideoFps.FPS_60, resDual.fps)
        assertTrue(resDual.wasCapped)
        assertNotNull(resDual.fallbackReason)
    }

    @Test
    fun hevcUnsupported_fallsBackToAvc() {
        val noHevc = midRangeCaps.copy(supportsHevc = false)
        val res = EncoderCapabilityResolver.resolveProfile(
            outputMode = OutputMode.PORTRAIT,
            requestedResolution = VideoResolution.FHD_1080P,
            requestedFps = VideoFps.FPS_30,
            requestedCodec = VideoCodec.HEVC,
            quality = BitrateQuality.STANDARD,
            caps = noHevc
        )
        assertEquals(VideoCodec.AVC, res.codec)
    }

    @Test
    fun bitrateScaling_hevcSmallerThanAvcAndIncreasesWithQualityAndFps() {
        val avc30 = EncoderCapabilityResolver.resolveBitrateBps(
            VideoResolution.UHD_4K, VideoFps.FPS_30, VideoCodec.AVC, BitrateQuality.HIGH
        )
        val hevc30 = EncoderCapabilityResolver.resolveBitrateBps(
            VideoResolution.UHD_4K, VideoFps.FPS_30, VideoCodec.HEVC, BitrateQuality.HIGH
        )
        val hevc60 = EncoderCapabilityResolver.resolveBitrateBps(
            VideoResolution.UHD_4K, VideoFps.FPS_60, VideoCodec.HEVC, BitrateQuality.HIGH
        )
        val hevcMax = EncoderCapabilityResolver.resolveBitrateBps(
            VideoResolution.UHD_4K, VideoFps.FPS_30, VideoCodec.HEVC, BitrateQuality.MAX
        )

        assertTrue("HEVC should use lower bitrate than AVC", hevc30 < avc30)
        assertTrue("60fps should use higher bitrate than 30fps", hevc60 > hevc30)
        assertTrue("MAX quality should use higher bitrate than HIGH", hevcMax > hevc30)
    }

    @Test
    fun nextFallbackChain_stepsDownPredictably() {
        assertEquals(
            VideoResolution.UHD_4K to VideoFps.FPS_30,
            EncoderCapabilityResolver.nextFallbackForDual(VideoResolution.UHD_4K, VideoFps.FPS_60)
        )
        assertEquals(
            VideoResolution.FHD_1080P to VideoFps.FPS_60,
            EncoderCapabilityResolver.nextFallbackForDual(VideoResolution.UHD_4K, VideoFps.FPS_30)
        )
        assertEquals(
            VideoResolution.FHD_1080P to VideoFps.FPS_30,
            EncoderCapabilityResolver.nextFallbackForDual(VideoResolution.FHD_1080P, VideoFps.FPS_60)
        )
        assertEquals(
            VideoResolution.HD_720P to VideoFps.FPS_30,
            EncoderCapabilityResolver.nextFallbackForDual(VideoResolution.FHD_1080P, VideoFps.FPS_30)
        )
        assertNull(
            EncoderCapabilityResolver.nextFallbackForDual(VideoResolution.HD_720P, VideoFps.FPS_30)
        )
    }
}
