package com.olive.controller.hub

import org.junit.Assert.assertEquals
import org.junit.Test

class TiltMapperTest {
    private fun x(v: Float, s: TiltSettings) = TiltMapper.map(v, 0f, s).first

    @Test fun defaultsPassThrough() {
        assertEquals(12.5f to -3f, TiltMapper.map(12.5f, -3f, TiltSettings()))
    }

    @Test fun deadzoneIsRebased() {
        val s = TiltSettings(deadzoneDeg = 2f)
        assertEquals(0f, x(1.9f, s), 0f)
        assertEquals(0f, x(-2f, s), 0f)
        assertEquals(1f, x(3f, s), 1e-6f)
        assertEquals(-1f, x(-3f, s), 1e-6f)
    }

    @Test fun sensitivityInvertAndClamp() {
        val s = TiltSettings(sensitivity = 2f, maxDeg = 30f, invertX = true)
        assertEquals(-20f, x(10f, s), 1e-6f)
        assertEquals(-30f, x(40f, s), 0f)
        assertEquals(30f, x(-40f, s), 0f)
        // invertX must not touch y
        assertEquals(20f, TiltMapper.map(0f, 10f, s).second, 1e-6f)
    }

    @Test fun nanIsZero() {
        assertEquals(0f, x(Float.NaN, TiltSettings()), 0f)
    }
}
