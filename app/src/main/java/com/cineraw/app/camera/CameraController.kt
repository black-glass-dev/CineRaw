package com.cineraw.app.camera

import android.content.Context
import java.io.ByteArrayOutputStream
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.cineraw.app.jni.NativeBridge
import com.cineraw.app.raw.RawSaver
import com.cineraw.app.video.EncoderVariants
import com.cineraw.app.video.VideoCodec
import com.cineraw.app.video.VideoColour
import com.cineraw.app.video.VideoPlan
import com.cineraw.app.video.VideoRecorder
import com.cineraw.app.video.VideoSource
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Owns the whole Camera2 lifecycle for one camera: device, session (with an
 * output fallback chain), preview/still request building with manual controls,
 * metering, torch, analysis stream (histogram / focus peaking) and the still
 * capture -> save pipeline.
 *
 * Threading: camera callbacks on [cameraThread], ImageReader callbacks on
 * [imageThread], DNG/JPEG writing on [ioExecutor], UI events posted to
 * [mainHandler].
 */
class CameraController(
    private val context: Context,
    private val mainHandler: Handler,
    private val listener: Listener
) {

    /** Natural colour stage (ACES + highlight recovery) for JPEG output. Captured per still. */
    @Volatile var naturalLook: Boolean = true

    /** Camera Colour look for JPEG output (0 = off). Captured when a still is triggered. */
    @Volatile var cameraLook: Int = 0

    /** Colour intensity of [cameraLook] in percent (100 = full look). */
    @Volatile var cameraLookPercent: Int = 100

    interface Listener {
        /** Characteristics were read successfully for the opened camera. */
        fun onCameraReady(caps: CameraCapabilities)

        /**
         * Preview session is running. [analysisSize] != null when the analysis stream is active.
         * [viewfinder] carries the layout and rotation the activity must apply.
         */
        fun onPreviewStarted(previewSize: Size, analysisSize: Size?, viewfinder: PreviewGeometry.Viewfinder)

        /** A preview frame result arrived (used for the HUD). */
        fun onResult(result: TotalCaptureResult, caps: CameraCapabilities)

        /** A still capture was written to storage. */
        fun onStillSaved(uri: Uri, name: String, thumbnail: Bitmap?, isRaw: Boolean)

        fun onStillError(message: String)

        /** Number of still jobs not yet written (queued, in flight, or saving). */
        fun onStillQueueChanged(pending: Int) {}

        fun onCameraError(message: String)

        /** Video recording started (true) or the clip was closed (false). */
        fun onRecordingChanged(recording: Boolean) {}

        /** A video clip was saved under DCIM/CineRaw. */
        fun onVideoSaved(name: String) {}

        /** A short note for the user (fallbacks, storage stops, clip errors). */
        fun onVideoNote(message: String) {}
    }

    enum class CaptureFormat { RAW_JPEG, RAW, JPEG }

    companion object {
        private const val TAG = "CineRawCam"
        /** Zebra threshold on 8-bit luma: 242 is about 95 % of full scale. */
        const val ZEBRA_THRESHOLD = 242
        private const val STILL_TIMEOUT_BASE_MS = 10_000L
        private const val STILL_TIMEOUT_MAX_MS = 60_000L
        /** Shots that may wait in the queue before the shutter refuses more. */
        const val MAX_STILL_QUEUE = 8
        /** Shots sent to the sensor at once. Equals the ImageReader depth (maxImages 3). */
        private const val MAX_IN_FLIGHT = 3
        /** Stray frames kept while their capture result is pending. */
        private const val MAX_ORPHANS = 2
        private const val PREVIEW_MAX_EDGE = 1920
        /** Quality of the JPEG developed from RAW: maximum, with 4:4:4 chroma. */
        private const val DEVELOP_JPEG_QUALITY = 100
    private const val ANALYSIS_MAX_PIXELS = 1_000_000

        /** Must match the native formula in core/raw_thumbnail.cpp. */
        fun thumbnailSize(width: Int, height: Int): Pair<Int, Int> {
            val longEdge = max(width, height)
            val f = max(2, (longEdge + 255) / 256)
            return (width + f - 1) / f to (height + f - 1) / f
        }
    }

    // ---- threads / executors ---------------------------------------------
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // ---- device / session state ------------------------------------------
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var sessionGen = 0
    private var caps: CameraCapabilities? = null
    private var cameraId: String? = null

    /**
     * Current display rotation (Surface.ROTATION_*), supplied by the activity. The activity follows
     * the phone (system rotation lock respected), so this is the same rotation the window is drawn in.
     */
    @Volatile var displayRotationProvider: () -> Int = { Surface.ROTATION_0 }

    private var surfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size? = null
    private var analysisSize: Size? = null
    private var analysisActive = false
    @Volatile private var configuredSurfaces: Set<Surface> = emptySet()

    private var rawReader: ImageReader? = null
    private var jpegReader: ImageReader? = null
    private var analysisReader: ImageReader? = null

    // ---- request state ----------------------------------------------------
    private var format: CaptureFormat = CaptureFormat.RAW_JPEG
    private var wantAnalysis = false
    private var params = ManualParams()
    private var evSteps = 0
    private var torchOn = false
    private var lastMeteredIso = 100
    // Colour transform and gains from the most recent AUTO-white-balance frame.
    // Manual Kelvin is applied as a shift on top of these so the scene keeps its
    // real colour model; with identity transform the sensor's green dominance
    // produced the green cast the user reported.
    @Volatile private var awbCcm: ColorSpaceTransform? = null
    @Volatile private var awbGains: RggbChannelVector? = null
    private var lastMeteredExpNs = 10_000_000L
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null

    /** AF + AE lock (long press). Holds the lens at [lockedFocusDistance]. */
    @Volatile private var focusLocked = false
    private var lockedFocusDistance: Float? = null
    /** Latest LENS_FOCUS_DISTANCE from the preview stream (diopters or raw units). */
    private var lastFocusDistance: Float? = null

    val isFocusLocked: Boolean get() = focusLocked

    // ---- video ----------------------------------------------------------------
    /** True while the session feeds the encoder. Stills are off in this mode. */
    @Volatile var videoMode: Boolean = false
        private set
    private var recorder: VideoRecorder? = null

    /** The plan in use (may differ from the requested one after a 10-bit fallback). */
    val videoPlan: VideoPlan? get() = recorder?.plan

    /** True once a clip has been asked to start and until it is asked to stop. */
    val isRecording: Boolean get() = recorder?.isRecording == true

    /** 10-bit P010 camera output for the P010 route. Frames go to the recorder's ImageWriter. */
    private var p010Reader: ImageReader? = null

    /** The surface the camera writes to in video mode. */
    private fun videoInputSurface(): Surface? {
        val rec = recorder ?: return null
        return if (rec.plan.source == VideoSource.P010) p010Reader?.surface else rec.inputSurface
    }

    private fun ensureP010Reader(plan: VideoPlan): Surface? {
        val size = Size(plan.width, plan.height)
        val existing = p010Reader
        if (existing != null && existing.width == size.width && existing.height == size.height) {
            return existing.surface
        }
        try {
            existing?.close()
        } catch (_: Exception) {
        }
        p010Reader = try {
            ImageReader.newInstance(size.width, size.height, VideoSource.YCBCR_P010, 3).also { r ->
                r.setOnImageAvailableListener({ reader -> onP010Image(reader) }, imageHandler)
            }
        } catch (e: Exception) {
            Log.w(TAG, "P010 reader failed: $e")
            null
        }
        return p010Reader?.surface
    }

    /** Hands each 10-bit frame to the encoder. Frames are closed here if the encoder cannot take them. */
    private fun onP010Image(reader: ImageReader) {
        val img = try {
            reader.acquireNextImage()
        } catch (e: Exception) {
            null
        } ?: return
        val rec = recorder
        if (!videoMode || rec == null || !rec.queueImage(img)) {
            img.close()
        }
    }

    private val recorderListener = object : VideoRecorder.Listener {
        override fun onStarted() {
            mainHandler.post { listener.onRecordingChanged(true) }
        }

        override fun onFinished(saved: String?, reason: String?) {
            mainHandler.post {
                listener.onRecordingChanged(false)
                if (saved != null) listener.onVideoSaved(saved)
                if (reason != null) listener.onVideoNote(reason)
            }
        }
    }

    // ---- still capture coordination --------------------------------------
    private class PendingStill(
        /** RAW frame captured for this shot (always when the camera has RAW). */
        val wantRaw: Boolean,
        /** ISP JPEG captured (fallback only, when the camera has no RAW). */
        val wantJpeg: Boolean,
        /** Write the DNG (full sensor frame, never cropped). */
        val saveDng: Boolean,
        /** Write the JPEG: developed from RAW, or the ISP JPEG as fallback. */
        val saveJpg: Boolean,
        val caps: CameraCapabilities,
        val exifOrientation: Int,
        /** JPEG orientation at trigger time, so a rotation during processing cannot change the crop. */
        val jpegOrientation: Int,
        /** Upright aspect ratio (w/h) chosen at trigger time; 0 means full frame. */
        val aspectAtCapture: Float,
        /** Natural colour stage for this JPEG (false when no JPEG is written). */
        val natural: Boolean,
        /** Camera Colour look for this JPEG (0 when no JPEG is written). */
        val look: Int,
        /** Colour intensity of [look] in percent. */
        val lookPercent: Int
    ) {
        @Volatile var rawImage: Image? = null
        @Volatile var jpegBytes: ByteArray? = null
        @Volatile var result: TotalCaptureResult? = null
        val dispatched = AtomicBoolean(false)
        /** True once the request was sent to the sensor. Guarded by [stillLock]. */
        var submitted = false
        var watchdog: Runnable? = null
    }

    /** Unfinished still jobs, oldest first. Guarded by [stillLock]. */
    private val stillLock = Any()
    private val stillJobs = ArrayList<PendingStill>()
    /** Frames that arrived before their capture result. Guarded by [stillLock]. */
    private val orphanRaw = ArrayList<Pair<Long, Image>>()
    private val orphanJpeg = ArrayList<Pair<Long, ByteArray>>()
    /** A session rebuild requested while shots were queued; applied when the queue empties. */
    @Volatile private var restartDeferred = false

    // =======================================================================
    // Lifecycle
    // =======================================================================

    fun openCamera(id: String) {
        close()
        cameraId = id
        lastMeteredIso = 100
        lastMeteredExpNs = 10_000_000L
        afRegions = null
        aeRegions = null
        ensureThreads()
        val handler = cameraHandler ?: return postError("No camera thread")
        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            manager.openCamera(id, deviceStateCallback, handler)
        } catch (e: CameraAccessException) {
            postError("open failed: ${e.message}")
        } catch (e: SecurityException) {
            postError("permission denied: ${e.message}")
        } catch (e: IllegalArgumentException) {
            postError("open failed: ${e.message}")
        }
    }

    /** Called from TextureView.SurfaceTextureListener callbacks. */
    fun attachTexture(texture: SurfaceTexture) {
        // Only a new SurfaceTexture needs a new Surface/session. View size changes
        // are handled by the activity's layout (aspect-correct view), not here, so
        // layout passes can never restart the camera session.
        val changed = surfaceTexture !== texture
        surfaceTexture = texture
        if (previewSurface == null || changed) {
            try {
                previewSurface?.release()
            } catch (_: Exception) {
            }
            previewSurface = Surface(texture)
            closeSessionOnly()
        }
        maybeStartSession()
    }

    fun detachTexture() {
        close()
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        surfaceTexture = null
    }

    fun close() {
        // A clip in progress is closed cleanly. The recorder itself is kept for the next session.
        recorder?.requestStop()
        closeSessionOnly()
        restartDeferred = false
        failAllStills("Camera closed")
        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null
        closeReaders()
        caps = null
        cameraThread?.quitSafely()
        cameraThread = null
        cameraHandler = null
        imageThread?.quitSafely()
        imageThread = null
        imageHandler = null
    }

    /** Full teardown; call from Activity.onDestroy. */
    fun release() {
        close()
        recorder?.release()
        recorder = null
        ioExecutor.shutdown()
    }

    // =======================================================================
    // Public controls (called from the UI thread)
    // =======================================================================

    fun setManual(newParams: ManualParams, newEvSteps: Int) {
        params = newParams
        evSteps = newEvSteps
        startRepeating()
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        startRepeating()
    }

    /**
     * Switches the session between photo and video. [plan] must come from [VideoProbe] for the
     * open camera. Returns false when the encoder could not be created.
     */
    fun setVideoMode(on: Boolean, plan: VideoPlan?): Boolean {
        if (!on) {
            if (!videoMode && recorder == null) return true
            closeSessionOnly()
            recorder?.release()
            recorder = null
            videoMode = false
            restartSession()
            return true
        }
        if (plan == null) return false
        closeSessionOnly()
        recorder?.release()
        recorder = null
        val r = VideoRecorder(context, plan, recorderListener)
        if (!r.prepare()) {
            videoMode = false
            restartSession()
            return false
        }
        r.start()
        recorder = r
        videoMode = true
        restartSession()
        return true
    }

    /** Starts or stops a clip. Only valid in video mode with a running session. */
    fun toggleRecording(): Boolean {
        val r = recorder ?: return false
        if (!videoMode) return false
        if (r.isRecording) {
            r.requestStop()
            return true
        }
        val surf = videoInputSurface() ?: return false
        if (!configuredSurfaces.contains(surf)) return false
        r.requestStart()
        return true
    }

    fun setCaptureFormat(newFormat: CaptureFormat) {
        if (format == newFormat) return
        format = newFormat
        restartSession()
    }

    fun setAnalysisEnabled(enabled: Boolean) {
        if (wantAnalysis == enabled) return
        wantAnalysis = enabled
        // Rebuilding the session would drop shots still in the queue: apply it once they are written.
        if (stillJobCount > 0) {
            restartDeferred = true
            afterQueueChange()
            return
        }
        restartSession()
    }

    /**
     * Tap to focus + meter. [u] and [v] are normalized (0..1) to the sensor-corrected
     * content the user sees (the viewfinder); they are mapped back to the raw sensor
     * frame here, where metering regions are defined.
     */
    /**
     * Locks AF and AE at the lens position the preview is using now, or unlocks.
     * Returns true when locked, false when unlocked, and null when locking is not
     * possible (manual focus already set, or the device has no AF-off mode).
     */
    fun toggleFocusLock(): Boolean? {
        val c = caps ?: return null
        if (focusLocked) {
            focusLocked = false
            lockedFocusDistance = null
            startRepeating()
            return false
        }
        val distance = lastFocusDistance
        if (params.focusDistance != null || distance == null || !c.afOffSupported) return null
        focusLocked = true
        lockedFocusDistance = distance
        startRepeating()
        return true
    }

    fun startMetering(u: Float, v: Float) {
        val c = caps ?: return
        val device = cameraDevice ?: return
        val rect = c.activeArray ?: return
        // A tap always releases a lock and meters the new point.
        if (focusLocked) {
            focusLocked = false
            lockedFocusDistance = null
        }
        val (bu, bv) = PreviewGeometry.contentToBuffer(
            u.coerceIn(0f, 1f), v.coerceIn(0f, 1f), c.sensorOrientation
        )
        val ux = bu.coerceIn(0f, 1f)
        val uy = bv.coerceIn(0f, 1f)
        val cx = rect.left + (ux * (rect.width() - 1)).toInt()
        val cy = rect.top + (uy * (rect.height() - 1)).toInt()
        val half = max(60, min(rect.width(), rect.height()) / 14)
        val regionRect = Rect(
            max(rect.left, cx - half),
            max(rect.top, cy - half),
            min(rect.right, cx + half),
            min(rect.bottom, cy + half)
        )
        if (regionRect.width() <= 0 || regionRect.height() <= 0) return
        val region = MeteringRectangle(regionRect, 1000)

        val manualFocus = params.focusDistance != null
        afRegions = if (!manualFocus && (c.afAutoSupported || c.afContinuousPictureSupported)) {
            arrayOf(region)
        } else {
            null
        }
        aeRegions = arrayOf(region)

        startRepeating()
        if (afRegions != null) triggerAutoFocus()
    }

    /**
     * Queues one still and returns true. Shots are sent to the sensor in order, at most
     * [MAX_IN_FLIGHT] at a time, and each one is written on a background thread, so the
     * preview never waits for a previous JPEG or DNG. Returns false when the queue is full
     * or the camera cannot take a still right now.
     */
    fun captureStill(): Boolean {
        if (videoMode) return rejectStill("Video mode: use record")
        val c = caps ?: return rejectStill("Camera not ready")
        if (cameraDevice == null || session == null) return rejectStill("Camera not ready")

        // Session fallback may have dropped one of the optional still streams.
        // Never submit a request targeting a surface that was not configured.
        val activeOutputs = configuredSurfaces
        val wantRaw = rawReader?.surface?.let { it in activeOutputs } == true
        val wantJpeg = jpegReader?.surface?.let { it in activeOutputs } == true
        if (!wantRaw && !wantJpeg) {
            return rejectStill("No still-capture output is available in this camera session")
        }

        // DNG = full sensor frame. JPEG = developed from the same RAW frame, so the
        // JPEG is never a re-encode of the ISP output. The ISP JPEG is used only when
        // the camera has no RAW at all.
        val saveDng = format != CaptureFormat.JPEG && wantRaw
        val saveJpg = format != CaptureFormat.RAW && (wantRaw || wantJpeg)
        if (!saveDng && !saveJpg) {
            return rejectStill("No output for this format in the current camera session")
        }
        val dngOrientation = PreviewGeometry.exifOrientationFor(jpegOrientationDegrees())
        val pending = PendingStill(
            wantRaw, wantJpeg, saveDng, saveJpg, c, dngOrientation,
            jpegOrientation = jpegOrientationDegrees(),
            aspectAtCapture = aspectRatio,
            natural = saveJpg && naturalLook,
            look = if (saveJpg) cameraLook else 0,
            lookPercent = cameraLookPercent
        )
        synchronized(stillLock) {
            if (stillJobs.size >= MAX_STILL_QUEUE) return false
            stillJobs.add(pending)
        }
        afterQueueChange()
        return true
    }

    /** Still jobs not yet written: waiting, in flight, or being saved. */
    val stillJobCount: Int get() = synchronized(stillLock) { stillJobs.size }

    private fun rejectStill(message: String): Boolean {
        postStillError(message)
        return false
    }

    /** Camera thread: sends queued shots to the sensor while fewer than [MAX_IN_FLIGHT] are in flight. */
    private fun pumpStills() {
        while (true) {
            var next: PendingStill? = null
            synchronized(stillLock) {
                if (stillJobs.count { it.submitted } < MAX_IN_FLIGHT) {
                    next = stillJobs.firstOrNull { !it.submitted }
                    next?.submitted = true
                }
            }
            val job = next ?: return
            submitStill(job)
        }
    }

    private fun submitStill(pending: PendingStill) {
        val device = cameraDevice
        val s = session
        if (device == null || s == null) {
            failStill(pending, "Camera not ready")
            return
        }
        // Long manual exposures legitimately take longer than the old fixed
        // 10-second watchdog. Include the expected exposure plus processing room.
        val expectedExposureMs = (params.exposureNs ?: lastMeteredExpNs)
            .coerceAtLeast(0L) / 1_000_000L
        val timeoutMs = (STILL_TIMEOUT_BASE_MS + expectedExposureMs + 5_000L)
            .coerceAtMost(STILL_TIMEOUT_MAX_MS)
        val watchdog = Runnable { failStill(pending, "Capture timeout") }
        pending.watchdog = watchdog
        mainHandler.postDelayed(watchdog, timeoutMs)

        try {
            s.capture(
                buildStillRequest(device, pending.wantRaw, pending.wantJpeg),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        attachResult(pending, result)
                    }

                    override fun onCaptureFailed(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        failure: CaptureFailure
                    ) {
                        failStill(pending, "Capture failed (${failure.reason})")
                    }
                },
                cameraHandler
            )
        } catch (e: Exception) {
            failStill(pending, "Capture error: ${e.message}")
        }
    }

    /** Tells the UI the queue size and lets the camera thread send the next shot or apply a deferred restart. */
    private fun afterQueueChange() {
        notifyQueueChanged()
        cameraHandler?.post {
            if (restartDeferred && stillJobCount == 0) {
                restartDeferred = false
                restartSession()
            } else {
                pumpStills()
            }
        }
    }

    private fun notifyQueueChanged() {
        val pending = stillJobCount
        mainHandler.post { listener.onStillQueueChanged(pending) }
    }

    // =======================================================================
    // CameraDevice / session management
    // =======================================================================

    private val deviceStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraDevice = camera
            val id = camera.id
            val read = try {
                val manager =
                    context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                CameraCapabilities.read(manager, id)
            } catch (e: Exception) {
                Log.e(TAG, "reading characteristics failed", e)
                null
            }
            if (read == null) {
                try {
                    camera.close()
                } catch (_: Exception) {
                }
                postError("Failed to read camera characteristics")
                return
            }
            caps = read
            mainHandler.post { listener.onCameraReady(read) }
            maybeStartSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            try {
                camera.close()
            } catch (_: Exception) {
            }
            if (cameraDevice === camera) cameraDevice = null
            postError("Camera disconnected")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            try {
                camera.close()
            } catch (_: Exception) {
            }
            if (cameraDevice === camera) cameraDevice = null
            postError(describeCameraError(error))
        }
    }

    /** Camera2 error codes in plain words. Code 1 is the usual one: another app holds the camera. */
    private fun describeCameraError(code: Int): String = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE ->
            "another app is using the camera. Close that app, then open CineRaw again."
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ->
            "too many cameras are open. Close other camera apps and try again."
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED ->
            "the camera is disabled by this phone's settings or policy."
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE ->
            "the camera device reported a fault. Restart the phone if it repeats."
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE ->
            "the camera service reported a fault. Restart the phone if it repeats."
        else -> "camera error code $code"
    }

    private fun ensureThreads() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("CineRawCamera").also { it.start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        if (imageThread == null) {
            imageThread = HandlerThread("CineRawImages").also { it.start() }
            imageHandler = Handler(imageThread!!.looper)
        }
    }

    private fun maybeStartSession() {
        val device = cameraDevice ?: return
        val c = caps ?: return
        val st = surfaceTexture ?: return
        val surf = previewSurface ?: return
        if (session != null) return

        val pSize = choosePreviewSize(c.previewSizes, sensorAspect(c))
        if (pSize == null) {
            postError("No supported preview size")
            return
        }
        previewSize = pSize
        try {
            st.setDefaultBufferSize(pSize.width, pSize.height)
        } catch (_: Exception) {
        }

        setupReaders(c, pSize)

        val rec = recorder
        if (videoMode && rec != null) {
            val input = if (rec.plan.source == VideoSource.P010) {
                ensureP010Reader(rec.plan)
            } else {
                rec.inputSurface
            }
            if (input != null) {
                attemptVideoSession(device, surf, input, rec.plan)
                return
            }
        }

        val candidates = buildCandidates(surf, c)
        attemptSession(device, candidates, 0)
    }

    private fun restartSession() {
        closeSessionOnly()
        maybeStartSession()
    }

    private fun closeSessionOnly() {
        sessionGen++
        val s = session
        session = null
        analysisActive = false
        configuredSurfaces = emptySet()
        try {
            s?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            s?.close()
        } catch (_: Exception) {
        }
    }

    private fun closeReaders() {
        try {
            p010Reader?.close()
        } catch (_: Exception) {
        }
        p010Reader = null
        try {
            rawReader?.close()
        } catch (_: Exception) {
        }
        try {
            jpegReader?.close()
        } catch (_: Exception) {
        }
        try {
            analysisReader?.close()
        } catch (_: Exception) {
        }
        rawReader = null
        jpegReader = null
        analysisReader = null
    }

    private fun setupReaders(c: CameraCapabilities, pSize: Size) {
        // RAW is the source of every still (DNG and developed JPEG), so it is needed in
        // all modes. The ISP JPEG stream is only a fallback for cameras without RAW.
        val needRaw = c.hasRaw && c.rawSize != null
        val needJpeg = !needRaw && c.jpegSize != null
        val needAnalysis = wantAnalysis

        // RAW reader
        if (needRaw) {
            val s = c.rawSize!!
            val existing = rawReader
            if (existing == null || existing.width != s.width || existing.height != s.height) {
                try {
                    existing?.close()
                } catch (_: Exception) {
                }
                rawReader = ImageReader.newInstance(s.width, s.height, ImageFormatCompat.RAW, 3)
                    .also { r ->
                        r.setOnImageAvailableListener({ reader -> onRawImage(reader) }, imageHandler)
                    }
            }
        } else {
            try {
                rawReader?.close()
            } catch (_: Exception) {
            }
            rawReader = null
        }

        // JPEG reader
        if (needJpeg && c.jpegSize != null) {
            val s = c.jpegSize!!
            val existing = jpegReader
            if (existing == null || existing.width != s.width || existing.height != s.height) {
                try {
                    existing?.close()
                } catch (_: Exception) {
                }
                jpegReader = ImageReader.newInstance(s.width, s.height, ImageFormatCompat.JPEG, 3)
                    .also { r ->
                        r.setOnImageAvailableListener({ reader -> onJpegImage(reader) }, imageHandler)
                    }
            }
        } else {
            try {
                jpegReader?.close()
            } catch (_: Exception) {
            }
            jpegReader = null
        }

        // Analysis reader (histogram / focus peaking)
        if (needAnalysis) {
            val aSize = chooseAnalysisSize(c.yuvSizes, pSize)
            val existing = analysisReader
            if (aSize != null && (existing == null || existing.width != aSize.width || existing.height != aSize.height)) {
                try {
                    existing?.close()
                } catch (_: Exception) {
                }
                analysisReader =
                    ImageReader.newInstance(aSize.width, aSize.height, ImageFormatCompat.YUV, 3)
                        .also { r ->
                            r.setOnImageAvailableListener(
                                { reader -> onAnalysisImage(reader) },
                                imageHandler
                            )
                        }
                analysisSize = aSize
            } else if (aSize == null) {
                try {
                    existing?.close()
                } catch (_: Exception) {
                }
                analysisReader = null
                analysisSize = null
            }
        } else {
            try {
                analysisReader?.close()
            } catch (_: Exception) {
            }
            analysisReader = null
            analysisSize = null
        }
    }

    private fun buildCandidates(preview: Surface, c: CameraCapabilities): List<List<Surface>> {
        val raw = rawReader?.surface
        val jpeg = jpegReader?.surface
        val analysis = analysisReader?.surface
        val full = buildList {
            add(preview)
            raw?.let { add(it) }
            jpeg?.let { add(it) }
            analysis?.let { add(it) }
        }
        val out = LinkedHashSet<List<Surface>>()
        out += full
        if (analysis != null) {
            // Keep the histogram / peaking stream in as many fallbacks as possible
            // before giving it up; many devices reject the 4-output combination but
            // accept a 3-output one.
            if (raw != null && jpeg != null) {
                out += listOf(preview, raw, jpeg, analysis)
                out += listOf(preview, raw, analysis)
                out += listOf(preview, jpeg, analysis)
            } else if (raw != null) {
                out += listOf(preview, raw, analysis)
            } else if (jpeg != null) {
                out += listOf(preview, jpeg, analysis)
            }
            out += listOf(preview, analysis)
            out += full.filter { it != analysis }
        }
        if (raw != null && jpeg != null) {
            out += listOf(preview, raw, jpeg)
            out += listOf(preview, raw)
            out += listOf(preview, jpeg)
        } else if (raw != null) {
            out += listOf(preview, raw)
        } else if (jpeg != null) {
            out += listOf(preview, jpeg)
        }
        out += listOf(preview)
        return out.toList()
    }

    private fun attemptSession(
        device: CameraDevice,
        candidates: List<List<Surface>>,
        index: Int
    ) {
        if (index >= candidates.size) {
            postError("Unable to configure a camera session")
            return
        }
        val outputs = candidates[index]
        val gen = ++sessionGen
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != sessionGen || cameraDevice !== device) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                session = s
                configuredSurfaces = outputs.toSet()
                analysisActive =
                    analysisReader != null && outputs.contains(analysisReader!!.surface)
                startRepeating()
                val ps = previewSize ?: return
                val aSize = if (analysisActive) analysisSize else null
                val vf = viewfinderFor(ps, aSize)
                mainHandler.post { listener.onPreviewStarted(ps, aSize, vf) }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
                if (gen != sessionGen) return
                Log.w(TAG, "session failed with ${outputs.size} outputs; trying fallback")
                attemptSession(device, candidates, index + 1)
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= 28) {
                val configs = outputs.map { OutputConfiguration(it) }
                val executor = java.util.concurrent.Executor { r ->
                    val h = cameraHandler
                    if (h != null) h.post(r) else r.run()
                }
                val sc = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, configs, executor, callback
                )
                device.createCaptureSession(sc)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(outputs, callback, cameraHandler)
            }
        } catch (e: CameraAccessException) {
            Log.w(TAG, "createCaptureSession failed: $e")
            attemptSession(device, candidates, index + 1)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "createCaptureSession rejected outputs: $e")
            attemptSession(device, candidates, index + 1)
        }
    }

    // =======================================================================
    // Request building
    // =======================================================================

    /** Display rotation for the viewfinder, overlays and still orientation. */
    private fun deviceRotation(): Int = displayRotationProvider()

    /**
     * Rebuilds the viewfinder geometry after the window rotates (called from the activity's
     * onConfigurationChanged). Posts the same geometry the preview uses on start.
     */
    fun refreshGeometry() {
        val ps = previewSize ?: return
        if (session == null) return
        val aSize = if (analysisActive) analysisSize else null
        val vf = viewfinderFor(ps, aSize)
        mainHandler.post { listener.onPreviewStarted(ps, aSize, vf) }
    }

    /** Layout + rotation for the viewfinder and the peaking overlay. */
    private fun viewfinderFor(ps: Size, aSize: Size?): PreviewGeometry.Viewfinder {
        val sensor = caps?.sensorOrientation ?: 90
        val display = deviceRotation()
        val (cw, ch) = PreviewGeometry.contentSize(ps.width, ps.height, sensor)
        val a = aSize ?: ps
        return PreviewGeometry.Viewfinder(
            contentWidth = cw,
            contentHeight = ch,
            viewRotation = PreviewGeometry.viewRotationDegrees(display),
            analysisWidth = a.width,
            analysisHeight = a.height,
            overlayRotation = PreviewGeometry.overlayRotationDegrees(sensor, display),
            squeezeOnContentWidth = !PreviewGeometry.isQuarterTurn(sensor),
        )
    }

    private fun jpegOrientationDegrees(): Int {
        val c = caps ?: return 0
        return PreviewGeometry.jpegOrientation(c.sensorOrientation, c.lensFacing, deviceRotation())
    }

    private fun zoomCrop(active: Rect, zoom: Float): Rect {
        val maxZoom = (caps?.maxDigitalZoom ?: 1f).coerceAtLeast(1f)
        val z = zoom.coerceIn(1f, maxZoom)
        val w = max(1, (active.width() / z).toInt())
        val h = max(1, (active.height() / z).toInt())
        val left = (active.centerX() - w / 2).coerceIn(active.left, active.right - w)
        val top = (active.centerY() - h / 2).coerceIn(active.top, active.bottom - h)
        return Rect(left, top, left + w, top + h)
    }

    private fun clampGain(g: Float): Float = g.coerceIn(0.25f, 4f)

    /** Applies manual/auto parameters to any request builder. */
    private fun applyParamsTo(b: CaptureRequest.Builder) {
        val c = caps ?: return
        val p = params

        // --- exposure ---
        val manualExposure = p.iso != null || p.exposureNs != null
        if (manualExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoRange = c.isoRange
            val expRange = c.expRange
            val iso = (p.iso ?: lastMeteredIso).let {
                if (isoRange != null) it.coerceIn(isoRange.lower, isoRange.upper) else it
            }
            val exp = (p.exposureNs ?: lastMeteredExpNs).let {
                if (expRange != null) it.coerceIn(expRange.lower, expRange.upper) else it
            }
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            val frameDur = maxOf(exp, c.minFrameDurationNs ?: 0L)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
            b.set(CaptureRequest.CONTROL_AE_LOCK, focusLocked)
        }

        // --- white balance + tint ---
        // Kelvin sets the illuminant compensation (neutral at 6500K); tint scales green
        // against red/blue. Both go through the same gains, so they combine cleanly.
        val kelvin = p.wbKelvin
        val manualKelvin = kelvin != null && c.supportsManualWb
        if (manualKelvin || p.tint != 0) {
            try {
                val shift = if (manualKelvin) {
                    NativeBridge.kelvinToGains(kelvin!!.toFloat())
                } else {
                    floatArrayOf(1f, 1f, 1f, 1f)
                }
                val (rbTint, gTint) = ManualPresets.tintMultipliers(p.tint)
                val base = awbGains
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                b.set(
                    CaptureRequest.COLOR_CORRECTION_MODE,
                    CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                )
                b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, awbCcm ?: IDENTITY_CCM)
                b.set(
                    CaptureRequest.COLOR_CORRECTION_GAINS,
                    RggbChannelVector(
                        clampGain((base?.red ?: 1f) * shift[0] * rbTint),
                        clampGain((base?.greenEven ?: 1f) * gTint),
                        clampGain((base?.greenOdd ?: 1f) * gTint),
                        clampGain((base?.blue ?: 1f) * shift[3] * rbTint)
                    )
                )
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "manual WB rejected, falling back to AWB: $e")
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            }
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        // --- focus ---
        val focus = p.focusDistance
        val lockedDistance = lockedFocusDistance
        if (focus != null && c.supportsManualFocus) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
        } else if (focusLocked && lockedDistance != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedDistance)
        } else {
            when {
                c.afAutoSupported ->
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                c.afContinuousPictureSupported ->
                    b.set(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
            }
            afRegions?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, it) }
        }
        aeRegions?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }

        // --- zoom ---
        c.activeArray?.let { active ->
            b.set(CaptureRequest.SCALER_CROP_REGION, zoomCrop(active, p.zoom))
        }

        // --- torch ---
        if (torchOn && c.flashAvailable) {
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        } else {
            b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }
    }

    /** Video request: preview plus encoder, fixed frame rate, no still-only settings. */
    private fun buildVideoRequest(device: CameraDevice): CaptureRequest {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        previewSurface?.let { b.addTarget(it) }
        videoInputSurface()?.let { b.addTarget(it) }
        applyParamsTo(b)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        recorder?.plan?.let { p ->
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(p.aeLower, p.aeUpper))
        }
        return b.build()
    }

    /**
     * Session for video: preview plus the video input (encoder Surface, or the P010 reader).
     * If the camera refuses the session, recording falls back to HEVC 8-bit and the user is told.
     */
    private fun attemptVideoSession(
        device: CameraDevice,
        preview: Surface,
        input: Surface,
        plan: VideoPlan
    ) {
        val gen = ++sessionGen
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != sessionGen || cameraDevice !== device) {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                    return
                }
                session = s
                configuredSurfaces = setOf(preview, input)
                analysisActive = false
                startRepeating()
                val ps = previewSize ?: return
                val vf = viewfinderFor(ps, null)
                mainHandler.post { listener.onPreviewStarted(ps, null, vf) }
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                try {
                    s.close()
                } catch (_: Exception) {
                }
                if (gen != sessionGen) return
                Log.w(TAG, "video session refused (source=${plan.source})")
                videoSessionRefused(plan)
            }
        }
        try {
            val previewOut = OutputConfiguration(preview)
            val inputOut = OutputConfiguration(input)
            val executor = java.util.concurrent.Executor { r ->
                val h = cameraHandler
                if (h != null) h.post(r) else r.run()
            }
            val sc = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(previewOut, inputOut),
                executor,
                callback
            )
            device.createCaptureSession(sc)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "video session failed: $e")
            videoSessionRefused(plan)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "video session rejected outputs: $e")
            videoSessionRefused(plan)
        }
    }

    private fun videoSessionRefused(plan: VideoPlan) {
        if (plan.codec == VideoCodec.HEVC && !plan.tenBit && plan.source == VideoSource.DIRECT) {
            postError("Video session could not start")
            return
        }
        // The camera refused the 10-bit route. Rebuild as HEVC 8-bit so recording still works.
        recorder?.release()
        recorder = null
        try {
            p010Reader?.close()
        } catch (_: Exception) {
        }
        p010Reader = null
        val fallback = plan.copy(
            codec = VideoCodec.HEVC,
            tenBit = false,
            encoderName = if (plan.codec == VideoCodec.HEVC) plan.encoderName else "",
            source = VideoSource.DIRECT,
            colour = VideoColour.REC709,
            // The 8-bit fallback was not checked with the encoder's own settings, so none are carried over.
            bitrateMode = EncoderVariants.UNSET,
            level = 0,
            note = "The camera refused 10-bit output, so this clip is HEVC 8-bit."
        )
        val r = VideoRecorder(context, fallback, recorderListener)
        if (!r.prepare()) {
            videoMode = false
            postError("Video encoder could not start")
            return
        }
        r.start()
        recorder = r
        mainHandler.post {
            listener.onVideoNote("The camera refused 10-bit output. Recording HEVC 8-bit.")
        }
        restartSession()
    }

    private fun buildPreviewRequest(device: CameraDevice): CaptureRequest {
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        previewSurface?.let { b.addTarget(it) }
        // Histogram / focus peaking read frames from the analysis stream. Without
        // this target the reader never receives an image, which is why both
        // overlays showed nothing. Only add it when the session really has it.
        analysisReader?.surface?.let { surf ->
            if (configuredSurfaces.contains(surf)) b.addTarget(surf)
        }
        applyParamsTo(b)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        return b.build()
    }

    private fun buildStillRequest(
        device: CameraDevice, wantRaw: Boolean, wantJpeg: Boolean
    ): CaptureRequest {
        val c = caps!!
        val b = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        if (wantRaw) rawReader?.surface?.let { surface ->
            b.addTarget(surface)
            if (c.lensShadingAvailable) {
                b.set(
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                    CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON
                )
            }
        }
        val jpegTarget = if (wantJpeg) jpegReader?.surface else null
        if (jpegTarget != null) {
            b.addTarget(jpegTarget)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientationDegrees())
            // Pass the sensor JPEG through untouched at the highest quality the
            // Camera2 API exposes; RawSaver writes these bytes directly.
            b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            b.set(CaptureRequest.JPEG_THUMBNAIL_QUALITY, 100.toByte())
            c.characteristics.get(CameraCharacteristics.JPEG_AVAILABLE_THUMBNAIL_SIZES)
                ?.maxByOrNull { it.width.toLong() * it.height }
                ?.let { b.set(CaptureRequest.JPEG_THUMBNAIL_SIZE, it) }
        }
        applyParamsTo(b)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        return b.build()
    }

    private fun startRepeating() {
        val s = session ?: return
        val device = cameraDevice ?: return
        val request = if (videoMode) buildVideoRequest(device) else buildPreviewRequest(device)
        try {
            s.setRepeatingRequest(request, previewCallback, cameraHandler)
        } catch (e: Exception) {
            Log.w(TAG, "setRepeatingRequest failed: $e")
        }
    }

    private fun triggerAutoFocus() {
        val device = cameraDevice ?: return
        try {
            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            previewSurface?.let { b.addTarget(it) }
            applyParamsTo(b)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            val activeSession = session ?: return
            activeSession.capture(
                b.build(),
                object : CameraCaptureSession.CaptureCallback() {},
                cameraHandler
            )
        } catch (e: Exception) {
            Log.w(TAG, "AF trigger failed: $e")
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastMeteredIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastMeteredExpNs = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            if (request.get(CaptureRequest.CONTROL_AWB_MODE) ==
                CaptureRequest.CONTROL_AWB_MODE_AUTO
            ) {
                result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { awbCcm = it }
                result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { awbGains = it }
            }
            val c = caps ?: return
            mainHandler.post { listener.onResult(result, c) }
        }

        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            Log.w(TAG, "preview frame failed: ${failure.reason}")
        }
    }

    // =======================================================================
    // ImageReader callbacks (image thread)
    // =======================================================================

    private fun onRawImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        val ts = image.timestamp
        val owner = synchronized(stillLock) {
            val job = stillJobs.firstOrNull {
                it.wantRaw && it.rawImage == null && !it.dispatched.get() &&
                    it.result?.let { r -> sameFrame(r, ts) } == true
            }
            if (job != null) {
                job.rawImage = image
            } else if (stillJobs.isEmpty()) {
                image.closeQuietly()
            } else {
                // The frame arrived before its result: hold it until the result names it.
                orphanRaw.add(ts to image)
                while (orphanRaw.size > MAX_ORPHANS) orphanRaw.removeAt(0).second.closeQuietly()
                pruneOrphansLocked()
            }
            job
        }
        owner?.let { tryDispatch(it) }
    }

    private fun onJpegImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        val ts = image.timestamp
        // Copy the ISP JPEG out at once, so the reader slot is free for the next shot.
        val bytes = try {
            val buffer = image.planes[0].buffer
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            image.closeQuietly()
        }
        val owner = synchronized(stillLock) {
            val job = stillJobs.firstOrNull {
                it.wantJpeg && it.jpegBytes == null && !it.dispatched.get() &&
                    it.result?.let { r -> sameFrame(r, ts) } == true
            }
            if (job != null) {
                job.jpegBytes = bytes
            } else if (stillJobs.isNotEmpty()) {
                orphanJpeg.add(ts to bytes)
                while (orphanJpeg.size > MAX_ORPHANS) orphanJpeg.removeAt(0)
                pruneOrphansLocked()
            }
            job
        }
        owner?.let { tryDispatch(it) }
    }

    private fun onAnalysisImage(reader: ImageReader) {
        if (!analysisActive) {
            val dropped = try {
                reader.acquireLatestImage()
            } catch (_: Exception) {
                null
            }
            try {
                dropped?.close()
            } catch (_: Exception) {
            }
            return
        }
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val planes = image.planes
            if (planes.size >= 3) {
                val y = planes[0]
                val u = planes[1]
                val v = planes[2]
                val histogramOn = histogramEnabled
                val peakingOn = peakingEnabled
                val now = android.os.SystemClock.elapsedRealtime()

                if (histogramOn && now - lastHistogramAt >= 100) {
                    lastHistogramAt = now
                    val hist = NativeBridge.computeHistogram(
                        y.buffer, y.rowStride,
                        u.buffer, u.rowStride, u.pixelStride,
                        v.buffer, v.rowStride, v.pixelStride,
                        image.width, image.height
                    )
                    mainHandler.post { histogramListener?.invoke(hist) }
                }

                if (zebraEnabled && now - lastZebraAt >= 66) {
                    lastZebraAt = now
                    val zb = nextZebraBitmap(image.width, image.height)
                    if (zb != null) {
                        NativeBridge.computeZebra(
                            y.buffer, y.rowStride,
                            image.width, image.height,
                            ZEBRA_THRESHOLD, zebraArgb, zb
                        )
                        mainHandler.post { zebraListener?.invoke(zb) }
                    }
                }

                if (scopeMode != 0 && now - lastScopeAt >= 100) {
                    lastScopeAt = now
                    val sb = scopePool.next(if (scopeMode == 3) 256 else 384, 256)
                    if (sb != null) {
                        if (scopeMode == 3) {
                            NativeBridge.computeVectorscope(
                                y.buffer, y.rowStride, u.buffer, u.rowStride, u.pixelStride,
                                v.buffer, v.rowStride, v.pixelStride, image.width, image.height, sb
                            )
                        } else {
                            NativeBridge.computeWaveform(
                                y.buffer, y.rowStride, u.buffer, u.rowStride, u.pixelStride,
                                v.buffer, v.rowStride, v.pixelStride, image.width, image.height,
                                scopeMode == 2, sb
                            )
                        }
                        mainHandler.post { scopeListener?.invoke(sb) }
                    }
                }

                if (falseColourEnabled && now - lastFalseAt >= 66) {
                    lastFalseAt = now
                    val fb = falsePool.next(image.width, image.height)
                    if (fb != null) {
                        NativeBridge.computeFalseColor(
                            y.buffer, y.rowStride, image.width, image.height, fb
                        )
                        mainHandler.post { falseListener?.invoke(fb) }
                    }
                }

                if (peakingOn && now - lastPeakingAt >= 66) {
                    lastPeakingAt = now
                    val bmp = nextPeakingBitmap(image.width, image.height)
                    if (bmp != null) {
                        NativeBridge.computeFocusPeaking(
                            y.buffer, y.rowStride,
                            image.width, image.height,
                            peakingPermille,
                            peakingArgb,
                            bmp
                        )
                        mainHandler.post { peakingListener?.invoke(bmp) }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "analysis failed: $e")
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    // Analysis configuration set by the activity.
    @Volatile var histogramEnabled = false
    @Volatile var peakingEnabled = false
    /** Share of edge pixels marked by focus peaking, in 1/1000 (30 = 3%). */
    @Volatile var peakingPermille = 30
    /** Peaking colour as an Android ARGB int (0xAARRGGBB). */
    @Volatile var peakingArgb: Int = 0xFFFFEB3B.toInt()

    /** Display aspect ratio (width / height) for the saved JPEG; 0 keeps the full frame. */
    @Volatile var aspectRatio: Float = 0f

    var histogramListener: ((IntArray) -> Unit)? = null
    var peakingListener: ((Bitmap) -> Unit)? = null
    var zebraListener: ((Bitmap) -> Unit)? = null

    /** Zebra stripes on the analysis frame. Needs the analysis stream. */
    @Volatile var zebraEnabled = false
    /** Stripe colour, ARGB. */
    @Volatile var zebraArgb: Int = 0xCCFF5252.toInt()
    private var lastZebraAt = 0L
    private val zebraBitmaps = arrayOfNulls<Bitmap>(2)
    private var zebraIndex = 0

    private fun nextZebraBitmap(w: Int, h: Int): Bitmap? {
        zebraIndex = 1 - zebraIndex
        val existing = zebraBitmaps[zebraIndex]
        if (existing != null && existing.width == w && existing.height == h) return existing
        val fresh = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            Log.w(TAG, "zebra bitmap alloc failed: $e")
            null
        }
        zebraBitmaps[zebraIndex] = fresh
        return fresh
    }

    /** Waveform (1), RGB parade (2) or vectorscope (3) on the analysis frame; 0 is off. */
    @Volatile var scopeMode = 0
    /** False colour exposure map over the analysis frame. */
    @Volatile var falseColourEnabled = false
    var scopeListener: ((Bitmap) -> Unit)? = null
    var falseListener: ((Bitmap) -> Unit)? = null
    private var lastScopeAt = 0L
    private var lastFalseAt = 0L
    private val scopePool = BitmapPool()
    private val falsePool = BitmapPool()

    private var lastHistogramAt = 0L
    private var lastPeakingAt = 0L

    // Two overlay bitmaps used alternately: the UI draws one while native code
    // writes the other, so the overlay never shows a half-written frame. They are
    // dropped (not recycled) on a size change, because the UI may still hold them.
    private val peakingBitmaps = arrayOfNulls<Bitmap>(2)
    private var peakingIndex = 0

    private fun nextPeakingBitmap(w: Int, h: Int): Bitmap? {
        peakingIndex = 1 - peakingIndex
        val existing = peakingBitmaps[peakingIndex]
        if (existing != null && existing.width == w && existing.height == h) return existing
        val fresh = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: OutOfMemoryError) {
            null
        }
        peakingBitmaps[peakingIndex] = fresh
        return fresh
    }

    // =======================================================================
    // Still capture pipeline
    // =======================================================================

    /** Pairs a capture result with the frames that arrived before it, by sensor timestamp. */
    private fun attachResult(p: PendingStill, result: TotalCaptureResult) {
        synchronized(stillLock) {
            if (p.dispatched.get()) return
            p.result = result
            if (p.wantRaw && p.rawImage == null) {
                val i = orphanRaw.indexOfFirst { sameFrame(result, it.first) }
                if (i >= 0) p.rawImage = orphanRaw.removeAt(i).second
            }
            if (p.wantJpeg && p.jpegBytes == null) {
                val i = orphanJpeg.indexOfFirst { sameFrame(result, it.first) }
                if (i >= 0) p.jpegBytes = orphanJpeg.removeAt(i).second
            }
        }
        tryDispatch(p)
    }

    /** True when the result belongs to the frame stamped [ts]. A result without a timestamp matches any frame. */
    private fun sameFrame(result: TotalCaptureResult, ts: Long): Boolean {
        val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return true
        return sensorTs == ts
    }

    /**
     * Closes stray frames once no job is waiting for its result. They would otherwise keep
     * ImageReader slots occupied. Call with [stillLock] held.
     */
    private fun pruneOrphansLocked() {
        if (stillJobs.any { it.submitted && it.result == null && !it.dispatched.get() }) return
        orphanRaw.forEach { it.second.closeQuietly() }
        orphanRaw.clear()
        orphanJpeg.clear()
    }

    private fun tryDispatch(p: PendingStill) {
        synchronized(stillLock) {
            if (p.dispatched.get() || p.result == null) return
            if (p.wantRaw && p.rawImage == null) return
            if (p.wantJpeg && p.jpegBytes == null) return
            if (!p.dispatched.compareAndSet(false, true)) return
        }
        p.watchdog?.let { mainHandler.removeCallbacks(it) }
        ioExecutor.execute {
            try {
                saveStill(p)
            } catch (e: Exception) {
                Log.e(TAG, "saving still failed", e)
                mainHandler.post { listener.onStillError(e.message ?: "Save failed") }
            } finally {
                finishStill(p)
            }
        }
    }

    /** A job has been written (or failed while saving): drop it from the queue. */
    private fun finishStill(p: PendingStill) {
        synchronized(stillLock) {
            stillJobs.remove(p)
            pruneOrphansLocked()
        }
        afterQueueChange()
    }

    private fun failStill(p: PendingStill, message: String, notify: Boolean = true) {
        synchronized(stillLock) {
            if (!p.dispatched.compareAndSet(false, true)) return
            stillJobs.remove(p)
            p.rawImage?.closeQuietly()
            p.rawImage = null
            pruneOrphansLocked()
        }
        p.watchdog?.let { mainHandler.removeCallbacks(it) }
        if (notify) {
            mainHandler.post { listener.onStillError(message) }
        }
        afterQueueChange()
    }

    /** Fails every job that has not started saving, and frees any stray frames. */
    private fun failAllStills(message: String) {
        val jobs = synchronized(stillLock) { stillJobs.toList() }
        jobs.forEach { failStill(it, message, notify = false) }
        synchronized(stillLock) {
            orphanRaw.forEach { it.second.closeQuietly() }
            orphanRaw.clear()
            orphanJpeg.clear()
        }
    }

    private fun saveStill(p: PendingStill) {
        val raw = p.rawImage
        var thumb: Bitmap? = null
        var saved: RawSaver.SavedFile? = null
        var savedRaw = false

        try {
            // 1) JPEG. Developed from the full RAW frame (crop and rotation are done in
            //    native code, one encode). The ISP JPEG is used only without RAW.
            var jpegOut: ByteArray? = null
            var jpegUpright = false
            if (p.saveJpg) {
                if (raw != null) {
                    jpegOut = developJpeg(raw, p)
                    jpegUpright = jpegOut != null
                }
                val isp = p.jpegBytes
                if (jpegOut == null && isp != null) {
                    jpegOut = cropJpegToRatio(isp, p.aspectAtCapture, p.jpegOrientation)
                    jpegUpright = jpegOut !== isp
                }
            }

            // On-screen thumbnail from the saved JPEG, shown upright.
            if (jpegOut != null) {
                thumb = decodeJpegThumb(jpegOut)?.let {
                    if (jpegUpright) it else rotateUpright(it, p.jpegOrientation)
                }
            }
            if (thumb == null && raw != null) {
                thumb = makeRawThumb(raw, p.caps, p.result, p.natural, p.look, p.lookPercent)?.let {
                    rotateUpright(it, p.jpegOrientation)
                }
            }

            if (p.saveJpg && jpegOut != null) {
                val bytes = if (jpegUpright) embedExif(jpegOut, p) else jpegOut
                saved = RawSaver.saveJpeg(context, bytes)
            }
            if (p.saveDng && raw != null) {
                // The DNG thumbnail stays in sensor orientation: the DNG's own Orientation tag
                // rotates it on display, so it must not be pre-rotated here.
                val dngThumb = makeRawThumb(raw, p.caps, p.result, natural = false, look = 0, lookPercent = 100)?.takeIf {
                    it.width <= android.hardware.camera2.DngCreator.MAX_THUMBNAIL_DIMENSION &&
                        it.height <= android.hardware.camera2.DngCreator.MAX_THUMBNAIL_DIMENSION
                }
                // The DNG is never cropped: the full sensor frame is written.
                saved = RawSaver.saveDng(
                    context, raw, p.result!!, p.caps, p.exifOrientation, dngThumb
                )
                savedRaw = true
            }

            val out = saved ?: error("No output produced")
            mainHandler.post {
                listener.onStillSaved(out.uri, out.name, thumb, savedRaw)
            }
        } finally {
            // Even an I/O/DngCreator failure must release the ImageReader slot;
            // otherwise later RAW shots can stall at maxImages.
            try {
                raw?.close()
            } catch (_: Exception) {
            }
            p.rawImage = null
        }
    }

    /**
     * Develops the full RAW frame into the saved JPEG. The crop is the chosen ratio,
     * centred, measured in sensor pixels (a portrait orientation swaps the ratio, because
     * the sensor is landscape). Returns null when the frame cannot be developed.
     */
    private fun developJpeg(raw: Image, p: PendingStill): ByteArray? {
        val c = p.caps
        if (c.cfa !in 0..3) return null
        val w = raw.width
        val h = raw.height
        val plane = raw.planes[0]
        val quarter = PreviewGeometry.isQuarterTurn(p.jpegOrientation)
        val ratio = p.aspectAtCapture
        val sensorRatio = when {
            ratio <= 0f -> 0f
            quarter -> 1f / ratio
            else -> ratio
        }
        val crop = if (sensorRatio <= 0f) Rect(0, 0, w, h)
        else AspectRatios.centredCrop(w, h, sensorRatio)
        val (gains, ccm) = colourArrays(p.result)
        return try {
            NativeBridge.developJpeg(
                plane.buffer, plane.rowStride, plane.pixelStride,
                w, h, c.cfa, c.blackLevels, c.whiteLevel, gains, ccm,
                crop.left, crop.top, crop.width(), crop.height(),
                p.jpegOrientation, DEVELOP_JPEG_QUALITY, p.natural, p.look, p.lookPercent
            )
        } catch (e: Exception) {
            Log.w(TAG, "RAW develop failed: $e")
            null
        }
    }

    /**
     * Adds basic EXIF to the developed JPEG: camera, time, orientation (already upright),
     * sensitivity, exposure, aperture and focal length. Returns the original bytes if the
     * EXIF write fails, so the photo is never lost.
     */
    private fun embedExif(jpeg: ByteArray, p: PendingStill): ByteArray {
        val file = File(context.cacheDir, "exif_${System.nanoTime()}.jpg")
        return try {
            file.writeBytes(jpeg)
            val exif = android.media.ExifInterface(file.absolutePath)
            val now = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date())
            exif.setAttribute(android.media.ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            exif.setAttribute(android.media.ExifInterface.TAG_MODEL, Build.MODEL)
            exif.setAttribute(android.media.ExifInterface.TAG_SOFTWARE, "CineRaw")
            exif.setAttribute(android.media.ExifInterface.TAG_DATETIME, now)
            exif.setAttribute(
                android.media.ExifInterface.TAG_ORIENTATION,
                android.media.ExifInterface.ORIENTATION_NORMAL.toString()
            )
            p.result?.let { r ->
                r.get(CaptureResult.SENSOR_SENSITIVITY)?.let {
                    // android.media.ExifInterface has no constant for this EXIF tag.
                    exif.setAttribute("ISOSpeedRatings", it.toString())
                }
                r.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { ns ->
                    if (ns > 0L) {
                        val text = if (ns >= 1_000_000_000L) {
                            String.format(java.util.Locale.US, "%.1f", ns / 1e9)
                        } else {
                            "1/${Math.round(1e9 / ns)}"
                        }
                        exif.setAttribute(android.media.ExifInterface.TAG_EXPOSURE_TIME, text)
                    }
                }
                r.get(CaptureResult.LENS_APERTURE)?.let {
                    exif.setAttribute(
                        android.media.ExifInterface.TAG_F_NUMBER,
                        String.format(java.util.Locale.US, "%.1f", it)
                    )
                }
                r.get(CaptureResult.LENS_FOCAL_LENGTH)?.let {
                    exif.setAttribute(
                        android.media.ExifInterface.TAG_FOCAL_LENGTH,
                        String.format(java.util.Locale.US, "%.2f", it)
                    )
                }
            }
            exif.saveAttributes()
            file.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "EXIF write skipped: $e")
            jpeg
        } finally {
            file.delete()
        }
    }

    /**
     * Fallback only (camera without RAW): crops the ISP JPEG to the chosen display ratio.
     * The stored pixels are in sensor orientation, so a quarter-turn JPEG orientation
     * swaps the ratio. This re-encodes the ISP JPEG once at quality 100.
     */
    private fun cropJpegToRatio(bytes: ByteArray, displayRatio: Float, jpegOrientation: Int): ByteArray {
        if (displayRatio <= 0f) return bytes
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return bytes

            val quarter = PreviewGeometry.isQuarterTurn(jpegOrientation)
            val pixelRatio = if (quarter) 1f / displayRatio else displayRatio
            val rect = AspectRatios.centredCrop(w, h, pixelRatio)
            if (rect.width() >= w && rect.height() >= h) return bytes

            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
                ?: return bytes
            val region = decoder.decodeRegion(rect, BitmapFactory.Options())
            decoder.recycle()
            if (region == null) return bytes
            // Re-encoding drops the EXIF orientation tag, so turn the pixels upright here.
            // Otherwise the landscape crop is stored sideways and opens as portrait.
            val upright = if (jpegOrientation in setOf(90, 180, 270)) {
                val m = Matrix().apply { postRotate(jpegOrientation.toFloat()) }
                Bitmap.createBitmap(region, 0, 0, region.width, region.height, m, true)
                    .also { if (it !== region) region.recycle() }
            } else {
                region
            }
            val out = ByteArrayOutputStream(bytes.size / 2)
            upright.compress(Bitmap.CompressFormat.JPEG, 100, out)
            upright.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "aspect crop failed, keeping full frame: $e")
            bytes
        }
    }

    /** Turns sensor-oriented pixels upright for the on-screen thumbnail. */
    private fun rotateUpright(bmp: Bitmap, degrees: Int): Bitmap {
        if (degrees !in setOf(90, 180, 270)) return bmp
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private fun decodeJpegThumb(bytes: ByteArray): Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 256 || opts.outHeight / sample > 256) {
            sample *= 2
        }
        BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    } catch (e: Exception) {
        Log.w(TAG, "jpeg thumb decode failed: $e")
        null
    }

    /**
     * Gains and colour matrix of the capture, as the native thumbnail expects them:
     * gains = [R, Gb, Gr, B], ccm = 9 floats row-major. Identity when unknown.
     */
    private fun colourArrays(result: TotalCaptureResult?): Pair<FloatArray, FloatArray> {
        val g = result?.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gains = if (g != null) {
            floatArrayOf(g.red, g.greenEven, g.greenOdd, g.blue)
        } else {
            floatArrayOf(1f, 1f, 1f, 1f)
        }
        val t = result?.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccm = FloatArray(9)
        if (t != null) {
            // Row-major: ccm[row*3+col] = element(column = col, row = row).
            for (row in 0 until 3) {
                for (col in 0 until 3) {
                    ccm[row * 3 + col] = t.getElement(col, row).toFloat()
                }
            }
        } else {
            ccm[0] = 1f; ccm[4] = 1f; ccm[8] = 1f
        }
        return gains to ccm
    }

    private fun makeRawThumb(
        image: Image,
        caps: CameraCapabilities,
        result: TotalCaptureResult?,
        natural: Boolean,
        look: Int,
        lookPercent: Int
    ): Bitmap? {
        return try {
            val (outW, outH) = thumbnailSize(image.width, image.height)
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val plane = image.planes[0]
            val (gains, ccm) = colourArrays(result)
            val ok = NativeBridge.rawToBitmap(
                plane.buffer, plane.rowStride, plane.pixelStride,
                image.width, image.height, caps.cfa,
                caps.blackLevels, caps.whiteLevel, gains, ccm, natural, look, lookPercent, bmp
            )
            if (!ok) {
                bmp.recycle()
                null
            } else {
                bmp
            }
        } catch (e: Exception) {
            Log.w(TAG, "raw thumb failed: $e")
            null
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    // =======================================================================
    // Helpers
    // =======================================================================

    /** Sensor active-area aspect as short/long (0..1), e.g. 0.75 for 4:3. */
    private fun sensorAspect(c: CameraCapabilities): Float {
        val r = c.activeArray ?: return 0.75f
        val mn = minOf(r.width(), r.height()).toFloat()
        val mx = maxOf(r.width(), r.height()).toFloat()
        return if (mx > 0f) mn / mx else 0.75f
    }

    /**
     * Preview stream size. The stream MUST share the sensor's aspect ratio: a
     * screen-shaped (e.g. 9:16) stream makes the HAL crop the sensor, so the
     * viewfinder framed a different area than the saved DNG/JPEG. Long side is
     * capped to keep the preview light and smooth.
     */
    private fun choosePreviewSize(sizes: List<Size>, targetAspect: Float): Size? {
        if (sizes.isEmpty()) return null
        fun aspectOf(s: Size): Float {
            val mn = minOf(s.width, s.height).toFloat()
            val mx = maxOf(s.width, s.height).toFloat()
            return mn / mx
        }
        val capped = sizes.filter { maxOf(it.width, it.height) <= PREVIEW_MAX_EDGE }
        val pool = if (capped.isNotEmpty()) capped else sizes
        return pool.minWithOrNull(
            compareBy<Size>(
                { kotlin.math.abs(aspectOf(it) - targetAspect) > 0.02f },
                { -(it.width.toLong() * it.height) }
            )
        )
    }

    private fun chooseAnalysisSize(sizes: List<Size>, pSize: Size): Size? {
        if (sizes.isEmpty()) return null
        val target = pSize.width.toFloat() / pSize.height
        fun aspectOf(s: Size): Float = s.width.toFloat() / s.height
        val matching = sizes.filter { kotlin.math.abs(aspectOf(it) - target) < 0.01f }
        val pool = if (matching.isNotEmpty()) matching else sizes
        val small = pool.filter { it.width.toLong() * it.height <= ANALYSIS_MAX_PIXELS }
        val prefer = if (small.isNotEmpty()) small else pool
        return prefer.maxByOrNull { it.width.toLong() * it.height }
    }

    private fun postError(message: String) {
        Log.e(TAG, message)
        mainHandler.post { listener.onCameraError(message) }
    }

    private fun postStillError(message: String) {
        mainHandler.post { listener.onStillError(message) }
    }
}

/** Row-major 3x3 identity as 18 rational ints (numerator, denominator pairs). */
private val IDENTITY_CCM = ColorSpaceTransform(
    intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1)
)

/** Local aliases so the controller file does not need the media import at each site. */
private object ImageFormatCompat {
    const val RAW = android.graphics.ImageFormat.RAW_SENSOR
    const val JPEG = android.graphics.ImageFormat.JPEG
    const val YUV = android.graphics.ImageFormat.YUV_420_888
}

/** Two bitmaps used alternately, so the UI draws one while native code fills the other. */
private class BitmapPool {
    private val slots = arrayOfNulls<Bitmap>(2)
    private var index = 0

    fun next(w: Int, h: Int): Bitmap? {
        index = 1 - index
        val existing = slots[index]
        if (existing != null && existing.width == w && existing.height == h) return existing
        val fresh = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (e: Exception) {
            null
        }
        slots[index] = fresh
        return fresh
    }
}

private fun Image.closeQuietly() {
    try {
        close()
    } catch (_: Exception) {
    }
}
