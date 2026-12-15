package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime

/** [Sun] against almanac values, and [DayNight] over an evening and over whole days. */
private const val LAT = 33.3019; private const val LON = -116.9232        // Palomar Mountain

class SunTest {
    private val pst = ZoneOffset.ofHours(-8)
    private fun ms(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int = 0, zone: ZoneOffset = pst) = ZonedDateTime.of(y, mo, d, h, mi, s, 0, zone).toInstant().toEpochMilli()
    private fun up(t: Long) = Sun.elevationDeg(t, LAT, LON)
    private fun hms(t: Long) = java.time.Instant.ofEpochMilli(t).atOffset(pst).toLocalTime().toString()

    /** First second in [from, to) at which the sun here is below [deg] (falling) or above it (rising). */
    private fun crossing(deg: Double, from: Long, to: Long, rising: Boolean = false): Long {
        var t = from
        while (t < to) { val e = up(t); if (if (rising) e > deg else e < deg) return t; t += 1000 }
        throw AssertionError("no crossing of $deg")
    }

    @Test fun sunsetAndSunrise() {
        // Mid-November: sunset about 16:47, sunrise about 06:19, winter time (the almanac's sunset is the centre at −0.833°).
        val set = crossing(-0.833, ms(2025, 11, 14, 15, 0), ms(2025, 11, 14, 19, 0))
        assertTrue("sunset at ${hms(set)}", set in ms(2025, 11, 14, 16, 44)..ms(2025, 11, 14, 16, 50))
        val rise = crossing(-0.833, ms(2025, 11, 14, 4, 0), ms(2025, 11, 14, 9, 0), rising = true)
        assertTrue("sunrise at ${hms(rise)}", rise in ms(2025, 11, 14, 6, 15)..ms(2025, 11, 14, 6, 22))
        // Midsummer: sunset about 19:00 winter time.
        val june = crossing(-0.833, ms(2025, 6, 21, 17, 0), ms(2025, 6, 21, 22, 0))
        assertTrue("June sunset at ${hms(june)}", june in ms(2025, 6, 21, 18, 57)..ms(2025, 6, 21, 19, 3))
    }

    @Test fun noonHeights() {
        // At local solar noon the sun stands at 90° − latitude + declination.
        assertEquals(90 - 52.52 + 23.44, Sun.elevationDeg(ms(2025, 6, 21, 11, 8, zone = ZoneOffset.UTC), 52.52, 13.405), 0.1)      // Berlin, midsummer
        assertEquals(90.0, Sun.elevationDeg(ms(2025, 3, 20, 12, 7, zone = ZoneOffset.UTC), 0.0, 0.0), 0.3)                        // equator, equinox
        assertEquals(90 - 33.31 - 18.3, up(ms(2025, 11, 14, 11, 32)), 0.2)                                                      // here
        assertTrue(up(ms(2025, 11, 14, 0, 0)) < -60)                                                                             // midnight
    }

    /** A ride into the evening, a tick a second: the pages must switch once (a light sensor flickered under trees). */
    @Test fun aRideIntoTheEveningSwitchesOnce() {
        val dn = DayNight()
        val switches = ArrayList<Long>()
        var t = ms(2025, 11, 14, 16, 30)
        assertEquals(false, dn.update(up(t)))                       // still day
        while (t <= ms(2025, 11, 14, 17, 45)) { val was = dn.night; if (dn.update(up(t)) != was) switches.add(t); t += 1000 }
        assertEquals(1, switches.size)
        assertTrue("night from ${hms(switches[0])}", switches[0] in ms(2025, 11, 14, 16, 49)..ms(2025, 11, 14, 16, 57))
        assertEquals(true, dn.night)
    }

    @Test fun oneDuskAndOneDawnADay() {
        // Three days, a tick every 10 s, the position wandering by a few kilometres as on a ride.
        val dn = DayNight(); var switches = 0
        var t = ms(2025, 11, 14, 12, 0); val end = t + 3 * 86_400_000L; var k = 0
        dn.update(up(t))
        while (t < end) {
            val was = dn.night
            val wobble = (k++ % 7 - 3) * 0.01                           // ±0.03° ≈ ±3 km
            if (dn.update(Sun.elevationDeg(t, LAT + wobble, LON - wobble)) != was) switches++
            t += 10_000
        }
        assertEquals(6, switches)
    }

    @Test fun startsOnTheRightSide() {
        assertEquals(true, DayNight().update(-30.0)); assertEquals(false, DayNight().update(40.0))
        assertEquals(true, DayNight().update(-1.8)); assertEquals(false, DayNight().update(-1.2))     // started inside the gap
        val dn = DayNight(); dn.update(10.0)
        assertEquals(false, dn.update(-1.9)); assertEquals(true, dn.update(-2.1)); assertEquals(true, dn.update(-1.1)); assertEquals(false, dn.update(-0.9))
    }
}
