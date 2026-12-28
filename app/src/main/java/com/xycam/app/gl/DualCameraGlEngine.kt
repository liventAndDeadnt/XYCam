package com.xycam.app.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.xycam.app.settings.PreviewLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dedicated OpenGL ES 3.0 thread that receives a single zero-copy 4:3 Open-Gate camera
 * SurfaceTexture (GL_TEXTURE_EXTERNAL_OES) and fans out each frame in a single GPU pass to:
 * 1) Preview SurfaceView
 * 2) Optional Landscape X (16:9) MediaCodec input Surface
 * 3) Optional Portrait Y (9:16) MediaCodec input Surface
 */
class DualCameraGlEngine {

    data class StreamConfig(
        val bufferWidth: Int,
        val bufferHeight: Int,
        val sensorOrientation: Int,
        val isFrontFacing: Boolean,
        val mirrorFrontOutput: Boolean
    )

    data class EncoderTargetConfig(
        val surface: Surface,
        val width: Int,
        val height: Int,
        val targetAspect: Float,
        val orientationHintCw: Int
    )

    private class ActiveEncoderSurface(
        val windowSurface: WindowSurface,
        val width: Int,
        val height: Int,
        val targetAspect: Float,
        val orientationHintCw: Int,
        val deviceOrientationDegrees: Int,
        val mirrorHorizontal: Boolean,
        val isLandscapeStream: Boolean,
        var uvCropMatrix: FloatArray
    )

    private val glThread = HandlerThread("XYCam-GLThread").apply { start() }
    private val glHandler = Handler(glThread.looper)
    private val released = AtomicBoolean(false)

    private var eglCore: EglCore? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWindow: WindowSurface? = null
    private var previewNativeSurface: Surface? = null
    private var previewWidth: Int = 0
    private var previewHeight: Int = 0

    private var programId: Int = 0
    private var aPositionLoc: Int = -1
    private var aTexCoordLoc: Int = -1
    private var uTexMatrixLoc: Int = -1
    private var uTextureLoc: Int = -1
    private var oesTextureId: Int = 0

    private var cameraSurfaceTexture: SurfaceTexture? = null
    private var cameraInputSurface: Surface? = null

    private var streamConfig = StreamConfig(
        bufferWidth = 1440,
        bufferHeight = 1080,
        sensorOrientation = 90,
        isFrontFacing = false,
        mirrorFrontOutput = true
    )
    private var previewUvMatrix: FloatArray = CropMatrixCalculator.identity()
    private var previewSplitLandscapeUvMatrix: FloatArray = CropMatrixCalculator.identity()
    private var previewSplitPortraitUvMatrix: FloatArray = CropMatrixCalculator.identity()
    private var previewLayout: PreviewLayout = PreviewLayout.OVERLAY
    private var isBothOutputMode: Boolean = true
    private var landscapeOffsetYNormalized: Float = 0f
    private var splitGapPx: Int = 24
    private val stMatrix = FloatArray(16)
    private var lastDetectedStRotationCw: Int = -1

    // Recording state (accessed on GLThread)
    private var encoderX: ActiveEncoderSurface? = null
    private var encoderY: ActiveEncoderSurface? = null
    private var isRecording: Boolean = false
    private var isPaused: Boolean = false
    private var firstFrameRawNs: Long = -1L
    private var pauseStartRawNs: Long = -1L
    private var totalPausedNs: Long = 0L
    private var lastSubmittedPtsNs: Long = -1L
    private var onVideoFrameSubmitted: ((ptsUs: Long) -> Unit)? = null

    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(QUAD_VERTICES)
        .apply { position(0) }

    private val texCoordBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(QUAD_TEX_COORDS)
        .apply { position(0) }

    init {
        runSync {
            initGl()
        }
    }

    private fun initGl() {
        val core = EglCore()
        eglCore = core
        dummySurface = core.createOffscreenSurface(1, 1)
        core.makeCurrent(dummySurface)

        programId = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES30.glGetAttribLocation(programId, "aPosition")
        aTexCoordLoc = GLES30.glGetAttribLocation(programId, "aTexCoord")
        uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
        uTextureLoc = GLES30.glGetUniformLocation(programId, "uTexture")

        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        oesTextureId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTextureId)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        cameraSurfaceTexture = st
        cameraInputSurface = Surface(st)
    }

    /**
     * Configures the camera buffer size and orientation, returning the Surface for Camera2 session.
     */
    fun prepareCameraInputSurface(config: StreamConfig): Surface {
        var surface: Surface? = null
        runSync {
            streamConfig = config
            lastDetectedStRotationCw = -1
            cameraSurfaceTexture?.setDefaultBufferSize(config.bufferWidth, config.bufferHeight)
            recalculatePreviewMatrix()
            surface = cameraInputSurface
        }
        return requireNotNull(surface) { "GL camera input surface not initialized" }
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        if (released.get()) return
        runSync {
            val core = eglCore ?: return@runSync
            // Fast path: SurfaceView resized on the exact same native Surface -> keep EGLSurface alive!
            if (surface != null && surface === previewNativeSurface && previewWindow != null && surface.isValid) {
                previewWidth = width
                previewHeight = height
                recalculatePreviewMatrix()
                return@runSync
            }

            // Unbind old preview EGLSurface BEFORE destroying it so native Surface disconnects cleanly
            // (prevents EGL_BAD_ALLOC 0x3003 if the same Surface is reattached).
            if (dummySurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
            } else {
                core.makeNothingCurrent()
            }
            previewWindow?.release()
            previewWindow = null
            previewNativeSurface = null
            previewWidth = width
            previewHeight = height

            if (surface != null && surface.isValid && width > 0 && height > 0) {
                previewWindow = WindowSurface(core, surface, releaseSurfaceOnClose = false)
                previewNativeSurface = surface
                recalculatePreviewMatrix()
            }
        }
    }

    fun updateMirrorFrontOutput(mirror: Boolean) {
        if (released.get()) return
        glHandler.post {
            streamConfig = streamConfig.copy(mirrorFrontOutput = mirror)
        }
    }

    fun setPreviewLayoutMode(layout: PreviewLayout, isBothMode: Boolean, gapPx: Int) {
        if (released.get()) return
        glHandler.post {
            previewLayout = layout
            isBothOutputMode = isBothMode
            splitGapPx = gapPx.coerceAtLeast(8)
            recalculatePreviewMatrix()
        }
    }

    /**
     * Updates vertical crop offset for Landscape (16:9) live — works both in preview and during active recording.
     */
    fun setLandscapeOffsetY(offsetYNormalized: Float) {
        if (released.get()) return
        val clamped = offsetYNormalized.coerceIn(-1f, 1f)
        glHandler.post {
            landscapeOffsetYNormalized = clamped
            recalculatePreviewMatrix()
            if (isRecording) {
                val stRot = if (lastDetectedStRotationCw >= 0) lastDetectedStRotationCw else 0
                recalculateActiveEncoderMatrices(stRot)
            }
        }
    }

    /**
     * Attaches 1 or 2 MediaCodec input surfaces and starts zero-copy GPU fan-out encoding.
     * Device orientation is locked at recording start so both streams remain upright to gravity.
     */
    fun startRecordingTargets(
        targetX: EncoderTargetConfig?,
        targetY: EncoderTargetConfig?,
        deviceOrientationDegrees: Int,
        onFrameSubmitted: ((ptsUs: Long) -> Unit)? = null
    ) {
        runSync {
            releaseEncoderSurfacesInternal()
            val core = eglCore ?: return@runSync
            val mirror = streamConfig.isFrontFacing && streamConfig.mirrorFrontOutput

            val stRot = if (lastDetectedStRotationCw >= 0) lastDetectedStRotationCw else 0

            if (targetX != null) {
                val uvMatrix = CropMatrixCalculator.computeUvMatrix(
                    bufferWidth = streamConfig.bufferWidth,
                    bufferHeight = streamConfig.bufferHeight,
                    targetAspect = targetX.targetAspect,
                    sensorOrientation = streamConfig.sensorOrientation,
                    deviceOrientationDegrees = deviceOrientationDegrees,
                    isFrontFacing = streamConfig.isFrontFacing,
                    mirrorHorizontal = mirror,
                    encoderOrientationHintCw = targetX.orientationHintCw,
                    alreadyAppliedStRotationCw = stRot,
                    cropOffsetYNormalized = landscapeOffsetYNormalized
                )
                encoderX = ActiveEncoderSurface(
                    windowSurface = WindowSurface(core, targetX.surface, releaseSurfaceOnClose = false),
                    width = targetX.width,
                    height = targetX.height,
                    targetAspect = targetX.targetAspect,
                    orientationHintCw = targetX.orientationHintCw,
                    deviceOrientationDegrees = deviceOrientationDegrees,
                    mirrorHorizontal = mirror,
                    isLandscapeStream = true,
                    uvCropMatrix = uvMatrix
                )
            }

            if (targetY != null) {
                val uvMatrix = CropMatrixCalculator.computeUvMatrix(
                    bufferWidth = streamConfig.bufferWidth,
                    bufferHeight = streamConfig.bufferHeight,
                    targetAspect = targetY.targetAspect,
                    sensorOrientation = streamConfig.sensorOrientation,
                    deviceOrientationDegrees = deviceOrientationDegrees,
                    isFrontFacing = streamConfig.isFrontFacing,
                    mirrorHorizontal = mirror,
                    encoderOrientationHintCw = targetY.orientationHintCw,
                    alreadyAppliedStRotationCw = stRot,
                    cropOffsetYNormalized = 0f
                )
                encoderY = ActiveEncoderSurface(
                    windowSurface = WindowSurface(core, targetY.surface, releaseSurfaceOnClose = false),
                    width = targetY.width,
                    height = targetY.height,
                    targetAspect = targetY.targetAspect,
                    orientationHintCw = targetY.orientationHintCw,
                    deviceOrientationDegrees = deviceOrientationDegrees,
                    mirrorHorizontal = mirror,
                    isLandscapeStream = false,
                    uvCropMatrix = uvMatrix
                )
            }

            firstFrameRawNs = -1L
            pauseStartRawNs = -1L
            totalPausedNs = 0L
            lastSubmittedPtsNs = -1L
            isPaused = false
            onVideoFrameSubmitted = onFrameSubmitted
            isRecording = encoderX != null || encoderY != null
        }
    }

    fun setRecordingPaused(paused: Boolean) {
        if (released.get()) return
        glHandler.post {
            if (!isRecording || isPaused == paused) return@post
            if (paused) {
                isPaused = true
                pauseStartRawNs = -1L // Captured on next incoming camera frame timestamp
            } else {
                isPaused = false
            }
        }
    }

    fun stopRecordingTargets() {
        if (released.get()) return
        runSync {
            isRecording = false
            isPaused = false
            onVideoFrameSubmitted = null
            releaseEncoderSurfacesInternal()
            val core = eglCore
            if (core != null && dummySurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
            }
        }
    }

    private fun releaseEncoderSurfacesInternal() {
        encoderX?.windowSurface?.release()
        encoderX = null
        encoderY?.windowSurface?.release()
        encoderY = null
    }

    private fun recalculatePreviewMatrix() {
        val targetAspect = if (previewWidth > 0 && previewHeight > 0) {
            previewWidth.toFloat() / previewHeight.toFloat()
        } else {
            3f / 4f
        }
        val stRot = if (lastDetectedStRotationCw >= 0) lastDetectedStRotationCw else 0
        // Preview UI is locked to portrait (deviceOrientation = 0); front camera is mirrored.
        previewUvMatrix = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = streamConfig.bufferWidth,
            bufferHeight = streamConfig.bufferHeight,
            targetAspect = targetAspect,
            sensorOrientation = streamConfig.sensorOrientation,
            deviceOrientationDegrees = 0,
            isFrontFacing = streamConfig.isFrontFacing,
            mirrorHorizontal = streamConfig.isFrontFacing,
            encoderOrientationHintCw = 0,
            alreadyAppliedStRotationCw = stRot,
            cropOffsetYNormalized = 0f
        )
        previewSplitLandscapeUvMatrix = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = streamConfig.bufferWidth,
            bufferHeight = streamConfig.bufferHeight,
            targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
            sensorOrientation = streamConfig.sensorOrientation,
            deviceOrientationDegrees = 0,
            isFrontFacing = streamConfig.isFrontFacing,
            mirrorHorizontal = streamConfig.isFrontFacing,
            encoderOrientationHintCw = 0,
            alreadyAppliedStRotationCw = stRot,
            cropOffsetYNormalized = landscapeOffsetYNormalized
        )
        previewSplitPortraitUvMatrix = CropMatrixCalculator.computeUvMatrix(
            bufferWidth = streamConfig.bufferWidth,
            bufferHeight = streamConfig.bufferHeight,
            targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
            sensorOrientation = streamConfig.sensorOrientation,
            deviceOrientationDegrees = 0,
            isFrontFacing = streamConfig.isFrontFacing,
            mirrorHorizontal = streamConfig.isFrontFacing,
            encoderOrientationHintCw = 0,
            alreadyAppliedStRotationCw = stRot,
            cropOffsetYNormalized = 0f
        )
    }

    private fun recalculateActiveEncoderMatrices(stRot: Int) {
        listOfNotNull(encoderX, encoderY).forEach { target ->
            target.uvCropMatrix = CropMatrixCalculator.computeUvMatrix(
                bufferWidth = streamConfig.bufferWidth,
                bufferHeight = streamConfig.bufferHeight,
                targetAspect = target.targetAspect,
                sensorOrientation = streamConfig.sensorOrientation,
                deviceOrientationDegrees = target.deviceOrientationDegrees,
                isFrontFacing = streamConfig.isFrontFacing,
                mirrorHorizontal = target.mirrorHorizontal,
                encoderOrientationHintCw = target.orientationHintCw,
                alreadyAppliedStRotationCw = stRot,
                cropOffsetYNormalized = if (target.isLandscapeStream) landscapeOffsetYNormalized else 0f
            )
        }
    }

    private fun onFrameAvailable() {
        if (released.get()) return
        val core = eglCore ?: return
        val st = cameraSurfaceTexture ?: return

        try {
            // Ensure a valid context is current before updateTexImage
            if (previewWindow != null) {
                previewWindow?.makeCurrent()
            } else if (dummySurface != EGL14.EGL_NO_SURFACE) {
                core.makeCurrent(dummySurface)
            } else {
                return
            }

            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            val rawTimestampNs = st.timestamp

            val detectedStRot = CropMatrixCalculator.detectStMatrixRotationCw(stMatrix)
            if (detectedStRot != lastDetectedStRotationCw) {
                lastDetectedStRotationCw = detectedStRot
                recalculatePreviewMatrix()
                if (isRecording) {
                    recalculateActiveEncoderMatrices(detectedStRot)
                }
            }

            // 1. Render preview to SurfaceView (either unified Overlay or Split Dual Preview)
            previewWindow?.let { win ->
                val useSplit = isBothOutputMode && previewLayout != PreviewLayout.OVERLAY
                if (useSplit && win.width > 0 && win.height > 0) {
                    GLES30.glViewport(0, 0, win.width, win.height)
                    GLES30.glClearColor(0f, 0f, 0f, 1f)
                    GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

                    val boxes = CropMatrixCalculator.computeSplitPreviewBoxes(
                        surfaceWidth = win.width,
                        surfaceHeight = win.height,
                        portraitOnTop = previewLayout == PreviewLayout.PORTRAIT_TOP,
                        gapPx = splitGapPx
                    )
                    val mPort = CropMatrixCalculator.combineWithSurfaceTextureMatrix(
                        stMatrix,
                        previewSplitPortraitUvMatrix
                    )
                    drawQuadInViewport(
                        x = boxes.portraitBox.left,
                        y = win.height - boxes.portraitBox.bottom,
                        viewportWidth = boxes.portraitBox.width,
                        viewportHeight = boxes.portraitBox.height,
                        texMatrix = mPort,
                        clearFirst = false
                    )
                    val mLand = CropMatrixCalculator.combineWithSurfaceTextureMatrix(
                        stMatrix,
                        previewSplitLandscapeUvMatrix
                    )
                    drawQuadInViewport(
                        x = boxes.landscapeBox.left,
                        y = win.height - boxes.landscapeBox.bottom,
                        viewportWidth = boxes.landscapeBox.width,
                        viewportHeight = boxes.landscapeBox.height,
                        texMatrix = mLand,
                        clearFirst = false
                    )
                    win.swapBuffers()
                } else {
                    val finalPreviewMatrix = CropMatrixCalculator.combineWithSurfaceTextureMatrix(
                        stMatrix,
                        previewUvMatrix
                    )
                    drawQuad(win.width, win.height, finalPreviewMatrix)
                    win.swapBuffers()
                }
            }

            // 2. Render zero-copy crops to active MediaCodec surfaces
            if (isRecording) {
                if (isPaused) {
                    if (pauseStartRawNs < 0L && firstFrameRawNs >= 0L) {
                        pauseStartRawNs = rawTimestampNs
                    }
                    return
                }

                if (firstFrameRawNs < 0L) {
                    firstFrameRawNs = rawTimestampNs
                } else if (pauseStartRawNs >= 0L) {
                    val delta = (rawTimestampNs - pauseStartRawNs).coerceAtLeast(0L)
                    totalPausedNs += delta
                    pauseStartRawNs = -1L
                }

                // Normalized presentation timestamp starting from 0 ns to prevent BOOTTIME/MONOTONIC A/V desync
                var ptsNs = (rawTimestampNs - firstFrameRawNs - totalPausedNs).coerceAtLeast(0L)
                if (lastSubmittedPtsNs >= 0L && ptsNs <= lastSubmittedPtsNs) {
                    ptsNs = lastSubmittedPtsNs + 1_000L // Ensure strictly monotonic PTS (+1us)
                }
                lastSubmittedPtsNs = ptsNs

                encoderX?.let { target ->
                    target.windowSurface.makeCurrent()
                    val m = CropMatrixCalculator.combineWithSurfaceTextureMatrix(stMatrix, target.uvCropMatrix)
                    drawQuad(target.width, target.height, m)
                    target.windowSurface.setPresentationTime(ptsNs)
                    target.windowSurface.swapBuffers()
                }

                encoderY?.let { target ->
                    target.windowSurface.makeCurrent()
                    val m = CropMatrixCalculator.combineWithSurfaceTextureMatrix(stMatrix, target.uvCropMatrix)
                    drawQuad(target.width, target.height, m)
                    target.windowSurface.setPresentationTime(ptsNs)
                    target.windowSurface.swapBuffers()
                }

                onVideoFrameSubmitted?.invoke(ptsNs / 1_000L)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error rendering GL frame", t)
        }
    }

    private fun drawQuad(viewportWidth: Int, viewportHeight: Int, texMatrix: FloatArray) {
        drawQuadInViewport(0, 0, viewportWidth, viewportHeight, texMatrix, clearFirst = true)
    }

    private fun drawQuadInViewport(
        x: Int,
        y: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        texMatrix: FloatArray,
        clearFirst: Boolean
    ) {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        GLES30.glViewport(x, y, viewportWidth, viewportHeight)
        if (clearFirst) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        }

        GLES30.glUseProgram(programId)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uTextureLoc, 0)
        GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)

        GLES30.glEnableVertexAttribArray(aPositionLoc)
        GLES30.glVertexAttribPointer(aPositionLoc, 2, GLES30.GL_FLOAT, false, 0, vertexBuffer)

        GLES30.glEnableVertexAttribArray(aTexCoordLoc)
        GLES30.glVertexAttribPointer(aTexCoordLoc, 2, GLES30.GL_FLOAT, false, 0, texCoordBuffer)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        GLES30.glDisableVertexAttribArray(aPositionLoc)
        GLES30.glDisableVertexAttribArray(aTexCoordLoc)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES30.glUseProgram(0)
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        runSync {
            isRecording = false
            onVideoFrameSubmitted = null
            releaseEncoderSurfacesInternal()
            previewWindow?.release()
            previewWindow = null
            previewNativeSurface = null
            cameraInputSurface?.release()
            cameraInputSurface = null
            cameraSurfaceTexture?.setOnFrameAvailableListener(null)
            cameraSurfaceTexture?.release()
            cameraSurfaceTexture = null

            if (oesTextureId != 0) {
                GLES30.glDeleteTextures(1, intArrayOf(oesTextureId), 0)
                oesTextureId = 0
            }
            if (programId != 0) {
                GLES30.glDeleteProgram(programId)
                programId = 0
            }
            val core = eglCore
            if (core != null) {
                if (dummySurface != EGL14.EGL_NO_SURFACE) {
                    core.releaseSurface(dummySurface)
                    dummySurface = EGL14.EGL_NO_SURFACE
                }
                core.release()
                eglCore = null
            }
        }
        glThread.quitSafely()
    }

    private fun runSync(block: () -> Unit) {
        if (Thread.currentThread() == glThread) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        val posted = glHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                failure = t
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            latch.await(3, TimeUnit.SECONDS)
        }
        failure?.let { throw RuntimeException("GLThread execution error", it) }
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(prog)
            GLES30.glDeleteProgram(prog)
            throw RuntimeException("Failed to link GL program: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw RuntimeException("Failed to compile shader: $log")
        }
        return shader
    }

    companion object {
        private const val TAG = "DualCameraGlEngine"

        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        // Compatible with both OpenGL ES 3.0 and 2.0 contexts for maximum OEM compatibility
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
