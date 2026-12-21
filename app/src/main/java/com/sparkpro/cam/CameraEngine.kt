package com.sparkpro.cam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import kotlin.math.abs
import kotlin.math.roundToInt

interface CameraEngineListener {
    fun onCameraOpened(specs: CameraSpecs, previewSize: Size)
    fun onLiveMetrics(iso: Int?, shutterNs: Long?)
    fun onHistogram(bins: FloatArray, highlightClipPct: Float)
    fun onStackProgress(current: Int, total: Int, isProcessing: Boolean)
    fun onPhotoSaved(uri: Uri?, isStacked: Boolean)
    fun onRecordingStateChanged(isRecording: Boolean, savedUri: Uri?)
    fun onError(message: String)
}

class CameraEngine(
    private val context: Context,
    private val textureView: TextureView,
    private val listener: CameraEngineListener
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var imageReader: ImageReader? = null
    private var analysisReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var pendingVideoTarget: PendingVideoTarget? = null
    private var videoPfd: ParcelFileDescriptor? = null

    var activeSpecs: CameraSpecs? = null; private set
    var isRecording: Boolean = false; private set
    var currentPreviewSize: Size = Size(1440, 1080); private set

    private var currentSettings = CameraSettings()
    private var lastHistTimeMs = 0L
    private var lastMetricTimeMs = 0L
    private var displayRotation = Surface.ROTATION_0
    private var activeArraySize: Rect? = null

    // Multi-frame stacking state
    private var isStackCapturing = false
    private val stackBuffer = mutableListOf<ByteArray>()
    private var expectedStackCount = 1
    private var stackOrientationDeg = 0

    fun startThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("SparkProCamV2BG").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun stopThread() {
        closeCamera()
        bgThread?.quitSafely()
        try { bgThread?.join(500) } catch (_: InterruptedException) {}
        bgThread = null; bgHandler = null
    }

    fun updateDisplayRotation(rotation: Int) { displayRotation = rotation }

    @SuppressLint("MissingPermission")
    fun openCamera(specs: CameraSpecs, settings: CameraSettings) {
        startThread(); closeCamera()
        activeSpecs = specs; currentSettings = settings
        val chars = cameraManager.getCameraCharacteristics(specs.cameraId)
        activeArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        try {
            cameraManager.openCamera(specs.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { cameraDevice = camera; createPreviewSession() }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); cameraDevice = null }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close(); cameraDevice = null
                    listener.onError("Gagal membuka kamera (kode $error).")
                }
            }, bgHandler)
        } catch (e: Exception) { listener.onError("Error membuka kamera: ${e.message}") }
    }

    fun updateSettingsAndSession(settings: CameraSettings, rebuildSession: Boolean) {
        currentSettings = settings
        if (rebuildSession && cameraDevice != null && !isRecording) createPreviewSession()
        else applyLiveParameters()
    }

    private fun choosePreviewSize(specs: CameraSpecs): Size {
        val chars = cameraManager.getCameraCharacteristics(specs.cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(1280, 720)
        val surfaceSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1280, 720)
        val targetRatio = if (currentSettings.mode == CaptureMode.VIDEO) {
            currentSettings.videoPreset.width.toFloat() / currentSettings.videoPreset.height.toFloat()
        } else {
            val photo = currentSettings.selectedPhotoSize ?: specs.maxJpegSize
            photo.width.toFloat() / photo.height.toFloat()
        }
        val matching = surfaceSizes.filter { abs(it.width.toFloat() / it.height.toFloat() - targetRatio) < 0.08f && it.width <= 1920 && it.height <= 1440 }
        return (if (matching.isNotEmpty()) matching else surfaceSizes.filter { it.width <= 1920 })
            .maxByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(1280, 720)
    }

    private fun chooseAnalysisSize(specs: CameraSpecs): Size {
        val chars = cameraManager.getCameraCharacteristics(specs.cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return Size(320, 240)
        val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888) ?: return Size(320, 240)
        return yuvSizes.filter { it.width >= 160 && it.height >= 120 }
            .minByOrNull { it.width.toLong() * it.height.toLong() } ?: Size(320, 240)
    }

    @Suppress("DEPRECATION")
    private fun createPreviewSession() {
        val camera = cameraDevice ?: return
        val specs = activeSpecs ?: return
        val st = textureView.surfaceTexture ?: return
        closeSessionOnly()

        currentPreviewSize = choosePreviewSize(specs)
        st.setDefaultBufferSize(currentPreviewSize.width, currentPreviewSize.height)
        previewSurface = Surface(st)

        val targets = mutableListOf<Surface>(previewSurface!!)

        if (currentSettings.mode == CaptureMode.PHOTO) {
            val photoSize = currentSettings.selectedPhotoSize ?: specs.maxJpegSize
            imageReader = ImageReader.newInstance(photoSize.width, photoSize.height, ImageFormat.JPEG, 5).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = img.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        handleIncomingJpeg(bytes)
                    } catch (e: Exception) {
                        listener.onError("Gagal baca frame: ${e.message}")
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }
            targets.add(imageReader!!.surface)
        }

        if (currentSettings.showHistogram) {
            val anaSize = chooseAnalysisSize(specs)
            analysisReader = ImageReader.newInstance(anaSize.width, anaSize.height, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val now = System.currentTimeMillis()
                        if (now - lastHistTimeMs >= 120L) {
                            lastHistTimeMs = now
                            computeHistogramFromYPlane(img.planes[0].buffer, img.width, img.height, img.planes[0].rowStride, img.planes[0].pixelStride)
                        }
                    } finally { img.close() }
                }, bgHandler)
            }
            targets.add(analysisReader!!.surface)
        }

        try {
            val template = if (currentSettings.mode == CaptureMode.VIDEO) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            previewBuilder = camera.createCaptureRequest(template).apply {
                addTarget(previewSurface!!)
                analysisReader?.let { addTarget(it.surface) }
                applyControlsToBuilder(this, specs, forStillCapture = false, forVideoRecord = false)
            }
            listener.onCameraOpened(specs, currentPreviewSize)
            camera.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    try { previewBuilder?.let { session.setRepeatingRequest(it.build(), repeatingCallback, bgHandler) } }
                    catch (e: Exception) { listener.onError("Gagal memulai preview: ${e.message}") }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    listener.onError("Konfigurasi sesi gagal di HAL. Coba matikan HIST.")
                }
            }, bgHandler)
        } catch (e: Exception) { listener.onError("Error sesi preview: ${e.message}") }
    }

    private fun handleIncomingJpeg(bytes: ByteArray) {
        if (!isStackCapturing || expectedStackCount <= 1) {
            val saved = MediaStoreHelper.saveJpeg(context, bytes, isStacked = false)
            listener.onPhotoSaved(saved, false)
            return
        }
        synchronized(stackBuffer) {
            stackBuffer.add(bytes)
            val count = stackBuffer.size
            if (count < expectedStackCount) {
                listener.onStackProgress(count, expectedStackCount, false)
            } else {
                val frames = stackBuffer.toList()
                stackBuffer.clear()
                isStackCapturing = false
                listener.onStackProgress(count, expectedStackCount, true)
                val merged = MultiFrameStacker.stackJpegFrames(frames, 0)
                val saved = if (merged != null) MediaStoreHelper.saveJpeg(context, merged, isStacked = true) else null
                listener.onPhotoSaved(saved, true)
            }
        }
    }

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val now = System.currentTimeMillis()
            if (now - lastMetricTimeMs >= 160L) {
                lastMetricTimeMs = now
                listener.onLiveMetrics(result.get(CaptureResult.SENSOR_SENSITIVITY), result.get(CaptureResult.SENSOR_EXPOSURE_TIME))
            }
        }
    }

    private fun computeHistogramFromYPlane(buffer: java.nio.ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int) {
        val bins = FloatArray(64); var total = 0; var clipped = 0; val limit = buffer.limit()
        var y = 0
        while (y < height) {
            val rowStart = y * rowStride
            var x = 0
            while (x < width) {
                val idx = rowStart + x * pixelStride
                if (idx in 0 until limit) {
                    val luma = buffer.get(idx).toInt() and 0xFF
                    bins[luma ushr 2] += 1f; total++
                    if (luma >= 248) clipped++
                }
                x += 4
            }
            y += 4
        }
        listener.onHistogram(bins, if (total > 0) (clipped * 100f) / total else 0f)
    }

    fun applyLiveParameters() {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val specs = activeSpecs ?: return
        try {
            applyControlsToBuilder(builder, specs, forStillCapture = false, forVideoRecord = isRecording)
            if (session is CameraConstrainedHighSpeedCaptureSession) {
                session.setRepeatingBurst(session.createHighSpeedRequestList(builder.build()), repeatingCallback, bgHandler)
            } else {
                session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
            }
        } catch (_: Exception) {}
    }

    private fun applyControlsToBuilder(builder: CaptureRequest.Builder, specs: CameraSpecs, forStillCapture: Boolean, forVideoRecord: Boolean) {
        val s = currentSettings
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)

        if (s.manualExposureEnabled && specs.supportsManualSensor && specs.isoRange != null && specs.exposureRangeNs != null) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val clampedIso = s.iso.coerceIn(specs.isoRange.lower, specs.isoRange.upper)
            var maxExpForMode = specs.exposureRangeNs.upper
            if (s.mode == CaptureMode.VIDEO || forVideoRecord) {
                val frameCap = 1_000_000_000L / s.videoPreset.fps.coerceAtLeast(1)
                maxExpForMode = maxExpForMode.coerceAtMost(frameCap)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameCap)
            }
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, s.shutterNs.coerceIn(specs.exposureRangeNs.lower, maxExpForMode))
        } else {
            val aeMode = when {
                s.flashOption == FlashOption.ON && specs.hasFlash && forStillCapture -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                s.flashOption == FlashOption.AUTO && specs.hasFlash && s.mode == CaptureMode.PHOTO -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            specs.evRange?.let { builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, s.evIndex.coerceIn(it.lower, it.upper)) }
        }

        if (specs.hasFlash) {
            builder.set(CaptureRequest.FLASH_MODE, when {
                s.flashOption == FlashOption.TORCH -> CaptureRequest.FLASH_MODE_TORCH
                s.flashOption == FlashOption.ON && forStillCapture -> CaptureRequest.FLASH_MODE_SINGLE
                else -> CaptureRequest.FLASH_MODE_OFF
            })
        }

        builder.set(CaptureRequest.CONTROL_AE_LOCK, s.aeAfLocked && !s.manualExposureEnabled)
        if (s.manualFocusEnabled && specs.minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDistance.coerceIn(0f, specs.minFocusDistance))
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, if (s.mode == CaptureMode.VIDEO || forVideoRecord) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        builder.set(CaptureRequest.CONTROL_AWB_MODE, if (specs.availableAwbModes.contains(s.wbPreset.awbMode)) s.wbPreset.awbMode else CaptureRequest.CONTROL_AWB_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, s.aeAfLocked)

        val desiredNr = when (s.ispMode) {
            IspMode.CLEAN_OFF -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            IspMode.NATURAL_FAST -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            IspMode.HIGH_QUALITY -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
        }
        if (specs.availableNoiseModes.contains(desiredNr)) builder.set(CaptureRequest.NOISE_REDUCTION_MODE, desiredNr)

        val desiredEdge = when (s.ispMode) {
            IspMode.CLEAN_OFF -> CaptureRequest.EDGE_MODE_OFF
            IspMode.NATURAL_FAST -> CaptureRequest.EDGE_MODE_FAST
            IspMode.HIGH_QUALITY -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
        }
        if (specs.availableEdgeModes.contains(desiredEdge)) builder.set(CaptureRequest.EDGE_MODE, desiredEdge)

        if (s.toneProfile == ToneProfile.FLAT_LOG && specs.supportsContrastCurve) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
            val flatCurve = floatArrayOf(0.00f, 0.05f, 0.15f, 0.23f, 0.35f, 0.44f, 0.55f, 0.62f, 0.75f, 0.78f, 0.90f, 0.90f, 1.00f, 0.96f)
            builder.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(flatCurve, flatCurve, flatCurve))
        } else if (specs.availableTonemapModes.contains(CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)) {
            builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
        }

        if (s.mode == CaptureMode.VIDEO || forVideoRecord) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (s.eisEnabled && specs.supportsEis) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            val targetFps = s.videoPreset.fps
            val chosenRange = specs.fpsRanges.firstOrNull { it.lower == targetFps && it.upper == targetFps }
                ?: specs.fpsRanges.firstOrNull { it.upper == targetFps }
                ?: specs.fpsRanges.firstOrNull { it.upper >= targetFps }
            chosenRange?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }

        val arr = activeArraySize
        if (arr != null && s.zoomRatio > 1.0f) {
            val z = s.zoomRatio.coerceIn(1.0f, specs.maxDigitalZoom.coerceAtLeast(1.0f))
            val cropW = (arr.width() / z).roundToInt(); val cropH = (arr.height() / z).roundToInt()
            val left = (arr.width() - cropW) / 2; val top = (arr.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        } else if (arr != null) builder.set(CaptureRequest.SCALER_CROP_REGION, arr)
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val builder = previewBuilder ?: return
        val specs = activeSpecs ?: return
        val arr = activeArraySize ?: return
        if (currentSettings.manualFocusEnabled) return
        val x = (normX.coerceIn(0f, 1f) * arr.width()).roundToInt()
        val y = (normY.coerceIn(0f, 1f) * arr.height()).roundToInt()
        val box = (arr.width() * 0.08f).roundToInt()
        val meter = arrayOf(MeteringRectangle(Rect((x - box).coerceAtLeast(0), (y - box).coerceAtLeast(0), (x + box).coerceAtMost(arr.width()), (y + box).coerceAtMost(arr.height())), MeteringRectangle.METERING_WEIGHT_MAX))
        try {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, meter)
            if (!currentSettings.manualExposureEnabled) builder.set(CaptureRequest.CONTROL_AE_REGIONS, meter)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, bgHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            applyControlsToBuilder(builder, specs, forStillCapture = false, forVideoRecord = isRecording)
            if (session !is CameraConstrainedHighSpeedCaptureSession) session.setRepeatingRequest(builder.build(), repeatingCallback, bgHandler)
        } catch (_: Exception) {}
    }

    fun capturePhoto() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        val specs = activeSpecs ?: return
        if (isStackCapturing) return

        try {
            val deg = computeOrientationDegrees(specs)
            val captureBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                applyControlsToBuilder(this, specs, forStillCapture = true, forVideoRecord = false)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, deg)
            }
            if (currentSettings.stackFramesEnabled && currentSettings.stackFrameCount > 1) {
                synchronized(stackBuffer) { stackBuffer.clear() }
                expectedStackCount = currentSettings.stackFrameCount
                stackOrientationDeg = deg
                isStackCapturing = true
                listener.onStackProgress(0, expectedStackCount, false)
                val burst = List(expectedStackCount) { captureBuilder.build() }
                session.captureBurst(burst, null, bgHandler)
            } else {
                isStackCapturing = false
                expectedStackCount = 1
                session.capture(captureBuilder.build(), null, bgHandler)
            }
        } catch (e: Exception) {
            isStackCapturing = false
            listener.onError("Gagal mengambil foto: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    fun startRecording(hasAudioPermission: Boolean) {
        val camera = cameraDevice ?: return
        val specs = activeSpecs ?: return
        val st = textureView.surfaceTexture ?: return
        if (isRecording) return
        val preset = currentSettings.videoPreset
        val target = MediaStoreHelper.createPendingVideo(context) ?: run { listener.onError("Gagal buat file video."); return }
        pendingVideoTarget = target
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        try {
            val useAudio = currentSettings.recordAudio && hasAudioPermission && !preset.isHighSpeed
            if (useAudio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            if (target.uri != null) {
                videoPfd = context.contentResolver.openFileDescriptor(target.uri, "rw")
                recorder.setOutputFile(videoPfd?.fileDescriptor ?: throw IllegalStateException("FD null"))
            } else if (target.legacyFile != null) recorder.setOutputFile(target.legacyFile.absolutePath)
            val useHevc = currentSettings.videoCodec == VideoCodec.HEVC && specs.supportsHevcHardware
            recorder.setVideoEncoder(if (useHevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            recorder.setVideoEncodingBitRate(currentSettings.bitrateMbps * 1_000_000)
            recorder.setVideoFrameRate(preset.fps)
            recorder.setVideoSize(preset.width, preset.height)
            recorder.setOrientationHint(computeOrientationDegrees(specs))
            if (useAudio) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                recorder.setAudioEncodingBitRate(192_000)
                recorder.setAudioSamplingRate(48_000)
                recorder.setAudioChannels(2)
            }
            recorder.prepare(); mediaRecorder = recorder; closeSessionOnly()
            val previewSz = if (preset.isHighSpeed) Size(preset.width, preset.height) else choosePreviewSize(specs)
            currentPreviewSize = previewSz; st.setDefaultBufferSize(previewSz.width, previewSz.height)
            previewSurface = Surface(st)
            val surfaces = listOf(previewSurface!!, recorder.surface)
            previewBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(previewSurface!!); addTarget(recorder.surface)
                applyControlsToBuilder(this, specs, forStillCapture = false, forVideoRecord = true)
            }
            if (preset.isHighSpeed && specs.supportsHighSpeedVideo) {
                previewBuilder?.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(preset.fps, preset.fps))
                camera.createConstrainedHighSpeedCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            val hs = session as CameraConstrainedHighSpeedCaptureSession
                            hs.setRepeatingBurst(hs.createHighSpeedRequestList(previewBuilder!!.build()), repeatingCallback, bgHandler)
                            mediaRecorder?.start(); isRecording = true; listener.onRecordingStateChanged(true, null)
                        } catch (e: Exception) { abortRecording("120fps ditolak HAL: ${e.message}") }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) { abortRecording("Sesi 120fps gagal.") }
                }, bgHandler)
            } else {
                camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        try {
                            session.setRepeatingRequest(previewBuilder!!.build(), repeatingCallback, bgHandler)
                            mediaRecorder?.start(); isRecording = true; listener.onRecordingStateChanged(true, null)
                        } catch (e: Exception) { abortRecording("Gagal mulai rekam: ${e.message}") }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) { abortRecording("Konfigurasi ${preset.label} gagal.") }
                }, bgHandler)
            }
        } catch (e: Exception) { abortRecording("Error MediaRecorder: ${e.message}") }
    }

    private fun abortRecording(reason: String) {
        isRecording = false
        try { mediaRecorder?.reset(); mediaRecorder?.release() } catch (_: Exception) {}
        mediaRecorder = null
        try { videoPfd?.close() } catch (_: Exception) {}
        videoPfd = null
        pendingVideoTarget?.let { MediaStoreHelper.finalizeVideo(context, it, false) }
        pendingVideoTarget = null
        listener.onError(reason); listener.onRecordingStateChanged(false, null); createPreviewSession()
    }

    fun stopRecording() {
        if (!isRecording) return
        var succeeded = false; val savedTarget = pendingVideoTarget
        try { captureSession?.stopRepeating(); captureSession?.abortCaptures() } catch (_: Exception) {}
        try { mediaRecorder?.stop(); succeeded = true } catch (_: Exception) { listener.onError("Perekaman terlalu singkat.") }
        finally {
            try { mediaRecorder?.reset(); mediaRecorder?.release() } catch (_: Exception) {}
            mediaRecorder = null
            try { videoPfd?.close() } catch (_: Exception) {}
            videoPfd = null; isRecording = false
        }
        savedTarget?.let { MediaStoreHelper.finalizeVideo(context, it, succeeded) }
        pendingVideoTarget = null
        listener.onRecordingStateChanged(false, if (succeeded) savedTarget?.uri else null)
        createPreviewSession()
    }

    private fun computeOrientationDegrees(specs: CameraSpecs): Int {
        val deviceDeg = when (displayRotation) {
            Surface.ROTATION_0 -> 0; Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0
        }
        return if (specs.lensFacing == CameraCharacteristics.LENS_FACING_FRONT) (specs.sensorOrientation + deviceDeg) % 360
        else (specs.sensorOrientation - deviceDeg + 360) % 360
    }

    private fun closeSessionOnly() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        imageReader?.close(); imageReader = null
        analysisReader?.close(); analysisReader = null
        previewSurface?.release(); previewSurface = null
    }

    fun closeCamera() {
        if (isRecording) {
            try { mediaRecorder?.stop() } catch (_: Exception) {}
            try { mediaRecorder?.release() } catch (_: Exception) {}
            mediaRecorder = null
            try { videoPfd?.close() } catch (_: Exception) {}
            videoPfd = null
            pendingVideoTarget?.let { MediaStoreHelper.finalizeVideo(context, it, false) }
            pendingVideoTarget = null; isRecording = false
        }
        closeSessionOnly()
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
    }
}
