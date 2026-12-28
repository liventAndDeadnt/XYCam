package com.xycam.app.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import com.xycam.app.gl.CropMatrixCalculator
import com.xycam.app.gl.DualCameraGlEngine
import com.xycam.app.settings.XYCamConfig
import java.nio.ByteBuffer

/**
 * Orchestrates 1 or 2 hardware VideoEncoders, 1 shared AudioEncoder, and 1 or 2 MediaMuxers.
 *
 * Key guarantees:
 * - Buffers initial encoded packets (including IDR keyframe) until all tracks are registered
 *   and MediaMuxer.start() succeeds.
 * - Runtime fallback if a device rejects concurrent Dual 4K encoders in MediaCodec.configure().
 * - Short-recording (<0.5s) protection: never calls MediaMuxer.stop() if no video frame was
 *   written, and automatically deletes empty pending MediaStore entries.
 */
class DualRecordingSession(
    private val glEngine: DualCameraGlEngine,
    private val capabilityChecker: EncoderCapabilityChecker,
    private val storageHelper: MediaStorageHelper
) {
    data class StartResult(
        val resolvedProfile: EncoderCapabilityResolver.ResolvedVideoProfile,
        val audioActive: Boolean
    )

    data class StopResult(
        val savedUris: List<Uri>,
        val discardedTooShort: Boolean
    )

    private class PendingPacket(
        val isVideo: Boolean,
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int
    )

    private inner class MuxerChannel(
        val tag: MediaNaming.OrientationTag,
        val entry: PendingMediaEntry,
        val orientationHintCw: Int,
        val expectAudio: Boolean
    ) {
        private val lock = Any()
        private val muxer = MediaMuxer(entry.pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
            if (orientationHintCw != 0) {
                setOrientationHint(orientationHintCw)
            }
        }
        private var videoTrackIndex = -1
        private var audioTrackIndex = -1
        private var muxerStarted = false
        private var hasWrittenVideoFrame = false
        private var hasSeenKeyframe = false
        private var lastVideoPtsUs = -1L
        private var lastAudioPtsUs = -1L
        private val pendingQueue = ArrayDeque<PendingPacket>()

        fun onVideoFormat(format: MediaFormat) = synchronized(lock) {
            if (videoTrackIndex >= 0 || muxerStarted) return
            videoTrackIndex = muxer.addTrack(format)
            maybeStartLocked()
        }

        fun onAudioFormat(format: MediaFormat) = synchronized(lock) {
            if (!expectAudio || audioTrackIndex >= 0 || muxerStarted) return
            audioTrackIndex = muxer.addTrack(format)
            maybeStartLocked()
        }

        fun onVideoSample(buffer: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(lock) {
            if (info.size <= 0) return
            if (!muxerStarted) {
                if (pendingQueue.size < 120) {
                    val copy = ByteArray(info.size)
                    buffer.get(copy)
                    pendingQueue.addLast(PendingPacket(true, copy, info.presentationTimeUs, info.flags))
                }
                return
            }
            writeVideoLocked(buffer, info.presentationTimeUs, info.flags, info.size)
        }

        fun onAudioSample(data: ByteArray, ptsUs: Long, flags: Int) = synchronized(lock) {
            if (!expectAudio || data.isEmpty()) return
            if (!muxerStarted) {
                if (pendingQueue.size < 120) {
                    pendingQueue.addLast(PendingPacket(false, data, ptsUs, flags))
                }
                return
            }
            writeAudioLocked(ByteBuffer.wrap(data), ptsUs, flags, data.size)
        }

        private fun maybeStartLocked() {
            val videoReady = videoTrackIndex >= 0
            val audioReady = !expectAudio || audioTrackIndex >= 0
            if (!videoReady || !audioReady || muxerStarted) return

            muxer.start()
            muxerStarted = true

            // Flush buffered packets
            while (pendingQueue.isNotEmpty()) {
                val pkt = pendingQueue.removeFirst()
                val buf = ByteBuffer.wrap(pkt.data)
                if (pkt.isVideo) {
                    writeVideoLocked(buf, pkt.ptsUs, pkt.flags, pkt.data.size)
                } else {
                    writeAudioLocked(buf, pkt.ptsUs, pkt.flags, pkt.data.size)
                }
            }
        }

        private fun writeVideoLocked(buffer: ByteBuffer, ptsUs: Long, flags: Int, size: Int) {
            if (videoTrackIndex < 0) return
            val isKeyFrame = (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            if (!hasSeenKeyframe) {
                if (!isKeyFrame) return
                hasSeenKeyframe = true
            }
            val safePts = if (lastVideoPtsUs >= 0L && ptsUs <= lastVideoPtsUs) {
                lastVideoPtsUs + 1L
            } else {
                ptsUs.coerceAtLeast(0L)
            }
            lastVideoPtsUs = safePts
            val writeInfo = MediaCodec.BufferInfo().apply {
                set(0, size, safePts, flags)
            }
            runCatching {
                muxer.writeSampleData(videoTrackIndex, buffer, writeInfo)
                hasWrittenVideoFrame = true
            }.onFailure {
                Log.e(TAG, "Muxer($tag) video write error", it)
            }
        }

        private fun writeAudioLocked(buffer: ByteBuffer, ptsUs: Long, flags: Int, size: Int) {
            if (audioTrackIndex < 0) return
            val safePts = if (lastAudioPtsUs >= 0L && ptsUs <= lastAudioPtsUs) {
                lastAudioPtsUs + 1L
            } else {
                ptsUs.coerceAtLeast(0L)
            }
            lastAudioPtsUs = safePts
            val writeInfo = MediaCodec.BufferInfo().apply {
                set(0, size, safePts, flags)
            }
            runCatching {
                muxer.writeSampleData(audioTrackIndex, buffer, writeInfo)
            }.onFailure {
                Log.e(TAG, "Muxer($tag) audio write error", it)
            }
        }

        fun finishAndClose(): Uri? = synchronized(lock) {
            var savedUri: Uri? = null
            try {
                if (muxerStarted && hasWrittenVideoFrame) {
                    muxer.stop()
                    savedUri = entry.uri
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Muxer($tag) stop failed (likely short recording): ${t.message}")
                savedUri = null
            } finally {
                runCatching { muxer.release() }
                runCatching { entry.pfd.close() }
                if (savedUri != null) {
                    storageHelper.finalizePendingEntry(entry.uri)
                } else {
                    storageHelper.deleteEntry(entry.uri)
                }
            }
            return savedUri
        }
    }

    private var channelX: MuxerChannel? = null
    private var channelY: MuxerChannel? = null
    private var encoderX: VideoEncoder? = null
    private var encoderY: VideoEncoder? = null
    private var audioEncoder: AudioEncoder? = null

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    fun start(
        config: XYCamConfig,
        deviceOrientationDegrees: Int,
        hasAudioPermission: Boolean,
        onDurationTickMs: ((Long) -> Unit)? = null
    ): StartResult {
        check(!isActive) { "Recording session is already active" }

        val caps = capabilityChecker.inspectCapabilities(config.videoCodec)
        var resolved = EncoderCapabilityResolver.resolveProfile(
            outputMode = config.outputMode,
            requestedResolution = config.videoResolution,
            requestedFps = config.videoFps,
            requestedCodec = config.videoCodec,
            quality = config.bitrateQuality,
            caps = caps
        )

        val wantAudio = config.recordAudio && hasAudioPermission
        val timestamp = MediaNaming.buildTimestamp()

        // Try preparing encoders with runtime fallback if OEM rejects concurrent configuration
        var lastError: Throwable? = null
        var audioReady = false

        while (true) {
            try {
                audioReady = prepareSessionResources(
                    config = config,
                    resolved = resolved,
                    timestamp = timestamp,
                    wantAudio = wantAudio
                )
                lastError = null
                break
            } catch (t: Throwable) {
                Log.w(TAG, "Encoder setup failed for ${resolved.resolution.shortLabel} ${resolved.fps.value}fps: ${t.message}")
                lastError = t
                cleanupResourcesWithoutSaving()

                val nextFallback = if (config.outputMode.includesLandscape && config.outputMode.includesPortrait) {
                    EncoderCapabilityResolver.nextFallbackForDual(resolved.resolution, resolved.fps)
                } else if (resolved.codec == com.xycam.app.settings.VideoCodec.HEVC) {
                    resolved.resolution to resolved.fps
                } else {
                    null
                }

                if (nextFallback == null) break

                val nextCodec = if (resolved.codec == com.xycam.app.settings.VideoCodec.HEVC &&
                    nextFallback.first == resolved.resolution && nextFallback.second == resolved.fps
                ) {
                    com.xycam.app.settings.VideoCodec.AVC
                } else {
                    resolved.codec
                }

                resolved = EncoderCapabilityResolver.ResolvedVideoProfile(
                    resolution = nextFallback.first,
                    fps = nextFallback.second,
                    codec = nextCodec,
                    bitrateBps = EncoderCapabilityResolver.resolveBitrateBps(
                        nextFallback.first,
                        nextFallback.second,
                        nextCodec,
                        config.bitrateQuality
                    ),
                    wasCapped = true,
                    fallbackReason = "Auto fallback to ${nextFallback.first.shortLabel} ${nextFallback.second.value}fps"
                )
            }
        }

        if (lastError != null) {
            throw RuntimeException("Unable to start video encoder: ${lastError.message}", lastError)
        }

        // Start encoders and audio
        encoderX?.start()
        encoderY?.start()
        if (audioReady) {
            audioEncoder?.start()
        }

        val targetX = encoderX?.let { enc ->
            val ch = requireNotNull(channelX)
            val geom = capabilityChecker.resolveSurfaceGeometry(
                resolved.codec,
                resolved.resolution.landscapeWidth,
                resolved.resolution.landscapeHeight,
                resolved.fps.value
            )
            DualCameraGlEngine.EncoderTargetConfig(
                surface = enc.surface,
                width = geom.surfaceWidth,
                height = geom.surfaceHeight,
                targetAspect = CropMatrixCalculator.ASPECT_LANDSCAPE_16_9,
                orientationHintCw = ch.orientationHintCw
            )
        }

        val targetY = encoderY?.let { enc ->
            val ch = requireNotNull(channelY)
            val geom = capabilityChecker.resolveSurfaceGeometry(
                resolved.codec,
                resolved.resolution.portraitWidth,
                resolved.resolution.portraitHeight,
                resolved.fps.value
            )
            DualCameraGlEngine.EncoderTargetConfig(
                surface = enc.surface,
                width = geom.surfaceWidth,
                height = geom.surfaceHeight,
                targetAspect = CropMatrixCalculator.ASPECT_PORTRAIT_9_16,
                orientationHintCw = ch.orientationHintCw
            )
        }

        isPaused = false
        isActive = true

        glEngine.startRecordingTargets(
            targetX = targetX,
            targetY = targetY,
            deviceOrientationDegrees = deviceOrientationDegrees,
            onFrameSubmitted = { ptsUs ->
                onDurationTickMs?.invoke(ptsUs / 1_000L)
            }
        )

        return StartResult(resolvedProfile = resolved, audioActive = audioReady)
    }

    private fun prepareSessionResources(
        config: XYCamConfig,
        resolved: EncoderCapabilityResolver.ResolvedVideoProfile,
        timestamp: String,
        wantAudio: Boolean
    ): Boolean {
        var audioReady = false
        if (wantAudio) {
            val aud = AudioEncoder(
                audioSource = config.audioSource,
                onFormatChanged = { fmt ->
                    channelX?.onAudioFormat(fmt)
                    channelY?.onAudioFormat(fmt)
                },
                onEncodedSample = { buf, info ->
                    val bytes = ByteArray(info.size)
                    buf.get(bytes)
                    channelX?.onAudioSample(bytes, info.presentationTimeUs, info.flags)
                    channelY?.onAudioSample(bytes, info.presentationTimeUs, info.flags)
                }
            )
            if (aud.prepare()) {
                audioEncoder = aud
                audioReady = true
            }
        }

        if (config.outputMode.includesLandscape) {
            val geomX = capabilityChecker.resolveSurfaceGeometry(
                codec = resolved.codec,
                desiredWidth = resolved.resolution.landscapeWidth,
                desiredHeight = resolved.resolution.landscapeHeight,
                fps = resolved.fps.value
            )
            val entryX = storageHelper.createPendingVideoEntry(
                timestamp = timestamp,
                tag = MediaNaming.OrientationTag.LANDSCAPE,
                folderMode = config.dualFolderMode
            )
            val chX = MuxerChannel(
                tag = MediaNaming.OrientationTag.LANDSCAPE,
                entry = entryX,
                orientationHintCw = geomX.orientationHintCw,
                expectAudio = audioReady
            )
            channelX = chX
            val encX = VideoEncoder(
                tagName = "X",
                width = geomX.surfaceWidth,
                height = geomX.surfaceHeight,
                fps = resolved.fps.value,
                bitrateBps = resolved.bitrateBps,
                codecType = resolved.codec,
                onFormatChanged = chX::onVideoFormat,
                onEncodedSample = chX::onVideoSample
            )
            encX.prepare()
            encoderX = encX
        }

        if (config.outputMode.includesPortrait) {
            val geomY = capabilityChecker.resolveSurfaceGeometry(
                codec = resolved.codec,
                desiredWidth = resolved.resolution.portraitWidth,
                desiredHeight = resolved.resolution.portraitHeight,
                fps = resolved.fps.value
            )
            val entryY = storageHelper.createPendingVideoEntry(
                timestamp = timestamp,
                tag = MediaNaming.OrientationTag.PORTRAIT,
                folderMode = config.dualFolderMode
            )
            val chY = MuxerChannel(
                tag = MediaNaming.OrientationTag.PORTRAIT,
                entry = entryY,
                orientationHintCw = geomY.orientationHintCw,
                expectAudio = audioReady
            )
            channelY = chY
            val encY = VideoEncoder(
                tagName = "Y",
                width = geomY.surfaceWidth,
                height = geomY.surfaceHeight,
                fps = resolved.fps.value,
                bitrateBps = resolved.bitrateBps,
                codecType = resolved.codec,
                onFormatChanged = chY::onVideoFormat,
                onEncodedSample = chY::onVideoSample
            )
            encY.prepare()
            encoderY = encY
        }

        return audioReady
    }

    fun setPaused(paused: Boolean) {
        if (!isActive || isPaused == paused) return
        isPaused = paused
        glEngine.setRecordingPaused(paused)
        audioEncoder?.setPaused(paused)
    }

    fun stop(): StopResult {
        if (!isActive) return StopResult(emptyList(), discardedTooShort = false)
        isActive = false
        isPaused = false

        // 1. Detach GL targets first so no new frames arrive on encoder surfaces
        glEngine.stopRecordingTargets()

        // 2. Drain video encoders to EOS and stop audio encoder
        encoderX?.signalEndOfStreamAndJoin()
        encoderY?.signalEndOfStreamAndJoin()
        audioEncoder?.stopAndRelease()
        audioEncoder = null

        // 3. Release video codecs
        encoderX?.release()
        encoderX = null
        encoderY?.release()
        encoderY = null

        // 4. Finalize muxers (auto-deletes empty entries if recording was < 0.5s with 0 frames)
        val expectedCount = (if (channelX != null) 1 else 0) + (if (channelY != null) 1 else 0)
        val saved = mutableListOf<Uri>()
        channelX?.finishAndClose()?.let { saved += it }
        channelX = null
        channelY?.finishAndClose()?.let { saved += it }
        channelY = null

        return StopResult(
            savedUris = saved,
            discardedTooShort = expectedCount > 0 && saved.isEmpty()
        )
    }

    private fun cleanupResourcesWithoutSaving() {
        audioEncoder?.stopAndRelease()
        audioEncoder = null
        encoderX?.release()
        encoderX = null
        encoderY?.release()
        encoderY = null
        channelX?.finishAndClose()
        channelX = null
        channelY?.finishAndClose()
        channelY = null
    }

    companion object {
        private const val TAG = "DualRecordingSession"
    }
}
