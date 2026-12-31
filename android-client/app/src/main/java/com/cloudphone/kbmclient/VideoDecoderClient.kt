package com.cloudphone.kbmclient

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency hardware H.264 Annex-B decoder streaming directly to Surface.
 *
 * Dual-socket mode (anti TCP Head-of-Line blocking):
 *   - videoWsUrlNoAudio (`/video?audio=0`) : 0x00 (P-frame), 0x01 (IDR keyframe)
 *   - audioWsUrl (`/audio`)                : 0x02 (Opus frame), 0x03 (OpusHead)
 * Auto-falls back to legacy multiplexed `/video?audio=1` if server lacks `/audio` (HTTP 404/405/501).
 */
class VideoDecoderClient(
    private val videoWsUrlNoAudio: String,
    private val audioWsUrl: String?,
    private val fallbackVideoWsUrl: String,
    private val targetFps: Int,
    private val httpClient: OkHttpClient,
    private val surface: Surface,
    private val audioPlayer: OpusAudioPlayer,
    private val listener: Listener,
) {
    interface Listener {
        fun onVideoSizeChanged(width: Int, height: Int)
        fun onFpsUpdated(fps: Int)
        fun onStreamStatus(status: String)
    }

    private data class VideoPacket(val isKey: Boolean, val data: ByteArray)

    companion object {
        private const val VIDEO_QUEUE_CAPACITY = 6
        private val UNSUPPORTED_AUDIO_CODES = setOf(400, 404, 405, 501)
    }

    private val running = AtomicBoolean(false)
    private val waitingForKey = AtomicBoolean(true)
    private val usingLegacyMux = AtomicBoolean(false)
    private val audioEverOpened = AtomicBoolean(false)
    private val videoQueue = LinkedBlockingQueue<VideoPacket>(VIDEO_QUEUE_CAPACITY)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var videoWs: WebSocket? = null
    @Volatile private var audioWs: WebSocket? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var decoderThread: Thread? = null
    private var videoReconnectTask: ScheduledFuture<*>? = null
    private var audioReconnectTask: ScheduledFuture<*>? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        decoderThread = Thread(::decoderLoop, "VideoDecoderClient").apply {
            isDaemon = true
            start()
        }
        if (audioWsUrl.isNullOrBlank()) {
            usingLegacyMux.set(true)
            openVideoSocket(fallbackVideoWsUrl)
        } else {
            openVideoSocket(videoWsUrlNoAudio)
            openAudioSocket(audioWsUrl)
        }
    }

    private fun switchToLegacyMux() {
        if (!running.get()) return
        if (!usingLegacyMux.compareAndSet(false, true)) return
        Log.i("VideoDecoderClient", "Server lacks /audio endpoint; falling back to muxed /video")
        audioReconnectTask?.cancel(false)
        videoReconnectTask?.cancel(false)
        val oldAudio = audioWs
        audioWs = null
        oldAudio?.close(1000, "fallback mux")
        val oldVideo = videoWs
        videoWs = null
        oldVideo?.close(1000, "fallback mux")
        videoQueue.clear()
        waitingForKey.set(true)
        openVideoSocket(fallbackVideoWsUrl)
    }

    private fun openVideoSocket(url: String) {
        if (!running.get()) return
        listener.onStreamStatus(
            if (usingLegacyMux.get()) "Connecting video (legacy mux)..." else "Connecting video..."
        )
        val req = Request.Builder().url(url).build()
        var current: WebSocket? = null
        current = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== videoWs) return
                waitingForKey.set(true)
                listener.onStreamStatus(
                    if (usingLegacyMux.get()) "Video connected (legacy mux)" else "Video connected (split audio)"
                )
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== videoWs || bytes.size <= 1) return
                val type = bytes[0].toInt() and 0xFF
                val payload = bytes.substring(1).toByteArray()
                when (type) {
                    3 -> if (usingLegacyMux.get()) audioPlayer.configure(payload)
                    2 -> if (usingLegacyMux.get()) audioPlayer.enqueuePacket(payload)
                    1 -> {
                        // Drain stale frames so decoder snaps straight to fresh IDR
                        videoQueue.clear()
                        waitingForKey.set(false)
                        videoQueue.offer(VideoPacket(true, payload))
                    }
                    0 -> {
                        if (waitingForKey.get()) return
                        if (!videoQueue.offer(VideoPacket(false, payload))) {
                            // Strict GOP integrity: never decode deltas after any backlog drop
                            videoQueue.clear()
                            waitingForKey.set(true)
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== videoWs) return
                waitingForKey.set(true)
                listener.onStreamStatus("Video closed ($code)")
                scheduleVideoReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== videoWs) return
                waitingForKey.set(true)
                listener.onStreamStatus("Video reconnecting...")
                scheduleVideoReconnect()
            }
        })
        videoWs = current
    }

    private fun openAudioSocket(url: String) {
        if (!running.get() || usingLegacyMux.get()) return
        val req = Request.Builder().url(url).build()
        var current: WebSocket? = null
        current = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== audioWs) return
                audioEverOpened.set(true)
                listener.onStreamStatus("Video + Audio connected")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== audioWs || bytes.size <= 1) return
                val type = bytes[0].toInt() and 0xFF
                val payload = bytes.substring(1).toByteArray()
                when (type) {
                    3 -> audioPlayer.configure(payload)
                    2 -> audioPlayer.enqueuePacket(payload)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== audioWs || usingLegacyMux.get()) return
                scheduleAudioReconnect(url)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== audioWs || usingLegacyMux.get()) return
                val httpCode = response?.code
                if (!audioEverOpened.get() && httpCode != null && httpCode in UNSUPPORTED_AUDIO_CODES) {
                    switchToLegacyMux()
                    return
                }
                scheduleAudioReconnect(url)
            }
        })
        audioWs = current
    }

    private fun scheduleVideoReconnect() {
        if (!running.get()) return
        videoReconnectTask?.cancel(false)
        videoReconnectTask = scheduler.schedule({
            if (!running.get()) return@schedule
            val targetUrl = if (usingLegacyMux.get()) fallbackVideoWsUrl else videoWsUrlNoAudio
            openVideoSocket(targetUrl)
        }, 1200L, TimeUnit.MILLISECONDS)
    }

    private fun scheduleAudioReconnect(url: String) {
        if (!running.get() || usingLegacyMux.get()) return
        audioReconnectTask?.cancel(false)
        audioReconnectTask = scheduler.schedule({
            if (running.get() && !usingLegacyMux.get()) openAudioSocket(url)
        }, 1200L, TimeUnit.MILLISECONDS)
    }

    private fun extractSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        val starts = mutableListOf<Pair<Int, Int>>() // (nalStart, nalLenStart)
        var i = 0
        while (i + 3 < annexB.size) {
            if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0) {
                if (annexB[i + 2].toInt() == 1) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                }
                if (i + 4 < annexB.size && annexB[i + 2].toInt() == 0 && annexB[i + 3].toInt() == 1) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (idx in starts.indices) {
            val (startCodePos, bodyPos) = starts[idx]
            val endPos = if (idx + 1 < starts.size) starts[idx + 1].first else annexB.size
            if (bodyPos >= endPos) continue
            val nalType = annexB[bodyPos].toInt() and 0x1F
            if (nalType == 7) {
                sps = annexB.copyOfRange(startCodePos, endPos)
            } else if (nalType == 8) {
                pps = annexB.copyOfRange(startCodePos, endPos)
            }
        }
        return sps to pps
    }

    private fun buildDecoderFormat(sps: ByteArray?, pps: ByteArray?, withVendorHints: Boolean): MediaFormat {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        if (sps != null) format.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
        if (pps != null) format.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        format.setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime priority hint
        if (withVendorHints) {
            // Best-effort SoC fast-path hints (fallback safely if any OEM rejects them)
            format.setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(targetFps, 120))
            format.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
            format.setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            format.setInteger("vendor.low-latency.enable", 1)
            format.setInteger("vdec-lowlatency", 1)
        }
        return format
    }

    private fun configureDecoder(sps: ByteArray?, pps: ByteArray?): MediaCodec {
        releaseCodec()
        val tryHints = listOf(true, false)
        var lastError: Throwable? = null
        for (withHints in tryHints) {
            var mc: MediaCodec? = null
            try {
                mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val fmt = buildDecoderFormat(sps, pps, withHints)
                mc.configure(fmt, surface, null, 0)
                mc.start()
                codec = mc
                return mc
            } catch (t: Throwable) {
                lastError = t
                try {
                    mc?.release()
                } catch (_: Throwable) {
                }
                if (withHints) {
                    Log.w("VideoDecoderClient", "Vendor low-latency hints rejected (${t.message}); retrying base format")
                }
            }
        }
        throw lastError ?: IllegalStateException("Unable to configure H.264 decoder")
    }

    private fun decoderLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {
        }

        val info = MediaCodec.BufferInfo()
        var fpsFrames = 0
        var fpsWindowMs = SystemClock.elapsedRealtime()

        while (running.get()) {
            try {
                val pkt = videoQueue.poll(8L, TimeUnit.MILLISECONDS)
                var mc = codec
                if (pkt != null) {
                    if (pkt.isKey && mc == null) {
                        val (sps, pps) = extractSpsPps(pkt.data)
                        mc = configureDecoder(sps, pps)
                    } else if (mc == null) {
                        continue
                    }

                    val inIdx = mc.dequeueInputBuffer(4_000L)
                    if (inIdx >= 0) {
                        val inBuf = mc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            if (pkt.data.size > inBuf.capacity()) {
                                waitingForKey.set(true)
                                mc.queueInputBuffer(inIdx, 0, 0, 0L, 0)
                            } else {
                                inBuf.put(pkt.data)
                                val flags = if (pkt.isKey) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                mc.queueInputBuffer(
                                    inIdx,
                                    0,
                                    pkt.data.size,
                                    SystemClock.elapsedRealtimeNanos() / 1000L,
                                    flags
                                )
                            }
                        }
                    } else if (!pkt.isKey) {
                        // Input stalled -> drop deltas until next IDR
                        waitingForKey.set(true)
                    }
                }

                mc = codec ?: continue
                // Drain all ready outputs and render only the newest frame to minimize display lag
                var latestOutIdx = -1
                while (running.get()) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0L)
                    when {
                        outIdx >= 0 -> {
                            if (latestOutIdx >= 0) {
                                mc.releaseOutputBuffer(latestOutIdx, false)
                            }
                            latestOutIdx = outIdx
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = mc.outputFormat
                            val hasCrop = outFmt.containsKey("crop-right") && outFmt.containsKey("crop-left") &&
                                outFmt.containsKey("crop-bottom") && outFmt.containsKey("crop-top")
                            val w = if (hasCrop) {
                                outFmt.getInteger("crop-right") - outFmt.getInteger("crop-left") + 1
                            } else {
                                outFmt.getInteger(MediaFormat.KEY_WIDTH)
                            }
                            val h = if (hasCrop) {
                                outFmt.getInteger("crop-bottom") - outFmt.getInteger("crop-top") + 1
                            } else {
                                outFmt.getInteger(MediaFormat.KEY_HEIGHT)
                            }
                            if (w > 0 && h > 0) listener.onVideoSizeChanged(w, h)
                        }
                        else -> break
                    }
                }
                if (latestOutIdx >= 0) {
                    mc.releaseOutputBuffer(latestOutIdx, true)
                    fpsFrames++
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - fpsWindowMs
                    if (elapsed >= 1000L) {
                        val fps = ((fpsFrames * 1000L) / elapsed).toInt()
                        fpsFrames = 0
                        fpsWindowMs = now
                        listener.onFpsUpdated(fps)
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (t: Throwable) {
                Log.w("VideoDecoderClient", "Decoder reset after error: ${t.message}")
                waitingForKey.set(true)
                releaseCodec()
            }
        }
        releaseCodec()
    }

    private fun releaseCodec() {
        val mc = codec ?: return
        codec = null
        try {
            mc.stop()
        } catch (_: Throwable) {
        }
        try {
            mc.release()
        } catch (_: Throwable) {
        }
    }

    fun release() {
        running.set(false)
        videoReconnectTask?.cancel(false)
        audioReconnectTask?.cancel(false)
        val a = audioWs
        audioWs = null
        a?.close(1000, "video exit")
        val v = videoWs
        videoWs = null
        v?.close(1000, "video exit")
        decoderThread?.interrupt()
        decoderThread = null
        videoQueue.clear()
        releaseCodec()
        scheduler.shutdownNow()
    }
}
