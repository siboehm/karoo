package dev.karooride

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The decisions of the sensor layer: gears on 1× and 2×, the Di2 pages, which bike, the tail light, the road behind. */
class SensorLogicTest {
    init { useTestSetup() }

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // ---- gears ----

    @Test fun oneByEnds() {
        assertTrue(Gear(0, 12).lowest); assertTrue(Gear(11, 12).highest)
        assertFalse(Gear(5, 12).lowest); assertFalse(Gear(0, 12).frontShiftNext); assertFalse(Gear(31, 12).valid)
        // SRAM sends front 0 of 1 on the MTB: that is a 1×, not a 2× on its small ring.
        assertFalse(Gear(0, 12, 0, 1).twoBy); assertTrue(Gear(0, 12, 0, 1).lowest)
    }

    @Test fun twoByEnds() {
        // Lowest is small ring + biggest cog, highest is big ring + smallest cog; the other two corners are "front shift next".
        assertTrue(Gear(0, 12, 0, 2).lowest); assertTrue(Gear(11, 12, 1, 2).highest)
        assertFalse(Gear(0, 12, 1, 2).lowest); assertFalse(Gear(11, 12, 0, 2).highest)
        assertTrue(Gear(0, 12, 1, 2).frontShiftNext); assertTrue(Gear(11, 12, 0, 2).frontShiftNext)
        assertFalse(Gear(0, 12, 0, 2).frontShiftNext); assertFalse(Gear(5, 12, 1, 2).frontShiftNext)
        val s = RideState(gear = 0, gearCount = 12, gearFront = 1, gearFrontCount = 2)
        assertFalse(s.gearAtEnd); assertTrue(s.gearFrontShiftNext)
        assertTrue(s.copy(gearFront = 0).gearLowest && s.copy(gearFront = 0).gearAtEnd)
        assertTrue(RideState(gear = 11, gearCount = 12).gearHighest)          // a 1×
    }

    @Test fun gearSounds() {
        val g = GearTracker(); g.listening(true, 0)
        assertEquals(GearLink.SEARCHING, g.link)
        g.heard(1000); assertEquals(GearLink.CONNECTED, g.link)
        assertNull(g.report(1000, 3, 12, 1, 2)); assertEquals(GearLink.LIVE, g.link)     // the first report is not a shift
        assertNull(g.report(2000, 2, 12, 1, 2))
        assertNull(g.report(3000, 1, 12, 1, 2))
        assertEquals("front", g.report(4000, 0, 12, 1, 2))      // big ring, biggest cog: the next easier gear is a front shift
        assertNull(g.report(4250, 0, 12, 1, 2))                 // the same gear again (four broadcasts a second) is silent
        assertEquals("lowest", g.report(5000, 0, 12, 0, 2))     // down to the small ring: now it is the lowest gear
        assertNull(g.report(6000, 1, 12, 0, 2))
        assertNull(g.report(7000, 10, 12, 0, 2))
        assertEquals("front", g.report(8000, 11, 12, 0, 2))     // small ring, smallest cog
        assertEquals("highest", g.report(9000, 11, 12, 1, 2))
        assertNull(g.report(9500, 31, 12, 1, 2))                // "not known" is ignored and the gear stays
        assertEquals(Gear(11, 12, 1, 2), g.gear)
        g.tick(9500 + GearTracker.QUIET_MS + 1); assertEquals(GearLink.SEARCHING, g.link)
        g.tick(9500 + GearTracker.STALE_MS + 1); assertNull(g.gear)
        g.listening(false, 200_000); assertEquals(GearLink.NONE, g.link)
    }

    @Test fun gearSoundsOneBy() {
        val g = GearTracker(); g.listening(true, 0)
        g.report(0, 2, 12, 0, 1)
        assertNull(g.report(1, 1, 12, 0, 1))
        assertEquals("lowest", g.report(2, 0, 12, 0, 1))
        assertNull(g.report(3, 1, 12, 0, 1))
        assertEquals("highest", g.report(4, 11, 12, 0, 1))
        // A stranger's 13-speed is another drivetrain, not a shift.
        assertNull(g.report(5, 12, 13, 0, 1))
    }

    @Test fun theDi2SaysItselfWhenAFrontShiftComes() {
        val g = GearTracker(); g.listening(true, 0)
        g.report(2, 4, 12, 1, 2); assertEquals("front", g.synchroShiftAhead())
        g.report(3, 0, 12, 0, 2); assertNull(g.synchroShiftAhead())            // nothing further at the lowest gear
    }

    // ---- Di2 over Bluetooth: the hood buttons on 2ac2, and when a link may exist ----

    @Test fun dflyOverBle() {
        // [counter, ch1..ch4]; bit 0x10 short, 0x20 long, 0x40 double, 0xf0 unassigned (docs/shimano-di2.md).
        val d = DflyBle()
        assertEquals(emptyList<String>(), d.actions(hex("00 00 00 f0 f0")))       // the first frame of a link is the baseline: no honk on connecting
        assertEquals(listOf("honk"), d.actions(hex("01 10 00 f0 f0")))            // left hood button, short
        assertEquals(emptyList<String>(), d.actions(hex("01 10 00 f0 f0")))       // the same frame again: not a second press
        assertEquals(listOf("nextpage"), d.actions(hex("02 10 10 f0 f0")))        // right hood button; the left byte has not changed
        assertEquals(listOf("honk"), d.actions(hex("03 11 10 f0 f0")))            // left again: its byte moved on
        assertEquals(emptyList<String>(), d.actions(hex("04 20 10 f0 f0")))       // long press: decoded, reserved
        assertEquals(emptyList<Pair<Int, Int>>(), d.feed(hex("05 21 10 f0 f0")))  // still held: one long press, not many
        assertEquals(emptyList<Pair<Int, Int>>(), d.feed(hex("06 00 10 f0 f0")))  // released
        assertEquals(listOf(1 to DflyBle.DOUBLE), d.feed(hex("07 40 10 f0 f0")))
        assertEquals(emptyList<String>(), d.actions(hex("08 10")))                // too short
        d.reset()
        assertEquals(emptyList<String>(), d.actions(hex("09 10 10 f0 f0")))       // a new link: baseline again
    }

    private val RD = Di2.ADDRESS!!
    private fun names(l: List<Di2BleLogic.Do>) = l.map { if (it is Di2BleLogic.Do.Connect) "Connect" else if (it is Di2BleLogic.Do.Disconnect) "Disconnect(${it.why})" else it.toString() }
    /** Runs the logic for [seconds] one-second ticks from [from], with the derailleur advertising; what it asked for, without the polls. */
    private fun Di2BleLogic.run(from: Long, seconds: Int, still: Boolean, bike: String? = "Road", advertising: Boolean = true, bonded: Boolean = false, mayBond: Boolean = false, polls: Boolean = false): List<String> {
        val out = ArrayList<String>()
        for (i in 0 until seconds) { val t = from + i * 1000L; if (advertising) advert(t, RD, -60); out += names(tick(t, still, bike, bonded, mayBond)) }
        return if (polls) out else out.filter { it != "Poll" }
    }

    @Test fun di2LinkOnlyWhileStanding() {
        val l = Di2BleLogic(pinned = RD)                       // the default: STANDING
        assertEquals(Di2BleLogic.Mode.STANDING, l.mode)
        // Rolling: the derailleur advertises, nothing is connected.
        assertEquals(emptyList<String>(), l.run(0, 30, still = false))
        // Stopped: after five seconds standing, connect; then listen and read the battery.
        assertEquals(listOf("Connect"), l.run(30_000, 8, still = true))
        l.onConnected(38_000); l.onReady()
        assertEquals(listOf("Listen", "Battery"), names(l.tick(39_000, true, "Road")))
        // Standing with the link up: a look at the readable characteristics every two seconds, nothing else.
        assertEquals(List(30) { "Poll" }, l.run(40_000, 60, still = true, polls = true))
        // The bike moves: let go at once, in the same second.
        assertEquals(listOf("Disconnect(moving)"), names(l.tick(100_000, false, "Road")))
        assertEquals(Di2BleLogic.Link.IDLE, l.link)
        assertEquals(emptyList<String>(), l.run(101_000, 600, still = false))
        // The next stop: connect and listen again.
        assertEquals(listOf("Connect"), l.run(701_000, 8, still = true))
        l.onConnected(709_000); l.onReady()
        assertEquals(listOf("Listen", "Battery"), names(l.tick(710_000, true, "Road")))
    }

    @Test fun di2PairsOnceAndOnlyStanding() {
        val l = Di2BleLogic(Di2BleLogic.Mode.RIDE, pinned = RD)
        // RIDE mode connects while moving, but nothing is paired or subscribed for the first time at speed.
        assertEquals(listOf("Connect"), l.run(0, 3, still = false, mayBond = true))
        l.onConnected(3000); l.onReady()
        assertEquals(listOf("Battery"), l.run(4000, 120, still = false, mayBond = true))
        // Stopped five seconds: pair. Nothing else happens on the link while Android (and the rider's tap) decide.
        assertEquals(listOf("Bond"), l.run(124_000, 7, still = true, mayBond = true))
        assertTrue(l.bonding)
        assertEquals(emptyList<String>(), l.run(131_000, 10, still = true, mayBond = true, polls = true))
        // Rolling off in the middle of a pairing ends the link: a pairing is never carried on at speed.
        assertEquals(listOf("Disconnect(moving while pairing)"), names(l.tick(141_000, false, "Road", false, true)))
        // Back on the link at the next stop: no second attempt in this app start; it listens unbonded instead.
        assertEquals(listOf("Connect"), l.run(147_000, 2, still = false, mayBond = true))
        l.onConnected(149_000); l.onReady()
        assertEquals(listOf("Battery"), l.run(150_000, 30, still = false, mayBond = true))
        assertEquals(listOf("Listen"), l.run(180_000, 7, still = true, mayBond = true))

        // A fresh start, and this time the pairing goes through.
        val m = Di2BleLogic(pinned = RD)
        m.run(0, 8, still = true, mayBond = true); m.onConnected(8000); m.onReady()
        assertEquals(listOf("Bond"), names(m.tick(9000, true, "Road", false, true)))
        assertEquals(emptyList<String>(), names(m.tick(10_000, true, "Road", false, true)))
        m.onBondResult()
        assertEquals(listOf("Listen", "Battery"), names(m.tick(11_000, true, "Road", true, true)))
        // An attempt nobody answers is given up after 40 s, and listening goes ahead without the bond.
        val n = Di2BleLogic(pinned = RD)
        n.run(0, 8, still = true, mayBond = true); n.onConnected(8000); n.onReady()
        assertEquals(listOf("Bond", "Listen", "Battery"), n.run(9000, 45, still = true, mayBond = true))
        // Not allowed (not the address in the setup, or it failed too often before): never asked for.
        val o = Di2BleLogic(pinned = RD)
        o.run(0, 8, still = true); o.onConnected(8000); o.onReady()
        assertEquals(listOf("Listen", "Battery"), o.run(9000, 60, still = true, mayBond = false))
        // Already bonded, mode RIDE: straight to listening, moving or not, on the first link of an app start as on every
        // later one. The wait for a stop is only for a first subscription that could set off a pairing; with the bond made
        // there is none to set off, and waiting would mean no gears after switching on until the first stop. Shifting
        // works with the link up.
        val q = Di2BleLogic(Di2BleLogic.Mode.RIDE, pinned = RD)
        q.run(0, 3, still = false, bonded = true, mayBond = true); q.onConnected(3000); q.onReady()
        assertEquals(listOf("Listen", "Battery"), q.run(4000, 20, still = false, bonded = true, mayBond = true))
        assertEquals(emptyList<String>(), q.run(24_000, 7, still = true, bonded = true, mayBond = true))
        // STANDING mode keeps its rule (it has no link while moving at all), and so does a link that is not bonded yet.
        q.onDisconnected(100_000)
        assertEquals(listOf("Connect"), q.run(106_000, 2, still = false, bonded = true))
        q.onConnected(108_000); q.onReady()
        assertEquals(listOf("Listen", "Battery"), names(q.tick(109_000, false, "Road", true, true)))
        assertEquals(emptyList<String>(), q.run(110_000, 60, still = false, bonded = true, polls = true))   // no polling at speed
    }

    @Test fun di2ReconnectsWithBackoff() {
        val l = Di2BleLogic(Di2BleLogic.Mode.RIDE, pinned = RD)
        assertEquals(listOf("Connect"), l.run(0, 2, still = false))
        // The attempt fails at once, again and again (the derailleur fell asleep between advert and connect).
        var t = 1000L; val gaps = ArrayList<Long>()
        repeat(6) { val failedAt = t; l.onDisconnected(t)
            while (true) { t += 1000; l.advert(t, RD, -60); if (names(l.tick(t, false, "Road")) == listOf("Connect")) break }
            gaps += t - failedAt }
        assertEquals(listOf(10_000L, 20_000L, 40_000L, 80_000L, 160_000L, 300_000L), gaps)
        // No advert, no attempt: a sleeping derailleur costs nothing.
        l.onDisconnected(t)
        assertEquals(emptyList<String>(), l.run(t + 1000, 1200, still = false, advertising = false))
        // It wakes: connect; a link that held for a while clears the backoff, and after it drops the next try is prompt.
        val woke = t + 1_300_000
        assertEquals(listOf("Connect"), l.run(woke, 2, still = false))
        l.onConnected(woke + 1000); l.onReady()
        l.onDisconnected(woke + 100_000)
        assertEquals(listOf("Connect"), l.run(woke + 101_000, 6, still = false))
    }

    @Test fun di2KillSwitchAndOtherBikes() {
        val l = Di2BleLogic(pinned = RD)
        l.run(0, 8, still = true); l.onConnected(8000); l.onReady()
        assertEquals(Di2BleLogic.Link.CONNECTED, l.link)
        // The kill switch: the link goes in the next second and nothing connects again.
        l.mode = Di2BleLogic.Mode.OFF
        assertEquals(listOf("Disconnect(switched off)"), names(l.tick(9000, true, "Road")))
        assertEquals(emptyList<String>(), l.run(10_000, 300, still = true))
        // Back on: connects again while standing.
        l.mode = Di2BleLogic.Mode.STANDING
        assertEquals(listOf("Connect"), l.run(310_000, 8, still = true))
        // On the MTB there is no link to the Di2; with no bike known yet there is.
        assertEquals(listOf("Disconnect(other bike)"), names(l.tick(318_000, true, "MTB")))
        assertEquals(emptyList<String>(), l.run(319_000, 60, still = true, bike = "MTB"))
        assertEquals(listOf("Connect"), l.run(400_000, 12, still = true, bike = null))
    }

    @Test fun di2OnlyTheOneInTheSetup() {
        // A café full of other Di2 bikes is ignored, however close: only the known address is ever connected.
        val l = Di2BleLogic(pinned = RD)
        for (t in 0..200_000L step 1000) { l.advert(t, "22:22:22:22:22:22", -40); assertEquals(emptyList<String>(), names(l.tick(t, true, "Road"))) }
        l.advert(201_000, RD, -75)
        assertEquals(listOf(Di2BleLogic.Do.Connect(RD)), l.tick(201_000, true, "Road"))
        assertEquals("02:00:00:00:00:06", Di2.ADDRESS)
    }

    // ---- which bike ----

    @Test fun crankCount() {
        assertEquals(0x0e, crankRevolutions(hex("20 00 7b 00 0e 00 ff 0e")))                // MTB pedals, flags 0x0020
        assertEquals(0x0102, crankRevolutions(hex("23 00 64 00 c8 02 01 00 04")))           // with pedal balance, flags 0x0023
        assertNull(crankRevolutions(hex("00 00 64 00")))
    }

    @Test fun bikeFromWorkNotFromBeingAwake() {
        // Two bikes side by side: the MTB's derailleur is awake and connects first, then the Road's pedals.
        val c = BikeChooser()
        assertTrue(c.heard("MTB")); assertEquals("MTB", c.bike); assertFalse(c.settled)
        assertFalse(c.heard("Road")); assertEquals("MTB", c.bike)                        // a second weak signal changes nothing
        // The Road's cranks start turning: 90 rpm.
        var changed = false
        for (i in 0..5) changed = c.cranks("Road", 60_000L + i * 667, 100 + i) || changed
        assertTrue(changed); assertEquals("Road", c.bike); assertTrue(c.settled)
        // The MTB's pedals knocked once in passing do not take the ride back; nor does its derailleur.
        assertFalse(c.cranks("MTB", 70_000, 7)); assertFalse(c.cranks("MTB", 71_000, 8)); assertFalse(c.heard("MTB"))
        assertEquals("Road", c.bike)
        c.reset(); assertNull(c.bike); assertFalse(c.settled)
    }

    @Test fun bikeNeedsRealPedalling() {
        val c = BikeChooser()
        // One or two revolutions (a pedal spun while wheeling the bike out) settle nothing.
        assertFalse(c.cranks("MTB", 0, 10)); assertFalse(c.cranks("MTB", 1000, 11)); assertFalse(c.cranks("MTB", 2000, 12))
        assertNull(c.bike)
        // Slow revolutions spread over a minute are not pedalling either.
        for (i in 0..5) assertFalse(c.cranks("MTB", 100_000L + i * 20_000, 20 + i))
        // The counter repeating itself (four notifications a second, no new revolution) counts once.
        for (i in 0..20) assertFalse(c.cranks("MTB", 300_000L + i * 250, 40))
        assertNull(c.bike)
        var changed = false
        for (i in 0..4) changed = c.cranks("MTB", 400_000L + i * 800, 50 + i) || changed
        assertTrue(changed); assertEquals("MTB", c.bike)
        // A settled bike gives way once its own cranks have been still for a while and another bike is pedalled.
        changed = false
        for (i in 0..4) changed = c.cranks("Road", 500_000L + i * 800, 50 + i) || changed
        assertTrue(changed); assertEquals("Road", c.bike)
    }

    @Test fun derailleurChannelsFollowTheBike() {
        // Not known yet: both derailleurs are listened for. A bike that is known listens for its own and no other;
        // the Gravel on the trainer has neither, and its trainer's channel has the radio to itself.
        assertTrue(setup.wantsAxs(null)); assertTrue(setup.wantsDi2(null))
        assertTrue(setup.wantsAxs("MTB")); assertFalse(setup.wantsDi2("MTB"))
        assertFalse(setup.wantsAxs("Road")); assertTrue(setup.wantsDi2("Road"))
        assertFalse(setup.wantsAxs(Trainer.BIKE)); assertFalse(setup.wantsDi2(Trainer.BIKE))
    }

    // ---- tail light ----

    private fun LightPolicy.go(now: Long, session: Int, night: Boolean, threat: Boolean): String? =
        tick(now, session, night, threat)?.let { (mode, why) -> written(now, session, mode); "${mode.name} $why" }

    @Test fun lightFollowsDayAndNightOnly() {
        val l = LightPolicy()
        assertEquals(LightMode.DAY_FLASH, l.mode(night = false, threat = false)); assertEquals(LightMode.DAY_FLASH, l.mode(false, true))
        assertEquals(LightMode.NIGHT_FLASH, l.mode(true, false)); assertEquals(LightMode.NIGHT_FLASH, l.mode(true, true))
        assertArrayEquals(hex("06 09 01 13"), LightMode.DAY_FLASH.command); assertArrayEquals(hex("06 09 01 14"), LightMode.NIGHT_FLASH.command)
        var t = 100_000L
        assertNull(l.go(t, 0, false, false))                              // radar not connected: nothing to write
        assertEquals("DAY_FLASH connect", l.go(t, 1, false, false))
        // Vehicles come and go: the unit reacts by itself, the app writes nothing.
        for (i in 1..120) { t += 1000; assertNull(l.go(t, 1, false, i % 20 < 8)) }
        // Dusk flicker (day/night flipping every 10-30 s, as a light sensor gives it): no write until it has held a minute.
        for (i in 1..50) { t += 1000; assertNull(l.go(t, 1, i % 20 < 10, false)) }
        var wrote: String? = null; var after = 0
        while (wrote == null) { t += 1000; after++; wrote = l.go(t, 1, true, false) }
        assertEquals("NIGHT_FLASH night", wrote); assertTrue("after $after s", after in 59..61)
        // The link drops and comes back: the mode is asserted again, once.
        assertNull(l.go(t + 1000, 0, true, false))
        assertEquals("NIGHT_FLASH reconnect", l.go(t + 20_000, 2, true, false))
        assertNull(l.go(t + 21_000, 2, true, false))
    }

    @Test fun lightWritesAreSpacedAndRetried() {
        val l = LightPolicy()
        assertEquals("DAY_FLASH connect", l.go(0, 1, false, false))
        // A reconnect two seconds after a write waits for the spacing.
        assertNull(l.go(2000, 2, false, false)); assertNull(l.go(4000, 2, false, false))
        assertEquals("DAY_FLASH reconnect", l.go(5000, 2, false, false))
        // A write that Bluetooth would not take is tried again after the spacing, not every second.
        assertEquals(LightMode.DAY_FLASH, l.tick(20_000, 3, false, false)?.first); l.failed(20_000)
        assertNull(l.tick(21_000, 3, false, false)); assertNull(l.tick(24_000, 3, false, false))
        assertEquals("DAY_FLASH reconnect", l.go(25_000, 3, false, false))
        // The button on the unit changed the mode: ours is put back.
        l.unitChanged()
        assertEquals("DAY_FLASH button", l.go(40_000, 3, false, false))
        assertNull(l.go(50_000, 3, false, false))
    }

    @Test fun lightDrivenByTheAppWhenAsked() {
        // The fallback, should the unit not react to vehicles by itself while its mode is set by command.
        val l = LightPolicy(appDrivesThreat = true)
        assertEquals(LightMode.NIGHT_FLASH, l.mode(false, false)); assertEquals(LightMode.DAY_FLASH, l.mode(false, true))
        assertEquals(LightMode.PELOTON, l.mode(true, false)); assertEquals(LightMode.NIGHT_FLASH, l.mode(true, true))
        assertEquals("NIGHT_FLASH connect", l.go(0, 1, false, false))
        assertNull(l.go(10_000, 1, false, false))
        assertEquals("DAY_FLASH vehicle", l.go(11_000, 1, false, true))              // at once
        for (t in 12_000L..20_000L step 1000) assertNull(l.go(t, 1, false, true))    // while it is there: no more writes
        // Gone at 20 s: the aggressive mode is held 5 s more, and a target that flickers in between restarts the hold.
        assertNull(l.go(21_000, 1, false, false)); assertNull(l.go(23_000, 1, false, false))
        assertNull(l.go(24_000, 1, false, true))
        assertNull(l.go(25_000, 1, false, false)); assertNull(l.go(28_000, 1, false, false))
        assertEquals("NIGHT_FLASH clear", l.go(29_000, 1, false, false))
        // The next car arrives a second after the light went back: the answer may come sooner than the ordinary spacing.
        assertEquals("DAY_FLASH vehicle", l.go(30_000, 1, false, true))
        // Never more than one write a second, whatever the radar does.
        var writes = 0
        for (i in 0 until 600) if (l.go(40_000L + i * 100, 1, false, i % 3 == 0) != null) writes++
        assertTrue("writes $writes", writes <= 1)
    }

    // ---- the radar link: only for an outdoor ride that is under way ----

    @Test fun radarLinkFollowsTheRide() {
        val r = RadarLinkPolicy()
        var t = 0L
        fun run(seconds: Int, moving: Boolean, indoor: Boolean = false): List<String> { val out = ArrayList<String>(); repeat(seconds) { t += 1000; r.tick(t, moving, indoor)?.let { out += it } }; return out }
        // Awake indoors for an hour, the radar advertising next to it: nothing.
        assertEquals(emptyList<String>(), run(3600, moving = false)); assertFalse(r.wanted)
        // A GPS twitch of a few seconds is not a ride.
        assertEquals(emptyList<String>(), run(6, true)); assertEquals(emptyList<String>(), run(30, false))
        // Ten seconds of movement: the ride is on, connect.
        assertEquals(emptyList<String>(), run(9, true)); assertEquals(listOf("connect"), run(1, true)); assertTrue(r.wanted)
        assertEquals(emptyList<String>(), run(1800, true))
        // A traffic light, a photo: kept. Five minutes at the café: let go.
        assertEquals(emptyList<String>(), run(120, false)); assertEquals(emptyList<String>(), run(60, true))
        assertEquals(emptyList<String>(), run(299, false)); assertEquals(listOf("release standing 5 min"), run(1, false)); assertFalse(r.wanted)
        assertEquals(emptyList<String>(), run(1200, false))
        // Rolling again: back after five seconds, not ten.
        assertEquals(emptyList<String>(), run(4, true)); assertEquals(listOf("connect"), run(1, true))
        // The ride is ended from the menu: let go at once; and the next ride needs its ten seconds again.
        assertEquals("release ride end", r.end("ride end")); assertNull(r.end("sleep"))
        assertEquals(emptyList<String>(), run(9, true)); assertEquals(listOf("connect"), run(1, true))
        // On the trainer nothing is ever connected, and a link is dropped when the ride turns out to be indoors.
        assertEquals(listOf("release indoor"), run(1, true, indoor = true))
        assertEquals(emptyList<String>(), run(3600, true, indoor = true))
    }

    @Test fun lightOnlyOnAMovingRide() {
        val l = LightPolicy()
        // Connected but standing (the grace period after a stop, or a connection that completes at a red light): no command.
        for (t in 0..60_000L step 1000) assertNull(l.tick(t, 1, false, false, moving = false))
        assertEquals(LightMode.DAY_FLASH, l.tick(61_000, 1, false, false, moving = true)?.first)
        assertArrayEquals(hex("06 09 01 1f"), LightMode.OFF.command)      // what the release sends before it lets go
    }

    // ---- the road behind ----

    /** [n] cars that are right behind: gone from the list, they went past. */
    private fun cars(n: Int) = List(n) { Vehicle(8, 30, id = it) }

    /** The all-clear must not sound for a car that only left the radar's view and is still behind. */
    @Test fun noAllClearForACarThatOnlyWentOutOfSight() {
        fun ends(vararg frames: Pair<Long, List<Vehicle>>): String? { val r = RoadWatch(); for ((t, v) in frames) r.frame(t, v); return r.frame(frames.last().first + 4_100, emptyList()) }
        val far = Vehicle(47, 5, id = 1)
        assertNull(ends(100_000L to listOf(Vehicle(90, 30, id = 1)), 104_000L to listOf(far)))                                     // settled 47 m behind
        assertEquals("clear", ends(100_000L to listOf(far), 104_000L to listOf(Vehicle(9, 40, id = 1))))                             // went past
        assertEquals("clear", ends(100_000L to listOf(far), 104_000L to listOf(Vehicle(20, 70, id = 1))))                            // past within the second
        assertNull(ends(100_000L to listOf(far), 102_000L to listOf(Vehicle(110, 60, id = 2)), 104_000L to listOf(Vehicle(8, 60, id = 2))))     // the second passed, the first is still there somewhere
        assertEquals("clear", ends(100_000L to listOf(far), 102_000L to listOf(Vehicle(40, 60, id = 2)), 104_000L to listOf(Vehicle(8, 60, id = 2))))   // the same car under a new number
    }

    @Test fun alertAndAllClear() {
        val r = RoadWatch(lonelyMs = 30_000, settleMs = 4_000)
        assertEquals("radar", r.frame(100_000, cars(1)))              // a car on a lonely road
        assertNull(r.frame(100_150, cars(2)))                         // a second one joins
        assertNull(r.frame(103_000, cars(1)))                         // one leaves, one is still tracked: silent
        assertNull(r.frame(104_000, cars(0))); assertNull(r.frame(104_150, cars(1)))     // flicker: no clear, no second alert
        assertNull(r.frame(106_000, cars(0))); assertNull(r.frame(108_000, cars(0)))     // empty, but not yet for 4 s
        assertEquals("clear", r.frame(108_200, cars(0)))
        assertNull(r.frame(111_000, cars(0)))                         // once
        // Traffic: the next car comes 10 s later. No alert (the road was not lonely), so no all-clear after it either.
        assertNull(r.frame(120_000, cars(1))); assertNull(r.frame(122_000, cars(0))); assertNull(r.frame(130_000, cars(0)))
        // Lonely again 31 s later.
        assertEquals("radar", r.frame(153_500, cars(1)))
        // The radar link drops with the car still behind: no all-clear out of silence, and none when it returns much later.
        r.silent()
        assertNull(r.frame(300_000, cars(0)))
        assertEquals("radar", r.frame(301_000, cars(1)))
        assertNull(r.frame(302_000, cars(0))); assertEquals("clear", r.frame(305_100, cars(0)))
    }
}
