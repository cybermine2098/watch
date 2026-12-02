package com.olive.controller.hub

import com.olive.controller.photon.AxisStatus
import com.olive.controller.photon.PhotonMessage
import com.olive.controller.photon.PhotonProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotonProtocolTest {
    @Test fun parsesStatusExactlyAsFirmwareFormatsIt() {
        // Same format string as sendStatus() in firmware/photon/src/main.ino.
        val m = PhotonProtocol.parse("{\"t\":\"st\",\"lr\":[5,10,-80,90],\"ud\":[0,0,-100,100],\"amb\":1,\"hr\":72}")
        val st = (m as PhotonMessage.Status).status
        assertEquals(AxisStatus(5, 10, -80, 90), st.leftRight)
        assertEquals(AxisStatus(0, 0, -100, 100), st.upDown)
        assertTrue(st.ambient)
        assertEquals(72, st.heartRate)
    }

    @Test fun parsesConfigAndSaved() {
        // %g output for small floats.
        assertEquals(PhotonMessage.Config("ambRadPerBpm", 0.005f), PhotonProtocol.parse("{\"t\":\"cfg\",\"k\":\"ambRadPerBpm\",\"v\":0.005}"))
        assertEquals(PhotonMessage.Config("maxSpeed", 800f), PhotonProtocol.parse("{\"t\":\"cfg\",\"k\":\"maxSpeed\",\"v\":800}"))
        assertEquals(PhotonMessage.Saved, PhotonProtocol.parse("{\"t\":\"saved\"}"))
    }

    @Test fun garbageIsNull() {
        assertNull(PhotonProtocol.parse("{\"t\":\"st\"}"))
        assertNull(PhotonProtocol.parse("not json"))
        assertNull(PhotonProtocol.parse("{\"t\":\"???\"}"))
    }

    @Test fun commandsAreLocaleSafeAndCompact() {
        assertEquals("{\"type\":\"pos\",\"x\":-1.50,\"y\":2.25}", PhotonProtocol.pos(-1.5f, 2.25f))
        assertEquals("{\"type\":\"config\",\"k\":\"accel\",\"v\":250.0}", PhotonProtocol.config("accel", 250f))
        assertEquals("{\"type\":\"calibrate\",\"dir\":1,\"point\":\"max\"}", PhotonProtocol.calibrate(1, "max"))
    }
}
