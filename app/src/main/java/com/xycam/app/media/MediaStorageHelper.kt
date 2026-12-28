package com.xycam.app.media

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.xycam.app.settings.DualFolderMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure Kotlin (JVM-testable) file naming and MediaStore relative path generator.
 */
object MediaNaming {

    enum class MediaType(val prefix: String, val extension: String, val mimeType: String) {
        PHOTO("IMG", "jpg", "image/jpeg"),
        VIDEO("VID", "mp4", "video/mp4")
    }

    enum class OrientationTag(val suffix: String, val subfolder: String) {
        LANDSCAPE("X", "Landscape"),
        PORTRAIT("Y", "Portrait")
    }

    const val ROOT_FOLDER = "DCIM/XYCam"

    fun buildTimestamp(date: Date = Date()): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(date)

    fun buildFileName(
        type: MediaType,
        timestamp: String,
        tag: OrientationTag
    ): String = "${type.prefix}_${timestamp}_${tag.suffix}.${type.extension}"

    fun buildRelativePath(
        folderMode: DualFolderMode,
        tag: OrientationTag
    ): String = when (folderMode) {
        DualFolderMode.SINGLE_FOLDER -> "$ROOT_FOLDER/"
        DualFolderMode.SPLIT_SUBFOLDERS -> "$ROOT_FOLDER/${tag.subfolder}/"
    }
}

data class PendingMediaEntry(
    val uri: Uri,
    val pfd: ParcelFileDescriptor,
    val displayName: String,
    val relativePath: String
)

data class LatestCaptureItem(
    val uri: Uri,
    val mimeType: String,
    val isVideo: Boolean
)

class MediaStorageHelper(context: Context) {

    private val resolver = context.applicationContext.contentResolver

    fun createPendingVideoEntry(
        timestamp: String,
        tag: MediaNaming.OrientationTag,
        folderMode: DualFolderMode
    ): PendingMediaEntry {
        val displayName = MediaNaming.buildFileName(MediaNaming.MediaType.VIDEO, timestamp, tag)
        val relativePath = MediaNaming.buildRelativePath(folderMode, tag)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, MediaNaming.MediaType.VIDEO.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore video entry for $displayName")

        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: run {
                resolver.delete(uri, null, null)
                throw IllegalStateException("Failed to open file descriptor for $uri")
            }

        return PendingMediaEntry(
            uri = uri,
            pfd = pfd,
            displayName = displayName,
            relativePath = relativePath
        )
    }

    fun finalizePendingEntry(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }
        runCatching { resolver.update(uri, values, null, null) }
    }

    fun deleteEntry(uri: Uri) {
        runCatching { resolver.delete(uri, null, null) }
    }

    fun savePhotoBytes(
        jpegBytes: ByteArray,
        timestamp: String,
        tag: MediaNaming.OrientationTag,
        folderMode: DualFolderMode
    ): Uri {
        val displayName = MediaNaming.buildFileName(MediaNaming.MediaType.PHOTO, timestamp, tag)
        val relativePath = MediaNaming.buildRelativePath(folderMode, tag)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, MediaNaming.MediaType.PHOTO.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Failed to create MediaStore photo entry for $displayName")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                out.write(jpegBytes)
                out.flush()
            } ?: throw IllegalStateException("Unable to open output stream for $uri")
            finalizePendingEntry(uri)
            return uri
        } catch (t: Throwable) {
            deleteEntry(uri)
            throw t
        }
    }

    fun queryLatestCapture(): LatestCaptureItem? {
        val latestPhoto = queryLatestFrom(
            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            isVideo = false,
            defaultMime = "image/jpeg"
        )
        val latestVideo = queryLatestFrom(
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            isVideo = true,
            defaultMime = "video/mp4"
        )
        return when {
            latestPhoto == null -> latestVideo?.first
            latestVideo == null -> latestPhoto.first
            latestVideo.second >= latestPhoto.second -> latestVideo.first
            else -> latestPhoto.first
        }
    }

    private fun queryLatestFrom(
        collection: Uri,
        isVideo: Boolean,
        defaultMime: String
    ): Pair<LatestCaptureItem, Long>? {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val args = arrayOf("${Environment.DIRECTORY_DCIM}/XYCam%")
        val sort = "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        return runCatching {
            resolver.query(collection, projection, selection, args, sort)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val id = cursor.getLong(0)
                val dateAdded = cursor.getLong(1)
                val mime = cursor.getString(2) ?: defaultMime
                val itemUri = Uri.withAppendedPath(collection, id.toString())
                LatestCaptureItem(itemUri, mime, isVideo) to dateAdded
            }
        }.getOrNull()
    }
}
