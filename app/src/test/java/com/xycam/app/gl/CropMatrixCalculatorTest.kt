package com.xycam.app.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class CropMatrixCalculatorTest {

    @Test
    fun uprightRotationCw_matchesAndroidCamera2Convention() {
        // Back camera (sensorOrientation = 90)
        assertEquals(90, CropMatrixCalculator.computeUprightRotationCw(90, 0, isFrontFacing = false))
        assertEquals(180, CropMatrixCalculator.computeUprightRotationCw(90, 90, isFrontFacing = false))
        assertEquals(270, CropMatrixCalculator.computeUprightRotationCw(90, 180, isFrontFacing = false))
        assertEquals(0, CropMatrixCalculator.computeUprightRotationCw(90, 270, isFrontFacing = false))

        // Front camera (sensorOrientation = 270)
        assertEquals(270, CropMatrixCalculator.computeUprightRotationCw(270, 0, isFrontFacing = true))
        assertEquals(180, CropMatrixCalculator.computeUprightRotationCw(270, 90, isFrontFacing = true))
        assertEquals(90, CropMatrixCalculator.computeUprightRotationCw(270, 180, isFrontFacing = true))
        assertEquals(0, CropMatrixCalculator.computeUprightRotationCw(270, 270, isFrontFacing = true))
    }

    @Test
    fun uvMatrix_samplesExactAspectAndStaysInBounds_acrossOrientations() {
        val bufW = 4000
        val bufH = 3000
        val orientations = listOf(0, 90, 180, 270)
        val targets = listOf(
            CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            CropMatrixCalculator.ASPECT_PORTRAIT_9_16
        )

        for (sensorOri in listOf(90, 270)) {
            val isFront = sensorOri == 270
            for (deviceOri in orientations) {
                for (mirror in listOf(false, true)) {
                    for (targetAspect in targets) {
                        val m = CropMatrixCalculator.computeUvMatrix(
                            bufferWidth = bufW,
                            bufferHeight = bufH,
                            targetAspect = targetAspect,
                            sensorOrientation = sensorOri,
                            deviceOrientationDegrees = deviceOri,
                            isFrontFacing = isFront,
                            mirrorHorizontal = mirror
                        )

                        // Center maps to center
                        val (cu, cv) = CropMatrixCalculator.transformUv(m, 0.5f, 0.5f)
                        assertEquals(0.5f, cu, 1e-4f)
                        assertEquals(0.5f, cv, 1e-4f)

                        // All 4 corners stay within [0, 1]
                        val corners = listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)
                            .map { (u, v) -> CropMatrixCalculator.transformUv(m, u, v) }
                        for ((u, v) in corners) {
                            assertTrue("u=$u out of bounds", u >= -1e-4f && u <= 1f + 1e-4f)
                            assertTrue("v=$v out of bounds", v >= -1e-4f && v <= 1f + 1e-4f)
                        }

                        // Physical sampled width / height ratio in sensor pixel coordinates must match targetAspect
                        val p00 = corners[0]
                        val p10 = corners[1]
                        val p01 = corners[3]
                        val sampledW = hypot((p10.first - p00.first) * bufW, (p10.second - p00.second) * bufH)
                        val sampledH = hypot((p01.first - p00.first) * bufW, (p01.second - p00.second) * bufH)
                        assertEquals(targetAspect, sampledW / sampledH, 1e-3f)
                    }
                }
            }
        }
    }

    @Test
    fun uvMatrix_frontMirrorFlipsHorizontalOutputAxis() {
        val unmirrored = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
            sensorOrientation = 270,
            deviceOrientationDegrees = 0,
            isFrontFacing = true,
            mirrorHorizontal = false
        )
        val mirrored = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
            sensorOrientation = 270,
            deviceOrientationDegrees = 0,
            isFrontFacing = true,
            mirrorHorizontal = true
        )

        val leftUnmirrored = CropMatrixCalculator.transformUv(unmirrored, 0f, 0.5f)
        val rightMirrored = CropMatrixCalculator.transformUv(mirrored, 1f, 0.5f)
        assertEquals(leftUnmirrored.first, rightMirrored.first, 1e-4f)
        assertEquals(leftUnmirrored.second, rightMirrored.second, 1e-4f)
    }

    @Test
    fun uvMatrix_portraitOrientationHint90_swapsSampledAxesProperly() {
        // Encoding Portrait Y on a landscape surface (3840x2160) with orientationHint = 90° CW
        val m = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false,
            mirrorHorizontal = false,
            encoderOrientationHintCw = 90
        )
        val p00 = CropMatrixCalculator.transformUv(m, 0f, 0f)
        val p10 = CropMatrixCalculator.transformUv(m, 1f, 0f)
        val p01 = CropMatrixCalculator.transformUv(m, 0f, 1f)
        val sampledSurfaceW = hypot((p10.first - p00.first) * 4000f, (p10.second - p00.second) * 3000f)
        val sampledSurfaceH = hypot((p01.first - p00.first) * 4000f, (p01.second - p00.second) * 3000f)
        // Because landscape surface holds rotated portrait content, surface width covers portrait's height
        assertEquals(CropMatrixCalculator.ASPECT_LANDSCAPE_16_9, sampledSurfaceW / sampledSurfaceH, 1e-3f)
    }

    @Test
    fun overlayFrames_adaptToGravityOrientation() {
        val viewfinderAspect = 3f / 4f

        val portraitHeld = CropMatrixCalculator.computeOverlayFrames(viewfinderAspect, 0)
        // X is horizontal band (full width, cropped height)
        assertEquals(1f, portraitHeld.landscapeX.width, 1e-4f)
        assertEquals(0.75f / (16f / 9f), portraitHeld.landscapeX.height, 1e-4f)
        // Y is vertical band (cropped width, full height)
        assertEquals((9f / 16f) / 0.75f, portraitHeld.portraitY.width, 1e-4f)
        assertEquals(1f, portraitHeld.portraitY.height, 1e-4f)

        val landscapeHeld = CropMatrixCalculator.computeOverlayFrames(viewfinderAspect, 270)
        // Gravity-aware: when phone is rotated 90°, world-horizontal X aligns with tall screen axis
        assertEquals((9f / 16f) / 0.75f, landscapeHeld.landscapeX.width, 1e-4f)
        assertEquals(1f, landscapeHeld.landscapeX.height, 1e-4f)
        assertEquals(1f, landscapeHeld.portraitY.width, 1e-4f)
        assertEquals(0.75f / (16f / 9f), landscapeHeld.portraitY.height, 1e-4f)
    }

    @Test
    fun detectStMatrixRotationCw_identifiesStandardAndHalRotatedMatrices() {
        // Standard unrotated Android SurfaceTexture: (u, v) -> (u, 1 - v)
        val st0 = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f
        )
        assertEquals(0, CropMatrixCalculator.detectStMatrixRotationCw(st0))

        // HAL-baked ROT_90 (e.g. Poco X7 Pro): +u -> (0, -1), +v -> (-1, 0)
        val st90 = floatArrayOf(
            0f, -1f, 0f, 0f,
            -1f, 0f, 0f, 0f,
            0f, 0f, 1f, 0f,
            1f, 1f, 0f, 1f
        )
        assertEquals(90, CropMatrixCalculator.detectStMatrixRotationCw(st90))

        // When stMatrix already baked 90° CW and preview wants 90° CW at 3:4, uvMatrix should be identity (no double rotation!)
        val uvForPreview = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = 3f / 4f,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false,
            mirrorHorizontal = false,
            alreadyAppliedStRotationCw = 90
        )
        val (u1, v1) = CropMatrixCalculator.transformUv(uvForPreview, 1f, 0f)
        assertEquals(1f, u1, 1e-4f)
        assertEquals(0f, v1, 1e-4f)
    }

    @Test
    fun movableLandscapeOffset_staysInBoundsAndShiftsVerticalCrop() {
        val topUv = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false,
            mirrorHorizontal = false,
            alreadyAppliedStRotationCw = 90,
            cropOffsetYNormalized = -1f
        )
        val bottomUv = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = 4000,
            bufferHeight = 3000,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            sensorOrientation = 90,
            deviceOrientationDegrees = 0,
            isFrontFacing = false,
            mirrorHorizontal = false,
            alreadyAppliedStRotationCw = 90,
            cropOffsetYNormalized = 1f
        )

        // Top crop touches v=1.0 at top edge; bottom crop touches v=0.0 at bottom edge
        assertEquals(1f, CropMatrixCalculator.transformUv(topUv, 0.5f, 1f).second, 1e-4f)
        assertEquals(0f, CropMatrixCalculator.transformUv(bottomUv, 0.5f, 0f).second, 1e-4f)

        val splitPTop = CropMatrixCalculator.computeSplitPreviewBoxes(1080, 1440, portraitOnTop = true, gapPx = 24)
        assertTrue(splitPTop.portraitBox.bottom <= splitPTop.landscapeBox.top)
        assertEquals(9f / 16f, splitPTop.portraitBox.width.toFloat() / splitPTop.portraitBox.height.toFloat(), 0.02f)
        assertEquals(16f / 9f, splitPTop.landscapeBox.width.toFloat() / splitPTop.landscapeBox.height.toFloat(), 0.02f)

        val splitLTop = CropMatrixCalculator.computeSplitPreviewBoxes(1080, 1440, portraitOnTop = false, gapPx = 24)
        assertTrue(splitLTop.landscapeBox.bottom <= splitLTop.portraitBox.top)
    }
}
