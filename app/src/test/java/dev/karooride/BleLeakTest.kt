package dev.karooride

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * On a long ride the Karoo's Bluetooth stack can fall minutes behind, and careless retries make it worse. Each way
 * that happens, reproduced against Robolectric's Bluetooth; and two hours of such conditions with nothing left over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BleLeakTest {
    init { useTestSetup() }

    private val hr = "02:00:00:00:00:01"
    private val radar = "02:00:00:00:00:04"
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private inner class Bench {
        var now = 1_704_880_000_000L
        val fed = ArrayList<String>()                 // role of every notification that reached the ride
        val sensors: Sensors
        val scan: ScanCallback
        private val mark: Long
        init {
            shadowOf(adapter).setEnabled(true)
            Recorder.open(File(ctx.cacheDir, "rides")); Recorder.flush(); mark = Recorder.file!!.length()
            sensors = Sensors(ctx, { now }, PedalRadio.BLE) { role, _, _ -> fed += role.name }
            sensors.tick()
            scan = shadowOf(adapter.bluetoothLeScanner).activeScans.last().scanCallback()!!
        }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        fun gatts(address: String): List<BluetoothGatt> = shadowOf(adapter.getRemoteDevice(address)).bluetoothGatts
        fun advert(address: String) {
            val name = "S".toByteArray()
            val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, byteArrayOf((name.size + 1).toByte(), 0x09) + name) as ScanRecord
            @Suppress("DEPRECATION") scan.onScanResult(1, ScanResult(adapter.getRemoteDevice(address), record, -60, 0L))
        }
        /** The stack says this connection is up (for the newest attempt, or an older one). */
        fun up(g: BluetoothGatt) { shadowOf(g).gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED); idle() }
        fun down(g: BluetoothGatt, status: Int) { shadowOf(g).gattCallback.onConnectionStateChange(g, status, BluetoothProfile.STATE_DISCONNECTED); idle() }
        fun data(g: BluetoothGatt, uuid: java.util.UUID = sensors.HR_MEASUREMENT, value: ByteArray = byteArrayOf(0x10, 0x60, 0, 2)) {
            val c = BluetoothGattCharacteristic(uuid, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            @Suppress("DEPRECATION") c.value = value
            @Suppress("DEPRECATION") shadowOf(g).gattCallback.onCharacteristicChanged(g, c); idle()
        }
        fun second(n: Int = 1) = repeat(n) { now += 1000; sensors.tick() }
        fun log(): List<String> { Recorder.flush(); return Recorder.file!!.readText().substring(mark.toInt()).lines().filter { it.isNotEmpty() }.map { it.substringAfter(' ') } }
        fun count(line: String) = log().count { it == line }
        fun scanning() = shadowOf(adapter.bluetoothLeScanner).activeScans.any { it.scanCallback() === scan }
        /** The scan that was just started could not be registered. (Android then has no scan; the callback is told so.) */
        fun scanFails(cb: ScanCallback = scan) { adapter.bluetoothLeScanner.stopScan(cb); cb.onScanFailed(2); idle() }
    }

    @Test fun anAttemptGivenUpThatComesAliveLaterIsClosedAndSaysNothing() {
        // A connection attempt that timed out can still come up minutes later. Left alone, it subscribes and delivers heart
        // rate beside the live link from then on; up to six such links were seen at once.
        val b = Bench()
        b.advert(hr); val first = b.gatts(hr).last()
        b.second(36)                                            // given up after 35 s (Sensors.GIVE_UP_MS: after the stack's own 30 s)
        assertEquals(1, b.count("ble HR connect timed out"))
        // Three minutes later the stack gets round to it.
        b.second(180)
        b.up(first)
        b.data(first); b.data(first)
        val log = b.log()
        assertEquals("the page and the log must not see it", 0, b.fed.size)
        assertFalse("$log", log.contains("ble HR state=2 status=0"))
        assertEquals(1, log.count { it == "ble HR late state=2 status=0 after close: closed again" })
        assertFalse(log.any { it.startsWith("hr 2a37") })
        // The same for a link closed as silent whose connection the stack still holds: what it delivers afterwards goes nowhere.
        b.second(120); b.advert(hr); val second = b.gatts(hr).last(); b.up(second); b.data(second)
        assertEquals(listOf("HR"), b.fed)
        b.second(16); assertEquals(1, b.count("ble HR state=0 status=-1 closed-by-app"))
        b.data(second); assertEquals(listOf("HR"), b.fed)
        b.sensors.stop()
    }

    @Test fun requestsThatGetNoAnswerAreNotPiledUp() {
        // Without a pause a silent stack got six attempts in three and a half minutes, each started the moment the one before was given up.
        val b = Bench()
        b.advert(hr); b.second(36)
        fun attempts() = b.count("ble HR connecting $hr")
        assertEquals(1, attempts())
        repeat(25) { b.advert(hr); b.second() }                 // the strap keeps advertising: nothing for half a minute
        assertEquals(1, attempts())
        repeat(8) { b.advert(hr); b.second() }
        assertEquals(2, attempts())
        b.second(36); repeat(55) { b.advert(hr); b.second() }   // unanswered again: now a minute
        assertEquals(2, attempts())
        repeat(8) { b.advert(hr); b.second() }
        assertEquals(3, attempts())
        // A refusal that comes back at once (status 62) is tried again after two seconds.
        val c = Bench()
        c.advert(radar); c.second(); assertEquals(0, c.count("ble RADAR connecting $radar"))      // not wanted: no ride
        c.sensors.wantRadar(); c.advert(radar); c.down(c.gatts(radar).last(), 62)
        c.advert(radar); assertEquals(1, c.count("ble RADAR connecting $radar"))
        c.second(3); c.advert(radar); assertEquals(2, c.count("ble RADAR connecting $radar"))
        b.sensors.stop(); c.sensors.stop()
    }

    @Test fun aLinkThatIsSilentAgainAndAgainIsNotRemadeEvery24Seconds() {
        // With a fixed limit a link that stays silent is connected, subscribed and closed as quiet every 24 s, without end.
        val b = Bench()
        val closedAfter = ArrayList<Int>()
        repeat(4) {
            b.advert(hr); val g = b.gatts(hr).last(); b.up(g); b.data(g)
            var s = 0
            while (b.gatts(hr).last() === g && b.count("ble HR state=0 status=-1 closed-by-app") == closedAfter.size && s < 400) { b.second(); s++ }
            closedAfter += s
            b.second(3)
        }
        assertEquals(listOf(16, 31, 61, 121), closedAfter)
        // One that then holds for five minutes clears it: the next silence is fifteen seconds again.
        b.advert(hr); val g = b.gatts(hr).last(); b.up(g)
        repeat(310) { b.data(g); b.second() }
        var s = 0; while (b.count("ble HR state=0 status=-1 closed-by-app") == 4 && s < 400) { b.second(); s++ }
        assertTrue("$s", s in 15..16)
        b.sensors.stop()
    }

    @Test fun aScanThatCannotBeRegisteredIsLeftAloneForAWhile() {
        // Each failed registration (`ble scan failed 2`) holds the ride loop for 2 s inside Android. Tried three times every
        // 30 s, that went on for an hour on a real ride.
        val b = Bench()
        val startsAt = ArrayList<Int>()
        var starts = b.sensors.scans
        b.scanFails()
        for (s in 1..1800) {
            b.second()
            if (b.sensors.scans != starts) { starts = b.sensors.scans; startsAt += s; b.scanFails() }
        }
        // A minute, then two, four, eight, ten apart, and one try after each of the last resorts (every five minutes, to see
        // whether it helped): a handful of tries in half an hour where there were 180.
        assertTrue("starts at $startsAt", startsAt.size in 3..9 && startsAt[0] in 58..62 && startsAt.zipWithNext().all { (a, c) -> c - a >= 58 })
        b.sensors.stop()
    }

    @Test fun theSearchSlowsDownForWhatIsNotThere() {
        val c = ScanCadence()
        c.urgent(0)
        assertTrue((0 until 300).all { c.wanted(it * 1000L) })                               // five minutes without pause
        val on = (300 until 7500).count { c.wanted(it * 1000L) }
        assertEquals(24 * 20, on)                                                             // then 20 s in every five minutes
        assertTrue(c.slow(300_000)); assertFalse(c.slow(299_000))
        c.urgent(7_500_000); assertTrue(c.wanted(7_501_000)); assertFalse(c.slow(7_501_000))   // a link lost: in earnest again
        c.failed(8_000_000); assertFalse(c.wanted(8_030_000)); c.failed(8_061_000); assertFalse(c.wanted(8_170_000)); assertEquals(2, c.failures)
        // On the bike without a power meter: the strap and the radar are linked, the pedals of both bikes and the MTB's derailleur never answer.
        val b = Bench()
        b.sensors.wantRadar()
        b.advert(hr); val h = b.gatts(hr).last(); b.up(h); b.advert(radar); val r = b.gatts(radar).last(); b.up(r)
        var scanning = 0
        repeat(7200) { b.data(h); b.data(r, b.sensors.RADAR_V2, byteArrayOf(2, 0)); b.second(); if (b.scanning()) scanning++ }
        assertTrue("scanning $scanning s of two hours, ${b.sensors.scans} starts", scanning in 300..900 && b.sensors.scans <= 30)
        // And the page: no power meter is a fact about this bike after five minutes, not an alarm.
        val power = b.sensors.status(emptyMap()).first { it.role == Role.POWER.label }
        assertTrue(power.absent); assertFalse(power.connected)
        assertFalse(b.sensors.status(emptyMap()).first { it.role == Role.HR.label }.absent)
        b.sensors.stop()
    }

    @Test fun theLastResorts() {
        val h = BleHealth(); var t = 0L
        // Scans cannot be registered, but the strap and the radar deliver: nothing is touched.
        repeat(1200) { t += 1000; if (it % 30 == 0) h.failed(t); h.data(t); assertEquals(BleHealth.Act.NONE, h.tick(t)) }
        // They stop delivering too. A minute of nothing, and three minutes of failing: close everything, rest half a minute.
        val acts = ArrayList<Pair<Long, BleHealth.Act>>(); val from = t
        repeat(1500) { t += 1000; if (it % 30 == 0) h.failed(t); h.tick(t).let { a -> if (a != BleHealth.Act.NONE) { acts += (t - from) / 1000 to a; assertTrue(h.resting(t + 29_000)); assertFalse(h.resting(t + 30_000)) } } }
        assertEquals("$acts", listOf(60L to BleHealth.Act.RECOVER, 360L to BleHealth.Act.RESTART, 660L to BleHealth.Act.RECOVER, 960L to BleHealth.Act.RECOVER, 1260L to BleHealth.Act.RESTART), acts)
        // Registrations work again: nothing more.
        h.worked(t); repeat(600) { t += 1000; assertEquals(BleHealth.Act.NONE, h.tick(t)) }
        // One attempt that got no answer, with no link there to deliver anything (the strap heard once from another room,
        // nothing else switched on yet): one failure is not "failing for three minutes", and nothing is closed or rested for it.
        val lone = BleHealth(); lone.failed(5_000_000)
        assertTrue((1..900).all { lone.tick(5_000_000 + it * 1003L) == BleHealth.Act.NONE })
    }

    @Test fun whatWasNeverThereIsNotAnAlarmWhenTheSearchBeginsAgain() {
        // No strap worn. Five minutes after the start the bar has a quiet ring for it ([SensorStatus.absent]), not the red name
        // of a lost sensor. A hard search that begins later (the ride beginning, the radar's link going, the pedals falling
        // asleep at a stop) must not make it "not yet found" again: that would be the red name for five minutes each time.
        val b = Bench()
        fun strap() = b.sensors.status(emptyMap()).first { it.role == Role.HR.label }
        b.second(299); assertFalse("still being searched for", strap().absent)
        b.second(2); assertTrue(strap().absent)
        b.sensors.wantRadar(); b.second(3)                                           // ten seconds of movement: the ride begins
        assertTrue("the ride began", strap().absent)
        b.advert(radar); val r = b.gatts(radar).last(); b.up(r); b.data(r, b.sensors.RADAR_V2, byteArrayOf(2, 0)); b.second(60)
        b.down(r, 8); b.second(2)                                                     // the radar's link drops: searched for in earnest again
        assertTrue("the radar dropped", strap().absent)
        // Put on after all: linked. And when that link goes, the strap is gone, which is the alarm.
        b.advert(hr); val h = b.gatts(hr).last(); b.up(h); b.data(h)
        assertTrue(strap().connected); assertFalse(strap().absent)
        b.down(h, 8); b.second(400)
        assertFalse(strap().connected); assertFalse("it was there and is gone", strap().absent)
        b.sensors.stop()
    }

    @Test fun aRadarThatGoesOnTheRideIsLostAndOneGivenUpOnPurposeIsNot() {
        // A radar that dies on the road must be seen in the bar, not only in the lane.
        val b = Bench()
        fun lost() = b.sensors.status(emptyMap()).first { it.role == Role.RADAR.label }.lost
        fun link(): BluetoothGatt { b.advert(radar); val g = b.gatts(radar).last(); b.up(g); b.data(g, b.sensors.RADAR_V2, byteArrayOf(2, 0)); return g }
        assertFalse("no ride, no radar: nothing is missing", lost())
        b.sensors.wantRadar(); b.second(60)
        assertFalse("switched on late, or left at home: never there on this ride, so not lost", lost())
        var g = link(); repeat(30) { b.data(g, b.sensors.RADAR_V2, byteArrayOf(2, 0)); b.second() }
        assertFalse(lost())
        b.down(g, 8); b.second()                                   // its battery is flat
        assertTrue("it was there and is gone", lost())
        g = link(); assertFalse("back", lost())
        // Standing five minutes: the link is given up on purpose (light off, disconnect). Not lost.
        b.sensors.releaseRadar("standing 5 min"); b.second(3)
        assertFalse(lost())
        // Rolling again: wanted, and it links within seconds; not lost meanwhile. If it does not come back it is.
        b.sensors.wantRadar(); b.second(5); assertFalse("a few seconds to link again", lost())
        b.second(20); assertTrue("it did not come back after the stop", lost())
        g = link(); assertFalse(lost())
        // Closed as silent (15 s without a scan from it): also gone.
        b.second(17); assertTrue(lost())
        // The ride is ended, or the Karoo sleeps: nothing is wanted, nothing is lost; and the next ride begins without a radar it never had.
        b.sensors.releaseRadar("ride end"); b.sensors.forgetBike(); b.second(3)
        assertFalse(lost())
        b.sensors.wantRadar(); b.second(60); assertFalse("another ride, the radar not on it", lost())
        b.sensors.stop()
    }

    @Test fun aStrapWornBeforeTheSleepAndNotAfterItIsNotAnAlarmAllRide() {
        // One ride with the strap, the Karoo sleeps (Sensors.stop), the next ride without it. "It was linked in this run" would
        // make HR a lost sensor, the red name, for the whole second ride. After a sleep everything is searched for afresh: what
        // the search that follows the wake does not find is not there, as at a start.
        val b = Bench()
        fun strap() = b.sensors.status(emptyMap()).first { it.role == Role.HR.label }
        b.advert(hr); val h = b.gatts(hr).last(); b.up(h); repeat(120) { b.data(h); b.second() }
        assertTrue(strap().connected)
        b.sensors.stop()                                    // asleep
        b.now += 8 * 3600_000L
        b.second(299); assertFalse(strap().connected); assertFalse("still being searched for after the wake", strap().absent)
        b.second(3); assertTrue("not worn after the sleep", strap().absent)
        // Worn after all, later: linked, and lost again is lost.
        b.advert(hr); val g = b.gatts(hr).last(); b.up(g); b.data(g); b.down(g, 8); b.second(400)
        assertFalse(strap().absent)
        b.sensors.stop()
    }

    @Test fun theLastResortsComeWhenNothingCanBeRegisteredAnyMore() {
        // No scan can be registered any more. The tries are a minute, two, four, eight, ten apart ([ScanCadence.failed]), so
        // [BleHealth] must not take failures more than three minutes apart for separate illnesses: it would close everything
        // once and never restart the adapter. The tick here is 1003 ms on purpose: with whole seconds the test for "ill for
        // three minutes" and the one for "failed in the last three minutes" are both true at exactly 180,000 ms, which hides the
        // fault. On the Karoo a tick is never a whole number of seconds after a failure.
        val b = Bench()
        b.advert(hr); val h = b.gatts(hr).last(); b.up(h)
        repeat(300) { b.data(h); b.second() }
        val t0 = b.now; var starts = b.sensors.scans; var dead = true
        val recovers = ArrayList<Long>(); val restarts = ArrayList<Long>(); val startsAt = ArrayList<Long>()
        var rest = b.sensors.health.restUntil; var wasOn = true; var curedAt = 0L; var scanningAgainAt = 0L
        for (s in 1..3600) {
            b.now += 1003; b.sensors.tick(); b.idle()
            val at = (b.now - t0) / 1000
            if (b.sensors.scans != starts) { starts = b.sensors.scans; startsAt += at; if (dead) b.scanFails() }
            if (b.sensors.health.restUntil != rest) { rest = b.sensors.health.restUntil; if (adapter.isEnabled) recovers += at else restarts += at }
            // The second restart of the adapter cures it.
            if (!adapter.isEnabled) wasOn = false
            else if (!wasOn) { wasOn = true; if (restarts.size == 2 && dead) { dead = false; curedAt = at } }
            if (!dead && scanningAgainAt == 0L && b.scanning()) scanningAgainAt = at
        }
        println("BLELEAK dead stack: recovers at $recovers s, adapter restarts at $restarts s, scan tries at $startsAt s, cured at $curedAt s, scanning again at $scanningAgainAt s")
        assertTrue("closing everything, three minutes in: $recovers", recovers.isNotEmpty() && recovers[0] in 180L..270L)
        assertTrue("the adapter restart, five minutes after that: $restarts", restarts.isNotEmpty() && restarts[0] - recovers[0] in 295L..330L)
        assertTrue("at most one restart in fifteen minutes: $restarts", restarts.zipWithNext().all { (x, y) -> y - x >= 895 })
        // Still a handful of tries, each of which holds the ride loop for 2 s: one after each last resort, none within a minute of another.
        assertTrue("tries $startsAt", startsAt.filter { it <= curedAt }.let { tries -> tries.size <= 10 && tries.zipWithNext().all { (x, y) -> y - x >= 58 } })
        // And once it is cured the search begins after the half minute's rest, not when the last failure's ten minutes are over.
        assertTrue("cured at $curedAt, scanning at $scanningAgainAt", curedAt > 0 && scanningAgainAt - curedAt in 0L..45L)
        b.sensors.stop()
    }

    /** Two hours without power meter or Di2, the strap and the radar there, and the stack misbehaving in every way above. */
    @Test fun twoHoursWithASickStack() {
        ctx.getSharedPreferences("ride", Context.MODE_PRIVATE).edit().putString("di2ble.mode", "RIDE").commit()
        val b = Bench()
        Di2Ble.health = b.sensors.health; Di2Ble.start(ctx)
        b.sensors.onRecover = { Di2Ble.stop() }
        b.sensors.wantRadar()
        val scanner = shadowOf(adapter.bluetoothLeScanner)
        var mostScans = 0; var mostOpen = 0; var di2Scanning = 0; var attempts = 0; var fromTheDead = 0
        val abandoned = ArrayList<Pair<Long, BluetoothGatt>>()          // attempts the app gave up on, and when the stack will carry them out
        for (s in 0 until 7200) {
            val sick = s in 1500..2700                                     // twenty minutes in which nothing gets registered
            for (address in listOf(hr, radar)) {
                val before = b.gatts(address).size
                b.advert(address)                                          // both advertise whenever they are not linked
                if (b.gatts(address).size > before) {
                    attempts++
                    val g = b.gatts(address).last()
                    if (sick || attempts % 3 == 0) abandoned += (b.now + 200_000) to g      // no answer now; it comes up 200 s later
                    else b.up(g)
                }
            }
            for ((at, g) in abandoned.toList()) if (b.now >= at) { abandoned.remove(at to g); val n = b.fed.size; b.up(g); b.data(g); b.data(g); fromTheDead += b.fed.size - n }
            // The live links deliver, except for 40 s in every ten minutes (the stack running late).
            if (s % 600 >= 40) for (address in listOf(hr, radar)) b.gatts(address).lastOrNull()?.let { g -> if (shadowOf(g).gattCallback != null) b.data(g, if (address == hr) b.sensors.HR_MEASUREMENT else b.sensors.RADAR_V2) }
            if (sick) scanner.activeScans.toList().mapNotNull { it.scanCallback() }.distinct().forEach { b.scanFails(it) }
            b.idle(); b.second()
            Di2Ble.tick(b.now, false, null)
            mostScans = maxOf(mostScans, scanner.activeScans.size)
            if (scanner.activeScans.any { it.scanCallback() !== b.scan }) di2Scanning++
            // Connections the stack holds for us: every one that came up and was not closed after that.
            mostOpen = maxOf(mostOpen, listOf(hr, radar).sumOf { a -> b.gatts(a).count { g -> !shadowOf(g).isClosed } })
        }
        val log = b.log()
        println("BLELEAK two hours: ${b.sensors.scans} scan starts, most scans at once $mostScans, Di2 scanning $di2Scanning s, $attempts connection attempts, most open connections $mostOpen, " +
            "late connections closed ${log.count { it.contains("after close: closed again") }}, recoveries ${log.count { it.startsWith("ble recover") }}, restarts ${log.count { it.startsWith("ble adapter restart") }}, ${log.size} log lines")
        assertTrue("scans at once: $mostScans", mostScans <= 2)
        assertTrue("open connections: $mostOpen", mostOpen <= 2)
        assertTrue("scan starts: ${b.sensors.scans}", b.sensors.scans <= 60)
        assertTrue("Di2 scanning $di2Scanning s", di2Scanning <= 1500)
        assertTrue("attempts: $attempts", attempts <= 120)
        // Nothing of a connection that was given up ever reached the ride.
        assertEquals(0, fromTheDead)
        Di2Ble.stop(); b.sensors.stop()
    }
}
