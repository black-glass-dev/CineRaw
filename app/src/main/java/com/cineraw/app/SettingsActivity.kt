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
