package dev.karooride

import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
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
 * The pedals over ANT+ alone ([RideSetup.powerOver]): [Sensors] as the app builds it, on Robolectric's Bluetooth.
 * Nothing of Bluetooth may touch a pedal set that has an ANT+ number (no scan filter, no connection even when it
 * advertises), and the bike is worked out from what the ANT+ channels hear ([Sensors.antHeard], [Sensors.antReading],
 * [Sensors.antLost]: what [AntPower] reports), by the same rules as for Bluetooth links ([BikeChooser],
 * [PowerSource]): four crank revolutions in 15 s with 50 W on one reading; one pedal set at a time is the ride's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PedalsOverAntTest {
    init { useTestSetup() }

    private val mtbAddress = "02:00:00:00:00:03"; private val roadAddress = "02:00:00:00:00:02"
    private val mtb = 1003; private val road = 1002
    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private inner class Bikes {
        val sensors: Sensors
        private val mark: Long
        var now = 1_704_000_000_000L
        /** The pedal sets whose measurements reached the ride, in order. */
        val fed = ArrayList<Int>()
        var sourceMoves = 0
        init {
            shadowOf(adapter).setEnabled(true)
            Recorder.open(File(ctx.cacheDir, "rides")); Recorder.flush(); mark = Recorder.file!!.length()
            sensors = Sensors(ctx, { now }) { _, _, _ -> }
            sensors.onPowerSource = { sourceMoves++ }
            sensors.tick()
        }
        /** One second: each pedal set that is on the air measures once ((watts, rpm), null: silent), as its channel reports it. */
        fun run(seconds: Int, mtbDoes: Pair<Int, Int>? = null, roadDoes: Pair<Int, Int>? = null) = repeat(seconds) {
            mtbDoes?.let { if (sensors.antReading(mtb, now + 300, AntPowerReading(it.first, it.second, 0x10))) fed += mtb }
            roadDoes?.let { if (sensors.antReading(road, now + 600, AntPowerReading(it.first, it.second, 0x10))) fed += road }
            now += 1000; sensors.tick()
        }
        fun log(): List<String> { Recorder.flush(); return Recorder.file!!.readText().substring(mark.toInt()).lines().filter { it.isNotEmpty() }.map { it.substringAfter(' ') } }
        fun power() = sensors.status(mapOf(Role.POWER to "180 W")).firstOrNull { it.role == Role.POWER.label }
    }
    private val still = 0 to 0
    private val riding = 180 to 80

    @Test fun bluetoothNeverTouchesThePedals() {
        val g = Bikes()
        // The scan that runs (for the strap, the derailleur, the radar) has neither pedal set in its filter.
        val scans = shadowOf(adapter.bluetoothLeScanner).activeScans
        val filtered = scans.flatMap { it.scanFilters() ?: emptyList() }.mapNotNull { it.deviceAddress }
        assertTrue("$filtered", filtered.isNotEmpty() && mtbAddress !in filtered && roadAddress !in filtered)
        assertTrue("the strap is still Bluetooth's", "02:00:00:00:00:01" in filtered)
        // And should an advertisement of theirs arrive all the same: no connection.
        val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, byteArrayOf(3, 0x09, 'P'.code.toByte(), 'M'.code.toByte())) as ScanRecord
        for (a in listOf(mtbAddress, roadAddress)) @Suppress("DEPRECATION") scans.single().scanCallback()!!.onScanResult(1, ScanResult(adapter.getRemoteDevice(a), record, -60, 0L))
        g.sensors.antHeard(mtb); g.run(60, mtbDoes = riding)
        for (a in listOf(mtbAddress, roadAddress)) assertTrue("no GATT connection to $a", shadowOf(adapter.getRemoteDevice(a)).bluetoothGatts.isEmpty())
        val log = g.log()
        assertFalse("$log", log.any { it.startsWith("ble POWER") || it.startsWith("bat POWER") || it.startsWith("power2") })
        // Nothing of the power meter keeps the scan going: with the pedals riding, Bluetooth looks for the same things as without.
        g.sensors.stop()
    }

    @Test fun theBikeIsThePedalSetThatIsPedalled() {
        val g = Bikes()
        g.sensors.antHeard(mtb)
        assertEquals("awake names it for now", "MTB", g.sensors.bike); assertFalse(g.sensors.chooser.settled)
        g.run(5, mtbDoes = still)
        assertFalse(g.sensors.chooser.settled); assertEquals("its measurements are on the page before the bike is settled", 5, g.fed.size)
        // Riding off at 80 rpm: three seconds of pedalling are four revolutions.
        var after = 0
        while (!g.sensors.chooser.settled && after < 20) { g.run(1, mtbDoes = riding); after++ }
        assertEquals("settled with the measurement of second $after", 3, after)
        assertEquals("MTB", g.sensors.bike)
        val log = g.log()
        assertTrue("$log", log.contains("bikeguess MTB (from MTB pedals, awake)") && log.contains("bike MTB (from MTB pedals, pedalling 180 W)"))
        val row = g.power()!!
        assertTrue(row.connected); assertEquals("180 W over ANT+", row.value); assertEquals("MTB pedals", row.name)
        g.sensors.stop()
    }

    @Test fun aSlowStartSettlesToo() {
        // Pedals that wake with the first stroke, at 60 rpm: the first measurement has nothing before it, four more are four revolutions.
        val g = Bikes(); g.sensors.antHeard(road)
        var after = 0
        while (!g.sensors.chooser.settled && after < 20) { g.run(1, roadDoes = 150 to 60); after++ }
        assertEquals(5, after); assertEquals("Road", g.sensors.bike)
        g.sensors.stop()
    }

    @Test fun bothAwakeTheOneWithARiderWins() {
        for ((wrong, right, bike) in listOf(Triple(mtb, road, "Road"), Triple(road, mtb, "MTB"))) {
            val g = Bikes()
            // The bike that was moved out of the way is heard first, then the one to be ridden. Both stand.
            g.sensors.antHeard(wrong); g.sensors.antHeard(right)
            g.run(20, mtbDoes = still, roadDoes = still)
            assertFalse(g.sensors.chooser.settled); assertEquals(20, g.fed.count { it == wrong }); assertEquals(0, g.fed.count { it == right })
            g.fed.clear()
            g.run(6, mtbDoes = if (right == mtb) riding else still, roadDoes = if (right == road) riding else still)
            assertEquals(bike, g.sensors.bike); assertTrue(g.sensors.chooser.settled)
            assertTrue("the first stroke takes the reading: ${g.fed}", g.fed.count { it == wrong } <= 1 && g.fed.dropWhile { it == wrong }.all { it == right } && g.fed.count { it == right } >= 5)
            assertEquals("the engine was told once that the power now comes from another pedal set", 1, g.sourceMoves)
            // Settled: whatever the other set still sends before its channel is closed is nothing.
            g.fed.clear(); g.run(5, mtbDoes = riding, roadDoes = riding)
            assertEquals(5, g.fed.size); assertTrue(g.fed.all { it == right })
            g.sensors.stop()
        }
    }

    @Test fun aBikePushedAlongIsNotChosen() {
        val g = Bikes()
        g.sensors.antHeard(mtb); g.sensors.antHeard(road)
        // The MTB is wheeled out of the way (cranks turning, 9 W), then the Road is ridden.
        g.run(15, mtbDoes = 9 to 40, roadDoes = still)
        assertFalse("pushed, not pedalled", g.sensors.chooser.settled)
        g.run(6, mtbDoes = 9 to 40, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        assertTrue(g.log().any { it.startsWith("bike Road (from Road pedals, pedalling 180 W; also turning: MTB 9 W)") })
        g.sensors.stop()
    }

    @Test fun onTheTrainerPedalsThatAreAwakeDecideNothing() {
        val g = Bikes()
        // The MTB's pedals fitted to the Gravel on the trainer: the same cranks, heard twice. The trainer has the ride.
        g.sensors.antHeard(mtb)
        g.sensors.chooser.onTheSpot = Trainer.BIKE
        for (i in 0..5) { g.sensors.pedalled(Trainer.BIKE, Trainer.NAME, g.now, 10 + 2 * i); g.run(1, mtbDoes = riding) }
        assertEquals(Trainer.BIKE, g.sensors.bike); assertTrue(g.sensors.chooser.settled)
        assertNull("no pedal row on the trainer", g.power())
        assertEquals("with the Gravel settled no pedal channel is wanted", emptySet<Int>(), setup.powerChannels(g.sensors.bike, true, PedalRadio.ANT))
        g.fed.clear(); g.run(5, mtbDoes = riding); assertTrue("and nothing of the pedals is the ride's", g.fed.isEmpty())
        g.sensors.stop()
    }

    @Test fun aDropoutAndTheWayBack() {
        val g = Bikes()
        g.sensors.antHeard(mtb); g.run(10, mtbDoes = riding)
        assertTrue(g.sensors.chooser.settled); assertTrue(g.power()!!.connected)
        // The pedals stop in mid-climb. The row stands for six seconds (as a Bluetooth link's does), then it is gone; the bike stays.
        g.run(5); assertTrue(g.power()!!.connected)
        g.run(1); assertFalse(g.power()!!.connected)
        g.sensors.antLost(mtb)
        g.run(60)
        assertEquals("MTB", g.sensors.bike); assertTrue(g.sensors.chooser.settled); assertFalse(g.power()!!.connected); assertFalse(g.power()!!.absent)
        // Back: the first measurement is the ride's again.
        g.fed.clear(); g.sensors.antHeard(mtb); g.run(3, mtbDoes = riding)
        assertEquals(listOf(mtb, mtb, mtb), g.fed); assertTrue(g.power()!!.connected)
        assertEquals("a dropout is not another power meter: the ride's windows are left alone", 0, g.sourceMoves)
        g.sensors.stop()
    }

    @Test fun afterTheRideItIsDecidedAfresh() {
        val g = Bikes()
        g.sensors.antHeard(mtb); g.run(8, mtbDoes = riding)
        assertEquals("MTB", g.sensors.bike)
        g.sensors.forgetBike(); g.run(30, mtbDoes = still)
        assertFalse(g.sensors.chooser.settled)
        g.sensors.antHeard(road); g.fed.clear(); g.run(6, mtbDoes = still, roadDoes = riding)
        assertEquals("Road", g.sensors.bike); assertTrue(g.sensors.chooser.settled); assertTrue(g.fed.takeLast(4).all { it == road })
        g.sensors.stop()
    }

    @Test fun theBatteryPageIsWrittenAndShown() {
        val g = Bikes()
        g.sensors.antHeard(mtb); g.run(5, mtbDoes = riding)
        assertNull("nothing until a page has come", g.power()!!.batteryWord)
        val ok = AntBattery.of(hexToBytes("52ff01000000fab3"))!!
        g.sensors.antBattery(mtb, ok); g.sensors.antBattery(mtb, ok)
        assertEquals("ok", g.power()!!.batteryWord); assertNull(g.power()!!.batteryPct)
        g.run(601, mtbDoes = riding); g.sensors.antBattery(mtb, ok)
        g.sensors.antBattery(mtb, AntBattery.of(hexToBytes("52ff0100000080c3"))!!)
        assertEquals("low", g.power()!!.batteryWord)
        assertEquals("the first, again after ten minutes, and the change", listOf("bat POWER status=ok v=3.98 dev=1003", "bat POWER status=ok v=3.98 dev=1003", "bat POWER status=low v=3.50 dev=1003"), g.log().filter { it.startsWith("bat ") })
        g.sensors.stop()
    }
}
