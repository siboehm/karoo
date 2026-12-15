package dev.karooride

import dev.karooride.WorkoutEngine.Kind
import dev.karooride.WorkoutEngine.Phase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every rule of [WorkoutEngine], one at a time. FTP 300 throughout, so 0.92 is 276 W and its band 267–285. */
class WorkoutEngineTest {
    init { useTestSetup() }

    private val ftp = 300
    private fun warm(s: Int = 60) = WorkoutStep("warmup", s, 0.5, 0.5)
    private fun rest(s: Int = 30) = WorkoutStep("recovery", s, 0.4, 0.4)
    private fun work(s: Int = 120, lo: Double = 0.92, hi: Double = lo) = WorkoutStep("work", s, lo, hi)
    private fun cool(s: Int = 30) = WorkoutStep("cooldown", s, 0.4, 0.3, ramp = true)

    private class Run(val e: WorkoutEngine, val ftp: Int) {
        val log = ArrayList<String>(); val kinds = ArrayList<Kind>()
        fun take(evs: List<WorkoutEngine.Ev>) { for (ev in evs) { kinds.add(ev.kind); if (ev.log.isNotEmpty()) log.add(ev.log) } }
        /** [n] seconds at [w] watts. */
        fun ride(n: Int, w: Int, moving: Boolean = true, pedalling: Boolean = w > 0) { repeat(n) { take(e.tick(w, moving, ftp, pedalling)) } }
        fun feed(vararg w: Int) { for (x in w) take(e.tick(x, true, ftp)) }
        fun last(prefix: String) = log.last { it.startsWith(prefix) }
        fun count(prefix: String) = log.count { it.startsWith(prefix) }
    }
    private fun run(vararg steps: WorkoutStep, policy: WorkoutPolicy = WorkoutPolicy.OUTDOOR) = Run(WorkoutEngine(steps.toList(), policy), ftp)

    @Test fun timedStepsCountOnlyWhileMoving() {
        val r = run(warm(60), rest(30), cool(30))
        r.ride(20, 150); assertEquals(20, r.e.t)
        r.ride(100, 0, moving = false); assertEquals(20, r.e.t); assertEquals(Phase.RUN, r.e.phase)        // a stop: the warm-up waits, nothing else
        r.ride(40, 150); assertEquals(1, r.e.index); assertEquals(0, r.e.t)
        assertEquals("start n=2 type=recovery s=30 lo=111 hi=129 by=clock", r.last("start"))
        // Three pips into each change the clock makes, the change itself, and three into the end.
        assertEquals(listOf(Kind.COUNT, Kind.COUNT, Kind.COUNT, Kind.NOTE, Kind.STEP), r.kinds)
        r.ride(30, 100); r.ride(30, 90)
        assertTrue(r.e.done); assertNull(r.e.snap()); assertEquals(Kind.DONE, r.kinds.last())
        assertEquals("done s=120 held=0", r.log.last())
        assertEquals(listOf(60, 30, 30), r.e.results.map { it.s })
    }

    @Test fun hardWorkWaitsForTheRiderAndStartsWhereTheEffortBegan() {
        val r = run(rest(30), work(120), rest(30))
        r.ride(30, 110)
        assertEquals(Phase.READY, r.e.phase); assertEquals(1, r.e.index); assertEquals("ready n=2", r.log.last())
        assertFalse("no countdown into READY", Kind.COUNT in r.kinds)
        r.ride(40, 120)                                              // the rider waits: nothing happens, the wait counts up
        assertEquals(Phase.READY, r.e.phase); assertEquals(40, r.e.waited); assertEquals(0, r.e.arming)
        r.ride(7, 280)                                               // on the power, not yet certain: shown as arming
        assertEquals(Phase.READY, r.e.phase); assertEquals(7, r.e.arming); assertEquals(7, r.e.snap()!!.armingS)
        r.ride(1, 280)                                               // the eighth second settles it, and the step is eight seconds old
        assertEquals(Phase.RUN, r.e.phase); assertEquals(8, r.e.t); assertEquals(112, r.e.snap()!!.leftS)
        assertEquals("start n=2 type=work s=120 lo=267 hi=285 by=effort back=8 waited=40", r.last("start"))
        assertEquals(Kind.WORK_START, r.kinds.last())
        r.ride(112, 278)
        // The step's result covers the whole effort from its first second.
        val res = r.e.results[1]; assertEquals(120, res.s); assertEquals(278, res.avg); assertEquals("time", res.why)
        assertEquals(Kind.WORK_END, r.kinds.last { it != Kind.NOTE })
    }

    @Test fun aSlowRiseIsCountedFromWhereItBecameAnEffort() {
        val r = run(rest(10), work(120))
        r.ride(10, 100)
        // Power creeping up: 195 and 200 are above the floor (193) but drag the mean under 0.9 x 276 = 248.
        r.feed(195, 200, 205, 215, 240, 270, 280, 280)
        assertEquals(Phase.READY, r.e.phase)
        r.feed(280); assertEquals(Phase.READY, r.e.phase)
        r.feed(280)
        assertEquals(Phase.RUN, r.e.phase); assertEquals(8, r.e.t)
        assertTrue(r.last("start"), r.last("start").contains("by=effort back=8 "))       // the two creeping seconds are not the interval's
    }

    @Test fun aDipOfTwoSecondsDoesNotBreakTheStart() {
        val r = run(rest(10), work(120))
        r.ride(10, 100)
        r.feed(300, 300, 150, 150, 300, 300, 300, 300)               // a gear change
        assertEquals(Phase.RUN, r.e.phase); assertTrue(r.last("start").contains("back=8"))
        val q = run(rest(10), work(120))
        q.ride(10, 100)
        q.feed(300, 300, 150, 150, 150, 300, 300, 300, 300, 300)     // three seconds off: that was not the start
        assertEquals(Phase.READY, q.e.phase); assertEquals(5, q.e.arming)
    }

    @Test fun aKickOutOfACornerIsTakenBack() {
        // Eight hard seconds, then riding along at 200 W: it looked like a start, and is one no longer after 30 s.
        val r = run(rest(10), work(120))
        r.ride(10, 100); r.ride(8, 500)
        assertEquals(Phase.RUN, r.e.phase)
        r.ride(21, 200); assertEquals(Phase.RUN, r.e.phase)
        r.ride(1, 200)
        assertEquals(Phase.READY, r.e.phase); assertEquals(0, r.e.t); assertEquals("takeback n=2 s=30 avg=280", r.log.last())
        assertEquals(Kind.READY, r.kinds.last())
        assertTrue(r.e.results.none { it.index == 1 })               // nothing of it is kept as a result
        assertEquals(30, r.e.waited)                                 // the wait goes on counting from where it was
        // And power that goes away altogether inside the 30 s takes it back too, instead of holding.
        val q = run(rest(10), work(120))
        q.ride(10, 100); q.ride(8, 500); q.ride(11, 20)
        assertEquals(Phase.READY, q.e.phase); assertEquals(1, q.count("takeback"))
        // So does a rise in the road: 40 s at the target, then nothing. Inside the first minute that was not an interval.
        val h = run(rest(10), work(120))
        h.ride(10, 100); h.ride(40, 280); h.ride(11, 20)
        assertEquals(Phase.READY, h.e.phase); assertEquals(1, h.count("takeback"))
        // A real start is kept, and after the first minute a drop is a hold like any other.
        val k = run(rest(10), work(120))
        k.ride(10, 100); k.ride(70, 280); k.ride(11, 20)
        assertEquals(Phase.HOLD, k.e.phase); assertEquals(0, k.count("takeback"))
    }

    @Test fun workBelowTheEffortLimitStartsByTheClock() {
        // Tempo at 80 %: getting on that power cannot be told from riding along, so the clock starts it, with the countdown.
        val r = run(rest(30), work(120, 0.80), rest(30))
        assertFalse(r.e.gated(1))
        r.ride(30, 110)
        assertEquals(Phase.RUN, r.e.phase); assertEquals(1, r.e.index)
        assertEquals("start n=2 type=work s=120 lo=231 hi=249 by=clock", r.last("start"))
        assertEquals(listOf(Kind.COUNT, Kind.COUNT, Kind.COUNT, Kind.NOTE, Kind.WORK_START), r.kinds)
        assertTrue(WorkoutEngine(listOf(rest(), work(60, 0.85))).gated(1))
        assertFalse(WorkoutEngine(listOf(rest(), work(60, 0.84))).gated(1))
    }

    @Test fun theButtonStartsAtThePress() {
        val r = run(rest(90), work(120), rest(30))
        r.ride(20, 110)
        assertFalse(r.e.canGo); assertTrue(r.e.go("karoo").isEmpty()); assertEquals(0, r.e.index)     // 70 s of recovery left: a slip of the thumb
        r.ride(20, 110)
        assertTrue(r.e.canGo)                                        // inside the last minute: the work starts early
        r.take(r.e.go("karoo"))
        assertEquals(Phase.RUN, r.e.phase); assertEquals(1, r.e.index); assertEquals(0, r.e.t)
        assertTrue(r.log[r.log.size - 2], r.log[r.log.size - 2].startsWith("end n=1 type=recovery s=40 of=90") && r.log[r.log.size - 2].endsWith("why=early"))
        assertEquals("start n=2 type=work s=120 lo=267 hi=285 by=karoo back=0 waited=0", r.log.last())
        // A start by hand is not on probation: the rider said so.
        r.ride(35, 180); assertEquals(Phase.RUN, r.e.phase); assertEquals(35, r.e.t)
        // In READY the hood button does the same, and beats a detector that was halfway there.
        val q = run(rest(10), work(120))
        q.ride(10, 100); q.ride(5, 300); assertEquals(5, q.e.arming)
        q.take(q.e.go("hood"))
        assertEquals(Phase.RUN, q.e.phase); assertEquals(0, q.e.t); assertTrue(q.log.last().contains("by=hood back=0 waited=5"))
        // In a work step it does nothing.
        assertFalse(q.e.canGo); assertTrue(q.e.go("karoo").isEmpty())
    }

    @Test fun workHoldsWhenThePowerGoesAndTheLowSecondsAreNotCounted() {
        val r = run(rest(10), work(300))
        r.ride(10, 100); r.take(r.e.go("karoo")); r.ride(60, 280)
        r.ride(10, 60)                                               // ten seconds under half the target (138 W): still counting
        assertEquals(Phase.RUN, r.e.phase); assertEquals(70, r.e.t)
        r.ride(1, 60)                                                // the eleventh: hold, and those eleven are taken back
        assertEquals(Phase.HOLD, r.e.phase); assertEquals(60, r.e.t); assertEquals("hold n=2 why=power at=60", r.log.last())
        assertEquals(280, r.e.snap()!!.stepAvg); assertEquals(11, r.e.snap()!!.heldS)
        r.ride(20, 40); assertEquals(60, r.e.t); assertEquals(31, r.e.snap()!!.heldS)
        r.ride(2, 270); assertEquals(Phase.HOLD, r.e.phase)
        r.ride(1, 270)                                               // three seconds back on it: goes on, and they count
        assertEquals(Phase.RUN, r.e.phase); assertEquals(63, r.e.t); assertEquals("resume n=2 by=effort held=31", r.log.last())
        // A short dip is not a hold.
        r.ride(8, 60); r.ride(5, 280); assertEquals(Phase.RUN, r.e.phase); assertEquals(76, r.e.t)
        // Standing still is one at once; the button resumes.
        r.ride(1, 0, moving = false)
        assertEquals(Phase.HOLD, r.e.phase); assertEquals("hold n=2 why=stop at=76", r.log.last())
        r.take(r.e.go("touch")); assertEquals(Phase.RUN, r.e.phase); assertTrue(r.log.last().startsWith("resume n=2 by=touch"))
        r.ride(224, 280)
        val res = r.e.results[1]; assertEquals(300, res.s); assertTrue("held ${res.held}", res.held in 30..40)
    }

    @Test fun onThePowerIsRidingWhateverGpsSays() {
        // Fixes with an accuracy over 20 m can last 12 s or 34 s on a ride at 22 km/h (measured). RideEngine takes such a
        // fix for standing; an interval that is being ridden on the power must not stop for it.
        val r = run(rest(10), work(300))
        r.ride(10, 100); r.take(r.e.go("karoo")); r.ride(60, 280)
        r.ride(34, 280, moving = false)
        assertEquals(Phase.RUN, r.e.phase); assertEquals(94, r.e.t); assertEquals(0, r.count("hold")); assertTrue(r.e.snap()!!.running)
        // Under the same sky a start by effort is still recognised, and not taken back.
        val q = run(rest(10), work(300))
        q.ride(10, 100); q.ride(4, 280); q.ride(10, 280, moving = false)
        assertEquals(Phase.RUN, q.e.phase); assertEquals(14, q.e.t); assertEquals(0, q.count("takeback"))
        // And a hold ends by effort there too.
        val h = run(rest(10), work(300))
        h.ride(10, 100); h.take(h.e.go("karoo")); h.ride(70, 280); h.ride(11, 20); assertEquals(Phase.HOLD, h.e.phase)
        h.ride(3, 280, moving = false); assertEquals(Phase.RUN, h.e.phase)
        // Really standing (no power) is a hold at once, as ever; and an easy step waits for the bike to move, whatever the power.
        r.ride(1, 0, moving = false); assertEquals(Phase.HOLD, r.e.phase); assertEquals("hold n=2 why=stop at=94", r.log.last())
        val w = run(warm(60), rest(30))
        w.ride(20, 150); w.ride(20, 150, moving = false); assertEquals(20, w.e.t)
    }

    @Test fun aStepThatHasRunItsLengthIsNotTakenBack() {
        // Thirty seconds at 120 % (360 W), started by effort and fading at the end: the 30 s check falls on the second
        // the step is complete. It is done, not a kick out of a corner to be ridden again.
        val r = run(rest(10), work(30, 1.2), rest(30))
        r.ride(10, 100); r.ride(20, 380); r.ride(10, 290)
        assertEquals(0, r.count("takeback")); assertEquals(2, r.e.index)
        assertEquals(30, r.e.results[1].s); assertEquals("time", r.e.results[1].why)
        // A longer step is still checked at thirty seconds.
        val q = run(rest(10), work(31, 1.2), rest(30))
        q.ride(10, 100); q.ride(20, 380); q.ride(10, 290)
        assertEquals(1, q.count("takeback")); assertEquals(Phase.READY, q.e.phase)
    }

    @Test fun aFallingRampIsLoggedWithItsRangeTheRightWayRound() {
        // Every TrainerRoad workout ends in one (40 % falling to 30 %): its range must be logged low to high, not as 126-113.
        val r = run(warm(5), cool(30), WorkoutStep("warmup", 20, 0.5, 0.9, ramp = true))
        r.ride(35, 100)
        assertTrue(r.last("end n=2"), r.last("end n=2").contains(" lo=81 hi=129 "))             // 0.27 and 0.43 of 300 W
        r.ride(20, 100)
        assertTrue(r.last("end n=3"), r.last("end n=3").contains(" lo=141 hi=279 "))            // a rising one
    }

    @Test fun secondsTakenBackByAHoldAreNotInTheStepsHeartRateEither() {
        val e = WorkoutEngine(listOf(rest(10), work(300)))
        repeat(10) { e.tick(100, true, ftp, heartRate = 120) }; e.go("karoo")
        repeat(60) { e.tick(280, true, ftp, heartRate = 160) }
        repeat(11) { e.tick(60, true, ftp, heartRate = 100) }
        assertEquals(Phase.HOLD, e.phase); assertEquals(280, e.snap()!!.stepAvg); assertEquals(160, e.snap()!!.stepHr)
    }

    @Test fun aStepWithoutATargetIsRiddenFreely() {
        // 0 % of FTP is TrainerRoad's "no target": the step runs by the clock, any power is right, nothing holds.
        val free = WorkoutStep("work", 60, 0.0, 0.0)
        val r = run(warm(10), free, rest(10))
        r.ride(10, 150); r.ride(20, 400); r.ride(15, 0)
        val s = r.e.snap()!!
        assertEquals(Phase.RUN, r.e.phase); assertEquals(35, r.e.t); assertEquals(0, s.side); assertEquals(0 to 0, s.lo to s.hi); assertEquals(0, r.count("hold"))
        r.ride(10, 0, moving = false); assertEquals(35, r.e.t)                    // standing, the clock waits like any other step's
        r.ride(25, 90)
        assertEquals(2, r.e.index); assertEquals(60, r.e.results[1].inRange)
        // On the trainer there is nothing to hold: no ERG target, so the trainer is let go for the step (and taken up again after it).
        val t = run(warm(10), free, rest(10), policy = WorkoutPolicy.TRAINER)
        t.ride(9, 150, moving = false); assertEquals(150, t.e.snap()!!.ergTarget); assertEquals(0, t.e.snap()!!.nextHi)
        t.ride(5, 150, moving = false); assertEquals(1, t.e.index); assertNull(t.e.snap()!!.ergTarget)
        t.ride(60, 150, moving = false); assertEquals(120, t.e.snap()!!.ergTarget)
        // A ramp down to nothing keeps a target to its end, and its band stops at zero.
        val z = run(WorkoutStep("cooldown", 60, 0.3, 0.0, ramp = true))
        z.ride(59, 60); assertEquals(0, z.e.snap()!!.lo); assertTrue(z.e.snap()!!.hi > 0); assertTrue(z.e.snap()!!.ergTarget!! > 0)
    }

    @Test fun overUnderChangesByTheClockAndCountsAsOneEffort() {
        val r = run(rest(10), work(60, 0.95), work(30, 1.05), work(60, 0.95), rest(20), work(60, 0.95), cool(10))
        r.ride(10, 100)
        assertEquals(2, r.e.snap()!!.workCount); assertEquals(1, r.e.snap()!!.workN)
        r.take(r.e.go("karoo")); r.ride(60, 285)
        assertEquals(2, r.e.index); assertEquals(Phase.RUN, r.e.phase)          // into the "over" without waiting
        assertEquals(Kind.WORK_START, r.kinds.last())                            // target up: the rising figure
        assertTrue(r.last("start").contains("by=clock"))
        r.ride(30, 315)
        assertEquals(3, r.e.index); assertEquals(Kind.WORK_END, r.kinds.last())  // target down: the falling one
        assertEquals(1, r.e.snap()!!.workN)
        r.ride(60, 285); assertEquals(4, r.e.index); assertEquals(2, r.e.snap()!!.workN)       // in the rest: the second effort is next
        r.ride(20, 100); assertEquals(Phase.READY, r.e.phase); assertEquals(2, r.e.snap()!!.workN)
    }

    @Test fun skipRestartAndStop() {
        val r = run(warm(600), rest(60), work(120), rest(30))
        r.ride(100, 150)
        r.take(r.e.skip())                                           // the ride was the warm-up
        assertEquals(1, r.e.index); assertTrue(r.log.any { it == "skip n=1 at=100" }); assertEquals("skip", r.e.results[0].why)
        r.take(r.e.skip())                                           // and into the work: which still waits for the rider
        assertEquals(2, r.e.index); assertEquals(Phase.READY, r.e.phase)
        assertTrue(r.e.restart().isEmpty())                          // nothing of it done yet: nothing to go back to
        r.take(r.e.go("karoo")); r.ride(50, 280)
        r.take(r.e.restart())
        assertEquals(2, r.e.index); assertEquals(0, r.e.t); assertEquals(Phase.READY, r.e.phase)
        assertEquals("restart", r.e.results.last().why); assertEquals(50, r.e.results.last().s)
        r.take(r.e.go("karoo")); r.ride(20, 280)
        r.take(r.e.stop("ride"))
        assertTrue(r.e.done); assertEquals("off why=ride n=3 s=170", r.log.last()); assertEquals("ride", r.e.results.last().why)
        assertTrue(r.e.tick(300, true, ftp).isEmpty())
    }

    @Test fun checkpointResumesInTheSameSecond() {
        val steps = listOf(warm(60), rest(30), work(120), rest(30))
        val r = Run(WorkoutEngine(steps), ftp)
        r.ride(90, 120); r.take(r.e.go("karoo")); r.ride(45, 280)
        val saved = r.e.checkpoint()
        val b = WorkoutEngine(steps); assertTrue(b.restore(saved))
        assertEquals(2, b.index); assertEquals(45, b.t); assertEquals(Phase.RUN, b.phase); assertEquals(2, b.results.size); assertEquals(60, b.results[0].s)
        val q = Run(b, ftp); q.ride(75, 280)
        assertEquals(3, b.index); assertEquals(120, b.results[2].s); assertEquals(280, b.results[2].avg)
        // READY and HOLD survive too.
        val ready = Run(WorkoutEngine(steps), ftp); ready.ride(100, 120)
        val c = WorkoutEngine(steps); assertTrue(c.restore(ready.e.checkpoint())); assertEquals(Phase.READY, c.phase); assertEquals(10, c.waited)
        r.ride(1, 0, moving = false)
        val d = WorkoutEngine(steps); assertTrue(d.restore(r.e.checkpoint())); assertEquals(Phase.HOLD, d.phase)
        // Not a checkpoint, or one of another workout: refused, nothing changed.
        val e = WorkoutEngine(listOf(warm(60)))
        assertFalse(e.restore("rubbish")); assertFalse(e.restore(saved)); assertEquals(0, e.index); assertEquals(Phase.RUN, e.phase)
    }

    @Test fun targetsRampsAndTheNarrowBand() {
        assertEquals(0.89 to 0.95, work(60, 0.92).target(0).let { Math.round(it.first * 100) / 100.0 to Math.round(it.second * 100) / 100.0 })
        assertEquals(0.60 to 0.75, WorkoutStep("steady", 9000, 0.60, 0.75).target(100))         // a real range is taken as given
        val ramp = WorkoutStep("warmup", 400, 0.5, 0.9, ramp = true)
        assertEquals(0.5, (ramp.target(0).first + ramp.target(0).second) / 2, 1e-9)
        assertEquals(0.7, (ramp.target(200).first + ramp.target(200).second) / 2, 1e-9)
        assertEquals(0.9, (ramp.target(400).first + ramp.target(400).second) / 2, 1e-9)
        // The engine's watts follow the ramp second by second.
        val r = Run(WorkoutEngine(listOf(ramp, rest(10))), ftp)
        r.ride(1, 150); assertEquals(141 to 159, r.e.snap()!!.let { it.lo to it.hi })
        r.ride(199, 150); assertEquals(201 to 219, r.e.snap()!!.let { it.lo to it.hi })
        // A warm-up cannot be under-done: below its band is in range; above is not.
        assertEquals(0, r.e.snap()!!.side)
        r.ride(10, 300); assertEquals(1, r.e.snap()!!.side)
    }

    @Test fun sideColourDoesNotFlickerAtTheEdge() {
        val r = run(WorkoutStep("steady", 600, 0.60, 0.75))         // 180–225 W
        r.ride(15, 200); assertEquals(0, r.e.snap()!!.side)
        r.ride(15, 178); assertEquals(0, r.e.snap()!!.side)          // a hair under the edge: still in
        r.ride(15, 170); assertEquals(-1, r.e.snap()!!.side)
        r.ride(15, 179); assertEquals(-1, r.e.snap()!!.side)         // and coming back it has to be really in
        r.ride(15, 181); assertEquals(0, r.e.snap()!!.side)
        r.ride(15, 240); assertEquals(1, r.e.snap()!!.side)
        // Seconds in range are counted strictly, on the number shown (a 10 s mean here).
        r.ride(510, 200)
        val res = r.e.results[0]; assertEquals(600, res.s); assertTrue("in range ${res.inRange}", res.inRange in 520..560)
    }

    @Test fun liveNumberIsThreeSecondsInWorkAndTenElsewhere() {
        val r = run(rest(20), work(60))
        r.ride(10, 100); r.ride(1, 400); assertEquals(130, r.e.live)             // one second of 400 in ten
        r.ride(9, 100); r.take(r.e.go("karoo"))
        r.ride(2, 100); r.ride(1, 400); assertEquals(200, r.e.live)              // one in three
    }

    // --- the trainer: the same engine, driven by the clock ---

    @Test fun trainerPolicyRunsEveryStepByTheClock() {
        val r = run(warm(20), rest(10), work(30), rest(10), work(30, 1.10), cool(10), policy = WorkoutPolicy.TRAINER)
        // No GPS movement at all; the cranks turn. Every tick is a second of the workout.
        r.ride(30, 150, moving = false)
        assertEquals(2, r.e.index); assertEquals(Phase.RUN, r.e.phase)                         // the hard step started by the clock: no READY
        assertTrue(r.last("start").contains("type=work") && r.last("start").contains("by=clock"))
        assertEquals(276, r.e.snap()!!.ergW)                                                    // what ERG mode would be set to: the middle of the target
        // Power far under the target is the trainer's business, not a hold.
        r.ride(15, 60, moving = false); assertEquals(Phase.RUN, r.e.phase); assertEquals(15, r.e.t)
        // Pedalling stops: two seconds still count, from the third the clock stands; pedalling again it runs at once.
        r.ride(2, 0, moving = false); assertEquals(17, r.e.t)
        r.ride(20, 0, moving = false); assertEquals(17, r.e.t); assertEquals(Phase.RUN, r.e.phase); assertFalse(r.e.snap()!!.running)
        r.ride(13, 280, moving = false)
        assertEquals(3, r.e.index); assertEquals(30, r.e.results[2].s); assertEquals(0, r.e.results[2].held)
        r.ride(10, 120, moving = false); assertEquals(4, r.e.index); assertEquals(Phase.RUN, r.e.phase)
        r.ride(40, 330, moving = false)
        assertTrue(r.e.done); assertEquals(110, r.e.elapsedS)
        assertEquals(0, r.count("ready")); assertEquals(0, r.count("hold")); assertEquals(0, r.count("takeback"))
        // Countdown into every change: 5 changes and the end, three pips each.
        assertEquals(18, r.kinds.count { it == Kind.COUNT })
    }

    @Test fun intensityScalesEveryTarget() {
        val r = run(rest(10), work(30), policy = WorkoutPolicy.TRAINER)
        r.e.intensity = 0.95
        r.ride(10, 100, moving = false)
        val s = r.e.snap()!!
        assertEquals(262, s.ergW); assertEquals(254 to 271, s.lo to s.hi); assertEquals(0.95, s.intensity, 1e-9)
        val b = WorkoutEngine(r.e.steps, WorkoutPolicy.TRAINER); assertTrue(b.restore(r.e.checkpoint())); assertEquals(0.95, b.intensity, 1e-9)
    }
}
