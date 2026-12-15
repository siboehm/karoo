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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/** Two things: a sound on every press with no gear left, and a power meter that is lost comes back at once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EndPressTest {
    init { useTestSetup() }

    private fun page(hex: String) = hexToBytes(hex)
    /** A shifting page as AntDebug hands it on: the gear, then the failed-shift counts. Returns the sounds. */
    private fun GearTracker.feed(t: Long, hex: String): List<String> { val p = page(hex)
        val cur = p[3].toInt() and 0xff; val tot = p[4].toInt() and 0xff
        return listOfNotNull(report(t, cur and 0x1f, tot and 0x1f, cur shr 5, tot shr 5), failedShiftCounts(p[5].toInt() and 0xff)) }

    @Test fun everyPressWithNoGearLeftOnTheTwelveSpeed() {
        val g = GearTracker(); g.listening(true, 0)
        // The last shift up, into the smallest cog (index 0x0b of 0x0c): the sound of arriving.
        assertEquals(emptyList<String>(), g.feed(0, "01c5f10a2c310000"))
        assertEquals(listOf("highest"), g.feed(1000, "01c6f10b2c310000"))
        repeat(190) { assertEquals(emptyList<String>(), g.feed(1250L + it * 250, "01c6f10b2c310000")) }      // 49 s in that gear, four pages a second
        // As captured: the event count and the failed-outboard count move, the gear does not. Two presses, two sounds.
        assertEquals(listOf("highest"), g.feed(50_000, "01c7f10b2c410000"))
        assertEquals(emptyList<String>(), g.feed(50_250, "01c7f10b2c410000"))                                  // the same page again: not a second press
        assertEquals(listOf("highest"), g.feed(51_000, "01c8f10b2c510000"))
        // Ten minutes later, still there: again.
        assertEquals(listOf("highest"), g.feed(651_000, "01c9f10b2c610000"))
        // The other end: the low nibble counts at the biggest cog.
        val l = GearTracker(); l.listening(true, 0)
        l.feed(0, "01e0f1012c200000"); assertEquals(listOf("lowest"), l.feed(1000, "01e1f1002c200000"))
        assertEquals(listOf("lowest"), l.feed(9000, "01e2f1002c210000"))
        // Not at an end, a count that moves is nobody's sound; nor is the first page after the app starts, whatever it holds.
        val m = GearTracker(); m.listening(true, 0)
        assertEquals(emptyList<String>(), m.feed(0, "0101f1052c770000")); assertEquals(emptyList<String>(), m.feed(1000, "0102f1052c780000"))
        val n = GearTracker(); n.listening(true, 0); assertEquals(emptyList<String>(), n.feed(0, "01c8f10b2c510000"))
    }

    @Test fun theDi2sNoticeAtAnEnd() {
        // The notice `1c03` comes a tenth of a second before the record that shows cog 12 of 12 on the big ring.
        val g = GearTracker(); g.listening(true, 0)
        g.report(0, 10, 12, 1, 2, 3000)
        assertNull("the notice of arriving is not a press", g.endNotice(900))
        assertEquals("highest", g.report(1000, 11, 12, 1, 2, 3000))
        assertNull(g.endNotice(1100))                                           // should the two ever come the other way round
        repeat(40) { g.report(1250L + it * 250, 11, 12, 1, 2, 3000) }
        assertEquals("highest", g.endNotice(11_000))                            // a notice long after: another press (unverified on a bike)
        assertEquals("highest", g.endNotice(12_000))
        g.report(12_500, 5, 12, 1, 2, 3000); assertNull(g.endNotice(20_000))    // mid-cassette it means nothing here
    }

    // ---- a sensor that is lost ----

    private val pedals = "02:00:00:00:00:03"
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private inner class Bench {
        var now = 1_705_822_000_000L
        val sensors: Sensors; val scan: ScanCallback; private val mark: Long; private var revs = 100
        init {
            shadowOf(adapter).setEnabled(true)
            Recorder.open(File(ctx.cacheDir, "rides")); Recorder.flush(); mark = Recorder.file!!.length()
            sensors = Sensors(ctx, { now }, PedalRadio.BLE) { _, _, _ -> }
            sensors.tick(); scan = shadowOf(adapter.bluetoothLeScanner).activeScans.last().scanCallback()!!
        }
        fun idle() = shadowOf(Looper.getMainLooper()).idle()
        fun gatts(): List<BluetoothGatt> = shadowOf(adapter.getRemoteDevice(pedals)).bluetoothGatts
        fun advert() { val name = "S".toByteArray()
            val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, byteArrayOf((name.size + 1).toByte(), 0x09) + name) as ScanRecord
            @Suppress("DEPRECATION") scan.onScanResult(1, ScanResult(adapter.getRemoteDevice(pedals), record, -60, 0L)) }
        fun state(g: BluetoothGatt, state: Int, status: Int) { shadowOf(g).gattCallback.onConnectionStateChange(g, status, state); idle() }
        fun pedal(g: BluetoothGatt, watts: Int) { revs++
            val c = BluetoothGattCharacteristic(sensors.POWER_MEASUREMENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            @Suppress("DEPRECATION") c.value = byteArrayOf(0x20, 0, watts.toByte(), 0, (revs and 0xff).toByte(), (revs shr 8).toByte(), 0, 0)
            @Suppress("DEPRECATION") shadowOf(g).gattCallback.onCharacteristicChanged(g, c); idle() }
        fun second(n: Int = 1) = repeat(n) { now += 1000; sensors.tick() }
        fun log(): List<String> { Recorder.flush(); return Recorder.file!!.readText().substring(mark.toInt()).lines().filter { it.isNotEmpty() }.map { it.substringAfter(' ') } }
        /** The MTB's pedals linked and the bike settled by them, twenty minutes into a ride. */
        fun riding(): BluetoothGatt { advert(); val g = gatts().last(); state(g, BluetoothProfile.STATE_CONNECTED, 0)
            sensors.moving = true; repeat(1200) { pedal(g, 120); second() }
            assertEquals("MTB", sensors.bike); assertTrue(sensors.chooser.settled); return g }
    }

    @Test fun theLinkTimesOutInMidRide() {
        // `ble POWER state=0 status=8` while riding. Waiting for an advertisement took 66 s on a real ride.
        val b = Bench(); val g = b.riding()
        val before = b.gatts().size
        b.state(g, BluetoothProfile.STATE_DISCONNECTED, 8)
        // So: asked for by its address in that same moment, without waiting to hear it; and the scan flat out beside it.
        assertEquals(before + 1, b.gatts().size)
        b.second()
        val log = b.log(); val lostAt = log.indexOf("ble POWER state=0 status=8")
        assertEquals("ble POWER connecting $pedals", log[lostAt + 1])
        assertTrue("${log.drop(lostAt)}", log.drop(lostAt).contains("ble scan start fast"))
        // The pedals answer three seconds later: power is back, and nothing more is asked.
        b.second(2); val again = b.gatts().last(); b.state(again, BluetoothProfile.STATE_CONNECTED, 0); b.pedal(again, 150); b.second()
        assertTrue("e", b.sensors.status(emptyMap()).first { it.role == Role.POWER.label }.connected)
        assertEquals(before + 1, b.gatts().size)
        assertFalse(b.log().any { it.contains("missing") })                     // under ten seconds: not worth a line
        // And when they do not answer at once (refused, twice): asked again after 2 s and 4 s, and the log says how long power was missing.
        repeat(60) { b.pedal(again, 150); b.second() }; b.state(again, BluetoothProfile.STATE_DISCONNECTED, 8)
        val a1 = b.gatts().last(); b.state(a1, BluetoothProfile.STATE_DISCONNECTED, 133)
        b.second(1); assertTrue("a", b.gatts().last() === a1); b.second(2); val a2 = b.gatts().last(); assertTrue("b", a2 !== a1)
        b.state(a2, BluetoothProfile.STATE_DISCONNECTED, 133); b.second(3); assertTrue("c", b.gatts().last() === a2); b.second(2); val a3 = b.gatts().last(); assertTrue("d", a3 !== a2)
        b.second(5)
        assertTrue("${b.log().takeLast(6)}", b.log().any { it.matches(Regex("ble POWER missing 1\\d s moving")) })
        b.state(a3, BluetoothProfile.STATE_CONNECTED, 0); b.pedal(a3, 150); b.second()
        assertTrue(b.log().any { it.matches(Regex("ble POWER back after 1\\d s")) })
        b.sensors.stop()
    }

    @Test fun pedalsThatAreNotOnTheAirAreAskedForWithoutAPause() {
        // `status=8` in mid-climb. A request the pedals do not hear ends with `status=255` after the stack's own 30 s. Giving it
        // up at 30 s too can beat the stack by a few ms, which counts as a timeout and adds 30 s of not asking: 93 s without
        // power on a real ride instead of about 66.
        val b = Bench(); val g = b.riding()
        b.state(g, BluetoothProfile.STATE_DISCONNECTED, 8)
        fun count(line: String) = b.log().count { it == line }
        fun asked() = count("ble POWER connecting $pedals")
        val before = asked()
        val a1 = b.gatts().last(); b.second(30)
        assertEquals("one request stands for the stack's 30 s", before, asked())
        b.state(a1, BluetoothProfile.STATE_DISCONNECTED, 255); b.second()
        assertEquals("not heard is not refused: asked again in the next second", before + 1, asked())
        val a2 = b.gatts().last(); assertTrue(a2 !== a1)
        // That one was made in the app's own tick. 31 s later the stack has not answered yet: still not given up.
        b.second(31); assertEquals(0, count("ble POWER connect timed out")); assertEquals(before + 1, asked())
        b.state(a2, BluetoothProfile.STATE_DISCONNECTED, 255); b.second()
        assertEquals(before + 2, asked())
        // The pedals are back: the request that stands is answered at once.
        val a3 = b.gatts().last(); b.second(3); b.state(a3, BluetoothProfile.STATE_CONNECTED, 0); b.pedal(a3, 150); b.second()
        assertTrue(b.log().any { it.matches(Regex("ble POWER back after 6\\d s")) })
        assertEquals(0, count("ble POWER connect timed out"))
        // A stack that does not answer at all is still given up, after 35 s, and then left alone for 30 s.
        b.state(a3, BluetoothProfile.STATE_DISCONNECTED, 8); val n = asked()
        b.second(36); assertEquals(1, count("ble POWER connect timed out"))
        b.second(25); assertEquals(n, asked()); b.second(6); assertEquals(n + 1, asked())
        b.sensors.stop()
    }

    @Test fun thePedalsSleepAtAStopAndTheRideGoesOn() {
        // `status=19` at a stop: the pedals sleep. The attempt that follows ends with `status=255`. A scan every few minutes
        // alone would leave the first minutes after the stop without power.
        val b = Bench(); val g = b.riding()
        b.sensors.moving = false; b.second()
        b.state(g, BluetoothProfile.STATE_DISCONNECTED, 19)
        val first = b.gatts().last(); assertTrue(first !== g)                    // asked for at once here too
        b.second(30); b.state(first, BluetoothProfile.STATE_DISCONNECTED, 255)
        // Asleep, they answer nothing: after two minutes the direct asking stops (the scan's cadence goes on).
        b.second(450)
        val quiet = b.gatts().size; b.second(30); assertEquals(quiet, b.gatts().size)
        assertFalse("standing, nothing is 'missing'", b.log().any { it.contains("missing") })
        // Eight minutes after the stop the ride goes on: the pedals wake with the first stroke. The search does not wait for the next
        // scan window.
        b.sensors.moving = true; b.second()
        assertEquals(quiet + 1, b.gatts().size)
        val log = b.log()
        assertTrue(log.contains("ble search now (moving): POWER")); assertEquals("ble scan start fast", log.last { it.startsWith("ble scan start") })
        val up = b.gatts().last(); b.second(2); b.state(up, BluetoothProfile.STATE_CONNECTED, 0); b.pedal(up, 180); b.second()
        assertTrue(b.sensors.status(emptyMap()).first { it.role == Role.POWER.label }.connected)
        // A button does the same, at most every 20 s.
        repeat(60) { b.pedal(up, 180); b.second() }; b.sensors.moving = false; b.second(); b.state(up, BluetoothProfile.STATE_DISCONNECTED, 19); b.second(200)
        val n = b.gatts().size; b.sensors.nudge("button"); assertEquals(n + 1, b.gatts().size)
        assertTrue(b.log().contains("ble search now (button): POWER"))
        b.sensors.stop()
    }
}
