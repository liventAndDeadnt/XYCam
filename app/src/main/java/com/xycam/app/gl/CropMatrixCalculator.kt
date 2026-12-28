package com.xycam.app.gl

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure Kotlin (JVM-testable) 4x4 column-major UV matrix and framing geometry calculator
 * for transforming a single 4:3 Open-Gate camera sensor stream into:
 * - Full 4:3 preview (in portrait-locked UI)
 * - Gravity-aware upright Landscape (16:9)
 * - Gravity-aware upright Portrait (9:16)
 *
 * Accounts for Camera2 HALs that already bake sensor rotation into SurfaceTexture.getTransformMatrix()
 * (preventing double-90° rotation and aspect distortion on devices like Poco X7 Pro).
 */
object CropMatrixCalculator {

    const val ASPECT_LANDSCAPE_16_9 = 16f / 9f
    const val ASPECT_PORTRAIT_9_16 = 9f / 16f

    data class NormalizedRect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    data class OverlayFrames(
        val landscapeX: NormalizedRect,
        val portraitY: NormalizedRect
    )

    /**
     * Computes the clockwise rotation (0, 90, 180, 270) required to turn raw sensor output
     * into an upright image relative to gravity.
     */
    fun computeUprightRotationCw(
        sensorOrientation: Int,
        deviceOrientationDegrees: Int,
        isFrontFacing: Boolean
    ): Int {
        val s = normalizeDegrees(sensorOrientation)
        val d = normalizeDegrees(deviceOrientationDegrees)
        return if (isFrontFacing) {
            normalizeDegrees(s - d)
        } else {
            normalizeDegrees(s + d)
        }
    }

    /**
     * Detects the clockwise image rotation (0, 90, 180, 270) already baked into Android's
     * SurfaceTexture.getTransformMatrix(stMatrix) by the Camera2 HAL.
     *
     * Standard unrotated Android SurfaceTexture matrix maps OpenGL bottom-left UV to
     * Android top-left buffer via (u, v) -> (u, 1 - v):
     *   st[0] = +1, st[1] =  0, st[4] =  0, st[5] = -1  =>  0° CW
     * When HAL bakes ROT_90 (90° CW image rotation):
     *   +u maps to (0, -1), +v maps to (-1, 0)          => 90° CW
     * When HAL bakes ROT_180:
     *   +u maps to (-1, 0), +v maps to (0, +1)          => 180° CW
     * When HAL bakes ROT_270:
     *   +u maps to (0, +1), +v maps to (+1, 0)          => 270° CW
     */
    fun detectStMatrixRotationCw(stMatrix: FloatArray): Int {
        if (stMatrix.size < 16) return 0
        val m0 = stMatrix[0]
        val m1 = stMatrix[1]
        val m4 = stMatrix[4]
        val m5 = stMatrix[5]

        return if (abs(m0) >= abs(m1)) {
            if (m0 >= 0f && m5 <= 0f) 0 else if (m0 < 0f && m5 > 0f) 180 else 0
        } else {
            if (m1 < 0f && m4 < 0f) 90 else if (m1 > 0f && m4 > 0f) 270 else 90
        }
    }

    /**
     * Computes a 4x4 column-major OpenGL texture UV transformation matrix that maps
     * output quad UV coordinates in [0, 1]^2 (bottom-left origin) into SurfaceTexture input UV
     * coordinates (before multiplying by stMatrix).
     *
     * @param alreadyAppliedStRotationCw Rotation already applied by SurfaceTexture.getTransformMatrix
     *   (0 on legacy HALs, typically 90 or 270 on modern HALs).
     */
    fun computeUvMatrix(
        bufferWidth: Int,
        bufferHeight: Int,
        targetAspect: Float,
        sensorOrientation: Int,
        deviceOrientationDegrees: Int,
        isFrontFacing: Boolean,
        mirrorHorizontal: Boolean,
        encoderOrientationHintCw: Int = 0,
        alreadyAppliedStRotationCw: Int = 0,
        cropOffsetYNormalized: Float = 0f
    ): FloatArray {
        require(bufferWidth > 0 && bufferHeight > 0) { "Buffer dimensions must be positive" }
        require(targetAspect > 0f) { "Target aspect ratio must be positive" }

        val desiredUprightRotationCw = computeUprightRotationCw(
            sensorOrientation = sensorOrientation,
            deviceOrientationDegrees = deviceOrientationDegrees,
            isFrontFacing = isFrontFacing
        )

        val remainingRotationCw = normalizeDegrees(desiredUprightRotationCw - alreadyAppliedStRotationCw)

        // Upright sensor dimensions after full desiredUprightRotationCw
        val isUprightSwapped = desiredUprightRotationCw == 90 || desiredUprightRotationCw == 270
        val uprightWidth = if (isUprightSwapped) bufferHeight.toFloat() else bufferWidth.toFloat()
        val uprightHeight = if (isUprightSwapped) bufferWidth.toFloat() else bufferHeight.toFloat()
        val uprightAspect = uprightWidth / uprightHeight

        // Center-crop scales in upright normalized space [-0.5, 0.5]^2
        val scaleX: Float
        val scaleY: Float
        if (targetAspect > uprightAspect) {
            scaleX = 1f
            scaleY = uprightAspect / targetAspect
        } else {
            scaleX = targetAspect / uprightAspect
            scaleY = 1f
        }

        // Movable vertical crop offset (-1f = top of sensor, 0f = center, +1f = bottom)
        // In OpenGL UV, +v is top, so moving crop toward top shifts UV by +maxShiftY.
        val maxShiftY = (1f - scaleY) * 0.5f
        val shiftUvY = -cropOffsetYNormalized.coerceIn(-1f, 1f) * maxShiftY

        var m = identity()
        m = multiply(translate(0.5f, 0.5f), m)
        if (remainingRotationCw != 0) {
            m = multiply(m, rotateCcwDegrees(remainingRotationCw.toFloat()))
        }
        if (shiftUvY != 0f) {
            m = multiply(m, translate(0f, shiftUvY))
        }
        m = multiply(m, scale(scaleX, scaleY))
        if (mirrorHorizontal) {
            m = multiply(m, scale(-1f, 1f))
        }
        val hint = normalizeDegrees(encoderOrientationHintCw)
        if (hint != 0) {
            m = multiply(m, rotateCcwDegrees((-hint).toFloat()))
        }
        m = multiply(m, translate(-0.5f, -0.5f))
        return m
    }

    /**
     * Combines SurfaceTexture's transform matrix with our UV crop/rotation matrix:
     * finalMatrix = stMatrix * uvCropMatrix
     */
    fun combineWithSurfaceTextureMatrix(stMatrix: FloatArray, uvCropMatrix: FloatArray): FloatArray =
        multiply(stMatrix, uvCropMatrix)

    /**
     * Computes normalized [0..1] viewfinder overlay rects for Landscape (16:9) and Portrait (9:16)
     * inside a portrait-locked viewfinder displaying the upright (deviceRotation=0) Open-Gate stream.
     */
    fun computeOverlayFrames(
        viewfinderAspect: Float,
        deviceOrientationDegrees: Int,
        landscapeOffsetYNormalized: Float = 0f
    ): OverlayFrames {
        require(viewfinderAspect > 0f) { "Viewfinder aspect must be positive" }
        val d = normalizeDegrees(deviceOrientationDegrees)
        val isPhoneHorizontal = d == 90 || d == 270

        val screenAspectForX = if (isPhoneHorizontal) ASPECT_PORTRAIT_9_16 else ASPECT_LANDSCAPE_16_9
        val screenAspectForY = if (isPhoneHorizontal) ASPECT_LANDSCAPE_16_9 else ASPECT_PORTRAIT_9_16

        val baseX = centeredNormalizedRect(viewfinderAspect, screenAspectForX)
        val shiftedX = if (!isPhoneHorizontal && baseX.height < 1f) {
            val maxShift = (1f - baseX.height) * 0.5f
            val top = (maxShift + landscapeOffsetYNormalized.coerceIn(-1f, 1f) * maxShift)
                .coerceIn(0f, 1f - baseX.height)
            NormalizedRect(baseX.left, top, baseX.right, top + baseX.height)
        } else {
            baseX
        }

        return OverlayFrames(
            landscapeX = shiftedX,
            portraitY = centeredNormalizedRect(viewfinderAspect, screenAspectForY)
        )
    }

    data class PixelBox(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
    }

    data class SplitPreviewBoxes(
        val portraitBox: PixelBox,
        val landscapeBox: PixelBox
    )

    /**
     * Computes non-overlapping 9:16 Portrait and 16:9 Landscape preview boxes inside a single
     * SurfaceView (in Android top-left pixel coordinates) for Portrait-top or Landscape-top layouts.
     */
    fun computeSplitPreviewBoxes(
        surfaceWidth: Int,
        surfaceHeight: Int,
        portraitOnTop: Boolean,
        gapPx: Int,
        horizontalMarginPx: Int = 0
    ): SplitPreviewBoxes {
        val usableW = (surfaceWidth - horizontalMarginPx * 2).coerceAtLeast(1)
        val maxLandH = (surfaceHeight * 0.42f).toInt().coerceAtLeast(1)
        val idealLandH = (usableW * 9f / 16f).toInt()
        val landH = idealLandH.coerceAtMost(maxLandH)
        val landW = (landH * 16f / 9f).toInt().coerceAtMost(usableW)

        val availPortH = (surfaceHeight - landH - gapPx).coerceAtLeast(1)
        val portW = (availPortH * 9f / 16f).toInt().coerceAtMost(usableW)
        val portH = (portW * 16f / 9f).toInt().coerceAtMost(availPortH)

        val totalContentH = landH + gapPx + portH
        val startY = ((surfaceHeight - totalContentH) / 2).coerceAtLeast(0)
        val landLeft = (surfaceWidth - landW) / 2
        val portLeft = (surfaceWidth - portW) / 2

        return if (portraitOnTop) {
            val portTop = startY
            val landTop = portTop + portH + gapPx
            SplitPreviewBoxes(
                portraitBox = PixelBox(portLeft, portTop, portLeft + portW, portTop + portH),
                landscapeBox = PixelBox(landLeft, landTop, landLeft + landW, landTop + landH)
            )
        } else {
            val landTop = startY
            val portTop = landTop + landH + gapPx
            SplitPreviewBoxes(
                portraitBox = PixelBox(portLeft, portTop, portLeft + portW, portTop + portH),
                landscapeBox = PixelBox(landLeft, landTop, landLeft + landW, landTop + landH)
            )
        }
    }

    fun centeredNormalizedRect(containerAspect: Float, targetAspect: Float): NormalizedRect {
        val widthNorm: Float
        val heightNorm: Float
        if (targetAspect > containerAspect) {
            widthNorm = 1f
            heightNorm = (containerAspect / targetAspect).coerceIn(0f, 1f)
        } else {
            widthNorm = (targetAspect / containerAspect).coerceIn(0f, 1f)
            heightNorm = 1f
        }
        val left = (1f - widthNorm) * 0.5f
        val top = (1f - heightNorm) * 0.5f
        return NormalizedRect(
            left = left,
            top = top,
            right = left + widthNorm,
            bottom = top + heightNorm
        )
    }

    fun transformUv(matrix: FloatArray, u: Float, v: Float): Pair<Float, Float> {
        val outU = matrix[0] * u + matrix[4] * v + matrix[12]
        val outV = matrix[1] * u + matrix[5] * v + matrix[13]
        return outU to outV
    }

    fun normalizeDegrees(deg: Int): Int {
        val rem = deg % 360
        return if (rem < 0) rem + 360 else rem
    }

    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    private fun translate(tx: Float, ty: Float): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        tx, ty, 0f, 1f
    )

    private fun scale(sx: Float, sy: Float): FloatArray = floatArrayOf(
        sx, 0f, 0f, 0f,
        0f, sy, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    private fun rotateCcwDegrees(degrees: Float): FloatArray {
        val rad = degrees * (PI / 180.0)
        val c = cos(rad).toFloat()
        val s = sin(rad).toFloat()
        return floatArrayOf(
            c, s, 0f, 0f,
            -s, c, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f
        )
    }

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += a[k * 4 + row] * b[col * 4 + k]
                }
                out[col * 4 + row] = sum
            }
        }
        return out
    }
}
