package com.olive.controller.service

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Tracks the watch's tilt from the gravity vector.
 *
 * Watch axes: +X toward 3 o'clock, +Y toward 12 o'clock, +Z out of the face.
 * Output (degrees, relative to the last [calibrate] call):
 *  - x: + when the 3 o'clock side dips (tilt right), - when tilting left
 *  - y: + when the 12 o'clock side dips (tilt forward/away), - when tilting back
 */
class TiltSensor(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val usingAccel = gravitySensor == null

    private val g = FloatArray(3)

    @Volatile
    private var hasReading = false

    @Volatile
    private var absRoll = 0f

    @Volatile
    private var absPitch = 0f

    @Volatile
    private var baseRoll = 0f

    @Volatile
    private var basePitch = 0f

    val isAvailable: Boolean get() = gravitySensor != null || accelSensor != null
    val ready: Boolean get() = hasReading

    fun start() {
        hasReading = false
        val sensor = gravitySensor ?: accelSensor ?: return
        // The consumer samples at 10 Hz, so 20 Hz is plenty (GAME is ~50 Hz and costs CPU wakeups).
        sensorManager.registerListener(this, sensor, SAMPLE_PERIOD_US)
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    /** Makes the current orientation the 0,0 point. */
    fun calibrate() {
        baseRoll = absRoll
        basePitch = absPitch
    }

    val x: Float get() = absRoll - baseRoll
    val y: Float get() = absPitch - basePitch

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values
        if (usingAccel && hasReading) {
            // Low-pass filter to isolate gravity from raw acceleration.
            val a = 0.15f
            for (i in 0..2) g[i] += a * (v[i] - g[i])
        } else {
            for (i in 0..2) g[i] = v[i]
        }
        val gx = g[0]
        val gy = g[1]
        val gz = g[2]
        absRoll = Math.toDegrees(atan2(-gx, sqrt(gy * gy + gz * gz)).toDouble()).toFloat()
        absPitch = Math.toDegrees(atan2(-gy, sqrt(gx * gx + gz * gz)).toDouble()).toFloat()
        hasReading = true
    }

    private companion object {
        const val SAMPLE_PERIOD_US = 50_000 // 20 Hz, 2x the 10 Hz send rate
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
