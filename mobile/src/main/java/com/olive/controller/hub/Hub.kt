package com.olive.controller.hub

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import com.olive.controller.data.SettingsStore
import com.olive.controller.photon.BleState
import com.olive.controller.photon.ConfigKey
import com.olive.controller.photon.PhotonLink
import com.olive.controller.photon.PhotonMessage
import com.olive.controller.photon.PhotonStatus
import com.olive.controller.shared.BoolPacket
import com.olive.controller.shared.CalAction
import com.olive.controller.shared.CrownPacket
import com.olive.controller.shared.HrPacket
import com.olive.controller.shared.HubMode
import com.olive.controller.shared.HubPaths
import com.olive.controller.shared.TiltPacket
import com.olive.controller.shared.WatchState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

data class HubState(
    val photon: BleState = BleState(),
    val photonStatus: PhotonStatus? = null,
    /** Firmware config as last reported by the Photon (key -> value). Empty until read back. */
    val photonConfig: Map<String, Float> = emptyMap(),
    val configSavedAtMs: Long = 0,
    val watchReachable: Boolean = false,
    val streaming: Boolean = false,
    /** Watch tilt (zeroed degrees) and what was sent after [TiltMapper]. */
    val tiltIn: Pair<Float, Float>? = null,
    val tiltOut: Pair<Float, Float>? = null,
    val calStep: CalStep = CalStep.IDLE,
    val calValue: Float = 0f,
    /** The Photon's ambient mode: device status when connected, otherwise what we last asked for. */
    val ambient: Boolean = false,
    val heartRate: Int? = null,
    val heartRateAtMs: Long = 0,
    val hrHistory: List<HrSample> = emptyList(),
    val tilt: TiltSettings = TiltSettings(),
    val autoStart: Boolean = false,
    val lastError: String? = null,
) {
    val mode: HubMode
        get() = when {
            calStep != CalStep.IDLE -> HubMode.CALIBRATING
            ambient -> HubMode.AMBIENT
            streaming -> HubMode.STREAMING
            else -> HubMode.IDLE
        }

    fun toWatchState() = WatchState(
        mode = mode,
        photonConnected = photon.connected,
        calTitle = if (calStep == CalStep.DONE) "Calibrated" else calStep.title,
        calValue = calValue,
        heartRate = heartRate ?: 0,
        error = lastError ?: "",
    )
}

/**
 * The phone hub: process-wide, main-thread owned. Receives watch messages (via [WatchListenerService]),
 * owns the Photon link, calibration, ambient and HR relay, and pushes [WatchState] back to the watch.
 * [HubService] keeps the process alive in the background; the UI observes [state] and calls the action methods.
 */
object Hub {
    private const val TAG = "Hub"
    private const val OWNER = "hub"

    /** Center the motors when tilt stops arriving for this long (the Photon's own failsafe is the backstop). */
    private const val TILT_WATCHDOG_MS = 500L
    /** Give up on a stream that has been silent this long (watch app killed without saying goodbye). */
    private const val STREAM_STALE_MS = 5_000L
    private const val CAL_DONE_SHOW_MS = 1_500L
    private const val WATCH_POLL_MS = 15_000L

    private val _state = MutableStateFlow(HubState())
    val state: StateFlow<HubState> = _state.asStateFlow()

    private var scope: CoroutineScope? = null
    private lateinit var app: Context
    private lateinit var settings: SettingsStore
    private val hr = HrBuffer()
    private var watchNodes = emptySet<String>()
    private var lastTiltAtMs = 0L
    private var watchdogCentered = false
    private var lastSendError: String? = null
    private var ambientWanted = false
    private var calDoneJob: Job? = null

    private val cal = CalibrationMachine(object : CalibrationSink {
        override fun goto(xDeg: Float, yDeg: Float) {
            PhotonLink.sendGoto(xDeg, yDeg).onFailure { Log.w(TAG, "jog failed: $it") }
        }

        override fun calibrate(dir: Int, point: String) {
            PhotonLink.sendCalibrate(dir, point).onFailure { error(it) }
        }

        override fun center() {
            PhotonLink.sendCenter()
        }
    })

    val running: Boolean get() = scope != null

    /** Starts the hub once per process. Main thread only. */
    fun ensureStarted(context: Context) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (scope != null) return
        app = context.applicationContext
        settings = SettingsStore(app)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        if (PhotonLink.hasPermissions(app)) PhotonLink.acquire(app, OWNER)

        s.launch { settings.tilt.collect { t -> _state.update { it.copy(tilt = t) } } }
        s.launch { settings.autoStart.collect { v -> _state.update { it.copy(autoStart = v) } } }
        s.launch {
            ambientWanted = settings.ambientWanted.first()
            _state.update { it.copy(ambient = ambientWanted) }
            watchPhoton()
        }
        s.launch { PhotonLink.messages.collect(::onPhotonMessage) }
        s.launch { watchdogLoop() }
        s.launch { jogKeepaliveLoop() }
        s.launch { pollWatch() }
        s.launch {
            _state.map { it.toWatchState() }.distinctUntilChanged().collect { pushToWatch(HubPaths.STATE, it.encode()) }
        }
    }

    /** Bluetooth permission was just granted: start the link if the hub came up without it. */
    fun onPermissionsGranted() {
        if (scope != null && PhotonLink.hasPermissions(app)) PhotonLink.acquire(app, OWNER)
    }

    fun stop() {
        val s = scope ?: return
        if (_state.value.streaming || cal.active) PhotonLink.sendCenter()
        cal.abandon()
        PhotonLink.release(OWNER, 200)
        s.cancel()
        scope = null
        _state.update { HubState(tilt = it.tilt, autoStart = it.autoStart, hrHistory = it.hrHistory) }
    }

    // ---- Photon ----

    private suspend fun watchPhoton() {
        PhotonLink.state.collect { ble ->
            val was = _state.value.photon.connected
            _state.update { it.copy(photon = ble) }
            if (ble.connected && !was) {
                PhotonLink.requestConfig()
                // Never push an implicit "off": only re-assert ambient when it is wanted.
                if (ambientWanted) PhotonLink.sendAmbient(true)
                _state.value.heartRate?.let { PhotonLink.sendHealth(it) }
            } else if (!ble.connected && was) {
                calDoneJob?.cancel()
                cal.abandon()
                _state.update { it.copy(photonStatus = null, calStep = CalStep.IDLE, calValue = 0f, ambient = ambientWanted) }
            }
        }
    }

    private fun onPhotonMessage(m: PhotonMessage) {
        when (m) {
            is PhotonMessage.Status -> _state.update { it.copy(photonStatus = m.status, ambient = m.status.ambient) }
            is PhotonMessage.Config -> {
                if (m.key == ConfigKey.STEPS_PER_DEG.key && m.value > 0f) cal.stepsPerDeg = m.value
                _state.update { it.copy(photonConfig = it.photonConfig + (m.key to m.value)) }
            }

            PhotonMessage.Saved -> _state.update { it.copy(configSavedAtMs = System.currentTimeMillis()) }
        }
    }

    // ---- watch ----

    /** Called on the main thread for every Data Layer message from the watch. */
    fun onWatchMessage(path: String, data: ByteArray, nodeId: String) {
        if (nodeId !in watchNodes) {
            watchNodes = watchNodes + nodeId
            _state.update { it.copy(watchReachable = true) }
        }
        when (path) {
            HubPaths.HELLO -> pushToWatch(HubPaths.STATE, _state.value.toWatchState().encode())
            HubPaths.STREAM -> BoolPacket.decode(data)?.let(::onStream)
            HubPaths.TILT -> TiltPacket.decode(data)?.let(::onTilt)
            HubPaths.HR -> HrPacket.decode(data)?.let { onHeartRate(it.bpm, it.timestampMs) }
            HubPaths.CROWN -> CrownPacket.decode(data)?.let { cal.jog(it); syncCal() }
            HubPaths.CAL -> when (CalAction.decode(data)) {
                CalAction.SET -> calSet()
                CalAction.CANCEL -> calCancel()
                null -> Unit
            }
        }
    }

    private fun onStream(on: Boolean) {
        val s = _state.value
        if (on) {
            if (s.mode == HubMode.AMBIENT || s.mode == HubMode.CALIBRATING) {
                val why = if (s.mode == HubMode.AMBIENT) "Ambient is on" else "Calibrating"
                _state.update { it.copy(lastError = why) }
                pushToWatch(HubPaths.STOP, ByteArray(0))
                return
            }
            lastTiltAtMs = SystemClock.elapsedRealtime()
            watchdogCentered = false
            _state.update { it.copy(streaming = true, lastError = null) }
        } else if (s.streaming) {
            stopStreaming()
        }
    }

    private fun onTilt(p: TiltPacket) {
        val s = _state.value
        if (!s.streaming) {
            // The phone process restarted mid-stream: adopt it, unless something else owns the motors.
            if (s.mode != HubMode.IDLE) return
            _state.update { it.copy(streaming = true) }
        }
        lastTiltAtMs = SystemClock.elapsedRealtime()
        watchdogCentered = false
        val out = TiltMapper.map(p.x, p.y, s.tilt)
        val r = PhotonLink.sendPos(out.first, out.second)
        val sendError = r.exceptionOrNull()?.message
        _state.update {
            it.copy(
                tiltIn = p.x to p.y,
                tiltOut = out,
                // A send error clears itself once sends work again; other errors stay until dismissed.
                lastError = sendError ?: if (it.lastError == lastSendError) null else it.lastError,
            )
        }
        lastSendError = sendError ?: lastSendError
    }

    private fun onHeartRate(bpm: Int, timeMs: Long) {
        val now = System.currentTimeMillis()
        if (!hr.add(HrSample(timeMs, bpm), now)) return
        val newest = hr.snapshot().last()
        _state.update { it.copy(heartRate = newest.bpm, heartRateAtMs = newest.timeMs, hrHistory = hr.snapshot()) }
        PhotonLink.sendHealth(newest.bpm)
    }

    private fun stopStreaming() {
        _state.update { it.copy(streaming = false, tiltIn = null, tiltOut = null) }
        PhotonLink.sendCenter()
    }

    private suspend fun watchdogLoop() {
        while (scopeActive()) {
            delay(100)
            if (!_state.value.streaming) continue
            val silent = SystemClock.elapsedRealtime() - lastTiltAtMs
            if (silent > STREAM_STALE_MS) {
                stopStreaming()
            } else if (silent > TILT_WATCHDOG_MS && !watchdogCentered) {
                watchdogCentered = true
                PhotonLink.sendCenter()
            }
        }
    }

    private suspend fun jogKeepaliveLoop() {
        while (scopeActive()) {
            delay(CalibrationMachine.KEEPALIVE_MS)
            if (cal.active) cal.keepalive()
        }
    }

    private suspend fun pollWatch() {
        val client = Wearable.getCapabilityClient(app)
        while (scopeActive()) {
            val nodes = runCatching {
                client.getCapability(HubPaths.CAPABILITY_WATCH, CapabilityClient.FILTER_REACHABLE).await().nodes
            }.getOrNull()
            if (nodes != null) {
                watchNodes = nodes.map { it.id }.toSet()
                _state.update { it.copy(watchReachable = watchNodes.isNotEmpty()) }
            }
            delay(WATCH_POLL_MS)
        }
    }

    private fun pushToWatch(path: String, data: ByteArray) {
        if (scope == null) return
        val client = Wearable.getMessageClient(app)
        for (node in watchNodes) {
            client.sendMessage(node, path, data).addOnFailureListener { Log.w(TAG, "send $path failed: $it") }
        }
    }

    private suspend fun scopeActive() = currentCoroutineContext().isActive

    private fun error(t: Throwable) = _state.update { it.copy(lastError = t.message ?: t.javaClass.simpleName) }

    // ---- UI / watch actions ----

    fun startCalibration() {
        val s = _state.value
        if (s.mode != HubMode.IDLE) {
            _state.update { it.copy(lastError = "Stop ${s.mode.name.lowercase()} first") }
            return
        }
        if (!s.photon.connected) {
            _state.update { it.copy(lastError = "Photon not connected") }
            return
        }
        cal.start()
        syncCal()
    }

    /** Phone-side nudge, same as crown detents (fallback when the watch isn't handy). */
    fun calJog(detents: Int) {
        cal.jog(detents)
        syncCal()
    }

    fun calSet() {
        cal.set()
        syncCal()
        if (cal.step == CalStep.DONE) {
            calDoneJob?.cancel()
            calDoneJob = scope?.launch {
                delay(CAL_DONE_SHOW_MS)
                cal.finish()
                syncCal()
            }
        }
    }

    fun calCancel() {
        calDoneJob?.cancel()
        cal.cancel()
        syncCal()
    }

    private fun syncCal() = _state.update { it.copy(calStep = cal.step, calValue = cal.value, lastError = null) }

    fun setAmbient(on: Boolean) {
        val s = _state.value
        if (on && (s.streaming || s.calStep != CalStep.IDLE)) {
            _state.update { it.copy(lastError = "Stop streaming / calibration first") }
            return
        }
        ambientWanted = on
        scope?.launch { settings.setAmbientWanted(on) }
        // Optimistic: the next Photon status confirms it. Offline, it is applied on reconnect.
        _state.update { it.copy(ambient = on, lastError = null) }
        if (s.photon.connected) PhotonLink.sendAmbient(on).onFailure(::error)
    }

    fun reset() {
        if (_state.value.ambient) {
            _state.update { it.copy(lastError = "Ambient is on: the Photon ignores reset") }
            return
        }
        PhotonLink.sendReset().onSuccess { _state.update { it.copy(lastError = null) } }.onFailure(::error)
    }

    /** Phone-side panic button: stop everything that moves the motors and tell the watch to stop streaming. */
    fun emergencyStop() {
        calDoneJob?.cancel()
        cal.abandon()
        _state.update { it.copy(streaming = false, calStep = CalStep.IDLE, calValue = 0f, tiltIn = null, tiltOut = null) }
        PhotonLink.sendCenter()
        pushToWatch(HubPaths.STOP, ByteArray(0))
    }

    fun setConfig(key: ConfigKey, value: Float) {
        PhotonLink.sendConfig(key.key, value).onFailure(::error)
    }

    fun saveConfig() {
        PhotonLink.saveConfig().onFailure(::error)
    }

    fun reloadConfig() {
        _state.update { it.copy(photonConfig = emptyMap()) }
        PhotonLink.requestConfig().onFailure(::error)
    }

    fun setTilt(t: TiltSettings) {
        _state.update { it.copy(tilt = t) }
        scope?.launch { settings.setTilt(t) }
    }

    fun setAutoStart(v: Boolean) {
        scope?.launch { settings.setAutoStart(v) }
    }

    fun forgetPhoton() = PhotonLink.forgetDevice(app)

    fun clearError() = _state.update { it.copy(lastError = null) }
}
