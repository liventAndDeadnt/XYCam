package com.xycam.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.xycam.app.gl.CropMatrixCalculator
import com.xycam.app.settings.FlashMode
import com.xycam.app.settings.VideoResolution
import java.util.concurrent.Executor
import kotlin.math.roundToInt

/**
 * Thread-safe Camera2 controller attaching strictly 2 surfaces:
 * 1) PRIV SurfaceTexture (zero-copy 4:3 Open-Gate stream to OpenGL ES 3.0)
 * 2) JPEG ImageReader (full-resolution 4:3 still capture)
 *
 * This 2-surface combination is guaranteed across all Android Camera2 hardware levels.
 */
class Camera2Controller(
    context: Context,
    private val capabilityResolver: CameraCapabilityResolver
) {
    interface Listener {
        fun onCameraOpened(profile: CameraHardwareProfile, streamSize: Size, stabilizationActive: Boolean)
        fun onCameraError(message: String)
        fun onPhotoCaptured(jpegBytes: ByteArray, deviceOrientationDegrees: Int, isFrontFacing: Boolean)
    }

    private val cameraManager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val cameraThread = HandlerThread("XYCam-Camera2").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val cameraExecutor = Executor { command -> cameraHandler.post(command) }

    private var listener: Listener? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null

    @Volatile
    var activeProfile: CameraHardwareProfile? = null
        private set

    @Volatile
    var activeStreamSize: Size = Size(1440, 1080)
        private set

    @Volatile
    var currentZoomRatio: Float = 1.0f
        private set

    @Volatile
    var currentEvIndex: Int = 0
        private set

    private var currentFlashMode: FlashMode = FlashMode.OFF
    private var currentIsVideoMode: Boolean = false
    private var currentTargetFps: Int = 30
    private var currentStabilizationWanted: Boolean = true
    private var isClosingOrClosed: Boolean = false
    private var pendingPhotoDeviceOrientation: Int = 0
    private var pendingPhotoFrontFacing: Boolean = false
    private var proState: ProControlsState = ProControlsState()

    @Volatile
    var lastMeteredIso: Int = 200
        private set

    @Volatile
    var lastMeteredShutterNs: Long = 16_666_667L
        private set

    private val repeatingMetadataCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastMeteredIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0L) lastMeteredShutterNs = it }
        }
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    @SuppressLint("MissingPermission")
    fun openCamera(
        cameraId: String,
        targetResolution: VideoResolution,
        targetFps: Int,
        isVideoMode: Boolean,
        stabilizationEnabled: Boolean,
        flashMode: FlashMode,
        initialZoomRatio: Float,
        surfaceProvider: (CameraHardwareProfile, Size) -> Surface
    ) {
        cameraHandler.post {
            try {
                val profile = capabilityResolver.resolveProfile(cameraId)
                val streamSize = profile.chooseOpenGateStreamSize(targetResolution, targetFps, isVideoMode)
                val existingDevice = cameraDevice
                val existingSession = captureSession
                val existingBuilder = previewBuilder

                // Fast path: same camera device and same stream size -> update repeating request in place (zero blink)
                if (!isClosingOrClosed &&
                    existingDevice != null &&
                    existingDevice.id == cameraId &&
                    existingSession != null &&
                    existingBuilder != null &&
                    activeStreamSize == streamSize
                ) {
                    activeProfile = profile
                    currentIsVideoMode = isVideoMode
                    currentTargetFps = targetFps
                    currentStabilizationWanted = stabilizationEnabled
                    currentFlashMode = flashMode
                    currentZoomRatio = initialZoomRatio.coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
                    val stabActive = applyCommonParameters(existingBuilder, profile)
                    existingSession.setRepeatingRequest(existingBuilder.build(), repeatingMetadataCallback, cameraHandler)
                    listener?.onCameraOpened(profile, streamSize, stabActive)
                    return@post
                }

                closeCameraInternal()
                isClosingOrClosed = false

                activeProfile = profile
                currentIsVideoMode = isVideoMode
                currentTargetFps = targetFps
                currentStabilizationWanted = stabilizationEnabled
                currentFlashMode = flashMode
                currentZoomRatio = initialZoomRatio.coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
                currentEvIndex = 0
                activeStreamSize = streamSize
                val jpegSize = profile.chooseFullRes4x3JpegSize()

                previewSurface = surfaceProvider(profile, streamSize)

                val reader = ImageReader.newInstance(
                    jpegSize.width,
                    jpegSize.height,
                    ImageFormat.JPEG,
                    2
                )
                reader.setOnImageAvailableListener({ r ->
                    val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        listener?.onPhotoCaptured(
                            bytes,
                            pendingPhotoDeviceOrientation,
                            pendingPhotoFrontFacing
                        )
                    } finally {
                        image.close()
                    }
                }, cameraHandler)
                imageReader = reader

                cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (isClosingOrClosed) {
                            device.close()
                            return
                        }
                        cameraDevice = device
                        createCaptureSessionInternal(device, profile, streamSize)
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        if (cameraDevice === device) cameraDevice = null
                        listener?.onCameraError("Camera device error ($error)")
                    }
                }, cameraHandler)
            } catch (se: SecurityException) {
                listener?.onCameraError("Camera permission required")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to open camera $cameraId", t)
                listener?.onCameraError("Unable to open camera: ${t.message}")
            }
        }
    }

    private fun createCaptureSessionInternal(
        device: CameraDevice,
        profile: CameraHardwareProfile,
        streamSize: Size
    ) {
        val surf = previewSurface
        val reader = imageReader
        if (surf == null || !surf.isValid || reader == null) {
            listener?.onCameraError("Invalid preview surface")
            return
        }

        try {
            val outputs = listOf(OutputConfiguration(surf), OutputConfiguration(reader.surface))
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                cameraExecutor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isClosingOrClosed || cameraDevice !== device) {
                            session.close()
                            return
                        }
                        captureSession = session
                        val template = if (currentIsVideoMode) {
                            CameraDevice.TEMPLATE_RECORD
                        } else {
                            CameraDevice.TEMPLATE_PREVIEW
                        }
                        val builder = device.createCaptureRequest(template).apply {
                            addTarget(surf)
                        }
                        previewBuilder = builder
                        val stabActive = applyCommonParameters(builder, profile)
                        session.setRepeatingRequest(builder.build(), repeatingMetadataCallback, cameraHandler)
                        listener?.onCameraOpened(profile, streamSize, stabActive)
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        listener?.onCameraError("Camera session configuration failed")
                    }
                }
            )
            device.createCaptureSession(sessionConfig)
        } catch (t: Throwable) {
            Log.e(TAG, "createCaptureSession failed", t)
            listener?.onCameraError("Session creation error: ${t.message}")
        }
    }

    private fun applyCommonParameters(
        builder: CaptureRequest.Builder,
        profile: CameraHardwareProfile
    ): Boolean {
        val afMode = if (currentIsVideoMode) {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        } else {
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        }
        builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)

        // FPS range
        val fpsRange = profile.chooseBestFpsRange(currentTargetFps, currentIsVideoMode)
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)

        // Flash / Torch
        applyFlashToBuilder(builder, profile, isStillCapture = false)

        // Zoom
        applyZoomToBuilder(builder, profile, currentZoomRatio)

        // EV compensation
        val clampedEv = currentEvIndex.coerceIn(profile.evRange.lower, profile.evRange.upper)
        builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)

        // Pro Mode overrides (ISO, Shutter Speed, White Balance, Manual Focus, AE/AF Lock)
        applyProControlsToBuilder(builder, profile)

        // EIS vs 60fps safety: many OEMs throttle to 30fps or flicker if EIS is forced at 60fps.
        // Enable OIS when available, and enable EIS only at <= 30fps (or when hardware is LEVEL_3/FULL).
        val allowEisAtFps = currentTargetFps <= 30 || profile.hardwareLevelName == "LEVEL_3"
        var stabilizationActive = false
        if (currentStabilizationWanted && currentIsVideoMode) {
            if (profile.supportsEis && allowEisAtFps) {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
                stabilizationActive = true
            } else {
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            }
            if (profile.supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
                stabilizationActive = true
            }
        } else {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            if (profile.supportsOis) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }
        }
        return stabilizationActive
    }

    private fun applyFlashToBuilder(
        builder: CaptureRequest.Builder,
        profile: CameraHardwareProfile,
        isStillCapture: Boolean
    ) {
        if (!profile.hasFlash) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            return
        }
        when (currentFlashMode) {
            FlashMode.OFF -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            FlashMode.TORCH -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
            }
            FlashMode.AUTO -> {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH)
                builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            FlashMode.ON -> {
                if (isStillCapture) {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_SINGLE)
                } else {
                    builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                    builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                }
            }
        }
    }

    private fun applyZoomToBuilder(
        builder: CaptureRequest.Builder,
        profile: CameraHardwareProfile,
        ratio: Float
    ) {
        val clamped = ratio.coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
        } else {
            val active = profile.activeArraySize
            val cropW = (active.width() / clamped.coerceAtLeast(1f)).roundToInt()
            val cropH = (active.height() / clamped.coerceAtLeast(1f)).roundToInt()
            val left = (active.width() - cropW) / 2
            val top = (active.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(left, top, left + cropW, top + cropH)
            )
        }
    }

    private fun applyProControlsToBuilder(
        builder: CaptureRequest.Builder,
        profile: CameraHardwareProfile
    ) {
        if (!proState.enabled) {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, false)
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, false)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            return
        }

        // Manual ISO / Shutter Speed (requires CONTROL_AE_MODE_OFF)
        if (proState.isManualExposure) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val targetIso = (proState.manualIso ?: lastMeteredIso)
                .coerceIn(profile.isoRange.lower, profile.isoRange.upper)
            val maxVideoShutterNs = if (currentIsVideoMode && currentTargetFps > 0) {
                (1_000_000_000L / currentTargetFps).coerceAtLeast(profile.exposureTimeRangeNs.lower)
            } else {
                profile.exposureTimeRangeNs.upper
            }
            val safeUpper = minOf(profile.exposureTimeRangeNs.upper, maxVideoShutterNs)
                .coerceAtLeast(profile.exposureTimeRangeNs.lower)
            val targetShutter = (proState.manualShutterNs ?: lastMeteredShutterNs)
                .coerceIn(profile.exposureTimeRangeNs.lower, safeUpper)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetShutter)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_LOCK, proState.aeAfLocked)
        }

        // White Balance
        val desiredAwb = proState.whiteBalance.awbMode
        if (profile.availableAwbModes.contains(desiredAwb)) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, desiredAwb)
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        }
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, proState.aeAfLocked)

        // Manual Focus
        val focusDiopters = proState.manualFocusDiopters
        if (focusDiopters != null && profile.minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(
                CaptureRequest.LENS_FOCUS_DISTANCE,
                focusDiopters.coerceIn(0f, profile.minFocusDistance)
            )
        }
    }

    fun updateProControls(state: ProControlsState) {
        cameraHandler.post {
            proState = state
            val profile = activeProfile ?: return@post
            val builder = previewBuilder ?: return@post
            val session = captureSession ?: return@post
            applyCommonParameters(builder, profile)
            runCatching {
                session.setRepeatingRequest(builder.build(), repeatingMetadataCallback, cameraHandler)
            }
        }
    }

    fun setZoomRatio(ratio: Float) {
        cameraHandler.post {
            val profile = activeProfile ?: return@post
            val builder = previewBuilder ?: return@post
            val session = captureSession ?: return@post
            val clamped = ratio.coerceIn(profile.minZoomRatio, profile.maxZoomRatio)
            currentZoomRatio = clamped
            applyZoomToBuilder(builder, profile, clamped)
            runCatching { session.setRepeatingRequest(builder.build(), null, cameraHandler) }
        }
    }

    fun setFlashMode(mode: FlashMode) {
        cameraHandler.post {
            currentFlashMode = mode
            val profile = activeProfile ?: return@post
            val builder = previewBuilder ?: return@post
            val session = captureSession ?: return@post
            applyFlashToBuilder(builder, profile, isStillCapture = false)
            runCatching { session.setRepeatingRequest(builder.build(), null, cameraHandler) }
        }
    }

    fun setExposureCompensationNormalized(normalized: Float) {
        cameraHandler.post {
            val profile = activeProfile ?: return@post
            val builder = previewBuilder ?: return@post
            val session = captureSession ?: return@post
            val lower = profile.evRange.lower
            val upper = profile.evRange.upper
            if (lower == upper) return@post
            val index = (lower + ((normalized.coerceIn(-1f, 1f) + 1f) * 0.5f) * (upper - lower)).roundToInt()
            currentEvIndex = index.coerceIn(lower, upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentEvIndex)
            runCatching { session.setRepeatingRequest(builder.build(), null, cameraHandler) }
        }
    }

    /**
     * Triggers tap-to-focus and tap-to-meter at normalized portrait viewfinder coordinates [0..1].
     */
    fun triggerTapToFocus(normX: Float, normY: Float) {
        cameraHandler.post {
            val profile = activeProfile ?: return@post
            val builder = previewBuilder ?: return@post
            val session = captureSession ?: return@post

            val active = profile.activeArraySize
            val x = if (profile.isFrontFacing) 1f - normX else normX
            val y = normY

            // Map portrait viewfinder coordinates to sensor active array coordinates
            val sensorNormX: Float
            val sensorNormY: Float
            when (profile.sensorOrientation) {
                90 -> {
                    sensorNormX = y
                    sensorNormY = 1f - x
                }
                270 -> {
                    sensorNormX = 1f - y
                    sensorNormY = x
                }
                180 -> {
                    sensorNormX = 1f - x
                    sensorNormY = 1f - y
                }
                else -> {
                    sensorNormX = x
                    sensorNormY = y
                }
            }

            val cx = (sensorNormX.coerceIn(0f, 1f) * active.width()).roundToInt()
            val cy = (sensorNormY.coerceIn(0f, 1f) * active.height()).roundToInt()
            val halfW = (active.width() * 0.08f).roundToInt().coerceAtLeast(60)
            val halfH = (active.height() * 0.08f).roundToInt().coerceAtLeast(60)

            val focusRect = Rect(
                (cx - halfW).coerceIn(0, active.width() - 1),
                (cy - halfH).coerceIn(0, active.height() - 1),
                (cx + halfW).coerceIn(1, active.width()),
                (cy + halfH).coerceIn(1, active.height())
            )
            val metering = arrayOf(MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

            runCatching {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, metering)
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                session.capture(builder.build(), null, cameraHandler)

                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), null, cameraHandler)

                // Return smoothly to continuous AF after 3 seconds
                cameraHandler.removeCallbacks(resetContinuousAfRunnable)
                cameraHandler.postDelayed(resetContinuousAfRunnable, 3_000L)
            }
        }
    }

    private val resetContinuousAfRunnable = Runnable {
        val builder = previewBuilder ?: return@Runnable
        val session = captureSession ?: return@Runnable
        runCatching {
            val afMode = if (currentIsVideoMode) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, cameraHandler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, cameraHandler)
        }
    }

    fun captureStillPhoto(deviceOrientationDegrees: Int, jpegQuality: Int) {
        cameraHandler.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val reader = imageReader ?: return@post
            val profile = activeProfile ?: return@post

            pendingPhotoDeviceOrientation = deviceOrientationDegrees
            pendingPhotoFrontFacing = profile.isFrontFacing

            val doCapture = {
                runCatching {
                    val stillBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(85, 100).toByte())
                        val jpegOrientation = CropMatrixCalculator.computeUprightRotationCw(
                            sensorOrientation = profile.sensorOrientation,
                            deviceOrientationDegrees = deviceOrientationDegrees,
                            isFrontFacing = profile.isFrontFacing
                        )
                        set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                        applyFlashToBuilder(this, profile, isStillCapture = true)
                        applyZoomToBuilder(this, profile, currentZoomRatio)
                        val clampedEv = currentEvIndex.coerceIn(profile.evRange.lower, profile.evRange.upper)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clampedEv)
                        applyProControlsToBuilder(this, profile)
                    }
                    session.capture(stillBuilder.build(), null, cameraHandler)
                }.onFailure {
                    Log.e(TAG, "Still capture failed", it)
                    listener?.onCameraError("Photo capture failed: ${it.message}")
                }
            }

            // If flash is ON or AUTO on a back camera with flash, run a quick AE precapture first
            if (profile.hasFlash && (currentFlashMode == FlashMode.ON || currentFlashMode == FlashMode.AUTO)) {
                val builder = previewBuilder
                if (builder != null) {
                    var captured = false
                    runCatching {
                        builder.set(
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
                        )
                        session.capture(
                            builder.build(),
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    s: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    if (captured) return
                                    val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                                    if (aeState == null ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                                    ) {
                                        captured = true
                                        doCapture()
                                    }
                                }
                            },
                            cameraHandler
                        )
                        builder.set(
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
                        )
                        // Safety timeout if AE precapture doesn't settle promptly
                        cameraHandler.postDelayed({
                            if (!captured) {
                                captured = true
                                doCapture()
                            }
                        }, 450L)
                    }.onFailure {
                        doCapture()
                    }
                    return@post
                }
            }
            doCapture()
        }
    }

    fun closeCamera() {
        cameraHandler.post {
            closeCameraInternal()
        }
    }

    private fun closeCameraInternal() {
        isClosingOrClosed = true
        cameraHandler.removeCallbacks(resetContinuousAfRunnable)
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        previewBuilder = null
    }

    fun release() {
        closeCamera()
        cameraThread.quitSafely()
    }

    companion object {
        private const val TAG = "Camera2Controller"
    }
}
