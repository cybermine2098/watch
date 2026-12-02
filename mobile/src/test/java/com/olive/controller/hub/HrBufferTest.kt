package com.olive.controller.hub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class HrBufferTest {
    @Test fun dropsOldOutOfOrderAndInvalid() {
        val b = HrBuffer(windowMs = 1_000)
        assert(b.add(HrSample(100, 60), 100))
        assertFalse(b.add(HrSample(100, 61), 100)) // duplicate timestamp
        assertFalse(b.add(HrSample(50, 61), 100))  // older
        assertFalse(b.add(HrSample(200, 0), 200))  // invalid bpm
        assert(b.add(HrSample(1_500, 70), 1_500))  // trims the first (1400 ms old)
        assertEquals(listOf(HrSample(1_500, 70)), b.snapshot())
    }
}
