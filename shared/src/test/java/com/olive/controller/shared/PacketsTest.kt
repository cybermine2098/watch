package com.olive.controller.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PacketsTest {
    @Test fun tiltRoundTrip() {
        val p = TiltPacket(65535, -12.5f, 3.25f)
        assertEquals(p, TiltPacket.decode(p.encode()))
        assertEquals(10, p.encode().size)
    }

    @Test fun tiltSeqWraps() {
        assertEquals(0, TiltPacket.decode(TiltPacket(65536, 0f, 0f).encode())!!.seq)
    }

    @Test fun hrRoundTrip() {
        val p = HrPacket(72, 1_700_000_000_000L)
        assertEquals(p, HrPacket.decode(p.encode()))
    }

    @Test fun crownClampsAndRoundTrips() {
        assertEquals(-3, CrownPacket.decode(CrownPacket.encode(-3)))
        assertEquals(32767, CrownPacket.decode(CrownPacket.encode(100_000)))
    }

    @Test fun boolAndCal() {
        assertEquals(true, BoolPacket.decode(BoolPacket.encode(true)))
        assertEquals(false, BoolPacket.decode(BoolPacket.encode(false)))
        assertEquals(CalAction.CANCEL, CalAction.decode(CalAction.CANCEL.encode()))
        assertNull(CalAction.decode(byteArrayOf(9)))
    }

    @Test fun watchStateRoundTrip() {
        val s = WatchState(HubMode.CALIBRATING, true, "2/6 · Left edge", -15f, 64, "oops ♥")
        assertEquals(s, WatchState.decode(s.encode()))
    }

    @Test fun malformedReturnsNull() {
        assertNull(TiltPacket.decode(byteArrayOf(1, 2, 3)))
        assertNull(TiltPacket.decode(ByteArray(11)))
        assertNull(WatchState.decode(byteArrayOf(42)))
        assertNull(BoolPacket.decode(ByteArray(0)))
    }
}
