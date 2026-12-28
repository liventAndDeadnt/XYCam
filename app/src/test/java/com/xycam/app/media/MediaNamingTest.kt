package com.xycam.app.media

import com.xycam.app.settings.DualFolderMode
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaNamingTest {

    @Test
    fun buildFileName_formatsPhotoAndVideoWithOrientationSuffixes() {
        val ts = "20261228_142137"
        assertEquals(
            "IMG_20261228_142137_X.jpg",
            MediaNaming.buildFileName(MediaNaming.MediaType.PHOTO, ts, MediaNaming.OrientationTag.LANDSCAPE)
        )
        assertEquals(
            "IMG_20261228_142137_Y.jpg",
            MediaNaming.buildFileName(MediaNaming.MediaType.PHOTO, ts, MediaNaming.OrientationTag.PORTRAIT)
        )
        assertEquals(
            "VID_20261228_142137_X.mp4",
            MediaNaming.buildFileName(MediaNaming.MediaType.VIDEO, ts, MediaNaming.OrientationTag.LANDSCAPE)
        )
        assertEquals(
            "VID_20261228_142137_Y.mp4",
            MediaNaming.buildFileName(MediaNaming.MediaType.VIDEO, ts, MediaNaming.OrientationTag.PORTRAIT)
        )
    }

    @Test
    fun buildRelativePath_respectsSingleFolderAndSplitSubfolders() {
        assertEquals(
            "DCIM/XYCam/",
            MediaNaming.buildRelativePath(DualFolderMode.SINGLE_FOLDER, MediaNaming.OrientationTag.LANDSCAPE)
        )
        assertEquals(
            "DCIM/XYCam/",
            MediaNaming.buildRelativePath(DualFolderMode.SINGLE_FOLDER, MediaNaming.OrientationTag.PORTRAIT)
        )
        assertEquals(
            "DCIM/XYCam/Landscape/",
            MediaNaming.buildRelativePath(DualFolderMode.SPLIT_SUBFOLDERS, MediaNaming.OrientationTag.LANDSCAPE)
        )
        assertEquals(
            "DCIM/XYCam/Portrait/",
            MediaNaming.buildRelativePath(DualFolderMode.SPLIT_SUBFOLDERS, MediaNaming.OrientationTag.PORTRAIT)
        )
    }
}
