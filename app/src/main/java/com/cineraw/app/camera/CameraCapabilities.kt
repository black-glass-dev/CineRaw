package com.cineraw.app.camera

import android.graphics.Rect
import android.os.Build
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.graphics.ImageFormat
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.graphics.SurfaceTexture

/**
 * Everything we need to know about one camera, read once at open time.
 * Holds the raw [CameraCharacteristics] as well (needed by DngCreator).
 */
data class CameraCapabilities(
    val characteristics: CameraCharacteristics,
    val cameraId: String,
    val lensFacing: Int,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
    val hasRaw: Boolean,
    val rawSize: Size?,
    val jpegSize: Size?,
    val previewSizes: List<Size>,
    val yuvSizes: List<Size>,
    val isoRange: Range<Int>?,
    val expRange: Range<Long>?,
    val minFrameDurationNs: Long?,
    val minFocusDistance: Float,
    val aeCompRange: Range<Int>?,
    val aeCompStep: Rational?,
    val activeArray: Rect?,
    val maxDigitalZoom: Float,
    val cfa: Int,
    val whiteLevel: Int,
    val blackLevels: IntArray,
    val awbOffSupported: Boolean,
    val afOffSupported: Boolean,
    val afAutoSupported: Boolean,
    val afContinuousPictureSupported: Boolean,
    val flashAvailable: Boolean,
    val lensShadingAvailable: Boolean,
    /** LENS_INFO_FOCUS_DISTANCE_CALIBRATION; decides whether focus values are diopters. */
    val focusCalibration: Int = CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
    /** Real resolution figures (sensor photosites, captured RAW size, advertised extras). */
    val sensorInfo: SensorInfo = SensorInfo(null, null, null),
) {

    val supportsManualExposure: Boolean
        get() = isoRange != null && expRange != null

    val supportsManualFocus: Boolean
        get() = afOffSupported && minFocusDistance > 0f

    val supportsManualWb: Boolean
        get() = awbOffSupported

    /** True when LENS_FOCUS_DISTANCE is in diopters (APPROXIMATE or CALIBRATED). */
    val focusIsDiopters: Boolean
        get() = focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE ||
            focusCalibration == CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED

    companion object {

        fun read(manager: CameraManager, id: String): CameraCapabilities {
            val c = manager.getCameraCharacteristics(id)

            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            val hasRawCapability = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)

            @Suppress("DEPRECATION")
            val map: StreamConfigurationMap? =
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

            val rawSizes: List<Size> =
                if (hasRawCapability && map != null) {
                    map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()
                } else {
                    emptyList()
                }
            val jpegSizes: List<Size> =
                map?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
            @Suppress("DEPRECATION")
            val previewSizes: List<Size> =
                map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
            val yuvSizes: List<Size> =
                map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()

            val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()
            val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()

            val blackPattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val black = if (blackPattern != null) {
                intArrayOf(
                    blackPattern.getOffsetForIndex(0, 0),
                    blackPattern.getOffsetForIndex(1, 0),
                    blackPattern.getOffsetForIndex(0, 1),
                    blackPattern.getOffsetForIndex(1, 1)
                )
            } else {
                intArrayOf(0, 0, 0, 0)
            }

            val rawSize = rawSizes.maxByOrNull { it.width.toLong() * it.height }
            val jpegSize = jpegSizes.maxByOrNull { it.width.toLong() * it.height }
            // The still the app actually captures: RAW, or the JPEG stream on devices without RAW.
            val sensorInfo = readSensorInfo(c, map, rawSize ?: jpegSize)
            // Minimum frame duration for the size we capture at (ns); keeps
            // SENSOR_FRAME_DURATION within HAL limits during manual exposure.
            val minFrameDurationNs: Long? =
                (if (rawSize != null) {
                    map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, rawSize)
                } else if (jpegSize != null) {
                    map?.getOutputMinFrameDuration(ImageFormat.JPEG, jpegSize)
                } else {
                    null
                })?.takeIf { it > 0 }
            val shadingModes = c.get(
                CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES
            ) ?: intArrayOf()

            return CameraCapabilities(
                characteristics = c,
                cameraId = id,
                lensFacing = c.get(CameraCharacteristics.LENS_FACING)
                    ?: CameraCharacteristics.LENS_FACING_BACK,
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
                hardwareLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY,
                hasRaw = rawSizes.isNotEmpty(),
                rawSize = rawSize,
                jpegSize = jpegSize,
                previewSizes = previewSizes,
                yuvSizes = yuvSizes,
                isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                minFrameDurationNs = minFrameDurationNs,
                minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE),
                aeCompStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP),
                activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                maxDigitalZoom = (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
                    .coerceAtLeast(1f),
                cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: -1,
                whiteLevel = c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023,
                blackLevels = black,
                awbOffSupported = awbModes.contains(CameraMetadata.CONTROL_AWB_MODE_OFF),
                afOffSupported = afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF),
                afAutoSupported = afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO),
                afContinuousPictureSupported = afModes.contains(
                    CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                ),
                flashAvailable = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) ?: false,
                lensShadingAvailable =
                    shadingModes.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON),
                focusCalibration = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)
                    ?: CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED,
                sensorInfo = sensorInfo,
            )
        }

        /**
         * Real resolution, from Camera2 and never from the marketing name.
         *  - pixel array: the physical photosite grid (SENSOR_INFO_PIXEL_ARRAY_SIZE).
         *  - output: the largest RAW the app captures (default stream map).
         *  - advertised: the largest RAW listed by the high-resolution list or by the
         *    maximum-resolution map (API 31+). It is reported, but not captured yet.
         */
        private fun readSensorInfo(
            c: CameraCharacteristics,
            map: StreamConfigurationMap?,
            captured: Size?
        ): SensorInfo {
            val pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val listed = map?.let { m ->
                buildList {
                    m.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.let { addAll(it) }
                }
            } ?: emptyList()
            var maxRes: Size? = null
            if (Build.VERSION.SDK_INT >= 31) {
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
                    ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                    ?.let { maxRes = it.maxByOrNull { s -> s.width.toLong() * s.height } }
            }
            val candidates = listed + listOfNotNull(maxRes)
            val advertised = candidates.maxByOrNull { it.width.toLong() * it.height }
            return SensorInfo(pixelArray, captured, advertised)
        }
    }
}
