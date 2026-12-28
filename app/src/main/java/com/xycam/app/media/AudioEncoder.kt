package com.xycam.app.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import com.xycam.app.settings.AudioSourceOption
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single 48kHz AudioRecord + AAC-LC MediaCodec encoder whose encoded packets are broadcast
 * to 1 or 2 MediaMuxer instances simultaneously with zero redundant audio encoding.
 *
 * Pause/Resume accuracy: while paused, incoming PCM samples are discarded without advancing
 * totalEncodedSamples, keeping audio PTS tightly synchronized with video PTS starting at 0 us.
 */
class AudioEncoder(
    private val audioSource: AudioSourceOption,
    private val onFormatChanged: (MediaFormat) -> Unit,
    private val onEncodedSample: (ByteBuffer, MediaCodec.BufferInfo) -> Unit
) {
    private var audioRecord: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var feedThread: Thread? = null
    private var drainThread: Thread? = null

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private var bufferSizeBytes: Int = 0

    @SuppressLint("MissingPermission")
    fun prepare(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "AudioRecord.getMinBufferSize failed: $minBuf")
            return false
        }
        bufferSizeBytes = (minBuf * 2).coerceAtLeast(4096)

        val record = try {
            AudioRecord(
                audioSource.mediaRecorderSource,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord creation failed", t)
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return false
        }

        val format = MediaFormat.createAudioFormat(MIME_AAC, SAMPLE_RATE, CHANNEL_COUNT).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BITRATE_BPS)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSizeBytes * 2)
        }

        val mc = try {
            MediaCodec.createEncoderByType(MIME_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "AAC encoder configuration failed", t)
            record.release()
            return false
        }

        audioRecord = record
        codec = mc
        return true
    }

    fun start() {
        val record = audioRecord ?: return
        val mc = codec ?: return
        mc.start()
        record.startRecording()
        running.set(true)
        paused.set(false)

        drainThread = Thread({ drainLoop(mc) }, "XYCam-AudDrain").apply { start() }
        feedThread = Thread({ feedLoop(record, mc) }, "XYCam-AudFeed").apply { start() }
    }

    fun setPaused(isPaused: Boolean) {
        paused.set(isPaused)
    }

    fun stopAndRelease() {
        running.set(false)
        feedThread?.let { runCatching { it.join(1_500L) } }
        drainThread?.let { runCatching { it.join(1_500L) } }
        feedThread = null
        drainThread = null

        audioRecord?.let { rec ->
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        audioRecord = null

        codec?.let { mc ->
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
        codec = null
    }

    private fun feedLoop(record: AudioRecord, mc: MediaCodec) {
        val pcmChunk = ByteArray(bufferSizeBytes)
        var totalSamplesEncoded = 0L

        try {
            while (running.get()) {
                val readBytes = record.read(pcmChunk, 0, pcmChunk.size)
                if (readBytes <= 0) continue

                // While paused, drain mic buffer to prevent overflow but don't feed encoder or advance PTS
                if (paused.get()) continue

                val inIndex = mc.dequeueInputBuffer(10_000L)
                if (inIndex >= 0) {
                    val inputBuf = mc.getInputBuffer(inIndex) ?: continue
                    inputBuf.clear()
                    val toCopy = readBytes.coerceAtMost(inputBuf.capacity())
                    inputBuf.put(pcmChunk, 0, toCopy)

                    val ptsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                    val samplesInChunk = toCopy / BYTES_PER_SAMPLE
                    totalSamplesEncoded += samplesInChunk

                    mc.queueInputBuffer(inIndex, 0, toCopy, ptsUs, 0)
                }
            }

            // Signal end of audio stream
            val eosIndex = mc.dequeueInputBuffer(20_000L)
            if (eosIndex >= 0) {
                val eosPtsUs = (totalSamplesEncoded * 1_000_000L) / SAMPLE_RATE
                mc.queueInputBuffer(eosIndex, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Audio feed loop error", t)
            }
        }
    }

    private fun drainLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val outIndex = mc.dequeueOutputBuffer(info, 15_000L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!running.get()) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        onFormatChanged(mc.outputFormat)
                    }
                    outIndex >= 0 -> {
                        val encoded = mc.getOutputBuffer(outIndex)
                        if (encoded != null) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (!isConfig && info.size > 0) {
                                encoded.position(info.offset)
                                encoded.limit(info.offset + info.size)
                                onEncodedSample(encoded, info)
                            }
                        }
                        mc.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Log.e(TAG, "Audio drain loop error", t)
            }
        }
    }

    companion object {
        private const val TAG = "AudioEncoder"
        private const val MIME_AAC = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 1
        private const val BYTES_PER_SAMPLE = 2 * CHANNEL_COUNT // 16-bit PCM
        private const val BITRATE_BPS = 128_000
    }
}
