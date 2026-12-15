package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The power bench's plan and its runner ([PowerBench]), on a fake clock with a fake gauge: no device, no waiting. */
class PowerBenchTest {
    init { useTestSetup() }

    private class Rig : BenchRig {
        var now = 1_000_000L
        var ua = -200_000
        var charging = false
        var refusal: String? = null
        var screenOn = true
        /** Seconds the screen takes to follow what the state asks. */
        var screenLagS = 0
        private var screenAskedAt = 0L
        val log = ArrayList<String>()
        val applied = ArrayList<BenchState?>()
        val views = ArrayList<BenchView?>()
        val seconds = ArrayList<Pair<BenchState, Int>>()
        val sleeps = ArrayList<Long>()
        var wakes = 0
        var remembered: Boolean? = null
        var rememberedBeforeFirstLine = false
        private var want: BenchState? = null
        private fun settle() { val w = want ?: return; if (now - screenAskedAt >= screenLagS * 1000L) screenOn = w.screen != BenchScreen.OFF }
        override fun elapsedMs() = now
        override fun currentUa() = ua
        override fun sample() = " f0=1804800 f1=300000"
        override fun gauge() = "uah=2818000"
        override fun facts(): String { settle(); return "screen=${if (screenOn) "on" else "off"} links=0 online=0 cpu=${now / 10}" }
        override fun refusal() = if (charging) "charging" else refusal
        override fun charging() = charging
        override fun apply(state: BenchState?) { applied.add(state); if (state?.screen != want?.screen) screenAskedAt = now; want = state; if (state == null) screenOn = true }
        override fun ready(state: BenchState): Boolean { settle(); return (state.screen == BenchScreen.OFF) != screenOn }
        override fun second(state: BenchState, second: Int) { seconds.add(state to second) }
        override fun sleepFor(ms: Long) { sleeps.add(ms) }
        override fun wake() { wakes++ }
        override fun show(view: BenchView?) { views.add(view) }
        override fun clockIn(inS: Int) = "+$inS"
        override fun remember(on: Boolean) { if (on && log.isEmpty()) rememberedBeforeFirstLine = true; remembered = on }
        override fun log(line: String) { log.add(line) }
        /** One second passes and the service's tick comes. */
        fun tick(bench: PowerBench, times: Int = 1) = repeat(times) { now += 1000; bench.tick() }
    }

    private fun steps(plan: List<BenchStep>) = plan.map { it.name }

    @Test fun plansFitTheirTime() {
        assertTrue("default under 75 min: ${BenchPlans.totalS(BenchPlans.DEFAULT)} s", BenchPlans.totalS(BenchPlans.DEFAULT) <= 75 * 60)
        assertTrue("default is worth an hour", BenchPlans.totalS(BenchPlans.DEFAULT) >= 55 * 60)
        assertTrue("quick under 25 min: ${BenchPlans.totalS(BenchPlans.QUICK)} s", BenchPlans.totalS(BenchPlans.QUICK) in 15 * 60..25 * 60)
        assertEquals(BenchPlans.DEFAULT, BenchPlans.plan("default")); assertEquals(BenchPlans.DEFAULT, BenchPlans.plan(null))
        assertEquals(BenchPlans.QUICK, BenchPlans.plan("quick")); assertNull(BenchPlans.plan("everything"))
        for (p in listOf(BenchPlans.DEFAULT, BenchPlans.QUICK)) assertEquals("names are unique", steps(p).size, steps(p).toSet().size)
    }

    /** Every measured step stands between two baselines of its own kind, at most five steps away: drift is taken out by the pair. */
    @Test fun everyStepIsBracketedByItsBaseline() {
        for (p in listOf(BenchPlans.DEFAULT, BenchPlans.QUICK)) {
            assertTrue(p.first().isBase); assertTrue(p.last().isBase)
            for ((i, s) in p.withIndex()) {
                if (s.isBase || s.base == "none") continue
                val before = (i - 1 downTo 0).firstOrNull { p[it].isBase && p[it].base == s.base }
                val after = (i + 1 until p.size).firstOrNull { p[it].isBase && p[it].base == s.base }
                assertNotNull("${s.name} has a ${s.base} baseline before it", before); assertNotNull("${s.name} has a ${s.base} baseline after it", after)
                assertTrue("${s.name}: baselines within five steps", i - before!! <= 5 && after!! - i <= 5)
            }
        }
        assertEquals("the baseline at the start, in the middle (three more) and at the end", 5, BenchPlans.DEFAULT.count { it.isBase && it.base == "lit" })
        assertEquals(4, BenchPlans.DEFAULT.count { it.isBase && it.base == "dark" })
    }

    /** One consumer per step: against its baseline a step differs in one field (the ride, which is everything, and the sleep apart). */
    @Test fun oneConsumerPerStep() {
        fun fields(s: BenchState) = listOf(s.screen, s.page, s.gps, s.sensors, s.ble, s.ant, s.wifi, s.recorderBps, s.cpuPct, s.ride, s.sleep)
        for (p in listOf(BenchPlans.DEFAULT, BenchPlans.QUICK)) for (s in p) {
            if (s.isBase || s.state.ride) continue
            val base = if (s.state.screen == BenchScreen.OFF) BenchPlans.DARK else BenchPlans.LIT
            assertEquals("${s.name} changes one thing", 1, fields(s.state).zip(fields(base)).count { it.first != it.second })
        }
        val ride = BenchPlans.DEFAULT.single { it.state.ride }.state
        assertTrue(ride.gps && ride.sensors && ride.ble == BenchBle.NORMAL && ride.ant == BenchAnt.SEARCH && ride.screen == BenchScreen.SYSTEM && ride.wifi == BenchWifi.OFF)
    }

    /** Android darkens the screen only five minutes after the last button: the dark block starts later than that, the quick plan has none. */
    @Test fun theDarkBlockWaitsOutTheScreenTimeout() {
        val firstDark = BenchPlans.DEFAULT.indexOfFirst { it.state.screen == BenchScreen.OFF }
        assertTrue(BenchPlans.totalS(BenchPlans.DEFAULT.take(firstDark)) > BenchPlans.SCREEN_TIMEOUT_S + 60)
        assertTrue(BenchPlans.QUICK.none { it.state.screen == BenchScreen.OFF || it.state.sleep })
        // Wi-Fi comes with leaving the ROM's ride state, and outside it a dark Karoo powers off: Wi-Fi steps are lit.
        assertTrue(BenchPlans.DEFAULT.filter { it.state.wifi != BenchWifi.OFF }.all { it.state.screen != BenchScreen.OFF })
        // Once dark, the screen comes back only for the ride: one wait for the timeout, not several.
        val screens = BenchPlans.DEFAULT.map { it.state.screen == BenchScreen.OFF }
        assertEquals(listOf(false, true, false), screens.fold(ArrayList<Boolean>()) { acc, d -> if (acc.lastOrNull() != d) acc.add(d); acc })
    }

    @Test fun refusesOnTheChargerDuringARideAndTwice() {
        val rig = Rig(); val bench = PowerBench(rig)
        rig.charging = true
        assertEquals("charging", bench.start("quick")); assertFalse(bench.running)
        rig.charging = false; rig.refusal = "ride"
        assertEquals("ride", bench.start("quick"))
        assertEquals("no-such-plan", bench.start("everything"))
        assertTrue(rig.applied.isEmpty()); assertNull(rig.remembered)
        assertEquals(listOf("bench refused why=charging", "bench refused why=ride", "bench refused why=no-such-plan"), rig.log)
        rig.refusal = null
        assertNull(bench.start("quick")); assertTrue(bench.running)
        assertEquals("running", bench.start("quick"))
    }

    @Test fun runsTheQuickPlanToItsEndAndRestores() {
        val rig = Rig(); val bench = PowerBench(rig)
        assertNull(bench.start("quick"))
        assertTrue("remembered before anything is written", rig.rememberedBeforeFirstLine)
        assertEquals("bench start plan=quick steps=10 total_s=${BenchPlans.totalS(BenchPlans.QUICK)} uah=2818000", rig.log[0])
        var guard = 0
        while (bench.running && guard++ < 5000) { rig.ua -= 7; rig.tick(bench) }
        assertFalse(bench.running)
        // On the plan's clock: the whole of it, and not a second more than the one tick each boundary takes.
        assertTrue(guard in BenchPlans.totalS(BenchPlans.QUICK)..BenchPlans.totalS(BenchPlans.QUICK) + 2 * BenchPlans.QUICK.size)
        assertEquals(BenchPlans.QUICK.map { it.state } + listOf(null), rig.applied)
        assertEquals(false, rig.remembered)
        assertNull(rig.views.last()); assertEquals(BenchPlans.QUICK.size + 1, rig.views.size)
        assertEquals(BenchView(1, 10, "lit-base-1", "+${BenchPlans.totalS(BenchPlans.QUICK)}", BenchScreen.SYSTEM, BenchPage.BENCH), rig.views[0])
        assertEquals("bench end why=done uah=2818000", rig.log.last())
        // Every step: begin, a current reading a second, end; in the plan's order.
        var i = 1
        for ((n, step) in BenchPlans.QUICK.withIndex()) {
            assertTrue(rig.log[i], rig.log[i].startsWith("bench step=${step.name} begin n=${n + 1} of=10 base=${step.base} plan_s=${step.measureS} uah=2818000 screen=on "))
            i++
            var readings = 0
            while (rig.log[i].startsWith("bench ua=-")) { assertTrue(rig.log[i], rig.log[i].endsWith(" f0=1804800 f1=300000")); readings++; i++ }
            assertEquals(step.name, step.measureS - 1, readings)
            assertTrue(rig.log[i], rig.log[i].startsWith("bench step=${step.name} end n=${n + 1} s=${step.measureS} uah=2818000 "))
            i++
        }
        assertEquals(rig.log.size - 1, i)
        // The rig was called every second of every step, settling included, counted from the step's start.
        val gps = rig.seconds.filter { it.first.gps && !it.first.ride }.map { it.second }
        assertEquals((0 until 30 + BenchPlans.GPS_S - 1).toList(), gps)
    }

    @Test fun aButtonEndsItAtOnceAndEverythingIsRestored() {
        val rig = Rig(); val bench = PowerBench(rig)
        bench.start("default")
        rig.tick(bench, 200)                               // into the second step
        assertEquals(1, bench.at)
        bench.abort("button")
        assertFalse(bench.running); assertNull(bench.state)
        assertNull(rig.applied.last()); assertNull(rig.views.last()); assertEquals(false, rig.remembered)
        assertEquals("bench end why=button uah=2818000", rig.log.last())
        val lines = rig.log.size
        rig.tick(bench, 10); bench.abort("button")
        assertEquals("nothing more is written or done", lines, rig.log.size)
        // And it can be started again.
        assertNull(bench.start("quick"))
    }

    @Test fun theChargerEndsIt() {
        val rig = Rig(); val bench = PowerBench(rig)
        bench.start("quick"); rig.tick(bench, 50)
        rig.charging = true; rig.tick(bench)
        assertFalse(bench.running)
        assertEquals("bench end why=charger uah=2818000", rig.log.last()); assertNull(rig.applied.last())
    }

    /**
     * A dark step begins when the screen is really off, not when it was asked to be; and after a minute's grace whatever
     * it is, with the fact in the line.
     */
    @Test fun aDarkStepWaitsForTheScreen() {
        fun beginOfFirstDark(lagS: Int): Pair<Long, String> {
            val rig = Rig(); val bench = PowerBench(rig)
            bench.start("default")
            val dark = BenchPlans.DEFAULT.indexOfFirst { it.state.screen == BenchScreen.OFF }
            var guard = 0
            while (bench.at < dark && guard++ < 5000) rig.tick(bench)
            rig.screenLagS = lagS
            val entered = rig.now
            while (rig.log.none { it.startsWith("bench step=dark-base-1 begin") } && guard++ < 6000) rig.tick(bench)
            return (rig.now - entered) / 1000 to rig.log.first { it.startsWith("bench step=dark-base-1 begin") }
        }
        val (prompt, line) = beginOfFirstDark(7)
        assertEquals("its own settling time when the screen is off by then", 40L, prompt); assertTrue(line, " screen=off " in line)
        val (slow, lineSlow) = beginOfFirstDark(75)
        assertEquals(75L, slow); assertTrue(" screen=off " in lineSlow)
        val (never, lineNever) = beginOfFirstDark(100_000)
        assertEquals(40L + BenchPlans.READY_EXTRA_S, never); assertTrue("the line says what was so", " screen=on " in lineNever)
    }

    /** Asleep nothing ticks: the alarm's one tick five minutes on ends the step, with the time that really passed. */
    @Test fun theSleepStepIsMeasuredAcrossTheSleep() {
        val rig = Rig(); val bench = PowerBench(rig)
        bench.start("default")
        val sleep = BenchPlans.DEFAULT.indexOfFirst { it.state.sleep }
        var guard = 0
        while (bench.at < sleep && guard++ < 6000) rig.tick(bench)
        assertEquals(listOf(300_000L), rig.sleeps)
        assertTrue(rig.log.last(), rig.log.last().startsWith("bench step=sleep begin n=${sleep + 1} of=${BenchPlans.DEFAULT.size} base=none plan_s=300 "))
        val before = rig.log.size
        rig.now += 301_000; bench.tick()                   // the alarm
        assertEquals(1, rig.wakes)
        assertTrue(rig.log[before], rig.log[before].startsWith("bench step=sleep end n=${sleep + 1} s=301 "))
        assertEquals("the ride follows", "ride", BenchPlans.DEFAULT[bench.at].name)
        // Ended by a button in its sleep: the processor is held awake again before anything else.
        val rig2 = Rig(); val bench2 = PowerBench(rig2)
        bench2.start("default"); guard = 0
        while (bench2.at < sleep && guard++ < 6000) rig2.tick(bench2)
        bench2.abort("button")
        assertEquals(1, rig2.wakes); assertNull(rig2.applied.last())
    }

    @Test fun theBenchHasALogFileToItself() {
        val dir = File(System.getProperty("java.io.tmpdir"), "bench-" + System.nanoTime())
        Recorder.close(); Recorder.open(dir)
        try {
            val first = Recorder.file!!
            Recorder.rec("stat dist=0"); Recorder.rotate()
            val second = Recorder.file!!
            Recorder.rec("SIMULATION power bench (not a ride)"); Recorder.rotate()       // within the same second as the last
            val third = Recorder.file!!
            Recorder.rec("stat dist=1"); Recorder.flush()
            assertEquals("three files", 3, setOf(first.name, second.name, third.name).size)
            assertFalse(first.readText().contains("SIMULATION")); assertFalse(third.readText().contains("SIMULATION"))
            assertTrue(second.readText().contains("SIMULATION power bench"))
            assertEquals(third.length(), Recorder.flushed)
        } finally { Recorder.close(); dir.deleteRecursively() }
    }

    /** The baseline is the system's brightness, which is what a ride has; the night level is a step. Whole cores are measured, not extrapolated. */
    @Test fun theLitBaselineIsTheSystemLevelAndWholeCoresAreSteps() {
        assertEquals(BenchScreen.SYSTEM, BenchPlans.LIT.screen)
        assertEquals(BenchScreen.SYSTEM, BenchPlans.RIDE.screen)
        for (p in listOf(BenchPlans.DEFAULT, BenchPlans.QUICK)) {
            assertEquals(BenchScreen.NIGHT, p.single { it.name == "screen-night" }.state.screen)
            assertEquals(100, p.single { it.name == "cpu-100" }.state.cpuPct)
            assertEquals(BenchPlans.GPS_S, p.single { it.name == "gps" }.measureS)
        }
        assertEquals(200, BenchPlans.DEFAULT.single { it.name == "cpu-200" }.state.cpuPct)
    }

    @Test fun theLoadIsOneThreadPerWholeCoreAndStopsWhenAskedTo() {
        val load = BenchLoad()
        fun alive() = Thread.getAllStackTraces().keys.filter { it.name == "bench-load" && it.isAlive }
        fun settle(n: Int) { val until = System.currentTimeMillis() + 3000; while (alive().size != n && System.currentTimeMillis() < until) Thread.sleep(20) }
        load.set(25); settle(1); assertEquals(1, alive().size)
        load.set(100); settle(1); assertEquals(1, alive().size)
        load.set(200); settle(2); assertEquals(2, alive().size)
        load.set(0); settle(0); assertEquals(0, alive().size)
    }
}
