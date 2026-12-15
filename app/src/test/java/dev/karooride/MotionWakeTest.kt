package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Waking on movement in a ride that is not over ([MotionWake]), and the metres ridden before the wake ([RideEngine.bridgeNextFix]). */
class MotionWakeTest {
    init { useTestSetup() }

    private val min = 60_000L
    private val t0 = 1_705_800_000_000L

    @Test fun anOpenRideIsWokenByMovementAndGoesOn() {
        val m = MotionWake()
        assertEquals("armed stood=15min false=0", m.sleep(t0, t0 - 15 * min, charging = false)); assertTrue(m.armed)
        val (act, text) = m.motion(t0 + 2 * min, charging = false)
        assertEquals(MotionWake.Act.WAKE, act); assertEquals("stood=17min", text); assertTrue(m.proving); assertFalse(m.armed)
        // GPS takes a moment; then it sees riding: the wake stands.
        assertEquals(MotionWake.Act.NONE, m.tick(t0 + 2 * min + 1000, riding = false))
        assertEquals(MotionWake.Act.CONFIRMED, m.tick(t0 + 2 * min + 4000, riding = true))
        assertFalse(m.proving); assertEquals(MotionWake.Act.NONE, m.tick(t0 + 9 * min, riding = false))
    }

    @Test fun withoutAnOpenRideNothingWakesIt() {
        // On the shelf, in a bag, in the car between rides: the ride was ended, or never begun.
        val m = MotionWake()
        assertEquals("off no-ride", m.sleep(t0, 0, charging = false)); assertFalse(m.armed)
        assertEquals(MotionWake.Act.NONE, m.motion(t0 + min, false).first)
        // A ride nobody ended that has stood its two hours is over too (the app ends it at the next wake).
        assertEquals("off ride-stood-125min", m.sleep(t0, t0 - 125 * min, false)); assertFalse(m.armed)
        // Armed at fifteen minutes, moved at two hours and ten: too late, and not asked for again.
        m.sleep(t0, t0 - 15 * min, false)
        val late = m.motion(t0 + 115 * min, false)
        assertEquals(MotionWake.Act.NONE to "ignored ride-stood-130min", late); assertFalse(m.armed)
    }

    @Test fun notOnTheCharger() {
        val m = MotionWake()
        assertEquals("off charger", m.sleep(t0, t0 - 15 * min, charging = true)); assertFalse(m.armed)
        // Plugged in after it fell asleep (a power bank in the bag, the car): ignored, but asked for again, for the cable may come off.
        m.sleep(t0, t0 - 15 * min, false)
        assertEquals(MotionWake.Act.NONE to "ignored charger", m.motion(t0 + min, charging = true)); assertTrue(m.armed)
        assertEquals(MotionWake.Act.WAKE, m.motion(t0 + 5 * min, charging = false).first)
    }

    @Test fun aBumpGoesBackToSleepInAMinuteAndFiveOfThemEndIt() {
        val m = MotionWake()
        var t = t0
        var awakeMs = 0L
        repeat(5) { n ->
            assertTrue(m.sleep(t, t0 - 15 * min, false).startsWith("armed"))
            t += 3 * min
            assertEquals(MotionWake.Act.WAKE, m.motion(t, false).first)
            val woke = t
            var act = MotionWake.Act.NONE
            while (act == MotionWake.Act.NONE) { t += 1000; act = m.tick(t, riding = false) }
            assertEquals(MotionWake.Act.SLEEP_AGAIN, act); assertEquals(60_000L, t - woke); awakeMs += t - woke
            assertEquals(n + 1, m.falseWakes)
        }
        // The bike is being worked on, or the Karoo is in a pocket: no more of it, five minutes awake at most.
        assertEquals("off false-wakes=5", m.sleep(t, t0 - 15 * min, false)); assertFalse(m.armed); assertEquals(5 * min, awakeMs)
        // A button says the rider is there: everything starts afresh, and the count begins again.
        m.touched()
        assertTrue(m.sleep(t + 16 * min, t - min, false).startsWith("armed")); assertEquals(0, m.falseWakes)
    }

    @Test fun aButtonWhileItIsProvingMakesItAnOrdinaryWake() {
        val m = MotionWake()
        m.sleep(t0, t0 - 15 * min, false); m.motion(t0 + min, false)
        m.touched()
        assertFalse(m.proving); assertEquals(MotionWake.Act.NONE, m.tick(t0 + 5 * min, riding = false))
    }

    // ---- the ROM kept in its ride state through an armed sleep ([SleepHold]) ----

    /** What RideService does with it, in the order it does it: the words that would go to the ROM and the alarm. */
    private class Rom(val hold: SleepHold) {
        val said = ArrayList<String>()
        fun sleep(m: MotionWake, now: Long, lastMoving: Long, charging: Boolean = false) { said += "stop"; m.sleep(now, lastMoving, charging); said += "sync"; hold.sleep(m.armed, lastMoving + 120 * 60_000L) }
        fun synced(now: Long) { if (hold.synced(now) == SleepHold.Do.HOLD) said += "start alarm@${(hold.until - 1_705_800_000_000L) / 60_000}" }
        fun wake() { if (hold.wake() == SleepHold.Do.RELEASE) said += "stop" }
        fun alarm(now: Long) { if (hold.alarm(now) == SleepHold.Do.RELEASE) said += "stop" }
    }

    @Test fun anArmedSleepKeepsTheRideStateAndSaysItOnlyAfterTheSync() {
        // A stop of forty minutes: without this the ROM switches the Karoo off ten minutes after the screen, and nothing wakes it.
        val m = MotionWake(); val r = Rom(SleepHold())
        r.sleep(m, t0, t0 - 15 * min)
        assertEquals("stop first (Wi-Fi back), then the sync; nothing more until it is through", listOf("stop", "sync"), r.said); assertFalse(r.hold.held)
        r.synced(t0 + 50_000)                                         // 45 s of waiting for Wi-Fi and an upload later
        assertEquals(listOf("stop", "sync", "start alarm@105"), r.said); assertTrue(r.hold.held)
        // Riding on: movement wakes it, and the awake Karoo says for itself when a ride is on (after three minutes of riding).
        assertEquals(MotionWake.Act.WAKE, m.motion(t0 + 25 * min, false).first); r.wake()
        assertEquals("stop", r.said.last()); assertFalse(r.hold.held)
        // A bump instead: asleep again, and held again, in the same order.
        val n = MotionWake(); val q = Rom(SleepHold())
        q.sleep(n, t0, t0 - 15 * min); q.synced(t0 + 1000); n.motion(t0 + 5 * min, false); q.wake()
        while (n.tick(t0 + 5 * min + 1000L * q.said.size, false) == MotionWake.Act.NONE && q.said.size < 500) q.said += "."
        q.said.removeAll { it == "." }
        q.sleep(n, t0 + 6 * min, t0 - 15 * min); q.synced(t0 + 6 * min + 2000)
        assertEquals(listOf("stop", "sync", "start alarm@105", "stop", "stop", "sync", "start alarm@105"), q.said)
    }

    @Test fun theHoldEndsWithTheArming() {
        // Two hours after the ride last moved: the alarm takes it back, and the ROM may power off as it always does.
        val m = MotionWake(); val r = Rom(SleepHold())
        r.sleep(m, t0, t0 - 15 * min); r.synced(t0 + 1000)
        r.alarm(t0 + 60 * min); assertTrue("an alarm that is early changes nothing", r.hold.held)
        r.alarm(t0 + 105 * min); assertFalse(r.hold.held); assertEquals("stop", r.said.last())
        assertEquals(MotionWake.Act.NONE, m.motion(t0 + 110 * min, false).first)      // and movement after that wakes nothing
        r.wake(); r.alarm(t0 + 200 * min); assertEquals("released once", 2, r.said.count { it == "stop" })
        // No open ride, the charger, five false wakes: not armed, never held.
        for ((last, charging) in listOf(0L to false, t0 - 15 * min to true, t0 - 130 * min to false)) {
            val x = Rom(SleepHold()); x.sleep(MotionWake(), t0, last, charging); x.synced(t0 + 1000)
            assertEquals(listOf("stop", "sync"), x.said); assertFalse(x.hold.held)
        }
        // Woken before the sync was through (a button in the first seconds): nothing was said, nothing is taken back.
        val y = Rom(SleepHold()); y.sleep(MotionWake(), t0, t0 - 15 * min); y.wake(); y.synced(t0 + 1000)
        assertEquals(listOf("stop", "sync"), y.said)
        // A sync that took until the two hours were over: no hold for nothing.
        val z = Rom(SleepHold()); z.sleep(MotionWake(), t0, t0 - 119 * min); z.synced(t0 + 2 * min)
        assertFalse(z.hold.held)
    }
}
