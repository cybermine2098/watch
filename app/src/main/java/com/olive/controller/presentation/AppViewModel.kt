package com.olive.controller.presentation

import android.app.Application
import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import com.olive.controller.service.BleClient
import com.olive.controller.service.HeartRateMonitor
import com.olive.controller.service.TiltSensor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

enum class Tab { CALIBRATION, AMBIENT, CONTROL, RESET }

/**
 * Calibration walks each axis through center, min edge, max edge (6 jog steps). [dir]/[point] are what the tap
 * sends to the device. min is the negative side (left / down), max the positive side (right / up).
 */
enum class CalStep(val title: String = "", val dir: Int = -1, val point: String = "") {
    IDLE,
    X_CENTER("1/6 · L/R center", BleClient.CAL_LEFT_RIGHT, "center"),
    X_MIN("2/6 · Left edge", BleClient.CAL_LEFT_RIGHT, "min"),
    X_MAX("3/6 · Right edge", BleClient.CAL_LEFT_RIGHT, "max"),
    Y_CENTER("4/6 · U/D center", BleClient.CAL_UP_DOWN, "center"),
    Y_MIN("5/6 · Bottom edge", BleClient.CAL_UP_DOWN, "min"),
    Y_MAX("6/6 · Top edge", BleClient.CAL_UP_DOWN, "max"),
    DONE;

    /** True for the six steps where the crown jogs a motor. */
    val isJog: Boolean get() = dir != -1
    val next: CalStep get() = values()[ordinal + 1]
}

data class AppUiState(
    val tab: Tab = Tab.CONTROL,
    // control
    val streaming: Boolean = false,
    val x: Float = 0f,
    val y: Float = 0f,
    val lastError: String? = null,
    val consecutiveFailures: Int = 0,
    // calibration
    val calStep: CalStep = CalStep.IDLE,
    val calValue: Float = 0f, // jog position in motor steps from the current center
    // ambient
    val ambientEnabled: Boolean = false,
    val heartRate: Int? = null,
    // reset
    val resetSent: Boolean = false,
) {
    val calibrating: Boolean get() = calStep.isJog

    /** The panel should stay lit (dimmed) while something needs the phone-side loop to keep running. */
    val keepAwake: Boolean get() = streaming || ambientEnabled
}

/**
 * Holds UI state and the command logic. It deliberately owns NO coroutine scope: every loop
 * ([runStreaming], [runJogKeepalive], [runHeartRate], [runConnectionWatch]) is a suspend function that
 * the activity runs under repeatOnLifecycle(STARTED), so nothing keeps working once the app is not visible.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _state =
        MutableStateFlow(AppUiState(ambientEnabled = prefs.getBoolean(PREF_AMBIENT, false)))
    val state: StateFlow<AppUiState> = _state.asStateFlow()

    // ---- tabs ----

    /** Move [step] tabs around the loop. Returns false if blocked (calibration in progress). */
    fun switchTab(step: Int): Boolean {
        val s = _state.value
        if (s.calibrating || s.calStep == CalStep.DONE) return false
        val all = Tab.entries
        val next = all[Math.floorMod(s.tab.ordinal + step, all.size)]
        if (next == s.tab) return false
        if (s.streaming) stopStreaming()
        _state.update { it.copy(tab = next, resetSent = false) }
        return true
    }

    // ---- taps / long-press ----

    fun onTap() {
        val s = _state.value
        when (s.tab) {
            Tab.CALIBRATION -> if (!s.ambientEnabled) calibrationTap()
            Tab.AMBIENT -> toggleAmbient()
            Tab.CONTROL -> if (!s.ambientEnabled) {
                if (s.streaming) stopStreaming() else startStreaming()
            }

            Tab.RESET -> if (!s.ambientEnabled) resetTap()
        }
    }

    // ---- reset ----

    private fun resetTap() {
        BleClient.sendReset()
            .onSuccess { _state.update { it.copy(resetSent = true, lastError = null) } }
            .onFailure { e ->
                _state.update { it.copy(lastError = e.message ?: "Send failed") }
            }
    }

    /** Called by the UI once the "reset sent" confirmation has been shown. */
    fun clearResetSent() {
        _state.update { it.copy(resetSent = false) }
    }

    fun onLongPress() {
        if (_state.value.calibrating) cancelCalibration()
    }

    // ---- control ----

    private fun startStreaming() {
        _state.update {
            it.copy(
                streaming = true,
                x = 0f,
                y = 0f,
                lastError = null,
                consecutiveFailures = 0
            )
        }
    }

    private fun stopStreaming() {
        _state.update {
            it.copy(
                streaming = false,
                x = 0f,
                y = 0f,
                lastError = null,
                consecutiveFailures = 0
            )
        }
        BleClient.sendCenter().onFailure { Log.w(TAG, "center failed: $it") }
    }

    /** Collects the streaming flag and runs the 10 Hz tilt loop while it is on. */
    suspend fun runStreaming(tilt: TiltSensor) {
        _state.map { it.streaming }.distinctUntilChanged().collectLatest { on ->
            if (on) streamTilt(tilt)
        }
    }

    private suspend fun streamTilt(tilt: TiltSensor) {
        if (!tilt.isAvailable) {
            _state.update { it.copy(lastError = "No tilt sensor", consecutiveFailures = 99) }
            return
        }
        tilt.start()
        try {
            while (!tilt.ready) delay(50.milliseconds)
            tilt.calibrate()
            coroutineScope {
                // Keep the on-screen numbers live even if a request is slow.
                launch {
                    while (isActive) {
                        val nx = tilt.x
                        val ny = tilt.y
                        // Round to the displayed precision so identical text never triggers a recomposition.
                        _state.update {
                            if (Math.round(it.x * 10) == Math.round(nx * 10) &&
                                Math.round(it.y * 10) == Math.round(ny * 10)
                            ) it else it.copy(x = nx, y = ny)
                        }
                        delay(500.milliseconds)
                    }
                }
                while (isActive) {
                    val tickStart = SystemClock.elapsedRealtime()
                    // Keep sending even when values are unchanged: the device failsafe stops the motors
                    // after ~1 s without a packet.
                    BleClient.sendPos(tilt.x, tilt.y).onSuccess {
                        if (_state.value.consecutiveFailures != 0) {
                            _state.update { it.copy(lastError = null, consecutiveFailures = 0) }
                        }
                    }.onFailure { e ->
                        Log.w(TAG, "send failed: $e")
                        _state.update {
                            it.copy(
                                lastError = e.message ?: e.javaClass.simpleName,
                                consecutiveFailures = it.consecutiveFailures + 1,
                            )
                        }
                    }
                    val elapsed = SystemClock.elapsedRealtime() - tickStart
                    delay((SEND_INTERVAL_MS - elapsed).coerceAtLeast(0).milliseconds)
                }
            }
        } finally {
            tilt.stop()
        }
    }

    // ---- calibration ----

    private fun calibrationTap() {
        val step = _state.value.calStep
        when {
            step == CalStep.IDLE -> {
                _state.update { it.copy(calStep = CalStep.X_CENTER, calValue = 0f) }
                sendJog()
            }

            step.isJog -> {
                BleClient.sendCalibrate(step.dir, step.point)
                    .onFailure { Log.w(TAG, "calibrate failed: $it") }
                // Each next step starts from the center again: calValue 0 sends the motor back there (no-op after a center step).
                _state.update { it.copy(calStep = step.next, calValue = 0f) }
                sendJog()
            }

            else -> Unit
        }
    }

    /** Crown detents while jogging: [steps] x [JOG_DETENT_STEPS]. */
    fun jog(steps: Int) {
        if (steps == 0 || !_state.value.calibrating) return
        _state.update {
            it.copy(
                calValue = it.calValue + steps * JOG_DETENT_STEPS
            )
        }
        sendJog()
    }

    private fun sendJog() {
        val s = _state.value
        val result = when {
            !s.calStep.isJog -> return
            s.calStep.dir == BleClient.CAL_LEFT_RIGHT -> BleClient.sendGoto(s.calValue / STEPS_PER_DEG, 0f)
            else -> BleClient.sendGoto(0f, s.calValue / STEPS_PER_DEG)
        }
        result.onFailure { Log.w(TAG, "jog send failed: $it") }
    }

    /** Called by the UI once the "done" confirmation has been shown. */
    fun finishCalibration() {
        if (_state.value.calStep != CalStep.DONE) return
        _state.update { it.copy(calStep = CalStep.IDLE, calValue = 0f) }
        BleClient.sendCenter()
    }

    private fun cancelCalibration() {
        _state.update { it.copy(calStep = CalStep.IDLE, calValue = 0f) }
        BleClient.sendCenter()
    }

    /** Re-sends the current jog target at 2 Hz so the device failsafe never trips mid-calibration. */
    suspend fun runJogKeepalive() {
        _state.map { it.calibrating }.distinctUntilChanged().collectLatest { on ->
            while (on) {
                delay(JOG_KEEPALIVE_MS.milliseconds)
                sendJog()
            }
        }
    }

    // ---- ambient ----

    private fun toggleAmbient() {
        val enable = !_state.value.ambientEnabled
        BleClient.sendAmbient(enable)
            .onSuccess {
                prefs.edit().putBoolean(PREF_AMBIENT, enable).apply()
                _state.update { it.copy(ambientEnabled = enable, lastError = null) }
            }
            .onFailure { e -> _state.update { it.copy(lastError = e.message ?: "Send failed") } }
    }

    // ---- connection / lifecycle ----

    /**
     * On connect, re-sync ambient only when it is known to be ON (never push an implicit "off");
     * on disconnect, drop local streaming/calibration since the device can no longer hear us.
     */
    suspend fun runConnectionWatch() {
        BleClient.state.map { it.connected }.distinctUntilChanged().collect { connected ->
            if (connected) {
                if (_state.value.ambientEnabled) BleClient.sendAmbient(true)
            } else {
                _state.update {
                    it.copy(
                        streaming = false,
                        calStep = CalStep.IDLE,
                        calValue = 0f,
                        x = 0f,
                        y = 0f
                    )
                }
            }
        }
    }

    /** Reads heart rate about once a minute while connected and sends it to the device. */
    suspend fun runHeartRate(monitor: HeartRateMonitor) {
        BleClient.state.map { it.connected }.distinctUntilChanged().collectLatest { connected ->
            if (!connected) return@collectLatest
            while (true) {
                val bpm = monitor.measureOnce()
                if (bpm != null) {
                    _state.update { it.copy(heartRate = bpm) }
                    BleClient.sendHealth(bpm).onFailure { Log.w(TAG, "health send failed: $it") }
                }
                delay(HEART_RATE_INTERVAL_MS.milliseconds)
            }
        }
    }

    /**
     * Called from Activity.onStop, before the BLE link is released. Stops anything that moves the
     * motors. Ambient is a device-side mode and is intentionally left as-is.
     */
    fun onAppBackgrounded() {
        val s = _state.value
        val moving = s.streaming || s.calStep != CalStep.IDLE
        _state.update {
            it.copy(
                streaming = false, calStep = CalStep.IDLE, calValue = 0f, x = 0f, y = 0f,
                lastError = null, consecutiveFailures = 0, resetSent = false
            )
        }
        if (moving) BleClient.sendCenter()
    }

    companion object {
        private const val TAG = "AppViewModel"
        private const val PREFS = "app_state"
        private const val PREF_AMBIENT = "ambient_enabled"
        private const val SEND_INTERVAL_MS = 100L
        private const val JOG_KEEPALIVE_MS = 500L
        private const val HEART_RATE_INTERVAL_MS = 20_000L
        /** Motor steps per crown detent while jogging. */
        const val JOG_DETENT_STEPS = 5f
        /** The firmware turns each degree it receives into this many steps (INPUT_SCALING in ough.ino); keep in sync. */
        const val STEPS_PER_DEG = 10f
    }
}
