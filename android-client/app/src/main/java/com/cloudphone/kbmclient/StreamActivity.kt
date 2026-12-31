package com.cloudphone.kbmclient

import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.cloudphone.kbmclient.databinding.ActivityStreamBinding
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class StreamActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityStreamBinding
    private lateinit var config: BridgeConfig
    private lateinit var inputController: KbmInputController
    private lateinit var audioPlayer: OpusAudioPlayer

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // streaming WebSockets
        .build()

    private var controlClient: ControlSocketClient? = null
    private var videoClient: VideoDecoderClient? = null
    private var hudExpanded = true
    private var surfaceReady = false
    private var activeProfileName = "silver-palace"
    private var activeProfileMode = "game"
    private val autoFadeDelayMs = 2000L

    private val hideHudRunnable = Runnable {
        binding.hudPill.animate()
            .alpha(0f)
            .setDuration(240L)
            .withEndAction { binding.hudPill.visibility = View.GONE }
            .start()
        binding.tvStreamBanner.animate()
            .alpha(0f)
            .setDuration(240L)
            .withEndAction { binding.tvStreamBanner.visibility = View.GONE }
            .start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityStreamBinding.inflate(layoutInflater)
        setContentView(binding.root)
        enterImmersiveMode()

        val httpUrl = intent.getStringExtra(MainActivity.EXTRA_HTTP_URL).orEmpty()
        val wsUrl = intent.getStringExtra(MainActivity.EXTRA_WS_URL).orEmpty()
        val token = intent.getStringExtra(MainActivity.EXTRA_TOKEN).orEmpty()
        val maxSize = intent.getIntExtra(MainActivity.EXTRA_PRESET_MAX_SIZE, 1280)
        val fps = intent.getIntExtra(MainActivity.EXTRA_PRESET_FPS, 30)
        val bitrate = intent.getIntExtra(MainActivity.EXTRA_PRESET_BITRATE, 4_500_000)
        val mouseSens = intent.getFloatExtra(MainActivity.EXTRA_MOUSE_SENS, 1.0f)
        activeProfileName = intent.getStringExtra(MainActivity.EXTRA_PROFILE) ?: "silver-palace"
        activeProfileMode = intent.getStringExtra(MainActivity.EXTRA_PROFILE_MODE) ?: "game"

        config = BridgeConfig(
            httpBaseUrl = httpUrl,
            wsBaseUrl = wsUrl,
            token = token,
            preset = VideoPreset("${maxSize}p", maxSize, fps, bitrate),
            mouseSensitivity = mouseSens,
            profile = activeProfileName,
            profileMode = activeProfileMode,
        )

        audioPlayer = OpusAudioPlayer()
        inputController = KbmInputController(
            sendJson = { json -> controlClient?.send(json) },
            onModeUiUpdate = { mode -> runOnUiThread { updateModeUi(mode) } },
            onLocalCursorUpdate = { nx, ny, visible ->
                binding.localCursor.updateCursor(nx, ny, visible)
            },
            initialMouseSens = mouseSens,
        )
        inputController.setDesktopPassthrough(activeProfileMode == "desktop_passthrough")
        inputController.start()

        setupHud()
        setupPointerCapture()
        binding.videoSurface.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            binding.localCursor.setVideoBounds(l.toFloat(), t.toFloat(), (r - l).toFloat(), (b - t).toFloat())
        }
        binding.videoSurface.holder.addCallback(this)

        controlClient = ControlSocketClient(
            wsUrl = config.controlWsUrl(),
            httpClient = httpClient,
            listener = object : ControlSocketClient.Listener {
                override fun onConnected() {
                    runOnUiThread {
                        binding.wsDot.setBackgroundColor(
                            ContextCompat.getColor(this@StreamActivity, R.color.accent_emerald)
                        )
                        inputController.setMouseSensitivity(config.mouseSensitivity)
                        if (activeProfileName.isNotBlank()) {
                            switchProfileAsync(activeProfileName, silent = true)
                        }
                    }
                }

                override fun onDisconnected(reason: String) {
                    runOnUiThread {
                        binding.wsDot.setBackgroundColor(
                            ContextCompat.getColor(this@StreamActivity, R.color.accent_red)
                        )
                        binding.tvPing.text = "-- ms"
                    }
                }

                override fun onKbmModeChanged(mode: String) {
                    inputController.syncRemoteMode(mode)
                }

                override fun onProfileChanged(profile: String) {
                    activeProfileName = profile
                    runOnUiThread {
                        binding.btnProfile.text = profile
                    }
                }

                override fun onProfileModeChanged(profileMode: String) {
                    activeProfileMode = profileMode
                    val isDesktop = (profileMode == "desktop_passthrough")
                    runOnUiThread {
                        inputController.setDesktopPassthrough(isDesktop)
                        updateModeUi(if (isDesktop) KbmInputController.MODE_FREE_CURSOR else inputController.modeName)
                    }
                }

                override fun onDaemonStatus(ok: Boolean) {
                    if (!ok) {
                        runOnUiThread {
                            binding.tvStreamBanner.text = "Android daemon disconnected"
                            binding.tvStreamBanner.visibility = View.VISIBLE
                        }
                    }
                }

                override fun onPingMs(rttMs: Long) {
                    runOnUiThread {
                        binding.tvPing.text = "${rttMs} ms"
                    }
                }
            }
        )
        controlClient?.connect()
        updateModeUi(
            if (activeProfileMode == "desktop_passthrough") {
                KbmInputController.MODE_FREE_CURSOR
            } else {
                KbmInputController.MODE_CAMERA_LOCK
            }
        )
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ctrl = WindowInsetsControllerCompat(window, binding.root)
        ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupHud() {
        binding.btnProfile.text = activeProfileName
        binding.hudRevealZone.setOnClickListener {
            showHudTemporarily()
        }
        binding.hudPill.setOnClickListener {
            showHudTemporarily()
        }
        binding.tvModeBadge.setOnClickListener {
            hudExpanded = !hudExpanded
            binding.hudDetails.visibility = if (hudExpanded) View.VISIBLE else View.GONE
            showHudTemporarily()
        }
        binding.btnMute.setOnClickListener {
            val nextMuted = !audioPlayer.isMuted()
            audioPlayer.setMuted(nextMuted)
            binding.btnMute.text = getString(if (nextMuted) R.string.btn_mute_off else R.string.btn_mute_on)
            binding.btnMute.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (nextMuted) R.color.accent_amber else R.color.accent_emerald
                )
            )
            showHudTemporarily()
            requestCaptureIfFocused()
        }
        binding.btnProfile.setOnClickListener {
            binding.hudPill.removeCallbacks(hideHudRunnable)
            binding.hudPill.alpha = 1f
            binding.hudPill.visibility = View.VISIBLE
            releasePointerCaptureSafe()
            showProfilePicker()
        }
        binding.btnLockPointer.setOnClickListener {
            showHudTemporarily()
            requestCaptureIfFocused()
        }
        binding.btnExit.setOnClickListener {
            finish()
        }
        showHudTemporarily()
    }

    private fun showHudTemporarily() {
        binding.hudPill.removeCallbacks(hideHudRunnable)
        binding.hudPill.animate().cancel()
        binding.tvStreamBanner.animate().cancel()
        binding.hudPill.alpha = 1f
        binding.hudPill.visibility = View.VISIBLE
        binding.hudPill.postDelayed(hideHudRunnable, autoFadeDelayMs)
    }

    private fun setupPointerCapture() {
        binding.videoSurface.isFocusable = true
        binding.videoSurface.isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            binding.videoSurface.setOnCapturedPointerListener { _, event ->
                inputController.handleCapturedPointerEvent(event)
            }
        }
        binding.videoSurface.setOnGenericMotionListener { _, event ->
            inputController.handleTouchOrHoverEvent(event)
        }
        binding.videoSurface.setOnClickListener {
            requestCaptureIfFocused()
        }
    }

    private fun requestCaptureIfFocused() {
        binding.videoSurface.requestFocus()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasWindowFocus()) {
            binding.videoSurface.requestPointerCapture()
            binding.btnLockPointer.visibility = View.GONE
        }
    }

    private fun releasePointerCaptureSafe() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (binding.videoSurface.hasPointerCapture()) {
                binding.videoSurface.releasePointerCapture()
            }
            binding.btnLockPointer.visibility = View.VISIBLE
        }
    }

    private fun updateModeUi(mode: String) {
        if (activeProfileMode == "desktop_passthrough") {
            binding.tvModeBadge.text = "DESKTOP"
            binding.tvModeBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_emerald))
            binding.tvStreamBanner.text = "POCKETNT DESKTOP • LMB/RMB/Wheel Native • Raw Keyboard (Ctrl/Alt/Shift)"
            binding.tvStreamBanner.animate().cancel()
            binding.tvStreamBanner.alpha = 1f
            binding.tvStreamBanner.visibility = View.VISIBLE
            showHudTemporarily()
            return
        }
        val isFree = mode == KbmInputController.MODE_FREE_CURSOR
        binding.tvModeBadge.text = getString(
            if (isFree) R.string.mode_free_cursor else R.string.mode_camera_lock
        )
        binding.tvModeBadge.setTextColor(
            ContextCompat.getColor(
                this,
                if (isFree) R.color.accent_amber else R.color.accent_cyan
            )
        )
        binding.tvStreamBanner.text = if (isFree) {
            "FREE CURSOR • LMB Click/Drag • Wheel Zoom • RMB Close X • Alt/~ Camera"
        } else {
            "CAMERA LOCK • Wheel Zoom • Alt/~ Free Cursor"
        }
        binding.tvStreamBanner.animate().cancel()
        binding.tvStreamBanner.alpha = 1f
        binding.tvStreamBanner.visibility = View.VISIBLE
        showHudTemporarily()
    }

    private fun adjustSurfaceAspect(videoWidth: Int, videoHeight: Int) {
        val parent = binding.rootStream
        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0 || videoWidth <= 0 || videoHeight <= 0) return

        val videoRatio = videoWidth.toFloat() / videoHeight.toFloat()
        val parentRatio = pw.toFloat() / ph.toFloat()
        val lp = binding.videoSurface.layoutParams as FrameLayout.LayoutParams
        if (videoRatio > parentRatio) {
            lp.width = pw
            lp.height = (pw / videoRatio).toInt()
        } else {
            lp.height = ph
            lp.width = (ph * videoRatio).toInt()
        }
        binding.videoSurface.layoutParams = lp
        binding.videoSurface.post {
            binding.localCursor.setVideoBounds(
                binding.videoSurface.left.toFloat(),
                binding.videoSurface.top.toFloat(),
                binding.videoSurface.width.toFloat(),
                binding.videoSurface.height.toFloat(),
            )
        }
    }

    private fun showProfilePicker() {
        Thread {
            try {
                val req = Request.Builder().url(config.profilesUrl()).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@Thread
                    val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("profiles") ?: return@Thread
                    val entries = mutableListOf<ProfileEntry>()
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        entries.add(
                            ProfileEntry(
                                name = obj.optString("name"),
                                game = obj.optString("game"),
                                active = obj.optBoolean("active", false),
                                mode = obj.optString("mode", "game"),
                            )
                        )
                    }
                    runOnUiThread {
                        if (isFinishing) return@runOnUiThread
                        val labels = entries.map { it.toString() }.toTypedArray()
                        val checked = entries.indexOfFirst { it.name == activeProfileName }.coerceAtLeast(0)
                        AlertDialog.Builder(this)
                            .setTitle("Switch Game Profile")
                            .setSingleChoiceItems(labels, checked) { dialog, idx ->
                                switchProfileAsync(entries[idx].name, silent = false)
                                dialog.dismiss()
                            }
                            .setOnDismissListener {
                                enterImmersiveMode()
                                requestCaptureIfFocused()
                            }
                            .show()
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread { requestCaptureIfFocused() }
            }
        }.start()
    }

    private fun switchProfileAsync(profileName: String, silent: Boolean) {
        Thread {
            try {
                val body = JSONObject().put("profile", profileName).toString()
                    .toRequestBody("application/json".toMediaType())
                val req = Request.Builder()
                    .url(config.switchProfileUrl())
                    .post(body)
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful && !silent) {
                        activeProfileName = profileName
                        runOnUiThread { binding.btnProfile.text = profileName }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (inputController.handleKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveMode()
            requestCaptureIfFocused()
        } else {
            inputController.releaseAll()
            binding.hudPill.removeCallbacks(hideHudRunnable)
            binding.hudPill.animate().cancel()
            binding.hudPill.alpha = 1f
            binding.hudPill.visibility = View.VISIBLE
            binding.btnLockPointer.visibility = View.VISIBLE
        }
    }

    override fun onPause() {
        inputController.releaseAll()
        releasePointerCaptureSafe()
        super.onPause()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        videoClient?.release()
        videoClient = VideoDecoderClient(
            videoWsUrlNoAudio = config.videoWsUrl(audio = false),
            audioWsUrl = config.audioWsUrl(),
            fallbackVideoWsUrl = config.videoWsUrl(audio = true),
            targetFps = config.preset.fps,
            httpClient = httpClient,
            surface = holder.surface,
            audioPlayer = audioPlayer,
            listener = object : VideoDecoderClient.Listener {
                override fun onVideoSizeChanged(width: Int, height: Int) {
                    runOnUiThread { adjustSurfaceAspect(width, height) }
                }

                override fun onFpsUpdated(fps: Int) {
                    runOnUiThread { binding.tvFps.text = "$fps FPS" }
                }

                override fun onStreamStatus(status: String) {
                    runOnUiThread {
                        binding.tvStreamBanner.text = status
                        binding.tvStreamBanner.visibility = View.VISIBLE
                    }
                }
            }
        )
        videoClient?.start()
        requestCaptureIfFocused()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        // Aspect ratio adjusts dynamically on MediaCodec INFO_OUTPUT_FORMAT_CHANGED
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        videoClient?.release()
        videoClient = null
    }

    override fun onDestroy() {
        binding.hudPill.removeCallbacks(hideHudRunnable)
        inputController.stop()
        videoClient?.release()
        videoClient = null
        audioPlayer.release()
        controlClient?.close()
        controlClient = null
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
