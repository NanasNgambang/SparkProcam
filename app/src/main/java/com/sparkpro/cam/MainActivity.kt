package com.sparkpro.cam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.*
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.sparkpro.cam.databinding.ActivityMainBinding
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.ln

class MainActivity : AppCompatActivity(), CameraEngineListener, SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var engine: CameraEngine
    private lateinit var sensorManager: SensorManager
    private var gravitySensor: Sensor? = null

    private var allSpecs: List<CameraSpecs> = emptyList()
    private var currentSpecIndex = 0
    private var settings = CameraSettings()

    private enum class ActiveSlider { NONE, ISO, SHUTTER, FOCUS, EV }
    private var activeSlider = ActiveSlider.NONE

    private val uiHandler = Handler(Looper.getMainLooper())
    private var recordStartTimeMs = 0L
    private var lastSavedUri: Uri? = null
    private lateinit var scaleDetector: ScaleGestureDetector

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (engine.isRecording) {
                val sec = ((System.currentTimeMillis() - recordStartTimeMs) / 1000L).toInt()
                binding.tvRecTimer.text = String.format("● %02d:%02d", sec / 60, sec % 60)
                uiHandler.postDelayed(this, 500L)
            }
        }
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) initializeCamerasAndOpen()
        else Toast.makeText(this, getString(R.string.permission_needed), Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        engine = CameraEngine(this, binding.textureView, this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        setupGestures()
        setupClickListeners()
        setupSeekBarListener()

        binding.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (hasCameraPermission()) initializeCamerasAndOpen() else permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                configurePreviewTransform(width, height, engine.currentPreviewSize)
            }
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    override fun onResume() {
        super.onResume()
        gravitySensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        engine.updateDisplayRotation(displayRotationSafely())
        if (binding.textureView.isAvailable && hasCameraPermission() && allSpecs.isNotEmpty()) {
            engine.openCamera(allSpecs[currentSpecIndex], settings)
        }
    }

    override fun onPause() {
        sensorManager.unregisterListener(this)
        uiHandler.removeCallbacks(timerRunnable)
        engine.closeCamera()
        super.onPause()
    }

    override fun onDestroy() { engine.stopThread(); super.onDestroy() }

    private fun displayRotationSafely(): Int = try {
        @Suppress("DEPRECATION") display?.rotation ?: windowManager.defaultDisplay.rotation
    } catch (_: Exception) { Surface.ROTATION_0 }

    private fun hasCameraPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun hasAudioPermission() = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun initializeCamerasAndOpen() {
        if (allSpecs.isEmpty()) {
            allSpecs = HardwareProbe.probeAllCameras(this)
            if (allSpecs.isEmpty()) { Toast.makeText(this, "Tidak ada kamera terdeteksi.", Toast.LENGTH_LONG).show(); return }
            val rearIdx = allSpecs.indexOfFirst { it.lensFacing == CameraCharacteristics.LENS_FACING_BACK }
            currentSpecIndex = if (rearIdx >= 0) rearIdx else 0
            applyDefaultSpecsToSettings(allSpecs[currentSpecIndex])
        }
        if (binding.textureView.isAvailable) engine.openCamera(allSpecs[currentSpecIndex], settings)
        refreshUiBadges()
    }

    private fun applyDefaultSpecsToSettings(specs: CameraSpecs) {
        settings.selectedPhotoSize = specs.maxJpegSize
        if (!specs.availableVideoPresets.contains(settings.videoPreset)) settings.videoPreset = specs.availableVideoPresets.first()
        if (!specs.supportsHevcHardware) settings.videoCodec = VideoCodec.H264
        specs.isoRange?.let { settings.iso = settings.iso.coerceIn(it.lower, it.upper) }
        specs.exposureRangeNs?.let { settings.shutterNs = settings.shutterNs.coerceIn(it.lower, it.upper) }
        if (!specs.hasFlash) settings.flashOption = FlashOption.OFF
        if (!specs.supportsEis) settings.eisEnabled = false
        if (!specs.supportsContrastCurve) settings.toneProfile = ToneProfile.STANDARD
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val specs = engine.activeSpecs ?: return false
                settings.zoomRatio = (settings.zoomRatio * detector.scaleFactor).coerceIn(1.0f, specs.maxDigitalZoom.coerceAtLeast(1.0f))
                binding.tvZoomBadge.text = String.format("%.1fx", settings.zoomRatio)
                engine.updateSettingsAndSession(settings, false)
                return true
            }
        })
        binding.textureView.setOnTouchListener { v, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                binding.overlayView.showFocusAt(event.x, event.y, settings.aeAfLocked)
                engine.triggerTapToFocus(event.x / v.width.coerceAtLeast(1), event.y / v.height.coerceAtLeast(1))
                if (activeSlider != ActiveSlider.NONE) toggleSlider(ActiveSlider.NONE)
            }
            true
        }
    }

    private fun setupClickListeners() {
        binding.btnModePhoto.setOnClickListener {
            if (engine.isRecording || settings.mode == CaptureMode.PHOTO) return@setOnClickListener
            settings.mode = CaptureMode.PHOTO; toggleSlider(ActiveSlider.NONE); refreshUiBadges()
            engine.updateSettingsAndSession(settings, true)
        }
        binding.btnModeVideo.setOnClickListener {
            if (engine.isRecording || settings.mode == CaptureMode.VIDEO) return@setOnClickListener
            settings.mode = CaptureMode.VIDEO; toggleSlider(ActiveSlider.NONE); refreshUiBadges()
            engine.updateSettingsAndSession(settings, true)
        }
        binding.btnShutter.setOnClickListener { handleShutterAction() }
        binding.btnSwitchCam.setOnClickListener {
            if (engine.isRecording || allSpecs.size < 2) return@setOnClickListener
            currentSpecIndex = (currentSpecIndex + 1) % allSpecs.size
            settings.zoomRatio = 1.0f; settings.aeAfLocked = false
            applyDefaultSpecsToSettings(allSpecs[currentSpecIndex]); refreshUiBadges()
            engine.openCamera(allSpecs[currentSpecIndex], settings)
        }
        binding.btnGallery.setOnClickListener {
            val intent = if (lastSavedUri != null) Intent(Intent.ACTION_VIEW).apply { data = lastSavedUri; addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            else Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
            try { startActivity(intent) } catch (_: Exception) { Toast.makeText(this, "Tidak ada galeri.", Toast.LENGTH_SHORT).show() }
        }
        binding.btnFlash.setOnClickListener {
            val specs = engine.activeSpecs ?: return@setOnClickListener
            if (!specs.hasFlash) return@setOnClickListener
            settings.flashOption = FlashOption.values()[(settings.flashOption.ordinal + 1) % FlashOption.values().size]
            refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
        }
        binding.btnStackToggle.setOnClickListener {
            if (engine.isRecording) return@setOnClickListener
            settings.stackFramesEnabled = !settings.stackFramesEnabled
            refreshUiBadges()
            Toast.makeText(this, if (settings.stackFramesEnabled) "Multi-Frame Stack 4x AKTIF (Low Noise)" else "Single Frame JPEG", Toast.LENGTH_SHORT).show()
        }
        binding.btnResolution.setOnClickListener {
            if (engine.isRecording) return@setOnClickListener
            val specs = engine.activeSpecs ?: return@setOnClickListener
            if (settings.mode == CaptureMode.PHOTO) {
                val options = specs.jpegSizes.take(6)
                val labels = options.map { "${it.width}×${it.height} (${String.format("%.1f", (it.width.toLong() * it.height.toLong()) / 1_000_000.0)} MP)" }.toTypedArray()
                AlertDialog.Builder(this).setTitle("Resolusi Foto").setItems(labels) { _, which ->
                    settings.selectedPhotoSize = options[which]; refreshUiBadges(); engine.updateSettingsAndSession(settings, true)
                }.show()
            } else {
                val presets = specs.availableVideoPresets
                AlertDialog.Builder(this).setTitle("Mode Video").setItems(presets.map { it.label }.toTypedArray()) { _, which ->
                    settings.videoPreset = presets[which]; refreshUiBadges(); engine.updateSettingsAndSession(settings, true)
                }.show()
            }
        }
        binding.btnBitrate.setOnClickListener {
            if (engine.isRecording) return@setOnClickListener
            val specs = engine.activeSpecs ?: return@setOnClickListener
            val codecs = if (specs.supportsHevcHardware) listOf(VideoCodec.HEVC, VideoCodec.H264) else listOf(VideoCodec.H264)
            val items = mutableListOf<Pair<VideoCodec, Int>>(); val labels = mutableListOf<String>()
            for (c in codecs) for (br in CameraSettings.BITRATE_OPTIONS) { items.add(c to br); labels.add("${c.label} — $br Mbps") }
            AlertDialog.Builder(this).setTitle("Codec & Bitrate").setItems(labels.toTypedArray()) { _, which ->
                settings.videoCodec = items[which].first; settings.bitrateMbps = items[which].second; refreshUiBadges()
            }.show()
        }
        binding.btnEis.setOnClickListener {
            val specs = engine.activeSpecs ?: return@setOnClickListener
            if (!specs.supportsEis) return@setOnClickListener
            settings.eisEnabled = !settings.eisEnabled; refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
        }
        binding.btnHistToggle.setOnClickListener {
            if (engine.isRecording) return@setOnClickListener
            settings.showHistogram = !settings.showHistogram; refreshUiBadges(); engine.updateSettingsAndSession(settings, true)
        }
        binding.btnGrid.setOnClickListener { settings.showGrid = !settings.showGrid; binding.overlayView.showGrid = settings.showGrid; refreshUiBadges() }
        binding.btnProbe.setOnClickListener {
            val report = HardwareProbe.buildFullReport(allSpecs)
            AlertDialog.Builder(this).setTitle("Hardware HAL Probe").setMessage(report)
                .setPositiveButton("Tutup", null)
                .setNeutralButton("Salin") { _, _ ->
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("SparkProCam v2", report))
                    Toast.makeText(this, "Disalin.", Toast.LENGTH_SHORT).show()
                }.show()
        }
        binding.btnAeAfLock.setOnClickListener {
            settings.aeAfLocked = !settings.aeAfLocked
            binding.btnAeAfLock.setImageResource(if (settings.aeAfLocked) R.drawable.ic_lock_closed else R.drawable.ic_lock_open)
            if (!settings.aeAfLocked) binding.overlayView.clearFocusReticle()
            engine.updateSettingsAndSession(settings, false)
        }
        binding.chipIso.setOnClickListener { toggleSlider(if (activeSlider == ActiveSlider.ISO) ActiveSlider.NONE else ActiveSlider.ISO) }
        binding.chipShutter.setOnClickListener { toggleSlider(if (activeSlider == ActiveSlider.SHUTTER) ActiveSlider.NONE else ActiveSlider.SHUTTER) }
        binding.chipFocus.setOnClickListener { toggleSlider(if (activeSlider == ActiveSlider.FOCUS) ActiveSlider.NONE else ActiveSlider.FOCUS) }
        binding.chipEv.setOnClickListener { if (!settings.manualExposureEnabled) toggleSlider(if (activeSlider == ActiveSlider.EV) ActiveSlider.NONE else ActiveSlider.EV) }
        binding.chipWb.setOnClickListener {
            settings.wbPreset = WbPreset.values()[(settings.wbPreset.ordinal + 1) % WbPreset.values().size]
            refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
        }
        binding.chipIsp.setOnClickListener {
            settings.ispMode = IspMode.values()[(settings.ispMode.ordinal + 1) % IspMode.values().size]
            refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
        }
        binding.chipTone.setOnClickListener {
            val specs = engine.activeSpecs ?: return@setOnClickListener
            if (!specs.supportsContrastCurve) { Toast.makeText(this, "Tone curve FLAT tidak diekspos HAL.", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
            settings.toneProfile = if (settings.toneProfile == ToneProfile.STANDARD) ToneProfile.FLAT_LOG else ToneProfile.STANDARD
            refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
        }
        binding.btnSliderAuto.setOnClickListener {
            when (activeSlider) {
                ActiveSlider.ISO, ActiveSlider.SHUTTER -> settings.manualExposureEnabled = false
                ActiveSlider.FOCUS -> settings.manualFocusEnabled = false
                ActiveSlider.EV -> settings.evIndex = 0
                ActiveSlider.NONE -> Unit
            }
            refreshUiBadges(); syncSliderPanel(); engine.updateSettingsAndSession(settings, false)
        }
        binding.btnSliderPreset.setOnClickListener {
            if (activeSlider == ActiveSlider.SHUTTER && settings.mode == CaptureMode.VIDEO) {
                settings.shutterNs = 1_000_000_000L / (settings.videoPreset.fps * 2).coerceAtLeast(1)
                settings.manualExposureEnabled = true
                syncSliderPanel(); refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
            }
        }
    }

    private fun toggleSlider(target: ActiveSlider) {
        activeSlider = target
        binding.sliderPanel.visibility = if (target == ActiveSlider.NONE) View.GONE else View.VISIBLE
        if (target != ActiveSlider.NONE) syncSliderPanel()
    }

    private fun syncSliderPanel() {
        val specs = engine.activeSpecs ?: return
        when (activeSlider) {
            ActiveSlider.ISO -> {
                val range = specs.isoRange ?: return
                binding.tvSliderTitle.text = "ISO SENSITIVITY"; binding.btnSliderPreset.visibility = View.GONE
                binding.seekManual.progress = (((settings.iso - range.lower).toFloat() / (range.upper - range.lower).coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 100)
                val maxAnalog = specs.maxAnalogIso ?: 1600
                binding.tvSliderValue.text = if (settings.manualExposureEnabled) "${settings.iso}" else "AUTO"
                binding.tvSliderValue.setTextColor(if (settings.iso > maxAnalog && settings.manualExposureEnabled) Color.parseColor("#FFFF3B30") else Color.WHITE)
                binding.tvSliderHint.text = "Zona analog bersih: ${range.lower}–$maxAnalog"
            }
            ActiveSlider.SHUTTER -> {
                val range = specs.exposureRangeNs ?: return
                binding.tvSliderTitle.text = "SHUTTER SPEED"
                binding.btnSliderPreset.visibility = if (settings.mode == CaptureMode.VIDEO) View.VISIBLE else View.GONE
                if (settings.mode == CaptureMode.VIDEO) binding.btnSliderPreset.text = "180° (1/${settings.videoPreset.fps * 2})"
                val maxCap = if (settings.mode == CaptureMode.VIDEO) range.upper.coerceAtMost(1_000_000_000L / settings.videoPreset.fps.coerceAtLeast(1)) else range.upper.coerceAtMost(8_000_000_000L)
                val lo = ln(range.lower.toDouble().coerceAtLeast(1.0)); val hi = ln(maxCap.toDouble().coerceAtLeast(2.0))
                val cur = ln(settings.shutterNs.toDouble().coerceIn(range.lower.toDouble(), maxCap.toDouble()))
                binding.seekManual.progress = (((cur - lo) / (hi - lo).coerceAtLeast(0.01)) * 100.0).toInt().coerceIn(0, 100)
                binding.tvSliderValue.text = if (settings.manualExposureEnabled) CameraSettings.formatShutter(settings.shutterNs) else "AUTO"
                binding.tvSliderValue.setTextColor(Color.WHITE)
                binding.tvSliderHint.text = if (settings.mode == CaptureMode.VIDEO) "Gunakan aturan 180° untuk motion blur natural." else "Manual Exposure (M)"
            }
            ActiveSlider.FOCUS -> {
                binding.tvSliderTitle.text = "MANUAL FOCUS"; binding.btnSliderPreset.visibility = View.GONE
                binding.seekManual.progress = ((settings.focusDistance / specs.minFocusDistance.coerceAtLeast(0.01f)).coerceIn(0f, 1f) * 100f).toInt()
                binding.tvSliderValue.text = if (settings.manualFocusEnabled) (if (settings.focusDistance < 0.05f) "∞" else String.format("%.2f D", settings.focusDistance)) else "AF"
                binding.tvSliderValue.setTextColor(Color.WHITE)
                binding.tvSliderHint.text = "Kiri = ∞, Kanan = Makro"
            }
            ActiveSlider.EV -> {
                val range = specs.evRange ?: return
                binding.tvSliderTitle.text = "EV COMPENSATION"; binding.btnSliderPreset.visibility = View.GONE
                binding.seekManual.progress = (((settings.evIndex - range.lower).toFloat() / (range.upper - range.lower).coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 100)
                binding.tvSliderValue.text = String.format("%+.1f EV", settings.evIndex * (specs.evStep?.toFloat() ?: 0.33f))
                binding.tvSliderValue.setTextColor(Color.WHITE)
                binding.tvSliderHint.text = "Turunkan EV di siang terik untuk cegah highlight pecah."
            }
            ActiveSlider.NONE -> Unit
        }
    }

    private fun setupSeekBarListener() {
        binding.seekManual.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val specs = engine.activeSpecs ?: return
                val p = progress / 100.0
                when (activeSlider) {
                    ActiveSlider.ISO -> specs.isoRange?.let { settings.iso = (it.lower + p * (it.upper - it.lower)).toInt(); settings.manualExposureEnabled = true }
                    ActiveSlider.SHUTTER -> specs.exposureRangeNs?.let {
                        val maxCap = if (settings.mode == CaptureMode.VIDEO) it.upper.coerceAtMost(1_000_000_000L / settings.videoPreset.fps.coerceAtLeast(1)) else it.upper.coerceAtMost(8_000_000_000L)
                        settings.shutterNs = exp(ln(it.lower.toDouble().coerceAtLeast(1.0)) + p * (ln(maxCap.toDouble().coerceAtLeast(2.0)) - ln(it.lower.toDouble().coerceAtLeast(1.0)))).toLong()
                        settings.manualExposureEnabled = true
                    }
                    ActiveSlider.FOCUS -> if (specs.minFocusDistance > 0f) { settings.focusDistance = (p * specs.minFocusDistance).toFloat(); settings.manualFocusEnabled = true }
                    ActiveSlider.EV -> specs.evRange?.let { settings.evIndex = (it.lower + p * (it.upper - it.lower)).toInt() }
                    ActiveSlider.NONE -> return
                }
                syncSliderPanel(); refreshUiBadges(); engine.updateSettingsAndSession(settings, false)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun handleShutterAction() {
        if (settings.mode == CaptureMode.PHOTO) {
            binding.shutterFlashView.alpha = 0.7f
            binding.shutterFlashView.animate().alpha(0f).setDuration(140L).start()
            engine.capturePhoto()
        } else {
            if (engine.isRecording) engine.stopRecording() else engine.startRecording(hasAudioPermission())
        }
    }

    private fun refreshUiBadges() {
        val isVideo = settings.mode == CaptureMode.VIDEO
        val amber = ContextCompat.getColor(this, R.color.accent_amber)
        val white = ContextCompat.getColor(this, R.color.text_primary)
        val dim = ContextCompat.getColor(this, R.color.text_secondary)

        binding.btnModePhoto.setTextColor(if (!isVideo) amber else dim)
        binding.btnModeVideo.setTextColor(if (isVideo) amber else dim)
        binding.btnStackToggle.visibility = if (!isVideo) View.VISIBLE else View.GONE
        binding.btnStackToggle.setTextColor(if (settings.stackFramesEnabled) amber else dim)
        binding.btnBitrate.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnEis.visibility = if (isVideo) View.VISIBLE else View.GONE

        if (!engine.isRecording) {
            binding.shutterInner.setBackgroundResource(
                when {
                    isVideo -> R.drawable.bg_shutter_inner_video
                    settings.stackFramesEnabled -> R.drawable.bg_shutter_inner_stack
                    else -> R.drawable.bg_shutter_inner_photo
                }
            )
        }

        if (isVideo) {
            binding.btnResolution.text = settings.videoPreset.label
            binding.btnBitrate.text = "${settings.videoCodec.label} ${settings.bitrateMbps}M"
            binding.btnEis.text = if (settings.eisEnabled) "EIS ON" else "EIS OFF"
            binding.btnEis.setTextColor(if (settings.eisEnabled) amber else white)
        } else {
            val sz = settings.selectedPhotoSize ?: engine.activeSpecs?.maxJpegSize
            sz?.let { binding.btnResolution.text = "${String.format("%.1f", (it.width.toLong() * it.height.toLong()) / 1_000_000.0)}MP" }
        }
        binding.btnFlash.setImageResource(if (settings.flashOption == FlashOption.OFF) R.drawable.ic_flash_off else R.drawable.ic_flash_on)
        binding.histogramView.visibility = if (settings.showHistogram) View.VISIBLE else View.GONE
        binding.btnHistToggle.setTextColor(if (settings.showHistogram) amber else dim)
        binding.chipIso.text = if (settings.manualExposureEnabled) "ISO ${settings.iso}" else "ISO A"
        binding.chipShutter.text = if (settings.manualExposureEnabled) CameraSettings.formatShutter(settings.shutterNs) else "SS A"
        binding.chipFocus.text = if (settings.manualFocusEnabled) "MF" else "AF"
        binding.chipEv.text = if (settings.evIndex == 0) "EV 0" else "EV ${if (settings.evIndex > 0) "+" else ""}${settings.evIndex}"
        binding.chipWb.text = settings.wbPreset.label
        binding.chipIsp.text = settings.ispMode.label
        binding.chipTone.text = settings.toneProfile.label
        binding.chipIso.setTextColor(if (settings.manualExposureEnabled) amber else white)
        binding.chipShutter.setTextColor(if (settings.manualExposureEnabled) amber else white)
        binding.chipFocus.setTextColor(if (settings.manualFocusEnabled) amber else white)
        binding.chipTone.setTextColor(if (settings.toneProfile == ToneProfile.FLAT_LOG) amber else white)
        binding.tvZoomBadge.text = String.format("%.1fx", settings.zoomRatio)
    }

    private fun configurePreviewTransform(viewWidth: Int, viewHeight: Int, bufferSize: Size) {
        if (viewWidth == 0 || viewHeight == 0) return
        val matrix = Matrix()
        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val bufferRect = RectF(0f, 0f, bufferSize.height.toFloat(), bufferSize.width.toFloat())
        val cx = viewRect.centerX(); val cy = viewRect.centerY()
        bufferRect.offset(cx - bufferRect.centerX(), cy - bufferRect.centerY())
        matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.CENTER)
        val scale = minOf(viewWidth.toFloat() / bufferSize.height.toFloat(), viewHeight.toFloat() / bufferSize.width.toFloat())
        matrix.setScale((bufferSize.height.toFloat() * scale) / viewWidth.toFloat(), (bufferSize.width.toFloat() * scale) / viewHeight.toFloat(), cx, cy)
        binding.textureView.setTransform(matrix)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) { handleShutterAction(); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCameraOpened(specs: CameraSpecs, previewSize: Size) { runOnUiThread { configurePreviewTransform(binding.textureView.width, binding.textureView.height, previewSize); refreshUiBadges() } }
    override fun onLiveMetrics(iso: Int?, shutterNs: Long?) { runOnUiThread { binding.tvHudInfo.text = "ISO ${iso ?: "--"}  SS ${if (shutterNs != null) CameraSettings.formatShutter(shutterNs) else "--"}" } }
    override fun onHistogram(bins: FloatArray, highlightClipPct: Float) { binding.histogramView.updateHistogram(bins, highlightClipPct) }
    override fun onStackProgress(current: Int, total: Int, isProcessing: Boolean) {
        runOnUiThread {
            binding.tvStackStatus.visibility = View.VISIBLE
            binding.tvStackStatus.text = if (isProcessing) "Merging 4x frames..." else "Burst $current/$total"
        }
    }
    override fun onPhotoSaved(uri: Uri?, isStacked: Boolean) {
        runOnUiThread {
            binding.tvStackStatus.visibility = View.GONE
            if (uri != null) {
                lastSavedUri = uri
                Toast.makeText(this, if (isStacked) "Foto Stack 4x tersimpan (DCIM/SparkProCam)" else "Foto tersimpan (DCIM/SparkProCam)", Toast.LENGTH_SHORT).show()
            } else Toast.makeText(this, "Gagal menyimpan foto.", Toast.LENGTH_SHORT).show()
        }
    }
    override fun onRecordingStateChanged(isRecording: Boolean, savedUri: Uri?) {
        runOnUiThread {
            if (isRecording) {
                recordStartTimeMs = System.currentTimeMillis()
                binding.tvRecTimer.visibility = View.VISIBLE
                binding.shutterInner.setBackgroundResource(R.drawable.bg_shutter_inner_recording)
                uiHandler.post(timerRunnable)
            } else {
                uiHandler.removeCallbacks(timerRunnable)
                binding.tvRecTimer.visibility = View.GONE
                refreshUiBadges()
                if (savedUri != null) { lastSavedUri = savedUri; Toast.makeText(this, "Video tersimpan (DCIM/SparkProCam)", Toast.LENGTH_SHORT).show() }
            }
        }
    }
    override fun onError(message: String) { runOnUiThread { binding.tvStackStatus.visibility = View.GONE; Toast.makeText(this, message, Toast.LENGTH_LONG).show() } }
    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || !settings.showGrid) return
        binding.overlayView.setRollDegrees(Math.toDegrees(atan2(event.values[0].toDouble(), event.values[1].toDouble())).toFloat())
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
