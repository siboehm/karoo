package dev.karooride

import org.junit.Assert.*
import org.junit.Test

/** The Varia's wake and standby over ANT+ ([LightNetLogic]), against pages captured from the unit. */
class LightNetTest {
    init { useTestSetup() }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02X".format(it) }
    private val standby = hex("0100ca0865ff00ff"); private val connected = hex("0101ca08aaff00ff")

    @Test fun `the bytes are those the unit took`() {
        assertEquals("210101AA400B0406", LightNetLogic.connect(1035).hex())
        assertEquals("2001AA0100000000", LightNetLogic.DISCONNECT.hex())
        assertEquals("4600FFFFFF041201", LightNetLogic.PING.hex())
    }
    @Test fun `a ride - connect until taken, ping well inside two minutes, sign off until it says so`() {
        val l = LightNetLogic(); var t = 1_000_000L
        assertNull(l.tick(t)); l.want(t, true); assertNull("not heard yet", l.tick(t))
        assertEquals("heard, not connected", l.page(standby))
        assertEquals(0x21, l.tick(t)!![0].toInt()); assertNull(l.tick(t + 1000)); assertEquals(0x21, l.tick(t + 2000)!![0].toInt())
        assertEquals("connected index=1", l.page(connected)); assertNull(l.page(connected))
        t += 2000; var last = t; var longest = 0L; var pings = 0
        for (s in 1..3600) { t += 1000; val p = l.tick(t); if (p != null) { assertEquals(0x46, p[0].toInt()); pings++; longest = maxOf(longest, t - last); last = t } }
        assertTrue("$longest", longest <= 30_000); assertTrue(pings >= 170)
        l.want(t, false); assertNull("the lamp goes off first", l.tick(t + 1000))
        assertEquals(0x20, l.tick(t + 3000)!![0].toInt()); assertEquals(0x20, l.tick(t + 4000)!![0].toInt()); assertFalse(l.done)
        assertEquals("standby", l.page(standby)); assertNull(l.tick(t + 5000)); assertTrue(l.done)
    }
    @Test fun `let go in mid-ride it is connected again`() {
        val l = LightNetLogic(); l.want(0, true); l.page(connected); l.tick(1000)
        assertEquals("let go by itself", l.page(standby)); assertEquals(0x21, l.tick(5000)!![0].toInt())
        l.lost(); assertNull(l.tick(9000)); l.page(standby); assertEquals(0x21, l.tick(12_000)!![0].toInt())
    }
    @Test fun `moving off again during the sign-off keeps it`() {
        val l = LightNetLogic(); l.want(0, true); l.page(connected); l.tick(1000); l.want(10_000, false); l.want(11_000, true)
        assertEquals(0x46, l.tick(13_000)!![0].toInt()); assertFalse(l.done)
    }
    @Test fun `a unit that is not there is given up`() {
        val l = LightNetLogic(); l.want(0, true); l.want(10_000, false); assertNull(l.tick(20_000)); assertFalse(l.done); assertNull(l.tick(31_000)); assertTrue(l.done)
    }
}
