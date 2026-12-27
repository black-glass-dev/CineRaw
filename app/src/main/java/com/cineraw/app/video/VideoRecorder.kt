package com.cineraw.app.video

import android.content.ContentValues
import android.content.Context
import android.media.Image
import android.media.ImageWriter
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaScannerConnection
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Hardware encoder fed by the camera. The encoder runs for as long as video mode is on.
 * Recording only decides whether its output is written to a file, so a clip starts at once.
 *
 * Frame routes ([VideoSource]):
 *  - DIRECT: the camera writes into [inputSurface].
 *  - P010: the camera writes 10-bit frames to an ImageReader, and [queueImage] hands each one to
 *    an ImageWriter that feeds [inputSurface]. No pixel copy is made by CineRaw.
 *
 * Each clip starts at a keyframe and its timestamps begin at zero. Writing stops when
 * [requestStop] is called, when free storage drops below [LOW_SPACE_BYTES], or on error.
 */
@android.annotation.SuppressLint("NewApi")
class VideoRecorder(
    private val context: Context,
    val plan: VideoPlan,
    private val listener: Listener
) {
    interface Listener {
        /** The file is open and frames are being written. Called on the recorder thread. */
        fun onStarted()

        /** The clip is closed. [saved] is the display name on success, [reason] is set on failure. */
        fun onFinished(saved: String?, reason: String?)
    }

    private var codec: MediaCodec? = null
    @Volatile var inputSurface: Surface? = null
        private set
    private var imageWriter: ImageWriter? = null
    private val writerLock = Any()
    private var worker: Thread? = null
    @Volatile private var alive = false
    @Volatile private var wantRecording = false

    /** True from [requestStart] until [requestStop]. The file may still be opening. */
    val isRecording: Boolean get() = wantRecording

    // Owned by the worker thread.
    private var outFormat: MediaFormat? = null
    private var writer: ClipWriter? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var fileName: String? = null
    private var firstPts = -1L
    private var wroteKeyframe = false
    private var lastSpaceCheck = 0L
    private var stopReason: String? = null

    /** Creates the encoder, its input Surface and, for P010, the ImageWriter. */
    fun prepare(): Boolean {
        return try {
            val format = encoderFormat(plan)
            val c = if (plan.encoderName.isNotEmpty()) {
                MediaCodec.createByCodecName(plan.encoderName)
            } else {
                MediaCodec.createEncoderByType(plan.mime)
            }
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = c.createInputSurface()
            inputSurface = surface
            codec = c
            if (plan.source == VideoSource.P010) {
                imageWriter = ImageWriter.newInstance(surface, IMAGE_BUFFERS)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "encoder prepare failed: $e")
            releaseCodec()
            false
        }
    }

    /** Starts the encoder and its output thread. The camera session may then feed it frames. */
    fun start() {
        val c = codec ?: return
        try {
            c.start()
        } catch (e: Exception) {
            Log.w(TAG, "encoder start failed: $e")
            return
        }
        alive = true
        worker = Thread({ drainLoop() }, "cineraw-video").also { it.start() }
    }

    /**
     * Passes one P010 camera frame to the encoder. The encoder closes the image when it is done.
     * Returns false when the frame was not taken; the caller then closes it.
     */
    fun queueImage(image: Image): Boolean {
        synchronized(writerLock) {
            val w = imageWriter ?: return false
            return try {
                w.queueInputImage(image)
                true
            } catch (e: Exception) {
                false
            }
        }
    }

    fun requestStart() {
        wantRecording = true
    }

    fun requestStop() {
        wantRecording = false
    }

    /** Stops the thread, finishes any open file and frees the encoder. Call from the UI thread. */
    fun release() {
        wantRecording = false
        alive = false
        try {
            worker?.join(3000)
        } catch (_: InterruptedException) {
        }
        worker = null
        releaseCodec()
    }

    private fun releaseCodec() {
        synchronized(writerLock) {
            try {
                imageWriter?.close()
            } catch (_: Exception) {
            }
            imageWriter = null
        }
        try {
            codec?.stop()
        } catch (_: Exception) {
        }
        try {
            codec?.release()
        } catch (_: Exception) {
        }
        codec = null
        inputSurface?.release()
        inputSurface = null
    }

    // =======================================================================
    // Output thread
    // =======================================================================

    private fun drainLoop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        while (alive) {
            val idx = try {
                c.dequeueOutputBuffer(info, 10_000L)
            } catch (e: IllegalStateException) {
                break
            }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outFormat = c.outputFormat
            } else if (idx >= 0) {
                val buf = c.getOutputBuffer(idx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (buf != null && info.size > 0 && !isConfig && writer != null) {
                    writeSample(buf, info)
                }
                try {
                    c.releaseOutputBuffer(idx, false)
                } catch (_: IllegalStateException) {
                    break
                }
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
            }
            housekeeping(c)
        }
        finishFile(stopReason)
    }

    private fun housekeeping(c: MediaCodec) {
        val now = SystemClock.elapsedRealtime()
        if (writer != null && now - lastSpaceCheck > 2_000L) {
            lastSpaceCheck = now
            if (freeBytes() < LOW_SPACE_BYTES) {
                stopReason = "Stopped: storage almost full"
                wantRecording = false
            }
        }
        if (wantRecording && writer == null && outFormat != null) {
            beginFile(c)
        } else if (!wantRecording && writer != null) {
            finishFile(stopReason)
        }
    }

    private fun beginFile(c: MediaCodec) {
        val format = outFormat ?: return
        try {
            val base = "VID_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val name = base + "." + VideoContainer.extension(plan.container)
            val (u, p) = createOutput(name)
            try {
                writer = ClipWriters.open(p.fileDescriptor, plan, format)
            } catch (e: Exception) {
                // Remove the empty entry so no pending file is left behind.
                try {
                    p.close()
                } catch (_: Exception) {
                }
                try {
                    context.contentResolver.delete(u, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
            pfd = p
            uri = u
            fileName = name
            firstPts = -1L
            wroteKeyframe = false
            lastSpaceCheck = SystemClock.elapsedRealtime()
            // Ask for an immediate keyframe so the clip starts without waiting for the interval.
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            listener.onStarted()
        } catch (e: Exception) {
            Log.w(TAG, "could not open file: $e")
            wantRecording = false
            closeWriter()
            listener.onFinished(null, "Could not open the video file: ${e.message ?: "unknown error"}")
        }
    }

    private fun writeSample(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val w = writer ?: return
        val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        if (!wroteKeyframe) {
            if (!key) return
            wroteKeyframe = true
            firstPts = info.presentationTimeUs
        }
        try {
            w.writeSample(buf, info.offset, info.size, info.presentationTimeUs - firstPts, key)
        } catch (e: Exception) {
            Log.w(TAG, "write failed: $e")
            stopReason = "Stopped: write error"
            wantRecording = false
        }
    }

    /** Closes the open file. If nothing was written, the MediaStore entry is removed. */
    private fun finishFile(reason: String?) {
        val w = writer ?: run {
            if (reason != null) listener.onFinished(null, reason)
            stopReason = null
            return
        }
        var ok = false
        try {
            ok = w.finish() && wroteKeyframe
        } catch (e: Exception) {
            Log.w(TAG, "finish failed: $e")
        }
        writer = null
        closeHandles()
        val u = uri
        val name = fileName
        if (u != null) {
            val resolver = context.contentResolver
            if (ok) {
                if (Build.VERSION.SDK_INT >= 29) {
                    try {
                        resolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "clearing IS_PENDING failed: $e")
                    }
                }
                // Index the file now, as photos are, so the gallery and file apps list it at once.
                pathOf(resolver, u)?.let { path ->
                    MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(VideoContainer.mime(plan.container)), null)
                }
            } else {
                try {
                    resolver.delete(u, null, null)
                } catch (_: Exception) {
                }
            }
        }
        wroteKeyframe = false
        stopReason = null
        listener.onFinished(
            if (ok) name?.let { "${Environment.DIRECTORY_DCIM}/$DIR_NAME/$it" } else null,
            reason ?: if (!ok) "Nothing was recorded" else null
        )
    }

    private fun closeWriter() {
        writer = null
        closeHandles()
    }

    private fun closeHandles() {
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        pfd = null
        uri = null
    }

    /**
     * Creates the MediaStore entry and opens it for writing, under DCIM/CineRaw. MKV is not a
     * media type every MediaStore version accepts. If the video collection refuses it, the file
     * is registered in the generic files collection instead.
     */
    private fun createOutput(name: String): Pair<Uri, ParcelFileDescriptor> {
        val resolver = context.contentResolver
        val mime = VideoContainer.mime(plan.container)
        return try {
            insert(resolver, name, mime, videoCollection = true)
        } catch (e: Exception) {
            if (plan.container != VideoContainer.MKV) throw e
            insert(resolver, name, mime, videoCollection = false)
        }
    }

    private fun insert(
        resolver: android.content.ContentResolver,
        name: String,
        mime: String,
        videoCollection: Boolean
    ): Pair<Uri, ParcelFileDescriptor> {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + DIR_NAME)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), DIR_NAME)
                dir.mkdirs()
                @Suppress("DEPRECATION")
                put(MediaStore.MediaColumns.DATA, File(dir, name).absolutePath)
            }
        }
        val collection = when {
            Build.VERSION.SDK_INT >= 29 && videoCollection ->
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            Build.VERSION.SDK_INT >= 29 ->
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            videoCollection -> {
                @Suppress("DEPRECATION")
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }
            else -> {
                @Suppress("DEPRECATION")
                MediaStore.Files.getContentUri("external")
            }
        }
        val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed for $name")
        val p = try {
            resolver.openFileDescriptor(uri, "rw")
        } catch (e: Exception) {
            null
        }
        if (p == null) {
            resolver.delete(uri, null, null)
            error("could not open $name")
        }
        return uri to p
    }

    /** The file path behind a MediaStore entry, for the media scanner. Null when it cannot be read. */
    private fun pathOf(resolver: android.content.ContentResolver, uri: Uri): String? = try {
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun freeBytes(): Long = try {
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    companion object {
        private const val TAG = "VideoRecorder"
        private const val DIR_NAME = "CineRaw"
        private const val IMAGE_BUFFERS = 3
        /** Writing stops below this much free space, so the file stays playable. */
        const val LOW_SPACE_BYTES = 512L * 1024 * 1024
    }
}

/** The encoder format for [plan]. Shared by the recorder and the hardware check. */
fun encoderFormat(plan: VideoPlan): MediaFormat = MediaFormat.createVideoFormat(plan.mime, plan.width, plan.height).apply {
    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
    setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
    setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    setInteger(MediaFormat.KEY_PROFILE, VideoCodec.profile(plan.codec, plan.tenBit))
    // Only the settings the encoder accepted during the hardware check. Unset means the encoder's default.
    if (plan.bitrateMode != EncoderVariants.UNSET) setInteger(MediaFormat.KEY_BITRATE_MODE, plan.bitrateMode)
    if (plan.level > 0) setInteger(MediaFormat.KEY_LEVEL, plan.level)
    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
    // Rec.709 is the only colour the probe offers, so the tags are always BT.709 SDR.
    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
}
