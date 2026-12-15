package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The pedals' ANT+ broadcast as a source of power (AntPower.kt): the pages into watts and rpm (real captured pages,
 * checked against the Bluetooth measurement of the same moment), which source has the ride at every moment
 * ([PowerFallback]), that the engine's totals have no hole and count nothing twice, and the rate line. Pure JVM.
 */
class AntPowerTest {
    init { useTestSetup() }

    private fun AntPowerDecoder.hex(h: String) = feed(hexToBytes(h))

    // ---- the pages ----

    @Test fun thePowerOnlyPageOfTheProMx() {
        // Captured pages; Bluetooth said 425 W (`2000a901…`) 0.15 s before the second one.
        val d = AntPowerDecoder()
        assertEquals(AntPowerReading(351, 79, 0x10), d.hex("102dff4f6b675f01"))
        assertEquals(AntPowerReading(425, 72, 0x10), d.hex("102eff481469a901"))
        assertNull("the same page again (it is sent four times a second) is not a second measurement", d.hex("102eff481469a901"))
        // Coasting: the count goes on, at 0 W and 0 rpm (Bluetooth: `200000001c120a60`). Coasting is a reading, not silence.
        assertEquals(AntPowerReading(0, 0, 0x10), d.hex("102fff0014690000"))
        assertEquals(AntPowerReading(0, 0, 0x10), d.hex("1030ff0014690000"))
        // Pedal smoothness, product information, and a page cut short: nothing.
        assertNull(d.hex("1330ffffffffffff")); assertNull(d.hex("51ff1e4900000000")); assertNull(d.feed(byteArrayOf(0x10, 1, 2)))
        assertEquals(4, d.events)
        // A cadence the pedals do not know (0xFF) is "not said", and watts beyond any rider are no reading.
        assertEquals(AntPowerReading(200, -1, 0x10), d.hex("1031ffff0000c800"))
        assertNull(d.hex("1032ff500000ffff"))
    }

    @Test fun theDuoSendsBothPagesAndOneSpeaks() {
        // Captured pages; Bluetooth beside them: 243 W (`2300f300…`), 174 W (`2300ae00…`).
        val d = AntPowerDecoder()
        assertNull(d.hex("1279795be3fb3243"))
        assertEquals(AntPowerReading(243, 91, 0x10), d.hex("1079b15b789cf300"))
        assertNull("crank torque beside power-only: not a second reading of the same second", d.hex("127a7a5a3c01a346"))
        assertNull(d.hex("137ba8a32b29ffff")); assertNull(d.hex("127c7c572c0ce74e"))
        assertEquals(AntPowerReading(174, 90, 0x10), d.hex("107ea15abfa1ae00"))
        assertEquals("the two power-only pages, and the crank-torque page that came before the first of them", 3, d.events)
    }

    @Test fun crankTorqueAloneGivesPowerBetweenTwoPages() {
        // The same pages on a channel that never shows a 0x10. 128·π·Δtorque/Δtime: 881 over 1369, then 2116 over 2800 (one page lost between).
        val d = AntPowerDecoder()
        assertNull("the first page has nothing before it", d.hex("1279795be3fb3243"))
        assertEquals(AntPowerReading(259, 90, 0x12), d.hex("127a7a5a3c01a346"))
        assertNull(d.hex("127a7a5a3c01a346"))
        assertEquals(AntPowerReading(304, 87, 0x12), d.hex("127c7c572c0ce74e"))
        assertEquals(AntPowerReading(310, 86, 0x12), d.hex("127d7d56ba112f53"))
        // After the channel lost them and found them again nothing is measured across the gap.
        d.reset(); assertNull(d.hex("1281815909270d60"))
    }

    // ---- which source has the ride ----

    @Test fun bluetoothSilentAndTheBroadcastGoesOn() {
        // Bluetooth is silent for 100 s while the broadcast goes on, one page a second.
        val f = PowerFallback(); val lines = ArrayList<String>(); val t0 = 1_000_000L
        var fromAnt = 0
        for (s in 0..200) { val t = t0 + s * 1000L
            if (s <= 60 || s >= 161) f.ble(t)?.let { lines += "$s $it" }
            assertTrue("a Bluetooth measurement always has the ride", s !in 0..60 && s < 161 || f.src == PowerFallback.Src.BLE)
            f.ant(t + 300)?.let { lines += "$s $it" }; if (f.src == PowerFallback.Src.ANT) fromAnt++
            f.tick(t + 500)?.let { lines += "$s $it" }
            // The page: never "lost" for a second of it. (Bluetooth's own link stands for the first seconds of its silence.)
            if (s >= 64 && s < 161) assertTrue("second $s", f.covering(t + 500))
        }
        assertEquals(listOf("0 power src=ble", "63 power src=ant was=ble ble-silent=3.3s", "161 power src=ble was=ant for=97.7s"), lines)
        assertEquals("broadcast readings that were the ride's", 98, fromAnt)
        assertEquals(97_700L, f.antMs)
    }

    @Test fun oneLostNotificationIsNoSwitch() {
        // A 3.15 s gap between two notifications was seen in a capture; 2 s is one lost packet.
        val f = PowerFallback(); var t = 0L
        repeat(30) { t += 1000; f.ble(t); f.ant(t + 400); assertNull(f.tick(t + 900)) }
        t += 2000; f.ant(t - 600); assertNull(f.tick(t - 100)); assertNull(f.ble(t))
        assertEquals(PowerFallback.Src.BLE, f.src)
    }

    @Test fun pedalsThatSleepAtAStopSwitchNothing() {
        // When the pedals fall asleep (`status=19`) both radios end in the same second. No ANT+ stretch of one stale reading; "no source"
        // once 15 s are over, and Bluetooth again at the wake.
        val f = PowerFallback(); val lines = ArrayList<String>(); var t = 0L
        repeat(60) { t += 1000; f.ble(t); f.ant(t + 200); f.tick(t + 500) }
        val asleep = t
        repeat(600) { t += 1000; f.tick(t)?.let { lines += it }; assertFalse(f.covering(t)); assertFalse(f.src == PowerFallback.Src.ANT) }
        assertEquals(listOf("power src=none was=ble for=75.0s ble-silent=16.0s ant-silent=15.8s"), lines)
        assertTrue(f.bleSilent(asleep + 4000))
        // They wake: the broadcast a second before the link. It may have the ride for that second, and Bluetooth takes it back.
        f.ant(t + 100)?.let { lines += it }; f.ble(t + 1100)?.let { lines += it }
        assertEquals("power src=ant was=none ble-silent=600.1s", lines[1]); assertTrue(lines[2].startsWith("power src=ble was=ant for=1.0s"))
    }

    @Test fun pedalsThatRestartAreSilentOnBothAndWhicheverComesFirstHasTheRide() {
        // Pedals that restart (their crank count begins again at 0) send nothing for a minute, then the broadcast, 8 s before the link.
        val f = PowerFallback(); val lines = ArrayList<String>(); var t = 0L
        repeat(60) { t += 1000; f.ble(t); f.ant(t + 200); f.tick(t + 500) }
        repeat(58) { t += 1000; f.tick(t)?.let { lines += it }; assertFalse(f.covering(t)) }
        repeat(8) { t += 1000; f.ant(t)?.let { lines += it }; assertEquals(PowerFallback.Src.ANT, f.src); assertTrue(f.covering(t + 900)); f.tick(t + 500) }
        t += 1000; f.ble(t)?.let { lines += it }
        assertEquals(listOf("power src=none was=ble for=75.0s ble-silent=16.0s ant-silent=15.8s", "power src=ant was=none ble-silent=59.0s", "power src=ble was=ant for=8.0s"), lines)
    }

    @Test fun theBroadcastAloneNeverStartsARidesPower() {
        // Before Bluetooth has given this ride power the broadcast is nothing (Bluetooth is the primary; and the bike is not settled without it).
        val f = PowerFallback(); var t = 0L
        repeat(120) { t += 1000; assertNull(f.ant(t)); assertNull(f.tick(t + 500)); assertEquals(PowerFallback.Src.NONE, f.src); assertFalse(f.covering(t)) }
        f.ble(t); assertEquals(PowerFallback.Src.BLE, f.src)
        // A ride ended, or the Karoo slept: forgotten.
        f.reset(); t += 10_000; assertNull(f.ant(t)); assertEquals(PowerFallback.Src.NONE, f.src); assertFalse(f.bleSilent(t))
    }

    @Test fun theBroadcastHoldsThroughLostPacketsAndIsGivenUpAfter15s() {
        val f = PowerFallback(); var t = 0L
        repeat(20) { t += 1000; f.ble(t); f.ant(t) }
        repeat(10) { t += 1000; f.ant(t); f.tick(t) }
        assertEquals(PowerFallback.Src.ANT, f.src)
        // Four seconds without a page: still the source, still on the page; at five the page says so (the engine shows 0 W from 4.5 s).
        assertNull(f.tick(t + 4000)); assertTrue(f.covering(t + 4000)); assertFalse(f.covering(t + 5000))
        assertNull(f.ant(t + 6000)); assertTrue(f.covering(t + 6500))
        assertNull(f.tick(t + 20_000)); assertEquals("power src=none was=ant for=27.1s ble-silent=31.1s ant-silent=15.1s", f.tick(t + 21_100))
    }

    // ---- the ride's totals ----

    /** The engine fed as RideService feeds it: Bluetooth measurements always, the broadcast's only while it is the source. */
    private fun ride(broadcast: Boolean): Triple<RideEngine, RideState, List<String>> {
        val e = RideEngine(); val f = PowerFallback(); val lines = ArrayList<String>(); val t0 = 1_705_000_000_000L
        var state = RideEngine.ZERO; var revs = 100
        for (s in 0..300) { val t = t0 + s * 1000L
            e.onGps(t, 33.3272 + s * 0.00003, -116.9021, 660.0, 1.0, 3.1, 110.0)
            // Bluetooth: 230 W at 78 rpm, silent from second 100 to second 193, its crank count from 0 afterwards.
            if (s < 100 || s >= 193) { revs += 1; if (s == 193) revs = 2
                f.ble(t + 100)?.let { lines += it }
                e.onPower(t + 100, byteArrayOf(0x20, 0, 230.toByte(), 0, (revs and 0xff).toByte(), (revs shr 8).toByte(), ((s * 788) and 0xff).toByte(), ((s * 788) shr 8 and 0xff).toByte())) }
            // The broadcast, all ride: 240 W, so that its seconds can be told from Bluetooth's.
            if (broadcast) { f.ant(t + 400)?.let { lines += it }; if (f.src == PowerFallback.Src.ANT) { e.onAntPower(t + 400, 240, 80); lines += "ant" } }
            f.tick(t + 900)?.let { lines += it }
            state = e.tick(t + 900, "", 0, emptyList(), emptyList(), 0)
            if (broadcast && s > 15) { assertTrue("second $s: ${state.power10s} W on the page", state.power10s in 225..241); assertTrue("second $s: cadence ${state.cadence}", s < 20 || state.cadence in 70..85) }
        }
        return Triple(e, state, lines)
    }

    @Test fun noHoleAndNothingTwiceInTheRide() {
        val (e, state, lines) = ride(broadcast = true)
        assertEquals("every moving second has power", e.movingS, e.powerSamples)
        // 91 of the 301 seconds came from the broadcast at 240 W (it took over 3.3 s into the silence), the rest from Bluetooth at 230 W.
        assertEquals(91, lines.count { it == "ant" })
        assertEquals((230.0 * (e.powerSamples - 91) + 240.0 * 91) / e.powerSamples, e.powerSum / e.powerSamples, 0.6)
        assertEquals(233, state.powerAvg)
        assertEquals(listOf("power src=ble", "power src=ant was=ble ble-silent=3.3s", "power src=ble was=ant for=90.7s"), lines.filter { it != "ant" })
        // Without the broadcast the seconds after the 15 s it takes to call the meter gone are a hole in the average.
        val (bare, _, _) = ride(broadcast = false)
        assertTrue("${bare.powerSamples} of ${bare.movingS}", bare.movingS - bare.powerSamples in 70..80)
    }

    // ---- the rate line ----

    @Test fun theRateLineOnceAMinuteAndEveryTenSecondsWhileBluetoothIsSilent() {
        val r = AntRate(); val lines = ArrayList<String>(); var t = 5_000_000L
        fun second(bleSilent: Boolean, msgs: Int, src: String) { repeat(msgs) { r.message(it == 0) }; t += 1000; r.tick(t, 1003, bleSilent, src)?.let { lines += it } }
        second(false, 0, "ble")                                     // the channel has just opened: counting begins
        repeat(120) { second(false, 4, "ble") }
        assertEquals(listOf("ant pwr dev=1003 msgs=240 events=60 s=60 ble=live src=ble", "ant pwr dev=1003 msgs=240 events=60 s=60 ble=live src=ble"), lines)
        // Bluetooth goes silent 20 s into the next minute: that count is closed at once, and from there a line every 10 s.
        lines.clear(); repeat(20) { second(false, 4, "ble") }; second(true, 4, "ant"); repeat(20) { second(true, 4, "ant") }
        assertEquals(listOf("ant pwr dev=1003 msgs=84 events=21 s=21 ble=live src=ant", "ant pwr dev=1003 msgs=40 events=10 s=10 ble=silent src=ant", "ant pwr dev=1003 msgs=40 events=10 s=10 ble=silent src=ant"), lines)
        // Pedals that have restarted: the channel is open and hears nothing, and the line says so.
        lines.clear(); repeat(10) { second(true, 0, "none") }
        assertEquals(listOf("ant pwr dev=1003 msgs=0 events=0 s=10 ble=silent src=none"), lines)
    }

    // ---- whose pedals ----

    @Test fun eachBikesOwnPedalsAndNeverTheTrainer() {
        assertEquals(1003, setup.powerMeterAnt("MTB")); assertEquals(1002, setup.powerMeterAnt("Road"))
        assertEquals("the Gravel on the trainer: the trainer is no pedal", 0, setup.powerMeterAnt("Gravel"))
        assertEquals(0, setup.powerMeterAnt(null))
        assertFalse(Role.POWER.devices.any { it.ant == Trainer.NUMBER })
        assertEquals(Role.POWER.devices.size, Role.POWER.devices.map { it.ant }.filter { it != 0 }.toSet().size)
    }

    // ---- ANT+ as the only radio ----

    @Test fun theCountGoesRoundAndALostPageIsNoSecondReading() {
        val d = AntPowerDecoder()
        assertEquals(AntPowerReading(200, 80, 0x10), d.hex("10feff500000c800"))
        assertEquals(AntPowerReading(210, 81, 0x10), d.hex("10ffff510000d200"))
        assertEquals("255 is followed by 0", AntPowerReading(220, 82, 0x10), d.hex("1000ff520000dc00"))
        assertNull(d.hex("1000ff520000dc00"))
        // Two measurements were not heard: the next one that is heard is a reading like any other.
        assertEquals(AntPowerReading(230, 83, 0x10), d.hex("1003ff530000e600"))
        assertEquals(4, d.events)
    }

    @Test fun coastingIsZeroAtOnceAndSilenceIsZeroSoon() {
        val e = RideEngine(); val d = AntPowerDecoder(); var t = 1_705_000_000_000L
        fun second(page: String?): RideState { page?.let { d.hex(it)?.let { r -> e.onAntPower(t + 300, r.watts, r.cadence) } }; t += 1000; return e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        var s = second("1001ff50000ac800"); assertEquals(80, s.cadence); assertEquals(200, e.powerNow)
        // Coasting: the pedals go on measuring, 0 W and 0 rpm. On the page with the very next measurement.
        s = second("1002ff00000a0000"); assertEquals(0, s.cadence); assertEquals(0, e.powerNow)
        s = second("1003ff50000ac800"); assertEquals(80, s.cadence)
        // The pedals stop sending (or a crank-torque meter coasts: no new event). The cadence is gone 3.5 s after the last measurement,
        // the power after 4.5: nothing freezes.
        val after = (1..5).map { second(null) }
        assertEquals(listOf(80, 80, 0, 0, 0), after.map { it.cadence })
        assertEquals(0, e.powerNow)
    }

    @Test fun theBatteryPage() {
        // Captured pages: the PRO MX, at 73 to 74 % by its Bluetooth battery level, and the Duo.
        assertEquals(AntBattery(3, 3 + 250 / 256.0), AntBattery.of(hexToBytes("52ff01000000fab3")))
        assertEquals("status=ok v=3.98", AntBattery.of(hexToBytes("52ff01000000fab3"))!!.text())
        val duo = AntBattery.of(hexToBytes("52ff0120f10033a4"))!!
        assertEquals("good", duo.word); assertEquals(4.199, duo.volts, 0.001); assertFalse(duo.low)
        assertTrue(AntBattery.of(hexToBytes("52ff0100000080c3"))!!.low); assertEquals("critical", AntBattery.of(hexToBytes("52ff0100000010d3"))!!.word)
        // No voltage said (coarse 15), an invalid status, another page.
        assertEquals("status=new", AntBattery.of(hexToBytes("52ff01000000ff9f"))!!.text())
        assertNull(AntBattery.of(hexToBytes("52ff01000000fa83"))); assertNull(AntBattery.of(hexToBytes("52ff01000000faf3"))); assertNull(AntBattery.of(hexToBytes("51ff1e4900000000")))
    }

    @Test fun theCrankCountOutOfTheCadence() {
        val c = AntCranks(); var t = 1000L
        assertEquals(0, c.count(t, 80))
        val counts = (1..6).map { t += 1000; c.count(t, 80) }
        assertEquals(listOf(1, 2, 4, 5, 6, 8), counts)
        // Coasting adds nothing; a gap counts for three seconds at most.
        t += 1000; assertEquals(8, c.count(t, 0)); t += 60_000; assertEquals(11, c.count(t, 60))
    }

    @Test fun theLogOfALossWithAntAlone() {
        val a = AntOnly(); var t = 1_705_000_000_000L; val lines = ArrayList<String>()
        fun ride(seconds: Int, watts: Int, cad: Int) = repeat(seconds) { t += 1000; a.reading(t - 300, 1003, watts, cad)?.let { lines += it }; a.tick(t, true)?.let { lines += it } }
        fun silence(seconds: Int, moving: Boolean = true) = repeat(seconds) { t += 1000; a.tick(t, moving)?.let { lines += it } }
        ride(600, 255, 77)
        assertEquals(listOf("power src=ant dev=1003"), lines); assertTrue(a.live)
        // The pedals stop in mid-climb for 66 s.
        silence(66)
        assertEquals("power src=none was=ant for=599.0s ant-silent=5.3s dev=1003 last=255W/77rpm pedalling=1 moving=1", lines[1]); assertFalse(a.live)
        ride(60, 240, 80)
        assertEquals("power src=ant was=none silent=67.0s dev=1003", lines[2])
        // A stop: the rider stands and the pedals go to sleep. Logged too, and told apart by pedalling=0.
        ride(120, 0, 0); silence(30, moving = false)
        assertEquals("power src=none was=ant for=179.0s ant-silent=5.3s dev=1003 last=0W/0rpm pedalling=0 moving=0", lines[3])
        assertEquals(4, lines.size)
        // A ride's end forgets: the next ride's first power is not "back".
        a.reset(); ride(1, 100, 60); assertEquals("power src=ant dev=1003", lines[4])
    }

    @Test fun theRateLineWithoutBluetooth() {
        val r = AntRate(bleField = false); var t = 5_000_000L; val lines = ArrayList<String>()
        repeat(61) { t += 1000; repeat(4) { i -> r.message(i == 0) }; r.tick(t, 1003, false, "ant")?.let { lines += it } }
        assertEquals(listOf("ant pwr dev=1003 msgs=240 events=60 s=60 src=ant"), lines)
    }

    @Test fun aChannelForEveryPedalSetUntilTheBikeIsSettled() {
        assertEquals(setOf(1003, 1002), setup.powerChannels(null, false, PedalRadio.ANT))
        assertEquals("a bike that is only guessed closes nothing", setOf(1003, 1002), setup.powerChannels("MTB", false, PedalRadio.ANT))
        assertEquals(setOf(1003), setup.powerChannels("MTB", true, PedalRadio.ANT)); assertEquals(setOf(1002), setup.powerChannels("Road", true, PedalRadio.ANT))
        assertEquals("the trainer (1017) is never a pedal: no channel on the Gravel", emptySet<Int>(), setup.powerChannels("Gravel", true, PedalRadio.ANT))
        // With Bluetooth as the primary: the settled bike's broadcast as second source, nothing before that.
        assertEquals(emptySet<Int>(), setup.powerChannels("MTB", false, PedalRadio.BLE)); assertEquals(setOf(1003), setup.powerChannels("MTB", true, PedalRadio.BLE))
        assertEquals("without a word in Setup.kt: over ANT+", PedalRadio.ANT, RideSetup().powerOver)
    }

    /** Coasting on the Duo can repeat the last power page unchanged (seen: 93 s of count 159, 297 W). That is 0 W, not a lost signal. */
    @Test fun repeatsOfOneMeasurementAreCoasting() {
        val d = AntPowerDecoder(); val c = AntCoasting(); val only = AntOnly(); var zeros = 0; var lost = 0
        for (t in 0L..93_000L step 250L) {
            val before = d.events
            val r = d.feed(byteArrayOf(0x10, 159.toByte(), 0xff.toByte(), 101, 0, 0, 0x29, 0x01))
            if (d.events != before) c.measured(1_000 + t)
            val say = r ?: if (c.repeat(1_000 + t)) AntPowerReading(0, 0, 0x10).also { zeros++; if (zeros == 1) assertEquals(AntCoasting.AFTER_MS, t) } else null
            if (say != null) only.reading(t, 1002, say.watts, say.cadence)
            if (only.tick(t, true) != null) lost++
        }
        assertEquals(90, zeros); assertEquals(0, lost)
        // Nothing heard at all: nothing to repeat, and the loss is said.
        assertTrue(only.tick(93_000L + AntOnly.SILENT_MS + 1_001, true)!!.startsWith("power src=none"))
    }
}
