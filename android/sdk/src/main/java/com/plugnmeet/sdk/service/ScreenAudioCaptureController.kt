package com.plugnmeet.sdk.service

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import io.livekit.android.audio.AudioBufferCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures Android 10+ (API 29+) internal application playback audio via AudioPlaybackCapture
 * and feeds/mixes it into LiveKit's WebRTC audio record buffer.
 *
 * - When microphone is active & unmuted: saturating PCM16 mix (voice + app audio).
 * - When microphone is off or muted: clears mic buffer and writes app audio only (zero ambient leak).
 */
class ScreenAudioCaptureController(
    private val shouldPreserveMicAudio: () -> Boolean,
    private val onLog: ((String) -> Unit)? = null
) : AudioBufferCallback {

    companion object {
        private const val TAG = "PlugNmeetScreenAudio"
        private const val RING_CAPACITY_BYTES = 65_536 // ~680ms @ 48kHz mono PCM16

        /**
         * Mix two little-endian PCM16 buffers in-place into [target] with saturation clamping.
         * If [preserveTarget] is false, [target] is overwritten directly with [overlay] (and zero-padded).
         */
        @JvmStatic
        fun mixPcm16LittleEndian(
            target: ByteBuffer,
            overlay: ByteArray,
            overlayBytes: Int,
            targetBytes: Int,
            preserveTarget: Boolean
        ) {
            val byteCount = minOf(targetBytes, target.capacity())
            val samples = byteCount / 2
            val overlaySamples = minOf(overlayBytes / 2, samples)

            target.order(ByteOrder.LITTLE_ENDIAN)
            if (!preserveTarget) {
                for (i in 0 until overlaySamples) {
                    val idx = i * 2
                    target.put(idx, overlay[idx])
                    target.put(idx + 1, overlay[idx + 1])
                }
                for (i in overlaySamples until samples) {
                    val idx = i * 2
                    target.put(idx, 0)
                    target.put(idx + 1, 0)
                }
                return
            }

            for (i in 0 until overlaySamples) {
                val idx = i * 2
                val baseSample = target.getShort(idx).toInt()
                val lo = overlay[idx].toInt() and 0xFF
                val hi = overlay[idx + 1].toInt()
                val addSample = (hi shl 8) or lo
                val mixed = (baseSample + addSample).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                target.putShort(idx, mixed.toShort())
            }
        }
    }

    /**
     * Thread-safe byte ring buffer that drops oldest bytes on overflow to avoid latency drift.
     */
    internal class PcmRingBuffer(private val capacity: Int) {
        private val data = ByteArray(capacity)
        private var readPos = 0
        private var writePos = 0
        private var available = 0

        @Synchronized
        fun write(src: ByteArray, length: Int) {
            if (length <= 0) return
            val count = minOf(length, capacity)
            val srcOffset = length - count
            if (count > capacity - available) {
                val drop = count - (capacity - available)
                readPos = (readPos + drop) % capacity
                available -= drop
            }
            val firstPart = minOf(count, capacity - writePos)
            System.arraycopy(src, srcOffset, data, writePos, firstPart)
            val secondPart = count - firstPart
            if (secondPart > 0) {
                System.arraycopy(src, srcOffset + firstPart, data, 0, secondPart)
            }
            writePos = (writePos + count) % capacity
            available += count
        }

        @Synchronized
        fun read(dst: ByteArray, requested: Int): Int {
            val toRead = minOf(requested, available, dst.size)
            if (toRead <= 0) return 0
            val firstPart = minOf(toRead, capacity - readPos)
            System.arraycopy(data, readPos, dst, 0, firstPart)
            val secondPart = toRead - firstPart
            if (secondPart > 0) {
                System.arraycopy(data, 0, dst, firstPart, secondPart)
            }
            readPos = (readPos + toRead) % capacity
            available -= toRead
            return toRead
        }

        @Synchronized
        fun clear() {
            readPos = 0
            writePos = 0
            available = 0
        }
    }

    private val ringBuffer = PcmRingBuffer(RING_CAPACITY_BYTES)
    private val running = AtomicBoolean(false)
    @Volatile
    private var captureEnabled = true

    private val lock = Any()
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null
    private var activeSampleRate = 0
    private var activeChannelCount = 0
    private var tempReadBuffer = ByteArray(4096)

    fun isRunning(): Boolean = running.get()

    fun isAudioEnabled(): Boolean = captureEnabled

    fun setAudioEnabled(enabled: Boolean) {
        captureEnabled = enabled
        if (!enabled) {
            ringBuffer.clear()
        }
        onLog?.invoke("Screen audio sharing -> ${if (enabled) "ON" else "OFF"}")
    }

    fun start(projection: MediaProjection, initialSampleRate: Int = 48_000, initialChannels: Int = 1): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onLog?.invoke("Screen audio requires Android 10+ (API 29)")
            return false
        }
        synchronized(lock) {
            stopInternal()
            mediaProjection = projection
            captureEnabled = true
            return startCaptureWithFormatLocked(initialSampleRate, initialChannels)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCaptureWithFormatLocked(sampleRate: Int, channelCount: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val projection = mediaProjection ?: return false

        val channelMask = if (channelCount >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) {
            onLog?.invoke("Screen audio unsupported format: ${sampleRate}Hz ch=$channelCount")
            return false
        }

        return try {
            // Exclude our own meeting app UID so WebView meeting playback is never re-captured into a feedback loop.
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .build()

            val record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                .setAudioPlaybackCaptureConfig(config)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                onLog?.invoke("Screen AudioRecord failed to initialize")
                return false
            }

            audioRecord = record
            activeSampleRate = sampleRate
            activeChannelCount = channelCount
            ringBuffer.clear()
            running.set(true)

            record.startRecording()
            val thread = Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val chunk = ByteArray(maxOf(minBuf, 2048))
                while (running.get()) {
                    val read = try {
                        record.read(chunk, 0, chunk.size)
                    } catch (_: Exception) {
                        -1
                    }
                    if (read > 0) {
                        if (captureEnabled) {
                            ringBuffer.write(chunk, read)
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            }, "pnm-screen-audio-capture")
            thread.isDaemon = true
            captureThread = thread
            thread.start()

            onLog?.invoke("Screen audio capture started (${sampleRate}Hz, ch=$channelCount)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start AudioPlaybackCapture", e)
            onLog?.invoke("Screen audio start failed: ${e.message ?: e.javaClass.simpleName}")
            stopRecordOnlyLocked()
            false
        }
    }

    private fun ensureFormatMatches(sampleRate: Int, channelCount: Int) {
        if (sampleRate <= 0 || channelCount <= 0) return
        if (sampleRate == activeSampleRate && channelCount == activeChannelCount) return
        synchronized(lock) {
            if (mediaProjection == null || !running.get()) return
            if (sampleRate == activeSampleRate && channelCount == activeChannelCount) return
            onLog?.invoke("Reconfiguring screen audio capture -> ${sampleRate}Hz ch=$channelCount")
            stopRecordOnlyLocked()
            startCaptureWithFormatLocked(sampleRate, channelCount)
        }
    }

    override fun onBuffer(
        buffer: ByteBuffer,
        audioFormat: Int,
        channelCount: Int,
        sampleRate: Int,
        bytesRead: Int,
        captureTimeNs: Long
    ): Long {
        if (audioFormat != AudioFormat.ENCODING_PCM_16BIT || bytesRead <= 0) {
            return captureTimeNs
        }
        val preserveMic = shouldPreserveMicAudio()

        if (!running.get() || !captureEnabled) {
            if (!preserveMic) {
                // Keep output completely silent when track is kept alive solely for screen audio
                val count = minOf(bytesRead, buffer.capacity())
                for (i in 0 until count) {
                    buffer.put(i, 0)
                }
            }
            return captureTimeNs
        }

        if (sampleRate != activeSampleRate || channelCount != activeChannelCount) {
            ensureFormatMatches(sampleRate, channelCount)
        }

        if (tempReadBuffer.size < bytesRead) {
            tempReadBuffer = ByteArray(bytesRead)
        }
        val pulled = ringBuffer.read(tempReadBuffer, bytesRead)
        mixPcm16LittleEndian(
            target = buffer,
            overlay = tempReadBuffer,
            overlayBytes = pulled,
            targetBytes = bytesRead,
            preserveTarget = preserveMic
        )
        return captureTimeNs
    }

    private fun stopRecordOnlyLocked() {
        running.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        captureThread?.interrupt()
        captureThread = null
        ringBuffer.clear()
        activeSampleRate = 0
        activeChannelCount = 0
    }

    private fun stopInternal() {
        stopRecordOnlyLocked()
        mediaProjection = null
    }

    fun stop() {
        synchronized(lock) {
            val wasRunning = running.get() || mediaProjection != null
            stopInternal()
            if (wasRunning) {
                onLog?.invoke("Screen audio capture stopped")
            }
        }
    }
}
