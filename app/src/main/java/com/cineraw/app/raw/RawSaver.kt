package com.cineraw.app.raw

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.media.Image
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.cineraw.app.camera.CameraCapabilities
import com.cineraw.app.raw.DngCrop
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Writes RAW (DNG) and JPEG captures into DCIM/CineRaw. */
object RawSaver {

    private const val TAG = "CineRawSaver"
    private const val DIR_NAME = "CineRaw"
    private const val DNG_MIME = "image/x-adobe-dng"

    data class SavedFile(val uri: Uri, val name: String)

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    fun saveDng(
        context: Context,
        image: Image,
        result: CaptureResult,
        caps: CameraCapabilities,
        exifOrientation: Int,
        thumbnail: Bitmap?,
        cropPixelRatio: Float = 0f
    ): SavedFile {
        val name = "CineRaw_${timestamp()}.dng"
        val handle = createOutput(context, name, DNG_MIME)
        var dng: DngCreator? = null
        // The DNG is first written to a cache file so the default-crop tags can be patched in.
        // The MediaStore stream cannot be rewritten after it has been written.
        val temp = File(context.cacheDir, "dng_${System.nanoTime()}.dng")
        try {
            val creator = DngCreator(caps.characteristics, result)
            dng = creator
            creator.setDescription("CineRaw")
            // DngCreator expects EXIF orientation constants (1..8), not degrees.
            val safeOrientation = exifOrientation.takeIf { it in 1..8 } ?: 1
            if (safeOrientation != exifOrientation) {
                Log.w(TAG, "Invalid EXIF orientation $exifOrientation; using normal orientation")
            }
            creator.setOrientation(safeOrientation)
            if (thumbnail != null &&
                thumbnail.width <= DngCreator.MAX_THUMBNAIL_DIMENSION &&
                thumbnail.height <= DngCreator.MAX_THUMBNAIL_DIMENSION
            ) {
                creator.setThumbnail(thumbnail)
            }
            temp.outputStream().use { creator.writeImage(it, image) }
            // Default crop: the file opens at the chosen ratio. Raw data is untouched.
            if (cropPixelRatio > 0f) {
                val cropped = DngCrop.applyCrop(temp, cropPixelRatio)
                if (!cropped) Log.w(TAG, "DNG crop tags not written; saving full sensor frame")
            }
            temp.inputStream().use { input -> input.copyTo(handle.stream, 1 shl 20) }
            handle.stream.flush()
            handle.commit()
            return SavedFile(handle.uri, name)
        } catch (t: Throwable) {
            handle.discard()
            throw t
        } finally {
            try {
                dng?.close()
            } catch (_: Exception) {
            }
            try {
                handle.stream.close()
            } catch (_: Exception) {
            }
            temp.delete()
        }
    }

    fun saveJpeg(context: Context, bytes: ByteArray): SavedFile {
        val name = "CineRaw_${timestamp()}.jpg"
        val handle = createOutput(context, name, "image/jpeg")
        try {
            handle.stream.write(bytes)
            handle.stream.flush()
            handle.commit()
            return SavedFile(handle.uri, name)
        } catch (t: Throwable) {
            handle.discard()
            throw t
        } finally {
            try {
                handle.stream.close()
            } catch (_: Exception) {
            }
        }
    }

    // -----------------------------------------------------------------------

    private class OutputHandle(
        val context: Context,
        val uri: Uri,
        val stream: OutputStream,
        private val pending: Boolean,
        private val filePath: String?
    ) {
        fun commit() {
            if (pending && Build.VERSION.SDK_INT >= 29) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    Log.w(TAG, "clearing IS_PENDING failed: $e")
                }
            } else if (filePath != null) {
                MediaScannerConnection.scanFile(
                    context, arrayOf(filePath), arrayOf(null), null
                )
            }
        }

        fun discard() {
            try {
                context.contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
        }
    }

    private fun createOutput(context: Context, name: String, mime: String): OutputHandle {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_DCIM + "/" + DIR_NAME
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                values
            ) ?: error("MediaStore insert failed for $name")
            val stream = resolver.openOutputStream(uri)
                ?: run {
                    resolver.delete(uri, null, null)
                    error("openOutputStream failed for $name")
                }
            return OutputHandle(context, uri, stream, pending = true, filePath = null)
        }

        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            DIR_NAME
        )
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, name)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            @Suppress("DEPRECATION")
            put(MediaStore.Images.Media.DATA, file.absolutePath)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert failed for $name")
        val stream = resolver.openOutputStream(uri)
            ?: run {
                resolver.delete(uri, null, null)
                error("openOutputStream failed for $name")
            }
        return OutputHandle(context, uri, stream, pending = false, filePath = file.absolutePath)
    }
}
