package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The screen's brightness from the light sensor ([Backlight]): the bands, the timing, and what must not move it. */
class BacklightTest {
    init { useTestSetup() }

    /** A typical system setting: 15 of 255. */
    private val floor = 15 / 255f

    /** A Karoo in some light: the sensor reports changes only, the activity ticks as MainActivity does. */
    private inner class Rig(val b: Backlight = Backlight(), var floor: Float = this@BacklightTest.floor) {
        var now = 1_000_000L
        var level = Float.NaN
        var night = false
        var moving = true
        var biggestUp = 0f; var biggestDown = 0f
        val log = ArrayList<String>()
        private var lux = Float.NaN
        private var nextTick = now

        fun light(v: Float) { if (v != lux) { lux = v; b.lux(now, v) } }
        /** [ms] go by in light of [v] (null: no new reading). */
        fun run(ms: Long, v: Float? = null) {
            if (v != null) light(v)
            val end = now + ms
            while (now < end) {
                if (now >= nextTick) {
                    val l = b.tick(now, floor, night, moving)
                    if (!level.isNaN()) { biggestUp = maxOf(biggestUp, l - level); biggestDown = maxOf(biggestDown, level - l) }
                    level = l
                    b.takeLog()?.let { log.add(it) }
                    nextTick = now + if (b.ramping) Backlight.STEP_MS else Backlight.IDLE_MS
                }
                now += 50
            }
        }
        /** Seconds until the level is [want], at most [withinS]; -1 if it never gets there. */
        fun secondsUntil(want: Float, withinS: Int): Float {
            val t0 = now
            while (now - t0 < withinS * 1000L) { if (level == want) return (now - t0) / 1000f; run(50) }
            return if (level == want) (now - t0) / 1000f else -1f
        }
    }

    private fun settled(lux: Float, floor: Float = this.floor, night: Boolean = false): Float =
        Rig(floor = floor).apply { this.night = night; run(60_000, lux) }.level

    @Test fun theBandsFromDarkToSun() {
        // The sensor's lux is a fifth to a tenth of a lux meter's: indoors it reads 10-20, outside at noon 1,000-14,000.
        assertEquals(floor, settled(0f)); assertEquals(floor, settled(8f))          // night, a dark room
        assertEquals(floor, settled(20f)); assertEquals(floor, settled(120f))       // indoors: the system's own level
        assertEquals(Backlight.LEVEL[1], settled(300f))                                          // dusk, deep shade
        assertEquals(Backlight.LEVEL[2], settled(1_000f))
        assertEquals(Backlight.LEVEL[3], settled(3_000f))                                        // daylight without sun on the screen
        assertEquals(Backlight.LEVEL[4], settled(7_000f))
        assertEquals(Backlight.LEVEL[5], settled(10_000f)); assertEquals(Backlight.LEVEL[5], settled(60_000f)) // the sun
        // Each band is brighter than the one before and is entered at more light.
        for (i in 1 until Backlight.LEVEL.size) { assertTrue(Backlight.LEVEL[i] > Backlight.LEVEL[i - 1]); assertTrue(Backlight.UP_LUX[i] > Backlight.UP_LUX[i - 1]) }
        assertEquals(Backlight.LEVEL.size, Backlight.UP_LUX.size)
    }

    @Test fun neverUnderTheSystemsSetting() {
        // The setting turned up by hand is the floor: the sensor can only add to it.
        assertEquals(0.4f, settled(20f, floor = 0.4f)); assertEquals(0.4f, settled(1_000f, floor = 0.4f)); assertEquals(Backlight.LEVEL[4], settled(7_000f, floor = 0.4f))
    }

    @Test fun aSilentSensorLeavesTheScreenAsItWas() {
        val r = Rig()
        r.run(120_000)
        assertEquals(floor, r.level); assertFalse(r.b.ramping); assertTrue(r.log.isEmpty()); assertEquals(-1f, r.b.luxNow)
        // Readings that are no readings count for nothing.
        r.b.lux(r.now, Float.NaN); r.b.lux(r.now, -5f); r.run(5_000)
        assertEquals(floor, r.level)
    }

    @Test fun outOfTheDarkItIsBrightInTwoSecondsWithoutAJump() {
        val r = Rig()
        r.run(30_000, 12f)
        assertEquals(floor, r.level)
        r.light(20_000f)
        val s = r.secondsUntil(Backlight.LEVEL[5], 10)
        assertTrue("full after $s s", s in 0.8f..2.6f)
        assertTrue("biggest step up ${r.biggestUp}", r.biggestUp <= Backlight.UP_PER_S * Backlight.STEP_MS / 1000f + 1e-4f)
        assertEquals(listOf("to=0.80 from=0.06 lux=20000 why=up"), r.log)
    }

    @Test fun intoTheShadeItDimsOnlyAfterFifteenSecondsAndSlowly() {
        val r = Rig()
        r.moving = false
        r.run(30_000, 20_000f)
        assertEquals(Backlight.LEVEL[5], r.level)
        r.light(20f)
        r.run(14_000); assertEquals(Backlight.LEVEL[5], r.level)                                   // nothing yet
        val s = r.secondsUntil(floor, 40)
        assertTrue("at the floor ${14 + s} s after the light went", 14 + s in 18f..30f)
        assertTrue("biggest step down ${r.biggestDown}", r.biggestDown <= Backlight.DOWN_PER_S * Backlight.STEP_MS / 1000f + 1e-4f)
        assertEquals("to=0.06 from=0.80 lux=20 why=down", r.log.last())
    }

    @Test fun treesAlongTheRoadDoNotPumpIt() {
        val r = Rig()
        r.run(10_000, 12_000f)
        val lines = r.log.size
        // Two seconds of sun, three of shade, for five minutes; then shade and sun in quick flicker.
        repeat(60) { r.run(2_000, 12_000f); r.run(3_000, 700f) }
        repeat(300) { r.run(300, 11_000f); r.run(700, 900f) }
        assertEquals(Backlight.LEVEL[5], r.level); assertEquals(0f, r.biggestDown); assertEquals(lines, r.log.size)
    }

    @Test fun aGlintInTheShadeDoesNothing() {
        val r = Rig()
        r.run(20_000, 300f)
        assertEquals(Backlight.LEVEL[1], r.level)
        repeat(20) { r.run(400, 30_000f); r.run(5_000, 300f) }
        assertEquals(Backlight.LEVEL[1], r.level); assertEquals(1, r.log.size)
    }

    @Test fun lightAroundAThresholdChangesTheLevelOnce() {
        val r = Rig()
        r.run(20_000, 1_500f)
        assertEquals(Backlight.LEVEL[2], r.level)
        // Around the 2,000 of the next band, 30 % either way, for ten minutes.
        var x = 7
        repeat(600) { x = (x * 31 + 11) % 1000; r.run(1_000, 1_400f + 1_200f * x / 1000f) }
        assertEquals(Backlight.LEVEL[3], r.level); assertEquals(2, r.log.size)
    }

    @Test fun aHandOverTheSensorWhileRidingDoesNotDimIt() {
        val r = Rig()
        r.moving = true
        r.run(20_000, 8_000f)
        assertEquals(Backlight.LEVEL[4], r.level)
        r.run(40_000, 2f)                                                           // a sleeve, a hand, a short tunnel
        assertEquals(Backlight.LEVEL[4], r.level)
        r.run(20_000, 8_000f); r.run(45_000, 0f)
        assertEquals(Backlight.LEVEL[4], r.level); assertEquals(0f, r.biggestDown)
        // Dark for more than a minute is dark: it gives way, to what the screen had before all this.
        r.run(40_000)
        assertEquals(floor, r.level)
        // Standing (indoors at the end of a ride) there is no such patience.
        val g = Rig(); g.moving = false
        g.run(20_000, 8_000f); g.run(30_000, 2f)
        assertEquals(floor, g.level)
        // Shade that is not darkness is the fifteen-second rule, riding or not.
        val s = Rig(); s.moving = true
        s.run(20_000, 8_000f); s.run(30_000, 200f)
        assertEquals(Backlight.LEVEL[1], s.level)
    }

    @Test fun atNightTheSensorHasNoSay() {
        assertEquals(floor, settled(20_000f, night = true))                         // a floodlit crossing, a car's headlights
        val r = Rig()
        r.run(20_000, 3_000f); assertEquals(Backlight.LEVEL[3], r.level)
        r.night = true; r.run(20_000); assertEquals(floor, r.level)
        assertEquals("to=0.06 from=0.40 lux=3000 why=night", r.log.last())
        assertTrue(r.biggestDown <= Backlight.DOWN_PER_S * Backlight.STEP_MS / 1000f + 1e-4f)
        r.night = false; r.run(5_000); assertEquals(Backlight.LEVEL[3], r.level)
        assertEquals("to=0.40 from=0.06 lux=3000 why=day", r.log.last())
    }

    @Test fun theScreenComingOnBeginsFromTheFloorAndTheFirstReadingCounts() {
        val r = Rig()
        r.run(20_000, 12_000f); assertEquals(Backlight.LEVEL[5], r.level)
        r.b.reset()
        assertEquals(floor, r.b.tick(r.now, floor, night = false, moving = false)); assertFalse(r.b.ramping); assertNull(r.b.takeLog())
        // The sensor's first word after the screen comes on is taken at once (no waiting for it to last).
        r.b.lux(r.now, 12_000f)
        r.level = Float.NaN
        val s = r.secondsUntil(Backlight.LEVEL[5], 5)
        assertTrue("full after $s s", s in 0.3f..1.8f)
        assertEquals("to=0.80 from=0.06 lux=12000 why=start", r.log.last())
    }

    @Test fun aLongGapBetweenTicksIsOneStepNotAJump() {
        val b = Backlight()
        b.lux(0, 20_000f)
        assertEquals(floor, b.tick(0, floor, false, false), 0.09f)
        val after = b.tick(60_000, floor, false, false)
        assertTrue("$after", after <= floor + 2 * Backlight.UP_PER_S * Backlight.STEP_MS / 1000f + 1e-4f); assertTrue(b.ramping)
    }

    @Test fun aValueForcedFromAdbStandsInForTheSensorAndGivesWay() {
        val r = Rig()
        r.moving = false
        r.run(10_000, 15f); assertEquals(floor, r.level)
        r.b.force(r.now, 8_000f)
        r.run(5_000, 16f); r.run(5_000, 14f)                                         // the desk's own light goes on being reported
        assertEquals(Backlight.LEVEL[4], r.level); assertEquals(8_000f, r.b.luxNow)
        r.b.force(r.now, null)
        assertEquals(14f, r.b.luxNow)                                               // the sensor's last word, though it says nothing new
        r.run(40_000); assertEquals(floor, r.level)
        // Forgotten, it ends by itself.
        r.b.force(r.now, 20_000f); r.run(60_000); assertEquals(Backlight.LEVEL[5], r.level)
        r.run(Backlight.FORCE_MS); assertEquals(floor, r.level)
    }

    /**
     * A daylight ride of about 19 minutes, from real sensor readings about every ten seconds (minute:second=lux). What the
     * screen would have had, and what that costs at a measured 135 mA per unit of window brightness (the screen draws 41 mA
     * at the system's level and 168 mA at full).
     */
    @Test fun aRideInChangingDaylight() {
        val lines = ("07:57=154 08:11=19 08:21=3050 08:33=5575 08:43=5936 08:54=5500 09:05=5816 09:15=5121 09:26=7429 09:36=806 09:46=3627 09:59=5265 " +
            "10:17=9111 10:33=10341 10:43=13815 11:07=10511 11:18=12101 15:29=10886 18:43=9678 19:29=6488 21:00=8359 21:10=8968 21:36=10062 21:49=8593 " +
            "22:00=8586 22:11=12712 22:21=6318 22:32=3894 22:43=9013 22:53=1913 23:04=1609 23:14=3200 23:25=936 23:35=4702 23:45=1917 23:57=5857 " +
            "24:07=2409 24:20=7937 24:32=5279 24:44=6639 24:55=5501 25:06=8612 25:17=3725 25:27=6445 25:37=3107 25:49=5411 25:59=2942 26:09=2331 26:20=1289 26:38=16")
            .split(" ").map { it.split("=", ":").let { (m, s, lux) -> (m.toInt() * 60 + s.toInt()) * 1000L to lux.toFloat() } }
        val r = Rig()
        r.moving = true
        var sum = 0.0; var n = 0
        val t0 = lines.first().first
        for ((i, line) in lines.withIndex()) {
            r.light(line.second)
            val until = if (i + 1 < lines.size) lines[i + 1].first else line.first + 10_000
            while (r.now - 1_000_000L < until - t0) { r.run(1_000); sum += r.level; n++ }
        }
        val mean = sum / n
        val extraMa = (mean - floor) * 135
        println("BL daylight ride: ${n / 60} min, mean window brightness %.2f, %d changes of level, about +%.0f mA over the system's level".format(mean, r.log.size, extraMa))
        r.log.forEach { println("BL   $it") }
        assertTrue("mean $mean", mean in 0.5..0.95)
        assertTrue("${r.log.size} changes", r.log.size <= 12)
        assertTrue(r.biggestUp <= Backlight.UP_PER_S * Backlight.STEP_MS / 1000f + 1e-4f)
    }
}
