package dev.karooride

import dev.karooride.TrainerControl.Mode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * The trainer's pages ([FeC], with frames recorded from a Wahoo KICKR CORE), the decisions about what to tell it
 * ([TrainerControl]), and the engine on a ride without GPS.
 */
class TrainerTest {
    init { useTestSetup() }

    private fun hex(s: String) = hexToBytes(s.replace(" ", ""))

    /** Page 25 as a trainer sends it, for [power] W at [cadence] rpm. */
    private fun page25(event: Int, power: Int, cadence: Int, status: Int = 0, flag: Int = FeC.AT_TARGET, state: Int = FeC.IN_USE) =
        byteArrayOf(0x19, event.toByte(), cadence.toByte(), 0, 0, power.toByte(), ((power shr 8) or (status shl 4)).toByte(), (flag or (state shl 4)).toByte())

    @Test fun aSessionIsReadFromItsPages() {
        val s = FeC.State(); val power = ArrayList<Int>(); val states = LinkedHashSet<Int>(); var event = 0
        fun say(n: Int, watts: Int, cadence: Int, state: Int, flag: Int = FeC.AT_TARGET) = repeat(n) {
            assertEquals(FeC.TRAINER, FeC.feed(page25(event++ and 0xff, watts, cadence, 6, flag, state), s)); power += s.power; states += s.feState
            assertEquals(cadence, s.cadence); assertEquals(flag, s.targetFlag); assertEquals(6, s.status)
        }
        say(10, 0, 0, FeC.READY); say(20, 150, 80, FeC.IN_USE, FeC.TOO_SLOW); say(100, 314, 90, FeC.IN_USE); say(10, 0, 0, FeC.FINISHED)
        assertEquals(listOf(FeC.READY, FeC.IN_USE, FeC.FINISHED), states.toList())
        assertEquals(314, power.max()); assertEquals(100, power.count { it == 314 }); assertEquals(20, power.count { it == 150 })
    }

    @Test fun pagesByHand() {
        val s = FeC.State()
        // As recorded: event 137, cadence 88, accumulated 43409 W, 290 W, status 6, at target, in use.
        assertEquals(FeC.TRAINER, FeC.feed(hex("19 89 58 91 a9 22 61 30"), s))
        assertEquals(listOf(137, 88, 43409, 290, 6, FeC.AT_TARGET, FeC.IN_USE), listOf(s.events, s.cadence, s.accumulatedPower, s.power, s.status, s.targetFlag, s.feState))
        // Page 16: trainer (type 25), 35.25 s, 182 m, 4.757 m/s, no heart rate, distance enabled, in use.
        FeC.feed(hex("10 19 8d b6 95 12 ff 34"), s)
        assertEquals(4.757, s.speedMs, 1e-9); assertEquals(141, s.elapsedQuarterS); assertEquals(0, s.distanceM)
        FeC.feed(hex("10 19 91 02 95 12 ff 34"), s)                               // the distance byte rolled over: 182 -> 2 is 76 m on
        assertEquals(76, s.distanceM)
        // Invalid values are "not said".
        FeC.feed(hex("19 00 ff 00 00 ff 0f 20"), s); assertEquals(-1, s.power); assertEquals(-1, s.cadence)
        FeC.feed(hex("10 19 00 00 ff ff ff 24"), s); assertTrue(s.speedMs.isNaN()); assertEquals(FeC.READY, s.feState)
        // Capabilities (page 54): 1000 N, basic resistance + target power + simulation.
        FeC.feed(hex("36 ff ff ff ff e8 03 07"), s)
        assertEquals(1000, s.maxResistanceN); assertTrue(s.canBasic && s.canTargetPower && s.canSimulate)
        // Command status (page 71): the last command was target power (0x31), sequence 5, done, 314 W.
        FeC.feed(hex("47 31 05 00 ff ff e8 04"), s)
        assertEquals(listOf(FeC.TARGET_POWER, 5, 0), listOf(s.commandId, s.commandSeq, s.commandStatus)); assertEquals(314.0, s.commandTargetW, 1e-9)
        // Not a page: left alone.
        assertEquals(-1, FeC.feed(ByteArray(5), s)); assertEquals(314.0, s.commandTargetW, 1e-9)
    }

    @Test fun controlPages() {
        assertArrayEquals(hex("31 ff ff ff ff ff e8 04"), FeC.targetPower(314))          // 314 W = 1256 quarter watts
        assertArrayEquals(hex("31 ff ff ff ff ff 00 00"), FeC.targetPower(-5))
        assertArrayEquals(hex("31 ff ff ff ff ff 80 3e"), FeC.targetPower(9999))         // the field ends at 4000 W
        assertArrayEquals(hex("30 ff ff ff ff ff ff 28"), FeC.basicResistance(20.0))     // half-percent steps
        assertArrayEquals(hex("33 ff ff ff ff 20 4e ff"), FeC.trackResistance(0.0))      // 0 % is 20000: hundredths, offset by 200 %
        assertArrayEquals(hex("33 ff ff ff ff 84 4e ff"), FeC.trackResistance(1.0))
        assertArrayEquals(hex("46 ff ff ff ff 02 47 01"), FeC.request(FeC.COMMAND_STATUS))
        // What goes out comes back the same through the decoder's view of page 71.
        val s = FeC.State(); val p = FeC.targetPower(287); FeC.feed(byteArrayOf(0x47, 0x31, 1, 0, -1, -1, p[6], p[7]), s)
        assertEquals(287.0, s.commandTargetW, 1e-9)
    }

    // --- what the trainer is told ---

    private class Ctl { val c = TrainerControl(); val sent = ArrayList<String>()
        fun tick(want: Int?, cadence: Int = 88, linked: Boolean = true, ftp: Int = 300, ack: Boolean = true): String? {
            val p = c.tick(want, ftp, cadence, linked) ?: return null
            val what = if ((p[0].toInt() and 0xff) == FeC.TARGET_POWER) "erg ${u16(p, 6) / 4}" else if ((p[0].toInt() and 0xff) == FeC.TRACK_RESISTANCE) "free" else "?"
            sent.add(what); c.delivered(ack); return what
        }
        fun run(n: Int, want: Int?, cadence: Int = 88, linked: Boolean = true) { repeat(n) { tick(want, cadence, linked) } }
    }

    @Test fun withoutAWorkoutTheTrainerIsLeftAlone() {
        val k = Ctl(); k.run(600, null); k.run(60, null, cadence = 0); k.run(30, null, linked = false)
        assertTrue(k.sent.isEmpty()); assertEquals(Mode.ALONE, k.c.mode)
    }

    @Test fun theTargetIsSentWhenItChangesAndKeptAlive() {
        val k = Ctl()
        k.run(1, 170); assertTrue(k.sent.isEmpty())                       // not until the cranks have turned two seconds
        k.run(1, 170); assertEquals(listOf("erg 170"), k.sent); assertEquals(Mode.ERG, k.c.mode); assertEquals(170, k.c.toldW)
        k.run(9, 170); assertEquals(1, k.sent.size)                       // nothing new to say
        k.run(1, 170); assertEquals(listOf("erg 170", "erg 170"), k.sent) // said again every ten seconds while it stands
        k.run(1, 222); assertEquals("erg 222", k.sent.last())             // a new step: at once
        // A ramp (the cool-down, 136 W falling to 102 W over 240 s): followed in steps of two watts.
        k.sent.clear()
        for (t in 0 until 240) k.tick(136 - 34 * t / 240)
        assertTrue("${k.sent.size} sends", k.sent.size in 17..45)
        assertEquals("erg 103", k.sent.last())
    }

    @Test fun neverMoreThanTheBounds() {
        assertEquals(450, TrainerControl.bounded(900, 300))               // 150 % of FTP
        assertEquals(600, TrainerControl.bounded(900, 500))               // and never over 600 W
        assertEquals(0, TrainerControl.bounded(-20, 300)); assertEquals(314, TrainerControl.bounded(314, 300))
        val k = Ctl(); k.run(3, 2000)
        assertEquals(listOf("erg 450"), k.sent)
    }

    @Test fun noTargetStandsWhileNobodyPedals() {
        val k = Ctl(); k.run(5, 314); k.sent.clear()
        k.run(3, 314, cadence = 0); assertTrue(k.sent.isEmpty())           // three seconds: a missed reading, a hesitation
        k.run(1, 314, cadence = 0)
        assertEquals(listOf("free"), k.sent); assertEquals(Mode.FREE, k.c.mode); assertEquals(-1, k.c.toldW)     // let go: no wall to push against
        k.run(60, 314, cadence = 0); assertEquals(1, k.sent.size)          // and nothing more while the rider sits
        k.run(1, 314); assertEquals(1, k.sent.size)
        k.run(1, 314); assertEquals(listOf("free", "erg 314"), k.sent)     // two seconds of pedalling: the target is back
        // The workout's clock stopped (pause) or the workout ended: the same release, once.
        k.sent.clear(); k.run(20, null)
        assertEquals(listOf("free"), k.sent); assertEquals(Mode.FREE, k.c.mode)
    }

    @Test fun afterALostLinkAndAfterAFailedSendItSaysItAgain() {
        val k = Ctl(); k.run(5, 314); k.sent.clear()
        k.run(8, 314, linked = false); assertTrue(k.sent.isEmpty()); assertEquals(-1, k.c.toldW)
        k.run(1, 314); assertEquals(listOf("erg 314"), k.sent)             // back: at once
        // A send the radio could not get through: again the next second, until it is through.
        k.sent.clear()
        assertEquals("erg 290", k.tick(290, ack = false)); assertEquals(-1, k.c.toldW)
        assertEquals("erg 290", k.tick(290, ack = false))
        assertEquals("erg 290", k.tick(290)); assertEquals(290, k.c.toldW)
        assertNull(k.tick(290))
        // Released while the link was down: released again when it is back.
        k.run(3, null); assertEquals("free", k.sent.last()); val n = k.sent.size
        k.run(5, null, linked = false); k.run(2, null)
        assertEquals(n + 1, k.sent.size); assertEquals("free", k.sent.last())
    }

    @Test fun steeringThatDoesNotWorkIsGivenUpAndTheSessionGoesOn() {
        val k = Ctl(); k.run(2, 314)
        // Six sends in a row that the trainer does not acknowledge: enough.
        k.sent.clear()
        repeat(TrainerControl.MAX_FAILS - 1) { assertEquals("erg 290", k.tick(290, ack = false)); assertEquals(Mode.ERG, k.c.mode) }     // a new target, said again every second
        assertEquals("erg 290", k.tick(290, ack = false))
        assertEquals(Mode.NO_ERG, k.c.mode); assertEquals(-1, k.c.toldW)
        // Then silence, and one try a minute; the first that gets through puts ERG back.
        k.sent.clear()
        repeat(TrainerControl.RETRY_S - 1) { assertNull(k.tick(314)) }
        assertEquals("erg 314", k.tick(314, ack = false)); assertEquals(Mode.NO_ERG, k.c.mode)
        repeat(TrainerControl.RETRY_S - 1) { assertNull(k.tick(290)) }
        assertEquals("erg 290", k.tick(290)); assertEquals(Mode.ERG, k.c.mode); assertEquals(290, k.c.toldW)
        // A trainer that answers "not supported" is not asked again.
        k.c.refused(); assertEquals(Mode.NO_ERG, k.c.mode)
        k.sent.clear(); k.run(300, 290); assertTrue(k.sent.isEmpty())
        // The workout over: nothing was ours to release.
        k.run(1, null); assertEquals(Mode.ALONE, k.c.mode); assertTrue(k.sent.isEmpty())
    }

    @Test fun givenUpSteeringStillLetsGoOfATargetTheTrainerTook() {
        // 314 W is in the trainer. The next target does not get through six times: the steering is given up.
        val k = Ctl(); k.run(5, 314)
        repeat(TrainerControl.MAX_FAILS) { k.tick(290, ack = false) }
        assertEquals(Mode.NO_ERG, k.c.mode)
        // The rider pedals on: nothing is sent (the minute's retry apart), the trainer holds what it has.
        k.sent.clear(); k.run(20, 290); assertTrue(k.sent.isEmpty())
        // The rider stops. The 314 W still stand in the trainer: it is let go as it would be with the steering working,
        // and the release is said again until one is acknowledged.
        k.run(TrainerControl.STOPPED_S, 290, cadence = 0); assertTrue(k.sent.isEmpty())
        assertEquals("free", k.tick(290, cadence = 0, ack = false))
        var again = 0; repeat(30) { if (k.tick(290, cadence = 0, ack = false) != null) again++ }
        assertTrue("$again more", again in 2..10); assertTrue(k.sent.all { it == "free" })
        assertEquals("free", (1..10).firstNotNullOf { k.tick(290, cadence = 0) })
        k.sent.clear(); k.run(120, 290, cadence = 0); assertTrue(k.sent.isEmpty()); assertEquals(Mode.NO_ERG, k.c.mode)

        // The acknowledgements are what fails, not the sends (the target did arrive): the same. And when the workout
        // ends in that state the trainer is released before it is left alone.
        val a = Ctl(); a.run(1, 314); repeat(TrainerControl.MAX_FAILS) { a.tick(314, ack = false) }
        assertEquals(Mode.NO_ERG, a.c.mode); a.sent.clear()
        assertEquals("free", (1..10).firstNotNullOf { a.tick(null) })
        a.run(5, null); assertEquals(Mode.ALONE, a.c.mode); assertEquals(listOf("free"), a.sent)
        // A trainer that never acknowledges is not asked for ever: a handful of releases after the workout, then alone.
        val b = Ctl(); b.run(1, 314); repeat(TrainerControl.MAX_FAILS) { b.tick(314, ack = false) }
        b.sent.clear(); repeat(600) { b.tick(null, ack = false) }
        assertEquals(Mode.ALONE, b.c.mode); assertTrue("${b.sent.size}", b.sent.size in 1..TrainerControl.MAX_FAILS)
        // Never told anything that could stand (the very first target was refused by the trainer): nothing to release.
        val r = Ctl(); r.run(2, 314); r.c.refused(); r.sent.clear()
        r.run(60, 314, cadence = 0); r.run(5, null); assertTrue(r.sent.isEmpty()); assertEquals(Mode.ALONE, r.c.mode)
    }

    // --- indoors or not: the trainer's cranks, pedal power meters that turn with them, and GPS ---

    /**
     * The trainer and the bikes around it, second by second, wired as RideService.trainerTick and Sensors wire it: pedal
     * frames, then the trainer's second.
     */
    private class Hall {
        val chooser = BikeChooser(); val rule = IndoorRule(); val events = ArrayList<String>()
        var t = 1_704_500_000_000L; var lat = 33.3; var lon = -116.9
        private val counts = HashMap<String, Double>()
        /**
         * [pedals]: a pedal power meter that turns this second, as (its bike in the setup, watts, rpm). [trainer]:
         * (cadence, power) or null when it is not heard. [gpsMs]: GPS speed, heading north.
         */
        fun second(trainer: Pair<Int, Int>?, pedals: Triple<String, Int, Int>? = null, gpsMs: Double = 0.0, fix: Boolean = true) {
            t += 1000; lat += gpsMs / 110_540.0
            // Sensors: a meter is listened to until a bike is settled, and after that only the settled bike's own.
            pedals?.let { (bike, watts, rpm) -> if (!chooser.settled || chooser.bike == bike) { val n = (counts[bike] ?: 0.0) + rpm / 60.0; counts[bike] = n
                if (chooser.cranks(bike, t, n.toInt(), watts)) events += "bike ${chooser.bike}" } }
            val count = rule.trainer(t, trainer?.first ?: 0, trainer?.second ?: 0, gpsMs > RideEngine.MOVING_MS)
            chooser.onTheSpot = if (rule.onTheSpot) Trainer.BIKE else null
            if (count != null && chooser.cranks(Trainer.BIKE, t, count)) events += "bike ${chooser.bike}"
            if (rule.decide(chooser.bike, chooser.settled, fix, lat, lon)) { events += "indoor ${if (rule.indoor) "on" else "off"}"; if (!rule.indoor) chooser.reset() }
        }
        fun run(seconds: Int, trainer: Pair<Int, Int>?, pedals: Triple<String, Int, Int>? = null, gpsMs: Double = 0.0, fix: Boolean = true) = repeat(seconds) { second(trainer, pedals, gpsMs, fix) }
    }
    private val off = 0 to 0                                   // the trainer switched on, nobody on it
    private val mtbPedals = Triple("MTB", 200, 85)           // the MTB pedals, which the app's books have on the MTB

    @Test fun theMtbPedalsOnTheTrainerBikeAreAnIndoorRide() {
        // The MTB's power pedals are moved to the bike on the trainer, and the app does not know.
        // Every way the first seconds can fall: the trainer's cadence there at once, or seconds after its power, or
        // seconds after the pedals have already said "four revolutions under load".
        for (lag in listOf(0, 3, 8)) {
            val h = Hall()
            h.run(30, off, null)
            h.run(lag, 0 to 200, mtbPedals)                   // the KICKR shows power before it has worked out a cadence
            h.run(60, 85 to 200, mtbPedals)
            assertEquals("cadence $lag s late", listOf("bike Gravel", "indoor on"), h.events)
            // A whole workout: an hour of intervals, rests on the pedals, a stop of three minutes off them, a trainer
            // page lost here and there, GPS twitching indoors. Indoors throughout, on the Gravel.
            repeat(6) { rep ->
                h.run(480, 88 to 310, Triple("MTB", 305, 88)); h.run(110, 80 to 150, Triple("MTB", 148, 80))
                h.run(4, null, Triple("MTB", 150, 80))                                   // the trainer not heard for four seconds
                h.run(3, 80 to 150, Triple("MTB", 150, 80), gpsMs = 1.4)                // three seconds of GPS drift
                if (rep == 2) { h.run(180, off, null); h.run(20, 0 to 120, mtbPedals) }    // off the bike, and on again
            }
            h.run(300, 85 to 130, Triple("MTB", 128, 85))
            assertEquals("cadence $lag s late", listOf("bike Gravel", "indoor on"), h.events)
            assertTrue(h.rule.indoor); assertEquals(Trainer.BIKE, h.chooser.bike)
        }
        // The worst order of all: the pedals settled the MTB before the trainer was heard at all (its channel still
        // searching). The first seconds of the trainer's own cadence take the ride.
        val h = Hall()
        h.run(10, null, mtbPedals)
        assertEquals(listOf("bike MTB"), h.events)
        h.run(10, 85 to 200, mtbPedals)
        assertEquals(listOf("bike MTB", "bike Gravel", "indoor on"), h.events)
        h.run(3600, 85 to 200, mtbPedals); assertEquals(3, h.events.size)
    }

    @Test fun theTrainerSwitchedOnWhileTheRiderLeavesDecidesNothing() {
        val h = Hall()
        // The trainer is on. The Road is ridden off: its pedals turn, GPS sees the movement.
        h.run(60, off, null)
        h.run(5, off, Triple("Road", 180, 70)); h.run(600, off, Triple("Road", 220, 90), gpsMs = 7.0)
        assertEquals(listOf("bike Road"), h.events); assertFalse(h.rule.indoor)
        // Out of range of the trainer: the same.
        h.run(600, null, Triple("Road", 220, 90), gpsMs = 7.0)
        assertEquals(listOf("bike Road"), h.events); assertFalse(h.rule.onTheSpot)
        // Somebody else on the trainer while the rider rolls off, before the Road's pedals have settled anything: with GPS seeing
        // movement the trainer's cranks are no evidence for this ride.
        val g = Hall()
        g.run(30, 85 to 150, Triple("Road", 200, 80), gpsMs = 6.0)
        assertEquals(listOf("bike Road"), g.events); assertFalse(g.rule.indoor)
    }

    @Test fun carriedAwayFromTheTrainerTheRideLeavesIndoor() {
        val h = Hall()
        h.run(1200, 85 to 200)
        assertEquals(listOf("bike Gravel", "indoor on"), h.events)
        // The rider gets off and walks the Karoo to another bike: under 100 m is still the same place.
        h.run(60, off); h.run(40, off, gpsMs = 1.5)
        assertTrue(h.rule.indoor)
        // Past 100 m: that is no trainer session any more, and the next bike is chosen afresh.
        h.run(40, off, gpsMs = 1.5)
        assertEquals(listOf("bike Gravel", "indoor on", "indoor off"), h.events); assertNull(h.chooser.bike)
        h.run(30, null, Triple("Road", 210, 85), gpsMs = 6.0)
        assertEquals("bike Road", h.events.last()); assertFalse(h.rule.indoor)
        // A session that began without a GPS fix: ten seconds of real movement end it.
        val n = Hall()
        n.run(600, 85 to 200, fix = false); assertTrue(n.rule.indoor)
        n.run(9, off, gpsMs = 3.0); assertTrue(n.rule.indoor)
        n.run(1, off, gpsMs = 3.0); assertFalse(n.rule.indoor)
    }

    // --- the ride without GPS ---

    @Test fun indoorsTheRideClockRunsOnPedallingAndDistanceIsTheTrainers() {
        val e = RideEngine(); e.indoor = true
        var t = 1_704_500_000_000L
        fun second(power: Int, cadence: Int, speed: Double): RideState { t += 1000; e.onTrainer(t, power, cadence, speed); return e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        repeat(30) { second(0, 0, 0.0) }
        assertEquals(0, e.movingS)
        var s = RideEngine.ZERO
        repeat(600) { s = second(200, 85, 5.0) }
        assertTrue(s.moving); assertEquals(600, s.elapsedS); assertEquals(3.0, s.distanceKm, 0.01); assertEquals(18.0, s.speedKmh, 0.01)
        assertEquals(200, s.power10s); assertEquals(200, s.powerAvg); assertEquals(85, s.cadence); assertEquals(0, s.ascentM)
        repeat(20) { s = second(0, 0, 3.0) }                               // no pedalling: the flywheel coasts, the clock stands
        assertFalse(s.moving); assertEquals(600, s.elapsedS); assertEquals(3.0, s.distanceKm, 0.01)
        // The link goes: after a few seconds the power is zero, not frozen at its last value.
        repeat(5) { second(250, 90, 5.0) }
        repeat(6) { t += 1000; s = e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        assertEquals(0, e.powerNow); assertFalse(s.moving)
        // GPS jitter adds nothing indoors.
        val before = e.distanceM
        repeat(30) { t += 1000; e.onGps(t, 33.3, -116.9, 10.0, 5.0, 3.0, 90.0); e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        assertEquals(before, e.distanceM, 1e-9); assertTrue(e.gpsMoving)
    }

    @Test fun onTheTrainerTheWorkoutPausesByHandAndKeepsHeartRatePerStep() {
        val e = WorkoutEngine(listOf(WorkoutStep("warmup", 20, 0.5, 0.5), WorkoutStep("work", 30, 0.92, 0.92), WorkoutStep("cooldown", 10, 0.4, 0.3, ramp = true)), WorkoutPolicy.TRAINER)
        repeat(10) { e.tick(150, false, 300, pedalling = true, heartRate = 120) }
        e.paused = true
        repeat(50) { e.tick(150, false, 300, pedalling = true, heartRate = 120) }
        assertEquals(10, e.t); assertFalse(e.snap()!!.running); assertTrue(e.snap()!!.paused)
        val back = WorkoutEngine(e.steps, WorkoutPolicy.TRAINER); assertTrue(back.restore(e.checkpoint())); assertTrue(back.paused)
        e.paused = false
        repeat(10) { e.tick(150, false, 300, pedalling = true, heartRate = 130) }
        repeat(30) { e.tick(276, false, 300, pedalling = true, heartRate = 160) }
        val snap = e.snap()!!
        assertEquals(2, snap.index); assertEquals(listOf(125, 160), snap.results.map { it.avgHr }); assertEquals(listOf(150, 276), snap.results.map { it.avg })
        assertTrue("${snap.results[1].inRangePct}", snap.results[1].inRangePct in 60..100)    // the ten-second mean takes a few seconds to arrive from the warm-up's power
        assertEquals(120, snap.ergW)                                       // the cool-down's ramp starts at 40 %
        // A checkpoint from before heart rate was kept still restores.
        assertTrue(WorkoutEngine(e.steps, WorkoutPolicy.TRAINER).restore("1,RUN,5,0,5,1570,5,0,1.0;0:20:3400:20:0:time"))
    }
}
