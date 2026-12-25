package com.cineraw.app.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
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
 * Hardware encoder fed directly by the camera (MediaCodec input Surface). No CPU processing
 * sits between the sensor's ISP output and the encoder. The encoder runs for as long as video
 * mode is on. Recording only decides whether its output is written to a file.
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
    private var worker: Thread? = null
    @Volatile private var alive = false
    @Volatile private var wantRecording = false

    /** True from [requestStart] until [requestStop]. The file may still be opening. */
    val isRecording: Boolean get() = wantRecording

    // Owned by the worker thread.
    private var outFormat: MediaFormat? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var fileName: String? = null
    private var track = -1
    private var firstPts = -1L
    private var wroteKeyframe = false
    private var lastSpaceCheck = 0L
    private var stopReason: String? = null

    /** Creates the encoder and its input Surface. Call before the camera session is built. */
    fun prepare(): Boolean {
        return try {
            val format = MediaFormat.createVideoFormat(plan.mime, plan.width, plan.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PROFILE, VideoCodec.profile(plan.codec))
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                )
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                if (plan.tenBit) {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                } else {
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                }
            }
            val c = MediaCodec.createEncoderByType(plan.mime)
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = c.createInputSurface()
            codec = c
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
                if (buf != null && info.size > 0 && !isConfig && muxer != null) {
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
        if (muxer != null && now - lastSpaceCheck > 2_000L) {
            lastSpaceCheck = now
            if (freeBytes() < LOW_SPACE_BYTES) {
                stopReason = "Stopped: storage almost full"
                wantRecording = false
            }
        }
        if (wantRecording && muxer == null && outFormat != null) {
            beginFile(c)
        } else if (!wantRecording && muxer != null) {
            finishFile(stopReason)
        }
    }

    private fun beginFile(c: MediaCodec) {
        val format = outFormat ?: return
        try {
            val name = "VID_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            val (u, p) = createOutput(name)
            val m = MediaMuxer(p.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            track = m.addTrack(format)
            m.start()
            muxer = m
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
            closeHandles()
            muxer = null
            listener.onFinished(null, "Could not open the video file")
        }
    }

    private fun writeSample(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val m = muxer ?: return
        if (!wroteKeyframe) {
            if ((info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) == 0) return
            wroteKeyframe = true
            firstPts = info.presentationTimeUs
        }
        val out = MediaCodec.BufferInfo().apply {
            set(info.offset, info.size, info.presentationTimeUs - firstPts, info.flags)
        }
        try {
            buf.position(info.offset)
            buf.limit(info.offset + info.size)
            m.writeSampleData(track, buf, out)
        } catch (e: Exception) {
            Log.w(TAG, "write failed: $e")
            stopReason = "Stopped: write error"
            wantRecording = false
        }
    }

    /** Closes the open file. If nothing was written, the MediaStore entry is removed. */
    private fun finishFile(reason: String?) {
        val m = muxer ?: run {
            if (reason != null) listener.onFinished(null, reason)
            stopReason = null
            return
        }
        muxer = null
        var ok = wroteKeyframe
        try {
            m.stop()
        } catch (e: Exception) {
            ok = false
        }
        try {
            m.release()
        } catch (_: Exception) {
        }
        val u = uri
        val name = fileName
        closeHandles()
        if (u != null) {
            val resolver = context.contentResolver
            if (ok) {
                if (Build.VERSION.SDK_INT >= 29) {
                    resolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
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
            if (ok) name else null,
            reason ?: if (!ok) "Nothing was recorded" else null
        )
    }

    private fun closeHandles() {
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        pfd = null
        uri = null
    }

    /** Creates the MediaStore entry and opens it for writing. Saved under DCIM/CineRaw. */
    private fun createOutput(name: String): Pair<Uri, ParcelFileDescriptor> {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + DIR_NAME)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), DIR_NAME)
                dir.mkdirs()
                @Suppress("DEPRECATION")
                put(MediaStore.Video.Media.DATA, File(dir, name).absolutePath)
            }
        }
        val collection = if (Build.VERSION.SDK_INT >= 29) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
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

    private fun freeBytes(): Long = try {
        @Suppress("DEPRECATION")
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: Exception) {
        Long.MAX_VALUE
    }

    companion object {
        private const val TAG = "VideoRecorder"
        private const val DIR_NAME = "CineRaw"
        /** Writing stops below this much free space, so the file stays playable. */
        const val LOW_SPACE_BYTES = 512L * 1024 * 1024
    }
}
