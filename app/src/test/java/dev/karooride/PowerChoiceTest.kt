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

/**
 * Several power meters awake at the start of a ride, because bikes were moved: the bike that is ridden must win,
 * whichever was heard first. The rules ([BikeChooser], [PowerSource]) on their own, and [Sensors] itself against
 * Robolectric's Bluetooth: adverts and GATT callbacks in, what reaches the engine and the log out.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PowerChoiceTest {
    init { useTestSetup() }

    private val mtb = "02:00:00:00:00:03"
    private val road = "02:00:00:00:00:02"

    // ---- the rules ----

    @Test fun theFourthRevolutionSettlesNotTheFifth() {
        // The pedals have been linked for a minute, their count standing; then pedalling: one revolution a second.
        val c = BikeChooser()
        for (s in 0..60) assertFalse(c.cranks("Road", s * 1000L, 500, 0))
        val settledAt = (1..10).first { c.cranks("Road", 60_000L + it * 1000, 500 + it, 180) }
        assertEquals(4, settledAt); assertEquals("Road", c.bike); assertTrue(c.settled)
    }

    @Test fun aPushedBikeIsNotAPedalledOne() {
        // A bike being wheeled out: four revolutions at 11, 4, 6 and 28 W, as measured. Cranks went round, nobody rode.
        val c = BikeChooser()
        c.cranks("MTB", 0, 0, 0)
        for ((i, w) in listOf(11, 4, 6, 28, 12, 9, 20).withIndex()) assertFalse("revolution ${i + 1} at $w W", c.cranks("MTB", 1000L + i * 1500, i + 1, w))
        assertFalse(c.settled)
        // Then someone does ride it.
        assertTrue(c.cranks("MTB", 13_000, 8, 140)); assertEquals("MTB", c.bike)
        // A sensor that gives no power with its crank count (the trainer's cadence) is taken on the revolutions alone.
        val t = BikeChooser(); t.cranks("Gravel", 0, 0)
        assertEquals(4, (1..10).first { t.cranks("Gravel", it * 1000L, it) })
    }

    @Test fun theOneWithARiderWinsWhenBothTurn() {
        // The Road is ridden off while the MTB, just pushed aside, still rolls with its cranks turning.
        val c = BikeChooser(); c.heard("MTB")
        c.cranks("MTB", 0, 100, 0); c.cranks("Road", 0, 7, 0)
        var settled = -1
        for (s in 1..8) {
            assertFalse(c.cranks("MTB", s * 1000L, 100 + s, 6))
            if (c.cranks("Road", s * 1000L + 300, 7 + s, 150 + s) && settled < 0) settled = s
        }
        assertEquals(4, settled); assertEquals("Road", c.bike)
        assertEquals("MTB 6 W", c.alsoTurning)        // what the log line says beside the choice
    }

    @Test fun oneSourceAtATime() {
        val p = PowerSource()
        assertTrue(p.linked(mtb)); assertFalse(p.linked(road)); assertEquals(mtb, p.source)
        // Both idle: the first stays. A pedal knocked on the second (one revolution, 3 W) while the first is idle moves it;
        var t = 0L
        repeat(10) { t += 1000; assertFalse(p.frame(mtb, t, 0, 40)); assertFalse(p.frame(road, t, 0, 7)) }
        assertTrue(p.frame(road, t + 500, 3, 8)); assertEquals(road, p.source)
        // back and forth is at most once in [PowerSource.IDLE_MS], and only towards a meter that shows more than the source does.
        assertFalse(p.frame(mtb, t + 1000, 2, 41))                       // the Road's was alive half a second ago
        assertTrue(p.frame(mtb, t + 4000, 160, 42))                      // a rider on the MTB, none on the Road
        assertFalse(p.frame(road, t + 4500, 20, 9))                     // the Road pushed along beside it: not a rider
        assertFalse(p.frame(mtb, t + 8500, 150, 47)); assertFalse(p.frame(road, t + 9000, 20, 12)); assertEquals(mtb, p.source)
        // Settled: the settled bike's meter, and nothing moves it any more.
        assertFalse(p.settle(mtb)); assertFalse(p.frame(road, t + 60_000, 300, 20))
        // Its link goes: the other meter that is linked takes over; that one gone too: none.
        assertTrue(p.unlinked(mtb)); assertEquals(road, p.source)
        assertTrue(p.unlinked(road)); assertNull(p.source)
    }

    /**
     * What the engine makes of it without a GPS fix (indoors, the ride begins with the cranks): the first second of
     * pedalling on the meter that was not the source counts, with that meter's power and nothing of the other's.
     */
    @Test fun theRideBeginsWithTheFirstStrokeOnTheMeterThatTookOver() {
        val e = RideEngine(); var t = 1_704_000_000_000L
        fun frame(watts: Int, revs: Int, ms: Long) = byteArrayOf(0x20, 0, (watts and 0xff).toByte(), (watts shr 8).toByte(), (revs and 0xff).toByte(), (revs shr 8).toByte(),
            ((ms * 1024 / 1000) and 0xff).toByte(), (((ms * 1024 / 1000) shr 8) and 0xff).toByte())
        fun tick(): RideState { t += 1000; return e.tick(t, "", 0, emptyList(), emptyList(), 0) }
        // The MTB's pedals are the source: pushed out of the way a moment ago (9 W), now still.
        repeat(5) { e.onPower(t, frame(9, 1000 + it, it * 1000L)); tick() }
        var before = RideEngine.ZERO
        repeat(6) { e.onPower(t, frame(0, 1004, 4000)); before = tick() }
        assertFalse(before.moving)
        // The Road is pedalled: Sensors says the source has changed, hands over that meter's frame from before the stroke, then the stroke.
        e.powerSourceChanged()
        e.onPower(t, frame(0, 5000, 20_000)); e.onPower(t, frame(180, 5001, 20_700))
        val s = tick()
        assertTrue(s.moving); assertTrue(e.movingBlind); assertTrue("cadence ${s.cadence}", s.cadence in 84..88)
        assertEquals("the 10 s power is the Road's alone", 180, s.power10s)
        e.onPower(t, frame(200, 5002, 21_400)); assertEquals(190, tick().power10s)
    }

    // ---- Sensors itself ----

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    /** [Sensors] on Robolectric's Bluetooth, with the power meters played by hand. */
    private inner class Bikes {
        /** What reached the engine: the crank count of each power frame (the MTB's counts are 1000 and up, the Road's 5000 and up). */
        val fed = ArrayList<Int>()
        val sensors: Sensors
        private val scan: ScanCallback
        private val counts = HashMap<String, Int>()
        private val mark: Long
        var now = 1_704_000_000_000L
        init {
            shadowOf(adapter).setEnabled(true)
            Recorder.open(File(ctx.cacheDir, "rides")); Recorder.flush(); mark = Recorder.file!!.length()
            lateinit var s: Sensors
            s = Sensors(ctx, { now }, PedalRadio.BLE) { role, uuid, v -> if (role == Role.POWER && uuid == s.POWER_MEASUREMENT) fed += crankRevolutions(v)!! }
            sensors = s
            s.tick()
            scan = shadowOf(adapter.bluetoothLeScanner).activeScans.single().scanCallback()!!
            counts[mtb] = 1000; counts[road] = 5000
        }
        private fun gatt(address: String): BluetoothGatt = shadowOf(adapter.getRemoteDevice(address)).bluetoothGatts.last()
        private fun idle() = shadowOf(Looper.getMainLooper()).idle()
        /** The meter advertises and the link comes up. */
        fun wakes(address: String) {
            val name = "PM".toByteArray()
            val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, byteArrayOf((name.size + 1).toByte(), 0x09) + name) as ScanRecord
            @Suppress("DEPRECATION") scan.onScanResult(1, ScanResult(adapter.getRemoteDevice(address), record, -60, 0L))
            val g = gatt(address); shadowOf(g).gattCallback.onConnectionStateChange(g, 0, BluetoothProfile.STATE_CONNECTED); idle()
        }
        /** The link drops (out of range, asleep). */
        fun goes(address: String) { val g = gatt(address); shadowOf(g).gattCallback.onConnectionStateChange(g, 8, BluetoothProfile.STATE_DISCONNECTED); idle() }
        /** One notification: [watts], and [revolutions] more on the crank count. */
        fun frame(address: String, watts: Int, revolutions: Int = 0) {
            val n = counts.getValue(address) + revolutions; counts[address] = n
            val v = byteArrayOf(0x20, 0, (watts and 0xff).toByte(), (watts shr 8).toByte(), (n and 0xff).toByte(), (n shr 8).toByte(), 0, 0)
            val c = BluetoothGattCharacteristic(sensors.POWER_MEASUREMENT, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
            @Suppress("DEPRECATION") c.value = v
            val g = gatt(address); @Suppress("DEPRECATION") shadowOf(g).gattCallback.onCharacteristicChanged(g, c); idle()
        }
        /** A second passes. */
        fun second() { now += 1000; sensors.tick() }
        /** [seconds] of both meters: each (watts, revolutions per second), or null for one that is not there. */
        fun run(seconds: Int, mtbDoes: Pair<Int, Int>? = null, roadDoes: Pair<Int, Int>? = null) = repeat(seconds) {
            mtbDoes?.let { frame(mtb, it.first, it.second) }; roadDoes?.let { frame(road, it.first, it.second) }; second()
        }
        /** The log lines written since this was set up, without their time. */
        fun log(): List<String> { Recorder.flush(); return Recorder.file!!.readText().substring(mark.toInt()).lines().filter { it.isNotEmpty() }.map { it.substringAfter(' ') } }
        private fun of(address: String, count: Int) = if (address == mtb) count in 1000..4999 else count >= 5000
        fun fedFrom(address: String) = fed.count { of(address, it) }
        /** Frames of [address] that reached the engine after the first one of another meter did. */
        fun fedAfterTheOther(address: String) = fed.dropWhile { of(address, it) }.count { of(address, it) }
        fun status() = sensors.status(emptyMap()).first { it.role == Role.POWER.label }
    }
    private val still = 0 to 0
    private val riding = 180 to 1

    @Test fun theWrongMetersHeardFirst() {
        for ((wrong, right, bike) in listOf(Triple(mtb, road, "Road"), Triple(road, mtb, "MTB"))) {
            val g = Bikes()
            // The bike that was moved out of the way wakes first, then the one to be ridden. Both stand.
            g.wakes(wrong); g.wakes(right)
            g.run(20, mtbDoes = still, roadDoes = still)
            assertFalse(g.sensors.chooser.settled); assertEquals(20, g.fedFrom(wrong)); assertEquals(0, g.fedFrom(right))     // one meter at a time: the first, while nothing happens
            // The right one is ridden off.
            g.fed.clear()
            g.run(6, mtbDoes = if (right == mtb) riding else still, roadDoes = if (right == road) riding else still)
            assertEquals(bike, g.sensors.bike); assertTrue(g.sensors.chooser.settled)
            assertEquals("nothing of the other meter once the first stroke is in", 0, g.fedAfterTheOther(wrong)); assertTrue(g.fedFrom(wrong) <= 1)
            assertEquals("every stroke, and the frame before the first for the crank count", 7, g.fedFrom(right))
            assertTrue(g.status().connected)
            val log = g.log()
            // For whoever reads the log: the POWER link ended and began again with the right address, before the bike's name.
            val moved = log.indexOf("ble POWER state=0 status=-4 not-the-source"); val again = log.indexOf("ble POWER connecting $right"); val named = log.indexOfFirst { it.startsWith("bike $bike (from ") }
            assertTrue("$log", moved >= 0 && again > moved && named > again)
            assertTrue(log.contains("power2 $wrong state=0 status=-2 other-bike"))
            assertEquals("no `power` line of the other meter after the move", 0, log.drop(again).count { it.startsWith("power 2a63") && crankRevolutions(hexToBytes(it.substringAfterLast(' ')))!!.let { n -> if (wrong == mtb) n in 1000..4999 else n >= 5000 } })
            // The other meter stays out for the ride, awake or not; and nothing but the bike's own is searched for.
            g.fed.clear(); g.wakes(wrong); g.run(5, mtbDoes = if (right == mtb) riding else null, roadDoes = if (right == road) riding else null)
            assertEquals(5, g.fed.size); assertEquals(5, g.fedFrom(right))
            g.sensors.stop()
        }
    }

    @Test fun theRightMetersHeardFirst() {
        val g = Bikes()
        g.wakes(road); g.wakes(mtb)
        g.run(10, mtbDoes = still, roadDoes = still)
        g.run(6, mtbDoes = still, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        assertEquals(0, g.fedFrom(mtb)); assertEquals(16, g.fedFrom(road))
        val log = g.log()
        assertFalse("the source never moved: $log", log.any { it.contains("status=-4") })
        assertTrue(log.contains("power2 $mtb state=0 status=-2 other-bike"))
        g.sensors.stop()
    }

    @Test fun theRightMeterWakesLate() {
        val g = Bikes()
        // Only the MTB's pedals are awake (it was moved); the Karoo has been on for a minute. Then the Road is taken:
        // its pedals wake as the rider gets on, connect, and the ride starts.
        g.wakes(mtb); g.run(60, mtbDoes = still)
        assertEquals("MTB", g.sensors.bike); assertFalse(g.sensors.chooser.settled)       // a guess, no more
        g.wakes(road)
        g.run(2, mtbDoes = still, roadDoes = still); g.fed.clear()
        g.run(5, mtbDoes = still, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        assertEquals(0, g.fedAfterTheOther(mtb)); assertEquals(6, g.fedFrom(road))
        g.sensors.stop()
    }

    @Test fun theWrongMeterAdvertisesFirstAndGoesSilent() {
        val g = Bikes()
        g.wakes(mtb); g.wakes(road)
        g.run(5, mtbDoes = still, roadDoes = still)
        // Rolling away without pedalling: the MTB's link is lost. The Road's pedals are the ride's at once.
        g.goes(mtb); g.fed.clear()
        g.run(3, roadDoes = still)
        assertEquals(3, g.fedFrom(road)); assertTrue(g.status().connected)
        assertTrue(g.log().let { l -> l.indexOf("ble POWER connecting $road") > l.indexOf("ble POWER state=0 status=8") })
        g.run(5, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        // And the other way about: the meter that had the role never connects at all.
        g.sensors.stop()
    }

    @Test fun aBikePushedAlongIsNotChosen() {
        val g = Bikes()
        g.wakes(mtb); g.wakes(road)
        // The MTB is wheeled out of the way, cranks turning, a few watts on them: it keeps the reading, and settles nothing.
        g.run(8, mtbDoes = 9 to 1, roadDoes = still)
        assertFalse(g.sensors.chooser.settled); assertEquals(0, g.fedFrom(road))
        // The Road is ridden while the MTB still rolls: a rider's power takes the reading at once, and the bike four revolutions later.
        g.fed.clear()
        g.run(5, mtbDoes = 9 to 1, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled); assertEquals(0, g.fedAfterTheOther(mtb)); assertEquals(6, g.fedFrom(road))
        assertTrue("${g.log().filter { it.startsWith("bike ") }}", g.log().any { it.startsWith("bike Road (from Road pedals, pedalling 180 W; also turning: MTB 9 W)") })
        g.sensors.stop()
    }

    @Test fun onTheTrainerAPedalMeterThatIsAwakeDecidesNothing() {
        val g = Bikes()
        // The Road stands next to the trainer and was moved: its pedals are awake and linked. The Gravel is ridden on the trainer.
        g.wakes(road); g.run(5, roadDoes = still)
        for (i in 0..5) { g.sensors.pedalled(Trainer.BIKE, Trainer.NAME, g.now, 10 + i); g.run(1, roadDoes = still) }
        assertEquals(Trainer.BIKE, g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        assertTrue(g.log().contains("ble POWER state=0 status=-2 other-bike"))
        assertTrue("no power link is wanted on the trainer", g.sensors.status(emptyMap()).none { it.role == Role.POWER.label })
        g.sensors.stop()
    }

    @Test fun afterTheRideItIsDecidedAfresh() {
        val g = Bikes()
        g.wakes(mtb); g.wakes(road); g.run(3, mtbDoes = still, roadDoes = still); g.run(6, mtbDoes = riding, roadDoes = still)
        assertEquals("MTB", g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        // The ride is ended; the MTB's pedals stay linked. The next ride is on the Road.
        g.sensors.forgetBike(); g.run(30, mtbDoes = still)
        g.wakes(road); g.run(2, mtbDoes = still, roadDoes = still); g.fed.clear()
        g.run(6, mtbDoes = still, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled); assertEquals(0, g.fedAfterTheOther(mtb)); assertEquals(7, g.fedFrom(road))
        g.sensors.stop()
    }
}
