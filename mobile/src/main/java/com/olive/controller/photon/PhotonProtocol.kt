package com.olive.controller.photon

import org.json.JSONObject
import java.util.Locale

/** Command builders and notification parsing for the Photon 2 firmware (firmware/photon, docs/PROTOCOL.md). */
object PhotonProtocol {
    const val CAL_LEFT_RIGHT = 0
    const val CAL_UP_DOWN = 1

    /** Tilt input in degrees. x = left/right, y = up/down. */
    fun pos(x: Float, y: Float) = String.format(Locale.US, "{\"type\":\"pos\",\"x\":%.2f,\"y\":%.2f}", x, y)

    /** Calibration jog target in degrees (not limited to the calibrated range). */
    fun goto(x: Float, y: Float) = String.format(Locale.US, "{\"type\":\"goto\",\"x\":%.2f,\"y\":%.2f}", x, y)

    /** [point]: "center" zeroes the axis where it is; "min"/"max" record the current jog target as that edge. */
    fun calibrate(dir: Int, point: String) = "{\"type\":\"calibrate\",\"dir\":$dir,\"point\":\"$point\"}"

    const val CENTER = "{\"type\":\"center\"}"
    const val RESET = "{\"type\":\"reset\"}"
    const val GET = "{\"type\":\"get\"}"
    const val SAVE = "{\"type\":\"save\"}"

    fun ambient(enabled: Boolean) = "{\"type\":\"ambient\",\"enabled\":$enabled}"
    fun health(bpm: Int) = "{\"type\":\"health\",\"heart_rate\":$bpm}"
    fun config(key: String, value: Float) =
        String.format(Locale.US, "{\"type\":\"config\",\"k\":\"%s\",\"v\":%s}", key, value.toString())

    /** Parses one TX notification. Null for anything unrecognised. */
    fun parse(json: String): PhotonMessage? = runCatching {
        val o = JSONObject(json)
        when (o.getString("t")) {
            "st" -> PhotonMessage.Status(
                PhotonStatus(
                    leftRight = axis(o, "lr"),
                    upDown = axis(o, "ud"),
                    ambient = o.getInt("amb") != 0,
                    heartRate = o.getInt("hr"),
                )
            )

            "cfg" -> PhotonMessage.Config(o.getString("k"), o.getDouble("v").toFloat())
            "saved" -> PhotonMessage.Saved
            else -> null
        }
    }.getOrNull()

    private fun axis(o: JSONObject, key: String): AxisStatus {
        val a = o.getJSONArray(key)
        return AxisStatus(a.getLong(0), a.getLong(1), a.getLong(2), a.getLong(3))
    }
}

data class AxisStatus(val pos: Long, val target: Long, val min: Long, val max: Long)

data class PhotonStatus(
    val leftRight: AxisStatus,
    val upDown: AxisStatus,
    val ambient: Boolean,
    val heartRate: Int,
)

sealed interface PhotonMessage {
    data class Status(val status: PhotonStatus) : PhotonMessage
    data class Config(val key: String, val value: Float) : PhotonMessage
    data object Saved : PhotonMessage
}

/** Firmware config keys (firmware/photon/src/config.cpp), with UI labels and slider ranges. */
enum class ConfigKey(val key: String, val label: String, val min: Float, val max: Float, val default: Float) {
    MAX_SPEED("maxSpeed", "Max speed (steps/s)", 50f, 3000f, 800f),
    ACCEL("accel", "Acceleration (steps/s²)", 50f, 5000f, 200f),
    MAX_SPEED_AMB("maxSpeedAmb", "Ambient max speed (steps/s)", 10f, 1000f, 150f),
    ACCEL_AMB("accelAmb", "Ambient acceleration (steps/s²)", 10f, 2000f, 150f),
    STEPS_PER_DEG("stepsPerDeg", "Steps per degree", 0.5f, 100f, 10f),
    AMB_RAD_PER_BPM("ambRadPerBpm", "Ambient speed per bpm (rad/s)", 0.001f, 0.02f, 0.005f),
    TIMEOUT_MS("timeoutMs", "Failsafe timeout (ms)", 300f, 5000f, 1000f),
    INACTIVE_MS("inactiveMs", "Driver idle-off (ms)", 1000f, 60000f, 10000f);

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key }
    }
}
