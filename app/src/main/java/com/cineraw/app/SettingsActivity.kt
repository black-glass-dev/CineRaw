package com.cineraw.app

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import com.cineraw.app.ui.Feedback
import com.cineraw.app.ui.ShutterSound

class SettingsActivity : AppCompatActivity() {

    private lateinit var settings: SettingsRepository
    private var hasRawSupport = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = SettingsRepository(this)
        hasRawSupport = queryRawSupport()

        setupFormat()
        setupSpinners()
        setupSwitches()
        setupPeaking()
        setupMask()
        setupColour()
        setupCameraColour()
        setupSound()
        setupVideo()
        setupVideoChoices()
        setupLenses()
        animateEntrance()
    }

    /**
     * Video container and colour. Rec.2020 is noted and falls back to Rec.709 where the phone cannot give it.
     * Otherwise the probe falls back to Rec.709 and says so in the video section.
     */
    private fun setupVideo() {
        val container = findViewById<Spinner>(R.id.videoContainerSpinner)
        val colour = findViewById<Spinner>(R.id.videoColourSpinner)
        container.adapter = ArrayAdapter.createFromResource(
            this, R.array.video_container_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        colour.adapter = ArrayAdapter.createFromResource(
            this, R.array.video_colour_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        container.setSelection(settings.videoContainer)
        colour.setSelection(settings.videoColour)
        container.onItemSelectedListener = simpleSelection { pos -> settings.videoContainer = pos }
        colour.onItemSelectedListener = simpleSelection { pos -> settings.videoColour = pos }
        findViewById<android.widget.TextView>(R.id.videoReport).text = describeVideoHardware()
    }

    /**
     * Codec, 10-bit, size, frame rate and bitrate. Each choice is offered only when this phone's
     * encoder and camera report it. The chosen value is saved as given. Nothing is changed for the user.
     */
    private fun setupVideoChoices() {
        val hw = readVideoHardware()
        videoChoicesHw = hw
        if (hw == null) {
            findViewById<android.widget.TextView>(R.id.videoBitrateLabel).visibility = android.view.View.GONE
            findViewById<android.widget.SeekBar>(R.id.videoBitrateSeek).visibility = android.view.View.GONE
            return
        }
        refreshVideoChoices(hw)
    }

    private var videoChoicesHw: com.cineraw.app.video.VideoHardware? = null

    private fun readVideoHardware(): com.cineraw.app.video.VideoHardware? = try {
        val manager = getSystemService(CameraManager::class.java)
        val id = settings.lastCameraId ?: manager.cameraIdList.first()
        val caps = com.cineraw.app.camera.CameraCapabilities.read(manager, id)
        com.cineraw.app.video.VideoProbe.read(this, caps.characteristics)
    } catch (e: Exception) {
        null
    }

    /** Rebuilds the video choice rows from the hardware report, so only real options are shown. */
    private fun refreshVideoChoices(hw: com.cineraw.app.video.VideoHardware) {
        val codecs = hw.codecs()
        val codecRow = findViewById<android.widget.LinearLayout>(R.id.videoCodecRow)
        codecRow.removeAllViews()
        for (codec in codecs) {
            for (ten in hw.bitDepths(codec)) {
                val label = "${com.cineraw.app.video.VideoCodec.label(codec)} ${com.cineraw.app.video.bitLabel(ten)}"
                val selected = settings.videoCodec == codec && settings.videoTenBit == ten
                codecRow.addView(choiceChip(label, selected) {
                    settings.videoCodec = codec
                    settings.videoTenBit = ten
                    refreshVideoChoices(hw)
                })
            }
        }

        val codec = settings.videoCodec
        val ten = settings.videoTenBit
        val sizeRow = findViewById<android.widget.LinearLayout>(R.id.videoSizeRow)
        sizeRow.removeAllViews()
        val sizes = hw.resolutions(codec, ten)
        for (r in sizes) {
            val index = com.cineraw.app.video.VideoResolutions.ALL.indexOf(r)
            sizeRow.addView(choiceChip(r.label, index == settings.videoResolution) {
                settings.videoResolution = index
                refreshVideoChoices(hw)
            })
        }

        val res = com.cineraw.app.video.VideoResolutions.ALL.getOrNull(settings.videoResolution)
        val fpsRow = findViewById<android.widget.LinearLayout>(R.id.videoFpsRow)
        fpsRow.removeAllViews()
        if (res != null) {
            for (f in hw.fpsOptions(codec, ten, res)) {
                fpsRow.addView(choiceChip("$f", f == settings.videoFps) {
                    settings.videoFps = f
                    refreshVideoChoices(hw)
                })
            }
        }

        bindBitrate(hw, codec)
    }

    /** Bitrate slider over the range this codec's encoder reports. 0 means the highest it allows. */
    private fun bindBitrate(hw: com.cineraw.app.video.VideoHardware, codec: Int) {
        val label = findViewById<android.widget.TextView>(R.id.videoBitrateLabel)
        val seek = findViewById<android.widget.SeekBar>(R.id.videoBitrateSeek)
        val range = hw.bitrateRange(codec)
        if (range == null || range.upper <= range.lower) {
            label.visibility = android.view.View.GONE
            seek.visibility = android.view.View.GONE
            return
        }
        label.visibility = android.view.View.VISIBLE
        seek.visibility = android.view.View.VISIBLE
        val lowerMbps = range.lower / 1_000_000
        val upperMbps = range.upper / 1_000_000
        seek.max = upperMbps - lowerMbps
        val current = if (settings.videoBitrate > 0) settings.videoBitrate else upperMbps
        seek.progress = (current - lowerMbps).coerceIn(0, upperMbps - lowerMbps)
        label.text = getString(R.string.settings_video_bitrate, "${seek.progress + lowerMbps} Mb/s")
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                label.text = getString(R.string.settings_video_bitrate, "${p + lowerMbps} Mb/s")
            }
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) {}
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) {
                // The top of the range is saved as 0, meaning "the highest this phone allows".
                val mbps = bar.progress + lowerMbps
                settings.videoBitrate = if (mbps >= upperMbps) 0 else mbps
            }
        })
    }

    private fun choiceChip(text: String, selected: Boolean, onTap: () -> Unit): android.widget.TextView =
        android.widget.TextView(this).apply {
            this.text = text
            setTextColor(getColor(if (selected) R.color.cine_accent else R.color.cine_text))
            background = null
            val pad = (10 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, pad / 2)
            textSize = 13f
            setOnClickListener { onTap() }
            Feedback.attachPress(this)
        }

    /**
     * One row per phone camera: its id, whether it faces back or front, and the Camera2 hardware
     * level it reports. Level 3 is the full manual pipeline. Any other level is shown as app support.
     */
    private fun setupLenses() {
        val list = findViewById<android.widget.LinearLayout>(R.id.lensList)
        list.removeAllViews()
        val manager = getSystemService(CameraManager::class.java)
        val ids = try {
            manager.cameraIdList.toList()
        } catch (e: Exception) {
            emptyList()
        }
        if (ids.isEmpty()) {
            list.addView(lensText(getString(R.string.settings_lens_none)))
            return
        }
        for (id in ids) {
            val c = try {
                manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                null
            } ?: continue
            val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> getString(R.string.settings_lens_facing_front)
                CameraCharacteristics.LENS_FACING_EXTERNAL -> getString(R.string.settings_lens_facing_external)
                else -> getString(R.string.settings_lens_facing_back)
            }
            val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            val support = if (level == CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3) {
                getString(R.string.settings_lens_level3)
            } else {
                getString(R.string.settings_lens_app_support, hardwareLevelName(level))
            }
            list.addView(lensText("Camera $id · $facing\n$support"))
        }
    }

    private fun lensText(text: String): android.widget.TextView =
        android.widget.TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.cine_text))
            textSize = 13f
            setPadding(0, 10, 0, 10)
        }

    private fun hardwareLevelName(level: Int): String = when (level) {
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "LEGACY"
    }

    /** What this phone can record, from its own encoder and camera. Read on each open. */
    private fun describeVideoHardware(): String {
        val hw = readVideoHardware() ?: return getString(R.string.video_report_unavailable)
        return try {
            com.cineraw.app.video.VideoProbe.describe(hw, com.cineraw.app.video.VideoProbe.env(this))
                .joinToString("\n")
        } catch (e: Exception) {
            getString(R.string.video_report_unavailable)
        }
    }

    /** Capture sound picker. Choosing a style plays it once, so the user hears what they picked. */
    private fun setupSound() {
        val spinner = findViewById<Spinner>(R.id.soundSpinner)
        spinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.shutter_sound_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(settings.shutterSound)
        val player = ShutterSound(this)
        soundPreview = player
        spinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.shutterSound) {
                settings.shutterSound = pos
                player.play(pos)
            }
        }
    }

    /** Plays the chosen style when the user picks it in settings. */
    private var soundPreview: ShutterSound? = null

    override fun onDestroy() {
        soundPreview?.release()
        soundPreview = null
        super.onDestroy()
    }

    /** Natural colour switch and the colour intensity slider (0..150 %, 100 = full look). */
    private fun setupColour() {
        val natural = findViewById<SwitchCompat>(R.id.naturalSwitch)
        val seek = findViewById<android.widget.SeekBar>(R.id.intensitySeek)
        val value = findViewById<android.widget.TextView>(R.id.intensityValue)

        natural.isChecked = settings.naturalColour
        natural.setOnCheckedChangeListener { _, checked -> settings.naturalColour = checked }

        seek.max = SettingsRepository.INTENSITY_MAX - SettingsRepository.INTENSITY_MIN
        seek.progress = settings.colourIntensity - SettingsRepository.INTENSITY_MIN
        fun show(percent: Int) { value.text = "$percent%" }
        show(settings.colourIntensity)
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                val percent = progress + SettingsRepository.INTENSITY_MIN
                show(percent)
                if (fromUser) settings.colourIntensity = percent
            }

            override fun onStartTrackingTouch(bar: android.widget.SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: android.widget.SeekBar?) = Unit
        })
    }

    /**
     * Camera Colour: a switch that turns the look on or off, and a single-select look list.
     * The look applies to JPEG output only. The spinner is greyed out while the switch is off.
     */
    private fun setupCameraColour() {
        val switch = findViewById<SwitchCompat>(R.id.cameraLookSwitch)
        val spinner = findViewById<Spinner>(R.id.cameraLookSpinner)
        spinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.camera_look_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spinner.setSelection(settings.cameraLookId)

        fun refreshEnabled(on: Boolean) {
            spinner.isEnabled = on
            spinner.alpha = if (on) 1f else 0.4f
        }

        switch.isChecked = settings.cameraLookOn
        refreshEnabled(switch.isChecked)
        switch.setOnCheckedChangeListener { _, checked ->
            settings.cameraLookOn = checked
            refreshEnabled(checked)
        }
        spinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.cameraLookId) settings.cameraLookId = pos
        }
    }

    /**
     * Small staggered fade and rise for each section (about 220 ms each, 35 ms apart).
     * Skipped when the system has animations turned off.
     */
    private fun animateEntrance() {
        val content = findViewById<android.view.ViewGroup>(R.id.settingsContent)
        val scale = android.provider.Settings.Global.getFloat(
            contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        )
        if (scale == 0f) return
        val rise = resources.displayMetrics.density * 12f
        for (i in 0 until content.childCount) {
            val v = content.getChildAt(i)
            v.alpha = 0f
            v.translationY = rise
            // Each section settles on its own spring, a little after the one above it.
            v.postDelayed({
                Feedback.spring(v, DynamicAnimation.TRANSLATION_Y, 0f, 300f, 0.85f)
                Feedback.spring(v, DynamicAnimation.ALPHA, 1f, 300f, 1f)
            }, i * 35L)
        }
    }

    private fun queryRawSupport(): Boolean = try {
        val mgr = getSystemService(CAMERA_SERVICE) as CameraManager
        mgr.cameraIdList.any { id ->
            val caps = mgr.getCameraCharacteristics(id)
                .get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        }
    } catch (_: Exception) {
        false
    }

    private fun setupFormat() {
        val group = findViewById<RadioGroup>(R.id.formatGroup)
        val rawJpeg = findViewById<RadioButton>(R.id.formatRawJpeg)
        val rawOnly = findViewById<RadioButton>(R.id.formatRaw)
        val jpegOnly = findViewById<RadioButton>(R.id.formatJpeg)

        if (!hasRawSupport) {
            rawJpeg.isEnabled = false
            rawOnly.isEnabled = false
            if (settings.captureFormat != SettingsRepository.FORMAT_JPEG) {
                settings.captureFormat = SettingsRepository.FORMAT_JPEG
            }
        }

        when (settings.captureFormat) {
            SettingsRepository.FORMAT_RAW_JPEG -> rawJpeg.isChecked = true
            SettingsRepository.FORMAT_RAW -> rawOnly.isChecked = true
            else -> jpegOnly.isChecked = true
        }

        group.setOnCheckedChangeListener { _, checkedId ->
            settings.captureFormat = when (checkedId) {
                R.id.formatRawJpeg -> SettingsRepository.FORMAT_RAW_JPEG
                R.id.formatRaw -> SettingsRepository.FORMAT_RAW
                else -> SettingsRepository.FORMAT_JPEG
            }
        }
    }

    private fun setupSpinners() {
        val gridSpinner = findViewById<Spinner>(R.id.gridSpinner)
        val guideSpinner = findViewById<Spinner>(R.id.guideSpinner)
        val timerSpinner = findViewById<Spinner>(R.id.timerSpinner)

        fun adapter(entries: Int): ArrayAdapter<CharSequence> =
            ArrayAdapter.createFromResource(this, entries, android.R.layout.simple_spinner_item)
                .also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }

        gridSpinner.adapter = adapter(R.array.grid_entries)
        guideSpinner.adapter = adapter(R.array.guide_entries)
        timerSpinner.adapter = adapter(R.array.timer_entries)

        gridSpinner.setSelection(settings.gridType)
        guideSpinner.setSelection(settings.guideIndex)
        timerSpinner.setSelection(settings.timerIndex)

        gridSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.gridType) settings.gridType = pos
        }
        guideSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.guideIndex) settings.guideIndex = pos
        }
        timerSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.timerIndex) settings.timerIndex = pos
        }
    }

    private fun simpleSelection(onSelected: (Int) -> Unit): android.widget.AdapterView.OnItemSelectedListener =
        object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: android.view.View?,
                position: Int, id: Long
            ) {
                onSelected(position)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

    private fun setupPeaking() {
        val colorSpinner = findViewById<Spinner>(R.id.peakColorSpinner)
        val modeSpinner = findViewById<Spinner>(R.id.peakModeSpinner)
        colorSpinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.peaking_color_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        modeSpinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.peaking_mode_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        colorSpinner.setSelection(settings.peakingColor)
        modeSpinner.setSelection(settings.peakingMode)
        colorSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.peakingColor) settings.peakingColor = pos
        }
        modeSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.peakingMode) settings.peakingMode = pos
        }
    }

    private fun setupMask() {
        val maskSpinner = findViewById<Spinner>(R.id.maskSpinner)
        maskSpinner.adapter = ArrayAdapter.createFromResource(
            this, R.array.mask_style_entries, android.R.layout.simple_spinner_item
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        maskSpinner.setSelection(settings.maskStyle)
        maskSpinner.onItemSelectedListener = simpleSelection { pos ->
            if (pos != settings.maskStyle) settings.maskStyle = pos
        }
    }

    private fun setupSwitches() {
        val hist = findViewById<SwitchCompat>(R.id.histSwitch)
        val peak = findViewById<SwitchCompat>(R.id.peakingSwitch)

        hist.isChecked = settings.histogram
        peak.isChecked = settings.peaking

        hist.setOnCheckedChangeListener { _, checked -> settings.histogram = checked }
        peak.setOnCheckedChangeListener { _, checked -> settings.peaking = checked }

        val level = findViewById<SwitchCompat>(R.id.levelSwitch)
        level.isChecked = settings.level
        level.setOnCheckedChangeListener { _, checked -> settings.level = checked }
    }
}
