package com.cineraw.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.GestureDetector
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.graphics.Rect
import android.text.InputType
import android.widget.EditText
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.cineraw.app.camera.AspectPreset
import com.cineraw.app.camera.AspectRatios
import com.cineraw.app.camera.CameraCapabilities
import com.cineraw.app.camera.CameraController
import com.cineraw.app.camera.ManualParams
import com.cineraw.app.camera.ManualPresets
import com.cineraw.app.camera.PreviewGeometry
import com.cineraw.app.camera.ZoomPresets
import com.cineraw.app.ui.Feedback
import com.cineraw.app.video.VideoChoice
import com.cineraw.app.video.VideoCodec
import com.cineraw.app.video.VideoHardware
import com.cineraw.app.video.VideoProbe
import com.cineraw.app.video.VideoOutcome
import com.cineraw.app.video.VideoResolutions
import android.view.LayoutInflater
import android.view.View.VISIBLE
import android.view.View.GONE
import com.cineraw.app.ui.FocusIrisView
import com.cineraw.app.ui.ZoomDial
import com.cineraw.app.ui.ShutterDrawable
import com.cineraw.app.ui.ShutterSound
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import com.cineraw.app.ui.ControlSlider
import com.cineraw.app.ui.AspectMaskView
import com.cineraw.app.ui.GridView
import com.cineraw.app.ui.HistogramView
import com.cineraw.app.ui.LevelView
import com.cineraw.app.ui.PeakingOverlayView
import com.cineraw.app.ui.RatioIconView
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** Shots in one burst before it stops by itself. */
private const val BURST_LIMIT = 30
/** Time between burst frames, about 9 per second. The camera queue can slow it further. */
private const val BURST_INTERVAL_MS = 110L
private const val BURST_RETRY_MS = 40L
/** A press held this long, without sliding, starts a burst. */
private const val BURST_HOLD_MS = 320L
/** How far the finger must slide down during a hold to lock the burst. */
private const val LOCK_SLIDE_DP = 56f

private enum class BurstState { IDLE, HELD, LOCKED }

class MainActivity : AppCompatActivity(), CameraController.Listener {

    companion object {
        private const val REQ_PERMISSIONS = 1001
        private const val HUD_INTERVAL_MS = 120L
        private const val FULL_FRAME_DIAGONAL_MM = 43.2666f
        /** How long "while adjusting" peaking stays after the last focus change. */
        private const val PEAK_HOLD_MS = 1500L

        /** Zoom spring (log space): settles in about 0.4 s with a little give. */
        private const val ZOOM_SPRING_STIFFNESS = 180f
        private const val ZOOM_SPRING_RATIO = 0.82f

        /** Live zoom updates reach the sensor at most this often while moving. */
        private const val ZOOM_APPLY_INTERVAL_MS = 33L
    }

    private data class LensInfo(
        val id: String,
        val facing: Int,
        val focalLengths35mm: List<Float>,
        val representative35mm: Float?,
        val focalText: String,
        val isMultiLens: Boolean,
        val maxZoom: Float = 1f,
        /** True when the focal lengths were converted to 35 mm equivalent (sensor size known). */
        val equivalent35mm: Boolean = false
    )

    private data class LensChoice(
        val cameraId: String,
        val label: String,
        val buttonLabel: String
    )

    // ---- views ------------------------------------------------------------
    private lateinit var preview: TextureView
    private lateinit var gridView: GridView
    private lateinit var levelView: LevelView
    private val sensorManager: SensorManager by lazy {
        getSystemService(SENSOR_SERVICE) as SensorManager
    }
    private val accelSensor: Sensor? by lazy {
        sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }
    private var levelListening = false

    /**
     * Horizon roll from the accelerometer. The app is portrait-locked, so the device roll is
     * atan2(x, y) of the gravity vector. A low-pass filter steadies the line.
     */
    private val levelListener = object : SensorEventListener {
        private var fx = 0f
        private var fy = 0f
        private var seeded = false

        override fun onSensorChanged(event: SensorEvent) {
            val x = event.values[0]
            val y = event.values[1]
            if (!seeded) {
                fx = x
                fy = y
                seeded = true
            } else {
                fx += 0.2f * (x - fx)
                fy += 0.2f * (y - fy)
            }
            val roll = Math.toDegrees(kotlin.math.atan2(fx.toDouble(), fy.toDouble())).toFloat()
            levelView.setRoll(roll)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }
    private lateinit var histogramView: HistogramView
    private var analysisWarned = false
    private lateinit var peakingOverlay: PeakingOverlayView
    private lateinit var zebraOverlay: PeakingOverlayView
    private lateinit var hudText: TextView
    private lateinit var countdownText: TextView
    private lateinit var focusReticle: FocusIrisView
    private lateinit var zoomDial: ZoomDial
    private lateinit var thumbView: ImageView
    private lateinit var shutterButton: ImageView
    private lateinit var controlRow: LinearLayout
    private lateinit var btnTorch: TextView
    private lateinit var btnLens: TextView
    private lateinit var btnSettings: android.widget.ImageButton
    private lateinit var btnOverlays: android.widget.ImageButton
    private lateinit var overlaySheet: View
    private lateinit var modePhoto: TextView
    private lateinit var modeVideo: TextView
    private lateinit var videoSection: View
    private lateinit var videoStatus: TextView
    private lateinit var recordPill: TextView
    private lateinit var codecHevc: TextView
    private lateinit var codecAvc: TextView
    private lateinit var bitTen: TextView
    private lateinit var bitEight: TextView
    private lateinit var resRow: LinearLayout
    private lateinit var fpsRow: LinearLayout
    private lateinit var bitrateSlider: ControlSlider
    private var overlayOpen = false
    private lateinit var btnGrid: TextView
    private lateinit var btnRatio: TextView
    private lateinit var aspectMask: AspectMaskView
    private lateinit var btnHistogram: TextView
    private lateinit var btnPeaking: TextView
    private lateinit var btnZebra: TextView
    private lateinit var scopeView: android.widget.ImageView
    private lateinit var falseOverlay: PeakingOverlayView
    private lateinit var btnScope: TextView
    private lateinit var btnFalse: TextView
    private lateinit var btnDesq: TextView
    private lateinit var btnShutter: TextView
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
    private var lensChoices: List<LensChoice> = emptyList()
    private var caps: CameraCapabilities? = null

    private var previewSize: Size? = null
    private var analysisSize: Size? = null
    private var viewfinder: PreviewGeometry.Viewfinder? = null

    private var manual = ManualParams()
    private var evSteps = 0
    private var evCenter = 0
    private var torchOn = false
    // Shutter state: queued taps, hold-to-burst, and the processing badge.
    private lateinit var shutterSound: ShutterSound
    private lateinit var shutterDrawable: ShutterDrawable
    private lateinit var stillBadge: TextView
    private lateinit var burstHolder: FrameLayout
    private lateinit var burstPill: TextView
    private var burstState = BurstState.IDLE
    private var burstTaken = 0
    private var burstPressStarted = false
    private var pressActive = false
    private var pressDownY = 0f
    private var lastBadgeCount = 0
    private val burstStart = Runnable { startHeldBurst() }
    private val burstTick = Runnable { burstStep() }
    private val hideBurstPill = Runnable {
        if (burstState == BurstState.IDLE) Feedback.slide(burstPill, false)
    }
    private var countdown: CountDownTimer? = null
    private var lastSavedUri: Uri? = null

    private var isoList: IntArray = IntArray(0)
    private var shutterList: LongArray = LongArray(0)
    private var focusList: FloatArray = FloatArray(0)
    private var maxZoomFactor = 1f

    private val sliders = mutableMapOf<String, ControlSlider>()
    private var pendingApply: Runnable? = null

    /** Rear lenses that can frame the zoom presets, keyed by camera id. */
    private val lensZoomRefs = mutableMapOf<String, ZoomPresets.LensRef>()

    /** A preset that is waiting for another lens to open (see [zoomToPreset]). */
    private var pendingZoomMm: Int? = null

    /** The running zoom spring, cancelled when the user takes over. */
    private var zoomSpring: SpringAnimation? = null
    private var lastZoomApplyMs = 0L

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
        levelView = findViewById(R.id.levelView)
        zebraOverlay = findViewById(R.id.zebraOverlay)
        aspectMask = findViewById(R.id.aspectMask)
        hudText = findViewById(R.id.hudText)
        countdownText = findViewById(R.id.countdownText)
        focusReticle = findViewById(R.id.focusReticle)
        zoomDial = findViewById(R.id.zoomDial)
        zoomDial.listener = zoomDialListener
        thumbView = findViewById(R.id.thumbView)
        shutterButton = findViewById(R.id.shutterButton)
        setupShutter()
        controlRow = findViewById(R.id.controlRow)
        btnTorch = findViewById(R.id.btnTorch)
        btnLens = findViewById(R.id.btnLens)
        btnSettings = findViewById(R.id.btnSettings)
        btnOverlays = findViewById(R.id.btnOverlays)
        overlaySheet = findViewById(R.id.overlaySheet)
        modePhoto = findViewById(R.id.modePhoto)
        modeVideo = findViewById(R.id.modeVideo)
        videoSection = findViewById(R.id.videoSection)
        videoStatus = findViewById(R.id.videoStatus)
        recordPill = findViewById(R.id.recordPill)
        codecHevc = findViewById(R.id.codecHevc)
        codecAvc = findViewById(R.id.codecAvc)
        bitTen = findViewById(R.id.bitTen)
        bitEight = findViewById(R.id.bitEight)
        resRow = findViewById(R.id.resRow)
        fpsRow = findViewById(R.id.fpsRow)
        bitrateSlider = findViewById(R.id.bitrateSlider)
        btnGrid = findViewById(R.id.btnGrid)
        btnRatio = findViewById(R.id.btnRatio)
        btnHistogram = findViewById(R.id.btnHistogram)
        btnPeaking = findViewById(R.id.btnPeaking)
        btnZebra = findViewById(R.id.btnZebra)
        scopeView = findViewById(R.id.scopeView)
        falseOverlay = findViewById(R.id.falseOverlay)
        btnScope = findViewById(R.id.btnScope)
        btnFalse = findViewById(R.id.btnFalse)
        btnDesq = findViewById(R.id.btnDesq)
        btnShutter = findViewById(R.id.btnShutter)
        btnTimer = findViewById(R.id.btnTimer)
        formatBadge = findViewById(R.id.formatBadge)

        controller = CameraController(this, mainHandler, this)
        setupVideoSection()
        controller.displayRotationProvider = { currentDisplayRotation() }
        controller.histogramListener = { data -> histogramView.setHistogram(data) }
        controller.peakingListener = { bmp -> peakingOverlay.setPeakingBitmap(bmp) }
        controller.zebraListener = { bmp -> zebraOverlay.setPeakingBitmap(bmp) }
        controller.scopeListener = { bmp -> scopeView.setImageBitmap(bmp) }
        controller.falseListener = { bmp -> falseOverlay.setPeakingBitmap(bmp) }

        createSliders()
        wireButtons()
        setupTouch()
        setupPreviewListener()
        (preview.parent as? View)?.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            layoutPreview()
        }
        applySettingsToUi()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applySettingsToUi()
        // Colour or container changed in Settings: check again with the new choice.
        if (videoRequested && settingsKey() != appliedKey) applyVideoMode()
        ensurePermissions()
    }

    override fun onPause() {
        resumed = false
        updateLevelSensor()
        countdown?.cancel()
        countdown = null
        countdownText.visibility = View.GONE
        stopBurst()
        pendingApply?.let { mainHandler.removeCallbacks(it) }
        pendingApply = null
        controller.close()
        requestedCameraId = null
        super.onPause()
    }

    override fun onDestroy() {
        controller.release()
        shutterSound.release()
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
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val infos = manager.cameraIdList.mapNotNull { id ->
                try {
                    val characteristics = manager.getCameraCharacteristics(id)
                    val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                        ?: CameraCharacteristics.LENS_FACING_EXTERNAL
                    val focalLengths = characteristics
                        .get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.filter { it.isFinite() && it > 0f }
                        .orEmpty()
                    val hasPhysicalCameras = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        characteristics.physicalCameraIds.isNotEmpty()
                    val sensorForEquivalent = characteristics
                        .get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        ?.takeIf { it.width > 0f && it.height > 0f }
                    val hasPhysicalSize = sensorForEquivalent != null
                    val focalValues = sensorForEquivalent?.let { sensor ->
                        val diagonal = sqrt(sensor.width * sensor.width + sensor.height * sensor.height)
                        focalLengths.map { it * FULL_FRAME_DIAGONAL_MM / diagonal }.sorted()
                    } ?: focalLengths.sorted()
                    val representative = focalValues.minByOrNull { kotlin.math.abs(it - 26f) }
                    val focalText = when {
                        focalValues.isEmpty() -> ""
                        focalValues.size > 1 -> String.format(
                            Locale.US,
                            "%.0f–%.0f mm%s",
                            focalValues.first(), focalValues.last(),
                            if (hasPhysicalSize) " eq." else ""
                        )
                        else -> String.format(
                            Locale.US,
                            "%.0f mm%s",
                            focalValues.first(),
                            if (hasPhysicalSize) " eq." else ""
                        )
                    }
                    LensInfo(
                        id, facing, focalValues, representative, focalText,
                        hasPhysicalCameras || focalLengths.size > 1,
                        maxZoom = (characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                            ?: 1f).coerceIn(1f, ManualPresets.ZOOM_MAX_FACTOR),
                        equivalent35mm = hasPhysicalSize
                    )
                } catch (e: Exception) {
                    Log.w("CineRaw", "Could not inspect camera $id", e)
                    null
                }
            }

            val rearInfos = infos.filter { it.facing == CameraCharacteristics.LENS_FACING_BACK }
            val rearFocals = rearInfos.mapNotNull { it.representative35mm }
            // Zoom presets: each rear lens' 1x framing, from its own focal list.
            lensZoomRefs.clear()
            rearInfos.forEach { info ->
                // Without the sensor size the focal lengths are not 35 mm equivalents: no presets.
                if (!info.equivalent35mm) return@forEach
                val native = info.representative35mm ?: return@forEach
                lensZoomRefs[info.id] = ZoomPresets.LensRef(info.id, native, info.maxZoom)
            }
            val mainFocal = rearFocals.minByOrNull { kotlin.math.abs(it - 26f) }
            val preliminary = infos.map { info ->
                val facingLabel = when (info.facing) {
                    CameraCharacteristics.LENS_FACING_BACK -> "Rear"
                    CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                    else -> "External"
                }
                val (role, zoom) = when (info.facing) {
                    CameraCharacteristics.LENS_FACING_BACK -> {
                        val f = info.representative35mm
                        if (info.isMultiLens && (f == null || mainFocal == null)) {
                            "Multi-lens" to 1f
                        } else if (f == null || mainFocal == null) {
                            "Camera" to 1f
                        } else if (info.isMultiLens) {
                            "Multi-lens" to (f / mainFocal).coerceAtLeast(0.1f)
                        } else {
                            val ratio = (f / mainFocal).coerceAtLeast(0.1f)
                            val name = when {
                                ratio < 0.78f -> "Ultra-wide"
                                ratio > 1.45f -> "Telephoto"
                                else -> "Main"
                            }
                            name to ratio
                        }
                    }
                    CameraCharacteristics.LENS_FACING_FRONT -> "Selfie" to 1f
                    else -> "Camera" to 1f
                }
                val focalText = info.focalText.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                val zoomText = if (info.facing == CameraCharacteristics.LENS_FACING_BACK &&
                    info.representative35mm != null && mainFocal != null
                ) {
                    String.format(Locale.US, " · %.1f×", zoom)
                } else {
                    ""
                }
                val label = "$facingLabel · $role$zoomText$focalText"
                val button = when (info.facing) {
                    CameraCharacteristics.LENS_FACING_BACK ->
                        "BACK" + if (zoomText.isNotEmpty()) String.format(Locale.US, " %.1f×", zoom) else ""
                    CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                    else -> "LENS"
                }
                Triple(info, label, button)
            }.sortedWith(
                compareBy<Triple<LensInfo, String, String>> {
                    when (it.first.facing) {
                        CameraCharacteristics.LENS_FACING_BACK -> 0
                        CameraCharacteristics.LENS_FACING_FRONT -> 1
                        else -> 2
                    }
                }.thenBy {
                    val info = it.first
                    val focal = info.representative35mm
                    if (info.facing == CameraCharacteristics.LENS_FACING_BACK &&
                        focal != null && mainFocal != null
                    ) {
                        kotlin.math.abs(focal - mainFocal)
                    } else {
                        focal ?: Float.MAX_VALUE
                    }
                }
            )

            val duplicateLabels = preliminary.groupingBy { it.second }.eachCount()
            lensChoices = preliminary.map { (info, label, button) ->
                val uniqueLabel = if ((duplicateLabels[label] ?: 0) > 1) "$label · ID ${info.id}" else label
                LensChoice(
                    cameraId = info.id,
                    label = uniqueLabel,
                    buttonLabel = button
                )
            }
            cameraIds = lensChoices.map { it.cameraId }
            updateLensButton(settings.lastCameraId)
        } catch (e: Exception) {
            toast(getString(R.string.msg_camera_error, e.message ?: "unknown"))
        }
    }

    private fun updateLensButton(cameraId: String?) {
        val choice = lensChoices.firstOrNull { it.cameraId == cameraId }
        btnLens.text = choice?.buttonLabel ?: getString(R.string.btn_lens)
        btnLens.contentDescription = if (choice != null) {
            getString(R.string.desc_lens, choice.label)
        } else {
            getString(R.string.btn_lens)
        }
        btnLens.alpha = if (lensChoices.size > 1) 1f else 0.75f
    }

    private fun showLensPicker() {
        if (stillsBusy()) {
            toast(getString(R.string.msg_capture_busy))
            return
        }
        enumerateCameras()
        if (lensChoices.isEmpty()) {
            toast(getString(R.string.msg_camera_error, "no cameras"))
            return
        }
        val selected = lensChoices.indexOfFirst {
            it.cameraId == (caps?.cameraId ?: settings.lastCameraId)
        }.takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(this)
            .setTitle(R.string.lens_picker_title)
            .setSingleChoiceItems(lensChoices.map { it.label }.toTypedArray(), selected) { dialog, which ->
                dialog.dismiss()
                selectLens(which)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun selectLens(index: Int) {
        val choice = lensChoices.getOrNull(index) ?: return
        if (choice.cameraId == requestedCameraId && caps?.cameraId == choice.cameraId) return
        cameraIndex = index
        settings.lastCameraId = choice.cameraId
        requestedCameraId = null
        caps = null
        lastResult = null
        torchOn = false
        settings.torchOn = false
        controller.setTorch(false)
        btnTorch.setTextColor(ContextCompat.getColor(this, R.color.cine_text))
        updateLensButton(choice.cameraId)
        openCameraIfReady()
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
        cameraCaps = c
        buildSliderRanges(c)
        // Video mode is per camera: re-run the hardware check whenever the lens changes.
        if (videoRequested) applyVideoMode()

        var fmt = settings.captureFormat
        if (!c.hasRaw && fmt != SettingsRepository.FORMAT_JPEG) {
            fmt = SettingsRepository.FORMAT_JPEG
            settings.captureFormat = fmt
            controller.setCaptureFormat(formatFromSetting(fmt))
        }
        updateFormatBadge()
        resetManualDefaults()
        // Reopen the lens exactly as it was left (manual positions are saved per lens).
        restoreManualState(c)
        updateAspect()  // resolution labels need the still sizes of this camera
        btnTorch.alpha = if (c.flashAvailable) 1f else 0.4f
        requestedCameraId = c.cameraId
        updateLensButton(c.cameraId)
        syncZoomDial()
        pendingZoomMm?.let { mm ->
            pendingZoomMm = null
            mainHandler.post { zoomToPreset(mm) }
        }
    }

    override fun onPreviewStarted(pSize: Size, aSize: Size?, vf: PreviewGeometry.Viewfinder) {
        previewSize = pSize
        analysisSize = aSize
        viewfinder = vf
        // Histogram / peaking need the YUV analysis stream; tell the user when this
        // camera mode could not provide it instead of silently showing nothing.
        if (aSize == null && analysisWanted() && !analysisWarned) {
            analysisWarned = true
            toast("Histogram, peaking and zebra are not available in this camera mode")
        }
        if (aSize != null) analysisWarned = false
        restoreTorchIfNeeded()
        updateAspect()
        preview.post { layoutPreview() }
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
        lastSavedUri = uri
        if (thumbnail != null) {
            thumbView.setImageBitmap(thumbnail)
            bumpThumb()
        }
    }

    override fun onStillError(message: String) {
        toast(getString(R.string.msg_save_failed, message))
    }

    /** The red badge counts shots not yet written. It pops for each new shot and dims the thumbnail while work is pending. */
    override fun onRecordingChanged(recording: Boolean) {
        shutterDrawable.setRecording(recording)
        mainHandler.removeCallbacks(recordTick)
        if (recording) {
            recordStartMs = SystemClock.elapsedRealtime()
            updateRecordPill()
            Feedback.slide(recordPill, true)
            mainHandler.post(recordTick)
        } else {
            Feedback.slide(recordPill, false)
        }
    }

    override fun onVideoSaved(name: String) {
        toast(getString(R.string.msg_video_saved, name))
    }

    override fun onVideoNote(message: String) {
        // A 10-bit fallback changes the plan in use, so the section must follow it.
        refreshVideoUi()
        toast(message)
    }

    override fun onStillQueueChanged(pending: Int) {
        val grew = pending > lastBadgeCount
        lastBadgeCount = pending
        stillBadge.text = pending.toString()
        if (pending > 0) {
            if (stillBadge.visibility != View.VISIBLE) {
                stillBadge.visibility = View.VISIBLE
                stillBadge.alpha = 0f
            }
            Feedback.spring(stillBadge, DynamicAnimation.ALPHA, 1f, 420f, 1f)
            if (grew) {
                stillBadge.scaleX = 1.45f
                stillBadge.scaleY = 1.45f
                Feedback.spring(stillBadge, DynamicAnimation.SCALE_X, 1f, 480f, 0.42f)
                Feedback.spring(stillBadge, DynamicAnimation.SCALE_Y, 1f, 480f, 0.42f)
            }
            Feedback.spring(thumbView, DynamicAnimation.ALPHA, 0.45f, 300f, 1f)
        } else {
            Feedback.spring(stillBadge, DynamicAnimation.ALPHA, 0f, 420f, 1f) {
                if (lastBadgeCount == 0) stillBadge.visibility = View.GONE
            }
            Feedback.spring(thumbView, DynamicAnimation.ALPHA, 1f, 300f, 0.8f)
        }
    }

    override fun onCameraError(message: String) {
        requestedCameraId = null
        // A preset waiting for a lens that failed to open must not fire on some later camera start.
        pendingZoomMm = null
        // No camera is open now, so the dial must not keep the presets of the lost lens.
        syncZoomDial()
        stopBurst()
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
            "tint" to getString(R.string.ctrl_tint),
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
        // ISO: the device's own minimum and maximum, so a device reporting 12 offers 12.
        isoList = ManualPresets.isoLadder(c.isoRange)

        shutterList = ManualPresets.SHUTTER_NS.filter {
            c.expRange?.contains(it) ?: false
        }.toLongArray()

        focusList = if (c.supportsManualFocus) {
            ManualPresets.focusLadder(c.minFocusDistance)
        } else {
            FloatArray(0)
        }

        // ISO
        sliders["iso"]?.apply {
            supportsAuto = true
            setMax(isoList.size - 1)
            // Tapping AUTO starts near ISO 100.
            defaultManualProgress = isoList.indices.minByOrNull {
                kotlin.math.abs(isoList[it] - 100)
            } ?: 0
            setSliderEnabled(isoList.isNotEmpty())
            formatter = if (isoList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> isoList.getOrElse(p) { 0 }.toString() }
            }
            setAutoSilently()
        }

        // Shutter
        sliders["shutter"]?.apply {
            supportsAuto = true
            setMax(shutterList.size - 1)
            // Tapping AUTO starts near 1/60 s.
            defaultManualProgress = shutterList.indices.minByOrNull {
                kotlin.math.abs(shutterList[it] - 16_666_667L)
            } ?: 0
            setSliderEnabled(shutterList.isNotEmpty())
            formatter = if (shutterList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> ManualPresets.formatShutter(shutterList.getOrElse(p) { 0L }) }
            }
            setAutoSilently()
        }

        // EV
        val aeRange = c.aeCompRange
        val aeStep = c.aeCompStep
        if (aeRange != null && aeStep != null && aeRange.upper > aeRange.lower) {
            evCenter = -aeRange.lower
            val maxProgress = aeRange.upper - aeRange.lower
            sliders["ev"]?.apply {
                setMax(maxProgress)
                neutralProgress = evCenter
                setSliderEnabled(true)
                formatter = { p ->
                    if (manual.iso != null || manual.exposureNs != null) {
                        "MANUAL"
                    } else {
                        ManualPresets.formatEv(aeRange.lower + p, aeStep)
                    }
                }
                setProgressSilently(evCenter)
            }
            // Camera2 compensation is expressed in steps from zero; the seekbar
            // progress is offset by -range.lower, so the neutral slider position
            // must still issue exactly 0 (not +2 EV on common devices).
            evSteps = 0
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
            supportsAuto = true
            setMax(focusList.size - 1)
            setSliderEnabled(focusList.isNotEmpty())
            formatter = if (focusList.isEmpty()) {
                { _ -> "—" }
            } else {
                { p -> ManualPresets.formatFocus(focusList.getOrElse(p) { 0f }, c.focusIsDiopters) }
            }
            setAutoSilently()
        }

        // White balance
        sliders["wb"]?.apply {
            supportsAuto = true
            setMax(ManualPresets.WB_PROGRESS_MAX)
            defaultManualProgress = ManualPresets.progressForKelvin(ManualPresets.WB_NEUTRAL_K)
            setSliderEnabled(c.supportsManualWb)
            formatter = if (!c.supportsManualWb) {
                { _ -> "—" }
            } else {
                { p -> ManualPresets.formatWb(ManualPresets.kelvinForProgress(p)) }
            }
            setAutoSilently()
        }

        // Honor the maximum zoom advertised by this specific camera. Sending a
        // crop beyond the HAL's limit can be silently clamped or rejected.
        maxZoomFactor = c.maxDigitalZoom.coerceIn(1f, ManualPresets.ZOOM_MAX_FACTOR)
        // Tint: centred on neutral (0). Progress = tint + TINT_MAX.
        sliders["tint"]?.apply {
            setMax(ManualPresets.TINT_MAX * 2)
            neutralProgress = ManualPresets.TINT_MAX
            setSliderEnabled(true)
            formatter = { p -> ManualPresets.formatTint(p - ManualPresets.TINT_MAX) }
            setProgressSilently(ManualPresets.TINT_MAX)
        }

        sliders["zoom"]?.apply {
            setMax(ManualPresets.ZOOM_PROGRESS_MAX)
            setSliderEnabled(c.activeArray != null && maxZoomFactor > 1f)
            formatter = { p ->
                ManualPresets.formatZoom(ManualPresets.zoomForProgress(p, maxZoomFactor))
            }
            setProgressSilently(0)
        }
    }

    /** Manual controls saved per lens and restored when the camera opens. */
    private val MANUAL_KEYS = listOf("iso", "shutter", "ev", "focus", "wb", "tint", "zoom")

    /** Re-applies the saved manual positions for this lens. Runs after the defaults are set. */
    private fun restoreManualState(c: CameraCapabilities) {
        for (key in MANUAL_KEYS) {
            val s = sliders[key] ?: continue
            val saved = settings.manualPos(c.cameraId, key)
            if (saved == SettingsRepository.MANUAL_UNSET) continue
            if (s.supportsAuto && saved < 0) {
                s.setAutoSilently()
                onSliderChanged(key, -1)
            } else if (saved >= 0) {
                val p = saved.coerceIn(0, s.maxProgress)
                s.setProgressSilently(p)
                onSliderChanged(key, p)
            }
        }
    }

    /** Saves every manual control position for the current lens, so a restart reopens it as left. */
    private fun persistManualState() {
        val id = caps?.cameraId ?: return
        for (key in MANUAL_KEYS) {
            val s = sliders[key] ?: continue
            val value = when {
                key == "ev" || key == "tint" || key == "zoom" -> s.getProgress()
                s.isManual -> s.getProgress()
                else -> SettingsRepository.MANUAL_AUTO
            }
            settings.setManualPos(id, key, value)
        }
    }

    /** Turns the torch back on when it was left on. Runs once the preview session is live. */
    private fun restoreTorchIfNeeded() {
        val c = caps ?: return
        if (!c.flashAvailable || !settings.torchOn || torchOn) return
        torchOn = true
        controller.setTorch(true)
        btnTorch.setTextColor(ContextCompat.getColor(this, R.color.cine_accent))
    }

    private fun resetManualDefaults() {
        manual = ManualParams()
        evSteps = 0
        sliders["iso"]?.setAutoSilently()
        sliders["shutter"]?.setAutoSilently()
        sliders["ev"]?.setProgressSilently(evCenter)
        sliders["focus"]?.setAutoSilently()
        sliders["wb"]?.setAutoSilently()
        sliders["tint"]?.setProgressSilently(ManualPresets.TINT_MAX)
        sliders["zoom"]?.setProgressSilently(0)
        updateExposureControlState()
        updatePeaking()
        controller.setManual(manual, evSteps)
        lastHudText = ""
        hudText.visibility = View.INVISIBLE
    }

    /** EV compensation is ignored by Camera2 while manual ISO/shutter turns AE off. */
    private fun updateExposureControlState() {
        val slider = sliders["ev"] ?: return
        val hasEvRange = caps?.aeCompRange?.let { it.upper > it.lower } == true
        val manualExposure = manual.iso != null || manual.exposureNs != null
        slider.setSliderEnabled(hasEvRange && !manualExposure)
        slider.setProgressSilently(slider.getProgress())
    }

    private fun onSliderChanged(key: String, p: Int) {
        when (key) {
            "iso" -> {
                val iso = if (p < 0) null else isoList.getOrNull(p)
                manual = manual.copy(iso = iso)
            }
            "shutter" -> {
                val exp = if (p < 0) null else shutterList.getOrNull(p)
                manual = manual.copy(exposureNs = exp)
            }
            "focus" -> {
                val d = if (p < 0) null else focusList.getOrNull(p)
                manual = manual.copy(focusDistance = d)
                focusTouchedAt = System.currentTimeMillis()
            }
            "wb" -> {
                val k = if (p < 0) null else ManualPresets.kelvinForProgress(p)
                manual = manual.copy(wbKelvin = k)
            }
            "tint" -> {
                manual = manual.copy(tint = p - ManualPresets.TINT_MAX)
            }
            "zoom" -> {
                manual = manual.copy(zoom = ManualPresets.zoomForProgress(p, maxZoomFactor))
                zoomDial.setZoom(manual.zoom)
            }
            "ev" -> {
                // Progress 0..max maps to (aeCompRange.lower + p); evCenter = -lower.
                evSteps = p - evCenter
            }
        }
        updateExposureControlState()
        updatePeaking()
        scheduleApply()
    }

    // =======================================================================
    // Focus peaking: manual focus only, with colour and behaviour from settings
    // =======================================================================

    /** Last time the focus control was changed; drives "while adjusting" peaking. */
    private var focusTouchedAt = 0L
    private val peakingHideRunnable = Runnable { updatePeaking() }

    /**
     * Peaking is drawn only while focus is manual. In "while adjusting" mode it stays
     * on for [PEAK_HOLD_MS] after the last focus change, then fades out.
     */
    private fun updatePeaking() {
        val manualFocus = manual.focusDistance != null
        val always = settings.peakingMode == SettingsRepository.PEAKING_ALWAYS
        val adjusting = System.currentTimeMillis() - focusTouchedAt < PEAK_HOLD_MS
        val on = settings.peaking && manualFocus && (always || adjusting)
        fadeView(peakingOverlay, on)
        controller.peakingEnabled = on
        controller.peakingArgb = settings.peakingArgb

        mainHandler.removeCallbacks(peakingHideRunnable)
        if (settings.peaking && manualFocus && !always && adjusting) {
            mainHandler.postDelayed(peakingHideRunnable, PEAK_HOLD_MS)
        }
    }

    /** True when any feature needs the YUV analysis stream. */
    private fun analysisWanted(): Boolean =
        settings.histogram || settings.peaking || settings.zebra ||
            settings.scopeMode != 0 || settings.falseColour

    /** Fades a view in or out, then hides it when the fade-out ends. */
    /** Shutter steps in degrees; null is AUTO. Cycles to the next angle above the current one. */
    private val SHUTTER_ANGLES: List<Double?> = listOf(null, 45.0, 90.0, 144.0, 172.8, 180.0, 270.0)

    /** Sets the exposure from the next shutter angle; past the last one it returns to AUTO. */
    private fun stepShutter() {
        val fps = settings.cineFps
        val current = manual.exposureNs?.let { ManualPresets.shutterAngle(it, fps) } ?: -1.0
        val idx = SHUTTER_ANGLES.indexOfFirst { it != null && it > current + 0.5 }
        val pick = if (idx < 0) null else SHUTTER_ANGLES[idx]
        manual = manual.copy(exposureNs = pick?.let { ManualPresets.exposureForAngle(it, fps) })
        // Same path as the shutter slider: keep the slider position, EV state and HUD in step.
        manual.exposureNs?.let { ns ->
            if (shutterList.isNotEmpty()) {
                val idx = shutterList.indices.minByOrNull { kotlin.math.abs(shutterList[it] - ns) } ?: 0
                sliders["shutter"]?.setProgressSilently(idx)
            }
        }
        updateExposureControlState()
        scheduleApply()
        applyAnalysisSettings()
        toast(pick?.let { "Shutter ${ManualPresets.formatAngle(ManualPresets.exposureForAngle(it, fps), fps)}" } ?: "Shutter AUTO")
    }

    private fun fadeView(v: View, show: Boolean, duration: Long = 200L) {
        v.animate().cancel()
        if (show) {
            if (v.visibility != View.VISIBLE) {
                v.alpha = 0f
                v.visibility = View.VISIBLE
            }
            v.animate().alpha(1f).setDuration(duration).start()
        } else {
            if (v.visibility != View.VISIBLE) return
            v.animate().alpha(0f).setDuration(duration).withEndAction {
                v.visibility = View.GONE
                v.alpha = 1f
            }.start()
        }
    }

    private fun scheduleApply() {
        pendingApply?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            controller.setManual(manual, evSteps)
            persistManualState()
            updateHud()
            zoomDial.setZoom(manual.zoom)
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

        val iso = manual.iso ?: res?.get(ResultKeys.SENSITIVITY)
        if (iso != null) parts.add("ISO $iso")

        val exp = manual.exposureNs ?: res?.get(ResultKeys.EXPOSURE_TIME)
        if (exp != null) {
            parts.add(
                ManualPresets.formatShutter(exp) + " " +
                    ManualPresets.formatAngle(exp, settings.cineFps)
            )
        }

        if (manual.iso == null && manual.exposureNs == null) {
            parts.add("EV ${ManualPresets.formatEv(evSteps, c.aeCompStep)}")
        }

        val manualFocus = manual.focusDistance
        val focus = manualFocus ?: res?.get(ResultKeys.FOCUS_DISTANCE)?.takeIf { it > 0f }
        if (focus != null) parts.add(ManualPresets.formatFocus(focus, c.focusIsDiopters))
        if (manualFocus != null) parts.add("MF")

        if (manual.wbKelvin != null) {
            parts.add(ManualPresets.formatWb(manual.wbKelvin!!))
        } else {
            parts.add("AWB")
        }
        if (manual.tint != 0) parts.add("TINT ${ManualPresets.formatTint(manual.tint)}")
        if (controller.isFocusLocked) parts.add(getString(R.string.hud_lock))

        parts.add(ManualPresets.formatZoom(manual.zoom))

        // CONTROL_AF_STATE only means something while autofocus is in charge.
        if (manualFocus == null) {
            when (res?.get(ResultKeys.AF_STATE)) {
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN ->
                    parts.add("AF·SCAN")
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ->
                    parts.add("AF·OK")
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ->
                    parts.add("AF·LOCK")
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED,
                android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED ->
                    parts.add("AF·FAIL")
            }
        }

        val text = parts.joinToString("  ·  ")
        if (text != lastHudText) {
            lastHudText = text
            hudText.text = text
            hudText.visibility = View.VISIBLE
        }
    }

    /** CaptureResult declares its own Key objects — CaptureRequest keys cannot be used with get(). */
    private object ResultKeys {
        val SENSITIVITY = android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY
        val EXPOSURE_TIME = android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME
        val FOCUS_DISTANCE = android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE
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
            settings.torchOn = torchOn
            controller.setTorch(torchOn)
            btnTorch.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (torchOn) R.color.cine_accent else R.color.cine_text
                )
            )
        }

        btnLens.setOnClickListener { showLensPicker() }

        btnOverlays.setOnClickListener { setOverlaySheet(!overlayOpen) }
        Feedback.attachPress(btnOverlays)
        // Every top-bar and sheet control shares one press feel.
        listOf(
            btnTorch, btnLens, btnGrid, btnRatio, btnHistogram, btnPeaking, btnZebra,
            btnTimer, btnScope, btnFalse, btnDesq, btnShutter
        ).forEach { Feedback.attachPress(it) }

        btnSettings.setOnClickListener {
            // A short press pulse (about 90 ms) before opening settings. Kept small so it is cheap on every device.
            btnSettings.animate().cancel()
            btnSettings.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90L)
                .withEndAction {
                    btnSettings.scaleX = 1f
                    btnSettings.scaleY = 1f
                    startActivity(Intent(this, SettingsActivity::class.java))
                }
                .start()
        }

        btnGrid.setOnClickListener {
            val names = resources.getStringArray(R.array.grid_entries)
            settings.gridType = (settings.gridType + 1) % names.size
            gridView.gridType = settings.gridType
            toast(names[settings.gridType])
        }

        btnRatio.setOnClickListener { showAspectPicker() }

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

        btnZebra.setOnClickListener {
            settings.zebra = !settings.zebra
            applyAnalysisSettings()
            toast(if (settings.zebra) "Zebra stripes ON" else "Zebra stripes OFF")
        }

        btnScope.setOnClickListener {
            settings.scopeMode = (settings.scopeMode + 1) % 4
            applyAnalysisSettings()
            toast(
                when (settings.scopeMode) {
                    1 -> "Waveform (luma, IRE)"
                    2 -> "RGB parade"
                    3 -> "Vectorscope with skin-tone line"
                    else -> "Scope OFF"
                }
            )
        }

        btnFalse.setOnClickListener {
            settings.falseColour = !settings.falseColour
            applyAnalysisSettings()
            toast(if (settings.falseColour) "False colour ON" else "False colour OFF")
        }

        btnDesq.setOnClickListener {
            settings.desqueezeIndex =
                (settings.desqueezeIndex + 1) % com.cineraw.app.SettingsRepository.DESQUEEZE_STEPS.size
            applyAnalysisSettings()
            preview.post { layoutPreview() }
            toast(
                if (settings.desqueezeIndex == 0) "Anamorphic preview OFF"
                else "Anamorphic preview ${settings.desqueezeFactor}×"
            )
        }

        btnShutter.setOnClickListener { stepShutter() }
        btnShutter.setOnLongClickListener {
            val steps = com.cineraw.app.SettingsRepository.CINE_FPS_STEPS
            val next = steps[(steps.indexOf(settings.cineFps).coerceAtLeast(0) + 1) % steps.size]
            settings.cineFps = next
            updateHud()
            applyAnalysisSettings()
            toast("Shutter angle frame rate $next fps")
            true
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
            if (stillsBusy()) {
                toast(getString(R.string.msg_capture_busy))
                return@setOnClickListener
            }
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

    // =======================================================================
    // Shutter: queued taps, hold-to-burst, slide-to-lock, processing badge
    // =======================================================================

    // =======================================================================
    // Photo / video: mode strip, video section, hardware check, recording
    // =======================================================================

    private var cameraCaps: CameraCapabilities? = null
    /** The user chose VIDEO. Stays true only while the hardware check passes. */
    private var videoRequested = false
    /** What this camera's encoders and sensor can record. Read once per camera. */
    private var videoHw: VideoHardware? = null
    private var videoHwCamera: String? = null
    /** Why video last refused to start, shown in the section. */
    private var videoRefusal: String? = null
    /** Video settings the current plan was checked with. A change re-runs the check. */
    private var appliedKey = ""
    private var bitrateLowerMbps = 0
    private var recordStartMs = 0L
    private val recordTick = object : Runnable {
        override fun run() {
            updateRecordPill()
            mainHandler.postDelayed(this, 500L)
        }
    }
    private val videoApply = Runnable {
        if (videoRequested && !controller.isRecording) applyVideoMode()
    }

    private fun settingsKey(): String = listOf(
        settings.videoCodec, settings.videoTenBit, settings.videoResolution, settings.videoFps,
        settings.videoBitrate, settings.videoColour, settings.videoContainer
    ).joinToString("|")

    private fun choiceFromSettings() = VideoChoice(
        codec = settings.videoCodec,
        tenBit = settings.videoTenBit,
        resolution = settings.videoResolution,
        fps = settings.videoFps,
        bitrateMbps = settings.videoBitrate,
        colour = settings.videoColour,
        container = settings.videoContainer
    )

    /** The phone's video hardware for the open camera. Read once per camera. */
    private fun hardware(): VideoHardware? {
        val c = cameraCaps ?: return null
        videoHw?.let { if (videoHwCamera == c.cameraId) return it }
        val hw = VideoProbe.read(this, c.characteristics)
        videoHw = hw
        videoHwCamera = c.cameraId
        return hw
    }

    private fun setupVideoSection() {
        modePhoto.setOnClickListener { setVideoRequested(false) }
        modeVideo.setOnClickListener { setVideoRequested(true) }
        Feedback.attachPress(modePhoto)
        Feedback.attachPress(modeVideo)
        codecHevc.setOnClickListener { chooseVideo { settings.videoCodec = VideoCodec.HEVC } }
        codecAvc.setOnClickListener { chooseVideo { settings.videoCodec = VideoCodec.AVC } }
        bitTen.setOnClickListener { chooseVideo { settings.videoTenBit = true } }
        bitEight.setOnClickListener { chooseVideo { settings.videoTenBit = false } }
        for (view in listOf(codecHevc, codecAvc, bitTen, bitEight)) Feedback.attachPress(view)
        bitrateSlider.neutralProgress = -1
        bitrateSlider.setLabel(getString(R.string.video_bitrate))
        bitrateSlider.onUserProgress = { progress ->
            settings.videoBitrate = progress + bitrateLowerMbps
            if (videoRequested) {
                mainHandler.removeCallbacks(videoApply)
                mainHandler.postDelayed(videoApply, 350L)
            }
        }
        refreshVideoUi()
    }

    /** Changes one setting. Video mode, if on, is checked again with the new choice. */
    private fun chooseVideo(change: () -> Unit) {
        if (controller.isRecording) {
            toast(getString(R.string.msg_video_stop_first))
            return
        }
        change()
        if (videoRequested) applyVideoMode() else refreshVideoUi()
    }

    private fun setVideoRequested(video: Boolean) {
        if (video == videoRequested) return
        if (!video) {
            if (controller.isRecording) {
                toast(getString(R.string.msg_video_stop_first))
                return
            }
            videoCheckSeq++
            videoRequested = false
            videoRefusal = null
            controller.setVideoMode(false, null)
            refreshVideoUi()
            return
        }
        videoRequested = true
        applyVideoMode()
    }

    /** Bumped on every change, so a check that finishes late cannot switch video on. */
    private var videoCheckSeq = 0

    /**
     * Checks the phone for the chosen setup on a worker thread, since the encoder checks take time.
     * When the check finishes, the session switches to video. If nothing the user asked for works,
     * video stays off and the reason is shown.
     */
    private fun applyVideoMode() {
        if (cameraCaps == null) {
            refuseVideo(getString(R.string.video_camera_not_ready))
            return
        }
        appliedKey = settingsKey()
        val hw = hardware()
        if (hw == null || hw.codecs().isEmpty()) {
            refuseVideo(getString(R.string.video_no_encoder))
            return
        }
        val env = VideoProbe.env(this)
        val choice = choiceFromSettings()
        val seq = ++videoCheckSeq
        videoStatus.text = getString(R.string.video_checking)
        Thread({
            val outcome = VideoProbe.choose(hw, choice, env)
            mainHandler.post {
                if (seq == videoCheckSeq && videoRequested) finishVideoMode(outcome)
            }
        }, "cineraw-video-check").start()
    }

    /** Runs on the UI thread with the result of [applyVideoMode]. */
    private fun finishVideoMode(outcome: VideoOutcome) {
        val chosen = outcome.plan
        if (chosen == null || !controller.setVideoMode(true, chosen)) {
            refuseVideo(outcome.reasons.firstOrNull() ?: getString(R.string.video_camera_not_ready))
            return
        }
        videoRequested = true
        videoRefusal = null
        refreshVideoUi()
    }

    private fun refuseVideo(reason: String) {
        videoRequested = false
        videoRefusal = reason
        controller.setVideoMode(false, null)
        toast(getString(R.string.msg_video_gate_failed, reason))
        refreshVideoUi()
    }

    private fun chip(text: String, selected: Boolean, row: LinearLayout, onTap: () -> Unit): TextView {
        val view = LayoutInflater.from(this).inflate(R.layout.item_video_chip, row, false) as TextView
        view.text = text
        selectChip(view, selected)
        view.setOnClickListener { onTap() }
        Feedback.attachPress(view)
        return view
    }

    private fun selectChip(view: TextView, selected: Boolean) {
        view.setTextColor(ContextCompat.getColor(this, if (selected) R.color.cine_accent else R.color.cine_text))
    }

    private fun refreshVideoUi() {
        val on = videoRequested
        modePhoto.setTextColor(ContextCompat.getColor(this, if (on) R.color.cine_text_dim else R.color.cine_accent))
        modeVideo.setTextColor(ContextCompat.getColor(this, if (on) R.color.cine_accent else R.color.cine_text_dim))
        Feedback.slide(videoSection, on)

        val hw = hardware()
        val codecs = hw?.codecs().orEmpty()
        val shown = if (hw != null && codecs.isNotEmpty()) {
            VideoProbe.normalize(hw, choiceFromSettings()).first
        } else {
            choiceFromSettings()
        }

        codecHevc.visibility = if (VideoCodec.HEVC in codecs) VISIBLE else GONE
        codecAvc.visibility = if (VideoCodec.AVC in codecs) VISIBLE else GONE
        selectChip(codecHevc, shown.codec == VideoCodec.HEVC)
        selectChip(codecAvc, shown.codec == VideoCodec.AVC)

        val depths = hw?.bitDepths(shown.codec).orEmpty()
        bitTen.visibility = if (true in depths) VISIBLE else GONE
        bitEight.visibility = if (false in depths) VISIBLE else GONE
        selectChip(bitTen, shown.tenBit)
        selectChip(bitEight, !shown.tenBit)

        resRow.removeAllViews()
        fpsRow.removeAllViews()
        if (hw != null && codecs.isNotEmpty()) {
            for (r in hw.resolutions(shown.codec, shown.tenBit)) {
                val index = VideoResolutions.ALL.indexOf(r)
                resRow.addView(chip(r.label, index == shown.resolution, resRow) {
                    chooseVideo { settings.videoResolution = index }
                })
            }
            val res = VideoResolutions.ALL[shown.resolution]
            for (f in hw.fpsOptions(shown.codec, shown.tenBit, res)) {
                fpsRow.addView(chip("$f", f == shown.fps, fpsRow) {
                    chooseVideo { settings.videoFps = f }
                })
            }
        }

        val range = hw?.bitrateRange(shown.codec)
        if (range != null && range.upper > range.lower) {
            bitrateLowerMbps = range.lower / 1_000_000
            val upperMbps = range.upper / 1_000_000
            val lower = bitrateLowerMbps
            bitrateSlider.setMax(upperMbps - lower)
            bitrateSlider.formatter = { p -> "${p + lower} Mb/s" }
            val current = if (shown.bitrateMbps > 0) shown.bitrateMbps else upperMbps
            bitrateSlider.setProgressSilently((current - lower).coerceIn(0, upperMbps - lower))
            bitrateSlider.visibility = VISIBLE
        } else {
            bitrateSlider.visibility = GONE
        }

        val plan = controller.videoPlan
        videoStatus.text = when {
            !on -> ""
            plan != null -> listOfNotNull(plan.label(), plan.note).joinToString("\n")
            hw != null && codecs.isEmpty() -> getString(R.string.video_no_encoder)
            else -> videoRefusal ?: getString(R.string.video_status_idle)
        }
    }

    private fun updateRecordPill() {
        val s = (SystemClock.elapsedRealtime() - recordStartMs) / 1000L
        recordPill.text = String.format(java.util.Locale.US, "● %02d:%02d", s / 60, s % 60)
    }

    private fun toggleRecordingFromUi() {
        // Heat only stops a clip from starting. A running clip is never cut off by it.
        if (!controller.isRecording && VideoProbe.env(this).thermalBlocks) {
            toast(getString(R.string.msg_video_hot))
            rejectShot()
            return
        }
        if (!controller.toggleRecording()) {
            rejectShot()
            return
        }
        hapticConfirm(shutterButton)
    }

    private fun setupShutter() {
        shutterSound = ShutterSound(this)
        shutterDrawable = ShutterDrawable(this)
        shutterButton.setImageDrawable(shutterDrawable)
        stillBadge = findViewById(R.id.stillBadge)
        burstHolder = findViewById(R.id.burstHolder)
        burstPill = findViewById(R.id.burstPill)
        shutterButton.setOnTouchListener { v, event -> onShutterTouch(v, event) }
        shutterButton.setOnClickListener { onShutterClick() }
    }

    /**
     * A quick tap queues one shot. Holding past [BURST_HOLD_MS] starts a burst that runs while
     * the finger stays down. Sliding down during the hold locks it, so it keeps going after
     * release. A tap or a second press stops a locked burst.
     */
    private fun onShutterTouch(v: View, event: MotionEvent): Boolean {
        val density = resources.displayMetrics.density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressActive = true
                pressDownY = event.rawY
                burstPressStarted = false
                // No haptic here: the release tick in fireShot() is the one feel for a shot.
                Feedback.spring(v, DynamicAnimation.SCALE_X, 0.9f, 900f, 1f)
                Feedback.spring(v, DynamicAnimation.SCALE_Y, 0.9f, 900f, 1f)
                // In video mode a tap records; there is no hold-to-burst.
                if (burstState == BurstState.IDLE && !controller.videoMode) {
                    mainHandler.postDelayed(burstStart, BURST_HOLD_MS)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressActive && burstPressStarted && burstState == BurstState.HELD &&
                    event.rawY - pressDownY > LOCK_SLIDE_DP * density
                ) {
                    lockBurst()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                Feedback.spring(v, DynamicAnimation.SCALE_X, 1f, 300f, 0.55f)
                Feedback.spring(v, DynamicAnimation.SCALE_Y, 1f, 300f, 0.55f)
                mainHandler.removeCallbacks(burstStart)
                if (!pressActive) return true
                pressActive = false
                val up = event.actionMasked == MotionEvent.ACTION_UP
                when {
                    // Released without locking: the held burst ends. A locked one keeps going.
                    burstPressStarted -> if (burstState == BurstState.HELD) stopBurst()
                    // A tap on a locked burst stops it.
                    burstState == BurstState.LOCKED -> if (up) stopBurst()
                    // A normal tap: one queued shot, through the click path (also used by accessibility).
                    up -> v.performClick()
                }
            }
        }
        return true
    }

    private fun onShutterClick() {
        if (controller.videoMode) {
            toggleRecordingFromUi()
            return
        }
        if (burstState != BurstState.IDLE) {
            stopBurst()
            return
        }
        if (countdown != null) return
        val secs = settings.timerSeconds
        if (secs > 0) startCountdown(secs) else doCapture()
    }

    /** Queues one shot. A full queue makes the shutter shake and buzz instead. */
    private fun doCapture() {
        if (!fireShot()) rejectShot()
    }

    /** Queues one still, plays the sound and sends a thumbnail towards the side preview. */
    private fun fireShot(): Boolean {
        if (!controller.captureStill()) return false
        shutterSound.play(settings.shutterSound)
        Feedback.shutter(shutterButton)
        flyThumbnail()
        return true
    }

    private fun rejectShot() {
        hapticReject(shutterButton)
        val shake = 12f * resources.displayMetrics.density
        Feedback.spring(shutterButton, DynamicAnimation.TRANSLATION_X, shake, 900f, 0.3f) {
            Feedback.spring(shutterButton, DynamicAnimation.TRANSLATION_X, 0f, 380f, 0.45f)
        }
    }

    private fun startHeldBurst() {
        if (!pressActive || burstState != BurstState.IDLE || countdown != null) return
        burstPressStarted = true
        burstState = BurstState.HELD
        burstTaken = 0
        shutterDrawable.setRecording(true)
        shutterButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        mainHandler.removeCallbacks(hideBurstPill)
        Feedback.slide(burstPill, true)
        updateBurstPill()
        mainHandler.post(burstTick)
    }

    private fun lockBurst() {
        burstState = BurstState.LOCKED
        shutterDrawable.setLocked(true)
        hapticConfirm(shutterButton)
        updateBurstPill()
    }

    private fun stopBurst() {
        if (burstState == BurstState.IDLE) return
        burstState = BurstState.IDLE
        mainHandler.removeCallbacks(burstTick)
        shutterDrawable.setRecording(false)
        shutterDrawable.setLocked(false)
        updateBurstPill()
        mainHandler.removeCallbacks(hideBurstPill)
        mainHandler.postDelayed(hideBurstPill, 1600L)
    }

    /** One burst frame. Waits when the queue is full; stops at the limit or when the camera cannot shoot. */
    private fun burstStep() {
        if (burstState == BurstState.IDLE) return
        if (burstTaken >= BURST_LIMIT) {
            stopBurst()
            return
        }
        if (fireShot()) {
            burstTaken++
            shutterDrawable.pulse()
            Feedback.tick(shutterButton)
            updateBurstPill()
            mainHandler.postDelayed(burstTick, BURST_INTERVAL_MS)
        } else if (controller.stillJobCount >= CameraController.MAX_STILL_QUEUE) {
            mainHandler.postDelayed(burstTick, BURST_RETRY_MS)
        } else {
            stopBurst()
        }
    }

    private fun updateBurstPill() {
        val left = BURST_LIMIT - burstTaken
        burstPill.text = when (burstState) {
            BurstState.IDLE -> getString(R.string.burst_pill_done, burstTaken)
            BurstState.HELD -> getString(R.string.burst_pill_hold, burstTaken, left)
            BurstState.LOCKED -> getString(R.string.burst_pill_locked, burstTaken, left)
        }
        if (burstPill.visibility == View.VISIBLE) positionBurstHolder()
    }

    /** Centres the burst label over the shutter, just above it. */
    private fun positionBurstHolder() {
        val root = burstHolder.parent as View
        burstHolder.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val rootLoc = IntArray(2)
        root.getLocationInWindow(rootLoc)
        val shutLoc = IntArray(2)
        shutterButton.getLocationInWindow(shutLoc)
        val gap = 18f * resources.displayMetrics.density
        val cx = shutLoc[0] - rootLoc[0] + shutterButton.width / 2f
        burstHolder.x = cx - burstHolder.measuredWidth / 2f
        burstHolder.y = shutLoc[1] - rootLoc[1] - burstHolder.measuredHeight - gap
    }

    /** True while a burst runs or shots are queued. Settings that rebuild the camera wait for this. */
    private fun stillsBusy(): Boolean = burstState != BurstState.IDLE || controller.stillJobCount > 0

    /**
     * A copy of the live preview leaves the shutter and glides into the thumbnail, the way
     * iOS sends a new photo towards the Photos button. It is a physical spring, so it
     * overshoots slightly and settles.
     */
    private fun flyThumbnail() {
        val host = findViewById<ViewGroup>(android.R.id.content)
        val density = resources.displayMetrics.density
        val size = (56f * density).toInt()
        val snapshot = if (preview.isAvailable && preview.width > 0 && preview.height > 0) {
            val w = 160
            val h = (160f * preview.height / preview.width).toInt().coerceAtLeast(1)
            preview.getBitmap(w, h)
        } else {
            null
        }
        val fly = ImageView(this).apply {
            setImageBitmap(snapshot)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.thumb_frame)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        val hostLoc = IntArray(2)
        host.getLocationInWindow(hostLoc)
        fun centreOf(v: View): Pair<Float, Float> {
            val loc = IntArray(2)
            v.getLocationInWindow(loc)
            return (loc[0] - hostLoc[0] + v.width / 2f) to (loc[1] - hostLoc[1] + v.height / 2f)
        }
        val (sx, sy) = centreOf(shutterButton)
        val (tx, ty) = centreOf(thumbView)
        host.addView(fly, FrameLayout.LayoutParams(size, size))
        fly.x = sx - size / 2f
        fly.y = sy - size / 2f
        fly.alpha = 0f
        fly.scaleX = 0.5f
        fly.scaleY = 0.5f
        Feedback.spring(fly, DynamicAnimation.ALPHA, 1f, 500f, 1f)
        Feedback.spring(fly, DynamicAnimation.SCALE_X, 0.86f, 260f, 0.78f)
        Feedback.spring(fly, DynamicAnimation.SCALE_Y, 0.86f, 260f, 0.78f)
        Feedback.spring(fly, DynamicAnimation.Y, ty - size / 2f, 170f, 0.84f)
        Feedback.spring(fly, DynamicAnimation.X, tx - size / 2f, 170f, 0.84f) {
            Feedback.spring(fly, DynamicAnimation.ALPHA, 0f, 520f, 1f) {
                host.removeView(fly)
            }
        }
    }

    private fun bumpThumb() {
        thumbView.scaleX = 0.92f
        thumbView.scaleY = 0.92f
        Feedback.spring(thumbView, DynamicAnimation.SCALE_X, 1f, 420f, 0.5f)
        Feedback.spring(thumbView, DynamicAnimation.SCALE_Y, 1f, 420f, 0.5f)
    }

    /** Haptic for a confirmed change, such as locking a burst. */
    private fun hapticConfirm(v: View) {
        v.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.LONG_PRESS
        )
    }

    /** Haptic for a refused action, such as a full queue. */
    private fun hapticReject(v: View) {
        v.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
        )
    }


    // =======================================================================
    // Touch: tap-to-focus + pinch zoom
    // =======================================================================

    private fun setupTouch() {
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                onTap(e)
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                toggleFocusLock()
            }
        })
        val scales = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoomSpring?.cancel()
                    zoomSpring = null
                    val f = (manual.zoom * detector.scaleFactor)
                        .coerceIn(1f, maxZoomFactor)
                    manual = manual.copy(zoom = f)
                    zoomDial.setZoom(f)
                    sliders["zoom"]?.setProgressSilently(
                        ManualPresets.progressForZoom(f, maxZoomFactor)
                    )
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

    /** Long press: AF + AE lock at the current focus, or unlock. */
    private fun toggleFocusLock() {
        if (caps == null) return
        val result = controller.toggleFocusLock()
        val msg = when (result) {
            true -> getString(R.string.lock_on)
            false -> getString(R.string.lock_off)
            null -> getString(R.string.lock_unavailable)
        }
        toast(msg)
        updateHud()
    }

    private fun onTap(e: MotionEvent) {
        if (caps == null) return
        showFocusReticle(e.rawX, e.rawY)

        // Event coordinates are in the TextureView's own unrotated frame (Android
        // maps touches through the view rotation), which is the sensor-corrected
        // content. The controller maps that to the raw sensor frame for metering.
        val w = max(1, preview.width).toFloat()
        val h = max(1, preview.height).toFloat()
        controller.startMetering(e.x / w, e.y / h)
    }

    private fun showFocusReticle(rawX: Float, rawY: Float) {
        val parentLoc = IntArray(2)
        (focusReticle.parent as? View)?.getLocationOnScreen(parentLoc)
        focusReticle.translationX = rawX - parentLoc[0] - focusReticle.width / 2f
        focusReticle.translationY = rawY - parentLoc[1] - focusReticle.height / 2f
        focusReticle.play()
    }

    // =======================================================================
    // Zoom presets: 35 / 50 / 85 mm, framed from each lens' focal list
    // =======================================================================

    private val zoomDialListener = object : ZoomDial.Listener {
        override fun onPresetTapped(mm: Int) = zoomToPreset(mm)

        override fun onDragZoom(zoom: Float) {
            zoomSpring?.cancel()
            zoomSpring = null
            setZoomLive(zoom)
        }

        override fun onDragEnded() = scheduleApply()
    }

    /** The camera whose lens is in use: the open one, or the one being opened. */
    private fun activeCameraId(): String? = caps?.cameraId ?: requestedCameraId

    /** Shows the dial for a rear lens with zoom, with the presets this lens can reach. */
    private fun syncZoomDial() {
        val ref = activeCameraId()?.let { lensZoomRefs[it] }
        // Keyed on the lens reference, not on caps, so the dial stays put while a lens reopens.
        val show = ref != null && ref.maxZoom > 1f
        if (show && zoomDial.visibility != View.VISIBLE) Feedback.slide(zoomDial, true)
        if (!show && zoomDial.visibility == View.VISIBLE) Feedback.slide(zoomDial, false)
        if (ref != null) {
            // A preset is available when any rear lens can frame it.
            zoomDial.configure(
                ref.nativeMm,
                ref.maxZoom,
                BooleanArray(ZoomPresets.TARGETS_MM.size) { i ->
                    ZoomPresets.bestLens(ZoomPresets.TARGETS_MM[i].toFloat(), lensZoomRefs.values) != null
                }
            )
        }
        zoomDial.setZoom(manual.zoom)
    }

    /**
     * Frames a preset on the rear lens that needs the smallest crop for it (the sharpest
     * framing). If that is the lens already open, the zoom springs there. If it is another
     * lens, that lens is opened and the preset is applied once it is up, like Samsung switching
     * to its telephoto. If no lens can frame it, nothing changes.
     */
    private fun zoomToPreset(mm: Int) {
        val target = mm.toFloat()
        val id = activeCameraId()
        val best = ZoomPresets.bestLens(target, lensZoomRefs.values)
        if (best == null) {
            toast(getString(R.string.zoom_unreachable, mm))
            return
        }
        if (best.cameraId == id) {
            animateZoomTo(ZoomPresets.zoomFor(target, best.nativeMm))
            return
        }
        val index = lensChoices.indexOfFirst { it.cameraId == best.cameraId }
        if (index < 0) {
            toast(getString(R.string.zoom_unreachable, mm))
            return
        }
        if (stillsBusy()) {
            toast(getString(R.string.msg_capture_busy))
            return
        }
        pendingZoomMm = mm
        selectLens(index)
    }

    /** Springs the zoom to [target] in log space, which is how the eye judges zoom steps. */
    private fun animateZoomTo(target: Float) {
        zoomSpring?.cancel()
        zoomSpring = Feedback.springValue(
            zoomDial,
            ln(max(1f, manual.zoom)),
            ln(max(1f, target)),
            stiffness = ZOOM_SPRING_STIFFNESS,
            ratio = ZOOM_SPRING_RATIO,
            onUpdate = { logZoom -> setZoomLive(exp(logZoom)) },
            onEnd = {
                zoomSpring = null
                setZoomLive(target)
                scheduleApply()
            }
        )
    }

    /** Applies a zoom value now (throttled), without the apply debounce used by the sliders. */
    private fun setZoomLive(zoom: Float) {
        val z = zoom.coerceIn(1f, max(1f, maxZoomFactor))
        manual = manual.copy(zoom = z)
        sliders["zoom"]?.setProgressSilently(ManualPresets.progressForZoom(z, maxZoomFactor))
        zoomDial.setZoom(z)
        val now = SystemClock.uptimeMillis()
        if (now - lastZoomApplyMs >= ZOOM_APPLY_INTERVAL_MS) {
            lastZoomApplyMs = now
            controller.setManual(manual, evSteps)
        }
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
                controller.attachTexture(surfaceTexture)
                openCameraIfReady()
            }

            override fun onSurfaceTextureSizeChanged(
                surfaceTexture: android.graphics.SurfaceTexture, width: Int, height: Int
            ) {
                // Intentionally empty: the preview view is sized by layoutPreview().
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
        // A view can already own a SurfaceTexture by the time the listener is
        // installed (for example after a quick Activity recreation).
        if (preview.isAvailable) {
            preview.surfaceTexture?.let { surfaceTexture ->
                textureReady = true
                controller.attachTexture(surfaceTexture)
                openCameraIfReady()
            }
        }
    }

    /**
     * Lays out the viewfinder and the peaking overlay.
     *
     * - The TextureView gets the sensor-corrected content aspect (the framework
     *   already rotates frames by the sensor angle) and only the display rotation,
     *   so the frame is upright and unstretched.
     * - The peaking overlay is fed raw analysis frames, so it gets the full
     *   sensor + display rotation and the raw analysis aspect.
     *
     * Idempotent; called on every layout change and when a session starts.
     */
    /**
     * Rotation of the window, as a Surface.ROTATION_* value. The activity is unlocked
     * (fullUser), so this changes with the phone, and the viewfinder, the mask and the
     * saved JPEG all use it.
     */
    private fun currentDisplayRotation(): Int {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            return display?.rotation ?: android.view.Surface.ROTATION_0
        }
        @Suppress("DEPRECATION")
        return windowManager.defaultDisplay.rotation
    }

    /** Window rotated (the activity handles orientation itself, so it is not recreated). */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        controller.refreshGeometry()
        updateAspect()
        preview.post { layoutPreview() }
    }

    private fun layoutPreview() {
        val vf = viewfinder ?: return
        val root = preview.parent as? View ?: return
        val boxW = root.width
        val boxH = root.height
        if (boxW == 0 || boxH == 0) return

        // Anamorphic preview: the squeezed frame is widened along the window's horizontal axis.
        val dq = settings.desqueezeFactor
        val (cw, ch) = PreviewGeometry.desqueezeSize(
            vf.contentWidth, vf.contentHeight, vf.squeezeOnContentWidth, dq
        )
        val (vw, vh) = PreviewGeometry.previewLayoutSize(cw, ch, boxW, boxH, vf.viewRotation)
        applyLayout(preview, vw, vh, vf.viewRotation)

        // The analysis frame is raw sensor data, so its width is always the squeezed axis.
        val (aw, ah) = PreviewGeometry.desqueezeSize(
            vf.analysisWidth, vf.analysisHeight, true, dq
        )
        val (ow, oh) = PreviewGeometry.previewLayoutSize(aw, ah, boxW, boxH, vf.overlayRotation)
        applyLayout(peakingOverlay, ow, oh, vf.overlayRotation)
        applyLayout(zebraOverlay, ow, oh, vf.overlayRotation)
        applyLayout(falseOverlay, ow, oh, vf.overlayRotation)
        // The mask ratio depends on the squeeze, so it is recomputed with the layout.
        updateAspect()
    }

    private fun applyLayout(v: View, w: Int, h: Int, rotation: Int) {
        val lp = v.layoutParams as? FrameLayout.LayoutParams
        if (lp == null || lp.width != w || lp.height != h || lp.gravity != Gravity.CENTER) {
            v.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
        }
        val angle = rotation.toFloat()
        if (v.rotation != angle) v.rotation = angle
    }

    // =======================================================================
    // Aspect ratio: viewfinder mask, RATIO picker, saved JPEG crop
    // =======================================================================

    /**
     * Open gate size: the largest RAW frame the camera captures. The JPEG and the DNG are
     * both cut from this frame, so it is the honest maximum (not a marketing figure).
     */
    private fun maxStillSize(): Pair<Int, Int> {
        val c = caps ?: return 0 to 0
        // Detected per device: the captured still (binning-aware), never a marketing value.
        val size = c.sensorInfo.output
            ?: c.rawSize
            ?: c.jpegSize
            ?: c.activeArray?.let { android.util.Size(it.width(), it.height()) }
            ?: return 0 to 0
        return size.width to size.height
    }

    /** Megapixels of a w x h frame, for labels, e.g. "9.4 MP". */
    private fun mpText(w: Int, h: Int): String =
        com.cineraw.app.camera.SensorInfo.fmt(com.cineraw.app.camera.SensorInfo.mp(w, h)) + " MP"

    /** Applies the chosen ratio to the controller (JPEG crop) and the viewfinder mask. */
    private fun updateAspect() {
        val id = settings.aspectId
        val (maxW, maxH) = maxStillSize()
        val open = id == AspectRatios.OPEN_GATE_ID
        val name = AspectRatios.ratioText(id, settings.customAspectW, settings.customAspectH)
        val label = when {
            open && maxW > 0 -> "Open gate · ${maxW}×${maxH} · ${mpText(maxW, maxH)}"
            open -> name
            maxW > 0 -> {
                val (fw, fh) = AspectRatios.fit(
                    maxW, maxH, AspectRatios.ratioFor(id, settings.customAspectW, settings.customAspectH)
                )
                AspectRatios.resolutionLabel(
                    id, settings.customAspectW, settings.customAspectH, maxW, maxH
                ) + " · ${mpText(fw, fh)}"
            }
            else -> name
        }
        controller.aspectRatio = settings.aspectRatio
        aspectMask.setConfig(if (open) 0f else previewMaskRatio(), settings.maskStyle, label)
        btnRatio.text = name
        btnRatio.setTextColor(
            ContextCompat.getColor(this, if (open) R.color.cine_text else R.color.cine_accent)
        )
        updateAspectMask()
    }

    /**
     * The saved frame is squeezed, so its chosen ratio is the squeezed one. On the desqueezed
     * preview that frame looks wider (horizontal squeeze on screen) or taller (vertical). The
     * mask shows the frame as it will look once desqueezed, so it stays true to the saved crop.
     */
    private fun previewMaskRatio(): Float {
        val r = settings.aspectRatio
        val f = settings.desqueezeFactor
        val vf = viewfinder ?: return r
        if (r <= 0f || f <= 1f) return r
        val squeezeHorizontal =
            vf.squeezeOnContentWidth == !PreviewGeometry.isQuarterTurn(vf.viewRotation)
        return if (squeezeHorizontal) r * f else r / f
    }

    /** Matches the mask to the visible preview, including its rotation. */
    private fun updateAspectMask() {
        if (!::aspectMask.isInitialized || !::preview.isInitialized) return
        val r = Rect()
        preview.getHitRect(r)  // bounding box in parent coordinates, rotation included
        aspectMask.setVisualRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
    }

    private fun selectAspect(id: String) {
        settings.aspectId = id
        updateAspect()
        toast(AspectRatios.ratioText(id, settings.customAspectW, settings.customAspectH))
    }

    /**
     * Grouped picker. Each row shows the frame shape, the name, the resolution the ratio
     * gives on this camera, and where the ratio is used. The current choice is marked.
     */
    private fun showAspectPicker() {
        val dp = resources.displayMetrics.density
        val (maxW, maxH) = maxStillSize()
        val current = settings.aspectId
        lateinit var dialog: AlertDialog

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (4 * dp).toInt(), 0, (8 * dp).toInt())
        }
        val tv = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)
        val ripple = tv.resourceId

        // Detected sensor, output and binning first, so the open gate row can be checked.
        caps?.sensorInfo?.takeIf { it.output != null }?.let { info ->
            list.addView(TextView(this).apply {
                text = info.summary()
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.cine_text_dim))
                setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (2 * dp).toInt())
            })
        }

        for ((group, title) in AspectRatios.GROUP_TITLES) {
            val items = AspectRatios.PRESETS.filter {
                it.group == group && AspectRatios.offered(it, maxW, maxH)
            }
            if (items.isEmpty()) continue
            list.addView(TextView(this).apply {
                text = title.uppercase()
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.cine_accent))
                letterSpacing = 0.08f
                setPadding((20 * dp).toInt(), (14 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            })
            for (p in items) {
                list.addView(buildRatioRow(p, p.id == current, maxW, maxH, ripple, dp) {
                    dialog.dismiss()
                    if (p.id == AspectRatios.CUSTOM_ID) showCustomRatioDialog() else selectAspect(p.id)
                })
            }
        }

        val scroll = ScrollView(this).apply { addView(list) }
        dialog = AlertDialog.Builder(this)
            .setTitle(R.string.ratio_title)
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
    }

    private fun buildRatioRow(
        p: AspectPreset,
        selected: Boolean,
        maxW: Int,
        maxH: Int,
        ripple: Int,
        dp: Float,
        onPick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (8 * dp).toInt())
            if (ripple != 0) setBackgroundResource(ripple)
            isClickable = true
            setOnClickListener { onPick() }
        }
        val ratio = AspectRatios.ratioFor(p.id, settings.customAspectW, settings.customAspectH)
        val icon = RatioIconView(this).apply {
            // Open gate has no fixed ratio: show the sensor's own shape.
            val shapeRatio = if (p.id == AspectRatios.OPEN_GATE_ID && maxW > 0) maxW.toFloat() / maxH
            else ratio
            setRatio(shapeRatio, selected)
        }
        row.addView(icon, LinearLayout.LayoutParams((44 * dp).toInt(), (44 * dp).toInt()))

        val text = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val name = when (p.id) {
            AspectRatios.CUSTOM_ID -> "Custom · ${settings.customAspectW}:${settings.customAspectH}"
            AspectRatios.OPEN_GATE_ID -> if (maxW > 0) {
                "Open gate · ${mpText(maxW, maxH)}"
            } else {
                p.name
            }
            else -> p.name
        }
        text.addView(TextView(this).apply {
            this.text = name
            textSize = 16f
            setTextColor(ContextCompat.getColor(this@MainActivity,
                if (selected) R.color.cine_accent else R.color.cine_text))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        val resolution = when {
            maxW <= 0 -> ""
            p.id == AspectRatios.OPEN_GATE_ID -> "${maxW}×${maxH} · ${mpText(maxW, maxH)} · full sensor"
            p.id == AspectRatios.CUSTOM_ID -> {
                val (w, h) = AspectRatios.fit(maxW, maxH, ratio)
                if (w > 0) "${w}×${h}" else ""
            }
            else -> {
                val (w, h) = AspectRatios.fit(maxW, maxH, ratio)
                "${w}×${h}"
            }
        }
        if (resolution.isNotEmpty()) {
            text.addView(TextView(this).apply {
                this.text = resolution
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.cine_ok))
            })
        }
        text.addView(TextView(this).apply {
            this.text = p.usage
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.cine_text_dim))
        })
        // Open gate lists the real sensor figures: photosites, captured output, binning.
        if (p.id == AspectRatios.OPEN_GATE_ID) {
            caps?.sensorInfo?.takeIf { it.output != null }?.let { info ->
                text.addView(TextView(this).apply {
                    this.text = info.summary()
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.cine_text_dim))
                })
            }
        }
        row.addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (14 * dp).toInt()
        })
        return row
    }

    private fun showCustomRatioDialog() {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0)
            gravity = Gravity.CENTER_VERTICAL
        }
        val wField = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.ratio_custom_w)
            setText(settings.customAspectW.toString())
        }
        val hField = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = getString(R.string.ratio_custom_h)
            setText(settings.customAspectH.toString())
        }
        row.addView(wField, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply { text = " : "; textSize = 18f },
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        row.addView(hField, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        AlertDialog.Builder(this)
            .setTitle(R.string.ratio_custom_title)
            .setView(row)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val w = wField.text.toString().toIntOrNull() ?: 0
                val h = hField.text.toString().toIntOrNull() ?: 0
                val ratio = if (h > 0) w.toFloat() / h else 0f
                if (w in 1..10000 && h in 1..10000 && ratio in 0.2f..10f) {
                    settings.customAspectW = w
                    settings.customAspectH = h
                    selectAspect(AspectRatios.CUSTOM_ID)
                } else {
                    toast(getString(R.string.ratio_custom_invalid))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // =======================================================================
    // Settings application
    // =======================================================================

    /** Starts or stops the accelerometer, only while the level is enabled and the app is visible. */
    private fun updateLevelSensor() {
        val enabled = settings.level
        fadeView(levelView, enabled)
        val want = enabled && resumed
        if (want && !levelListening) {
            val sensor = accelSensor ?: return
            levelListening = sensorManager.registerListener(
                levelListener, sensor, SensorManager.SENSOR_DELAY_UI
            )
        } else if (!want && levelListening) {
            sensorManager.unregisterListener(levelListener)
            levelListening = false
        }
    }

    /** Opens or closes the overlays sheet on a spring. The button tints while the sheet is open. */
    private fun setOverlaySheet(show: Boolean) {
        overlayOpen = show
        btnOverlays.setColorFilter(
            ContextCompat.getColor(this, if (show) R.color.cine_accent else R.color.cine_text)
        )
        Feedback.slide(overlaySheet, show)
    }

    private fun applySettingsToUi() {
        controller.naturalLook = settings.naturalColour
        controller.cameraLook = settings.effectiveCameraLook
        controller.cameraLookPercent = settings.colourIntensity
        updateAspect()
        updateLevelSensor()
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
        fadeView(histogramView, hist)
        updatePeaking()
        val zebra = settings.zebra
        fadeView(zebraOverlay, zebra)
        controller.zebraEnabled = zebra

        val scope = settings.scopeMode
        controller.scopeMode = scope
        fadeView(scopeView, scope != 0)
        btnScope.text = when (scope) {
            1 -> "WAVE"
            2 -> "PARADE"
            3 -> "VECTOR"
            else -> getString(R.string.btn_scope)
        }
        btnScope.setTextColor(
            ContextCompat.getColor(this, if (scope != 0) R.color.cine_accent else R.color.cine_text)
        )

        val fc = settings.falseColour
        controller.falseColourEnabled = fc
        fadeView(falseOverlay, fc)
        btnFalse.setTextColor(
            ContextCompat.getColor(this, if (fc) R.color.cine_accent else R.color.cine_text)
        )

        val dq = settings.desqueezeIndex
        btnDesq.text = if (dq == 0) getString(R.string.btn_desq) else "ANA ${settings.desqueezeFactor}×"
        btnDesq.setTextColor(
            ContextCompat.getColor(this, if (dq != 0) R.color.cine_accent else R.color.cine_text)
        )
        btnShutter.setTextColor(
            ContextCompat.getColor(
                this,
                if (manual.exposureNs != null) R.color.cine_accent else R.color.cine_text
            )
        )
        btnZebra.setTextColor(
            ContextCompat.getColor(this, if (zebra) R.color.cine_accent else R.color.cine_text)
        )
        btnHistogram.setTextColor(
            ContextCompat.getColor(this, if (hist) R.color.cine_accent else R.color.cine_text)
        )
        btnPeaking.setTextColor(
            ContextCompat.getColor(this, if (peak) R.color.cine_accent else R.color.cine_text)
        )
        controller.histogramEnabled = hist
        if (!hist) histogramView.setHistogram(null)
        // Reconfiguring an ImageReader closes the active camera session; defer
        // that rebuild until the current still has drained its RAW/JPEG buffers.
        controller.setAnalysisEnabled(analysisWanted())
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

}
