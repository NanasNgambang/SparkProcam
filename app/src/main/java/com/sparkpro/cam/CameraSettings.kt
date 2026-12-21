package com.sparkpro.cam

import android.util.Size

enum class CaptureMode { PHOTO, VIDEO }

enum class VideoPreset(val label: String, val width: Int, val height: Int, val fps: Int, val isHighSpeed: Boolean = false) {
    QHD_30("2K 30", 2560, 1440, 30),
    FHD_60("1080p 60", 1920, 1080, 60),
    FHD_30("1080p 30", 1920, 1080, 30),
    HD_120("720p 120", 1280, 720, 120, isHighSpeed = true)
}

enum class VideoCodec(val label: String, val mimeType: String) {
    HEVC("HEVC", "video/hevc"),
    H264("H264", "video/avc")
}

enum class FlashOption(val label: String) { OFF("OFF"), AUTO("AUTO"), ON("ON"), TORCH("TORCH") }
enum class IspMode(val label: String) { CLEAN_OFF("NR OFF"), NATURAL_FAST("NR FAST"), HIGH_QUALITY("NR HQ") }
enum class ToneProfile(val label: String) { STANDARD("STD"), FLAT_LOG("FLAT") }

enum class WbPreset(val label: String, val awbMode: Int) {
    AUTO("WB A", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("DAY", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("CLDY", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    SHADE("SHDE", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_SHADE),
    FLUORESCENT("FLUO", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    INCANDESCENT("TUNG", android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT)
}

data class CameraSettings(
    var mode: CaptureMode = CaptureMode.PHOTO,
    var stackFramesEnabled: Boolean = true,
    var stackFrameCount: Int = 4,
    var videoPreset: VideoPreset = VideoPreset.QHD_30,
    var videoCodec: VideoCodec = VideoCodec.HEVC,
    var bitrateMbps: Int = 50,
    var eisEnabled: Boolean = false,
    var recordAudio: Boolean = true,
    var flashOption: FlashOption = FlashOption.OFF,
    var ispMode: IspMode = IspMode.NATURAL_FAST,
    var toneProfile: ToneProfile = ToneProfile.STANDARD,
    var wbPreset: WbPreset = WbPreset.AUTO,
    var manualExposureEnabled: Boolean = false,
    var iso: Int = 100,
    var shutterNs: Long = 10_000_000L,
    var evIndex: Int = 0,
    var manualFocusEnabled: Boolean = false,
    var focusDistance: Float = 0f,
    var aeAfLocked: Boolean = false,
    var zoomRatio: Float = 1.0f,
    var showGrid: Boolean = true,
    var showHistogram: Boolean = true,
    var selectedPhotoSize: Size? = null
) {
    companion object {
        val BITRATE_OPTIONS = listOf(20, 35, 50, 80)

        fun formatShutter(ns: Long): String {
            return if (ns >= 1_000_000_000L) {
                String.format("%.1fs", ns / 1_000_000_000.0)
            } else {
                val denom = (1_000_000_000.0 / ns.coerceAtLeast(1L)).toInt().coerceAtLeast(1)
                "1/$denom"
            }
        }
    }
}
