package com.olive.controller.hub

data class HrSample(val timeMs: Long, val bpm: Int)

/** In-memory heart-rate history, trimmed to [windowMs]. Not thread-safe: the hub uses it from one thread. */
class HrBuffer(private val windowMs: Long = 30 * 60_000L) {
    private val samples = ArrayDeque<HrSample>()

    /** Adds a sample (out-of-order and duplicate timestamps from passive batches are dropped). */
    fun add(s: HrSample, nowMs: Long): Boolean {
        val last = samples.lastOrNull()
        if (s.bpm <= 0 || (last != null && s.timeMs <= last.timeMs)) return false
        samples.addLast(s)
        trim(nowMs)
        return true
    }

    fun trim(nowMs: Long) {
        while (samples.isNotEmpty() && nowMs - samples.first().timeMs > windowMs) samples.removeFirst()
    }

    fun snapshot(): List<HrSample> = samples.toList()
}
