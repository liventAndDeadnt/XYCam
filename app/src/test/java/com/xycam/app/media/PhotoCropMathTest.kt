package com.xycam.app.media

import com.xycam.app.gl.CropMatrixCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoCropMathTest {

    @Test
    fun uprightCropRect_staysWithinBoundsAndPreservesAspectRatio() {
        val rectX = PhotoCropMath.computeUprightCropRect(
            uprightWidth = 3000,
            uprightHeight = 4000,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9
        )
        assertTrue(rectX.left >= 0 && rectX.top >= 0)
        assertTrue(rectX.right <= 3000 && rectX.bottom <= 4000)
        assertEquals(0, rectX.width % 2)
        assertEquals(0, rectX.height % 2)
        assertEquals(16f / 9f, rectX.width.toFloat() / rectX.height.toFloat(), 0.005f)

        val rectY = PhotoCropMath.computeUprightCropRect(
            uprightWidth = 3000,
            uprightHeight = 4000,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16
        )
        assertTrue(rectY.left >= 0 && rectY.top >= 0)
        assertTrue(rectY.right <= 3000 && rectY.bottom <= 4000)
        assertEquals(0, rectY.width % 2)
        assertEquals(0, rectY.height % 2)
        assertEquals(9f / 16f, rectY.width.toFloat() / rectY.height.toFloat(), 0.005f)
    }

    @Test
    fun rawRegionRect_accountsFor90And270ExifRotation() {
        // Raw 4:3 JPEG from sensor is 4000x3000, EXIF says rotate 90° CW -> upright is 3000x4000
        val rawForX = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 90,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9
        )
        assertTrue(rawForX.left >= 0 && rawForX.top >= 0)
        assertTrue(rawForX.right <= 4000 && rawForX.bottom <= 3000)
        // After rotating rawForX 90° CW, its upright width = rawForX.height, upright height = rawForX.width
        assertEquals(16f / 9f, rawForX.height.toFloat() / rawForX.width.toFloat(), 0.005f)

        val rawForY = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 270,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16
        )
        assertTrue(rawForY.left >= 0 && rawForY.top >= 0)
        assertTrue(rawForY.right <= 4000 && rawForY.bottom <= 3000)
        assertEquals(9f / 16f, rawForY.height.toFloat() / rawForY.width.toFloat(), 0.005f)
    }

    @Test
    fun rawRegionRect_noExifRotation_whenPhoneHeldLandscape() {
        // When phone is held landscape (0° EXIF rotation), raw 4000x3000 is already upright
        val rawForX = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 0,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9
        )
        assertEquals(4000, rawForX.width)
        assertEquals(16f / 9f, rawForX.width.toFloat() / rawForX.height.toFloat(), 0.005f)

        val rawForY = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 0,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16
        )
        assertEquals(3000, rawForY.height)
        assertEquals(9f / 16f, rawForY.width.toFloat() / rawForY.height.toFloat(), 0.005f)
    }

    @Test
    fun rawRegionRect_withOffsetY_shiftsWithinSensorBounds() {
        val topCrop = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 90,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            offsetYNormalized = -1f
        )
        val bottomCrop = PhotoCropMath.computeRawRegionRect(
            rawWidth = 4000,
            rawHeight = 3000,
            exifRotationCw = 90,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            offsetYNormalized = 1f
        )
        assertEquals(0, topCrop.left)
        assertEquals(4000, bottomCrop.right)
        assertTrue(topCrop.right < bottomCrop.right)
    }
}
