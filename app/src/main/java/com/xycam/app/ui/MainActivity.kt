package com.xycam.app.ui

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.util.Size
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.xycam.app.R
import com.xycam.app.camera.Camera2Controller
import com.xycam.app.camera.CameraCapabilityResolver
import com.xycam.app.camera.CameraHardwareProfile
import com.xycam.app.camera.DeviceOrientationTracker
import com.xycam.app.camera.LensOption
import com.xycam.app.camera.ProControlsState
import com.xycam.app.camera.WhiteBalancePreset
import com.xycam.app.databinding.ActivityMainBinding
import com.xycam.app.gl.DualCameraGlEngine
import com.xycam.app.media.DualPhotoProcessor
import com.xycam.app.media.DualRecordingSession
import com.xycam.app.media.EncoderCapabilityChecker
import com.xycam.app.media.EncoderCapabilityResolver
import com.xycam.app.media.LatestCaptureItem
import com.xycam.app.media.MediaStorageHelper
import com.xycam.app.media.VideoQualityEvaluator
import com.xycam.app.settings.CaptureMode
import com.xycam.app.settings.FlashMode
import com.xycam.app.settings.OutputMode
import com.xycam.app.settings.PreviewLayout
import com.xycam.app.settings.SettingsRepository
import com.xycam.app.settings.TimerDuration
import com.xycam.app.settings.VideoFps
import com.xycam.app.settings.VideoResolution
import com.xycam.app.settings.VolumeAction
import com.xycam.app.settings.XYCamConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity(), SurfaceHolder.Callback, Camera2Controller.Listener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: SettingsRepository
    private lateinit var capabilityResolver: CameraCapabilityResolver
    private lateinit var cameraController: Camera2Controller
    private lateinit var glEngine: DualCameraGlEngine
    private lateinit var encoderChecker: EncoderCapabilityChecker
    private lateinit var storageHelper: MediaStorageHelper
    private lateinit var recordingSession: DualRecordingSession
    private lateinit var photoProcessor: DualPhotoProcessor
    private lateinit var orientationTracker: DeviceOrientationTracker
    private lateinit var horizonSensor: HorizonSensorHelper

    private var mediaActionSound: MediaActionSound? = null
    private var recDotAnimator: ObjectAnimator? = null

    private var surfaceReady = false
    private var hasRequestedPermissionsOnce = false
    private var currentLenses: List<LensOption> = emptyList()
    private var activeCameraId: String? = null
    private var activeLensIndex: Int = 0
    private var activeZoom: Float = 1.0f
    private var currentEvNormalized: Float = 0f
    private var latestCapture: LatestCaptureItem? = null

    private var isCapturingPhoto = false
    private var isReconfiguringCamera = false
    private var videoQualitySheet: VideoQualityBottomSheet? = null
    private var countdownJob: Job? = null
    private var statusBannerJob: Job? = null
    private var isDraggingEv = false
    private var evDragStartY = 0f
    private var evDragStartNorm = 0f
    private var isDraggingLandscapePan = false
    private var panDragStartY = 0f
    private var panDragStartOffset = 0f
    private var landscapeOffsetY = 0f
    private var currentSensorAspect = 3f / 4f

    private enum class ActiveProParam { NONE, ISO, SHUTTER, FOCUS }
    private var proState = ProControlsState()
    private var activeProParam = ActiveProParam.NONE
    private var suppressProSeekbar = false

    private var lastAppliedCameraKey: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasRequestedPermissionsOnce = true
        val cameraGranted = results[Manifest.permission.CAMERA] == true || hasCameraPermission()
        updatePermissionOverlay(!cameraGranted)
        if (cameraGranted) {
            refreshLensesAndOpenCamera(forceReopen = true)
            refreshLatestGalleryThumbnail()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureSystemBarsAndInsets()

        repo = SettingsRepository.getInstance(this)
        capabilityResolver = CameraCapabilityResolver(this)
        cameraController = Camera2Controller(this, capabilityResolver).also { it.setListener(this) }
        glEngine = DualCameraGlEngine()
        encoderChecker = EncoderCapabilityChecker()
        storageHelper = MediaStorageHelper(this)
        recordingSession = DualRecordingSession(glEngine, encoderChecker, storageHelper)
        photoProcessor = DualPhotoProcessor(storageHelper)

        orientationTracker = DeviceOrientationTracker(this) { deg ->
            runOnUiThread {
                binding.cameraOverlayView.deviceOrientationDegrees = deg
                rotateControlIconsForOrientation(deg)
                refreshVideoQualitySheetIfShowing()
            }
        }
        horizonSensor = HorizonSensorHelper(this) { tilt, valid ->
            runOnUiThread {
                binding.cameraOverlayView.horizonValid = valid
                binding.cameraOverlayView.horizonTiltDegrees = tilt
            }
        }
        mediaActionSound = runCatching {
            MediaActionSound().apply {
                load(MediaActionSound.SHUTTER_CLICK)
                load(MediaActionSound.START_VIDEO_RECORDING)
                load(MediaActionSound.STOP_VIDEO_RECORDING)
            }
        }.getOrNull()

        setupGalleryThumbnailClip()
        setupViewfinderAspectRatio()
        setupViewfinderGestures()
        setupButtonListeners()

        binding.cameraSurfaceView.holder.addCallback(this)

        lifecycleScope.launch {
            repo.config.collect { cfg ->
                applyConfigToUi(cfg)
            }
        }

        requestPermissionsIfNeeded()
    }

    private fun configureSystemBarsAndInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
    }

    private fun setupGalleryThumbnailClip() {
        val radiusPx = 8f * resources.displayMetrics.density
        binding.btnGallery.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }
        binding.btnGallery.clipToOutline = true
    }

    /**
     * Full-width preview matching the active 4:3 Open-Gate sensor ratio (3:4 in portrait),
     * capped cleanly if vertical space is smaller.
     */
    private fun setupViewfinderAspectRatio() {
        binding.viewfinderWrapper.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyViewfinderSize()
        }
    }

    private fun applyViewfinderSize() {
        val availW = binding.viewfinderWrapper.width
        val availH = binding.viewfinderWrapper.height
        if (availW <= 0 || availH <= 0) return

        val desiredH = (availW / currentSensorAspect).toInt()
        val targetW: Int
        val targetH: Int
        if (desiredH <= availH) {
            targetW = availW
            targetH = desiredH
        } else {
            targetH = availH
            targetW = (availH * currentSensorAspect).toInt()
        }

        val lp = binding.viewfinderContainer.layoutParams
        if (lp.width != targetW || lp.height != targetH) {
            binding.viewfinderContainer.post {
                val curLp = binding.viewfinderContainer.layoutParams
                if (curLp.width != targetW || curLp.height != targetH) {
                    curLp.width = targetW
                    curLp.height = targetH
                    binding.viewfinderContainer.layoutParams = curLp
                }
            }
        }
    }

    private fun setupViewfinderGestures() {
        val scaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val profile = cameraController.activeProfile ?: return false
                    val nextZoom = (activeZoom * detector.scaleFactor)
                        .coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
                    activeZoom = nextZoom
                    cameraController.setZoomRatio(nextZoom)
                    updateLensPillHighlightForZoom(nextZoom)
                    return true
                }
            }
        )

        val gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (binding.cameraOverlayView.isPointOnLandscapePanHandle(e.x, e.y)) {
                        landscapeOffsetY = 0f
                        binding.cameraOverlayView.landscapeOffsetY = 0f
                        glEngine.setLandscapeOffsetY(0f)
                        performLightHaptic(binding.cameraOverlayView)
                        showStatusBanner("Landscape frame centered")
                        return true
                    }
                    return false
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (binding.cameraOverlayView.isPointOnLandscapePanHandle(e.x, e.y)) {
                        return true
                    }
                    val w = binding.cameraOverlayView.width.toFloat()
                    val h = binding.cameraOverlayView.height.toFloat()
                    if (w > 0f && h > 0f) {
                        cameraController.triggerTapToFocus(e.x / w, e.y / h)
                        binding.cameraOverlayView.showFocusAt(e.x, e.y, currentEvNormalized)
                    }
                    return true
                }

                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    if (recordingSession.isActive || isDraggingEv || isDraggingLandscapePan) return false
                    val dx = e2.x - (e1?.x ?: return false)
                    val dy = e2.y - e1.y
                    if (abs(dx) > 120f && abs(dx) > abs(dy) * 1.8f && abs(velocityX) > 300f) {
                        val nextMode = if (dx < 0) CaptureMode.VIDEO else CaptureMode.PHOTO
                        if (repo.current.captureMode != nextMode) {
                            repo.setCaptureMode(nextMode)
                            performLightHaptic(binding.modeSwitcherContainer)
                        }
                        return true
                    }
                    return false
                }
            }
        )

        binding.cameraOverlayView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            if (scaleDetector.isInProgress) {
                isDraggingEv = false
                isDraggingLandscapePan = false
                return@setOnTouchListener true
            }

            gestureDetector.onTouchEvent(event)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (binding.cameraOverlayView.isPointOnLandscapePanHandle(event.x, event.y)) {
                        isDraggingLandscapePan = true
                        panDragStartY = event.y
                        panDragStartOffset = landscapeOffsetY
                        isDraggingEv = false
                    } else if (binding.cameraOverlayView.isFocusUiVisible) {
                        evDragStartY = event.y
                        evDragStartNorm = currentEvNormalized
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDraggingLandscapePan && event.pointerCount == 1) {
                        val dy = event.y - panDragStartY
                        val sensitivity = (binding.cameraOverlayView.height * 0.28f).coerceAtLeast(160f)
                        val nextOffset = (panDragStartOffset + dy / sensitivity).coerceIn(-1f, 1f)
                        landscapeOffsetY = nextOffset
                        binding.cameraOverlayView.landscapeOffsetY = nextOffset
                        glEngine.setLandscapeOffsetY(nextOffset)
                    } else if (binding.cameraOverlayView.isFocusUiVisible && event.pointerCount == 1) {
                        val dy = evDragStartY - event.y
                        if (isDraggingEv || abs(dy) > 24f) {
                            isDraggingEv = true
                            val deltaNorm = dy / (binding.cameraOverlayView.height * 0.35f).coerceAtLeast(180f)
                            currentEvNormalized = (evDragStartNorm + deltaNorm).coerceIn(-1f, 1f)
                            binding.cameraOverlayView.updateEvNormalized(currentEvNormalized)
                            cameraController.setExposureCompensationNormalized(currentEvNormalized)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDraggingEv = false
                    isDraggingLandscapePan = false
                }
            }
            true
        }
    }

    private fun setupButtonListeners() {
        binding.btnFlash.setOnClickListener {
            val cfg = repo.current
            val next = if (cfg.captureMode == CaptureMode.VIDEO) {
                cfg.flashMode.nextForVideo()
            } else {
                cfg.flashMode.nextForPhoto()
            }
            repo.setFlashMode(next)
            cameraController.setFlashMode(next)
            performLightHaptic(it)
        }

        binding.btnModeDual.setOnClickListener {
            if (!recordingSession.isActive) {
                repo.setOutputMode(OutputMode.DUAL)
                performLightHaptic(it)
            }
        }
        binding.btnModeX.setOnClickListener {
            if (!recordingSession.isActive) {
                repo.setOutputMode(OutputMode.LANDSCAPE)
                performLightHaptic(it)
            }
        }
        binding.btnModeY.setOnClickListener {
            if (!recordingSession.isActive) {
                repo.setOutputMode(OutputMode.PORTRAIT)
                performLightHaptic(it)
            }
        }

        binding.btnTimer.setOnClickListener {
            if (!recordingSession.isActive) {
                repo.setTimerDuration(repo.current.timerDuration.next())
                performLightHaptic(it)
            }
        }

        binding.btnSettings.setOnClickListener {
            if (!recordingSession.isActive) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        }

        binding.btnResolutionPill.setOnClickListener {
            if (!recordingSession.isActive && !isReconfiguringCamera) {
                openVideoQualitySheet()
                performLightHaptic(it)
            }
        }

        binding.btnCapturePhoto.setOnClickListener {
            if (!recordingSession.isActive && repo.current.captureMode != CaptureMode.PHOTO) {
                repo.setCaptureMode(CaptureMode.PHOTO)
                performLightHaptic(it)
            }
        }
        binding.btnCaptureVideo.setOnClickListener {
            if (!recordingSession.isActive && repo.current.captureMode != CaptureMode.VIDEO) {
                repo.setCaptureMode(CaptureMode.VIDEO)
                performLightHaptic(it)
            }
        }

        binding.btnShutter.setOnClickListener {
            onShutterTriggered()
        }

        binding.btnPauseResume.setOnClickListener {
            if (recordingSession.isActive) {
                val nextPaused = !recordingSession.isPaused
                recordingSession.setPaused(nextPaused)
                updatePauseResumeUi(nextPaused)
                performLightHaptic(it)
            }
        }

        binding.btnGallery.setOnClickListener {
            openLatestInGallery()
        }

        binding.btnFlipCamera.setOnClickListener {
            if (!recordingSession.isActive && !isReconfiguringCamera) {
                repo.setUseFrontCamera(!repo.current.useFrontCamera)
                performLightHaptic(it)
            }
        }

        binding.btnGrantPermission.setOnClickListener {
            if (hasRequestedPermissionsOnce && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                val settingsIntent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
                startActivity(settingsIntent)
            } else {
                requestPermissionsIfNeeded()
            }
        }

        // Quick 1-tap Preview Layout toggle (Overlay -> Portrait top -> Landscape top)
        binding.btnPreviewLayout.setOnClickListener {
            val next = repo.current.previewLayout.next()
            repo.setPreviewLayout(next)
            showStatusBanner(next.displayName)
            performLightHaptic(it)
        }

        setupProControlsListeners()
    }

    private fun setupProControlsListeners() {
        binding.btnProToggle.setOnClickListener {
            val nextEnabled = !proState.enabled
            proState = if (nextEnabled) {
                proState.copy(enabled = true)
            } else {
                activeProParam = ActiveProParam.NONE
                ProControlsState(enabled = false)
            }
            cameraController.updateProControls(proState)
            updateProControlsUi()
            performLightHaptic(it)
        }

        binding.btnProIso.setOnClickListener {
            toggleActiveProParam(ActiveProParam.ISO)
            performLightHaptic(it)
        }
        binding.btnProShutter.setOnClickListener {
            toggleActiveProParam(ActiveProParam.SHUTTER)
            performLightHaptic(it)
        }
        binding.btnProFocus.setOnClickListener {
            val profile = cameraController.activeProfile
            if (profile != null && profile.minFocusDistance <= 0f) {
                showStatusBanner("Manual focus isn't supported on this lens")
                return@setOnClickListener
            }
            toggleActiveProParam(ActiveProParam.FOCUS)
            performLightHaptic(it)
        }
        binding.btnProWb.setOnClickListener {
            proState = proState.copy(whiteBalance = proState.whiteBalance.next())
            cameraController.updateProControls(proState)
            updateProControlsUi()
            performLightHaptic(it)
        }
        binding.btnProLock.setOnClickListener {
            proState = proState.copy(aeAfLocked = !proState.aeAfLocked)
            cameraController.updateProControls(proState)
            updateProControlsUi()
            performLightHaptic(it)
        }
        binding.btnProAuto.setOnClickListener {
            proState = when (activeProParam) {
                ActiveProParam.ISO -> proState.copy(manualIso = null)
                ActiveProParam.SHUTTER -> proState.copy(manualShutterNs = null)
                ActiveProParam.FOCUS -> proState.copy(manualFocusDiopters = null)
                ActiveProParam.NONE -> proState
            }
            cameraController.updateProControls(proState)
            updateProControlsUi()
            performLightHaptic(it)
        }

        binding.seekProValue.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppressProSeekbar) return
                val profile = cameraController.activeProfile ?: return
                val frac = progress / 100f
                when (activeProParam) {
                    ActiveProParam.ISO -> {
                        val minIso = profile.isoRange.lower
                        val maxIso = profile.isoRange.upper.coerceAtMost(6400)
                        val iso = (minIso + frac * (maxIso - minIso)).toInt()
                            .coerceIn(minIso, profile.isoRange.upper)
                        proState = proState.copy(manualIso = iso)
                    }
                    ActiveProParam.SHUTTER -> {
                        val stops = availableShutterStops(profile)
                        if (stops.isNotEmpty()) {
                            val idx = (frac * (stops.size - 1)).toInt().coerceIn(0, stops.lastIndex)
                            proState = proState.copy(manualShutterNs = stops[idx])
                        }
                    }
                    ActiveProParam.FOCUS -> {
                        if (profile.minFocusDistance > 0f) {
                            val diopters = frac * profile.minFocusDistance
                            proState = proState.copy(manualFocusDiopters = diopters)
                        }
                    }
                    ActiveProParam.NONE -> return
                }
                cameraController.updateProControls(proState)
                updateProControlsUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun availableShutterStops(profile: CameraHardwareProfile): List<Long> {
        val cfg = repo.current
        val maxVideoNs = if (cfg.captureMode == CaptureMode.VIDEO) {
            1_000_000_000L / cfg.videoFps.value
        } else {
            profile.exposureTimeRangeNs.upper
        }
        val upper = minOf(profile.exposureTimeRangeNs.upper, maxVideoNs)
        val filtered = ProControlsState.SHUTTER_STOPS_NS.filter {
            it in profile.exposureTimeRangeNs.lower..upper
        }
        return if (filtered.isNotEmpty()) filtered else listOf(upper)
    }

    private fun toggleActiveProParam(param: ActiveProParam) {
        activeProParam = if (activeProParam == param) ActiveProParam.NONE else param
        updateProControlsUi()
    }

    private fun updateProControlsUi() {
        val enabled = proState.enabled
        binding.proControlsContainer.visibility = if (enabled) View.VISIBLE else View.GONE
        if (enabled) {
            binding.btnProToggle.setBackgroundResource(R.drawable.bg_orientation_active)
            binding.btnProToggle.setTextColor(Color.BLACK)
        } else {
            binding.btnProToggle.setBackgroundResource(R.drawable.bg_orientation_inactive)
            binding.btnProToggle.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
        if (!enabled) return

        val isoText = proState.manualIso?.let { "ISO $it" } ?: "ISO Auto"
        val shutterText = proState.manualShutterNs?.let { ProControlsState.formatShutter(it) } ?: "S Auto"
        val focusText = proState.manualFocusDiopters?.let {
            val profile = cameraController.activeProfile
            val pct = if (profile != null && profile.minFocusDistance > 0f) {
                ((it / profile.minFocusDistance) * 100).toInt().coerceIn(0, 100)
            } else 0
            "MF $pct%"
        } ?: "AF"
        val wbText = "WB ${proState.whiteBalance.label}"

        binding.btnProIso.text = isoText
        binding.btnProShutter.text = shutterText
        binding.btnProFocus.text = focusText
        binding.btnProWb.text = wbText
        binding.btnProLock.text = if (proState.aeAfLocked) "Locked" else "Lock"

        styleProButton(binding.btnProIso, activeProParam == ActiveProParam.ISO || proState.manualIso != null)
        styleProButton(binding.btnProShutter, activeProParam == ActiveProParam.SHUTTER || proState.manualShutterNs != null)
        styleProButton(binding.btnProFocus, activeProParam == ActiveProParam.FOCUS || proState.manualFocusDiopters != null)
        styleProButton(binding.btnProWb, proState.whiteBalance != WhiteBalancePreset.AUTO)
        styleProButton(binding.btnProLock, proState.aeAfLocked)

        val showSlider = activeProParam != ActiveProParam.NONE
        binding.proSliderRow.visibility = if (showSlider) View.VISIBLE else View.GONE
        if (showSlider) {
            val profile = cameraController.activeProfile
            suppressProSeekbar = true
            when (activeProParam) {
                ActiveProParam.ISO -> {
                    val cur = proState.manualIso ?: cameraController.lastMeteredIso
                    binding.tvProSliderValue.text = proState.manualIso?.let { "ISO $it" } ?: "Auto"
                    if (profile != null) {
                        val minIso = profile.isoRange.lower
                        val maxIso = profile.isoRange.upper.coerceAtMost(6400).coerceAtLeast(minIso + 1)
                        val p = (((cur - minIso).toFloat() / (maxIso - minIso)) * 100f).toInt().coerceIn(0, 100)
                        binding.seekProValue.progress = p
                    }
                }
                ActiveProParam.SHUTTER -> {
                    binding.tvProSliderValue.text = proState.manualShutterNs?.let {
                        ProControlsState.formatShutter(it)
                    } ?: "Auto"
                    if (profile != null) {
                        val stops = availableShutterStops(profile)
                        val cur = proState.manualShutterNs ?: cameraController.lastMeteredShutterNs
                        val idx = stops.indices.minByOrNull { abs(stops[it] - cur) } ?: 0
                        val p = if (stops.size > 1) (idx * 100 / (stops.size - 1)) else 50
                        binding.seekProValue.progress = p.coerceIn(0, 100)
                    }
                }
                ActiveProParam.FOCUS -> {
                    binding.tvProSliderValue.text = focusText
                    if (profile != null && profile.minFocusDistance > 0f) {
                        val cur = proState.manualFocusDiopters ?: 0f
                        val p = ((cur / profile.minFocusDistance) * 100f).toInt().coerceIn(0, 100)
                        binding.seekProValue.progress = p
                    }
                }
                ActiveProParam.NONE -> Unit
            }
            suppressProSeekbar = false
        }
    }

    private fun styleProButton(tv: TextView, active: Boolean) {
        if (active) {
            tv.setBackgroundResource(R.drawable.bg_orientation_active)
            tv.setTextColor(Color.BLACK)
        } else {
            tv.setBackgroundResource(R.drawable.bg_orientation_inactive)
            tv.setTextColor(Color.WHITE)
        }
    }

    private fun buildCurrentCameraStreamCapabilities(): VideoQualityEvaluator.CameraStreamCapabilities {
        val active = cameraController.activeProfile
        if (active != null) return active.toVideoStreamCapabilities()
        val id = capabilityResolver.getPrimaryCameraId(repo.current.useFrontCamera)
        if (id != null) {
            return capabilityResolver.resolveProfile(id).toVideoStreamCapabilities()
        }
        return VideoQualityEvaluator.CameraStreamCapabilities(
            isFrontFacing = repo.current.useFrontCamera,
            sensorOrientation = if (repo.current.useFrontCamera) 270 else 90,
            supportedStreamSizes = mapOf(
                (VideoResolution.HD_720P to VideoFps.FPS_30) to (1280 to 960),
                (VideoResolution.FHD_1080P to VideoFps.FPS_30) to (1920 to 1440)
            )
        )
    }

    private fun openVideoQualitySheet() {
        val sheet = videoQualitySheet ?: VideoQualityBottomSheet(
            context = this,
            onResolutionSelected = { res ->
                val cfg = repo.current
                val camCaps = buildCurrentCameraStreamCapabilities()
                val encCaps = encoderChecker.inspectCapabilities(cfg.videoCodec)
                val valid = VideoQualityEvaluator.resolveValidSelection(
                    requestedRes = res,
                    requestedFps = cfg.videoFps,
                    outputMode = cfg.outputMode,
                    cameraCaps = camCaps,
                    encoderCaps = encCaps
                )
                repo.setVideoPreset(valid.resolution, valid.fps)
                valid.noticeMessage?.let { showStatusBanner(it) }
                performLightHaptic(binding.btnResolutionPill)
            },
            onFpsSelected = { fps ->
                val cfg = repo.current
                val camCaps = buildCurrentCameraStreamCapabilities()
                val encCaps = encoderChecker.inspectCapabilities(cfg.videoCodec)
                val valid = VideoQualityEvaluator.resolveValidSelection(
                    requestedRes = cfg.videoResolution,
                    requestedFps = fps,
                    outputMode = cfg.outputMode,
                    cameraCaps = camCaps,
                    encoderCaps = encCaps
                )
                repo.setVideoPreset(valid.resolution, valid.fps)
                valid.noticeMessage?.let { showStatusBanner(it) }
                performLightHaptic(binding.btnResolutionPill)
            }
        ).also { videoQualitySheet = it }

        refreshVideoQualitySheet(sheet)
        sheet.setBusy(isReconfiguringCamera)
        if (!sheet.isShowing) {
            sheet.show()
        }
    }

    private fun refreshVideoQualitySheetIfShowing() {
        val sheet = videoQualitySheet ?: return
        if (sheet.isShowing) {
            refreshVideoQualitySheet(sheet)
        }
    }

    private fun refreshVideoQualitySheet(sheet: VideoQualityBottomSheet) {
        val cfg = repo.current
        val camCaps = buildCurrentCameraStreamCapabilities()
        val encCaps = encoderChecker.inspectCapabilities(cfg.videoCodec)
        val state = VideoQualityEvaluator.evaluateSheet(
            selectedRes = cfg.videoResolution,
            selectedFps = cfg.videoFps,
            outputMode = cfg.outputMode,
            codec = cfg.videoCodec,
            quality = cfg.bitrateQuality,
            recordAudio = cfg.recordAudio,
            deviceOrientationDegrees = orientationTracker.currentDegrees,
            cameraCaps = camCaps,
            encoderCaps = encCaps
        )
        sheet.render(state)
    }

    private fun enforceValidVideoQualityForActiveHardware(cfg: XYCamConfig) {
        if (cfg.captureMode != CaptureMode.VIDEO || recordingSession.isActive) return
        val camCaps = buildCurrentCameraStreamCapabilities()
        val encCaps = encoderChecker.inspectCapabilities(cfg.videoCodec)
        val valid = VideoQualityEvaluator.resolveValidSelection(
            requestedRes = cfg.videoResolution,
            requestedFps = cfg.videoFps,
            outputMode = cfg.outputMode,
            cameraCaps = camCaps,
            encoderCaps = encCaps
        )
        if (valid.resolution != cfg.videoResolution || valid.fps != cfg.videoFps) {
            repo.setVideoPreset(valid.resolution, valid.fps)
            valid.noticeMessage?.let { showStatusBanner(it) }
        }
    }

    private fun applyConfigToUi(cfg: XYCamConfig) {
        if (cfg.keepScreenOn || recordingSession.isActive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        binding.cameraOverlayView.outputMode = cfg.outputMode
        binding.cameraOverlayView.compositionGuide = cfg.compositionGuide
        binding.cameraOverlayView.frameGuideStyle = cfg.frameGuideStyle
        binding.cameraOverlayView.previewLayout = cfg.previewLayout
        binding.cameraOverlayView.horizonEnabled = cfg.horizonLevelEnabled
        binding.btnPreviewLayout.visibility = if (cfg.outputMode == OutputMode.DUAL) View.VISIBLE else View.GONE
        glEngine.setPreviewLayoutMode(
            layout = cfg.previewLayout,
            isBothMode = cfg.outputMode == OutputMode.DUAL,
            gapPx = (8f * resources.displayMetrics.density).toInt()
        )
        if (cfg.horizonLevelEnabled && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            horizonSensor.start()
        } else {
            horizonSensor.stop()
        }

        glEngine.updateMirrorFrontOutput(cfg.mirrorFrontCamera)

        // Orientation buttons: Both, Landscape, Portrait
        styleOrientationButton(
            container = binding.btnModeDual,
            icon = binding.ivModeDual,
            label = binding.tvModeDual,
            selected = cfg.outputMode == OutputMode.DUAL
        )
        styleOrientationButton(
            container = binding.btnModeX,
            icon = binding.ivModeX,
            label = binding.tvModeX,
            selected = cfg.outputMode == OutputMode.LANDSCAPE
        )
        styleOrientationButton(
            container = binding.btnModeY,
            icon = binding.ivModeY,
            label = binding.tvModeY,
            selected = cfg.outputMode == OutputMode.PORTRAIT
        )

        // Stacked gallery thumbnail indicator when Both mode is active
        binding.viewGalleryStackBack.visibility =
            if (cfg.outputMode == OutputMode.DUAL && !recordingSession.isActive) View.VISIBLE else View.GONE

        // Flash / Torch icon only (no "Off" text)
        val effectiveFlash = if (cfg.captureMode == CaptureMode.VIDEO &&
            cfg.flashMode != FlashMode.OFF && cfg.flashMode != FlashMode.TORCH
        ) {
            FlashMode.OFF
        } else {
            cfg.flashMode
        }
        val flashIconRes = when (effectiveFlash) {
            FlashMode.OFF -> R.drawable.ic_flash_off
            FlashMode.AUTO -> R.drawable.ic_flash_auto
            FlashMode.ON, FlashMode.TORCH -> R.drawable.ic_flash_on
        }
        binding.btnFlash.setImageResource(flashIconRes)

        // Timer icon only (no "Off" text)
        val timerIconRes = when (cfg.timerDuration) {
            TimerDuration.OFF -> R.drawable.ic_timer_off
            TimerDuration.THREE_SEC -> R.drawable.ic_timer_3
            TimerDuration.TEN_SEC -> R.drawable.ic_timer_10
        }
        binding.btnTimer.setImageResource(timerIconRes)

        // Mode switcher (Sentence case) & Shutter drawable
        val isVideo = cfg.captureMode == CaptureMode.VIDEO
        binding.btnCapturePhoto.setTextColor(
            ContextCompat.getColor(this, if (!isVideo) R.color.accent_amber else R.color.text_secondary)
        )
        binding.btnCaptureVideo.setTextColor(
            ContextCompat.getColor(this, if (isVideo) R.color.accent_amber else R.color.text_secondary)
        )

        if (!recordingSession.isActive) {
            binding.btnShutter.setBackgroundResource(
                if (isVideo) R.drawable.bg_shutter_video_idle else R.drawable.bg_shutter_photo
            )
        }

        // Center resolution chip in Video mode only (hidden in Photo mode, disabled while recording)
        binding.btnResolutionPill.visibility = if (isVideo) View.VISIBLE else View.GONE
        binding.btnResolutionPill.isEnabled = !recordingSession.isActive
        if (isVideo) {
            val camCaps = buildCurrentCameraStreamCapabilities()
            val encCaps = encoderChecker.inspectCapabilities(cfg.videoCodec)
            val valid = VideoQualityEvaluator.resolveValidSelection(
                requestedRes = cfg.videoResolution,
                requestedFps = cfg.videoFps,
                outputMode = cfg.outputMode,
                cameraCaps = camCaps,
                encoderCaps = encCaps
            )
            binding.tvResolutionPill.text = "${valid.resolution.shortLabel} ${valid.fps.value} fps"
            if (valid.resolution != cfg.videoResolution || valid.fps != cfg.videoFps) {
                repo.setVideoPreset(valid.resolution, valid.fps)
                valid.noticeMessage?.let { showStatusBanner(it) }
            }
        }
        refreshVideoQualitySheetIfShowing()

        // Resolution changes are handled zero-copy by GPU/MediaCodec without restarting Camera2
        val cameraKey = "${cfg.useFrontCamera}|${cfg.captureMode}|${cfg.videoFps}|${cfg.videoStabilization}"
        if (surfaceReady && hasCameraPermission() && !recordingSession.isActive && cameraKey != lastAppliedCameraKey) {
            lastAppliedCameraKey = cameraKey
            refreshLensesAndOpenCamera(forceReopen = false)
        }
    }

    private fun styleOrientationButton(
        container: View,
        icon: ImageView,
        label: TextView,
        selected: Boolean
    ) {
        if (selected) {
            container.setBackgroundResource(R.drawable.bg_orientation_active)
            label.setTextColor(Color.BLACK)
            icon.setColorFilter(Color.BLACK)
        } else {
            container.setBackgroundResource(R.drawable.bg_orientation_inactive)
            label.setTextColor(Color.WHITE)
            icon.setColorFilter(Color.WHITE)
        }
    }

    private fun onShutterTriggered() {
        if (!hasCameraPermission()) {
            updatePermissionOverlay(true)
            return
        }
        if (isReconfiguringCamera) return

        if (countdownJob?.isActive == true) {
            cancelCountdown()
            return
        }

        val cfg = repo.current
        if (cfg.captureMode == CaptureMode.VIDEO && recordingSession.isActive) {
            stopVideoRecording()
            return
        }

        val minFreeBytes = if (cfg.captureMode == CaptureMode.VIDEO) 50L * 1024 * 1024 else 10L * 1024 * 1024
        if (!hasSufficientStorage(minFreeBytes)) {
            showStatusBanner("Storage is full. Free up space to continue.")
            return
        }

        val timerSecs = cfg.timerDuration.seconds
        if (timerSecs > 0) {
            startCountdown(timerSecs) {
                if (cfg.captureMode == CaptureMode.PHOTO) {
                    triggerPhotoCapture()
                } else {
                    startVideoRecording()
                }
            }
        } else {
            if (cfg.captureMode == CaptureMode.PHOTO) {
                triggerPhotoCapture()
            } else {
                startVideoRecording()
            }
        }
    }

    private fun hasSufficientStorage(minBytes: Long): Boolean = runCatching {
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        stat.availableBytes >= minBytes
    }.getOrDefault(true)

    private fun startCountdown(seconds: Int, onComplete: () -> Unit) {
        countdownJob?.cancel()
        countdownJob = lifecycleScope.launch {
            binding.tvCountdownOverlay.visibility = View.VISIBLE
            for (remaining in seconds downTo 1) {
                binding.tvCountdownOverlay.text = remaining.toString()
                performLightHaptic(binding.btnShutter)
                delay(1_000L)
            }
            binding.tvCountdownOverlay.visibility = View.GONE
            onComplete()
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        binding.tvCountdownOverlay.visibility = View.GONE
    }

    private fun triggerPhotoCapture() {
        if (isCapturingPhoto || !hasCameraPermission()) return
        isCapturingPhoto = true
        performLightHaptic(binding.btnShutter)

        if (repo.current.shutterSound) {
            runCatching { mediaActionSound?.play(MediaActionSound.SHUTTER_CLICK) }
        }

        binding.viewShutterFlash.alpha = 0.75f
        binding.viewShutterFlash.animate().alpha(0f).setDuration(120L).start()

        cameraController.captureStillPhoto(
            deviceOrientationDegrees = orientationTracker.currentDegrees,
            jpegQuality = repo.current.jpegQuality
        )
    }

    private fun startVideoRecording() {
        if (!hasCameraPermission() || recordingSession.isActive) return
        val cfg = repo.current
        val lockedOrientation = orientationTracker.currentDegrees
        val hasAudio = hasAudioPermission()

        performLightHaptic(binding.btnShutter)
        if (cfg.shutterSound) {
            runCatching { mediaActionSound?.play(MediaActionSound.START_VIDEO_RECORDING) }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val startResult = recordingSession.start(
                    config = cfg,
                    deviceOrientationDegrees = lockedOrientation,
                    hasAudioPermission = hasAudio,
                    onDurationTickMs = { elapsedMs ->
                        runOnUiThread {
                            binding.tvRecTimer.text = formatDurationMs(elapsedMs)
                        }
                    }
                )
                withContext(Dispatchers.Main) {
                    enterRecordingUiState()
                    if (cfg.recordAudio && !startResult.audioActive) {
                        showStatusBanner("Recording without audio")
                    }
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    val msg = if (isStorageFullError(t)) {
                        "Storage is full. Free up space to continue."
                    } else {
                        "Unable to start recording"
                    }
                    showStatusBanner(msg)
                    exitRecordingUiState()
                }
            }
        }
    }

    private fun stopVideoRecording() {
        if (!recordingSession.isActive) return
        performLightHaptic(binding.btnShutter)
        if (repo.current.shutterSound) {
            runCatching { mediaActionSound?.play(MediaActionSound.STOP_VIDEO_RECORDING) }
        }

        binding.btnShutter.isEnabled = false
        lifecycleScope.launch(Dispatchers.IO) {
            val result = recordingSession.stop()
            withContext(Dispatchers.Main) {
                binding.btnShutter.isEnabled = true
                exitRecordingUiState()
                when {
                    result.discardedTooShort -> {
                        showStatusBanner("Recording too short")
                    }
                    result.savedUris.isNotEmpty() -> {
                        val msg = if (result.savedUris.size == 2) {
                            "Saved 2 videos"
                        } else {
                            "Saved video"
                        }
                        showStatusBanner(msg)
                        refreshLatestGalleryThumbnail()
                    }
                }
            }
        }
    }

    private fun enterRecordingUiState() {
        videoQualitySheet?.dismiss()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding.topControlsIdle.visibility = View.GONE
        binding.topControlsRecording.visibility = View.VISIBLE
        binding.tvRecTimer.text = "00:00"
        binding.btnShutter.setBackgroundResource(R.drawable.bg_shutter_video_recording)

        binding.btnGallery.visibility = View.GONE
        binding.viewGalleryStackBack.visibility = View.GONE
        binding.btnPauseResume.visibility = View.VISIBLE
        updatePauseResumeUi(paused = false)

        binding.btnFlipCamera.visibility = View.INVISIBLE
        binding.btnFlipCamera.isEnabled = false

        // Lock orientation and capture mode controls while recording
        setOrientationAndModeLocked(locked = true)
        startRecordingDotPulse()
    }

    private fun exitRecordingUiState() {
        stopRecordingDotPulse()
        binding.topControlsRecording.visibility = View.GONE
        binding.topControlsIdle.visibility = View.VISIBLE
        binding.btnShutter.setBackgroundResource(
            if (repo.current.captureMode == CaptureMode.VIDEO) {
                R.drawable.bg_shutter_video_idle
            } else {
                R.drawable.bg_shutter_photo
            }
        )
        binding.btnPauseResume.visibility = View.GONE
        binding.btnGallery.visibility = View.VISIBLE
        binding.viewGalleryStackBack.visibility =
            if (repo.current.outputMode == OutputMode.DUAL) View.VISIBLE else View.GONE
        binding.btnFlipCamera.visibility = View.VISIBLE
        binding.btnFlipCamera.isEnabled = true

        setOrientationAndModeLocked(locked = false)

        if (!repo.current.keepScreenOn) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun setOrientationAndModeLocked(locked: Boolean) {
        val alpha = if (locked) 0.35f else 1f
        binding.outputModeGroup.alpha = alpha
        binding.modeSwitcherContainer.alpha = alpha
        binding.btnModeDual.isEnabled = !locked
        binding.btnModeX.isEnabled = !locked
        binding.btnModeY.isEnabled = !locked
        binding.btnCapturePhoto.isEnabled = !locked
        binding.btnCaptureVideo.isEnabled = !locked
    }

    private fun updatePauseResumeUi(paused: Boolean) {
        binding.btnPauseResume.setImageResource(if (paused) R.drawable.ic_resume else R.drawable.ic_pause)
        if (paused) {
            recDotAnimator?.pause()
            binding.viewRecDot.alpha = 0.35f
        } else {
            recDotAnimator?.resume()
        }
    }

    private fun startRecordingDotPulse() {
        recDotAnimator?.cancel()
        recDotAnimator = ObjectAnimator.ofFloat(binding.viewRecDot, View.ALPHA, 1f, 0.25f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopRecordingDotPulse() {
        recDotAnimator?.cancel()
        recDotAnimator = null
        binding.viewRecDot.alpha = 1f
    }

    private fun refreshLensesAndOpenCamera(forceReopen: Boolean) {
        if (!surfaceReady || !hasCameraPermission()) return
        val cfg = repo.current
        val lenses = capabilityResolver.discoverLensOptions(cfg.useFrontCamera)
        currentLenses = lenses
        val defaultIdx = lenses.indexOfFirst { it.label == "1x" }.coerceAtLeast(0)
        if (forceReopen || activeLensIndex !in lenses.indices) {
            activeLensIndex = defaultIdx
        }
        val selectedLens = lenses.getOrNull(activeLensIndex) ?: return
        activeCameraId = selectedLens.cameraId
        activeZoom = selectedLens.zoomRatio
        renderLensPills(lenses, activeLensIndex)
        openCameraWithLens(selectedLens)
    }

    private fun openCameraWithLens(lens: LensOption) {
        val cfg = repo.current
        val isVideo = cfg.captureMode == CaptureMode.VIDEO
        val effectiveFlash = if (isVideo && cfg.flashMode != FlashMode.TORCH) FlashMode.OFF else cfg.flashMode
        currentEvNormalized = 0f
        isReconfiguringCamera = true
        videoQualitySheet?.setBusy(true)

        cameraController.openCamera(
            cameraId = lens.cameraId,
            targetResolution = cfg.videoResolution,
            targetFps = cfg.videoFps.value,
            isVideoMode = isVideo,
            stabilizationEnabled = cfg.videoStabilization,
            flashMode = effectiveFlash,
            initialZoomRatio = lens.zoomRatio
        ) { profile, streamSize ->
            val aspect = if (profile.sensorOrientation == 90 || profile.sensorOrientation == 270) {
                streamSize.height.toFloat() / streamSize.width.toFloat()
            } else {
                streamSize.width.toFloat() / streamSize.height.toFloat()
            }
            if (abs(aspect - currentSensorAspect) > 0.02f) {
                currentSensorAspect = aspect
                runOnUiThread { applyViewfinderSize() }
            }
            glEngine.prepareCameraInputSurface(
                DualCameraGlEngine.StreamConfig(
                    bufferWidth = streamSize.width,
                    bufferHeight = streamSize.height,
                    sensorOrientation = profile.sensorOrientation,
                    isFrontFacing = profile.isFrontFacing,
                    mirrorFrontOutput = cfg.mirrorFrontCamera
                )
            )
        }
    }

    private fun renderLensPills(lenses: List<LensOption>, selectedIndex: Int) {
        val container = binding.lensSwitcherContainer
        container.removeAllViews()
        if (lenses.size <= 1) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE

        val density = resources.displayMetrics.density
        lenses.forEachIndexed { idx, lens ->
            val pill = TextView(this).apply {
                text = lens.label
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                minWidth = (40 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (28 * density).toInt()
                ).apply {
                    marginStart = (2 * density).toInt()
                    marginEnd = (2 * density).toInt()
                }
                setPadding((10 * density).toInt(), 0, (10 * density).toInt(), 0)
                setOnClickListener {
                    if (idx == activeLensIndex) return@setOnClickListener
                    activeLensIndex = idx
                    activeZoom = lens.zoomRatio
                    performLightHaptic(this)
                    if (lens.cameraId != activeCameraId && !recordingSession.isActive) {
                        activeCameraId = lens.cameraId
                        openCameraWithLens(lens)
                    } else {
                        cameraController.setZoomRatio(lens.zoomRatio)
                    }
                    highlightLensPill(idx)
                }
            }
            container.addView(pill)
        }
        highlightLensPill(selectedIndex)
    }

    private fun highlightLensPill(selectedIndex: Int) {
        val container = binding.lensSwitcherContainer
        for (i in 0 until container.childCount) {
            val tv = container.getChildAt(i) as? TextView ?: continue
            if (i == selectedIndex) {
                tv.setBackgroundResource(R.drawable.bg_pill_amber)
                tv.setTextColor(Color.BLACK)
            } else {
                tv.background = null
                tv.setTextColor(Color.WHITE)
            }
        }
    }

    private fun updateLensPillHighlightForZoom(zoom: Float) {
        if (currentLenses.isEmpty()) return
        val closestIdx = currentLenses.indices.minByOrNull { abs(currentLenses[it].zoomRatio - zoom) } ?: 0
        if (closestIdx != activeLensIndex) {
            activeLensIndex = closestIdx
            highlightLensPill(closestIdx)
        }
    }

    private fun rotateControlIconsForOrientation(deviceDeg: Int) {
        val targetRotation = when (deviceDeg) {
            90 -> -90f
            180 -> 180f
            270 -> 90f
            else -> 0f
        }
        val views = mutableListOf<View>(
            binding.btnFlash,
            binding.btnTimer,
            binding.btnSettings,
            binding.btnGallery,
            binding.btnPauseResume,
            binding.btnFlipCamera,
            binding.ivModeDual,
            binding.ivModeX,
            binding.ivModeY
        )
        for (i in 0 until binding.lensSwitcherContainer.childCount) {
            views += binding.lensSwitcherContainer.getChildAt(i)
        }
        for (v in views) {
            v.animate().rotation(targetRotation).setDuration(150L).start()
        }
    }

    private fun showStatusBanner(message: String) {
        statusBannerJob?.cancel()
        binding.tvStatusBanner.text = message
        binding.tvStatusBanner.visibility = View.VISIBLE
        statusBannerJob = lifecycleScope.launch {
            delay(2_400L)
            binding.tvStatusBanner.visibility = View.GONE
        }
    }

    private fun updatePermissionOverlay(denied: Boolean) {
        binding.permissionDeniedOverlay.visibility = if (denied) View.VISIBLE else View.GONE
    }

    private fun refreshLatestGalleryThumbnail() {
        lifecycleScope.launch(Dispatchers.IO) {
            val latest = storageHelper.queryLatestCapture()
            latestCapture = latest
            val bmp = latest?.let { loadThumbnailBitmap(it.uri, it.isVideo) }
            withContext(Dispatchers.Main) {
                if (bmp != null) {
                    binding.btnGallery.setImageBitmap(bmp)
                } else {
                    binding.btnGallery.setImageResource(R.drawable.ic_gallery_placeholder)
                }
            }
        }
    }

    private fun loadThumbnailBitmap(uri: Uri, isVideo: Boolean): Bitmap? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentResolver.loadThumbnail(uri, Size(160, 160), CancellationSignal())
        } else if (!isVideo) {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } else {
            null
        }
    }.getOrNull()

    private fun openLatestInGallery() {
        val latest = latestCapture
        val intent = if (latest != null) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(latest.uri, latest.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_VIEW).apply {
                type = "image/*"
            }
        }
        runCatching { startActivity(intent) }
            .onFailure { Toast.makeText(this, "No gallery app available", Toast.LENGTH_SHORT).show() }
    }

    private fun isStorageFullError(t: Throwable): Boolean {
        val msg = (t.message ?: "") + " " + (t.cause?.message ?: "")
        return t is IOException || msg.contains("ENOSPC", ignoreCase = true) ||
            msg.contains("No space", ignoreCase = true)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            return when (repo.current.volumeAction) {
                VolumeAction.SHUTTER -> {
                    if (event?.repeatCount == 0) {
                        onShutterTriggered()
                    }
                    true
                }
                VolumeAction.ZOOM -> {
                    val profile = cameraController.activeProfile ?: return true
                    val factor = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) 1.12f else 0.89f
                    activeZoom = (activeZoom * factor).coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
                    cameraController.setZoomRatio(activeZoom)
                    updateLensPillHighlightForZoom(activeZoom)
                    true
                }
                VolumeAction.SYSTEM -> super.onKeyDown(keyCode, event)
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCameraOpened(profile: CameraHardwareProfile, streamSize: Size, stabilizationActive: Boolean) {
        runOnUiThread {
            isReconfiguringCamera = false
            videoQualitySheet?.setBusy(false)
            updatePermissionOverlay(false)
            enforceValidVideoQualityForActiveHardware(repo.current)
            refreshVideoQualitySheetIfShowing()
        }
    }

    override fun onCameraError(message: String) {
        runOnUiThread {
            isReconfiguringCamera = false
            videoQualitySheet?.setBusy(false)
            isCapturingPhoto = false
            showStatusBanner(message)
        }
    }

    override fun onPhotoCaptured(jpegBytes: ByteArray, deviceOrientationDegrees: Int, isFrontFacing: Boolean) {
        val cfg = repo.current
        lifecycleScope.launch {
            try {
                val result = photoProcessor.processAndSave(
                    jpegBytes = jpegBytes,
                    outputMode = cfg.outputMode,
                    folderMode = cfg.dualFolderMode,
                    jpegQuality = cfg.jpegQuality,
                    isFrontFacing = isFrontFacing,
                    mirrorFrontCamera = cfg.mirrorFrontCamera,
                    landscapeOffsetYNormalized = landscapeOffsetY
                )
                result.thumbnailBitmap?.let { binding.btnGallery.setImageBitmap(it) }
                result.savedUris.lastOrNull()?.let { uri ->
                    latestCapture = LatestCaptureItem(uri, "image/jpeg", isVideo = false)
                }
                val msg = if (result.savedUris.size == 2) "Saved 2 photos" else "Saved photo"
                showStatusBanner(msg)
            } catch (t: Throwable) {
                val msg = if (isStorageFullError(t)) {
                    "Storage is full. Free up space to continue."
                } else {
                    "Unable to save photo"
                }
                showStatusBanner(msg)
            } finally {
                isCapturingPhoto = false
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = true
        glEngine.setPreviewSurface(holder.surface, width, height)
        if (hasCameraPermission() && activeCameraId == null) {
            refreshLensesAndOpenCamera(forceReopen = true)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        glEngine.setPreviewSurface(null, 0, 0)
    }

    override fun onResume() {
        super.onResume()
        orientationTracker.enable()
        if (repo.current.horizonLevelEnabled) {
            horizonSensor.start()
        }
        val granted = hasCameraPermission()
        updatePermissionOverlay(!granted)
        if (granted) {
            refreshLatestGalleryThumbnail()
            if (surfaceReady && !recordingSession.isActive) {
                refreshLensesAndOpenCamera(forceReopen = true)
            }
        }
    }

    override fun onPause() {
        cancelCountdown()
        videoQualitySheet?.dismiss()
        isReconfiguringCamera = false
        orientationTracker.disable()
        horizonSensor.stop()
        if (recordingSession.isActive) {
            recordingSession.stop()
            exitRecordingUiState()
        }
        cameraController.closeCamera()
        activeCameraId = null
        lastAppliedCameraKey = null
        super.onPause()
    }

    override fun onDestroy() {
        stopRecordingDotPulse()
        cameraController.release()
        glEngine.release()
        runCatching { mediaActionSound?.release() }
        super.onDestroy()
    }

    private fun requestPermissionsIfNeeded() {
        val needed = mutableListOf<String>()
        if (!hasCameraPermission()) needed += Manifest.permission.CAMERA
        if (!hasAudioPermission()) needed += Manifest.permission.RECORD_AUDIO
        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            updatePermissionOverlay(false)
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun performLightHaptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSecs = (ms / 1_000L).coerceAtLeast(0L)
        val mins = totalSecs / 60L
        val secs = totalSecs % 60L
        return String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}
