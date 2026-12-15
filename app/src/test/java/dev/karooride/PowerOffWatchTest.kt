package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PowerOffWatchTest {
    init { useTestSetup() }

    @Test fun oneLineWhenFirstKnownAndAtEachChange() {
        val w = PowerOffWatch()
        assertEquals("hx poweroff plugin=ok", w.seen("ok")); assertNull(w.seen("ok"))
        assertEquals("hx poweroff plugin=disabled", w.seen("disabled")); assertEquals("hx poweroff plugin=ok", w.seen("ok"))
    }
    @Test fun whenTheKarooIsToBeOff() {
        val twoHours = 2 * 3600_000L; val now = 1_000_000_000L
        assertEquals(PowerOff.AFTER_SLEEP_MS, PowerOff.dueIn(now, false, 0L, twoHours))                                    // the ride was ended, or there was none
        assertNull(PowerOff.dueIn(now, true, 0L, twoHours))                                                                 // on the cable: never
        assertEquals(twoHours - 900_000 + PowerOff.AFTER_SLEEP_MS, PowerOff.dueIn(now, false, now - 900_000, twoHours))     // a café: not before the ride's two hours
        assertEquals(PowerOff.AFTER_SLEEP_MS, PowerOff.dueIn(now, false, now - twoHours, twoHours))
    }
}
