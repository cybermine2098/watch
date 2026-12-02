package com.olive.controller.hub

import com.olive.controller.photon.PhotonProtocol

/**
 * Calibration walks each axis through center, min edge, max edge (6 jog steps). Moved from the watch's
 * AppViewModel. min is the negative side (left / down), max the positive side (right / up).
 */
enum class CalStep(val title: String = "", val dir: Int = -1, val point: String = "") {
    IDLE,
    X_CENTER("1/6 · L/R center", PhotonProtocol.CAL_LEFT_RIGHT, "center"),
    X_MIN("2/6 · Left edge", PhotonProtocol.CAL_LEFT_RIGHT, "min"),
    X_MAX("3/6 · Right edge", PhotonProtocol.CAL_LEFT_RIGHT, "max"),
    Y_CENTER("4/6 · U/D center", PhotonProtocol.CAL_UP_DOWN, "center"),
    Y_MIN("5/6 · Bottom edge", PhotonProtocol.CAL_UP_DOWN, "min"),
    Y_MAX("6/6 · Top edge", PhotonProtocol.CAL_UP_DOWN, "max"),
    DONE;

    /** True for the six steps where the crown jogs a motor. */
    val isJog: Boolean get() = dir != -1
    val next: CalStep get() = entries[ordinal + 1]
}

/** Where calibration commands go. PhotonLink in the app, a recorder in tests. */
interface CalibrationSink {
    fun goto(xDeg: Float, yDeg: Float)
    fun calibrate(dir: Int, point: String)
    fun center()
}

/**
 * Pure state machine, no threads. The hub calls [keepalive] every [KEEPALIVE_MS] while [active] so the
 * firmware's jog failsafe never trips mid-calibration.
 */
class CalibrationMachine(private val sink: CalibrationSink) {
    var step: CalStep = CalStep.IDLE
        private set

    /** Jog position in motor steps from the current center. */
    var value: Float = 0f
        private set

    /** Firmware steps per degree (reported by the Photon config). goto takes degrees. */
    var stepsPerDeg: Float = 10f

    val active: Boolean get() = step.isJog

    fun start() {
        if (step != CalStep.IDLE) return
        step = CalStep.X_CENTER
        value = 0f
        sendJog()
    }

    /** Confirm the current step (phone button or watch tap). */
    fun set() {
        val s = step
        if (!s.isJog) return
        sink.calibrate(s.dir, s.point)
        // Each next step starts from the center again: value 0 sends the motor back there (no-op after a center step).
        step = s.next
        value = 0f
        sendJog()
    }

    /** Crown detents while jogging. */
    fun jog(detents: Int) {
        if (detents == 0 || !active) return
        value += detents * JOG_DETENT_STEPS
        sendJog()
    }

    fun keepalive() = sendJog()

    /** Called once the "done" confirmation has been shown. */
    fun finish() {
        if (step != CalStep.DONE) return
        reset()
    }

    fun cancel() {
        if (step == CalStep.IDLE) return
        reset()
    }

    /** Link lost: drop state without sending anything. */
    fun abandon() {
        step = CalStep.IDLE
        value = 0f
    }

    private fun reset() {
        abandon()
        sink.center()
    }

    private fun sendJog() {
        val s = step
        if (!s.isJog) return
        val deg = value / stepsPerDeg
        if (s.dir == PhotonProtocol.CAL_LEFT_RIGHT) sink.goto(deg, 0f) else sink.goto(0f, deg)
    }

    companion object {
        /** Motor steps per crown detent while jogging. */
        const val JOG_DETENT_STEPS = 5f
        const val KEEPALIVE_MS = 500L
    }
}
