package com.xycam.app.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.xycam.app.gl.CropMatrixCalculator
import com.xycam.app.settings.DualFolderMode
import com.xycam.app.settings.OutputMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Pure Kotlin (JVM-testable) pixel crop math for BitmapRegionDecoder in raw sensor coordinates.
 */
object PhotoCropMath {

    data class PixelRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
    }

    /**
     * Computes a pixel crop rectangle in upright (post-EXIF-rotation) coordinates,
     * supporting vertical panning via [offsetYNormalized] (-1f = top, 0f = center, +1f = bottom).
     */
    fun computeUprightCropRect(
        uprightWidth: Int,
        uprightHeight: Int,
        targetAspect: Float,
        offsetYNormalized: Float = 0f
    ): PixelRect {
        require(uprightWidth > 0 && uprightHeight > 0) { "Dimensions must be positive" }
        require(targetAspect > 0f) { "Aspect ratio must be positive" }

        val srcAspect = uprightWidth.toFloat() / uprightHeight.toFloat()
        val cropW: Int
        val cropH: Int
        if (targetAspect > srcAspect) {
            cropW = uprightWidth
            cropH = (uprightWidth / targetAspect).roundToInt().coerceIn(2, uprightHeight)
        } else {
            cropH = uprightHeight
            cropW = (uprightHeight * targetAspect).roundToInt().coerceIn(2, uprightWidth)
        }

        val evenW = (cropW and 1.inv()).coerceAtLeast(2).coerceAtMost(uprightWidth)
        val evenH = (cropH and 1.inv()).coerceAtLeast(2).coerceAtMost(uprightHeight)
        val left = ((uprightWidth - evenW) / 2).coerceAtLeast(0)
        val maxTop = (uprightHeight - evenH).coerceAtLeast(0)
        val top = (maxTop * 0.5f * (1f + offsetYNormalized.coerceIn(-1f, 1f)))
            .roundToInt()
            .coerceIn(0, maxTop)

        return PixelRect(
            left = left,
            top = top,
            right = (left + evenW).coerceAtMost(uprightWidth),
            bottom = (top + evenH).coerceAtMost(uprightHeight)
        )
    }

    /**
     * Maps a crop rectangle for [targetAspect] in upright space back into raw undecoded JPEG
     * pixel coordinates (before applying [exifRotationCw] clockwise rotation).
     */
    fun computeRawRegionRect(
        rawWidth: Int,
        rawHeight: Int,
        exifRotationCw: Int,
        targetAspect: Float,
        offsetYNormalized: Float = 0f
    ): PixelRect {
        val rot = CropMatrixCalculator.normalizeDegrees(exifRotationCw)
        val swapped = rot == 90 || rot == 270
        val uprightW = if (swapped) rawHeight else rawWidth
        val uprightH = if (swapped) rawWidth else rawHeight
        val u = computeUprightCropRect(uprightW, uprightH, targetAspect, offsetYNormalized)

        return when (rot) {
            0 -> u
            180 -> PixelRect(
                left = (rawWidth - u.right).coerceIn(0, rawWidth),
                top = (rawHeight - u.bottom).coerceIn(0, rawHeight),
                right = (rawWidth - u.left).coerceIn(0, rawWidth),
                bottom = (rawHeight - u.top).coerceIn(0, rawHeight)
            )
            90 -> PixelRect(
                left = u.top.coerceIn(0, rawWidth),
                top = (rawHeight - u.right).coerceIn(0, rawHeight),
                right = u.bottom.coerceIn(0, rawWidth),
                bottom = (rawHeight - u.left).coerceIn(0, rawHeight)
            )
            270 -> PixelRect(
                left = (rawWidth - u.bottom).coerceIn(0, rawWidth),
                top = u.left.coerceIn(0, rawHeight),
                right = (rawWidth - u.top).coerceIn(0, rawWidth),
                bottom = u.right.coerceIn(0, rawHeight)
            )
            else -> u
        }
    }
}

class DualPhotoProcessor(
    private val storageHelper: MediaStorageHelper
) {
    data class PhotoResult(
        val savedUris: List<Uri>,
        val thumbnailBitmap: Bitmap?
    )

    suspend fun processAndSave(
        jpegBytes: ByteArray,
        outputMode: OutputMode,
        folderMode: DualFolderMode,
        jpegQuality: Int,
        isFrontFacing: Boolean,
        mirrorFrontCamera: Boolean,
        landscapeOffsetYNormalized: Float = 0f
    ): PhotoResult = withContext(Dispatchers.Default) {
        val exifOrientation = runCatching {
            ExifInterface(ByteArrayInputStream(jpegBytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val exifRotationCw = when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSPOSE -> 90
            ExifInterface.ORIENTATION_ROTATE_180,
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> 180
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSVERSE -> 270
            else -> 0
        }

        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        require(rawW > 0 && rawH > 0) { "Invalid JPEG bounds: ${rawW}x${rawH}" }

        val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            BitmapRegionDecoder.newInstance(jpegBytes, 0, jpegBytes.size)
        } else {
            @Suppress("DEPRECATION")
            BitmapRegionDecoder.newInstance(jpegBytes, 0, jpegBytes.size, false)
        }

        val timestamp = MediaNaming.buildTimestamp()
        val mirror = isFrontFacing && mirrorFrontCamera
        val savedUris = mutableListOf<Uri>()
        var previewThumb: Bitmap? = null

        try {
            if (outputMode.includesLandscape) {
                val (uri, thumb) = cropEncodeAndSave(
                    decoder = decoder,
                    rawW = rawW,
                    rawH = rawH,
                    exifRotationCw = exifRotationCw,
                    targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
                    offsetYNormalized = landscapeOffsetYNormalized,
                    mirrorHorizontal = mirror,
                    jpegQuality = jpegQuality,
                    timestamp = timestamp,
                    tag = MediaNaming.OrientationTag.LANDSCAPE,
                    folderMode = folderMode,
                    createThumb = previewThumb == null
                )
                savedUris += uri
                if (previewThumb == null) previewThumb = thumb
            }

            if (outputMode.includesPortrait) {
                val (uri, thumb) = cropEncodeAndSave(
                    decoder = decoder,
                    rawW = rawW,
                    rawH = rawH,
                    exifRotationCw = exifRotationCw,
                    targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
                    offsetYNormalized = 0f,
                    mirrorHorizontal = mirror,
                    jpegQuality = jpegQuality,
                    timestamp = timestamp,
                    tag = MediaNaming.OrientationTag.PORTRAIT,
                    folderMode = folderMode,
                    createThumb = previewThumb == null
                )
                savedUris += uri
                if (previewThumb == null) previewThumb = thumb
            }
        } finally {
            decoder.recycle()
        }

        PhotoResult(savedUris = savedUris, thumbnailBitmap = previewThumb)
    }

    private fun cropEncodeAndSave(
        decoder: BitmapRegionDecoder,
        rawW: Int,
        rawH: Int,
        exifRotationCw: Int,
        targetAspect: Float,
        offsetYNormalized: Float,
        mirrorHorizontal: Boolean,
        jpegQuality: Int,
        timestamp: String,
        tag: MediaNaming.OrientationTag,
        folderMode: DualFolderMode,
        createThumb: Boolean
    ): Pair<Uri, Bitmap?> {
        val rawRect = PhotoCropMath.computeRawRegionRect(
            rawWidth = rawW,
            rawHeight = rawH,
            exifRotationCw = exifRotationCw,
            targetAspect = targetAspect,
            offsetYNormalized = offsetYNormalized
        )

        val region = Rect(rawRect.left, rawRect.top, rawRect.right, rawRect.bottom)
        val regionBitmap = decoder.decodeRegion(region, BitmapFactory.Options())
            ?: throw IllegalStateException("BitmapRegionDecoder returned null for $region")

        val uprightBitmap = transformToUpright(regionBitmap, exifRotationCw, mirrorHorizontal)
        if (uprightBitmap !== regionBitmap) {
            regionBitmap.recycle()
        }

        val outBytes: ByteArray
        val thumb: Bitmap?
        try {
            val baos = ByteArrayOutputStream(512 * 1024)
            uprightBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(85, 100), baos)
            outBytes = baos.toByteArray()

            thumb = if (createThumb) {
                val maxSide = 160
                val scale = maxSide.toFloat() / maxOf(uprightBitmap.width, uprightBitmap.height)
                Bitmap.createScaledBitmap(
                    uprightBitmap,
                    (uprightBitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (uprightBitmap.height * scale).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                null
            }
        } finally {
            uprightBitmap.recycle()
        }

        val uri = storageHelper.savePhotoBytes(
            jpegBytes = outBytes,
            timestamp = timestamp,
            tag = tag,
            folderMode = folderMode
        )
        return uri to thumb
    }

    private fun transformToUpright(
        source: Bitmap,
        rotationCw: Int,
        mirrorHorizontal: Boolean
    ): Bitmap {
        if (rotationCw == 0 && !mirrorHorizontal) return source
        val matrix = Matrix()
        if (rotationCw != 0) {
            matrix.postRotate(rotationCw.toFloat())
        }
        if (mirrorHorizontal) {
            matrix.postScale(-1f, 1f)
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }
}
