package com.cloudphone.kbmclient

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency Opus audio player fed by either dedicated `/audio` or multiplexed `/video` packets:
 *   0x03 -> OpusHead (19 bytes)
 *   0x02 -> Opus frame (48kHz stereo, 20ms)
 *
 * Includes:
 *   - 60 ms (3 packets) jitter pre-buffer before playback / after underrun
 *   - Proper partial-write ring buffering for AudioTrack.WRITE_NON_BLOCKING
 *   - Anti-drift trimming: when queued audio exceeds 180 ms, oldest packets drop back to ~60 ms
 */
class OpusAudioPlayer {
    companion object {
        private const val SAMPLE_RATE = 48_000
        private const val CHANNEL_COUNT = 2
        private const val BYTES_PER_FRAME = CHANNEL_COUNT * 2 // 16-bit PCM stereo = 4 bytes/sample
        private const val BYTES_PER_MS = (SAMPLE_RATE * BYTES_PER_FRAME) / 1000 // 192 B/ms

        private const val PREBUFFER_PACKETS = 3           // ~60 ms jitter pre-buffer
        private const val MAX_QUEUED_PACKETS = 9          // 180 ms anti-drift ceiling
        private const val TARGET_PACKETS_AFTER_TRIM = 3   // trim back to ~60 ms
        private const val SINGLE_PACKET_FLUSH_MS = 100L   // play lone UI clicks without stalling
        private const val UNDERRUN_REPRIME_MS = 140L      // re-arm pre-buffer after long gap
        private const val MAX_PENDING_PCM_BYTES = BYTES_PER_MS * 200
        private const val TARGET_PENDING_PCM_BYTES = BYTES_PER_MS * 60
    }

    private data class QueuedPacket(val data: ByteArray, val enqueuedMs: Long)

    private val running = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val queueLock = Object()
    private val inputQueue = ArrayDeque<QueuedPacket>()
    private val pcmQueue = ArrayDeque<ByteArray>()
    private var pcmHeadOffset = 0
    private var pcmQueuedBytes = 0

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var workerThread: Thread? = null
    private var lastConfig: ByteArray? = null

    fun setMuted(value: Boolean) {
        muted.set(value)
        try {
            track?.setVolume(if (value) 0f else 1f)
        } catch (_: Throwable) {
        }
    }

    fun isMuted(): Boolean = muted.get()

    private fun parsePreSkipNs(opusHead: ByteArray): Long {
        if (opusHead.size < 12) return 0L
        val preSkipSamples = ((opusHead[11].toInt() and 0xFF) shl 8) or (opusHead[10].toInt() and 0xFF)
        return (preSkipSamples.toLong() * 1_000_000_000L) / SAMPLE_RATE.toLong()
    }

    fun configure(opusHead: ByteArray) {
        if (running.get() && lastConfig != null && Arrays.equals(lastConfig, opusHead)) {
            return
        }
        lastConfig = opusHead.copyOf()
        stopInternal()
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BYTES_PER_MS * 40)
            val trackBufBytes = maxOf(minBuf * 3, BYTES_PER_MS * 160)

            val audioTrackBuilder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(trackBufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioTrackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val newTrack = audioTrackBuilder.build()
            newTrack.setVolume(if (muted.get()) 0f else 1f)
            newTrack.play()

            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNEL_COUNT)
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(opusHead.copyOf()))
            // Required by Android Opus MediaCodec: pre-skip (ns) and seek pre-roll (ns) as 64-bit LE
            fmt.setByteBuffer(
                "csd-1",
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(parsePreSkipNs(opusHead))
                    .also { it.flip() }
            )
            fmt.setByteBuffer(
                "csd-2",
                ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(80_000_000L)
                    .also { it.flip() }
            )

            val newCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            newCodec.configure(fmt, null, null, 0)
            newCodec.start()

            track = newTrack
            codec = newCodec
            synchronized(queueLock) {
                inputQueue.clear()
            }
            clearPcmQueue()
            running.set(true)

            workerThread = Thread({ decodeLoop(newCodec, newTrack) }, "OpusAudioPlayer").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            Log.w("OpusAudioPlayer", "Failed to configure Opus audio decoder: ${t.message}")
            stopInternal()
        }
    }

    fun enqueuePacket(data: ByteArray) {
        if (!running.get()) {
            val cfg = lastConfig
            if (cfg != null) {
                configure(cfg)
            } else {
                return
            }
        }
        val now = SystemClock.elapsedRealtime()
        synchronized(queueLock) {
            if (inputQueue.size >= MAX_QUEUED_PACKETS) {
                // Anti-drift: shed oldest frames back to ~60 ms target depth
                while (inputQueue.size >= TARGET_PACKETS_AFTER_TRIM) {
                    inputQueue.pollFirst()
                }
            }
            inputQueue.addLast(QueuedPacket(data, now))
            queueLock.notifyAll()
        }
    }

    private fun clearPcmQueue() {
        pcmQueue.clear()
        pcmHeadOffset = 0
        pcmQueuedBytes = 0
    }

    private fun appendPcm(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        pcmQueue.addLast(pcm)
        pcmQueuedBytes += pcm.size
        // Anti-drift guard on decoded PCM backlog too (keep frame-aligned chunks)
        if (pcmQueuedBytes > MAX_PENDING_PCM_BYTES) {
            while (pcmQueuedBytes > TARGET_PENDING_PCM_BYTES && pcmQueue.size > 1) {
                val dropped = pcmQueue.pollFirst() ?: break
                val droppedLen = dropped.size - pcmHeadOffset
                pcmQueuedBytes = (pcmQueuedBytes - droppedLen).coerceAtLeast(0)
                pcmHeadOffset = 0
            }
        }
    }

    private fun flushPcm(at: AudioTrack): Boolean {
        while (pcmQueue.isNotEmpty() && running.get()) {
            val head = pcmQueue.peekFirst() ?: break
            val remaining = head.size - pcmHeadOffset
            if (remaining <= 0) {
                pcmQueue.pollFirst()
                pcmHeadOffset = 0
                continue
            }
            if (muted.get()) {
                pcmQueue.pollFirst()
                pcmQueuedBytes = (pcmQueuedBytes - remaining).coerceAtLeast(0)
                pcmHeadOffset = 0
                continue
            }
            val written = at.write(head, pcmHeadOffset, remaining, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                throw IllegalStateException("AudioTrack.write failed: $written")
            }
            if (written == 0) {
                return false // track buffer temporarily full; retain remainder for next pass
            }
            pcmQueuedBytes = (pcmQueuedBytes - written).coerceAtLeast(0)
            if (written < remaining) {
                pcmHeadOffset += written
                return false
            }
            pcmQueue.pollFirst()
            pcmHeadOffset = 0
        }
        return true
    }

    private fun decodeLoop(mc: MediaCodec, at: AudioTrack) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val info = MediaCodec.BufferInfo()
        var ptsUs = 0L
        var primed = false
        var lastHadDataMs = SystemClock.elapsedRealtime()

        while (running.get()) {
            try {
                // Always try draining buffered PCM first so partial non-blocking writes are never lost
                val pcmDrained = flushPcm(at)

                val packet: ByteArray? = synchronized(queueLock) {
                    if (inputQueue.isEmpty()) {
                        if (pcmQueue.isEmpty() && SystemClock.elapsedRealtime() - lastHadDataMs >= UNDERRUN_REPRIME_MS) {
                            primed = false
                        }
                        if (pcmQueue.isEmpty()) {
                            queueLock.wait(8L)
                        }
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (!primed && inputQueue.isNotEmpty()) {
                        val oldest = inputQueue.peekFirst()
                        if (inputQueue.size >= PREBUFFER_PACKETS ||
                            (oldest != null && now - oldest.enqueuedMs >= SINGLE_PACKET_FLUSH_MS)
                        ) {
                            primed = true
                        }
                    }
                    if (primed && pcmQueuedBytes < MAX_PENDING_PCM_BYTES && inputQueue.isNotEmpty()) {
                        lastHadDataMs = now
                        inputQueue.pollFirst()?.data
                    } else {
                        null
                    }
                }

                if (packet != null) {
                    val inIdx = mc.dequeueInputBuffer(4_000L)
                    if (inIdx >= 0) {
                        val inBuf = mc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(packet)
                            mc.queueInputBuffer(inIdx, 0, packet.size, ptsUs, 0)
                            ptsUs += 20_000L
                        }
                    }
                }

                while (running.get()) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0L)
                    when {
                        outIdx >= 0 -> {
                            val outBuf = mc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0 && !muted.get()) {
                                val pcm = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                outBuf.get(pcm)
                                appendPcm(pcm)
                            }
                            mc.releaseOutputBuffer(outIdx, false)
                        }
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        else -> break
                    }
                }

                val drainedAfter = flushPcm(at)
                if (!pcmDrained && !drainedAfter && running.get()) {
                    Thread.sleep(2L)
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w("OpusAudioPlayer", "Audio decode error: ${t.message}")
                break
            }
        }
    }

    private fun stopInternal() {
        running.set(false)
        synchronized(queueLock) {
            inputQueue.clear()
            queueLock.notifyAll()
        }
        workerThread?.interrupt()
        workerThread = null
        clearPcmQueue()
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            track?.pause()
            track?.flush()
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
    }

    fun release() {
        lastConfig = null
        stopInternal()
    }
}
