package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ride core: what counts as riding, where a ride ends, what the log file does. Pure JVM. */
class RideCoreTest {
    init { useTestSetup() }


    /** Cycling Power Measurement with crank data: flags 0x0020, watts, crank revolutions, crank event time (1/1024 s). */
    private fun power(watts: Int, revs: Int, time1024: Int) = byteArrayOf(0x20, 0, (watts and 0xff).toByte(), (watts shr 8).toByte(),
        (revs and 0xff).toByte(), (revs shr 8).toByte(), (time1024 and 0xff).toByte(), (time1024 shr 8 and 0xff).toByte())

    // ---- riding before GPS has a fix ----

    /**
     * A Karoo switched on just before rolling off can need over a minute for the first fix with an accuracy under 20 m
     * (101 s measured, the cranks turning in 79 of them). With GPS alone none of that would count as riding.
     */
    @Test fun cranksCountOnlyWhileGpsCannotSay() {
        val e = RideEngine()
        var t = 1_704_000_000_000L; var revs = 0; var clock = 0
        fun second(pedal: Boolean, fix: (() -> Unit)? = null): RideState {
            if (pedal) { revs++; clock = (clock + 700) and 0xffff }          // one revolution every 0.68 s: 88 rpm
            e.onPower(t, power(if (pedal) 200 else 0, revs, clock)); fix?.invoke()
            t += 1000
            return e.tick(t, "", 0, emptyList(), emptyList(), 0)
        }
        // No fix at all (just switched on indoors): pedalling is riding, from the second pedal stroke on.
        repeat(20) { second(pedal = true) }
        var s = second(pedal = true)
        assertTrue(s.moving); assertTrue("time ${s.elapsedS}", s.elapsedS in 19..21); assertEquals(200, s.powerAvg); assertEquals(0.0, s.distanceKm, 0.0)
        assertTrue(e.movingBlind)
        // Coasting without a fix: nothing says the bike moves.
        repeat(5) { s = second(pedal = false) }
        assertTrue(!s.moving)
        val blindS = s.elapsedS
        // A poor fix (90 m, no speed: what the receiver gives for the first minute) is no better than none.
        repeat(10) { s = second(pedal = true) { e.onGps(t, 33.31, -116.94, 10.0, 90.0, 0.0, 0.0) } }
        assertTrue(s.moving); assertTrue(e.movingBlind); assertTrue("time ${s.elapsedS}", s.elapsedS - blindS in 8..10)
        // A good fix that says "standing": turning the cranks at the lights, or on a work stand, is not riding.
        val standingS = s.elapsedS
        repeat(10) { s = second(pedal = true) { e.onGps(t, 33.31, -116.94, 10.0, 4.0, 0.0, 0.0) } }
        assertTrue(!s.moving); assertTrue(!e.movingBlind); assertTrue("time ${s.elapsedS} after $standingS", s.elapsedS - standingS <= 1)
        // A good fix that says "moving": GPS decides, pedalling or not, and distance is counted.
        repeat(10) { s = second(pedal = false) { e.onGps(t, 33.31, -116.94, 10.0, 4.0, 8.0, 90.0) } }
        assertTrue(s.moving); assertTrue(!e.movingBlind); assertTrue("distance ${s.distanceKm}", s.distanceKm * 1000 in 64.0..80.0)
        // A tunnel: the fix is gone for 30 s while the rider pedals on. The ride clock goes on; the gradient does not invent anything afterwards.
        val before = s.elapsedS
        repeat(30) { s = second(pedal = true) }
        assertTrue("time in the tunnel ${s.elapsedS - before}", s.elapsedS - before in 24..30)
        assertEquals(0.0, s.gradePct, 0.0)
    }

    // ---- the numbers ----

    /** The pedals' battery dies an hour in: the second hour was not ridden at 0 W. */
    @Test fun aPowerMeterThatIsGoneDoesNotDiluteTheAverage() {
        val e = RideEngine()
        var t = 1_704_000_000_000L; var s = RideEngine.ZERO
        fun second(watts: Int?) {
            e.onGps(t, 33.31, -116.94, 10.0, 4.0, 8.0, 90.0)
            if (watts != null) e.onPower(t, byteArrayOf(0, 0, (watts and 0xff).toByte(), (watts shr 8).toByte()))
            t += 1000; s = e.tick(t, "", 0, emptyList(), emptyList(), 0)
        }
        repeat(600) { second(200) }
        repeat(60) { second(0) }                       // coasting with the meter alive: zeros count
        assertEquals(182, s.powerAvg)
        repeat(600) { second(null) }                   // the meter is gone; the ride goes on
        assertEquals(0, s.power10s)
        assertTrue("average power after ten minutes without a meter: ${s.powerAvg}", s.powerAvg in 178..182)
        assertTrue("NP likewise: ${s.powerNp}", s.powerNp in 185..200)
        repeat(60) { second(200) }                     // new batteries: counting resumes
        assertTrue("${s.powerAvg}", s.powerAvg in 180..184)
    }

    /**
     * Asleep the barometer is not read. Overnight the air pressure falls by 2 hPa (17 m of "altitude"); in the morning
     * the rider wakes the Karoo and rolls off within seconds. The weather is not a climb.
     */
    @Test fun theWeatherOfTheNightIsNotClimbedInTheMorning() {
        val e = RideEngine()
        var t = 1_704_000_000_000L; var s = RideEngine.ZERO
        fun second(hPa: Double, speed: Double) {
            for (i in 0 until 5) e.onBaro(t + i * 200, hPa)              // the sensor reports about five times a second
            e.onGps(t, 33.31, -116.94, 10.0, 4.0, speed, 90.0)
            t += 1000; s = e.tick(t, "", 0, emptyList(), emptyList(), 0)
        }
        repeat(60) { second(1013.0, 0.0) }
        val evening = s.altitudeM
        t += 8 * 3600_000L
        repeat(3) { second(1011.0, 0.0) }
        repeat(60) { second(1011.0, 6.0) }                               // flat road
        println("CORE morning after: altitude ${"%.1f".format(evening)} -> ${"%.1f".format(s.altitudeM)}, ascent ${s.ascentM} m")
        assertEquals("ascent on a flat road", 0, s.ascentM)
        assertTrue("the altitude has followed the pressure: ${s.altitudeM - evening}", s.altitudeM - evening in 15.0..18.5)
    }

    // ---- where a ride ends ----

    @Test fun aRideThatHasStoodTwoHoursIsOverWhileItStands() {
        val b = RideBounds(RideService.NEW_RIDE_AFTER_MS)
        val t0 = 1_704_000_000_000L
        assertEquals(RideBounds.Act.NONE, b.tick(t0, false)); assertEquals(0L, b.lastMovingAt)            // no ride: nothing to end
        for (i in 1..9) b.tick(t0 + i * 1000, true)
        assertEquals("nine seconds are not yet riding", 0L, b.lastMovingAt)
        b.tick(t0 + 10_000, true); assertEquals(t0 + 10_000, b.lastMovingAt)
        // A long lunch, 1 h 59: the ride goes on.
        assertEquals(RideBounds.Act.NONE, b.tick(t0 + 10_000 + 119 * 60_000, false))
        // Two hours and a second, still standing (or just switched on, or just woken): over now, not at the next movement.
        assertEquals(RideBounds.Act.END_STALE, b.tick(t0 + 10_000 + 2 * 3600_000 + 1000, false))
    }

    /**
     * The rider wakes the Karoo, picks today's workout (or a route) and rolls off. If yesterday's ride were ended only
     * once the bike moves, its end would switch the workout off again, and the first seconds of the new ride would go
     * into the old one. So the old ride is over in the first second awake, before anything can have been chosen; and
     * when its two hours run out with a workout already chosen, the end leaves alone what was chosen since the old
     * ride last moved.
     */
    @Test fun whatIsChosenAtTheDoorSurvivesTheEndOfYesterdaysRide() {
        val hour = 3600_000L
        val lastMoved = 1_704_000_000_000L; val woken = lastMoved + 15 * hour
        val b = RideBounds(RideService.NEW_RIDE_AFTER_MS); b.lastMovingAt = lastMoved
        assertEquals("over in the first second awake", RideBounds.Act.END_STALE, b.tick(woken, false))
        b.lastMovingAt = 0L; b.streak = 0                                               // RideService.endRide
        // The workout is chosen twenty seconds later; then the ride. Nothing ends any more.
        for (i in 1..120) assertEquals(RideBounds.Act.NONE, b.tick(woken + 20_000 + i * 1000, true))
        assertTrue(b.lastMovingAt > woken)
        // Awake and standing as the two hours run out, the workout chosen five minutes before: the old ride ends without it.
        val end = "after 120 min standing"
        assertTrue(!Routes.endsWithRide(end, chosenAt = lastMoved + 2 * hour - 300_000, lastMovingAt = lastMoved))
        // A workout that was ridden in the old ride ends with it; and the menu's END RIDE ends whatever is on.
        assertTrue(Routes.endsWithRide(end, chosenAt = lastMoved - hour, lastMovingAt = lastMoved))
        assertTrue(Routes.endsWithRide("button", chosenAt = lastMoved + 60_000, lastMovingAt = lastMoved))
    }

    // ---- the log file ----

    /**
     * One file per process start, and a Karoo left on the cable keeps one process for days (asleep it still writes the
     * day/night line twice a day). One log would then hold several days and every ride in them. So an old file is
     * closed and the next line begins a new one.
     */
    @Test fun aLogFileIsClosedWhenItIsOldAndTheNextLineBeginsANewOne() {
        val dir = java.nio.file.Files.createTempDirectory("ridelogs").toFile()
        Recorder.close()
        try {
            Recorder.open(dir)
            Recorder.rec("start version=test"); Recorder.rec("sleep after 15 min idle"); Recorder.flush()
            val first = Recorder.file!!
            Recorder.rotateAfterMs = 24 * 3600_000L
            Recorder.rec("ui night sun=-2.0"); Recorder.flush()
            assertEquals("not before its time", first, Recorder.file)
            Thread.sleep(1100)                                         // the file name carries the second
            Recorder.rotateAfterMs = 1000                              // "older than a day", in test time
            Recorder.rec("ui day sun=-1.0"); Recorder.rec("wake"); Recorder.flush()
            val second = Recorder.file!!
            assertTrue("a new file: ${first.name} then ${second.name}", second.name > first.name)
            assertTrue(Regex("ride-\\d{8}-\\d{6}\\.log").matches(second.name))
            val a = first.readLines(); val b = second.readLines()
            assertEquals(listOf("start version=test", "sleep after 15 min idle", "ui night sun=-2.0"), a.map { it.substringAfter(' ') })
            assertEquals(listOf("ui day sun=-1.0", "wake"), b.map { it.substringAfter(' ') })
            assertTrue("the closed file ends on a whole line", first.readText().endsWith("\n"))
            assertEquals("what Drop may send of the open file", second.length(), Recorder.flushed)
        } finally { Recorder.close(); dir.deleteRecursively() }
    }
}
