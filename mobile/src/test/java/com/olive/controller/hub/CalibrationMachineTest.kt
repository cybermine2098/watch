package com.olive.controller.hub

import com.olive.controller.photon.PhotonProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationMachineTest {
    private class Recorder : CalibrationSink {
        val log = mutableListOf<String>()
        override fun goto(xDeg: Float, yDeg: Float) { log += "goto $xDeg $yDeg" }
        override fun calibrate(dir: Int, point: String) { log += "cal $dir $point" }
        override fun center() { log += "center" }
    }

    @Test fun fullRunSendsSixCalibrationsInOrder() {
        val r = Recorder()
        val m = CalibrationMachine(r)
        m.start()
        assertEquals(CalStep.X_CENTER, m.step)
        repeat(6) { m.set() }
        assertEquals(CalStep.DONE, m.step)
        assertEquals(
            listOf(
                "cal 0 center", "cal 0 min", "cal 0 max",
                "cal 1 center", "cal 1 min", "cal 1 max",
            ),
            r.log.filter { it.startsWith("cal") },
        )
        m.finish()
        assertEquals(CalStep.IDLE, m.step)
        assertEquals("center", r.log.last())
    }

    @Test fun jogUsesDetentsAndStepsPerDegOnTheRightAxis() {
        val r = Recorder()
        val m = CalibrationMachine(r)
        m.stepsPerDeg = 10f
        m.start()
        m.jog(-3) // -15 steps = -1.5 deg on x
        assertEquals(-15f, m.value)
        assertEquals("goto -1.5 0.0", r.log.last())
        repeat(3) { m.set() } // -> Y_CENTER, value reset to 0
        assertEquals(CalStep.Y_CENTER, m.step)
        assertEquals(0f, m.value)
        m.jog(2)
        assertEquals("goto 0.0 1.0", r.log.last())
    }

    @Test fun eachSetReturnsToCenterBeforeNextStep() {
        val r = Recorder()
        val m = CalibrationMachine(r)
        m.start()
        m.jog(4)
        m.set()
        // calibrate first, then the new step's jog target (0) sends the motor back to center.
        assertEquals(listOf("cal ${PhotonProtocol.CAL_LEFT_RIGHT} center", "goto 0.0 0.0"), r.log.takeLast(2))
    }

    @Test fun cancelCentersAndIgnoresInputAfter() {
        val r = Recorder()
        val m = CalibrationMachine(r)
        m.start()
        m.cancel()
        assertEquals(CalStep.IDLE, m.step)
        assertEquals("center", r.log.last())
        val n = r.log.size
        m.jog(5); m.set(); m.keepalive()
        assertEquals(n, r.log.size)
        assertFalse(m.active)
    }

    @Test fun abandonSendsNothing() {
        val r = Recorder()
        val m = CalibrationMachine(r)
        m.start()
        val n = r.log.size
        m.abandon()
        assertEquals(n, r.log.size)
        assertTrue(m.step == CalStep.IDLE)
    }
}
