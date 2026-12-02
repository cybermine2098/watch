package com.olive.controller.hub

import kotlin.math.abs
import kotlin.math.sign

/** Phone-side tilt shaping, applied to the watch's zeroed degrees before they go to the Photon as `pos`. */
data class TiltSettings(
    val sensitivity: Float = 1f,
    val deadzoneDeg: Float = 0f,
    val maxDeg: Float = 45f,
    val invertX: Boolean = false,
    val invertY: Boolean = false,
)

object TiltMapper {
    /** Deadzone (rebased so output starts at 0 at its edge), then gain, invert, clamp. NaN becomes 0. */
    fun map(x: Float, y: Float, s: TiltSettings): Pair<Float, Float> =
        axis(x, s, s.invertX) to axis(y, s, s.invertY)

    private fun axis(v: Float, s: TiltSettings, invert: Boolean): Float {
        if (v.isNaN()) return 0f
        val mag = abs(v) - s.deadzoneDeg
        if (mag <= 0f) return 0f
        val out = sign(v) * mag * s.sensitivity * if (invert) -1f else 1f
        return out.coerceIn(-s.maxDeg, s.maxDeg)
    }
}
