package com.xycam.app.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.xycam.app.settings.VideoCodec
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware MediaCodec Surface video encoder draining encoded packets on a dedicated thread.
 */
class VideoEncoder(
    private val tagName: String,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val codecType: VideoCodec,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onEncodedSample: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
) {
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var drainThread: Thread? = null
    private val running = AtomicBoolean(false)

    val surface: Surface
        get() = requireNotNull(inputSurface) { "VideoEncoder($tagName) not prepared" }

    fun prepare() {
        val format = MediaFormat.createVideoFormat(codecType.mimeType, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        }

        val mc = MediaCodec.createEncoderByType(codecType.mimeType)
        try {
            mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = mc.createInputSurface()
            codec = mc
        } catch (t: Throwable) {
            runCatching { mc.release() }
            inputSurface?.release()
            inputSurface = null
            codec = null
            throw t
        }
    }

    fun start() {
        val mc = requireNotNull(codec) { "VideoEncoder($tagName) not prepared" }
        mc.start()
        running.set(true)
        drainThread = Thread({ drainLoop(mc) }, "XYCam-VidDrain-$tagName").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    fun signalEndOfStreamAndJoin(timeoutMs: Long = 2_500L) {
        val mc = codec
        if (mc != null && running.get()) {
            runCatching { mc.signalEndOfInputStream() }
        }
        drainThread?.let { thread ->
            runCatching { thread.join(timeoutMs) }
            if (thread.isAlive) {
                running.set(false)
                thread.interrupt()
            }
        }
        drainThread = null
    }

    fun release() {
        running.set(false)
        drainThread?.let { runCatching { it.join(500L) } }
        drainThread = null
        codec?.let { mc ->
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
        codec = null
        inputSurface?.release()
        inputSurface = null
    }

    private fun drainLoop(mc: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (running.get()) {
                val outIndex = mc.dequeueOutputBuffer(bufferInfo, 15_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onFormatChanged(mc.outputFormat)
                    }
                    outIndex >= 0 -> {
                        val encoded = mc.getOutputBuffer(outIndex)
                        if (encoded != null) {
                            val isCodecConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isCodecConfig && bufferInfo.size > 0) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                onEncodedSample(encoded, bufferInfo)
                            }
                        }
                        mc.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "VideoEncoder($tagName) drain error", t)
            }
        } finally {
            running.set(false)
        }
    }

    companion object {
        private const val TAG = "VideoEncoder"
    }
}
