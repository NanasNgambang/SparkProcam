package com.sparkpro.cam

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Rational
import android.util.Size

data class CameraSpecs(
    val cameraId: String,
    val lensFacing: Int,
    val hardwareLevel: String,
    val sensorOrientation: Int,
    val physicalSizeMm: String,
    val focalLengthMm: Float,
    val maxDigitalZoom: Float,
    val hasFlash: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualPostProcessing: Boolean,
    val supportsRaw: Boolean,
    val supportsHighSpeedVideo: Boolean,
    val supportsEis: Boolean,
    val supportsOis: Boolean,
    val supportsContrastCurve: Boolean,
    val maxToneCurvePoints: Int,
    val maxJpegSize: Size,
    val jpegSizes: List<Size>,
    val highResJpegSizes: List<Size>,
    val videoSizes: List<Size>,
    val highSpeedVideoSizes: List<Size>,
    val fpsRanges: List<Range<Int>>,
    val isoRange: Range<Int>?,
    val maxAnalogIso: Int?,
    val exposureRangeNs: Range<Long>?,
    val minFocusDistance: Float,
    val evRange: Range<Int>?,
    val evStep: Rational?,
    val availableNoiseModes: Set<Int>,
    val availableEdgeModes: Set<Int>,
    val availableTonemapModes: Set<Int>,
    val availableAwbModes: Set<Int>,
    val availableVideoPresets: List<VideoPreset>,
    val supportsHevcHardware: Boolean
)

object HardwareProbe {

    fun probeAllCameras(context: Context): List<CameraSpecs> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val hevcSupported = isHevcEncoderAvailable()
        val results = mutableListOf<CameraSpecs>()

        for (id in manager.cameraIdList) {
            try {
                val chars = manager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
                if (facing != CameraCharacteristics.LENS_FACING_BACK &&
                    facing != CameraCharacteristics.LENS_FACING_FRONT
                ) continue

                val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue

                val hwLevelInt = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                    ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
                val hwLevel = when (hwLevelInt) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    else -> "UNKNOWN"
                }

                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
                val standardJpegs = map.getOutputSizes(ImageFormat.JPEG)
                    ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()
                val highResJpegs = map.getHighResolutionOutputSizes(ImageFormat.JPEG)
                    ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()
                val allJpegs = (highResJpegs + standardJpegs)
                    .distinctBy { "${it.width}x${it.height}" }
                    .sortedByDescending { it.width.toLong() * it.height.toLong() }
                val maxJpeg = allJpegs.firstOrNull() ?: Size(1920, 1080)

                val videoSizes = map.getOutputSizes(MediaRecorder::class.java)
                    ?.sortedByDescending { it.width.toLong() * it.height.toLong() } ?: emptyList()
                val hsSizes = map.highSpeedVideoSizes?.toList() ?: emptyList()
                val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()

                val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                val maxAnalogIso = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
                val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                val evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                val evStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)

                val physSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                val physStr = if (physSize != null) String.format("%.2f x %.2f mm", physSize.width, physSize.height) else "N/A"
                val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                val flash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

                val videoStabModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toSet() ?: emptySet()
                val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toSet() ?: emptySet()
                val noiseModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet()
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet()
                val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet() ?: emptySet()
                val maxCurvePts = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
                val awbModes = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet()

                val availablePresets = mutableListOf<VideoPreset>()
                val has60FpsRange = fpsRanges.any { it.upper >= 60 }
                if (videoSizes.any { it.width == 2560 && it.height == 1440 }) availablePresets.add(VideoPreset.QHD_30)
                if (videoSizes.any { it.width == 1920 && it.height == 1080 } && has60FpsRange) availablePresets.add(VideoPreset.FHD_60)
                if (videoSizes.any { it.width == 1920 && it.height == 1080 }) availablePresets.add(VideoPreset.FHD_30)
                if (hsSizes.any { hs -> hs.width == 1280 && hs.height == 720 && map.getHighSpeedVideoFpsRangesFor(hs).any { it.upper >= 120 } }) {
                    availablePresets.add(VideoPreset.HD_120)
                }
                if (availablePresets.isEmpty()) availablePresets.add(VideoPreset.FHD_30)

                results.add(
                    CameraSpecs(
                        cameraId = id,
                        lensFacing = facing,
                        hardwareLevel = hwLevel,
                        sensorOrientation = orientation,
                        physicalSizeMm = physStr,
                        focalLengthMm = focal,
                        maxDigitalZoom = maxZoom,
                        hasFlash = flash,
                        supportsManualSensor = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR),
                        supportsManualPostProcessing = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING),
                        supportsRaw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW),
                        supportsHighSpeedVideo = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO),
                        supportsEis = videoStabModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON),
                        supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON),
                        supportsContrastCurve = tonemapModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE),
                        maxToneCurvePoints = maxCurvePts,
                        maxJpegSize = maxJpeg,
                        jpegSizes = allJpegs,
                        highResJpegSizes = highResJpegs,
                        videoSizes = videoSizes,
                        highSpeedVideoSizes = hsSizes,
                        fpsRanges = fpsRanges,
                        isoRange = isoRange,
                        maxAnalogIso = maxAnalogIso,
                        exposureRangeNs = expRange,
                        minFocusDistance = minFocus,
                        evRange = evRange,
                        evStep = evStep,
                        availableNoiseModes = noiseModes,
                        availableEdgeModes = edgeModes,
                        availableTonemapModes = tonemapModes,
                        availableAwbModes = awbModes,
                        availableVideoPresets = availablePresets,
                        supportsHevcHardware = hevcSupported
                    )
                )
            } catch (_: Exception) {}
        }
        return results
    }

    private fun isHevcEncoderAvailable(): Boolean = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) }
        }
    } catch (_: Exception) { false }

    fun buildFullReport(specsList: List<CameraSpecs>): String {
        val sb = StringBuilder()
        sb.appendLine("SparkProCam v2 HAL Probe")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("------------------------------------")
        for (s in specsList) {
            val side = if (s.lensFacing == CameraCharacteristics.LENS_FACING_BACK) "REAR" else "FRONT"
            val mp = (s.maxJpegSize.width.toLong() * s.maxJpegSize.height.toLong()) / 1_000_000.0
            sb.appendLine("[Camera ID ${s.cameraId} — $side]")
            sb.appendLine("  HAL Level   : ${s.hardwareLevel}")
            sb.appendLine("  Sensor      : ${s.physicalSizeMm} | f=${s.focalLengthMm}mm")
            sb.appendLine("  Max JPEG    : ${s.maxJpegSize.width}x${s.maxJpegSize.height} (${String.format("%.1f", mp)} MP)")
            sb.appendLine("  RAW/DNG     : ${if (s.supportsRaw) "SUPPORTED" else "LOCKED BY HiOS"}")
            sb.appendLine("  ISO Range   : ${s.isoRange ?: "N/A"} (Analog max: ${s.maxAnalogIso ?: "N/A"})")
            sb.appendLine("  EIS / OIS   : ${s.supportsEis} / ${s.supportsOis}")
            sb.appendLine("  Flat Curve  : ${s.supportsContrastCurve}")
            sb.appendLine("  HEVC HW Enc : ${s.supportsHevcHardware}")
            sb.appendLine("  Video Pres  : ${s.availableVideoPresets.joinToString { it.label }}")
            sb.appendLine()
        }
        return sb.toString().trim()
    }
}
