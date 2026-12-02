package com.olive.controller.presentation

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import com.olive.controller.service.HeartRateMonitor
import com.olive.controller.service.HubLink
import com.olive.controller.service.TiltSensor
import com.olive.controller.shared.BoolPacket
import com.olive.controller.shared.CalAction
import com.olive.controller.shared.CrownPacket
import com.olive.controller.shared.HrPacket
import com.olive.controller.shared.HubMode
import com.olive.controller.shared.HubPaths
import com.olive.controller.shared.TiltPacket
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

data class WatchUiState(
    /** True while this watch is streaming tilt (the watch is the only side that starts it). */
    val streaming: Boolean = false,
    val x: Float = 0f,
    val y: Float = 0f,
    val localHeartRate: Int? = null,
    val sendFailed: Boolean = false,
)

/**
 * The watch is now a sensor + remote: it streams tilt, reports heart rate and relays crown/tap during calibration.
 * Every decision (calibration steps, ambient, mapping, Photon link) lives on the phone. Like before, every loop is
 * a suspend function the activity runs under repeatOnLifecycle(STARTED), so nothing runs once the app is hidden.
 */
class WatchViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext

    private val _ui = MutableStateFlow(WatchUiState())
    val ui: StateFlow<WatchUiState> = _ui.asStateFlow()

    val phoneState = HubLink.phoneState
    val phoneReachable = HubLink.phoneReachable

    private val mode: HubMode get() = HubLink.phoneState.value?.mode ?: HubMode.IDLE

    fun onTap() {
        when (mode) {
            HubMode.CALIBRATING -> HubLink.send(ctx, HubPaths.CAL, CalAction.SET.encode())
            HubMode.AMBIENT -> Unit // the phone owns ambient; the screen says so
            HubMode.IDLE, HubMode.STREAMING -> if (_ui.value.streaming) stopStreaming() else startStreaming()
        }
    }

    fun onLongPress() {
        if (mode == HubMode.CALIBRATING) HubLink.send(ctx, HubPaths.CAL, CalAction.CANCEL.encode())
    }

    /** Crown detents: only meaningful while the phone runs the calibration wizard. */
    fun onCrown(detents: Int): Boolean {
        if (detents == 0 || mode != HubMode.CALIBRATING) return false
        return HubLink.send(ctx, HubPaths.CROWN, CrownPacket.encode(detents))
    }

    private fun startStreaming() {
        if (!HubLink.send(ctx, HubPaths.STREAM, BoolPacket.encode(true))) {
            _ui.update { it.copy(sendFailed = true) }
            return
        }
        _ui.update { it.copy(streaming = true, x = 0f, y = 0f, sendFailed = false) }
    }

    private fun stopStreaming(tellPhone: Boolean = true) {
        if (!_ui.value.streaming) return
        _ui.update { it.copy(streaming = false, x = 0f, y = 0f) }
        if (tellPhone) HubLink.send(ctx, HubPaths.STREAM, BoolPacket.encode(false))
    }

    /** Collects the streaming flag and runs the 10 Hz tilt loop while it is on. */
    suspend fun runStreaming(tilt: TiltSensor) {
        _ui.map { it.streaming }.distinctUntilChanged().collectLatest { on -> if (on) streamTilt(tilt) }
    }

    private suspend fun streamTilt(tilt: TiltSensor) {
        if (!tilt.isAvailable) {
            stopStreaming()
            return
        }
        tilt.start()
        try {
            while (!tilt.ready) delay(50.milliseconds)
            tilt.calibrate()
            coroutineScope {
                // Keep the on-screen numbers live at a glanceable rate.
                launch {
                    while (isActive) {
                        val nx = tilt.x
                        val ny = tilt.y
                        _ui.update {
                            if (Math.round(it.x * 10) == Math.round(nx * 10) &&
                                Math.round(it.y * 10) == Math.round(ny * 10)
                            ) it else it.copy(x = nx, y = ny)
                        }
                        delay(500.milliseconds)
                    }
                }
                var seq = 0
                while (isActive) {
                    val tickStart = SystemClock.elapsedRealtime()
                    // Keep sending even when unchanged: the phone centers the motors after 500 ms of silence.
                    val ok = HubLink.send(ctx, HubPaths.TILT, TiltPacket(seq++ and 0xFFFF, tilt.x, tilt.y).encode())
                    if (ok == _ui.value.sendFailed) _ui.update { it.copy(sendFailed = !ok) }
                    val elapsed = SystemClock.elapsedRealtime() - tickStart
                    delay((SEND_INTERVAL_MS - elapsed).coerceAtLeast(0).milliseconds)
                }
            }
        } finally {
            tilt.stop()
        }
    }

    /** Phone-side stop (emergency stop, or it refused the stream because ambient/calibration is on). */
    suspend fun runPhoneStops() {
        HubLink.stops.collect { stopStreaming(tellPhone = false) }
    }

    /** Keeps the phone node fresh and says hello so the phone pushes its current state. */
    suspend fun runPhoneWatch() {
        while (true) {
            val wasKnown = HubLink.phoneState.value != null
            if (HubLink.refresh(ctx) && !wasKnown) HubLink.send(ctx, HubPaths.HELLO)
            delay(PHONE_POLL_MS.milliseconds)
        }
    }

    /** Active heart-rate reads while the app is open (passive monitoring covers the rest). */
    suspend fun runHeartRate(monitor: HeartRateMonitor) {
        while (true) {
            val bpm = monitor.measureOnce()
            if (bpm != null) {
                _ui.update { it.copy(localHeartRate = bpm) }
                HubLink.send(ctx, HubPaths.HR, HrPacket(bpm, System.currentTimeMillis()).encode())
            }
            delay(HEART_RATE_INTERVAL_MS.milliseconds)
        }
    }

    /** Called from Activity.onStop: never leave the motors following a watch that is no longer looking. */
    fun onAppBackgrounded() = stopStreaming()

    companion object {
        private const val SEND_INTERVAL_MS = 100L
        private const val HEART_RATE_INTERVAL_MS = 20_000L
        private const val PHONE_POLL_MS = 10_000L
    }
}
