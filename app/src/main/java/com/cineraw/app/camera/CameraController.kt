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
import android.view.WindowManager
import com.cineraw.app.jni.NativeBridge
import com.cineraw.app.raw.RawSaver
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

        fun onCameraError(message: String)
    }

    enum class CaptureFormat { RAW_JPEG, RAW, JPEG }

    companion object {
        private const val TAG = "CineRawCam"
        /** Zebra threshold on 8-bit luma: 242 is about 95 % of full scale. */
        const val ZEBRA_THRESHOLD = 242
        private const val STILL_TIMEOUT_BASE_MS = 10_000L
        private const val STILL_TIMEOUT_MAX_MS = 60_000L
        private const val PREVIEW_MAX_EDGE = 1920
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

    // ---- still capture coordination --------------------------------------
    private class PendingStill(
        val wantRaw: Boolean,
        val wantJpeg: Boolean,
        val caps: CameraCapabilities,
        val exifOrientation: Int,
        /** JPEG orientation at trigger time, so a rotation during processing cannot change the crop. */
        val jpegOrientation: Int,
        /** Upright aspect ratio (w/h) chosen at trigger time; 0 means full frame. */
        val aspectAtCapture: Float
    ) {
        @Volatile var rawImage: Image? = null
        @Volatile var jpegBytes: ByteArray? = null
        @Volatile var result: TotalCaptureResult? = null
        val dispatched = AtomicBoolean(false)
        var watchdog: Runnable? = null
    }

    @Volatile private var pendingStill: PendingStill? = null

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
        closeSessionOnly()
        pendingStill?.let { failStill(it, "Camera closed", notify = false) }
        pendingStill = null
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

    fun setCaptureFormat(newFormat: CaptureFormat) {
        if (format == newFormat) return
        format = newFormat
        restartSession()
    }

    fun setAnalysisEnabled(enabled: Boolean) {
        if (wantAnalysis == enabled) return
        wantAnalysis = enabled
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

    fun captureStill() {
        val device = cameraDevice ?: return postStillError("Camera not ready")
        val s = session ?: return postStillError("Session not ready")
        val c = caps ?: return postStillError("Camera not ready")
        if (pendingStill != null) return postStillError("Still processing previous shot")

        // Session fallback may have dropped one of the optional still streams.
        // Never submit a request targeting a surface that was not configured.
        val activeOutputs = configuredSurfaces
        val wantRaw = rawReader?.surface?.let { it in activeOutputs } == true
        val wantJpeg = jpegReader?.surface?.let { it in activeOutputs } == true
        if (!wantRaw && !wantJpeg) {
            return postStillError("No still-capture output is available in this camera session")
        }

        val dngOrientation = PreviewGeometry.exifOrientationFor(jpegOrientationDegrees())
        val pending = PendingStill(
            wantRaw, wantJpeg, c, dngOrientation,
            jpegOrientation = jpegOrientationDegrees(),
            aspectAtCapture = aspectRatio
        )
        // Long manual exposures legitimately take longer than the old fixed
        // 10-second watchdog. Include the expected exposure plus processing room.
        val expectedExposureMs = (params.exposureNs ?: lastMeteredExpNs)
            .coerceAtLeast(0L) / 1_000_000L
        val timeoutMs = (STILL_TIMEOUT_BASE_MS + expectedExposureMs + 5_000L)
            .coerceAtMost(STILL_TIMEOUT_MAX_MS)
        val watchdog = Runnable {
            if (pendingStill === pending) {
                failStill(pending, "Capture timeout")
            }
        }
        pending.watchdog = watchdog
        pendingStill = pending
        mainHandler.postDelayed(watchdog, timeoutMs)

        try {
            s.capture(
                buildStillRequest(device, wantRaw, wantJpeg),
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        pending.result = result
                        tryDispatch(pending)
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
            postError("Camera error code $error")
        }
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
        val needRaw = format != CaptureFormat.JPEG && c.hasRaw && c.rawSize != null
        val needJpeg =
            format == CaptureFormat.RAW_JPEG ||
                format == CaptureFormat.JPEG ||
                (format == CaptureFormat.RAW && !c.hasRaw)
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

    private fun displayRotation(): Int = try {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.rotation
    } catch (_: Exception) {
        Surface.ROTATION_0
    }

    /** Layout + rotation for the viewfinder and the peaking overlay. */
    private fun viewfinderFor(ps: Size, aSize: Size?): PreviewGeometry.Viewfinder {
        val sensor = caps?.sensorOrientation ?: 90
        val display = displayRotation()
        val (cw, ch) = PreviewGeometry.contentSize(ps.width, ps.height, sensor)
        val a = aSize ?: ps
        return PreviewGeometry.Viewfinder(
            contentWidth = cw,
            contentHeight = ch,
            viewRotation = PreviewGeometry.viewRotationDegrees(display),
            analysisWidth = a.width,
            analysisHeight = a.height,
            overlayRotation = PreviewGeometry.overlayRotationDegrees(sensor, display),
        )
    }

    private fun jpegOrientationDegrees(): Int {
        val c = caps ?: return 0
        return PreviewGeometry.jpegOrientation(c.sensorOrientation, c.lensFacing, displayRotation())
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
        try {
            s.setRepeatingRequest(buildPreviewRequest(device), previewCallback, cameraHandler)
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
        val pending = pendingStill
        if (pending != null && pending.wantRaw && pending.rawImage == null) {
            pending.rawImage = image
            tryDispatch(pending)
        } else {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun onJpegImage(reader: ImageReader) {
        val image = try {
            reader.acquireNextImage()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            val pending = pendingStill
            if (pending != null && pending.wantJpeg && pending.jpegBytes == null) {
                val buffer = image.planes[0].buffer
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                pending.jpegBytes = bytes
                tryDispatch(pending)
            }
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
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

    private fun tryDispatch(p: PendingStill) {
        if (p.dispatched.get()) return
        if (p.result == null) return
        if (p.wantRaw && p.rawImage == null) return
        if (p.wantJpeg && p.jpegBytes == null) return
        if (!p.dispatched.compareAndSet(false, true)) return
        if (pendingStill === p) pendingStill = null
        p.watchdog?.let { mainHandler.removeCallbacks(it) }
        ioExecutor.execute {
            try {
                saveStill(p)
            } catch (e: Exception) {
                Log.e(TAG, "saving still failed", e)
                mainHandler.post { listener.onStillError(e.message ?: "Save failed") }
            }
        }
    }

    private fun failStill(p: PendingStill, message: String, notify: Boolean = true) {
        if (!p.dispatched.compareAndSet(false, true)) return
        if (pendingStill === p) pendingStill = null
        p.watchdog?.let { mainHandler.removeCallbacks(it) }
        try {
            p.rawImage?.close()
        } catch (_: Exception) {
        }
        p.rawImage = null
        if (notify) {
            mainHandler.post { listener.onStillError(message) }
        }
    }

    private fun saveStill(p: PendingStill) {
        val raw = p.rawImage
        var thumb: Bitmap? = null
        var saved: RawSaver.SavedFile? = null
        var savedRaw = false

        try {
            // The JPEG is cropped to the chosen aspect ratio (open gate keeps it whole).
            // A cropped JPEG is already upright; an uncropped one keeps its EXIF tag.
            val jpegOut = p.jpegBytes?.let { cropJpegToRatio(it, p.aspectAtCapture, p.jpegOrientation) }
            val jpegIsUpright = jpegOut != null && jpegOut !== p.jpegBytes

            // On-screen thumbnail: prefer the ISP-processed JPEG, and show it upright.
            if (jpegOut != null) {
                thumb = decodeJpegThumb(jpegOut)?.let {
                    if (jpegIsUpright) it else rotateUpright(it, p.jpegOrientation)
                }
            }
            if (thumb == null && raw != null) {
                thumb = makeRawThumb(raw, p.caps, p.result)?.let {
                    rotateUpright(it, p.jpegOrientation)
                }
            }

            if (p.wantJpeg && jpegOut != null) {
                saved = RawSaver.saveJpeg(context, jpegOut)
            }
            if (p.wantRaw && raw != null) {
                // The DNG thumbnail stays in sensor orientation: the DNG's own Orientation tag
                // rotates it on display, so it must not be pre-rotated here.
                val dngThumb = makeRawThumb(raw, p.caps, p.result)?.takeIf {
                    it.width <= android.hardware.camera2.DngCreator.MAX_THUMBNAIL_DIMENSION &&
                        it.height <= android.hardware.camera2.DngCreator.MAX_THUMBNAIL_DIMENSION
                }
                // Same rule as the JPEG crop: the chosen ratio is upright, so a quarter-turn
                // orientation swaps it to the raw (pre-rotation) frame.
                val quarter = PreviewGeometry.isQuarterTurn(p.jpegOrientation)
                val cropRatio = if (p.aspectAtCapture <= 0f) 0f
                else if (quarter) 1f / p.aspectAtCapture else p.aspectAtCapture
                saved = RawSaver.saveDng(
                    context, raw, p.result!!, p.caps, p.exifOrientation, dngThumb, cropRatio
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
     * Crops a JPEG to the chosen display ratio. The stored pixels are in sensor
     * orientation, so a quarter-turn JPEG orientation swaps the ratio. Quality stays
     * at 100 because the crop re-encodes the image once.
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
        result: TotalCaptureResult?
    ): Bitmap? {
        return try {
            val (outW, outH) = thumbnailSize(image.width, image.height)
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val plane = image.planes[0]
            val (gains, ccm) = colourArrays(result)
            val ok = NativeBridge.rawToBitmap(
                plane.buffer, plane.rowStride, plane.pixelStride,
                image.width, image.height, caps.cfa,
                caps.blackLevels, caps.whiteLevel, gains, ccm, bmp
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
