package com.cloudphone.kbmclient

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sign

/**
 * OTG Keyboard & Mouse controller using View.requestPointerCapture() (API 26+)
 * with:
 *   - 60Hz coalesced relative mouse deltas + subtle smoothing curve for Camera Lock
 *   - Zero-latency local normalized cursor (0..1 mapped to 16:9 video bounds) for Free Cursor
 *   - Smooth LMB hold-to-drag in Free Cursor (maps to TOUCH_DOWN/MOVE/UP)
 *   - Scroll wheel (AXIS_VSCROLL) coalesced into 2-finger pinch-to-zoom events
 *   - Anti key-repeat & bounce debounce for Alt / ~ mode toggles
 */
class KbmInputController(
    private val sendJson: (String) -> Unit,
    private val onModeUiUpdate: (String) -> Unit,
    private val onLocalCursorUpdate: (Float, Float, Boolean) -> Unit,
    initialMouseSens: Float = 1.0f,
) : InputController {

    companion object {
        const val MODE_CAMERA_LOCK = "camera_lock"
        const val MODE_FREE_CURSOR = "free_cursor"

        private const val FLUSH_INTERVAL_MS = 16L // ~60Hz cadence
        private const val MODE_TOGGLE_DEBOUNCE_MS = 220L
        private const val SCROLL_FLUSH_INTERVAL_MS = 96L
        private const val BASE_VIDEO_W = 1280f
        private const val BASE_VIDEO_H = 720f

        private val KEY_TO_CODE = mapOf(
            KeyEvent.KEYCODE_W to "KeyW",
            KeyEvent.KEYCODE_A to "KeyA",
            KeyEvent.KEYCODE_S to "KeyS",
            KeyEvent.KEYCODE_D to "KeyD",
            KeyEvent.KEYCODE_E to "KeyE",
            KeyEvent.KEYCODE_Q to "KeyQ",
            KeyEvent.KEYCODE_R to "KeyR",
            KeyEvent.KEYCODE_F to "KeyF",
            KeyEvent.KEYCODE_T to "KeyT",
            KeyEvent.KEYCODE_V to "KeyV",
            KeyEvent.KEYCODE_M to "KeyM",
            KeyEvent.KEYCODE_G to "KeyG",
            KeyEvent.KEYCODE_X to "KeyX",
            KeyEvent.KEYCODE_SPACE to "Space",
            KeyEvent.KEYCODE_SHIFT_LEFT to "ShiftLeft",
            KeyEvent.KEYCODE_SHIFT_RIGHT to "ShiftRight",
            KeyEvent.KEYCODE_1 to "Digit1",
            KeyEvent.KEYCODE_2 to "Digit2",
            KeyEvent.KEYCODE_3 to "Digit3",
            KeyEvent.KEYCODE_4 to "Digit4",
            KeyEvent.KEYCODE_TAB to "Tab",
            KeyEvent.KEYCODE_ESCAPE to "Escape",
            KeyEvent.KEYCODE_ENTER to "Enter",
            KeyEvent.KEYCODE_NUMPAD_ENTER to "Enter",
        )
    }

    @Volatile private var currentMode: String = MODE_CAMERA_LOCK
    @Volatile private var desktopPassthrough: Boolean = false
    @Volatile private var mouseSensitivity: Float = initialMouseSens.coerceIn(0.2f, 3.0f)

    private var wasdW = false
    private var wasdA = false
    private var wasdS = false
    private var wasdD = false

    private val pressedKeys = mutableSetOf<String>()
    private val rawPressedKeys = mutableSetOf<Int>()
    private val heldToggleKeys = mutableSetOf<Int>()
    private var lastModeToggleMs = 0L

    private var lastButtonState = 0
    private var freeLmbDown = false
    private var lastHoverX = Float.NaN
    private var lastHoverY = Float.NaN

    // Normalized cursor position mapped onto the active 16:9 video frame (0..1)
    private var cursorNormX = 0.5f
    private var cursorNormY = 0.5f

    // 60Hz coalesced accumulators
    private val deltaLock = Any()
    private var pendingCamDx = 0f
    private var pendingCamDy = 0f
    private var cursorDirty = false
    private var lastCursorSentMs = 0L
    private var pendingScrollDelta = 0f
    private var pendingHScrollDelta = 0f
    private var lastScrollSentMs = 0L

    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var flushTask: ScheduledFuture<*>? = null

    override val modeName: String
        get() = currentMode

    override fun start() {
        if (flushTask != null && flushTask?.isCancelled == false) return
        flushTask = scheduler.scheduleAtFixedRate(
            { flushCoalescedEvents() },
            FLUSH_INTERVAL_MS,
            FLUSH_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    override fun stop() {
        flushTask?.cancel(false)
        flushTask = null
        releaseAll()
        scheduler.shutdownNow()
    }

    override fun setMouseSensitivity(sensitivity: Float) {
        mouseSensitivity = sensitivity.coerceIn(0.2f, 3.0f)
        sendJson(
            JSONObject()
                .put("type", "kbm_sens")
                .put("sens", mouseSensitivity.toDouble())
                .toString()
        )
    }

    override fun setDesktopPassthrough(enabled: Boolean) {
        if (desktopPassthrough == enabled) {
            if (enabled && currentMode != MODE_FREE_CURSOR) {
                currentMode = MODE_FREE_CURSOR
                onLocalCursorUpdate(cursorNormX, cursorNormY, true)
                onModeUiUpdate(MODE_FREE_CURSOR)
            }
            return
        }
        releaseKeysOnly()
        freeLmbDown = false
        synchronized(deltaLock) {
            pendingCamDx = 0f
            pendingCamDy = 0f
            cursorDirty = false
            pendingScrollDelta = 0f
            pendingHScrollDelta = 0f
        }
        desktopPassthrough = enabled
        currentMode = if (enabled) MODE_FREE_CURSOR else MODE_CAMERA_LOCK
        onLocalCursorUpdate(cursorNormX, cursorNormY, enabled)
        if (enabled) {
            sendCursorMoveNow(cursorNormX, cursorNormY)
        }
        onModeUiUpdate(currentMode)
    }

    override fun syncRemoteMode(mode: String) {
        if (desktopPassthrough) {
            currentMode = MODE_FREE_CURSOR
            onLocalCursorUpdate(cursorNormX, cursorNormY, true)
            onModeUiUpdate(MODE_FREE_CURSOR)
            return
        }
        if (mode == MODE_CAMERA_LOCK || mode == MODE_FREE_CURSOR) {
            if (mode == currentMode) return
            currentMode = mode
            synchronized(deltaLock) {
                pendingCamDx = 0f
                pendingCamDy = 0f
                cursorDirty = false
            }
            onLocalCursorUpdate(cursorNormX, cursorNormY, mode == MODE_FREE_CURSOR)
            onModeUiUpdate(mode)
        }
    }

    override fun toggleMode() {
        if (desktopPassthrough) {
            // Desktop passthrough always stays in native free_cursor mode
            onModeUiUpdate(MODE_FREE_CURSOR)
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastModeToggleMs < MODE_TOGGLE_DEBOUNCE_MS) return
        lastModeToggleMs = now

        releaseKeysOnly()
        freeLmbDown = false
        synchronized(deltaLock) {
            pendingCamDx = 0f
            pendingCamDy = 0f
            cursorDirty = false
        }
        currentMode = if (currentMode == MODE_CAMERA_LOCK) MODE_FREE_CURSOR else MODE_CAMERA_LOCK
        val isFree = currentMode == MODE_FREE_CURSOR
        onLocalCursorUpdate(cursorNormX, cursorNormY, isFree)
        sendJson(
            JSONObject()
                .put("type", "kbm_mode")
                .put("mode", currentMode)
                .put("hide_remote_cursor", true)
                .toString()
        )
        if (isFree) {
            sendCursorMoveNow(cursorNormX, cursorNormY)
        }
        onModeUiUpdate(currentMode)
    }

    private fun isMouseSource(source: Int): Boolean {
        return (source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
    }

    private fun smoothCurve(delta: Float): Float {
        if (delta == 0f) return 0f
        // Mild exponent for smooth fine-aiming without feeling floaty or sluggish
        val mag = abs(delta).coerceAtMost(240f)
        val curved = mag.toDouble().pow(1.06).toFloat()
        return sign(delta) * curved
    }

    private fun flushCoalescedEvents() {
        val camDx: Float
        val camDy: Float
        val sendCursor: Boolean
        val cx: Float
        val cy: Float
        val scrollToSend: Float
        val hScrollToSend: Float
        val now = SystemClock.elapsedRealtime()

        synchronized(deltaLock) {
            camDx = pendingCamDx
            camDy = pendingCamDy
            pendingCamDx = 0f
            pendingCamDy = 0f

            sendCursor = cursorDirty && currentMode == MODE_FREE_CURSOR
            cursorDirty = false
            cx = cursorNormX
            cy = cursorNormY

            val hasScroll = pendingScrollDelta != 0f || pendingHScrollDelta != 0f
            val scrollInterval = if (desktopPassthrough) 16L else SCROLL_FLUSH_INTERVAL_MS
            if (hasScroll && now - lastScrollSentMs >= scrollInterval) {
                scrollToSend = pendingScrollDelta
                hScrollToSend = pendingHScrollDelta
                pendingScrollDelta = 0f
                pendingHScrollDelta = 0f
                lastScrollSentMs = now
            } else {
                scrollToSend = 0f
                hScrollToSend = 0f
            }
        }

        if (!desktopPassthrough && currentMode == MODE_CAMERA_LOCK && (camDx != 0f || camDy != 0f)) {
            sendJson(
                JSONObject()
                    .put("type", "kbm_mouse_delta")
                    .put("dx", smoothCurve(camDx).toDouble())
                    .put("dy", smoothCurve(camDy).toDouble())
                    .toString()
            )
        }
        if (sendCursor) {
            synchronized(deltaLock) {
                lastCursorSentMs = now
            }
            sendCursorMoveNow(cx, cy)
        }
        if (scrollToSend != 0f || hScrollToSend != 0f) {
            val sx = if (currentMode == MODE_FREE_CURSOR) cx else 0.5f
            val sy = if (currentMode == MODE_FREE_CURSOR) cy else 0.5f
            sendJson(
                JSONObject()
                    .put("type", "kbm_scroll")
                    .put("delta", scrollToSend.toDouble())
                    .put("hdelta", hScrollToSend.toDouble())
                    .put("x", sx.toDouble())
                    .put("y", sy.toDouble())
                    .put("normalized", true)
                    .toString()
            )
        }
    }

    private fun sendCursorMoveNow(nx: Float, ny: Float) {
        sendJson(
            JSONObject()
                .put("type", "kbm_cursor")
                .put("action", "move")
                .put("x", nx.toDouble())
                .put("y", ny.toDouble())
                .put("normalized", true)
                .put("hide_remote_cursor", true)
                .toString()
        )
    }

    override fun handleKeyEvent(event: KeyEvent): Boolean {
        // Prevent Android mouse right-click / side button from hijacking Back navigation
        if (event.keyCode == KeyEvent.KEYCODE_BACK && isMouseSource(event.source)) {
            val action = if (event.action == KeyEvent.ACTION_DOWN) "down" else "up"
            if (event.repeatCount == 0 && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
                sendMouseButton("MouseRight", action)
            }
            return true
        }

        val isDown = event.action == KeyEvent.ACTION_DOWN
        val isUp = event.action == KeyEvent.ACTION_UP
        if (!isDown && !isUp) return false

        // Desktop Passthrough (PocketNT / Windows 11): forward ALL raw keys with metaState
        // (including WASD, Ctrl/Alt/Shift combos, arrows, Backspace, Enter, Tab, Esc, ~)
        if (desktopPassthrough) {
            val kc = event.keyCode
            if (kc == KeyEvent.KEYCODE_VOLUME_UP ||
                kc == KeyEvent.KEYCODE_VOLUME_DOWN ||
                kc == KeyEvent.KEYCODE_VOLUME_MUTE ||
                kc == KeyEvent.KEYCODE_POWER
            ) {
                return false
            }
            if (isDown) {
                rawPressedKeys.add(kc)
            } else {
                rawPressedKeys.remove(kc)
            }
            sendJson(
                JSONObject()
                    .put("type", "kbm_raw_key")
                    .put("keyCode", kc)
                    .put("action", if (isDown) "down" else "up")
                    .put("metaState", event.metaState)
                    .put("repeat", event.repeatCount)
                    .toString()
            )
            return true
        }

        // Alt / ~ toggles Camera Lock <-> Free Cursor (strict anti key-repeat)
        if (event.keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            event.keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
            event.keyCode == KeyEvent.KEYCODE_GRAVE
        ) {
            if (isDown) {
                if (event.repeatCount == 0 && heldToggleKeys.add(event.keyCode)) {
                    toggleMode()
                }
            } else {
                heldToggleKeys.remove(event.keyCode)
            }
            return true
        }

        val code = KEY_TO_CODE[event.keyCode] ?: return false
        if (isDown && event.repeatCount > 0) return true

        // Handle WASD movement vector
        if (code == "KeyW" || code == "KeyA" || code == "KeyS" || code == "KeyD") {
            val changed = when (code) {
                "KeyW" -> (wasdW != isDown).also { wasdW = isDown }
                "KeyA" -> (wasdA != isDown).also { wasdA = isDown }
                "KeyS" -> (wasdS != isDown).also { wasdS = isDown }
                else -> (wasdD != isDown).also { wasdD = isDown }
            }
            if (changed) {
                sendWasd()
            }
            return true
        }

        if (isDown) {
            if (pressedKeys.add(code)) {
                sendKey(code, "down")
            }
        } else {
            if (pressedKeys.remove(code)) {
                sendKey(code, "up")
            }
        }
        return true
    }

    override fun handleCapturedPointerEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_HOVER_MOVE -> {
                val dx = readRelativeX(event)
                val dy = readRelativeY(event)
                if (dx != 0f || dy != 0f) {
                    enqueuePointerDelta(dx, dy)
                }
                syncButtonBitmask(event.buttonState)
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                handleActionButton(event.actionButton, down = true)
                lastButtonState = event.buttonState
                return true
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                handleActionButton(event.actionButton, down = false)
                lastButtonState = event.buttonState
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                val btnState = event.buttonState
                if (btnState != 0) {
                    syncButtonBitmask(btnState)
                } else {
                    sendMouseButton("MouseLeft", "down")
                }
                return true
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> {
                if (lastButtonState != 0 || event.buttonState != 0) {
                    syncButtonBitmask(0)
                } else {
                    sendMouseButton("MouseLeft", "up")
                }
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val hscroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (vscroll != 0f || hscroll != 0f) {
                    synchronized(deltaLock) {
                        pendingScrollDelta += vscroll
                        pendingHScrollDelta += hscroll
                    }
                }
                return true
            }
        }
        return false
    }

    override fun handleTouchOrHoverEvent(event: MotionEvent): Boolean {
        if (!isMouseSource(event.source)) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_MOVE -> {
                val relX = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
                val relY = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
                val dx: Float
                val dy: Float
                if (relX != 0f || relY != 0f) {
                    dx = relX
                    dy = relY
                } else if (!lastHoverX.isNaN() && !lastHoverY.isNaN()) {
                    dx = event.x - lastHoverX
                    dy = event.y - lastHoverY
                } else {
                    dx = 0f
                    dy = 0f
                }
                lastHoverX = event.x
                lastHoverY = event.y
                if (dx != 0f || dy != 0f) {
                    enqueuePointerDelta(dx, dy)
                }
                syncButtonBitmask(event.buttonState)
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS -> {
                handleActionButton(event.actionButton, down = true)
                lastButtonState = event.buttonState
                return true
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> {
                handleActionButton(event.actionButton, down = false)
                lastButtonState = event.buttonState
                return true
            }
            MotionEvent.ACTION_SCROLL -> {
                val vscroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val hscroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (vscroll != 0f || hscroll != 0f) {
                    synchronized(deltaLock) {
                        pendingScrollDelta += vscroll
                        pendingHScrollDelta += hscroll
                    }
                }
                return true
            }
        }
        return false
    }

    private fun readRelativeX(event: MotionEvent): Float {
        return if ((event.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE) {
            event.x
        } else {
            val rel = event.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            if (rel != 0f) rel else event.x
        }
    }

    private fun readRelativeY(event: MotionEvent): Float {
        return if ((event.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE) {
            event.y
        } else {
            val rel = event.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
            if (rel != 0f) rel else event.y
        }
    }

    private fun enqueuePointerDelta(rawDx: Float, rawDy: Float) {
        val dx = rawDx * mouseSensitivity
        val dy = rawDy * mouseSensitivity
        if (currentMode == MODE_FREE_CURSOR) {
            val nx: Float
            val ny: Float
            val sendImmediate: Boolean
            val now = SystemClock.elapsedRealtime()
            synchronized(deltaLock) {
                cursorNormX = (cursorNormX + dx / BASE_VIDEO_W).coerceIn(0f, 1f)
                cursorNormY = (cursorNormY + dy / BASE_VIDEO_H).coerceIn(0f, 1f)
                nx = cursorNormX
                ny = cursorNormY
                if (!cursorDirty && now - lastCursorSentMs >= FLUSH_INTERVAL_MS) {
                    // Leading-edge flush: first move after idle leaves immediately (0ms extra wait)
                    lastCursorSentMs = now
                    cursorDirty = false
                    sendImmediate = true
                } else {
                    cursorDirty = true
                    sendImmediate = false
                }
            }
            // Instant 0ms local arrow update on phone display
            onLocalCursorUpdate(nx, ny, true)
            if (sendImmediate && !scheduler.isShutdown) {
                try {
                    scheduler.execute { sendCursorMoveNow(nx, ny) }
                } catch (_: Throwable) {
                }
            }
        } else {
            synchronized(deltaLock) {
                pendingCamDx += dx
                pendingCamDy += dy
            }
        }
    }

    private fun handleActionButton(button: Int, down: Boolean) {
        val action = if (down) "down" else "up"
        when (button) {
            MotionEvent.BUTTON_PRIMARY -> sendMouseButton("MouseLeft", action)
            MotionEvent.BUTTON_SECONDARY -> sendMouseButton("MouseRight", action)
            MotionEvent.BUTTON_TERTIARY -> sendMouseButton("MouseMiddle", action)
            MotionEvent.BUTTON_BACK -> sendMouseButton("MouseBack", action)
            MotionEvent.BUTTON_FORWARD -> sendMouseButton("MouseForward", action)
        }
    }

    private fun syncButtonBitmask(newState: Int) {
        val diff = newState xor lastButtonState
        if (diff == 0) return
        if ((diff and MotionEvent.BUTTON_PRIMARY) != 0) {
            sendMouseButton("MouseLeft", if ((newState and MotionEvent.BUTTON_PRIMARY) != 0) "down" else "up")
        }
        if ((diff and MotionEvent.BUTTON_SECONDARY) != 0) {
            sendMouseButton("MouseRight", if ((newState and MotionEvent.BUTTON_SECONDARY) != 0) "down" else "up")
        }
        if ((diff and MotionEvent.BUTTON_TERTIARY) != 0) {
            sendMouseButton("MouseMiddle", if ((newState and MotionEvent.BUTTON_TERTIARY) != 0) "down" else "up")
        }
        if ((diff and MotionEvent.BUTTON_BACK) != 0) {
            sendMouseButton("MouseBack", if ((newState and MotionEvent.BUTTON_BACK) != 0) "down" else "up")
        }
        if ((diff and MotionEvent.BUTTON_FORWARD) != 0) {
            sendMouseButton("MouseForward", if ((newState and MotionEvent.BUTTON_FORWARD) != 0) "down" else "up")
        }
        lastButtonState = newState
    }

    private fun sendMouseButton(code: String, action: String) {
        if (currentMode == MODE_FREE_CURSOR) {
            val btn = when (code) {
                "MouseLeft" -> "left"
                "MouseRight" -> "right"
                "MouseMiddle" -> "middle"
                else -> return
            }
            val nx: Float
            val ny: Float
            synchronized(deltaLock) {
                cursorDirty = false
                if (btn == "middle" && action == "down") {
                    cursorNormX = 0.5f
                    cursorNormY = 0.5f
                }
                nx = cursorNormX
                ny = cursorNormY
            }
            if (btn == "left") {
                freeLmbDown = (action == "down")
            } else if (btn == "middle" && action == "down" && !desktopPassthrough) {
                onLocalCursorUpdate(nx, ny, true)
            }
            sendJson(
                JSONObject()
                    .put("type", "kbm_cursor")
                    .put("action", action)
                    .put("button", btn)
                    .put("x", nx.toDouble())
                    .put("y", ny.toDouble())
                    .put("normalized", true)
                    .put("hide_remote_cursor", true)
                    .toString()
            )
        } else {
            sendKey(code, action)
        }
    }

    private fun sendWasd() {
        sendJson(
            JSONObject()
                .put("type", "kbm_wasd")
                .put("w", wasdW)
                .put("a", wasdA)
                .put("s", wasdS)
                .put("d", wasdD)
                .toString()
        )
    }

    private fun sendKey(code: String, action: String) {
        sendJson(
            JSONObject()
                .put("type", "kbm_key")
                .put("code", code)
                .put("action", action)
                .toString()
        )
    }

    private fun releaseKeysOnly() {
        if (wasdW || wasdA || wasdS || wasdD) {
            wasdW = false
            wasdA = false
            wasdS = false
            wasdD = false
            sendWasd()
        }
        val toRelease = pressedKeys.toList()
        pressedKeys.clear()
        for (code in toRelease) {
            sendKey(code, "up")
        }
        val rawToRelease = rawPressedKeys.toList()
        rawPressedKeys.clear()
        for (kc in rawToRelease) {
            sendJson(
                JSONObject()
                    .put("type", "kbm_raw_key")
                    .put("keyCode", kc)
                    .put("action", "up")
                    .put("metaState", 0)
                    .put("repeat", 0)
                    .toString()
            )
        }
        if (lastButtonState != 0 || freeLmbDown) {
            freeLmbDown = false
            lastButtonState = 0
        }
    }

    override fun releaseAll() {
        lastHoverX = Float.NaN
        lastHoverY = Float.NaN
        heldToggleKeys.clear()
        synchronized(deltaLock) {
            pendingCamDx = 0f
            pendingCamDy = 0f
            cursorDirty = false
            pendingScrollDelta = 0f
            pendingHScrollDelta = 0f
        }
        releaseKeysOnly()
        onLocalCursorUpdate(cursorNormX, cursorNormY, desktopPassthrough)
        sendJson(JSONObject().put("type", "reset").toString())
    }
}
