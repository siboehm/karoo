package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [Motion], the one definition of moving, on fixes written by hand (the numbers are from real logs). */
class MotionTest {
    init { useTestSetup() }

    private class Run(val m: Motion = Motion(), var t: Long = 1_000_000L) {
        /** One fix a second for [seconds]; returns how many of them were movement. */
        fun fixes(seconds: Int, spd: Double, sacc: Double, acc: Double = 6.0): Int {
            var n = 0
            repeat(seconds) { t += 1000; if (m.speed(t, spd, acc, sacc) > Motion.MOVING_MS) n++ }
            return n
        }
    }

    @Test fun driftIndoorsIsNotMovement() {
        val r = Run()
        // Standing indoors, the chip reports 4.2 m/s with an uncertainty of 4.7, 3.2 with 4.6, 1.9 with 9.4 ...
        assertEquals(0, r.fixes(2, 4.22, 4.70) + r.fixes(1, 3.19, 4.60) + r.fixes(5, 1.90, 9.43) + r.fixes(60, 0.3, 2.3))
        // ... 18 s at a held 1.44 m/s for which it states no uncertainty at all ...
        assertEquals(0, r.fixes(18, 1.44, -1.0))
        // ... and single fixes just over their uncertainty, never three on end.
        assertEquals(0, r.fixes(1, 2.21, 1.79) + r.fixes(30, 1.6, 3.1) + r.fixes(2, 1.70, 1.66) + r.fixes(30, 1.9, 6.0))
    }

    @Test fun aSureFixRollsAtOnce() {
        val r = Run()
        assertEquals(0, r.fixes(60, 0.0, 1.2))
        assertEquals(5, r.fixes(5, 3.65, 1.34))          // rolling off
    }

    @Test fun pushingTheBikeRollsFromTheThirdBelievedFix() {
        val r = Run()
        assertEquals(0, r.fixes(60, 0.0, 1.2))
        // Pushing: 1.3 to 1.4 m/s with an uncertainty of 0.7 to 1.0, so the speed is never twice the uncertainty.
        assertEquals(598, r.fixes(600, 1.34, 0.9))
    }

    @Test fun aSlowClimbUnderTreesDoesNotFlicker() {
        val r = Run()
        r.fixes(10, 4.0, 0.8)
        // Ten minutes at 1.2 m/s where four fixes in five fall below their uncertainty: all of it is movement.
        var n = 0
        repeat(120) { n += r.fixes(4, 1.2, 1.6) + r.fixes(1, 1.2, 1.1) }
        assertEquals(600, n)
        // And a real stop is one within the second (speed 0), whatever the memory.
        assertEquals(0, r.fixes(30, 0.0, 0.5))
    }

    @Test fun rollingEndsAMinuteAfterTheLastBelievedFix() {
        val r = Run()
        r.fixes(10, 4.0, 0.8)
        assertEquals(60, r.fixes(60, 1.5, 3.0))          // within the minute drift-like fixes still count
        assertEquals(0, r.fixes(600, 1.5, 3.0))          // and then no more, for as long as it goes on
    }

    @Test fun aPoorFixSaysNothingAndBreaksTheRun() {
        val r = Run()
        assertEquals(0, r.fixes(10, 5.0, 0.5, acc = 25.0))
        assertEquals(0, r.fixes(2, 1.3, 0.9) + r.fixes(1, 1.3, 0.9, acc = 25.0) + r.fixes(2, 1.3, 0.9))
        assertEquals(1, r.fixes(1, 1.3, 0.9))
    }

    @Test fun believedFixesAcrossAGapAreNotOnEnd() {
        val r = Run()
        r.fixes(2, 1.3, 0.9); r.t += 10_000
        assertEquals(0, r.fixes(2, 1.3, 0.9))
        assertEquals(1, r.fixes(1, 1.3, 0.9))
    }

    @Test fun theEngineTakesMovingFromIt() {
        val e = RideEngine(); var t = 1_000_000L
        fun second(spd: Double, sacc: Double): RideState { t += 1000; e.onGps(t, 33.3, -116.9, 10.0, 6.0, spd, 90.0, sacc); return e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        repeat(30) { val s = second(3.2, 4.6); assertFalse(s.moving); assertEquals(0.0, s.speedKmh, 0.0) }     // drift is not shown as speed either
        assertEquals(0, e.movingS); assertEquals(0.0, e.distanceM, 0.0)
        assertTrue(second(3.2, 1.2).moving)
        repeat(9) { second(3.2, 1.2) }
        assertEquals(10, e.movingS); assertEquals(32.0, e.distanceM, 0.1)
    }
}
