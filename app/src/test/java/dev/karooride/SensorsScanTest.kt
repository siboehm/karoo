package dev.karooride

import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** [Sensors] against Robolectric's Bluetooth: what it scans for, how often it starts a scan, which device a name belongs to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SensorsScanTest {
    init { useTestSetup() }

    private val ctx get() = ApplicationProvider.getApplicationContext<Context>()
    private val adapter get() = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scanner get() = shadowOf(adapter.bluetoothLeScanner)
    private val mtbPedals = "02:00:00:00:00:03"
    private val roadPedals = "02:00:00:00:00:02"
    private fun sensors(): Sensors { shadowOf(adapter).setEnabled(true); return Sensors(ctx, pedalsOver = PedalRadio.BLE) { _, _, _ -> } }
    private fun filter() = scanner.activeScans.single().scanFilters().map { it.deviceAddress }.toSet()
    private fun advert(address: String, name: String): ScanResult {
        val bytes = byteArrayOf((name.length + 1).toByte(), 0x09) + name.toByteArray()      // one field: the complete local name
        val record = ScanRecord::class.java.getMethod("parseFromBytes", ByteArray::class.java).invoke(null, bytes) as ScanRecord
        @Suppress("DEPRECATION") return ScanResult(adapter.getRemoteDevice(address), record, -60, 0L)
    }

    @Test fun scanBudgetStaysUnderAndroidsLimit() {
        // Android: five scans started within 30 s and the app's next ones are refused without a word, every scan it has.
        val b = ScanBudget()
        var t = 1_000_000L; var starts = 0
        // Asked every second for five minutes (a scan that fails as soon as it is started): never more than three in any 30 s.
        val at = ArrayList<Long>()
        repeat(300) { if (b.mayStart(t)) { b.started(t); at += t; starts++ }; t += 1000 }
        assertEquals(30, starts)
        for (s in at) assertTrue(at.count { it in s until s + 30_000 } <= 3)
        // The clock set back (the Karoo takes its time from the network): the budget is not locked for hours.
        assertTrue(b.mayStart(t - 3_600_000))
    }

    @Test fun aScanThatKeepsFailingIsNotRestartedEverySecond() {
        val s = sensors()
        s.tick()
        assertEquals(1, s.scans)
        repeat(20) { scanner.activeScans.firstOrNull()?.scanCallback()?.onScanFailed(2); s.tick() }
        assertTrue("scan started ${s.scans} times within a second", s.scans <= 3)
    }

    @Test fun aForgottenBikeIsSearchedForAgainAtOnce() {
        val s = sensors()
        // On the trainer: the Gravel is settled by its cranks, and no real bike's power meter is wanted.
        for (i in 0..5) s.pedalled(Trainer.BIKE, Trainer.NAME, 1_000_000L + i * 700, 10 + i)
        assertEquals(Trainer.BIKE, s.bike); assertTrue(s.chooser.settled)
        s.tick()
        assertFalse(mtbPedals in filter()); assertFalse(roadPedals in filter())
        // The session is over and the Road is ridden off (RideService: indoor off -> forgetBike). The running
        // scan's filter still holds only what the Gravel wanted: without a new scan the pedals are not seen for up to four minutes.
        s.forgetBike()
        s.tick()
        assertTrue("power meters searched for: ${filter()}", mtbPedals in filter() && roadPedals in filter())
    }

    @Test fun aNameBelongsToTheDeviceThatIsLinked() {
        val s = sensors()
        s.tick()
        val cb = scanner.activeScans.single().scanCallback()!!
        // Both bikes' pedals are awake. The MTB's are heard first and get the link.
        cb.onScanResult(1, advert(mtbPedals, "AssiomaPRO1003U"))
        cb.onScanResult(1, advert(roadPedals, "ASSIOMA1002L"))
        // The battery shown beside the name is the linked device's: the name must be too.
        assertEquals("AssiomaPRO1003U", s.status(emptyMap()).first { it.role == Role.POWER.label }.name)
    }
}
