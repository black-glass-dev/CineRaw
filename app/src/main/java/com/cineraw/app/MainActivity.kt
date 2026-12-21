package com.cineraw.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.gestures.GestureDetector
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.cineraw.app.camera.CameraCapabilities
import com.cineraw.app.camera.CameraController
import com.cineraw.app.camera.ManualParams
import com.cineraw.app.camera.ManualPresets
import com.cineraw.app.camera.PreviewGeometry
import com.cineraw.app.ui.ControlSlider
import com.cineraw.app.ui.GridView
import com.cineraw.app.ui.HistogramView
import kotlin.math.ln
import kotlin.math.max

class MainActivity : AppCompatActivity(), CameraController.Listener {

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val HUD_INTERVAL_MS = 120L
    }

    // ---- views ------------------------------------------------------------
    private lateinit var preview: TextureView
    private lateinit var gridView: GridView
    private lateinit var histogramView: HistogramView
    private lateinit var peakingOverlay: ImageView
    private lateinit var hudText: TextView
    private lateinit var countdownText: TextView
    private lateinit var focusReticle: View
    private lateinit var thumbView: ImageView
    private lateinit var shutterButton: ImageView
    private lateinit var controlRow: LinearLayout
    private lateinit var btnTorch: TextView
    private lateinit var btnFlip: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnGrid: TextView
    private lateinit var btnHistogram: TextView
    private lateinit var btnPeaking: TextView
    private lateinit var btnTimer: TextView
    private lateinit var formatBadge: TextView

    // ---- state ------------------------------------------------------------
    private lateinit var settings: SettingsRepository
    private lateinit var controller: CameraController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var resumed = false
    private var textureReady = false
    private var permissionGranted = false
    private var requestedCameraId: String? = null
    private var cameraIds: List<String> = emptyList()
    private var caps: CameraCapabilities? = null

    private var previewSize: Size? = null
    private var analysisSize: Size? = null
    private var rotationDeg = 0

    private var manual = ManualParams()
    private var evSteps = 0
    private var evCenter = 0
    private var torchOn = false
    private var capturing = false
    private var countdown: CountDownTimer? = null
    private var lastSavedUri: Uri? = null

    private var isoList: IntArray = IntArray(0)
    private var shutterList: LongArray = LongArray(0)
    private var focusList: FloatArray = FloatArray(0)

    private val sliders = mutableMapOf<String, ControlSlider>()
    private var pendingApply: Runnable? = null

    private var lastResult: TotalCaptureResultHolder? = null
    private var lastHudAt = 0L
    private var lastHudText = ""

    /** Just wraps the last preview result without importing the type everywhere. */
    private class TotalCaptureResultHolder(val result: CaptureResult)

    // =======================================================================
    // Lifecycle
    // =======================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        settings = SettingsRepository(this)

        preview = findViewById(R.id.preview)
        gridView = findViewById(R.id.gridView)
        histogramView = findViewById(R.id.histogram)
        peakingOverlay = findViewById(R.id.peakingOverlay)
        hudText = findViewById(R.id.hudText)
        countdownText = findViewById(R.id.countdownText)
        focusReticle = findViewById(R.id.focusReticle)
        thumbView = findViewById(R.id.thumbView)
        shutterButton = findViewById(R.id.shutterButton)
        controlRow = findViewById(R.id.controlRow)
        btnTorch = findViewById(R.id.btnTorch)
        btnFlip = findViewById(R.id.btnFlip)
        btnSettings = findViewById(R.id.btnSettings)
        btnGrid = findViewById(R.id.btnGrid)
        btnHistogram = findViewById(R.id.btnHistogram)
        btnPeaking = findViewById(R.id.btnPeaking)
        btnTimer = findViewById(R.id.btnTimer)
        formatBadge = findViewById(R.id.formatBadge)

        controller = CameraController(this, mainHandler, this)
        controller.histogramListener = { data -> histogramView.setHistogram(data) }
        controller.peakingListener = { bmp ->
            peakingOverlay.setImageBitmap(bmp)
            peakingOverlay.invalidate()
        }

        createSliders()
        wireButtons()
        setupTouch()
        setupPreviewListener()
        applySettingsToUi()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applySettingsToUi()
        ensurePermissions()
    }

    override fun onPause() {
        resumed = false
        countdown?.cancel()
        countdown = null
        countdownText.visibility = View.GONE
        controller.close()
        requestedCameraId = null
        super.onPause()
    }

    override fun onDestroy() {
        controller.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                permissionGranted = true
                openCameraIfReady()
            } else {
                toast(getString(R.string.msg_permission_needed))
            }
        }
    }

    // =======================================================================
    // Camera bring-up
    // =======================================================================

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT <= 28) {
            arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        } else {
            arrayOf(Manifest.permission.CAMERA)
        }

    private fun hasAllPermissions(): Boolean = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        if (hasAllPermissions()) {
            permissionGranted = true
            openCameraIfReady()
        } else {
            ActivityCompat.requestPermissions(this, requiredPermissions(), REQ_PERMISSIONS)
        }
    }

    private fun enumerateCameras() {
        if (cameraIds.isNotEmpty()) return
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = mgr.cameraIdList.toList()
            fun facing(id: String): Int? = try {
                mgr.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            } catch (_: Exception) {
                null
            }
            val backs = ids.filter { facing(it) == CameraCharacteristics.LENS_FACING_BACK }
            val fronts = ids.filter { facing(it) == CameraCharacteristics.LENS_FACING_FRONT }
            cameraIds = backs + fronts + ids.filter { it !in backs && it !in fronts }
        } catch (e: Exception) {
            toast(getString(R.string.msg_camera_error, e.message ?: "unknown"))
        }
    }

    private fun openCameraIfReady() {
        if (!resumed || !textureReady || !permissionGranted) return
        enumerateCameras()
        if (cameraIds.isEmpty()) {
            toast(getString(R.string.msg_camera_error, "no cameras"))
            return
        }
        val prefId = settings.lastCameraId
        if (requestedCameraId == null) {
            val idx = prefId?.let { p -> cameraIds.indexOf(p) } ?: -1
            cameraIndex = if (idx >= 0) idx else 0
        }
        val id = cameraIds[cameraIndex]
        if (requestedCameraId == id) return
        requestedCameraId = id
        controller.openCamera(id)
    }

    private var cameraIndex = 0

    // =======================================================================
    // CameraController.Listener (main thread)
    // =======================================================================

    override fun onCameraReady(c: CameraCapabilities) {
        caps = c
        buildSliderRanges(c)

        var fmt = settings.captureFormat
        if (!c.hasRaw && fmt != SettingsRepository.FORMAT_JPEG) {
            fmt = SettingsRepository.FORMAT_JPEG
            settings.captureFormat = fmt
            controller.setCaptureFormat(formatFromSetting(fmt))
        }
        updateFormatBadge()
        resetManualDefaults()
        btnTorch.alpha = if (c.flashAvailable) 1f else 0.4f
        requestedCameraId = c.cameraId
    }

    override fun onPreviewStarted(pSize: Size, aSize: Size?, rot: Int) {
        previewSize = pSize
        analysisSize = aSize
        rotationDeg = rot
        preview.post { applyTransforms() }
    }

    override fun onResult(result: android.hardware.camera2.TotalCaptureResult, caps: CameraCapabilities) {
        lastResult = TotalCaptureResultHolder(result)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastHudAt >= HUD_INTERVAL_MS) {
            lastHudAt = now
            updateHud()
        }
    }

    override fun onStillSaved(uri: Uri, name: String, thumbnail: android.graphics.Bitmap?, isRaw: Boolean) {
        capturing = false
        shutterButton.isEnabled = true
        lastSavedUri = uri
        if (thumbnail != null) {
            thumbView.setImageBitmap(thumbnail)
        }
        toast(getString(R.string.msg_saved, name))
    }

    override fun onStillError(message: String) {
        capturing = false
        shutterButton.isEnabled = true
        toast(getString(R.string.msg_save_failed, message))
    }

    override fun onCameraError(message: String) {
        requestedCameraId = null
        toast(getString(R.string.msg_camera_error, message))
    }

    // =======================================================================
    // Manual controls
    // =======================================================================

    private fun createSliders() {
        val defs = listOf(
            "iso" to getString(R.string.ctrl_iso),
            "shutter" to getString(R.string.ctrl_speed),
            "ev" to getString(R.string.ctrl_ev),
            "focus" to getString(R.string.ctrl_focus),
            "wb" to getString(R.string.ctrl_wb),
            "zoom" to getString(R.string.ctrl_zoom)
        )
        for ((key, label) in defs) {
            val s = ControlSlider(this)
            s.setLabel(label)
            s.setSliderEnabled(false)
            s.onUserProgress = { p -> onSliderChanged(key, p) }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = (6 * resources.displayMetrics.density).toInt()
            controlRow.addView(s, lp)
            sliders[key] = s
        }
    }

    private fun buildSliderRanges(c: CameraCapabilities) {
        isoList = ManualPresets.ISO_STEPS.filter {
            c.isoRange?.contains(it) ?: false
        }.toIntArray()

        shutterList = ManualPresets.SHUTTER_NS.filter {
            c.expRange?.contains(it) ?: false
        }.toLongArray()

        focusList = if (c.supportsManualFocus) {
            val n = 50
            FloatArray(n) { i -> c.minFocusDistance * i / (n - 1).toFloat() }
        } else {
            FloatArray(0)
        }

        // ISO
        sliders["iso"]?.apply {
            setMax(isoList.size)
            setSliderEnabled(isoList.isNotEmpty())
            formatter = if (isoList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> if (p == 0) "AUTO" else isoList.getOrElse(p - 1) { 0 }.toString() }
            }
            setProgressSilently(0)
        }

        // Shutter
        sliders["shutter"]?.apply {
            setMax(shutterList.size)
            setSliderEnabled(shutterList.isNotEmpty())
            formatter = if (shutterList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> if (p == 0) "AUTO" else ManualPresets.formatShutter(shutterList.getOrElse(p - 1) { 0L }) }
            }
            setProgressSilently(0)
        }

        // EV
        val aeRange = c.aeCompRange
        val aeStep = c.aeCompStep
        if (aeRange != null && aeStep != null && aeRange.upper > aeRange.lower) {
            evCenter = -aeRange.lower
            val maxProgress = aeRange.upper - aeRange.lower
            sliders["ev"]?.apply {
                setMax(maxProgress)
                setSliderEnabled(true)
                formatter = { p -> ManualPresets.formatEv(aeRange.lower + p, aeStep) }
                setProgressSilently(evCenter)
            }
            evSteps = evCenter
        } else {
            evCenter = 0
            evSteps = 0
            sliders["ev"]?.apply {
                setMax(0)
                setSliderEnabled(false)
                formatter = { _ -> "—" }
                setProgressSilently(0)
            }
        }

        // Focus
        sliders["focus"]?.apply {
            setMax(focusList.size)
            setSliderEnabled(focusList.isNotEmpty())
            formatter = if (focusList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> if (p == 0) "AUTO" else ManualPresets.formatFocus(focusList.getOrElse(p - 1) { 0f }) }
            }
            setProgressSilently(0)
        }

        // White balance
        sliders["wb"]?.apply {
            setMax(ManualPresets.WB_PROGRESS_MAX)
            setSliderEnabled(c.supportsManualWb)
            formatter = if (!c.supportsManualWb) {
                { _ -> "—" }
            } else {
                { p -> if (p == 0) "AUTO" else "${ManualPresets.kelvinForProgress(p)}K" }
            }
            setProgressSilently(0)
        }

        // Zoom
        sliders["zoom"]?.apply {
            setMax(ManualPresets.ZOOM_PROGRESS_MAX)
            setSliderEnabled(c.activeArray != null)
            formatter = { p -> ManualPresets.formatZoom(ManualPresets.zoomForProgress(p)) }
            setProgressSilently(0)
        }
    }

    private fun resetManualDefaults() {
        manual = ManualParams()
        evSteps = evCenter
        sliders["iso"]?.setProgressSilently(0)
        sliders["shutter"]?.setProgressSilently(0)
        sliders["ev"]?.setProgressSilently(evCenter)
        sliders["focus"]?.setProgressSilently(0)
        sliders["wb"]?.setProgressSilently(0)
        sliders["zoom"]?.setProgressSilently(0)
        controller.setManual(manual, evSteps)
        lastHudText = ""
        hudText.visibility = View.INVISIBLE
    }

    private fun onSliderChanged(key: String, p: Int) {
        when (key) {
            "iso" -> {
                val iso = if (p <= 0) null else isoList.getOrNull(p - 1)
                manual = manual.copy(iso = iso)
            }
            "shutter" -> {
                val exp = if (p <= 0) null else shutterList.getOrNull(p - 1)
                manual = manual.copy(exposureNs = exp)
            }
            "focus" -> {
                val d = if (p <= 0) null else focusList.getOrNull(p - 1)
                manual = manual.copy(focusDistance = d)
            }
            "wb" -> {
                val k = if (p <= 0) null else ManualPresets.kelvinForProgress(p)
                manual = manual.copy(wbKelvin = k)
            }
            "zoom" -> {
                manual = manual.copy(zoom = ManualPresets.zoomForProgress(p))
            }
            "ev" -> {
                // Progress 0..max maps to (aeCompRange.lower + p); evCenter = -lower.
                evSteps = p - evCenter
            }
        }
        scheduleApply()
    }

    private fun scheduleApply() {
        pendingApply?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            controller.setManual(manual, evSteps)
            updateHud()
        }
        pendingApply = r
        mainHandler.postDelayed(r, 80)
    }

    // =======================================================================
    // HUD
    // =======================================================================

    private fun updateHud() {
        val c = caps ?: return
        val res = lastResult?.result
        val parts = mutableListOf<String>()

        val iso = manual.iso ?: res?.get(CaptureRequestSensor.SENSITIVITY)
        if (iso != null) parts.add("ISO $iso")

        val exp = manual.exposureNs ?: res?.get(CaptureRequestSensor.EXPOSURE_TIME)
        if (exp != null) parts.add(ManualPresets.formatShutter(exp))

        if (manual.iso == null && manual.exposureNs == null) {
            parts.add("EV ${ManualPresets.formatEv(evSteps, c.aeCompStep)}")
        }

        val focus = manual.focusDistance
            ?: res?.get(CaptureRequestSensor.FOCUS_DISTANCE)
        if (focus != null && focus > 0f) parts.add(ManualPresets.formatFocus(focus))
        if (manual.focusDistance != null) parts.add("MF")

        if (manual.wbKelvin != null) {
            parts.add("${manual.wbKelvin}K")
        } else {
            parts.add("AWB")
        }

        parts.add(ManualPresets.formatZoom(manual.zoom))

        val afState = res?.get(CaptureRequestSensor.AF_STATE)
        when (afState) {
            1, 4 -> parts.add("AF·SCAN")
            5 -> parts.add("AF·OK")
            2 -> parts.add("AF·LOCK")
            3, 6 -> parts.add("AF·FAIL")
        }

        val text = parts.joinToString("  ·  ")
        if (text != lastHudText) {
            lastHudText = text
            hudText.text = text
            hudText.visibility = View.VISIBLE
        }
    }

    /** Small indirection so we can use CaptureRequest keys without the full import noise. */
    private object CaptureRequestSensor {
        val SENSITIVITY = android.hardware.camera2.CaptureRequest.SENSOR_SENSITIVITY
        val EXPOSURE_TIME = android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME
        val FOCUS_DISTANCE = android.hardware.camera2.CaptureRequest.LENS_FOCUS_DISTANCE
        val AF_STATE = android.hardware.camera2.CaptureResult.CONTROL_AF_STATE
    }

    // =======================================================================
    // Buttons / gestures
    // =======================================================================

    private fun wireButtons() {
        btnTorch.setOnClickListener {
            val c = caps ?: return@setOnClickListener
            if (!c.flashAvailable) return@setOnClickListener
            torchOn = !torchOn
            controller.setTorch(torchOn)
            btnTorch.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (torchOn) R.color.cine_accent else R.color.cine_text
                )
            )
        }

        btnFlip.setOnClickListener {
            if (cameraIds.size < 2) return@setOnClickListener
            cameraIndex = (cameraIndex + 1) % cameraIds.size
            settings.lastCameraId = cameraIds[cameraIndex]
            requestedCameraId = null
            caps = null
            openCameraIfReady()
        }

        btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        btnGrid.setOnClickListener {
            val names = resources.getStringArray(R.array.grid_entries)
            settings.gridType = (settings.gridType + 1) % names.size
            gridView.gridType = settings.gridType
            toast(names[settings.gridType])
        }

        btnHistogram.setOnClickListener {
            settings.histogram = !settings.histogram
            applyAnalysisSettings()
            toast(if (settings.histogram) "Histogram ON" else "Histogram OFF")
        }

        btnPeaking.setOnClickListener {
            settings.peaking = !settings.peaking
            applyAnalysisSettings()
            toast(if (settings.peaking) "Focus peaking ON" else "Focus peaking OFF")
        }

        btnTimer.setOnClickListener {
            val names = resources.getStringArray(R.array.timer_entries)
            settings.timerIndex = (settings.timerIndex + 1) % names.size
            btnTimer.text = if (settings.timerSeconds > 0) {
                "${settings.timerSeconds}s"
            } else {
                getString(R.string.btn_timer)
            }
            toast(names[settings.timerIndex])
        }

        formatBadge.setOnClickListener {
            val c = caps ?: return@setOnClickListener
            var next = when (settings.captureFormat) {
                SettingsRepository.FORMAT_RAW_JPEG ->
                    if (c.hasRaw) SettingsRepository.FORMAT_RAW else SettingsRepository.FORMAT_JPEG
                SettingsRepository.FORMAT_RAW -> SettingsRepository.FORMAT_JPEG
                else -> if (c.hasRaw) SettingsRepository.FORMAT_RAW_JPEG
                        else SettingsRepository.FORMAT_JPEG
            }
            settings.captureFormat = next
            controller.setCaptureFormat(formatFromSetting(next))
            updateFormatBadge()
        }

        shutterButton.setOnClickListener {
            if (capturing) return@setOnClickListener
            shutterButton.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val secs = settings.timerSeconds
            if (secs > 0) startCountdown(secs) else doCapture()
        }

        thumbView.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            try {
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/*"))
            } catch (_: ActivityNotFoundException) {
                toast("No app can open this file")
            }
        }
    }

    private fun formatFromSetting(setting: Int): CameraController.CaptureFormat =
        when (setting) {
            SettingsRepository.FORMAT_RAW -> CameraController.CaptureFormat.RAW
            SettingsRepository.FORMAT_JPEG -> CameraController.CaptureFormat.JPEG
            else -> CameraController.CaptureFormat.RAW_JPEG
        }

    private fun updateFormatBadge() {
        val text = when (settings.captureFormat) {
            SettingsRepository.FORMAT_RAW_JPEG -> getString(R.string.format_raw_jpeg)
            SettingsRepository.FORMAT_RAW -> getString(R.string.format_raw)
            else -> getString(R.string.format_jpeg)
        }
        formatBadge.text = text
    }

    private fun startCountdown(seconds: Int) {
        countdownText.visibility = View.VISIBLE
        countdown = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                countdownText.text = ((millisUntilFinished / 1000) + 1).toString()
            }

            override fun onFinish() {
                countdownText.visibility = View.GONE
                countdown = null
                doCapture()
            }
        }.also { it.start() }
    }

    private fun doCapture() {
        if (capturing) return
        capturing = true
        shutterButton.isEnabled = false
        controller.captureStill()
    }

    // =======================================================================
    // Touch: tap-to-focus + pinch zoom
    // =======================================================================

    private fun setupTouch() {
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                onTap(e.x, e.y)
                return true
            }
        })
        val scales = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val f = (manual.zoom * detector.scaleFactor)
                        .coerceIn(1f, ManualPresets.ZOOM_MAX_FACTOR)
                    manual = manual.copy(zoom = f)
                    sliders["zoom"]?.setProgressSilently(ManualPresets.progressForZoom(f))
                    scheduleApply()
                    return true
                }
            }
        )

        preview.setOnTouchListener { v, event ->
            scales.onTouchEvent(event)
            gestures.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                v.performClick()
            }
            true
        }
    }

    private fun onTap(x: Float, y: Float) {
        val c = caps ?: return
        val density = resources.displayMetrics.density
        focusReticle.translationX = x - focusReticle.width / 2f
        focusReticle.translationY = y - focusReticle.height / 2f
        if (focusReticle.width == 0) {
            // Not laid out yet; approximate with 72dp.
            focusReticle.translationX = x - 36 * density
            focusReticle.translationY = y - 36 * density
        }
        focusReticle.animate().cancel()
        focusReticle.alpha = 1f
        focusReticle.visibility = View.VISIBLE
        focusReticle.animate()
            .alpha(0f)
            .setStartDelay(600)
            .setDuration(300)
            .withEndAction {
                focusReticle.visibility = View.GONE
                focusReticle.alpha = 1f
            }
            .start()

        val nx = x / max(1, preview.width)
        val ny = y / max(1, preview.height)
        controller.startMetering(nx, ny)
    }

    // =======================================================================
    // Preview plumbing
    // =======================================================================

    private fun setupPreviewListener() {
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(
                surfaceTexture: android.graphics.SurfaceTexture, width: Int, height: Int
            ) {
                textureReady = true
                controller.attachTexture(surfaceTexture, width, height)
                openCameraIfReady()
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: android.graphics.SurfaceTexture, width: Int, height: Int
            ) {
                controller.attachTexture(surfaceTexture, width, height)
            }

            override fun onSurfaceTextureDestroyed(
                surfaceTexture: android.graphics.SurfaceTexture
            ): Boolean {
                textureReady = false
                controller.detachTexture()
                return true
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: android.graphics.SurfaceTexture) = Unit
        }
    }

    private fun applyTransforms() {
        val ps = previewSize ?: return
        val vw = preview.width
        val vh = preview.height
        if (vw == 0 || vh == 0) return

        val texMatrix = PreviewGeometry.textureTransform(
            ps.width, ps.height, vw.toFloat(), vh.toFloat(), rotationDeg
        )
        preview.setTransform(texMatrix)

        val a = analysisSize
        if (a != null && peakingOverlay.width > 0) {
            peakingOverlay.imageMatrix = PreviewGeometry.bitmapTransform(
                a.width, a.height,
                peakingOverlay.width.toFloat(), peakingOverlay.height.toFloat(),
                rotationDeg
            )
        }
    }

    // =======================================================================
    // Settings application
    // =======================================================================

    private fun applySettingsToUi() {
        gridView.gridType = settings.gridType
        gridView.guideRatio = settings.guideRatio

        btnTimer.text = if (settings.timerSeconds > 0) {
            "${settings.timerSeconds}s"
        } else {
            getString(R.string.btn_timer)
        }
        updateFormatBadge()
        applyAnalysisSettings()
    }

    private fun applyAnalysisSettings() {
        val hist = settings.histogram
        val peak = settings.peaking
        histogramView.visibility = if (hist) View.VISIBLE else View.GONE
        peakingOverlay.visibility = if (peak) View.VISIBLE else View.GONE
        btnHistogram.setTextColor(
            ContextCompat.getColor(this, if (hist) R.color.cine_accent else R.color.cine_text)
        )
        btnPeaking.setTextColor(
            ContextCompat.getColor(this, if (peak) R.color.cine_accent else R.color.cine_text)
        )
        controller.histogramEnabled = hist
        controller.peakingEnabled = peak
        if (!hist) histogramView.setHistogram(null)
        controller.setAnalysisEnabled(hist || peak)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
